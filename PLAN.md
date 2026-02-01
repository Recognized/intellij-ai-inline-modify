# Development Plan: IntelliJ Claude Code Integration Plugin

## Overview

This plugin provides a lightweight integration between IntelliJ-based IDEs and Claude Code running in tmux. It adds a single action that allows users to select code, write a prompt, and send it to a local Claude Code session for processing.

## User Flow

1. User selects code in the editor (or places cursor somewhere)
2. User presses keyboard shortcut (e.g., `Ctrl+Shift+Enter` or configurable)
3. Prompt popup appears near the selection
4. User types their prompt/instruction
5. User presses Enter to submit (or Escape to cancel)
6. Popup closes
7. Visual indication appears around the selected range (e.g., gutter icon, background highlight, or border)
8. Prompt is sent to Claude Code via tmux
9. If Claude stalls (asks question, needs permission) → indicator changes to "Stalled - check terminal"
10. User goes to terminal to resolve stall, then processing continues
11. When Claude Code finishes, indication is cleared

### Request Queuing

When the agent is already busy processing a request:
1. User can still trigger new prompts (requests are queued)
2. New request is added to queue with its own visual indicator
3. Queue is processed sequentially - one request at a time
4. Each indicator clears when its request completes

```
Request 1 ──► [Processing...] ──► Done ✓
Request 2 ──► [Queued]        ──► [Processing...] ──► Done ✓
Request 3 ──► [Queued]        ──► [Queued]        ──► [Processing...]
```

**Note**: We reuse a single tmux session - no parallel execution to avoid conflicts.

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                        IntelliJ IDE                             │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │                      Editor                                 ││
│  │  ┌─────────────────────────────────────────────────────────┐││
│  │  │  Region A [Indicator - Processing]  ← current request   │││
│  │  │  Region B [Indicator - Queued]      ← waiting           │││
│  │  │  Region C                           ← idle              │││
│  │  └─────────────────────────────────────────────────────────┘││
│  │           │                                                 ││
│  │           ▼                                                 ││
│  │  ┌─────────────────────────────────────────────────────────┐││
│  │  │  Prompt Popup (lightweight text field)                  │││
│  │  └─────────────────────────────────────────────────────────┘││
│  └─────────────────────────────────────────────────────────────┘│
│                          │                                      │
│                          ▼                                      │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │              TmuxClaudeCodeService                          ││
│  │  - Manages single Claude Code session                      ││
│  │  - Maintains request queue                                 ││
│  │  - Polls terminal for idle pattern to detect completion    ││
│  │  - Detects stalls (questions, permissions) → updates UI    ││
│  └─────────────────────────────────────────────────────────────┘│
│                          │                                      │
│                          ▼                                      │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │                   Request Queue                             ││
│  │  [Request 1: Processing] → [Request 2: Queued] → [...]     ││
│  └─────────────────────────────────────────────────────────────┘│
└─────────────────────────────────────────────────────────────────┘
                           │
                           ▼
┌─────────────────────────────────────────────────────────────────┐
│                 tmux: claude-code                               │
│  ┌─────────────────────────────────────────────────────────────┐│
│  │                   Claude Code CLI                           ││
│  │  (standard mode - may ask questions/permissions)           ││
│  │  User resolves stalls directly in terminal                 ││
│  └─────────────────────────────────────────────────────────────┘│
└─────────────────────────────────────────────────────────────────┘
```

## Implementation Tasks

### Phase 1: Core Action & Popup
- [ ] **1.1** Create `SendToClaudeCodeAction` - the main editor action
- [ ] **1.2** Register action in `plugin.xml` with keyboard shortcut
- [ ] **1.3** Implement prompt popup UI (lightweight balloon/popup near caret)
- [ ] **1.4** Handle popup lifecycle (show, submit, cancel)

### Phase 2: Visual Indication
- [ ] **2.1** Create `ProcessingIndicator` component with states:
  - **Processing**: Agent is actively working
  - **Queued**: Request waiting in queue
  - **Stalled**: Agent needs user input (check terminal)
- [ ] **2.2** Implement range highlighter for selected code region
- [ ] **2.3** Add gutter icon or status indicator
- [ ] **2.4** Ensure indicator clears on completion/cancellation
- [ ] **2.5** Stalled state should be visually distinct (e.g., warning color, different icon)

### Phase 3: Tmux Integration
- [ ] **3.1** Create `TmuxClaudeCodeService` for tmux communication
- [ ] **3.2** Implement session management:
  - Connect to existing tmux session or create new one
  - Start Claude Code CLI (standard mode, no special flags)
  - Ensure session is ready before sending prompts
- [ ] **3.3** Implement command to send prompt to tmux session
  - Format: `tmux send-keys -t <session> '<prompt>' Enter`
- [ ] **3.4** Implement completion detection:
  - Poll tmux pane output for idle pattern (e.g., `>` prompt or specific marker)
  - Configurable polling interval
- [ ] **3.5** Implement stall detection:
  - Detect when Claude is waiting for user input (questions, permission prompts)
  - Update indicator to "Stalled" state
  - User resolves stall manually in terminal
  - Continue polling - when stall resolves, detect completion or next stall
- [ ] **3.6** Handle errors (tmux not running, session not found, etc.)
- [ ] **3.7** Implement request queue:
  - Queue new requests when agent is busy
  - Process queue sequentially
  - Track queue state for UI indicators

### Phase 4: Configuration
- [ ] **4.1** Add settings page for:
  - Tmux session name (default: `claude-code`)
  - Custom keyboard shortcut
  - Indicator style preferences
  - Idle detection pattern (regex for detecting Claude is ready)
  - Polling interval for completion detection
- [ ] **4.2** Persist settings using IntelliJ's `PersistentStateComponent`

### Phase 5: Polish & Edge Cases
- [ ] **5.1** Request queue management:
  - Visual distinction between "processing" and "queued" indicators
  - Show queue position in indicator tooltip
- [ ] **5.2** Add cancel functionality:
  - Cancel current request (sends Ctrl+C to tmux)
  - Cancel queued request (removes from queue)
  - Cancel all (clear queue + cancel current)
- [ ] **5.3** Handle editor/file changes during processing
- [ ] **5.4** Add notification for completion/errors

## Technical Details

### Prompt Format
When sending to Claude Code, include minimal context (current file only):
```
In file: <file_path>

