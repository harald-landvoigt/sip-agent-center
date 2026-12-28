# High-Level Architecture: Connecting Grandstream HT-813 to a Quarkus AI Voice Agent

This document outlines the system architecture for bridging a **Grandstream HT-813** (and similar SIP analog telephone adapters) directly with an **EU-centric Quarkus telephony and AI orchestration pipeline** (**Mistral AI** for production voice and **Echo** for offline loopback testing; see [ADR-0008](docs/adr/0008-eu-centric-ai-pipelines-remove-openai.md)). This design eliminates third-party telephony stacks (such as Asterisk or FreePBX) by terminating SIP signaling and RTP media natively inside Quarkus, enabling real-time, low-latency, bidirectional voice interaction with an LLM agent.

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
        SESS->>SESS: G711 -> PCM16 + evaluate VAD / Barge-In
        alt Sustained Barge-In Confirmed (AI is playing & RMS >= barge-in threshold for min-speech-ms)
            SESS->>RTP: flushOutboundAudio()
            SESS->>AI: onBargeIn() + replay buffered speech frames
        else Idle Listening
            SESS->>AI: onCallerAudio(g711, pcm16, vadState)
        end
        Note over AI: If barge-in yields no valid speech, speaks ask-back prompt via TTS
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
- **[`G711Codec`](src/main/java/com/landvoigtit/audio/G711Codec.java)**: Fast ITU-T G.711 A-law (`PCMA`) and u-law (`PCMU`) lookup-table transcoders to/from 16-bit linear PCM (`8kHz`).
- **[`PcmResampler`](src/main/java/com/landvoigtit/audio/PcmResampler.java)** & **[`PcmCodec`](src/main/java/com/landvoigtit/audio/PcmCodec.java)**: Resampler using linear interpolation for upsampling (`8kHz` → `16kHz`) and box-averaging decimation for integer downsampling ratios (`24kHz` → `8kHz`) to reduce aliasing, paired with chunk-boundary-safe encoders/decoders for both `pcm_s16le` (STT input) and `pcm_f32le` (Mistral TTS output).
- **[`VoiceActivityDetector`](src/main/java/com/landvoigtit/audio/VoiceActivityDetector.java)**: RMS energy detector with hysteresis and silence hangover timer tracking idle states (`SILENCE`, `SPEECH_STARTED`, `SPEECH_ACTIVE`, `SPEECH_ENDED`), plus a dedicated playback-time barge-in detector (`processBargeInFrame` -> `IDLE`, `CANDIDATE`, `CONFIRMED`) requiring higher RMS energy (`voice.audio.barge-in-rms-threshold`, default `1200.0`) and sustained duration (`voice.audio.barge-in-min-speech-ms`, default `300ms`) with single-frame (`20ms`) consonant-dip tolerance ([ADR-0009](docs/adr/0009-noise-resilient-barge-in-and-ask-back-recovery.md)).

