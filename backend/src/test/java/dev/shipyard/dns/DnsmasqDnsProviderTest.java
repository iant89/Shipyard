package dev.shipyard.dns;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DnsmasqDnsProviderTest {
    @TempDir Path dir;

    @Test
    void writesOnlyInsideItsBlockAndKeepsEveryOtherLine() throws Exception {
        Path file = dir.resolve("hosts");
        Files.writeString(file, "# my hosts\n10.0.0.50 printer.home.arpa\n");
        DnsmasqDnsProvider p = new DnsmasqDnsProvider(file);

        p.createRecord(new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.10", 300));
        p.updateRecord(new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.10", 300),
                new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.20", 300));

        String content = Files.readString(file);
        assertThat(content).startsWith("# my hosts\n10.0.0.50 printer.home.arpa\n# BEGIN shipyard")
                .contains("10.251.2.20 grafana.saturn.home.arpa").doesNotContain("10.251.2.10");
        assertThat(p.listRecords()).contains(new DnsProvider.Record("printer.home.arpa", "A", "10.0.0.50", 0));

        // Deleting a name Shipyard does not own does nothing.
        p.deleteRecord(new DnsProvider.Record("printer.home.arpa", "A", "10.0.0.50", 0));
        p.deleteRecord(new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.20", 0));
        assertThat(Files.readString(file)).contains("10.0.0.50 printer.home.arpa").doesNotContain("grafana");
        assertThat(p.testConnection().ok()).isTrue();
    }
}
