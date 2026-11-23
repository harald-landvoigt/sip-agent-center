package com.landvoigtit.api;

import com.landvoigtit.rtp.RtpPortPool;
import com.landvoigtit.session.CallSessionManager;
import com.landvoigtit.sip.SipUdpServer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

@Readiness
@ApplicationScoped
public class VoiceGatewayHealthCheck implements HealthCheck {

    @Inject
    SipUdpServer sipServer;

    @Inject
    CallSessionManager sessionManager;

    @Inject
    RtpPortPool rtpPortPool;

    @Override
    public HealthCheckResponse call() {
        final boolean up = sipServer.isRunning();
        return HealthCheckResponse.named("Voice Gateway SIP & RTP Engine")
                .status(up)
                .withData("sipRunning", up)
                .withData("advertisedIp", sipServer.getAdvertisedIp())
                .withData("activeCalls", sessionManager.getActiveCallCount())
                .withData("availableRtpPorts", rtpPortPool.getAvailablePortCount())
                .build();
    }
}
