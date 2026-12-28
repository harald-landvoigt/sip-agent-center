package com.landvoigtit.session;

import com.landvoigtit.ai.AiVoiceSession;
import com.landvoigtit.audio.G711Codec;
import com.landvoigtit.audio.VoiceActivityDetector;
import com.landvoigtit.audio.VoiceActivityDetector.BargeInStatus;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.rtp.RtpEndpointSession;
import com.landvoigtit.rtp.RtpPortPool;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Represents a single ongoing phone call bridging SIP signaling,
 * RTP media engine, and the AI Voice Pipeline.
 */
public class CallSession implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CallSession.class);

    private record BufferedAudioFrame(byte[] g711Payload, short[] pcm16) {}

    private final String callId;
    private final String from;
    private final String to;
    private final String localTag;
    private final int payloadType;
    private final long startTimeMs;

    private final RtpEndpointSession rtpSession;
    private final RtpPortPool rtpPortPool;
    private final VoiceActivityDetector vad;
    private final boolean bargeInEnabled;
    private final List<BufferedAudioFrame> bargeInCandidateFrames = new ArrayList<>();
    private AiVoiceSession aiSession;

    private final AtomicBoolean active = new AtomicBoolean(true);
    private volatile boolean isAiSpeaking = false;
    private boolean wasAiPlaybackActive = false;

    public CallSession(
            final String callId,
            final String from,
            final String to,
            final String localTag,
            final int payloadType,
            final RtpEndpointSession rtpSession,
            final RtpPortPool rtpPortPool,
            final VoiceActivityDetector vad) {
        this(callId, from, to, localTag, payloadType, rtpSession, rtpPortPool, vad, true);
    }

    public CallSession(
            final String callId,
            final String from,
            final String to,
            final String localTag,
            final int payloadType,
            final RtpEndpointSession rtpSession,
            final RtpPortPool rtpPortPool,
            final VoiceActivityDetector vad,
            final boolean bargeInEnabled) {
        this.callId = callId;
        this.from = from;
        this.to = to;
        this.localTag = localTag;
        this.payloadType = payloadType;
        this.rtpSession = rtpSession;
        this.rtpPortPool = rtpPortPool;
        this.vad = vad;
        this.bargeInEnabled = bargeInEnabled;
        this.startTimeMs = System.currentTimeMillis();
    }

    public void setAiSession(final AiVoiceSession aiSession) {
        this.aiSession = aiSession;
    }

    /**
     * Callback for incoming G.711 audio from RTP engine.
     */
    public void onInboundRtpAudio(final byte[] g711Payload) {
        if (!active.get() || g711Payload == null || g711Payload.length == 0) {
            return;
        }

        if (isAiPlaybackActive()) {
            if (!wasAiPlaybackActive) {
                vad.reset();
                bargeInCandidateFrames.clear();
                wasAiPlaybackActive = true;
            }
            if (!bargeInEnabled) {
                return;
            }
            final short[] pcm16 = decodeG711ToPcm(g711Payload);
            processFrameDuringAiPlayback(g711Payload, pcm16);
            return;
        }

        if (wasAiPlaybackActive) {
            vad.resetBargeIn();
            bargeInCandidateFrames.clear();
            wasAiPlaybackActive = false;
        }

        final short[] pcm16 = decodeG711ToPcm(g711Payload);
        final VadState vadState = vad.processFrame(pcm16);
        if (aiSession != null) {
            aiSession.onCallerAudio(g711Payload, pcm16, vadState);
        }
    }

    private short[] decodeG711ToPcm(final byte[] g711Payload) {
        return (payloadType == 8)
                ? G711Codec.alawToPcm(g711Payload, 0, g711Payload.length)
                : G711Codec.ulawToPcm(g711Payload, 0, g711Payload.length);
    }

    private boolean isAiPlaybackActive() {
        return isAiSpeaking || (rtpSession != null && rtpSession.getQueuedFrameCount() > 0);
    }

    private void processFrameDuringAiPlayback(final byte[] g711Payload, final short[] pcm16) {
        final BargeInStatus status = vad.processBargeInFrame(pcm16);
        switch (status) {
            case IDLE -> bargeInCandidateFrames.clear();
            case CANDIDATE -> bargeInCandidateFrames.add(new BufferedAudioFrame(g711Payload.clone(), pcm16));
            case CONFIRMED -> handleConfirmedBargeIn(g711Payload, pcm16);
        }
    }

    private void handleConfirmedBargeIn(final byte[] g711Payload, final short[] pcm16) {
        bargeInCandidateFrames.add(new BufferedAudioFrame(g711Payload.clone(), pcm16));
        final List<BufferedAudioFrame> bufferedFrames = List.copyOf(bargeInCandidateFrames);
        bargeInCandidateFrames.clear();
        wasAiPlaybackActive = false;

        LOG.infof("[%s] Barge-in detected! Flushed outbound RTP queue and notifying AI (%d buffered frames)",
                callId, bufferedFrames.size());
        if (rtpSession != null) {
            rtpSession.flushOutboundAudio();
        }
        isAiSpeaking = false;

        if (aiSession == null) {
            return;
        }
        aiSession.onBargeIn();
        replayBufferedFramesAsSpeech(bufferedFrames);
    }

    private void replayBufferedFramesAsSpeech(final List<BufferedAudioFrame> frames) {
        for (int i = 0; i < frames.size(); i++) {
            final BufferedAudioFrame frame = frames.get(i);
            final VadState state = (i == 0) ? VadState.SPEECH_STARTED : VadState.SPEECH_ACTIVE;
            aiSession.onCallerAudio(frame.g711Payload(), frame.pcm16(), state);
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
    public boolean isBargeInEnabled() { return bargeInEnabled; }
}
