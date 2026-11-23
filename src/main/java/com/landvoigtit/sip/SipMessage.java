package com.landvoigtit.sip;

import java.util.*;

/**
 * Representation of an RFC 3261 SIP Request or Response message.
 */
public class SipMessage {

    private boolean isRequest;
    private String method;
    private String uri;
    private int statusCode;
    private String reasonPhrase;

    private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private String body = "";

    public SipMessage() {}

    public boolean isRequest() { return isRequest; }
    public void setRequest(final boolean request) { isRequest = request; }

    public String getMethod() { return method; }
    public void setMethod(final String method) { this.method = method; }

    public String getUri() { return uri; }
    public void setUri(final String uri) { this.uri = uri; }

    public int getStatusCode() { return statusCode; }
    public void setStatusCode(final int statusCode) { this.statusCode = statusCode; }

    public String getReasonPhrase() { return reasonPhrase; }
    public void setReasonPhrase(final String reasonPhrase) { this.reasonPhrase = reasonPhrase; }

    public void addHeader(final String name, final String value) {
        headers.computeIfAbsent(name.trim(), k -> new ArrayList<>()).add(value.trim());
    }

    public void setHeader(final String name, final String value) {
        final List<String> list = new ArrayList<>();
        list.add(value.trim());
        headers.put(name.trim(), list);
    }

    public String getHeader(final String name) {
        final List<String> values = headers.get(name);
        return (values != null && !values.isEmpty()) ? values.getFirst() : null;
    }

    public List<String> getHeaders(final String name) {
        return headers.getOrDefault(name, Collections.emptyList());
    }

    public Map<String, List<String>> getAllHeaders() {
        return headers;
    }

    public String getBody() { return body; }
    public void setBody(final String body) { this.body = (body != null) ? body : ""; }

    // Convenience accessors for common SIP headers
    public String getCallId() {
        final String val = getHeader("Call-ID");
        return (val != null) ? val : getHeader("i");
    }

    public String getFrom() {
        final String val = getHeader("From");
        return (val != null) ? val : getHeader("f");
    }

    public String getTo() {
        final String val = getHeader("To");
        return (val != null) ? val : getHeader("t");
    }

    public String getVia() {
        final String val = getHeader("Via");
        return (val != null) ? val : getHeader("v");
    }

    public List<String> getAllVia() {
        List<String> via = getHeaders("Via");
        if (via.isEmpty()) {
            via = getHeaders("v");
        }
        return via;
    }

    public String getCSeq() {
        return getHeader("CSeq");
    }

    public String getContact() {
        final String val = getHeader("Contact");
        return (val != null) ? val : getHeader("m");
    }

    public String getContentType() {
        final String val = getHeader("Content-Type");
        return (val != null) ? val : getHeader("c");
    }

    /**
     * Extracts tag parameter from a header value (e.g., From or To header).
     */
    public static String extractTag(final String headerValue) {
        if (headerValue == null) return null;
        for (final String part : headerValue.split(";")) {
            final String trimmed = part.trim();
            if (trimmed.toLowerCase().startsWith("tag=")) {
                return trimmed.substring(4).trim();
            }
        }
        return null;
    }

    /**
     * Serializes this SIP message into standard RFC 3261 text.
     */
    public String toSipString() {
        final StringBuilder sb = new StringBuilder();
        if (isRequest) {
            sb.append(method).append(" ").append(uri).append(" SIP/2.0\r\n");
        } else {
            sb.append("SIP/2.0 ").append(statusCode).append(" ").append(reasonPhrase).append("\r\n");
        }

        final byte[] bodyBytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // Ensure Content-Length is updated
        setHeader("Content-Length", String.valueOf(bodyBytes.length));

        for (final Map.Entry<String, List<String>> entry : headers.entrySet()) {
            for (final String val : entry.getValue()) {
                sb.append(entry.getKey()).append(": ").append(val).append("\r\n");
            }
        }
        sb.append("\r\n");
        sb.append(body);
        return sb.toString();
    }
}
