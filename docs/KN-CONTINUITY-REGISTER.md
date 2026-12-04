# KN continuity register — 2026-12-04

## Current state

- Repository: `ar2233789-oss/kellvyn-ai-assistant`
- Working branch: `feat/kn004-n8n-bridge-20261204`
- Base branch: `experiment/kn-cognitive-continuity-20261202`
- Review: draft PR [#39](https://github.com/ar2233789-oss/kellvyn-ai-assistant/pull/39)
- Main branch: unchanged
- Approved main chat UI: `MainActivity.java` restored to the exact base-branch blob; `.github/interface-lock.sha` not modified.
- KN architecture: one central Kotlin KN-004 brain. n8n is only an optional transport/automation system, not a second model or agent.

## Approved constraints

1. Do not replace KN-004 with an external model or another agent.
2. Keep the approved main interface untouched; do not change the interface-lock hash without explicit approval.
3. Network use remains behind the existing `Acesso à Web` gate.
4. n8n receives typed, bounded requests only. The first integration only creates `PENDING_APPROVAL` records.
5. Never treat model-provided details as executable code, shell commands, workflow IDs or arbitrary URLs.
6. Use HTTPS for remote endpoints; allow plain HTTP only to `localhost` or `127.0.0.1`.
7. Keep the n8n token out of prompts, source files and workflow JSON. Store it in Android Keystore and send it in the standard Authorization header.

## Completed in this work block

- Added `KellvynN8nConnectionStore.kt` for endpoint policy and encrypted local token storage.
- Added `KellvynN8nWebhookClient.kt` with bounded POST, timeouts, no redirects, idempotency header and strict acknowledgement verification.
- Added `KellvynN8nTools.kt`, registered in the central KN tool registry with an exact argument allowlist.
- Extended `BotTokenStore.kt` to support the n8n secret.
- Added Android Network Security Config that blocks cleartext by default and allows only loopback.
- Added a separate launcher shortcut `Configurar n8n`; the main `MainActivity.java` was restored after the first UI approach tripped the interface lock.
- Added unit tests for the task tool and endpoint policy.
- Added importable workflow `docs/n8n/kellvyn-kn-pending-approvals.workflow.json` and setup guide `docs/n8n/KN-N8N-BRIDGE.md`.
- Added `android.useAndroidX=true` to Gradle properties after the initial build exposed the missing project setting.
- Corrected the ScrollView layout issue found by the Android compiler.
- Corrected the n8n request validator to allow multiline task details while rejecting other control characters.

## Validation and evidence

- Workflow JSON: parsed successfully and passed static structural checks for its six expected nodes, request validation, upsert-by-`request_id`, rejection branch and response-after-persistence order.
- Web UI: web reference tests/build and screenshot capture passed in a Poco F6 comparison run.
- Android native compile: **not yet passing**. The first compile identified one error in the new setup screen's ScrollView params; that was corrected. Follow-up compile output still shows errors in existing experimental-base sources, including `BotRuntimeService.kt`, `KellvynAgentLabTraceStore.kt`, `KellvynAutomationTools.kt`, `KellvynPersistentTaskScheduler.kt`, `KellvynRuntime.kt`, `KellvynSpecialistEvaluationHarness.kt`, `KellvynSpecialistProfileStore.kt`, `KellvynVectorStudio.kt`, and duplicate declarations in neural source files.
- The separate Build APK workflow stops at the existing interface-lock mismatch before Gradle runs: the lock contains an older MainActivity blob hash than the experimental base branch. No hash was changed.
- A newer Poco F6 workflow run is still checking the Android compile; its final result must be added before claiming a test pass.

## Not completed

- No live n8n server is connected or hosted from this chat.
- No production webhook URL or secret has been supplied/configured.
- The workflow has not yet been imported/activated in the owner's n8n instance.
- No real n8n-to-Android round trip has been executed.
- No APK has been built and delivered from this PR.
- The PR is draft and unmerged; no changes have been merged into `main` or the base branch.

## Next steps

1. Confirm the latest Android emulator compile result and distinguish any remaining n8n-specific errors from the pre-existing experimental-base errors.
2. Resolve the existing KN-004 branch compile blockers without changing the approved interface.
3. Import the workflow JSON into the owner's n8n instance, create the `kn_pending_approvals` Data Table and configure Header Auth.
4. Configure the production webhook and token in the separate Android `Configurar n8n` shortcut.
5. Run a real test request, verify the row is persisted exactly once and verify the app only accepts the matching `PENDING_APPROVAL` acknowledgement.
6. Keep approval execution separate until a distinct owner-approved workflow and explicit action policies are implemented.

## n8n runtime work — 2026-12-04 (latest)

- Official Docker image `docker.n8n.io/n8nio/n8n:3.4.1` was successfully pulled in a disposable GitHub Actions runner. The container started, returned healthy, and printed version `3.4.1`.
- The KN workflow JSON was imported and the Server CLI `publish:workflow` command exited successfully in the live n8n container.
- The workflow now includes `Ensure pending approvals table`, configured to create/reuse `kn_pending_approvals` before the upsert. The acknowledgement remains downstream of persistence.
- First real HTTP smoke attempt returned n8n's 404 "webhook not registered". A second attempt with publication service disabled and container restart also returned "Cannot POST /webhook/kn-ci-smoke" immediately after health became available.
- Current smoke run `47393522899` includes an explicit readiness loop that POSTs the valid request until the production webhook actually returns 202, then runs invalid-payload (400) and replay/idempotency checks. At register update time the job has passed image pull, container startup, owner bootstrap, import and publish/restart; the webhook-readiness step is still in progress. No pass is claimed for the HTTP payload tests yet.
- The disposable CI instance is removed at job end; it is not a persistent n8n server and is not installed on the owner's Poco F6. No phone-side access or persistent production URL/secret was available from this chat.
- PR #39 remains draft/unmerged. Main branch and approved MainActivity UI remain unchanged.
