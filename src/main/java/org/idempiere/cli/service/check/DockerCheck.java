package org.idempiere.cli.service.check;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.idempiere.cli.service.ProcessRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks for Docker installation (optional), including Docker Desktop on WSL/WSLg.
 */
@ApplicationScoped
public class DockerCheck implements EnvironmentCheck {

    private static final Pattern VERSION_PATTERN = Pattern.compile("Docker version ([^,\\s]+)");
    private static final String OS_NAME = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean IS_WINDOWS = OS_NAME.contains("win");
    private static final boolean IS_LINUX = OS_NAME.contains("linux") || OS_NAME.contains("nix");
    private static final Path WSL_DOCKER_DESKTOP_EXE = Path.of("/mnt/c/Program Files/Docker/Docker/resources/bin/docker.exe");
    private static final Path WSL_DOCKER_DESKTOP_DIR = Path.of("/mnt/wsl/docker-desktop");

    @Inject
    ProcessRunner processRunner;

    @Override
    public String toolName() {
        return "Docker";
    }

    @Override
    public boolean isRequired() {
        return false; // Docker is optional
    }

    @Override
    public CheckResult check() {
        boolean wsl = isWslEnvironment();
        ProcessRunner.RunResult result = processRunner.run("docker", "--version");

        if (result.exitCode() == 0 && result.output() != null) {
            String version = extractVersion(result.output());
            ProcessRunner.RunResult infoResult = processRunner.run("docker", "info");
            if (infoResult.isSuccess()) {
                return new CheckResult(toolName(), CheckResult.Status.OK, version + " detected, daemon running");
            }

            // On WSL/WSLg, /var/run/docker.sock may be absent if Docker Desktop WSL integration
            // is disabled or disconnected for this distro, while Windows Docker Desktop (docker.exe) is running.
            if (wsl) {
                CheckResult wslFallback = checkWslDockerDesktop(version);
                if (wslFallback != null) {
                    return wslFallback;
                }
            }

            if (IS_WINDOWS && !isDockerDesktopInstalled()) {
                String msg = "CLI found (possibly from WSL) but Docker Desktop is not installed (optional)";
                return new CheckResult(toolName(), CheckResult.Status.WARN, msg);
            }

            // On Linux, check if user is in docker group (permission issue vs daemon not running)
            if (IS_LINUX && !wsl && isPermissionDenied(infoResult)) {
                String msg = version + " installed, but user not in docker group (run: sudo usermod -aG docker $USER)";
                return new CheckResult(toolName(), CheckResult.Status.WARN, msg);
            }

            if (wsl && (isWslDockerDesktopPresent() || isMissingDockerSocket(infoResult))) {
                String distro = System.getenv("WSL_DISTRO_NAME");
                String distroHint = (distro != null && !distro.isBlank()) ? " for '" + distro + "'" : "";
                String msg = version + " installed, but Docker Desktop daemon is not reachable on WSL"
                        + " (start Docker Desktop on Windows and enable WSL Integration" + distroHint + ")";
                return new CheckResult(toolName(), CheckResult.Status.WARN, msg);
            }

            String msg = version + " installed, but daemon is not running";
            return new CheckResult(toolName(), CheckResult.Status.WARN, msg);
        }

        // Native 'docker' not found; on WSL still check Windows Docker Desktop CLI (docker.exe)
        if (wsl) {
            CheckResult wslFallback = checkWslDockerDesktop(null);
            if (wslFallback != null) {
                return wslFallback;
            }
        }

        return new CheckResult(toolName(), CheckResult.Status.WARN, "Not found (optional)");
    }

    private CheckResult checkWslDockerDesktop(String existingVersion) {
        for (String candidate : wslDockerExeCandidates()) {
            ProcessRunner.RunResult verResult = processRunner.run(candidate, "--version");
            if (verResult.exitCode() != 0 || verResult.output() == null) {
                continue;
            }
            String version = extractVersion(verResult.output());
            ProcessRunner.RunResult infoResult = processRunner.run(candidate, "info");
            if (infoResult.isSuccess()) {
                return new CheckResult(toolName(), CheckResult.Status.OK,
                        version + " detected (Docker Desktop via docker.exe on WSL)");
            }
            String effectiveVersion = existingVersion != null ? existingVersion : version;
            String distro = System.getenv("WSL_DISTRO_NAME");
            String distroHint = (distro != null && !distro.isBlank()) ? " for '" + distro + "'" : "";
            return new CheckResult(toolName(), CheckResult.Status.WARN,
                    effectiveVersion + " installed, but Docker Desktop is not running on Windows"
                            + " (start Docker Desktop and enable WSL Integration" + distroHint + ")");
        }
        return null;
    }

