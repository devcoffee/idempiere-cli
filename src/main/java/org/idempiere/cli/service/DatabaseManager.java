package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.SetupConfig;
import org.idempiere.cli.service.check.DockerCheck;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Manages database setup including Docker PostgreSQL and schema import.
 */
@ApplicationScoped
public class DatabaseManager {

    private static final String OS_NAME = System.getProperty("os.name", "").toLowerCase();
    private static final boolean IS_WINDOWS = OS_NAME.contains("win");
    private static final boolean IS_LINUX = OS_NAME.contains("linux") || OS_NAME.contains("nix");

    /** Docker daemon status. */
    public enum DockerStatus {
        /** Docker is running and accessible. */
        RUNNING,
        /** Docker is installed but not running. */
        NOT_RUNNING,
        /** Docker is installed but user lacks permission (not in docker group). */
        PERMISSION_DENIED
    }

    private enum ExistingContainerResult {
        READY,
        NOT_FOUND,
        FAILED
    }

    @Inject
    ProcessRunner processRunner;

    @Inject
    SessionLogger sessionLogger;

    public boolean setupDatabase(SetupConfig config) {
        if (config.isUseDocker()) {
            if ("postgresql".equals(config.getDbType())) {
                if (!createDockerPostgres(config)) {
                    return false;
                }
                // Wait for PostgreSQL to be ready
                waitForDatabase(config, 30);
            } else if ("oracle".equals(config.getDbType())) {
                if (!createDockerOracle(config)) {
                    return false;
                }
                // Wait for Oracle to be ready (takes longer than PostgreSQL)
                waitForOracleReady(config, 60);
            }
        }

        if (!validateConnection(config)) {
            System.err.println("  Could not connect to database. Please check your configuration.");
            if (config.isUseDocker()) {
                System.err.println("  Docker container may still be starting. Try again in a few seconds.");
            }
            return false;
        }

        sessionLogger.logInfo("Database connection verified: " + config.getDbConnectionString());
        System.out.println("  Database connection verified.");

        // Check if database exists and has data
        if (isDatabaseEmpty(config)) {
            sessionLogger.logInfo("Database is empty, importing seed data");
            return importSeedData(config);
        } else {
            sessionLogger.logInfo("Database already contains data, running migrations");
            System.out.println("  Database already contains data.");
            // Ensure config files exist before running migrations
            if (!ensureConfigFiles(config)) {
                return false;
            }
            return runMigrations(config);
        }
    }

