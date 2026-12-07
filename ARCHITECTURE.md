# High-Level Architecture: Connecting Grandstream HT-813 to a Quarkus AI Voice Agent

This document outlines the system architecture for bridging a **Grandstream HT-813 Analog Telephone Adapter (FXS/FXO)** directly with an **EU-centric Quarkus telephony and AI orchestration pipeline** (**Mistral AI** for production voice and **Echo** for offline loopback testing; see [ADR-0008](docs/adr/0008-eu-centric-ai-pipelines-remove-openai.md)). This design eliminates third-party telephony stacks (such as Asterisk or FreePBX) by terminating SIP signaling and RTP media natively inside Quarkus, enabling real-time, low-latency, bidirectional voice interaction with an LLM agent.

For the rationale, decision drivers, and trade-offs behind key architectural choices, see the [Architecture Decision Records (ADRs)](docs/adr/README.md).

---

## 1. System Overview

```mermaid
flowchart TD
    subgraph HardwareEdge ["Hardware Edge"]
        PSTN["PSTN Landline Trunk"] -->|FXO Port| ATA["Grandstream HT-813 Gateway"]
        Phone["Analog Handset / Base"] -->|FXS Port| ATA
    end

    subgraph QuarkusCore ["Quarkus Voice Gateway Core"]
        ATA -->|"SIP Signaling (UDP 5060)"| SIP["SIP Controller (Vert.x UDP)"]
        ATA <-->|"RTP Audio (UDP 10000-10200, 20ms PCMA/PCMU)"| RTP["RTP Media Engine (Vert.x UDP)"]
        
        SIP -->|"Call Lifecycle (INVITE/BYE)"| SESS["Call Session & Audio Router"]
        RTP <-->|"160B / 20ms Audio Frames"| SESS
        
        subgraph AudioDSP ["Audio Processing & VAD"]
            SESS --> DSP["G.711 PCMA/PCMU <-> PCM16 Transcoder"]
            DSP --> VAD["Voice Activity & Barge-In Detector"]
        end
    end

    subgraph AICloud ["AI Voice Pipeline"]
        SESS <-->|"WebSockets / SSE (Audio Streams + Control)"| AI["Mistral Realtime (STT WS -> Chat SSE -> TTS WS) / Echo"]
    end
```

---

## 2. Call Signaling & Real-Time Media Sequence

```mermaid
sequenceDiagram
    autonumber
    participant HT as Grandstream HT-813 (FXS/FXO)
    participant SIP as SipUdpServer (UDP 5060)
    participant SESS as CallSessionManager / CallSession
    participant RTP as RtpEndpointSession (Dynamic Port)
    participant AI as AiVoiceSession (Mistral / Echo)

    HT->>SIP: REGISTER sip:quarkus-ip:5060
    SIP-->>HT: 200 OK (Expires: 3600)

    Note over HT,SIP: Call Origination (PSTN Ring or Handset Off-Hook)
    HT->>SIP: INVITE sip:agent@quarkus-ip:5060 (SDP: PCMA/8000, PCMU/8000)
    SIP-->>HT: 100 Trying
    SIP->>SESS: initiateCallSession(callId, remoteRtpHost, remoteRtpPort, codec)
    SESS->>RTP: bind dynamic UDP port (e.g. 10000) & start 20ms pacer
    SESS->>AI: start(callSession)
    SIP-->>HT: 200 OK (SDP: selected PCMA/PCMU, local RTP port)
    HT->>SIP: ACK

    par Bidirectional 20ms Media Streaming
        HT->>RTP: RTP Inbound (160B G.711 frame)
        RTP->>SESS: onInboundRtpAudio(g711Payload)
        SESS->>SESS: G711 -> PCM16 + evaluate VAD
        alt Barge-In Detected (Caller speaks while AI is playing)
            SESS->>RTP: flushOutboundAudio()
            SESS->>AI: onBargeIn()
        end
        SESS->>AI: onCallerAudio(g711, pcm16, vadState)
        AI-->>SESS: sendOutboundPcm16Audio / sendOutboundG711Audio
        SESS->>RTP: enqueueOutboundAudio(160B frames)
        RTP-->>HT: Paced RTP Packet every 20,000,000 ns (PT 8/0)
    end

    Note over HT,SIP: Call Termination
    HT->>SIP: BYE
    SIP->>SESS: terminateCallSession(callId)
    SESS->>RTP: close() & release UDP port
    SESS->>AI: close() AI session
    SIP-->>HT: 200 OK
```

