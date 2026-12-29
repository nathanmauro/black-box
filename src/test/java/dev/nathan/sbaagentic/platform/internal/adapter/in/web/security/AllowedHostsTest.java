package dev.nathan.sbaagentic.platform.internal.adapter.in.web.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AllowedHostsTest {
    private final AllowedHosts standard = new AllowedHosts("");

    @ParameterizedTest
    @ValueSource(
            strings = {
                "localhost",
                "localhost:8766",
                "LOCALHOST:8766",
                "127.0.0.1:8766",
                "127.0.0.2",
                "[::1]:8766",
                "[0:0:0:0:0:0:0:1]:9888"
            })
    void thisMachineIsAlwaysAllowed(String host) {
        assertThat(standard.allowsHost(host)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "box.example",
                "box.example:8766",
                "localhost.box.example",
                "127.0.0.1.box.example",
                "127.255.0.256",
                "127.0.0.01",
                "shop.localhost",
                "[::1].invalid",
                "127.2"
            })
    void anyOtherNameIsRefusedUnlessConfigured(String host) {
        assertThat(standard.allowsHost(host)).isFalse();
    }

    @Test
    void aConfiguredNameCoversEveryPortUnlessItNamesOne() {
        var hosts = new AllowedHosts(" Box.example , other.example:8443 ");

        assertThat(hosts.allowsHost("box.example")).isTrue();
        assertThat(hosts.allowsHost("box.example:8766")).isTrue();
        assertThat(hosts.allowsHost("other.example:8443")).isTrue();
        assertThat(hosts.allowsHost("other.example:9000")).isFalse();
        assertThat(hosts.allowsHost("sub.box.example")).isFalse();
    }

    @Test
    void anOriginMustBeTheAddressedServerOrAConfiguredName() {
        assertThat(standard.allowsOrigin("http://localhost:8766", "localhost:8766"))
                .isTrue();
        assertThat(standard.allowsOrigin("http://[::1]:8766", "[::1]:8766")).isTrue();
        assertThat(standard.allowsOrigin("http://localhost:3000", "localhost:8766"))
                .isFalse();
        assertThat(standard.allowsOrigin("https://box.example", "localhost:8766"))
                .isFalse();
        assertThat(standard.allowsOrigin("null", "localhost:8766")).isFalse();
        assertThat(standard.allowsOrigin("app://localhost:8766", "localhost:8766"))
                .isFalse();
        assertThat(standard.allowsOrigin("", "localhost:8766")).isFalse();
        assertThat(standard.allowsOrigin("http://not a host", "localhost:8766")).isFalse();

        // A proxy may pass the page's origin on and address the server by its loopback name.
        assertThat(new AllowedHosts("box.example").allowsOrigin("https://box.example", "localhost:8766"))
                .isTrue();
    }

    @Test
    void anEntryWithAPortKeepsOutTheOtherAppsOfThatName() {
        var hosts = new AllowedHosts("box.example:8766");

        assertThat(hosts.allowsOrigin("https://box.example:8766", "box.example:8766"))
                .isTrue();
        assertThat(hosts.allowsOrigin("https://box.example:9000", "box.example:8766"))
                .isFalse();
        assertThat(hosts.allowsOrigin("https://box.example", "box.example:8766"))
                .isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://box.example", "*", "*.box.example", "box.example/path", "box example"})
    void aSettingThatIsNotAHostNameStopsTheStart(String setting) {
        assertThatThrownBy(() -> new AllowedHosts(setting))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SBA_ALLOWED_HOSTS");
    }
}
