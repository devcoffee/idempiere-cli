package org.idempiere.cli.service;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.idempiere.cli.commands.McpCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class RestAuthAndMcpTest {

    @Inject
    RestAuthService restAuthService;

    @Test
    void testTwoStepRestTokenHandshakeAndMcpProbe() throws Exception {
        AtomicReference<String> putAuthHeader = new AtomicReference<>();
        AtomicReference<String> putBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/tokens", exchange -> {
            String method = exchange.getRequestMethod();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if ("POST".equals(method)) {
                sendJson(exchange, 200, """
                        {"clients":[{"id":11,"name":"GardenWorld"},{"id":0,"name":"System"}],"token":"step1-jwt"}
                        """);
            } else if ("PUT".equals(method)) {
                putAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
                putBody.set(body);
                sendJson(exchange, 200, """
                        {"token":"final-scoped-jwt","refresh_token":"refresh-123","userId":100,"language":"en_US"}
                        """);
            } else {
                sendJson(exchange, 405, "{}");
            }
        });
        server.createContext("/api/v1/auth/roles", exchange ->
                sendJson(exchange, 200, "{\"roles\":[{\"id\":102,\"name\":\"GardenWorld Admin\"}]}"));
        server.createContext("/api/v1/auth/organizations", exchange ->
                sendJson(exchange, 200, "{\"organizations\":[{\"id\":11,\"name\":\"HQ\"}]}"));
        server.createContext("/mcp/", exchange ->
                sendJson(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"));
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            RestAuthService.AuthTokenResult result = restAuthService.authenticate(new RestAuthService.AuthRequest(
                    baseUrl, "SuperUser", "System", "GardenWorld", null, null, null, "en_US"));

            assertEquals("final-scoped-jwt", result.token());
            assertEquals("refresh-123", result.refreshToken());
            assertEquals("11", result.clientId());
            assertEquals("102", result.roleId());
            assertEquals("11", result.organizationId());
            assertEquals("Bearer step1-jwt", putAuthHeader.get());
            assertTrue(putBody.get().contains("\"clientId\":11"));
            assertTrue(putBody.get().contains("\"roleId\":102"));
            assertTrue(putBody.get().contains("\"organizationId\":11"));

            assertTrue(restAuthService.waitForMcpReady(baseUrl + "/mcp/", 3));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testDetectJettyHttpPortFromJettyXml(@TempDir Path tempDir) throws IOException {
        Path etc = tempDir.resolve("jettyhome/etc");
        Files.createDirectories(etc);
        Files.writeString(etc.resolve("jetty-http.xml"), """
                <Configure id="httpConnector">
                  <Set name="port"><Property name="jetty.http.port" deprecated="jetty.port" default="9090" /></Set>
                </Configure>
                """, StandardCharsets.UTF_8);

        assertEquals(9090, restAuthService.detectJettyHttpPort(tempDir));
    }

    @Test
    void testMcpInspectorCommandAndWatchIgnoreFilter() {
        List<String> cmd = McpCommand.InspectSubcommand.buildInspectorCommand(
                "http://localhost:9090/mcp/", "jwt-abc");
        assertTrue(cmd.contains("@modelcontextprotocol/inspector"));
        assertTrue(cmd.contains("http://localhost:9090/mcp/"));
        assertTrue(cmd.contains("Authorization: Bearer jwt-abc"));

        assertTrue(BundleWatchService.isIgnoredFile(".DS_Store"));
        assertTrue(BundleWatchService.isIgnoredFile("Foo.class"));
        assertTrue(BundleWatchService.isIgnoredFile("Bar.java.swp"));
        assertFalse(BundleWatchService.isIgnoredFile("McpServlet.java"));
        assertFalse(BundleWatchService.isIgnoredFile("MANIFEST.MF"));
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
