package org.idempiere.cli.service;

import jakarta.enterprise.context.ApplicationScoped;
import org.idempiere.cli.util.CliDefaults;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reusable TCP client for the Equinox OSGi Gogo telnet console ({@code -Dosgi.console=host:port}).
 *
 * <p>Performs the Telnet option + RFC 1091 {@code TTYPE} ({@code VT100}) handshake required by
 * {@code org.eclipse.equinox.console} before the Apache Felix Gogo shell ({@code g!} / {@code osgi>})
 * accepts commands, then provides structured helpers for {@code ss}, {@code diag}, {@code update},
 * {@code refresh}, and {@code start}.
 */
@ApplicationScoped
public class OsgiConsoleClient {

    private static final Pattern BUNDLE_LINE = Pattern.compile("^\\s*(\\d+)\\s+([A-Z_]+)\\s+(\\S+).*$");

    // Telnet handshake: DO ECHO (1), DO SGA (3), WONT NAWS (31), WILL TTYPE (24)
    private static final byte[] TELNET_HANDSHAKE = new byte[]{
            (byte) 0xFF, (byte) 0xFD, 0x01,
            (byte) 0xFF, (byte) 0xFD, 0x03,
            (byte) 0xFF, (byte) 0xFC, 0x1F,
            (byte) 0xFF, (byte) 0xFB, 0x18
    };

    // RFC 1091 subnegotiation reply: IAC SB TTYPE IS "VT100" IAC SE
    private static final byte[] TELNET_TTYPE_VT100 = new byte[]{
            (byte) 0xFF, (byte) 0xFA, 0x18, 0x00,
            'V', 'T', '1', '0', '0',
            (byte) 0xFF, (byte) 0xF0
    };

    public record BundleStatus(int id, String state, String name) {
        public String symbolicName() {
            int idx = name.indexOf('_');
            return idx > 0 ? name.substring(0, idx) : name;
        }

        public boolean isInstalledOnly() {
            return "INSTALLED".equalsIgnoreCase(state);
        }

        public boolean isActiveOrResolved() {
            return "ACTIVE".equalsIgnoreCase(state)
                    || "RESOLVED".equalsIgnoreCase(state)
                    || "STARTING".equalsIgnoreCase(state);
        }
    }

