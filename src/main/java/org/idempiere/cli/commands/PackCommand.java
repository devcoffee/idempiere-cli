package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.service.PackService;
import org.idempiere.cli.service.RestAuthService;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * Git-friendly 2Pack bridge: normalize, build, diff, and apply 2Pack archives via iDempiere REST API.
 */
@Command(
        name = "pack",
        description = "Git-friendly 2Pack workflows: normalize, build, diff, and apply 2Pack archives",
        mixinStandardHelpOptions = true,
        subcommands = {
                PackCommand.NormalizeSubcommand.class,
                PackCommand.BuildSubcommand.class,
                PackCommand.DiffSubcommand.class,
                PackCommand.ApplySubcommand.class
        }
)
public class PackCommand {

    @Command(
            name = "normalize",
            description = "Extract and normalize a 2Pack ZIP or PackOut.(yaml|json|xml) into a deterministic, Git-diffable directory",
            mixinStandardHelpOptions = true
    )
    public static class NormalizeSubcommand implements Callable<Integer> {

        @Parameters(index = "0", description = "Path to 2Pack .zip archive or PackOut.(yaml|json|xml)")
        Path input;

        @Option(names = {"-o", "--output"}, description = "Output directory (default: ./2pack/<name>)")
        Path outputDir;

        @Inject
        PackService packService;

        @Override
        public Integer call() {
            try {
                Path target = outputDir;
                if (target == null) {
                    String baseName = input.getFileName().toString().replaceAll("\\.(zip|xml|yaml|yml|json)$", "");
                    target = Path.of("2pack", baseName);
                }
                PackService.NormalizeResult res = packService.normalize(input, target);
                System.out.println("Normalized 2Pack: " + res.metadata().packageName()
                        + " (" + res.metadata().format().extension() + ")");
                System.out.println("  Output dir:    " + res.outputDir());
                System.out.println("  Descriptor:    " + res.normalizedDescriptorPath());
                if (res.metadata().targetClientId() != null) {
                    System.out.println("  Target Client: " + res.metadata().clientAttribute()
                            + " (AD_Client_ID=" + res.metadata().targetClientId() + ")");
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error normalizing 2Pack: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "build",
            description = "Package a normalized 2Pack directory into a valid iDempiere 2Pack .zip archive",
            mixinStandardHelpOptions = true
    )
    public static class BuildSubcommand implements Callable<Integer> {

        @Parameters(index = "0", description = "Directory containing dict/PackOut.(yaml|json|xml)")
        Path packDir;

        @Option(names = {"-o", "--output"}, description = "Output .zip archive path")
        Path outputZip;

        @Inject
        PackService packService;

        @Override
        public Integer call() {
            try {
                Path zip = packService.buildArchive(packDir, outputZip);
                System.out.println("Built 2Pack archive: " + zip);
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error building 2Pack archive: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "diff",
            description = "Show a normalized diff between two 2Pack archives, directories, or PackOut.(yaml|json|xml) files",
            mixinStandardHelpOptions = true
    )
    public static class DiffSubcommand implements Callable<Integer> {

        @Parameters(index = "0", description = "Left 2Pack (.zip, directory, or PackOut.(yaml|json|xml))")
        Path left;

        @Parameters(index = "1", description = "Right 2Pack (.zip, directory, or PackOut.(yaml|json|xml))")
        Path right;

        @Inject
        PackService packService;

        @Override
        public Integer call() {
            try {
                String diff = packService.diff(left, right);
                if (diff.isEmpty()) {
                    System.out.println("No differences after normalization.");
                } else {
                    System.out.print(diff);
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error diffing 2Packs: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }
    }

    @Command(
            name = "apply",
            description = "Apply a 2Pack archive or normalized directory to a running iDempiere server via REST PackIn",
            mixinStandardHelpOptions = true
    )
    public static class ApplySubcommand implements Callable<Integer> {

        @Parameters(index = "0", description = "2Pack .zip archive or normalized 2Pack directory")
        Path input;

        @Option(names = {"--url"}, description = "iDempiere base URL (default: auto-detect from jetty-http.xml)")
        String url;

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml")
        Path configPath;

        @Option(names = {"-u", "--user"}, description = "REST username (default: $IDEMPIERE_REST_USER or SuperUser)")
        String user;

        @Option(names = {"-p", "--password"}, description = "REST password (default: $IDEMPIERE_REST_PASSWORD or System)")
        String password;

        @Option(names = {"--client"}, description = "Override target AD_Client_ID or tenant name (default: auto-detected from PackOut.xml)")
        String clientId;

        @Option(names = {"--role"}, description = "AD_Role_ID override")
        String roleId;

        @Option(names = {"--org"}, description = "AD_Org_ID override")
        String orgId;

        @Option(names = {"--override-dict"}, description = "Set AD_Override_Dict=true on AD_Package_Imp_Proc")
        boolean overrideDict;

        @Option(names = {"--log-migration-script"}, description = "Enable migration script logging during PackIn")
        boolean logMigrationScript;

        @Option(names = {"--comment"}, description = "Migration script comment")
        String comment;

        @Option(names = {"--dry-run"}, description = "Validate 2Pack and print target client/URL without calling REST API")
        boolean dryRun;

        @Inject
        PackService packService;

        @Inject
        RestAuthService restAuthService;

        @Override
        public Integer call() {
            try {
                String baseUrl = restAuthService.resolveBaseUrl(url, configPath);
                String effectiveUser = firstNonBlank(user, System.getenv("IDEMPIERE_REST_USER"), "SuperUser");
                String effectivePass = firstNonBlank(password, System.getenv("IDEMPIERE_REST_PASSWORD"), "System");

                PackService.ApplyResult res = packService.apply(
                        input, baseUrl, effectiveUser, effectivePass, clientId, roleId, orgId,
                        overrideDict, logMigrationScript, comment, dryRun);

                System.out.println("PackIn result (" + res.archiveName() + ", AD_Client_ID=" + res.targetClientId() + "):");
                if (res.recordId() > 0) {
                    System.out.println("  AD_Package_Imp_Proc_ID: " + res.recordId());
                }
                System.out.println("  Summary: " + res.summary());
                if (res.isError()) {
                    System.err.println("Error: PackIn reported an error.");
                    return ExitCodes.VALIDATION_ERROR;
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error applying 2Pack: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }

        private static String firstNonBlank(String... candidates) {
            for (String c : candidates) {
                if (c != null && !c.isBlank()) {
                    return c.trim();
                }
            }
            return null;
        }
    }
}
