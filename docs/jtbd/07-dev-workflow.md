# Development and Debugging Workflow

Run, reload, test, and debug iDempiere core and multi-plugin stacks (for example core + `idempiere-rest` + `idempiere-mcp`) from the terminal alongside IntelliJ IDEA, Eclipse, VS Code, or AI coding agents without requiring Eclipse PDE.

> For detailed per-IDE setup and debugging workflows (IntelliJ IDEA Community, Eclipse, and VS Code / Antigravity / Cursor), see [IDE Workflows](08-ide-workflows.md).

## Prerequisites

- Built iDempiere core checkout (`./mvnw verify` completed so `org.idempiere.p2/target/products/org.adempiere.server.product/...` exists)
- Local `idempiere.properties`, `idempiereEnv.properties`, `jettyhome/`, and `hazelcast.xml` configured in the iDempiere checkout
- Optional plugin checkouts or built p2 repositories

## Fresh Workspace Bootstrap (Clone -> Build -> Setup -> Run)

You can go from an empty directory to a running Eclipse-free iDempiere + `idempiere-rest` + `idempiere-mcp` stack using only `idp`:

```bash
mkdir idempiere-ws && cd idempiere-ws

# 1. Clone iDempiere core + official plugins (idempiere-rest and idempiere-mcp)
idp dev clone --all
# Or pick individually: idp dev clone --with-rest --with-mcp [--branch=master] [--shallow]

# 2. Initial full Maven/Tycho build (./mvnw verify for core, then idempiere-rest, then idempiere-mcp)
#    Use --clean to force 'clean verify' (auto-enabled if stale >Java 17 bytecode is detected)
idp dev build

# 3. Connect to an existing DB (or add --import-seed for a fresh DB) + configure Jetty & Hazelcast
idp dev setup -i
# Non-interactive example:
# idp dev setup --db-host localhost --db-port 5432 --db-name idempiere \
#   --db-user adempiere --db-pass adempiere --http-port 8080 --https-port 8443

# 4. Generate idempiere.dev.yaml and sync VS Code / IntelliJ IDEA configs
idp dev init idempiere idempiere-rest idempiere-mcp --sync

# 5. Boot Equinox with JDWP + OSGi diag + live auto-compile/reload
idp dev --debug --watch
```

Alternatively, bootstrap everything (including Docker PostgreSQL) in one command via `setup-dev-env`:

```bash
idempiere-cli setup-dev-env --ide=vscode --include-rest --include-mcp --with-docker --non-interactive
# Alternatives: --ide=idea or --ide=none
```

## 1. Generate `idempiere.dev.yaml`

Run `dev init` in your workspace directory (parent of `idempiere/` and your plugin repos). Subfolders are **not** scanned by default — pass the exact folders you want, use `-i` for an interactive picker, or pass `--scan`:

```bash
# Scan ONLY idempiere, idempiere-rest, and idempiere-mcp
idempiere-cli dev init idempiere idempiere-rest idempiere-mcp

# Or pick interactively from discovered plugins
idempiere-cli dev init -i

# Or include plugins outside the current directory and sync IDE configs immediately
idempiere-cli dev init --plugin=../idempiere-master/idempiere-mcp/org.idempiere.mcp.server --sync
```

This generates an `idempiere.dev.yaml` like:

```yaml
runtime:
  idempiere: ../idempiere
  jdwp:
    port: 5005
    suspend: false
  osgiConsolePort: 12612
  debugTimeoutMs: 3600000

plugins:
  # Prebuilt p2 repository artifact (zero JAR copying, attaches sibling *-sources.jar on ide sync)
  - id: com.trekglobal.idempiere.rest.api
    source: p2:file://../idempiere-rest/com.trekglobal.idempiere.extensions.p2/target/repository
    startLevel: 5
    autoStart: true

  # Local source plugin (live classes mounted via dev.properties)
  - id: org.idempiere.mcp.server
    path: ../../idempiere-master/idempiere-mcp/org.idempiere.mcp.server
    startLevel: 5
    autoStart: true

env:
  MCP_CORS_ORIGIN: "*"
```

