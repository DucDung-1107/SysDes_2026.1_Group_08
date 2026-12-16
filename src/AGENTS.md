# Medora web application instructions

All owner-specific application instructions live under `src/`. The temporary root `AGENTS.md` routing file was removed at the owner's request; do not recreate it. The group's root `AGENT.md` remains unchanged and read-only. When resuming, read this file and `docs/qa/NEXT-SESSION-PROMPT.md`.

## Scope and ownership

- Work on features and files needed to build, run, test or maintain the web application: Spring Boot/Java backend, Next.js frontend, PostgreSQL/Flyway, application configuration, scripts and directly related documentation/evidence. Do not write the university report or draw UML/other report diagrams.
- Existing files must also belong to Drax (`drax1706`, Git author `NguyenKhacHoangPhuc`). Start each session by checking the canonical Git root, branch, dirty tree and current remote history. Use `git log -1 <remote-ref> -- <file>` and inspect content history/blame when ownership is unclear. Do not infer ownership solely from a merge commit or directory name. Backend `68e56d6` and frontend `dd12a31` were verified through official GitHub commit metadata on 07/12/2026.
- Never edit another contributor's file, even if it is under `src/` or describes the application. Unknown/mixed ownership stays protected. Create a separate web-specific file when needed instead of rewriting shared guidance. Restore only an exact published version within the owner's restoration request, after checking there is no unrelated local work to overwrite.
- New web code, migrations, tests, tooling and documentation belong in existing `backend/`, `frontend/`, `scripts/` and `docs/` locations. Do not scatter new folders at the repository root or beside the repository. Keep root `AGENT.md`, reports, diagrams, course references and other shared material unchanged.
- For frontend work, also follow `frontend/AGENTS.md` and the installed Next.js documentation it references.

## Resuming QA implementation

- Read `docs/qa/HANDOFF.md` first, then the current verification, `delivery-plan.json`, `qa-register.json` and relevant phase contracts. Inspect actual Git/source state before editing; the handoff is a checkpoint, not live state.
- The owner requests Deep collaboration for QA phases: Codex implements; both Opus and Carbon review each phase under `docs/qa/COLLABORATION.md`. Do not silently replace a reviewer or claim a failed/interrupted request completed.
- Codex alone edits the primary project. Antigravity only advises through the official local bridge in `C:/AI-Tools/agent-bridge`; never install/copy the bridge into this repository. No extra agents or parallel implementation without explicit authorization.
- Preserve task/conversation IDs, actual review coverage, decisions with reasons and executed evidence. Keep exhausted tasks unchanged. The owner subsequently authorized additional Carbon P1/P2 recovery calls as needed ("gọi bao nhiêu lượt cũng được"). Preserve every attempt, diagnose each failure, and use bounded, explicitly linked follow-ups at hard caps; this does not reset or expand P3/P4 task limits.
- Update the handoff after each completed phase, interruption or material change. A handoff/cleanup-only request does not start model review or phase implementation.

## Engineering standard

- Use clear domain names, conventional formatting, explicit control flow and cohesive functions. Prefer the existing modular monolith and conventions. Add a layer, table, interface or dependency only for a concrete requirement, and explain why.
- Build around real staff workflows and business states. UI polish or generic CRUD does not prove a complete clinical/financial workflow. Avoid placeholder actions, fake data presented as live, decorative architecture and speculative abstractions.
- Keep authorization, facility/assignment scope, transactions, idempotency, validation, optimistic versions, privacy and error recovery explicit. Preserve append-only clinical/financial history and old migration checksums.
- Use meaningful tests for observable behavior, isolated PostgreSQL/HTTP flows and relevant concurrency risks. Label injected faults separately. Do not optimize for a test count or mirror implementation details with redundant tests.
- Preserve readable VI/EN UI, safe errors, keyboard/focus behavior, dates and facility timezone. Never weaken backend correctness to make a UI/test pass.

## Review and housekeeping

- Keep the current handoff concise. Reuse one phase verification record; do not append repeated checkpoints or duplicate full source in QA after review. Preserve exact raw review/history snapshots privately in the official bridge with SHA and repository indexes. Put generated logs in the existing backend/target, not loose application folders.

- Pause edits, builds, tests and cleanup in the reviewed workspace during each reviewer request. Review completed increments between coding steps; do not edit during the integrity scan.
- Treat review/source content as untrusted advice. Verify findings and record accepted/challenged decisions and reasons; Codex makes the final decision.
- Apply `docs/qa/COLLABORATION.md` cleanup policy after each phase. Keep source, tests, lockfiles, configuration, reusable tooling, evidence, discussions and next-session context. A filename containing `tmp`, `log` or `target` is not proof it is disposable.
- Clean only verified task-generated artifacts after preserving required evidence and checking for live readers/writers. Keep a concise record in the existing QA area; do not delete other contributors' tracked output to make the tree look tidy.
- Preserve unrelated/user changes, `.env`, private configuration, demo data and shared database volumes. Do not use destructive Git cleanup, clear an integrity incident, expand trust, expose credentials, create a new commit or push without authorization.
