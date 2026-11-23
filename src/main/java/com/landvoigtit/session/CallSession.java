package com.landvoigtit.session;

import com.landvoigtit.ai.AiVoiceSession;
import com.landvoigtit.audio.G711Codec;
import com.landvoigtit.audio.VoiceActivityDetector;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.rtp.RtpEndpointSession;
import com.landvoigtit.rtp.RtpPortPool;
import org.jboss.logging.Logger;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Represents a single ongoing phone call bridging SIP signaling,
 * RTP media engine, and the AI Voice Pipeline.
 */
public class CallSession implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CallSession.class);

    private final String callId;
    private final String from;
    private final String to;
    private final String localTag;
    private final int payloadType;
    private final long startTimeMs;

    private final RtpEndpointSession rtpSession;
    private final RtpPortPool rtpPortPool;
    private final VoiceActivityDetector vad;
    private AiVoiceSession aiSession;

    private final AtomicBoolean active = new AtomicBoolean(true);
    private volatile boolean isAiSpeaking = false;

    public CallSession(
            final String callId,
            final String from,
            final String to,
            final String localTag,
            final int payloadType,
            final RtpEndpointSession rtpSession,
            final RtpPortPool rtpPortPool,
            final VoiceActivityDetector vad) {
        this.callId = callId;
        this.from = from;
        this.to = to;
        this.localTag = localTag;
        this.payloadType = payloadType;
        this.rtpSession = rtpSession;
        this.rtpPortPool = rtpPortPool;
        this.vad = vad;
        this.startTimeMs = System.currentTimeMillis();
    }

    public void setAiSession(final AiVoiceSession aiSession) {
        this.aiSession = aiSession;
    }

    /**
     * Callback for incoming G.711 audio from RTP engine.
     */
    public void onInboundRtpAudio(final byte[] g711Payload) {
        if (!active.get()) return;

        // Decode G.711 to PCM16
        final short[] pcm16 = (payloadType == 8)
                ? G711Codec.alawToPcm(g711Payload, 0, g711Payload.length)
                : G711Codec.ulawToPcm(g711Payload, 0, g711Payload.length);

        final VadState vadState = vad.processFrame(pcm16);

        // Barge-in check: If user starts speaking while AI is talking / audio in queue
        if (vadState == VadState.SPEECH_STARTED && (isAiSpeaking || rtpSession.getQueuedFrameCount() > 0)) {
            LOG.infof("[%s] Barge-in detected! Flushed outbound RTP queue and notifying AI", callId);
            rtpSession.flushOutboundAudio();
            isAiSpeaking = false;
            if (aiSession != null) {
                aiSession.onBargeIn();
            }
        }

        if (aiSession != null) {
            aiSession.onCallerAudio(g711Payload, pcm16, vadState);
        }
    }

    /**
     * Enqueue G.711 audio chunks to be streamed out to the caller over RTP.
     */
    public void sendOutboundG711Audio(final byte[] g711Audio) {
        if (!active.get() || g711Audio == null) return;
        isAiSpeaking = true;
        rtpSession.enqueueOutboundAudio(g711Audio);
    }

    /**
     * Enqueue 16-bit linear PCM audio chunks (will be encoded to negotiated G.711).
     */
    public void sendOutboundPcm16Audio(final short[] pcm16) {
        if (!active.get() || pcm16 == null) return;
        final byte[] g711 = (payloadType == 8)
                ? G711Codec.pcmToAlaw(pcm16, 0, pcm16.length)
                : G711Codec.pcmToUlaw(pcm16, 0, pcm16.length);
        sendOutboundG711Audio(g711);
    }

    public void setAiSpeaking(final boolean speaking) {
        this.isAiSpeaking = speaking;
    }

    public boolean isAiSpeaking() {
        return isAiSpeaking;
    }

    @Override
    public void close() {
        if (active.compareAndSet(true, false)) {
            LOG.infof("[%s] Terminating CallSession (duration: %d ms)", callId, System.currentTimeMillis() - startTimeMs);
            if (aiSession != null) {
                try {
                    aiSession.close();
                } catch (Exception e) {
                    LOG.warnf("[%s] Error closing AI session: %s", callId, e.getMessage());
                }
            }
            if (rtpSession != null) {
                try {
                    rtpSession.close();
                } catch (Exception e) {
                    LOG.warnf("[%s] Error closing RTP session: %s", callId, e.getMessage());
                }
                rtpPortPool.releasePort(rtpSession.getLocalPort());
            }
        }
    }

    public String getCallId() { return callId; }
    public String getFrom() { return from; }
    public String getTo() { return to; }
    public String getLocalTag() { return localTag; }
    public int getPayloadType() { return payloadType; }
    public long getStartTimeMs() { return startTimeMs; }
    public boolean isActive() { return active.get(); }
    public RtpEndpointSession getRtpSession() { return rtpSession; }
    public VoiceActivityDetector getVad() { return vad; }
}
