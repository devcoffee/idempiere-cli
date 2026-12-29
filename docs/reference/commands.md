# Command Reference

This page is the practical command index. For complete flags, use `--help` per command.
For stability guarantees and compatibility scope, see [Core Contract (v1)](core-contract.md).

## Environment

### `doctor`
Check required tools and optional prerequisites.

```bash
idempiere-cli doctor
idempiere-cli doctor --fix
idempiere-cli doctor --dir ./my-plugin
idempiere-cli doctor --json
```

### `setup-dev-env`
Bootstrap source, DB, and (optionally) Eclipse workspace.

Java preflight is branch-aware:
- `--branch=release-12` requires Java 17
- `--branch=master` and `release-13+` require Java 21

```bash
idempiere-cli setup-dev-env --with-docker
idempiere-cli setup-dev-env --ide=vscode --with-docker --non-interactive
idempiere-cli setup-dev-env --ide=idea --with-docker --non-interactive
idempiere-cli setup-dev-env --db=oracle --with-docker
idempiere-cli setup-dev-env --with-docker --skip-workspace --non-interactive
```

## Scaffolding

### `init`
Create a new plugin project.

```bash
idempiere-cli init org.mycompany.myplugin
idempiere-cli init org.mycompany.myplugin --standalone
idempiere-cli init org.mycompany.myplugin --with-fragment --with-feature
idempiere-cli init org.mycompany.myplugin --interactive
```

### `add`
Add modules or components to existing projects.

```bash
idempiere-cli add plugin org.mycompany.myplugin.extra
idempiere-cli add fragment
idempiere-cli add feature

idempiere-cli add callout --name=MyCallout --to=./plugin
idempiere-cli add process --name=MyProcess --to=./plugin
idempiere-cli add jasper-report --name=SalesSummary --to=./plugin
idempiere-cli add test --dir=./plugin
```

`add jasper-report` scaffolds:
- `reports/<Name>.jrxml`
- `src/<package>/fontfamily.xml`
- `src/<package>/jasperreports_extension.properties`

Internal AI flags (`--prompt`, `--show-ai-prompt`, `--save-ai-debug`) are hidden from public help.
Use them only for internal/dev diagnostics; they are not part of the released core contract.

## Quality and Analysis

### `validate`
Validate plugin structure and conventions.

```bash
idempiere-cli validate ./plugin
idempiere-cli validate --strict ./plugin
idempiere-cli validate --json ./plugin
```

Exit codes:
- `0`: valid (or only warnings in non-strict mode)
- `1`: validation errors
- `2`: strict mode warning failure (`--strict` with warnings)

### `deps`
Analyze imports vs `Require-Bundle`.

```bash
idempiere-cli deps --dir=./plugin
idempiere-cli deps --json --dir=./plugin
```

### `info`
Show plugin metadata and component overview.

```bash
idempiere-cli info --dir=./plugin
idempiere-cli info --json --dir=./plugin
idempiere-cli info --verbose --dir=./plugin
idempiere-cli info --dir=./my-multi-module-root
```

Includes:
- OSGi surface summary (`Require-Bundle`, `Import-Package`, `Export-Package`)
- registered `plugin.xml` extensions (when present)
- DS component declarations (`Service-Component` / `OSGI-INF`)
- build artifact status from `target/*.jar`
- multi-module overview when run at project root

## Deploy & Distribution

### `dev`
Clone core & official plugins (`dev clone`), run initial/full `mvnw verify` builds (`dev build`), configure DB + Jetty + Hazelcast (`dev setup`), generate `idempiere.dev.yaml` (`dev init`), or launch iDempiere Equinox from an ephemeral, non-mutating overlay (no Eclipse PDE required).

