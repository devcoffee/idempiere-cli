package org.idempiere.cli;

/**
 * Main entry point for the iDempiere CLI.
 * Registers all available subcommands for plugin development tasks.
 */
import io.quarkus.picocli.runtime.annotations.TopCommand;
import org.idempiere.cli.commands.AddCommand;
import org.idempiere.cli.commands.ConfigCommand;
import org.idempiere.cli.commands.DbCommand;
import org.idempiere.cli.commands.DeployCommand;
import org.idempiere.cli.commands.DepsCommand;
import org.idempiere.cli.commands.DevCommand;
import org.idempiere.cli.commands.DistCommand;
import org.idempiere.cli.commands.DoctorCommand;
import org.idempiere.cli.commands.GenerateCompletionCommand;
import org.idempiere.cli.commands.IdeCommand;
import org.idempiere.cli.commands.ImportWorkspaceCommand;
import org.idempiere.cli.commands.InfoCommand;
import org.idempiere.cli.commands.InitCommand;
import org.idempiere.cli.commands.McpCommand;
import org.idempiere.cli.commands.MigrateCommand;
import org.idempiere.cli.commands.OsgiCommand;
import org.idempiere.cli.commands.PackCommand;
import org.idempiere.cli.commands.ReloadCommand;
import org.idempiere.cli.commands.RestCommand;
import org.idempiere.cli.commands.SetupDevEnvCommand;
import org.idempiere.cli.commands.SkillsCommand;
import org.idempiere.cli.commands.TestCommand;
import org.idempiere.cli.commands.UpgradeCommand;
import org.idempiere.cli.commands.ValidateCommand;
import picocli.CommandLine.Command;

@TopCommand
@Command(
        name = "idempiere-cli",
        description = "A Developer CLI for iDempiere plugin development",
        mixinStandardHelpOptions = true,
        versionProvider = VersionProvider.class,
        subcommands = {
                DoctorCommand.class,
                SetupDevEnvCommand.class,
                InitCommand.class,
                AddCommand.class,
                InfoCommand.class,
                ValidateCommand.class,
                DeployCommand.class,
                DevCommand.class,
                ReloadCommand.class,
                OsgiCommand.class,
                IdeCommand.class,
                TestCommand.class,
                RestCommand.class,
                McpCommand.class,
                DbCommand.class,
                PackCommand.class,
                MigrateCommand.class,
                DepsCommand.class,
                DistCommand.class,
                ConfigCommand.class,
                ImportWorkspaceCommand.class,
                SkillsCommand.class,
                GenerateCompletionCommand.class,
                UpgradeCommand.class
        }
)
public class IdempiereCli {
}
