package com.landvoigtit.audio;

/**
 * Linear interpolation PCM resampler for converting audio between
 * standard telephony 8kHz and higher sample rates (e.g. 16kHz, 24kHz)
 * required by some AI speech-to-text and text-to-speech engines.
 */
public final class PcmResampler {

    private PcmResampler() {}

    /**
     * Resamples 16-bit linear PCM from source sample rate to target sample rate.
     * Uses box-averaging decimation for integer downsampling ratios (e.g. 24kHz -> 8kHz)
     * to reduce high-frequency aliasing, and linear interpolation otherwise.
     */
    public static short[] resample(final short[] input, final int srcRate, final int dstRate) {
        if (srcRate == dstRate || input.length == 0) {
            return input.clone();
        }
        if (srcRate > dstRate && srcRate % dstRate == 0) {
            return downsampleByIntegerFactor(input, srcRate / dstRate);
        }

        final double ratio = (double) srcRate / (double) dstRate;
        final int outputLength = (int) Math.round(input.length / ratio);
        final short[] output = new short[outputLength];

        for (int i = 0; i < outputLength; i++) {
            final double srcPos = i * ratio;
            final int srcIndex = (int) srcPos;
            final double fraction = srcPos - srcIndex;

            if (srcIndex + 1 < input.length) {
                final short s0 = input[srcIndex];
                final short s1 = input[srcIndex + 1];
                output[i] = (short) Math.round(s0 + fraction * (s1 - s0));
            } else if (srcIndex < input.length) {
                output[i] = input[srcIndex];
            }
        }

        return output;
    }

    private static short[] downsampleByIntegerFactor(final short[] input, final int factor) {
        final int outputLength = (int) Math.round((double) input.length / factor);
        final short[] output = new short[outputLength];
        for (int i = 0; i < outputLength; i++) {
            final int start = i * factor;
            final int end = Math.min(start + factor, input.length);
            int sum = 0;
            for (int j = start; j < end; j++) {
                sum += input[j];
            }
            final int count = end - start;
            output[i] = (count > 0) ? (short) Math.round((double) sum / count) : 0;
        }
        return output;
    }

    /**
     * Resamples 8kHz PCM16 to 16kHz.
     */
    public static short[] resample8kTo16k(final short[] input8k) {
        return resample(input8k, 8000, 16000);
    }

    /**
     * Resamples 16kHz PCM16 to 8kHz.
     */
    public static short[] resample16kTo8k(final short[] input16k) {
        return resample(input16k, 16000, 8000);
    }

    /**
     * Resamples 24kHz PCM16 to 8kHz.
     */
    public static short[] resample24kTo8k(final short[] input24k) {
        return resample(input24k, 24000, 8000);
    }

    /**
     * Resamples 8kHz PCM16 to 24kHz.
     */
    public static short[] resample8kTo24k(final short[] input8k) {
        return resample(input8k, 8000, 24000);
    }
}
