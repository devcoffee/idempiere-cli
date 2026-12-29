package org.idempiere.cli.service;

import org.idempiere.cli.model.DevConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DevRuntimeStateServiceTest {

    @Test
    void testWriteReadClearIfMatchesAndStaleCleanup(@TempDir Path tempDir) throws Exception {
        DevRuntimeStateService service = new DevRuntimeStateService();
        service.watchStateService = new WatchStateService();

        DevConfig config = new DevConfig();
        config.setConfigDir(tempDir);

        long selfPid = ProcessHandle.current().pid();
        DevRuntimeStateService.ServerState state = new DevRuntimeStateService.ServerState(
                selfPid,
                selfPid,
                "default",
                Instant.now().minusSeconds(65).toString(),
                "localhost",
                12612,
                true,
                false,
                5005,
                true,
                false,
                false,
                true,
                tempDir.resolve(".idp/runtime/default/server.log").toString()
        );

        // 1. Persist and read live state
        service.writeActive(config, state);
        Optional<DevRuntimeStateService.ServerState> loaded = service.readActive(config);
        assertTrue(loaded.isPresent());
        assertEquals(selfPid, loaded.get().pid());
        assertTrue(loaded.get().debug());
        assertEquals(5005, loaded.get().debugPort());
        assertTrue(loaded.get().watch());
        assertTrue(loaded.get().daemon());
        assertTrue(DevRuntimeStateService.formatUptime(loaded.get().startedAt()).contains("m "));

        // 2. clearIfMatches with wrong PID must NOT delete the live state
        service.clearIfMatches(config, selfPid + 99999);
        assertTrue(Files.isRegularFile(service.serverFilePath(config)));

        // 3. clearIfMatches with matching PID deletes cleanly
        service.clearIfMatches(config, selfPid);
        assertFalse(Files.exists(service.serverFilePath(config)));

        // 4. Stale dead PID is auto-cleaned on readActive
        DevRuntimeStateService.ServerState deadState = new DevRuntimeStateService.ServerState(
                999_999_999L, -1L, "default", Instant.now().toString(),
                "localhost", 12612, false, false, 5005, false, false, false, false, "");
        service.writeActive(config, deadState);
        assertTrue(Files.isRegularFile(service.serverFilePath(config)));
        assertTrue(service.readActive(config).isEmpty());
        assertFalse(Files.exists(service.serverFilePath(config)));
    }

    @Test
    void testStopServerTerminatesRealChildProcess(@TempDir Path tempDir) throws Exception {
        DevRuntimeStateService service = new DevRuntimeStateService();
        service.watchStateService = new WatchStateService();

        DevConfig config = new DevConfig();
        config.setConfigDir(tempDir);

        Process child = new ProcessBuilder("sleep", "60").start();
        try {
            DevRuntimeStateService.ServerState state = new DevRuntimeStateService.ServerState(
                    child.pid(),
                    ProcessHandle.current().pid(),
                    "default",
                    Instant.now().toString(),
                    "localhost",
                    12612,
                    false,
                    false,
                    5005,
                    false,
                    false,
                    false,
                    false,
                    ""
            );
            service.writeActive(config, state);
            assertTrue(service.readActive(config).isPresent());

            DevRuntimeStateService.StopResult result = service.stopServer(config, state, 5, false);
            assertTrue(result.stopped());
            assertTrue(result.wasRunning());
            assertFalse(child.isAlive());
            assertFalse(Files.exists(service.serverFilePath(config)));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    @Test
    void testStopServerCleansUpAlreadyExitedProcess(@TempDir Path tempDir) {
        DevRuntimeStateService service = new DevRuntimeStateService();
        service.watchStateService = new WatchStateService();

        DevConfig config = new DevConfig();
        config.setConfigDir(tempDir);

        DevRuntimeStateService.ServerState deadState = new DevRuntimeStateService.ServerState(
                999_999_999L, 999_999_998L, "default", Instant.now().toString(),
                "localhost", 12612, false, false, 5005, false, false, false, false, "");
        service.writeActive(config, deadState);

        DevRuntimeStateService.StopResult result = service.stopServer(config, deadState, 3, false);
        assertTrue(result.stopped());
        assertFalse(result.wasRunning());
        assertFalse(Files.exists(service.serverFilePath(config)));
    }
}
