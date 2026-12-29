package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DbConfig;
import org.idempiere.cli.service.DbLifecycleService;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Local database lifecycle commands: applying iDempiere SQL migrations and creating/restoring
 * fast PostgreSQL snapshots before risky migrations or agentic experiments.
 */
@Command(
        name = "db",
        description = "Database lifecycle helpers: apply SQL migrations and manage PostgreSQL snapshots",
        mixinStandardHelpOptions = true,
        subcommands = {
                DbCommand.MigrateSubcommand.class,
                DbCommand.SnapshotSubcommand.class,
                DbCommand.RestoreSubcommand.class,
                DbCommand.SnapshotsSubcommand.class
        }
)
public class DbCommand {

    @Command(
            name = "migrate",
            description = "Apply pending iDempiere SQL migration scripts via RUN_SyncDBDev.sh",
            mixinStandardHelpOptions = true
    )
    public static class MigrateSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Option(names = {"--home"}, description = "iDempiere home directory containing RUN_SyncDBDev.sh (optional when idempiere.dev.yaml is present)")
        Path idempiereHome;

        @Option(names = {"--prop-file"}, description = "Optional idempiere.properties path passed to RUN_SyncDBDev.sh")
        Path propFile;

        @Option(names = {"--dry-run"}, description = "Print migration command without executing it")
        boolean dryRun;

        @Parameters(arity = "0..*", description = "Optional migration folder(s) to apply")
        List<Path> migrationFolders;

        @Inject
        DbLifecycleService dbLifecycleService;