    /**
     * Resolves the working Docker executable for the current host.
     * Returns {@code "docker"} normally, or falls back to Docker Desktop's {@code docker.exe}
     * on WSL/WSLg when {@code docker info} fails (e.g. missing {@code /var/run/docker.sock})
     * and {@code docker.exe info} succeeds.
     */
    public static String resolveDockerCommand(ProcessRunner runner) {
        return resolveDockerCommand(runner, isWsl());
    }

    static String resolveDockerCommand(ProcessRunner runner, boolean wsl) {
        if (runner == null) {
            return "docker";
        }
        if (runner.run("docker", "info").isSuccess()) {
            return "docker";
        }
        if (wsl) {
            for (String candidate : wslDockerExeCandidatesStatic()) {
                if (runner.run(candidate, "info").isSuccess()) {
                    return candidate;
                }
            }
        }
        return "docker";
    }

    /**
     * Returns true when running inside Windows Subsystem for Linux (WSL / WSLg).
     */
    public static boolean isWsl() {
        if (!IS_LINUX) {
            return false;
        }
        if (System.getenv("WSL_DISTRO_NAME") != null || System.getenv("WSL_INTEROP") != null) {
            return true;
        }
        try {
            Path osRelease = Path.of("/proc/sys/kernel/osrelease");
            if (Files.isReadable(osRelease)) {
                String content = Files.readString(osRelease, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                return content.contains("microsoft") || content.contains("wsl");
            }
        } catch (Exception ignored) {
            // Best effort
        }
        return false;
    }

    boolean isWslEnvironment() {
        return isWsl();
    }

    boolean isWslDockerDesktopPresent() {
        return Files.exists(WSL_DOCKER_DESKTOP_DIR) || Files.exists(WSL_DOCKER_DESKTOP_EXE);
    }

    List<String> wslDockerExeCandidates() {
        return wslDockerExeCandidatesStatic();
    }

    private static List<String> wslDockerExeCandidatesStatic() {
        if (Files.isRegularFile(WSL_DOCKER_DESKTOP_EXE)) {
            return List.of("docker.exe", WSL_DOCKER_DESKTOP_EXE.toString());
        }
        return List.of("docker.exe");
    }

    private String extractVersion(String output) {
        Matcher matcher = VERSION_PATTERN.matcher(output);
        if (matcher.find()) {
            return "Version " + matcher.group(1);
        }
        return "Found";
    }

    /**
     * Check if the docker info failure is due to permission denied (socket access).
     */
    private boolean isPermissionDenied(ProcessRunner.RunResult result) {
        String output = result.output();
        if (output == null) return false;
        // stderr is merged with stdout via redirectErrorStream(true)
        return output.contains("permission denied") ||
               output.contains("Permission denied") ||
               output.contains("Got permission denied") ||
               output.contains("connect: permission denied");
    }

    private boolean isMissingDockerSocket(ProcessRunner.RunResult result) {
        String output = result.output();
        return output != null && output.contains("/var/run/docker.sock");
    }

    private boolean isDockerDesktopInstalled() {
        String programFiles = System.getenv("ProgramFiles");
        if (programFiles == null) programFiles = "C:\\Program Files";
        return Files.exists(Path.of(programFiles, "Docker", "Docker", "Docker Desktop.exe"));
    }

    @Override
    public FixSuggestion getFixSuggestion(String os) {
        return FixSuggestion.builder()
                .brewCask("docker")
                .apt("docker.io")
                .dnf("docker")
                .pacman("docker")
                .zypper("docker")
                .winget("Docker.DockerDesktop")
                .url("https://www.docker.com/products/docker-desktop")
                .build();
    }
}
