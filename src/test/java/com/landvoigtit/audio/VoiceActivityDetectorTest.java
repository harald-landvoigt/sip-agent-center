package com.landvoigtit.audio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class VoiceActivityDetectorTest {

    @Test
    void testComputeRmsSilence() {
        short[] silence = new short[160];
        double rms = VoiceActivityDetector.computeRms(silence);
        assertEquals(0.0, rms, 0.001);
    }

    @Test
    void testComputeRmsTone() {
        short[] tone = new short[160];
        for (int i = 0; i < tone.length; i++) {
            tone[i] = (short) (Math.sin(2 * Math.PI * 440 * i / 8000.0) * 10000);
        }
        double rms = VoiceActivityDetector.computeRms(tone);
        // RMS of sine wave of amplitude A is A / sqrt(2) = 10000 / 1.414 ~= 7071
        assertTrue(rms > 6500 && rms < 7500, "RMS unexpected: " + rms);
    }

    @Test
    void testVadStateTransitions() {
        // RMS threshold: 500, silence hangover: 60ms (3 frames of 20ms)
        VoiceActivityDetector vad = new VoiceActivityDetector(500.0, 60, 20);

        short[] silence = new short[160];
        short[] speech = new short[160];
        java.util.Arrays.fill(speech, (short) 3000);

        // Frame 1: Silence
        assertEquals(VoiceActivityDetector.VadState.SILENCE, vad.processFrame(silence));

        // Frame 2: First speech frame (needs 2 consecutive to trigger SPEECH_STARTED)
        assertEquals(VoiceActivityDetector.VadState.SILENCE, vad.processFrame(speech));

        // Frame 3: Second speech frame -> SPEECH_STARTED
        assertEquals(VoiceActivityDetector.VadState.SPEECH_STARTED, vad.processFrame(speech));

        // Frame 4: Third speech frame -> SPEECH_ACTIVE
        assertEquals(VoiceActivityDetector.VadState.SPEECH_ACTIVE, vad.processFrame(speech));

        // Silence frame 1: Still SPEECH_ACTIVE due to hangover
        assertEquals(VoiceActivityDetector.VadState.SPEECH_ACTIVE, vad.processFrame(silence));

        // Silence frame 2: Still SPEECH_ACTIVE
        assertEquals(VoiceActivityDetector.VadState.SPEECH_ACTIVE, vad.processFrame(silence));

        // Silence frame 3: Hangover reached (3 frames) -> SPEECH_ENDED
        assertEquals(VoiceActivityDetector.VadState.SPEECH_ENDED, vad.processFrame(silence));

        // Silence frame 4: Transitions back to SILENCE
        assertEquals(VoiceActivityDetector.VadState.SILENCE, vad.processFrame(silence));
    }
}
