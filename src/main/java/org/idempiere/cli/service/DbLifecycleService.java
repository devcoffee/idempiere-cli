package org.idempiere.cli.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DbConfig;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.check.DockerCheck;
import org.idempiere.cli.util.CliDefaults;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Provides local database lifecycle helpers: wrapping {@code RUN_SyncDBDev.sh} for SQL migrations
 * and fast PostgreSQL {@code pg_dump}/{@code pg_restore} snapshots for local development and agentic testing.
 */
@ApplicationScoped
public class DbLifecycleService {

    private static final Pattern SAFE_SNAPSHOT_NAME = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final String META_SUFFIX = ".meta.json";

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Inject
    DevConfigService devConfigService;

    @Inject
    ProcessRunner processRunner;

    public record SnapshotMetadata(
            String name,
            String createdAt,
            long sizeBytes,
            String dbHost,
            int dbPort,
            String dbName,
            String dbUser,
            String dockerContainer,
            String idempiereHome,
            String format
    ) {
    }

    public record SnapshotInfo(
            String name,
            Path file,
            long sizeBytes,
            Instant modifiedAt,
            SnapshotMetadata metadata
    ) {
    }

    /**
     * Resolves the iDempiere home directory containing {@code RUN_SyncDBDev.sh} / {@code idempiereEnv.properties}.
     * Uses {@code explicitHome} when provided, otherwise {@code idempiere.dev.yaml} ({@code runtime.workDir}
     * or {@code runtime.idempiere}), falling back to the current directory if it looks like an iDempiere home.
     */
    public Optional<Path> resolveIdempiereDir(Path explicitHome, Path configPath) {
        if (explicitHome != null) {
            Path norm = explicitHome.toAbsolutePath().normalize();
            return Files.isDirectory(norm) ? Optional.of(norm) : Optional.empty();
        }
        try {
            Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
            if (found.isPresent()) {
                DevConfig config = devConfigService.load(found.get());
                DevConfig.RuntimeConfig rt = config.getRuntime();
                if (rt.getWorkDir() != null && !rt.getWorkDir().isBlank()) {
                    Path workDir = config.resolvePath(rt.getWorkDir());
                    if (workDir != null && Files.isDirectory(workDir)) {
                        return Optional.of(workDir);
                    }
                }
                if (rt.getIdempiere() != null && !rt.getIdempiere().isBlank()) {
                    Path homeDir = config.resolvePath(rt.getIdempiere());
                    if (homeDir != null && Files.isDirectory(homeDir)) {
                        return Optional.of(homeDir);
                    }
                }
            }
        } catch (Exception ignored) {
            // fall back to current directory
        }
        Path cwd = Path.of(".").toAbsolutePath().normalize();
        if (Files.isRegularFile(cwd.resolve("RUN_SyncDBDev.sh"))
                || Files.isRegularFile(cwd.resolve("idempiereEnv.properties"))) {
            return Optional.of(cwd);
        }
        return Optional.empty();
    }

    /**
     * Resolves snapshot storage directory: explicit path, else {@code <configDir>/.idp/snapshots},
     * else {@code ~/.idempiere-cli/snapshots}.
     */
    public Path resolveSnapshotDir(Path explicitDir, Path configPath) {
        if (explicitDir != null) {
            return explicitDir.toAbsolutePath().normalize();
        }
        Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
        if (found.isPresent()) {
            return found.get().toAbsolutePath().normalize().getParent().resolve(".idp").resolve("snapshots");
        }
        return Path.of(System.getProperty("user.home"), ".idempiere-cli", "snapshots");
    }

