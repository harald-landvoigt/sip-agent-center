package com.landvoigtit.audio;

import com.landvoigtit.audio.PcmCodec.LittleEndianFloat32PcmStreamDecoder;
import com.landvoigtit.audio.PcmCodec.LittleEndianPcmStreamDecoder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PcmCodecTest {

    @Test
    void testLittleEndianRoundTrip() {
        final short[] samples = new short[]{0, 1, -1, 12345, -23456, Short.MAX_VALUE, Short.MIN_VALUE};

        final byte[] encoded = PcmCodec.shortsToLittleEndianBytes(samples);
        assertEquals(samples.length * 2, encoded.length);

        final short[] decoded = PcmCodec.littleEndianBytesToShorts(encoded);
        assertArrayEquals(samples, decoded);
    }

    @Test
    void testStreamDecoderHandlesOddByteBoundariesAndResampling() {
        final short[] input24k = new short[24];
        for (int i = 0; i < input24k.length; i++) {
            input24k[i] = 1000;
        }
        final byte[] rawBytes = PcmCodec.shortsToLittleEndianBytes(input24k);

        // Split on an odd byte boundary (7 bytes, then remaining 41 bytes)
        final byte[] part1 = new byte[7];
        final byte[] part2 = new byte[rawBytes.length - 7];
        System.arraycopy(rawBytes, 0, part1, 0, part1.length);
        System.arraycopy(rawBytes, part1.length, part2, 0, part2.length);

        final LittleEndianPcmStreamDecoder decoder = new LittleEndianPcmStreamDecoder(24000, 8000);
        final short[] out1 = decoder.decodeAndResample(part1);
        final short[] out2 = decoder.decodeAndResample(part2);

        // 24 samples at 24kHz -> 8 samples total at 8kHz (1 + 7)
        assertEquals(8, out1.length + out2.length);
        for (final short sample : out1) {
            assertEquals(1000, sample);
        }
        for (final short sample : out2) {
            assertEquals(1000, sample);
        }
    }

    @Test
    void testFloat32LittleEndianDecodeAndClamping() {
        final float[] floats = new float[]{0.0f, 0.5f, -0.5f, 1.5f, -1.5f, Float.NaN};
        final byte[] encoded = PcmCodec.floatsToLittleEndianBytes(floats);
        assertEquals(floats.length * 4, encoded.length);

        final short[] decoded = PcmCodec.float32LittleEndianBytesToShorts(encoded);
        assertArrayEquals(new short[]{0, 16384, -16383, 32767, -32767, 0}, decoded);
    }

    @Test
    void testFloat32StreamDecoderHandlesUnalignedBoundariesAndResampling() {
        final float[] input24k = new float[24];
        for (int i = 0; i < input24k.length; i++) {
            input24k[i] = 0.25f;
        }
        final byte[] rawBytes = PcmCodec.floatsToLittleEndianBytes(input24k);

        // Split on a non-4-byte boundary (13 bytes, then remaining 83 bytes)
        final byte[] part1 = new byte[13];
        final byte[] part2 = new byte[rawBytes.length - 13];
        System.arraycopy(rawBytes, 0, part1, 0, part1.length);
        System.arraycopy(rawBytes, part1.length, part2, 0, part2.length);

        final LittleEndianFloat32PcmStreamDecoder decoder = new LittleEndianFloat32PcmStreamDecoder(24000, 8000);
        final short[] out1 = decoder.decodeAndResample(part1);
        final short[] out2 = decoder.decodeAndResample(part2);

        // 24 samples at 24kHz -> 8 samples total at 8kHz (1 + 7)
        assertEquals(8, out1.length + out2.length);
        final short expected = (short) Math.round(0.25f * 32767.0f);
        for (final short sample : out1) {
            assertEquals(expected, sample);
        }
        for (final short sample : out2) {
            assertEquals(expected, sample);
        }
    }
}
