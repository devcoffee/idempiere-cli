package org.idempiere.cli.service;

import org.idempiere.cli.model.SetupConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void testGetDockerStatusRunningWhenDockerInfoSucceeds() {
        DatabaseManager manager = new DatabaseManager();
        manager.processRunner = new StubProcessRunner(new ProcessRunner.RunResult(0, "Docker is running"));
        manager.sessionLogger = new SessionLogger();

        assertEquals(DatabaseManager.DockerStatus.RUNNING, manager.getDockerStatus());
        assertTrue(manager.isDockerRunning());
    }

    @Test
    void testGetDockerStatusNotRunningWhenDockerInfoFails() {
        DatabaseManager manager = new DatabaseManager();
        manager.processRunner = new StubProcessRunner(new ProcessRunner.RunResult(1, "daemon not reachable"));
        manager.sessionLogger = new SessionLogger();

        assertEquals(DatabaseManager.DockerStatus.NOT_RUNNING, manager.getDockerStatus());
        assertFalse(manager.isDockerRunning());
    }

    @Test
    void testValidateConnectionReturnsFalseForUnsupportedDbType() {
        DatabaseManager manager = new DatabaseManager();
        manager.processRunner = new StubProcessRunner(new ProcessRunner.RunResult(0, ""));
        manager.sessionLogger = new SessionLogger();

        SetupConfig config = new SetupConfig();
        config.setDbType("sqlserver");

        assertFalse(manager.validateConnection(config));
    }

    @Test
    void testValidatePostgresConnectionFallsBackToAppUser() {
        DatabaseManager manager = new DatabaseManager();
        List<List<String>> recorded = new ArrayList<>();
        manager.processRunner = new ProcessRunner() {
            @Override
            public RunResult runWithEnv(Map<String, String> env, String... command) {
                List<String> cmd = List.of(command);
                recorded.add(cmd);
                // Fail admin (-U postgres), succeed app user (-U adempiere)
                if (cmd.contains("postgres")) {
                    return new RunResult(2, "password authentication failed for user postgres");
                }
                return new RunResult(0, "1");
            }
        };
        manager.sessionLogger = new SessionLogger();

        SetupConfig config = new SetupConfig();
        config.setDbType("postgresql");
        config.setDbUser("adempiere");
        config.setDbName("idempiere_existing");

        assertTrue(manager.validateConnection(config));
        assertTrue(recorded.stream().anyMatch(c -> c.contains("adempiere") && c.contains("idempiere_existing")));
    }

    @Test
    void testBuildConsoleSetupInputHandlesNewAndExistingKeystoreAndDbExists() {
        DatabaseManager manager = new DatabaseManager();
        SetupConfig config = new SetupConfig();
        config.setDbType("postgresql");
        config.setDbHost("db.internal");
        config.setDbPort(5433);
        config.setDbName("idempiere_prod");
        config.setDbUser("appuser");
        config.setDbPass("apppass");
        config.setDbAdminPass("adminpass");
        config.setHttpHost("127.0.0.1");
        config.setHttpPort(9090);
        config.setHttpsPort(9443);
        config.setKeystorePass("ksPass");
        config.setJavaOptions("-Xmx4096M");

        // Fresh setup (no keystore yet), existing DB
        String freshInput = manager.buildConsoleSetupInput(
                "/usr/lib/jvm/jdk17", "/opt/idempiere", config, 9090, 9443, false, true);
        String[] freshLines = freshInput.split("\n");
        assertEquals(26, freshLines.length);
        assertEquals("/usr/lib/jvm/jdk17", freshLines[0]);
        assertEquals("-Xmx4096M", freshLines[1]);
        assertEquals("/opt/idempiere", freshLines[2]);
        assertEquals("ksPass", freshLines[3]);
        assertEquals("idempiere.org", freshLines[4]); // keystore ON
        assertEquals("127.0.0.1", freshLines[10]);    // httpHost
        assertEquals("9090", freshLines[11]);         // httpPort
        assertEquals("9443", freshLines[12]);         // httpsPort
        assertEquals("Y", freshLines[13]);            // DB Already Exists?
        assertEquals("2", freshLines[14]);            // PostgreSQL
        assertEquals("db.internal", freshLines[15]);
        assertEquals("5433", freshLines[16]);
        assertEquals("idempiere_prod", freshLines[17]);
        assertEquals("appuser", freshLines[18]);
        assertEquals("apppass", freshLines[19]);
        assertEquals("Y", freshLines[25]);            // SAVE

        // Re-run with existing keystore: 6 keystore DN prompts are skipped
        String rerunInput = manager.buildConsoleSetupInput(
                "/usr/lib/jvm/jdk17", "/opt/idempiere", config, 9090, 9443, true, true);
        String[] rerunLines = rerunInput.split("\n");
        assertEquals(20, rerunLines.length);
        assertEquals("ksPass", rerunLines[3]);
        assertEquals("127.0.0.1", rerunLines[4]);     // httpHost directly follows keystorePass
        assertEquals("9090", rerunLines[5]);
        assertEquals("9443", rerunLines[6]);
        assertEquals("Y", rerunLines[7]);             // DB Already Exists?
        assertEquals("Y", rerunLines[19]);            // SAVE
    }

    @Test
    void testConfigureRuntimeCopiesConfigAndJettyToSourceDir() throws Exception {
        Path sourceDir = tempDir.resolve("idempiere");
        Path productDir = sourceDir.resolve("org.idempiere.p2/target/products/org.adempiere.server.product/linux/gtk/x86_64");
        Files.createDirectories(productDir.resolve("utils"));
        Files.createDirectories(productDir.resolve("jettyhome/etc"));
        Files.writeString(productDir.resolve("console-setup-alt.sh"), "#!/bin/sh\n");

        List<String> capturedStdin = new ArrayList<>();
        DatabaseManager manager = new DatabaseManager();
        manager.sessionLogger = new SessionLogger();
        manager.processRunner = new ProcessRunner() {
            @Override
            public RunResult runWithEnv(Map<String, String> env, String... command) {
                // App connection check & SELECT COUNT(*) FROM ad_client succeed
                return new RunResult(0, "2");
            }

            @Override
            public RunResult runQuietInDirWithEnvAndInput(Path workingDir, Map<String, String> env, String input, String... command) {
                capturedStdin.add(input);
                assertEquals("Y", env.get("CONSOLE_SETUP_BATCH_MODE"));
                try {
                    // Simulate console-setup-alt.sh + ant build.xml outputs
                    Files.writeString(workingDir.resolve("utils/myEnvironment.sh"), "#!/bin/sh\n");
                    Files.writeString(workingDir.resolve("idempiere.properties"), "Connection=CConnection[host=localhost]\n");
                    Files.writeString(workingDir.resolve("idempiereEnv.properties"), "ADEMPIERE_WEB_PORT=9090\n");
                    Files.writeString(workingDir.resolve("hazelcast.xml"), "<hazelcast/>\n");
                    Files.writeString(workingDir.resolve(".idpass"), "secret\n");
                    Files.writeString(workingDir.resolve("jettyhome/etc/jetty-http.xml"), "<Set name=\"port\">9090</Set>\n");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return new RunResult(0, "Changes save successfully.");
            }
        };

        SetupConfig config = new SetupConfig();
        config.setSourceDir(sourceDir);
        config.setDbType("postgresql");
        config.setDbHost("localhost");
        config.setDbPort(5432);
        config.setDbName("idempiere");
        config.setDbUser("adempiere");
        config.setDbPass("adempiere");
        config.setHttpHost("0.0.0.0");
        config.setHttpPort(9090);
        config.setHttpsPort(9443);

        assertTrue(manager.configureRuntime(config, false, false));

        // Verify exact ports and DB Already Exists=Y were sent to console-setup-alt.sh
        assertEquals(1, capturedStdin.size());
        assertTrue(capturedStdin.get(0).contains("\n9090\n9443\nY\n2\n"));

        // Verify all generated files and jettyhome were copied back into sourceDir
        assertTrue(Files.isRegularFile(sourceDir.resolve("idempiere.properties")));
        assertTrue(Files.isRegularFile(sourceDir.resolve("idempiereEnv.properties")));
        assertTrue(Files.isRegularFile(sourceDir.resolve("hazelcast.xml")));
        assertTrue(Files.isRegularFile(sourceDir.resolve(".idpass")));
        assertTrue(Files.isRegularFile(sourceDir.resolve("jettyhome/etc/jetty-http.xml")));
        assertTrue(Files.readString(sourceDir.resolve("jettyhome/etc/jetty-http.xml")).contains("9090"));
    }

    @Test
    void testConfigureRuntimeRefusesEmptyDbWithoutImportSeed() throws Exception {
        Path productDir = tempDir.resolve("prebuilt-server");
        Files.createDirectories(productDir);
        Files.writeString(productDir.resolve("console-setup-alt.sh"), "#!/bin/sh\n");

        DatabaseManager manager = new DatabaseManager();
        manager.sessionLogger = new SessionLogger();
        manager.processRunner = new ProcessRunner() {
            @Override
            public RunResult runWithEnv(Map<String, String> env, String... command) {
                List<String> cmd = List.of(command);
                // Admin connection succeeds, app/ad_client query fails (empty DB)
                if (cmd.contains("postgres")) {
                    return new RunResult(0, "1");
                }
                return new RunResult(1, "database does not exist");
            }
        };

        SetupConfig config = new SetupConfig();
        config.setSourceDir(productDir);
        config.setDbType("postgresql");

        assertNotNull(manager.findProductDirectory(productDir));
        assertFalse(manager.configureRuntime(config, false, false));
    }

    private static class StubProcessRunner extends ProcessRunner {
        private final RunResult runResult;

        private StubProcessRunner(RunResult runResult) {
            this.runResult = runResult;
        }

        @Override
        public RunResult run(String... command) {
            return runResult;
        }

        @Override
        public RunResult runWithEnv(java.util.Map<String, String> env, String... command) {
            return runResult;
        }
    }
}
