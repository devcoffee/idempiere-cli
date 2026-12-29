package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.SetupConfig;
import org.idempiere.cli.service.SetupDevEnvService;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Bootstraps a complete iDempiere development environment.
 *
 * <p>Automates the entire setup process:
 * <ol>
 *   <li>Clone iDempiere source code from GitHub</li>
 *   <li>Create and configure PostgreSQL/Oracle database</li>
 *   <li>Import seed data and apply migrations</li>
 *   <li>Download and configure Eclipse IDE</li>
 *   <li>Import projects into Eclipse workspace</li>
 *   <li>Configure target platform and preferences</li>
 * </ol>
 *
 * <h2>Database Options</h2>
 * <ul>
 *   <li><b>Native</b>: Uses existing PostgreSQL/Oracle installation</li>
 *   <li><b>Docker</b> ({@code --with-docker}): Creates containerized database</li>
 * </ul>
 *
 * <h2>Example Usage</h2>
 * <pre>
 * # Full setup with Docker database
 * idempiere-cli setup-dev-env --with-docker
 *
 * # Use existing database
 * idempiere-cli setup-dev-env --db-host=localhost --db-name=idempiere
 *
 * # Skip database setup (database already configured)
 * idempiere-cli setup-dev-env --skip-db
 * </pre>
 *
 * <h2>Requirements</h2>
 * <p>Requires a graphical environment (display) for Eclipse workspace setup.
 * Use {@code --skip-workspace} on headless servers.
 *
 * @see SetupDevEnvService#setup(SetupConfig)
 */
@Command(
        name = "setup-dev-env",
        description = "Bootstrap a complete local iDempiere development environment",
        mixinStandardHelpOptions = true
)
public class SetupDevEnvCommand implements Callable<Integer> {

    @Option(names = "--ide", description = "Target IDE: eclipse, vscode, idea, or none (default: eclipse)", defaultValue = "eclipse")
    String ide;

    @Option(names = "--db", description = "Database type: postgresql or oracle (default: postgresql)", defaultValue = "postgresql")
    String dbType;

    @Option(names = "--with-docker", description = "Create database using Docker")
    boolean withDocker;

    @Option(names = "--branch", description = "iDempiere branch to checkout (default: master)", defaultValue = "master")
    String branch;

    @Option(names = "--repository-url", description = "iDempiere Git repository URL",
            defaultValue = "https://github.com/idempiere/idempiere.git")
    String repositoryUrl;

    @Option(names = "--source-dir", description = "Path to iDempiere source directory")
    Path sourceDir;

    @Option(names = "--eclipse-dir", description = "Path to Eclipse installation directory")
    Path eclipseDir;

    @Option(names = "--db-host", description = "Database host (default: localhost)", defaultValue = "localhost")
    String dbHost;

    @Option(names = "--db-port", description = "Database port (default: 5432)", defaultValue = "5432")
    int dbPort;

    @Option(names = "--db-name", description = "Database name (default: idempiere)", defaultValue = "idempiere")
    String dbName;

    @Option(names = "--db-user", description = "Database user (default: adempiere)", defaultValue = "adempiere")
    String dbUser;

    @Option(names = "--db-pass", description = "Database password (default: adempiere)", defaultValue = "adempiere")
    String dbPass;

    @Option(names = "--db-admin-pass", description = "Database admin password (default: postgres)", defaultValue = "postgres")
    String dbAdminPass;

    @Option(names = "--http-port", description = "HTTP port (default: 8080)", defaultValue = "8080")
    int httpPort;

    @Option(names = "--https-port", description = "HTTPS port (default: 8443)", defaultValue = "8443")
    int httpsPort;

    @Option(names = "--skip-build", description = "Skip Maven build (use if source is already built)")
    boolean skipBuild;

    @Option(names = "--skip-db", description = "Skip database setup")
    boolean skipDb;

