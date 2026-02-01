#!/bin/bash
# Hook script for Claude Code Stop event
# Writes a signal file when Claude finishes responding

# Read JSON input from stdin (we don't need it, but consume it)
cat > /dev/null

# Get the project directory from environment variable set by Claude Code
PROJECT_DIR="${CLAUDE_PROJECT_DIR:-$(pwd)}"

# Create signals directory if it doesn't exist
SIGNALS_DIR="$PROJECT_DIR/.claude/signals"
mkdir -p "$SIGNALS_DIR"

# Write current timestamp to signal file
echo "$(date +%s%N)" > "$SIGNALS_DIR/stop"

# Exit successfully (allow the stop)
exit 0

