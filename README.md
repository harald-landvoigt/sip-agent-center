# Quarkus Voice Gateway for Grandstream HT-813 & AI Telephony

[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Quarkus](https://img.shields.io/badge/Quarkus-3.40.1.1-blue.svg)](https://quarkus.io/)
[![Protocol](https://img.shields.io/badge/Signaling-SIP%20(RFC%203261)-green.svg)](https://datatracker.ietf.org/doc/html/rfc3261)
[![Media](https://img.shields.io/badge/Media-RTP%20(RFC%203550)%20%7C%20G.711-blueviolet.svg)](https://datatracker.ietf.org/doc/html/rfc3550)

A high-performance, native Quarkus voice gateway that connects a **Grandstream HT-813 Analog Telephone Adapter (FXS/FXO)** directly to real-time AI voice agents (**Mistral AI Realtime STT/LLM/TTS**, OpenAI Realtime WebSocket API, or local loopback/echo). 

**No external PBX (like Asterisk or FreePBX) is required.** SIP signaling and bidirectional RTP media streams terminate natively inside Quarkus using reactive Vert.x UDP sockets.

For the in-depth architectural specification, sequence diagrams, and detailed telephony documentation, see [ARCHITECTURE.md](ARCHITECTURE.md).

---

## 🚀 Implemented Features

### 1. SIP Signaling Controller (`com.landvoigtit.sip`)
- **Reactive UDP Listener**: Vert.x `DatagramSocket` listening on `0.0.0.0:5060`.
- **RFC 3261 Protocol Engine**: Zero-dependency parser and response builder handling:
  - `REGISTER`: Automatic registration for HT-813 FXS and FXO trunks with configurable lease renewal (`Expires: 3600`).
  - `OPTIONS`: SIP ping/keep-alive acknowledgment (`200 OK`).
  - `INVITE`: Incoming call setup, issuing immediate `100 Trying` and `200 OK` with SDP answer.
  - `ACK`: Dialog establishment and media pipeline activation.
  - `BYE` & `CANCEL`: Graceful session teardown, socket closing, and resource cleanup.
- **SDP Offer/Answer Negotiation**:
  - Full parsing of `c=`, `m=audio`, and `a=rtpmap` attributes.
  - Automatic codec negotiation supporting **G.711 A-law (`PCMA`, Payload Type 8)** and **G.711 $\mu$-law (`PCMU`, Payload Type 0)**.
  - Strict `a=ptime:20` and `a=sendrecv` specification.
- **LAN IP Discovery**: Automatically detects non-loopback host IPv4 address or uses configured `voice.sip.advertised-ip`.

### 2. Real-Time RTP Media Engine (`com.landvoigtit.rtp`)
- **RFC 3550 RTP Codec**: 12-byte header encoding/decoding with sequence number wrapping (`65535 -> 0`), timestamp increments (`+160` per 20ms frame), and SSRC management.
- **Dynamic Port Allocation**: Thread-safe port pool manager (`RtpPortPool`) allocating even UDP ports in range `10000–10200`.
- **High-Precision 20ms Driftless Frame Pacing**:
  - Outbound audio pacing loop using `System.nanoTime()` (`20_000_000 ns`).
  - Eliminates cumulative OS timer drift to keep the ATA jitter buffer synchronized over long calls.
- **Symmetric RTP Auto-Latching**: Dynamically learns and locks onto the remote destination IP/port upon receiving the first inbound media datagram.
- **Comfort Silence Generation**: Emits continuous ITU-T standard silence bytes (`0xD5` for PCMA, `0xFF` for PCMU) when AI audio output is idle, preventing ATA packet-loss timeouts.

### 3. Audio DSP & Voice Activity Detection (`com.landvoigtit.audio`)
- **ITU-T G.711 Transcoder**: Precomputed lookup-table encoding/decoding between 8kHz G.711 (PCMA/PCMU) and 16-bit linear PCM (`320 bytes / 160 samples per 20ms`).
- **PCM Resampling & Stream Codec (`PcmResampler`, `PcmCodec`)**: Linear interpolation upsampling (`8kHz` $\rightarrow$ `16kHz`) and box-averaging integer decimation (`24kHz` $\rightarrow$ `8kHz`) to suppress aliasing, paired with chunk-boundary-safe streaming codecs for both `pcm_s16le` (STT input) and `pcm_f32le` (Mistral TTS output).
- **Voice Activity Detector (VAD)**:
  - Frame-by-frame RMS energy calculation on 20ms PCM audio.
  - State tracking: `SILENCE` $\rightarrow$ `SPEECH_STARTED` $\rightarrow$ `SPEECH_ACTIVE` $\rightarrow$ `SPEECH_ENDED`.
  - Configurable energy threshold and hangover timer.
- **Instant Speech Barge-In**:
  - Detects caller speech while the AI agent is speaking or playback is queued.
  - Immediately purges outbound RTP queue (`flushOutboundAudio()`) and triggers cancellation in the AI pipeline.

### 4. Pluggable AI Voice Pipeline (`com.landvoigtit.ai`)
- **Echo / Loopback Pipeline (`EchoAiVoicePipeline`)**:
  - Offline, zero-credential test mode for validating ATA audio quality, mic/speaker levels, and VAD.
  - Generates an audible C5/E5 two-tone chime upon call answer.
  - Records caller speech bursts and echoes them back over RTP.
- **Mistral AI Realtime Cascaded Pipeline (`com.landvoigtit.ai.mistral`)**:
  - **VAD-Gated Realtime STT (`MistralRealtimeSttSession`)**: Pre-warmed WebSocket to `wss://api.mistral.ai/v1/audio/transcriptions/realtime` (`voxtral-mini-transcribe-realtime-3`, `16kHz pcm_s16le`, default language `de`). Streams audio only while local VAD detects speech (`$0` billed during silence).
  - **On-Demand Markdown RAG (`com.landvoigtit.ai.knowledge`)**: Per-turn, zero-preload Markdown section retrieval from an external filesystem directory (`FileSystemMarkdownRetriever` on named `md-rag-*` virtual threads). Streams `.md` files line-by-line per caller utterance, splits by Markdown headings (`#`..`######`), scores with German-friendly normalization (`MarkdownSectionScorer`), and injects only the top-K matching sections transiently into the turn's system prompt (`MistralPromptComposer.composeTurnSystemPrompt`).
  - **Streaming Chat LLM (`MistralChatStreamClient`)**: Non-blocking SSE streaming against `POST /v1/chat/completions` (`mistral-small-latest`) with bounded per-call conversation history, static additional prompt context, and per-turn RAG context injection.
  - **Realtime TTS (`MistralRealtimeTtsSession`)**: Persistent WebSocket to `wss://api.mistral.ai/v1/audio/speech/realtime?model=voxtral-mini-tts-3-0` (configures `voice_id` default `voice_481` *Heidi* and `response_format: "pcm"`, with `4 MB`/`8 MB` Vert.x WebSocket frame/message limits for multi-second streaming deltas). Speaks a configurable initial German TTS greeting upon call pickup, pipes LLM token deltas live (`input_text.append` `"text"`), decodes `24kHz` mono `pcm_f32le` to `8kHz` telephony PCM, logs close codes/reasons, automatically reconnects and replays an unstarted turn once on unexpected socket closure, and resets cleanly on caller barge-in.
- **OpenAI Realtime WebSocket Pipeline (`OpenAiRealtimeVoicePipeline`)**:
  - Full-duplex WebSocket client (`wss://api.openai.com/v1/realtime`) using native `g711_alaw` and `g711_ulaw` formats (zero transcoding loss).
  - Streams caller audio in real-time (`input_audio_buffer.append`).
  - Receives streaming AI voice responses (`response.audio.delta`) and streams directly to RTP.
  - Sends `response.cancel` and `input_audio_buffer.clear` on barge-in.

### 5. Diagnostics, Telemetry, Session Logging & Management (`com.landvoigtit.api`, `com.landvoigtit.session`)
- **REST Endpoints (`/api/calls`)**:
  - `GET /api/calls`: List live active calls, call duration, negotiated codec, and assigned RTP ports.
  - `GET /api/calls/status`: Gateway overview (SIP listener state, advertised IP, active calls, port pool availability).
  - `DELETE /api/calls/{callId}`: Administrative hangup to forcefully terminate a call session.
- **MicroProfile Health Probe**:
  - `/q/health/ready` & `/q/health/live`: Reports status of the SIP UDP server, port pool, and active sessions.
- **Per-Call Conversation & RAG Session Logging (`ConversationSessionLogger`)**:
  - Optional asynchronous JSONL writer (`session-log-writer` daemon thread) that records one `.jsonl` file per call containing `call_started`, `greeting`, `caller_transcript`, `rag_retrieval` (matched files, headings, scores, latency), `assistant_reply`, `barge_in`, and `call_ended` events.

---

## 📁 Repository Structure

```text
.
├── ARCHITECTURE.md                  # Comprehensive architectural specification & HT-813 setup guide
├── README.md                        # Project overview & feature matrix
├── AGENTS.md                        # Development guidelines, Java ruleset & ADR governance
├── docs/
│   └── adr/                         # Architecture Decision Records (0001..0007, MADR format)
├── pom.xml                          # Maven configuration (Quarkus 3.40.1.1, Java 21)
├── src/main/java/com/landvoigtit/
│   ├── config/
│   │   └── VoiceGatewayConfig.java          # @ConfigMapping for SIP, RTP, audio, AI, RAG & session logging
│   ├── sip/
│   │   ├── SipMessage.java                  # RFC 3261 request/response model
│   │   ├── SipParser.java                   # Zero-dependency SIP parser & response builder
│   │   ├── SdpNegotiator.java               # SDP offer/answer negotiator (PCMA PT 8, PCMU PT 0)
│   │   └── SipUdpServer.java                # Reactive Vert.x UDP listener (port 5060)
│   ├── rtp/
│   │   ├── RtpPacket.java                   # RFC 3550 RTP packet encoder/decoder
│   │   ├── RtpPortPool.java                 # Dynamic even-port allocator (10000-10200)
│   │   └── RtpEndpointSession.java          # Per-call UDP session + 20ms driftless pacer
│   ├── audio/
│   │   ├── G711Codec.java                   # ITU-T G.711 PCMA/PCMU <-> PCM16 transcoders
│   │   ├── PcmCodec.java                    # pcm_s16le & pcm_f32le streaming codecs
│   │   ├── PcmResampler.java                # 8kHz <-> 16kHz/24kHz resampler & decimator
│   │   └── VoiceActivityDetector.java       # Energy-based VAD & barge-in detector
│   ├── session/
│   │   ├── CallSession.java                 # Active call coordinator & audio router
│   │   ├── CallSessionManager.java          # Session registry & orchestrator
│   │   └── ConversationSessionLogger.java   # Async per-call JSONL conversation & RAG logger
│   ├── ai/
│   │   ├── AiVoiceSession.java              # Streaming AI pipeline interface
│   │   ├── AiVoicePipelineFactory.java      # Pipeline provider selector
│   │   ├── EchoAiVoicePipeline.java         # Loopback test responder with chime
│   │   ├── OpenAiRealtimeVoicePipeline.java # OpenAI Realtime WebSocket client
│   │   ├── knowledge/
│   │   │   ├── KnowledgeRetriever.java      # Async per-turn knowledge retrieval interface
│   │   │   ├── MarkdownSection.java         # Immutable scored Markdown section record
│   │   │   ├── MarkdownSectionScorer.java   # German-friendly lexical section scorer
│   │   │   └── FileSystemMarkdownRetriever.java # On-demand streaming external FS retriever
│   │   └── mistral/
│   │       ├── ChatMessage.java             # Immutable chat turn record
│   │       ├── MistralChatStreamClient.java # Non-blocking Chat Completions SSE client
│   │       ├── MistralPromptComposer.java   # Spoken system prompt + per-turn RAG context composer
│   │       ├── MistralRealtimeSttSession.java # Pre-warmed VAD-gated STT WebSocket
│   │       ├── MistralRealtimeTtsSession.java # Persistent Realtime TTS WebSocket
│   │       ├── MistralUriHelper.java        # HTTP/WebSocket endpoint resolver
│   │       └── MistralVoicePipeline.java    # Cascaded STT -> RAG -> LLM -> TTS orchestrator
│   └── api/
│       ├── CallStatusResource.java          # REST API (/api/calls)
│       └── VoiceGatewayHealthCheck.java     # Health probe (/q/health/ready)
├── src/main/resources/
│   └── application.properties               # Gateway configuration
└── src/test/java/com/landvoigtit/
    ├── SipCallFlowIntegrationTest.java      # End-to-end SIP/RTP call flow test
    ├── ai/knowledge/FileSystemMarkdownRetrieverTest.java # On-demand external FS RAG tests
    ├── ai/knowledge/MarkdownSectionScorerTest.java       # German normalization & scoring tests
    ├── ai/mistral/MistralPromptComposerTest.java         # Static & per-turn RAG prompt tests
    ├── ai/mistral/MistralRealtimeTtsSessionTest.java     # TTS reconnect, close & mid-turn replay tests
    ├── ai/mistral/MistralVoicePipelineTest.java          # Mock WS/SSE pipeline, RAG & JSONL tests
    ├── audio/G711CodecTest.java             # G.711 codec roundtrip & silence tests
    ├── audio/PcmCodecTest.java              # pcm_s16le & pcm_f32le boundary/resampling tests
    ├── audio/VoiceActivityDetectorTest.java # VAD state machine tests
    ├── rtp/RtpPacketTest.java               # RTP packet encoding/decoding tests
    ├── session/ConversationSessionLoggerTest.java # Per-call JSONL session logger tests
    └── sip/SipParserAndSdpTest.java         # SIP parsing & SDP negotiation tests
```

---

## 📋 Java Development Standards & Best Practices

All code contributions to this repository must follow the project ruleset defined in [AGENTS.md](AGENTS.md):

1. **Always add `final` to method/constructor parameters and local variables**:
   - Every parameter that is not reassigned inside the method signature **must** be marked `final`.
   - Every local variable that is initialized and not reassigned **must** be marked `final`.
   - Class fields must be marked `final` whenever possible.
2. **Keep methods short and complexity low**:
   - Methods should be concise and focused on a single responsibility (target $\le$ 25–30 lines).
   - Use **guard clauses** and **early returns** to avoid deep nesting and reduce cyclomatic complexity.
   - Deconstruct complex logic into descriptive helper methods.
   - Prefer modern Java 21 `switch` expressions and pattern matching over cascading `if-else if-else` blocks.
3. **Prefer immutability**:
   - Use Java `record` types for DTOs and value carriers.
   - Use immutable collections (`List.of()`, `Map.of()`, `Set.of()`).

See [AGENTS.md](AGENTS.md) for full instructions and agent rules, and [docs/adr/README.md](docs/adr/README.md) for Architecture Decision Records (ADRs) documenting the rationale behind key design choices.

---

## ⚙️ Configuration Reference

Edit `src/main/resources/application.properties`:

| Property | Default Value | Description |
|---|---|---|
| `voice.sip.host` | `0.0.0.0` | Bind address for SIP signaling UDP socket |
| `voice.sip.port` | `5060` | SIP signaling port (RFC 3261 default) |
| `voice.sip.advertised-ip` | *(auto-detected)* | Public or LAN IPv4 address advertised in SDP `c=IN IP4` |
| `voice.rtp.port-min` | `10000` | Start of dynamic RTP UDP port allocation range |
| `voice.rtp.port-max` | `10200` | End of dynamic RTP UDP port allocation range |
| `voice.rtp.ptime-ms` | `20` | Audio packet packetization interval in milliseconds |
| `voice.audio.preferred-codec`| `PCMA` | Preferred G.711 codec (`PCMA` or `PCMU`) |
| `voice.audio.vad-rms-threshold`| `350.0` | RMS amplitude threshold to detect human speech |
| `voice.audio.vad-silence-ms` | `600` | Silence duration in ms before declaring speech ended |
| `voice.ai.provider` | `mistral` (`echo` in `%test`) | AI backend: `mistral`, `openai-realtime`, or `echo` |
| `voice.ai.api-key` | `""` | API key (OpenAI Realtime, or fallback for Mistral) |
| `voice.ai.model` | `gpt-4o-realtime-preview` | OpenAI Realtime model ID |
| `voice.ai.system-prompt` | *(built-in German/EN prompt)* | Persona instructions for the AI assistant |
| `voice.ai.mistral.api-key` | *(fallback `voice.ai.api-key`)* | Mistral API key (`Authorization: Bearer`) |
| `voice.ai.mistral.api-base-url` | `https://api.mistral.ai` | Mistral REST base URL for Chat Completions |
| `voice.ai.mistral.ws-base-url` | `wss://api.mistral.ai` | Mistral WebSocket base URL for Realtime STT & TTS |
| `voice.ai.mistral.stt-model` | `voxtral-mini-transcribe-realtime-3` | Mistral Realtime STT model ID |
| `voice.ai.mistral.llm-model` | `mistral-small-latest` | Mistral Chat LLM model ID |
| `voice.ai.mistral.tts-model` | `voxtral-mini-tts-3-0` | Mistral Realtime TTS model ID |
| `voice.ai.mistral.voice-id` | `voice_481` | Preset or custom Voxtral voice ID (`voice_481` = German *Heidi*) |
| `voice.ai.mistral.tts-sample-rate` | `24000` | Native Mistral TTS `pcm` (`pcm_f32le`) sample rate in Hz, decimated to `8000` Hz telephony PCM |
| `voice.ai.mistral.language` | `de` | ISO-639-1 language hint for Realtime STT |
| `voice.ai.mistral.greeting-message` | `Guten Tag! Wie kann ich Ihnen helfen?` | Initial TTS greeting spoken on call pickup |
| `voice.ai.mistral.additional-prompt` | *(built-in static German context)* | Static additional prompt context appended to the system prompt |
| `voice.ai.mistral.max-history-turns` | `10` | Maximum user/assistant turn pairs kept in per-call history |
| `voice.ai.mistral.min-speech-ms` | `240` | Minimum caller speech duration (ms) before triggering LLM |
| `voice.ai.knowledge.enabled` | `false` | Enable on-demand per-turn Markdown RAG retrieval (Mistral pipeline) |
| `voice.ai.knowledge.directory` | *(unset)* | External filesystem directory containing `.md` knowledge files |
| `voice.ai.knowledge.max-depth` | `5` | Maximum directory recursion depth when scanning `.md` files |
| `voice.ai.knowledge.max-file-bytes` | `1048576` | Safety size cap per `.md` file in bytes (`1 MB`) |
| `voice.ai.knowledge.max-sections` | `3` | Maximum top-scoring Markdown sections injected per turn |
| `voice.ai.knowledge.max-section-chars` | `1500` | Maximum characters retained per section |
| `voice.ai.knowledge.max-context-chars` | `4000` | Total injected RAG character budget per turn |
| `voice.ai.knowledge.min-score` | `1.0` | Minimum lexical match score required to inject a section |
| `voice.session-log.enabled` | `false` | Enable per-call JSONL conversation & RAG audit logging |
| `voice.session-log.directory` | *(unset)* | Directory where per-call `.jsonl` session logs are written |
| `voice.session-log.include-rag-content` | `false` | Include full injected Markdown section text inside `rag_retrieval` JSONL events |

---

## 📚 Setting Up On-Demand Markdown RAG & Session Logging

The Mistral voice pipeline supports **per-turn Markdown section retrieval** directly from an external filesystem directory — **without preloading `.md` files into memory** and without any external vector database (see [ADR-0007](docs/adr/0007-on-demand-markdown-section-retrieval.md)).

### How It Works
1. After each caller utterance is transcribed by Mistral STT, `FileSystemMarkdownRetriever` scans the configured directory asynchronously on a virtual thread (`md-rag-*`, never blocking the Vert.x event loop).
2. Each `.md` file is streamed line-by-line and split into sections by Markdown headings (`#`, `##`, `###`, etc.). YAML frontmatter (`--- ... ---`), hidden files/folders (`.` prefix), symlinks, and headings inside fenced code blocks are ignored automatically.
3. Sections are scored against the caller's transcript using German-friendly normalization (`ä/ae`, `ö/oe`, `ü/ue`, `ß/ss`, stop-word filtering, heading boost, and compound word matching).
4. Only the top `max-sections` exceeding `min-score` (within `max-context-chars`) are transiently injected into the current turn's system prompt via `MistralPromptComposer.composeTurnSystemPrompt(...)` — they are **never** stored in `conversationHistory`, and irrelevant greetings inject zero extra tokens.
5. Because files are read on demand, **editing, adding, or deleting `.md` files on disk takes effect immediately on the very next spoken turn** with no restart required.

### 1. Organize Your Markdown Knowledge Directory
Keep domain `.md` files in an external directory outside the Git repository (e.g. `../rag-data` or `/etc/sip-agent/rag-data`). Clear headings improve retrieval accuracy because heading and filename terms receive a `3x` weight boost:

```markdown
# Schusszeiten

## Rehwild
- Klasse III Bock: 01.05. bis 30.09.
- Schmalreh: 01.05. bis 31.12.
- Geiss und Kitz: 16.08. bis 31.12.

## Rotwild
- Tier, Kalb: 16.07. bis 31.12.
```

### 2. Enable RAG, Welcome Message & Session Logging
Add the following to your local `.env` (git-ignored), environment variables, or external Quarkus config (`-Dquarkus.config.locations=...` or `-Dvoice.ai.mistral.greeting-message=...`):

```dotenv
# On-demand Markdown RAG (external filesystem)
voice.ai.knowledge.enabled=true
voice.ai.knowledge.directory=/absolute/path/to/rag-data

# Optional: custom welcome greeting spoken on call pickup (requires app restart on change)
voice.ai.mistral.greeting-message=Grüss Gott! Wie kann ich Ihnen helfen?

# Optional: per-call JSONL conversation & RAG audit logs
voice.session-log.enabled=true
voice.session-log.directory=/absolute/path/to/session-logs
# Set true to also store the full injected Markdown text in each rag_retrieval event
voice.session-log.include-rag-content=false
```

> **Note:** While edits to `.md` files in `voice.ai.knowledge.directory` take effect immediately on the next spoken turn, `voice.ai.mistral.greeting-message` is read by Quarkus at startup and requires restarting the app after changes.
>
> **Tip (Docker / containers):** Mount your external Markdown folder read-only (`-v /host/rag-data:/data/rag:ro`) and your session log folder read-write (`-v /host/session-logs:/data/session-logs`), then pass `-e VOICE_AI_KNOWLEDGE_ENABLED=true -e VOICE_AI_KNOWLEDGE_DIRECTORY=/data/rag -e VOICE_AI_MISTRAL_GREETING_MESSAGE="Grüss Gott! Wie kann ich Ihnen helfen?" -e VOICE_SESSION_LOG_ENABLED=true -e VOICE_SESSION_LOG_DIRECTORY=/data/session-logs`.

### 3. Tuning Retrieval Parameters
- **Too few matches?** Lower `voice.ai.knowledge.min-score` slightly (e.g., `0.8`) or add domain synonyms to your Markdown section headings.
- **Too much context / slower LLM TTFT?** Lower `voice.ai.knowledge.max-sections` (e.g., `2`) or `voice.ai.knowledge.max-context-chars` (e.g., `2500`).
- **Large Markdown files?** Keep individual sections concise (`<= 1500` chars) with descriptive `##` subheadings so only the relevant facts are injected per turn.

### 4. Inspecting Console & Per-Call JSONL Logs
On each spoken turn, the console logs show the exact retrieved sections, scores, character counts, and latency:

```text
INFO  [MistralVoicePipeline] (vert.x-eventloop-thread-0) [call-123] Caller transcript (turn 1): Wann sind die Schusszeiten fuer Rehwild?
INFO  [MistralVoicePipeline] (md-rag-0) [call-123] RAG turn 1 matched 1 section(s) in 1 ms (231 chars): [schusszeiten.md#Rehwild (score=7.50, 231c)]
INFO  [MistralVoicePipeline] (vert.x-eventloop-thread-2) [call-123] Mistral reply (turn 1, 412 ms): ...
```

When `voice.session-log.enabled=true`, each call also writes a dedicated `<yyyyMMdd-HHmmss>_<callId>.jsonl` file:

```json
{"timestamp":"2026-11-30T11:05:01.123Z","callId":"call-123","event":"call_started","provider":"mistral","from":"sip:caller@lan","to":"sip:agent@lan","payloadType":8}
{"timestamp":"2026-11-30T11:05:01.130Z","callId":"call-123","event":"greeting","text":"Guten Tag! Wie kann ich Ihnen helfen?"}
{"timestamp":"2026-11-30T11:05:05.410Z","callId":"call-123","event":"caller_transcript","turnId":1,"text":"Wann sind die Schusszeiten fuer Rehwild?"}
{"timestamp":"2026-11-30T11:05:05.412Z","callId":"call-123","event":"rag_retrieval","turnId":1,"query":"Wann sind die Schusszeiten fuer Rehwild?","elapsedMs":2,"superseded":false,"matchCount":1,"sections":[{"sourceFile":"schusszeiten.md","headingPath":"Rehwild","score":7.5,"chars":231}]}
{"timestamp":"2026-11-30T11:05:05.824Z","callId":"call-123","event":"assistant_reply","turnId":1,"elapsedMs":412,"text":"..."}
{"timestamp":"2026-11-30T11:05:12.000Z","callId":"call-123","event":"call_ended","durationMs":10877}
```

---

## 🛠️ Quickstart

### 1. Configure Mistral API Key
Mistral Realtime STT/TTS requires an API key from a **billed Mistral workspace** (unfunded workspaces return HTTP `402 Payment Required` on WebSocket upgrade). Never commit API keys to Git.

Provide the key via any of these Quarkus-supported methods:
- **Local `.env` (dev)**: Create `.env` in this directory (git-ignored, or symlink `ln -s ../.env .env`) with:
  ```dotenv
  MISTRAL_API_KEY=your_mistral_api_key_here
  ```
  *(Quarkus also accepts `voice.ai.mistral.api-key=your_mistral_api_key_here` directly inside `.env`, though `MISTRAL_API_KEY=...` also works with shell `source` and Docker `--env-file`.)*
- **Environment variable (production/Docker)**: `export MISTRAL_API_KEY="your_mistral_api_key_here"`
- **External properties file**: `java -Dquarkus.config.locations=/path/to/mistral.properties -jar target/quarkus-app/quarkus-run.jar`

### 2. Build and Run Tests
```bash
./mvnw test
```

### 3. Launch in Development Mode (Live Coding)
```bash
./mvnw quarkus:dev
```
- Dev UI: <http://localhost:8080/q/dev/>
- Health endpoint: <http://localhost:8080/q/health/ready>
- Active calls REST API: <http://localhost:8080/api/calls/status>

### 4. Package and Run in Production
```bash
./mvnw package
java -jar target/quarkus-app/quarkus-run.jar
```

### 5. Build Native Executable (GraalVM)
```bash
./mvnw package -Dnative -Dquarkus.native.container-build=true
./target/sip-agent-center-1.0.0-SNAPSHOT-runner
```

---

## 📞 Grandstream HT-813 Configuration Guide

For detailed explanations, diagrams, and verified call traces, refer to [ARCHITECTURE.md](ARCHITECTURE.md#4-grandstream-ht-813-configuration-guide).

### Configuration Summary:

#### 1. Basic Settings Tab
- **Unconditional Call Forward to VOIP**: `9999` @ `<Quarkus-Server-IP>` : `5060`  
  *(When an incoming PSTN call arrives, the HT-813 answers and forwards it directly to the Quarkus SIP server).*

#### 2. FXO Port Tab (PSTN Landline Trunk)
- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Server-IP>:5060`
- **SIP Transport**: `UDP`
- **SIP User ID**: `ht813-fxo`
- **Outgoing Call without Registration**: `Yes`
- **Stage Method (1/2)**: `1` *(Direct 1-stage dialing, no second dial tone)*
- **Number of Rings Before Pickup**: `2` *(allows Caller ID reception from PSTN before forwarding)*
- **PSTN Ring Thru FXS**: `No` *(or `Yes` if you want the analog handset to ring simultaneously)*
- **Preferred Vocoder**: Choice 1: `G.711 A-law` (PCMA), Choice 2: `G.711 u-law` (PCMU)
- **Voice Frames per TX**: `2` *(corresponds to 20ms / 160 bytes)*
- **Symmetric RTP**: `Yes`
- **PSTN Disconnect Tone Detection**:
  - **Enable Current Disconnect**: `Yes`
  - **Enable PSTN Disconnect Tone Detection**: `Yes`
  - **PSTN Disconnect Tone**: `f1=420@-32,f2=420@-32,c=400/400;` *(European/Austrian busy tone for automatic hangup detection)*

#### 3. FXS Port Tab (Analog Handset)
- **Account Active**: `Yes`
- **Primary SIP Server**: `<Quarkus-Server-IP>:5060`
- **SIP Transport**: `UDP`
- **Off-Hook Auto-Dial**: `agent` *(automatically dials Quarkus when handset is lifted)*
- **Preferred Vocoder**: Choice 1: `G.711 A-law` (PCMA), Choice 2: `G.711 u-law` (PCMU)
- **Voice Frames per TX**: `2` *(20ms / 160 bytes)*
- **Symmetric RTP**: `Yes`
