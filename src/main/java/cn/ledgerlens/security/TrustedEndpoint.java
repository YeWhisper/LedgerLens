package cn.ledgerlens.security;

import java.net.URI;

public final class TrustedEndpoint {
    private TrustedEndpoint() {
    }

    public static void requireHttps(URI uri) {
        if (!"https".equals(
            uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)
            throw new IllegalArgumentException("Expected trusted HTTPS URL");
    }
}
