package dev.shipyard.dns;

/** Resolves the DNS provider the networking settings select. Tests replace this bean to supply a mock provider. */
public interface DnsProviders {
    /** The provider currently configured. */
    DnsProvider current();

    /** A provider by name (to clean up records left in a previously configured provider); null if it cannot be built. */
    DnsProvider forName(String name);
}
