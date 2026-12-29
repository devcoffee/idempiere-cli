package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.IdeSyncService;
import org.idempiere.cli.service.OsgiManifestReader;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Synchronizes IDE project metadata and debug/workspace configs
 * for VS Code, Antigravity, IntelliJ IDEA, and Neovim without Eclipse PDE.
 */
@Command(
        name = "ide",
        description = "Synchronize or restore IDE classpaths, debug configs, and AI agent instructions",
        mixinStandardHelpOptions = true,
        subcommands = {
                IdeCommand.SyncSubcommand.class,
                IdeCommand.RestoreSubcommand.class,
                IdeCommand.AiInitSubcommand.class
        }
)
public class IdeCommand {

    @Command(
            name = "sync",
            description = "Resolve OSGi dependencies into JDT LS .classpath and generate editor debug configs",
            mixinStandardHelpOptions = true
    )
    public static class SyncSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Option(names = {"--ide"}, description = "Target editor configs: idea, eclipse, vscode, all (default: idea)",
                defaultValue = "idea")
        String ide;

        @Option(names = {"--workspace-file"}, description = "Output .code-workspace filename",
                defaultValue = "idempiere-dev.code-workspace")
        String workspaceFile;

        @Inject
        DevConfigService devConfigService;

        @Inject
        IdeSyncService ideSyncService;

