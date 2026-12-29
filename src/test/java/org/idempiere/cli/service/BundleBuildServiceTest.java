package org.idempiere.cli.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BundleBuildServiceTest {

    @Test
    void testResolveSourceDirsReadsBuildPropertiesAndDetectsWebInfSrcStale(@TempDir Path tempDir) throws Exception {
        Path zkModule = tempDir.resolve("org.adempiere.ui.zk");
        Path webInfSrcPkg = zkModule.resolve("WEB-INF/src/org/adempiere/webui");
        Path classesPkg = zkModule.resolve("target/classes/org/adempiere/webui");
        Files.createDirectories(webInfSrcPkg);
        Files.createDirectories(classesPkg);
        Files.writeString(zkModule.resolve("build.properties"), "source.. = WEB-INF/src/\n", StandardCharsets.UTF_8);

        Path javaFile = webInfSrcPkg.resolve("Sample.java");
        Path classFile = classesPkg.resolve("Sample.class");
        Files.writeString(javaFile, "class Sample {}", StandardCharsets.UTF_8);
        Files.writeString(classFile, "cls", StandardCharsets.UTF_8);

        long now = System.currentTimeMillis();
        Files.setLastModifiedTime(javaFile, FileTime.fromMillis(now - 5_000));
        Files.setLastModifiedTime(classFile, FileTime.fromMillis(now));

        List<Path> dirs = DevConfigService.resolveSourceDirs(zkModule);
        assertEquals(List.of(zkModule.resolve("WEB-INF/src").toAbsolutePath().normalize()), dirs);

        DevConfigService configService = new DevConfigService();
        assertFalse(configService.isModuleStale(zkModule));

        // Touching WEB-INF/src/.../Sample.java newer than target/classes marks module stale
        Files.setLastModifiedTime(javaFile, FileTime.fromMillis(now + 5_000));
        assertTrue(configService.isModuleStale(zkModule));

        // WatchStateService.findNewestSourceMtimeMs also sees WEB-INF/src
        WatchStateService watchStateService = new WatchStateService();
        assertTrue(watchStateService.findNewestSourceMtimeMs(zkModule) >= now + 4_000);
    }

    @Test
    void testBuildExternalPluginCommandIncludesCoreRepositoryUrl(@TempDir Path tempDir) throws Exception {
        Path coreRoot = tempDir.resolve("idempiere");
        Path p2Repo = coreRoot.resolve("org.idempiere.p2/target/repository");
        Files.createDirectories(p2Repo);
        Path mvnw = coreRoot.resolve("mvnw");
        Files.writeString(mvnw, "#!/bin/sh\n", StandardCharsets.UTF_8);
        mvnw.toFile().setExecutable(true);

        Path restRoot = tempDir.resolve("idempiere-rest");
        Path restParent = restRoot.resolve("com.trekglobal.idempiere.extensions.parent");
        Path restPlugin = restRoot.resolve("com.trekglobal.idempiere.rest.api");
        Files.createDirectories(restParent);
        Files.createDirectories(restPlugin);
        Files.writeString(restRoot.resolve("pom.xml"),
                "<project><modules><module>com.trekglobal.idempiere.rest.api</module></modules></project>\n",
                StandardCharsets.UTF_8);
        Files.writeString(restParent.resolve("pom.xml"),
                "<project><properties><idempiere.core.repository.url>file:///../../iDempiere/org.idempiere.p2/target/repository</idempiere.core.repository.url></properties></project>\n",
                StandardCharsets.UTF_8);
        Files.writeString(restPlugin.resolve("pom.xml"), "<project/>\n", StandardCharsets.UTF_8);

        BundleBuildService buildService = new BundleBuildService();
        buildService.manifestReader = new OsgiManifestReader();

        List<String> cmd = buildService.buildExternalPluginCommand(restPlugin, coreRoot, true);
        assertEquals(mvnw.toAbsolutePath().normalize().toString(), cmd.get(0));
        assertTrue(cmd.contains("test-compile"));
        assertTrue(cmd.contains("-o"));
        assertTrue(cmd.contains("-pl"));
        assertTrue(cmd.contains("com.trekglobal.idempiere.rest.api"));
        assertTrue(cmd.contains("-am"));
        assertTrue(cmd.stream().anyMatch(a -> a.equals("-Didempiere.core.repository.url=" + p2Repo.toUri())));
    }

    @Test
    void testResolveCoreReactorModulesIncludesImportPackageAndFragmentHost(@TempDir Path tempDir) throws Exception {
        Path coreRoot = tempDir.resolve("idempiere");
        Files.createDirectories(coreRoot.resolve("org.idempiere.p2.targetplatform"));
        Files.createDirectories(coreRoot.resolve("org.apache.ecs"));

        // Sibling exporting a package consumed only via Import-Package
        Path provider = coreRoot.resolve("org.idempiere.provider");
        Files.createDirectories(provider.resolve("META-INF"));
        Files.writeString(provider.resolve("pom.xml"), "<project/>\n", StandardCharsets.UTF_8);
        Files.writeString(provider.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.idempiere.provider\nExport-Package: org.idempiere.api\n",
                StandardCharsets.UTF_8);

        // Host bundle importing org.idempiere.api
        Path host = coreRoot.resolve("org.adempiere.host");
        Files.createDirectories(host.resolve("META-INF"));
        Files.writeString(host.resolve("pom.xml"), "<project/>\n", StandardCharsets.UTF_8);
        Files.writeString(host.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.adempiere.host\nImport-Package: org.idempiere.api\n",
                StandardCharsets.UTF_8);

        // Fragment attached to org.adempiere.host
        Path frag = coreRoot.resolve("org.adempiere.host.frag");
        Files.createDirectories(frag.resolve("META-INF"));
        Files.writeString(frag.resolve("pom.xml"), "<project/>\n", StandardCharsets.UTF_8);
        Files.writeString(frag.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.adempiere.host.frag\nFragment-Host: org.adempiere.host\n",
                StandardCharsets.UTF_8);

        BundleBuildService buildService = new BundleBuildService();
        buildService.manifestReader = new OsgiManifestReader();

        Set<String> modules = buildService.resolveCoreReactorModules(coreRoot, List.of(frag));
        assertTrue(modules.contains("org.idempiere.p2.targetplatform"));
        assertTrue(modules.contains("org.apache.ecs"));
        assertTrue(modules.contains("org.adempiere.host"));
        assertTrue(modules.contains("org.idempiere.provider"));
        assertTrue(modules.contains("org.adempiere.host.frag"));
    }
}
