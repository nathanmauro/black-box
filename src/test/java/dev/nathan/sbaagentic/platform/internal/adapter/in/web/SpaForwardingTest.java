package dev.nathan.sbaagentic.platform.internal.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.nathan.sbaagentic.platform.internal.adapter.in.web.security.WebSecurityConfiguration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The SPA client routes forward to {@code index.html} so deep links / hard refreshes resolve.
 */
@WebMvcTest(controllers = SpaForwardingController.class)
@Import(WebSecurityConfiguration.class)
@DisplayName("Open browser deep links without taking over API routes")
class SpaForwardingTest {

    @Autowired
    MockMvc mvc;

    @ParameterizedTest(name = "{0} opens the application")
    @ValueSource(strings = {"/sessions/abc-123", "/search", "/stream", "/ideas", "/board", "/broadcasts", "/companion"})
    void browserDeepLinksForwardToIndex(String route) throws Exception {
        mvc.perform(get(route)).andExpect(status().isOk()).andExpect(forwardedUrl("/index.html"));
    }

    @ParameterizedTest(name = "{0} is never forwarded to the application")
    @ValueSource(strings = {"/api/stream", "/api/tasks", "/api/ideas", "/api/companion"})
    void apiRoutesAreNeverForwardedToIndex(String route) throws Exception {
        mvc.perform(get(route)).andExpect(status().isNotFound());
    }

    @Test
    void onlyVersionedBuildAssetsAreImmutable() throws Exception {
        String index = new ClassPathResource("static/index.html").getContentAsString(StandardCharsets.UTF_8);
        var asset = Pattern.compile("src=\"(/assets/[^\"]+\\.js)\"").matcher(index);
        assertThat(asset.find()).isTrue();

        mvc.perform(get(asset.group(1)))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "max-age=31536000, private, immutable"));
        for (String path : List.of("/index.html", "/manifest.webmanifest", "/favicon.svg")) {
            mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        }
        mvc.perform(get("/assets/missing.js"))
                .andExpect(status().isNotFound())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, not(containsString("immutable"))));
    }

    @Test
    @DisplayName("Retired task-board subroutes never reach the coordination board")
    void retiredTaskBoardRoutesAreNotForwarded() throws Exception {
        mvc.perform(get("/board/tasks")).andExpect(status().isNotFound());
    }
}
