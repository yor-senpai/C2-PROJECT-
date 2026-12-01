# C2 — Quota Message Leak & Model Fallback Root Cause Report

## 1. Actual Root Causes Found

1. **Internal Routing Notices Were Prepended Directly to Assistant Replies (Cause B, C & D)**:
   - `C2App.sendTurn()` previously constructed:
     ```kotlin
     val noticePrefix = res.notice?.let { "[$it]\n" }.orEmpty()
     val fullReply = noticePrefix + res.reply
     messages += C2ChatMessage(..., content = fullReply)
     memoryRepo.appendHistory("assistant", fullReply)
     ```
   - `LlmClient.executeWithPrimaryKey()` also appended two separate diagnostic sentences into `notices` (`"Switched model from 'gemini-3.8-flash'..."` + `"Primary model had quota/availability limit; responded with 'gemini-3.5-flash-lite' under your Primary API key."`).
   - Saving `fullReply` into `memoryRepo.appendHistory` persisted the diagnostic bracketed prefix and sent it back into future `priorHistory` prompts on every turn.

2. **No Per-Model Quota Cooldown Tracker**:
   - When `gemini-3.8-flash` returned `Daily Quota (429)` (RPD exhausted / `RequestsPerDay`), `LlmClient` forgot the failure immediately after the turn completed. Every subsequent user message sent another doomed request to `gemini-3.8-flash`, hit HTTP 429 again, fell back to `gemini-3.5-flash-lite` again, and injected the notice into every reply.

3. **Unverified Static Fallback List**:
   - Fallback selection did not consult `/v1beta/models` `supportedGenerationMethods` before routing, risking switches to models unavailable to the key's project.

---

## 2. Relevant Source Files & Functions

- `android/app/src/main/java/com/c2/companion/agent/LlmClient.kt`: `executeWithPrimaryKey()`, `recordCooldown()`, `activeCooldownFor()`, `clearCooldown()`, `probeAndRecoverPrimaryModel()`, `fetchVerifiedCatalog()`, `parseVerifiedModelCatalog()`, `classifyHttpError()`.
- `android/app/src/main/java/com/c2/companion/agent/C2AgentLoop.kt`: `AgentRunResult`, `runTurn()`.
- `android/app/src/main/java/com/c2/companion/agent/ActionGuard.kt`: `ReplySanitizer.stripLegacyQuotaPrefix()`, `ReplySanitizer.sanitizeFinalReply()`.
- `android/app/src/main/java/com/c2/companion/agent/C2RuntimeStateManager.kt`: `SystemModelNotice`, `publishSystemModelNotice()`, `clearSystemModelNotice()`.
- `android/app/src/main/java/com/c2/companion/ui/C2App.kt`: `sendTurn()`, history pagination loader, System Model Notice banner.

---

## 3. Changes Made

- **Eliminated All Diagnostic Text From Chat & History**:
  - `C2App.sendTurn()` now renders and persists strictly `cleanReply` (`ReplySanitizer.stripLegacyQuotaPrefix(res.reply)`).
  - Historical chats previously polluted with `[Switched model from ...]` or `[Primary model had quota...]` are stripped automatically on load and before building `priorHistory`.
  - Routing metadata is emitted only via `C2RuntimeStateManager.publishSystemModelNotice(SystemModelNotice)`, rendered in a subtle dismissible system pill (`[Recheck Primary]` / `✕`), and never spoken aloud via TTS.
- **Deduplicated System Status & Smart Model Cooldown**:
  - Added `modelCooldowns` in `LlmClient`:
    - `RATE_LIMIT_MINUTE (429 RPM)`: respects `Retry-After` (minimum 15s cooldown if inline retry bypassed).
    - `QUOTA_EXHAUSTED_DAY (429 RPD)`: 15-minute cooldown (or `Retry-After`) so C2 stops hammering a daily-exhausted primary model on every turn.
    - `QUOTA_LIMIT_ZERO` / `MODEL_NOT_FOUND (404)`: 30-minute cooldown.
  - `C2RuntimeStateManager.publishSystemModelNotice` deduplicates identical `noticeKey`s so the indicator is never repeated.
- **Dynamic Verified Fallback & Primary Model Recovery**:
  - `fetchVerifiedCatalog()` inspects `/v1beta/models` `supportedGenerationMethods` and restricts fallback choices to dynamically verified `generateContent` models under the **single Primary Gemini API key** (no backup API key exists).
  - Calling `probeAndRecoverPrimaryModel()` (or cooldown expiration followed by a successful primary call) clears the cooldown entry and clears the stale system notice automatically.

---

## 4. Test Evidence

- Verified end-to-end in `C2CoreTests.quotaFallback_deduplicatesNotice_keepsReplyClean_andRecoversPrimaryModel` using a mocked OkHttp `Interceptor` reproducing `gemini-3.8-flash` 429 RPD -> verified `gemini-3.5-flash-lite` fallback -> clean reply check -> cooldown skip on Turn 2 -> `probeAndRecoverPrimaryModel()` restoring `gemini-3.8-flash` & clearing `systemModelNotice` -> legacy prefix stripping. See `C2_TEST_RESULTS.md`.

---

## 5. Remaining Limitations

- Daily quota (`RequestsPerDay`) resets according to Google AI Studio's midnight Pacific Time window; when a project genuinely has 0 remaining RPD across all fallback models, C2 surfaces an honest 429 error instead of inventing quota.
