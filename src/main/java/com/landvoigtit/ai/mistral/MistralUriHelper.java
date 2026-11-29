package com.landvoigtit.ai.mistral;

import java.net.URI;

/**
 * Helper for resolving Mistral HTTP and WebSocket endpoints from configured base URLs.
 */
public final class MistralUriHelper {

    public record Endpoint(String host, int port, String uri, boolean ssl) {}

    private MistralUriHelper() {}

    public static Endpoint resolve(final String baseUrl, final String pathAndQuery) {
        final String normalizedBase = baseUrl.endsWith("/")
                ? baseUrl.substring(0, baseUrl.length() - 1)
                : baseUrl;
        final String normalizedPath = pathAndQuery.startsWith("/")
                ? pathAndQuery
                : "/" + pathAndQuery;

        final URI uri = URI.create(normalizedBase + normalizedPath);
        final String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "https";
        final boolean ssl = "https".equals(scheme) || "wss".equals(scheme) || uri.getPort() == 443;
        final int port = (uri.getPort() != -1) ? uri.getPort() : (ssl ? 443 : 80);
        final String rawUri = (uri.getRawPath() != null ? uri.getRawPath() : "/")
                + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");

        return new Endpoint(uri.getHost(), port, rawUri, ssl);
    }
}
