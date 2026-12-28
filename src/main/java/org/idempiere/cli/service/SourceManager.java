package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.SetupConfig;
import org.idempiere.cli.util.CliDefaults;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.stream.Stream;

/**
 * Manages iDempiere source code operations (clone, update, build).
 */
@ApplicationScoped
public class SourceManager {

    private static final String JYTHON_VERSION = CliDefaults.JYTHON_VERSION;
    private static final String JYTHON_URL = CliDefaults.JYTHON_MAVEN_BASE_URL
            + JYTHON_VERSION + "/jython-standalone-" + JYTHON_VERSION + ".jar";

    @Inject
    ProcessRunner processRunner;

    @Inject
    SessionLogger sessionLogger;

    public boolean cloneOrUpdate(SetupConfig config) {
        Path sourceDir = config.getSourceDir();

        if (Files.exists(sourceDir.resolve(".git"))) {
            System.out.println("  iDempiere source found at: " + sourceDir.toAbsolutePath());
            return updateSource(config);
        }

        if (Files.exists(sourceDir) && !isEmptyDir(sourceDir)) {
            sessionLogger.logError("Directory " + sourceDir.toAbsolutePath() + " exists but is not a git repository");
            System.out.println("  Directory " + sourceDir.toAbsolutePath() + " exists but is not a git repository.");
            System.out.println("  Skipping source clone.");
            return false;
        }

        if (!config.isNonInteractive()) {
            System.out.println("  iDempiere source not found at: " + sourceDir.toAbsolutePath());
            System.out.print("  Clone from " + config.getRepositoryUrl() + "? [Y/n] ");
            @SuppressWarnings("resource")
            Scanner scanner = new Scanner(System.in); // Do not close: would close System.in
            String answer = scanner.nextLine().trim();
            if (answer.equalsIgnoreCase("n") || answer.equalsIgnoreCase("no")) {
                System.out.println("  Skipping source clone.");
                return false;
            }
        }

        return cloneSource(config);
    }

    private boolean cloneSource(SetupConfig config) {
        System.out.println("  Cloning " + config.getRepositoryUrl() + " (branch: " + config.getBranch() + ")...");

        int exitCode = processRunner.runLiveInDirWithTimeout(
                null, null, CliDefaults.TIMEOUT_LONG,
                "git", "clone", "--branch", config.getBranch(),
                "--depth", "1",
                config.getRepositoryUrl(),
                config.getSourceDir().toString()
        );

        if (exitCode != 0) {
            sessionLogger.logError("Failed to clone iDempiere repository (exit code: " + exitCode + ")");
            System.err.println("  Failed to clone iDempiere repository.");
            return false;
        }

        return cloneOptionalPlugins(config);
    }

    private boolean updateSource(SetupConfig config) {
        System.out.println("  Updating iDempiere source...");

        Path sourceDir = config.getSourceDir();

        if (!runGitStep(sourceDir, "Failed to fetch from remote", "  Failed to fetch from remote.",
                "fetch", "--all")) {
            return false;
        }

        if (!runGitStep(sourceDir,
                "Failed to checkout branch: " + config.getBranch(),
                "  Failed to checkout branch: " + config.getBranch(),
                "checkout", config.getBranch())) {
            return false;
        }

        if (!runGitStep(sourceDir, "Failed to pull latest changes", "  Failed to pull latest changes.",
                "pull")) {
            return false;
        }

        return cloneOptionalPlugins(config);
    }

    /**
     * Resolves a sibling repository directory (for example {@code idempiere-rest} or {@code idempiere-mcp})
     * alongside {@code idempiereSourceDir}, matching the standard iDempiere multi-repo layout expected by
     * plugin Tycho target platforms.
     */
    public Path resolveSiblingRepoDir(Path idempiereSourceDir, String repoName) {
        Path normalized = idempiereSourceDir.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        return parent != null ? parent.resolve(repoName) : normalized.resolve(repoName);
    }

