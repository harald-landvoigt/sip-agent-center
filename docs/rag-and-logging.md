# On-Demand Markdown RAG & Session Logging

The Mistral voice pipeline supports **per-turn Markdown section retrieval** directly from an external filesystem directory — **without preloading `.md` files into memory** and without any external vector database (see [ADR-0007](adr/0007-on-demand-markdown-section-retrieval.md)).

---

## How It Works

1. After each caller utterance is transcribed by Mistral STT, `FileSystemMarkdownRetriever` scans the configured directory asynchronously on a virtual thread (`md-rag-*`, never blocking the Vert.x event loop).
2. Each `.md` file is streamed line-by-line and split into sections by Markdown headings (`#`, `##`, `###`, etc.). YAML frontmatter (`--- ... ---`), hidden files/folders (`.` prefix), symlinks, and headings inside fenced code blocks are ignored automatically.
3. Sections are scored against the caller's transcript using German-friendly normalization (`ä/ae`, `ö/oe`, `ü/ue`, `ß/ss`, stop-word filtering, heading boost, and compound word matching).
4. Only the top `max-sections` exceeding `min-score` (within `max-context-chars`) are transiently injected into the current turn's system prompt via `MistralPromptComposer.composeTurnSystemPrompt(...)` — they are **never** stored in `conversationHistory`, and irrelevant greetings inject zero extra tokens.
5. Because files are read on demand, **editing, adding, or deleting `.md` files on disk takes effect immediately on the very next spoken turn** with no restart required.

---

## 1. Organize Your Markdown Knowledge Directory

Keep domain `.md` files in an external directory outside the Git repository (e.g. `../rag-data` or `/etc/sip-agent/rag-data`). Clear headings improve retrieval accuracy because heading and filename terms receive a `3x` weight boost:

```markdown
# Oeffnungszeiten

## Kundenservice
- Montag bis Donnerstag: 08:00 bis 17:00 Uhr
- Freitag: 08:00 bis 14:00 Uhr
- Samstag und Sonntag: geschlossen

## Abholung und Versand
- Paketabholung: Montag bis Freitag von 09:00 bis 16:00 Uhr
- Expressversand bei Bestellung bis 13:00 Uhr am selben Werktag
```

---

## 2. Enable RAG, Welcome Message & Session Logging

Add the following environment variables to your local `.env` (git-ignored — works identically in Docker Compose and `./mvnw quarkus:dev`), or pass JVM flags (`-Dquarkus.config.locations=...` or `-Dvoice.ai.greeting-message=...`):

```dotenv
# On-demand Markdown RAG (external filesystem)
VOICE_AI_KNOWLEDGE_ENABLED=true
VOICE_AI_KNOWLEDGE_DIRECTORY=/absolute/path/to/rag-data

# Optional: custom welcome greeting spoken on call pickup (requires app restart on change)
VOICE_AI_GREETING_MESSAGE="Grüss Gott! Wie kann ich Ihnen helfen?"

# Optional: per-call JSONL conversation & RAG audit logs
VOICE_SESSION_LOG_ENABLED=true
VOICE_SESSION_LOG_DIRECTORY=/absolute/path/to/session-logs
# Set true to also store the full injected Markdown text in each rag_retrieval event
VOICE_SESSION_LOG_INCLUDE_RAG_CONTENT=false
```

