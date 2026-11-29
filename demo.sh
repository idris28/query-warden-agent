#!/usr/bin/env bash
# QueryWarden demo in one command: starts PostgreSQL in Docker, builds the app, fills the sample
# `shop` database and opens the web page on http://localhost:8080.
#
#   export ANTHROPIC_API_KEY=sk-ant-...
#   ./demo.sh                 (PORT=9090 ./demo.sh for another port)
#
# Demo only: `setup` recreates the sample schema each time, and refuses to touch any database
# that doesn't look like a QueryWarden demo database.
set -euo pipefail
cd "$(dirname "$0")"

need() { command -v "$1" >/dev/null 2>&1 || { echo "Please install $2 first." >&2; exit 1; }; }
need docker "Docker (with Docker Compose)"
need java "Java 21 or newer"
need mvn "Maven"
if ! docker info >/dev/null 2>&1; then
  echo "Docker isn't running. Start Docker Desktop (or the Docker service), then run this again." >&2
  exit 1
fi
java_major=$(java -version 2>&1 | sed -nE 's/.*version "([0-9]+).*/\1/p' | head -1)
if [ "${java_major:-0}" -lt 21 ]; then echo "Java 21 or newer is needed (found ${java_major:-unknown})." >&2; exit 1; fi
if [ -z "${ANTHROPIC_API_KEY:-}" ]; then
  echo "Set your Anthropic API key first:  export ANTHROPIC_API_KEY=sk-ant-..." >&2
  exit 1
fi

export QW_DB_URL="${QW_DB_URL:-jdbc:postgresql://localhost:5433/shop}"
port="${PORT:-8080}"

echo "1/4  Starting PostgreSQL 16 in Docker (localhost:5433)…"
docker compose up -d --wait

echo "2/4  Building QueryWarden (tests skipped; run 'mvn test' for them)…"
mvn -q -DskipTests package

echo "3/4  Creating the sample data and the read-only database user…"
java -jar target/querywarden.jar setup

echo "4/4  Starting the web page: open http://localhost:${port}  (Ctrl-C to stop)"
exec java -jar target/querywarden.jar serve --port "${port}"
