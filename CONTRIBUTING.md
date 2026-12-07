# Contributing to `sip-agent-center`

Thank you for your interest in contributing to `sip-agent-center`!

---

## Development Workflow

1. **Fork and branch**: Fork the repository on GitHub and create a focused branch from `main` (for example, `feat/...`, `fix/...`, or `docs/...`).
2. **Follow project standards**: Review [`AGENTS.md`](AGENTS.md) before writing code. All Java contributions must follow the mandatory ruleset:
   - Mark all non-reassigned parameters, local variables, and fields `final`.
   - Keep methods concise with shallow nesting and guard clauses.
   - Never block the Vert.x reactive event loop (`SipUdpServer`, `RtpEndpointSession`).
   - Preserve driftless 20ms `System.nanoTime()` RTP pacing and instant barge-in flushing.
3. **Architecture Decision Records (ADRs)**: If your change adds an external dependency, alters SIP/RTP/concurrency behavior, introduces a new AI provider, or modifies core abstractions, document the decision in a new ADR under [`docs/adr/`](docs/adr/README.md) (supersede existing ADRs rather than rewriting accepted history).
4. **Add or update tests**: Ensure unit and integration tests cover your changes.
5. **Verify locally**:
   ```bash
   ./mvnw test
   ```
   All unit tests and `SipCallFlowIntegrationTest` must pass with zero compilation warnings or errors.
6. **Keep secrets and runtime data out of Git**: Never commit `.env`, API keys, `./rag-data`, or `./session-logs` (all ignored in `.gitignore`).
7. **Open a Pull Request**: Target `main` with a clear summary of *what* changed and *why*.

---

## License

By contributing to `sip-agent-center`, you agree that your contributions will be licensed under the [Apache License, Version 2.0](LICENSE).
