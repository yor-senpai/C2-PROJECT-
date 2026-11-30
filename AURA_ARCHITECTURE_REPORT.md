# AURA Architecture Report

> **Scope & Provenance**: This report documents the actual implementation of **AURA (`com.aura.aura_ui`)** verified from:
> 1. Public source repository `https://github.com/Dinesh210805/aura-android-use` (HEAD `a46a4b4`, cloned locally to `aura-android-use/`).
> 2. Local shipped release APK `aura-1.0.712.apk` (`161,788,364` bytes compressed; `SHA-256: 645ed31b81e573cfd99c7874c49806734db906b926d3c8ef07981d0483bfeefb`), inspected via REA (`rea inspect-apk-signature`, ZIP structure breakdown) after `/storage/emulated/0/MT2/apks/AURA Assistant_1.0.712.apk` returned `Permission denied` (`EACCES`) under Android scoped storage.
>
> Confirmed facts cite exact source file paths or REA output. Inferences and unmeasured runtime properties are labeled explicitly.

---

## 1. Module Layout & Application Entry

AURA's Android codebase (`aura-android/`) is organized into two Gradle modules plus a companion desktop bridge (`aura-mcp-connect/`):

1. **`:app` (`aura-android/app/build.gradle.kts`, namespace `com.aura.aura_ui`)**:
   - Jetpack Compose UI, Hilt DI, `AgentCore` runtime, `AuraAgent` Koog runner, Accessibility/Perception bridges, Live & Local Voice stacks, Foreground/WorkManager schedulers, Room DB (`agentcore.db` v4), and encrypted stores.
2. **`:mcp-server` (`aura-android/mcp-server/build.gradle.kts`, package `com.aura.mcp`)**:
   - Embedded Kotlin MCP server built on `io.modelcontextprotocol:kotlin-sdk-server`, Ktor, and `stream-webrtc-android`. Exposes all phone automation, perception, notification, browser, deep-link, media, file, contact, and system-intent tools through a single `McpServerBuilder`.
3. **Desktop Bridge (`aura-mcp-connect/`)**:
   - Companion PC bridge that pairs via PIN and communicates with AURA's Android `WebRtcMcpTransport` over DTLS-encrypted WebRTC DataChannels (`McpServerController.kt`).

### Startup Sequence (`AuraApplication.kt`)
- `AuraApplication.onCreate()` (`aura-android/app/src/main/java/com/aura/aura_ui/AuraApplication.kt`):
  - Hydrates `AppearanceStore`, `DiagnosticsStore`, `RemoteGateManager`, `RecordableVoiceStore`, and `ReadScreenImageStore`.
  - Restarts `WakeWordListeningService` if `wake_word_enabled` is enabled in `aura_settings` preferences.
  - Launches `AgentCore.get(this).start()` asynchronously on an `IO` coroutine scope.

---

## 2. AI Agent Loop & Orchestration

AURA actually contains **two complementary agent orchestrators**:

### A. Foreground Vision & Device Agent (`AuraAgent.kt` + `auraVisionToolLoopStrategy`)
- **Location**: `aura-android/app/src/main/java/com/aura/aura_ui/agent/AuraAgent.kt`
- **Framework**: JetBrains Koog (`ai.koog.agents.core.agent.AIAgent`, `MultiLLMPromptExecutor`) wired via in-memory MCP transport to `InProcessMcpServer` (`com.aura.mcp.server`).
- **Execution Loop**:
  1. Injects user profile (`profileBlockOrEmpty`), durable memories (`agentMemoryBlockOrNull`), per-app hints (`attachLearningsHintsIfAny`), and skills (`attachSkillsIfAny`).
  2. Attaches client-side meta-tools listed in `ClientToolCatalog.kt`:
     - `ask_user` (`AskUserBroker` HITL clarification / confirmation)
     - `set_plan`, `mark_step` (`RunLedgerController` plan bookkeeping)
     - `recall_memory`, `save_memory`, `forget_memory`
     - `set_reminder`
  3. Connects MCP `Client` over in-memory transport to `InProcessMcpServer`, exposing device tools (`read_screen`, `perceive_screen`, `tap`, `swipe`, `scroll`, `set_value`, `launch_app`, `open_deeplink`, `system_intent`, etc.).
  4. Runs `auraVisionToolLoopStrategy` bounded by `RunBudget` (iteration & token ceilings).
  5. Sanitizes final output with `ReplySanitizer` and `ToolCallDebris` (stripping raw leaked tool-call syntax or JSON fragments from user-visible text).

### B. Unified Always-On Engine (`agentcore/`: `AgentCore.kt`, `AgentEngine.kt`, `ContextAssembler.kt`)
- **Location**: `aura-android/app/src/main/java/com/aura/aura_ui/agentcore/` (`README.md`, `AgentCore.kt`, `AgentEngine.kt`, `ContextAssembler.kt`).
- Coordinates foreground chat, always-on background triggers, notifications, and scheduled `JobRunner` runs inside a Room-backed thread store (`agentcore.db`).
- **Context Assembly (`ContextAssembler.kt`)**:
  - Builds a structured prompt window combining stable system instructions, `<routes>` 5-tier tool selection guidance, active `RunLedger` task progress (`[CONTEXT_LEDGER]` / `RunLedger.kt`), compacted conversation history, skills, and retrieved memories.
  - Note on `RunLedger.kt` (`agentcore/RunLedger.kt`): Holds up to `MAX_ACTIONS = 12` recent action lines (`MAX_LINE = 140` chars, folding older actions into a counter so prompt bloat stops growing on multi-step automation runs) and `MAX_REQUEST = 300` chars.

