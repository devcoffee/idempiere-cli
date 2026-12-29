package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.model.SetupConfig;
import org.idempiere.cli.service.BundleBuildService;
import org.idempiere.cli.service.BundleWatchService;
import org.idempiere.cli.service.DatabaseManager;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.DevRuntimeStateService;
import org.idempiere.cli.service.EquinoxOverlayService;
import org.idempiere.cli.service.IdeSyncService;
import org.idempiere.cli.service.OsgiConsoleClient;
import org.idempiere.cli.service.OsgiManifestReader;
import org.idempiere.cli.service.SourceManager;
import org.idempiere.cli.service.WatchStateService;
import org.idempiere.cli.util.CliDefaults;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.Closeable;
import java.io.Console;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Boots iDempiere Equinox directly from an ephemeral, non-mutating overlay defined in
 * {@code idempiere.dev.yaml}, decoupling runtime execution from Eclipse PDE.
 */
@Command(
        name = "dev",
        description = "Launch iDempiere Equinox from an ephemeral multi-plugin overlay (no Eclipse PDE required)",
        mixinStandardHelpOptions = true,
        subcommands = {
                DevCommand.StatusSubcommand.class,
                DevCommand.StopSubcommand.class,
                DevCommand.RestartSubcommand.class,
                DevCommand.CloneSubcommand.class,
                DevCommand.BuildSubcommand.class,
                DevCommand.SetupSubcommand.class,
                DevCommand.InitSubcommand.class
        }
)
public class DevCommand implements Callable<Integer> {

    @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
    Path configPath;

    @Option(names = {"--debug"}, description = "Enable JDWP remote debugging and stretched Jetty timeouts")
    boolean debug;

    @Option(names = {"--suspend"}, description = "Suspend JVM until debugger attaches (implies --debug)")
    boolean suspend;

    @Option(names = {"--debug-port"}, description = "Override JDWP debug port (default from config or 5005)")
    Integer debugPort;

    @Option(names = {"--build"}, description = "Compile modified core modules and local path: plugins before booting")
    boolean build;

    @Option(names = {"--clean"}, description = "Pass -clean to Equinox to reset OSGi cached state")
    boolean clean;

    @Option(names = {"--dry-run"}, description = "Generate overlay and print launch command without starting Equinox")
    boolean dryRun;

    @Option(names = {"--no-diag"}, description = "Skip automated post-boot OSGi diag check")
    boolean noDiag;

    @Option(names = {"--watch"}, description = "Watch local core modules and source plugins, auto-compiling and reloading on edits")
    boolean watch;

    @Option(names = {"-d", "--daemon"}, description = "Run the dev server in the background (logs to .idp/runtime/<profile>/server.log)")
    boolean daemon;

    @Option(names = {"--log-file"}, description = "Custom log file path when running with --daemon")
    Path logFile;

    @Inject
    DevConfigService devConfigService;

    @Inject
    EquinoxOverlayService overlayService;

    @Inject
    OsgiConsoleClient osgiConsoleClient;

    @Inject
    OsgiManifestReader manifestReader;

    @Inject
    BundleBuildService bundleBuildService;

    @Inject
    BundleWatchService bundleWatchService;

    @Inject
    DevRuntimeStateService runtimeStateService;

    @Inject
    WatchStateService watchStateService;

    public record LaunchOptions(
            boolean debug,
            boolean suspend,
            Integer debugPort,
            boolean build,
            boolean clean,
            boolean dryRun,
            boolean noDiag,
            boolean watch,
            boolean daemon,
            Path logFile
    ) {
    }

    @Override
    public Integer call() {
        LaunchOptions opts = new LaunchOptions(
                debug, suspend, debugPort, build, clean, dryRun, noDiag, watch, daemon, logFile);
        return executeLaunch(configPath, opts);
    }

    Integer executeLaunch(Path explicitConfigPath, LaunchOptions opts) {
        try {
            Optional<Path> found = devConfigService.findConfigFile(explicitConfigPath, Path.of("."));
            if (found.isEmpty()) {
                System.err.println("Error: Could not find idempiere.dev.yaml"
                        + (explicitConfigPath != null ? " at " + explicitConfigPath : " in current or parent directories."));
                return ExitCodes.STATE_ERROR;
            }

            DevConfig config = devConfigService.load(found.get());
            DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(config);

            if (!opts.dryRun()) {
                Optional<DevRuntimeStateService.ServerState> existing = runtimeStateService.readActive(config);
                if (existing.isPresent()) {
                    DevRuntimeStateService.ServerState s = existing.get();
                    System.err.println("Error: iDempiere dev server is already running (pid=" + s.pid()
                            + ", console=" + s.consoleHost() + ":" + s.consolePort() + ").");
                    System.err.println("  Use 'idp dev status', 'idp dev stop', or 'idp dev restart'.");
                    return ExitCodes.STATE_ERROR;
                }
            }

            boolean effectiveDebug = opts.debug() || opts.suspend();
            boolean effectiveSuspend = opts.suspend() || (effectiveDebug && config.getRuntime().getJdwp().isSuspend());
            int effectivePort = opts.debugPort() != null ? opts.debugPort() : config.getRuntime().getJdwp().getPort();

            // Background (--daemon) mode spawns a detached supervisor process so --watch and post-boot diag continue working
            if (opts.daemon() && !opts.dryRun()) {
                return launchDaemonSupervisor(config, found.get(), opts, effectiveDebug, effectiveSuspend, effectivePort);
            }

            // Optional pre-boot compilation (dirty/stale core modules + local path: plugins)
            if (opts.build()) {
                List<Path> coreToBuild = devConfigService.detectCoreModulesNeedingBuild(runtime);
                if (!coreToBuild.isEmpty()) {
                    if (!bundleBuildService.buildCoreModules(runtime.idempiereRoot(), coreToBuild)) {
                        System.err.println("Error: Failed to compile modified/stale core module(s).");
                        return ExitCodes.IO_ERROR;
                    }
                } else {
                    System.out.println("Core modules up to date (all target/classes match sources; use 'idp dev build' for a full mvnw verify).");
                }
                for (DevConfig.PluginEntry plugin : config.getPlugins()) {
                    if (plugin.isLocalPath()) {
                        Path pluginDir = config.resolvePath(plugin.getPath());
                        if (!bundleBuildService.buildExternalPlugin(pluginDir, runtime.idempiereRoot())) {
                            System.err.println("Error: Failed to compile plugin " + plugin.getId());
                            return ExitCodes.IO_ERROR;
                        }
                    }
                }
            }

            EquinoxOverlayService.OverlayResult overlay = overlayService.buildOverlay(config, runtime);
            List<String> command = overlayService.buildLaunchCommand(
                    config, runtime, overlay, effectiveDebug, effectiveSuspend, effectivePort, opts.clean());

            printBanner(config, runtime, overlay, effectiveDebug, effectiveSuspend, effectivePort);

            if (opts.dryRun()) {
                if (opts.daemon()) {
                    Path effectiveLog = opts.logFile() != null
                            ? opts.logFile().toAbsolutePath().normalize()
                            : runtimeStateService.defaultLogFilePath(config);
                    System.out.println("Dry-run daemon log file: " + effectiveLog);
                }
                System.out.println("Dry-run launch command:");
                System.out.println("  " + String.join(" ", command));
                return ExitCodes.SUCCESS;
            }

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(runtime.workDir().toFile());
            pb.inheritIO();
            if (!config.getEnv().isEmpty()) {
                pb.environment().putAll(config.getEnv());
            }

            Process process = pb.start();
            long equinoxPid = process.pid();
            int consolePort = config.getRuntime().getOsgiConsolePort();
            String consoleHost = config.getRuntime().getOsgiConsoleHost();
            String activeLogFile = opts.logFile() != null ? opts.logFile().toAbsolutePath().normalize().toString() : "";
            boolean runningAsDaemonChild = !activeLogFile.isBlank();

            runtimeStateService.writeActive(config, new DevRuntimeStateService.ServerState(
                    equinoxPid,
                    ProcessHandle.current().pid(),
                    config.getRuntime().getProfile(),
                    Instant.now().toString(),
                    consoleHost,
                    consolePort,
                    effectiveDebug,
                    effectiveSuspend,
                    effectivePort,
                    opts.watch(),
                    opts.clean(),
                    opts.noDiag(),
                    runningAsDaemonChild,
                    activeLogFile
            ));

            Thread shutdownHook = new Thread(() -> {
                if (process.isAlive()) {
                    process.destroy();
                }
                runtimeStateService.clearIfMatches(config, equinoxPid);
                watchStateService.clear(config);
            }, "idempiere-dev-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdownHook);

            // Automated post-boot OSGi diag check
            if (!opts.noDiag() && consolePort > 0) {
                Set<String> expectedBsns = collectExpectedBsns(config, runtime);
                Thread diagThread = new Thread(
                        () -> runPostBootDiag(consoleHost, consolePort, expectedBsns, process),
                        "idempiere-osgi-diag");
                diagThread.setDaemon(true);
                diagThread.start();
            }

            Closeable watcher = null;
            if (opts.watch()) {
                watcher = bundleWatchService.startWatching(config, runtime, consoleHost, consolePort, process);
            }

            int exitCode;
            try {
                exitCode = process.waitFor();
            } finally {
                if (watcher != null) {
                    watcher.close();
                }
                runtimeStateService.clearIfMatches(config, equinoxPid);
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignored) {
                    // JVM already shutting down
                }
            }
            return exitCode == 0 ? ExitCodes.SUCCESS : ExitCodes.IO_ERROR;
        } catch (IllegalArgumentException e) {
            System.err.println("Configuration error: " + e.getMessage());
            return ExitCodes.VALIDATION_ERROR;
        } catch (Exception e) {
            System.err.println("Error launching iDempiere dev runtime: " + e.getMessage());
            return ExitCodes.IO_ERROR;
        }
    }

