## Summary

<!-- Describe what this PR changes and why. -->

## Related Issue

<!-- Fixes #(issue) -->

## Verification

- [ ] `./mvnw test` passes (including `SipCallFlowIntegrationTest`)

## Checklist

- [ ] Code follows the Java 21 & concurrency rules in `AGENTS.md` (`final` params/locals, non-blocking event loop, 20ms pacing)
- [ ] Documentation updated (`README.md`, `ARCHITECTURE.md`, `docs/`) if behavior or configuration changed
- [ ] New ADR added under `docs/adr/` (and indexed in `docs/adr/README.md`) if architectural decisions changed
- [ ] No API keys, `.env`, internal LAN logs, or private runtime data included
