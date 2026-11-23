package com.landvoigtit.audio;

/**
 * Energy-based Voice Activity Detector (VAD) with hysteresis and hangover timer.
 * Operates on 20ms (160 samples at 8kHz) 16-bit linear PCM frames.
 */
public class VoiceActivityDetector {

    public enum VadState {
        SILENCE,
        SPEECH_STARTED,
        SPEECH_ACTIVE,
        SPEECH_ENDED
    }

    private final double rmsThreshold;
    private final int hangoverFrames; // Number of silence frames before declaring SPEECH_ENDED
    private final int triggerFrames;  // Number of speech frames before declaring SPEECH_STARTED

    private VadState currentState = VadState.SILENCE;
    private int consecutiveSpeechFrames = 0;
    private int consecutiveSilenceFrames = 0;

    public VoiceActivityDetector(final double rmsThreshold, final int silenceHangoverMs, final int ptimeMs) {
        this.rmsThreshold = rmsThreshold;
        this.hangoverFrames = Math.max(1, silenceHangoverMs / ptimeMs);
        this.triggerFrames = 2; // Need 2 consecutive speech frames (40ms) to trigger
    }

    /**
     * Compute Root-Mean-Square (RMS) amplitude of 16-bit PCM samples.
     */
    public static double computeRms(final short[] samples) {
        if (samples == null || samples.length == 0) {
            return 0.0;
        }
        long sumSquares = 0;
        for (final short sample : samples) {
            sumSquares += (long) sample * sample;
        }
        return Math.sqrt((double) sumSquares / samples.length);
    }

    /**
     * Process a 20ms frame of 16-bit PCM samples and update VAD state.
     */
    public synchronized VadState processFrame(final short[] samples) {
        final double rms = computeRms(samples);
        final boolean isSpeech = rms >= rmsThreshold;

        if (isSpeech) {
            consecutiveSpeechFrames++;
            consecutiveSilenceFrames = 0;

            if (currentState == VadState.SILENCE) {
                if (consecutiveSpeechFrames >= triggerFrames) {
                    currentState = VadState.SPEECH_STARTED;
                }
            } else if (currentState == VadState.SPEECH_STARTED) {
                currentState = VadState.SPEECH_ACTIVE;
            } else if (currentState == VadState.SPEECH_ENDED) {
                currentState = VadState.SPEECH_STARTED;
            }
        } else {
            consecutiveSilenceFrames++;
            consecutiveSpeechFrames = 0;

            if (currentState == VadState.SPEECH_ACTIVE || currentState == VadState.SPEECH_STARTED) {
                if (consecutiveSilenceFrames >= hangoverFrames) {
                    currentState = VadState.SPEECH_ENDED;
                }
            } else if (currentState == VadState.SPEECH_ENDED) {
                currentState = VadState.SILENCE;
            }
        }

        return currentState;
    }

    public synchronized VadState getCurrentState() {
        return currentState;
    }

    public synchronized void reset() {
        currentState = VadState.SILENCE;
        consecutiveSpeechFrames = 0;
        consecutiveSilenceFrames = 0;
    }

    public double getRmsThreshold() {
        return rmsThreshold;
    }
}