        @Override
        public Integer call() {
            try {
                Optional<Path> dirOpt = dbLifecycleService.resolveIdempiereDir(idempiereHome, configPath);
                if (dirOpt.isEmpty()) {
                    System.err.println("Error: Could not locate iDempiere home directory. Pass --home or create idempiere.dev.yaml.");
                    return ExitCodes.STATE_ERROR;
                }
                int exit = dbLifecycleService.runMigrate(dirOpt.get(), propFile, migrationFolders, dryRun);
                return exit == 0 ? ExitCodes.SUCCESS : ExitCodes.IO_ERROR;
            } catch (Exception e) {
                System.err.println("Error running database migration: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "snapshot",
            description = "Create a local PostgreSQL snapshot (.dump custom or .sql plain) before migrations or testing",
            mixinStandardHelpOptions = true
    )
    public static class SnapshotSubcommand implements Callable<Integer> {

        @Parameters(index = "0", description = "Snapshot name (e.g. before-packin, gardenworld-clean)")
        String name;

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml")
        Path configPath;

        @Option(names = {"--home"}, description = "iDempiere home directory containing idempiereEnv.properties (optional when idempiere.dev.yaml is present)")
        Path idempiereHome;

        @Option(names = {"--snapshot-dir"}, description = "Directory for storing snapshot files")
        Path snapshotDir;

        @Option(names = {"--format"}, description = "Snapshot format: custom (.dump, default) or plain (.sql)", defaultValue = "custom")
        String format;

        @Option(names = {"--docker-container"}, description = "Run pg_dump inside this Docker container")
        String dockerContainer;

        @Option(names = {"--db-host"}, description = "PostgreSQL host override")
        String dbHost;

        @Option(names = {"--db-port"}, description = "PostgreSQL port override")
        Integer dbPort;

        @Option(names = {"--db-name"}, description = "PostgreSQL database name override")
        String dbName;

        @Option(names = {"--db-user"}, description = "PostgreSQL user override")
        String dbUser;

        @Option(names = {"--db-pass"}, description = "PostgreSQL password override")
        String dbPass;

        @Option(names = {"--dry-run"}, description = "Print pg_dump command without executing it")
        boolean dryRun;

        @Inject
        DbLifecycleService dbLifecycleService;

        @Override
        public Integer call() {
            try {
                Path resolvedDir = dbLifecycleService.resolveIdempiereDir(idempiereHome, configPath).orElse(null);
                DbConfig db = dbLifecycleService.resolveDbConfig(resolvedDir, dbHost, dbPort, dbName, dbUser, dbPass);
                Path targetSnapDir = dbLifecycleService.resolveSnapshotDir(snapshotDir, configPath);

                Path outFile = dbLifecycleService.createSnapshot(db, targetSnapDir, name, dockerContainer, resolvedDir, format, dryRun);
                if (!dryRun) {
                    long sizeKb = Files.size(outFile) / 1024;
                    System.out.println("Snapshot saved: " + outFile + " (" + sizeKb + " KB)");
                }
                return ExitCodes.SUCCESS;
            } catch (IllegalArgumentException e) {
                System.err.println("Validation error: " + e.getMessage());
                return ExitCodes.VALIDATION_ERROR;
            } catch (Exception e) {
                System.err.println("Error creating database snapshot: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "restore",
            description = "Restore a saved PostgreSQL snapshot (.dump custom or .sql plain)",
            mixinStandardHelpOptions = true
    )
    public static class RestoreSubcommand implements Callable<Integer> {

        @Parameters(index = "0", description = "Snapshot name (or filename with .dump/.sql) to restore")
        String name;

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml")
        Path configPath;

        @Option(names = {"--home"}, description = "iDempiere home directory containing idempiereEnv.properties (optional when idempiere.dev.yaml is present)")
        Path idempiereHome;

        @Option(names = {"--snapshot-dir"}, description = "Directory containing snapshot files")
        Path snapshotDir;

        @Option(names = {"--format"}, description = "Snapshot format override: custom (.dump) or plain (.sql); auto-detected if omitted")
        String format;

        @Option(names = {"--docker-container"}, description = "Run pg_restore/psql inside this Docker container")
        String dockerContainer;

        @Option(names = {"--db-host"}, description = "PostgreSQL host override")
        String dbHost;

        @Option(names = {"--db-port"}, description = "PostgreSQL port override")
        Integer dbPort;

        @Option(names = {"--db-name"}, description = "PostgreSQL database name override")
        String dbName;

        @Option(names = {"--db-user"}, description = "PostgreSQL user override")
        String dbUser;

        @Option(names = {"--db-pass"}, description = "PostgreSQL password override")
        String dbPass;

        @Option(names = {"--dry-run"}, description = "Print restore command without executing it")
        boolean dryRun;

        @Inject
        DbLifecycleService dbLifecycleService;

        @Override
        public Integer call() {
            try {
                Path resolvedDir = dbLifecycleService.resolveIdempiereDir(idempiereHome, configPath).orElse(null);
                DbConfig db = dbLifecycleService.resolveDbConfig(resolvedDir, dbHost, dbPort, dbName, dbUser, dbPass);
                Path targetSnapDir = dbLifecycleService.resolveSnapshotDir(snapshotDir, configPath);

                dbLifecycleService.restoreSnapshot(db, targetSnapDir, name, dockerContainer, format, dryRun);
                if (!dryRun) {
                    System.out.println("Snapshot '" + name + "' restored into " + db.host() + ":" + db.port() + "/" + db.name());
                }
                return ExitCodes.SUCCESS;
            } catch (IllegalArgumentException e) {
                System.err.println("Validation error: " + e.getMessage());
                return ExitCodes.VALIDATION_ERROR;
            } catch (Exception e) {
                System.err.println("Error restoring database snapshot: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "snapshots",
            description = "List available local PostgreSQL snapshots",
            mixinStandardHelpOptions = true
    )
    public static class SnapshotsSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml")
        Path configPath;

        @Option(names = {"--snapshot-dir"}, description = "Directory containing snapshot files")
        Path snapshotDir;

        @Inject
        DbLifecycleService dbLifecycleService;

        @Override
        public Integer call() {
            try {
                Path targetSnapDir = dbLifecycleService.resolveSnapshotDir(snapshotDir, configPath);
                List<DbLifecycleService.SnapshotInfo> snapshots = dbLifecycleService.listSnapshots(targetSnapDir);
                System.out.println("Snapshots in " + targetSnapDir + ":");
                if (snapshots.isEmpty()) {
                    System.out.println("  (none)");
                    return ExitCodes.SUCCESS;
                }
                for (DbLifecycleService.SnapshotInfo snap : snapshots) {
                    long kb = Math.max(1, snap.sizeBytes() / 1024);
                    DbLifecycleService.SnapshotMetadata meta = snap.metadata();
                    String timestamp = (meta != null && meta.createdAt() != null && !meta.createdAt().isBlank())
                            ? meta.createdAt()
                            : snap.modifiedAt().toString();
                    System.out.printf("  %-28s %8d KB  %s  (%s)%n",
                            snap.name(), kb, timestamp, snap.file().getFileName());
                    if (meta != null) {
                        System.out.println("      DB:     " + meta.dbHost() + ":" + meta.dbPort()
                                + "/" + meta.dbName() + " (user=" + meta.dbUser() + ", format=" + meta.format() + ")");
                        if (meta.dockerContainer() != null && !meta.dockerContainer().isBlank()) {
                            System.out.println("      Docker: " + meta.dockerContainer());
                        }
                        if (meta.idempiereHome() != null && !meta.idempiereHome().isBlank()) {
                            System.out.println("      Home:   " + meta.idempiereHome());
                        }
                    } else {
                        String inferred = snap.file().getFileName().toString().endsWith(".sql") ? "plain" : "custom";
                        System.out.println("      (no metadata file; format=" + inferred + ")");
                    }
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error listing snapshots: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }
}
