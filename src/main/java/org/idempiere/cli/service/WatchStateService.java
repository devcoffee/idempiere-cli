package org.idempiere.cli.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.enterprise.context.ApplicationScoped;
import org.idempiere.cli.model.DevConfig;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Coordinates live {@code dev --watch} sessions, {@code reload --build}, and AI coding agents
 * (Antigravity, Codex, Claude Code, OpenCode) to prevent concurrent Maven/Tycho build races on
 * the same bundle output directory.
 *
 * <p>Persists live watcher status to {@code .idp/runtime/<profile>/watch.json} and provides
 * cross-process per-bundle file locking under {@code .idp/locks/<bsn>.lock}.
 */
@ApplicationScoped
public class WatchStateService {

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public record BundleBuildState(
            String status,
            long updatedAtEpochMs,
            String updatedAt,
            String message
    ) {
    }

    public record WatchStatus(
            long pid,
            String startedAt,
            String consoleHost,
            int consolePort,
            Map<String, BundleBuildState> bundles
    ) {
        public boolean hasFailedBuild() {
            return bundles.values().stream().anyMatch(b -> "FAILED".equalsIgnoreCase(b.status()));
        }

        public boolean isBuilding() {
            return bundles.values().stream().anyMatch(b -> "BUILDING".equalsIgnoreCase(b.status()));
        }
    }

    public Path watchFilePath(DevConfig config) {
        Path baseRoot = (config != null && config.getConfigDir() != null)
                ? config.getConfigDir()
                : Path.of(".").toAbsolutePath().normalize();
        String profile = config != null ? config.getRuntime().getProfile() : "default";
        return baseRoot.resolve(".idp").resolve("runtime").resolve(profile).resolve("watch.json");
    }

    public Path locksDir(Path baseRoot) {
        if (baseRoot != null) {
            return baseRoot.toAbsolutePath().normalize().resolve(".idp").resolve("locks");
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "idempiere-cli-locks");
    }

