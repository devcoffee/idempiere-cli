package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.util.CliDefaults;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Compiles targeted OSGi bundles (external plugins or core iDempiere modules) headlessly
 * via Maven/Tycho without requiring Eclipse PDE incremental builds.
 */
@ApplicationScoped
public class BundleBuildService {

    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    @Inject
    ProcessRunner processRunner;

    @Inject
    OsgiManifestReader manifestReader;

    @Inject
    WatchStateService watchStateService;

    /**
     * Compiles a single external plugin directory using Maven/Tycho.
     * Falls back to iDempiere's {@code ./mvnw} if the plugin repository does not include a wrapper.
     */
    public boolean buildExternalPlugin(Path pluginDir, Path idempiereRoot) {
        Path normalizedPlugin = pluginDir.toAbsolutePath().normalize();
        Path mavenRoot = findMavenProjectRoot(normalizedPlugin);
        List<String> cmd = buildExternalPluginCommand(normalizedPlugin, idempiereRoot, true);

        String lockKey = manifestReader.read(normalizedPlugin)
                .map(OsgiManifestReader.BundleMetadata::symbolicName)
                .orElse(normalizedPlugin.getFileName().toString());

        try (Closeable ignoredLock = acquireLockSafely(idempiereRoot, lockKey)) {
            System.out.println("Building plugin: " + normalizedPlugin.getFileName());
            int exit = processRunner.runLiveInDirWithTimeout(
                    mavenRoot, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            if (exit != 0) {
                // Retry online in case local Tycho/p2 cache was not warm
                cmd.remove("-o");
                System.out.println("Offline build failed; retrying online...");
                exit = processRunner.runLiveInDirWithTimeout(
                        mavenRoot, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            }
            return exit == 0;
        } catch (IOException e) {
            System.err.println("Error acquiring build lock: " + e.getMessage());
            return false;
        }
    }

    List<String> buildExternalPluginCommand(Path pluginDir, Path idempiereRoot, boolean offline) {
        Path normalizedPlugin = pluginDir.toAbsolutePath().normalize();
        Path mavenRoot = findMavenProjectRoot(normalizedPlugin);
        String mvnExe = resolveMavenExecutable(mavenRoot, idempiereRoot);

        List<String> cmd = new ArrayList<>();
        cmd.add(mvnExe);
        cmd.add("test-compile");
        if (offline) {
            cmd.add("-o");
        }

        // If mavenRoot is a multi-module parent above pluginDir, target only this module if possible
        if (!mavenRoot.equals(normalizedPlugin) && Files.isRegularFile(normalizedPlugin.resolve("pom.xml"))) {
            String relModule = mavenRoot.relativize(normalizedPlugin).toString().replace('\\', '/');
            cmd.add("-pl");
            cmd.add(relModule);
            cmd.add("-am");
        }

        if (idempiereRoot != null) {
            Path p2Repo = idempiereRoot.toAbsolutePath().normalize().resolve("org.idempiere.p2/target/repository");
            if (Files.isDirectory(p2Repo) && SourceManager.referencesCoreRepositoryUrl(mavenRoot)) {
                cmd.add("-Didempiere.core.repository.url=" + p2Repo.toUri());
            }
        }
        return cmd;
    }

    /**
     * Compiles one or more core iDempiere modules using the Tycho OSGi {@code -pl} bundle list
     * rooted at {@code idempiereRoot}.
     */
    public boolean buildCoreModules(Path idempiereRoot, List<Path> moduleDirs) {
        if (moduleDirs == null || moduleDirs.isEmpty()) {
            return true;
        }
        Path normalizedRoot = idempiereRoot.toAbsolutePath().normalize();
        Set<String> reactorModules = resolveCoreReactorModules(normalizedRoot, moduleDirs);
        String mvnExe = resolveMavenExecutable(normalizedRoot, normalizedRoot);

        List<String> cmd = new ArrayList<>();
        cmd.add(mvnExe);
        cmd.add("test-compile");
        cmd.add("-o");
        cmd.add("-pl");
        cmd.add(String.join(",", reactorModules));

        try (Closeable ignoredLock = acquireLockSafely(normalizedRoot, "idempiere-core")) {
            System.out.println("Building core module(s): " + String.join(", ",
                    moduleDirs.stream().map(p -> p.getFileName().toString()).toList()));
            int exit = processRunner.runLiveInDirWithTimeout(
                    normalizedRoot, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            if (exit != 0) {
                cmd.remove("-o");
                System.out.println("Offline build failed; retrying online...");
                exit = processRunner.runLiveInDirWithTimeout(
                        normalizedRoot, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            }
            return exit == 0;
        } catch (IOException e) {
            System.err.println("Error acquiring core build lock: " + e.getMessage());
            return false;
        }
    }

    private Closeable acquireLockSafely(Path lockRoot, String lockKey) throws IOException {
        if (watchStateService == null) {
            return () -> {
            };
        }
        return watchStateService.acquireBuildLock(lockRoot, lockKey);
    }

    /**
     * Computes the Tycho {@code -pl} reactor list for core modules by walking local workspace
     * {@code Require-Bundle}, {@code Fragment-Host}, and {@code Import-Package} dependencies
     * and always including {@code org.idempiere.p2.targetplatform} and {@code org.apache.ecs}.
     */
    public Set<String> resolveCoreReactorModules(Path idempiereRoot, List<Path> moduleDirs) {
        Set<String> modules = new LinkedHashSet<>();
        if (Files.isDirectory(idempiereRoot.resolve("org.idempiere.p2.targetplatform"))) {
            modules.add("org.idempiere.p2.targetplatform");
        }
        if (Files.isDirectory(idempiereRoot.resolve("org.apache.ecs"))) {
            modules.add("org.apache.ecs");
        }

        Map<String, Path> siblingByBsn = new LinkedHashMap<>();
        Map<String, List<Path>> siblingByExportedPkg = new LinkedHashMap<>();
        try (Stream<Path> children = Files.list(idempiereRoot)) {
            for (Path child : children.filter(Files::isDirectory).sorted().toList()) {
                if (!Files.isRegularFile(child.resolve("pom.xml"))
                        || !Files.isRegularFile(child.resolve("META-INF/MANIFEST.MF"))) {
                    continue;
                }
                manifestReader.read(child).ifPresent(meta -> {
                    siblingByBsn.put(meta.symbolicName(), child);
                    for (String pkg : meta.exportPackages()) {
                        siblingByExportedPkg.computeIfAbsent(pkg, k -> new ArrayList<>()).add(child);
                    }
                });
            }
        } catch (IOException ignored) {
            // Fall back to direct lookup below
        }

        Deque<Path> queue = new ArrayDeque<>(moduleDirs);
        Set<String> visited = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            Path current = queue.poll().toAbsolutePath().normalize();
            String dirName = current.getFileName().toString();
            if (!visited.add(dirName)) {
                continue;
            }
            manifestReader.read(current).ifPresent(meta -> {
                for (String req : meta.requireBundles()) {
                    Path sibling = siblingByBsn.getOrDefault(req, idempiereRoot.resolve(req));
                    enqueueIfBuildableSibling(sibling, visited, queue);
                }
                if (meta.fragment() && meta.fragmentHost() != null && !meta.fragmentHost().isBlank()) {
                    Path host = siblingByBsn.getOrDefault(meta.fragmentHost(), idempiereRoot.resolve(meta.fragmentHost()));
                    enqueueIfBuildableSibling(host, visited, queue);
                }
                for (String pkg : meta.importPackages()) {
                    List<Path> providers = siblingByExportedPkg.get(pkg);
                    if (providers != null) {
                        for (Path provider : providers) {
                            enqueueIfBuildableSibling(provider, visited, queue);
                        }
                    }
                }
            });
            modules.add(dirName);
        }
        return modules;
    }

    private static void enqueueIfBuildableSibling(Path sibling, Set<String> visited, Deque<Path> queue) {
        if (sibling == null) {
            return;
        }
        String name = sibling.getFileName().toString();
        if (!visited.contains(name)
                && Files.isRegularFile(sibling.resolve("pom.xml"))
                && Files.isRegularFile(sibling.resolve("META-INF/MANIFEST.MF"))) {
            queue.add(sibling);
        }
    }

    public String resolveMavenExecutable(Path projectRoot, Path idempiereRoot) {
        String wrapperName = IS_WINDOWS ? "mvnw.cmd" : "mvnw";
        if (projectRoot != null && Files.isRegularFile(projectRoot.resolve(wrapperName))) {
            return projectRoot.resolve(wrapperName).toAbsolutePath().toString();
        }
        if (idempiereRoot != null && Files.isRegularFile(idempiereRoot.resolve(wrapperName))) {
            return idempiereRoot.resolve(wrapperName).toAbsolutePath().toString();
        }
        return IS_WINDOWS ? "mvn.cmd" : "mvn";
    }

    private Path findMavenProjectRoot(Path pluginDir) {
        Path parent = pluginDir.getParent();
        if (parent != null && Files.isRegularFile(parent.resolve("pom.xml"))) {
            // Check whether parent pom actually declares this child module
            try {
                String parentPom = Files.readString(parent.resolve("pom.xml"));
                if (parentPom.contains("<module>" + pluginDir.getFileName() + "</module>")) {
                    return parent;
                }
            } catch (Exception ignored) {
                // fall back to pluginDir
            }
        }
        return pluginDir;
    }
}
