> Kết quả hiện tại ngày 07/12/2026: 13 unit + 64 integration backend, 56 unit frontend, 18 browser đạt. Xem [P1–P2](P1-P2.md) và verification-p1-p2.json trong docs/qa để biết từng ca, lịch sử chạy và giới hạn. Các số liệu checkpoint bên dưới là lịch sử, không đại diện toàn bộ source hiện tại.

# Reproducing the QA checkpoint

This checkpoint implements optional work email and the first reception/reference
slice. P1 still needs localization and broader acceptance evidence. P2–P8 are not
complete. The full QA register must not be marked passed from these tests.

## Backend

Use JDK 21, Maven and the existing embedded PostgreSQL dependencies:

```powershell
cd src/backend
mvn -Ppostgres-it verify
```

The suite creates its own PostgreSQL 17 instances under OS temporary directories and never
uses the demo datasource. `AccountEmailIT` tests optional/invalid email, trimming,
case normalization, updates, clearing, global authorization and concurrent creates.
An old profile-update request that omits email preserves the existing value.
On update, an omitted/null email leaves it unchanged; an explicit empty string
clears it. The current form sends an empty string when the operator clears the field.
`ReceptionReferencesIT` tests scoped choices, resource eligibility, readable codes,
idempotent booking, canonical alias lookup and authorization. The migration test
upgrades an actual V7 database and verifies completed encounter evidence remains
byte-for-byte unchanged, with its database guard still active.

Carbon regression checks also cover canonical-patient updates after a real merge,
unknown/foreign staff returning the same privacy-safe 404, newline/mixed-case room
requirements across lookup, availability, booking and procedure allocation, and
rescheduling a delayed order without retaining its old current resolution reason.
`Stage56IT` verifies that a second procedure review is rejected without changing
the saved row or adding an event. V10 also prevents direct database changes to
the recorded reviewer/time; V7 and its historical evidence rules are preserved.

## Frontend and browser

```powershell
cd src/frontend
npm ci
npm run lint
npm run typecheck
npm test
npm run build
```

Playwright is a development dependency because these contracts depend on actual
form focus, native selects, retained inputs, cookies and real HTTP responses.
Unit tests alone do not establish those behaviors. Configuration follows the
[official web server guide](https://playwright.dev/docs/test-webserver).

Prepare the test classpath, then start the browser runner:

```powershell
cd src/backend
mvn test-compile dependency:build-classpath "-Dmdep.outputFile=target/test-classpath.txt" "-Dmdep.includeScope=test"
node ../scripts/browser-tests.mjs
```

Install the matching Chromium binary once with `npx playwright install chromium`
from `src/frontend` if it is not already available. Set `JAVA_HOME` to JDK 21 when
Java is not on PATH. The runner creates a fresh synthetic clinic on an ephemeral
loopback API port and starts Next.js on `127.0.0.1:3108`. It refuses to reuse another
server. Do not point these tests at a shared or production database.

Browser coverage:

- Duplicate work email returns a real 409, displays field feedback and retains the
  draft; correcting the email produces a real 201.
- Invalid email produces local field validation without submitting an account.
- A possible duplicate patient can be inspected within the retained form. The
  operator must explicitly acknowledge the review and supply a reason.
- Patient creation and name/code selection lead to booking with readable BN/LH
  references. Changing the doctor clears dependent service/room selections. A
  competing booking receives a real 409 and retains the complete draft.
- Selecting the second available slot submits and persists that exact time and
  room, instead of silently falling back to the first slot.

All accounts, passwords and patients in these fixtures are synthetic. Runtime
fixture files, logs, traces and screenshots stay under Git-ignored `target` and
`.test-results`. The fixture server receives a stop marker after the run and also
has a 20-minute watchdog. No application test hooks are included in the production
classpath. The runner and Java fixture are test infrastructure, not application
features.

## Current limits

The owner approved the exact 34-file Medora egress scope. The first model attempt
was interrupted by a client timeout and remains counted; its full-workspace
after-check was not persisted. Comparing the supplied 34 files with their stored
snapshot found no changes. Stale locks were recovered only after verifying their
owner process had ended. No integrity incident was cleared.

The second implementation attempt completed: strict plan-mode permissions, zero
tool calls and unchanged full-workspace integrity. Carbon reported truncated
context despite the bridge retaining the full supplied material. Its feedback
therefore establishes partial review coverage. Codex verified/fixed confirmed
findings and ran the regression checks above; those fixes have not received a
third model review. Architecture is 3/3 and implementation is 2/2, including the
interrupted attempt. See [REVIEW.md](REVIEW.md) for decisions and limitations.

Browser evidence currently covers Vietnamese desktop flows above. English,
responsive/keyboard coverage and the other QA subcases remain pending. Ở checkpoint cũ bean validation dùng 400; P1–P2 hiện dùng 422 cho semantic validation và 400 cho malformed transport, đã cập nhật client/tests.
No payment merchant credentials, public callback ingress or real gateway test has
been configured by this checkpoint.

The automated PostgreSQL/browser fixtures do not require Docker. Running the
project's Compose demo requires Docker Desktop's Linux engine; follow the existing
project README and preserve its database volumes and credentials.
