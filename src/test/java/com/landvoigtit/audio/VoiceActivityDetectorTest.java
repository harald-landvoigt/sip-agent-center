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

    @Test
    void testBargeInIgnoresLowRmsAndShortSpikes() {
        final VoiceActivityDetector vad = new VoiceActivityDetector(350.0, 600, 20, 1200.0, 300);

        final short[] silence = new short[160];
        final short[] lowEcho = new short[160];
        final short[] loudNoise = new short[160];
        java.util.Arrays.fill(lowEcho, (short) 700);
        java.util.Arrays.fill(loudNoise, (short) 3000);

        // Echo above normal VAD (350) but below barge-in threshold (1200) must stay IDLE
        for (int i = 0; i < 20; i++) {
            assertEquals(VoiceActivityDetector.BargeInStatus.IDLE, vad.processBargeInFrame(lowEcho));
        }

        // Short loud spike (5 frames = 100ms < 300ms) followed by 2 silence frames must reset without confirming
        for (int i = 0; i < 5; i++) {
            assertEquals(VoiceActivityDetector.BargeInStatus.CANDIDATE, vad.processBargeInFrame(loudNoise));
        }
        assertEquals(VoiceActivityDetector.BargeInStatus.CANDIDATE, vad.processBargeInFrame(silence));
        assertEquals(VoiceActivityDetector.BargeInStatus.IDLE, vad.processBargeInFrame(silence));
        assertEquals(VoiceActivityDetector.VadState.SILENCE, vad.getCurrentState());
    }

    @Test
    void testBargeInConfirmsSustainedSpeechWithSingleFrameGap() {
        // 300ms at 20ms ptime = 15 speech frames required
        final VoiceActivityDetector vad = new VoiceActivityDetector(350.0, 600, 20, 1200.0, 300);

        final short[] dip = new short[160];
        final short[] loudSpeech = new short[160];
        java.util.Arrays.fill(dip, (short) 400);
        java.util.Arrays.fill(loudSpeech, (short) 2500);

        for (int i = 0; i < 6; i++) {
            assertEquals(VoiceActivityDetector.BargeInStatus.CANDIDATE, vad.processBargeInFrame(loudSpeech));
        }
        // Single 20ms consonant dip must not reset the candidate window
        assertEquals(VoiceActivityDetector.BargeInStatus.CANDIDATE, vad.processBargeInFrame(dip));

        for (int i = 0; i < 8; i++) {
            assertEquals(VoiceActivityDetector.BargeInStatus.CANDIDATE, vad.processBargeInFrame(loudSpeech));
        }
        // 15th loud speech frame confirms barge-in and switches VAD to SPEECH_ACTIVE
        assertEquals(VoiceActivityDetector.BargeInStatus.CONFIRMED, vad.processBargeInFrame(loudSpeech));
        assertEquals(VoiceActivityDetector.VadState.SPEECH_ACTIVE, vad.getCurrentState());
    }
}
