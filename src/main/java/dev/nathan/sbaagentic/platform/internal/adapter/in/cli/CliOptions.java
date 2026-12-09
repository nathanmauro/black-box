package dev.nathan.sbaagentic.platform.internal.adapter.in.cli;

import java.util.List;
import org.springframework.boot.ApplicationArguments;

final class CliOptions {
    private CliOptions() {}

    static boolean flag(ApplicationArguments args, String name) {
        List<String> values = args.getOptionValues(name);
        if (values == null) {

            return false;
        }
        if (values.isEmpty()) {

            return true;
        }

        return Boolean.parseBoolean(values.getFirst());
    }

    static String option(ApplicationArguments args, String name, String defaultValue) {
        List<String> values = args.getOptionValues(name);
        if (values == null || values.isEmpty()) {

            return defaultValue;
        }

        return values.getFirst();
    }
}
