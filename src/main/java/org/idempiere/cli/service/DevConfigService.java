package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Loads {@code idempiere.dev.yaml} using reflection-free map parsing (GraalVM native-image safe)
 * and resolves the underlying iDempiere product, working directory, and launcher artifacts.
 */
@ApplicationScoped
public class DevConfigService {

    public static final String DEFAULT_CONFIG_FILE = "idempiere.dev.yaml";
    public static final String ALT_CONFIG_FILE = "idempiere.dev.yml";
    private static final String PRODUCT_REL_PREFIX = "org.idempiere.p2/target/products/org.adempiere.server.product";
    private static final String BUNDLES_INFO_REL = "configuration/org.eclipse.equinox.simpleconfigurator/bundles.info";
    private static final String CONFIG_INI_REL = "configuration/config.ini";

    @Inject
    ProcessRunner processRunner;

    @Inject
    OsgiManifestReader manifestReader;

    /**
     * Resolved concrete filesystem locations for an iDempiere runtime.
     */
    public record ResolvedRuntime(
            Path idempiereRoot,
            Path productDir,
            Path workDir,
            Path bundlesInfo,
            Path configIni,
            Path launcherJar,
            Path p2RepositoryDir
    ) {
    }

    /**
     * Locates {@code idempiere.dev.yaml} from an explicit path or by searching upward from {@code startDir}.
     */
    public Optional<Path> findConfigFile(Path explicitPath, Path startDir) {
        if (explicitPath != null) {
            Path resolved = explicitPath.toAbsolutePath().normalize();
            return Files.isRegularFile(resolved) ? Optional.of(resolved) : Optional.empty();
        }
        Path current = (startDir != null ? startDir : Path.of(".")).toAbsolutePath().normalize();
        while (current != null) {
            Path yaml = current.resolve(DEFAULT_CONFIG_FILE);
            if (Files.isRegularFile(yaml)) {
                return Optional.of(yaml);
            }
            Path yml = current.resolve(ALT_CONFIG_FILE);
            if (Files.isRegularFile(yml)) {
                return Optional.of(yml);
            }
            current = current.getParent();
        }
        return Optional.empty();
    }

