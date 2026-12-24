package dev.nathan.sbaagentic.platform.internal.adapter.in.web.security;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The host names this server answers to: this machine's own, plus the ones in SBA_ALLOWED_HOSTS. */
final class AllowedHosts {
    static final String SETTING = "SBA_ALLOWED_HOSTS";

    private static final Pattern LOOPBACK = Pattern.compile("localhost|127(?:\\.\\d{1,3}){3}|\\[::1]");
    private static final Pattern ENTRY = Pattern.compile("(?:[a-z0-9._-]+|\\[[0-9a-f:.]+])(?::\\d{1,5})?");
    private static final Pattern WEB_ORIGIN = Pattern.compile("https?://([^/?#]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PORT = Pattern.compile(":\\d*$");

    private final Set<String> configured;

    AllowedHosts(String setting) {
        configured = Stream.of((setting == null ? "" : setting).split(","))
                .map(entry -> entry.strip().toLowerCase(Locale.ROOT))
                .filter(entry -> !entry.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        for (String entry : configured) {
            if (!ENTRY.matcher(entry).matches()) {
                throw new IllegalStateException(SETTING + " takes host names separated by commas, each with an optional"
                        + " port and without a scheme, path or wildcard");
            }
        }
    }

    boolean allowsHost(String host) {
        String authority = host.strip().toLowerCase(Locale.ROOT);

        return LOOPBACK.matcher(withoutPort(authority)).matches() || isConfigured(authority);
    }

    /** A page may call the server that served it, or be served from a configured host name. */
    boolean allowsOrigin(String origin, String host) {
        Matcher page = WEB_ORIGIN.matcher(origin.strip());
        if (!page.matches()) {
            return false;
        }
        String authority = page.group(1);

        return authority.equalsIgnoreCase(host.strip()) || isConfigured(authority.toLowerCase(Locale.ROOT));
    }

    private boolean isConfigured(String authority) {
        return configured.contains(authority) || configured.contains(withoutPort(authority));
    }

    private static String withoutPort(String authority) {
        return PORT.matcher(authority).replaceFirst("");
    }
}
