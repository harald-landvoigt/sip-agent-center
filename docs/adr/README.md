# Architecture Decision Records (ADRs)

This directory contains the **Architecture Decision Records (ADRs)** for `sip-agent-center`, following the **MADR (Markdown Any Decision Records)** minimal format.

ADRs capture *why* significant architectural and technical decisions were made, what alternatives were considered, and what trade-offs were accepted. For the living snapshot of how the system works today, see [ARCHITECTURE.md](../../ARCHITECTURE.md). For enforceable coding and concurrency rules, see [AGENTS.md](../../AGENTS.md).

---

## ADR Index

| ID | Title | Status | Date |
|---|---|---|---|
| [ADR-0001](0001-record-architecture-decisions.md) | Record Architecture Decisions | Accepted | 2026-11-26 |
| [ADR-0002](0002-native-sip-rtp-in-quarkus-without-pbx.md) | Terminate SIP and RTP Natively in Quarkus Without an External PBX | Accepted | 2026-11-26 |
| [ADR-0003](0003-driftless-20ms-rtp-pacing.md) | Use Dedicated Driftless 20ms RTP Pacing with Comfort Silence and Instant Barge-In Flush | Accepted (amended by [ADR-0009](0009-noise-resilient-barge-in-and-ask-back-recovery.md)) | 2026-11-26 |
| [ADR-0004](0004-vad-gated-cascaded-mistral-pipeline.md) | Support Pluggable AI Voice Pipelines with a VAD-Gated Cascaded Mistral Default | Accepted (amended by [ADR-0008](0008-eu-centric-ai-pipelines-remove-openai.md), [ADR-0009](0009-noise-resilient-barge-in-and-ask-back-recovery.md)) | 2026-11-26 |
| [ADR-0005](0005-static-prompt-seam-for-future-rag.md) | Isolate Static Prompt Composition as the Seam for Future RAG Integration | Accepted | 2026-11-26 |
| [ADR-0006](0006-mistral-realtime-tts-wire-protocol-and-ws-framing.md) | Mistral Realtime TTS Wire Protocol (`pcm_f32le`) and Large WebSocket Framing | Accepted | 2026-11-29 |
| [ADR-0007](0007-on-demand-markdown-section-retrieval.md) | On-Demand Per-Turn Markdown Section Retrieval from External Filesystem | Accepted | 2026-11-30 |
| [ADR-0008](0008-eu-centric-ai-pipelines-remove-openai.md) | Focus on EU-Centric AI Providers and Remove OpenAI Realtime Pipeline | Accepted | 2026-12-07 |
| [ADR-0009](0009-noise-resilient-barge-in-and-ask-back-recovery.md) | Noise-Resilient Barge-In Detection with Candidate Frame Replay and Ask-Back Recovery | Accepted | 2026-12-12 |

---

## Lifecycle & Statuses

- **Proposed**: Under discussion; not yet implemented or approved.
- **Accepted**: Approved and actively governs the architecture.
- **Deprecated**: No longer recommended, though not directly replaced by a single ADR.
- **Superseded by [ADR-NNNN]**: Replaced by a newer decision. Keep the original file intact and link to the replacement.

## How to Add or Supersede an ADR

1. Copy [`template.md`](template.md) to `docs/adr/NNNN-short-kebab-case-title.md` using the next sequential 4-digit number.
2. Fill in the context, decision drivers, considered options, chosen outcome, and trade-offs.
3. If replacing a previous decision, link `Supersedes: ADR-XXXX` in the new ADR and update the old ADR's status to `Superseded by ADR-NNNN` (do **not** rewrite the old ADR's historical body).
4. Add a row to the **ADR Index** table above.