<user_prompt>
```

**Note**: We intentionally keep context minimal (just the file path). Claude Code can read the file itself if needed. If Claude asks questions or needs permissions, the UI will indicate a stall and user resolves it in the terminal.

### Tmux Communication
```bash
# Start Claude Code session (run once at plugin startup or first use)
tmux new-session -d -s claude-code "claude"

# Send prompt to Claude Code session
tmux send-keys -t claude-code "your prompt here" Enter

# Capture pane output for pattern matching
tmux capture-pane -t claude-code -p

# Check if Claude is idle (completed) - look for prompt pattern
tmux capture-pane -t claude-code -p | tail -5 | grep -q "^>" && echo "idle"

# Check if Claude is stalled (waiting for user input)
# Look for question patterns, permission prompts, etc.
tmux capture-pane -t claude-code -p | grep -q "STALL_PATTERN" && echo "stalled"

# Cancel current operation
tmux send-keys -t claude-code C-c
```

### Completion Detection
We detect Claude Code completion using **Claude Code hooks**:
- Plugin sets up hooks in `.claude/settings.local.json` when first creating a session
- `Stop` hook fires when Claude finishes responding - writes timestamp to `.claude/signals/stop`
- Plugin polls the signal file for changes
- When signal file is updated after request was sent, completion is detected

This approach is more reliable than terminal pattern matching because:
- Hooks are officially supported by Claude Code
- No need to parse complex terminal output with spinners
- Works regardless of terminal configuration or Claude's output format

### Hook Setup
The plugin automatically creates:
- `.claude/settings.local.json` - Hook configuration
- `.claude/hooks/notify-start.sh` - Called when user submits prompt
- `.claude/hooks/notify-stop.sh` - Called when Claude finishes
- `.claude/signals/` - Directory for signal files

### Stall Detection (TODO)
When Claude needs user input:
- User manually resolves in terminal
- When Claude finishes, Stop hook fires and plugin detects completion

## Files to Create/Modify

### New Files
- `src/main/kotlin/.../actions/SendToClaudeCodeAction.kt` - Main action
- `src/main/kotlin/.../ui/PromptPopup.kt` - Popup UI component
- `src/main/kotlin/.../ui/ProcessingIndicator.kt` - Visual indicator (processing vs queued states)
- `src/main/kotlin/.../services/TmuxClaudeCodeService.kt` - Tmux communication, polling, auto-response
- `src/main/kotlin/.../services/RequestQueue.kt` - Request queue management
- `src/main/kotlin/.../settings/PluginSettings.kt` - Configuration

### Files to Modify
- `src/main/resources/META-INF/plugin.xml` - Register action, settings
- `src/main/resources/messages/MyBundle.properties` - UI strings

### Files to Remove (template code)
- `src/main/kotlin/.../toolWindow/MyToolWindowFactory.kt`
- `src/main/kotlin/.../startup/MyProjectActivity.kt`
- Corresponding registrations in `plugin.xml`

## Dependencies

- IntelliJ Platform SDK (already configured)
- No external dependencies needed for tmux communication (uses `ProcessBuilder`)

## Design Decisions (Resolved)

1. **Completion detection**: ✅ Poll tmux output for idle prompt pattern (regex configurable)

2. **Multi-file context**: ✅ Only current file path is sent. Claude Code can read files itself if needed.

3. **Stall handling**: ✅ Detect all stalls (questions, permission prompts) and show in UI. User resolves stalls manually in terminal.

4. **Session management**: ✅ Single session, reused for all requests. Requests are queued and processed sequentially. No parallel execution.

5. **Claude Code mode**: ✅ Standard mode (no `--dangerously-skip-permissions`). User maintains full control via terminal.

6. **Platform support**: ✅ Windows requires WSL. macOS/Linux use native tmux.

## Platform Support

- **Windows**: Requires WSL with tmux installed
- **macOS/Linux**: Native tmux support

## TODOs (Figure Out Later)

```kotlin
// DONE: Idle detection now uses Claude Code hooks instead of terminal parsing
// The Stop hook writes to .claude/signals/stop when Claude finishes

// TODO: Determine patterns that indicate Claude is stalled (waiting for user input)
// This includes: questions, permission prompts, Y/n prompts, numbered options, etc.
// For now, users must check terminal manually when processing takes too long
fun isClaudeStalled(terminalOutput: String): Boolean {
    TODO("Figure out stall detection patterns from actual Claude Code output")
}
```

## Success Criteria

- [ ] User can trigger action with keyboard shortcut
- [ ] Prompt popup appears and accepts input
- [ ] Visual indication shows processing state
- [ ] Prompt is successfully sent to tmux/Claude Code
- [ ] Completion detected via terminal pattern matching
- [ ] Indication clears when processing completes
- [ ] Requests queue when agent is busy
- [ ] Queued requests show "queued" indicator
- [ ] Stalls detected and shown in UI (questions, permissions, etc.)
- [ ] User can resolve stalls in terminal, processing continues automatically

