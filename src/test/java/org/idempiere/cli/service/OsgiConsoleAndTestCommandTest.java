package org.idempiere.cli.service;

import org.idempiere.cli.commands.TestCommand;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OsgiConsoleAndTestCommandTest {

    @Test
    void testParseSsOutputAndStripTelnetBytes() {
        byte[] raw = new byte[]{
                (byte) 0xFF, (byte) 0xFD, 0x01,
                'o', 's', 'g', 'i', '>', ' ', 'o', 'k'
        };
        assertEquals("osgi> ok", OsgiConsoleClient.stripTelnetNegotiation(raw));

        String ss = """
                Framework is launched.
                id\tState       Bundle
                0\tACTIVE      org.eclipse.osgi_3.18.500.v20230801-1826
                389\tACTIVE      com.trekglobal.idempiere.rest.api_1.0.0.202611060709
                390\tINSTALLED   org.idempiere.mcp.server_1.0.0.qualifier
                """;
        List<OsgiConsoleClient.BundleStatus> bundles = OsgiConsoleClient.parseSsOutput(ss);
        assertEquals(3, bundles.size());
        assertEquals(0, bundles.get(0).id());
        assertEquals("ACTIVE", bundles.get(0).state());
        assertTrue(bundles.get(0).isActiveOrResolved());
        assertEquals(390, bundles.get(2).id());
        assertTrue(bundles.get(2).isInstalledOnly());
    }

    @Test
    void testBuildCoreAndPluginTestCommands() {
        List<String> coreCmd = TestCommand.buildTestCommand("./mvnw", true, "PoExporterTest#testExport", true, 5006, true);
        assertTrue(coreCmd.contains("integration-test"));
        assertTrue(coreCmd.contains("-o"));
        assertTrue(coreCmd.contains("-DskipTests=false"));
        assertTrue(coreCmd.contains("-Dtest=PoExporterTest#testExport"));
        assertTrue(coreCmd.contains("-DdebugPort=5006"));
        assertTrue(coreCmd.contains("-pl"));
        assertTrue(coreCmd.contains(TestCommand.CORE_TEST_REACTOR_MODULES));

        List<String> pluginCmd = TestCommand.buildTestCommand("./mvnw", false, null, false, 5006, false);
        assertFalse(pluginCmd.contains("-pl"));
        assertFalse(pluginCmd.contains("-DdebugPort=5006"));

        assertEquals("idempiere-core", TestCommand.resolveLockKey(true, java.nio.file.Path.of("idempiere"), null));
        assertEquals("my-plugin", TestCommand.resolveLockKey(false, java.nio.file.Path.of("my-plugin"), null));

        org.idempiere.cli.model.DevConfig cfg = new org.idempiere.cli.model.DevConfig();
        cfg.getRuntime().getJdwp().setPort(5015);
        assertEquals(5016, TestCommand.resolveTestDebugPort(null, cfg));
        assertEquals(5020, TestCommand.resolveTestDebugPort(5020, cfg));
        assertEquals(5006, TestCommand.resolveTestDebugPort(null, null));
    }

    @Test
    void testBuildUpdateAndRefreshCommandsStopsBeforeUpdate() {
        assertEquals(
                List.of("stop 2849", "update 2849", "refresh 2849", "start 2849", "diag 2849"),
                OsgiConsoleClient.buildUpdateAndRefreshCommands(2849, true, true));
        assertEquals(
                List.of("update 2849", "refresh 2849", "start 2849", "diag 2849"),
                OsgiConsoleClient.buildUpdateAndRefreshCommands(2849, false, true));
        assertEquals(
                List.of("update 281", "refresh 281", "diag 281"),
                OsgiConsoleClient.buildUpdateAndRefreshCommands(281, false, false));
    }
}