```bash
idempiere-cli dev clone --all                             # Clone idempiere, idempiere-rest, idempiere-mcp
idempiere-cli dev clone --with-rest --with-mcp --build --init
idempiere-cli dev build                                   # Run mvnw verify for core + official/configured plugins
idempiere-cli dev build idempiere idempiere-rest idempiere-mcp
idempiere-cli dev build --plugins-only                    # Rebuild only plugins against core p2 repo
idempiere-cli dev build --clean                           # Force 'clean verify' (auto-enabled on stale >Java 17 bytecode)
idempiere-cli dev setup --db-host localhost --db-name idempiere --db-user adempiere --db-pass adempiere --http-port 8080 --https-port 8443
idempiere-cli dev setup -i                                # Interactive DB + Jetty setup (supports --migrate / --import-seed)
idempiere-cli dev init                                    # Core only (no subfolder scan)
idempiere-cli dev init idempiere idempiere-rest idempiere-mcp   # Scan ONLY the listed folders
idempiere-cli dev init -i                                 # Interactive plugin picker
idempiere-cli dev init --scan --exclude=old-plugin        # Opt-in full scan with exclusions
idempiere-cli dev init --plugin=../other-repo/org.example.plugin --sync
idempiere-cli dev --debug
idempiere-cli dev --debug --watch
idempiere-cli dev --debug --watch --daemon                # Run in background (logs to .idp/runtime/<profile>/server.log)
idempiere-cli dev status                                  # Check running PID, uptime, watcher, and OSGi bundle health
idempiere-cli dev stop                                    # Gracefully stop the tracked Equinox dev server (--force / --timeout)
idempiere-cli dev restart [--build] [--daemon|--foreground] # Stop and restart, inheriting previous flags
idempiere-cli dev --config ./idempiere.dev.yaml --debug --dry-run
idempiere-cli dev --build --debug --suspend --clean
```

### `reload`
Compile and reload an OSGi bundle in a running Equinox dev server via the OSGi console (`update` + `refresh` + `start` + `diag`), or check runtime bundle health.

```bash
idempiere-cli reload --status
idempiere-cli reload org.idempiere.mcp.server --build
```

### `osgi`
Run any Equinox/Gogo console command against a running dev instance over telnet (handles RFC 1091 `TTYPE` negotiation automatically).

```bash
idempiere-cli osgi ss rest
idempiere-cli osgi diag 390
```

### `rest`
Protocol-aware helpers for local iDempiere REST API development.

```bash
idempiere-cli rest token -u SuperUser -p System --client GardenWorld
eval $(idempiere-cli rest token --export)
idempiere-cli rest token --json
```

### `mcp`
Protocol-aware helpers for local iDempiere MCP Server inspection.

```bash
idempiere-cli mcp inspect
idempiere-cli mcp inspect --with-token --client GardenWorld
idempiere-cli mcp inspect --dry-run
```

### `ide`
Synchronize IDE project metadata and generate editor debug/workspace configs (defaults to IntelliJ IDEA `.idea/`; supports `--ide=eclipse` for `.eclipse/*.launch`, `--ide=vscode` for `.classpath`/`.project`/`.vscode/*`/`idempiere-dev.code-workspace`, or `--ide=all`), restore backed-up PDE `.classpath`/`.project` files, or scaffold `AGENTS.md` for AI coding agents. See [IDE Workflows](../jtbd/08-ide-workflows.md).

```bash
idempiere-cli ide sync                           # Default: IntelliJ IDEA (.idea/, zero tracked-file changes)
idempiere-cli ide sync --ide=eclipse             # Eclipse Remote Java Application .launch files (jdwp.port / +1)
idempiere-cli ide sync --ide=vscode              # Opt-in: VS Code / Antigravity / Cursor JDT LS configs
idempiere-cli ide restore                        # Restore backed-up PDE .classpath/.project files (and remove generated jdt.core.prefs)
idempiere-cli ide restore --git                  # Also reset tracked .classpath/.project via 'git checkout --' across core and plugins
idempiere-cli ide ai-init --global               # Install global skill (~/.agents/skills/) & Antigravity always_on rule (~/.gemini/config/rules/)
idempiere-cli ide ai-init --dir=./my-plugin      # Scaffold AGENTS.md + .agents/skills/ in a plugin or workspace
idempiere-cli ide ai-init --dir=./my-plugin --append  # Idempotently append/update a fenced section in existing AGENTS.md
```

