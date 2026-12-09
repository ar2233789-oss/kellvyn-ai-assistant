# KN Laboratory — external agent continuity

This controller is external engineering infrastructure. It is not part of the KN runtime and does not add another conversational brain.

## What it guarantees

- The mission identity and Capy thread ID are persisted in Git.
- Initial thread creation uses Capy's idempotent `requestId`.
- Recovery messages use Capy's `clientKey` deduplication.
- A scheduled runner checks the durable thread status.
- `working` and `waiting` threads are left alone; no duplicate prompt is sent.
- An `idle` or `failed` thread is nudged only while the mission ledger remains active.
- A thread explicitly marked `needsYou` or carrying an `ask` is paused for a human decision.
- HTTP 429 honors Retry-After; transient network failures get bounded retries.
- HTTP 401 stops and requests human reauthentication. The controller never attempts to bypass login or mint credentials.
- Machine replacement is handled by resuming from pushed Git commits and the progress ledger, not by expecting RAM/processes to survive.

## Required GitHub configuration

1. Add repository secret `CAPY_API_KEY` from Capy → Settings → API.
2. Add repository variable `CAPY_PROJECT_ID` for the Capy project connected to `ar2233789-oss/kellvyn-ai-assistant`.
3. Install/authorize the Capy GitHub App for this repository and confirm the project checks out the repository.
4. Ensure the Capy project environment can run the Android Gradle and Python test commands; configure SDK/Java setup and any required secrets in Capy, not in committed files.
5. Keep the controller branch available. GitHub scheduled workflows execute only from the repository's default branch; until this workflow is merged into the default branch, scheduled recovery is not active. A manual workflow dispatch can test it on this branch.
6. From Actions → “KN Laboratory — Capy agent dispatch and recovery”, run `dispatch` once after the two settings above exist. Do not dispatch twice with a different mission ID for the same mission.

## Recovery model and limitations

Capy cloud threads continue while the phone is off. A thread works in turns and can wait for CI, reviews, messages or timers. Cloud machines sleep when idle; their disk survives ordinary sleep but process memory and running processes do not. A replacement machine must restore from pushed Git state. This controller can re-message a failed/idle thread, but it cannot guarantee Capy's service availability, bypass expired/revoked credentials, create credits, override a model refusal, or recover unpushed edits from a destroyed VM.

The 15-minute schedule is a recovery safety net, not a substitute for Capy's native event wakeups. Do not keep the VM awake continuously; allow it to sleep between tasks. Push a commit after each verified milestone.

## Safety boundaries

- Work only in a dedicated feature branch and open an unmerged PR.
- Never merge, release, publish an APK or change the default branch.
- Never modify approved UI/layout/animation/effect/interface-lock files.
- Never add third-party model inference, external model weights, or agent orchestration to the KN brain.
- If Capy asks for a human decision, stop rather than fabricate approval.
- Every completion claim requires command output, exit status and an artifact/commit reference.
