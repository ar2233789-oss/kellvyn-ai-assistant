# KN brain completion mission

## Objective
Make the native, single-brain KN implementation genuinely functional and verifiable, with the R&D Laboratory able to build, test, audit and integrate it without changing the approved Android interface.

## Required execution order
1. Audit the current KN-004 branch and the existing Lab branch. Produce a dependency map and a truthful gap list tied to concrete source files, symbols, tests and commits.
2. Reconcile the Lab with the current KN-004 implementation in an isolated feature branch. Preserve both lines of history; do not copy an old branch over the new brain.
3. Establish reproducible CI: Python tests, Gradle unit tests, Android instrumented tests, build artifacts and logs.
4. Verify tokenizer, model forward pass, causal attention, RoPE, normalization, loss/backpropagation, multi-block training, checkpoint integrity, memory boundaries and inference lifecycle. Fix real defects in small steps.
5. Validate model behavior on held-out Portuguese and instruction-following examples. Do not equate a compiling model or random weights with a competent assistant.
6. Connect the native KN runtime to the app only after explicit quality, safety and performance gates pass.
7. Measure performance and resource use on Poco F6/Android 16 where an authorized device or emulator is available. Mark unavailable tests NOT RUN.
8. Continue the next safe task after each verified milestone. Do not stop after producing a report.

## Hard constraints
- Exactly one conversational brain: native KN. No hosted LLM fallback, imported weights, third-party checkpoints or multi-agent orchestration inside KN.
- Capy is only an external engineering executor.
- No Copilot.
- No changes to approved UI, MainActivity layout, menus, animations, effects or interface-lock files.
- No direct push to default branch, no force push, no merge, no APK release/publication.
- No secrets in repository, logs or PR.
- Never claim a test passed without actually running it and recording the exit status.
- If a decision, permission, credential, hardware device or external account is required, pause only that blocked subtask and continue independent safe work.

## Completion criteria
The brain is not “ready” until source implementation, reproducible builds, unit/instrumented tests, held-out behavior evaluation, checkpoint round-trip, runtime integration and device performance gates have actual passing evidence. A status report alone is not completion.