### 3.4 Call Session, RAG & AI Orchestration (`com.landvoigtit.session`, `com.landvoigtit.ai`)
- **[`CallSessionManager`](src/main/java/com/landvoigtit/session/CallSessionManager.java)**, **[`CallSession`](src/main/java/com/landvoigtit/session/CallSession.java)** & **[`ConversationSessionLogger`](src/main/java/com/landvoigtit/session/ConversationSessionLogger.java)**: Maintains call state, bridges SIP signaling with RTP sessions, coordinates idle VAD and optional noise-resilient barge-in (`voice.audio.barge-in-enabled`, dropping unconfirmed echo/noise during AI playback and replaying buffered candidate frames on confirmed barge-in so real interruptions are never clipped, or ignoring inbound audio during playback when disabled), drives the AI pipeline, and optionally writes per-call JSONL conversation, RAG, barge-in, and TTS error recovery audit logs on a dedicated background writer thread (`session-log-writer`).
- **[`AiVoiceSession`](src/main/java/com/landvoigtit/ai/AiVoiceSession.java)** & **[`AiVoicePipelineFactory`](src/main/java/com/landvoigtit/ai/AiVoicePipelineFactory.java)**: Pluggable provider seam focused on EU-centric backends ([ADR-0004](docs/adr/0004-vad-gated-cascaded-mistral-pipeline.md), [ADR-0008](docs/adr/0008-eu-centric-ai-pipelines-remove-openai.md)), selecting between `mistral` (default runtime) and `echo` (local loopback / `%test`).
- **[`FileSystemMarkdownRetriever`](src/main/java/com/landvoigtit/ai/knowledge/FileSystemMarkdownRetriever.java)** & **[`MarkdownSectionScorer`](src/main/java/com/landvoigtit/ai/knowledge/MarkdownSectionScorer.java)** (`com.landvoigtit.ai.knowledge`): Implements the async [`KnowledgeRetriever`](src/main/java/com/landvoigtit/ai/knowledge/KnowledgeRetriever.java) seam ([ADR-0007](docs/adr/0007-on-demand-markdown-section-retrieval.md)). Runs per-turn streaming filesystem scans on named virtual threads (`md-rag-*`), never preloading `.md` files into memory and immediately reflecting external disk edits.
- **[`MistralVoicePipeline`](src/main/java/com/landvoigtit/ai/mistral/MistralVoicePipeline.java)** (`com.landvoigtit.ai.mistral`): Non-blocking cascaded realtime pipeline (with Vert.x `WebSocketClientOptions` sized to `4 MB` max frame / `8 MB` max message to accommodate large streaming TTS audio deltas) combining:
  - **[`MistralRealtimeSttSession`](src/main/java/com/landvoigtit/ai/mistral/MistralRealtimeSttSession.java)**: Pre-warmed, VAD-gated WebSocket client for `/v1/audio/transcriptions/realtime` (`voxtral-mini-transcribe-realtime-3`, `16kHz pcm_s16le`, default German `de`), sending audio only during active caller speech (`$0` billed during silence).
  - **[`MistralChatStreamClient`](src/main/java/com/landvoigtit/ai/mistral/MistralChatStreamClient.java)** & **[`MistralPromptComposer`](src/main/java/com/landvoigtit/ai/mistral/MistralPromptComposer.java)**: Streams SSE token deltas from `POST /v1/chat/completions` (`mistral-small-latest`) using a spoken-telephony system prompt, optional static context, transient per-turn retrieved Markdown sections (`composeTurnSystemPrompt`), and bounded per-call turn history.
  - **[`MistralRealtimeTtsSession`](src/main/java/com/landvoigtit/ai/mistral/MistralRealtimeTtsSession.java)**: Persistent WebSocket client for `/v1/audio/speech/realtime?model=voxtral-mini-tts-3-0` (configures `session.update` with `voice_id` default `voice_481` *Heidi* and `response_format: "pcm"`, streams tokens via `input_text.append` using `"text"`). Speaks an initial German TTS greeting upon call pickup, speaks a configurable ask-back prompt (`voice.ai.barge-in-prompt-message`, capped at 1 consecutive prompt) if a barge-in yields no valid caller speech ([ADR-0009](docs/adr/0009-noise-resilient-barge-in-and-ask-back-recovery.md)), speaks a configurable fallback prompt (`voice.ai.tts-error-prompt-message`, capped at 1 consecutive prompt) if a mid-turn TTS error or `4403` guardrail disconnect interrupts playback (without replaying `4403`-blocked turns), decodes inbound `24kHz` mono `pcm_f32le` deltas to `8kHz` telephony PCM via `LittleEndianFloat32PcmStreamDecoder`, logs close codes/reasons, automatically reconnects and replays an unstarted turn once if the socket closes unexpectedly, and rotates/resets cleanly on caller barge-in.
- **[`EchoAiVoicePipeline`](src/main/java/com/landvoigtit/ai/EchoAiVoicePipeline.java)**: Built-in loopback pipeline for offline and local LAN verification. Plays a welcome chime upon connection and echoes the caller's spoken audio bursts back over RTP.

### 3.5 Management & Diagnostics (`com.landvoigtit.api`)
- **[`CallStatusResource`](src/main/java/com/landvoigtit/api/CallStatusResource.java)**: REST endpoints:
  - `GET /api/calls`: List active calls, duration, negotiated codec, and RTP ports.
  - `GET /api/calls/status`: Gateway overview (server status, IP, port pool utilization).
  - `DELETE /api/calls/{callId}`: Administrative hangup.
- **[`VoiceGatewayHealthCheck`](src/main/java/com/landvoigtit/api/VoiceGatewayHealthCheck.java)**: MicroProfile health and readiness probe at `/q/health/ready`.

---

## 4. Operational Guides & Hardware Setup

Detailed deployment, hardware, and runtime configuration guides live in [`docs/`](docs/):

- **Grandstream HT-813 Setup & Live Call Trace**: See [`docs/ht813-setup.md`](docs/ht813-setup.md) for Basic Settings, FXO port configuration (including European/Austrian disconnect tone settings), and a verified HT-813 FXO call trace.
- **Gateway Configuration & Docker Deployment**: See [`docs/configuration.md`](docs/configuration.md) for the complete `voice.*` property reference, `.env`/container deployment, and packaging instructions.
- **On-Demand Markdown RAG & Session Logging**: See [`docs/rag-and-logging.md`](docs/rag-and-logging.md) for external `.md` knowledge directory setup, tuning, and per-call JSONL audit logs.
