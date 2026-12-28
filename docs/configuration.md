# Configuration, Deployment & Management

This guide is the authoritative reference for configuring `sip-agent-center` via `application.properties`, `.env`, environment variables, or Docker Compose.

---

## Configuration Reference

Default values live in [`src/main/resources/application.properties`](../src/main/resources/application.properties) and are mapped by [`VoiceGatewayConfig`](../src/main/java/com/landvoigtit/config/VoiceGatewayConfig.java).

| Property | Environment Variable | Default Value | Description |
|---|---|---|---|
| `voice.sip.host` | `VOICE_SIP_HOST` | `0.0.0.0` | Bind address for SIP signaling UDP socket |
| `voice.sip.port` | `VOICE_SIP_PORT` | `5060` | SIP signaling port (RFC 3261 default) |
| `voice.sip.advertised-ip` | `VOICE_SIP_ADVERTISED_IP` | *(auto-detected)* | Public or LAN IPv4 address advertised in SDP `c=IN IP4` |
| `voice.rtp.port-min` | `VOICE_RTP_PORT_MIN` | `10000` | Start of dynamic RTP UDP port allocation range |
| `voice.rtp.port-max` | `VOICE_RTP_PORT_MAX` | `10200` | End of dynamic RTP UDP port allocation range |
| `voice.rtp.ptime-ms` | `VOICE_RTP_PTIME_MS` | `20` | Audio packetization interval in milliseconds |
| `voice.audio.preferred-codec` | `VOICE_AUDIO_PREFERRED_CODEC` | `PCMA` | Preferred G.711 codec (`PCMA` or `PCMU`) |
| `voice.audio.vad-rms-threshold` | `VOICE_AUDIO_VAD_RMS_THRESHOLD` | `350.0` | RMS amplitude threshold to detect human speech while idle |
| `voice.audio.vad-silence-ms` | `VOICE_AUDIO_VAD_SILENCE_MS` | `600` | Silence duration in ms before declaring speech ended |
| `voice.audio.barge-in-enabled` | `VOICE_AUDIO_BARGE_IN_ENABLED` | `true` | Enable playback-time barge-in interruption (set `false` for half-duplex playback) |
| `voice.audio.barge-in-rms-threshold` | `VOICE_AUDIO_BARGE_IN_RMS_THRESHOLD` | `1200.0` | Higher RMS amplitude threshold required to interrupt AI playback (barge-in) |
| `voice.audio.barge-in-min-speech-ms` | `VOICE_AUDIO_BARGE_IN_MIN_SPEECH_MS` | `300` | Minimum sustained speech duration (ms) above `barge-in-rms-threshold` to trigger barge-in |
| `voice.ai.provider` | `VOICE_AI_PROVIDER` | `mistral` (`echo` in `%test`) | AI backend: `mistral` or `echo` |
| `voice.ai.api-key` | `VOICE_AI_API_KEY` | `""` | Optional fallback API key (used by Mistral if `voice.ai.mistral.api-key` is unset) |
| `voice.ai.system-prompt` | `VOICE_AI_SYSTEM_PROMPT` | *(built-in German/EN prompt)* | Persona instructions for the AI assistant |
| `voice.ai.additional-prompt` | `VOICE_AI_ADDITIONAL_PROMPT` | *(built-in static German context)* | Static additional prompt context appended to the system prompt |
| `voice.ai.greeting-message` | `VOICE_AI_GREETING_MESSAGE` | `Guten Tag! Wie kann ich Ihnen helfen?` | Initial TTS greeting spoken on call pickup |
| `voice.ai.barge-in-prompt-message` | `VOICE_AI_BARGE_IN_PROMPT_MESSAGE` | `Entschuldigung, wollten Sie etwas sagen?` | Ask-back TTS prompt spoken when a barge-in produces no valid caller speech (blank disables) |
| `voice.ai.tts-error-prompt-message` | `VOICE_AI_TTS_ERROR_PROMPT_MESSAGE` | `Entschuldigung, die Sprachausgabe wurde unterbrochen. Bitte wiederholen Sie Ihre Frage.` | Fallback TTS prompt spoken when a mid-turn TTS error or `4403` policy disconnect interrupts playback (blank disables) |
| `voice.ai.language` | `VOICE_AI_LANGUAGE` | `de` | ISO-639-1 language hint for speech recognition |
| `voice.ai.max-history-turns` | `VOICE_AI_MAX_HISTORY_TURNS` | `10` | Maximum user/assistant turn pairs kept in per-call history |
| `voice.ai.min-speech-ms` | `VOICE_AI_MIN_SPEECH_MS` | `240` | Minimum caller speech duration (ms) before triggering LLM |
| `voice.ai.mistral.api-key` | `MISTRAL_API_KEY` / `VOICE_AI_MISTRAL_API_KEY` | *(fallback `voice.ai.api-key`)* | Mistral API key (`Authorization: Bearer`, defaults to `${MISTRAL_API_KEY:}`) |
| `voice.ai.mistral.api-base-url` | `VOICE_AI_MISTRAL_API_BASE_URL` | `https://api.mistral.ai` | Mistral REST base URL for Chat Completions |
| `voice.ai.mistral.ws-base-url` | `VOICE_AI_MISTRAL_WS_BASE_URL` | `wss://api.mistral.ai` | Mistral WebSocket base URL for Realtime STT & TTS |
| `voice.ai.mistral.stt-model` | `VOICE_AI_MISTRAL_STT_MODEL` | `voxtral-mini-transcribe-realtime-3` | Mistral Realtime STT model ID |
| `voice.ai.mistral.llm-model` | `VOICE_AI_MISTRAL_LLM_MODEL` | `mistral-small-latest` | Mistral Chat LLM model ID |
| `voice.ai.mistral.tts-model` | `VOICE_AI_MISTRAL_TTS_MODEL` | `voxtral-mini-tts-3-0` | Mistral Realtime TTS model ID |
| `voice.ai.mistral.voice-id` | `VOICE_AI_MISTRAL_VOICE_ID` | `voice_481` | Preset or custom Voxtral voice ID (`voice_481` = German *Heidi*) |
| `voice.ai.mistral.tts-sample-rate` | `VOICE_AI_MISTRAL_TTS_SAMPLE_RATE` | `24000` | Native Mistral TTS `pcm` (`pcm_f32le`) sample rate in Hz, decimated to `8000` Hz telephony PCM |
| `voice.ai.knowledge.enabled` | `VOICE_AI_KNOWLEDGE_ENABLED` | `false` | Enable on-demand per-turn Markdown RAG retrieval (Mistral pipeline) |
| `voice.ai.knowledge.directory` | `VOICE_AI_KNOWLEDGE_DIRECTORY` | *(unset)* | External filesystem directory containing `.md` knowledge files |
| `voice.ai.knowledge.max-depth` | `VOICE_AI_KNOWLEDGE_MAX_DEPTH` | `5` | Maximum directory recursion depth when scanning `.md` files |
| `voice.ai.knowledge.max-file-bytes` | `VOICE_AI_KNOWLEDGE_MAX_FILE_BYTES` | `1048576` | Safety size cap per `.md` file in bytes (`1 MB`) |
| `voice.ai.knowledge.max-sections` | `VOICE_AI_KNOWLEDGE_MAX_SECTIONS` | `3` | Maximum top-scoring Markdown sections injected per turn |
| `voice.ai.knowledge.max-section-chars` | `VOICE_AI_KNOWLEDGE_MAX_SECTION_CHARS` | `1500` | Maximum characters retained per section |
| `voice.ai.knowledge.max-context-chars` | `VOICE_AI_KNOWLEDGE_MAX_CONTEXT_CHARS` | `4000` | Total injected RAG character budget per turn |
| `voice.ai.knowledge.min-score` | `VOICE_AI_KNOWLEDGE_MIN_SCORE` | `1.0` | Minimum lexical match score required to inject a section |
| `voice.session-log.enabled` | `VOICE_SESSION_LOG_ENABLED` | `false` | Enable per-call JSONL conversation & RAG audit logging |
| `voice.session-log.directory` | `VOICE_SESSION_LOG_DIRECTORY` | *(unset)* | Directory where per-call `.jsonl` session logs are written |
| `voice.session-log.include-rag-content` | `VOICE_SESSION_LOG_INCLUDE_RAG_CONTENT` | `false` | Include full injected Markdown section text inside `rag_retrieval` JSONL events |

