package org.idempiere.cli.service;

import org.idempiere.cli.model.SetupConfig;
import org.idempiere.cli.util.CliDefaults;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceManagerTest {

    private Path tempDir;

    @BeforeEach
    void setup() throws IOException {
        tempDir = Files.createTempDirectory("source-manager-test-");
    }

    @AfterEach
    void cleanup() throws IOException {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var stream = Files.walk(tempDir)) {
                stream.sorted(Comparator.reverseOrder())
                        .forEach(path -> {
                            try {
                                Files.delete(path);
                            } catch (IOException ignored) {
                            }
                        });
            }
        }
    }

    @Test
    void testCloneOrUpdateFailsWhenDirectoryIsNotGitRepo() throws IOException {
        SourceManager manager = new SourceManager();
        manager.processRunner = new ProcessRunner();
        manager.sessionLogger = new SessionLogger();

        Path sourceDir = tempDir.resolve("idempiere");
        Files.createDirectories(sourceDir);
        Files.writeString(sourceDir.resolve("README.txt"), "not a git repo");

        SetupConfig config = new SetupConfig();
        config.setSourceDir(sourceDir);
        config.setNonInteractive(true);

        assertFalse(manager.cloneOrUpdate(config));
    }

    @Test
    void testBuildSourceFailsWhenPomIsMissing() throws IOException {
        SourceManager manager = new SourceManager();
        manager.processRunner = new ProcessRunner();
        manager.sessionLogger = new SessionLogger();

        Path sourceDir = tempDir.resolve("idempiere");
        Files.createDirectories(sourceDir);

        SetupConfig config = new SetupConfig();
        config.setSourceDir(sourceDir);

        assertFalse(manager.buildSource(config));
    }

    @Test
    void testDownloadJythonSkipsWhenJarAlreadyExists() throws IOException {
        SourceManager manager = new SourceManager();
        manager.processRunner = new ProcessRunner();
        manager.sessionLogger = new SessionLogger();

        Path sourceDir = tempDir.resolve("idempiere");
        Path libDir = sourceDir.resolve("lib");
        Files.createDirectories(libDir);
        Files.createFile(libDir.resolve("jython-standalone-" + CliDefaults.JYTHON_VERSION + ".jar"));

        SetupConfig config = new SetupConfig();
        config.setSourceDir(sourceDir);

        assertTrue(manager.downloadJython(config));
    }

    @Test
    void testResolveSiblingRepoDirPlacesPluginsBesideIdempiere() {
        SourceManager manager = new SourceManager();
        Path core = tempDir.resolve("idempiere");

        assertEquals(tempDir.resolve("idempiere-rest").normalize(),
                manager.resolveSiblingRepoDir(core, "idempiere-rest"));
        assertEquals(tempDir.resolve("idempiere-mcp").normalize(),
                manager.resolveSiblingRepoDir(core, "idempiere-mcp"));
    }

    @Test
    void testResolvePluginBuildDirForRestAndMcpLayouts() throws IOException {
        SourceManager manager = new SourceManager();

        // Multi-module reactor (idempiere-rest) -> repo root
        Path restDir = tempDir.resolve("idempiere-rest");
        Files.createDirectories(restDir);
        Files.writeString(restDir.resolve("pom.xml"),
                "<project><packaging>pom</packaging><modules><module>com.trekglobal.idempiere.rest.api</module></modules></project>");
        assertEquals(restDir.toAbsolutePath().normalize(), manager.resolvePluginBuildDir(restDir));

        // Parent-only pom without <modules> (idempiere-mcp) -> child bundle dir
        Path mcpDir = tempDir.resolve("idempiere-mcp");
        Path mcpBundle = mcpDir.resolve("org.idempiere.mcp.server");
        Files.createDirectories(mcpBundle.resolve("META-INF"));
        Files.writeString(mcpDir.resolve("pom.xml"),
                "<project><packaging>pom</packaging></project>");
        Files.writeString(mcpBundle.resolve("pom.xml"),
                "<project><packaging>eclipse-plugin</packaging></project>");
        Files.writeString(mcpBundle.resolve("META-INF/MANIFEST.MF"),
                "Bundle-SymbolicName: org.idempiere.mcp.server\n");
        assertEquals(mcpBundle.toAbsolutePath().normalize(), manager.resolvePluginBuildDir(mcpDir));
    }

    @Test
    void testBuildPluginVerifyCommandUsesIdempiereMvnwAndCoreRepositoryUrl() throws IOException {
        SourceManager manager = new SourceManager();

        Path coreDir = tempDir.resolve("idempiere");
        Files.createDirectories(coreDir);
        Path mvnw = coreDir.resolve("mvnw");
        Files.writeString(mvnw, "#!/bin/sh\n");
        mvnw.toFile().setExecutable(true);

        Path restDir = tempDir.resolve("idempiere-rest");
        Path restParent = restDir.resolve("com.trekglobal.idempiere.extensions.parent");
        Files.createDirectories(restParent);
        Files.writeString(restDir.resolve("pom.xml"), "<project><packaging>pom</packaging><modules/></project>");
        Files.writeString(restParent.resolve("pom.xml"),
                "<project><properties><idempiere.core.repository.url>file:///${basedir}/../../iDempiere/org.idempiere.p2/target/repository</idempiere.core.repository.url></properties></project>");

        List<String> cmd = manager.buildPluginVerifyCommand(restDir, coreDir, true, true);
        assertEquals(mvnw.toAbsolutePath().normalize().toString(), cmd.get(0));
        assertTrue(cmd.contains("verify"));
        assertFalse(cmd.contains("clean"));
        assertTrue(cmd.contains("-o"));
        assertTrue(cmd.contains("-DskipTests=true"));
        assertTrue(cmd.stream().anyMatch(arg -> arg.startsWith("-Didempiere.core.repository.url=")
                && arg.contains("idempiere/org.idempiere.p2/target/repository")));

        List<String> cleanCmd = manager.buildPluginVerifyCommand(restDir, coreDir, true, true, true);
        assertTrue(cleanCmd.indexOf("clean") > 0);
        assertEquals(cleanCmd.indexOf("clean") + 1, cleanCmd.indexOf("verify"));
    }

    @Test
    void testHasIncompatibleBytecodeDetectsClassFilesNewerThanJava17() throws IOException {
        SourceManager manager = new SourceManager();

        Path repoDir = tempDir.resolve("idempiere-rest");
        Path classesDir = repoDir.resolve("com.trekglobal.idempiere.rest.api/target/classes/com/example");
        Files.createDirectories(classesDir);

        // Java 17 class header (magic CAFEBABE, minor 0, major 61 = 0x003D)
        byte[] java17Header = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0x00, 0x00, 0x00, 61};
        Files.write(classesDir.resolve("Java17.class"), java17Header);
        assertFalse(manager.hasIncompatibleBytecode(repoDir));

        // Java 25 class header (magic CAFEBABE, minor 0, major 69 = 0x0045)
        byte[] java25Header = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0x00, 0x00, 0x00, 69};
        Files.write(classesDir.resolve("Java25.class"), java25Header);
        assertTrue(manager.hasIncompatibleBytecode(repoDir));
    }

    @Test
    void testCloneOrUpdateRepoRunsGitCloneAndGitPull() throws IOException {
        List<List<String>> recorded = new ArrayList<>();
        SourceManager manager = new SourceManager();
        manager.sessionLogger = new SessionLogger();
        manager.processRunner = new ProcessRunner() {
            @Override
            public int runLiveInDirWithTimeout(Path workingDir, Map<String, String> env, int timeoutSeconds, String... command) {
                recorded.add(List.of(command));
                return 0;
            }

            @Override
            public int runLiveInDir(Path workingDir, String... command) {
                recorded.add(List.of(command));
                return 0;
            }
        };

        // Fresh clone
        Path mcpDir = tempDir.resolve("idempiere-mcp");
        assertTrue(manager.cloneOrUpdateRepo(mcpDir, CliDefaults.IDEMPIERE_MCP_REPO_URL, "main", true));
        assertEquals(List.of("git", "clone", "--branch", "main", "--depth", "1",
                CliDefaults.IDEMPIERE_MCP_REPO_URL, mcpDir.toAbsolutePath().normalize().toString()), recorded.get(0));

        // Existing repo with updateExisting=false -> skips without running any git commands
        recorded.clear();
        Files.createDirectories(mcpDir.resolve(".git"));
        assertTrue(manager.cloneRepo(mcpDir, CliDefaults.IDEMPIERE_MCP_REPO_URL, null, false, false));
        assertTrue(recorded.isEmpty(), "Should not touch existing repo when updateExisting is false");

        // Existing repo with updateExisting=true -> runs git pull directly (no git fetch --all)
        assertTrue(manager.cloneOrUpdateRepo(mcpDir, CliDefaults.IDEMPIERE_MCP_REPO_URL, null, false));
        assertEquals(1, recorded.size());
        assertEquals(List.of("git", "pull"), recorded.get(0));
    }
}
