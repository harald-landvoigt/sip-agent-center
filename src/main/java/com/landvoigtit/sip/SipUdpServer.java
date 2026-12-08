package com.landvoigtit.sip;

import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.session.CallSession;
import com.landvoigtit.session.CallSessionManager;
import io.quarkus.runtime.Startup;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.datagram.DatagramPacket;
import io.vertx.core.datagram.DatagramSocket;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reactive SIP Server listening on UDP port 5060 using Vert.x DatagramSocket.
 * Implements RFC 3261 signaling for Grandstream HT-813 ATA (REGISTER, OPTIONS, INVITE, ACK, BYE, CANCEL).
 */
@Startup
@ApplicationScoped
public class SipUdpServer {

    private static final Logger LOG = Logger.getLogger(SipUdpServer.class);

    @Inject
    Vertx vertx;

    @Inject
    VoiceGatewayConfig config;

    @Inject
    CallSessionManager sessionManager;

    private DatagramSocket socket;
    private String advertisedIp;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @PostConstruct
    void init() {
        advertisedIp = resolveAdvertisedIp();
        final String host = config.sip().host();
        final int port = config.sip().port();

        socket = vertx.createDatagramSocket();
        socket.listen(port, host).onComplete(ar -> {
            if (ar.succeeded()) {
                running.set(true);
                LOG.infof("SIP UDP Server listening on %s:%d (advertised IP: %s)", host, port, advertisedIp);
                socket.handler(this::handleInboundPacket);
            } else {
                LOG.errorf("Failed to bind SIP UDP Server on %s:%d: %s", host, port, ar.cause().getMessage());
            }
        });
    }

    private void handleInboundPacket(final DatagramPacket packet) {
        try {
            final byte[] bytes = packet.data().getBytes();
            final SipMessage message = SipParser.parse(bytes, 0, bytes.length);

            final String senderHost = packet.sender().host();
            final int senderPort = packet.sender().port();

            if (message.isRequest()) {
                handleSipRequest(message, senderHost, senderPort);
            } else {
                LOG.debugf("Received SIP response: %d %s from %s:%d",
                        message.getStatusCode(), message.getReasonPhrase(), senderHost, senderPort);
            }
        } catch (final Exception e) {
            LOG.warnf("Error parsing incoming SIP datagram from %s:%d: %s",
                    packet.sender().host(), packet.sender().port(), e.getMessage());
        }
    }

    private void handleSipRequest(final SipMessage request, final String senderHost, final int senderPort) {
        final String method = request.getMethod();
        final String callId = request.getCallId();

        LOG.infof("SIP Request %s (Call-ID: %s) from %s:%d", method, callId, senderHost, senderPort);

        switch (method) {
            case "REGISTER" -> handleRegister(request, senderHost, senderPort);
            case "OPTIONS" -> handleOptions(request, senderHost, senderPort);
            case "INVITE" -> handleInvite(request, senderHost, senderPort);
            case "ACK" -> handleAck(request);
            case "BYE" -> handleBye(request, senderHost, senderPort);
            case "CANCEL" -> handleCancel(request, senderHost, senderPort);
            default -> {
                LOG.warnf("Unsupported SIP method '%s' from %s:%d", method, senderHost, senderPort);
                final SipMessage notAllowed = SipParser.createResponse(request, 405, "Method Not Allowed", null);
                sendResponse(notAllowed, senderHost, senderPort);
            }
        }
    }

    private void handleRegister(final SipMessage request, final String senderHost, final int senderPort) {
        final SipMessage response = SipParser.createResponse(request, 200, "OK", "reg-" + System.currentTimeMillis());
        if (request.getContact() != null) {
            response.setHeader("Contact", request.getContact());
        }
        final String expires = request.getHeader("Expires");
        response.setHeader("Expires", (expires != null) ? expires : "3600");
        sendResponse(response, senderHost, senderPort);
        LOG.infof("Registered SIP endpoint: %s from %s:%d", request.getFrom(), senderHost, senderPort);
    }

    private void handleOptions(final SipMessage request, final String senderHost, final int senderPort) {
        final SipMessage response = SipParser.createResponse(request, 200, "OK", null);
        response.setHeader("Allow", "INVITE, ACK, CANCEL, BYE, OPTIONS, REGISTER");
        sendResponse(response, senderHost, senderPort);
    }