    /**
     * Parses a {@code idempiere.dev.yaml} file into a {@link DevConfig}.
     */
    @SuppressWarnings("unchecked")
    public DevConfig load(Path configFile) throws IOException {
        if (configFile == null || !Files.isRegularFile(configFile)) {
            throw new IOException("Dev config file not found: " + configFile);
        }
        Path normalized = configFile.toAbsolutePath().normalize();
        String content = Files.readString(normalized);
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Object raw = yaml.load(content);

        DevConfig config = new DevConfig();
        config.setConfigFile(normalized);

        if (raw == null) {
            return config;
        }
        if (!(raw instanceof Map<?, ?> rootMap)) {
            throw new IllegalArgumentException("Expected top-level YAML mapping in " + normalized);
        }

        // runtime
        Object runtimeObj = rootMap.get("runtime");
        if (runtimeObj instanceof Map<?, ?> rtMap) {
            DevConfig.RuntimeConfig rt = config.getRuntime();
            rt.setIdempiere(asString(rtMap.get("idempiere")));
            rt.setWorkDir(asString(rtMap.get("workDir")));
            rt.setProductDir(asString(rtMap.get("productDir")));
            String profile = asString(rtMap.get("profile"));
            if (profile != null) {
                rt.setProfile(profile);
            }
            String consoleHost = asString(rtMap.get("osgiConsoleHost"));
            if (consoleHost != null) {
                rt.setOsgiConsoleHost(consoleHost);
            }
            Integer consolePort = asInt(rtMap.get("osgiConsolePort"));
            if (consolePort != null) {
                rt.setOsgiConsolePort(consolePort);
            }
            Integer debugTimeoutMs = asInt(rtMap.get("debugTimeoutMs"));
            if (debugTimeoutMs != null) {
                rt.setDebugTimeoutMs(debugTimeoutMs);
            }

            Object jdwpObj = rtMap.get("jdwp");
            if (jdwpObj instanceof Map<?, ?> jdwpMap) {
                Integer port = asInt(jdwpMap.get("port"));
                if (port != null) {
                    rt.getJdwp().setPort(port);
                }
                Boolean suspend = asBoolean(jdwpMap.get("suspend"));
                if (suspend != null) {
                    rt.getJdwp().setSuspend(suspend);
                }
            }

            Object vmArgsObj = rtMap.get("vmArgs");
            if (vmArgsObj instanceof List<?> vmList) {
                List<String> vmArgs = new ArrayList<>();
                for (Object item : vmList) {
                    String s = asString(item);
                    if (s != null && !s.isBlank()) {
                        vmArgs.add(s);
                    }
                }
                rt.setVmArgs(vmArgs);
            }
        }

        // plugins
        Object pluginsObj = rootMap.get("plugins");
        if (pluginsObj instanceof List<?> list) {
            List<DevConfig.PluginEntry> entries = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> pMap)) {
                    throw new IllegalArgumentException("Each entry under 'plugins' must be a YAML mapping");
                }
                DevConfig.PluginEntry entry = new DevConfig.PluginEntry();
                entry.setId(asString(pMap.get("id")));
                entry.setPath(asString(pMap.get("path")));
                entry.setSource(asString(pMap.get("source")));
                entry.setOutputDir(asString(pMap.get("outputDir")));
                Integer sl = asInt(pMap.get("startLevel"));
                if (sl != null) {
                    entry.setStartLevel(sl);
                }
                Boolean autoStart = asBoolean(pMap.get("autoStart"));
                if (autoStart != null) {
                    entry.setAutoStart(autoStart);
                }
                if (!entry.isLocalPath() && !entry.isP2Source()) {
                    throw new IllegalArgumentException(
                            "Plugin entry '" + entry.getId() + "' must specify either 'path' or 'source'");
                }
                entries.add(entry);
            }
            config.setPlugins(entries);
        }

        // env
        Object envObj = rootMap.get("env");
        if (envObj instanceof Map<?, ?> envMap) {
            Map<String, String> env = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : envMap.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    env.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
            config.setEnv(env);
        }

        return config;
    }

    /**
     * Resolves the iDempiere product directory, working directory, {@code bundles.info}, {@code config.ini},
     * and Equinox launcher JAR from {@link DevConfig}.
     */
    public ResolvedRuntime resolveRuntime(DevConfig config) throws IOException {
        DevConfig.RuntimeConfig rt = config.getRuntime();
        if (rt.getIdempiere() == null || rt.getIdempiere().isBlank()) {
            throw new IllegalArgumentException("runtime.idempiere must be set in " + config.getConfigFile());
        }
        Path idempiereRoot = config.resolvePath(rt.getIdempiere());
        if (!Files.isDirectory(idempiereRoot)) {
            throw new IOException("runtime.idempiere directory does not exist: " + idempiereRoot);
        }

        Path productDir;
        if (rt.getProductDir() != null && !rt.getProductDir().isBlank()) {
            productDir = config.resolvePath(rt.getProductDir());
        } else {
            productDir = detectProductDir(idempiereRoot);
        }

        if (productDir == null || !Files.isDirectory(productDir)) {
            throw new IOException("Could not find built iDempiere server product under " + idempiereRoot
                    + ". Run './mvnw verify' in iDempiere core or set runtime.productDir.");
        }

        Path bundlesInfo = productDir.resolve(BUNDLES_INFO_REL);
        if (!Files.isRegularFile(bundlesInfo)) {
            throw new IOException("bundles.info not found at " + bundlesInfo);
        }

        Path configIni = productDir.resolve(CONFIG_INI_REL);
        if (!Files.isRegularFile(configIni)) {
            throw new IOException("config.ini not found at " + configIni);
        }

        Path launcherJar = findLauncherJar(productDir);
        if (launcherJar == null) {
            throw new IOException("org.eclipse.equinox.launcher_*.jar not found under " + productDir.resolve("plugins"));
        }

        Path workDir;
        if (rt.getWorkDir() != null && !rt.getWorkDir().isBlank()) {
            workDir = config.resolvePath(rt.getWorkDir());
        } else if (Files.isDirectory(idempiereRoot.resolve("jettyhome"))
                || Files.isRegularFile(idempiereRoot.resolve("idempiere.properties"))) {
            workDir = idempiereRoot;
        } else {
            workDir = productDir;
        }

        Path p2Repo = idempiereRoot.resolve("org.idempiere.p2/target/repository");
        if (!Files.isDirectory(p2Repo)) {
            p2Repo = null;
        }

        return new ResolvedRuntime(idempiereRoot, productDir, workDir, bundlesInfo, configIni, launcherJar, p2Repo);
    }

    /**
     * Discovers all local core OSGi Java bundle modules under {@code idempiereRoot}
     * (immediate subdirectories with {@code META-INF/MANIFEST.MF} and a {@code src/} directory or {@code .classpath}).
     * Returns an empty list for prebuilt binary server installations without core source modules.
     */
    public List<Path> discoverCoreSourceModules(Path idempiereRoot) {
        if (idempiereRoot == null || !Files.isDirectory(idempiereRoot)) {
            return List.of();
        }
        List<Path> modules = new ArrayList<>();
        try (Stream<Path> children = Files.list(idempiereRoot)) {
            for (Path child : children.filter(Files::isDirectory).sorted().toList()) {
                if (!Files.isRegularFile(child.resolve("META-INF/MANIFEST.MF"))) {
                    continue;
                }
                if (Files.isDirectory(child.resolve("src")) || Files.isRegularFile(child.resolve(".classpath"))) {
                    modules.add(child.toAbsolutePath().normalize());
                }
            }
        } catch (IOException ignored) {
            // Best effort
        }
        return modules;
    }

    /**
     * Discovers local core OSGi modules under {@code runtime.idempiereRoot()} that belong to the
     * server runtime (present in {@code bundles.info}) and have compiled classes ({@code target/classes} or {@code bin}).
     */
    public List<Path> discoverCoreRuntimeModules(ResolvedRuntime runtime) {
        if (runtime == null || runtime.idempiereRoot() == null) {
            return List.of();
        }
        Set<String> serverBsns = readBundleSymbolicNamesFromBundlesInfo(runtime.bundlesInfo());
        if (serverBsns.isEmpty()) {
            return List.of();
        }
        List<Path> result = new ArrayList<>();
        for (Path moduleDir : discoverCoreSourceModules(runtime.idempiereRoot())) {
            boolean hasClasses = Files.isDirectory(moduleDir.resolve("target/classes"))
                    || Files.isDirectory(moduleDir.resolve("bin"));
            if (!hasClasses) {
                continue;
            }
            manifestReader.read(moduleDir).ifPresent(meta -> {
                if (serverBsns.contains(meta.symbolicName())) {
                    result.add(moduleDir);
                }
            });
        }
        return result;
    }

    private Set<String> readBundleSymbolicNamesFromBundlesInfo(Path bundlesInfo) {
        Set<String> bsns = new LinkedHashSet<>();
        if (bundlesInfo == null || !Files.isRegularFile(bundlesInfo)) {
            return bsns;
        }
        try {
            for (String line : Files.readAllLines(bundlesInfo, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int comma = trimmed.indexOf(',');
                if (comma > 0) {
                    bsns.add(trimmed.substring(0, comma).trim());
                }
            }
        } catch (IOException ignored) {
            // Best effort
        }
        return bsns;
    }

    /**
     * Detects core server modules that need compilation before booting:
     * <ol>
     *   <li>Any core module with uncommitted Git changes (ignoring {@code .classpath}, {@code .project}, {@code .settings/}).</li>
     *   <li>Any core server module (present in {@code bundles.info}) whose {@code target/classes} is missing
     *       or stale relative to {@code src/*.java}, {@code META-INF/MANIFEST.MF}, or {@code OSGI-INF/*.xml}
     *       (catches {@code git pull}, branch switches, and already-committed edits).</li>
     * </ol>
     */
    public List<Path> detectCoreModulesNeedingBuild(ResolvedRuntime runtime) {
        if (runtime == null || runtime.idempiereRoot() == null) {
            return List.of();
        }
        Set<Path> needsBuild = new LinkedHashSet<>(detectDirtyCoreBundles(runtime.idempiereRoot()));
        Set<String> serverBsns = readBundleSymbolicNamesFromBundlesInfo(runtime.bundlesInfo());
        if (serverBsns.isEmpty()) {
            return new ArrayList<>(needsBuild);
        }

        for (Path moduleDir : discoverCoreSourceModules(runtime.idempiereRoot())) {
            if (needsBuild.contains(moduleDir)) {
                continue;
            }
            Optional<OsgiManifestReader.BundleMetadata> metaOpt = manifestReader.read(moduleDir);
            if (metaOpt.isEmpty() || !serverBsns.contains(metaOpt.get().symbolicName())) {
                continue;
            }
            if (isModuleStale(moduleDir)) {
                needsBuild.add(moduleDir);
            }
        }
        return new ArrayList<>(needsBuild);
    }

    /**
     * Resolves compiled source root directories for an OSGi bundle by reading {@code source..}
     * entries from {@code build.properties} (handling layouts like {@code org.adempiere.ui.zk}'s
     * {@code WEB-INF/src/}), falling back to {@code src/} (and {@code WEB-INF/src/} when present).
     */
    public static List<Path> resolveSourceDirs(Path moduleDir) {
        if (moduleDir == null || !Files.isDirectory(moduleDir)) {
            return List.of();
        }
        Set<Path> dirs = new LinkedHashSet<>();
        Path buildProps = moduleDir.resolve("build.properties");
        if (Files.isRegularFile(buildProps)) {
            try {
                java.util.Properties props = new java.util.Properties();
                try (var in = Files.newInputStream(buildProps)) {
                    props.load(in);
                }
                String sourceProp = props.getProperty("source..");
                if (sourceProp != null && !sourceProp.isBlank()) {
                    for (String token : sourceProp.split(",")) {
                        String rel = token.trim();
                        if (rel.isEmpty()) {
                            continue;
                        }
                        Path candidate = moduleDir.resolve(rel).toAbsolutePath().normalize();
                        if (Files.isDirectory(candidate)) {
                            dirs.add(candidate);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Fall back to standard conventions
            }
        }
        if (dirs.isEmpty()) {
            for (String fallback : new String[]{"src", "WEB-INF/src"}) {
                Path candidate = moduleDir.resolve(fallback).toAbsolutePath().normalize();
                if (Files.isDirectory(candidate)) {
                    dirs.add(candidate);
                }
            }
        }
        return new ArrayList<>(dirs);
    }

    boolean isModuleStale(Path moduleDir) {
        List<Path> srcDirs = resolveSourceDirs(moduleDir);
        if (srcDirs.isEmpty()) {
            return false;
        }
        Path classesDir = moduleDir.resolve("target/classes");
        try {
            long newestClassMtime = 0L;
            boolean anyJava = false;
            for (Path srcDir : srcDirs) {
                List<Path> javaFiles;
                try (Stream<Path> walk = Files.walk(srcDir)) {
                    javaFiles = walk
                            .filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".java"))
                            .toList();
                }
                if (javaFiles.isEmpty()) {
                    continue;
                }
                anyJava = true;
                if (!Files.isDirectory(classesDir)) {
                    return true;
                }
                for (Path javaFile : javaFiles) {
                    Path rel = srcDir.relativize(javaFile);
                    String relStr = rel.toString();
                    String classRel = relStr.substring(0, relStr.length() - ".java".length()) + ".class";
                    Path classFile = classesDir.resolve(classRel);
                    if (!Files.isRegularFile(classFile)) {
                        // package-info.java may not produce a .class file unless annotated
                        if ("package-info.java".equals(javaFile.getFileName().toString())) {
                            continue;
                        }
                        return true;
                    }
                    long javaMtime = Files.getLastModifiedTime(javaFile).toMillis();
                    long classMtime = Files.getLastModifiedTime(classFile).toMillis();
                    if (classMtime > newestClassMtime) {
                        newestClassMtime = classMtime;
                    }
                    if (javaMtime > classMtime) {
                        return true;
                    }
                }
            }
            if (!anyJava) {
                return false;
            }
            if (newestClassMtime > 0) {
                Path manifest = moduleDir.resolve("META-INF/MANIFEST.MF");
                if (Files.isRegularFile(manifest)
                        && Files.getLastModifiedTime(manifest).toMillis() > newestClassMtime) {
                    return true;
                }
                Path osgiInf = moduleDir.resolve("OSGI-INF");
                if (Files.isDirectory(osgiInf)) {
                    try (Stream<Path> dsWalk = Files.walk(osgiInf)) {
                        for (Path dsFile : dsWalk.filter(Files::isRegularFile).toList()) {
                            if (Files.getLastModifiedTime(dsFile).toMillis() > newestClassMtime) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            return false;
        }
        return false;
    }

    /**
     * Uses {@code git status --porcelain} in {@code idempiereRoot} to locate modified core OSGi bundle modules,
     * ignoring IDE metadata files ({@code .classpath}, {@code .project}, {@code .settings/}).
     */
    public List<Path> detectDirtyCoreBundles(Path idempiereRoot) {
        if (processRunner == null || !Files.exists(idempiereRoot.resolve(".git"))) {
            return List.of();
        }
        ProcessRunner.RunResult res = processRunner.runInDirWithTimeout(
                idempiereRoot, 15, "git", "status", "--porcelain");
        if (!res.isSuccess() || res.output() == null || res.output().isBlank()) {
            return List.of();
        }
        Set<Path> modules = new LinkedHashSet<>();
        for (String line : res.output().split("\\R")) {
            if (line.length() < 4) {
                continue;
            }
            String relPath = line.substring(3).trim();
            int arrow = relPath.indexOf(" -> ");
            if (arrow >= 0) {
                relPath = relPath.substring(arrow + 4).trim();
            }
            if (relPath.startsWith("\"") && relPath.endsWith("\"") && relPath.length() >= 2) {
                relPath = relPath.substring(1, relPath.length() - 1);
            }
            int slash = relPath.indexOf('/');
            if (slash > 0) {
                String insideModule = relPath.substring(slash + 1);
                if (isIdeMetadataPath(insideModule)) {
                    continue;
                }
                String topDir = relPath.substring(0, slash);
                Path moduleDir = idempiereRoot.resolve(topDir);
                if (Files.isRegularFile(moduleDir.resolve("META-INF/MANIFEST.MF"))) {
                    modules.add(moduleDir.toAbsolutePath().normalize());
                }
            }
        }
        return new ArrayList<>(modules);
    }

    private static boolean isIdeMetadataPath(String insideModule) {
        return insideModule.equals(".classpath")
                || insideModule.equals(".project")
                || insideModule.startsWith(".settings/");
    }

    /**
     * Resolves a {@code p2:file://...} or plain directory source string to a local directory path.
     */
    public Path resolveP2RepositoryPath(DevConfig config, String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        String trimmed = source.trim();
        if (trimmed.startsWith("p2:")) {
            trimmed = trimmed.substring(3);
        }
        if (trimmed.startsWith("file://")) {
            String after = trimmed.substring("file://".length());
            // Support relative paths after file:// such as p2:file://../idempiere-rest/...
            if (after.startsWith("/")) {
                return Path.of(after).normalize();
            }
            return config.resolvePath(after);
        }
        if (trimmed.startsWith("file:")) {
            String after = trimmed.substring("file:".length());
            return config.resolvePath(after);
        }
        return config.resolvePath(trimmed);
    }

    Path detectProductDir(Path idempiereRoot) throws IOException {
        // Case 1: idempiereRoot is already a built server product directory
        if (Files.isRegularFile(idempiereRoot.resolve(BUNDLES_INFO_REL))) {
            return idempiereRoot;
        }
        // Case 2: Standard Tycho build output inside an iDempiere core checkout
        Path productsBase = idempiereRoot.resolve(PRODUCT_REL_PREFIX);
        if (!Files.isDirectory(productsBase)) {
            return null;
        }

        // Prefer matching current OS/WS/ARCH
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String eclipseArch = (arch.contains("aarch64") || arch.contains("arm64")) ? "aarch64" : "x86_64";
        List<String> preferred = new ArrayList<>();
        if (os.contains("linux")) {
            preferred.add("linux/gtk/" + eclipseArch);
            preferred.add("linux/gtk/x86_64");
        } else if (os.contains("mac")) {
            preferred.add("macosx/cocoa/" + eclipseArch);
            preferred.add("macosx/cocoa/aarch64");
            preferred.add("macosx/cocoa/x86_64");
        } else if (os.contains("win")) {
            preferred.add("win32/win32/" + eclipseArch);
            preferred.add("win32/win32/x86_64");
        }

        for (String rel : preferred) {
            Path candidate = productsBase.resolve(rel);
            if (Files.isRegularFile(candidate.resolve(BUNDLES_INFO_REL))) {
                return candidate;
            }
        }

        // Fallback: search up to depth 4 for any built platform product
        try (Stream<Path> stream = Files.walk(productsBase, 4)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(dir -> Files.isRegularFile(dir.resolve(BUNDLES_INFO_REL)))
                    .findFirst()
                    .orElse(null);
        }
    }

    private Path findLauncherJar(Path productDir) throws IOException {
        Path pluginsDir = productDir.resolve("plugins");
        if (!Files.isDirectory(pluginsDir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(pluginsDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("org.eclipse.equinox.launcher_") && name.endsWith(".jar");
                    })
                    .findFirst()
                    .orElse(null);
        }
    }

    public record DiscoveredPlugin(
            String id,
            String path,
            String source,
            int startLevel,
            boolean autoStart
    ) {
    }

    public record DiscoveryResult(
            Path idempiereDir,
            List<DiscoveredPlugin> plugins
    ) {
    }

    /**
     * Discovers an iDempiere core checkout (or prebuilt product), built p2 plugin repos,
     * and local OSGi source plugins around {@code workspaceDir}.
     *
     * <p>Backward-compatible overload scanning all immediate subdirectories when {@code autoScan} is true.
     */
    public DiscoveryResult discoverWorkspace(
            Path workspaceDir,
            Path explicitIdempiere,
            List<Path> explicitPlugins,
            List<Path> explicitP2Repos,
            boolean autoScan
    ) throws IOException {
        return discoverWorkspace(workspaceDir, explicitIdempiere, explicitPlugins, explicitP2Repos,
                List.of(), autoScan, List.of());
    }

    /**
     * Discovers an iDempiere core checkout and plugins with scoped directory selection.
     *
     * @param workspaceDir      directory where {@code idempiere.dev.yaml} will be written
     * @param explicitIdempiere optional explicit path to iDempiere core/product
     * @param explicitPlugins   explicit local source plugin paths ({@code --plugin})
     * @param explicitP2Repos   explicit p2 repository paths ({@code --p2})
     * @param scanTargets       specific subdirectories/paths to scan (when non-empty, ONLY these are scanned)
     * @param scanAll           when {@code true} (and {@code scanTargets} is empty), scans all immediate subdirectories
     * @param excludeNames      directory names or BSNs to skip when scanning
     */
    public DiscoveryResult discoverWorkspace(
            Path workspaceDir,
            Path explicitIdempiere,
            List<Path> explicitPlugins,
            List<Path> explicitP2Repos,
            List<Path> scanTargets,
            boolean scanAll,
            List<String> excludeNames
    ) throws IOException {
        Path normWs = workspaceDir.toAbsolutePath().normalize();
        Set<String> excludes = new LinkedHashSet<>();
        if (excludeNames != null) {
            for (String ex : excludeNames) {
                if (ex != null && !ex.isBlank()) {
                    excludes.add(ex.trim());
                }
            }
        }

        // Resolve scoped scan targets (relative to workspaceDir)
        List<Path> resolvedTargets = new ArrayList<>();
        if (scanTargets != null) {
            for (Path raw : scanTargets) {
                Path p = raw.isAbsolute() ? raw.normalize() : normWs.resolve(raw).normalize();
                if (!Files.isDirectory(p)) {
                    throw new IOException("Scan target directory does not exist: " + p);
                }
                resolvedTargets.add(p);
            }
        }

        // Determine iDempiere root: explicit --idempiere > matching scanTarget > auto-detect
        Path idempiereDir = explicitIdempiere != null
                ? (explicitIdempiere.isAbsolute() ? explicitIdempiere.normalize() : normWs.resolve(explicitIdempiere).normalize())
                : null;
        if (idempiereDir == null) {
            for (Path target : resolvedTargets) {
                if (isIdempiereDirectory(target)) {
                    idempiereDir = target;
                    break;
                }
            }
        }
        if (idempiereDir == null) {
            idempiereDir = detectIdempiereDirectory(normWs);
        }

        Path realIdempiere = idempiereDir != null && Files.exists(idempiereDir)
                ? idempiereDir.toRealPath()
                : null;

        Map<String, DiscoveredPlugin> byId = new LinkedHashMap<>();

        // 1. Explicit --plugin entries (highest precedence)
        if (explicitPlugins != null) {
            for (Path p : explicitPlugins) {
                Path abs = p.isAbsolute() ? p.normalize() : normWs.resolve(p).normalize();
                Optional<OsgiManifestReader.BundleMetadata> meta = manifestReader.read(abs);
                String bsn = meta.map(OsgiManifestReader.BundleMetadata::symbolicName)
                        .orElse(abs.getFileName().toString());
                boolean autoStart = meta.map(m -> !m.fragment()).orElse(true);
                byId.put(bsn, new DiscoveredPlugin(bsn, toRelativePath(normWs, abs), null, 5, autoStart));
            }
        }

        // 2. Explicit --p2 entries
        if (explicitP2Repos != null) {
            for (Path repo : explicitP2Repos) {
                Path abs = repo.isAbsolute() ? repo.normalize() : normWs.resolve(repo).normalize();
                addDiscoveredP2Repo(normWs, abs, null, byId);
            }
        }

        // 3. Determine which directories to scan for plugins
        List<Path> dirsToScan = new ArrayList<>();
        if (!resolvedTargets.isEmpty()) {
            dirsToScan.addAll(resolvedTargets);
        } else if (scanAll) {
            if (Files.isRegularFile(normWs.resolve("META-INF/MANIFEST.MF"))
                    && (realIdempiere == null || !normWs.toRealPath().equals(realIdempiere))) {
                dirsToScan.add(normWs);
            }
            try (Stream<Path> children = Files.list(normWs)) {
                children.filter(Files::isDirectory).sorted().forEach(dirsToScan::add);
            }
        } else if (Files.isRegularFile(normWs.resolve("META-INF/MANIFEST.MF"))
                && (realIdempiere == null || !normWs.toRealPath().equals(realIdempiere))) {
            // Safe default: if run directly inside a single plugin directory, include that plugin itself
            dirsToScan.add(normWs);
        }

        Set<Path> visitedRealDirs = new LinkedHashSet<>();
        if (realIdempiere != null) {
            visitedRealDirs.add(realIdempiere);
        }

        for (Path child : dirsToScan) {
            String dirName = child.getFileName().toString();
            if (excludes.contains(dirName) || dirName.startsWith(".")
                    || "target".equals(dirName) || "node_modules".equals(dirName)) {
                continue;
            }
            Path realChild;
            try {
                realChild = child.toRealPath();
            } catch (IOException e) {
                continue;
            }
            if (!visitedRealDirs.add(realChild)) {
                continue;
            }

            // Case A: child itself is a standalone OSGi plugin
            if (Files.isRegularFile(child.resolve("META-INF/MANIFEST.MF"))) {
                addLocalPluginIfEligible(normWs, child, excludes, byId);
                continue;
            }

            // Case B: multi-module repo (check for built p2 repo + plugin submodules)
            List<Path> subModules = new ArrayList<>();
            List<Path> p2Repos = new ArrayList<>();
            try (Stream<Path> subs = Files.list(child)) {
                for (Path sub : subs.filter(Files::isDirectory).sorted().toList()) {
                    String subName = sub.getFileName().toString();
                    if (subName.startsWith(".") || "target".equals(subName) || excludes.contains(subName)) {
                        continue;
                    }
                    Path p2Candidate = sub.resolve("target/repository");
                    if (Files.isDirectory(p2Candidate.resolve("plugins"))) {
                        p2Repos.add(p2Candidate);
                    } else if (Files.isRegularFile(sub.resolve("META-INF/MANIFEST.MF"))) {
                        subModules.add(sub);
                    }
                }
            } catch (IOException ignored) {
                continue;
            }

            Set<String> repoOwnedBsns = new LinkedHashSet<>();
            for (Path sub : subModules) {
                manifestReader.read(sub).ifPresent(m -> {
                    String bsn = m.symbolicName();
                    if (!excludes.contains(bsn) && !bsn.endsWith(".test") && !bsn.endsWith(".tests")) {
                        repoOwnedBsns.add(bsn);
                    }
                });
            }

            if (!p2Repos.isEmpty() && !repoOwnedBsns.isEmpty()) {
                for (Path p2Repo : p2Repos) {
                    addDiscoveredP2Repo(normWs, p2Repo, repoOwnedBsns, byId);
                }
            } else {
                for (Path sub : subModules) {
                    addLocalPluginIfEligible(normWs, sub, excludes, byId);
                }
            }
        }

        return new DiscoveryResult(idempiereDir, new ArrayList<>(byId.values()));
    }

    /**
     * Renders a clean, documented {@code idempiere.dev.yaml} from a {@link DiscoveryResult}.
     */
    public String renderDevYaml(
            Path workspaceDir,
            DiscoveryResult discovery,
            int jdwpPort,
            int osgiConsolePort
    ) {
        String idempiereRel = discovery.idempiereDir() != null
                ? toRelativePath(workspaceDir, discovery.idempiereDir())
                : "./idempiere";

        StringBuilder sb = new StringBuilder();
        sb.append("# Generated by idempiere-cli dev init\n");
        sb.append("runtime:\n");
        sb.append("  idempiere: ").append(idempiereRel).append('\n');
        sb.append("  profile: default\n");
        sb.append("  osgiConsoleHost: localhost\n");
        sb.append("  osgiConsolePort: ").append(osgiConsolePort).append('\n');
        sb.append("  debugTimeoutMs: 3600000\n");
        sb.append("  jdwp:\n");
        sb.append("    port: ").append(jdwpPort).append('\n');
        sb.append("    suspend: false\n");

        if (discovery.plugins().isEmpty()) {
            sb.append("\nplugins: []\n");
        } else {
            sb.append("\nplugins:\n");
            for (DiscoveredPlugin p : discovery.plugins()) {
                sb.append("  - id: ").append(p.id()).append('\n');
                if (p.source() != null) {
                    sb.append("    source: ").append(p.source()).append('\n');
                } else if (p.path() != null) {
                    sb.append("    path: ").append(p.path()).append('\n');
                }
                sb.append("    startLevel: ").append(p.startLevel()).append('\n');
                sb.append("    autoStart: ").append(p.autoStart()).append('\n');
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private Path detectIdempiereDirectory(Path workspaceDir) throws IOException {
        if (isIdempiereDirectory(workspaceDir)) {
            return workspaceDir;
        }
        // Check immediate children (prefer non-symlink directories first)
        try (Stream<Path> children = Files.list(workspaceDir)) {
            List<Path> dirs = children.filter(Files::isDirectory).sorted().toList();
            for (Path d : dirs) {
                if (!Files.isSymbolicLink(d) && isIdempiereDirectory(d)) {
                    return d;
                }
            }
            for (Path d : dirs) {
                if (isIdempiereDirectory(d)) {
                    return d;
                }
            }
        }
        // Check sibling directories under parent (e.g. when running inside a plugin folder)
        Path parent = workspaceDir.getParent();
        if (parent != null && Files.isDirectory(parent)) {
            try (Stream<Path> siblings = Files.list(parent)) {
                for (Path d : siblings.filter(Files::isDirectory).sorted().toList()) {
                    if (!Files.isSymbolicLink(d) && isIdempiereDirectory(d)) {
                        return d;
                    }
                }
            } catch (IOException ignored) {
                // ignore
            }
        }
        return null;
    }

    private boolean isIdempiereDirectory(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return false;
        }
        if (Files.isRegularFile(dir.resolve(BUNDLES_INFO_REL))) {
            return true;
        }
        return Files.isDirectory(dir.resolve("org.idempiere.p2"))
                && Files.isDirectory(dir.resolve("org.adempiere.base"));
    }

    private void addLocalPluginIfEligible(
            Path workspaceDir,
            Path pluginDir,
            Set<String> excludes,
            Map<String, DiscoveredPlugin> byId
    ) {
        manifestReader.read(pluginDir).ifPresent(meta -> {
            String bsn = meta.symbolicName();
            if (meta.sourceBundle() || excludes.contains(bsn)
                    || bsn.endsWith(".test") || bsn.endsWith(".tests")) {
                return;
            }
            byId.putIfAbsent(bsn, new DiscoveredPlugin(
                    bsn, toRelativePath(workspaceDir, pluginDir), null, 5, !meta.fragment()));
        });
    }

    private void addDiscoveredP2Repo(
            Path workspaceDir,
            Path p2RepoDir,
            Set<String> preferredBsns,
            Map<String, DiscoveredPlugin> byId
    ) {
        Path pluginsDir = Files.isDirectory(p2RepoDir.resolve("plugins"))
                ? p2RepoDir.resolve("plugins")
                : p2RepoDir;
        if (!Files.isDirectory(pluginsDir)) {
            return;
        }
        String relRepo = toRelativePath(workspaceDir, p2RepoDir);
        String sourceUri = "p2:file://" + relRepo;

        try (Stream<Path> stream = Files.list(pluginsDir)) {
            for (Path child : stream.sorted().toList()) {
                Optional<OsgiManifestReader.BundleMetadata> metaOpt = manifestReader.read(child);
                if (metaOpt.isEmpty()) {
                    continue;
                }
                OsgiManifestReader.BundleMetadata meta = metaOpt.get();
                if (meta.sourceBundle()) {
                    continue;
                }
                String bsn = meta.symbolicName();
                boolean matches = preferredBsns != null
                        ? preferredBsns.contains(bsn)
                        : (!bsn.startsWith("org.adempiere.") && !bsn.startsWith("org.eclipse.")
                                && !bsn.startsWith("org.apache.") && !bsn.startsWith("com.fasterxml.")
                                && !bsn.startsWith("com.google.") && !bsn.startsWith("org.glassfish.")
                                && !bsn.startsWith("jakarta.") && !bsn.startsWith("javax."));
                if (matches) {
                    byId.putIfAbsent(bsn, new DiscoveredPlugin(bsn, null, sourceUri, 5, !meta.fragment()));
                }
            }
        } catch (IOException ignored) {
            // ignore
        }
    }

    private static String toRelativePath(Path baseDir, Path target) {
        try {
            String rel = baseDir.toAbsolutePath().normalize()
                    .relativize(target.toAbsolutePath().normalize())
                    .toString().replace('\\', '/');
            if (rel.isEmpty()) {
                return ".";
            }
            return (rel.startsWith(".") || rel.startsWith("/")) ? rel : "./" + rel;
        } catch (IllegalArgumentException e) {
            return target.toAbsolutePath().normalize().toString();
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static Integer asInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        return Integer.parseInt(String.valueOf(value).trim());
    }

    private static Boolean asBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(value).trim());
    }
}
