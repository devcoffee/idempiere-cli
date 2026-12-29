# IDE Workflows with `idempiere-cli` (`idp`)

`idempiere-cli` (`idp`) decouples the iDempiere Equinox runtime and Maven/Tycho compilation from your IDE. That means **AI coding agents** (Codex, Antigravity, Claude Code, OpenCode) can edit code on disk while **you** choose the IDE that gives you the best code navigation and Java debugging experience.

## Quick Comparison

| IDE | Sync Command | Touches tracked `.classpath` / `.project`? | Java Debugging Quality | Best For |
|---|---|---|---|---|
| **IntelliJ IDEA Community** *(recommended)* | `idp ide sync` *(default: `--ide=idea`)* | **No** (everything lives under `.idea/`) | Excellent (Evaluate Expression, Drop Frame, Smart Step Into, HotSwap) | Eclipse-free daily development & debugging |
| **Eclipse IDE** | `idp ide sync --ide=eclipse` | **No** (uses existing PDE `.classpath` + `.eclipse/*.launch`) | Excellent (native JDT + PDE) | Developers who already have Eclipse + Target Platform set up |
| **VS Code / Antigravity / Cursor** | `idp ide sync --ide=vscode` *(opt-in)* | **Yes** (backed up in `.idp/backups/`; revert via `idp ide restore`) | Basic–Good (JDT LS + `java-debug`, step filters) | Staying inside an AI editor or VS Code Remote-SSH |
| **Headless / Terminal only** | *(none required)* | **No** | N/A (`idp test`, `idp reload`, `idp osgi`) | SSH servers, CI, pure AI-agent loops |

## Common Prerequisite (All IDEs)

Start from a workspace directory containing `idempiere/` (and optional sibling plugins such as `idempiere-rest/` and `idempiere-mcp/`):

```bash
# 1. Clone official stack (skips any already-cloned repo)
idp dev clone --all

# 2. Initial full Maven/Tycho build (mvnw verify for core, idempiere-rest, idempiere-mcp)
idp dev build

# 3. Configure existing DB (or add --import-seed for a fresh DB) + Jetty + Hazelcast
idp dev setup -i

# 4. Generate idempiere.dev.yaml scoped to your chosen folders
idp dev init idempiere idempiere-rest idempiere-mcp
```

All local core server modules under `idempiere/` and all `path:` plugins in `idempiere.dev.yaml` are automatically mounted from source (`target/classes`) and watched when you run `idp dev --debug --watch`.

---

## 1. IntelliJ IDEA Community Edition (Recommended Eclipse-Free Setup)

IntelliJ IDEA Community Edition is free, open-source, runs cleanly on Linux/macOS/Windows/WSLg, and does not need any OSGi/PDE plugin because `idp` owns the Equinox runtime.

### Setup
1. Generate the IntelliJ project from your workspace directory:
   ```bash
   idp ide sync
   # equivalent to: idp ide sync --ide=idea
   ```
   This creates `.idea/` in the workspace root without modifying any file inside `idempiere/`, `idempiere-rest/`, or `idempiere-mcp/`:
   - `.idea/modules/*.iml` — one module per core bundle and local `path:` plugin, with sibling module references (`<orderEntry type="module">`) and external OSGi JARs + `-sources.jar` attachments.
   - `.idea/modules.xml` — groups modules cleanly under `core` and `plugins`.
   - `.idea/misc.xml` & `.idea/compiler.xml` — configured for Java 17.
   - `.idea/runConfigurations/Attach_to_iDempiere_Server.xml` (`runtime.jdwp.port`, default `5005`) and `Attach_to_iDempiere_Tests.xml` (`runtime.jdwp.port + 1`, default `5006`).
2. Open the workspace directory (e.g. `idempiere-master-2/`) in IntelliJ IDEA.
3. On first open, confirm Project SDK **`17`** points to your JDK 17 installation (**File -> Project Structure -> Project -> SDK**).
4. Re-running `idp ide sync` later updates `.idea/modules/` cleanly and never overwrites `.idea/workspace.xml` (your breakpoints and open tabs are preserved).

