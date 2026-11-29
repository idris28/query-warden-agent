#!/bin/zsh
# Starts QueryWarden's MCP server for an AI assistant (Claude Desktop, Claude Code, …).
#
# Assistants start this without your terminal's environment, so it loads your shell settings
# quietly: ANTHROPIC_API_KEY (and QW_DB_URL, if you set it there) come from your environment,
# never from the assistant's config file. Only MCP messages may go to stdout.
#
# Without ANTHROPIC_API_KEY the server still works: ask_question is off, run_sql and the rest work.
[ -f ~/.zshrc ] && source ~/.zshrc >/dev/null 2>&1
cd "$(dirname "$0")" || exit 1
if [ ! -f target/querywarden.jar ]; then
  echo "Build QueryWarden first: mvn -q -DskipTests package" >&2
  exit 1
fi
exec java -jar target/querywarden.jar mcp "$@"