    /**
     * Resolves PostgreSQL connection details from {@code idempiereEnv.properties} (when available)
     * with explicit CLI flag overrides. Passwords are never logged.
     */
    public DbConfig resolveDbConfig(
            Path idempiereDir,
            String hostOverride,
            Integer portOverride,
            String dbNameOverride,
            String userOverride,
            String passwordOverride
    ) {
        String host = CliDefaults.DB_HOST;
        int port = CliDefaults.DB_PORT;
        String dbName = CliDefaults.DB_NAME;
        String user = CliDefaults.DB_USER;
        String password = CliDefaults.DB_PASSWORD;

        if (idempiereDir != null) {
            Path envProps = idempiereDir.resolve("idempiereEnv.properties");
            if (Files.isRegularFile(envProps)) {
                Properties props = new Properties();
                try (var reader = Files.newBufferedReader(envProps)) {
                    props.load(reader);
                    host = props.getProperty("ADEMPIERE_DB_SERVER", host);
                    port = Integer.parseInt(props.getProperty("ADEMPIERE_DB_PORT", String.valueOf(port)).trim());
                    dbName = props.getProperty("ADEMPIERE_DB_NAME", dbName);
                    user = props.getProperty("ADEMPIERE_DB_USER", user);
                    password = props.getProperty("ADEMPIERE_DB_PASSWORD", password);
                } catch (Exception ignored) {
                    // keep defaults
                }
            }
        }

        if (hostOverride != null && !hostOverride.isBlank()) {
            host = hostOverride.trim();
        }
        if (portOverride != null && portOverride > 0) {
            port = portOverride;
        }
        if (dbNameOverride != null && !dbNameOverride.isBlank()) {
            dbName = dbNameOverride.trim();
        }
        if (userOverride != null && !userOverride.isBlank()) {
            user = userOverride.trim();
        }
        if (passwordOverride != null && !passwordOverride.isBlank()) {
            password = passwordOverride;
        }
        return new DbConfig(host, port, dbName, user, password);
    }

    /**
     * Builds the command line to execute {@code RUN_SyncDBDev.sh} (or {@code utils/RUN_SyncDB.sh}).
     */
    public List<String> buildMigrateCommand(Path idempiereDir, Path propFile, List<Path> migrationFolders) throws IOException {
        Path script = idempiereDir.resolve(IS_WINDOWS ? "RUN_SyncDBDev.bat" : "RUN_SyncDBDev.sh");
        if (!Files.isRegularFile(script)) {
            script = idempiereDir.resolve(IS_WINDOWS ? "utils/RUN_SyncDB.bat" : "utils/RUN_SyncDB.sh");
        }
        if (!Files.isRegularFile(script)) {
            throw new IOException("Migration script RUN_SyncDBDev.sh not found in " + idempiereDir);
        }
        List<String> cmd = new ArrayList<>();
        if (!IS_WINDOWS) {
            cmd.add("bash");
        }
        cmd.add(script.toAbsolutePath().toString());
        if (propFile != null) {
            cmd.add(propFile.toAbsolutePath().normalize().toString());
        }
        if (migrationFolders != null) {
            for (Path folder : migrationFolders) {
                cmd.add(folder.toAbsolutePath().normalize().toString());
            }
        }
        return cmd;
    }

