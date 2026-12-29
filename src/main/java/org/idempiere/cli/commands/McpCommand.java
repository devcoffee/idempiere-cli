package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.service.ProcessRunner;
import org.idempiere.cli.service.RestAuthService;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Protocol-aware helpers for local iDempiere MCP Server inspection and debugging.
 */
@Command(
        name = "mcp",
        description = "Helpers for inspecting and debugging a local iDempiere MCP server",
        mixinStandardHelpOptions = true,
        subcommands = {
                McpCommand.InspectSubcommand.class
        }
)
public class McpCommand {

    @Command(
            name = "inspect",
            description = "Wait for local /mcp/ readiness and launch @modelcontextprotocol/inspector",
            mixinStandardHelpOptions = true
    )
    public static class InspectSubcommand implements Callable<Integer> {

        @Option(names = {"--url"}, description = "MCP endpoint URL (default: <auto-detected-base>/mcp/)")
        String mcpUrl;

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (for auto-detecting Jetty port)")
        Path configPath;

        @Option(names = {"--wait"}, description = "Seconds to wait for /mcp/ readiness (default: 30)", defaultValue = "30")
        int waitSeconds;

        @Option(names = {"--no-wait"}, description = "Skip /mcp/ readiness probe before launching inspector")
        boolean noWait;

        @Option(names = {"--with-token"}, description = "Obtain a local REST JWT bearer token and pass Authorization header")
        boolean withToken;

        @Option(names = {"-u", "--user"}, description = "REST username when --with-token is used (default: SuperUser)")
        String user;

        @Option(names = {"-p", "--password"}, description = "REST password when --with-token is used (default: System)")
        String password;

        @Option(names = {"--client"}, description = "AD_Client_ID or tenant name when --with-token is used")
        String clientId;

        @Option(names = {"--role"}, description = "AD_Role_ID or role name when --with-token is used")
        String roleId;

        @Option(names = {"--org"}, description = "AD_Org_ID when --with-token is used")
        String orgId;

        @Option(names = {"--dry-run"}, description = "Print the inspector launch command without executing it")
        boolean dryRun;

        @Inject
        RestAuthService restAuthService;

        @Inject
        ProcessRunner processRunner;

        @Override
        public Integer call() {
            try {
                String baseUrl = restAuthService.resolveBaseUrl(null, configPath);
                String targetUrl = (mcpUrl != null && !mcpUrl.isBlank())
                        ? mcpUrl.trim()
                        : baseUrl + "/mcp/";

                if (!dryRun && !noWait) {
                    System.out.println("Waiting for MCP endpoint at " + targetUrl + " (up to " + waitSeconds + "s)...");
                    if (!restAuthService.waitForMcpReady(targetUrl, waitSeconds)) {
                        System.err.println("Error: MCP endpoint did not respond at " + targetUrl);
                        return ExitCodes.IO_ERROR;
                    }
                    System.out.println("MCP endpoint is ready.");
                }

                String bearerToken = System.getenv("IDEMPIERE_REST_TOKEN");
                if (withToken && !dryRun) {
                    String restBase = deriveRestBaseUrl(targetUrl, baseUrl);
                    String effectiveUser = (user != null && !user.isBlank()) ? user : "SuperUser";
                    String effectivePass = (password != null && !password.isBlank()) ? password : "System";
                    RestAuthService.AuthTokenResult auth = restAuthService.authenticate(new RestAuthService.AuthRequest(
                            restBase, effectiveUser, effectivePass, clientId, roleId, orgId, null, "en_US"));
                    bearerToken = auth.token();
                    System.out.println("Obtained REST JWT token (client=" + auth.clientId()
                            + ", role=" + auth.roleId() + ", org=" + auth.organizationId() + ").");
                }

                List<String> cmd = buildInspectorCommand(targetUrl, bearerToken);
                if (dryRun) {
                    System.out.println("MCP Endpoint: " + targetUrl);
                    System.out.println("Command: " + String.join(" ", cmd));
                    return ExitCodes.SUCCESS;
                }

                Map<String, String> env = new LinkedHashMap<>();
                if (bearerToken != null && !bearerToken.isBlank()) {
                    env.put("IDEMPIERE_REST_TOKEN", bearerToken);
                }

                System.out.println("Launching @modelcontextprotocol/inspector for " + targetUrl + "...");
                int exit = processRunner.runLiveInDirWithTimeout(null, env, 0, cmd.toArray(String[]::new));
                return exit == 0 ? ExitCodes.SUCCESS : ExitCodes.IO_ERROR;
            } catch (Exception e) {
                System.err.println("Error launching MCP inspector: " + e.getMessage());
                return ExitCodes.IO_ERROR;
            }
        }

        public static List<String> buildInspectorCommand(String targetUrl, String bearerToken) {
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
            List<String> cmd = new ArrayList<>();
            cmd.add(isWindows ? "npx.cmd" : "npx");
            cmd.add("-y");
            cmd.add("@modelcontextprotocol/inspector");
            cmd.add("--transport");
            cmd.add("http");
            cmd.add("--server-url");
            cmd.add(targetUrl);
            if (bearerToken != null && !bearerToken.isBlank()) {
                cmd.add("--header");
                cmd.add("Authorization: Bearer " + bearerToken);
            }
            return cmd;
        }

        private static String deriveRestBaseUrl(String mcpUrl, String fallbackBase) {
            int idx = mcpUrl.indexOf("/mcp");
            if (idx > 0) {
                return RestAuthService.stripTrailingSlash(mcpUrl.substring(0, idx));
            }
            return fallbackBase;
        }
    }
}