---

## Network Ports & Firewall

> [!CAUTION]
> **Trusted LAN deployments only:** `5060/UDP` and `8080/TCP` are unauthenticated. Restrict inbound firewall rules to your LAN / ATA IP (see [`../SECURITY.md`](../SECURITY.md)).

| Port / Protocol | Direction | Purpose | Exposure |
|---|---|---|---|
| `5060/UDP` | Inbound | SIP signaling (`REGISTER`, `OPTIONS`, `INVITE`, `ACK`, `BYE`, `CANCEL`) | Trusted LAN / ATA only (unauthenticated) |
| `10000–10200/UDP` | Bidirectional | RTP G.711 audio media (`voice.rtp.port-min`..`port-max`) | Trusted LAN / ATA only (unencrypted) |
| `8080/TCP` | Inbound | REST call-control API (`/api/calls`) & health probes (`/q/health/*`) | Trusted LAN / localhost only (unauthenticated) |
| `443/TCP` | Outbound | Mistral AI REST & WebSocket APIs (`api.mistral.ai`) | Outbound internet (only in `mistral` mode) |

---

## Providing the Mistral API Key & Overrides

Mistral Realtime STT/TTS requires an API key from a **billed Mistral workspace** (unfunded/experiment workspaces return HTTP `402 Payment Required` on WebSocket upgrade). Never commit API keys to Git.

