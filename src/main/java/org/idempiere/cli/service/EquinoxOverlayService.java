package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Generates an ephemeral, non-mutating Equinox runtime overlay ({@code config.ini},
 * {@code bundles.info}, and {@code dev.properties}) and constructs the JVM launch command
 * for Eclipse-free development and debugging.
 */
@ApplicationScoped
public class EquinoxOverlayService {

    private static final String BUNDLES_INFO_REL = "configuration/org.eclipse.equinox.simpleconfigurator/bundles.info";
    private static final String CONFIG_INI_REL = "configuration/config.ini";

    private static final Set<String> CONSOLE_BUNDLES = Set.of(
            "org.eclipse.equinox.console",
            "org.apache.felix.gogo.runtime",
            "org.apache.felix.gogo.command",
            "org.apache.felix.gogo.shell"
    );

    @Inject
    DevConfigService devConfigService;

    @Inject
    OsgiManifestReader manifestReader;

    public record BundleInfoEntry(
            String symbolicName,
            String version,
            String location,
            int startLevel,
            boolean autoStart
    ) {
        public String toCsvLine() {
            return symbolicName + "," + version + "," + location + "," + startLevel + "," + autoStart;
        }
    }

    public record OverlayResult(
            Path overlayDir,
            Path configurationDir,
            Path bundlesInfoPath,
            Path configIniPath,
            Path devPropertiesPath,
            Path workspaceDir,
            int totalBundles,
            int mountedCoreBundleCount,
            List<String> mountedSourceBundles,
            List<String> addedP2Bundles,
            List<String> warnings
    ) {
    }

    /**
     * Generates the ephemeral Equinox overlay under {@code <overlayRoot>/.idp/runtime/<profile>/}.
     */
    public OverlayResult buildOverlay(DevConfig config, DevConfigService.ResolvedRuntime runtime) throws IOException {
        Path baseRoot = config.getConfigDir() != null ? config.getConfigDir() : Path.of(".").toAbsolutePath().normalize();
        Path overlayDir = baseRoot.resolve(".idp").resolve("runtime").resolve(config.getRuntime().getProfile());
        return buildOverlay(config, runtime, overlayDir);
    }