    private void handleInvite(final SipMessage request, final String senderHost, final int senderPort) {
        // Send 100 Trying immediately
        final SipMessage trying = SipParser.createResponse(request, 100, "Trying", null);
        sendResponse(trying, senderHost, senderPort);

        final String callId = request.getCallId();
        final String from = request.getFrom();
        final String to = request.getTo();

        // Parse SDP offer
        final SdpNegotiator.SdpOffer offer = SdpNegotiator.parseOffer(request.getBody());
        final String remoteRtpHost = "0.0.0.0".equals(offer.remoteRtpHost()) ? senderHost : offer.remoteRtpHost();
        final int remoteRtpPort = offer.remoteRtpPort();

        final int negotiatedPt = SdpNegotiator.negotiatePayloadType(offer, config.audio().preferredCodec());
        LOG.infof("[%s] Negotiated codec PT %d with %s:%d", callId, negotiatedPt, remoteRtpHost, remoteRtpPort);

        // Initiate session
        sessionManager.initiateCallSession(callId, from, to, remoteRtpHost, remoteRtpPort, negotiatedPt)
                .thenAccept(callSession -> {
                    // Build 200 OK with SDP answer
                    final SipMessage ok = SipParser.createResponse(request, 200, "OK", callSession.getLocalTag());
                    if (request.getContact() != null) {
                        ok.setHeader("Contact", "<sip:" + advertisedIp + ":" + config.sip().port() + ">");
                    }
                    ok.setHeader("Content-Type", "application/sdp");

                    final String sdpAnswer = SdpNegotiator.generateAnswer(
                            advertisedIp,
                            callSession.getRtpSession().getLocalPort(),
                            negotiatedPt,
                            System.currentTimeMillis()
                    );
                    ok.setBody(sdpAnswer);

                    sendResponse(ok, senderHost, senderPort);
                    LOG.infof("[%s] Sent 200 OK with SDP answer (RTP port: %d)", callId, callSession.getRtpSession().getLocalPort());
                })
                .exceptionally(ex -> {
                    LOG.errorf("[%s] Failed to initiate call session: %s", callId, ex.getMessage());
                    final SipMessage busy = SipParser.createResponse(request, 486, "Busy Here", null);
                    sendResponse(busy, senderHost, senderPort);
                    return null;
                });
    }

    private void handleAck(final SipMessage request) {
        final String callId = request.getCallId();
        final CallSession session = sessionManager.getSession(callId);
        if (session != null) {
            LOG.infof("[%s] Call established successfully (ACK received)", callId);
        } else {
            LOG.warnf("[%s] Received ACK for unknown session", callId);
        }
    }

    private void handleBye(final SipMessage request, final String senderHost, final int senderPort) {
        final String callId = request.getCallId();
        sessionManager.terminateCallSession(callId);

        final SipMessage ok = SipParser.createResponse(request, 200, "OK", null);
        sendResponse(ok, senderHost, senderPort);
        LOG.infof("[%s] Call terminated (BYE processed)", callId);
    }

    private void handleCancel(final SipMessage request, final String senderHost, final int senderPort) {
        final String callId = request.getCallId();
        sessionManager.terminateCallSession(callId);

        final SipMessage ok = SipParser.createResponse(request, 200, "OK", null);
        sendResponse(ok, senderHost, senderPort);
    }

    private void sendResponse(final SipMessage response, final String destHost, final int destPort) {
        if (socket == null) return;
        final String text = response.toSipString();
        socket.send(Buffer.buffer(text), destPort, destHost).onComplete(ar -> {
            if (ar.failed()) {
                LOG.warnf("Failed to send SIP response to %s:%d: %s", destHost, destPort, ar.cause().getMessage());
            }
        });
    }

    private String resolveAdvertisedIp() {
        if (config.sip().advertisedIp().isPresent() && !config.sip().advertisedIp().get().isBlank()) {
            return config.sip().advertisedIp().get();
        }

        try {
            final Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                final NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;

                final Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    final InetAddress addr = addresses.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (final Exception e) {
            LOG.warnf("Could not auto-detect host IP: %s", e.getMessage());
        }
        return "127.0.0.1";
    }

    @PreDestroy
    void shutdown() {
        if (running.compareAndSet(true, false) && socket != null) {
            socket.close().onComplete(ar -> LOG.info("SIP UDP Server stopped"));
        }
    }

    public boolean isRunning() { return running.get(); }
    public String getAdvertisedIp() { return advertisedIp; }
}
