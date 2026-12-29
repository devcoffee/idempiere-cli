package org.idempiere.cli.service;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class DevConfigAndOverlayTest {

    @Inject
    DevConfigService devConfigService;

    @Inject
    EquinoxOverlayService overlayService;

    @Test
    void testBuildOverlayMergesP2SourceAndCoreOverrideWithoutMutatingBase(@TempDir Path tempDir) throws IOException {
        // 1. Create fake iDempiere core checkout + built server product
        Path idempiereRoot = tempDir.resolve("idempiere");
        Path productDir = idempiereRoot.resolve("org.idempiere.p2/target/products/org.adempiere.server.product/linux/gtk/x86_64");
        Path pluginsDir = productDir.resolve("plugins");
        Path simpleCfgDir = productDir.resolve("configuration/org.eclipse.equinox.simpleconfigurator");
        Files.createDirectories(pluginsDir);
        Files.createDirectories(simpleCfgDir);
        Files.createDirectories(idempiereRoot.resolve("jettyhome/etc"));
        Files.writeString(idempiereRoot.resolve("hazelcast.xml"), "<hazelcast/>");

        OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.eclipse.equinox.launcher_1.6.500.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.eclipse.equinox.launcher\nBundle-Version: 1.6.500\n");
        OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.eclipse.osgi_3.18.500.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.eclipse.osgi\nBundle-Version: 3.18.500\n");
        OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.adempiere.base_14.0.0.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.adempiere.base\nBundle-Version: 14.0.0\n");
        OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.eclipse.equinox.console_1.4.500.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.eclipse.equinox.console\nBundle-Version: 1.4.500\n");

        String originalBundlesInfo = """
                #encoding=UTF-8
                #version=1
                org.eclipse.osgi,3.18.500,plugins/org.eclipse.osgi_3.18.500.jar,-1,true
                org.adempiere.base,14.0.0,plugins/org.adempiere.base_14.0.0.jar,4,false
                org.eclipse.equinox.console,1.4.500,plugins/org.eclipse.equinox.console_1.4.500.jar,4,false
                """;
        Path baseBundlesInfo = simpleCfgDir.resolve("bundles.info");
        Files.writeString(baseBundlesInfo, originalBundlesInfo, StandardCharsets.UTF_8);

        Files.writeString(productDir.resolve("configuration/config.ini"), """
                osgi.framework=file\\:plugins/org.eclipse.osgi_3.18.500.jar
                osgi.bundles=reference\\:file\\:org.eclipse.equinox.simpleconfigurator_1.4.300.jar@1\\:start
                org.eclipse.equinox.simpleconfigurator.configUrl=file\\:org.eclipse.equinox.simpleconfigurator/bundles.info
                osgi.checkConfiguration=true
                """, StandardCharsets.UTF_8);

        // Local core module (org.adempiere.base)
        Path baseSrcModule = idempiereRoot.resolve("org.adempiere.base");
        Files.createDirectories(baseSrcModule.resolve("META-INF"));
        Files.createDirectories(baseSrcModule.resolve("src"));
        Files.createDirectories(baseSrcModule.resolve("target/classes"));
        Files.writeString(baseSrcModule.resolve("META-INF/MANIFEST.MF"), """
                Manifest-Version: 1.0
                Bundle-SymbolicName: org.adempiere.base
                Bundle-Version: 14.0.0.qualifier
                Bundle-ClassPath: ., lib/bsh.jar
                """, StandardCharsets.UTF_8);

        // 2. Create fake p2 repo (REST plugin + transitive lib + source bundle that must be skipped)
        Path restP2 = tempDir.resolve("idempiere-rest/p2/repository/plugins");
        Files.createDirectories(restP2);
        OsgiManifestReaderTest.createJarWithManifest(
                restP2.resolve("com.trekglobal.idempiere.rest.api_1.0.0.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: com.trekglobal.idempiere.rest.api\nBundle-Version: 1.0.0\n");
        OsgiManifestReaderTest.createJarWithManifest(
                restP2.resolve("org.example.extra.lib_2.1.0.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.example.extra.lib\nBundle-Version: 2.1.0\n");
        OsgiManifestReaderTest.createJarWithManifest(
                restP2.resolve("org.example.extra.lib.source_2.1.0.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.example.extra.lib.source\nBundle-Version: 2.1.0\n"
                        + "Eclipse-SourceBundle: org.example.extra.lib;version=\"2.1.0\"\n");

        // 3. Create fake local source plugin (MCP server)
        Path mcpPlugin = tempDir.resolve("idempiere-mcp/org.idempiere.mcp.server");
        Files.createDirectories(mcpPlugin.resolve("META-INF"));
        Files.createDirectories(mcpPlugin.resolve("target/classes"));
        Files.writeString(mcpPlugin.resolve("META-INF/MANIFEST.MF"), """
                Manifest-Version: 1.0
                Bundle-SymbolicName: org.idempiere.mcp.server
                Bundle-Version: 1.0.0.qualifier
                Require-Bundle: org.adempiere.base
                """, StandardCharsets.UTF_8);

        // 4. Write idempiere.dev.yaml (no coreOverrides needed: local core modules auto-mount from source)
        Path devYaml = tempDir.resolve("idempiere.dev.yaml");
        Files.writeString(devYaml, """
                runtime:
                  idempiere: ./idempiere
                  jdwp:
                    port: 5005
                    suspend: false
                  osgiConsolePort: 12612
                plugins:
                  - id: com.trekglobal.idempiere.rest.api
                    source: p2:file://./idempiere-rest/p2/repository
                    startLevel: 5
                    autoStart: true
                  - id: org.idempiere.mcp.server
                    path: ./idempiere-mcp/org.idempiere.mcp.server
                    startLevel: 5
                    autoStart: true
                env:
                  MCP_CORS_ORIGIN: "*"
                """, StandardCharsets.UTF_8);

        DevConfig config = devConfigService.load(devYaml);
        DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(config);
        assertEquals(idempiereRoot.toAbsolutePath().normalize(), runtime.workDir());

        EquinoxOverlayService.OverlayResult overlay = overlayService.buildOverlay(config, runtime);

        // Verify base product bundles.info was NOT mutated
        assertEquals(originalBundlesInfo, Files.readString(baseBundlesInfo, StandardCharsets.UTF_8));

        // Verify overlay bundles.info
        String biText = Files.readString(overlay.bundlesInfoPath(), StandardCharsets.UTF_8);
        assertTrue(biText.contains("org.eclipse.equinox.console,1.4.500,"), "Console bundle should be present");
        assertTrue(biText.contains("org.eclipse.equinox.console,1.4.500,"
                + EquinoxOverlayService.toEquinoxFileUri(pluginsDir.resolve("org.eclipse.equinox.console_1.4.500.jar"), false)
                + ",4,true"), "Console bundle should be auto-started when osgiConsolePort > 0");
        assertTrue(biText.contains("com.trekglobal.idempiere.rest.api,1.0.0,"), "REST plugin should be added");
        assertTrue(biText.contains(",5,true"), "Declared plugins should start at level 5 autoStart=true");
        assertTrue(biText.contains("org.example.extra.lib,2.1.0,"), "Net-new transitive p2 bundle should be added");
        assertFalse(biText.contains("org.example.extra.lib.source"), "Source bundles must be excluded from bundles.info");
        assertTrue(biText.contains("org.adempiere.base,14.0.0.qualifier,"
                + EquinoxOverlayService.toEquinoxFileUri(baseSrcModule, true)), "Local core module should auto-mount from source");
        assertEquals(1, overlay.mountedCoreBundleCount());
        assertTrue(biText.contains("org.idempiere.mcp.server,1.0.0.qualifier,"
                + EquinoxOverlayService.toEquinoxFileUri(mcpPlugin, true) + ",5,true"));

        // Verify dev.properties
        String devProps = Files.readString(overlay.devPropertiesPath(), StandardCharsets.UTF_8);
        assertTrue(devProps.contains("org.adempiere.base=target/classes,lib/bsh.jar"));
        assertTrue(devProps.contains("org.idempiere.mcp.server=target/classes"));

        // Verify launch command in debug mode
        List<String> cmd = overlayService.buildLaunchCommand(config, runtime, overlay, true, true, 5005, true);
        String joined = String.join(" ", cmd);
        assertTrue(joined.contains("-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=*:5005"));
        assertTrue(joined.contains("-Djetty.http.idleTimeout=3600000"));
        assertTrue(joined.contains("-Dosgi.console=localhost:12612"));
        assertTrue(joined.contains("-configuration " + overlay.configurationDir()));
        assertTrue(joined.contains("-dev " + overlay.devPropertiesPath().toUri()));
        assertTrue(joined.contains("-clean"));
    }

    @Test
    void testDiscoverWorkspaceAndRenderDevYaml(@TempDir Path tempDir) throws IOException {
        // Core checkout
        Path core = tempDir.resolve("idempiere");
        Files.createDirectories(core.resolve("org.idempiere.p2"));
        Files.createDirectories(core.resolve("org.adempiere.base/META-INF"));

        // Multi-module plugin with built p2 repo (should be discovered as p2: source, not duplicated as path:)
        Path restRepo = tempDir.resolve("idempiere-rest");
        Files.createDirectories(restRepo.resolve("com.trekglobal.idempiere.rest.api/META-INF"));
        Files.writeString(restRepo.resolve("com.trekglobal.idempiere.rest.api/META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: com.trekglobal.idempiere.rest.api\nBundle-Version: 1.0.0\n");
        Path restP2Plugins = restRepo.resolve("com.trekglobal.idempiere.extensions.p2/target/repository/plugins");
        Files.createDirectories(restP2Plugins);
        OsgiManifestReaderTest.createJarWithManifest(
                restP2Plugins.resolve("com.trekglobal.idempiere.rest.api_1.0.0.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: com.trekglobal.idempiere.rest.api\nBundle-Version: 1.0.0\n");

        // Local source plugin without p2 repo (should be discovered as path:)
        Path mcpRepo = tempDir.resolve("idempiere-mcp/org.idempiere.mcp.server");
        Files.createDirectories(mcpRepo.resolve("META-INF"));
        Files.writeString(mcpRepo.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.idempiere.mcp.server\nBundle-Version: 1.0.0.qualifier\n");

        // Test bundle (should be skipped during auto-scan)
        Path testBundle = tempDir.resolve("idempiere-mcp/org.idempiere.mcp.server.test");
        Files.createDirectories(testBundle.resolve("META-INF"));
        Files.writeString(testBundle.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.idempiere.mcp.server.test\nBundle-Version: 1.0.0.qualifier\n");

        // Unrelated plugin in same workspace (must be ignored by default and by scoped target list)
        Path otherPlugin = tempDir.resolve("unrelated-plugin");
        Files.createDirectories(otherPlugin.resolve("META-INF"));
        Files.writeString(otherPlugin.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.example.unrelated\nBundle-Version: 1.0.0\n");

        // 1. Default (scanAll=false, no targets) does NOT scan subfolders
        DevConfigService.DiscoveryResult defaultDiscovery = devConfigService.discoverWorkspace(
                tempDir, null, List.of(), List.of(), List.of(), false, List.of());
        assertEquals(core.toAbsolutePath().normalize(), defaultDiscovery.idempiereDir());
        assertTrue(defaultDiscovery.plugins().isEmpty());

        // 2. Scoped targets scan ONLY idempiere, idempiere-rest, idempiere-mcp (skipping unrelated-plugin)
        DevConfigService.DiscoveryResult discovery = devConfigService.discoverWorkspace(
                tempDir, null, List.of(), List.of(),
                List.of(Path.of("idempiere"), Path.of("idempiere-rest"), Path.of("idempiere-mcp")),
                false, List.of());

        assertEquals(core.toAbsolutePath().normalize(), discovery.idempiereDir());
        assertEquals(2, discovery.plugins().size());
        assertTrue(discovery.plugins().stream().anyMatch(p ->
                "com.trekglobal.idempiere.rest.api".equals(p.id()) && p.source() != null && p.source().startsWith("p2:file://")));
        assertTrue(discovery.plugins().stream().anyMatch(p ->
                "org.idempiere.mcp.server".equals(p.id()) && "./idempiere-mcp/org.idempiere.mcp.server".equals(p.path())));
        assertFalse(discovery.plugins().stream().anyMatch(p -> "org.example.unrelated".equals(p.id())));

        String yaml = devConfigService.renderDevYaml(tempDir, discovery, 5005, 12612);
        Path generated = tempDir.resolve("idempiere.dev.yaml");
        Files.writeString(generated, yaml, StandardCharsets.UTF_8);

        // Verify the rendered YAML parses cleanly back through DevConfigService.load()
        DevConfig reloaded = devConfigService.load(generated);
        assertEquals("./idempiere", reloaded.getRuntime().getIdempiere());
        assertEquals(2, reloaded.getPlugins().size());
    }

    @Test
    void testIsModuleStaleDetectsMissingOrOutdatedClasses(@TempDir Path tempDir) throws IOException {
        Path mod = tempDir.resolve("org.adempiere.base");
        Path javaFile = mod.resolve("src/org/compiere/Demo.java");
        Path classFile = mod.resolve("target/classes/org/compiere/Demo.class");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, "package org.compiere; class Demo {}", StandardCharsets.UTF_8);

        // Missing target/classes -> stale
        assertTrue(devConfigService.isModuleStale(mod));

        // Class newer than Java -> up to date
        Files.createDirectories(classFile.getParent());
        Files.writeString(classFile, "bytecode", StandardCharsets.UTF_8);
        long now = System.currentTimeMillis();
        Files.setLastModifiedTime(javaFile, java.nio.file.attribute.FileTime.fromMillis(now - 5000));
        Files.setLastModifiedTime(classFile, java.nio.file.attribute.FileTime.fromMillis(now));
        assertFalse(devConfigService.isModuleStale(mod));

        // Java newer than Class (e.g. after git pull / committed edit) -> stale
        Files.setLastModifiedTime(javaFile, java.nio.file.attribute.FileTime.fromMillis(now + 5000));
        assertTrue(devConfigService.isModuleStale(mod));
    }
}
