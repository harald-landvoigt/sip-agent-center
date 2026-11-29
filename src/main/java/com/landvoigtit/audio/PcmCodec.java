package com.landvoigtit.audio;

/**
 * Utilities for encoding and decoding 16-bit signed little-endian PCM (pcm_s16le)
 * and 32-bit IEEE 754 little-endian float PCM (pcm_f32le) streams used by
 * realtime speech WebSocket APIs.
 */
public final class PcmCodec {

    private static final int FLOAT32_BYTES = 4;
    private static final float PCM16_SCALE = 32767.0f;

    private PcmCodec() {}

    /**
     * Encodes 16-bit PCM samples into signed little-endian bytes.
     */
    public static byte[] shortsToLittleEndianBytes(final short[] samples) {
        if (samples == null || samples.length == 0) {
            return new byte[0];
        }

        final byte[] out = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            final short sample = samples[i];
            out[i * 2] = (byte) (sample & 0xFF);
            out[i * 2 + 1] = (byte) ((sample >> 8) & 0xFF);
        }
        return out;
    }

    /**
     * Decodes signed little-endian PCM bytes into 16-bit samples.
     */
    public static short[] littleEndianBytesToShorts(final byte[] bytes) {
        if (bytes == null || bytes.length < 2) {
            return new short[0];
        }

        final int sampleCount = bytes.length / 2;
        final short[] out = new short[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            final int low = bytes[i * 2] & 0xFF;
            final int high = bytes[i * 2 + 1] << 8;
            out[i] = (short) (high | low);
        }
        return out;
    }

    /**
     * Encodes normalized float32 samples ([-1.0, 1.0]) into little-endian bytes.
     */
    public static byte[] floatsToLittleEndianBytes(final float[] samples) {
        if (samples == null || samples.length == 0) {
            return new byte[0];
        }

        final byte[] out = new byte[samples.length * FLOAT32_BYTES];
        for (int i = 0; i < samples.length; i++) {
            final int bits = Float.floatToRawIntBits(samples[i]);
            final int base = i * FLOAT32_BYTES;
            out[base] = (byte) (bits & 0xFF);
            out[base + 1] = (byte) ((bits >>> 8) & 0xFF);
            out[base + 2] = (byte) ((bits >>> 16) & 0xFF);
            out[base + 3] = (byte) ((bits >>> 24) & 0xFF);
        }
        return out;
    }

    /**
     * Decodes 32-bit little-endian IEEE 754 float PCM bytes into clamped 16-bit signed PCM samples.
     */
    public static short[] float32LittleEndianBytesToShorts(final byte[] bytes) {
        if (bytes == null || bytes.length < FLOAT32_BYTES) {
            return new short[0];
        }
        return decodeFloat32Bytes(bytes, bytes.length - (bytes.length % FLOAT32_BYTES));
    }

    private static short[] decodeFloat32Bytes(final byte[] bytes, final int alignedLength) {
        final int sampleCount = alignedLength / FLOAT32_BYTES;
        final short[] out = new short[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            final int base = i * FLOAT32_BYTES;
            final int bits = (bytes[base] & 0xFF)
                    | ((bytes[base + 1] & 0xFF) << 8)
                    | ((bytes[base + 2] & 0xFF) << 16)
                    | ((bytes[base + 3] & 0xFF) << 24);
            out[i] = floatSampleToPcm16(Float.intBitsToFloat(bits));
        }
        return out;
    }

    private static short floatSampleToPcm16(final float sample) {
        if (Float.isNaN(sample)) {
            return 0;
        }
        final float clamped = Math.max(-1.0f, Math.min(1.0f, sample));
        return (short) Math.round(clamped * PCM16_SCALE);
    }

    /**
     * Stateful decoder for streaming pcm_s16le chunks that safely preserves
     * odd-byte boundaries across WebSocket frames and resamples to target rate.
     */
    public static final class LittleEndianPcmStreamDecoder {

        private final int sourceSampleRate;
        private final int targetSampleRate;
        private boolean hasPendingByte;
        private byte pendingByte;

        public LittleEndianPcmStreamDecoder(final int sourceSampleRate, final int targetSampleRate) {
            this.sourceSampleRate = sourceSampleRate;
            this.targetSampleRate = targetSampleRate;
        }

        public synchronized short[] decodeAndResample(final byte[] chunk) {
            if (chunk == null || chunk.length == 0) {
                return new short[0];
            }

            final byte[] aligned = prependPendingByte(chunk);
            final int evenLength = aligned.length & ~1;
            if (aligned.length > evenLength) {
                pendingByte = aligned[evenLength];
                hasPendingByte = true;
            }
            if (evenLength == 0) {
                return new short[0];
            }

            final short[] decoded = decodeEvenBytes(aligned, evenLength);
            return PcmResampler.resample(decoded, sourceSampleRate, targetSampleRate);
        }

        public synchronized void reset() {
            hasPendingByte = false;
            pendingByte = 0;
        }

        private byte[] prependPendingByte(final byte[] chunk) {
            if (!hasPendingByte) {
                return chunk;
            }
            final byte[] merged = new byte[chunk.length + 1];
            merged[0] = pendingByte;
            System.arraycopy(chunk, 0, merged, 1, chunk.length);
            hasPendingByte = false;
            return merged;
        }

        private static short[] decodeEvenBytes(final byte[] bytes, final int evenLength) {
            final int sampleCount = evenLength / 2;
            final short[] samples = new short[sampleCount];
            for (int i = 0; i < sampleCount; i++) {
                final int low = bytes[i * 2] & 0xFF;
                final int high = bytes[i * 2 + 1] << 8;
                samples[i] = (short) (high | low);
            }
            return samples;
        }
    }

    /**
     * Stateful decoder for streaming 32-bit little-endian IEEE 754 float PCM (pcm_f32le)
     * chunks (e.g., Mistral Voxtral TTS response_format=pcm) that preserves unaligned
     * 4-byte sample boundaries across WebSocket frames and resamples to target rate.
     */
    public static final class LittleEndianFloat32PcmStreamDecoder {

        private final int sourceSampleRate;
        private final int targetSampleRate;
        private final byte[] pendingBytes = new byte[FLOAT32_BYTES];
        private int pendingCount;

        public LittleEndianFloat32PcmStreamDecoder(final int sourceSampleRate, final int targetSampleRate) {
            this.sourceSampleRate = sourceSampleRate;
            this.targetSampleRate = targetSampleRate;
        }

        public synchronized short[] decodeAndResample(final byte[] chunk) {
            if (chunk == null || chunk.length == 0) {
                return new short[0];
            }

            final byte[] merged = prependPendingBytes(chunk);
            final int remainder = merged.length % FLOAT32_BYTES;
            final int alignedLength = merged.length - remainder;
            saveRemainder(merged, alignedLength, remainder);

            if (alignedLength == 0) {
                return new short[0];
            }

            final short[] decoded = decodeFloat32Bytes(merged, alignedLength);
            return PcmResampler.resample(decoded, sourceSampleRate, targetSampleRate);
        }

        public synchronized void reset() {
            pendingCount = 0;
        }

        private byte[] prependPendingBytes(final byte[] chunk) {
            if (pendingCount == 0) {
                return chunk;
            }
            final byte[] merged = new byte[pendingCount + chunk.length];
            System.arraycopy(pendingBytes, 0, merged, 0, pendingCount);
            System.arraycopy(chunk, 0, merged, pendingCount, chunk.length);
            pendingCount = 0;
            return merged;
        }

        private void saveRemainder(final byte[] merged, final int alignedLength, final int remainder) {
            if (remainder > 0) {
                System.arraycopy(merged, alignedLength, pendingBytes, 0, remainder);
                pendingCount = remainder;
            }
        }
    }
}
