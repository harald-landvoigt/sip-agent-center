package com.landvoigtit.rtp;

import java.nio.ByteBuffer;

/**
 * RFC 3550 Real-time Transport Protocol (RTP) packet encoder and decoder.
 * Supports standard 12-byte header with optional marker and dynamic payload types.
 */
public class RtpPacket {

    public static final int HEADER_SIZE = 12;

    private int version = 2;
    private boolean padding = false;
    private boolean extension = false;
    private int csrcCount = 0;
    private boolean marker = false;
    private int payloadType;
    private int sequenceNumber;
    private long timestamp;
    private long ssrc;
    private byte[] payload;

    public RtpPacket() {}

    public RtpPacket(final int payloadType, final int sequenceNumber, final long timestamp, final long ssrc, final byte[] payload) {
        this.payloadType = payloadType;
        this.sequenceNumber = sequenceNumber;
        this.timestamp = timestamp;
        this.ssrc = ssrc;
        this.payload = payload;
    }

    /**
     * Decode an RTP packet from a raw byte buffer.
     */
    public static RtpPacket decode(final byte[] data, final int offset, final int length) {
        if (length < HEADER_SIZE) {
            throw new IllegalArgumentException("Packet too short for RTP header: " + length);
        }

        final ByteBuffer buf = ByteBuffer.wrap(data, offset, length);
        final byte b0 = buf.get();
        final int version = (b0 >> 6) & 0x03;
        final boolean padding = (b0 & 0x20) != 0;
        final boolean extension = (b0 & 0x10) != 0;
        final int csrcCount = b0 & 0x0F;

        final byte b1 = buf.get();
        final boolean marker = (b1 & 0x80) != 0;
        final int payloadType = b1 & 0x7F;

        final int sequenceNumber = buf.getShort() & 0xFFFF;
        final long timestamp = buf.getInt() & 0xFFFFFFFFL;
        final long ssrc = buf.getInt() & 0xFFFFFFFFL;

        int headerLen = HEADER_SIZE + (csrcCount * 4);
        if (extension) {
            if (buf.remaining() < 4) {
                throw new IllegalArgumentException("Malformed RTP extension header");
            }
            buf.getShort(); // profile-specific
            final int extLengthWords = buf.getShort() & 0xFFFF;
            headerLen += 4 + (extLengthWords * 4);
        }

        int payloadLen = length - headerLen;
        if (padding && payloadLen > 0) {
            final int padBytes = data[offset + length - 1] & 0xFF;
            payloadLen = Math.max(0, payloadLen - padBytes);
        }

        final byte[] payload = new byte[Math.max(0, payloadLen)];
        if (payloadLen > 0 && offset + headerLen + payloadLen <= data.length) {
            System.arraycopy(data, offset + headerLen, payload, 0, payloadLen);
        }

        final RtpPacket packet = new RtpPacket();
        packet.version = version;
        packet.padding = padding;
        packet.extension = extension;
        packet.csrcCount = csrcCount;
        packet.marker = marker;
        packet.payloadType = payloadType;
        packet.sequenceNumber = sequenceNumber;
        packet.timestamp = timestamp;
        packet.ssrc = ssrc;
        packet.payload = payload;
        return packet;
    }

    /**
     * Encodes this RTP packet into a byte array.
     */
    public byte[] encode() {
        final int payloadLen = (payload != null) ? payload.length : 0;
        final byte[] data = new byte[HEADER_SIZE + payloadLen];
        final ByteBuffer buf = ByteBuffer.wrap(data);

        final int b0 = (version << 6) | ((padding ? 1 : 0) << 5) | ((extension ? 1 : 0) << 4) | (csrcCount & 0x0F);
        buf.put((byte) b0);

        final int b1 = ((marker ? 1 : 0) << 7) | (payloadType & 0x7F);
        buf.put((byte) b1);

        buf.putShort((short) sequenceNumber);
        buf.putInt((int) timestamp);
        buf.putInt((int) ssrc);

        if (payloadLen > 0) {
            buf.put(payload);
        }

        return data;
    }

    public int getVersion() { return version; }
    public void setVersion(final int version) { this.version = version; }

    public boolean isMarker() { return marker; }
    public void setMarker(final boolean marker) { this.marker = marker; }

    public int getPayloadType() { return payloadType; }
    public void setPayloadType(final int payloadType) { this.payloadType = payloadType; }

    public int getSequenceNumber() { return sequenceNumber; }
    public void setSequenceNumber(final int sequenceNumber) { this.sequenceNumber = sequenceNumber; }

    public long getTimestamp() { return timestamp; }
    public void setTimestamp(final long timestamp) { this.timestamp = timestamp; }

    public long getSsrc() { return ssrc; }
    public void setSsrc(final long ssrc) { this.ssrc = ssrc; }

    public byte[] getPayload() { return payload; }
    public void setPayload(final byte[] payload) { this.payload = payload; }
}