    /**
     * Checks whether the OSGi console socket is accepting TCP connections.
     */
    public boolean isReachable(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Polls until the OSGi console becomes reachable or {@code timeoutSeconds} elapses.
     */
    public boolean waitUntilReady(String host, int port, int timeoutSeconds) {
        long deadline = System.currentTimeMillis() + (timeoutSeconds * 1000L);
        while (System.currentTimeMillis() < deadline) {
            if (isReachable(host, port)) {
                return true;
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

    /**
     * Executes a single command against the Equinox OSGi console and returns cleaned output.
     */
    public String execute(String host, int port, String command) throws IOException {
        return executeBatch(host, port, List.of(command)).get(0);
    }

    /**
     * Executes one or more commands over a single OSGi telnet session and closes cleanly.
     */
    public List<String> executeBatch(String host, int port, List<String> commands) throws IOException {
        List<String> results = new ArrayList<>();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), CliDefaults.OSGI_SOCKET_TIMEOUT_MS);
            socket.setSoTimeout(3000);

            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            performTelnetHandshake(in, out);

            for (String cmd : commands) {
                out.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                String raw = readUntilPrompt(in, 4000);
                results.add(cleanConsoleOutput(raw, cmd));
            }
        }
        return results;
    }

    /**
     * Lists bundles matching an optional substring filter via {@code ss [filter]}.
     */
    public List<BundleStatus> listBundles(String host, int port, String filter) throws IOException {
        String cmd = (filter == null || filter.isBlank()) ? "ss" : "ss " + filter.trim();
        String output = execute(host, port, cmd);
        return parseSsOutput(output);
    }

    /**
     * Runs {@code diag <bundleId>} to diagnose unresolved OSGi constraints.
     */
    public String diagnose(String host, int port, int bundleId) throws IOException {
        return execute(host, port, "diag " + bundleId);
    }

    /**
     * Stops (when {@code start} is {@code true}), updates, refreshes, optionally restarts, and diagnoses a bundle.
     */
    public String updateAndRefresh(String host, int port, int bundleId, boolean start) throws IOException {
        return updateAndRefresh(host, port, bundleId, start, start);
    }

    /**
     * Runs {@code [stop <id>]}, {@code update <id>}, {@code refresh <id>}, {@code [start <id>]}, and {@code diag <id>}.
     * Stopping an active bundle before {@code update} prevents Equinox's {@code ModuleContainer.update()} from
     * prematurely re-resolving a singleton host bundle while its old revision is still wired to fragments.
     */
    public String updateAndRefresh(String host, int port, int bundleId, boolean stopFirst, boolean start) throws IOException {
        List<String> cmds = buildUpdateAndRefreshCommands(bundleId, stopFirst, start);
        List<String> outputs = executeBatch(host, port, cmds);
        return String.join("\n", outputs).trim();
    }

    static List<String> buildUpdateAndRefreshCommands(int bundleId, boolean stopFirst, boolean start) {
        List<String> cmds = new ArrayList<>();
        if (stopFirst) {
            cmds.add("stop " + bundleId);
        }
        cmds.add("update " + bundleId);
        cmds.add("refresh " + bundleId);
        if (start) {
            cmds.add("start " + bundleId);
        }
        cmds.add("diag " + bundleId);
        return cmds;
    }

    /**
     * Parses Equinox {@code ss} table output into structured {@link BundleStatus} records.
     */
    public static List<BundleStatus> parseSsOutput(String ssOutput) {
        List<BundleStatus> bundles = new ArrayList<>();
        if (ssOutput == null || ssOutput.isBlank()) {
            return bundles;
        }
        for (String line : ssOutput.split("\\R")) {
            Matcher m = BUNDLE_LINE.matcher(line);
            if (m.matches()) {
                int id = Integer.parseInt(m.group(1));
                String state = m.group(2);
                String name = m.group(3);
                bundles.add(new BundleStatus(id, state, name));
            }
        }
        return bundles;
    }

    /**
     * Strips Telnet IAC negotiation bytes (3-byte option commands and {@code IAC SB ... IAC SE}
     * subnegotiation sequences) from raw console bytes.
     */
    public static String stripTelnetNegotiation(byte[] bytes) {
        ByteArrayOutputStream clean = new ByteArrayOutputStream(bytes.length);
        int i = 0;
        while (i < bytes.length) {
            int b = bytes[i] & 0xFF;
            if (b == 0xFF && i + 1 < bytes.length) {
                int cmd = bytes[i + 1] & 0xFF;
                if (cmd == 0xFA) {
                    // Subnegotiation: skip until IAC SE (0xFF 0xF0)
                    i += 2;
                    while (i + 1 < bytes.length) {
                        if ((bytes[i] & 0xFF) == 0xFF && (bytes[i + 1] & 0xFF) == 0xF0) {
                            i += 2;
                            break;
                        }
                        i++;
                    }
                } else if (i + 2 < bytes.length) {
                    i += 3;
                } else {
                    i += 2;
                }
            } else {
                clean.write(b);
                i++;
            }
        }
        return clean.toString(StandardCharsets.UTF_8);
    }

    private static void performTelnetHandshake(InputStream in, OutputStream out) throws IOException {
        // Wait briefly for server's initial IAC negotiation bytes
        byte[] initial = readAvailableBytes(in, 400);
        if (containsIac(initial)) {
            out.write(TELNET_HANDSHAKE);
            out.flush();
            // Wait for IAC SB TTYPE SEND IAC SE
            readAvailableBytes(in, 400);
            out.write(TELNET_TTYPE_VT100);
            out.flush();
        }
        // Wait for the Gogo / Equinox prompt ("g! " or "osgi> ")
        readUntilPrompt(in, 2500);
    }

    private static boolean containsIac(byte[] bytes) {
        for (byte b : bytes) {
            if ((b & 0xFF) == 0xFF) {
                return true;
            }
        }
        return false;
    }

    private static String readUntilPrompt(InputStream in, long timeoutMs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] buf = new byte[2048];
        while (System.currentTimeMillis() < deadline) {
            try {
                if (in.available() > 0) {
                    int read = in.read(buf);
                    if (read == -1) {
                        break;
                    }
                    out.write(buf, 0, read);
                    String text = stripTelnetNegotiation(out.toByteArray());
                    if (endsWithPrompt(text)) {
                        return text;
                    }
                } else {
                    Thread.sleep(30);
                }
            } catch (IOException e) {
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return stripTelnetNegotiation(out.toByteArray());
    }

    private static byte[] readAvailableBytes(InputStream in, long waitMs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + waitMs;
        byte[] buf = new byte[1024];
        while (System.currentTimeMillis() < deadline) {
            try {
                if (in.available() > 0) {
                    int read = in.read(buf);
                    if (read == -1) {
                        break;
                    }
                    out.write(buf, 0, read);
                    // Short settle window after receiving initial bytes
                    deadline = Math.min(deadline, System.currentTimeMillis() + 120);
                } else {
                    Thread.sleep(30);
                }
            } catch (IOException e) {
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return out.toByteArray();
    }

    private static boolean endsWithPrompt(String text) {
        return text.endsWith("g! ") || text.endsWith("osgi> ")
                || text.endsWith("\ng!") || text.endsWith("\nosgi>");
    }

    private static String cleanConsoleOutput(String raw, String echoedCommand) {
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String trimmed = line.replace("\r", "").trim();
            if (trimmed.isEmpty() || "osgi>".equals(trimmed) || "g!".equals(trimmed)) {
                continue;
            }
            if (trimmed.startsWith("osgi> ")) {
                trimmed = trimmed.substring("osgi> ".length()).trim();
            } else if (trimmed.startsWith("g! ")) {
                trimmed = trimmed.substring("g! ".length()).trim();
            }
            if (trimmed.equals(echoedCommand) || trimmed.isEmpty()) {
                continue;
            }
            sb.append(trimmed).append('\n');
        }
        return sb.toString().trim();
    }
}
