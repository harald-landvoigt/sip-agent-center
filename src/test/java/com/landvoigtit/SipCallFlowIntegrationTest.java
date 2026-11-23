package com.landvoigtit;

import com.landvoigtit.audio.G711Codec;
import com.landvoigtit.rtp.RtpPacket;
import com.landvoigtit.sip.SdpNegotiator;
import com.landvoigtit.sip.SipMessage;
import com.landvoigtit.sip.SipParser;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
public class SipCallFlowIntegrationTest {

    @Test
    void testEndToEndCallFlow() throws Exception {
        final int sipPort = 5060;
        final InetAddress localhost = InetAddress.getByName("127.0.0.1");

        try (final DatagramSocket sipClient = new DatagramSocket();
             final DatagramSocket rtpClient = new DatagramSocket()) {

            sipClient.setSoTimeout(3000);
            rtpClient.setSoTimeout(3000);

            final int clientRtpPort = rtpClient.getLocalPort();
            final String callId = "integration-call-" + System.currentTimeMillis();

            // 1. Send REGISTER
            final String regSip = "REGISTER sip:127.0.0.1:5060 SIP/2.0\r\n"
                    + "Via: SIP/2.0/UDP 127.0.0.1:" + sipClient.getLocalPort() + ";branch=z9hG4bKreg1\r\n"
                    + "From: <sip:test-ht813@127.0.0.1>;tag=tag-reg\r\n"
                    + "To: <sip:test-ht813@127.0.0.1>\r\n"
                    + "Call-ID: reg-id-" + System.currentTimeMillis() + "\r\n"
                    + "CSeq: 1 REGISTER\r\n"
                    + "Contact: <sip:test-ht813@127.0.0.1:" + sipClient.getLocalPort() + ">\r\n"
                    + "Content-Length: 0\r\n\r\n";

            final byte[] regBytes = regSip.getBytes(StandardCharsets.UTF_8);
            sipClient.send(new DatagramPacket(regBytes, regBytes.length, localhost, sipPort));

            final byte[] buffer = new byte[2048];
            final DatagramPacket respPacket = new DatagramPacket(buffer, buffer.length);
            sipClient.receive(respPacket);

            final SipMessage regResponse = SipParser.parse(respPacket.getData(), 0, respPacket.getLength());
            assertEquals(200, regResponse.getStatusCode());
            assertEquals("OK", regResponse.getReasonPhrase());

            // 2. Send INVITE with SDP
            final String sdpOffer = "v=0\r\n"
                    + "o=TestCaller 1000 1000 IN IP4 127.0.0.1\r\n"
                    + "s=Integration Test\r\n"
                    + "c=IN IP4 127.0.0.1\r\n"
                    + "t=0 0\r\n"
                    + "m=audio " + clientRtpPort + " RTP/AVP 8 0\r\n"
                    + "a=rtpmap:8 PCMA/8000\r\n"
                    + "a=rtpmap:0 PCMU/8000\r\n"
                    + "a=ptime:20\r\n";

            final String inviteSip = "INVITE sip:agent@127.0.0.1:5060 SIP/2.0\r\n"
                    + "Via: SIP/2.0/UDP 127.0.0.1:" + sipClient.getLocalPort() + ";branch=z9hG4bKinv1\r\n"
                    + "From: \"Test Caller\" <sip:01234@127.0.0.1>;tag=caller-tag-456\r\n"
                    + "To: <sip:agent@127.0.0.1>\r\n"
                    + "Call-ID: " + callId + "\r\n"
                    + "CSeq: 2 INVITE\r\n"
                    + "Contact: <sip:01234@127.0.0.1:" + sipClient.getLocalPort() + ">\r\n"
                    + "Content-Type: application/sdp\r\n"
                    + "Content-Length: " + sdpOffer.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n"
                    + sdpOffer;

            final byte[] inviteBytes = inviteSip.getBytes(StandardCharsets.UTF_8);
            sipClient.send(new DatagramPacket(inviteBytes, inviteBytes.length, localhost, sipPort));

            // Receive responses (100 Trying, then 200 OK)
            final List<SipMessage> responses = new ArrayList<>();
            while (responses.stream().noneMatch(r -> r.getStatusCode() == 200)) {
                final DatagramPacket p = new DatagramPacket(new byte[2048], 2048);
                sipClient.receive(p);
                responses.add(SipParser.parse(p.getData(), 0, p.getLength()));
            }

            final SipMessage okResponse = responses.stream().filter(r -> r.getStatusCode() == 200).findFirst().orElseThrow();
            assertEquals(200, okResponse.getStatusCode());
            assertNotNull(okResponse.getBody());

            final SdpNegotiator.SdpOffer answerOffer = SdpNegotiator.parseOffer(okResponse.getBody());
            final int serverRtpPort = answerOffer.remoteRtpPort();
            assertTrue(serverRtpPort >= 10000 && serverRtpPort <= 10200, "Server RTP port out of pool: " + serverRtpPort);

            // 3. Send ACK
            final String toWithTag = okResponse.getTo();
            final String ackSip = "ACK sip:agent@127.0.0.1:5060 SIP/2.0\r\n"
                    + "Via: SIP/2.0/UDP 127.0.0.1:" + sipClient.getLocalPort() + ";branch=z9hG4bKack1\r\n"
                    + "From: \"Test Caller\" <sip:01234@127.0.0.1>;tag=caller-tag-456\r\n"
                    + "To: " + toWithTag + "\r\n"
                    + "Call-ID: " + callId + "\r\n"
                    + "CSeq: 2 ACK\r\n"
                    + "Content-Length: 0\r\n\r\n";
            final byte[] ackBytes = ackSip.getBytes(StandardCharsets.UTF_8);
            sipClient.send(new DatagramPacket(ackBytes, ackBytes.length, localhost, sipPort));

            // 4. Verify Active Call via REST
            RestAssured.given()
                    .when().get("/api/calls")
                    .then()
                    .statusCode(200)
                    .body("size()", greaterThanOrEqualTo(1))
                    .body("[0].callId", equalTo(callId))
                    .body("[0].localRtpPort", equalTo(serverRtpPort));

            // 5. Send an RTP packet to Quarkus RTP port
            final byte[] audioPayload = new byte[160];
            java.util.Arrays.fill(audioPayload, G711Codec.PCMA_SILENCE);
            final RtpPacket clientRtp = new RtpPacket(8, 1, 160L, 0xABCDEF, audioPayload);
            final byte[] rtpBytes = clientRtp.encode();
            rtpClient.send(new DatagramPacket(rtpBytes, rtpBytes.length, localhost, serverRtpPort));

            // 6. Receive RTP packet from Quarkus pacer
            final byte[] rtpBuffer = new byte[512];
            final DatagramPacket rtpInPacket = new DatagramPacket(rtpBuffer, rtpBuffer.length);
            rtpClient.receive(rtpInPacket);

            final RtpPacket serverRtp = RtpPacket.decode(rtpInPacket.getData(), 0, rtpInPacket.getLength());
            assertEquals(8, serverRtp.getPayloadType());
            assertEquals(160, serverRtp.getPayload().length);

            // 7. Send BYE to terminate call
            final String byeSip = "BYE sip:agent@127.0.0.1:5060 SIP/2.0\r\n"
                    + "Via: SIP/2.0/UDP 127.0.0.1:" + sipClient.getLocalPort() + ";branch=z9hG4bKbye1\r\n"
                    + "From: \"Test Caller\" <sip:01234@127.0.0.1>;tag=caller-tag-456\r\n"
                    + "To: " + toWithTag + "\r\n"
                    + "Call-ID: " + callId + "\r\n"
                    + "CSeq: 3 BYE\r\n"
                    + "Content-Length: 0\r\n\r\n";
            final byte[] byeBytes = byeSip.getBytes(StandardCharsets.UTF_8);
            sipClient.send(new DatagramPacket(byeBytes, byeBytes.length, localhost, sipPort));

            final DatagramPacket byeRespPacket = new DatagramPacket(new byte[1024], 1024);
            sipClient.receive(byeRespPacket);
            final SipMessage byeResp = SipParser.parse(byeRespPacket.getData(), 0, byeRespPacket.getLength());
            assertEquals(200, byeResp.getStatusCode());

            // 8. Verify Call terminated in REST
            RestAssured.given()
                    .when().get("/api/calls")
                    .then()
                    .statusCode(200)
                    .body("size()", equalTo(0));
        }
    }
}
