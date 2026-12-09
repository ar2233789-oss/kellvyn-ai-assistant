# KN Laboratory — external executor progress

**Updated:** 2026-12-09 UTC  
**Repository:** `ar2233789-oss/kellvyn-ai-assistant`  
**Working branch:** `integration/capy-kn-agent-recovery-20261209`  
**KN baseline:** `feat/kn004-n8n-bridge-20261204` at `4acb3eb557d27822ca543b038703cfdcf541ba62`  
**Mission:** `kn-brain-completion-2026-12-09`

## Current state

- [x] Created isolated integration branch from the current KN-004 branch.
- [x] Added the KN Lab engineering skill on this branch.
- [x] Added Capy API dispatch/recovery controller using only Python standard library.
- [x] Added durable mission state file and mission acceptance criteria.
- [x] Added GitHub Actions workflow for dispatch and periodic recovery.
- [x] Added unit tests for state validation, idempotency, waiting status, failed-thread recovery and human-decision pause.
- [x] Documented required Capy API/GitHub setup and recovery limitations.
- [ ] Execute Python tests in GitHub Actions (test code added; execution not yet available).
- [ ] Configure `CAPY_API_KEY` secret and `CAPY_PROJECT_ID` repository variable.
- [ ] Authorize Capy GitHub App for this repository.
- [ ] Merge the narrowly scoped recovery workflow into default branch (owner approval required; not done).
- [ ] Dispatch the first Capy cloud thread.
- [ ] Receive and verify first real agent execution evidence.

## Commits

- `53386c61c5506be0d5d5b300affb5a895994e995` — initial controller.
- `27db6d3556347e8e8a7d26327c8c3cf21baba4e2` — initial tests.
- `ece77dbfee9b74d7bf2da7ddbdae755a74819289` — recovery workflow.
- `316bc174a62b75407097bd08d0a39eaf4e39850e` — setup and recovery documentation.
- `249e3d9923f635d4f0e4ca1ee620e3e938defc2d` — KN completion mission.
- `57dce1d81b7fc223d758f93aed537a732773c5dd` — initial durable mission state.
- `7bbf3e22e147af3880883f83eef4b44fb2a7408c` — recovery state transition hardening.
- `e066f1619b9cc0af581d2172124d7e9ce3b0077c` — test import fix.
- `c6613b7e82d3e2171e744a78851a32db8491cdca` — engineering skill on current KN branch.
- `c3ed3597d8d9bf3e18000debbda8c2b517db9cfb` — clear human-block state after resume.
- `37e3029fdd06d3630a462a2c16af988bcf4c1fa8` — recovery behavior tests.
- `b09fd811dc76eb7458d30cf609c784d0c1f0f59c` — retry transient server errors and correct state tracking.
- `44f98d6573dc45c93f3be221d14fa5732e2185bb` — repair and expand recovery tests.
- `34e5d04422211305797194bc03c818ec42b3c8f5` — document default-branch workflow activation.
- `f6b1aaa74ab0931e00d148e93cc56924b5246a68` — current branch head at PR creation.

## Pull requests

- [PR #40 — controller on the KN-004 feature branch](https://github.com/ar2233789-oss/kellvyn-ai-assistant/pull/40): open, draft, mergeable; 8 files; not merged.
- [PR #41 — narrowly scoped activation workflow on main](https://github.com/ar2233789-oss/kellvyn-ai-assistant/pull/41): open, draft, mergeable; 8 files; not merged.
- Latest recorded source-branch head before this progress update: `fb57e008ad0ed4370540f4196df01828c1c8a69f`.

## Verification truth

No Python test, GitHub Actions run, Capy API call, Android Gradle build, APK build, emulator test or Poco F6 device test has been executed from this chat session. These are explicitly pending, not passed.

## Recovery behavior

- `working` / `waiting`: do not interrupt the agent or send duplicate prompts.
- `idle` / `failed`: send one idempotent continuation signal per distinct last-activity state while the mission remains active.
- `needsYou` / `ask`: pause automation and require the human decision; never invent approval.
- `archived`: unarchive, inspect state, then resume only if safe.
- HTTP 429 and transient 5xx/network failures: bounded retries.
- HTTP 401: stop and request human reauthentication.
- Machine replacement: restore from pushed Git commits and this ledger; never rely on VM memory or unpushed edits.

## Next action

Review the draft PR, execute tests once a runner is available, then configure the Capy project and API key. The first cloud agent has not yet been launched.
