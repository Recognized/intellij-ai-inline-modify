#!/bin/bash
# Hook script for Claude Code UserPromptSubmit event
# Writes a signal file when user submits a prompt (Claude starts working)

# Read JSON input from stdin (we don't need it, but consume it)
cat > /dev/null

# Get the project directory from environment variable set by Claude Code
PROJECT_DIR="${CLAUDE_PROJECT_DIR:-$(pwd)}"

# Create signals directory if it doesn't exist
SIGNALS_DIR="$PROJECT_DIR/.claude/signals"
mkdir -p "$SIGNALS_DIR"

# Write current timestamp to signal file
echo "$(date +%s%N)" > "$SIGNALS_DIR/start"

# Exit successfully (allow the prompt)
exit 0

