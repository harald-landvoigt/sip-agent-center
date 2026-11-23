package com.landvoigtit.audio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class G711CodecTest {

    @Test
    void testAlawSilenceByte() {
        short sample = G711Codec.alawToPcmSample(G711Codec.PCMA_SILENCE);
        // ITU-T A-law silence 0xD5 decodes to a near-zero amplitude
        assertTrue(Math.abs(sample) <= 8, "A-law silence should decode to near zero: " + sample);
    }

    @Test
    void testUlawSilenceByte() {
        short sample = G711Codec.ulawToPcmSample(G711Codec.PCMU_SILENCE);
        assertEquals(0, sample, "u-law silence 0xFF should decode to 0");
    }

    @Test
    void testAlawRoundTrip() {
        short[] original = new short[]{ 0, 500, 2000, -500, -2000, 15000, -15000 };
        for (short s : original) {
            byte alaw = G711Codec.pcmToAlawSample(s);
            short decoded = G711Codec.alawToPcmSample(alaw);
            // G.711 is lossy companding, error should be small relative to amplitude
            double error = Math.abs(s - decoded);
            double relError = (s == 0) ? error : error / Math.abs(s);
            assertTrue(relError < 0.15 || error <= 16, "A-law error too high for " + s + ": " + decoded);
        }
    }

    @Test
    void testUlawRoundTrip() {
        short[] original = new short[]{ 0, 500, 2000, -500, -2000, 15000, -15000 };
        for (short s : original) {
            byte ulaw = G711Codec.pcmToUlawSample(s);
            short decoded = G711Codec.ulawToPcmSample(ulaw);
            double error = Math.abs(s - decoded);
            double relError = (s == 0) ? error : error / Math.abs(s);
            assertTrue(relError < 0.15 || error <= 16, "u-law error too high for " + s + ": " + decoded);
        }
    }

    @Test
    void testBlockConversionsAndBytePacking() {
        short[] pcm = new short[160];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short) (Math.sin(2 * Math.PI * 440 * i / 8000.0) * 10000);
        }

        byte[] alaw = G711Codec.pcmToAlaw(pcm, 0, pcm.length);
        assertEquals(160, alaw.length);

        short[] decodedPcm = G711Codec.alawToPcm(alaw, 0, alaw.length);
        assertEquals(160, decodedPcm.length);

        byte[] pcmBytes = G711Codec.pcmShortsToBytes(pcm);
        assertEquals(320, pcmBytes.length);

        short[] recoveredShorts = G711Codec.pcmBytesToShorts(pcmBytes, 0, pcmBytes.length);
        assertArrayEquals(pcm, recoveredShorts);
    }
}