    /**
     * Configures iDempiere runtime files ({@code idempiere.properties}, {@code idempiereEnv.properties},
     * {@code hazelcast.xml}, {@code .idpass}, and {@code jettyhome/}) against an existing or newly seeded
     * database without running full {@code setup-dev-env} clone/build/IDE steps.
     *
     * @param config            database, Jetty, and source directory configuration
     * @param importSeedIfEmpty if true and the target DB is empty/missing, import seed data via RUN_ImportIdempiere.sh
     * @param runMigrations     if true, apply pending SQL migrations and sign the database after configuration
     * @return true if setup completed successfully
     */
    public boolean configureRuntime(SetupConfig config, boolean importSeedIfEmpty, boolean runMigrations) {
        Path sourceDir = config.getSourceDir();
        Path productDir = findProductDirectory(sourceDir);
        if (productDir == null) {
            System.err.println("  Product directory not found under: " + sourceDir);
            System.err.println("  Build iDempiere first with './mvnw verify' or pass --dir pointing to a built product.");
            return false;
        }

        boolean appConnected = validateAppConnection(config);
        boolean adminConnected = appConnected || validateAdminConnection(config);
        if (!appConnected && !adminConnected) {
            System.err.println("  Could not connect to database at "
                    + config.getDbHost() + ":" + config.getDbPort()
                    + " (db=" + config.getDbName() + ", user=" + config.getDbUser() + ").");
            System.err.println("  Verify database host/port/credentials and that the database server is running.");
            return false;
        }

        boolean dbHasData = appConnected && !isDatabaseEmpty(config);
        if (!dbHasData) {
            if (!importSeedIfEmpty) {
                System.err.println("  Database '" + config.getDbName() + "' appears empty or does not exist yet.");
                System.err.println("  Pass --import-seed (with --db-admin-pass) to initialize it from iDempiere seed data,");
                System.err.println("  or double-check --db-name / --db-user / --db-pass.");
                return false;
            }
            if (!adminConnected) {
                System.err.println("  Admin database connection is required to import seed data. Check --db-admin-pass.");
                return false;
            }
            if (sessionLogger != null) {
                sessionLogger.logInfo("Database is empty, importing seed data for runtime setup");
            }
            if (!importSeedData(config, true)) {
                return false;
            }
            if (runMigrations && !runMigrations(config)) {
                return false;
            }
            return true;
        }

        System.out.println("  Connected to existing database: " + config.getDbConnectionString());
        System.out.println("  Running console setup (DB + Jetty + Hazelcast)...");
        if (!runConsoleSetup(productDir, config, true, true)) {
            System.err.println("  Console setup failed.");
            return false;
        }

        if (!productDir.toAbsolutePath().normalize().equals(sourceDir.toAbsolutePath().normalize())) {
            copyConfigToSource(productDir, sourceDir);
        }

        if (runMigrations) {
            if (!runMigrations(config)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Ensure configuration files exist (myEnvironment.sh, idempiereEnv.properties, etc.)
     * and are copied into {@code sourceDir} so {@code idp dev} and {@code ./mvnw clean} preserve them.
     */
    private boolean ensureConfigFiles(SetupConfig config) {
        Path sourceDir = config.getSourceDir();
        Path productDir = findProductDirectory(sourceDir);
        if (productDir == null) {
            System.err.println("  Product directory not found.");
            return false;
        }

        Path myEnvScript = productDir.resolve("utils/myEnvironment.sh");
        if (!Files.exists(myEnvScript)) {
            System.out.println("  Configuration files not found. Running console setup...");
            if (!runConsoleSetup(productDir, config, true, false)) {
                System.err.println("  Console setup failed.");
                return false;
            }
        }
        if (!productDir.toAbsolutePath().normalize().equals(sourceDir.toAbsolutePath().normalize())) {
            copyConfigToSource(productDir, sourceDir);
        }
        return true;
    }

    public boolean createDockerPostgres(SetupConfig config) {
        if (!ensureDockerReady()) {
            return false;
        }

        String containerName = config.getDockerContainerName();
        System.out.println("  Creating Docker PostgreSQL container...");

        ExistingContainerResult existingContainer = ensureExistingContainerReady(containerName);
        if (existingContainer == ExistingContainerResult.READY) {
            return true;
        }
        if (existingContainer == ExistingContainerResult.FAILED) {
            return false;
        }

        // Create new container
        String dockerCmd = resolveDockerCmd();
        int exitCode = processRunner.runLive(
                dockerCmd, "run", "-d",
                "--name", containerName,
                "-p", config.getDbPort() + ":5432",
                "-e", "POSTGRES_PASSWORD=" + config.getDbAdminPass(),
                "postgres:" + config.getDockerPostgresVersion()
        );

        if (exitCode != 0) {
            System.err.println("  Failed to create Docker PostgreSQL container.");
            System.err.println("  Make sure Docker is installed and running.");
            return false;
        }

        System.out.println("  Container '" + containerName + "' created successfully.");
        return true;
    }

    public boolean createDockerOracle(SetupConfig config) {
        if (!ensureDockerReady()) {
            return false;
        }

        String containerName = config.getOracleDockerContainer();
        System.out.println("  Creating Docker Oracle XE container...");

        ExistingContainerResult existingContainer = ensureExistingContainerReady(containerName);
        if (existingContainer == ExistingContainerResult.READY) {
            return true;
        }
        if (existingContainer == ExistingContainerResult.FAILED) {
            return false;
        }

        // Create new container using gvenzl/oracle-xe image
        // This image supports APP_USER and APP_USER_PASSWORD environment variables
        String dockerCmd = resolveDockerCmd();
        int exitCode = processRunner.runLive(
                dockerCmd, "run", "-d",
                "--name", containerName,
                "-p", config.getDbPort() + ":1521",
                "-e", "ORACLE_PASSWORD=" + config.getDbAdminPass(),
                "-e", "APP_USER=" + config.getDbUser(),
                "-e", "APP_USER_PASSWORD=" + config.getDbPass(),
                config.getOracleDockerImage()
        );

        if (exitCode != 0) {
            System.err.println("  Failed to create Docker Oracle XE container.");
            System.err.println("  Make sure Docker is installed and running.");
            System.err.println();
            System.err.println("  Note: Oracle XE image is ~1GB. First pull may take a few minutes.");
            return false;
        }

        System.out.println("  Container '" + containerName + "' created successfully.");
        System.out.println("  Oracle XE takes 1-2 minutes to initialize. Please wait...");
        return true;
    }

    private boolean ensureDockerReady() {
        DockerStatus status = getDockerStatus();
        if (status == DockerStatus.RUNNING) {
            return true;
        }
        printDockerError(status);
        return false;
    }

    private ExistingContainerResult ensureExistingContainerReady(String containerName) {
        String dockerCmd = resolveDockerCmd();
        ProcessRunner.RunResult inspectResult = processRunner.run(dockerCmd, "inspect", containerName);
        if (!inspectResult.isSuccess()) {
            return ExistingContainerResult.NOT_FOUND;
        }

        System.out.println("  Container '" + containerName + "' already exists.");
        ProcessRunner.RunResult runningState = processRunner.run(
                dockerCmd, "inspect", "-f", "{{.State.Running}}", containerName
        );
        if (runningState.isSuccess() && "true".equals(runningState.output().trim())) {
            System.out.println("  Container is already running.");
            return ExistingContainerResult.READY;
        }

        System.out.println("  Starting existing container...");
        int startExit = processRunner.runLive(dockerCmd, "start", containerName);
        return startExit == 0 ? ExistingContainerResult.READY : ExistingContainerResult.FAILED;
    }

    private boolean waitForOracleReady(SetupConfig config, int maxRetries) {
        System.out.println("  Waiting for Oracle database to be ready...");
        for (int i = 0; i < maxRetries; i++) {
            ProcessRunner.RunResult result = runOracleQueryInDocker(
                    config.getOracleDockerContainer(),
                    "system/" + config.getDbAdminPass() + "@//localhost:1521/XEPDB1",
                    "SELECT 1 FROM DUAL;"
            );

            if (isOracleSelectOneSuccess(result)) {
                System.out.println();
                System.out.println("  Oracle database is ready.");
                return true;
            }

            try {
                Thread.sleep(5000); // Oracle takes longer to start than PostgreSQL
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            System.out.print(".");
        }
        System.out.println();
        System.err.println("  Oracle database did not become ready in time.");
        return false;
    }

    public boolean validateConnection(SetupConfig config) {
        if ("postgresql".equals(config.getDbType())) {
            return validatePostgresConnection(config);
        } else if ("oracle".equals(config.getDbType())) {
            return validateOracleConnection(config);
        }
        System.err.println("  Unsupported database type: " + config.getDbType());
        return false;
    }

    /**
     * Validates connectivity as the application user against the target iDempiere database
     * (does not require database superuser/admin credentials).
     */
    public boolean validateAppConnection(SetupConfig config) {
        if ("postgresql".equals(config.getDbType())) {
            if (config.isUseDocker()) {
                ProcessRunner.RunResult result = processRunner.run(
                        resolveDockerCmd(), "exec", config.getDockerContainerName(),
                        "psql", "-U", config.getDbUser(), "-d", config.getDbName(), "-c", "SELECT 1"
                );
                return result.isSuccess();
            }
            Map<String, String> env = Map.of("PGPASSWORD", config.getDbPass() != null ? config.getDbPass() : "");
            ProcessRunner.RunResult result = processRunner.runWithEnv(env,
                    "psql", "-h", config.getDbHost(),
                    "-p", String.valueOf(config.getDbPort()),
                    "-U", config.getDbUser(),
                    "-d", config.getDbName(),
                    "-c", "SELECT 1"
            );
            return result.isSuccess();
        } else if ("oracle".equals(config.getDbType())) {
            return validateOracleConnection(config);
        }
        return false;
    }

    /**
     * Validates connectivity as the database administrator ({@code postgres} / {@code system}).
     */
    public boolean validateAdminConnection(SetupConfig config) {
        if ("postgresql".equals(config.getDbType())) {
            if (config.isUseDocker()) {
                ProcessRunner.RunResult result = processRunner.run(
                        resolveDockerCmd(), "exec", config.getDockerContainerName(),
                        "psql", "-U", "postgres", "-c", "SELECT 1"
                );
                return result.isSuccess();
            }
            Map<String, String> env = Map.of("PGPASSWORD", config.getDbAdminPass() != null ? config.getDbAdminPass() : "");
            ProcessRunner.RunResult result = processRunner.runWithEnv(env,
                    "psql", "-h", config.getDbHost(),
                    "-p", String.valueOf(config.getDbPort()),
                    "-U", "postgres",
                    "-c", "SELECT 1"
            );
            return result.isSuccess();
        } else if ("oracle".equals(config.getDbType())) {
            if (config.isUseDocker()) {
                ProcessRunner.RunResult result = runOracleQueryInDocker(
                        config.getOracleDockerContainer(),
                        "system/" + config.getDbAdminPass() + "@//localhost:1521/XEPDB1",
                        "SELECT 1 FROM DUAL;"
                );
                return isOracleSelectOneSuccess(result);
            }
            String connStr = "system/" + config.getDbAdminPass() + "@"
                    + config.getDbHost() + ":" + config.getDbPort() + "/" + config.getDbName();
            ProcessRunner.RunResult result = runOracleQueryLocal(connStr, "SELECT 1 FROM DUAL;");
            return isOracleSelectOneSuccess(result);
        }
        return false;
    }

    private boolean validatePostgresConnection(SetupConfig config) {
        // Succeed if either admin (for fresh DB creation) or app user (for existing DB) can connect.
        return validateAdminConnection(config) || validateAppConnection(config);
    }

    private boolean validateOracleConnection(SetupConfig config) {
        if (config.isUseDocker()) {
            ProcessRunner.RunResult result = runOracleQueryInDocker(
                    config.getOracleDockerContainer(),
                    config.getDbUser() + "/" + config.getDbPass() + "@//localhost:1521/XEPDB1",
                    "SELECT 1 FROM DUAL;"
            );
            return isOracleSelectOneSuccess(result);
        }

        String connStr = config.getDbUser() + "/" + config.getDbPass() + "@"
                + config.getDbHost() + ":" + config.getDbPort() + "/" + config.getDbName();
        ProcessRunner.RunResult result = runOracleQueryLocal(connStr, "SELECT 1 FROM DUAL;");
        return isOracleSelectOneSuccess(result);
    }

    public boolean importSeedData(SetupConfig config) {
        return importSeedData(config, false);
    }

    private boolean importSeedData(SetupConfig config, boolean strictPorts) {
        Path sourceDir = config.getSourceDir();

        // Check prerequisites before running
        if (!checkImportPrerequisites(config)) {
            return false;
        }

        // Following hengsin/idempiere-dev-setup approach:
        // Use the built product directory for database import
        Path productDir = findProductDirectory(sourceDir);
        if (productDir == null) {
            System.err.println("  Product directory not found.");
            System.err.println("  Make sure the iDempiere source has been built with Maven.");
            return false;
        }

        // Step 1: Run console-setup-alt.sh to create configuration files
        System.out.println("  Running console setup...");
        if (!runConsoleSetup(productDir, config, false, strictPorts)) {
            System.err.println("  Console setup failed.");
            return false;
        }

        // Step 2: Import the database using RUN_ImportIdempiere.sh
        // This script handles: extract seed, import DB, sync migrations, sign database.
        // We use live output so the user can see progress in real-time.
        Path utilsDir = productDir.resolve("utils");
        Path importScript = utilsDir.resolve("RUN_ImportIdempiere.sh");
        if (!Files.exists(importScript)) {
            System.err.println("  Import script not found: " + importScript);
            return false;
        }

        System.out.print("  Importing seed database (this may take several minutes)...");

        Map<String, String> importEnv = Map.of(
                "PGPASSWORD", config.getDbAdminPass(),
                "IDEMPIERE_HOME", toBashPath(productDir.toAbsolutePath().toString())
        );

        // Pipe newlines to skip "Press enter to continue..." prompt.
        // Run quietly to avoid flooding the console with raw script output.
        String importScriptPath = toBashPath(importScript.toAbsolutePath().toString());
        ProcessRunner.RunResult importResult = processRunner.runQuietInDirWithEnvAndInput(
                utilsDir, importEnv,
                "\n",
                "bash", importScriptPath
        );

        if (!importResult.isSuccess()) {
            System.err.println("  Seed data import failed.");
            printLastLines(importResult.output(), 20);
            return false;
        }

        // Step 3: Copy generated config files back to source directory
        copyConfigToSource(productDir, sourceDir);

        System.out.println("  Seed data imported successfully.");
        return true;
    }

    public Path findProductDirectory(Path sourceDir) {
        if (sourceDir == null) {
            return null;
        }
        // Allow passing a prebuilt server product directory directly
        if (Files.exists(sourceDir.resolve("console-setup-alt.sh"))) {
            return sourceDir;
        }
        // Product is built at: org.idempiere.p2/target/products/org.adempiere.server.product/<os>/<ws>/<arch>
        // Try OS-specific path first, then fall back to linux (which has the same scripts)
        Path productsBase = sourceDir.resolve("org.idempiere.p2/target/products/org.adempiere.server.product");

        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "");

        // Determine platform-specific path
        String platformPath;
        if (os.contains("mac")) {
            // macOS: macosx/cocoa/x86_64 or macosx/cocoa/aarch64
            String macArch = arch.contains("aarch64") || arch.contains("arm") ? "aarch64" : "x86_64";
            platformPath = "macosx/cocoa/" + macArch;
        } else if (os.contains("win")) {
            platformPath = "win32/win32/x86_64";
        } else {
            platformPath = "linux/gtk/x86_64";
        }

        Path productDir = productsBase.resolve(platformPath);
        if (Files.isDirectory(productDir)) {
            return productDir;
        }

        // Fallback to linux (scripts are platform-independent)
        productDir = productsBase.resolve("linux/gtk/x86_64");
        if (Files.isDirectory(productDir)) {
            return productDir;
        }

        return null;
    }

    private boolean runConsoleSetup(Path productDir, SetupConfig config, boolean dbExists, boolean strictPorts) {
        Path consoleSetup = productDir.resolve("console-setup-alt.sh");
        if (!Files.exists(consoleSetup)) {
            System.err.println("  console-setup-alt.sh not found in product directory.");
            return false;
        }

        String javaHome = detectJavaHome();
        if (javaHome == null) {
            System.err.println("  JAVA_HOME not found. Please set JAVA_HOME environment variable.");
            return false;
        }
        javaHome = toBashPath(javaHome);
        String productDirPath = toBashPath(productDir.toAbsolutePath().toString());

        int httpPort;
        int httpsPort;
        if (strictPorts) {
            httpPort = config.getHttpPort() > 0 ? config.getHttpPort() : 8080;
            httpsPort = config.getHttpsPort() > 0 ? config.getHttpsPort() : 8443;
        } else {
            int preferredHttp = config.getHttpPort() > 0 ? config.getHttpPort() : 8880;
            int preferredHttps = config.getHttpsPort() > 0 ? config.getHttpsPort() : 8843;
            httpPort = findAvailablePort(preferredHttp, 9080);
            httpsPort = findAvailablePort(preferredHttps, 9443);
        }

        boolean keystoreExists = Files.isRegularFile(productDir.resolve("jettyhome/etc/keystore"));
        String input = buildConsoleSetupInput(
                javaHome, productDirPath, config, httpPort, httpsPort, keystoreExists, dbExists);

        Map<String, String> env = Map.of(
                "CONSOLE_SETUP_BATCH_MODE", "Y",
                "PGPASSWORD", dbExists
                        ? (config.getDbPass() != null ? config.getDbPass() : "")
                        : (config.getDbAdminPass() != null ? config.getDbAdminPass() : "")
        );

        // Pipe input via stdin directly (avoids printf escaping issues with Windows paths)
        String scriptPath = toBashPath(consoleSetup.toAbsolutePath().toString());
        ProcessRunner.RunResult result = processRunner.runQuietInDirWithEnvAndInput(
                productDir, env, input,
                "bash", scriptPath
        );

        if (!result.isSuccess()) {
            System.err.println("  Console setup output:");
            printLastLines(result.output(), 20);
            return false;
        }

        // Verify that myEnvironment.sh and idempiere.properties were created
        Path myEnvScript = productDir.resolve("utils/myEnvironment.sh");
        Path idempiereProps = productDir.resolve("idempiere.properties");
        if (!Files.exists(myEnvScript) || !Files.exists(idempiereProps)) {
            System.err.println("  Console setup completed but expected configuration files were not created.");
            System.err.println("  This usually indicates a database connection or port validation failure.");
            System.err.println("  Console setup output (last 30 lines):");
            printLastLines(result.output(), 30);
            return false;
        }

        // On Windows, console-setup-alt.sh (Java) may write files with \r\n line endings.
        // When bash sources myEnvironment.sh, the \r gets included in variable values
        // (e.g. PGPASSWORD becomes "postgres\r" instead of "postgres"), causing auth failures.
        if (IS_WINDOWS) {
            fixLineEndings(productDir.resolve("utils/myEnvironment.sh"));
            fixLineEndings(productDir.resolve("idempiereEnv.properties"));
        }

        // Fix upstream getVar.sh bug: the grep pattern is not anchored, so searching for
        // ADEMPIERE_DB_SYSTEM also matches ADEMPIERE_DB_SYSTEM_USER, causing multi-line
        // variable values and authentication failures.
        fixGetVarScript(productDir.resolve("utils/getVar.sh"));

        return true;
    }

    /**
     * Builds stdin lines matching {@code org.compiere.install.console.ConfigurationConsole#doSetup()}.
     * When {@code keystoreExists} is true, the 6 keystore DN prompts (ON/OU/O/L/S/C) are skipped by iDempiere.
     * When {@code dbExists} is true, iDempiere validates the app user directly without requiring DB admin credentials.
     */
    String buildConsoleSetupInput(
            String javaHome,
            String idempiereHome,
            SetupConfig config,
            int httpPort,
            int httpsPort,
            boolean keystoreExists,
            boolean dbExists
    ) {
        String dbTypeNum = "postgresql".equals(config.getDbType()) ? "2" : "1";
        String httpHost = (config.getHttpHost() != null && !config.getHttpHost().isBlank())
                ? config.getHttpHost() : "0.0.0.0";
        String javaOpts = (config.getJavaOptions() != null && !config.getJavaOptions().isBlank())
                ? config.getJavaOptions() : "-Xmx2048M";
        String keystorePass = (config.getKeystorePass() != null && !config.getKeystorePass().isBlank())
                ? config.getKeystorePass() : "myPassword";

        StringBuilder input = new StringBuilder();
        input.append(javaHome).append("\n");                      // JAVA_HOME
        input.append(javaOpts).append("\n");                      // JAVA_OPTIONS
        input.append(idempiereHome).append("\n");                 // IDEMPIERE_HOME
        input.append(keystorePass).append("\n");                  // KEY_STORE_PASS
        if (!keystoreExists) {
            input.append("idempiere.org").append("\n");           // KEY_STORE_ON
            input.append("iDempiere").append("\n");               // KEY_STORE_OU
            input.append("iDempiere").append("\n");               // KEY_STORE_O
            input.append("myTown").append("\n");                  // KEY_STORE_L
            input.append("CA").append("\n");                      // KEY_STORE_S
            input.append("US").append("\n");                      // KEY_STORE_C
        }
        input.append(httpHost).append("\n");                      // IDEMPIERE_HOST
        input.append(httpPort).append("\n");                      // IDEMPIERE_PORT
        input.append(httpsPort).append("\n");                     // IDEMPIERE_SSL_PORT
        input.append(dbExists ? "Y" : "N").append("\n");          // DB Already Exists? (Y/N)
        input.append(dbTypeNum).append("\n");                     // DB_TYPE (1=oracle, 2=postgresql)
        input.append(config.getDbHost()).append("\n");            // DB_HOST
        input.append(config.getDbPort()).append("\n");            // DB_PORT
        input.append(config.getDbName()).append("\n");            // DB_NAME
        input.append(config.getDbUser()).append("\n");            // DB_USER
        input.append(config.getDbPass()).append("\n");            // DB_PASS
        input.append(config.getDbAdminPass()).append("\n");       // DB_SYSTEM
        input.append("0.0.0.0").append("\n");                     // MAIL_HOST
        input.append("info").append("\n");                        // MAIL_USER
        input.append("info").append("\n");                        // MAIL_PASS
        input.append("info@idempiere").append("\n");              // MAIL_ADMIN
        input.append("Y").append("\n");                           // SAVE
        return input.toString();
    }

    private void fixLineEndings(Path file) {
        if (!Files.exists(file)) return;
        try {
            String content = Files.readString(file);
            if (content.contains("\r")) {
                Files.writeString(file, content.replace("\r\n", "\n").replace("\r", "\n"));
            }
        } catch (IOException e) {
            // Non-fatal - log warning and continue
            System.err.println("  Warning: Could not fix line endings in " + file.getFileName() + ": " + e.getMessage());
        }
    }

    /**
     * Fix upstream getVar.sh bug where grep pattern is not anchored.
     * The original uses: grep "${VARIABLE}" which matches any line containing the variable name.
     * For example, grep "ADEMPIERE_DB_SYSTEM" also matches "ADEMPIERE_DB_SYSTEM_USER=",
     * producing a multi-line value that breaks password authentication.
     * Fix: change to grep "^${VARIABLE}=" for exact key matching.
     */
    private void fixGetVarScript(Path getVarScript) {
        if (!Files.exists(getVarScript)) return;
        try {
            String content = Files.readString(getVarScript);
            String buggyPattern = "grep \"${VARIABLE}\" \"${ENVFILE}\"";
            String fixedPattern = "grep \"^${VARIABLE}=\" \"${ENVFILE}\"";
            if (content.contains(buggyPattern)) {
                Files.writeString(getVarScript, content.replace(buggyPattern, fixedPattern));
                sessionLogger.logInfo("Patched getVar.sh: anchored grep pattern to fix variable matching");
            }
        } catch (IOException e) {
            System.err.println("  Warning: Could not patch getVar.sh: " + e.getMessage());
        }
    }

    private void copyConfigToSource(Path productDir, Path sourceDir) {
        try {
            // Copy configuration files from product to source (for Eclipse development)
            Path[] filesToCopy = {
                    productDir.resolve("idempiere.properties"),
                    productDir.resolve("idempiereEnv.properties"),
                    productDir.resolve("hazelcast.xml"),
                    productDir.resolve(".idpass")
            };

            for (Path file : filesToCopy) {
                if (Files.exists(file)) {
                    Files.copy(file, sourceDir.resolve(file.getFileName()),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }

            // Copy jettyhome directory
            Path jettyHome = productDir.resolve("jettyhome");
            if (Files.isDirectory(jettyHome)) {
                Path targetJetty = sourceDir.resolve("jettyhome");
                copyDirectory(jettyHome, targetJetty);
            }
        } catch (IOException e) {
            System.err.println("  Warning: Could not copy some config files: " + e.getMessage());
        }
    }

    private void copyDirectory(Path source, Path target) throws IOException {
        try (var stream = Files.walk(source)) {
            stream.forEach(sourcePath -> {
                try {
                    Path targetPath = target.resolve(source.relativize(sourcePath));
                    if (Files.isDirectory(sourcePath)) {
                        Files.createDirectories(targetPath);
                    } else {
                        Files.copy(sourcePath, targetPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    public boolean runMigrations(SetupConfig config) {
        Path sourceDir = config.getSourceDir();

        // Following hengsin's approach: use the product directory for migrations
        Path productDir = findProductDirectory(sourceDir);
        if (productDir == null) {
            System.out.println("  Product directory not found. Skipping migrations.");
            return true;
        }

        Path utilsDir = productDir.resolve("utils");
        Path syncScript = utilsDir.resolve("RUN_SyncDB.sh");
        if (!Files.exists(syncScript)) {
            System.out.println("  Migration script not found. Skipping migrations.");
            return true;
        }

        String pgPassword = config.getDbPass() != null ? config.getDbPass()
                : (config.getDbAdminPass() != null ? config.getDbAdminPass() : "");
        Map<String, String> env = Map.of(
                "PGPASSWORD", pgPassword,
                "IDEMPIERE_HOME", toBashPath(productDir.toAbsolutePath().toString())
        );

        System.out.print("  Running database migrations...");
        String syncScriptPath = toBashPath(syncScript.toAbsolutePath().toString());
        ProcessRunner.RunResult syncResult = processRunner.runQuietInDirWithEnv(utilsDir, env,
                "bash", syncScriptPath
        );

        if (!syncResult.isSuccess()) {
            System.err.println("  Migration failed.");
            printLastLines(syncResult.output(), 20);
            return false;
        }

        // Sign database after migration (like hengsin does)
        Path signScript = productDir.resolve("sign-database-build-alt.sh");
        if (Files.exists(signScript)) {
            System.out.print("  Signing database...");
            String signScriptPath = toBashPath(signScript.toAbsolutePath().toString());
            ProcessRunner.RunResult signResult = processRunner.runQuietInDirWithEnv(productDir, env,
                    "bash", signScriptPath
            );

            if (!signResult.isSuccess()) {
                System.err.println("  Database signing failed.");
                printLastLines(signResult.output(), 20);
                return false;
            }
        }

        return true;
    }

    private boolean isDatabaseEmpty(SetupConfig config) {
        if ("postgresql".equals(config.getDbType())) {
            ProcessRunner.RunResult result;

            if (config.isUseDocker()) {
                // Use docker exec to run psql inside the container
                result = processRunner.run(
                        resolveDockerCmd(), "exec", config.getDockerContainerName(),
                        "psql", "-U", config.getDbUser(),
                        "-d", config.getDbName(),
                        "-tAc", "SELECT COUNT(*) FROM ad_client"
                );
            } else {
                // Use local psql client
                Map<String, String> env = Map.of("PGPASSWORD", config.getDbPass() != null ? config.getDbPass() : "");
                result = processRunner.runWithEnv(env,
                        "psql", "-h", config.getDbHost(),
                        "-p", String.valueOf(config.getDbPort()),
                        "-U", config.getDbUser(),
                        "-d", config.getDbName(),
                        "-tAc", "SELECT COUNT(*) FROM ad_client"
                );
            }
            // If query fails (table doesn't exist), database is empty
            return !result.isSuccess();
        } else if ("oracle".equals(config.getDbType())) {
            String query = "SELECT 1 FROM AD_CLIENT WHERE ROWNUM = 1;";
            ProcessRunner.RunResult result;
            if (config.isUseDocker()) {
                result = runOracleQueryInDocker(
                        config.getOracleDockerContainer(),
                        config.getDbUser() + "/" + config.getDbPass() + "@//localhost:1521/XEPDB1",
                        query
                );
            } else {
                String connStr = config.getDbUser() + "/" + config.getDbPass() + "@"
                        + config.getDbHost() + ":" + config.getDbPort() + "/" + config.getDbName();
                result = runOracleQueryLocal(connStr, query);
            }
            return !isOracleSelectOneSuccess(result);
        }
        return true;
    }

    private void waitForDatabase(SetupConfig config, int maxRetries) {
        System.out.println("  Waiting for database to be ready...");
        for (int i = 0; i < maxRetries; i++) {
            if (validateConnection(config)) {
                return;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            System.out.print(".");
        }
        System.out.println();
    }

    public boolean isDockerRunning() {
        return getDockerStatus() == DockerStatus.RUNNING;
    }

    /**
     * Check Docker daemon status with detailed information.
     * On WSL/WSLg, also falls back to Windows Docker Desktop ({@code docker.exe}) if {@code docker} fails.
     * @return the current Docker status
     */
    public DockerStatus getDockerStatus() {
        ProcessRunner.RunResult result = processRunner.run("docker", "info");
        if (result.isSuccess()) {
            return DockerStatus.RUNNING;
        }

        if (DockerCheck.isWsl()) {
            String wslCmd = DockerCheck.resolveDockerCommand(processRunner);
            if (!"docker".equals(wslCmd)) {
                return DockerStatus.RUNNING;
            }
        }

        // On Linux (non-WSL), check if it's a permission issue (user not in docker group)
        if (IS_LINUX && !DockerCheck.isWsl()) {
            String output = result.output();
            if (output != null && (
                    output.contains("permission denied") ||
                    output.contains("Permission denied") ||
                    output.contains("Got permission denied") ||
                    output.contains("connect: permission denied"))) {
                return DockerStatus.PERMISSION_DENIED;
            }
        }

        return DockerStatus.NOT_RUNNING;
    }

    private String resolveDockerCmd() {
        return DockerCheck.resolveDockerCommand(processRunner);
    }

    /**
     * Print appropriate error message based on Docker status.
     */
    public void printDockerError(DockerStatus status) {
        if (status == DockerStatus.PERMISSION_DENIED) {
            System.err.println("Error: Docker permission denied for current user.");
            System.err.println("Fix: add user to docker group and reload session.");
            System.err.println("Try: sudo usermod -aG docker $USER && newgrp docker");
        } else {
            System.err.println("Error: Docker daemon is not running.");
            System.err.println("Fix: start Docker daemon/Desktop and wait until ready.");
            System.err.println("Try: idempiere-cli doctor --fix");
        }
        System.err.println();
    }

    private int findAvailablePort(int preferred, int fallback) {
        if (isPortAvailable(preferred)) {
            return preferred;
        }
        if (isPortAvailable(fallback)) {
            return fallback;
        }
        // Try to find any available port in range
        for (int port = fallback; port < fallback + 100; port++) {
            if (isPortAvailable(port)) {
                return port;
            }
        }
        return fallback; // Return fallback even if not available, let the setup fail with clear message
    }

    private boolean isPortAvailable(int port) {
        try (ServerSocket socket = new ServerSocket(port)) {
            socket.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean checkImportPrerequisites(SetupConfig config) {
        String os = System.getProperty("os.name", "").toLowerCase();
        java.util.List<String> missing = new java.util.ArrayList<>();

        // On macOS, RUN_ImportIdempiereDev.sh requires greadlink from coreutils
        if (os.contains("mac") && !processRunner.isAvailable("greadlink")) {
            missing.add("greadlink (brew install coreutils)");
        }

        if ("oracle".equals(config.getDbType())) {
            if (!processRunner.isAvailable("sqlplus")) {
                missing.add("sqlplus (Oracle client)");
            }
        } else {
            if (!processRunner.isAvailable("psql")) {
                missing.add("psql (PostgreSQL client)");
            }
        }

        if (!processRunner.isAvailable("jar")) {
            missing.add("jar (part of JDK)");
        }

        if (!missing.isEmpty()) {
            System.err.println("  Missing prerequisites: " + String.join(", ", missing));
            System.err.println();
            System.err.println("  Run 'idempiere-cli doctor --fix' to install missing dependencies.");
            return false;
        }

        return true;
    }

    private ProcessRunner.RunResult runOracleQueryInDocker(String containerName, String connStr, String sql) {
        String command = "echo \"" + escapeForShell(sql) + "\" | sqlplus -S -L " + connStr;
        return processRunner.run(resolveDockerCmd(), "exec", containerName, "sh", "-lc", command);
    }

    private ProcessRunner.RunResult runOracleQueryLocal(String connStr, String sql) {
        Path script = null;
        try {
            script = Files.createTempFile("idempiere-cli-oracle-check-", ".sql");
            Files.writeString(script, sql + "\nEXIT;\n");
            return processRunner.run("sqlplus", "-S", "-L", connStr, "@" + script.toAbsolutePath());
        } catch (IOException e) {
            return new ProcessRunner.RunResult(-1, e.getMessage());
        } finally {
            if (script != null) {
                try {
                    Files.deleteIfExists(script);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private boolean isOracleSelectOneSuccess(ProcessRunner.RunResult result) {
        return result.isSuccess() && result.output() != null && result.output().contains("1");
    }

    private String escapeForShell(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Detect JAVA_HOME from various sources.
     * Works in both JVM mode and native image mode.
     */
    private String detectJavaHome() {
        // 1. Try JVM property (works when running as JAR)
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isEmpty() && Files.isDirectory(Path.of(javaHome))) {
            return javaHome;
        }

        // 2. Try environment variable
        javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isEmpty() && Files.isDirectory(Path.of(javaHome))) {
            return javaHome;
        }

        // 3. On macOS, use /usr/libexec/java_home
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("mac")) {
            ProcessRunner.RunResult result = processRunner.run("/usr/libexec/java_home");
            if (result.isSuccess()) {
                String detected = result.output().trim();
                if (!detected.isEmpty() && Files.isDirectory(Path.of(detected))) {
                    return detected;
                }
            }
        }

        // 4. Try to find java in PATH and derive JAVA_HOME
        ProcessRunner.RunResult whichResult = processRunner.run("which", "java");
        if (whichResult.isSuccess()) {
            try {
                Path javaPath = Path.of(whichResult.output().trim()).toRealPath();
                // java is typically at $JAVA_HOME/bin/java
                Path binDir = javaPath.getParent();
                if (binDir != null && "bin".equals(binDir.getFileName().toString())) {
                    Path home = binDir.getParent();
                    if (home != null && Files.isDirectory(home)) {
                        return home.toString();
                    }
                }
            } catch (IOException e) {
                // Ignore
            }
        }

        return null;
    }

    /**
     * Convert a Windows path to forward slashes for use in bash commands.
     * On non-Windows systems, returns the path unchanged.
     */
    private String toBashPath(String path) {
        if (IS_WINDOWS) {
            return path.replace("\\", "/");
        }
        return path;
    }

    private void printLastLines(String output, int maxLines) {
        if (output == null || output.isBlank()) return;
        String[] lines = output.split("\n");
        int start = Math.max(0, lines.length - maxLines);
        for (int i = start; i < lines.length; i++) {
            System.err.println("    " + lines[i]);
        }
    }
}