> **Note:** While edits to `.md` files in `voice.ai.knowledge.directory` take effect immediately on the next spoken turn, `voice.ai.greeting-message` (`VOICE_AI_GREETING_MESSAGE`) is read by Quarkus at startup and requires restarting the app after changes.
>
> **Tip (Docker / containers):** Mount your external Markdown folder read-only (`-v /host/rag-data:/data/rag:ro`) and your session log folder read-write (`-v /host/session-logs:/data/session-logs`), then pass `-e VOICE_AI_KNOWLEDGE_ENABLED=true -e VOICE_AI_KNOWLEDGE_DIRECTORY=/data/rag -e VOICE_AI_GREETING_MESSAGE="Grüss Gott! Wie kann ich Ihnen helfen?" -e VOICE_SESSION_LOG_ENABLED=true -e VOICE_SESSION_LOG_DIRECTORY=/data/session-logs`. See [`docs/configuration.md`](configuration.md#docker-compose-deployment) for the `docker-compose.yml` setup.

---

## 3. Tuning Retrieval Parameters

See [`docs/configuration.md`](configuration.md#configuration-reference) for all defaults.

- **Too few matches?** Lower `voice.ai.knowledge.min-score` slightly (e.g., `0.8`) or add domain synonyms to your Markdown section headings.
- **Too much context / slower LLM TTFT?** Lower `voice.ai.knowledge.max-sections` (e.g., `2`) or `voice.ai.knowledge.max-context-chars` (e.g., `2500`).
- **Large Markdown files?** Keep individual sections concise (`<= 1500` chars) with descriptive `##` subheadings so only the relevant facts are injected per turn.

---

## 4. Inspecting Console & Per-Call JSONL Logs

On each spoken turn, the console logs show the exact retrieved sections, scores, character counts, and latency:

```text
INFO  [MistralVoicePipeline] (vert.x-eventloop-thread-0) [call-123] Caller transcript (turn 1): Wann sind die Oeffnungszeiten vom Kundenservice?
INFO  [MistralVoicePipeline] (md-rag-0) [call-123] RAG turn 1 matched 1 section(s) in 1 ms (118 chars): [oeffnungszeiten.md#Oeffnungszeiten > Kundenservice (score=7.50, 118c)]
INFO  [MistralVoicePipeline] (vert.x-eventloop-thread-2) [call-123] Mistral reply (turn 1, 412 ms): ...
```

When `voice.session-log.enabled=true`, `ConversationSessionLogger` writes one `<yyyyMMdd-HHmmss>_<callId>.jsonl` file per call on a dedicated background daemon thread (`session-log-writer`):

```json
{"timestamp":"2026-11-30T11:05:01.123Z","callId":"call-123","event":"call_started","provider":"mistral","from":"sip:caller@lan","to":"sip:agent@lan","payloadType":8}
{"timestamp":"2026-11-30T11:05:01.130Z","callId":"call-123","event":"greeting","text":"Guten Tag! Wie kann ich Ihnen helfen?"}
{"timestamp":"2026-11-30T11:05:05.410Z","callId":"call-123","event":"caller_transcript","turnId":1,"text":"Wann sind die Oeffnungszeiten vom Kundenservice?"}
{"timestamp":"2026-11-30T11:05:05.412Z","callId":"call-123","event":"rag_retrieval","turnId":1,"query":"Wann sind die Oeffnungszeiten vom Kundenservice?","elapsedMs":2,"superseded":false,"matchCount":1,"sections":[{"sourceFile":"oeffnungszeiten.md","headingPath":"Oeffnungszeiten > Kundenservice","score":7.5,"chars":118}]}
{"timestamp":"2026-11-30T11:05:05.824Z","callId":"call-123","event":"assistant_reply","turnId":1,"elapsedMs":412,"text":"..."}
{"timestamp":"2026-11-30T11:05:08.200Z","callId":"call-123","event":"barge_in","cancelledTurnId":1}
{"timestamp":"2026-11-30T11:05:09.050Z","callId":"call-123","event":"barge_in_prompt","text":"Entschuldigung, wollten Sie etwas sagen?"}
{"timestamp":"2026-11-30T11:05:09.600Z","callId":"call-123","event":"tts_error_prompt","turnId":2,"stage":"tts_socket_closed","text":"Entschuldigung, die Sprachausgabe wurde unterbrochen. Bitte wiederholen Sie Ihre Frage."}
{"timestamp":"2026-11-30T11:05:10.000Z","callId":"call-123","event":"pipeline_error","turnId":2,"stage":"llm_stream_error","detail":"Mistral Chat HTTP 503: upstream unavailable"}
{"timestamp":"2026-11-30T11:05:12.000Z","callId":"call-123","event":"call_ended","durationMs":10877}
```

> **Note:** `barge_in_prompt` is only emitted when a barge-in produces no valid caller speech (noise below `min-speech-ms`, blank/punctuation-only STT output, or STT error) and `voice.ai.barge-in-prompt-message` is non-blank. `tts_error_prompt` is emitted when a mid-turn TTS error or `4403` policy disconnect triggers the fallback prompt configured via `voice.ai.tts-error-prompt-message` (capped at 1 consecutive prompt). `pipeline_error` records upstream STT, LLM stream, or active-turn TTS errors/disconnects so mid-sentence failures remain diagnosable even after container restarts.

---

## 5. Privacy & GDPR Considerations

- **Transcript & audit storage**: When `voice.session-log.enabled=true`, caller transcripts and assistant replies are written to `./session-logs`. `voice.session-log.include-rag-content` defaults to `false` to avoid duplicating knowledge base text inside call logs.
- **Access control & retention**: Restrict permissions on `./session-logs` (`chmod 700`, owned by container UID `185`), keep the directory out of version control (ignored in `.gitignore`), and rotate or purge old `.jsonl` files according to your retention policy.
- **Caller notice**: Live caller audio is streamed to Mistral AI (and optionally logged when enabled). Disclose AI call handling and any recording/logging in `voice.ai.greeting-message` (`VOICE_AI_GREETING_MESSAGE`).
