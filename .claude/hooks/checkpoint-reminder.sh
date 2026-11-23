#!/bin/sh
# PostToolUse hook (Bash): after a `git commit`, remind Claude that the step checkpoint is due.
# Never blocks and never loops: always exits 0, ignores checkpoint commits, produces no tool calls itself.
cmd=$(jq -r '.tool_input.command // ""' 2>/dev/null) || exit 0
case "$cmd" in
  *"git commit"*) ;;
  *) exit 0 ;;
esac
case "$cmd" in
  *"docs(checkpoint)"*) exit 0 ;;   # the checkpoint's own commit must not trigger another reminder
esac
printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"A git commit just ran. Per CLAUDE.md, the step checkpoint (/checkpoint step) is due before asking the user or moving on. If this commit ended a phase or initiative, that checkpoint level is due as well."}}'
exit 0