    /**
     * Clones a Git repository into {@code targetDir}, or updates it with {@code git pull} if already cloned.
     *
     * @param targetDir destination directory
     * @param repoUrl   Git remote URL
     * @param branch    optional branch name (null/blank uses repository default branch)
     * @param shallow   if true, passes {@code --depth 1} on fresh clones
     * @return true if clone or update succeeded
     */
    public boolean cloneOrUpdateRepo(Path targetDir, String repoUrl, String branch, boolean shallow) {
        return cloneRepo(targetDir, repoUrl, branch, shallow, true);
    }

    /**
     * Clones a Git repository into {@code targetDir}. When {@code targetDir/.git} already exists,
     * skips it unless {@code updateExisting} is true (in which case it runs {@code git pull} without
     * running {@code git fetch --all}).
     */
    public boolean cloneRepo(Path targetDir, String repoUrl, String branch, boolean shallow, boolean updateExisting) {
        Path normalized = targetDir.toAbsolutePath().normalize();
        if (Files.exists(normalized.resolve(".git"))) {
            if (!updateExisting) {
                System.out.println("  Already cloned: " + normalized.getFileName() + " (" + normalized + ") - skipping.");
                return true;
            }
            System.out.println("  Updating " + normalized.getFileName() + " (" + normalized + ")...");
            if (branch != null && !branch.isBlank()) {
                if (!runGitStep(normalized, "Failed to checkout branch " + branch,
                        "  Failed to checkout branch " + branch + ".", "checkout", branch)) {
                    return false;
                }
            }
            return runGitStep(normalized, "Failed to pull " + normalized.getFileName(),
                    "  Failed to pull " + normalized.getFileName() + ".", "pull");
        }

        if (Files.exists(normalized) && !isEmptyDir(normalized)) {
            if (sessionLogger != null) {
                sessionLogger.logError("Directory " + normalized + " exists but is not a git repository");
            }
            System.err.println("  Directory " + normalized + " exists but is not a git repository.");
            return false;
        }

        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("clone");
        if (branch != null && !branch.isBlank()) {
            cmd.add("--branch");
            cmd.add(branch);
        }
        if (shallow) {
            cmd.add("--depth");
            cmd.add("1");
        }
        cmd.add(repoUrl);
        cmd.add(normalized.toString());

        System.out.println("  Cloning " + repoUrl
                + (branch != null && !branch.isBlank() ? " (branch: " + branch + ")" : "")
                + " into " + normalized + "...");

        int exitCode = processRunner.runLiveInDirWithTimeout(
                null, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
        if (exitCode != 0) {
            if (sessionLogger != null) {
                sessionLogger.logError("Failed to clone " + repoUrl + " (exit code: " + exitCode + ")");
            }
            System.err.println("  Failed to clone " + repoUrl + ".");
            return false;
        }
        return true;
    }

    private boolean cloneOptionalPlugins(SetupConfig config) {
        if (config.isIncludeRest()) {
            Path restDir = resolveSiblingRepoDir(config.getSourceDir(), "idempiere-rest");
            String restUrl = config.getRestRepositoryUrl() != null && !config.getRestRepositoryUrl().isBlank()
                    ? config.getRestRepositoryUrl() : CliDefaults.IDEMPIERE_REST_REPO_URL;
            if (!cloneOrUpdateRepo(restDir, restUrl, null, true)) {
                System.err.println("  Warning: Failed to clone/update idempiere-rest. Continuing without REST support.");
            }
        }
        if (config.isIncludeMcp()) {
            Path mcpDir = resolveSiblingRepoDir(config.getSourceDir(), "idempiere-mcp");
            String mcpUrl = config.getMcpRepositoryUrl() != null && !config.getMcpRepositoryUrl().isBlank()
                    ? config.getMcpRepositoryUrl() : CliDefaults.IDEMPIERE_MCP_REPO_URL;
            if (!cloneOrUpdateRepo(mcpDir, mcpUrl, null, true)) {
                System.err.println("  Warning: Failed to clone/update idempiere-mcp. Continuing without MCP support.");
            }
        }
        return true;
    }

    public boolean buildSource(SetupConfig config) {
        if (!buildCoreVerify(config.getSourceDir(), false, false, false)) {
            return false;
        }

        if (config.isIncludeRest()) {
            Path restDir = resolveSiblingRepoDir(config.getSourceDir(), "idempiere-rest");
            if (Files.isDirectory(restDir)) {
                System.out.println("  Building idempiere-rest...");
                if (!buildPluginVerify(restDir, config.getSourceDir(), false, true, false)) {
                    System.err.println("  Warning: idempiere-rest build failed.");
                    return false;
                }
            }
        }

        if (config.isIncludeMcp()) {
            Path mcpDir = resolveSiblingRepoDir(config.getSourceDir(), "idempiere-mcp");
            if (Files.isDirectory(mcpDir)) {
                System.out.println("  Building idempiere-mcp...");
                if (!buildPluginVerify(mcpDir, config.getSourceDir(), false, true, false)) {
                    System.err.println("  Warning: idempiere-mcp build failed.");
                    return false;
                }
            }
        }

        return true;
    }

    public boolean buildCoreVerify(Path sourceDir, boolean offline, boolean skipTests, boolean liveOutput) {
        return buildCoreVerify(sourceDir, false, offline, skipTests, liveOutput);
    }

    /**
     * Runs {@code ./mvnw [clean] verify} for iDempiere core.
     */
    public boolean buildCoreVerify(Path sourceDir, boolean clean, boolean offline, boolean skipTests, boolean liveOutput) {
        Path normalized = sourceDir.toAbsolutePath().normalize();
        if (!Files.exists(normalized.resolve("pom.xml"))) {
            if (sessionLogger != null) {
                sessionLogger.logError("No pom.xml found in " + normalized);
            }
            System.err.println("  No pom.xml found in " + normalized);
            return false;
        }

        boolean effectiveClean = clean || hasIncompatibleBytecode(normalized);
        if (!clean && effectiveClean) {
            System.out.println("  Detected stale class files newer than Java 17 under " + normalized.getFileName()
                    + "; adding 'clean' to avoid osgi.ee=UNKNOWN.");
        }

        List<String> cmd = buildCoreVerifyCommand(normalized, effectiveClean, offline, skipTests);
        System.out.println("  Running Maven build in " + normalized.getFileName() + " (" + String.join(" ", cmd) + ")...");
        System.out.println("  This may take several minutes on first build.");

        if (liveOutput) {
            int exit = processRunner.runLiveInDirWithTimeout(
                    normalized, null, CliDefaults.TIMEOUT_VERY_LONG, cmd.toArray(String[]::new));
            return exit == 0;
        }

        System.out.print("  ");
        ProcessRunner.RunResult result = processRunner.runQuietInDir(normalized, cmd.toArray(String[]::new));
        if (!result.isSuccess()) {
            if (sessionLogger != null) {
                sessionLogger.logError("Maven build failed (exit code: " + result.exitCode() + ")");
                sessionLogger.logCommandOutput("maven-build", result.output());
            }
            System.err.println("  Maven build failed. See session log for details.");
            System.err.println("  Last 30 lines:");
            printLastLines(result.output(), 30);
            return false;
        }
        return true;
    }

    public boolean buildPluginVerify(Path repoOrPluginDir, Path idempiereDir, boolean offline, boolean skipTests, boolean liveOutput) {
        return buildPluginVerify(repoOrPluginDir, idempiereDir, false, offline, skipTests, liveOutput);
    }

    /**
     * Runs {@code mvn [clean] verify} for an external plugin repository (such as {@code idempiere-rest} or {@code idempiere-mcp}),
     * resolving the build directory, falling back to {@code idempiere/mvnw} when no local wrapper exists, passing
     * {@code -Didempiere.core.repository.url=...} when the plugin POM references it, and automatically adding {@code clean}
     * if stale bytecode newer than Java 17 (e.g. from an IDE's bundled JDK 25) is detected in {@code target/classes}.
     */
    public boolean buildPluginVerify(Path repoOrPluginDir, Path idempiereDir, boolean clean, boolean offline, boolean skipTests, boolean liveOutput) {
        Path buildDir = resolvePluginBuildDir(repoOrPluginDir);
        if (buildDir == null || !Files.exists(buildDir.resolve("pom.xml"))) {
            System.err.println("  No buildable pom.xml found under " + repoOrPluginDir);
            return false;
        }

        boolean effectiveClean = clean || hasIncompatibleBytecode(buildDir);
        if (!clean && effectiveClean) {
            System.out.println("  Detected stale class files newer than Java 17 under " + buildDir.getFileName()
                    + "; adding 'clean' to avoid osgi.ee=UNKNOWN.");
        }

        List<String> cmd = buildPluginVerifyCommand(buildDir, idempiereDir, effectiveClean, offline, skipTests);
        System.out.println("  Running Maven verify in " + buildDir + " (" + String.join(" ", cmd) + ")...");

        if (liveOutput) {
            int exit = processRunner.runLiveInDirWithTimeout(
                    buildDir, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            return exit == 0;
        }

        System.out.print("  ");
        ProcessRunner.RunResult result = processRunner.runQuietInDir(buildDir, cmd.toArray(String[]::new));
        if (!result.isSuccess()) {
            if (sessionLogger != null) {
                sessionLogger.logError("Plugin build failed for " + buildDir + " (exit code: " + result.exitCode() + ")");
                sessionLogger.logCommandOutput("plugin-build-" + buildDir.getFileName(), result.output());
            }
            System.err.println("  Plugin build failed for " + buildDir.getFileName() + ". Last 30 lines:");
            printLastLines(result.output(), 30);
            return false;
        }
        return true;
    }

    /**
     * Resolves the Maven directory to invoke {@code verify} in for a plugin repository.
     * For multi-module reactors (like {@code idempiere-rest}), returns the repo root.
     * For parent-only repos whose root {@code pom.xml} has {@code <packaging>pom</packaging>} without {@code <modules>}
     * (like {@code idempiere-mcp}), returns the child bundle module directory (e.g. {@code org.idempiere.mcp.server}).
     */
    public Path resolvePluginBuildDir(Path repoOrPluginDir) {
        Path normalized = repoOrPluginDir.toAbsolutePath().normalize();
        Path rootPom = normalized.resolve("pom.xml");
        if (Files.isRegularFile(rootPom)) {
            if (!isModulelessParentPom(rootPom)) {
                return normalized;
            }
            // Look for child OSGi bundle module referencing this parent pom
            try (Stream<Path> children = Files.list(normalized)) {
                List<Path> candidates = children
                        .filter(Files::isDirectory)
                        .filter(p -> Files.isRegularFile(p.resolve("pom.xml"))
                                && Files.isRegularFile(p.resolve("META-INF/MANIFEST.MF")))
                        .sorted()
                        .toList();
                if (!candidates.isEmpty()) {
                    return candidates.get(0);
                }
            } catch (IOException ignored) {
                // Fall back to normalized
            }
            return normalized;
        }
        return null;
    }

    public List<String> buildCoreVerifyCommand(Path idempiereDir, boolean offline, boolean skipTests) {
        return buildCoreVerifyCommand(idempiereDir, false, offline, skipTests);
    }

    public List<String> buildCoreVerifyCommand(Path idempiereDir, boolean clean, boolean offline, boolean skipTests) {
        List<String> cmd = new ArrayList<>();
        cmd.add(detectMvnCommand(idempiereDir, idempiereDir));
        if (clean) {
            cmd.add("clean");
        }
        cmd.add("verify");
        if (offline) {
            cmd.add("-o");
        }
        if (skipTests) {
            cmd.add("-DskipTests=true");
        }
        return cmd;
    }

    public List<String> buildPluginVerifyCommand(Path buildDir, Path idempiereDir, boolean offline, boolean skipTests) {
        return buildPluginVerifyCommand(buildDir, idempiereDir, false, offline, skipTests);
    }

    public List<String> buildPluginVerifyCommand(Path buildDir, Path idempiereDir, boolean clean, boolean offline, boolean skipTests) {
        List<String> cmd = new ArrayList<>();
        cmd.add(detectMvnCommand(buildDir, idempiereDir));
        if (clean) {
            cmd.add("clean");
        }
        cmd.add("verify");
        if (offline) {
            cmd.add("-o");
        }
        if (skipTests) {
            cmd.add("-DskipTests=true");
        }
        if (idempiereDir != null && referencesCoreRepositoryUrl(buildDir)) {
            Path p2Repo = idempiereDir.toAbsolutePath().normalize().resolve("org.idempiere.p2/target/repository");
            cmd.add("-Didempiere.core.repository.url=" + p2Repo.toUri());
        }
        return cmd;
    }

    /**
     * Checks whether any compiled {@code .class} file under {@code buildDir} (or its child modules' {@code target/classes})
     * has a bytecode major version greater than Java 17 ({@code 61}), which causes Tycho/bnd to emit {@code osgi.ee=UNKNOWN}.
     */
    boolean hasIncompatibleBytecode(Path buildDir) {
        List<Path> classRoots = new ArrayList<>();
        Path direct = buildDir.resolve("target/classes");
        if (Files.isDirectory(direct)) {
            classRoots.add(direct);
        }
        try (Stream<Path> children = Files.list(buildDir)) {
            children.filter(Files::isDirectory)
                    .map(p -> p.resolve("target/classes"))
                    .filter(Files::isDirectory)
                    .forEach(classRoots::add);
        } catch (IOException ignored) {
            // Best effort
        }
        byte[] header = new byte[8];
        for (Path classRoot : classRoots) {
            try (Stream<Path> walk = Files.walk(classRoot)) {
                for (Path file : walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".class"))
                        .toList()) {
                    try (InputStream in = Files.newInputStream(file)) {
                        if (in.read(header) == 8
                                && (header[0] & 0xFF) == 0xCA
                                && (header[1] & 0xFF) == 0xFE
                                && (header[2] & 0xFF) == 0xBA
                                && (header[3] & 0xFF) == 0xBE) {
                            int major = ((header[6] & 0xFF) << 8) | (header[7] & 0xFF);
                            if (major > 61) {
                                return true;
                            }
                        }
                    } catch (IOException ignored) {
                        // Skip unreadable file
                    }
                }
            } catch (IOException ignored) {
                // Skip unreadable dir
            }
        }
        return false;
    }

