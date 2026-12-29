package org.idempiere.cli.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Performs the two-step iDempiere REST JWT authentication handshake
 * ({@code POST /api/v1/auth/tokens} + {@code PUT /api/v1/auth/tokens})
 * and provides local endpoint detection and readiness probes.
 */
@ApplicationScoped
public class RestAuthService {

    private static final Pattern JETTY_HTTP_PORT = Pattern.compile(
            "name=\"jetty\\.http\\.port\"[^>]*default=\"(\\d+)\"");

    @Inject
    DevConfigService devConfigService;

    private final ObjectMapper mapper = new ObjectMapper();

    public record AuthRequest(
            String baseUrl,
            String userName,
            String password,
            String clientId,
            String roleId,
            String organizationId,
            String warehouseId,
            String language
    ) {
    }

    public record AuthTokenResult(
            String token,
            String refreshToken,
            String baseUrl,
            String clientId,
            String roleId,
            String organizationId,
            String warehouseId,
            String language
    ) {
    }

    /**
     * Resolves the local iDempiere HTTP base URL, preferring an explicit URL,
     * then parsing {@code jettyhome/etc/jetty-http.xml} from {@code idempiere.dev.yaml},
     * and finally defaulting to {@code http://localhost:8080}.
     */
    public String resolveBaseUrl(String explicitUrl, Path configPath) {
        if (explicitUrl != null && !explicitUrl.isBlank()) {
            return stripTrailingSlash(explicitUrl.trim());
        }
        try {
            Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
            if (found.isPresent()) {
                DevConfig config = devConfigService.load(found.get());
                DevConfigService.ResolvedRuntime runtime = devConfigService.resolveRuntime(config);
                Integer port = detectJettyHttpPort(runtime.workDir());
                if (port == null) {
                    port = detectJettyHttpPort(runtime.productDir());
                }
                if (port != null) {
                    return "http://localhost:" + port;
                }
            }
        } catch (Exception ignored) {
            // Fall through to default
        }
        return "http://localhost:8080";
    }

    /**
     * Extracts the configured HTTP port from {@code jettyhome/etc/jetty-http.xml} if present.
     */
    public Integer detectJettyHttpPort(Path rootDir) {
        if (rootDir == null) {
            return null;
        }
        Path jettyHttpXml = rootDir.resolve("jettyhome/etc/jetty-http.xml");
        if (!Files.isRegularFile(jettyHttpXml)) {
            return null;
        }
        try {
            String xml = Files.readString(jettyHttpXml, StandardCharsets.UTF_8);
            Matcher m = JETTY_HTTP_PORT.matcher(xml);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        } catch (Exception ignored) {
            // ignore
        }
        return null;
    }

