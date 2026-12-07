# Grandstream HT-813 Configuration Guide

The Grandstream HT-813 Analog Telephone Adapter (ATA) provides two telephony ports:
1. **FXS Port (Green)**: Connects to an analog phone handset. Lifting the handset dials the AI agent directly.
2. **FXO Port (Blue/Black)**: Connects to the physical PSTN landline wall jack. Incoming telephone rings are unconditionally forwarded to Quarkus.

---

## 1. Basic Network Settings

1. Log into the HT-813 Web UI (default IP obtained via DHCP, default password `admin`).
2. Navigate to **Basic Settings**:
   - Ensure the HT-813 is on the same local subnet as the Quarkus server (or routable without NAT).
   - **Unconditional Call Forward to VOIP**:
     - **User ID**: `9999` (or `agent`)
     - **SIP Server**: `<Quarkus-Host-IP>` (e.g., `192.168.1.121`)
     - **SIP Destination Port**: `5060`
     *(Directs incoming PSTN/FXO calls straight to the Quarkus SIP server.)*

---

## 2. FXO Port Configuration (PSTN Landline Trunk -> AI Agent)

Navigate to the **FXO Port** tab:
- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Host-IP>:5060` (e.g., `192.168.1.121:5060`)
- **SIP Transport**: `UDP`
- **SIP User ID**: `ht813-fxo`
- **Authenticate ID**: `ht813-fxo`
- **Outgoing Call without Registration**: `Yes`
- **Preferred Vocoder**:
  - Choice 1: `G.711 A-law` (PCMA)
  - Choice 2: `G.711 u-law` (PCMU)
- **Voice Frames per TX**: `2` *(corresponds to `20ms` ptime: 2 x 10ms = 20ms / 160 bytes)*
- **Symmetric RTP**: `Yes`
- **Number of Rings Before Pickup**: `2` *(allows Caller ID reception from the PSTN line before forwarding)*
- **PSTN Ring Thru FXS**: `No` *(or `Yes` if you want the analog handset on FXS to ring simultaneously)*
- **Stage Method (1/2)**: `1` *(direct 1-stage dialing, no second dial tone)*
- **PSTN Disconnect Tone Detection**:
  - **Enable Current Disconnect**: `Yes` (Threshold: `100` ms)
  - **Enable PSTN Disconnect Tone Detection**: `Yes`
  - **PSTN Disconnect Tone**: `f1=420@-32,f2=420@-32,c=400/400;` *(standard 420Hz Austrian / European busy tone for immediate SIP `BYE` generation when the caller hangs up)*
- **AC Termination Model**: Country-based (e.g. `AUSTRIA` or `GERMANY`) or `600R -- 600 ohms`

---

## 3. FXS Port Configuration (Analog Handset -> AI Agent)

Navigate to the **FXS Port** tab:
- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Host-IP>:5060` (e.g., `192.168.1.121:5060`)
- **SIP Transport**: `UDP`
- **SIP Registration**: `Yes` *(HT-813 registers with Quarkus)*
- **SIP User ID**: `ht813-fxs`
- **Authenticate ID**: `ht813-fxs`
- **Authenticate Password**: *(leave blank or arbitrary string)*
- **Off-Hook Auto-Dial**: `agent` *(or `100` — automatically dials Quarkus when the handset is lifted)*
- **Voice Frames per TX**: `2` *(corresponds to `20ms` / 160 bytes)*
- **Preferred Vocoder**:
  - Choice 1: `G.711 A-law` (PCMA)
  - Choice 2: `G.711 u-law` (PCMU)
- **Disable Call-Waiting**: `Yes`
- **Symmetric RTP**: `Yes`
- **Jitter Buffer Type**: `Adaptive`

---

## 4. Verification & Live Call Trace

1. Check gateway readiness and active call status:
   ```bash
   curl -s http://localhost:8080/api/calls/status | jq .
   curl -s http://localhost:8080/q/health/ready | jq .
   ```
2. Pick up the handset on the FXS port or dial the PSTN landline on the FXO port:
   - With `voice.ai.provider=mistral` (default runtime), you will hear the German greeting (`Guten Tag! Wie kann ich Ihnen helfen?`) and live conversational replies.
   - With `voice.ai.provider=echo`, you will hear the welcome chime and crisp 20ms loopback audio — ideal for offline hardware verification without API keys.

### Verified Live Call Trace (HT-813 FXO Forward, `echo` mode)

```text
INFO  [SipUdpServer] SIP Request INVITE (Call-ID: 944058644-5062-1@BJC.BGI.B.DI) from 192.168.1.38:5062
INFO  [SipUdpServer] Negotiated codec PT 8 with 192.168.1.38:5014
INFO  [RtpEndpointSession] RTP socket bound to port 10000
INFO  [AiVoicePipelineFactory] Selecting AI voice pipeline provider: echo
INFO  [CallSessionManager] Created call session with RTP port 10000, codec PT 8
INFO  [EchoAiVoicePipeline] Starting Echo AI pipeline. Playing welcome chime...
INFO  [SipUdpServer] Sent 200 OK with SDP answer (RTP port: 10000)
INFO  [SipUdpServer] SIP Request ACK from 192.168.1.38:5062
INFO  [SipUdpServer] Call established successfully (ACK received)
INFO  [RtpEndpointSession] Symmetric RTP latched to 192.168.1.38:5014
INFO  [CallSession] Barge-in detected! Flushed outbound RTP queue and notifying AI
INFO  [EchoAiVoicePipeline] Caller speech finished (5920 bytes). Echoing audio back...
INFO  [CallSession] Barge-in detected! Flushed outbound RTP queue and notifying AI
INFO  [EchoAiVoicePipeline] Caller speech finished (12000 bytes). Echoing audio back...
INFO  [SipUdpServer] SIP Request BYE from 192.168.1.38:5062
INFO  [CallSession] Terminating CallSession (duration: 16761 ms)
INFO  [CallSessionManager] Call session removed. Remaining active calls: 0
INFO  [SipUdpServer] Call terminated (BYE processed)
INFO  [RtpEndpointSession] RTP socket closed on port 10000
```
