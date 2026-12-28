package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.BundleBuildService;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.OsgiConsoleClient;
import org.idempiere.cli.service.OsgiManifestReader;
import org.idempiere.cli.service.WatchStateService;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Inspects OSGi bundle health or compiles and reloads a target bundle in a running Equinox dev JVM
 * via the OSGi telnet console ({@code update} + {@code refresh} + {@code diag}).
 */
@Command(
        name = "reload",
        description = "Compile and reload an OSGi bundle in a running iDempiere dev server, or check bundle status",
        mixinStandardHelpOptions = true
)
public class ReloadCommand implements Callable<Integer> {

    @Parameters(index = "0", arity = "0..1", description = "Bundle Symbolic Name to reload (omit with --status)")
    String bundleSymbolicName;

    @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
    Path configPath;

    @Option(names = {"--build"}, description = "Compile the target bundle before reloading")
    boolean build;

    @Option(names = {"--status"}, description = "List status of declared plugins and diagnose any INSTALLED bundles")
    boolean statusOnly;

    @Option(names = {"--host"}, description = "OSGi console host (overrides config)")
    String host;

    @Option(names = {"--port"}, description = "OSGi console port (overrides config)")
    Integer port;

    @Inject
    DevConfigService devConfigService;

    @Inject
    OsgiConsoleClient osgiConsoleClient;

    @Inject
    OsgiManifestReader manifestReader;

    @Inject
    BundleBuildService bundleBuildService;

    @Inject
    WatchStateService watchStateService;

    @Override
    public Integer call() {
        try {
            DevConfig config = null;
            DevConfigService.ResolvedRuntime runtime = null;
            Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
            if (found.isPresent()) {
                config = devConfigService.load(found.get());
                runtime = devConfigService.resolveRuntime(config);
            }

            String effectiveHost = host != null
                    ? host
                    : (config != null ? config.getRuntime().getOsgiConsoleHost() : "localhost");
            int effectivePort = port != null
                    ? port
                    : (config != null ? config.getRuntime().getOsgiConsolePort() : 12612);

            if (statusOnly || bundleSymbolicName == null || bundleSymbolicName.isBlank()) {
                return runStatusCheck(config, effectiveHost, effectivePort);
            }

            // Optional targeted compile before OSGi update/refresh
            if (build) {
                if (config == null || runtime == null) {
                    System.err.println("Error: --build requires idempiere.dev.yaml to locate bundle sources.");
                    return ExitCodes.STATE_ERROR;
                }
                if (!compileBundle(config, runtime, bundleSymbolicName)) {
                    System.err.println("Error: Compilation failed for " + bundleSymbolicName);
                    return ExitCodes.IO_ERROR;
                }
            }

            if (!osgiConsoleClient.isReachable(effectiveHost, effectivePort)) {
                System.err.println("Error: OSGi console not reachable at " + effectiveHost + ":" + effectivePort);
                return ExitCodes.IO_ERROR;
            }

            List<OsgiConsoleClient.BundleStatus> matches = osgiConsoleClient
                    .listBundles(effectiveHost, effectivePort, bundleSymbolicName)
                    .stream()
                    .filter(b -> b.name().equals(bundleSymbolicName) || b.name().startsWith(bundleSymbolicName + "_"))
                    .toList();

            if (matches.isEmpty()) {
                System.err.println("Error: Bundle '" + bundleSymbolicName + "' is not installed in Equinox.");
                return ExitCodes.STATE_ERROR;
            }

            OsgiConsoleClient.BundleStatus target = matches.get(0);
            boolean wasActive = "ACTIVE".equalsIgnoreCase(target.state());
            System.out.println("Reloading " + target.name() + " (id=" + target.id() + ")...");
            String output = osgiConsoleClient.updateAndRefresh(effectiveHost, effectivePort, target.id(), wasActive, true);
            if (!output.isBlank()) {
                System.out.println(output);
            }

            List<OsgiConsoleClient.BundleStatus> after = osgiConsoleClient
                    .listBundles(effectiveHost, effectivePort, bundleSymbolicName)
                    .stream()
                    .filter(b -> b.id() == target.id())
                    .toList();
            if (!after.isEmpty()) {
                OsgiConsoleClient.BundleStatus current = after.get(0);
                System.out.println("Current state: [" + current.state() + "] " + current.name());
                if (current.isInstalledOnly()) {
                    return ExitCodes.VALIDATION_ERROR;
                }
            }
            return ExitCodes.SUCCESS;
        } catch (Exception e) {
            System.err.println("Error reloading bundle: " + e.getMessage());
            return ExitCodes.IO_ERROR;
        }
    }

