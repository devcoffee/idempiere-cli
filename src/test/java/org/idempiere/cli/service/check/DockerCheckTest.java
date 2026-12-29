package org.idempiere.cli.service.check;

import org.idempiere.cli.service.ProcessRunner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DockerCheckTest {

    @Test
    void testCheckDetectsRunningNativeDocker() {
        DockerCheck check = new TestableDockerCheck(false, false, List.of("docker.exe"));
        check.processRunner = new ProcessRunner() {
            @Override
            public RunResult run(String... command) {
                if ("docker".equals(command[0]) && "--version".equals(command[1])) {
                    return new RunResult(0, "Docker version 29.9.3, build 5457199");
                }
                if ("docker".equals(command[0]) && "info".equals(command[1])) {
                    return new RunResult(0, "Server Version: 29.9.3");
                }
                return new RunResult(1, "unexpected");
            }
        };

        CheckResult result = check.check();
        assertEquals(CheckResult.Status.OK, result.status());
        assertEquals("Version 29.9.3 detected, daemon running", result.message());
    }

    @Test
    void testCheckFallsBackToDockerExeOnWslWhenUnixSocketMissing() {
        DockerCheck check = new TestableDockerCheck(true, true, List.of("docker.exe"));
        check.processRunner = new ProcessRunner() {
            @Override
            public RunResult run(String... command) {
                if ("docker".equals(command[0]) && "--version".equals(command[1])) {
                    return new RunResult(0, "Docker version 29.9.3, build 5457199");
                }
                if ("docker".equals(command[0]) && "info".equals(command[1])) {
                    return new RunResult(1, "dial unix /var/run/docker.sock: connect: no such file or directory");
                }
                if ("docker.exe".equals(command[0]) && "--version".equals(command[1])) {
                    return new RunResult(0, "Docker version 29.9.3, build 5457199");
                }
                if ("docker.exe".equals(command[0]) && "info".equals(command[1])) {
                    return new RunResult(0, "Server Version: 29.9.3");
                }
                return new RunResult(1, "failed");
            }
        };

        CheckResult result = check.check();
        assertEquals(CheckResult.Status.OK, result.status());
        assertTrue(result.message().contains("Version 29.9.3"));
        assertTrue(result.message().contains("Docker Desktop via docker.exe on WSL"));
        assertEquals("docker.exe", DockerCheck.resolveDockerCommand(check.processRunner, true));
    }

    @Test
    void testCheckWarnsWithWslDockerDesktopGuidanceWhenDaemonStopped() {
        DockerCheck check = new TestableDockerCheck(true, true, List.of("docker.exe"));
        check.processRunner = new ProcessRunner() {
            @Override
            public RunResult run(String... command) {
                if ("--version".equals(command[1])) {
                    return new RunResult(0, "Docker version 29.9.3, build 5457199");
                }
                return new RunResult(1, "error during connect: cannot find file");
            }
        };

        CheckResult result = check.check();
        assertEquals(CheckResult.Status.WARN, result.status());
        assertTrue(result.message().contains("Docker Desktop"));
        assertTrue(result.message().contains("WSL Integration"));
    }

    private static class TestableDockerCheck extends DockerCheck {
        private final boolean wsl;
        private final boolean wslDockerPresent;
        private final List<String> candidates;

        TestableDockerCheck(boolean wsl, boolean wslDockerPresent, List<String> candidates) {
            this.wsl = wsl;
            this.wslDockerPresent = wslDockerPresent;
            this.candidates = candidates;
        }

        @Override
        boolean isWslEnvironment() {
            return wsl;
        }

        @Override
        boolean isWslDockerDesktopPresent() {
            return wslDockerPresent;
        }

        @Override
        List<String> wslDockerExeCandidates() {
            return candidates;
        }
    }
}
