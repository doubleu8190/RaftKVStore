package cn.ttplatform.wh;

import java.util.Objects;

/**
 * A client-facing endpoint used as a connection seed or a redirect target.
 */
public record ClientEndpoint(String host, int port) {

    public ClientEndpoint {
        Objects.requireNonNull(host, "host");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
    }

    public static ClientEndpoint parse(String value) {
        Objects.requireNonNull(value, "value");
        String endpoint = value.trim();
        int separator = endpoint.lastIndexOf(':');
        if (separator <= 0 || separator == endpoint.length() - 1) {
            throw new IllegalArgumentException(
                "Invalid endpoint '" + value + "', expected host:port");
        }
        return new ClientEndpoint(endpoint.substring(0, separator),
            Integer.parseInt(endpoint.substring(separator + 1)));
    }

    @Override
    public String toString() {
        return host + ":" + port;
    }
}
