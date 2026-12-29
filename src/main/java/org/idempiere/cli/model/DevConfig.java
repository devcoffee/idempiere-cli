package org.idempiere.cli.model;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declarative development runtime and multi-plugin composition model loaded from
 * {@code idempiere.dev.yaml}.
 */
public class DevConfig {

    private Path configFile;
    private Path configDir;
    private RuntimeConfig runtime = new RuntimeConfig();
    private List<PluginEntry> plugins = new ArrayList<>();
    private Map<String, String> env = new LinkedHashMap<>();

    public Path getConfigFile() {
        return configFile;
    }

    public void setConfigFile(Path configFile) {
        this.configFile = configFile;
        this.configDir = configFile != null ? configFile.toAbsolutePath().normalize().getParent() : null;
    }

    public Path getConfigDir() {
        return configDir;
    }

    public void setConfigDir(Path configDir) {
        this.configDir = configDir;
    }

    public RuntimeConfig getRuntime() {
        return runtime;
    }

    public void setRuntime(RuntimeConfig runtime) {
        this.runtime = runtime != null ? runtime : new RuntimeConfig();
    }

    public List<PluginEntry> getPlugins() {
        return plugins;
    }

    public void setPlugins(List<PluginEntry> plugins) {
        this.plugins = plugins != null ? plugins : new ArrayList<>();
    }

    public Map<String, String> getEnv() {
        return env;
    }

    public void setEnv(Map<String, String> env) {
        this.env = env != null ? env : new LinkedHashMap<>();
    }

    /**
     * Resolves a possibly relative path (or {@code ~}-prefixed path) against {@link #configDir}.
     */
    public Path resolvePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String expanded = rawPath.trim();
        if (expanded.equals("~")) {
            expanded = System.getProperty("user.home");
        } else if (expanded.startsWith("~/") || expanded.startsWith("~\\")) {
            expanded = System.getProperty("user.home") + expanded.substring(1);
        }
        Path path = Path.of(expanded);
        if (!path.isAbsolute() && configDir != null) {
            return configDir.resolve(path).normalize();
        }
        return path.toAbsolutePath().normalize();
    }

    public static class RuntimeConfig {
        private String idempiere;
        private String workDir;
        private String productDir;
        private String profile = "default";
        private String osgiConsoleHost = "localhost";
        private int osgiConsolePort = 12612;
        private int debugTimeoutMs = 3600000;
        private JdwpConfig jdwp = new JdwpConfig();
        private List<String> vmArgs = new ArrayList<>();

        public String getIdempiere() {
            return idempiere;
        }

        public void setIdempiere(String idempiere) {
            this.idempiere = idempiere;
        }

        public String getWorkDir() {
            return workDir;
        }

        public void setWorkDir(String workDir) {
            this.workDir = workDir;
        }

        public String getProductDir() {
            return productDir;
        }

        public void setProductDir(String productDir) {
            this.productDir = productDir;
        }

        public String getProfile() {
            return profile != null && !profile.isBlank() ? profile : "default";
        }

        public void setProfile(String profile) {
            this.profile = profile;
        }

        public String getOsgiConsoleHost() {
            return osgiConsoleHost != null && !osgiConsoleHost.isBlank() ? osgiConsoleHost : "localhost";
        }

        public void setOsgiConsoleHost(String osgiConsoleHost) {
            this.osgiConsoleHost = osgiConsoleHost;
        }

        public int getOsgiConsolePort() {
            return osgiConsolePort;
        }

        public void setOsgiConsolePort(int osgiConsolePort) {
            this.osgiConsolePort = osgiConsolePort;
        }

        public int getDebugTimeoutMs() {
            return debugTimeoutMs;
        }

        public void setDebugTimeoutMs(int debugTimeoutMs) {
            this.debugTimeoutMs = debugTimeoutMs;
        }

        public JdwpConfig getJdwp() {
            return jdwp;
        }

        public void setJdwp(JdwpConfig jdwp) {
            this.jdwp = jdwp != null ? jdwp : new JdwpConfig();
        }

        public List<String> getVmArgs() {
            return vmArgs;
        }

        public void setVmArgs(List<String> vmArgs) {
            this.vmArgs = vmArgs != null ? vmArgs : new ArrayList<>();
        }
    }

    public static class JdwpConfig {
        private int port = 5005;
        private boolean suspend = false;

        public int getPort() {
            return port;
        }

        public void setPort(int port) {
            this.port = port;
        }

        public boolean isSuspend() {
            return suspend;
        }

        public void setSuspend(boolean suspend) {
            this.suspend = suspend;
        }
    }

    public static class PluginEntry {
        private String id;
        private String path;
        private String source;
        private String outputDir;
        private int startLevel = 5;
        private boolean autoStart = true;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getSource() {
            return source;
        }

        public void setSource(String source) {
            this.source = source;
        }

        public String getOutputDir() {
            return outputDir;
        }

        public void setOutputDir(String outputDir) {
            this.outputDir = outputDir;
        }

        public int getStartLevel() {
            return startLevel;
        }

        public void setStartLevel(int startLevel) {
            this.startLevel = startLevel;
        }

        public boolean isAutoStart() {
            return autoStart;
        }

        public void setAutoStart(boolean autoStart) {
            this.autoStart = autoStart;
        }

        public boolean isLocalPath() {
            return path != null && !path.isBlank();
        }

        public boolean isP2Source() {
            return source != null && !source.isBlank();
        }
    }
}
