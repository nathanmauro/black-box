package dev.nathan.sbaagentic.platform.internal.adapter.in.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Without authentication, answers only requests addressed to this machine or to a configured host
 * name. A request that carries an Origin must also come from a page of this server. Agents, hooks
 * and command-line clients send no Origin.
 */
final class LocalRequestFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(LocalRequestFilter.class);
    private static final int MAX_WARNINGS = 20;
    private static final int MAX_LOGGED_CHARS = 120;
    private static final String ADD_NAME =
            "If it is yours, add its host name to " + AllowedHosts.SETTING + " and restart.";
    private static final String FETCH_SITE = "Sec-Fetch-Site";
    private static final String CROSS_SITE = "cross-site";

    private final AllowedHosts hosts;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    LocalRequestFilter(AllowedHosts hosts) {
        this.hosts = hosts;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // The header itself: a proxy-aware container may answer getServerName from forwarded headers.
        // Only an HTTP/1.0 program can leave it out; the container refuses HTTP/1.1 without it.
        String header = request.getHeader(HttpHeaders.HOST);
        String host = header == null ? request.getServerName() : header;
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (!hosts.allowsHost(host)) {
            refuse(response, "host_not_allowed", "Host", host, ADD_NAME);

            return;
        }
        if (origin != null && !hosts.allowsOrigin(origin, host)) {
            refuse(response, "origin_not_allowed", "Origin", origin, ADD_NAME);

            return;
        }
        if (origin == null && isEmbeddedByAnotherSite(request)) {
            refuse(response, "cross_site_not_allowed", FETCH_SITE, CROSS_SITE, "Open the page itself instead.");

            return;
        }
        chain.doFilter(request, response);
    }

    // A browser sends no Origin when another site's page loads an image or a script from here, but it
    // says so in Sec-Fetch-Site. Following a link from there is a GET navigation, and is answered.
    private static boolean isEmbeddedByAnotherSite(HttpServletRequest request) {
        boolean followsLink =
                "GET".equals(request.getMethod()) && "navigate".equalsIgnoreCase(request.getHeader("Sec-Fetch-Mode"));

        return CROSS_SITE.equalsIgnoreCase(request.getHeader(FETCH_SITE)) && !followsLink;
    }

    private void refuse(HttpServletResponse response, String type, String header, String value, String advice)
            throws IOException {
        String shown = printable(value);
        // Once per value, and only so many values: a client that keeps retrying must not fill the log.
        if (warned.size() < MAX_WARNINGS && warned.add(header + shown)) {
            log.warn("Refused a request whose {} is '{}'. {}", header, shown, advice);
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.getWriter()
                .write("{\"error\":{\"status\":403,\"type\":\"" + type + "\",\"message\":\"This server does not answer"
                        + " requests with this " + header + ". " + advice + "\"}}");
    }

    private static String printable(String value) {
        String clean = value.replaceAll("[^\\x20-\\x7e]", "?");

        return clean.length() <= MAX_LOGGED_CHARS ? clean : clean.substring(0, MAX_LOGGED_CHARS) + "...";
    }
}