---

## 3. Core Component Architecture

The implementation is organized into modular packages under `src/main/java/com/landvoigtit/`:

### 3.1 SIP Controller (`com.landvoigtit.sip`)
- **[`SipUdpServer`](src/main/java/com/landvoigtit/sip/SipUdpServer.java)**: Quarkus `@Startup` reactive UDP listener on port `5060` via Vert.x `DatagramSocket`. Handles RFC 3261 `REGISTER`, `OPTIONS` (keep-alives), `INVITE`, `ACK`, `BYE`, and `CANCEL`. Auto-detects the host's LAN IP or uses `voice.sip.advertised-ip`.
- **[`SipParser`](src/main/java/com/landvoigtit/sip/SipParser.java)** & **[`SipMessage`](src/main/java/com/landvoigtit/sip/SipMessage.java)**: Zero-dependency parser and RFC 3261 response factory preserving `Via` branch parameters and `From`/`To` dialog tags.
- **[`SdpNegotiator`](src/main/java/com/landvoigtit/sip/SdpNegotiator.java)**: Parses incoming SDP media descriptions (`c=IN IP4`, `m=audio <port> RTP/AVP <pt...>`, `a=rtpmap`), selects preferred codec (PCMA PT 8 or PCMU PT 0), and generates compliant SDP answers with `a=ptime:20` and `a=sendrecv`.

### 3.2 RTP Media Engine (`com.landvoigtit.rtp`)
- **[`RtpPacket`](src/main/java/com/landvoigtit/rtp/RtpPacket.java)**: Encodes and decodes standard 12-byte RFC 3550 RTP headers (`V=2`, `PT`, `SeqNum`, `Timestamp`, `SSRC`) and media payloads.
- **[`RtpPortPool`](src/main/java/com/landvoigtit/rtp/RtpPortPool.java)**: Thread-safe dynamic port allocator reserving even UDP ports in range `10000-10200`.
- **[`RtpEndpointSession`](src/main/java/com/landvoigtit/rtp/RtpEndpointSession.java)**: Per-call reactive UDP datagram socket with:
  - **Symmetric RTP auto-latching**: Dynamically updates the remote destination to the source IP/port of the first incoming audio packet.
  - **Strict 20ms driftless pacer**: Uses high-precision `System.nanoTime()` pacing (`20_000_000 ns`) to transmit exactly one 160-byte frame per 20ms interval (or comfort silence `0xD5`/`0xFF` when idle) without cumulative OS timer jitter.
  - **Barge-in queue flush**: Instantly purges queued outbound audio packets when caller interruption occurs.

### 3.3 Audio DSP & Voice Activity Detection (`com.landvoigtit.audio`)
- **[`G711Codec`](src/main/java/com/landvoigtit/audio/G711Codec.java)**: Fast ITU-T G.711 A-law (`PCMA`) and $\mu$-law (`PCMU`) lookup-table transcoders to/from 16-bit linear PCM (`8kHz`).
- **[`PcmResampler`](src/main/java/com/landvoigtit/audio/PcmResampler.java)** & **[`PcmCodec`](src/main/java/com/landvoigtit/audio/PcmCodec.java)**: Resampler using linear interpolation for upsampling (`8kHz` $\rightarrow$ `16kHz`) and box-averaging decimation for integer downsampling ratios (`24kHz` $\rightarrow$ `8kHz`) to reduce aliasing, paired with chunk-boundary-safe encoders/decoders for both `pcm_s16le` (STT input) and `pcm_f32le` (Mistral TTS output).
- **[`VoiceActivityDetector`](src/main/java/com/landvoigtit/audio/VoiceActivityDetector.java)**: RMS energy detector with hysteresis and silence hangover timer tracking states (`SILENCE`, `SPEECH_STARTED`, `SPEECH_ACTIVE`, `SPEECH_ENDED`).