        @Override
        public Integer call() {
            try {
                Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
                if (found.isEmpty()) {
                    System.err.println("Error: Could not find idempiere.dev.yaml"
                            + (configPath != null ? " at " + configPath : " in current or parent directories."));
                    return ExitCodes.STATE_ERROR;
                }

                DevConfig config = devConfigService.load(found.get());
                DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(config);
                IdeSyncService.SyncResult result = ideSyncService.sync(config, runtime, ide, workspaceFile);

                System.out.println("IDE Sync Complete");
                System.out.println("==========================================");
                if (!result.syncedClasspaths().isEmpty()) {
                    System.out.println("  Synced .classpath/.project files (" + result.syncedClasspaths().size() + "):");
                    for (Path p : result.syncedClasspaths()) {
                        System.out.println("    * " + p);
                    }
                }
                System.out.println("  Generated editor configs (" + result.generatedEditorFiles().size() + "):");
                for (Path p : result.generatedEditorFiles()) {
                    System.out.println("    + " + p);
                }
                if (!result.syncedClasspaths().isEmpty()) {
                    System.out.println("  Backups saved in: " + result.backupDir());
                    System.out.println("  Tip: Run 'idempiere-cli ide restore' before committing if .classpath/.project are tracked in Git.");
                }

                if (!result.unresolvedDependencies().isEmpty()) {
                    System.out.println("\n  Unresolved OSGi entries (" + result.unresolvedDependencies().size() + "):");
                    for (String u : result.unresolvedDependencies()) {
                        System.out.println("    ! " + u);
                    }
                }
                return ExitCodes.SUCCESS;
            } catch (IllegalArgumentException e) {
                System.err.println("Configuration error: " + e.getMessage());
                return ExitCodes.VALIDATION_ERROR;
            } catch (Exception e) {
                System.err.println("Error during ide sync: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "restore",
            description = "Restore original .classpath/.project files backed up by 'ide sync' (or from Git with --git)",
            mixinStandardHelpOptions = true
    )
    public static class RestoreSubcommand implements Callable<Integer> {

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
        Path configPath;

        @Option(names = {"--git"}, description = "Also reset tracked .classpath and .project files via 'git checkout --' across core and local plugins")
        boolean useGit;

        @Inject
        DevConfigService devConfigService;

        @Inject
        IdeSyncService ideSyncService;

        @Override
        public Integer call() {
            try {
                Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
                if (found.isEmpty()) {
                    System.err.println("Error: Could not find idempiere.dev.yaml");
                    return ExitCodes.STATE_ERROR;
                }
                DevConfig config = devConfigService.load(found.get());
                IdeSyncService.RestoreResult result = ideSyncService.restore(config, useGit);
                for (Path p : result.restoredFiles()) {
                    System.out.println("  Restored: " + p);
                }
                for (String w : result.warnings()) {
                    System.out.println("  Warning: " + w);
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error restoring .classpath files: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "ai-init",
            description = "Scaffold AGENTS.md, .agents/skills/idempiere-cli-dev-debug, and CLAUDE.md/GEMINI.md pointers",
            mixinStandardHelpOptions = true
    )
    public static class AiInitSubcommand implements Callable<Integer> {

        public static final String BLOCK_START = "<!-- idempiere-cli:start -->";
        public static final String BLOCK_END = "<!-- idempiere-cli:end -->";

        @Option(names = {"--dir"}, description = "Target plugin or workspace directory (default: current directory)",
                defaultValue = ".")
        Path targetDir;

        @Option(names = {"--global"}, description = "Install idempiere-cli-dev-debug skill globally into ~/.agents/skills/ and Antigravity always_on rule into ~/.gemini/config/rules/ (works across all repos without modifying tracked files)")
        boolean globalInstall;

        @Option(names = {"--append"}, description = "Append/update a fenced idempiere-cli section inside an existing AGENTS.md instead of skipping or overwriting")
        boolean append;

        @Option(names = {"--force"}, description = "Overwrite existing AGENTS.md, skill, and pointer files")
        boolean force;

        @Option(names = {"--no-pointers"}, description = "Do not create CLAUDE.md and GEMINI.md pointer files")
        boolean noPointers;

        @Option(names = {"--no-skills"}, description = "Do not create .agents/skills/idempiere-cli-dev-debug/SKILL.md")
        boolean noSkills;

        @Inject
        OsgiManifestReader manifestReader;

        @Override
        public Integer call() {
            try {
                if (globalInstall) {
                    return installGlobalSkill(Path.of(System.getProperty("user.home")));
                }

                Path dir = targetDir.toAbsolutePath().normalize();
                if (!Files.isDirectory(dir)) {
                    System.err.println("Error: Target directory does not exist: " + dir);
                    return ExitCodes.STATE_ERROR;
                }

                Optional<OsgiManifestReader.BundleMetadata> metaOpt = manifestReader.read(dir);
                String bundleName = metaOpt.map(OsgiManifestReader.BundleMetadata::symbolicName)
                        .orElse(dir.getFileName().toString());
                boolean isPlugin = metaOpt.isPresent();

                Path agentsMd = dir.resolve("AGENTS.md");
                if (Files.exists(agentsMd)) {
                    if (append) {
                        String existing = Files.readString(agentsMd, StandardCharsets.UTF_8);
                        String updated = upsertAgentsBlock(existing, bundleName);
                        Files.writeString(agentsMd, updated, StandardCharsets.UTF_8);
                        System.out.println("Updated fenced idempiere-cli section in: " + agentsMd);
                    } else if (force) {
                        Files.writeString(agentsMd, renderAgentsMd(bundleName, isPlugin), StandardCharsets.UTF_8);
                        System.out.println("Overwrote: " + agentsMd);
                    } else {
                        System.out.println("Skipped existing " + agentsMd
                                + " (use --append to add a fenced section, or --force to overwrite).");
                    }
                } else {
                    Files.writeString(agentsMd, renderAgentsMd(bundleName, isPlugin), StandardCharsets.UTF_8);
                    System.out.println("Created: " + agentsMd);
                }

                if (!noPointers) {
                    String pointer = "# Agent instructions\n\nRead and follow [AGENTS.md](AGENTS.md).\n";
                    for (String name : new String[]{"CLAUDE.md", "GEMINI.md"}) {
                        Path ptr = dir.resolve(name);
                        if (Files.exists(ptr) && !force) {
                            System.out.println("Skipped existing " + ptr + " (use --force to overwrite).");
                        } else {
                            Files.writeString(ptr, pointer, StandardCharsets.UTF_8);
                            System.out.println("Created: " + ptr);
                        }
                    }
                }

                if (!noSkills) {
                    Path skillFile = dir.resolve(".agents/skills/idempiere-cli-dev-debug/SKILL.md");
                    if (Files.exists(skillFile) && !force && !append) {
                        System.out.println("Skipped existing " + skillFile + " (use --force to overwrite).");
                    } else {
                        Files.createDirectories(skillFile.getParent());
                        Files.writeString(skillFile, renderSkillMd(), StandardCharsets.UTF_8);
                        System.out.println("Created: " + skillFile);
                    }
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error scaffolding AI agent rules: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }

        public int installGlobalSkill(Path userHome) throws Exception {
            Path agentsSkill = userHome.resolve(".agents/skills/idempiere-cli-dev-debug/SKILL.md");
            Files.createDirectories(agentsSkill.getParent());
            Files.writeString(agentsSkill, renderSkillMd(), StandardCharsets.UTF_8);
            System.out.println("Installed global skill: " + agentsSkill);

            // Also mirror to ~/.claude/skills/ if it exists as a separate non-symlink directory
            Path claudeSkillsDir = userHome.resolve(".claude/skills");
            if (Files.isDirectory(claudeSkillsDir) && !Files.isSymbolicLink(claudeSkillsDir)) {
                Path claudeSkill = claudeSkillsDir.resolve("idempiere-cli-dev-debug/SKILL.md");
                Files.createDirectories(claudeSkill.getParent());
                Files.writeString(claudeSkill, renderSkillMd(), StandardCharsets.UTF_8);
                System.out.println("Installed global skill: " + claudeSkill);
            }

            // Install Antigravity always_on global rule if ~/.gemini/config exists so it takes precedence over raw ./mvnw habits
            Path geminiConfigDir = userHome.resolve(".gemini/config");
            if (Files.isDirectory(geminiConfigDir)) {
                Path geminiRule = geminiConfigDir.resolve("rules/idempiere-cli-dev-debug.md");
                Files.createDirectories(geminiRule.getParent());
                Files.writeString(geminiRule, renderAntigravityRuleMd(), StandardCharsets.UTF_8);
                System.out.println("Installed global Antigravity rule (always_on): " + geminiRule);
            }

            System.out.println("All AI agents reading ~/.agents/skills/ (and Antigravity ~/.gemini/config/rules/) will now prefer idempiere-cli (idp) across every iDempiere repo.");
            return ExitCodes.SUCCESS;
        }

        public static String renderAntigravityRuleMd() {
            return """
                    ---
                    trigger: always_on
                    description: "Prefer idempiere-cli (idp) over raw ./mvnw or mvn commands when building, reloading, testing, or running iDempiere core and plugins"
                    ---

                    # iDempiere Build, Reload & Test Rule (`idp` / `idempiere-cli`)

                    When working on any iDempiere core or plugin workspace where `idp` (or `idempiere-cli`) and `idempiere.dev.yaml` are available, **always prefer `idp` over raw `./mvnw` or `mvn` commands**:

                    1. **Check runtime state first:** Run `idp reload --status` from the workspace root (the folder containing `idempiere.dev.yaml`).
                    2. **If `Dev Watcher: ACTIVE`:** **Do NOT invoke `./mvnw` or `mvn` manually.** `idp dev --watch` already compiles (`tycho-compiler` + `tycho-ds`) and hot-reloads changed bundles automatically, and raw Maven will race with it. Wait briefly and re-run `idp reload --status` to confirm `[SUCCESS]` and `INSTALLED: 0`.
                    3. **If Equinox is running without `--watch`:** Run `idp reload <bundle-id> --build` instead of raw `./mvnw`.
                    4. **If no Equinox server is running:**
                       - Run unit/OSGi tests with `idp test [TestClass#method] [--debug]`.
                       - Run full core/plugin builds with `idp dev build` (`--core-only`, `--plugins-only`, `--clean`, `--offline`).
                       - Boot the server with `idp dev --build` (or `idp dev --debug --watch --daemon`; manage with `idp dev status`, `idp dev restart`, `idp dev stop`).
                    5. Fall back to raw `./mvnw` only when `idp` is not installed, no `idempiere.dev.yaml` exists for the workspace, or a specialized Maven goal not covered by `idp` is explicitly requested.
                    """;
        }

        /**
         * Idempotently appends or replaces a fenced {@code <!-- idempiere-cli:start --> ... <!-- idempiere-cli:end -->}
         * section in an existing {@code AGENTS.md} without modifying surrounding content.
         */
        public static String upsertAgentsBlock(String existingContent, String bundleName) {
            String block = renderFencedBlock(bundleName);
            int startIdx = existingContent.indexOf(BLOCK_START);
            int endIdx = existingContent.indexOf(BLOCK_END);
            if (startIdx >= 0 && endIdx > startIdx) {
                String before = existingContent.substring(0, startIdx);
                String after = existingContent.substring(endIdx + BLOCK_END.length());
                return before + block + after;
            }
            String trimmed = existingContent.endsWith("\n") ? existingContent : existingContent + "\n";
            return trimmed + "\n" + block + "\n";
        }

        public static String renderFencedBlock(String bundleName) {
            return """
                    %s
                    ## iDempiere CLI Build & Verification (`idempiere-cli` / `idp`)

                    Always prefer `idempiere-cli` (or short alias `idp`) over raw `./mvnw` / `mvn` commands so builds do not race with `dev --watch`:

                    1. Run `idempiere-cli reload --status` first.
                    2. If `Dev Watcher: ACTIVE`: **do NOT run `./mvnw` or `mvn` manually** — `dev --watch` automatically compiles (`tycho-compiler` + `tycho-ds`) and hot-reloads changed bundles. Re-run `idempiere-cli reload --status` to confirm `[SUCCESS]` and `INSTALLED: 0`.
                    3. If Equinox is running without `--watch`: run `idempiere-cli reload %s --build`.
                    4. If nothing is running: use `idempiere-cli test [TestClass#method]` for tests or `idempiere-cli dev --build` for live testing.
                    %s""".formatted(BLOCK_START, bundleName, BLOCK_END);
        }

        public static String renderAgentsMd(String bundleName, boolean isPlugin) {
            return """
                    # AGENTS.md — %s

                    Guidance for AI coding agents (Antigravity, Codex, Claude Code, OpenCode) working on this iDempiere %s without Eclipse PDE.

                    ## Build & Verification Protocol (Prefer `idempiere-cli`, Avoid Maven Races)

                    Always prefer `idempiere-cli` over raw `./mvnw` / `mvn` / `java` commands so builds do not race with `dev --watch`:

                    1. **Check runtime state first:** Run `idempiere-cli reload --status`.
                    2. **If `Dev Watcher: ACTIVE`:** **Do NOT run `./mvnw` or `mvn` manually.** `dev --watch` automatically compiles (`tycho-compiler` + `tycho-ds`) and hot-reloads changed bundles on disk. Re-run `idempiere-cli reload --status` after edits to confirm `[SUCCESS]` and `INSTALLED: 0`.
                    3. **If Equinox is running without `--watch`:** Run `idempiere-cli reload %s --build` (never restart Equinox manually for routine bundle edits).
                    4. **If nothing is running:**
                       - For unit tests: `idempiere-cli test [TestClass#method]`
                       - To boot and test live: `idempiere-cli dev --build`
                       - Fall back to raw `./mvnw` only if `idempiere-cli` is not installed.

                    ## Quick Reference (`idempiere-cli`)

                    - **Validate & check OSGi deps:** `idempiere-cli validate --strict` and `idempiere-cli deps`
                    - **Boot Equinox with live reload & JDWP (port 5005):** `idempiere-cli dev --debug --watch [--daemon]`
                    - **Check status / restart / stop dev server:** `idempiere-cli dev status`, `idempiere-cli dev restart [--build]`, `idempiere-cli dev stop`
                    - **Compile & reload this bundle in running Equinox:** `idempiere-cli reload %s --build`
                    - **Inspect OSGi state or diagnose unresolved bundles:** `idempiere-cli reload --status` or `idempiere-cli osgi ss %s`
                    - **Run headless tests (optional JDWP 5006):** `idempiere-cli test [TestClass#method] [--debug]`
                    - **Sync/restore IDE configs for VS Code / IntelliJ IDEA:** `idempiere-cli ide sync` / `idempiere-cli ide restore`
                    - **REST & MCP helpers:** `idempiere-cli rest token --export`, `idempiere-cli mcp inspect --with-token`
                    - **DB safety & 2Pack (YAML/JSON/XML):** `idempiere-cli db snapshot before-change`, `idempiere-cli db migrate`, `idempiere-cli pack normalize <zip>`, `idempiere-cli pack apply <dir>`

                    ## Guardrails

                    1. **Never print or commit secrets:** Do not log or commit `idempiere.properties`, `idempiereEnv.properties`, or bearer tokens.
                    2. **Restore `.classpath` before committing:** Run `idempiere-cli ide restore` if `.classpath` is tracked in Git.
                    3. **OSGi manifests & DS:** Keep `META-INF/MANIFEST.MF` (`Require-Bundle`, `Import-Package`) and `OSGI-INF/*.xml` in sync; verify with `idempiere-cli reload --status` (0 `INSTALLED` bundles).
                    4. **Database portability:** Write SQL compatible with both PostgreSQL and Oracle, and take a `db snapshot` before testing destructive AD/2Pack changes.
                    """.formatted(bundleName, isPlugin ? "OSGi plugin" : "workspace", bundleName, bundleName, bundleName);
        }

        public static String renderSkillMd() {
            return """
                    ---
                    name: idempiere-cli-dev-debug
                    description: Build, reload, test, and inspect iDempiere core and plugins without Eclipse PDE using idempiere-cli instead of raw Maven commands.
                    ---

                    # iDempiere Eclipse-Free Agent Workflow (`idempiere-cli`)

                    ## Before Running Any Build Command

                    1. Run `idempiere-cli reload --status`.
                    2. If `Dev Watcher: ACTIVE`, **do NOT invoke `./mvnw` or `mvn`** — `dev --watch` already runs Tycho compile + `tycho-ds` + OSGi reload automatically and writes live status to `.idp/runtime/<profile>/watch.json`. Wait briefly and re-run `idempiere-cli reload --status` to confirm `[SUCCESS]` and `INSTALLED: 0`.
                    3. If Equinox is running without `--watch`, run `idempiere-cli reload <bundle-id> --build`.
                    4. If no Equinox server is running, use `idempiere-cli test [Class#method]` for tests or `idempiere-cli dev --build` to launch the server.

                    ## Common Commands

                    - `idempiere-cli dev --debug --watch [--daemon]` — boot Equinox with JDWP (:5005) and live auto-compile/reload (add `--daemon` for background mode)
                    - `idempiere-cli dev status` / `idempiere-cli dev restart [--build]` / `idempiere-cli dev stop` — inspect, restart (inheriting previous flags), or stop the tracked dev server
                    - `idempiere-cli reload --status` — check watcher build result + OSGi bundle health (`diag`)
                    - `idempiere-cli osgi ss <filter>` / `idempiere-cli osgi diag <id>` — query Equinox Gogo console
                    - `idempiere-cli ide sync` / `idempiere-cli ide restore` — sync/restore JDT LS `.classpath`
                    - `idempiere-cli test [Class#method] [--debug]` — run headless JUnit/OSGi tests
                    - `idempiere-cli rest token --export` / `idempiere-cli mcp inspect --with-token` — REST/MCP helpers
                    - `idempiere-cli db snapshot <name>` / `idempiere-cli db migrate` / `idempiere-cli db restore <name>` — DB lifecycle
                    - `idempiere-cli pack normalize|diff|build|apply` — Git-friendly YAML/JSON/XML 2Pack workflows
                    """;
        }
    }
}