    private int launchDaemonSupervisor(
            DevConfig config,
            Path configFile,
            LaunchOptions opts,
            boolean effectiveDebug,
            boolean effectiveSuspend,
            int effectivePort
    ) throws Exception {
        Path effectiveLog = opts.logFile() != null
                ? opts.logFile().toAbsolutePath().normalize()
                : runtimeStateService.defaultLogFilePath(config);
        Files.createDirectories(effectiveLog.getParent());

        List<String> daemonCmd = buildDaemonSelfCommand(configFile, opts, effectiveLog);
        if (daemonCmd.isEmpty()) {
            System.err.println("Error: Could not determine current idempiere-cli executable to spawn --daemon.");
            return ExitCodes.IO_ERROR;
        }

        Files.writeString(
                effectiveLog,
                "\n=== idempiere-cli dev started at " + Instant.now() + " ===\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);

        ProcessBuilder pb = new ProcessBuilder(daemonCmd);
        pb.directory(config.getConfigDir().toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(effectiveLog.toFile()));
        Path devNull = Path.of("/dev/null");
        if (Files.exists(devNull)) {
            pb.redirectInput(ProcessBuilder.Redirect.from(devNull.toFile()));
        }
        if (!config.getEnv().isEmpty()) {
            pb.environment().putAll(config.getEnv());
        }

        Process supervisor = pb.start();

        // Wait briefly for the detached supervisor to write server.json with the Equinox PID
        // (allow extra time if --build is compiling before booting Equinox)
        long timeoutMs = opts.build() ? 180_000L : 20_000L;
        long deadline = System.currentTimeMillis() + timeoutMs;
        Optional<DevRuntimeStateService.ServerState> started = Optional.empty();
        while (System.currentTimeMillis() < deadline) {
            started = runtimeStateService.readActive(config);
            if (started.isPresent() && started.get().cliPid() == supervisor.pid()) {
                break;
            }
            if (!supervisor.isAlive()) {
                break;
            }
            Thread.sleep(250);
        }

        if (started.isPresent() && started.get().cliPid() == supervisor.pid()) {
            DevRuntimeStateService.ServerState s = started.get();
            System.out.println("Started iDempiere dev server in background.");
            System.out.println("  PID:          " + s.pid() + " (cli=" + s.cliPid() + ")");
            System.out.println("  Profile:      " + s.profile());
            System.out.println("  OSGi Console: " + s.consoleHost() + ":" + s.consolePort());
            if (effectiveDebug) {
                System.out.println("  JDWP:         localhost:" + effectivePort
                        + (effectiveSuspend ? " (suspend=y)" : " (suspend=n)"));
            }
            if (opts.watch()) {
                System.out.println("  Dev Watcher:  enabled");
            }
            System.out.println("  Log File:     " + effectiveLog);
            System.out.println("\n  Check status: idp dev status");
            System.out.println("  Stop server:  idp dev stop");
            System.out.println("  Restart:      idp dev restart");
            return ExitCodes.SUCCESS;
        }

        if (!supervisor.isAlive()) {
            System.err.println("Error: Background dev server exited early (exit=" + supervisor.exitValue()
                    + "). Check log: " + effectiveLog);
            printTail(effectiveLog, 20);
            return ExitCodes.IO_ERROR;
        }

        System.out.println("Background dev server launched (cli pid=" + supervisor.pid()
                + "), still initializing.");
        System.out.println("  Log File: " + effectiveLog);
        System.out.println("  Check status: idp dev status");
        return ExitCodes.SUCCESS;
    }

    static List<String> buildDaemonSelfCommand(Path configFile, LaunchOptions opts, Path logFile) {
        List<String> cmd = new ArrayList<>();
        Optional<String> currentCmd = ProcessHandle.current().info().command();
        if (currentCmd.isEmpty() || currentCmd.get().isBlank()) {
            return List.of();
        }
        String exe = currentCmd.get();
        String lower = Path.of(exe).getFileName().toString().toLowerCase(Locale.ROOT);
        if ("java".equals(lower) || "java.exe".equals(lower)) {
            String jarPath = resolveCurrentQuarkusJar();
            if (jarPath == null || jarPath.isBlank()) {
                return List.of();
            }
            cmd.add(exe);
            cmd.add("-jar");
            cmd.add(jarPath);
        } else {
            cmd.add(exe);
        }

        cmd.add("dev");
        cmd.add("-c");
        cmd.add(configFile.toAbsolutePath().normalize().toString());
        if (opts.debug()) {
            cmd.add("--debug");
        }
        if (opts.suspend()) {
            cmd.add("--suspend");
        }
        if (opts.debugPort() != null) {
            cmd.add("--debug-port");
            cmd.add(String.valueOf(opts.debugPort()));
        }
        if (opts.build()) {
            cmd.add("--build");
        }
        if (opts.clean()) {
            cmd.add("--clean");
        }
        if (opts.noDiag()) {
            cmd.add("--no-diag");
        }
        if (opts.watch()) {
            cmd.add("--watch");
        }
        // Passing --log-file without --daemon signals the child supervisor to record daemon=true + logFile
        cmd.add("--log-file");
        cmd.add(logFile.toAbsolutePath().normalize().toString());
        return cmd;
    }

    private static String resolveCurrentQuarkusJar() {
        Optional<String[]> argsOpt = ProcessHandle.current().info().arguments();
        if (argsOpt.isPresent()) {
            String[] args = argsOpt.get();
            for (int i = 0; i < args.length - 1; i++) {
                if ("-jar".equals(args[i]) && !args[i + 1].isBlank()) {
                    return Path.of(args[i + 1]).toAbsolutePath().normalize().toString();
                }
            }
        }
        String cp = System.getProperty("java.class.path");
        if (cp != null && !cp.isBlank()) {
            for (String entry : cp.split(java.io.File.pathSeparator)) {
                if (entry.endsWith("quarkus-run.jar") && Files.isRegularFile(Path.of(entry))) {
                    return Path.of(entry).toAbsolutePath().normalize().toString();
                }
            }
        }
        return null;
    }

    private static void printTail(Path file, int maxLines) {
        try {
            if (!Files.isRegularFile(file)) {
                return;
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int start = Math.max(0, lines.size() - maxLines);
            for (int i = start; i < lines.size(); i++) {
                System.err.println("  " + lines.get(i));
            }
        } catch (Exception ignored) {
            // best effort
        }
    }

    private Set<String> collectExpectedBsns(DevConfig config, DevConfigService.ResolvedRuntime runtime) {
        Set<String> bsns = new LinkedHashSet<>();
        for (Path coreDir : devConfigService.detectDirtyCoreBundles(runtime.idempiereRoot())) {
            manifestReader.read(coreDir).ifPresent(m -> bsns.add(m.symbolicName()));
        }
        for (DevConfig.PluginEntry p : config.getPlugins()) {
            if (p.isLocalPath()) {
                manifestReader.read(config.resolvePath(p.getPath())).ifPresent(m -> bsns.add(m.symbolicName()));
            } else if (p.getId() != null && !p.getId().isBlank()) {
                bsns.add(p.getId());
            }
        }
        return bsns;
    }

    private void runPostBootDiag(String host, int port, Set<String> expectedBsns, Process process) {
        if (!osgiConsoleClient.waitUntilReady(host, port, 90) || !process.isAlive()) {
            return;
        }
        // Give SimpleConfigurator a brief moment to finish starting bundles
        try {
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!process.isAlive()) {
            return;
        }
        try {
            List<OsgiConsoleClient.BundleStatus> allBundles = osgiConsoleClient.listBundles(host, port, null);
            List<OsgiConsoleClient.BundleStatus> installed = allBundles.stream()
                    .filter(OsgiConsoleClient.BundleStatus::isInstalledOnly)
                    .toList();

            System.out.println("\n[idp diag] OSGi console ready on " + host + ":" + port
                    + " (" + allBundles.size() + " bundles loaded)");
            for (String bsn : expectedBsns) {
                List<OsgiConsoleClient.BundleStatus> matches = allBundles.stream()
                        .filter(b -> b.name().equals(bsn) || b.name().startsWith(bsn + "_"))
                        .toList();
                if (matches.isEmpty()) {
                    System.out.println("  [MISSING] " + bsn);
                } else {
                    for (OsgiConsoleClient.BundleStatus status : matches) {
                        System.out.println("  [" + status.state() + "] " + status.name() + " (id=" + status.id() + ")");
                    }
                }
            }
            if (!installed.isEmpty()) {
                System.out.println("[idp diag] Unresolved (INSTALLED) bundles detected:");
                for (OsgiConsoleClient.BundleStatus bad : installed) {
                    System.out.println("  --- diag " + bad.id() + " (" + bad.name() + ") ---");
                    String diagOut = osgiConsoleClient.diagnose(host, port, bad.id());
                    System.out.println("  " + diagOut.replace("\n", "\n  "));
                }
            } else {
                System.out.println("[idp diag] No unresolved INSTALLED bundles.");
            }
        } catch (Exception e) {
            System.err.println("[idp diag] Warning: OSGi diagnostic check failed: " + e.getMessage());
        }
    }

    private void printBanner(
            DevConfig config,
            DevConfigService.ResolvedRuntime runtime,
            EquinoxOverlayService.OverlayResult overlay,
            boolean debug,
            boolean suspend,
            int debugPort
    ) {
        System.out.println("iDempiere Dev Overlay");
        System.out.println("==========================================");
        System.out.println("  Config:       " + config.getConfigFile());
        System.out.println("  Product:      " + runtime.productDir());
        System.out.println("  WorkDir:      " + runtime.workDir());
        System.out.println("  Overlay:      " + overlay.overlayDir());
        System.out.println("  Bundles:      " + overlay.totalBundles()
                + (overlay.mountedCoreBundleCount() > 0
                        ? " (" + overlay.mountedCoreBundleCount() + " core modules mounted from source)"
                        : ""));
        System.out.println("  OSGi Console: " + config.getRuntime().getOsgiConsoleHost()
                + ":" + config.getRuntime().getOsgiConsolePort());
        if (debug) {
            System.out.println("  JDWP:         localhost:" + debugPort
                    + (suspend ? " (suspend=y, waiting for debugger)" : " (suspend=n)"));
            System.out.println("  Debug Timeout:" + " Jetty idleTimeout=" + config.getRuntime().getDebugTimeoutMs() + "ms");
        }
        if (!overlay.addedP2Bundles().isEmpty()) {
            System.out.println("  p2 Bundles:");
            for (String b : overlay.addedP2Bundles()) {
                System.out.println("    + " + b);
            }
        }
        if (!overlay.mountedSourceBundles().isEmpty()) {
            System.out.println("  Live Source Bundles (dev.properties):");
            for (String b : overlay.mountedSourceBundles()) {
                System.out.println("    * " + b);
            }
        }
        if (!overlay.warnings().isEmpty()) {
            System.out.println("  Warnings:");
            for (String w : overlay.warnings()) {
                System.out.println("    ! " + w);
            }
        }
        System.out.println();
    }

    @Command(
            name = "status",
            description = "Check status of the running iDempiere dev server, watcher, and OSGi bundles",
            mixinStandardHelpOptions = true
    )
    public static class StatusSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Option(names = {"--host"}, description = "Override OSGi console host")
        String host;

        @Option(names = {"--port"}, description = "Override OSGi console port")
        Integer port;

        @Inject
        DevConfigService devConfigService;

        @Inject
        DevRuntimeStateService runtimeStateService;

        @Inject
        WatchStateService watchStateService;

        @Inject
        OsgiConsoleClient osgiConsoleClient;

        @Override
        public Integer call() {
            try {
                Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
                DevConfig config = found.isPresent() ? devConfigService.load(found.get()) : null;
                Optional<DevRuntimeStateService.ServerState> stateOpt =
                        config != null ? runtimeStateService.readActive(config) : Optional.empty();
                Optional<WatchStateService.WatchStatus> watchOpt =
                        config != null ? watchStateService.readActiveStatus(config) : Optional.empty();

                String effectiveHost = host != null
                        ? host
                        : stateOpt.map(DevRuntimeStateService.ServerState::consoleHost)
                                .orElse(config != null ? config.getRuntime().getOsgiConsoleHost() : "localhost");
                int effectivePort = port != null
                        ? port
                        : stateOpt.map(DevRuntimeStateService.ServerState::consolePort)
                                .orElse(config != null ? config.getRuntime().getOsgiConsolePort() : 12612);

                boolean consoleReachable = osgiConsoleClient.isReachable(effectiveHost, effectivePort);

                if (stateOpt.isPresent()) {
                    DevRuntimeStateService.ServerState s = stateOpt.get();
                    System.out.println("iDempiere Dev Server: RUNNING");
                    System.out.println("  PID:          " + s.pid()
                            + (s.cliPid() > 0 && s.cliPid() != s.pid() ? " (cli=" + s.cliPid() + ")" : ""));
                    System.out.println("  Profile:      " + s.profile());
                    System.out.println("  Uptime:       " + DevRuntimeStateService.formatUptime(s.startedAt())
                            + (s.startedAt() != null && !s.startedAt().isBlank() ? " (started " + s.startedAt() + ")" : ""));
                    System.out.println("  Mode:         " + (s.daemon() ? "background (--daemon)" : "foreground"));
                    System.out.println("  OSGi Console: " + effectiveHost + ":" + effectivePort
                            + (consoleReachable ? " (reachable)" : " (starting / unreachable)"));
                    if (s.debug()) {
                        System.out.println("  JDWP:         localhost:" + s.debugPort()
                                + (s.suspend() ? " (suspend=y)" : " (suspend=n)"));
                    }
                    if (s.logFile() != null && !s.logFile().isBlank()) {
                        System.out.println("  Log File:     " + s.logFile());
                    }
                } else if (consoleReachable) {
                    System.out.println("iDempiere Dev Server: RUNNING (untracked — no active server.json PID found)");
                    System.out.println("  OSGi Console: " + effectiveHost + ":" + effectivePort + " (reachable)");
                } else {
                    System.out.println("iDempiere Dev Server: STOPPED");
                    if (config != null) {
                        System.out.println("  Profile:      " + config.getRuntime().getProfile());
                    }
                    System.out.println("  OSGi Console: " + effectiveHost + ":" + effectivePort + " (not reachable)");
                    if (watchOpt.isPresent()) {
                        System.out.println("  Dev Watcher:  ACTIVE (pid=" + watchOpt.get().pid() + ")");
                    }
                    return ExitCodes.STATE_ERROR;
                }

                if (watchOpt.isPresent()) {
                    WatchStateService.WatchStatus ws = watchOpt.get();
                    long failed = ws.bundles().values().stream()
                            .filter(b -> "FAILED".equalsIgnoreCase(b.status())).count();
                    long building = ws.bundles().values().stream()
                            .filter(b -> "BUILDING".equalsIgnoreCase(b.status())).count();
                    System.out.println("  Dev Watcher:  ACTIVE (pid=" + ws.pid() + ", "
                            + ws.bundles().size() + " bundle(s)"
                            + (building > 0 ? ", " + building + " building" : "")
                            + (failed > 0 ? ", " + failed + " failed" : "")
                            + ")");
                    for (var entry : ws.bundles().entrySet()) {
                        String st = entry.getValue().status();
                        if ("FAILED".equalsIgnoreCase(st) || "BUILDING".equalsIgnoreCase(st)) {
                            System.out.println("    [" + st + "] " + entry.getKey()
                                    + (entry.getValue().message().isBlank() ? "" : " — " + entry.getValue().message()));
                        }
                    }
                } else {
                    System.out.println("  Dev Watcher:  inactive");
                }

                if (consoleReachable) {
                    List<OsgiConsoleClient.BundleStatus> all = osgiConsoleClient.listBundles(effectiveHost, effectivePort, null);
                    long active = all.stream().filter(b -> "ACTIVE".equalsIgnoreCase(b.state())).count();
                    long resolved = all.stream().filter(b -> "RESOLVED".equalsIgnoreCase(b.state())).count();
                    List<OsgiConsoleClient.BundleStatus> installed = all.stream()
                            .filter(OsgiConsoleClient.BundleStatus::isInstalledOnly)
                            .toList();
                    System.out.println("  Bundles:      " + all.size() + " total | " + active
                            + " ACTIVE | " + resolved + " RESOLVED | " + installed.size() + " INSTALLED");
                    if (!installed.isEmpty()) {
                        System.out.println("\n  Unresolved (INSTALLED) bundles:");
                        for (OsgiConsoleClient.BundleStatus bad : installed) {
                            System.out.println("    - [" + bad.id() + "] " + bad.name());
                            String diag = osgiConsoleClient.diagnose(effectiveHost, effectivePort, bad.id());
                            if (!diag.isBlank()) {
                                System.out.println("      " + diag.replace("\n", "\n      "));
                            }
                        }
                        return ExitCodes.VALIDATION_ERROR;
                    }
                }

                return (watchOpt.isPresent() && watchOpt.get().hasFailedBuild())
                        ? ExitCodes.VALIDATION_ERROR
                        : ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error checking dev server status: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "stop",
            description = "Stop the running iDempiere dev server tracked in .idp/runtime/<profile>/server.json",
            mixinStandardHelpOptions = true
    )
    public static class StopSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Option(names = {"--force"}, description = "Force-kill the Equinox JVM immediately (SIGKILL)")
        boolean force;

        @Option(names = {"--timeout"}, description = "Seconds to wait for graceful shutdown before force-killing (default: 15)",
                defaultValue = "15")
        int timeoutSeconds;

        @Inject
        DevConfigService devConfigService;

        @Inject
        DevRuntimeStateService runtimeStateService;

        @Inject
        OsgiConsoleClient osgiConsoleClient;

        @Override
        public Integer call() {
            try {
                Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
                if (found.isEmpty()) {
                    System.err.println("Error: Could not find idempiere.dev.yaml"
                            + (configPath != null ? " at " + configPath : " in current or parent directories."));
                    return ExitCodes.STATE_ERROR;
                }
                DevConfig config = devConfigService.load(found.get());
                Optional<DevRuntimeStateService.ServerState> stateOpt = runtimeStateService.readActive(config);
                if (stateOpt.isEmpty()) {
                    String host = config.getRuntime().getOsgiConsoleHost();
                    int port = config.getRuntime().getOsgiConsolePort();
                    if (osgiConsoleClient.isReachable(host, port)) {
                        System.err.println("Warning: No tracked server.json found, but OSGi console is reachable at "
                                + host + ":" + port + ".");
                        System.err.println("  Stop that instance with Ctrl+C in its terminal or run 'idp osgi close'.");
                        return ExitCodes.STATE_ERROR;
                    }
                    System.out.println("No running iDempiere dev server found.");
                    return ExitCodes.SUCCESS;
                }

                DevRuntimeStateService.ServerState state = stateOpt.get();
                System.out.println((force ? "Force-stopping" : "Stopping")
                        + " iDempiere dev server (pid=" + state.pid() + ")...");
                DevRuntimeStateService.StopResult result =
                        runtimeStateService.stopServer(config, state, timeoutSeconds, force);
                if (result.stopped()) {
                    System.out.println(result.message());
                    return ExitCodes.SUCCESS;
                }
                System.err.println("Error: " + result.message());
                return ExitCodes.IO_ERROR;
            } catch (Exception e) {
                System.err.println("Error stopping dev server: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "restart",
            description = "Stop the running iDempiere dev server (if any) and restart it with previous or overridden flags",
            mixinStandardHelpOptions = true
    )
    public static class RestartSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Option(names = {"--debug"}, arity = "0..1", fallbackValue = "true",
                description = "Enable/disable JDWP remote debugging (inherits previous setting if omitted)")
        Boolean debug;

        @Option(names = {"--suspend"}, arity = "0..1", fallbackValue = "true",
                description = "Suspend JVM until debugger attaches (implies --debug)")
        Boolean suspend;

        @Option(names = {"--debug-port"}, description = "Override JDWP debug port")
        Integer debugPort;

        @Option(names = {"--build"}, description = "Compile modified core modules and local path: plugins before booting")
        boolean build;

        @Option(names = {"--clean"}, arity = "0..1", fallbackValue = "true",
                description = "Pass -clean to Equinox (inherits previous setting if omitted)")
        Boolean clean;

        @Option(names = {"--no-diag"}, arity = "0..1", fallbackValue = "true",
                description = "Skip post-boot OSGi diag check (inherits previous setting if omitted)")
        Boolean noDiag;

        @Option(names = {"--watch"}, arity = "0..1", fallbackValue = "true",
                description = "Watch local source bundles for live reload (inherits previous setting if omitted)")
        Boolean watch;

        @Option(names = {"-d", "--daemon"}, description = "Run restarted server in background")
        boolean daemon;

        @Option(names = {"--foreground"}, description = "Run restarted server in foreground (overrides previous --daemon)")
        boolean foreground;

        @Option(names = {"--log-file"}, description = "Custom log file path when running in --daemon mode")
        Path logFile;

        @Option(names = {"--force"}, description = "Force-kill the previous Equinox JVM immediately")
        boolean force;

        @Option(names = {"--timeout"}, description = "Seconds to wait for graceful stop before force-killing (default: 15)",
                defaultValue = "15")
        int timeoutSeconds;

        @Option(names = {"--dry-run"}, description = "Print restart launch command without stopping or starting Equinox")
        boolean dryRun;

        @Inject
        DevConfigService devConfigService;

        @Inject
        DevRuntimeStateService runtimeStateService;

        @Inject
        DevCommand devCommand;

        @Override
        public Integer call() {
            try {
                Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
                if (found.isEmpty()) {
                    System.err.println("Error: Could not find idempiere.dev.yaml"
                            + (configPath != null ? " at " + configPath : " in current or parent directories."));
                    return ExitCodes.STATE_ERROR;
                }

                DevConfig config = devConfigService.load(found.get());
                Optional<DevRuntimeStateService.ServerState> prevOpt = runtimeStateService.readActive(config);

                boolean effectiveDaemon = !foreground && (daemon || prevOpt.map(DevRuntimeStateService.ServerState::daemon).orElse(false));
                Path effectiveLogFile = logFile != null
                        ? logFile
                        : prevOpt.map(DevRuntimeStateService.ServerState::logFile)
                                .filter(s -> s != null && !s.isBlank())
                                .map(Path::of)
                                .orElse(null);

                LaunchOptions merged = new LaunchOptions(
                        debug != null ? debug : prevOpt.map(DevRuntimeStateService.ServerState::debug).orElse(false),
                        suspend != null ? suspend : prevOpt.map(DevRuntimeStateService.ServerState::suspend).orElse(false),
                        debugPort != null ? debugPort : prevOpt.map(DevRuntimeStateService.ServerState::debugPort).orElse(null),
                        build,
                        clean != null ? clean : prevOpt.map(DevRuntimeStateService.ServerState::clean).orElse(false),
                        dryRun,
                        noDiag != null ? noDiag : prevOpt.map(DevRuntimeStateService.ServerState::noDiag).orElse(false),
                        watch != null ? watch : prevOpt.map(DevRuntimeStateService.ServerState::watch).orElse(false),
                        effectiveDaemon,
                        effectiveDaemon ? effectiveLogFile : null
                );

                if (prevOpt.isPresent() && !dryRun) {
                    DevRuntimeStateService.ServerState prev = prevOpt.get();
                    System.out.println("Restarting iDempiere dev server (stopping pid=" + prev.pid() + ")...");
                    DevRuntimeStateService.StopResult stopResult =
                            runtimeStateService.stopServer(config, prev, timeoutSeconds, force);
                    if (!stopResult.stopped()) {
                        System.err.println("Error: " + stopResult.message());
                        return ExitCodes.IO_ERROR;
                    }
                    System.out.println(stopResult.message());
                } else if (prevOpt.isEmpty() && !dryRun) {
                    System.out.println("No running iDempiere dev server found; starting fresh...");
                }

                return devCommand.executeLaunch(found.get(), merged);
            } catch (Exception e) {
                System.err.println("Error restarting dev server: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "init",
            description = "Generate idempiere.dev.yaml (pass specific folders to scan, or use --scan / -i)",
            mixinStandardHelpOptions = true
    )
    public static class InitSubcommand implements Callable<Integer> {

        @Parameters(arity = "0..*",
                description = "Specific directories to scan (e.g. idempiere idempiere-rest idempiere-mcp). When omitted, subfolders are NOT scanned unless --scan or -i is passed.")
        List<Path> scanTargets = new ArrayList<>();

        @Option(names = {"--dir"}, description = "Workspace directory where idempiere.dev.yaml will be written (default: current directory)",
                defaultValue = ".")
        Path workspaceDir;

        @Option(names = {"--idempiere"}, description = "Explicit path to iDempiere core checkout or prebuilt server product")
        Path idempiereDir;

        @Option(names = {"--plugin"}, description = "Add local source plugin directory (repeatable)")
        List<Path> plugins = new ArrayList<>();

        @Option(names = {"--p2"}, description = "Add prebuilt p2 repository directory (repeatable)")
        List<Path> p2Repos = new ArrayList<>();

        @Option(names = {"--debug-port"}, description = "JDWP debug port (default: 5005)", defaultValue = "5005")
        int debugPort;

        @Option(names = {"--osgi-port"}, description = "OSGi telnet console port (default: 12612)", defaultValue = "12612")
        int osgiPort;

        @Option(names = {"--scan"}, description = "Scan all immediate subdirectories for plugins and p2 repos")
        boolean scanAll;

        @Option(names = {"-i", "--interactive"}, description = "Scan subdirectories and interactively select which plugins to include")
        boolean interactive;

        @Option(names = {"--exclude"}, split = ",",
                description = "Comma-separated folder names or Bundle-SymbolicNames to skip during scan")
        List<String> excludeNames = new ArrayList<>();

        @Option(names = {"--sync"}, description = "Immediately run 'ide sync' after generating idempiere.dev.yaml")
        boolean syncAfter;

        @Option(names = {"--force"}, description = "Overwrite an existing idempiere.dev.yaml")
        boolean force;

        @Inject
        DevConfigService devConfigService;

        @Inject
        IdeSyncService ideSyncService;

        @Override
        public Integer call() {
            try {
                Path targetDir = workspaceDir.toAbsolutePath().normalize();
                if (!Files.isDirectory(targetDir)) {
                    System.err.println("Error: Workspace directory does not exist: " + targetDir);
                    return ExitCodes.STATE_ERROR;
                }
                Path outFile = targetDir.resolve(DevConfigService.DEFAULT_CONFIG_FILE);
                if (Files.exists(outFile) && !force) {
                    System.err.println("Error: " + outFile + " already exists. Use --force to overwrite.");
                    return ExitCodes.STATE_ERROR;
                }

                boolean effectiveScanAll = scanAll || (interactive && scanTargets.isEmpty());
                DevConfigService.DiscoveryResult discovery = devConfigService.discoverWorkspace(
                        targetDir, idempiereDir, plugins, p2Repos, scanTargets, effectiveScanAll, excludeNames);

                if (interactive && !discovery.plugins().isEmpty()) {
                    List<DevConfigService.DiscoveredPlugin> selected = new ArrayList<>();
                    @SuppressWarnings("resource")
                    Scanner scanner = new Scanner(System.in);
                    System.out.println("Select plugins to include in idempiere.dev.yaml:");
                    for (DevConfigService.DiscoveredPlugin p : discovery.plugins()) {
                        String loc = p.source() != null ? p.source() : p.path();
                        System.out.print("  Include " + p.id() + " (" + loc + ")? [Y/n] ");
                        String answer = scanner.hasNextLine() ? scanner.nextLine().trim() : "y";
                        if (!answer.equalsIgnoreCase("n") && !answer.equalsIgnoreCase("no")) {
                            selected.add(p);
                        }
                    }
                    discovery = new DevConfigService.DiscoveryResult(discovery.idempiereDir(), selected);
                }

                if (discovery.idempiereDir() == null) {
                    System.err.println("Warning: Could not auto-detect an iDempiere directory under " + targetDir
                            + ". Writing placeholder './idempiere' (edit runtime.idempiere or pass --idempiere).");
                }

                String yaml = devConfigService.renderDevYaml(targetDir, discovery, debugPort, osgiPort);
                Files.writeString(outFile, yaml, StandardCharsets.UTF_8);

                System.out.println("Created: " + outFile);
                System.out.println("  iDempiere: " + (discovery.idempiereDir() != null ? discovery.idempiereDir() : "./idempiere (placeholder)"));
                System.out.println("  Plugins (" + discovery.plugins().size() + "):");
                for (DevConfigService.DiscoveredPlugin p : discovery.plugins()) {
                    String loc = p.source() != null ? p.source() : p.path();
                    System.out.println("    - " + p.id() + " (" + loc + ")");
                }

                if (syncAfter) {
                    DevConfig loaded = devConfigService.load(outFile);
                    DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(loaded);
                    ideSyncService.sync(loaded, runtime, "idea", "idempiere-dev.code-workspace");
                    System.out.println("IDE sync completed (IntelliJ IDEA).");
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error generating idempiere.dev.yaml: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "setup",
            description = "Configure database connection, Jetty HTTP/HTTPS, keystore, and Hazelcast for an iDempiere checkout",
            mixinStandardHelpOptions = true
    )
    public static class SetupSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (used to locate runtime.idempiere when --dir is omitted)")
        Path configPath;

        @Option(names = {"--dir"}, description = "Path to iDempiere core checkout or built server product directory")
        Path idempiereDir;

        @Option(names = {"--db"}, description = "Database type: postgresql or oracle (default: postgresql)", defaultValue = "postgresql")
        String dbType;

        @Option(names = {"--db-host"}, description = "Database host (default: localhost)", defaultValue = "localhost")
        String dbHost;

        @Option(names = {"--db-port"}, description = "Database port (default: 5432 for postgresql, 1521 for oracle)")
        Integer dbPort;

        @Option(names = {"--db-name"}, description = "Database name (default: idempiere)", defaultValue = "idempiere")
        String dbName;

        @Option(names = {"--db-user"}, description = "Database user (default: adempiere)", defaultValue = "adempiere")
        String dbUser;

        @Option(names = {"--db-pass"}, description = "Database user password (or set IDEMPIERE_DB_PASS env var; default: adempiere)")
        String dbPass;

        @Option(names = {"--db-admin-pass"}, description = "Database admin password (only needed with --import-seed; or set IDEMPIERE_DB_ADMIN_PASS)")
        String dbAdminPass;

        @Option(names = {"--http-host"}, description = "Jetty HTTP bind host (default: 0.0.0.0)", defaultValue = "0.0.0.0")
        String httpHost;

        @Option(names = {"--http-port"}, description = "Jetty HTTP port (default: 8080)", defaultValue = "8080")
        int httpPort;

        @Option(names = {"--https-port"}, description = "Jetty HTTPS/SSL port (default: 8443)", defaultValue = "8443")
        int httpsPort;

        @Option(names = {"--keystore-pass"}, description = "Jetty TLS keystore password (or set IDEMPIERE_KEYSTORE_PASS; default: myPassword)")
        String keystorePass;

        @Option(names = {"--java-options"}, description = "JVM options written to idempiereEnv.properties (default: -Xmx2048M)", defaultValue = "-Xmx2048M")
        String javaOptions;

        @Option(names = {"--migrate"}, description = "Apply pending SQL migrations and sign the database after setup")
        boolean migrate;

        @Option(names = {"--import-seed"}, description = "Import seed data if the target database is empty or does not exist yet")
        boolean importSeed;

        @Option(names = {"-i", "--interactive"}, description = "Prompt interactively for database and Jetty settings")
        boolean interactive;

        @Option(names = {"--dry-run"}, description = "Validate paths and print planned setup summary without modifying files")
        boolean dryRun;

        @Inject
        DevConfigService devConfigService;

        @Inject
        DatabaseManager databaseManager;

        @Override
        public Integer call() {
            try {
                String normalizedDbType = dbType != null ? dbType.trim().toLowerCase(Locale.ROOT) : "postgresql";
                if (!"postgresql".equals(normalizedDbType) && !"oracle".equals(normalizedDbType)) {
                    System.err.println("Error: Unsupported database type '" + dbType + "'. Use 'postgresql' or 'oracle'.");
                    return ExitCodes.VALIDATION_ERROR;
                }

                int effectiveDbPort = dbPort != null ? dbPort : ("oracle".equals(normalizedDbType) ? 1521 : 5432);
                String effectiveDbPass = resolveSecret(dbPass, "IDEMPIERE_DB_PASS", "adempiere");
                String effectiveAdminPass = resolveSecret(dbAdminPass, "IDEMPIERE_DB_ADMIN_PASS", "postgres");
                String effectiveKeystorePass = resolveSecret(keystorePass, "IDEMPIERE_KEYSTORE_PASS", "myPassword");

                if (interactive) {
                    @SuppressWarnings("resource")
                    Scanner scanner = new Scanner(System.in);
                    Console console = System.console();
                    dbHost = promptText(scanner, "Database Host", dbHost);
                    effectiveDbPort = promptPort(scanner, "Database Port", effectiveDbPort);
                    dbName = promptText(scanner, "Database Name", dbName);
                    dbUser = promptText(scanner, "Database User", dbUser);
                    effectiveDbPass = promptSecret(console, scanner, "Database Password", effectiveDbPass);
                    if (importSeed) {
                        effectiveAdminPass = promptSecret(console, scanner, "Database Admin Password", effectiveAdminPass);
                    }
                    httpHost = promptText(scanner, "Jetty Bind Host", httpHost);
                    httpPort = promptPort(scanner, "Jetty HTTP Port", httpPort);
                    httpsPort = promptPort(scanner, "Jetty HTTPS Port", httpsPort);
                }

                if (effectiveDbPort < 1 || effectiveDbPort > 65535
                        || httpPort < 1 || httpPort > 65535
                        || httpsPort < 1 || httpsPort > 65535) {
                    System.err.println("Error: Ports must be between 1 and 65535.");
                    return ExitCodes.VALIDATION_ERROR;
                }

                Optional<Path> targetDirOpt = resolveTargetIdempiereDir();
                if (targetDirOpt.isEmpty()) {
                    System.err.println("Error: Could not locate iDempiere directory.");
                    System.err.println("Pass --dir <path-to-idempiere> or create idempiere.dev.yaml first.");
                    return ExitCodes.STATE_ERROR;
                }
                Path targetDir = targetDirOpt.get();
                Path productDir = databaseManager.findProductDirectory(targetDir);
                if (productDir == null) {
                    System.err.println("Error: Built iDempiere server product not found under " + targetDir);
                    System.err.println("Run './mvnw verify' in " + targetDir + " first, or pass --dir pointing to a built product.");
                    return ExitCodes.STATE_ERROR;
                }

                SetupConfig setupConfig = new SetupConfig();
                setupConfig.setSourceDir(targetDir);
                setupConfig.setDbType(normalizedDbType);
                setupConfig.setDbHost(dbHost);
                setupConfig.setDbPort(effectiveDbPort);
                setupConfig.setDbName(dbName);
                setupConfig.setDbUser(dbUser);
                setupConfig.setDbPass(effectiveDbPass);
                setupConfig.setDbAdminPass(effectiveAdminPass);
                setupConfig.setHttpHost(httpHost);
                setupConfig.setHttpPort(httpPort);
                setupConfig.setHttpsPort(httpsPort);
                setupConfig.setKeystorePass(effectiveKeystorePass);
                setupConfig.setJavaOptions(javaOptions);

                System.out.println("iDempiere Runtime Setup (DB + Jetty + Hazelcast)");
                System.out.println("================================================");
                System.out.println("  iDempiere Dir: " + targetDir);
                System.out.println("  Product Dir:   " + productDir);
                System.out.println("  Database:      " + setupConfig.getDbConnectionString() + " (user: " + dbUser + ")");
                System.out.println("  Jetty HTTP:    http://" + httpHost + ":" + httpPort);
                System.out.println("  Jetty HTTPS:   https://" + httpHost + ":" + httpsPort);
                System.out.println("  Import Seed:   " + (importSeed ? "if empty" : "no (existing DB)"));
                System.out.println("  Migrations:    " + (migrate ? "yes" : "no"));
                System.out.println();

                if (dryRun) {
                    System.out.println("Dry-run: would run console-setup-alt.sh and copy idempiere.properties,");
                    System.out.println("idempiereEnv.properties, hazelcast.xml, .idpass, and jettyhome/ into " + targetDir);
                    return ExitCodes.SUCCESS;
                }

                boolean ok = databaseManager.configureRuntime(setupConfig, importSeed, migrate);
                if (!ok) {
                    return ExitCodes.IO_ERROR;
                }

                System.out.println();
                System.out.println("Runtime setup complete.");
                System.out.println("  Generated in: " + targetDir);
                System.out.println("    - idempiere.properties");
                System.out.println("    - idempiereEnv.properties");
                System.out.println("    - hazelcast.xml");
                System.out.println("    - jettyhome/ (HTTP :" + httpPort + ", HTTPS :" + httpsPort + ")");
                System.out.println();
                if (devConfigService.findConfigFile(configPath, Path.of(".")).isPresent()) {
                    System.out.println("Next: run 'idp dev' (or 'idp dev --debug --watch')");
                } else {
                    System.out.println("Next: run 'idp dev init <folders...>' then 'idp dev'");
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error during runtime setup: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }

        Optional<Path> resolveTargetIdempiereDir() {
            if (idempiereDir != null) {
                Path p = idempiereDir.toAbsolutePath().normalize();
                return Files.isDirectory(p) ? Optional.of(p) : Optional.empty();
            }
            Optional<Path> cfgFile = devConfigService.findConfigFile(configPath, Path.of("."));
            if (cfgFile.isPresent()) {
                try {
                    DevConfig cfg = devConfigService.load(cfgFile.get());
                    if (cfg.getRuntime().getIdempiere() != null && !cfg.getRuntime().getIdempiere().isBlank()) {
                        Path resolved = cfg.resolvePath(cfg.getRuntime().getIdempiere());
                        if (Files.isDirectory(resolved)) {
                            return Optional.of(resolved);
                        }
                    }
                } catch (Exception ignored) {
                    // Fall back to local directory detection
                }
            }
            Path cwd = Path.of(".").toAbsolutePath().normalize();
            if (Files.isDirectory(cwd.resolve("org.idempiere.p2"))
                    || Files.exists(cwd.resolve("console-setup-alt.sh"))) {
                return Optional.of(cwd);
            }
            Path nested = cwd.resolve("idempiere");
            if (Files.isDirectory(nested.resolve("org.idempiere.p2"))
                    || Files.exists(nested.resolve("console-setup-alt.sh"))) {
                return Optional.of(nested);
            }
            return Optional.empty();
        }

        private static String resolveSecret(String cliValue, String envVar, String fallback) {
            if (cliValue != null && !cliValue.isEmpty()) {
                return cliValue;
            }
            String fromEnv = System.getenv(envVar);
            if (fromEnv != null && !fromEnv.isEmpty()) {
                return fromEnv;
            }
            return fallback;
        }

        private static String promptText(Scanner scanner, String label, String current) {
            System.out.print("  " + label + " [" + current + "]: ");
            if (scanner.hasNextLine()) {
                String line = scanner.nextLine().trim();
                if (!line.isEmpty()) {
                    return line;
                }
            }
            return current;
        }

        private static int promptPort(Scanner scanner, String label, int current) {
            String raw = promptText(scanner, label, String.valueOf(current));
            try {
                return Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                return current;
            }
        }

        private static String promptSecret(Console console, Scanner scanner, String label, String current) {
            if (console != null) {
                char[] chars = console.readPassword("  %s [********]: ", label);
                if (chars != null && chars.length > 0) {
                    return new String(chars);
                }
                return current;
            }
            System.out.print("  " + label + " [********]: ");
            if (scanner.hasNextLine()) {
                String line = scanner.nextLine().trim();
                if (!line.isEmpty()) {
                    return line;
                }
            }
            return current;
        }
    }

    @Command(
            name = "clone",
            description = "Clone iDempiere core and optional official plugins (idempiere-rest, idempiere-mcp); skips already-cloned repos unless --update is set",
            mixinStandardHelpOptions = true
    )
    public static class CloneSubcommand implements Callable<Integer> {

        @Option(names = {"--dir"}, description = "Workspace directory where repositories will be cloned (default: current directory)",
                defaultValue = ".")
        Path workspaceDir;

        @Option(names = {"--branch"}, description = "iDempiere core Git branch (default: master)",
                defaultValue = CliDefaults.GIT_BRANCH)
        String branch;

        @Option(names = {"--repo-url"}, description = "iDempiere core Git repository URL",
                defaultValue = CliDefaults.IDEMPIERE_REPO_URL)
        String repoUrl;

        @Option(names = {"--with-rest"}, description = "Also clone/update idempiere-rest as a sibling directory")
        boolean withRest;

        @Option(names = {"--with-mcp"}, description = "Also clone/update idempiere-mcp as a sibling directory")
        boolean withMcp;

        @Option(names = {"--all"}, description = "Clone/update the full official stack (idempiere, idempiere-rest, idempiere-mcp)")
        boolean all;

        @Option(names = {"--rest-url"}, description = "Override idempiere-rest Git repository URL",
                defaultValue = CliDefaults.IDEMPIERE_REST_REPO_URL)
        String restUrl;

        @Option(names = {"--rest-branch"}, description = "Optional idempiere-rest Git branch (default: repository default)")
        String restBranch;

        @Option(names = {"--mcp-url"}, description = "Override idempiere-mcp Git repository URL",
                defaultValue = CliDefaults.IDEMPIERE_MCP_REPO_URL)
        String mcpUrl;

        @Option(names = {"--mcp-branch"}, description = "Optional idempiere-mcp Git branch (default: repository default)")
        String mcpBranch;

        @Option(names = {"--shallow"}, description = "Use --depth 1 for faster fresh clones")
        boolean shallow;

        @Option(names = {"--update"}, description = "Run git pull on already-cloned repositories (default: skip existing)")
        boolean updateExisting;

        @Option(names = {"--build"}, description = "Run initial Maven verify build for cloned repositories after cloning")
        boolean buildAfter;

        @Option(names = {"--init"}, description = "Generate idempiere.dev.yaml for the cloned repositories after cloning/building")
        boolean initAfter;

        @Option(names = {"--dry-run"}, description = "Print planned clone/build actions without executing")
        boolean dryRun;

        @Inject
        SourceManager sourceManager;

        @Inject
        DevConfigService devConfigService;

        @Override
        public Integer call() {
            try {
                Path wsDir = workspaceDir.toAbsolutePath().normalize();
                boolean includeRest = withRest || all;
                boolean includeMcp = withMcp || all;

                Path coreDir = wsDir.resolve("idempiere");
                Path restDir = wsDir.resolve("idempiere-rest");
                Path mcpDir = wsDir.resolve("idempiere-mcp");

                System.out.println("iDempiere Workspace Clone");
                System.out.println("==========================================");
                System.out.println("  Workspace:      " + wsDir);
                System.out.println("  idempiere:      " + repoUrl + " (branch: " + branch + ")");
                if (includeRest) {
                    System.out.println("  idempiere-rest: " + restUrl
                            + (restBranch != null && !restBranch.isBlank() ? " (branch: " + restBranch + ")" : ""));
                }
                if (includeMcp) {
                    System.out.println("  idempiere-mcp:  " + mcpUrl
                            + (mcpBranch != null && !mcpBranch.isBlank() ? " (branch: " + mcpBranch + ")" : ""));
                }
                if (shallow) {
                    System.out.println("  Depth:          shallow (--depth 1)");
                }
                System.out.println();

                if (dryRun) {
                    System.out.println("Dry-run: would clone repositories into " + wsDir
                            + (updateExisting ? " (updating existing repos via git pull)" : " (skipping already-cloned repos)")
                            + (buildAfter ? ", then run 'dev build'" : "")
                            + (initAfter ? ", then generate idempiere.dev.yaml" : "") + ".");
                    return ExitCodes.SUCCESS;
                }

                Files.createDirectories(wsDir);

                if (!sourceManager.cloneRepo(coreDir, repoUrl, branch, shallow, updateExisting)) {
                    return ExitCodes.IO_ERROR;
                }
                if (includeRest && !sourceManager.cloneRepo(restDir, restUrl, restBranch, shallow, updateExisting)) {
                    return ExitCodes.IO_ERROR;
                }
                if (includeMcp && !sourceManager.cloneRepo(mcpDir, mcpUrl, mcpBranch, shallow, updateExisting)) {
                    return ExitCodes.IO_ERROR;
                }

                if (buildAfter) {
                    System.out.println();
                    System.out.println("Building cloned repositories (mvnw verify)...");
                    if (!sourceManager.buildCoreVerify(coreDir, false, true, true)) {
                        return ExitCodes.IO_ERROR;
                    }
                    if (includeRest && !sourceManager.buildPluginVerify(restDir, coreDir, false, true, true)) {
                        return ExitCodes.IO_ERROR;
                    }
                    if (includeMcp && !sourceManager.buildPluginVerify(mcpDir, coreDir, false, true, true)) {
                        return ExitCodes.IO_ERROR;
                    }
                }

                if (initAfter) {
                    List<Path> targets = new ArrayList<>();
                    targets.add(coreDir);
                    if (includeRest) {
                        targets.add(restDir);
                    }
                    if (includeMcp) {
                        targets.add(mcpDir);
                    }
                    DevConfigService.DiscoveryResult discovery = devConfigService.discoverWorkspace(
                            wsDir, coreDir, List.of(), List.of(), targets, false, List.of());
                    String yaml = devConfigService.renderDevYaml(wsDir, discovery, 5005, 12612);
                    Path outFile = wsDir.resolve(DevConfigService.DEFAULT_CONFIG_FILE);
                    Files.writeString(outFile, yaml, StandardCharsets.UTF_8);
                    System.out.println("Created: " + outFile);
                }

                System.out.println();
                System.out.println("Clone complete.");
                if (!buildAfter) {
                    System.out.println("Next: run 'idp dev build' to compile core and plugins (mvnw verify).");
                } else {
                    System.out.println("Next: run 'idp dev setup -i' to configure DB + Jetty, then 'idp dev --debug --watch'.");
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error cloning workspace: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "build",
            description = "Run Maven/Tycho verify builds for iDempiere core and plugins (e.g. idempiere-rest, idempiere-mcp)",
            mixinStandardHelpOptions = true
    )
    public static class BuildSubcommand implements Callable<Integer> {

        @Parameters(arity = "0..*",
                description = "Optional directories to build in order (e.g. idempiere idempiere-rest idempiere-mcp). When omitted, builds core and detected official/configured plugins.")
        List<Path> targets = new ArrayList<>();

        @Option(names = {"--dir"}, description = "Workspace directory (default: current directory)", defaultValue = ".")
        Path workspaceDir;

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (optional)")
        Path configPath;

        @Option(names = {"--idempiere"}, description = "Explicit path to iDempiere core checkout (used for ./mvnw and p2 repository)")
        Path idempiereDir;

        @Option(names = {"--core-only"}, description = "Build only iDempiere core (./mvnw verify)")
        boolean coreOnly;

        @Option(names = {"--plugins-only"}, description = "Build only plugin repositories (skip iDempiere core)")
        boolean pluginsOnly;

        @Option(names = {"--clean"}, description = "Run 'clean verify' instead of incremental 'verify'")
        boolean clean;

        @Option(names = {"-o", "--offline"}, description = "Pass -o (offline) to Maven")
        boolean offline;

        @Option(names = {"--skip-tests"}, description = "Skip tests during verify (default: true)", defaultValue = "true", arity = "0..1")
        boolean skipTests;

        @Option(names = {"--init"}, description = "Generate/overwrite idempiere.dev.yaml for the built repositories after building")
        boolean initAfter;

        @Option(names = {"--dry-run"}, description = "Print planned Maven build commands without executing")
        boolean dryRun;

        @Inject
        SourceManager sourceManager;

        @Inject
        DevConfigService devConfigService;

        @Inject
        WatchStateService watchStateService;

        @Override
        public Integer call() {
            try {
                if (coreOnly && pluginsOnly) {
                    System.err.println("Error: Cannot specify both --core-only and --plugins-only.");
                    return ExitCodes.VALIDATION_ERROR;
                }

                Path wsDir = workspaceDir.toAbsolutePath().normalize();
                Path resolvedCore = resolveCoreDir(wsDir);
                List<Path> pluginRepos = resolvePluginBuildTargets(wsDir, resolvedCore);

                boolean buildCore = !pluginsOnly && resolvedCore != null && shouldBuildCore(wsDir, resolvedCore);
                if (!buildCore && pluginRepos.isEmpty()) {
                    System.err.println("Error: Could not find iDempiere core or plugin repositories to build under " + wsDir);
                    System.err.println("Pass folder names explicitly (e.g. 'idp dev build idempiere idempiere-rest idempiere-mcp') or run 'idp dev clone --all' first.");
                    return ExitCodes.STATE_ERROR;
                }

                System.out.println("iDempiere Full Build (mvnw verify)");
                System.out.println("==========================================");
                if (buildCore) {
                    System.out.println("  Core:    " + resolvedCore);
                }
                if (!pluginRepos.isEmpty()) {
                    System.out.println("  Plugins:");
                    for (Path p : pluginRepos) {
                        System.out.println("    - " + p);
                    }
                }
                System.out.println();

                if (dryRun) {
                    if (buildCore) {
                        List<String> coreCmd = sourceManager.buildCoreVerifyCommand(resolvedCore, clean, offline, skipTests);
                        System.out.println("Dry-run [core] in " + resolvedCore + ":");
                        System.out.println("  " + String.join(" ", coreCmd));
                    }
                    for (Path pluginRepo : pluginRepos) {
                        Path buildDir = sourceManager.resolvePluginBuildDir(pluginRepo);
                        if (buildDir != null) {
                            List<String> pluginCmd = sourceManager.buildPluginVerifyCommand(buildDir, resolvedCore, clean, offline, skipTests);
                            System.out.println("Dry-run [plugin] in " + buildDir + ":");
                            System.out.println("  " + String.join(" ", pluginCmd));
                        }
                    }
                    return ExitCodes.SUCCESS;
                }

                if (buildCore) {
                    try (Closeable ignoredLock = watchStateService.acquireBuildLock(resolvedCore, "idempiere-core")) {
                        if (!sourceManager.buildCoreVerify(resolvedCore, clean, offline, skipTests, true)) {
                            System.err.println("Error: iDempiere core build failed.");
                            return ExitCodes.IO_ERROR;
                        }
                    }
                }

                for (Path pluginRepo : pluginRepos) {
                    if (!sourceManager.buildPluginVerify(pluginRepo, resolvedCore, clean, offline, skipTests, true)) {
                        System.err.println("Error: Plugin build failed for " + pluginRepo.getFileName());
                        return ExitCodes.IO_ERROR;
                    }
                }

                if (initAfter && resolvedCore != null) {
                    List<Path> initTargets = new ArrayList<>();
                    initTargets.add(resolvedCore);
                    initTargets.addAll(pluginRepos);
                    DevConfigService.DiscoveryResult discovery = devConfigService.discoverWorkspace(
                            wsDir, resolvedCore, List.of(), List.of(), initTargets, false, List.of());
                    String yaml = devConfigService.renderDevYaml(wsDir, discovery, 5005, 12612);
                    Path outFile = wsDir.resolve(DevConfigService.DEFAULT_CONFIG_FILE);
                    Files.writeString(outFile, yaml, StandardCharsets.UTF_8);
                    System.out.println("Created: " + outFile);
                }

                System.out.println();
                System.out.println("Build complete.");
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error running dev build: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }

        private Path resolveCoreDir(Path wsDir) {
            if (idempiereDir != null) {
                Path p = idempiereDir.isAbsolute() ? idempiereDir : wsDir.resolve(idempiereDir);
                p = p.toAbsolutePath().normalize();
                return Files.isDirectory(p) ? p : null;
            }
            for (Path target : targets) {
                Path p = (target.isAbsolute() ? target : wsDir.resolve(target)).toAbsolutePath().normalize();
                if (isCoreRepo(p)) {
                    return p;
                }
            }
            Optional<Path> cfgFile = devConfigService.findConfigFile(configPath, wsDir);
            if (cfgFile.isPresent()) {
                try {
                    DevConfig cfg = devConfigService.load(cfgFile.get());
                    if (cfg.getRuntime().getIdempiere() != null && !cfg.getRuntime().getIdempiere().isBlank()) {
                        Path resolved = cfg.resolvePath(cfg.getRuntime().getIdempiere());
                        if (isCoreRepo(resolved)) {
                            return resolved;
                        }
                    }
                } catch (Exception ignored) {
                    // Fall back
                }
            }
            if (isCoreRepo(wsDir)) {
                return wsDir;
            }
            Path nested = wsDir.resolve("idempiere");
            if (isCoreRepo(nested)) {
                return nested;
            }
            return null;
        }

        private boolean shouldBuildCore(Path wsDir, Path resolvedCore) {
            if (targets == null || targets.isEmpty()) {
                return true;
            }
            for (Path target : targets) {
                Path p = (target.isAbsolute() ? target : wsDir.resolve(target)).toAbsolutePath().normalize();
                if (p.equals(resolvedCore)) {
                    return true;
                }
            }
            return false;
        }

        private List<Path> resolvePluginBuildTargets(Path wsDir, Path resolvedCore) {
            if (coreOnly) {
                return List.of();
            }
            Set<Path> result = new LinkedHashSet<>();
            if (targets != null && !targets.isEmpty()) {
                for (Path target : targets) {
                    Path p = (target.isAbsolute() ? target : wsDir.resolve(target)).toAbsolutePath().normalize();
                    if (resolvedCore != null && p.equals(resolvedCore)) {
                        continue;
                    }
                    if (Files.isDirectory(p)) {
                        result.add(p);
                    }
                }
                return new ArrayList<>(result);
            }

            // Default order: official sibling plugins (idempiere-rest first, then idempiere-mcp)
            Path baseDir = resolvedCore != null && resolvedCore.getParent() != null
                    ? resolvedCore.getParent() : wsDir;
            Path restDir = baseDir.resolve("idempiere-rest");
            if (Files.isDirectory(restDir) && Files.isRegularFile(restDir.resolve("pom.xml"))) {
                result.add(restDir);
            }
            Path mcpDir = baseDir.resolve("idempiere-mcp");
            if (Files.isDirectory(mcpDir) && Files.isRegularFile(mcpDir.resolve("pom.xml"))) {
                result.add(mcpDir);
            }

            // Also include any additional plugin repos referenced in idempiere.dev.yaml
            Optional<Path> cfgFile = devConfigService.findConfigFile(configPath, wsDir);
            if (cfgFile.isPresent()) {
                try {
                    DevConfig cfg = devConfigService.load(cfgFile.get());
                    for (DevConfig.PluginEntry plugin : cfg.getPlugins()) {
                        if (plugin.isLocalPath()) {
                            Path pluginDir = cfg.resolvePath(plugin.getPath());
                            Path buildable = findEnclosingBuildRepo(pluginDir, resolvedCore);
                            if (buildable != null && !alreadyCovered(result, buildable)) {
                                result.add(buildable);
                            }
                        } else if (plugin.isP2Source()) {
                            Path p2Dir = devConfigService.resolveP2RepositoryPath(cfg, plugin.getSource());
                            Path buildable = findEnclosingBuildRepo(p2Dir, resolvedCore);
                            if (buildable != null && !alreadyCovered(result, buildable)) {
                                result.add(buildable);
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Best effort
                }
            }
            return new ArrayList<>(result);
        }

        private Path findEnclosingBuildRepo(Path path, Path resolvedCore) {
            Path cur = path.toAbsolutePath().normalize();
            for (int i = 0; i < 4 && cur != null; i++) {
                if (resolvedCore != null && cur.equals(resolvedCore)) {
                    return null;
                }
                if (Files.isRegularFile(cur.resolve("pom.xml"))) {
                    // Prefer repo root if parent also has a pom.xml
                    Path parent = cur.getParent();
                    if (parent != null && Files.isRegularFile(parent.resolve("pom.xml"))
                            && (resolvedCore == null || !parent.equals(resolvedCore))) {
                        cur = parent;
                        continue;
                    }
                    return cur;
                }
                cur = cur.getParent();
            }
            return null;
        }

        private boolean alreadyCovered(Set<Path> existing, Path candidate) {
            for (Path p : existing) {
                if (candidate.equals(p) || candidate.startsWith(p)) {
                    return true;
                }
            }
            return false;
        }

        private boolean isCoreRepo(Path dir) {
            return dir != null
                    && Files.isDirectory(dir.resolve("org.idempiere.p2"))
                    && Files.isRegularFile(dir.resolve("pom.xml"));
        }
    }
}