    public int runMigrate(Path idempiereDir, Path propFile, List<Path> migrationFolders, boolean dryRun) throws IOException {
        List<String> cmd = buildMigrateCommand(idempiereDir, propFile, migrationFolders);
        System.out.println("iDempiere home: " + idempiereDir);
        System.out.println("Command:        " + String.join(" ", cmd));
        if (dryRun) {
            return 0;
        }
        return processRunner.runLiveInDirWithTimeout(
                idempiereDir, null, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
    }

    public static String normalizeFormat(String rawFormat) {
        if (rawFormat == null || rawFormat.isBlank()) {
            return "custom";
        }
        String f = rawFormat.trim().toLowerCase();
        return switch (f) {
            case "custom", "c", "fc" -> "custom";
            case "plain", "p", "fp", "sql" -> "plain";
            default -> throw new IllegalArgumentException(
                    "Invalid snapshot format '" + rawFormat + "'. Supported formats: custom, plain.");
        };
    }

    public static String extensionForFormat(String format) {
        return "plain".equals(normalizeFormat(format)) ? ".sql" : ".dump";
    }

    /**
     * Validates a snapshot name to prevent directory traversal or invalid filename characters.
     */
    public static String validateSnapshotName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Snapshot name is required.");
        }
        String trimmed = name.trim();
        if (trimmed.endsWith(".dump")) {
            trimmed = trimmed.substring(0, trimmed.length() - ".dump".length());
        } else if (trimmed.endsWith(".sql")) {
            trimmed = trimmed.substring(0, trimmed.length() - ".sql".length());
        }
        if (trimmed.isEmpty() || trimmed.equals(".") || trimmed.equals("..") || !SAFE_SNAPSHOT_NAME.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid snapshot name '" + name
                    + "'. Use only letters, digits, dots, underscores, and hyphens.");
        }
        return trimmed;
    }

    public List<String> buildSnapshotCommand(DbConfig db, Path outFile, String dockerContainer) {
        return buildSnapshotCommand(db, outFile, dockerContainer, "custom");
    }

    public List<String> buildSnapshotCommand(DbConfig db, Path outFile, String dockerContainer, String rawFormat) {
        String format = normalizeFormat(rawFormat);
        boolean plain = "plain".equals(format);
        List<String> cmd = new ArrayList<>();
        if (dockerContainer != null && !dockerContainer.isBlank()) {
            cmd.add(DockerCheck.resolveDockerCommand(processRunner));
            cmd.add("exec");
            cmd.add("-e");
            cmd.add("PGPASSWORD");
            cmd.add(dockerContainer.trim());
            cmd.add("pg_dump");
            cmd.add(plain ? "-Fp" : "-Fc");
            if (plain) {
                cmd.add("--clean");
                cmd.add("--if-exists");
                cmd.add("--no-owner");
                cmd.add("--no-privileges");
            }
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add(db.name());
        } else {
            cmd.add("pg_dump");
            cmd.add(plain ? "-Fp" : "-Fc");
            if (plain) {
                cmd.add("--clean");
                cmd.add("--if-exists");
                cmd.add("--no-owner");
                cmd.add("--no-privileges");
            }
            cmd.add("-h");
            cmd.add(db.host());
            cmd.add("-p");
            cmd.add(String.valueOf(db.port()));
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add("-f");
            cmd.add(outFile.toAbsolutePath().toString());
            cmd.add(db.name());
        }
        return cmd;
    }

    public List<String> buildRestoreCommand(DbConfig db, Path dumpFile, String dockerContainer) {
        return buildRestoreCommand(db, dumpFile, dockerContainer, inferFormatFromFile(dumpFile));
    }

    public List<String> buildRestoreCommand(DbConfig db, Path dumpFile, String dockerContainer, String rawFormat) {
        String format = normalizeFormat(rawFormat);
        boolean plain = "plain".equals(format);
        List<String> cmd = new ArrayList<>();
        if (dockerContainer != null && !dockerContainer.isBlank()) {
            cmd.add(DockerCheck.resolveDockerCommand(processRunner));
            cmd.add("exec");
            cmd.add("-i");
            cmd.add("-e");
            cmd.add("PGPASSWORD");
            cmd.add(dockerContainer.trim());
            if (plain) {
                cmd.add("psql");
                cmd.add("-v");
                cmd.add("ON_ERROR_STOP=1");
                cmd.add("-U");
                cmd.add(db.user());
                cmd.add("-d");
                cmd.add(db.name());
            } else {
                cmd.add("pg_restore");
                cmd.add("--clean");
                cmd.add("--if-exists");
                cmd.add("--no-owner");
                cmd.add("--no-privileges");
                cmd.add("-U");
                cmd.add(db.user());
                cmd.add("-d");
                cmd.add(db.name());
            }
        } else if (plain) {
            cmd.add("psql");
            cmd.add("-v");
            cmd.add("ON_ERROR_STOP=1");
            cmd.add("-h");
            cmd.add(db.host());
            cmd.add("-p");
            cmd.add(String.valueOf(db.port()));
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add("-d");
            cmd.add(db.name());
            cmd.add("-f");
            cmd.add(dumpFile.toAbsolutePath().toString());
        } else {
            cmd.add("pg_restore");
            cmd.add("--clean");
            cmd.add("--if-exists");
            cmd.add("--no-owner");
            cmd.add("--no-privileges");
            cmd.add("-h");
            cmd.add(db.host());
            cmd.add("-p");
            cmd.add(String.valueOf(db.port()));
            cmd.add("-U");
            cmd.add(db.user());
            cmd.add("-d");
            cmd.add(db.name());
            cmd.add(dumpFile.toAbsolutePath().toString());
        }
        return cmd;
    }

    private static String inferFormatFromFile(Path file) {
        if (file != null && file.getFileName().toString().toLowerCase().endsWith(".sql")) {
            return "plain";
        }
        return "custom";
    }

    /**
     * Creates a PostgreSQL snapshot ({@code .dump} custom format or {@code .sql} plain format)
     * and a JSON metadata sidecar ({@code .meta.json}).
     */
    public Path createSnapshot(
            DbConfig db,
            Path snapshotDir,
            String rawName,
            String dockerContainer,
            boolean dryRun
    ) throws IOException, InterruptedException {
        return createSnapshot(db, snapshotDir, rawName, dockerContainer, null, "custom", dryRun);
    }

    /**
     * Creates a PostgreSQL snapshot ({@code .dump} custom format or {@code .sql} plain format)
     * and a JSON metadata sidecar ({@code .meta.json}).
     */
    public Path createSnapshot(
            DbConfig db,
            Path snapshotDir,
            String rawName,
            String dockerContainer,
            Path idempiereHome,
            boolean dryRun
    ) throws IOException, InterruptedException {
        return createSnapshot(db, snapshotDir, rawName, dockerContainer, idempiereHome, "custom", dryRun);
    }

    /**
     * Creates a PostgreSQL snapshot ({@code .dump} custom format or {@code .sql} plain format)
     * and a JSON metadata sidecar ({@code .meta.json}).
     */
    public Path createSnapshot(
            DbConfig db,
            Path snapshotDir,
            String rawName,
            String dockerContainer,
            Path idempiereHome,
            String rawFormat,
            boolean dryRun
    ) throws IOException, InterruptedException {
        String format = normalizeFormat(rawFormat);
        String name = validateSnapshotName(rawName);
        Files.createDirectories(snapshotDir);
        Path outFile = snapshotDir.resolve(name + extensionForFormat(format)).toAbsolutePath().normalize();
        List<String> cmd = buildSnapshotCommand(db, outFile, dockerContainer, format);

        System.out.println("Snapshot file: " + outFile);
        System.out.println("Format:        " + format);
        System.out.println("Command:       " + String.join(" ", cmd));
        if (dryRun) {
            return outFile;
        }

        Map<String, String> env = new LinkedHashMap<>();
        if (db.password() != null) {
            env.put("PGPASSWORD", db.password());
        }

        if (dockerContainer != null && !dockerContainer.isBlank()) {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().putAll(env);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process process = pb.start();
            try (InputStream in = process.getInputStream();
                 OutputStream out = Files.newOutputStream(outFile)) {
                in.transferTo(out);
            }
            int exit = process.waitFor();
            if (exit != 0) {
                Files.deleteIfExists(outFile);
                throw new IOException("pg_dump via docker failed with exit code " + exit);
            }
        } else {
            int exit = processRunner.runLiveInDirWithTimeout(
                    null, env, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            if (exit != 0) {
                Files.deleteIfExists(outFile);
                throw new IOException("pg_dump failed with exit code " + exit);
            }
        }

        writeSnapshotMetadata(snapshotDir, name, outFile, db, dockerContainer, idempiereHome, format);
        return outFile;
    }

    /**
     * Restores a PostgreSQL snapshot ({@code .dump} custom format or {@code .sql} plain format)
     * into the target database.
     */
    public void restoreSnapshot(
            DbConfig db,
            Path snapshotDir,
            String rawName,
            String dockerContainer,
            boolean dryRun
    ) throws IOException, InterruptedException {
        restoreSnapshot(db, snapshotDir, rawName, dockerContainer, null, dryRun);
    }

    /**
     * Restores a PostgreSQL snapshot ({@code .dump} custom format or {@code .sql} plain format)
     * into the target database. Auto-detects format from filename/extension or {@code .meta.json}
     * when {@code rawFormat} is omitted.
     */
    public void restoreSnapshot(
            DbConfig db,
            Path snapshotDir,
            String rawName,
            String dockerContainer,
            String rawFormat,
            boolean dryRun
    ) throws IOException, InterruptedException {
        String trimmedRaw = rawName != null ? rawName.trim() : "";
        String name = validateSnapshotName(trimmedRaw);
        Path dumpFile;
        String format;

        if (rawFormat != null && !rawFormat.isBlank()) {
            format = normalizeFormat(rawFormat);
            dumpFile = snapshotDir.resolve(name + extensionForFormat(format)).toAbsolutePath().normalize();
        } else if (trimmedRaw.endsWith(".sql")) {
            format = "plain";
            dumpFile = snapshotDir.resolve(name + ".sql").toAbsolutePath().normalize();
        } else if (trimmedRaw.endsWith(".dump")) {
            format = "custom";
            dumpFile = snapshotDir.resolve(name + ".dump").toAbsolutePath().normalize();
        } else {
            Path customCandidate = snapshotDir.resolve(name + ".dump").toAbsolutePath().normalize();
            Path plainCandidate = snapshotDir.resolve(name + ".sql").toAbsolutePath().normalize();
            boolean hasCustom = Files.isRegularFile(customCandidate);
            boolean hasPlain = Files.isRegularFile(plainCandidate);
            if (hasCustom && hasPlain) {
                throw new IllegalArgumentException("Both '" + name + ".dump' and '" + name
                        + ".sql' exist. Pass the full filename or --format=custom|plain.");
            } else if (hasPlain) {
                dumpFile = plainCandidate;
                format = "plain";
            } else {
                dumpFile = customCandidate;
                format = "custom";
            }
        }

        if (!Files.isRegularFile(dumpFile)) {
            throw new IOException("Snapshot not found: " + dumpFile);
        }

        SnapshotMetadata meta = readSnapshotMetadata(snapshotDir, name, dumpFile);
        if ((rawFormat == null || rawFormat.isBlank()) && meta != null && meta.format() != null && !meta.format().isBlank()) {
            format = normalizeFormat(meta.format());
        }

        List<String> cmd = buildRestoreCommand(db, dumpFile, dockerContainer, format);
        System.out.println("Snapshot file: " + dumpFile);
        System.out.println("Format:        " + format);
        System.out.println("Command:       " + String.join(" ", cmd));
        if (dryRun) {
            return;
        }

        String toolName = "plain".equals(format) ? "psql" : "pg_restore";
        Map<String, String> env = new LinkedHashMap<>();
        if (db.password() != null) {
            env.put("PGPASSWORD", db.password());
        }

        if (dockerContainer != null && !dockerContainer.isBlank()) {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().putAll(env);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process process = pb.start();
            try (InputStream in = Files.newInputStream(dumpFile);
                 OutputStream out = process.getOutputStream()) {
                in.transferTo(out);
            }
            int exit = process.waitFor();
            if (exit != 0) {
                throw new IOException(toolName + " via docker failed with exit code " + exit);
            }
        } else {
            int exit = processRunner.runLiveInDirWithTimeout(
                    null, env, CliDefaults.TIMEOUT_LONG, cmd.toArray(String[]::new));
            if (exit != 0) {
                throw new IOException(toolName + " failed with exit code " + exit);
            }
        }
    }

    void writeSnapshotMetadata(
            Path snapshotDir,
            String name,
            Path dumpFile,
            DbConfig db,
            String dockerContainer,
            Path idempiereHome
    ) {
        writeSnapshotMetadata(snapshotDir, name, dumpFile, db, dockerContainer, idempiereHome,
                inferFormatFromFile(dumpFile));
    }

    void writeSnapshotMetadata(
            Path snapshotDir,
            String name,
            Path dumpFile,
            DbConfig db,
            String dockerContainer,
            Path idempiereHome,
            String rawFormat
    ) {
        try {
            String format = normalizeFormat(rawFormat);
            long sizeBytes = Files.isRegularFile(dumpFile) ? Files.size(dumpFile) : 0L;
            String createdAt = Instant.now().toString();
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("name", name);
            meta.put("createdAt", createdAt);
            meta.put("sizeBytes", sizeBytes);
            meta.put("dbHost", db.host());
            meta.put("dbPort", db.port());
            meta.put("dbName", db.name());
            meta.put("dbUser", db.user());
            if (dockerContainer != null && !dockerContainer.isBlank()) {
                meta.put("dockerContainer", dockerContainer.trim());
            }
            if (idempiereHome != null) {
                meta.put("idempiereHome", idempiereHome.toAbsolutePath().normalize().toString());
            }
            meta.put("format", format);

            Path metaFile = snapshotDir.resolve(dumpFile.getFileName().toString() + META_SUFFIX);
            Files.writeString(metaFile, mapper.writeValueAsString(meta) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // Best effort; snapshot dump itself already succeeded
        }
    }

    @SuppressWarnings("unchecked")
    private SnapshotMetadata readSnapshotMetadata(Path snapshotDir, String name, Path dumpFile) {
        Path metaFile = snapshotDir.resolve(dumpFile.getFileName().toString() + META_SUFFIX);
        if (!Files.isRegularFile(metaFile)) {
            metaFile = snapshotDir.resolve(name + META_SUFFIX);
        }
        if (!Files.isRegularFile(metaFile)) {
            return null;
        }
        try {
            Map<String, Object> raw = mapper.readValue(Files.readString(metaFile, StandardCharsets.UTF_8), Map.class);
            String createdAt = raw.get("createdAt") != null ? String.valueOf(raw.get("createdAt")) : "";
            long sizeBytes = raw.get("sizeBytes") instanceof Number n ? n.longValue() : 0L;
            String dbHost = raw.get("dbHost") != null ? String.valueOf(raw.get("dbHost")) : "";
            int dbPort = raw.get("dbPort") instanceof Number n ? n.intValue() : 0;
            String dbName = raw.get("dbName") != null ? String.valueOf(raw.get("dbName")) : "";
            String dbUser = raw.get("dbUser") != null ? String.valueOf(raw.get("dbUser")) : "";
            String docker = raw.get("dockerContainer") != null ? String.valueOf(raw.get("dockerContainer")) : "";
            String home = raw.get("idempiereHome") != null ? String.valueOf(raw.get("idempiereHome")) : "";
            String format = raw.get("format") != null ? String.valueOf(raw.get("format")) : inferFormatFromFile(dumpFile);
            return new SnapshotMetadata(name, createdAt, sizeBytes, dbHost, dbPort, dbName, dbUser, docker, home, format);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Lists saved snapshots ({@code .dump} and {@code .sql}) sorted newest first, including sidecar metadata when present.
     */
    public List<SnapshotInfo> listSnapshots(Path snapshotDir) throws IOException {
        if (!Files.isDirectory(snapshotDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(snapshotDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.endsWith(".dump") || n.endsWith(".sql");
                    })
                    .map(p -> {
                        try {
                            String fname = p.getFileName().toString();
                            String ext = fname.endsWith(".sql") ? ".sql" : ".dump";
                            String name = fname.substring(0, fname.length() - ext.length());
                            SnapshotMetadata meta = readSnapshotMetadata(snapshotDir, name, p);
                            return new SnapshotInfo(name, p, Files.size(p), Files.getLastModifiedTime(p).toInstant(), meta);
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .filter(info -> info != null)
                    .sorted(Comparator.comparing(SnapshotInfo::modifiedAt).reversed())
                    .toList();
        }
    }
}
