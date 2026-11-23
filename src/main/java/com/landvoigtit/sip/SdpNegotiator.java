package com.landvoigtit.sip;

import java.util.*;

/**
 * Parses SDP offers from Grandstream ATAs and negotiates G.711 PCMA (PT 8) / PCMU (PT 0).
 * Produces RFC 4566 compliant SDP answers.
 */
public final class SdpNegotiator {

    public record SdpOffer(
            String remoteRtpHost,
            int remoteRtpPort,
            List<Integer> offeredPayloadTypes,
            Map<Integer, String> rtpMaps
    ) {
        public boolean supportsPayloadType(int pt) {
            return offeredPayloadTypes.contains(pt);
        }
    }

    private SdpNegotiator() {}

    /**
     * Parses an SDP body from an INVITE request.
     */
    public static SdpOffer parseOffer(final String sdpBody) {
        if (sdpBody == null || sdpBody.isEmpty()) {
            return new SdpOffer("0.0.0.0", 0, Collections.emptyList(), Collections.emptyMap());
        }

        String remoteHost = "0.0.0.0";
        int remotePort = 0;
        final List<Integer> payloadTypes = new ArrayList<>();
        final Map<Integer, String> rtpMaps = new HashMap<>();

        final String[] lines = sdpBody.split("\r?\n");
        for (final String line : lines) {
            final String trimmed = line.trim();
            if (trimmed.startsWith("c=")) {
                // c=IN IP4 192.168.1.100
                final String[] parts = trimmed.substring(2).trim().split("\\s+");
                if (parts.length >= 3) {
                    remoteHost = parts[2];
                }
            } else if (trimmed.startsWith("m=audio ")) {
                // m=audio 5004 RTP/AVP 8 0 101
                final String[] parts = trimmed.substring(8).trim().split("\\s+");
                if (parts.length >= 2) {
                    try {
                        remotePort = Integer.parseInt(parts[0]);
                    } catch (final NumberFormatException ignored) {}

                    for (int i = 2; i < parts.length; i++) {
                        try {
                            payloadTypes.add(Integer.parseInt(parts[i]));
                        } catch (final NumberFormatException ignored) {}
                    }
                }
            } else if (trimmed.startsWith("a=rtpmap:")) {
                // a=rtpmap:8 PCMA/8000
                final String sub = trimmed.substring(9).trim();
                final int spaceIdx = sub.indexOf(' ');
                if (spaceIdx > 0) {
                    try {
                        final int pt = Integer.parseInt(sub.substring(0, spaceIdx).trim());
                        final String name = sub.substring(spaceIdx + 1).trim();
                        rtpMaps.put(pt, name);
                    } catch (final NumberFormatException ignored) {}
                }
            }
        }

        return new SdpOffer(remoteHost, remotePort, payloadTypes, rtpMaps);
    }

    /**
     * Selects best codec between offer and preferredCodec (PCMA or PCMU).
     * Returns 8 for PCMA, 0 for PCMU.
     */
    public static int negotiatePayloadType(final SdpOffer offer, final String preferredCodec) {
        final boolean preferPcma = "PCMA".equalsIgnoreCase(preferredCodec);
        final int primary = preferPcma ? 8 : 0;
        final int secondary = preferPcma ? 0 : 8;

        if (offer.supportsPayloadType(primary)) {
            return primary;
        } else if (offer.supportsPayloadType(secondary)) {
            return secondary;
        }

        // If neither explicitly in list, default to primary
        return primary;
    }

    /**
     * Generates an SDP answer string.
     */
    public static String generateAnswer(
            final String localAdvertisedIp,
            final int localRtpPort,
            final int selectedPayloadType,
            final long sessionId) {
        final String codecName = (selectedPayloadType == 8) ? "PCMA" : "PCMU";
        return "v=0\r\n"
                + "o=- " + sessionId + " 1 IN IP4 " + localAdvertisedIp + "\r\n"
                + "s=Quarkus Voice Gateway\r\n"
                + "c=IN IP4 " + localAdvertisedIp + "\r\n"
                + "t=0 0\r\n"
                + "m=audio " + localRtpPort + " RTP/AVP " + selectedPayloadType + "\r\n"
                + "a=rtpmap:" + selectedPayloadType + " " + codecName + "/8000\r\n"
                + "a=ptime:20\r\n"
                + "a=sendrecv\r\n";
    }
}