## 2. Synchronize Editor Project and Debug Configs

IntelliJ IDEA Community (recommended) and VS Code / Antigravity (`eclipse.jdt.ls`) do not natively resolve `org.eclipse.pde.core.requiredPlugins` from Tycho target platforms. `ide sync` resolves OSGi `Require-Bundle`, `Import-Package`, `Fragment-Host` class providers, and `-sources.jar` attachments and generates editor attach configs:

```bash
# Default: IntelliJ IDEA (.idea/ only — touches ZERO tracked .classpath/.project files)
idempiere-cli ide sync

# Opt-in: VS Code / Antigravity / Cursor (also rewrites .classpath/.project with backups)
idempiere-cli ide sync --ide=vscode

# Or generate both IntelliJ IDEA and VS Code configs
idempiere-cli ide sync --ide=all
```

This generates:
- **IntelliJ IDEA (default):** `.idea/modules/*.iml` (linking sibling workspace modules directly), `.idea/modules.xml`, `.idea/misc.xml`, `.idea/compiler.xml`, and Remote JVM Debug run configurations for `runtime.jdwp.port` (default `5005`, server) and `runtime.jdwp.port + 1` (default `5006`, tests).
- **VS Code (`--ide=vscode` or `--ide=all`):** updated `.classpath`/`.project` for all local core modules and `path:` plugins (backed up in `.idp/backups/`), `.vscode/launch.json` (with step filters), `.vscode/settings.json` (Java 17 runtime, m2e disabled), and `idempiere-dev.code-workspace`.

If you used `--ide=vscode` or `--ide=all`, restore the original PDE `.classpath`/`.project` files before committing:

```bash
idempiere-cli ide restore
```

## 3. Launch Equinox with JDWP and OSGi Diagnostics

Preview the generated overlay and launch command without starting the server:

```bash
idempiere-cli dev --debug --dry-run
```

Boot Equinox from the ephemeral overlay under `.idp/runtime/<profile>/` (the base iDempiere product is never modified):

```bash
# Launch with JDWP, stretched Jetty idle timeouts, post-boot OSGi diag, and live watch-compile-reload
idempiere-cli dev --debug --watch

# Compile local source plugins before booting and wait for debugger at startup (Activator breakpoints)
idempiere-cli dev --build --debug --suspend

# Reset Equinox OSGi state cache on startup
idempiere-cli dev --debug --clean

# Run in the background (logs to .idp/runtime/<profile>/server.log) and manage lifecycle
idempiere-cli dev --debug --watch --daemon
idempiere-cli dev status
idempiere-cli dev restart --build
idempiere-cli dev stop
```

Once Equinox starts, `dev` mounts all local core source modules and plugins via `dev.properties`, connects to the Equinox Gogo console (`localhost:12612`), verifies declared plugins, and automatically runs `diag <id>` on any bundle stuck in `INSTALLED`.

## 4. Edit, Compile, Reload, and OSGi Console

For method-body edits while attached via JDWP, your editor's Hot Code Replace updates running classes in place.

For structural changes (`MANIFEST.MF`, `OSGI-INF`, new classes, or edits made by AI agents on disk), either run with `dev --watch` or trigger reload manually:

```bash
# Compile a single bundle and trigger OSGi update + refresh + start + diag
idempiere-cli reload org.idempiere.mcp.server --build

# Check overall bundle health and diagnose any unresolved bundles
idempiere-cli reload --status

# Run any ad-hoc Equinox/Gogo command without manual telnet negotiation
idempiere-cli osgi ss mcp
idempiere-cli osgi diag 390
```

## 5. REST & MCP Debugging Helpers

