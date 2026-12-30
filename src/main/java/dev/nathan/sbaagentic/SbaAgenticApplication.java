package dev.nathan.sbaagentic;

import dev.nathan.sbaagentic.platform.CliCommands;
import dev.nathan.sbaagentic.recording.SqliteServerStartup;
import dev.nathan.sbaagentic.recording.ToolOutputMaintenance;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class SbaAgenticApplication {

    /** Injectable server clock: grammar time tokens resolve against it, and tests can fix it. */
    @Bean
    public Clock clock() {
        return Clock.systemDefaultZone();
    }

    public static void main(String[] args) {
        String help = CliCommands.helpFor(args);
        if (help != null) {
            System.out.print(help);

            return;
        }
        if (args.length > 0 && ToolOutputMaintenance.COMMAND.equals(args[0])) {
            // Offline maintenance: never starts the application or opens the configured database.
            int exit = ToolOutputMaintenance.run(args, System.out, System.err);
            if (exit != 0) {
                System.exit(exit);
            }

            return;
        }
        if (args.length > 0 && "init".equals(args[0])) {
            System.out.println(CliCommands.initReport(args));

            return;
        }
        // Unknown/retired commands must never accidentally start an API server or open a database.
        if (args.length > 0 && !args[0].startsWith("--") && !CliCommands.isCommand(args[0])) {
            throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
        Map<String, Object> defaults = new HashMap<>();
        // Spring would also read application.yml from whatever directory the command runs in. As a
        // default, this gives way to a location the user sets, and additional locations still load.
        defaults.put("spring.config.location", "classpath:/");
        SpringApplication application = new SpringApplication(SbaAgenticApplication.class);
        boolean cli = args.length > 0 && CliCommands.isCommand(args[0]);
        if (cli) {
            application.setWebApplicationType(WebApplicationType.NONE);
            defaults.put("spring.main.banner-mode", "off");
            defaults.put("logging.level.root", "ERROR");
        }
        var startup = new SqliteServerStartup(cli);
        application.addListeners(startup);
        application.setDefaultProperties(defaults);
        var context = application.run(args);
        startup.ready();
        if (cli) {
            context.close();
        }
    }
}
