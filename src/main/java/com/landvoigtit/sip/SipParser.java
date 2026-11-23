package com.landvoigtit.sip;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Parser for RFC 3261 SIP messages and builder for responses.
 */
public final class SipParser {

    private SipParser() {}

    /**
     * Parse raw SIP byte buffer into a SipMessage object.
     */
    public static SipMessage parse(final byte[] data, final int offset, final int length) {
        final String text = new String(data, offset, length, StandardCharsets.UTF_8);
        return parse(text);
    }

    public static SipMessage parse(final String text) {
        final SipMessage msg = new SipMessage();

        final int bodyIndex = text.indexOf("\r\n\r\n");
        final String headerSection;
        if (bodyIndex != -1) {
            headerSection = text.substring(0, bodyIndex);
            msg.setBody(text.substring(bodyIndex + 4));
        } else {
            final int altBodyIndex = text.indexOf("\n\n");
            if (altBodyIndex != -1) {
                headerSection = text.substring(0, altBodyIndex);
                msg.setBody(text.substring(altBodyIndex + 2));
            } else {
                headerSection = text;
                msg.setBody("");
            }
        }

        final String[] lines = headerSection.split("\r?\n");
        if (lines.length == 0) {
            throw new IllegalArgumentException("Empty SIP message");
        }

        // Start line
        final String startLine = lines[0].trim();
        if (startLine.startsWith("SIP/2.0 ")) {
            msg.setRequest(false);
            final String[] parts = startLine.split(" ", 3);
            if (parts.length >= 2) {
                msg.setStatusCode(Integer.parseInt(parts[1]));
                msg.setReasonPhrase(parts.length > 2 ? parts[2] : "");
            }
        } else {
            msg.setRequest(true);
            final String[] parts = startLine.split(" ", 3);
            if (parts.length >= 2) {
                msg.setMethod(parts[0].toUpperCase());
                msg.setUri(parts[1]);
            }
        }

        // Headers
        String currentHeaderName = null;
        StringBuilder currentHeaderValue = null;

        for (int i = 1; i < lines.length; i++) {
            final String line = lines[i];
            if (line.isEmpty()) continue;

            // Handle header continuation (LWS)
            if ((line.startsWith(" ") || line.startsWith("\t")) && currentHeaderName != null) {
                currentHeaderValue.append(" ").append(line.trim());
            } else {
                if (currentHeaderName != null) {
                    msg.addHeader(currentHeaderName, currentHeaderValue.toString());
                }
                final int colonIdx = line.indexOf(':');
                if (colonIdx > 0) {
                    currentHeaderName = line.substring(0, colonIdx).trim();
                    currentHeaderValue = new StringBuilder(line.substring(colonIdx + 1).trim());
                } else {
                    currentHeaderName = null;
                }
            }
        }
        if (currentHeaderName != null) {
            msg.addHeader(currentHeaderName, currentHeaderValue.toString());
        }

        return msg;
    }

    /**
     * Builds a standard SIP response for a given request.
     */
    public static SipMessage createResponse(
            final SipMessage request,
            final int statusCode,
            final String reasonPhrase,
            final String toTag) {
        final SipMessage response = new SipMessage();
        response.setRequest(false);
        response.setStatusCode(statusCode);
        response.setReasonPhrase(reasonPhrase);

        // Copy all Via headers in original order
        final List<String> vias = request.getAllVia();
        for (final String via : vias) {
            response.addHeader("Via", via);
        }

        // Copy From header
        if (request.getFrom() != null) {
            response.setHeader("From", request.getFrom());
        }

        // Copy To header and append tag if needed
        String toHeader = request.getTo();
        if (toHeader != null) {
            if (toTag != null && !toTag.isEmpty() && !toHeader.contains("tag=")) {
                toHeader += ";tag=" + toTag;
            }
            response.setHeader("To", toHeader);
        }

        // Copy Call-ID and CSeq
        if (request.getCallId() != null) {
            response.setHeader("Call-ID", request.getCallId());
        }
        if (request.getCSeq() != null) {
            response.setHeader("CSeq", request.getCSeq());
        }

        // Standard User-Agent and Server headers
        response.setHeader("Server", "Quarkus-Voice-Gateway/1.0");

        return response;
    }
}
