package org.idempiere.cli.commands;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.inject.Inject;
import org.idempiere.cli.model.CliConfig;
import org.idempiere.cli.service.CliConfigService;
import org.idempiere.cli.service.DoctorService;
import org.idempiere.cli.service.DoctorService.CheckEntry;
import org.idempiere.cli.service.DoctorService.EnvironmentResult;
import org.idempiere.cli.service.DoctorService.PluginCheckResult;
import org.idempiere.cli.service.check.CheckResult;
import org.idempiere.cli.service.check.DockerCheck;
import org.idempiere.cli.util.CliOutput;
import org.idempiere.cli.util.ExitCodes;
import org.idempiere.cli.util.JsonOutput;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

/**
 * Validates the development environment and plugin structure.
 *
 * <p>Performs comprehensive checks for:
 * <ul>
 *   <li>Java JDK (version and JAVA_HOME)</li>
 *   <li>Maven installation</li>
 *   <li>Git installation</li>
 *   <li>Docker (optional, for database containers)</li>
 *   <li>PostgreSQL client tools</li>
 * </ul>
 *
 * <h2>Plugin Validation</h2>
 * <p>When used with {@code --dir}, validates plugin structure:
 * <ul>
 *   <li>MANIFEST.MF syntax and required headers</li>
 *   <li>build.properties configuration</li>
 *   <li>Require-Bundle consistency</li>
 * </ul>
 *
 * <h2>Auto-fix</h2>
 * <p>Use {@code --fix} to automatically install missing tools using the
 * platform package manager when available (Homebrew on macOS, apt/dnf/pacman/zypper
 * on Linux, winget on Windows). Java and Maven are preferably installed via SDKMAN
 * on non-Windows systems.
 *
 * @see DoctorService
 */
@Command(
        name = "doctor",
        description = "Check required tools and environment prerequisites",
        mixinStandardHelpOptions = true
)
public class DoctorCommand implements Callable<Integer> {

    @Option(names = {"--fix"}, description = "Attempt to auto-fix missing dependencies")
    boolean fix;

    @Option(names = {"--fix-optional"}, arity = "0..1", fallbackValue = "",
            description = "Install optional tools. Without value: interactive. Values: all, docker, maven (comma-separated)")
    String fixOptional;

    @Option(names = {"--dir"}, description = "Validate plugin structure in the given directory")
    String dir;

    @Option(names = {"--java"}, defaultValue = "21-tem",
            description = "Java version to install. SDKMAN id on macOS/Linux (e.g. 21-tem, 21-graal), " +
                    "winget package id on Windows (default: ${DEFAULT-VALUE})")
    String javaVersion;

    @Option(names = {"--json"}, description = "Output results as JSON")
    boolean json;

    @Inject
    DoctorService doctorService;

    @Inject
    CliConfigService configService;


    @Override
    public Integer call() {
        if (dir != null) {
            Path pluginDir = Path.of(dir);
            if (!Files.exists(pluginDir)) {
                if (json) {
                    return JsonOutput.printError("DIR_NOT_FOUND",
                            "Directory '" + pluginDir + "' does not exist", ExitCodes.STATE_ERROR);
                }
                System.err.println("  Error: Directory '" + pluginDir + "' does not exist.");
                return ExitCodes.STATE_ERROR;
            }
            if (json) {
                return printPluginJson(doctorService.checkPluginData(pluginDir));
            } else {
                return runPluginCheck(pluginDir);
            }
        } else if (json) {
            return printEnvironmentJson(doctorService.checkEnvironmentData());
        } else {
            // --fix-optional implies --fix
            if (fixOptional != null) fix = true;
            runEnvironmentCheck();
            return ExitCodes.SUCCESS;
        }
    }