    private boolean isModulelessParentPom(Path pomFile) {
        try {
            String xml = Files.readString(pomFile, StandardCharsets.UTF_8);
            return xml.contains("<packaging>pom</packaging>") && !xml.contains("<modules>");
        } catch (IOException e) {
            return false;
        }
    }

    public static boolean referencesCoreRepositoryUrl(Path buildDir) {
        // Check buildDir/pom.xml and any immediate *.parent/pom.xml (e.g. idempiere-rest)
        List<Path> pomsToCheck = new ArrayList<>();
        pomsToCheck.add(buildDir.resolve("pom.xml"));
        try (Stream<Path> children = Files.list(buildDir)) {
            children.filter(Files::isDirectory)
                    .map(p -> p.resolve("pom.xml"))
                    .filter(Files::isRegularFile)
                    .forEach(pomsToCheck::add);
        } catch (IOException ignored) {
            // Best effort
        }
        for (Path pom : pomsToCheck) {
            if (!Files.isRegularFile(pom)) {
                continue;
            }
            try {
                String xml = Files.readString(pom, StandardCharsets.UTF_8);
                if (xml.contains("idempiere.core.repository.url")) {
                    return true;
                }
            } catch (IOException ignored) {
                // Ignore unreadable pom
            }
        }
        return false;
    }

