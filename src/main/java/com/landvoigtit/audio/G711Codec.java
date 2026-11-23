package com.landvoigtit.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * High-performance ITU-T G.711 A-law (PCMA) and u-law (PCMU) codec.
 * Converts between 8kHz 8-bit companded audio and 8kHz 16-bit linear PCM.
 */
public final class G711Codec {

    public static final int SAMPLE_RATE = 8000;
    public static final int PTIME_MS = 20;
    public static final int FRAME_SAMPLES = SAMPLE_RATE * PTIME_MS / 1000; // 160 samples
    public static final int FRAME_BYTES_G711 = FRAME_SAMPLES; // 160 bytes
    public static final int FRAME_BYTES_PCM16 = FRAME_SAMPLES * 2; // 320 bytes

    public static final byte PCMA_SILENCE = (byte) 0xD5;
    public static final byte PCMU_SILENCE = (byte) 0xFF;

    private static final short[] ALAW_DECODE_TABLE = new short[256];
    private static final short[] ULAW_DECODE_TABLE = new short[256];

    static {
        for (int i = 0; i < 256; i++) {
            ALAW_DECODE_TABLE[i] = decodeAlawSample((byte) i);
            ULAW_DECODE_TABLE[i] = decodeUlawSample((byte) i);
        }
    }

    private G711Codec() {}

    /**
     * Decode a single A-law byte to a 16-bit linear PCM sample.
     */
    public static short alawToPcmSample(final byte alaw) {
        return ALAW_DECODE_TABLE[alaw & 0xFF];
    }

    /**
     * Decode a single u-law byte to a 16-bit linear PCM sample.
     */
    public static short ulawToPcmSample(final byte ulaw) {
        return ULAW_DECODE_TABLE[ulaw & 0xFF];
    }

    /**
     * Encodes a 16-bit linear PCM sample to an A-law byte.
     */
    public static byte pcmToAlawSample(final short pcm) {
        int sample = pcm;
        final int mask;
        if (sample >= 0) {
            mask = 0xD5;
        } else {
            mask = 0x55;
            sample = -sample - 1;
        }

        if (sample > 32767) {
            sample = 32767;
        }

        int seg = 0;
        int val = sample >> 4;
        while (val > 15 && seg < 7) {
            seg++;
            val >>= 1;
        }

        final byte alaw;
        if (seg == 0) {
            alaw = (byte) ((sample >> 4) & 0x0F);
        } else {
            alaw = (byte) ((seg << 4) | ((sample >> (seg + 3)) & 0x0F));
        }

        return (byte) (alaw ^ mask);
    }

    /**
     * Encodes a 16-bit linear PCM sample to a u-law byte.
     */
    public static byte pcmToUlawSample(final short pcm) {
        final int BIAS = 0x84;
        final int CLIP = 32635;

        int sample = pcm;
        final int sign;
        if (sample < 0) {
            sample = -sample;
            sign = 0x80;
        } else {
            sign = 0;
        }
        if (sample > CLIP) {
            sample = CLIP;
        }
        sample += BIAS;

        int exponent = 7;
        for (int expMask = 0x4000; (sample & expMask) == 0 && exponent > 0; expMask >>= 1) {
            exponent--;
        }
        final int mantissa = (sample >> (exponent + 3)) & 0x0F;
        final byte ulaw = (byte) (sign | (exponent << 4) | mantissa);
        return (byte) ~ulaw;
    }

    /**
     * Decodes G.711 A-law byte array into 16-bit linear PCM shorts.
     */
    public static short[] alawToPcm(final byte[] alawData, final int offset, final int length) {
        final short[] pcm = new short[length];
        for (int i = 0; i < length; i++) {
            pcm[i] = ALAW_DECODE_TABLE[alawData[offset + i] & 0xFF];
        }
        return pcm;
    }

    /**
     * Decodes G.711 u-law byte array into 16-bit linear PCM shorts.
     */
    public static short[] ulawToPcm(final byte[] ulawData, final int offset, final int length) {
        final short[] pcm = new short[length];
        for (int i = 0; i < length; i++) {
            pcm[i] = ULAW_DECODE_TABLE[ulawData[offset + i] & 0xFF];
        }
        return pcm;
    }

    /**
     * Encodes 16-bit linear PCM shorts into G.711 A-law bytes.
     */
    public static byte[] pcmToAlaw(final short[] pcmData, final int offset, final int length) {
        final byte[] alaw = new byte[length];
        for (int i = 0; i < length; i++) {
            alaw[i] = pcmToAlawSample(pcmData[offset + i]);
        }
        return alaw;
    }

    /**
     * Encodes 16-bit linear PCM shorts into G.711 u-law bytes.
     */
    public static byte[] pcmToUlaw(final short[] pcmData, final int offset, final int length) {
        final byte[] ulaw = new byte[length];
        for (int i = 0; i < length; i++) {
            ulaw[i] = pcmToUlawSample(pcmData[offset + i]);
        }
        return ulaw;
    }

    /**
     * Converts 16-bit linear PCM short array to little-endian byte array.
     */
    public static byte[] pcmShortsToBytes(final short[] pcm) {
        final byte[] bytes = new byte[pcm.length * 2];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm);
        return bytes;
    }

    /**
     * Converts little-endian byte array to 16-bit linear PCM short array.
     */
    public static short[] pcmBytesToShorts(final byte[] bytes, final int offset, final int length) {
        final short[] shorts = new short[length / 2];
        ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts);
        return shorts;
    }

    private static short decodeAlawSample(final byte alaw) {
        final int a = alaw ^ 0x55;
        int t = (a & 0x0F) << 4;
        final int seg = (a & 0x70) >> 4;
        switch (seg) {
            case 0:
                t += 8;
                break;
            case 1:
                t += 0x108;
                break;
            default:
                t += 0x108;
                t <<= (seg - 1);
                break;
        }
        return (short) ((a & 0x80) != 0 ? t : -t);
    }

    private static short decodeUlawSample(final byte ulaw) {
        final int u = ~ulaw & 0xFF;
        final int sign = u & 0x80;
        final int exponent = (u >> 4) & 0x07;
        final int mantissa = u & 0x0F;
        int sample = ((mantissa << 3) + 0x84) << exponent;
        sample -= 0x84;
        return (short) (sign != 0 ? -sample : sample);
    }
}