    private void runEnvironmentCheck() {
        System.out.println();
        System.out.println("iDempiere CLI - Environment Check");
        System.out.println("==================================");
        System.out.println();

        EnvironmentResult result = doctorService.checkEnvironmentData();

        for (CheckEntry entry : result.entries()) {
            printResult(entry.result());
        }

        System.out.println();
        System.out.println("----------------------------------");
        System.out.printf("Results: %d passed, %d warnings, %d failed%n",
                result.passed(), result.warnings(), result.failed());

        printConfigStatus();

        List<CheckResult> results = result.entries().stream().map(CheckEntry::result).toList();
        boolean dockerNotOk = results.stream().anyMatch(r -> r.tool().equals("Docker") && !r.isOk());
        boolean postgresOutdated = results.stream().anyMatch(r -> r.tool().equals("PostgreSQL") && r.isWarn());

        // Resolve which optional tools to fix
        Set<String> optionalFilter = resolveOptionalFilter(result.entries());
        boolean hasFixableIssues = result.failed() > 0 || (optionalFilter != null && !optionalFilter.isEmpty());

        if (fix && hasFixableIssues) {
            doctorService.runAutoFix(result.entries(), optionalFilter, javaVersion);

            // Recheck after fix
            System.out.println();
            System.out.println("Rechecking environment...");
            System.out.println("==================================");
            System.out.println();

            EnvironmentResult afterFix = doctorService.checkEnvironmentData();
            for (CheckEntry entry : afterFix.entries()) {
                printResult(entry.result());
            }

            System.out.println();
            System.out.println("----------------------------------");
            long fixed = result.failed() - afterFix.failed();
            long pending = afterFix.failed();
            System.out.printf("Fix summary: %d fixed, %d still pending%n", Math.max(fixed, 0), pending);

            if (pending > 0 && fixed >= 0) {
                System.out.println();
                System.out.println("Note: Some tools (e.g. Java via SDKMAN or winget) may require");
                System.out.println("  restarting your terminal to be detected. Close and reopen your");
                System.out.println("  terminal, then run 'idempiere-cli doctor' to verify.");
                printFixSuggestions(afterFix.entries());
            }

            // Update result for the final message below
            result = afterFix;
        } else if (result.failed() > 0 || dockerNotOk || postgresOutdated) {
            printFixSuggestions(result.entries());
        }

        if (result.failed() == 0) {
            System.out.println();
            if (result.warnings() > 0) {
                System.out.println("Environment is functional but has warnings. Consider addressing them.");
            } else {
                System.out.println("All checks passed! Your environment is ready.");
            }
            System.out.println("Run 'idempiere-cli setup-dev-env' to bootstrap your development environment.");
        }

        System.out.println();
    }

    private Integer runPluginCheck(Path pluginDir) {
        System.out.println();
        System.out.println("iDempiere CLI - Plugin Validation");
        System.out.println("==================================");
        System.out.println();

        PluginCheckResult result = doctorService.checkPluginData(pluginDir);

        for (CheckResult cr : result.results()) {
            printResult(cr);
        }

        System.out.println();
        System.out.println("----------------------------------");
        System.out.printf("Results: %d passed, %d warnings, %d failed%n",
                result.passed(), result.warnings(), result.failed());
        System.out.println();
        return result.failed() > 0 ? ExitCodes.STATE_ERROR : ExitCodes.SUCCESS;
    }

    private void printResult(CheckResult result) {
        String line = String.format("%-15s %s", result.tool(), result.message());
        String output = switch (result.status()) {
            case OK -> CliOutput.ok(line);
            case WARN -> CliOutput.warn(line);
            case FAIL -> CliOutput.fail(line);
        };
        System.out.println("  " + output);
    }

    private void printConfigStatus() {
        System.out.println();
        System.out.println("Configuration:");

        boolean hasGlobal = configService.hasGlobalConfig();
        Path projectConfig = configService.findConfigInHierarchy();

        if (!hasGlobal && projectConfig == null) {
            System.out.println("  " + CliOutput.warn("No config file found"));
            System.out.println("    Run: idempiere-cli config init");
            return;
        }

        if (projectConfig != null) {
            System.out.println("  " + CliOutput.ok("Project config: " + projectConfig));
        }
        if (hasGlobal) {
            System.out.println("  " + CliOutput.ok("Global config:  " + configService.getGlobalConfigPath()));
        }

        CliConfig config = configService.loadConfig();
        if (config.getDefaults().hasVendor()) {
            System.out.println("  " + CliOutput.ok("Vendor default: " + config.getDefaults().getVendor()));
        }
        if (config.getDefaults().hasIdempiereVersion()) {
            System.out.println("  " + CliOutput.ok("iDempiere:      " + config.getDefaults().getIdempiereVersion()));
        }
    }