### 3.4 Call Session, RAG & AI Orchestration (`com.landvoigtit.session`, `com.landvoigtit.ai`)
- **[`CallSessionManager`](src/main/java/com/landvoigtit/session/CallSessionManager.java)**, **[`CallSession`](src/main/java/com/landvoigtit/session/CallSession.java)** & **[`ConversationSessionLogger`](src/main/java/com/landvoigtit/session/ConversationSessionLogger.java)**: Maintains call state, bridges SIP signaling with RTP sessions, coordinates VAD, drives the AI pipeline, and optionally writes per-call JSONL conversation and RAG audit logs on a dedicated background writer thread (`session-log-writer`).
- **[`AiVoiceSession`](src/main/java/com/landvoigtit/ai/AiVoiceSession.java)** & **[`AiVoicePipelineFactory`](src/main/java/com/landvoigtit/ai/AiVoicePipelineFactory.java)**: Pluggable provider seam focused on EU-centric backends ([ADR-0004](docs/adr/0004-vad-gated-cascaded-mistral-pipeline.md), [ADR-0008](docs/adr/0008-eu-centric-ai-pipelines-remove-openai.md)), selecting between `mistral` (default runtime) and `echo` (local loopback / `%test`).
- **[`FileSystemMarkdownRetriever`](src/main/java/com/landvoigtit/ai/knowledge/FileSystemMarkdownRetriever.java)** & **[`MarkdownSectionScorer`](src/main/java/com/landvoigtit/ai/knowledge/MarkdownSectionScorer.java)** (`com.landvoigtit.ai.knowledge`): Implements the async [`KnowledgeRetriever`](src/main/java/com/landvoigtit/ai/knowledge/KnowledgeRetriever.java) seam ([ADR-0007](docs/adr/0007-on-demand-markdown-section-retrieval.md)). Runs per-turn streaming filesystem scans on named virtual threads (`md-rag-*`), never preloading `.md` files into memory and immediately reflecting external disk edits.
- **[`MistralVoicePipeline`](src/main/java/com/landvoigtit/ai/mistral/MistralVoicePipeline.java)** (`com.landvoigtit.ai.mistral`): Non-blocking cascaded realtime pipeline (with Vert.x `WebSocketClientOptions` sized to `4 MB` max frame / `8 MB` max message to accommodate large streaming TTS audio deltas) combining:
  - **[`MistralRealtimeSttSession`](src/main/java/com/landvoigtit/ai/mistral/MistralRealtimeSttSession.java)**: Pre-warmed, VAD-gated WebSocket client for `/v1/audio/transcriptions/realtime` (`voxtral-mini-transcribe-realtime-3`, `16kHz pcm_s16le`, default German `de`), sending audio only during active caller speech (`$0` billed during silence).
  - **[`MistralChatStreamClient`](src/main/java/com/landvoigtit/ai/mistral/MistralChatStreamClient.java)** & **[`MistralPromptComposer`](src/main/java/com/landvoigtit/ai/mistral/MistralPromptComposer.java)**: Streams SSE token deltas from `POST /v1/chat/completions` (`mistral-small-latest`) using a spoken-telephony system prompt, optional static context, transient per-turn retrieved Markdown sections (`composeTurnSystemPrompt`), and bounded per-call turn history.
  - **[`MistralRealtimeTtsSession`](src/main/java/com/landvoigtit/ai/mistral/MistralRealtimeTtsSession.java)**: Persistent WebSocket client for `/v1/audio/speech/realtime?model=voxtral-mini-tts-3-0` (configures `session.update` with `voice_id` default `voice_481` *Heidi* and `response_format: "pcm"`, streams tokens via `input_text.append` using `"text"`). Speaks an initial German TTS greeting upon call pickup, decodes inbound `24kHz` mono `pcm_f32le` deltas to `8kHz` telephony PCM via `LittleEndianFloat32PcmStreamDecoder`, logs close codes/reasons, automatically reconnects and replays an unstarted turn once if the socket closes unexpectedly, and rotates/resets cleanly on caller barge-in.
- **[`EchoAiVoicePipeline`](src/main/java/com/landvoigtit/ai/EchoAiVoicePipeline.java)**: Built-in loopback pipeline for offline and local LAN verification. Plays a welcome chime upon connection and echoes the caller's spoken audio bursts back over RTP.

### 3.5 Management & Diagnostics (`com.landvoigtit.api`)
- **[`CallStatusResource`](src/main/java/com/landvoigtit/api/CallStatusResource.java)**: REST endpoints:
  - `GET /api/calls`: List active calls, duration, negotiated codec, and RTP ports.
  - `GET /api/calls/status`: Gateway overview (server status, IP, port pool utilization).
  - `DELETE /api/calls/{callId}`: Administrative hangup.
