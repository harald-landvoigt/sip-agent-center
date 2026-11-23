package com.landvoigtit.rtp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class RtpPacketTest {

    @Test
    void testEncodeDecodeRoundTrip() {
        byte[] payload = new byte[160];
        for (int i = 0; i < 160; i++) {
            payload[i] = (byte) (i & 0xFF);
        }

        RtpPacket packet = new RtpPacket(8, 12345, 987654321L, 0x12345678L, payload);
        packet.setMarker(true);

        byte[] encoded = packet.encode();
        assertEquals(RtpPacket.HEADER_SIZE + 160, encoded.length);

        RtpPacket decoded = RtpPacket.decode(encoded, 0, encoded.length);
        assertEquals(2, decoded.getVersion());
        assertTrue(decoded.isMarker());
        assertEquals(8, decoded.getPayloadType());
        assertEquals(12345, decoded.getSequenceNumber());
        assertEquals(987654321L, decoded.getTimestamp());
        assertEquals(0x12345678L, decoded.getSsrc());
        assertArrayEquals(payload, decoded.getPayload());
    }

    @Test
    void testSequenceNumberWrapping() {
        RtpPacket packet = new RtpPacket(0, 65535, 1000L, 1L, new byte[]{ 1, 2, 3 });
        byte[] encoded = packet.encode();
        RtpPacket decoded = RtpPacket.decode(encoded, 0, encoded.length);
        assertEquals(65535, decoded.getSequenceNumber());
    }
}