    private void printFixSuggestions(List<CheckEntry> entries) {
        String os = System.getProperty("os.name", "").toLowerCase();

        List<CheckEntry> failed = entries.stream()
                .filter(e -> e.result().isFail())
                .toList();

        List<CheckEntry> warned = entries.stream()
                .filter(e -> e.result().isWarn())
                .toList();

        if (failed.isEmpty() && warned.isEmpty()) return;

        System.out.println();
        System.out.println("Fix Suggestions");
        System.out.println("---------------");

        DoctorService.PackagePlan plan = DoctorService.collectPackages(
                entries, e -> e.result().isFail(), os);

        Set<String> sdkmanPackages = plan.sdkmanPackages();
        Set<String> brewPackages = plan.brewPackages();
        Set<String> brewCasks = plan.brewCasks();
        Set<String> aptPackages = plan.aptPackages();
        Set<String> dnfPackages = plan.dnfPackages();
        Set<String> pacmanPackages = plan.pacmanPackages();
        Set<String> zypperPackages = plan.zypperPackages();
        Set<String> wingetPackages = plan.wingetPackages();

        if (!os.contains("win") && !sdkmanPackages.isEmpty()) {
            DoctorService.removeJavaMavenPackages(brewPackages);
            DoctorService.removeJavaMavenPackages(aptPackages);
            DoctorService.removeJavaMavenPackages(dnfPackages);
            DoctorService.removeJavaMavenPackages(pacmanPackages);
            DoctorService.removeJavaMavenPackages(zypperPackages);

            // Override default Java version with --java value
            if (sdkmanPackages.removeIf(pkg -> pkg.startsWith("java "))) {
                sdkmanPackages.add("java " + javaVersion);
            }

            System.out.println();
            System.out.println("  " + CliOutput.tip("--fix will install via SDKMAN (recommended for Java/Maven):"));
            for (String pkg : sdkmanPackages) {
                System.out.println("    sdk install " + pkg);
            }
        }

        if (os.contains("mac") && (!brewPackages.isEmpty() || !brewCasks.isEmpty())) {
            System.out.println();
            System.out.println("  --fix will install via Homebrew:");
            if (!brewPackages.isEmpty()) {
                System.out.println("    brew install " + String.join(" ", brewPackages));
            }
            for (String cask : brewCasks) {
                System.out.println("    brew install --cask " + cask);
            }
        } else if (os.contains("linux")) {
            String linuxPkgManager = detectLinuxPackageManager();
            if ("apt".equals(linuxPkgManager) && !aptPackages.isEmpty()) {
                System.out.println();
                System.out.println("  --fix will install via apt:");
                System.out.println("    sudo apt install " + String.join(" ", aptPackages));
            } else if ("dnf".equals(linuxPkgManager) && !dnfPackages.isEmpty()) {
                System.out.println();
                System.out.println("  --fix will install via dnf:");
                System.out.println("    sudo dnf install " + String.join(" ", dnfPackages));
            } else if ("pacman".equals(linuxPkgManager) && !pacmanPackages.isEmpty()) {
                System.out.println();
                System.out.println("  --fix will install via pacman:");
                System.out.println("    sudo pacman -S --noconfirm " + String.join(" ", pacmanPackages));
            } else if ("zypper".equals(linuxPkgManager) && !zypperPackages.isEmpty()) {
                System.out.println();
                System.out.println("  --fix will install via zypper:");
                System.out.println("    sudo zypper install -y " + String.join(" ", zypperPackages));
            } else if (!aptPackages.isEmpty() || !dnfPackages.isEmpty() || !pacmanPackages.isEmpty() || !zypperPackages.isEmpty()) {
                System.out.println();
                System.out.println("  --fix will use your detected Linux package manager when available.");
                System.out.println("  If auto-fix cannot run, install required tools manually and re-run doctor.");
            }
        } else if (os.contains("win") && !wingetPackages.isEmpty()) {
            // Only override winget Java package if --java looks like a winget id (contains '.')
            if (javaVersion.contains(".")) {
                if (wingetPackages.removeIf(pkg -> pkg.contains("Temurin") && pkg.contains("JDK"))) {
                    wingetPackages.add(javaVersion);
                }
            }

            System.out.println();
            System.out.println("  --fix will install via winget:");
            for (String pkg : wingetPackages) {
                System.out.println("    winget install " + pkg);
            }
        }

        System.out.println();
        System.out.println("  Run: idempiere-cli doctor --fix");

        // Collect optional warnings for suggestions
        List<CheckEntry> optionalWarnings = entries.stream()
                .filter(e -> e.result().isWarn() && !e.check().isRequired())
                .toList();

        if (!optionalWarnings.isEmpty()) {
            System.out.println();
            System.out.println("Optional tools:");
            for (CheckEntry entry : optionalWarnings) {
                String toolName = entry.result().tool();
                System.out.printf("  %-12s %s%n", toolName, entry.result().message());
            }
            System.out.println();
            String toolNames = optionalWarnings.stream()
                    .map(e -> e.result().tool().toLowerCase())
                    .collect(Collectors.joining(","));
            System.out.println("  Install all:      idempiere-cli doctor --fix-optional=all");
            System.out.println("  Choose specific:  idempiere-cli doctor --fix-optional=" + toolNames);
            System.out.println("  Interactive:      idempiere-cli doctor --fix-optional");
        }

        CheckEntry dockerEntry = entries.stream()
                .filter(e -> e.result().tool().equals("Docker") && !e.result().isOk())
                .findFirst().orElse(null);

        if (dockerEntry != null) {
            boolean daemonNotRunning = dockerEntry.result().message() != null
                    && (dockerEntry.result().message().contains("daemon is not running")
                        || dockerEntry.result().message().contains("Docker Desktop"));

            if (daemonNotRunning) {
                System.out.println();
                if (DockerCheck.isWsl()) {
                    String distro = System.getenv("WSL_DISTRO_NAME");
                    System.out.println("Docker Desktop is not reachable from WSL.");
                    System.out.println("  1. Start Docker Desktop on Windows");
                    System.out.println("  2. Enable WSL integration in Docker Desktop: Settings -> Resources -> WSL Integration"
                            + (distro != null && !distro.isBlank() ? " -> " + distro : ""));
                } else {
                    System.out.println("Docker is installed but the daemon is not running.");
                    if (os.contains("mac")) {
                        System.out.println("  Start Docker Desktop: open -a Docker");
                    } else if (os.contains("linux")) {
                        System.out.println("  Start Docker: sudo systemctl start docker");
                    } else if (os.contains("win")) {
                        System.out.println("  Start Docker Desktop from the Start menu");
                    }
                }
            }
            System.out.println();
            System.out.println("  With Docker, use: idempiere-cli setup-dev-env --with-docker");
        }

        System.out.println();
    }