### Daily Loop & Debugging
1. Boot Equinox in the terminal (or add `--daemon` to run in the background):
   ```bash
   idp dev --debug --watch
   ```
   Use `idp dev status`, `idp dev restart [--build]`, and `idp dev stop` to inspect or manage the running server. For early OSGi `Activator` breakpoints, pass `--suspend` (`idp dev --debug --suspend --watch`).
2. In IntelliJ IDEA, select **`Attach to iDempiere Server (JDWP 5005)`** in the top Run/Debug dropdown and click the **Debug** icon.
3. Set breakpoints directly in any core (`org.adempiere.base`, `org.adempiere.ui.zk`, etc.) or plugin (`idempiere-rest`, `idempiere-mcp`) `.java` file.
4. When you or an AI agent edit code:
   - `idp dev --debug --watch` compiles the changed module via Tycho and live-reloads it in Equinox.
   - For instant method-body hot-swap while debugging in IntelliJ, press **Ctrl+Shift+F9** (*Build -> Recompile*) after editing a file in IntelliJ.
5. For unit tests, run `idp test PoExporterTest#testMethod --debug` and attach **`Attach to iDempiere Tests (JDWP <port+1>)`** (default `5006`).

---

## 2. Eclipse IDE (Staying with Eclipse + `idp`)

Eclipse already ships with PDE, so it resolves `org.eclipse.pde.core.requiredPlugins` natively from the existing `.classpath` files via your Eclipse Target Platform. **Do not run `idp ide sync --ide=vscode` when using Eclipse.**

### Option A: `idp` owns Equinox, Eclipse is your Editor & Remote Debugger (Recommended)
This replaces Eclipse PDE's `.launch` configuration management (adding/starting plugins like `idempiere-rest` and `idempiere-mcp`, managing start levels, and stretched debug timeouts) with `idp dev --debug`, while keeping Eclipse's JDT editor and debugger.

1. Generate the Remote Java Application `.launch` files (touches zero `.classpath` / `.project` files):
   ```bash
   idp ide sync --ide=eclipse
   ```
   This writes:
   - `.eclipse/Attach_iDempiere_Server_5005.launch`
   - `.eclipse/Attach_iDempiere_Tests_5006.launch` *(uses `runtime.jdwp.port + 1`)*
2. In Eclipse:
   - Import the launch configs once via **File -> Import -> Run/Debug -> Launch Configurations** and select the `.eclipse/` folder.
   - Enable **Preferences -> General -> Workspace -> Refresh using native hooks or polling** so Eclipse automatically sees edits made by AI coding agents on disk.
3. **Avoid compile races on `target/classes`:** Both Eclipse *Build Automatically* and `idp dev --watch` compile into `target/classes`. Pick one compiler owner:
   - **You mostly edit in Eclipse (*Build Automatically* ON):**
     - Start Equinox with **`idp dev --debug`** *(without `--watch`)*.
     - Attach **`Attach_iDempiere_Server_5005`** in Eclipse. Eclipse compiles to `target/classes` and applies JDWP Hot Code Replace on save.
     - After structural changes (`MANIFEST.MF`, `OSGI-INF`, new classes), run `idp reload <bundle-id>` (without `--build`, since Eclipse already compiled `target/classes`).
   - **AI coding agents mostly edit on disk:**
     - Turn **off** *Project -> Build Automatically* in Eclipse and start Equinox with **`idp dev --debug --watch`**.
     - `idp` handles Tycho compilation + OSGi reload; Eclipse refreshes from disk for code review and remote debugging on `:5005`.

