package com.landvoigtit.session;

import com.landvoigtit.ai.AiVoicePipelineFactory;
import com.landvoigtit.ai.AiVoiceSession;
import com.landvoigtit.audio.VoiceActivityDetector;
import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.rtp.RtpEndpointSession;
import com.landvoigtit.rtp.RtpPortPool;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry and orchestrator for all active telephone call sessions.
 */
@ApplicationScoped
public class CallSessionManager {

    private static final Logger LOG = Logger.getLogger(CallSessionManager.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    @Inject
    Vertx vertx;

    @Inject
    VoiceGatewayConfig config;

    @Inject
    RtpPortPool rtpPortPool;

    @Inject
    AiVoicePipelineFactory aiPipelineFactory;

    private final Map<String, CallSession> activeSessions = new ConcurrentHashMap<>();

    /**
     * Initializes and starts a new call session from an incoming SIP INVITE.
     */
    public CompletableFuture<CallSession> initiateCallSession(
            final String callId,
            final String from,
            final String to,
            final String remoteRtpHost,
            final int remoteRtpPort,
            final int negotiatedPayloadType) {

        final int localRtpPort = rtpPortPool.allocatePort();
        final String localTag = Long.toHexString(RANDOM.nextLong() & 0xFFFFFFFFL);

        final VoiceActivityDetector vad = new VoiceActivityDetector(
                config.audio().vadRmsThreshold(),
                config.audio().vadSilenceMs(),
                config.rtp().ptimeMs(),
                config.audio().bargeInRmsThreshold(),
                config.audio().bargeInMinSpeechMs()
        );

        final CompletableFuture<CallSession> future = new CompletableFuture<>();

        // Hold reference to session to be linked in rtp callback
        final CallSession[] sessionRef = new CallSession[1];

        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                callId,
                vertx,
                localRtpPort,
                remoteRtpHost,
                remoteRtpPort,
                negotiatedPayloadType,
                payload -> {
                    if (sessionRef[0] != null) {
                        sessionRef[0].onInboundRtpAudio(payload);
                    }
                }
        );

        rtpSession.start().thenAccept(v -> {
            final boolean bargeInEnabled = config.audio().bargeInEnabled();
            final CallSession session = new CallSession(
                    callId,
                    from,
                    to,
                    localTag,
                    negotiatedPayloadType,
                    rtpSession,
                    rtpPortPool,
                    vad,
                    bargeInEnabled
            );
            sessionRef[0] = session;

            // Instantiate AI Pipeline
            final AiVoiceSession aiSession = aiPipelineFactory.createAiSession(session);
            session.setAiSession(aiSession);

            activeSessions.put(callId, session);
            LOG.infof("[%s] Created call session with RTP port %d, codec PT %d, bargeInEnabled=%s",
                    callId, localRtpPort, negotiatedPayloadType, bargeInEnabled);

            // Start AI Session
            try {
                aiSession.start(session);
            } catch (final Exception e) {
                LOG.errorf("[%s] Failed to start AI session: %s", callId, e.getMessage());
            }

            future.complete(session);
        }).exceptionally(ex -> {
            rtpPortPool.releasePort(localRtpPort);
            future.completeExceptionally(ex);
            return null;
        });

        return future;
    }

    public CallSession getSession(final String callId) {
        return activeSessions.get(callId);
    }

    public CallSession terminateCallSession(final String callId) {
        final CallSession session = activeSessions.remove(callId);
        if (session != null) {
            session.close();
            LOG.infof("[%s] Call session removed. Remaining active calls: %d", callId, activeSessions.size());
        }
        return session;
    }

    public Collection<CallSession> getActiveSessions() {
        return Collections.unmodifiableCollection(activeSessions.values());
    }

    public int getActiveCallCount() {
        return activeSessions.size();
    }
}