Quarkus accepts configuration through any of these mechanisms:
- **`.env` file (recommended for both Docker Compose and `./mvnw quarkus:dev`)**: Create `.env` in the repository root (git-ignored). Use the uppercase `VOICE_*` environment variable names from the table above so the same `.env` file works identically in Docker Compose `env_file` and local Quarkus dev mode:
  ```dotenv
  MISTRAL_API_KEY=your_mistral_api_key_here
  VOICE_AI_GREETING_MESSAGE="Guten Tag! Wie kann ich Ihnen helfen?"
  ```
  *(Dotted property names such as `voice.ai.greeting-message=...` are recognized by Quarkus when running locally, but **not** by Docker Compose `env_file` — prefer the uppercase `VOICE_*` names in `.env`.)*
- **Shell environment variables**: `export MISTRAL_API_KEY="your_mistral_api_key_here"` (any `voice.*` property maps to uppercase with underscores, e.g., `VOICE_AI_GREETING_MESSAGE`).
- **External properties file**: `java -Dquarkus.config.locations=/path/to/gateway.properties -jar target/quarkus-app/quarkus-run.jar`

---

## Language Customization

By default, the gateway runs with German telephony settings (`language=de`, `voice_481`). To run in English or another supported EU language, set these environment variables in `.env`:

```dotenv
VOICE_AI_LANGUAGE=en
VOICE_AI_MISTRAL_VOICE_ID=<your-mistral-voice-id>
VOICE_AI_GREETING_MESSAGE="Hello! How can I help you today?"
VOICE_AI_BARGE_IN_PROMPT_MESSAGE="Sorry, did you want to say something?"
VOICE_AI_TTS_ERROR_PROMPT_MESSAGE="Sorry, audio playback was interrupted. Please repeat your question."
VOICE_AI_SYSTEM_PROMPT="You are a friendly, concise telephone voice assistant. Reply in plain spoken sentences without Markdown, bullet lists, or emojis."
```

---

## Docker Compose Deployment

[`docker-compose.yml`](../docker-compose.yml) runs the multi-arch GHCR container image (`ghcr.io/harald-landvoigt/sip-agent-center`) with `network_mode: host` to avoid Docker NAT/conntrack overhead across the `10000–10200` UDP RTP port range.

1. Copy [`.env.example`](../.env.example) to `.env` and tighten permissions:
   ```bash
   cp .env.example .env
   chmod 600 .env
   ```
2. Set `VOICE_SIP_ADVERTISED_IP` to the Docker host's LAN IPv4 address and set `MISTRAL_API_KEY`.
3. Create host directories for optional RAG data and JSONL session logs (the container runs as UID `185`):
   ```bash
   mkdir -p ./rag-data ./session-logs
   chown -R 185:185 ./session-logs
   ```
4. Start the service:
   ```bash
   docker compose up -d
   ```

> **Building the container image locally (for forks / custom builds):**
> ```bash
> ./mvnw package -Dquarkus.container-image.build=true
> ```

---

## Packaging & Native Builds

### JVM Production JAR
```bash
./mvnw package
java -jar target/quarkus-app/quarkus-run.jar
```

### GraalVM Native Executable
```bash
./mvnw package -Dnative -Dquarkus.native.container-build=true
./target/sip-agent-center-1.0.0-SNAPSHOT-runner
```

---

## Management & Health Endpoints

- `GET /api/calls` — List live active calls, call duration, negotiated codec, and assigned RTP ports.
- `GET /api/calls/status` — Gateway overview (SIP listener state, advertised IP, active calls, RTP port pool availability).
- `DELETE /api/calls/{callId}` — Administratively hang up and terminate an active call session.
- `GET /q/health/ready` & `GET /q/health/live` — MicroProfile Health probes reporting SIP UDP listener, port pool, and session status.
