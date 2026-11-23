package com.landvoigtit.ai;

import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.session.CallSession;

/**
 * Interface representing a bi-directional streaming AI voice session.
 */
public interface AiVoiceSession extends AutoCloseable {

    /**
     * Initializes and starts the AI session for an active call.
     */
    void start(final CallSession callSession);

    /**
     * Called when a 20ms frame of caller audio is received from RTP.
     */
    void onCallerAudio(final byte[] g711Frame, final short[] pcm16Frame, final VadState vadState);

    /**
     * Called when the caller interrupts the AI response (barge-in).
     */
    void onBargeIn();

    @Override
    void close();
}