### `db`
Local database lifecycle helpers for applying iDempiere SQL migrations (`RUN_SyncDBDev.sh`) and taking/restoring PostgreSQL snapshots (`pg_dump` custom `.dump` or plain `.sql` via `--format`, restored with `pg_restore` or `psql`). Uses `idempiere.dev.yaml` automatically (`--home` optional).

```bash
idempiere-cli db migrate
idempiere-cli db snapshot before-packin                 # Default: --format=custom (.dump)
idempiere-cli db snapshot before-packin --format=plain  # Plain SQL (.sql), loaded via psql
idempiere-cli db snapshots                              # Lists snapshots with sidecar metadata
idempiere-cli db restore before-packin                  # Auto-detects .dump vs .sql
```

### `pack`
Git-friendly 2Pack workflows for YAML (`PackOut.yaml`), JSON (`PackOut.json`), and XML (`PackOut.xml`): normalize descriptors (stripping volatile timestamps/audit fields), rebuild valid 2Pack ZIPs, diff 2Packs, and apply via iDempiere REST PackIn (auto-detecting System vs. Tenant).

```bash
idempiere-cli pack normalize ./2Pack_1.0.0.zip -o ./2pack/my-feature
idempiere-cli pack diff ./2Pack_v1.zip ./2Pack_v2.zip
idempiere-cli pack build ./2pack/my-feature -o ./target/my-feature.zip
idempiere-cli pack apply ./2pack/my-feature --log-migration-script
```

### `test`
Run headless JUnit/OSGi Tycho tests for iDempiere core (`org.idempiere.test`) or a plugin repository, with optional JDWP suspend (`-DdebugPort`).

```bash
idempiere-cli test PoExporterTest
idempiere-cli test PoExporterTest#testExport --debug --debug-port=5006  # default: runtime.jdwp.port + 1 (or 5006)
idempiere-cli test PoExporterTest --dry-run
```

### `deploy`
Deploy built JAR to iDempiere instance.

If `--dir` points to a multi-module root, CLI resolves the primary `.base` module automatically.

```bash
idempiere-cli deploy --dir=./plugin --target=/opt/idempiere
idempiere-cli deploy --dir=./plugin --target=/opt/idempiere --hot
idempiere-cli deploy --dir=./multi-module-root --target=/opt/idempiere
```

### `migrate`
Migrate plugin between iDempiere platform versions.

```bash
idempiere-cli migrate --from=12 --to=13 --dir=./plugin
```

### `dist`
Create distribution packages for iDempiere core or plugins.

Auto-detects project type (core source vs plugin) and produces appropriate artifacts:
- **Core**: per-platform server ZIPs + checksums (Jenkins/SourceForge format)
- **Plugin (multi-module)**: plugin JAR ZIP + p2 repository ZIP + checksums
- **Plugin (standalone)**: plugin JAR ZIP + checksums

```bash
# Core: build and create server distribution ZIPs
idempiere-cli dist --source-dir=./idempiere --output=./dist

# Core: skip build, just repackage existing artifacts
idempiere-cli dist --source-dir=./idempiere --skip-build

# Core: full clean build with custom version label
idempiere-cli dist --source-dir=./idempiere --clean --version-label=13

# Plugin: build and package (auto-detects multi-module or standalone)
idempiere-cli dist --dir=./my-plugin

# Plugin: skip build, just package existing artifacts
idempiere-cli dist --dir=./my-plugin --skip-build
```

## Utilities

### `config`
Manage CLI config.

```bash
idempiere-cli config init
idempiere-cli config show
idempiere-cli config get defaults.vendor
idempiere-cli config set defaults.vendor MyCompany
```

### `skills`
Internal/experimental command (hidden from default help).
Manage skill sources when explicitly working on experimental AI path.

```bash
idempiere-cli skills list
idempiere-cli skills sync
idempiere-cli skills which idempiere-cli-build-deploy
idempiere-cli skills source list
idempiere-cli skills source add --name=official --url=https://github.com/hengsin/idempiere-skills.git --priority=1
idempiere-cli skills source remove --name=official
```

### `upgrade`
Self-update from GitHub releases.

```bash
idempiere-cli upgrade
```

### `generate-completion`
Generate shell completion script.

```bash
idempiere-cli generate-completion > ~/.idempiere-cli-completion.bash
```