```bash
# Obtain a scoped REST JWT bearer token (two-step POST + PUT /api/v1/auth/tokens)
eval $(idempiere-cli rest token -u SuperUser -p System --client GardenWorld --export)

# Or print structured JSON with clientId/roleId/organizationId
idempiere-cli rest token --json

# Wait for local /mcp/ readiness and launch @modelcontextprotocol/inspector
idempiere-cli mcp inspect --with-token
```

## 6. Run Headless Unit Tests (with Optional Debugger Attach)

Run JUnit/OSGi tests in `org.idempiere.test` (automatically supplying the required 25-module Tycho `-pl` reactor list) or in a plugin repository:

```bash
# Run a single test class or method
idempiere-cli test PoExporterTest#testExport

# Suspend test JVM on JDWP port (runtime.jdwp.port + 1, default 5006) so VS Code / IntelliJ IDEA can attach
idempiere-cli test PoExporterTest --debug

# Preview the exact Maven command
idempiere-cli test PoExporterTest --debug --dry-run
```

## 7. Database Snapshots, Migrations, and Git-Friendly 2Pack

Before applying risky migrations, 2Packs, or agentic experiments, snapshot your local PostgreSQL database:

```bash
# Create and list local snapshots under .idp/snapshots/ (with .meta.json metadata)
# --home is optional when idempiere.dev.yaml is present; the executed command is always printed
idempiere-cli db snapshot before-2pack                 # Default: --format=custom (.dump)
idempiere-cli db snapshot before-2pack --format=plain  # Plain SQL (.sql), restored via psql
idempiere-cli db snapshots

# Apply pending core SQL migration scripts (wraps RUN_SyncDBDev.sh)
idempiere-cli db migrate

# Roll back in seconds if needed (auto-detects .dump vs .sql)
idempiere-cli db restore before-2pack
```

Track 2Packs cleanly in Git and apply them headlessly via REST:

```bash
# Strip volatile timestamps/audit fields and sort keys/attributes for clean Git PR diffs
# Supports PackOut.yaml, PackOut.json, and PackOut.xml
idempiere-cli pack normalize ./2Pack_1.0.0.zip -o ./2pack/my-feature

# Review semantic AD differences between two 2Packs
idempiere-cli pack diff ./2Pack_v1.zip ./2Pack_v2.zip

# Rebuild a valid 2Pack ZIP or apply directly from the normalized directory via REST PackIn
# (auto-detects System vs. Tenant from package.Client / Client attribute)
idempiere-cli pack apply ./2pack/my-feature
```

## 8. Scaffold AI Agent Instructions (and Avoid Concurrent Maven Races)

When `dev --watch` runs alongside an AI coding agent (Antigravity, Codex, Claude Code, OpenCode), `idempiere-cli` coordinates builds automatically:
- `dev --watch` records its live PID and latest per-bundle compile/reload status in `.idp/runtime/<profile>/watch.json`.
- `BundleBuildService` acquires a cross-process per-bundle file lock (`.idp/locks/<bsn>.lock`) so concurrent compiles never corrupt `target/classes/`.
- `idempiere-cli reload --status` prints both the active watcher state and OSGi bundle health, and `reload <bsn> --build` skips redundant Maven builds if `dev --watch` already compiled newer than the latest source edit.

Generate a tailored `AGENTS.md`, `.agents/skills/idempiere-cli-dev-debug/SKILL.md`, and `CLAUDE.md` / `GEMINI.md` pointers for any plugin or workspace so AI agents check `reload --status` instead of launching competing `./mvnw` builds:

```bash
# Recommended for all repos (including unmodified iDempiere core): install the global skill
# (~/.agents/skills/) and Antigravity always_on rule (~/.gemini/config/rules/) once
idempiere-cli ide ai-init --global

# Or scaffold AGENTS.md + .agents/skills/ in a plugin or parent workspace
idempiere-cli ide ai-init --dir=./my-plugin

# Or idempotently append a fenced idempiere-cli block to an existing AGENTS.md
idempiere-cli ide ai-init --dir=./my-plugin --append
```
