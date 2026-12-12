package com.landvoigtit.ai;

import com.landvoigtit.audio.G711Codec;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.session.CallSession;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Echo / Loopback AI Voice Pipeline for testing and development.
 * - Plays an audible welcome chime upon call pickup.
 * - Buffers caller speech while VAD detects active voice.
 * - Echoes the caller's recorded speech back over RTP when speech ends.
 */
public class EchoAiVoicePipeline implements AiVoiceSession {

    private static final Logger LOG = Logger.getLogger(EchoAiVoicePipeline.class);

    private CallSession callSession;
    private final ByteArrayOutputStream speechBuffer = new ByteArrayOutputStream();
    private final AtomicBoolean recording = new AtomicBoolean(false);

    @Override
    public void start(final CallSession callSession) {
        this.callSession = callSession;
        LOG.infof("[%s] Starting Echo AI pipeline. Playing welcome chime...", callSession.getCallId());

        // Generate a 400ms pleasant two-tone chime (523Hz C5 -> 659Hz E5)
        final short[] chimePcm = generateChime(400, 523.25, 659.25);
        callSession.sendOutboundPcm16Audio(chimePcm);
        callSession.setAiSpeaking(false);
    }

    @Override
    public void onCallerAudio(final byte[] g711Frame, final short[] pcm16Frame, final VadState vadState) {
        if (callSession == null || !callSession.isActive()) return;

        if (vadState == VadState.SPEECH_STARTED) {
            speechBuffer.reset();
            recording.set(true);
            speechBuffer.write(g711Frame, 0, g711Frame.length);
        } else if (vadState == VadState.SPEECH_ACTIVE) {
            if (recording.get()) {
                speechBuffer.write(g711Frame, 0, g711Frame.length);
            }
        } else if (vadState == VadState.SPEECH_ENDED) {
            if (recording.compareAndSet(true, false) && speechBuffer.size() > 0) {
                final byte[] recordedSpeech = speechBuffer.toByteArray();
                speechBuffer.reset();
                LOG.infof("[%s] Caller speech finished (%d bytes). Echoing audio back...",
                        callSession.getCallId(), recordedSpeech.length);

                // Play a brief 80ms acknowledgement tick
                final short[] ackTone = generateTone(80, 880.0, 0.2);
                callSession.sendOutboundPcm16Audio(ackTone);

                // Echo the recorded audio back over RTP
                callSession.sendOutboundG711Audio(recordedSpeech);
                callSession.setAiSpeaking(false);
            }
        }
    }

    @Override
    public void onBargeIn() {
        LOG.infof("[%s] Barge-in in Echo Pipeline: clearing recording and outbound playback", callSession.getCallId());
        speechBuffer.reset();
        recording.set(false);
    }

    @Override
    public void close() {
        speechBuffer.reset();
        recording.set(false);
    }

    private short[] generateChime(final int durationMs, final double freq1, final double freq2) {
        final int samples = (8000 * durationMs) / 1000;
        final int half = samples / 2;
        final short[] buffer = new short[samples];

        for (int i = 0; i < samples; i++) {
            final double freq = (i < half) ? freq1 : freq2;
            final double envelope = Math.sin(Math.PI * i / samples); // smooth window
            buffer[i] = (short) (Math.sin(2.0 * Math.PI * freq * i / 8000.0) * 8000 * envelope);
        }
        return buffer;
    }

    private short[] generateTone(final int durationMs, final double freq, final double volumeScale) {
        final int samples = (8000 * durationMs) / 1000;
        final short[] buffer = new short[samples];
        for (int i = 0; i < samples; i++) {
            final double envelope = Math.sin(Math.PI * i / samples);
            buffer[i] = (short) (Math.sin(2.0 * Math.PI * freq * i / 8000.0) * (32767 * volumeScale) * envelope);
        }
        return buffer;
    }
}