---

## 3. Tool Registry, Action Verification & Cancellation

### Tool Registration (`mcp-server/.../server/McpServerBuilder.kt` & `agentcore/ToolHub.kt`)
- `McpServerBuilder.build(...)` constructs an MCP `Server` instance with shared `ServerSinks`:
  - `McpAuditLogger` (audit trail)
  - `ToolPhaseSink` (updates status chip verb)
  - `PostActionObserver` (`ScreenSettle` quiescence + before/after screen diff bundled into every screen-mutating tool response)
  - `ForegroundGate` (live foreground package check before acting)
  - `ControlLockGate` (`pausedByHuman` check: `human > local agent > MCP client`)
  - `DriverActivitySink` (arms human-touch yield detector on remote MCP traffic)
  - `ActionGuard` (`perceive_first`, stuck-loop detection, `confirm_before_finish`)
- **Routing Priority Ladder (from `McpServerBuilder.kt` & `SystemIntentTools.kt`)**:
  1. Direct Android **System Intents** (`system_intent`: alarms, timers, dial, SMS composer, calendar event, share sheet, maps navigation).
  2. **Notifications / Media / Contacts / Files** deterministic bridges.
  3. **Deep Links** (`list_app_deeplinks`, `resolve_deeplink`, `open_deeplink` — express lane skipping UI traversal).
  4. **DOM / Browser bridge** (`AppBrowserBridge` when active).
  5. **Accessibility UI Tree (`read_screen`) + Gestures (`tap`, `swipe`, `scroll`, `set_value`)** — default screen interaction.
  6. **Vision Fallback (`perceive_screen`)** — screenshot + OmniParser YOLO + ML Kit OCR (`som_id`s starting at `1001`) only when Accessibility Tree returns `ESCALATE` or lacks targets.

### Cancellation & Control Lock (`ControlLockStore.kt`)
- AURA enforces a strict priority order: **`human > local agent > MCP client`** (`ControlLockStore.kt`).
- `ControlLockStore` arms *only* when an agent or remote MCP client is actively driving (preventing false pauses during normal user phone usage).
- When a real human touch/scroll is detected (excluding AURA's own `SelfActionWindow` gesture echoes and `ask_user` answer inputs), `pausedByHuman` trips immediately and `ControlLockGate` refuses subsequent tool calls until the human explicitly resumes or releases the lock.

---

## 4. Safety, Permissions & Prompt-Injection Defense

- **App-side Safety (`agentcore/SafetyGate.kt`, `SecretPatterns`)**:
  - Tracks `TurnTaint` (when untrusted screen text/notifications enter context), applies egress filtering before external/side-effect calls, and redacts/blocks secrets (`AIza...`, API keys, tokens) from replies or clipboard/network leaks.
- **MCP-side Policy (`mcp-server/.../SensitivePolicy.kt`)**:
  - Enforces sensitive-package restrictions (banking, payment apps, password managers, authenticator apps, system settings/permissions) and screens outbound reply/text arguments.
- **Human-in-the-Loop Confirmation (`DestructiveGoal.kt`, `AskUserBroker`, `system_intent` pre-fill contract)**:
  - Actions involving sending messages, placing calls, payments, deletions, or high-risk deep links require explicit user confirmation or land on native OS confirmation UIs (dialer/SMS composer/calendar editor) rather than auto-submitting.

---

## 5. Model Provider Routing, Quotas & Recovery

- **Catalog & Endpoints (`ModelCatalog.kt`, `LlmEndpointCatalog.kt`, `ModelGateway.kt`)**:
  - Gemini default text model observed in source: `gemini-3.5-flash-lite` (alongside multi-provider support for Groq, OpenAI-compatible/custom endpoints, etc. via `ProviderRegistry`).
- **Quota & Error Classification (`QuotaExhaustion.kt`)**:
  - Parses HTTP status and body error signatures to distinguish recoverable **rate limits (`PER_MINUTE`)** vs **exhausted daily quota (`PER_DAY`)**, **billing/credit exhaustion (`OUT_OF_CREDIT`)**, and **transient server overload (`503 OVERLOADED`)**, extracting `retryDelayMs` when present.
- **Retry Policy (`AgentRetryPolicy.kt`)**:
  - Bounded backoff retries on transient `429 PER_MINUTE` and `5xx`, while **failing fast** without futile hammering on `401/403`, `404`, or `OUT_OF_CREDIT`.

---

## 6. Memory, Per-App Learning & Skills

- **Local Persistence (`agentcore/Memory.kt`, `ThreadStore.kt`, `agent/memory/EncryptedJsonStore.kt`)**:
  - Structured SQLite persistence via Room (`agentcore.db` v4 + FTS4 full-text search) paired with encrypted JSON stores (`androidx.security:security-crypto`).
  - Stores bounded user profile traits, durable extracted/manual facts (`save_memory`/`recall_memory`/`forget_memory`), conversation history, and searchable thread transcripts.
- **Skills (`agentcore/Skills.kt`, `agent/skills/`)**:
  - Prompt-injectable `SKILL.md`-style workflows (bundled + user-defined), also exposed via `McpServerBuilder.registerSkillPrompts(...)` as MCP prompts/slash-commands.
- **Per-App Learning (`agentcore/Learning.kt`, `LearningsGateway`)**:
  - Distills sanitized post-run traces (`TurnState.trace`, stripped of raw PII arguments per `RunLedger.kt`) during idle windows into per-app navigation hints (`attachLearningsHintsIfAny`).
