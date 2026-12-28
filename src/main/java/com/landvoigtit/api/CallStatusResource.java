package com.landvoigtit.api;

import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.rtp.RtpPortPool;
import com.landvoigtit.session.CallSession;
import com.landvoigtit.session.CallSessionManager;
import com.landvoigtit.sip.SipUdpServer;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

@Path("/api/calls")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class CallStatusResource {

    @Inject
    CallSessionManager sessionManager;

    @Inject
    RtpPortPool rtpPortPool;

    @Inject
    SipUdpServer sipServer;

    @Inject
    VoiceGatewayConfig config;

    public record CallSummary(
            String callId,
            String from,
            String to,
            int payloadType,
            int localRtpPort,
            String remoteRtpHost,
            int remoteRtpPort,
            long durationMs,
            boolean isAiSpeaking
    ) {}

    @GET
    public List<CallSummary> getActiveCalls() {
        final long now = System.currentTimeMillis();
        return sessionManager.getActiveSessions().stream().map(session -> new CallSummary(
                session.getCallId(),
                session.getFrom(),
                session.getTo(),
                session.getPayloadType(),
                session.getRtpSession().getLocalPort(),
                session.getRtpSession().getRemoteHost(),
                session.getRtpSession().getRemotePort(),
                now - session.getStartTimeMs(),
                session.isAiSpeaking()
        )).toList();
    }

    @GET
    @Path("/status")
    public Map<String, Object> getGatewayStatus() {
        return Map.of(
                "sipRunning", sipServer.isRunning(),
                "advertisedIp", sipServer.getAdvertisedIp(),
                "sipPort", config.sip().port(),
                "activeCalls", sessionManager.getActiveCallCount(),
                "availableRtpPorts", rtpPortPool.getAvailablePortCount(),
                "aiProvider", config.ai().provider(),
                "preferredCodec", config.audio().preferredCodec(),
                "bargeInEnabled", config.audio().bargeInEnabled()
        );
    }

    @DELETE
    @Path("/{callId}")
    public Response hangupCall(final @PathParam("callId") String callId) {
        final CallSession session = sessionManager.terminateCallSession(callId);
        if (session != null) {
            return Response.ok(Map.of("message", "Call terminated", "callId", callId)).build();
        }
        return Response.status(Response.Status.NOT_FOUND)
                .entity(Map.of("error", "Call not found", "callId", callId))
                .build();
    }
}