    /**
     * Executes the two-step iDempiere REST JWT authentication flow.
     */
    public AuthTokenResult authenticate(AuthRequest req) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        return authenticate(client, req);
    }

    AuthTokenResult authenticate(HttpClient client, AuthRequest req) throws IOException, InterruptedException {
        String base = stripTrailingSlash(req.baseUrl());
        String tokensUrl = base + "/api/v1/auth/tokens";

        // Step 1: POST credentials
        Map<String, Object> step1Body = new LinkedHashMap<>();
        step1Body.put("userName", req.userName());
        step1Body.put("password", req.password());

        HttpResponse<String> step1Resp = sendJson(client, "POST", tokensUrl, null, step1Body);
        if (step1Resp.statusCode() < 200 || step1Resp.statusCode() >= 300) {
            throw new IOException("Step 1 REST login failed (HTTP " + step1Resp.statusCode() + "): " + step1Resp.body());
        }

        JsonNode step1Json = mapper.readTree(step1Resp.body());
        String step1Token = textOrNull(step1Json, "token");
        if (step1Token == null || step1Token.isBlank()) {
            throw new IOException("Step 1 REST login response did not include a 'token' field.");
        }

        // If the server already returned a fully-scoped session token and the caller did not override client/role/org
        boolean callerSpecifiedScope = nonBlank(req.clientId()) || nonBlank(req.roleId()) || nonBlank(req.organizationId());
        if (!callerSpecifiedScope && step1Json.has("clientId") && step1Json.has("roleId") && step1Json.has("organizationId")) {
            return new AuthTokenResult(
                    step1Token,
                    textOrNull(step1Json, "refresh_token"),
                    base,
                    step1Json.get("clientId").asText(),
                    step1Json.get("roleId").asText(),
                    step1Json.get("organizationId").asText(),
                    textOrNull(step1Json, "warehouseId"),
                    textOrNull(step1Json, "language")
            );
        }

        // Resolve clientId
        String clientId = resolveSelectionId(req.clientId(), step1Json.get("clients"), "client");
        if (clientId == null) {
            throw new IOException("Could not determine clientId from Step 1 response.");
        }

        // Resolve roleId (via GET /api/v1/auth/roles?client=... if not explicitly provided)
        String roleId = req.roleId();
        if (!nonBlank(roleId)) {
            JsonNode rolesJson = getJson(client, base + "/api/v1/auth/roles?client=" + clientId, step1Token);
            roleId = resolveSelectionId(null, rolesJson.get("roles"), "role");
            if (roleId == null) {
                throw new IOException("No accessible roles found for clientId=" + clientId);
            }
        }

        // Resolve organizationId (via GET /api/v1/auth/organizations?client=...&role=... if not provided)
        String orgId = req.organizationId();
        if (!nonBlank(orgId)) {
            if ("0".equals(clientId)) {
                orgId = "0";
            } else {
                JsonNode orgsJson = getJson(
                        client,
                        base + "/api/v1/auth/organizations?client=" + clientId + "&role=" + roleId,
                        step1Token);
                orgId = resolveSelectionId(null, orgsJson.get("organizations"), "organization");
                if (orgId == null) {
                    orgId = "0";
                }
            }
        }

        String language = nonBlank(req.language()) ? req.language().trim() : "en_US";

        // Step 2: PUT /api/v1/auth/tokens with scoped login parameters
        Map<String, Object> step2Body = new LinkedHashMap<>();
        step2Body.put("clientId", tryParseIntOrString(clientId));
        step2Body.put("roleId", tryParseIntOrString(roleId));
        step2Body.put("organizationId", tryParseIntOrString(orgId));
        if (nonBlank(req.warehouseId())) {
            step2Body.put("warehouseId", tryParseIntOrString(req.warehouseId()));
        }
        step2Body.put("language", language);

        HttpResponse<String> step2Resp = sendJson(client, "PUT", tokensUrl, step1Token, step2Body);
        if (step2Resp.statusCode() < 200 || step2Resp.statusCode() >= 300) {
            throw new IOException("Step 2 REST token scoping failed (HTTP " + step2Resp.statusCode() + "): " + step2Resp.body());
        }

        JsonNode step2Json = mapper.readTree(step2Resp.body());
        String finalToken = textOrNull(step2Json, "token");
        if (finalToken == null || finalToken.isBlank()) {
            throw new IOException("Step 2 REST response did not include a scoped 'token' field.");
        }

        return new AuthTokenResult(
                finalToken,
                textOrNull(step2Json, "refresh_token"),
                base,
                clientId,
                roleId,
                orgId,
                req.warehouseId(),
                language
        );
    }

    /**
     * Polls an MCP endpoint using a lightweight JSON-RPC {@code initialize} probe until it responds
     * or {@code timeoutSeconds} elapses.
     */
    public boolean waitForMcpReady(String mcpUrl, int timeoutSeconds) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        String probeBody = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"idempiere-cli","version":"1.0"}}}
                """;
        long deadline = System.currentTimeMillis() + (Math.max(1, timeoutSeconds) * 1000L);
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(mcpUrl))
                        .timeout(Duration.ofSeconds(3))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(probeBody, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                int code = resp.statusCode();
                if (code == 200 || code == 401 || code == 403) {
                    return true;
                }
            } catch (Exception ignored) {
                // keep polling until deadline
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private JsonNode getJson(HttpClient client, String url, String bearerToken) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .GET();
        if (nonBlank(bearerToken)) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GET " + url + " failed (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        return mapper.readTree(resp.body());
    }

    private HttpResponse<String> sendJson(
            HttpClient client,
            String method,
            String url,
            String bearerToken,
            Map<String, Object> body
    ) throws IOException, InterruptedException {
        String payload = mapper.writeValueAsString(body);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (nonBlank(bearerToken)) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if ("PUT".equals(method)) {
            builder.PUT(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        } else {
            builder.POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String resolveSelectionId(String requested, JsonNode items, String label) throws IOException {
        if (nonBlank(requested)) {
            String trimmed = requested.trim();
            // Allow matching by name if items array is available and input is non-numeric
            if (items != null && items.isArray() && !trimmed.chars().allMatch(Character::isDigit)) {
                for (JsonNode item : items) {
                    String name = textOrNull(item, "name");
                    if (name != null && name.equalsIgnoreCase(trimmed) && item.has("id")) {
                        return item.get("id").asText();
                    }
                }
                throw new IOException("No " + label + " named '" + trimmed + "' found in REST response.");
            }
            return trimmed;
        }
        if (items != null && items.isArray() && !items.isEmpty()) {
            JsonNode first = items.get(0);
            if (first.has("id")) {
                return first.get("id").asText();
            }
        }
        return null;
    }

    private static Object tryParseIntOrString(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return value.trim();
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asText();
    }

    private static boolean nonBlank(String s) {
        return s != null && !s.isBlank();
    }

    public static String stripTrailingSlash(String url) {
        String s = url;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