    private boolean runGitStep(Path sourceDir, String logMessage, String stderrMessage, String... gitArgs) {
        String[] command = new String[gitArgs.length + 1];
        command[0] = "git";
        System.arraycopy(gitArgs, 0, command, 1, gitArgs.length);
        int exitCode = processRunner.runLiveInDir(sourceDir, command);
        if (exitCode != 0) {
            if (sessionLogger != null) {
                sessionLogger.logError(logMessage + " (exit code: " + exitCode + ")");
            }
            System.err.println(stderrMessage);
            return false;
        }
        return true;
    }

    public boolean downloadJython(SetupConfig config) {
        Path sourceDir = config.getSourceDir();
        Path libDir = sourceDir.resolve("lib");
        Path jythonJar = libDir.resolve("jython-standalone-" + JYTHON_VERSION + ".jar");

        if (Files.exists(jythonJar)) {
            sessionLogger.logInfo("Jython " + JYTHON_VERSION + " already downloaded at " + jythonJar);
            System.out.println("  Jython " + JYTHON_VERSION + " already downloaded.");
            return true;
        }

        sessionLogger.logInfo("Downloading Jython " + JYTHON_VERSION + " from " + JYTHON_URL);
        System.out.println("  Downloading Jython " + JYTHON_VERSION + "...");

        long startTime = System.currentTimeMillis();
        try {
            Files.createDirectories(libDir);
            try (InputStream in = URI.create(JYTHON_URL).toURL().openStream()) {
                Files.copy(in, jythonJar, StandardCopyOption.REPLACE_EXISTING);
            }
            long duration = System.currentTimeMillis() - startTime;
            sessionLogger.logInfo("Jython downloaded successfully (" + duration + "ms)");
            System.out.println("  Downloaded: " + jythonJar);
            return true;
        } catch (IOException e) {
            sessionLogger.logError("Failed to download Jython: " + e.getMessage());
            System.err.println("  Failed to download Jython: " + e.getMessage());
            return false;
        }
    }