- **[`VoiceGatewayHealthCheck`](src/main/java/com/landvoigtit/api/VoiceGatewayHealthCheck.java)**: MicroProfile health and readiness probe at `/q/health/ready`.

---

## 4. Grandstream HT-813 Configuration Guide

The Grandstream HT-813 has two telephony ports:
1. **FXS Port (Green)**: Connects to an analog phone handset. Lifting the handset dials the AI agent directly.
2. **FXO Port (Blue/Black)**: Connects to the physical PSTN landline wall jack. Incoming telephone rings are unconditionally forwarded to Quarkus.

### 4.1 Basic Network Settings
1. Log into the HT-813 Web UI (default IP obtained via DHCP, default password `admin`).
2. Navigate to **Basic Settings**:
   - Ensure the HT-813 is on the same local subnet as the Quarkus server (or routable without NAT).
   - **Unconditional Call Forward to VOIP**:
     - **User ID**: `9999` (or `agent`)
     - **SIP Server**: `<Quarkus-Host-IP>` (e.g., `192.168.1.121`)
     - **SIP Destination Port**: `5060`
     *(This is the primary setting in Basic Settings that directs incoming PSTN/FXO calls directly to the Quarkus SIP server).*

### 4.2 FXS Port Configuration (Analog Phone -> AI Agent)
Navigate to the **FXS Port** tab:
- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Host-IP>:5060` (e.g. `192.168.1.121:5060`)
- **SIP Transport**: `UDP`
- **SIP Registration**: `Yes` (HT-813 will register with Quarkus)
- **SIP User ID**: `ht813-fxs`
- **Authenticate ID**: `ht813-fxs`
- **Authenticate Password**: (leave blank or arbitrary string)
- **Off-Hook Auto-Dial**: `agent` (or `100` — automatically calls the Quarkus gateway as soon as the handset is picked up)
- **Voice Frames per TX**: `2` (corresponds to `20ms` ptime: 2 x 10ms = 20ms / 160 bytes)
- **Preferred Vocoder**:
  - Choice 1: `G.711 A-law` (PCMA)
  - Choice 2: `G.711 u-law` (PCMU)
- **Disable Call-Waiting**: `Yes`
- **Symmetric RTP**: `Yes`
- **Jitter Buffer Type**: `Adaptive`

### 4.3 FXO Port Configuration (PSTN Landline Trunk -> AI Agent)
Navigate to the **FXO Port** tab:
- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Host-IP>:5060` (e.g., `192.168.1.121`)
- **SIP Transport**: `UDP`
- **SIP User ID**: `ht813-fxo`
- **Authenticate ID**: `ht813-fxo`
- **Outgoing Call without Registration**: `Yes`
- **Preferred Vocoder**:
  - Choice 1: `G.711 A-law` (PCMA)
  - Choice 2: `G.711 u-law` (PCMU)
- **Voice Frames per TX**: `2` (20ms / 160 bytes)
- **Symmetric RTP**: `Yes`
- **Number of Rings Before Pickup**: `2` (allows Caller ID reception from the PSTN line before forwarding)
- **PSTN Ring Thru FXS**: `No` (or `Yes` if you want the analog handset on FXS to ring simultaneously)
- **Stage Method (1/2)**: `1` (Direct 1-stage dialing, no second dial tone)
- **PSTN Disconnect Tone Detection**:
  - **Enable Current Disconnect**: `Yes` (Threshold: `100` ms)
  - **Enable PSTN Disconnect Tone Detection**: `Yes`
  - **PSTN Disconnect Tone**: `f1=420@-32,f2=420@-32,c=400/400;` (standard 420Hz Austrian / European busy tone for immediate SIP BYE generation when caller hangs up)
- **AC Termination Model**: Country-based (e.g. `AUSTRIA` or `GERMANY`) or `600R -- 600 ohms`

---

## 5. Configuration & Testing