### Option B: Keep Eclipse PDE Launch, Use `idp` for Everything Else
If you prefer launching `server.product` directly from Eclipse PDE, you can still use `idp` for:
- Workspace bootstrap & DB/Jetty setup (`idp dev clone`, `idp dev build`, `idp dev setup`)
- REST JWT & MCP Inspector (`idp rest token --export`, `idp mcp inspect --with-token`)
- PostgreSQL snapshots & migrations (`idp db snapshot`, `idp db migrate`, `idp db restore`)
- Git-friendly 2Pack workflows (`idp pack normalize|diff|build|apply`)
- Headless tests & scaffolding (`idp test`, `idp init`, `idp add`)
- OSGi console & reload (`idp osgi`, `idp reload`) — add `-Dosgi.console=localhost:12612` to your Eclipse PDE launch VM arguments.

---

## 3. VS Code / Antigravity / Cursor (Opt-In)

VS Code and VS Code-based AI editors (Antigravity, Cursor, Windsurf) use Eclipse JDT LS (`redhat.java`), which does not understand Eclipse PDE's `org.eclipse.pde.core.requiredPlugins` and conflicts with `m2e` Maven natures on Tycho POMs.

### Setup
1. Run opt-in VS Code sync:
   ```bash
   idp ide sync --ide=vscode
   # or generate both IntelliJ IDEA and VS Code configs:
   idp ide sync --ide=all
   ```
   This:
   - Backs up original `.classpath` and `.project` files once to `.idp/backups/`.
   - Resolves OSGi `Require-Bundle`, `Import-Package` (including split packages), `Fragment-Host`, attached fragments, and compile-only `org.osgi.service.component.annotations` into explicit `.classpath` entries across all core and plugin modules.
   - Strips `m2e` / `pde` builders and natures from `.project` so JDT LS does not run broken Maven imports, and creates `.settings/org.eclipse.jdt.core.prefs` pinned to Java `17` if missing so VS Code's bundled JDK cannot emit incompatible bytecode.
   - Writes `.vscode/settings.json` (Java 17 runtime, `java.import.maven.enabled: false`, debug display settings), `.vscode/launch.json` (JDWP `runtime.jdwp.port` / `+1`, default `5005` / `5006`, with `stepFilters`, `"projectName": "idempiere-debug-all"`, and `"sourcePaths"`), `idempiere-dev.code-workspace`, and a zero-source synthetic debug umbrella project under `.idp/vscode-debug/` (`idempiere-debug-all`) referencing every synced workspace module so Watch, Debug Console evaluation, hovers, and conditional breakpoints work across all core and plugin bundles in one session.
2. Open `idempiere-dev.code-workspace` (or the workspace folder) in VS Code / Antigravity.
3. If JDT LS had stale cached errors from before running `idp ide sync --ide=vscode`, run **`Java: Clean Java Language Server Workspace`** -> **Reload and delete** once from the Command Palette (`Ctrl+Shift+P`).

### Daily Loop & Git Hygiene
1. Start Equinox in the terminal:
   ```bash
   idp dev --debug --watch
   ```
2. Press **F5** (or run **`Attach to iDempiere Server (JDWP 5005)`** in the Run and Debug panel).
3. **Before committing** changes in tracked Git repos (`idempiere/`, `idempiere-rest/`, `idempiere-mcp/`), restore the pristine PDE `.classpath` and `.project` files:
   ```bash
   idp ide restore
   # Or reset tracked .classpath/.project directly from Git (also clears JDT LS .project mutations):
   idp ide restore --git
   ```

---

## 4. AI Coding Agents (Codex, Antigravity, Claude Code, OpenCode)

Install the global agent skill (and Antigravity `always_on` global rule in `~/.gemini/config/rules/idempiere-cli-dev-debug.md` when `~/.gemini/config` is present) once so every AI coding agent coordinates with `idp dev --watch` instead of running conflicting `./mvnw` commands:

```bash
idp ide ai-init --global
```

When `idp dev --debug --watch` is running, agents check `idp reload --status` (`Dev Watcher: ACTIVE`) and wait for the watcher's compile + OSGi reload result rather than racing Maven builds on `target/classes`.