    private String detectMvnCommand(Path dir, Path idempiereFallbackDir) {
        boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String wrapperName = isWindows ? "mvnw.cmd" : "mvnw";

        // 1. Check build dir and parent dir for wrapper
        Path[] candidates = new Path[] {
                dir.resolve(wrapperName),
                dir.getParent() != null ? dir.getParent().resolve(wrapperName) : null,
                idempiereFallbackDir != null ? idempiereFallbackDir.toAbsolutePath().normalize().resolve(wrapperName) : null
        };

        for (Path candidate : candidates) {
            if (candidate == null || !Files.exists(candidate)) {
                continue;
            }
            if (!isWindows && !Files.isExecutable(candidate)) {
                try {
                    candidate.toFile().setExecutable(true);
                } catch (Exception ignored) {
                    // Best effort
                }
            }
            if (isWindows || Files.isExecutable(candidate)) {
                if (candidate.getParent() != null
                        && candidate.getParent().toAbsolutePath().normalize().equals(dir.toAbsolutePath().normalize())) {
                    return isWindows ? candidate.toAbsolutePath().toString() : "./mvnw";
                }
                return candidate.toAbsolutePath().normalize().toString();
            }
        }

        // Fallback to system Maven
        return isWindows ? "mvn.cmd" : "mvn";
    }

    private boolean isEmptyDir(Path dir) {
        try (var stream = Files.list(dir)) {
            return stream.findFirst().isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    private void printLastLines(String output, int maxLines) {
        if (output == null || output.isEmpty()) {
            return;
        }
        String[] lines = output.split("\n");
        int start = Math.max(0, lines.length - maxLines);
        for (int i = start; i < lines.length; i++) {
            System.err.println("    " + lines[i]);
        }
    }
}