### 5.1 Gateway Configuration (`application.properties`)
```properties
# Quarkus Voice Gateway Configuration
quarkus.http.port=8080

# SIP Signaling
voice.sip.host=0.0.0.0
voice.sip.port=5060
# Optional: Set explicitly if behind Docker or NAT
# voice.sip.advertised-ip=192.168.1.150

# RTP Media Engine
voice.rtp.port-min=10000
voice.rtp.port-max=10200
voice.rtp.ptime-ms=20

# Audio & DSP
voice.audio.preferred-codec=PCMA
voice.audio.vad-rms-threshold=350.0
voice.audio.vad-silence-ms=600

# AI Voice Pipeline
# Provider: 'mistral' (default runtime) or 'echo' (local loopback)
voice.ai.provider=mistral
%test.voice.ai.provider=echo
voice.ai.system-prompt=Du bist ein freundlicher, kompetenter KI-Telefonassistent. Antworte kurz, klar und natuerlich auf Deutsch ohne Markdown, Listen oder Emojis.

# Mistral AI Realtime Pipeline (STT WS -> Chat SSE -> TTS WS)
voice.ai.mistral.api-key=${MISTRAL_API_KEY:}
voice.ai.mistral.stt-model=voxtral-mini-transcribe-realtime-3
voice.ai.mistral.llm-model=mistral-small-latest
voice.ai.mistral.tts-model=voxtral-mini-tts-3-0
voice.ai.mistral.voice-id=voice_481
voice.ai.mistral.language=de
voice.ai.mistral.greeting-message=Guten Tag! Wie kann ich Ihnen helfen?
voice.ai.mistral.additional-prompt=

# On-Demand Markdown Knowledge Retrieval (External Filesystem, Per-Turn)
voice.ai.knowledge.enabled=false
# voice.ai.knowledge.directory=/path/to/markdown/knowledge
voice.ai.knowledge.max-depth=5
voice.ai.knowledge.max-file-bytes=1048576
voice.ai.knowledge.max-sections=3
voice.ai.knowledge.max-section-chars=1500
voice.ai.knowledge.max-context-chars=4000
voice.ai.knowledge.min-score=1.0

# Per-Call Conversation & RAG Session Logging (JSONL)
voice.session-log.enabled=false
# voice.session-log.directory=/path/to/session-logs
voice.session-log.include-rag-content=false
```

### 5.2 Verification
1. **Configure API Key, Welcome Message & Optional RAG / Session Logging (for `mistral` runtime)**:
   Provide a Mistral API key from a billed workspace (unfunded/experiment workspaces return HTTP `402` on realtime audio WebSockets) via `.env` (git-ignored) or environment variable, and optionally override the spoken greeting and enable external Markdown RAG and JSONL session logs:
   ```dotenv
   MISTRAL_API_KEY=<your-mistral-api-key>
   voice.ai.mistral.greeting-message=Grüss Gott! Wie kann ich Ihnen helfen?
   voice.ai.knowledge.enabled=true
   voice.ai.knowledge.directory=/path/to/rag-data
   voice.session-log.enabled=true
   voice.session-log.directory=/path/to/session-logs
   ```
   *(Direct property names such as `voice.ai.mistral.api-key=<your-key>` work inside Quarkus `.env`, and environment variables such as `VOICE_AI_MISTRAL_GREETING_MESSAGE` or `-Dvoice.ai.mistral.greeting-message=...` work in containers/CLI. Changing the greeting requires restarting the app, whereas `.md` edits in `rag-data/` take effect immediately on the next turn.)*
2. **Run Unit & Integration Tests**:
   ```bash
   ./mvnw test
   ```
3. **Start Gateway in Dev Mode**:
   ```bash
   ./mvnw quarkus:dev
   ```
4. **Inspect Gateway & Active Calls**:
   ```bash
   curl -s http://localhost:8080/api/calls/status | jq .
   curl -s http://localhost:8080/q/health/ready | jq .
   ```
5. **Place a Test Call**:
   Pick up the telephone connected to the FXS port of the HT-813 (or call the PSTN landline number connected to FXO). With the default `mistral` provider you will hear the German greeting (`Guten Tag! Wie kann ich Ihnen helfen?`) and live conversational replies; with `voice.ai.provider=echo` you will hear the welcome chime and crisp 20ms loopback audio.

### 5.3 Verified Live Call Trace (HT-813 FXO Forward)
Below is an excerpt from a verified live call forwarded from an HT-813 FXO port through Quarkus Voice Gateway:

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