    @Option(names = "--skip-workspace", description = "Skip Eclipse workspace setup")
    boolean skipWorkspace;

    @Option(names = "--include-rest", description = "Also clone and build idempiere-rest as a sibling repository")
    boolean includeRest;

    @Option(names = "--include-mcp", description = "Also clone and build idempiere-mcp as a sibling repository")
    boolean includeMcp;

    @Option(names = "--install-copilot", description = "Install GitHub Copilot plugin in Eclipse")
    boolean installCopilot;

    @Option(names = "--docker-postgres-name", description = "Docker container name (default: idempiere-postgres)",
            defaultValue = "idempiere-postgres")
    String dockerContainerName;

    @Option(names = "--docker-postgres-version", description = "Docker PostgreSQL version (default: 16)",
            defaultValue = "16")
    String dockerPostgresVersion;

    @Option(names = "--oracle-docker-container", description = "Oracle Docker container name (default: idempiere-oracle)",
            defaultValue = "idempiere-oracle")
    String oracleDockerContainer;

    @Option(names = "--oracle-docker-image", description = "Oracle Docker image (default: gvenzl/oracle-xe:21-slim)",
            defaultValue = "gvenzl/oracle-xe:21-slim")
    String oracleDockerImage;

    @Option(names = "--oracle-docker-home", description = "Oracle Docker home directory (default: /opt/oracle)",
            defaultValue = "/opt/oracle")
    String oracleDockerHome;

    @Option(names = "--non-interactive", description = "Run without prompting for confirmation")
    boolean nonInteractive;

    @Option(names = "--continue-on-error", description = "Continue setup even if a step fails")
    boolean continueOnError;

    @Option(names = "--dry-run", description = "Validate parameters and print configuration without executing")
    boolean dryRun;

    @Inject
    SetupDevEnvService setupDevEnvService;

    @Override
    public Integer call() {
        String normalizedDbType = dbType.toLowerCase(Locale.ROOT);
        String normalizedIde = ide != null ? ide.trim().toLowerCase(Locale.ROOT) : "eclipse";

        // Validate parameter combinations
        if (!validateParameters(normalizedDbType, normalizedIde)) {
            return ExitCodes.VALIDATION_ERROR;
        }

        // Dry run: validate only, don't execute
        if (dryRun) {
            System.out.println("Dry run: parameter validation complete.");
            return ExitCodes.SUCCESS;
        }

        // Check for headless environment BEFORE doing any work (only Eclipse requires a display)
        if (!skipWorkspace && "eclipse".equals(normalizedIde) && isHeadlessEnvironment()) {
            System.err.println("Error: Graphical environment not available.");
            System.err.println("Impact: Eclipse setup/import will be skipped; this run is suitable for build/automation only.");
            System.err.println("Try: idempiere-cli setup-dev-env --ide=vscode --non-interactive  (or --skip-workspace)");
            return ExitCodes.STATE_ERROR;
        }

        SetupConfig config = new SetupConfig();

        // Normalize paths to absolute to avoid issues when running from different directories
        Path resolvedSourceDir = (sourceDir != null ? sourceDir : Path.of("idempiere")).toAbsolutePath().normalize();
        Path resolvedEclipseDir = (eclipseDir != null ? eclipseDir : Path.of("eclipse")).toAbsolutePath().normalize();

        config.setSourceDir(resolvedSourceDir);
        config.setEclipseDir(resolvedEclipseDir);
        config.setIde(normalizedIde);
        config.setBranch(branch);
        config.setRepositoryUrl(repositoryUrl);
        config.setDbType(normalizedDbType);
        config.setDbHost(dbHost);
        config.setDbPort(dbPort);
        config.setDbName(dbName);
        config.setDbUser(dbUser);
        config.setDbPass(dbPass);
        config.setDbAdminPass(dbAdminPass);
        config.setHttpPort(httpPort);
        config.setHttpsPort(httpsPort);
        config.setUseDocker(withDocker);
        config.setDockerContainerName(dockerContainerName);
        config.setDockerPostgresVersion(dockerPostgresVersion);
        config.setOracleDockerContainer(oracleDockerContainer);
        config.setOracleDockerImage(oracleDockerImage);
        config.setOracleDockerHome(oracleDockerHome);
        config.setSkipBuild(skipBuild);
        config.setSkipDb(skipDb);
        config.setSkipWorkspace(skipWorkspace);
        config.setIncludeRest(includeRest);
        config.setIncludeMcp(includeMcp);
        config.setInstallCopilot(installCopilot);
        config.setNonInteractive(nonInteractive);
        config.setContinueOnError(continueOnError);

        return setupDevEnvService.setup(config);
    }

