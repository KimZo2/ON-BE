#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

case "${1:-}" in
  up)
    if [[ ! -e local.env ]]; then
      (
        umask 077
        set -C
        {
          echo "ON_LOCAL_DB_PASSWORD=$(openssl rand -hex 24)"
          echo "ON_LOCAL_ACCESS_KEY=$(openssl rand -base64 48)"
          echo "ON_LOCAL_REFRESH_KEY=$(openssl rand -base64 48)"
          echo "ON_LOCAL_OAUTH_SECRET=$(openssl rand -hex 24)"
          echo "ON_LOCAL_FRIEND_INVITE_KEY=$(openssl rand -base64 32)"
        } > local.env
      )
    fi
    docker compose --env-file local.env -f compose.local.yml up -d --wait
    ;;
  down)
    docker compose --env-file local.env -f compose.local.yml down
    ;;
  oauth)
    exec node --env-file=local.env dev/oauth.mjs
    ;;
  test|run)
    export SPRING_PROFILES_ACTIVE=local
    if [[ "$1" == test ]]; then
      exec bash gradlew test --rerun-tasks
    fi
    exec bash gradlew bootRun
    ;;
  *)
    echo 'Usage: bash dev/local.sh up | test | oauth | run | down' >&2
    exit 2
    ;;
esac