    /**
     * Resolves which optional tools to fix based on --fix-optional value.
     * @return null if no optional fix requested, empty set if none selected, or set of tool names
     */
    private Set<String> resolveOptionalFilter(List<CheckEntry> entries) {
        if (fixOptional == null) {
            return null; // --fix-optional not used
        }

        // Collect optional tools that have warnings
        List<CheckEntry> optionalWarnings = entries.stream()
                .filter(e -> e.result().isWarn() && !e.check().isRequired())
                .toList();

        if (optionalWarnings.isEmpty()) {
            return Set.of(); // nothing to fix
        }

        if (fixOptional.equalsIgnoreCase("all")) {
            // --fix-optional=all → fix all optional
            return optionalWarnings.stream()
                    .map(e -> e.result().tool().toLowerCase())
                    .collect(Collectors.toSet());
        }

        if (!fixOptional.isEmpty()) {
            // --fix-optional=docker,maven → filter specific tools
            Set<String> requested = Arrays.stream(fixOptional.split(","))
                    .map(String::trim)
                    .map(String::toLowerCase)
                    .collect(Collectors.toSet());

            // Validate tool names
            Set<String> validNames = optionalWarnings.stream()
                    .map(e -> e.result().tool().toLowerCase())
                    .collect(Collectors.toSet());

            Set<String> invalid = requested.stream()
                    .filter(r -> !validNames.contains(r))
                    .collect(Collectors.toSet());

            if (!invalid.isEmpty()) {
                System.out.println();
                System.out.println("Unknown optional tool(s): " + String.join(", ", invalid));
                System.out.println("Available: " + String.join(", ", validNames));
                return Set.of();
            }

            return requested;
        }

        // --fix-optional (no value) → interactive mode
        System.out.println();
        System.out.println("Optional tools available to install:");
        System.out.println();
        for (int i = 0; i < optionalWarnings.size(); i++) {
            CheckEntry entry = optionalWarnings.get(i);
            System.out.printf("  %d. %-12s %s%n", i + 1,
                    entry.result().tool(), entry.result().message());
        }
        System.out.println("  a. All of the above");
        System.out.println();
        System.out.print("Select tools to install (e.g. 1,2 or a for all) [a]: ");

        @SuppressWarnings("resource")
        Scanner scanner = new Scanner(System.in);
        String input = scanner.nextLine().trim();

        if (input.isEmpty() || input.equalsIgnoreCase("a")) {
            return optionalWarnings.stream()
                    .map(e -> e.result().tool().toLowerCase())
                    .collect(Collectors.toSet());
        }

        Set<String> selected = new LinkedHashSet<>();
        for (String part : input.split(",")) {
            try {
                int idx = Integer.parseInt(part.trim()) - 1;
                if (idx >= 0 && idx < optionalWarnings.size()) {
                    selected.add(optionalWarnings.get(idx).result().tool().toLowerCase());
                }
            } catch (NumberFormatException e) {
                // Try as tool name
                String name = part.trim().toLowerCase();
                if (optionalWarnings.stream().anyMatch(w -> w.result().tool().equalsIgnoreCase(name))) {
                    selected.add(name);
                }
            }
        }

        return selected;
    }

