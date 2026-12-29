package org.idempiere.cli.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Tracks the running iDempiere Equinox dev server process under
 * {@code .idp/runtime/<profile>/server.json} so {@code idp dev status},
 * {@code idp dev stop}, and {@code idp dev restart} work across both
 * foreground and {@code --daemon} sessions.
 */
@ApplicationScoped
public class DevRuntimeStateService {

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Inject
    WatchStateService watchStateService;

    public record ServerState(
            long pid,
            long cliPid,
            String profile,
            String startedAt,
            String consoleHost,
            int consolePort,
            boolean debug,
            boolean suspend,
            int debugPort,
            boolean watch,
            boolean clean,
            boolean noDiag,
            boolean daemon,
            String logFile
    ) {
    }

    public record StopResult(
            boolean stopped,
            boolean forced,
            boolean wasRunning,
            String message
    ) {
    }

    public Path runtimeDir(DevConfig config) {
        Path baseRoot = (config != null && config.getConfigDir() != null)
                ? config.getConfigDir()
                : Path.of(".").toAbsolutePath().normalize();
        String profile = (config != null && config.getRuntime() != null && config.getRuntime().getProfile() != null
                && !config.getRuntime().getProfile().isBlank())
                ? config.getRuntime().getProfile()
                : "default";
        return baseRoot.resolve(".idp").resolve("runtime").resolve(profile);
    }

    public Path serverFilePath(DevConfig config) {
        return runtimeDir(config).resolve("server.json");
    }

    public Path defaultLogFilePath(DevConfig config) {
        return runtimeDir(config).resolve("server.log");
    }