    /**
     * Acquires an exclusive cross-process file lock for {@code bundleSymbolicName} so concurrent
     * {@code dev --watch} and {@code reload --build} invocations serialize cleanly instead of racing.
     */
    public Closeable acquireBuildLock(Path lockRoot, String bundleSymbolicName) throws IOException {
        Path dir = locksDir(lockRoot);
        Files.createDirectories(dir);
        String safeName = bundleSymbolicName.replaceAll("[^A-Za-z0-9._-]+", "_");
        Path lockFile = dir.resolve(safeName + ".lock");
        FileChannel channel = FileChannel.open(
                lockFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        FileLock lock = channel.tryLock();
        if (lock == null) {
            System.out.println("[idp lock] Waiting for concurrent build lock (" + bundleSymbolicName + ")...");
            lock = channel.lock();
        }
        final FileLock heldLock = lock;
        return () -> {
            try {
                if (heldLock.isValid()) {
                    heldLock.release();
                }
            } catch (IOException ignored) {
                // ignore
            } finally {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        };
    }

    /**
     * Initializes {@code watch.json} when {@code dev --watch} starts.
     */
    public synchronized void writeActive(
            DevConfig config,
            String consoleHost,
            int consolePort,
            List<String> bundleNames
    ) {
        try {
            Path file = watchFilePath(config);
            Files.createDirectories(file.getParent());
            long nowMs = System.currentTimeMillis();
            String nowIso = Instant.ofEpochMilli(nowMs).toString();

            Map<String, Object> bundles = new LinkedHashMap<>();
            for (String bsn : bundleNames) {
                bundles.put(bsn, stateMap("WATCHING", nowMs, nowIso, "Waiting for changes"));
            }

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("pid", ProcessHandle.current().pid());
            root.put("startedAt", nowIso);
            root.put("consoleHost", consoleHost);
            root.put("consolePort", consolePort);
            root.put("bundles", bundles);

            Files.writeString(file, mapper.writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // best effort
        }
    }

    /**
     * Updates the live build/reload state of a single watched bundle inside {@code watch.json}.
     */
    @SuppressWarnings("unchecked")
    public synchronized void updateBundleState(DevConfig config, String bsn, String status, String message) {
        try {
            Path file = watchFilePath(config);
            if (!Files.isRegularFile(file)) {
                return;
            }
            Map<String, Object> root = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
            Map<String, Object> bundles = (root.get("bundles") instanceof Map<?, ?> m)
                    ? new LinkedHashMap<>((Map<String, Object>) m)
                    : new LinkedHashMap<>();
            long nowMs = System.currentTimeMillis();
            String nowIso = Instant.ofEpochMilli(nowMs).toString();
            bundles.put(bsn, stateMap(status, nowMs, nowIso, message != null ? message : ""));
            root.put("bundles", bundles);
            Files.writeString(file, mapper.writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            // best effort
        }
    }

    /**
     * Removes {@code watch.json} when {@code dev --watch} stops cleanly.
     */
    public synchronized void clear(DevConfig config) {
        try {
            Files.deleteIfExists(watchFilePath(config));
        } catch (IOException ignored) {
            // ignore
        }
    }

    /**
     * Reads {@code watch.json} and verifies the recorded PID is still alive.
     * Cleans up stale files automatically if the watcher process exited abnormally.
     */
    @SuppressWarnings("unchecked")
    public Optional<WatchStatus> readActiveStatus(DevConfig config) {
        Path file = watchFilePath(config);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            Map<String, Object> root = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
            long pid = root.get("pid") instanceof Number n ? n.longValue() : -1L;
            boolean alive = pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
            if (!alive) {
                Files.deleteIfExists(file);
                return Optional.empty();
            }

            String startedAt = root.get("startedAt") != null ? String.valueOf(root.get("startedAt")) : "";
            String host = root.get("consoleHost") != null ? String.valueOf(root.get("consoleHost")) : "localhost";
            int port = root.get("consolePort") instanceof Number n ? n.intValue() : 12612;

            Map<String, BundleBuildState> bundles = new LinkedHashMap<>();
            if (root.get("bundles") instanceof Map<?, ?> rawBundles) {
                for (Map.Entry<?, ?> e : rawBundles.entrySet()) {
                    if (e.getKey() != null && e.getValue() instanceof Map<?, ?> bm) {
                        String st = bm.get("status") != null ? String.valueOf(bm.get("status")) : "UNKNOWN";
                        long ts = bm.get("updatedAtEpochMs") instanceof Number n ? n.longValue() : 0L;
                        String iso = bm.get("updatedAt") != null ? String.valueOf(bm.get("updatedAt")) : "";
                        String msg = bm.get("message") != null ? String.valueOf(bm.get("message")) : "";
                        bundles.put(String.valueOf(e.getKey()), new BundleBuildState(st, ts, iso, msg));
                    }
                }
            }
            return Optional.of(new WatchStatus(pid, startedAt, host, port, bundles));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Returns {@code true} if an active {@code dev --watch} already compiled {@code bsn} successfully
     * after the newest source/manifest file modification inside {@code bundleDir}.
     */
    public boolean isFreshlyBuiltByWatch(DevConfig config, String bsn, Path bundleDir) {
        Optional<WatchStatus> statusOpt = readActiveStatus(config);
        if (statusOpt.isEmpty()) {
            return false;
        }
        BundleBuildState state = statusOpt.get().bundles().get(bsn);
        if (state == null || !"SUCCESS".equalsIgnoreCase(state.status()) || state.updatedAtEpochMs() <= 0) {
            return false;
        }
        long newestSourceMs = findNewestSourceMtimeMs(bundleDir);
        return newestSourceMs > 0 && state.updatedAtEpochMs() >= newestSourceMs;
    }

    public long findNewestSourceMtimeMs(Path bundleDir) {
        if (bundleDir == null || !Files.isDirectory(bundleDir)) {
            return 0L;
        }
        List<Path> roots = new java.util.ArrayList<>(DevConfigService.resolveSourceDirs(bundleDir));
        roots.add(bundleDir.resolve("META-INF"));
        roots.add(bundleDir.resolve("OSGI-INF"));
        long newest = 0L;
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                long subMax = walk
                        .filter(Files::isRegularFile)
                        .filter(p -> !BundleWatchService.isIgnoredFile(p.getFileName().toString()))
                        .mapToLong(p -> {
                            try {
                                return Files.getLastModifiedTime(p).toMillis();
                            } catch (IOException e) {
                                return 0L;
                            }
                        })
                        .max()
                        .orElse(0L);
                newest = Math.max(newest, subMax);
            } catch (IOException ignored) {
                // ignore
            }
        }
        return newest;
    }

    private static Map<String, Object> stateMap(String status, long epochMs, String iso, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("updatedAtEpochMs", epochMs);
        m.put("updatedAt", iso);
        m.put("message", message);
        return m;
    }
}