    private Integer printEnvironmentJson(EnvironmentResult result) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            ObjectNode root = mapper.createObjectNode();
            root.put("passed", result.passed());
            root.put("warnings", result.warnings());
            root.put("failed", result.failed());

            ArrayNode checks = root.putArray("checks");
            for (var entry : result.entries()) {
                CheckResult cr = entry.result();
                ObjectNode node = checks.addObject();
                node.put("tool", cr.tool());
                node.put("status", cr.status().name());
                node.put("message", cr.message());
            }

            // Config status
            ObjectNode configNode = root.putObject("config");
            configNode.put("globalConfigFound", configService.hasGlobalConfig());
            configNode.put("projectConfigFound", configService.findConfigInHierarchy() != null);
            CliConfig config = configService.loadConfig();
            configNode.put("vendorConfigured", config.getDefaults().hasVendor());
            configNode.put("idempiereVersionConfigured", config.getDefaults().hasIdempiereVersion());

            System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root));
            return ExitCodes.SUCCESS;
        } catch (Exception e) {
            return JsonOutput.printError("JSON_SERIALIZATION", "Failed to serialize JSON", ExitCodes.IO_ERROR);
        }
    }

    private String detectLinuxPackageManager() {
        return doctorService.detectLinuxPackageManager();
    }

    private Integer printPluginJson(PluginCheckResult result) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            ObjectNode root = mapper.createObjectNode();
            root.put("pluginDir", result.pluginDir().toString());
            root.put("passed", result.passed());
            root.put("warnings", result.warnings());
            root.put("failed", result.failed());

            ArrayNode checks = root.putArray("checks");
            for (CheckResult cr : result.results()) {
                ObjectNode node = checks.addObject();
                node.put("tool", cr.tool());
                node.put("status", cr.status().name());
                node.put("message", cr.message());
            }

            System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root));
            return result.failed() > 0 ? ExitCodes.STATE_ERROR : ExitCodes.SUCCESS;
        } catch (Exception e) {
            return JsonOutput.printError("JSON_SERIALIZATION", "Failed to serialize JSON", ExitCodes.IO_ERROR);
        }
    }
}
