package org.idempiere.cli.commands;

import jakarta.inject.Inject;
import org.idempiere.cli.model.DevConfig;
import org.idempiere.cli.service.DevConfigService;
import org.idempiere.cli.service.OsgiConsoleClient;
import org.idempiere.cli.util.ExitCodes;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Sends a command to a running Equinox OSGi Gogo console over telnet without manual telnet negotiation.
 */
@Command(
        name = "osgi",
        description = "Execute a command on the running Equinox OSGi console (e.g. ss, diag, scr:list)",
        mixinStandardHelpOptions = true
)
public class OsgiCommand implements Callable<Integer> {

    @Parameters(arity = "1..*", description = "OSGi Gogo command tokens (e.g. ss, diag 390, scr:list)")
    List<String> commandTokens;

    @Option(names = {"-c", "--config"}, description = "Path to idempiere.dev.yaml (default: auto-discover)")
    Path configPath;

    @Option(names = {"--host"}, description = "OSGi console host (overrides config)")
    String host;

    @Option(names = {"--port"}, description = "OSGi console port (overrides config)")
    Integer port;

    @Inject
    DevConfigService devConfigService;

    @Inject
    OsgiConsoleClient osgiConsoleClient;

    @Override
    public Integer call() {
        try {
            DevConfig config = null;
            Optional<Path> found = devConfigService.findConfigFile(configPath, Path.of("."));
            if (found.isPresent()) {
                config = devConfigService.load(found.get());
            }

            String effectiveHost = host != null
                    ? host
                    : (config != null ? config.getRuntime().getOsgiConsoleHost() : "localhost");
            int effectivePort = port != null
                    ? port
                    : (config != null ? config.getRuntime().getOsgiConsolePort() : 12612);

            if (!osgiConsoleClient.isReachable(effectiveHost, effectivePort)) {
                System.err.println("Error: OSGi console not reachable at " + effectiveHost + ":" + effectivePort);
                return ExitCodes.IO_ERROR;
            }

            String command = String.join(" ", commandTokens);
            String output = osgiConsoleClient.execute(effectiveHost, effectivePort, command);
            if (!output.isBlank()) {
                System.out.println(output);
            }
            return ExitCodes.SUCCESS;
        } catch (Exception e) {
            System.err.println("Error executing OSGi command: " + e.getMessage());
            return ExitCodes.IO_ERROR;
        }
    }
}
