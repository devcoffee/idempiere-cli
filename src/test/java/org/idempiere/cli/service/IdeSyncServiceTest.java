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

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class IdeSyncServiceTest {

    @Inject
    DevConfigService devConfigService;

    @Inject
    IdeSyncService ideSyncService;

    @Test
    void testSyncAndRestoreClasspathAndEditorConfigs(@TempDir Path tempDir) throws IOException {
        Path idempiereRoot = tempDir.resolve("idempiere");
        Path productDir = idempiereRoot.resolve("org.idempiere.p2/target/products/org.adempiere.server.product/linux/gtk/x86_64");
        Path pluginsDir = productDir.resolve("plugins");
        Files.createDirectories(pluginsDir);
        Files.createDirectories(productDir.resolve("configuration/org.eclipse.equinox.simpleconfigurator"));
        Files.writeString(productDir.resolve("configuration/org.eclipse.equinox.simpleconfigurator/bundles.info"),
                "#version=1\n", StandardCharsets.UTF_8);
        Files.writeString(productDir.resolve("configuration/config.ini"), "osgi.checkConfiguration=true\n",
                StandardCharsets.UTF_8);

        OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.eclipse.equinox.launcher_1.6.500.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.eclipse.equinox.launcher\nBundle-Version: 1.6.500\n");
        OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.eclipse.osgi_3.18.500.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.eclipse.osgi\nBundle-Version: 3.18.500\n"
                        + "Export-Package: org.osgi.framework;version=\"1.10.0\"\n");
        Path baseJar = OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.adempiere.base_14.0.0.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.adempiere.base\nBundle-Version: 14.0.0\n");
        Path dsAnnotationsJar = OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.osgi.service.component.annotations_1.5.1.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.osgi.service.component.annotations\nBundle-Version: 1.5.1\n");
        Path gsonJar = OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("com.google.gson_2.9.0.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: com.google.gson\nBundle-Version: 2.9.0\n"
                        + "Export-Package: com.google.gson;version=\"2.9.0\"\n");
        Path servletHostJar = OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.eclipse.jetty.servlet-api_4.0.6.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.eclipse.jetty.servlet-api\nBundle-Version: 4.0.6\n");
        OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.eclipse.jetty.servlet-api.capability_4.0.6.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.eclipse.jetty.servlet-api.capability\nBundle-Version: 4.0.6\n"
                        + "Fragment-Host: org.eclipse.jetty.servlet-api\n"
                        + "Export-Package: javax.servlet.http;version=\"4.0.6\"\n");
        Path timestampedLibFragmentJar = OsgiManifestReaderTest.createJarWithManifest(
                pluginsDir.resolve("org.adempiere.base.libfragment_14.0.0.202612261444.jar"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.adempiere.base.libfragment\nBundle-Version: 14.0.0.202612261444\n"
                        + "Fragment-Host: org.adempiere.base\n");

        // Library-only local core fragment (no src/ or target/classes, only Bundle-ClassPath: ., lib/extra.jar)
        Path libFragmentModule = idempiereRoot.resolve("org.adempiere.base.libfragment");
        Files.createDirectories(libFragmentModule.resolve("META-INF"));
        Files.createDirectories(libFragmentModule.resolve("lib"));
        Path localExtraJar = OsgiManifestReaderTest.createJarWithManifest(
                libFragmentModule.resolve("lib/extra.jar"),
                "Manifest-Version: 1.0\n");
        Files.writeString(libFragmentModule.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.adempiere.base.libfragment\nBundle-Version: 14.0.0.qualifier\n"
                        + "Fragment-Host: org.adempiere.base\nBundle-ClassPath: ., lib/extra.jar\n");
        Files.writeString(libFragmentModule.resolve(".classpath"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <classpath>
                \t<classpathentry kind="con" path="org.eclipse.jdt.launching.JRE_CONTAINER"/>
                \t<classpathentry kind="con" path="org.eclipse.pde.core.requiredPlugins"/>
                \t<classpathentry exported="true" kind="lib" path="lib/extra.jar"/>
                \t<classpathentry kind="output" path="bin"/>
                </classpath>
                """, StandardCharsets.UTF_8);

        // Provide a local core source module for org.adempiere.base (with src/ and PDE .classpath)
        Path baseModule = idempiereRoot.resolve("org.adempiere.base");
        Files.createDirectories(baseModule.resolve("META-INF"));
        Files.createDirectories(baseModule.resolve("src"));
        Files.createDirectories(baseModule.resolve("target/classes"));
        Files.writeString(baseModule.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.adempiere.base\nBundle-Version: 14.0.0.qualifier\n"
                        + "Import-Package: com.google.gson;version=\"[2.9.0,3.0.0)\"\n");
        String originalBaseClasspath = """
                <?xml version="1.0" encoding="UTF-8"?>
                <classpath>
                \t<classpathentry kind="con" path="org.eclipse.jdt.launching.JRE_CONTAINER"/>
                \t<classpathentry kind="con" path="org.eclipse.pde.core.requiredPlugins"/>
                \t<classpathentry kind="src" path="src"/>
                \t<classpathentry kind="output" path="target/classes"/>
                </classpath>
                """;
        Path baseClasspathFile = baseModule.resolve(".classpath");
        Files.writeString(baseClasspathFile, originalBaseClasspath, StandardCharsets.UTF_8);
        // Pre-existing .settings/org.eclipse.jdt.core.prefs on baseModule must never be overwritten or deleted
        Path existingBasePrefs = baseModule.resolve(".settings/org.eclipse.jdt.core.prefs");
        Files.createDirectories(existingBasePrefs.getParent());
        String originalBasePrefs = "eclipse.preferences.version=1\ncustom.user.pref=keep\n";
        Files.writeString(existingBasePrefs, originalBasePrefs, StandardCharsets.UTF_8);

        // Local plugin with PDE .classpath
        Path pluginDir = tempDir.resolve("my-plugin");
        Files.createDirectories(pluginDir.resolve("META-INF"));
        Files.createDirectories(pluginDir.resolve("src"));
        Files.writeString(pluginDir.resolve("META-INF/MANIFEST.MF"), """
                Manifest-Version: 1.0
                Bundle-SymbolicName: org.example.myplugin
                Bundle-Version: 1.0.0.qualifier
                Require-Bundle: org.adempiere.base
                Import-Package: com.google.gson;version="[2.9.0,3.0.0)",
                 javax.servlet.http;version="[4.0.0,5.0.0)",
                 org.osgi.framework;version="1.3.0"
                """, StandardCharsets.UTF_8);

        String originalClasspath = """
                <?xml version="1.0" encoding="UTF-8"?>
                <classpath>
                \t<classpathentry kind="con" path="org.eclipse.jdt.launching.JRE_CONTAINER"/>
                \t<classpathentry kind="con" path="org.eclipse.pde.core.requiredPlugins"/>
                \t<classpathentry kind="src" path="src"/>
                \t<classpathentry kind="output" path="target/classes"/>
                </classpath>
                """;
        Path classpathFile = pluginDir.resolve(".classpath");
        Files.writeString(classpathFile, originalClasspath, StandardCharsets.UTF_8);

        Path devYaml = tempDir.resolve("idempiere.dev.yaml");
        Files.writeString(devYaml, """
                runtime:
                  idempiere: ./idempiere
                  jdwp:
                    port: 5005
                plugins:
                  - id: org.example.myplugin
                    path: ./my-plugin
                """, StandardCharsets.UTF_8);

        DevConfig config = devConfigService.load(devYaml);
        DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(config);

        // 1. Default/IDEA-only sync must generate .idea/ without touching tracked .classpath files
        IdeSyncService.SyncResult ideaOnly = ideSyncService.sync(config, runtime, "idea", "idempiere-dev.code-workspace");
        assertTrue(ideaOnly.syncedClasspaths().isEmpty(), "--ide=idea must not modify .classpath files");
        assertEquals(originalBaseClasspath, Files.readString(baseClasspathFile, StandardCharsets.UTF_8));
        assertEquals(originalClasspath, Files.readString(classpathFile, StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/modules.xml")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/modules/org.example.myplugin.iml")));

        // 2. Eclipse-only sync generates Remote Java Application .launch files without touching .classpath
        IdeSyncService.SyncResult eclipseOnly = ideSyncService.sync(config, runtime, "eclipse", "idempiere-dev.code-workspace");
        assertTrue(eclipseOnly.syncedClasspaths().isEmpty(), "--ide=eclipse must not modify .classpath files");
        assertEquals(originalBaseClasspath, Files.readString(baseClasspathFile, StandardCharsets.UTF_8));
        assertEquals(originalClasspath, Files.readString(classpathFile, StandardCharsets.UTF_8));
        Path serverLaunch = tempDir.resolve(".eclipse/Attach_iDempiere_Server_5005.launch");
        Path testLaunch = tempDir.resolve(".eclipse/Attach_iDempiere_Tests_5006.launch");
        assertTrue(Files.isRegularFile(serverLaunch));
        assertTrue(Files.isRegularFile(testLaunch));
        String serverLaunchXml = Files.readString(serverLaunch, StandardCharsets.UTF_8);
        assertTrue(serverLaunchXml.contains("org.eclipse.jdt.launching.remoteJavaApplication"));
        assertTrue(serverLaunchXml.contains("value=\"5005\""));
        assertTrue(serverLaunchXml.contains("value=\"org.adempiere.base\""));

        // 3. Full sync (--ide=all) also rewrites .classpath/.project and generates VS Code + IDEA + Eclipse configs
        IdeSyncService.SyncResult syncResult = ideSyncService.sync(config, runtime, "all", "idempiere-dev.code-workspace");

        assertEquals(3, syncResult.syncedClasspaths().size());
        assertTrue(syncResult.unresolvedDependencies().isEmpty(),
                "Expected all dependencies resolved, got: " + syncResult.unresolvedDependencies());

        // Core module .classpath should also be synced
        String syncedBaseXml = Files.readString(baseClasspathFile, StandardCharsets.UTF_8);
        assertFalse(syncedBaseXml.contains("org.eclipse.pde.core.requiredPlugins"));
        assertTrue(syncedBaseXml.contains(gsonJar.toAbsolutePath().toString()));

        String syncedXml = Files.readString(classpathFile, StandardCharsets.UTF_8);
        assertFalse(syncedXml.contains("org.eclipse.pde.core.requiredPlugins"));
        assertTrue(syncedXml.contains(baseModule.resolve("target/classes").toAbsolutePath().toString()));
        assertTrue(syncedXml.contains("sourcepath=\"" + baseModule.resolve("src").toAbsolutePath() + "\""));
        assertTrue(syncedXml.contains(localExtraJar.toAbsolutePath().toString()),
                "Library-only local fragment should resolve to stable local lib/*.jar instead of timestamped product JAR");
        assertFalse(syncedXml.contains(timestampedLibFragmentJar.getFileName().toString()),
                "Timestamped product JAR must not be used when local Bundle-ClassPath JARs exist");
        assertTrue(syncedXml.contains(dsAnnotationsJar.toAbsolutePath().toString()),
                "Compile-only OSGi DS annotations JAR should be included automatically");
        assertTrue(syncedXml.contains(gsonJar.toAbsolutePath().toString()));
        assertTrue(syncedXml.contains(servletHostJar.toAbsolutePath().toString()),
                "Fragment-Host JAR must be included when a fragment exports an imported package");
        assertTrue(Files.isRegularFile(pluginDir.resolve(".project")));

        // Verify generated VS Code and IntelliJ IDEA files
        assertTrue(Files.isRegularFile(tempDir.resolve(".vscode/launch.json")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".vscode/settings.json")));
        assertTrue(Files.isRegularFile(tempDir.resolve("idempiere-dev.code-workspace")));
        String launchJsonText = Files.readString(tempDir.resolve(".vscode/launch.json"));
        assertTrue(launchJsonText.contains("5005"));
        assertTrue(launchJsonText.contains("stepFilters"));
        assertTrue(launchJsonText.contains("\"projectName\" : \"idempiere-debug-all\""));
        assertTrue(launchJsonText.contains("\"sourcePaths\""));
        assertTrue(launchJsonText.contains(baseModule.resolve("src").toAbsolutePath().toString()));
        assertTrue(launchJsonText.contains(pluginDir.resolve("src").toAbsolutePath().toString()));
        assertTrue(Files.readString(tempDir.resolve(".vscode/settings.json")).contains("\"java.import.maven.enabled\" : false"));

        // Verify synthetic VS Code debug umbrella project (.idp/vscode-debug)
        Path debugProject = tempDir.resolve(".idp/vscode-debug/.project");
        Path debugClasspath = tempDir.resolve(".idp/vscode-debug/.classpath");
        assertTrue(Files.isRegularFile(debugProject));
        assertTrue(Files.isRegularFile(debugClasspath));
        String debugProjectXml = Files.readString(debugProject);
        assertTrue(debugProjectXml.contains("<name>idempiere-debug-all</name>"));
        assertTrue(debugProjectXml.contains("<project>org.adempiere.base</project>"));
        assertTrue(debugProjectXml.contains("<project>org.example.myplugin</project>"));
        String debugClasspathXml = Files.readString(debugClasspath);
        assertTrue(debugClasspathXml.contains("kind=\"src\" path=\"/org.adempiere.base\""));
        assertTrue(debugClasspathXml.contains("kind=\"src\" path=\"/org.example.myplugin\""));
        assertTrue(debugClasspathXml.contains(gsonJar.toAbsolutePath().toString()));
        assertFalse(debugClasspathXml.contains(baseModule.resolve("target/classes").toAbsolutePath().toString()),
                "Umbrella project should reference local workspace modules as projects rather than duplicate target/classes libs");
        String codeWsText = Files.readString(tempDir.resolve("idempiere-dev.code-workspace"));
        assertTrue(codeWsText.contains(".idp/vscode-debug"));
        assertTrue(codeWsText.contains("\"projectName\" : \"idempiere-debug-all\""));

        // Verify IntelliJ IDEA project, modules (.iml with sibling module ref), and remote debug configs
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/modules.xml")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/misc.xml")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/compiler.xml")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/modules/org.adempiere.base.iml")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/modules/org.example.myplugin.iml")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/runConfigurations/Attach_to_iDempiere_Server.xml")));
        assertTrue(Files.isRegularFile(tempDir.resolve(".idea/runConfigurations/Attach_to_iDempiere_Tests.xml")));
        String pluginIml = Files.readString(tempDir.resolve(".idea/modules/org.example.myplugin.iml"));
        assertTrue(pluginIml.contains("<orderEntry type=\"module\" module-name=\"org.adempiere.base\" />"),
                "IntelliJ .iml should reference sibling workspace modules directly");
        assertTrue(pluginIml.contains("com.google.gson_2.9.0.jar"));
        assertTrue(Files.readString(tempDir.resolve(".idea/runConfigurations/Attach_to_iDempiere_Server.xml"))
                .contains("value=\"5005\""));
        assertFalse(Files.exists(tempDir.resolve(".zed/debug.json")));

        // Verify restore brings back exact original PDE .classpath for core/plugin, deletes generated jdt prefs,
        // and preserves pre-existing user .settings/org.eclipse.jdt.core.prefs
        Path generatedPluginPrefs = pluginDir.resolve(".settings/org.eclipse.jdt.core.prefs");
        assertTrue(Files.isRegularFile(generatedPluginPrefs));
        IdeSyncService.RestoreResult restoreResult = ideSyncService.restore(config);
        assertEquals(originalBaseClasspath, Files.readString(baseClasspathFile, StandardCharsets.UTF_8));
        assertEquals(originalClasspath, Files.readString(classpathFile, StandardCharsets.UTF_8));
        assertFalse(Files.exists(generatedPluginPrefs),
                "Generated .settings/org.eclipse.jdt.core.prefs should be removed on restore");
        assertTrue(Files.isRegularFile(existingBasePrefs),
                "Pre-existing .settings/org.eclipse.jdt.core.prefs must never be deleted on restore");
        assertEquals(originalBasePrefs, Files.readString(existingBasePrefs, StandardCharsets.UTF_8));
        assertTrue(restoreResult.restoredFiles().contains(baseClasspathFile.toAbsolutePath().normalize()));
        assertTrue(restoreResult.restoredFiles().contains(classpathFile.toAbsolutePath().normalize()));
        assertTrue(restoreResult.restoredFiles().contains(generatedPluginPrefs.toAbsolutePath().normalize()));
    }

    @Test
    void testRestoreWithGitResetsTrackedProjectFilesWithoutBackups(@TempDir Path tempDir) throws Exception {
        Path pluginRepo = tempDir.resolve("my-plugin-repo");
        Path pluginDir = pluginRepo.resolve("org.example.gitplugin");
        Files.createDirectories(pluginDir.resolve("META-INF"));
        Files.createDirectories(pluginDir.resolve("src"));
        Files.writeString(pluginDir.resolve("META-INF/MANIFEST.MF"),
                "Manifest-Version: 1.0\nBundle-SymbolicName: org.example.gitplugin\nBundle-Version: 1.0.0\n",
                StandardCharsets.UTF_8);
        String pristineClasspath = "<classpath><classpathentry kind=\"con\" path=\"org.eclipse.pde.core.requiredPlugins\"/></classpath>\n";
        String pristineProject = "<projectDescription><name>org.example.gitplugin</name></projectDescription>\n";
        Path cp = pluginDir.resolve(".classpath");
        Path proj = pluginDir.resolve(".project");
        Files.writeString(cp, pristineClasspath, StandardCharsets.UTF_8);
        Files.writeString(proj, pristineProject, StandardCharsets.UTF_8);

        // Initialize git repo and commit pristine files
        runGit(pluginRepo, "init");
        runGit(pluginRepo, "config", "user.email", "test@example.com");
        runGit(pluginRepo, "config", "user.name", "Test");
        runGit(pluginRepo, "add", ".");
        runGit(pluginRepo, "commit", "-m", "initial");

        // Dirty both .classpath and .project without any .idp/backups/
        Files.writeString(cp, "<!-- Generated by idempiere-cli ide sync -->\n<classpath/>\n", StandardCharsets.UTF_8);
        Files.writeString(proj, "<projectDescription><name>dirty</name></projectDescription>\n", StandardCharsets.UTF_8);

        Path devYaml = tempDir.resolve("idempiere.dev.yaml");
        Files.writeString(devYaml, """
                runtime:
                  idempiere: ./idempiere
                plugins:
                  - id: org.example.gitplugin
                    path: ./my-plugin-repo/org.example.gitplugin
                """, StandardCharsets.UTF_8);
        DevConfig config = devConfigService.load(devYaml);

        IdeSyncService.RestoreResult result = ideSyncService.restore(config, true);
        assertTrue(result.warnings().isEmpty(), "Unexpected warnings: " + result.warnings());
        assertEquals(pristineClasspath, Files.readString(cp, StandardCharsets.UTF_8));
        assertEquals(pristineProject, Files.readString(proj, StandardCharsets.UTF_8));
        assertTrue(result.restoredFiles().contains(cp.toAbsolutePath().normalize()));
        assertTrue(result.restoredFiles().contains(proj.toAbsolutePath().normalize()));
    }

    private static void runGit(Path dir, String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), "git command failed: " + out);
    }
}
