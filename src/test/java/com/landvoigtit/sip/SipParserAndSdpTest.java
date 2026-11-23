package com.landvoigtit.sip;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class SipParserAndSdpTest {

    @Test
    void testParseRegisterRequest() {
        final String sipRaw = """
                REGISTER sip:192.168.1.150:5060 SIP/2.0\r
                Via: SIP/2.0/UDP 192.168.1.50:5060;branch=z9hG4bK736184920\r
                From: <sip:ht813@192.168.1.150>;tag=382910\r
                To: <sip:ht813@192.168.1.150>\r
                Call-ID: c83719b02a9@192.168.1.50\r
                CSeq: 1 REGISTER\r
                Contact: <sip:ht813@192.168.1.50:5060>\r
                Expires: 3600\r
                Content-Length: 0\r
                \r
                """;

        final SipMessage msg = SipParser.parse(sipRaw);
        assertTrue(msg.isRequest());
        assertEquals("REGISTER", msg.getMethod());
        assertEquals("sip:192.168.1.150:5060", msg.getUri());
        assertEquals("c83719b02a9@192.168.1.50", msg.getCallId());
        assertEquals("<sip:ht813@192.168.1.50:5060>", msg.getContact());
        assertEquals("382910", SipMessage.extractTag(msg.getFrom()));

        final SipMessage resp = SipParser.createResponse(msg, 200, "OK", "local-tag-123");
        assertFalse(resp.isRequest());
        assertEquals(200, resp.getStatusCode());
        assertEquals("c83719b02a9@192.168.1.50", resp.getCallId());
        assertTrue(resp.getTo().contains("tag=local-tag-123"));
        assertEquals("1 REGISTER", resp.getCSeq());
    }

    @Test
    void testParseInviteWithSdpAndNegotiation() {
        final String sdp = """
                v=0\r
                o=GrandstreamHT813 8000 8000 IN IP4 192.168.1.50\r
                s=SIP Call\r
                c=IN IP4 192.168.1.50\r
                t=0 0\r
                m=audio 5004 RTP/AVP 8 0 101\r
                a=rtpmap:8 PCMA/8000\r
                a=rtpmap:0 PCMU/8000\r
                a=rtpmap:101 telephone-event/8000\r
                a=ptime:20\r
                """;

        final String sipRaw = "INVITE sip:agent@192.168.1.150:5060 SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 192.168.1.50:5060;branch=z9hG4bKinvite123\r\n"
                + "From: \"PSTN Call\" <sip:0123456789@192.168.1.150>;tag=caller123\r\n"
                + "To: <sip:agent@192.168.1.150>\r\n"
                + "Call-ID: call-abc-789\r\n"
                + "CSeq: 101 INVITE\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp.getBytes().length + "\r\n"
                + "\r\n"
                + sdp;

        final SipMessage msg = SipParser.parse(sipRaw);
        assertEquals("INVITE", msg.getMethod());
        assertEquals("call-abc-789", msg.getCallId());

        final SdpNegotiator.SdpOffer offer = SdpNegotiator.parseOffer(msg.getBody());
        assertEquals("192.168.1.50", offer.remoteRtpHost());
        assertEquals(5004, offer.remoteRtpPort());
        assertTrue(offer.supportsPayloadType(8));
        assertTrue(offer.supportsPayloadType(0));

        final int negotiatedPt = SdpNegotiator.negotiatePayloadType(offer, "PCMA");
        assertEquals(8, negotiatedPt);

        final String answer = SdpNegotiator.generateAnswer("192.168.1.150", 10002, negotiatedPt, 123456L);
        assertTrue(answer.contains("m=audio 10002 RTP/AVP 8"));
        assertTrue(answer.contains("a=rtpmap:8 PCMA/8000"));
        assertTrue(answer.contains("a=ptime:20"));
    }
}
