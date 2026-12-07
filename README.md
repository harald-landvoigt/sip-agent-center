# Quarkus Voice Gateway for Grandstream HT-813 & AI Telephony

[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Quarkus](https://img.shields.io/badge/Quarkus-3.40.1.1-blue.svg)](https://quarkus.io/)
[![Protocol](https://img.shields.io/badge/Signaling-SIP%20(RFC%203261)-green.svg)](https://datatracker.ietf.org/doc/html/rfc3261)
[![Media](https://img.shields.io/badge/Media-RTP%20(RFC%203550)%20%7C%20G.711-blueviolet.svg)](https://datatracker.ietf.org/doc/html/rfc3550)

A native Quarkus voice gateway connecting a **Grandstream HT-813** (and similar SIP analog telephone adapters) directly to an EU-centric real-time AI voice agent (**Mistral AI Realtime STT/LLM/TTS** or offline **Echo** loopback).

**No external PBX (Asterisk/FreePBX) is required.** SIP signaling and bidirectional RTP media terminate natively inside Quarkus using reactive Vert.x UDP sockets.

---

## Highlights

- **Direct SIP & Phone Audio**: Handles SIP calls (`UDP 5060`) and live audio (`UDP 10000-10200`) natively with G.711 A-law (`PCMA`) and u-law (`PCMU`) — no external PBX required.
- **Smooth Audio & Instant Barge-In**: Keeps 20ms phone audio smooth and drift-free, detects caller speech automatically, and stops AI playback the moment the caller interrupts.
- **EU-Centric Mistral AI Pipeline**: Streams speech-to-text only while the caller talks (`$0` billed during silence), generates live chat replies, and speaks back via Mistral Realtime TTS (default German *Heidi*), plus an offline `echo` mode for ATA testing.
- **On-Demand Markdown RAG**: Searches an external `.md` folder on each turn without preloading — edits to your Markdown files take effect immediately on the next spoken turn.
- **Ready to Operate**: REST call-control API (`/api/calls`), health probes (`/q/health/ready`), optional per-call JSONL conversation and RAG logs, and Docker Compose deployment.

---

## Quickstart

### Option A: Docker Compose (Recommended for Deployment)

```bash
cp .env.example .env && chmod 600 .env
# Edit .env: set VOICE_SIP_ADVERTISED_IP and MISTRAL_API_KEY (billed Mistral workspace)
mkdir -p ./rag-data ./session-logs && chown -R 185:185 ./session-logs
docker compose up -d
```

### Option B: Local Development (Java 21)

1. Provide a Mistral API key from a billed workspace in a local `.env` file (git-ignored):
   ```dotenv
   MISTRAL_API_KEY=your_mistral_api_key_here
   ```
2. Verify tests and launch Quarkus Dev Mode:
   ```bash
   ./mvnw test
   ./mvnw quarkus:dev
   ```
3. Useful local endpoints:
   - Status API: <http://localhost:8080/api/calls/status>
   - Readiness probe: <http://localhost:8080/q/health/ready>
   - Quarkus Dev UI: <http://localhost:8080/q/dev/>

---

## Documentation

| Document | Contents |
|---|---|
| [Configuration & Deployment](docs/configuration.md) | Full `voice.*` property reference, Docker Compose, JVM/native builds, REST & health endpoints |
| [Markdown RAG & Session Logging](docs/rag-and-logging.md) | External `.md` knowledge setup, tuning, console & per-call JSONL audit logs |
| [Grandstream HT-813 Setup](docs/ht813-setup.md) | FXO landline forwarding settings, European disconnect tone config, verified live call trace |
| [Architecture](ARCHITECTURE.md) | System overview, SIP/RTP sequence diagram, and package/component breakdown |
| [Development Guidelines](AGENTS.md) | Mandatory Java 21 ruleset, concurrency invariants, and ADR governance |
| [Architecture Decision Records](docs/adr/README.md) | MADR decision log (`ADR-0001`..`ADR-0008`) |

---

## Project Layout

```text
.
├── src/main/java/com/landvoigtit/   # sip/, rtp/, audio/, session/, ai/ (knowledge/, mistral/), api/, config/
├── src/main/resources/              # application.properties
├── src/test/java/com/landvoigtit/   # Unit & end-to-end SIP/RTP integration tests
├── docs/                            # Operational guides & ADRs (docs/adr/)
├── docker-compose.yml               # Production container deployment (host networking)
├── .env.example                     # Example environment variables
├── ARCHITECTURE.md                  # System architecture & diagrams
└── AGENTS.md                        # Coding standards & agent guidelines
```
