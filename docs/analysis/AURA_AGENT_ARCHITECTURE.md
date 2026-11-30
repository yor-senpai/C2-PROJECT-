# AURA Agent & MCP Architecture

> **Source files inspected**:
> - `aura-android/app/src/main/java/com/aura/aura_ui/agent/AuraAgent.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/agent/ClientToolCatalog.kt`
> - `aura-android/app/src/main/java/com/aura/aura_ui/agent/DestructiveGoal.kt`
> - `aura-android/mcp-server/build.gradle.kts`

## 1. On-Device Agent Loop (`AuraAgent.kt`)
- Built on JetBrains **Koog** (`ai.koog.agents.core.agent.AIAgent`) with `MultiLLMPromptExecutor`.
- Connects via an **in-memory transport** to `InProcessMcpServer` (`com.aura.mcp.server`), exposing 36 device tools wrapped as a Koog `ToolRegistry`.
- Uses `auraVisionToolLoopStrategy` with `RunBudget` (max iterations/tokens), `AgentRetryPolicy`, `AskUserBroker` (HITL confirmation), and `ReplySanitizer`.
- Injects `profileBlockOrEmpty`, `agentMemoryBlockOrNull`, `attachLearningsHintsIfAny`, and `attachSkillsIfAny` into the prompt context.

## 2. Memory & Skills
- `EncryptedJsonStore` + `HistoryMemory` + `memoryService` (`agent/memory/`) store user profile, conversation history, and per-app learned hints.
- Skills (`agent/skills/`, `assets/skills/`) are attached dynamically when relevant.

## 3. MCP Server (`:mcp-server`)
- Uses `io.modelcontextprotocol:kotlin-sdk-server` + Ktor + `stream-webrtc-android`.
- Enforces `SensitivePolicy` and `McpAuditRegistry` on every tool call.
