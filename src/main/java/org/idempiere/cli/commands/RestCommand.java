package org.idempiere.cli.commands;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.inject.Inject;
import org.idempiere.cli.service.RestAuthService;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Protocol-aware helpers for local iDempiere REST API development and debugging.
 */
@Command(
        name = "rest",
        description = "Helpers for iDempiere REST API authentication and debugging",
        mixinStandardHelpOptions = true,
        subcommands = {
                RestCommand.TokenSubcommand.class
        }
)
public class RestCommand {

    @Command(
            name = "token",
            description = "Perform the two-step iDempiere REST JWT auth handshake (POST + PUT /api/v1/auth/tokens)",
            mixinStandardHelpOptions = true
    )
    public static class TokenSubcommand implements Callable<Integer> {

        @Option(names = {"--url"}, description = "iDempiere base URL (default: auto-detect from jetty-http.xml or http://localhost:8080)")
        String url;

        @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (for auto-detecting Jetty port)")
        Path configPath;

        @Option(names = {"-u", "--user"}, description = "Username (default: $IDEMPIERE_REST_USER or SuperUser)")
        String user;

        @Option(names = {"-p", "--password"}, description = "Password (default: $IDEMPIERE_REST_PASSWORD or System)")
        String password;

        @Option(names = {"--client"}, description = "AD_Client_ID or tenant name (default: first available client)")
        String clientId;

        @Option(names = {"--role"}, description = "AD_Role_ID or role name (default: first available role)")
        String roleId;

        @Option(names = {"--org"}, description = "AD_Org_ID or organization name (default: first available org)")
        String orgId;

        @Option(names = {"--warehouse"}, description = "M_Warehouse_ID (optional)")
        String warehouseId;

        @Option(names = {"--language"}, description = "Language code (default: en_US)", defaultValue = "en_US")
        String language;

        @Option(names = {"--export"}, description = "Print shell export statement: export IDEMPIERE_REST_TOKEN='...'")
        boolean exportShell;

        @Option(names = {"--json"}, description = "Output token and resolved session scope as JSON")
        boolean json;

        @Inject
        RestAuthService restAuthService;

        @Override
        public Integer call() {
            try {
                String baseUrl = restAuthService.resolveBaseUrl(url, configPath);
                String effectiveUser = firstNonBlank(user, System.getenv("IDEMPIERE_REST_USER"), "SuperUser");
                String effectivePassword = firstNonBlank(password, System.getenv("IDEMPIERE_REST_PASSWORD"), "System");

                RestAuthService.AuthTokenResult result = restAuthService.authenticate(new RestAuthService.AuthRequest(
                        baseUrl,
                        effectiveUser,
                        effectivePassword,
                        clientId,
                        roleId,
                        orgId,
                        warehouseId,
                        language
                ));

                if (json) {
                    ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("baseUrl", result.baseUrl());
                    out.put("clientId", result.clientId());
                    out.put("roleId", result.roleId());
                    out.put("organizationId", result.organizationId());
                    if (result.warehouseId() != null) {
                        out.put("warehouseId", result.warehouseId());
                    }
                    out.put("language", result.language());
                    out.put("token", result.token());
                    if (result.refreshToken() != null) {
                        out.put("refreshToken", result.refreshToken());
                    }
                    System.out.println(mapper.writeValueAsString(out));
                } else if (exportShell) {
                    String escaped = result.token().replace("'", "'\"'\"'");
                    System.out.println("export IDEMPIERE_REST_TOKEN='" + escaped + "'");
                } else {
                    System.out.println(result.token());
                }
                return ExitCodes.SUCCESS;
            } catch (Exception e) {
                System.err.println("Error obtaining REST token: " + e.getMessage());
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
