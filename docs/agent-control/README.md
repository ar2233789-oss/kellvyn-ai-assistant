# KN Laboratory — external agent continuity

This controller is external engineering infrastructure. It is not part of the KN runtime and does not add another conversational brain.

## What it does

- Persists mission identity and Capy thread ID in Git.
- Creates the initial thread with Capy's idempotent `requestId`.
- Uses Capy's `clientKey` to deduplicate recovery messages.
- Checks the thread's durable status on a scheduled runner.
- Leaves `working` and `waiting` threads alone.
- Resumes `idle` or `failed` threads only while the mission ledger is active.
- Pauses when Capy explicitly needs a human decision.
- Handles archived threads, HTTP 429, transient server/network failures and expired authentication.
- Recovers from machine replacement using pushed Git commits and the progress ledger, not VM memory or unpushed files.

## Required GitHub configuration

1. Add repository secret `CAPY_API_KEY` from Capy → Settings → API.
2. Add repository variable `CAPY_PROJECT_ID` for the Capy project connected to `ar2233789-oss/kellvyn-ai-assistant`.
3. Install/authorize the Capy GitHub App for this repository and verify that the Capy project can clone it. In the Capy project's repository settings, select `feat/kn004-n8n-bridge-20261204` as the working/base branch so the agent starts from the current KN-004 brain (not just `main`).
4. Ensure the Capy project environment has Java 17, Android SDK/Gradle and Python test dependencies. Store any required credentials in Capy's secret environment, never in Git.
5. GitHub only activates `schedule`, `workflow_dispatch` and `repository_dispatch` for a workflow file present on the default branch (`main`). The controller PR must be merged into `main` before its scheduled recovery or manual dispatch can run. Until then, the code is prepared but not active.
6. After the workflow is present on `main` and the two settings exist, open Actions → “KN Laboratory — Capy agent dispatch and recovery” and run `dispatch` once. Keep the stable mission ID; do not create duplicate missions.

## Recovery model and limitations

Capy cloud threads continue while the phone is off. Threads run in turns and resume on events such as CI, reviews, messages and timers. Cloud machines sleep when idle; disk survives ordinary sleep, but process memory and active processes do not. A replacement machine must restore from pushed Git state.

The controller can re-message an idle or failed thread, but it cannot guarantee Capy service availability, bypass an expired/revoked key, create credits, override model refusals, or recover unpushed edits from a destroyed VM. A 401 requires human reauthentication in Capy and updating the GitHub secret.

The 15-minute schedule is a recovery safety net, not a substitute for Capy's native event wakeups. Do not keep the VM awake continuously. Push a verified Git commit after each meaningful milestone.

## Safety boundaries

- Work only in a dedicated feature branch and open an unmerged PR.
- Never merge, release, publish an APK or change the default branch without explicit authorization.
- Never modify approved UI/layout/animation/effect/interface-lock files.
- Never add third-party model inference, external model weights, or agent orchestration to the KN brain.
- If Capy asks for a human decision, stop rather than fabricate approval.
- Every completion claim requires command output, exit status and an artifact/commit reference.