    /**
     * Generates the ephemeral Equinox overlay into an explicit directory.
     */
    public OverlayResult buildOverlay(
            DevConfig config,
            DevConfigService.ResolvedRuntime runtime,
            Path overlayDir
    ) throws IOException {
        Path normalizedOverlay = overlayDir.toAbsolutePath().normalize();
        Path configDir = normalizedOverlay.resolve("configuration");
        Path bundlesInfoOut = normalizedOverlay.resolve(BUNDLES_INFO_REL);
        Path configIniOut = normalizedOverlay.resolve(CONFIG_INI_REL);
        Path devPropertiesOut = normalizedOverlay.resolve("dev.properties");
        Path workspaceDir = normalizedOverlay.resolve("workspace");

        Files.createDirectories(bundlesInfoOut.getParent());
        Files.createDirectories(workspaceDir);

        List<String> warnings = new ArrayList<>();
        List<String> mountedSourceBundles = new ArrayList<>();
        List<String> addedP2Bundles = new ArrayList<>();

        // 1. Parse base bundles.info and rewrite relative paths to absolute file: URIs
        Map<String, List<BundleInfoEntry>> entriesByBsn = new LinkedHashMap<>();
        List<BundleInfoEntry> baseEntries = parseBundlesInfo(runtime.bundlesInfo());
        boolean enableConsole = config.getRuntime().getOsgiConsolePort() > 0;

        for (BundleInfoEntry entry : baseEntries) {
            String resolvedLocation = resolveBaseBundleLocation(entry.location(), runtime.productDir());
            boolean autoStart = entry.autoStart();
            if (enableConsole && CONSOLE_BUNDLES.contains(entry.symbolicName())) {
                autoStart = true;
            }
            BundleInfoEntry updated = new BundleInfoEntry(
                    entry.symbolicName(), entry.version(), resolvedLocation, entry.startLevel(), autoStart);
            entriesByBsn.computeIfAbsent(updated.symbolicName(), k -> new ArrayList<>()).add(updated);
        }

        // 2. Merge declared p2: plugin repositories
        for (DevConfig.PluginEntry plugin : config.getPlugins()) {
            if (!plugin.isP2Source()) {
                continue;
            }
            Path p2RepoDir = devConfigService.resolveP2RepositoryPath(config, plugin.getSource());
            if (p2RepoDir == null || !Files.isDirectory(p2RepoDir)) {
                throw new IOException("p2 repository directory not found for plugin '" + plugin.getId() + "': " + plugin.getSource());
            }
            Path p2PluginsDir = Files.isDirectory(p2RepoDir.resolve("plugins"))
                    ? p2RepoDir.resolve("plugins")
                    : p2RepoDir;

            boolean foundDeclared = false;
            List<OsgiManifestReader.BundleMetadata> repoBundles = scanBundlesDirectory(p2PluginsDir);
            for (OsgiManifestReader.BundleMetadata meta : repoBundles) {
                if (meta.sourceBundle()) {
                    continue;
                }
                boolean isDeclared = plugin.getId() != null && plugin.getId().equals(meta.symbolicName());
                if (isDeclared) {
                    foundDeclared = true;
                    boolean autoStart = !meta.fragment() && plugin.isAutoStart();
                    BundleInfoEntry entry = new BundleInfoEntry(
                            meta.symbolicName(),
                            meta.version(),
                            toEquinoxFileUri(meta.location(), meta.directory()),
                            plugin.getStartLevel(),
                            autoStart
                    );
                    entriesByBsn.put(meta.symbolicName(), new ArrayList<>(List.of(entry)));
                    addedP2Bundles.add(meta.symbolicName() + " (" + meta.version() + ")");
                } else if (!entriesByBsn.containsKey(meta.symbolicName())) {
                    // Net-new transitive bundle not already in base product
                    BundleInfoEntry entry = new BundleInfoEntry(
                            meta.symbolicName(),
                            meta.version(),
                            toEquinoxFileUri(meta.location(), meta.directory()),
                            4,
                            false
                    );
                    entriesByBsn.put(meta.symbolicName(), new ArrayList<>(List.of(entry)));
                    addedP2Bundles.add(meta.symbolicName() + " (" + meta.version() + ", transitive)");
                }
            }
            if (plugin.getId() != null && !plugin.getId().isBlank() && !foundDeclared) {
                warnings.add("Declared p2 plugin '" + plugin.getId() + "' was not found in " + p2PluginsDir);
            }
        }

        // 3. Auto-mount local core source modules over base product JARs (Eclipse PDE parity)
        Map<String, String> devProperties = new LinkedHashMap<>();
        int mountedCoreBundleCount = 0;
        List<Path> coreRuntimeModules = devConfigService.discoverCoreRuntimeModules(runtime);
        for (Path coreModuleDir : coreRuntimeModules) {
            Optional<OsgiManifestReader.BundleMetadata> metaOpt = manifestReader.read(coreModuleDir);
            if (metaOpt.isEmpty()) {
                continue;
            }
            OsgiManifestReader.BundleMetadata meta = metaOpt.get();
            List<BundleInfoEntry> existing = entriesByBsn.get(meta.symbolicName());
            if (existing == null || existing.isEmpty()) {
                continue;
            }
            int startLevel = existing.get(0).startLevel();
            boolean autoStart = !meta.fragment() && existing.get(0).autoStart();

            BundleInfoEntry overrideEntry = new BundleInfoEntry(
                    meta.symbolicName(),
                    meta.version(),
                    toEquinoxFileUri(coreModuleDir, true),
                    startLevel,
                    autoStart
            );
            entriesByBsn.put(meta.symbolicName(), new ArrayList<>(List.of(overrideEntry)));
            String devEntry = resolveDevClassPathEntry(coreModuleDir, null, meta, warnings);
            devProperties.put(meta.symbolicName(), devEntry);
            mountedCoreBundleCount++;
        }

        // 4. Merge declared local path: plugins
        for (DevConfig.PluginEntry plugin : config.getPlugins()) {
            if (!plugin.isLocalPath()) {
                continue;
            }
            Path pluginDir = config.resolvePath(plugin.getPath());
            if (pluginDir == null || !Files.isDirectory(pluginDir)) {
                throw new IOException("Local plugin directory does not exist: " + plugin.getPath());
            }
            OsgiManifestReader.BundleMetadata meta = manifestReader.read(pluginDir)
                    .orElseThrow(() -> new IOException("Valid META-INF/MANIFEST.MF not found in " + pluginDir));

            if (plugin.getId() != null && !plugin.getId().isBlank() && !plugin.getId().equals(meta.symbolicName())) {
                warnings.add("Plugin id '" + plugin.getId() + "' differs from Bundle-SymbolicName '"
                        + meta.symbolicName() + "'; using manifest BSN.");
            }
            boolean autoStart = !meta.fragment() && plugin.isAutoStart();
            BundleInfoEntry entry = new BundleInfoEntry(
                    meta.symbolicName(),
                    meta.version(),
                    toEquinoxFileUri(pluginDir, true),
                    plugin.getStartLevel(),
                    autoStart
            );
            entriesByBsn.put(meta.symbolicName(), new ArrayList<>(List.of(entry)));
            String devEntry = resolveDevClassPathEntry(pluginDir, plugin.getOutputDir(), meta, warnings);
            devProperties.put(meta.symbolicName(), devEntry);
            mountedSourceBundles.add(meta.symbolicName() + " -> " + pluginDir);
        }

        // 5. Write overlay bundles.info
        StringBuilder bi = new StringBuilder();
        bi.append("#encoding=UTF-8\n");
        bi.append("#version=1\n");
        int totalCount = 0;
        for (List<BundleInfoEntry> list : entriesByBsn.values()) {
            for (BundleInfoEntry entry : list) {
                bi.append(entry.toCsvLine()).append('\n');
                totalCount++;
            }
        }
        Files.writeString(bundlesInfoOut, bi.toString(), StandardCharsets.UTF_8);

        // 6. Write dev.properties
        StringBuilder dp = new StringBuilder();
        dp.append("# Generated by idempiere-cli EquinoxOverlayService\n");
        dp.append("@ignoredot@=true\n");
        for (Map.Entry<String, String> e : devProperties.entrySet()) {
            dp.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        Files.writeString(devPropertiesOut, dp.toString(), StandardCharsets.UTF_8);

        // 7. Clone and rewrite config.ini
        writeOverlayConfigIni(runtime, configIniOut, bundlesInfoOut, workspaceDir);

        return new OverlayResult(
                normalizedOverlay,
                configDir,
                bundlesInfoOut,
                configIniOut,
                devPropertiesOut,
                workspaceDir,
                totalCount,
                mountedCoreBundleCount,
                mountedSourceBundles,
                addedP2Bundles,
                warnings
        );
    }

    /**
     * Constructs the full Java 17 command line to launch Equinox with the generated overlay.
     */
    public List<String> buildLaunchCommand(
            DevConfig config,
            DevConfigService.ResolvedRuntime runtime,
            OverlayResult overlay,
            boolean debug,
            boolean suspend,
            int debugPort,
            boolean clean
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add(resolveJavaExecutable());

        // JDWP
        if (debug) {
            String suspendFlag = suspend ? "y" : "n";
            cmd.add("-agentlib:jdwp=transport=dt_socket,server=y,suspend=" + suspendFlag + ",address=*:" + debugPort);
        }

        // Standard JDK 17 module opens/exports required by iDempiere (from idempiere.ini / idempiere-server.sh)
        cmd.add("--add-modules=java.se");
        cmd.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
        cmd.add("--add-opens=java.base/java.nio=ALL-UNNAMED");
        cmd.add("--add-opens=java.base/sun.nio.ch=ALL-UNNAMED");
        cmd.add("--add-opens=java.management/sun.management=ALL-UNNAMED");
        cmd.add("--add-opens=jdk.management/com.sun.management.internal=ALL-UNNAMED");
        cmd.add("--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED");
        cmd.add("--add-exports=java.desktop/sun.awt=ALL-UNNAMED");
        cmd.add("--add-exports=java.sql.rowset/com.sun.rowset=ALL-UNNAMED");
        cmd.add("--add-exports=java.naming/com.sun.jndi.ldap=ALL-UNNAMED");

        // Core Equinox & Jetty properties
        Path jettyHome = Files.isDirectory(runtime.workDir().resolve("jettyhome"))
                ? runtime.workDir().resolve("jettyhome")
                : runtime.productDir().resolve("jettyhome");

        cmd.add("-Declipse.product=org.adempiere.server.product");
        cmd.add("-Dosgi.noShutdown=true");
        cmd.add("-Dosgi.framework.activeThreadType=normal");
        cmd.add("-Dorg.osgi.framework.bootdelegation=sun.security.ssl");
        cmd.add("-Dosgi.compatibility.bootdelegation=true");
        cmd.add("-Djetty.home=" + jettyHome.toAbsolutePath());
        cmd.add("-Djetty.base=" + jettyHome.toAbsolutePath());
        cmd.add("-Djetty.etc.config.urls=etc/jetty-bytebufferpool.xml,etc/jetty-threadpool.xml,etc/jetty.xml,"
                + "etc/jetty-http.xml,etc/jetty-deploy.xml,etc/jetty-ssl-context.xml,etc/jetty-ssl.xml,"
                + "etc/jetty-https.xml,etc/jetty-http-forwarded.xml");
        cmd.add("-Dorg.apache.cxf.osgi.http.transport.disable=true");
        cmd.add("-Dmail.mime.encodefilename=true");
        cmd.add("-Dmail.mime.decodefilename=true");
        cmd.add("-Dmail.mime.encodeparameters=true");
        cmd.add("-Dmail.mime.decodeparameters=true");

        Path hazelcast = runtime.workDir().resolve("hazelcast.xml");
        if (Files.isRegularFile(hazelcast)) {
            cmd.add("-Dhazelcast.config=" + hazelcast.toAbsolutePath());
        }
        Path julStartup = runtime.productDir().resolve("jul-startup.properties");
        if (Files.isRegularFile(julStartup)) {
            cmd.add("-Djava.util.logging.config.file=" + julStartup.toAbsolutePath());
        }

        // OSGi console
        int consolePort = config.getRuntime().getOsgiConsolePort();
        if (consolePort > 0) {
            cmd.add("-Dosgi.console=" + config.getRuntime().getOsgiConsoleHost() + ":" + consolePort);
        }

        // Stretch Jetty idle timeouts in debug mode so breakpoint pauses do not drop connections
        if (debug) {
            int timeoutMs = config.getRuntime().getDebugTimeoutMs();
            cmd.add("-Djetty.http.idleTimeout=" + timeoutMs);
            cmd.add("-Djetty.ssl.idleTimeout=" + timeoutMs);
            cmd.add("-Djetty.threadPool.idleTimeout=" + timeoutMs);
        }

        // User-defined extra VM args
        for (String vmArg : config.getRuntime().getVmArgs()) {
            cmd.add(vmArg);
        }

        // Equinox launcher invocation
        cmd.add("-jar");
        cmd.add(runtime.launcherJar().toAbsolutePath().toString());
        cmd.add("-application");
        cmd.add("org.adempiere.server.application");
        cmd.add("-configuration");
        cmd.add(overlay.configurationDir().toAbsolutePath().toString());
        cmd.add("-data");
        cmd.add(overlay.workspaceDir().toAbsolutePath().toString());
        cmd.add("-dev");
        cmd.add(overlay.devPropertiesPath().toAbsolutePath().toUri().toString());
        cmd.add("-consoleLog");
        if (clean) {
            cmd.add("-clean");
        }

        return cmd;
    }

    /**
     * Parses a standard Equinox {@code bundles.info} CSV file.
     */
    public List<BundleInfoEntry> parseBundlesInfo(Path bundlesInfoPath) throws IOException {
        List<BundleInfoEntry> result = new ArrayList<>();
        for (String rawLine : Files.readAllLines(bundlesInfoPath, StandardCharsets.UTF_8)) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] parts = line.split(",", 5);
            if (parts.length < 5) {
                continue;
            }
            int startLevel = Integer.parseInt(parts[3].trim());
            boolean autoStart = Boolean.parseBoolean(parts[4].trim());
            result.add(new BundleInfoEntry(parts[0].trim(), parts[1].trim(), parts[2].trim(), startLevel, autoStart));
        }
        return result;
    }

    public List<OsgiManifestReader.BundleMetadata> scanBundlesDirectory(Path dir) throws IOException {
        List<OsgiManifestReader.BundleMetadata> result = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return result;
        }
        List<Path> children;
        try (Stream<Path> stream = Files.list(dir)) {
            children = stream.sorted().toList();
        }
        for (Path child : children) {
            manifestReader.read(child).ifPresent(result::add);
        }
        return result;
    }

    private void writeOverlayConfigIni(
            DevConfigService.ResolvedRuntime runtime,
            Path configIniOut,
            Path bundlesInfoOut,
            Path workspaceDir
    ) throws IOException {
        Path pluginsDir = runtime.productDir().resolve("plugins").toAbsolutePath().normalize();
        List<String> sourceLines = Files.readAllLines(runtime.configIni(), StandardCharsets.UTF_8);
        List<String> outLines = new ArrayList<>();
        outLines.add("# Ephemeral Equinox overlay config.ini generated by idempiere-cli");

        boolean wroteConfigUrl = false;
        boolean wroteCheckConfig = false;

        for (String line : sourceLines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("org.eclipse.equinox.simpleconfigurator.configUrl=")) {
                outLines.add("org.eclipse.equinox.simpleconfigurator.configUrl="
                        + escapePropValue(bundlesInfoOut.toAbsolutePath().toUri().toString()));
                wroteConfigUrl = true;
            } else if (trimmed.startsWith("osgi.framework=")) {
                String value = unescapePropValue(trimmed.substring("osgi.framework=".length()));
                String rewritten = rewritePluginReference(value, runtime.productDir(), pluginsDir, false);
                outLines.add("osgi.framework=" + escapePropValue(rewritten));
            } else if (trimmed.startsWith("osgi.bundles=")) {
                String value = unescapePropValue(trimmed.substring("osgi.bundles=".length()));
                outLines.add("osgi.bundles=" + escapePropValue(rewriteCommaSeparatedRefs(value, runtime.productDir(), pluginsDir)));
            } else if (trimmed.startsWith("osgi.framework.extensions=")) {
                String value = unescapePropValue(trimmed.substring("osgi.framework.extensions=".length()));
                outLines.add("osgi.framework.extensions=" + escapePropValue(rewriteCommaSeparatedRefs(value, runtime.productDir(), pluginsDir)));
            } else if (trimmed.startsWith("osgi.instance.area.default=")) {
                outLines.add("osgi.instance.area.default=" + escapePropValue(workspaceDir.toAbsolutePath().toString()));
            } else if (trimmed.startsWith("eclipse.p2.data.area=")) {
                Path p2Data = runtime.productDir().resolve("p2").toAbsolutePath().normalize();
                outLines.add("eclipse.p2.data.area=" + escapePropValue(p2Data.toUri().toString()));
            } else if (trimmed.startsWith("osgi.checkConfiguration=")) {
                outLines.add("osgi.checkConfiguration=true");
                wroteCheckConfig = true;
            } else {
                outLines.add(line);
            }
        }

        if (!wroteConfigUrl) {
            outLines.add("org.eclipse.equinox.simpleconfigurator.configUrl="
                    + escapePropValue(bundlesInfoOut.toAbsolutePath().toUri().toString()));
        }
        if (!wroteCheckConfig) {
            outLines.add("osgi.checkConfiguration=true");
        }
        outLines.add("osgi.install.area=" + escapePropValue(runtime.productDir().toAbsolutePath().toUri().toString()));

        Files.writeString(configIniOut, String.join("\n", outLines) + "\n", StandardCharsets.UTF_8);
    }

    private String rewriteCommaSeparatedRefs(String value, Path productDir, Path pluginsDir) {
        String[] tokens = value.split(",");
        List<String> rewritten = new ArrayList<>();
        for (String token : tokens) {
            rewritten.add(rewritePluginReference(token.trim(), productDir, pluginsDir, true));
        }
        return String.join(",", rewritten);
    }

    private String rewritePluginReference(String ref, Path productDir, Path pluginsDir, boolean preserveReferencePrefix) {
        if (ref.isEmpty()) {
            return ref;
        }
        // Preserve @startLevel:start suffix if present
        String suffix = "";
        int atIdx = ref.lastIndexOf('@');
        String core = ref;
        if (atIdx > 0) {
            suffix = ref.substring(atIdx);
            core = ref.substring(0, atIdx);
        }

        boolean hadReference = core.startsWith("reference:");
        if (hadReference) {
            core = core.substring("reference:".length());
        }
        if (core.startsWith("file:")) {
            core = core.substring("file:".length());
        }

        Path resolved;
        if (core.startsWith("/")) {
            resolved = Path.of(core).normalize();
        } else if (core.startsWith("plugins/")) {
            resolved = productDir.resolve(core).normalize();
        } else {
            resolved = pluginsDir.resolve(core).normalize();
        }

        String uri = toEquinoxFileUri(resolved, Files.isDirectory(resolved));
        return ((hadReference && preserveReferencePrefix) ? "reference:" : "") + uri + suffix;
    }

    private String resolveBaseBundleLocation(String rawLocation, Path productDir) {
        if (rawLocation.startsWith("file:") || rawLocation.startsWith("reference:")) {
            return rawLocation;
        }
        boolean trailingSlash = rawLocation.endsWith("/");
        Path resolved = productDir.resolve(rawLocation).toAbsolutePath().normalize();
        return toEquinoxFileUri(resolved, trailingSlash || Files.isDirectory(resolved));
    }

    private String resolveDevClassPathEntry(
            Path pluginDir,
            String explicitOutputDir,
            OsgiManifestReader.BundleMetadata meta,
            List<String> warnings
    ) {
        Set<String> cpEntries = new LinkedHashSet<>();

        String outputDir = explicitOutputDir;
        if (outputDir == null || outputDir.isBlank()) {
            if (Files.isDirectory(pluginDir.resolve("target/classes"))) {
                outputDir = "target/classes";
            } else if (Files.isDirectory(pluginDir.resolve("bin"))) {
                outputDir = "bin";
            } else {
                outputDir = "target/classes";
                warnings.add("Compiled classes directory not found for '" + meta.symbolicName()
                        + "' (expected " + pluginDir.resolve("target/classes")
                        + "). Run with --build or compile the module first.");
            }
        }
        cpEntries.add(outputDir);

        // Preserve non-dot Bundle-ClassPath JARs (e.g. lib/java-jwt.jar in idempiere-rest)
        for (String bcp : meta.bundleClassPath()) {
            if (!".".equals(bcp) && !bcp.isBlank()) {
                cpEntries.add(bcp);
            }
        }
        return String.join(",", cpEntries);
    }

    public static String toEquinoxFileUri(Path path, boolean isDirectory) {
        String uri = path.toAbsolutePath().normalize().toUri().toString();
        if (isDirectory && !uri.endsWith("/")) {
            uri += "/";
        }
        return uri;
    }

    private static String resolveJavaExecutable() {
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome == null || javaHome.isBlank()) {
            javaHome = System.getProperty("java.home");
        }
        if (javaHome != null && !javaHome.isBlank()) {
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
            Path javaBin = Path.of(javaHome, "bin", isWindows ? "java.exe" : "java");
            if (Files.isExecutable(javaBin)) {
                return javaBin.toString();
            }
        }
        return "java";
    }

    private static String escapePropValue(String value) {
        return value.replace("\\", "\\\\").replace(":", "\\:");
    }

    private static String unescapePropValue(String value) {
        return value.replace("\\:", ":").replace("\\\\", "\\");
    }
}
