package dev.shipyard.dns;

/** A DNS provider could not be reached or refused an operation. Messages never contain credentials. */
public class DnsProviderException extends RuntimeException {
    public DnsProviderException(String message) {
        super(message);
    }

    public DnsProviderException(String message, Throwable cause) {
        super(message, cause);
    }
}