    private int runStatusCheck(DevConfig config, String host, int port) throws Exception {
        boolean watchHasFailure = false;
        Optional<WatchStateService.WatchStatus> watchStatusOpt =
                config != null ? watchStateService.readActiveStatus(config) : Optional.empty();
        if (watchStatusOpt.isPresent()) {
            WatchStateService.WatchStatus ws = watchStatusOpt.get();
            System.out.println("Dev Watcher: ACTIVE (pid=" + ws.pid()
                    + ", auto-compile + OSGi reload enabled; do NOT run manual ./mvnw)");
            for (var entry : ws.bundles().entrySet()) {
                WatchStateService.BundleBuildState bs = entry.getValue();
                System.out.println("  [" + bs.status() + "] " + entry.getKey()
                        + (bs.message() != null && !bs.message().isBlank() ? " — " + bs.message() : ""));
            }
            watchHasFailure = ws.hasFailedBuild();
            System.out.println();
        } else {
            System.out.println("Dev Watcher: inactive");
        }

        if (!osgiConsoleClient.isReachable(host, port)) {
            System.err.println("Error: OSGi console not reachable at " + host + ":" + port);
            return ExitCodes.IO_ERROR;
        }
        List<OsgiConsoleClient.BundleStatus> all = osgiConsoleClient.listBundles(host, port, null);
        long active = all.stream().filter(b -> "ACTIVE".equalsIgnoreCase(b.state())).count();
        long resolved = all.stream().filter(b -> "RESOLVED".equalsIgnoreCase(b.state())).count();
        List<OsgiConsoleClient.BundleStatus> installed = all.stream()
                .filter(OsgiConsoleClient.BundleStatus::isInstalledOnly)
                .toList();

        System.out.println("OSGi Runtime Status (" + host + ":" + port + ")");
        System.out.println("  Total: " + all.size() + " | ACTIVE: " + active
                + " | RESOLVED: " + resolved + " | INSTALLED: " + installed.size());

        if (!installed.isEmpty()) {
            System.out.println("\nUnresolved (INSTALLED) bundles:");
            for (OsgiConsoleClient.BundleStatus bad : installed) {
                System.out.println("  - [" + bad.id() + "] " + bad.name());
                String diag = osgiConsoleClient.diagnose(host, port, bad.id());
                if (!diag.isBlank()) {
                    System.out.println("    " + diag.replace("\n", "\n    "));
                }
            }
            return ExitCodes.VALIDATION_ERROR;
        }
        return watchHasFailure ? ExitCodes.VALIDATION_ERROR : ExitCodes.SUCCESS;
    }

    private boolean compileBundle(DevConfig config, DevConfigService.ResolvedRuntime runtime, String bsn) {
        // Check local plugins
        for (DevConfig.PluginEntry plugin : config.getPlugins()) {
            if (!plugin.isLocalPath()) {
                continue;
            }
            Path dir = config.resolvePath(plugin.getPath());
            Optional<OsgiManifestReader.BundleMetadata> meta = manifestReader.read(dir);
            String resolvedBsn = meta.map(OsgiManifestReader.BundleMetadata::symbolicName).orElse(plugin.getId());
            if (bsn.equals(resolvedBsn) || bsn.equals(plugin.getId())) {
                if (watchStateService.isFreshlyBuiltByWatch(config, resolvedBsn, dir)) {
                    System.out.println("Skipping redundant Maven compile for " + resolvedBsn
                            + " (already compiled by active dev --watch).");
                    return true;
                }
                return bundleBuildService.buildExternalPlugin(dir, runtime.idempiereRoot());
            }
        }
        // Check core module inside idempiereRoot
        Path coreCandidate = runtime.idempiereRoot().resolve(bsn);
        if (manifestReader.read(coreCandidate).isPresent()) {
            if (watchStateService.isFreshlyBuiltByWatch(config, bsn, coreCandidate)) {
                System.out.println("Skipping redundant Maven compile for " + bsn
                        + " (already compiled by active dev --watch).");
                return true;
            }
            return bundleBuildService.buildCoreModules(runtime.idempiereRoot(), List.of(coreCandidate));
        }
        System.err.println("Warning: Could not find local source directory for '" + bsn + "'; skipping build.");
        return true;
    }
}
