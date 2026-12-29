---
name: idempiere-cli-dev-debug
description: Run, debug, reload, test, and sync IDE classpaths for iDempiere core and multi-plugin stacks without Eclipse PDE using idempiere-cli dev, reload, ide, and test commands.
---

# iDempiere Eclipse-Free Dev & Debug Loop

Use `idempiere-cli` to run and debug iDempiere Equinox and multi-plugin stacks (for example core + `idempiere-rest` + `idempiere-mcp`) from the terminal and attach from VS Code, Antigravity, or IntelliJ IDEA without Eclipse PDE.

## Agent Build Coordination (Avoid Racing `dev --watch`)

Before running any Maven build after editing code:

1. Run `idempiere-cli reload --status`.
2. If output shows **`Dev Watcher: ACTIVE`**, **do NOT invoke `./mvnw` or `mvn` manually** — `dev --watch` already runs Tycho compilation (`tycho-compiler` + `tycho-ds`) and OSGi hot-reload automatically. Re-run `idempiere-cli reload --status` to confirm `[SUCCESS]` and `INSTALLED: 0`.
3. If Equinox is running without `--watch`, run `idempiere-cli reload <bundle-id> --build`.
4. If no Equinox server is running, use `idempiere-cli test [Class#method]` for unit tests or `idempiere-cli dev --build` to launch and test live.

## 1. Clone, Build, Configure DB + Jetty, and `idempiere.dev.yaml`

On a fresh workspace:

```bash
# Clone idempiere core + official plugins (idempiere-rest, idempiere-mcp)
idempiere-cli dev clone --all

# Initial Maven/Tycho verify build (core, then idempiere-rest, then idempiere-mcp)
# Use --clean to force 'clean verify' (auto-enabled if stale >Java 17 bytecode is detected)
idempiere-cli dev build

# Connect to an existing DB and configure Jetty + Hazelcast + keystore
idempiere-cli dev setup --db-host localhost --db-port 5432 --db-name idempiere \
  --db-user adempiere --http-port 8080 --https-port 8443

# Generate idempiere.dev.yaml from explicit folders
idempiere-cli dev init idempiere idempiere-rest idempiere-mcp
```

Example `idempiere.dev.yaml`:

```yaml
runtime:
  idempiere: ../idempiere
  jdwp:
    port: 5005
    suspend: false
  osgiConsolePort: 12612

plugins:
  # Prebuilt p2 repository artifact (attaches sibling *-sources.jar during ide sync)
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

## 2. Synchronize IDE Project and Debug Configs

```bash
# Default: IntelliJ IDEA (.idea/ with modules + Remote Debug jdwp.port / +1; touches zero tracked files)
idempiere-cli ide sync

# Eclipse: generate .eclipse/Attach_iDempiere_Server_<port>.launch & Tests_<port+1>.launch (touches zero tracked files)
idempiere-cli ide sync --ide=eclipse

# Opt-in: VS Code / Antigravity / Cursor (also rewrites .classpath/.project with backups in .idp/backups/)
idempiere-cli ide sync --ide=vscode

# Restore pristine PDE .classpath/.project files before committing (only needed if --ide=vscode or --ide=all was used)
idempiere-cli ide restore
# Or reset tracked .classpath/.project directly from Git (also clears JDT LS .project mutations)
idempiere-cli ide restore --git
```

## 3. Boot Equinox with JDWP and Automated OSGi Diagnostics

```bash
# Dry-run: generate ephemeral .idp/runtime/<profile>/ overlay and inspect launch command
idempiere-cli dev --debug --dry-run

# Launch Equinox with JDWP on port 5005, stretched Jetty idle timeouts, and post-boot OSGi diag
idempiere-cli dev --debug

# Watch local core modules and source plugins for live auto-compile + OSGi reload
idempiere-cli dev --debug --watch

# Compile local source plugins before booting, suspend for early Activator breakpoints
idempiere-cli dev --build --debug --suspend

# Run in the background (logs to .idp/runtime/<profile>/server.log) and manage lifecycle
idempiere-cli dev --debug --watch --daemon
idempiere-cli dev status
idempiere-cli dev restart --build
idempiere-cli dev stop [--force] [--timeout=15]
```

## 4. Reload Changed Bundles or Query OSGi Console

```bash
# Check bundle health and run diag on any INSTALLED bundles
idempiere-cli reload --status

# Compile and OSGi update/refresh a single bundle without restarting Equinox
idempiere-cli reload org.idempiere.mcp.server --build

# Execute ad-hoc Equinox/Gogo commands
idempiere-cli osgi ss mcp
idempiere-cli osgi diag 390
```

## 5. REST Token & MCP Inspector Helpers

```bash
# Obtain a scoped REST JWT bearer token (auto-detects local Jetty HTTP port)
eval $(idempiere-cli rest token --client GardenWorld --export)

# Wait for /mcp/ readiness and launch @modelcontextprotocol/inspector
idempiere-cli mcp inspect --with-token
```

## 6. Run Headless Unit Tests (with Optional Debugger Attach)

```bash
# Run a single core JUnit/OSGi test
idempiere-cli test PoExporterTest#testMethod

# Suspend test JVM on JDWP port (runtime.jdwp.port + 1, default 5006) so VS Code / IntelliJ IDEA can attach
idempiere-cli test PoExporterTest --debug
```

## 7. DB Lifecycle, Git-Friendly 2Pack, and Agent Rules

```bash
# Snapshot PostgreSQL before risky AD/SQL changes, run migrations, or restore
# (--home is optional when idempiere.dev.yaml is present; supports --format=custom|plain)
idempiere-cli db snapshot before-change [--format=plain]
idempiere-cli db snapshots
idempiere-cli db migrate
idempiere-cli db restore before-change

# Normalize 2Pack for Git diffs, compare 2Packs, or apply via REST PackIn
idempiere-cli pack normalize ./2Pack.zip -o ./2pack/feature
idempiere-cli pack diff ./2Pack_v1.zip ./2Pack_v2.zip
idempiere-cli pack apply ./2pack/feature

# Install global skill (~/.agents/skills/) and Antigravity always_on rule (~/.gemini/config/rules/)
idempiere-cli ide ai-init --global

# Or scaffold AGENTS.md for a plugin or workspace
idempiere-cli ide ai-init --dir=./my-plugin
```
