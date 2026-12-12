package com.landvoigtit.audio;

/**
 * Energy-based Voice Activity Detector (VAD) with hysteresis, hangover timer,
 * and dedicated less-sensitive barge-in detection during AI playback.
 * Operates on 20ms (160 samples at 8kHz) 16-bit linear PCM frames.
 */
public class VoiceActivityDetector {

    public static final double DEFAULT_BARGE_IN_RMS_THRESHOLD = 1200.0;
    public static final int DEFAULT_BARGE_IN_MIN_SPEECH_MS = 300;
    private static final int TRIGGER_FRAMES = 2;
    private static final int BARGE_IN_MAX_GAP_FRAMES = 2;

    public enum VadState {
        SILENCE,
        SPEECH_STARTED,
        SPEECH_ACTIVE,
        SPEECH_ENDED
    }

    public enum BargeInStatus {
        IDLE,
        CANDIDATE,
        CONFIRMED
    }

    private final double rmsThreshold;
    private final int hangoverFrames; // Number of silence frames before declaring SPEECH_ENDED
    private final int triggerFrames;  // Number of speech frames before declaring SPEECH_STARTED
    private final double bargeInRmsThreshold;
    private final int bargeInTriggerFrames;

    private VadState currentState = VadState.SILENCE;
    private int consecutiveSpeechFrames = 0;
    private int consecutiveSilenceFrames = 0;
    private int bargeInSpeechFrames = 0;
    private int bargeInGapFrames = 0;

    public VoiceActivityDetector(final double rmsThreshold, final int silenceHangoverMs, final int ptimeMs) {
        this(
                rmsThreshold,
                silenceHangoverMs,
                ptimeMs,
                Math.max(rmsThreshold, DEFAULT_BARGE_IN_RMS_THRESHOLD),
                DEFAULT_BARGE_IN_MIN_SPEECH_MS
        );
    }

    public VoiceActivityDetector(
            final double rmsThreshold,
            final int silenceHangoverMs,
            final int ptimeMs,
            final double bargeInRmsThreshold,
            final int bargeInMinSpeechMs) {
        final int safePtimeMs = Math.max(1, ptimeMs);
        this.rmsThreshold = rmsThreshold;
        this.hangoverFrames = Math.max(1, silenceHangoverMs / safePtimeMs);
        this.triggerFrames = TRIGGER_FRAMES; // Need 2 consecutive speech frames (40ms) to trigger when idle
        this.bargeInRmsThreshold = Math.max(rmsThreshold, bargeInRmsThreshold);
        this.bargeInTriggerFrames = Math.max(1, (int) Math.ceil((double) bargeInMinSpeechMs / safePtimeMs));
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

    /**
     * Evaluates an inbound 20ms frame while AI audio is playing out.
     * Requires higher RMS energy and sustained speech duration before confirming barge-in,
     * tolerating single-frame (20ms) consonant dips while resetting on longer gaps.
     */
    public synchronized BargeInStatus processBargeInFrame(final short[] samples) {
        final double rms = computeRms(samples);
        if (rms >= bargeInRmsThreshold) {
            bargeInSpeechFrames++;
            bargeInGapFrames = 0;
            if (bargeInSpeechFrames >= bargeInTriggerFrames) {
                resetBargeInLocked();
                activateSpeechFromBargeInLocked();
                return BargeInStatus.CONFIRMED;
            }
            return BargeInStatus.CANDIDATE;
        }
        if (bargeInSpeechFrames == 0) {
            return BargeInStatus.IDLE;
        }
        bargeInGapFrames++;
        if (bargeInGapFrames >= BARGE_IN_MAX_GAP_FRAMES) {
            resetBargeInLocked();
            return BargeInStatus.IDLE;
        }
        return BargeInStatus.CANDIDATE;
    }

    public synchronized VadState getCurrentState() {
        return currentState;
    }

    public synchronized void resetBargeIn() {
        resetBargeInLocked();
    }

    public synchronized void reset() {
        currentState = VadState.SILENCE;
        consecutiveSpeechFrames = 0;
        consecutiveSilenceFrames = 0;
        resetBargeInLocked();
    }

    public double getRmsThreshold() {
        return rmsThreshold;
    }

    public double getBargeInRmsThreshold() {
        return bargeInRmsThreshold;
    }

    public int getBargeInTriggerFrames() {
        return bargeInTriggerFrames;
    }

    private void resetBargeInLocked() {
        bargeInSpeechFrames = 0;
        bargeInGapFrames = 0;
    }

    private void activateSpeechFromBargeInLocked() {
        currentState = VadState.SPEECH_ACTIVE;
        consecutiveSpeechFrames = bargeInTriggerFrames;
        consecutiveSilenceFrames = 0;
    }
}
