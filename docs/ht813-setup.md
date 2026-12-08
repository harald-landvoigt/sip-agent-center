# Grandstream HT-813 Configuration Guide

Connect the **FXO port (Blue/Black)** of the Grandstream HT-813 to your physical PSTN landline wall jack so incoming telephone calls are unconditionally forwarded to Quarkus.

*(The FXS handset port is not required for production — see the optional note at the bottom if you want to test locally with a plugged-in analog handset.)*

---

## 1. Basic Network Settings

1. Log into the HT-813 Web UI (default IP obtained via DHCP, default password `admin`).
2. Navigate to **Basic Settings**:
   - Ensure the HT-813 is on the same local subnet as the Quarkus server (or routable without NAT).
   - **Unconditional Call Forward to VOIP**:
     - **User ID**: `9999` (or `agent`)
     - **SIP Server**: `<Quarkus-Host-IP>` (e.g., `192.168.1.10`)
     - **SIP Destination Port**: `5060`
     *(Directs incoming PSTN/FXO calls straight to the Quarkus SIP server.)*

---

## 2. FXO Port Configuration (PSTN Landline Trunk -> AI Agent)

Navigate to the **FXO Port** tab:
- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Host-IP>:5060` (e.g., `192.168.1.10:5060`)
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

## 3. Verification & Live Call Trace

1. Check gateway readiness and active call status:
   ```bash
   curl -s http://localhost:8080/api/calls/status | jq .
   curl -s http://localhost:8080/q/health/ready | jq .
   ```
2. Dial the PSTN landline connected to the FXO port:
   - With `voice.ai.provider=mistral` (default runtime), you will hear the German greeting (`Guten Tag! Wie kann ich Ihnen helfen?`) and live conversational replies.
   - With `voice.ai.provider=echo`, you will hear the welcome chime and crisp 20ms loopback audio — ideal for offline hardware verification without API keys.

### Verified Live Call Trace (HT-813 FXO Forward, `echo` mode)

```text
INFO  [SipUdpServer] SIP Request INVITE (Call-ID: 944058644-5062-1@192.168.1.20) from 192.168.1.20:5062
INFO  [SipUdpServer] Negotiated codec PT 8 with 192.168.1.20:5014
INFO  [RtpEndpointSession] RTP socket bound to port 10000
INFO  [AiVoicePipelineFactory] Selecting AI voice pipeline provider: echo
INFO  [CallSessionManager] Created call session with RTP port 10000, codec PT 8
INFO  [EchoAiVoicePipeline] Starting Echo AI pipeline. Playing welcome chime...
INFO  [SipUdpServer] Sent 200 OK with SDP answer (RTP port: 10000)
INFO  [SipUdpServer] SIP Request ACK from 192.168.1.20:5062
INFO  [SipUdpServer] Call established successfully (ACK received)
INFO  [RtpEndpointSession] Symmetric RTP latched to 192.168.1.20:5014
INFO  [CallSession] Barge-in detected! Flushed outbound RTP queue and notifying AI
INFO  [EchoAiVoicePipeline] Caller speech finished (5920 bytes). Echoing audio back...
INFO  [CallSession] Barge-in detected! Flushed outbound RTP queue and notifying AI
INFO  [EchoAiVoicePipeline] Caller speech finished (12000 bytes). Echoing audio back...
INFO  [SipUdpServer] SIP Request BYE from 192.168.1.20:5062
INFO  [CallSession] Terminating CallSession (duration: 16761 ms)
INFO  [CallSessionManager] Call session removed. Remaining active calls: 0
INFO  [SipUdpServer] Call terminated (BYE processed)
INFO  [RtpEndpointSession] RTP socket closed on port 10000
```

---

## 4. Troubleshooting

- **One-way or silent audio**: Set `VOICE_SIP_ADVERTISED_IP` to the gateway host's LAN IPv4 address and enable **Symmetric RTP** on the HT-813.
- **Calls do not hang up after caller disconnects**: Verify your country-specific **PSTN Disconnect Tone** and enable **Current Disconnect** on the **FXO Port** tab.
- **HTTP `402 Payment Required` in logs**: Ensure `MISTRAL_API_KEY` belongs to a billed Mistral workspace (or set `VOICE_AI_PROVIDER=echo` for offline loopback testing).
- **ATA cannot reach gateway**: Confirm the host firewall allows `5060/UDP` and `10000–10200/UDP` from the ATA's LAN IP.

---

<details>
<summary><strong>Optional: Local Testing via FXS Port (Analog Handset)</strong></summary>

If you want to test the gateway offline without dialing an external phone line, plug an analog phone into the **FXS Port (Green)** and configure the **FXS Port** tab:

- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Host-IP>:5060`
- **SIP Transport**: `UDP`
- **SIP Registration**: `Yes`
- **SIP User ID / Authenticate ID**: `ht813-fxs` *(leave password blank)*
- **Off-Hook Auto-Dial**: `agent` *(dials Quarkus automatically when the handset is lifted)*
- **Preferred Vocoder**: Choice 1 `G.711 A-law` (PCMA), Choice 2 `G.711 u-law` (PCMU)
- **Voice Frames per TX**: `2` (`20ms`), **Symmetric RTP**: `Yes`, **Disable Call-Waiting**: `Yes`, **Jitter Buffer Type**: `Adaptive`

</details>
