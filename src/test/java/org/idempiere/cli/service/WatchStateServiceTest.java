package org.idempiere.cli.service;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.idempiere.cli.commands.IdeCommand;
import org.idempiere.cli.model.DevConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class WatchStateServiceTest {

    @Inject
    WatchStateService watchStateService;

    @Test
    void testWatchStateLifecycleFreshnessAndStaleCleanup(@TempDir Path tempDir) throws Exception {
        DevConfig config = new DevConfig();
        config.setConfigDir(tempDir);

        Path bundleDir = tempDir.resolve("org.example.plugin");
        Path srcFile = bundleDir.resolve("src/org/example/Foo.java");
        Files.createDirectories(srcFile.getParent());
        Files.writeString(srcFile, "class Foo {}", StandardCharsets.UTF_8);
        // Set source mtime slightly in the past so SUCCESS timestamp is strictly newer
        Files.setLastModifiedTime(srcFile, FileTime.fromMillis(System.currentTimeMillis() - 10_000));

        // 1. Write active watch state for current live PID
        watchStateService.writeActive(config, "localhost", 12612, List.of("org.example.plugin"));
        Optional<WatchStateService.WatchStatus> activeOpt = watchStateService.readActiveStatus(config);
        assertTrue(activeOpt.isPresent());
        assertEquals(ProcessHandle.current().pid(), activeOpt.get().pid());
        assertEquals("WATCHING", activeOpt.get().bundles().get("org.example.plugin").status());
        assertFalse(watchStateService.isFreshlyBuiltByWatch(config, "org.example.plugin", bundleDir));

        // 2. Mark SUCCESS -> should be recognized as freshly built
        watchStateService.updateBundleState(config, "org.example.plugin", "SUCCESS", "Reloaded -> [ACTIVE]");
        assertTrue(watchStateService.isFreshlyBuiltByWatch(config, "org.example.plugin", bundleDir));

        // 3. Touch source file into the future -> no longer freshly built
        Files.setLastModifiedTime(srcFile, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        assertFalse(watchStateService.isFreshlyBuiltByWatch(config, "org.example.plugin", bundleDir));

        // 4. Mark FAILED -> hasFailedBuild() returns true
        watchStateService.updateBundleState(config, "org.example.plugin", "FAILED", "Compilation error");
        WatchStateService.WatchStatus failedStatus = watchStateService.readActiveStatus(config).orElseThrow();
        assertTrue(failedStatus.hasFailedBuild());

        // 5. Per-bundle cross-process file lock acquires and releases cleanly
        try (Closeable lock = watchStateService.acquireBuildLock(tempDir, "org.example.plugin")) {
            assertTrue(Files.exists(watchStateService.locksDir(tempDir).resolve("org.example.plugin.lock")));
        }

        // 6. Stale dead PID in watch.json is treated as inactive and auto-cleaned
        Path watchFile = watchStateService.watchFilePath(config);
        Files.writeString(watchFile, "{\"pid\":999999999,\"bundles\":{}}\n", StandardCharsets.UTF_8);
        assertTrue(watchStateService.readActiveStatus(config).isEmpty());
        assertFalse(Files.exists(watchFile));

        // 7. Upgraded ai-init templates include anti-race protocol and idempotent --append fencing
        String agents = IdeCommand.AiInitSubcommand.renderAgentsMd("org.example.plugin", true);
        assertTrue(agents.contains("Dev Watcher: ACTIVE"));
        assertTrue(agents.contains("Do NOT run `./mvnw` or `mvn` manually"));
        String skill = IdeCommand.AiInitSubcommand.renderSkillMd();
        assertTrue(skill.contains("idempiere-cli reload --status"));
        assertTrue(skill.contains("do NOT invoke `./mvnw` or `mvn`"));

        String existing = "# Custom AGENTS.md\n\nKeep my existing rules.\n";
        String appended = IdeCommand.AiInitSubcommand.upsertAgentsBlock(existing, "org.example.plugin");
        assertTrue(appended.startsWith("# Custom AGENTS.md"));
        assertTrue(appended.contains("Keep my existing rules."));
        assertTrue(appended.contains(IdeCommand.AiInitSubcommand.BLOCK_START));
        assertTrue(appended.contains("idempiere-cli reload org.example.plugin --build"));

        // Re-running upsert replaces the fenced block cleanly without duplication
        String updated = IdeCommand.AiInitSubcommand.upsertAgentsBlock(appended, "org.example.renamed");
        assertEquals(1, updated.split(IdeCommand.AiInitSubcommand.BLOCK_START, -1).length - 1);
        assertTrue(updated.contains("idempiere-cli reload org.example.renamed --build"));
        assertFalse(updated.contains("org.example.plugin"));

        // 8. Global install writes ~/.agents/skills/ and ~/.gemini/config/rules/ (always_on) when ~/.gemini/config exists
        Path fakeHome = tempDir.resolve("home");
        Files.createDirectories(fakeHome.resolve(".gemini/config"));
        IdeCommand.AiInitSubcommand aiInit = new IdeCommand.AiInitSubcommand();
        assertEquals(0, aiInit.installGlobalSkill(fakeHome));
        assertTrue(Files.isRegularFile(fakeHome.resolve(".agents/skills/idempiere-cli-dev-debug/SKILL.md")));
        Path antigravityRule = fakeHome.resolve(".gemini/config/rules/idempiere-cli-dev-debug.md");
        assertTrue(Files.isRegularFile(antigravityRule));
        String ruleContent = Files.readString(antigravityRule, StandardCharsets.UTF_8);
        assertTrue(ruleContent.contains("trigger: always_on"));
        assertTrue(ruleContent.contains("idp reload --status"));
    }
}