    /**
     * Validate parameter combinations for consistency.
     * Returns true if validation passes, false if there are errors.
     */
    private boolean validateParameters(String normalizedDbType, String normalizedIde) {
        boolean hasErrors = false;

        // Validate IDE selection
        if (!"eclipse".equals(normalizedIde)
                && !"vscode".equals(normalizedIde)
                && !"idea".equals(normalizedIde)
                && !"none".equals(normalizedIde)) {
            if (skipWorkspace) {
                System.err.println("Warning: --ide is ignored when --skip-workspace is set.");
            } else {
                System.err.println("Error: Unsupported IDE '" + ide
                        + "'. Supported values: eclipse, vscode, idea, none.");
                hasErrors = true;
            }
        }

        // Validate database type
        if (!"postgresql".equals(normalizedDbType) && !"oracle".equals(normalizedDbType)) {
            if (skipDb) {
                System.err.println("Warning: --db is ignored when --skip-db is set.");
            } else {
                System.err.println("Error: Unsupported database type '" + dbType + "'. Use 'postgresql' or 'oracle'.");
                hasErrors = true;
            }
        }

        // Validate port ranges
        if (!skipDb && (dbPort < 1 || dbPort > 65535)) {
            System.err.println("Error: --db-port must be between 1 and 65535.");
            hasErrors = true;
        }
        if (!skipDb && (httpPort < 1 || httpPort > 65535)) {
            System.err.println("Error: --http-port must be between 1 and 65535.");
            hasErrors = true;
        }
        if (!skipDb && (httpsPort < 1 || httpsPort > 65535)) {
            System.err.println("Error: --https-port must be between 1 and 65535.");
            hasErrors = true;
        }
        if (!skipDb && httpPort == httpsPort) {
            System.err.println("Error: --http-port and --https-port must be different.");
            hasErrors = true;
        }

        // Warning: --skip-db makes database options redundant
        if (skipDb) {
            if (withDocker) {
                System.err.println("Warning: --with-docker is ignored when --skip-db is set.");
            }
            if (!"localhost".equals(dbHost)) {
                System.err.println("Warning: --db-host is ignored when --skip-db is set.");
            }
            if (dbPort != 5432) {
                System.err.println("Warning: --db-port is ignored when --skip-db is set.");
            }
            if (!"idempiere".equals(dbName)) {
                System.err.println("Warning: --db-name is ignored when --skip-db is set.");
            }
            if (!"adempiere".equals(dbUser)) {
                System.err.println("Warning: --db-user is ignored when --skip-db is set.");
            }
            if (!"adempiere".equals(dbPass)) {
                System.err.println("Warning: --db-pass is ignored when --skip-db is set.");
            }
            if (!"postgres".equals(dbAdminPass)) {
                System.err.println("Warning: --db-admin-pass is ignored when --skip-db is set.");
            }
            if (!"idempiere-postgres".equals(dockerContainerName)) {
                System.err.println("Warning: --docker-postgres-name is ignored when --skip-db is set.");
            }
            if (!"16".equals(dockerPostgresVersion)) {
                System.err.println("Warning: --docker-postgres-version is ignored when --skip-db is set.");
            }
        }

        // Warning: --skip-workspace makes Eclipse options redundant
        if (skipWorkspace) {
            if (eclipseDir != null) {
                System.err.println("Warning: --eclipse-dir is ignored when --skip-workspace is set.");
            }
            if (installCopilot) {
                System.err.println("Warning: --install-copilot is ignored when --skip-workspace is set.");
            }
        }

        // Warning: Docker options without --with-docker
        if (!withDocker && !skipDb) {
            if (!"idempiere-postgres".equals(dockerContainerName)) {
                System.err.println("Warning: --docker-postgres-name is ignored without --with-docker.");
            }
            if (!"16".equals(dockerPostgresVersion)) {
                System.err.println("Warning: --docker-postgres-version is ignored without --with-docker.");
            }
            if (!"idempiere-oracle".equals(oracleDockerContainer)) {
                System.err.println("Warning: --oracle-docker-container is ignored without --with-docker.");
            }
            if (!"gvenzl/oracle-xe:21-slim".equals(oracleDockerImage)) {
                System.err.println("Warning: --oracle-docker-image is ignored without --with-docker.");
            }
            if (!"/opt/oracle".equals(oracleDockerHome)) {
                System.err.println("Warning: --oracle-docker-home is ignored without --with-docker.");
            }
        }

        // Warning: --with-docker with non-localhost db-host
        if (withDocker && !"localhost".equals(dbHost)) {
            System.err.println("Warning: --db-host is ignored when --with-docker is set (Docker uses localhost).");
        }

        // Warning: PostgreSQL Docker options used with Oracle
        if (withDocker && "oracle".equalsIgnoreCase(normalizedDbType)) {
            if (!"idempiere-postgres".equals(dockerContainerName)) {
                System.err.println("Warning: --docker-postgres-name is ignored with --db=oracle.");
            }
            if (!"16".equals(dockerPostgresVersion)) {
                System.err.println("Warning: --docker-postgres-version is ignored with --db=oracle.");
            }
        }

        // Warning: Oracle Docker options used with PostgreSQL
        if (withDocker && "postgresql".equalsIgnoreCase(normalizedDbType)) {
            if (!"idempiere-oracle".equals(oracleDockerContainer)) {
                System.err.println("Warning: --oracle-docker-container is ignored with --db=postgresql.");
            }
            if (!"gvenzl/oracle-xe:21-slim".equals(oracleDockerImage)) {
                System.err.println("Warning: --oracle-docker-image is ignored with --db=postgresql.");
            }
            if (!"/opt/oracle".equals(oracleDockerHome)) {
                System.err.println("Warning: --oracle-docker-home is ignored with --db=postgresql.");
            }
        }

        return !hasErrors;
    }

    /**
     * Check if running in a headless environment (no display available).
     * Works across Linux, macOS, and Windows.
     */
    private boolean isHeadlessEnvironment() {
        String os = System.getProperty("os.name", "").toLowerCase();

        // Windows typically always has a display
        if (os.contains("win")) {
            return false;
        }

        // macOS: check if running via SSH (no local display)
        if (os.contains("mac")) {
            String sshConnection = System.getenv("SSH_CONNECTION");
            String sshClient = System.getenv("SSH_CLIENT");
            // If SSH variables are set and no DISPLAY, we're headless
            if ((sshConnection != null && !sshConnection.isEmpty()) ||
                (sshClient != null && !sshClient.isEmpty())) {
                String display = System.getenv("DISPLAY");
                return display == null || display.isEmpty();
            }
            return false; // Local macOS session has display
        }

        // Linux: check for DISPLAY or WAYLAND_DISPLAY
        String display = System.getenv("DISPLAY");
        if (display != null && !display.isEmpty()) {
            return false;
        }
        String waylandDisplay = System.getenv("WAYLAND_DISPLAY");
        if (waylandDisplay != null && !waylandDisplay.isEmpty()) {
            return false;
        }

        return true; // No display found
    }
}
