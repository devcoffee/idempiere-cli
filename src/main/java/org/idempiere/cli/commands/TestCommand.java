package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.BundleBuildService;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.OsgiManifestReader;
import org.idempiere.cli.service.ProcessRunner;
import org.idempiere.cli.service.WatchStateService;
import org.idempiere.cli.util.CliDefaults;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Runs headless JUnit/OSGi Tycho tests for iDempiere core ({@code org.idempiere.test})
 * or a plugin repository, with optional JDWP remote debug suspend for VS Code / IntelliJ IDEA.
 */
@Command(
        name = "test",
        description = "Run headless JUnit/OSGi tests (core or plugin) with optional JDWP debugging",
        mixinStandardHelpOptions = true
)
public class TestCommand implements Callable<Integer> {

    /**
     * Required OSGi reactor bundle list for running {@code org.idempiere.test} without building
     * unrelated p2/javadoc/feature modules.
     */
    public static final String CORE_TEST_REACTOR_MODULES = String.join(",",
            "org.idempiere.p2.targetplatform",
            "org.apache.ecs",
            "org.adempiere.base",
            "org.adempiere.base.callout",
            "org.adempiere.payment.processor",
            "org.compiere.db.postgresql.provider",
            "org.compiere.db.oracle.provider",
            "org.adempiere.install",
            "org.adempiere.ui.zk",
            "org.idempiere.acct",
            "org.adempiere.plugin.utils",
            "org.idempiere.extension.manager",
            "org.adempiere.replication",
            "org.adempiere.pipo",
            "org.adempiere.pipo.handlers",
            "org.idempiere.hazelcast.service",
            "org.idempiere.tablepartition",
            "org.adempiere.ui",
            "org.adempiere.report.jasper",
            "org.adempiere.server",
            "org.idempiere.zk.extra",
            "org.idempiere.zk.datatable",
            "org.adempiere.base.process",
            "org.idempiere.zk.billboard",
            "org.idempiere.test"
    );

    @Parameters(index = "0", arity = "0..1",
            description = "Test selector, e.g. PoExporterTest or PoExporterTest#testMethod")
    String testSelector;

    @Option(names = {"--dir"}, description = "iDempiere core or plugin directory (default: current dir or runtime.idempiere)")
    Path dir;

    @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (used to resolve runtime.idempiere)")
    Path configPath;

    @Option(names = {"--debug"}, description = "Suspend test JVM with JDWP so an editor debugger can attach")
    boolean debug;

    @Option(names = {"--debug-port"}, description = "JDWP debug port for tests (default: runtime.jdwp.port + 1 from idempiere.dev.yaml, or 5006)")
    Integer debugPort;

    @Option(names = {"--offline", "-o"}, description = "Pass -o to Maven for faster offline Tycho execution")
    boolean offline;

    @Option(names = {"--dry-run"}, description = "Print the Maven command without executing it")
    boolean dryRun;

    @Inject
    DevConfigService devConfigService;

    @Inject
    BundleBuildService bundleBuildService;

    @Inject
    ProcessRunner processRunner;

    @Inject
    WatchStateService watchStateService;

    @Inject
    OsgiManifestReader manifestReader;

    @Override
    public Integer call() {
        try {
            Path idempiereRoot = null;
            DevConfig config = null;
            Optional<Path> foundConfig = devConfigService.findConfigFile(configPath, Path.of("."));
            if (foundConfig.isPresent()) {
                config = devConfigService.load(foundConfig.get());
                idempiereRoot = config.resolvePath(config.getRuntime().getIdempiere());
            }

            Path targetDir = dir != null
                    ? dir.toAbsolutePath().normalize()
                    : Path.of(".").toAbsolutePath().normalize();

            // If current directory has no pom.xml, fall back to runtime.idempiere from idempiere.dev.yaml
            if (!Files.isRegularFile(targetDir.resolve("pom.xml")) && idempiereRoot != null) {
                targetDir = idempiereRoot;
            }

            if (!Files.isRegularFile(targetDir.resolve("pom.xml"))) {
                System.err.println("Error: No pom.xml found in " + targetDir);
                return ExitCodes.STATE_ERROR;
            }

            boolean isCoreRepo = Files.isDirectory(targetDir.resolve("org.idempiere.test"));
            String mvnExe = bundleBuildService.resolveMavenExecutable(targetDir, idempiereRoot);
            int effectiveDebugPort = resolveTestDebugPort(debugPort, config);

            List<String> cmd = buildTestCommand(mvnExe, isCoreRepo, testSelector, debug, effectiveDebugPort, offline);

            if (debug) {
                System.out.println("Test JDWP enabled: attach your editor debugger to localhost:" + effectiveDebugPort);
            }
            if (dryRun) {
                System.out.println("WorkDir: " + targetDir);
                System.out.println("Command: " + String.join(" ", cmd));
                return ExitCodes.SUCCESS;
            }

            Path lockRoot = isCoreRepo ? targetDir : (idempiereRoot != null ? idempiereRoot : targetDir);
            String lockKey = resolveLockKey(isCoreRepo, targetDir, manifestReader);
            try (Closeable ignoredLock = watchStateService.acquireBuildLock(lockRoot, lockKey)) {
                int exit = processRunner.runLiveInDirWithTimeout(
                        targetDir, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
                return exit == 0 ? ExitCodes.SUCCESS : ExitCodes.IO_ERROR;
            }
        } catch (Exception e) {
            System.err.println("Error running tests: " + e.getMessage());
            return ExitCodes.IO_ERROR;
        }
    }

    public static int resolveTestDebugPort(Integer explicitPort, DevConfig config) {
        if (explicitPort != null && explicitPort > 0) {
            return explicitPort;
        }
        if (config != null && config.getRuntime() != null && config.getRuntime().getJdwp() != null
                && config.getRuntime().getJdwp().getPort() > 0) {
            return config.getRuntime().getJdwp().getPort() + 1;
        }
        return 5006;
    }

    public static String resolveLockKey(boolean isCoreRepo, Path targetDir, OsgiManifestReader manifestReader) {
        if (isCoreRepo) {
            return "idempiere-core";
        }
        if (manifestReader != null && targetDir != null) {
            return manifestReader.read(targetDir)
                    .map(OsgiManifestReader.BundleMetadata::symbolicName)
                    .orElse(targetDir.getFileName().toString());
        }
        return targetDir != null ? targetDir.getFileName().toString() : "plugin";
    }

    public static List<String> buildTestCommand(
            String mvnExecutable,
            boolean isCoreRepo,
            String testSelector,
            boolean debug,
            int debugPort,
            boolean offline
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add(mvnExecutable);
        cmd.add("integration-test");
        if (offline) {
            cmd.add("-o");
        }
        cmd.add("-DskipTests=false");
        if (testSelector != null && !testSelector.isBlank()) {
            cmd.add("-Dtest=" + testSelector.trim());
        }
        if (debug) {
            cmd.add("-DdebugPort=" + debugPort);
        }
        if (isCoreRepo) {
            cmd.add("-pl");
            cmd.add(CORE_TEST_REACTOR_MODULES);
        }
        return cmd;
    }
}
