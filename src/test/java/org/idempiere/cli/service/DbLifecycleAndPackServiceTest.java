package org.idempiere.cli.service;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.idempiere.cli.commands.IdeCommand;
import org.idempiere.cli.model.DbConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class DbLifecycleAndPackServiceTest {

    @Inject
    DbLifecycleService dbLifecycleService;

    @Inject
    PackService packService;

    @Test
    void testDbConfigAndSnapshotCommandSafety(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("idempiereEnv.properties"), """
                ADEMPIERE_DB_SERVER=127.0.0.1
                ADEMPIERE_DB_PORT=5433
                ADEMPIERE_DB_NAME=idempiere_dev
                ADEMPIERE_DB_USER=adempiere
                ADEMPIERE_DB_PASSWORD=super-secret-value
                """, StandardCharsets.UTF_8);

        DbConfig db = dbLifecycleService.resolveDbConfig(tempDir, null, null, null, null, null);
        assertEquals("127.0.0.1", db.host());
        assertEquals(5433, db.port());
        assertEquals("idempiere_dev", db.name());
        assertEquals("adempiere", db.user());

        // Snapshot name validation blocks traversal
        assertEquals("clean-base", DbLifecycleService.validateSnapshotName("clean-base.dump"));
        assertEquals("clean-base", DbLifecycleService.validateSnapshotName("clean-base.sql"));
        assertThrows(IllegalArgumentException.class, () -> DbLifecycleService.validateSnapshotName("../evil"));
        assertThrows(IllegalArgumentException.class, () -> DbLifecycleService.validateSnapshotName("bad/name"));
        assertEquals("custom", DbLifecycleService.normalizeFormat(null));
        assertEquals("plain", DbLifecycleService.normalizeFormat("plain"));
        assertEquals("plain", DbLifecycleService.normalizeFormat("sql"));
        assertThrows(IllegalArgumentException.class, () -> DbLifecycleService.normalizeFormat("yaml"));

        // Password must never appear in command-line arguments
        Path outDump = tempDir.resolve("snaps/clean-base.dump");
        List<String> snapCmd = dbLifecycleService.buildSnapshotCommand(db, outDump, null);
        assertFalse(String.join(" ", snapCmd).contains("super-secret-value"));
        assertTrue(snapCmd.contains("pg_dump"));
        assertTrue(snapCmd.contains("-Fc"));

        Path outSql = tempDir.resolve("snaps/clean-base.sql");
        List<String> plainSnapCmd = dbLifecycleService.buildSnapshotCommand(db, outSql, null, "plain");
        assertTrue(plainSnapCmd.contains("pg_dump"));
        assertTrue(plainSnapCmd.contains("-Fp"));
        assertTrue(plainSnapCmd.contains("--clean"));
        assertTrue(plainSnapCmd.contains("--no-owner"));
        assertFalse(String.join(" ", plainSnapCmd).contains("super-secret-value"));

        List<String> plainRestoreCmd = dbLifecycleService.buildRestoreCommand(db, outSql, null, "plain");
        assertTrue(plainRestoreCmd.contains("psql"));
        assertTrue(plainRestoreCmd.contains("ON_ERROR_STOP=1"));
        assertTrue(plainRestoreCmd.contains(outSql.toAbsolutePath().toString()));
        assertFalse(String.join(" ", plainRestoreCmd).contains("super-secret-value"));

        List<String> dockerPlainRestoreCmd = dbLifecycleService.buildRestoreCommand(db, outSql, "idempiere-pg", "plain");
        assertTrue(dockerPlainRestoreCmd.contains("psql"));
        assertFalse(String.join(" ", dockerPlainRestoreCmd).contains("super-secret-value"));

        List<String> dockerRestoreCmd = dbLifecycleService.buildRestoreCommand(db, outDump, "idempiere-pg");
        assertTrue(dockerRestoreCmd.get(0).endsWith("docker") || dockerRestoreCmd.get(0).endsWith("docker.exe"));
        assertTrue(dockerRestoreCmd.contains("pg_restore"));
        assertFalse(String.join(" ", dockerRestoreCmd).contains("super-secret-value"));

        // RUN_SyncDBDev.sh detection
        Files.writeString(tempDir.resolve("RUN_SyncDBDev.sh"), "#!/bin/bash\n", StandardCharsets.UTF_8);
        List<String> migrateCmd = dbLifecycleService.buildMigrateCommand(tempDir, null, List.of());
        assertTrue(String.join(" ", migrateCmd).contains("RUN_SyncDBDev.sh"));

        // Snapshot metadata sidecar round-trip for both .dump and .sql (must NEVER persist password)
        Path snapDir = tempDir.resolve("snaps");
        Files.createDirectories(snapDir);
        Path fakeDump = snapDir.resolve("clean-base.dump");
        Files.writeString(fakeDump, "PGDMP", StandardCharsets.UTF_8);
        dbLifecycleService.writeSnapshotMetadata(snapDir, "clean-base", fakeDump, db, "idempiere-pg", tempDir, "custom");
        Path metaFile = snapDir.resolve("clean-base.dump.meta.json");
        assertTrue(Files.isRegularFile(metaFile));
        assertFalse(Files.readString(metaFile, StandardCharsets.UTF_8).contains("super-secret-value"));

        Path fakeSql = snapDir.resolve("clean-plain.sql");
        Files.writeString(fakeSql, "SELECT 1;\n", StandardCharsets.UTF_8);
        dbLifecycleService.writeSnapshotMetadata(snapDir, "clean-plain", fakeSql, db, null, tempDir, "plain");
        assertTrue(Files.isRegularFile(snapDir.resolve("clean-plain.sql.meta.json")));

        List<DbLifecycleService.SnapshotInfo> listed = dbLifecycleService.listSnapshots(snapDir);
        assertEquals(2, listed.size());
        DbLifecycleService.SnapshotInfo customInfo = listed.stream()
                .filter(s -> s.file().getFileName().toString().equals("clean-base.dump"))
                .findFirst().orElseThrow();
        assertNotNull(customInfo.metadata());
        assertEquals("127.0.0.1", customInfo.metadata().dbHost());
        assertEquals(5433, customInfo.metadata().dbPort());
        assertEquals("idempiere_dev", customInfo.metadata().dbName());
        assertEquals("adempiere", customInfo.metadata().dbUser());
        assertEquals("idempiere-pg", customInfo.metadata().dockerContainer());
        assertEquals("custom", customInfo.metadata().format());

        DbLifecycleService.SnapshotInfo plainInfo = listed.stream()
                .filter(s -> s.file().getFileName().toString().equals("clean-plain.sql"))
                .findFirst().orElseThrow();
        assertNotNull(plainInfo.metadata());
        assertEquals("plain", plainInfo.metadata().format());
    }

    @Test
    void testPackNormalizeBuildDiffAndApply(@TempDir Path tempDir) throws Exception {
        String packXmlV1 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <idempiere Version="1.0.0" Name="MyPack" Client="0-SYSTEM-System" UpdateDate="2026-01-01">
                  <AD_Element type="table">
                    <ColumnName>My_Custom_Field</ColumnName>
                    <Name>My Custom Field</Name>
                    <Created>2026-01-01 00:00:00</Created>
                    <Updated>2026-01-01 00:00:00</Updated>
                    <CreatedBy>100</CreatedBy>
                    <UpdatedBy>100</UpdatedBy>
                    <AD_Package_Exp_ID>1000001</AD_Package_Exp_ID>
                  </AD_Element>
                </idempiere>
                """;
        String packXmlV1DifferentTimestamps = """
                <?xml version="1.0" encoding="UTF-8"?>
                <idempiere Client="0-SYSTEM-System" Name="MyPack" Version="1.0.0" UpdateDate="2026-12-26">
                  <AD_Element type="table">
                    <ColumnName>My_Custom_Field</ColumnName>
                    <Name>My Custom Field</Name>
                    <Created>2026-12-26 11:22:33</Created>
                    <Updated>2026-12-26 11:22:33</Updated>
                    <CreatedBy>0</CreatedBy>
                    <UpdatedBy>0</UpdatedBy>
                    <AD_Package_Exp_ID>9999999</AD_Package_Exp_ID>
                  </AD_Element>
                </idempiere>
                """;
        String packXmlV2 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <idempiere Name="MyPack" Version="1.1.0" Client="0-SYSTEM-System">
                  <AD_Element type="table">
                    <ColumnName>My_Custom_Field</ColumnName>
                    <Name>Renamed Custom Field</Name>
                  </AD_Element>
                </idempiere>
                """;

        Path zip1 = createTwoPackZip(tempDir.resolve("MyPack_v1.zip"), "MyPack", packXmlV1);
        Path zip1Alt = createTwoPackZip(tempDir.resolve("MyPack_v1_alt.zip"), "MyPack", packXmlV1DifferentTimestamps);
        Path xml2 = tempDir.resolve("PackOut_v2.xml");
        Files.writeString(xml2, packXmlV2, StandardCharsets.UTF_8);

        // 1. Normalize strips volatile elements/attributes and extracts targetClientId
        Path normalizedDir = tempDir.resolve("2pack/MyPack");
        PackService.NormalizeResult norm = packService.normalize(zip1, normalizedDir);
        assertEquals("MyPack", norm.metadata().packageName());
        assertEquals("0", norm.metadata().targetClientId());
        String normXml = Files.readString(norm.normalizedDescriptorPath(), StandardCharsets.UTF_8);
        assertFalse(normXml.contains("<Created>"));
        assertFalse(normXml.contains("UpdateDate="));
        assertFalse(normXml.contains("AD_Package_Exp_ID"));
        assertTrue(normXml.contains("<ColumnName>My_Custom_Field</ColumnName>"));

        // 2. Diff ignores volatile timestamps/attribute order, detects real AD changes
        assertEquals("", packService.diff(zip1, zip1Alt));
        String realDiff = packService.diff(zip1, xml2);
        assertTrue(realDiff.contains("-     <Name>My Custom Field</Name>"));
        assertTrue(realDiff.contains("+     <Name>Renamed Custom Field</Name>"));

        // 3. Build creates valid <pkg>/dict/PackOut.xml archive
        Path rebuiltZip = packService.buildArchive(normalizedDir, tempDir.resolve("rebuilt.zip"));
        try (ZipFile zf = new ZipFile(rebuiltZip.toFile())) {
            assertNotNull(zf.getEntry("MyPack/dict/PackOut.xml"));
        }
        assertEquals("0", packService.inspectArchive(rebuiltZip).targetClientId());

        // 4. Apply executes full REST PackIn workflow against mock server
        AtomicBoolean uploadedAttachment = new AtomicBoolean(false);
        AtomicReference<String> packinPayload = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/tokens", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                sendJson(ex, 200, "{\"clients\":[{\"id\":0,\"name\":\"System\"}],\"token\":\"step1\"}");
            } else {
                sendJson(ex, 200, "{\"token\":\"scoped-system-jwt\"}");
            }
        });
        server.createContext("/api/v1/auth/roles", ex ->
                sendJson(ex, 200, "{\"roles\":[{\"id\":0,\"name\":\"System Administrator\"}]}"));
        server.createContext("/api/v1/models/AD_Package_Imp_Proc", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/attachments")) {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                uploadedAttachment.set(body.contains("\"data\"") && body.contains("MyPack.zip"));
                sendJson(ex, 200, "{\"status\":\"ok\"}");
            } else {
                sendJson(ex, 201, "{\"id\":1000042}");
            }
        });
        server.createContext("/api/v1/processes/packin", ex -> {
            packinPayload.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, "{\"isError\":false,\"summary\":\"Processed=1, Un-Resolved=0\"}");
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            PackService.ApplyResult applyResult = packService.apply(
                    normalizedDir, baseUrl, "SuperUser", "System", null, null, null,
                    false, true, "IDEMPIERE-9999 test", false);

            assertEquals(1000042, applyResult.recordId());
            assertEquals("0", applyResult.targetClientId());
            assertFalse(applyResult.isError());
            assertTrue(applyResult.summary().contains("Processed=1"));
            assertTrue(uploadedAttachment.get());
            assertTrue(packinPayload.get().contains("\"record-id\":1000042"));
            assertTrue(packinPayload.get().contains("\"logMigrationScript\":true"));
        } finally {
            server.stop(0);
        }

        // 5. AI rules template sanity check
        String agentsMd = IdeCommand.AiInitSubcommand.renderAgentsMd("org.idempiere.mcp.server", true);
        assertTrue(agentsMd.contains("idempiere-cli dev --debug --watch"));
        assertTrue(agentsMd.contains("idempiere-cli pack normalize"));
        assertTrue(agentsMd.contains("idempiere-cli db snapshot"));
    }

    @Test
    void testYamlAndJsonTwoPackNormalizeBuildDiffAndClientDetection(@TempDir Path tempDir) throws IOException {
        String yamlV1 = """
                package:
                  UpdateDate: "2026-01-01"
                  Version: "1.0.0"
                  Name: "YamlFeature"
                  Client: "11-GardenWorld-GardenWorld"
                records:
                  - _type: "AD_Table"
                    _subtype: "table"
                    TableName: "XX_Widget"
                    Created: "2026-01-01 00:00:00"
                    UpdatedBy: "100"
                    _children:
                      - _type: "AD_Column"
                        _subtype: "table"
                        ColumnName: "Name"
                        Updated: "2026-01-01 00:00:00"
                """;
        String yamlV1AltTimestamps = """
                package:
                  Client: "11-GardenWorld-GardenWorld"
                  Name: "YamlFeature"
                  Version: "1.0.0"
                  UpdateDate: "2026-12-26"
                records:
                  - UpdatedBy: "0"
                    Created: "2026-12-26 06:00:00"
                    TableName: "XX_Widget"
                    _subtype: "table"
                    _type: "AD_Table"
                    _children:
                      - ColumnName: "Name"
                        Updated: "2026-12-26 06:00:00"
                        _subtype: "table"
                        _type: "AD_Column"
                """;
        String yamlV2 = """
                package:
                  Name: "YamlFeature"
                  Version: "1.0.0"
                  Client: "11-GardenWorld-GardenWorld"
                records:
                  - _type: "AD_Table"
                    _subtype: "table"
                    TableName: "XX_Widget"
                    _children:
                      - _type: "AD_Column"
                        _subtype: "table"
                        ColumnName: "Description"
                """;

        Path yamlZip1 = createTwoPackZipWithEntry(tempDir.resolve("YamlFeature_v1.zip"), "YamlFeature/dict/PackOut.yaml", yamlV1);
        Path yamlZip1Alt = createTwoPackZipWithEntry(tempDir.resolve("YamlFeature_v1_alt.zip"), "YamlFeature/dict/PackOut.yaml", yamlV1AltTimestamps);
        Path yamlFile2 = tempDir.resolve("PackOut.yaml");
        Files.writeString(yamlFile2, yamlV2, StandardCharsets.UTF_8);

        // Normalize YAML 2Pack
        Path normYamlDir = tempDir.resolve("2pack/YamlFeature");
        PackService.NormalizeResult res = packService.normalize(yamlZip1, normYamlDir);
        assertEquals(PackService.PackFormat.YAML, res.metadata().format());
        assertEquals("YamlFeature", res.metadata().packageName());
        assertEquals("11", res.metadata().targetClientId());
        assertTrue(res.normalizedDescriptorPath().endsWith(Path.of("dict", "PackOut.yaml")));
        String normYamlText = Files.readString(res.normalizedDescriptorPath(), StandardCharsets.UTF_8);
        assertFalse(normYamlText.contains("UpdateDate"));
        assertFalse(normYamlText.contains("Created"));
        assertFalse(normYamlText.contains("UpdatedBy"));
        assertTrue(normYamlText.contains("_type: AD_Table"));

        // Diff ignores timestamps and key order, catches real column change
        assertEquals("", packService.diff(yamlZip1, yamlZip1Alt));
        String yamlDiff = packService.diff(yamlZip1, yamlFile2);
        assertTrue(yamlDiff.contains("-     ColumnName: Name"));
        assertTrue(yamlDiff.contains("+     ColumnName: Description"));

        // Build produces valid <pkg>/dict/PackOut.yaml ZIP and inspectArchive auto-detects client 11
        Path rebuiltYamlZip = packService.buildArchive(normYamlDir, tempDir.resolve("rebuilt-yaml.zip"));
        try (ZipFile zf = new ZipFile(rebuiltYamlZip.toFile())) {
            assertNotNull(zf.getEntry("YamlFeature/dict/PackOut.yaml"));
        }
        PackService.PackMetadata inspectedYaml = packService.inspectArchive(rebuiltYamlZip);
        assertEquals(PackService.PackFormat.YAML, inspectedYaml.format());
        assertEquals("11", inspectedYaml.targetClientId());

        // JSON 2Pack smoke check
        String jsonPack = """
                {
                  "package": { "Name": "JsonFeature", "Version": "1.0.0", "Client": "0-SYSTEM-System", "UpdateDate": "2026-01-01" },
                  "records": [{ "_type": "AD_Element", "ColumnName": "XX_Code", "Created": "2026-01-01" }]
                }
                """;
        Path jsonZip = createTwoPackZipWithEntry(tempDir.resolve("JsonFeature.zip"), "JsonFeature/dict/PackOut.json", jsonPack);
        PackService.PackMetadata inspectedJson = packService.inspectArchive(jsonZip);
        assertEquals(PackService.PackFormat.JSON, inspectedJson.format());
        assertEquals("0", inspectedJson.targetClientId());
        PackService.NormalizeResult jsonNorm = packService.normalize(jsonZip, tempDir.resolve("2pack/JsonFeature"));
        String normJsonText = Files.readString(jsonNorm.normalizedDescriptorPath(), StandardCharsets.UTF_8);
        assertFalse(normJsonText.contains("UpdateDate"));
        assertFalse(normJsonText.contains("Created"));
        assertTrue(normJsonText.contains("\"ColumnName\" : \"XX_Code\""));
    }

    private static Path createTwoPackZip(Path zipPath, String pkgName, String xml) throws IOException {
        return createTwoPackZipWithEntry(zipPath, pkgName + "/dict/PackOut.xml", xml);
    }

    private static Path createTwoPackZipWithEntry(Path zipPath, String entryName, String content) throws IOException {
        try (OutputStream fos = Files.newOutputStream(zipPath);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return zipPath;
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
