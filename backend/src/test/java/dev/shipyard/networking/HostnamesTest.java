package dev.shipyard.networking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.shipyard.common.BadRequestException;
import org.junit.jupiter.api.Test;

class HostnamesTest {
    @Test
    void generatesSlugServerDomain() {
        assertThat(Hostnames.generate("grafana", "saturn", "home.arpa")).isEqualTo("grafana.saturn.home.arpa");
        assertThat(Hostnames.generate("my-application", "saturn", "home.arpa")).isEqualTo("my-application.saturn.home.arpa");
        assertThat(Hostnames.generate("My_App", "saturn", "home.arpa")).isEqualTo("my-app.saturn.home.arpa");
        // A reserved first label never ends up as an application hostname.
        assertThat(Hostnames.generate("shipyard", "saturn", "home.arpa")).isEqualTo("shipyard-app.saturn.home.arpa");
    }

    @Test
    void validatesServerHostnames() {
        assertThat(Hostnames.serverHostname("saturn")).isEqualTo("saturn");
        assertThatThrownBy(() -> Hostnames.serverHostname("Saturn")).isInstanceOf(BadRequestException.class).hasMessageContaining("lowercase");
        assertThatThrownBy(() -> Hostnames.serverHostname("my server")).hasMessageContaining("spaces");
        assertThatThrownBy(() -> Hostnames.serverHostname("my_server")).hasMessageContaining("underscores");
        assertThatThrownBy(() -> Hostnames.serverHostname("saturn.home.arpa")).hasMessageContaining("single name");
        assertThatThrownBy(() -> Hostnames.serverHostname("a".repeat(64))).hasMessageContaining("63");
        assertThatThrownBy(() -> Hostnames.serverHostname("-saturn")).isInstanceOf(BadRequestException.class);
    }

    @Test
    void sanitizesOperatingSystemHostnames() {
        assertThat(Hostnames.sanitize("SATURN")).isEqualTo("saturn");
        assertThat(Hostnames.sanitize("saturn.lan")).isEqualTo("saturn");
        assertThat(Hostnames.sanitize("my_box")).isEqualTo("my-box");
        assertThat(Hostnames.sanitize("___")).isNull();
    }

    @Test
    void refusesDotLocalAsDnsDomain() {
        assertThat(Hostnames.domain("home.arpa")).isEqualTo("home.arpa");
        assertThat(Hostnames.domain("lan.example.com.")).isEqualTo("lan.example.com");
        assertThatThrownBy(() -> Hostnames.domain("local")).hasMessageContaining("mDNS");
        assertThatThrownBy(() -> Hostnames.domain("home.local")).hasMessageContaining("mDNS");
        assertThatThrownBy(() -> Hostnames.domain("Home.Arpa")).hasMessageContaining("lowercase");
    }

    @Test
    void validatesApplicationHostnames() {
        assertThat(Hostnames.applicationHostname("media.home.arpa")).isEqualTo("media.home.arpa");
        assertThatThrownBy(() -> Hostnames.applicationHostname("grafana.saturn.local")).hasMessageContaining("mDNS");
        assertThatThrownBy(() -> Hostnames.applicationHostname("grafana")).hasMessageContaining("full name");
        assertThatThrownBy(() -> Hostnames.applicationHostname("www.saturn.home.arpa")).hasMessageContaining("reserved");
        assertThatThrownBy(() -> Hostnames.applicationHostname("bad_name.home.arpa")).hasMessageContaining("underscores");
        assertThatThrownBy(() -> Hostnames.applicationHostname("Media.home.arpa")).hasMessageContaining("lowercase");
        assertThatThrownBy(() -> Hostnames.applicationHostname("a b.home.arpa")).hasMessageContaining("spaces");
    }
}
