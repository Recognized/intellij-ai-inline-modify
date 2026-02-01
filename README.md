# Claude Code IntelliJ Integration

![Build](https://github.com/Recognized/intellij-ai-inline-modify/workflows/Build/badge.svg)

A lightweight IntelliJ plugin that connects your IDE to [Claude Code](https://docs.anthropic.com/en/docs/claude-code) running in a tmux session. Select code, type a prompt, and let Claude Code handle the rest.

## How It Works

1. **Select code** in your editor (or just place your cursor)
2. **Press the shortcut** (default: `Ctrl+Shift+Enter`)
3. **Type your prompt** in the popup that appears
4. **Press Enter** — the popup closes and a visual indicator shows processing
5. **Claude Code executes** your request in the tmux session
6. **Indicator clears** when done

```
┌──────────────────────────────────────┐
│  Your IDE                            │
│  ┌────────────────────────────────┐  │
│  │  function calculate(x) {      │  │
│  │    return x * 2;  ← selected  │  │
│  │  }                            │  │
│  │     ┌─────────────────────┐   │  │
│  │     │ Add error handling  │   │  │
│  │     └─────────────────────┘   │  │
│  └────────────────────────────────┘  │
└──────────────────────────────────────┘
                    │
                    ▼
            tmux: claude-code
         "Add error handling to
          calculate function..."
```

## Prerequisites

- **tmux** installed and running
- **Claude Code** running in a tmux session
- IntelliJ-based IDE (IntelliJ IDEA, WebStorm, PyCharm, etc.)

### Quick Setup for Claude Code in tmux

```bash
# Create a new tmux session for Claude Code
tmux new-session -d -s claude-code

# Attach and start Claude Code
tmux attach -t claude-code
claude  # Start Claude Code CLI
```

<!-- Plugin description -->
Connect your IntelliJ IDE to Claude Code running in tmux. Select code, write a prompt, and send it directly to your local Claude Code session. A minimal, keyboard-driven workflow for AI-assisted coding.

Features:
- Single keyboard shortcut to trigger AI assistance
- Lightweight prompt popup near your cursor
- Visual indicator while processing
- Direct integration with Claude Code via tmux
<!-- Plugin description end -->

## Installation

- Using the IDE built-in plugin system:

  <kbd>Settings/Preferences</kbd> > <kbd>Plugins</kbd> > <kbd>Marketplace</kbd> > <kbd>Search for "Claude Code IntelliJ Integration"</kbd> >
  <kbd>Install</kbd>

- Manually:

  Download the [latest release](https://github.com/Recognized/intellij-ai-inline-modify/releases/latest) and install it manually using
  <kbd>Settings/Preferences</kbd> > <kbd>Plugins</kbd> > <kbd>⚙️</kbd> > <kbd>Install plugin from disk...</kbd>

## Configuration

<kbd>Settings/Preferences</kbd> > <kbd>Tools</kbd> > <kbd>Claude Code Integration</kbd>

- **Tmux session name**: Name of the tmux session running Claude Code (default: `claude-code`)
- **Keyboard shortcut**: Customize the trigger shortcut

## Development

See [PLAN.md](./PLAN.md) for the development roadmap and technical details.

### Building

```bash
./gradlew build
```

### Running in Development

```bash
./gradlew runIde
```

---
Plugin based on the [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template).
