# Configuration, Deployment & Management

This guide is the authoritative reference for configuring `sip-agent-center` via `application.properties`, `.env`, environment variables, or Docker Compose.

---

## Configuration Reference

Default values live in [`src/main/resources/application.properties`](../src/main/resources/application.properties) and are mapped by [`VoiceGatewayConfig`](../src/main/java/com/landvoigtit/config/VoiceGatewayConfig.java).

| Property | Default Value | Description |
|---|---|---|
| `voice.sip.host` | `0.0.0.0` | Bind address for SIP signaling UDP socket |
| `voice.sip.port` | `5060` | SIP signaling port (RFC 3261 default) |
| `voice.sip.advertised-ip` | *(auto-detected)* | Public or LAN IPv4 address advertised in SDP `c=IN IP4` |
| `voice.rtp.port-min` | `10000` | Start of dynamic RTP UDP port allocation range |
| `voice.rtp.port-max` | `10200` | End of dynamic RTP UDP port allocation range |
| `voice.rtp.ptime-ms` | `20` | Audio packetization interval in milliseconds |
| `voice.audio.preferred-codec` | `PCMA` | Preferred G.711 codec (`PCMA` or `PCMU`) |
| `voice.audio.vad-rms-threshold` | `350.0` | RMS amplitude threshold to detect human speech |
| `voice.audio.vad-silence-ms` | `600` | Silence duration in ms before declaring speech ended |
| `voice.ai.provider` | `mistral` (`echo` in `%test`) | AI backend: `mistral` or `echo` |
| `voice.ai.api-key` | `""` | Optional fallback API key (used by Mistral if `voice.ai.mistral.api-key` is unset) |
| `voice.ai.system-prompt` | *(built-in German/EN prompt)* | Persona instructions for the AI assistant |
| `voice.ai.mistral.api-key` | *(fallback `voice.ai.api-key`)* | Mistral API key (`Authorization: Bearer`, defaults to `${MISTRAL_API_KEY:}`) |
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
- **Local `.env` (dev)**: Create `.env` in the repository root (git-ignored, or symlink `ln -s ../.env .env`):
  ```dotenv
  MISTRAL_API_KEY=your_mistral_api_key_here
  ```
  *(Quarkus also accepts dotted property names like `voice.ai.mistral.api-key=...` inside `.env`, while `MISTRAL_API_KEY=...` also works with shell `source` and Docker `--env-file`.)*
- **Environment variables (production/Docker)**: `export MISTRAL_API_KEY="your_mistral_api_key_here"` (any `voice.*` property maps to uppercase with underscores, e.g., `VOICE_AI_MISTRAL_GREETING_MESSAGE`).
- **External properties file**: `java -Dquarkus.config.locations=/path/to/gateway.properties -jar target/quarkus-app/quarkus-run.jar`

---

## Language Customization

By default, the gateway runs with German telephony settings (`language=de`, `voice_481`). To run in English or another supported EU language, override these properties in `.env` or environment variables:

```dotenv
voice.ai.mistral.language=en
voice.ai.mistral.voice-id=<your-mistral-voice-id>
voice.ai.mistral.greeting-message=Hello! How can I help you today?
voice.ai.system-prompt=You are a friendly, concise telephone voice assistant. Reply in plain spoken sentences without Markdown, bullet lists, or emojis.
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