    /**
     * Persists active Equinox runtime metadata to {@code .idp/runtime/<profile>/server.json}.
     */
    public synchronized void writeActive(DevConfig config, ServerState state) {
        try {
            Path file = serverFilePath(config);
            Files.createDirectories(file.getParent());

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("pid", state.pid());
            root.put("cliPid", state.cliPid());
            root.put("profile", state.profile() != null ? state.profile() : "default");
            root.put("startedAt", state.startedAt() != null ? state.startedAt() : Instant.now().toString());
            root.put("consoleHost", state.consoleHost() != null ? state.consoleHost() : "localhost");
            root.put("consolePort", state.consolePort());
            root.put("debug", state.debug());
            root.put("suspend", state.suspend());
            root.put("debugPort", state.debugPort());
            root.put("watch", state.watch());
            root.put("clean", state.clean());
            root.put("noDiag", state.noDiag());
            root.put("daemon", state.daemon());
            if (state.logFile() != null && !state.logFile().isBlank()) {
                root.put("logFile", state.logFile());
            }

            Files.writeString(file, mapper.writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // best effort
        }
    }

    /**
     * Reads {@code server.json} and verifies the recorded Equinox PID is still alive.
     * Auto-cleans stale {@code server.json} files if the process has already exited.
     */
    @SuppressWarnings("unchecked")
    public Optional<ServerState> readActive(DevConfig config) {
        Path file = serverFilePath(config);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            Map<String, Object> root = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
            long pid = root.get("pid") instanceof Number n ? n.longValue() : -1L;
            if (!isPidAlive(pid)) {
                Files.deleteIfExists(file);
                return Optional.empty();
            }

            long cliPid = root.get("cliPid") instanceof Number n ? n.longValue() : -1L;
            String profile = stringOrDefault(root.get("profile"), "default");
            String startedAt = stringOrDefault(root.get("startedAt"), "");
            String consoleHost = stringOrDefault(root.get("consoleHost"), "localhost");
            int consolePort = root.get("consolePort") instanceof Number n ? n.intValue() : 12612;
            boolean debug = Boolean.TRUE.equals(root.get("debug"));
            boolean suspend = Boolean.TRUE.equals(root.get("suspend"));
            int debugPort = root.get("debugPort") instanceof Number n ? n.intValue() : 5005;
            boolean watch = Boolean.TRUE.equals(root.get("watch"));
            boolean clean = Boolean.TRUE.equals(root.get("clean"));
            boolean noDiag = Boolean.TRUE.equals(root.get("noDiag"));
            boolean daemon = Boolean.TRUE.equals(root.get("daemon"));
            String logFile = root.get("logFile") != null ? String.valueOf(root.get("logFile")) : "";

            return Optional.of(new ServerState(
                    pid, cliPid, profile, startedAt, consoleHost, consolePort,
                    debug, suspend, debugPort, watch, clean, noDiag, daemon, logFile));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Deletes {@code server.json} unconditionally.
     */
    public synchronized void clear(DevConfig config) {
        try {
            Files.deleteIfExists(serverFilePath(config));
        } catch (IOException ignored) {
            // ignore
        }
    }

    /**
     * Deletes {@code server.json} only if it still references {@code expectedPid},
     * preventing an exiting previous server from wiping state written by a newer restart.
     */
    @SuppressWarnings("unchecked")
    public synchronized void clearIfMatches(DevConfig config, long expectedPid) {
        Path file = serverFilePath(config);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Map<String, Object> root = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
            long pid = root.get("pid") instanceof Number n ? n.longValue() : -1L;
            if (pid == expectedPid) {
                Files.deleteIfExists(file);
            }
        } catch (Exception ignored) {
            // best effort
        }
    }

    /**
     * Gracefully stops the Equinox dev server recorded in {@code state} (and its companion
     * {@code idp dev} supervisor process if running in another PID). Falls back to
     * {@code destroyForcibly()} when {@code force} is set or after {@code timeoutSeconds}.
     */
    public StopResult stopServer(DevConfig config, ServerState state, int timeoutSeconds, boolean force) {
        boolean forced = false;
        long selfPid = ProcessHandle.current().pid();
        long waitSeconds = Math.max(1, timeoutSeconds);

        Optional<ProcessHandle> equinoxOpt = state.pid() > 0 ? ProcessHandle.of(state.pid()) : Optional.empty();
        boolean equinoxAlive = equinoxOpt.map(ProcessHandle::isAlive).orElse(false);

        if (equinoxAlive) {
            ProcessHandle equinox = equinoxOpt.get();
            if (force) {
                forced = true;
                equinox.destroyForcibly();
                awaitExit(equinox, 5);
            } else {
                equinox.destroy();
                if (!awaitExit(equinox, waitSeconds)) {
                    forced = true;
                    equinox.destroyForcibly();
                    awaitExit(equinox, 5);
                }
            }
        }

        // Let companion supervisor (idp dev --watch / --daemon) exit cleanly; terminate if lingering
        if (state.cliPid() > 0 && state.cliPid() != selfPid) {
            ProcessHandle.of(state.cliPid()).ifPresent(cli -> {
                if (cli.isAlive()) {
                    if (!awaitExit(cli, force ? 1 : 3)) {
                        cli.destroy();
                        if (!awaitExit(cli, 3)) {
                            cli.destroyForcibly();
                            awaitExit(cli, 2);
                        }
                    }
                }
            });
        }

        boolean stillAlive = isPidAlive(state.pid());
        if (!stillAlive) {
            clearIfMatches(config, state.pid());
            if (watchStateService != null) {
                Optional<WatchStateService.WatchStatus> ws = watchStateService.readActiveStatus(config);
                if (ws.isEmpty() || ws.get().pid() == state.cliPid()) {
                    watchStateService.clear(config);
                }
            }
            if (!equinoxAlive) {
                return new StopResult(true, false, false,
                        "Dev server (pid=" + state.pid() + ") had already exited; cleaned up stale state.");
            }
            return new StopResult(true, forced, true,
                    (forced ? "Force-stopped" : "Stopped") + " iDempiere dev server (pid=" + state.pid() + ").");
        }

        return new StopResult(false, forced, true,
                "Failed to stop iDempiere dev server (pid=" + state.pid() + ").");
    }

    public static boolean isPidAlive(long pid) {
        return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    public static String formatUptime(String startedAtIso) {
        if (startedAtIso == null || startedAtIso.isBlank()) {
            return "unknown";
        }
        try {
            Duration d = Duration.between(Instant.parse(startedAtIso), Instant.now());
            if (d.isNegative()) {
                return "0s";
            }
            long totalSeconds = d.getSeconds();
            long hours = totalSeconds / 3600;
            long minutes = (totalSeconds % 3600) / 60;
            long seconds = totalSeconds % 60;
            if (hours > 0) {
                return hours + "h " + minutes + "m " + seconds + "s";
            }
            if (minutes > 0) {
                return minutes + "m " + seconds + "s";
            }
            return seconds + "s";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static boolean awaitExit(ProcessHandle handle, long timeoutSeconds) {
        if (!handle.isAlive()) {
            return true;
        }
        try {
            handle.onExit().get(timeoutSeconds, TimeUnit.SECONDS);
            return true;
        } catch (Exception e) {
            return !handle.isAlive();
        }
    }

    private static String stringOrDefault(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String s = String.valueOf(value);
        return s.isBlank() ? fallback : s;
    }
}
