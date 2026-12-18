#!/usr/bin/env bash
# One-time setup for the Phone MCP relay on the VPS.
set -e
cd "$(dirname "$0")"

DOMAIN="${1:-phone.d-trade.online}"

if [ ! -f .env ]; then
  KEY=$(head -c 32 /dev/urandom | base64 | tr -dc 'a-zA-Z0-9' | head -c 32)
  printf 'RELAY_KEY=%s\nRELAY_DOMAIN=%s\n' "$KEY" "$DOMAIN" > .env
  echo "Created .env with a new key."
fi
. ./.env

if ss -ltn 2>/dev/null | grep -qE ':(80|443)\s'; then
  echo "Ports 80/443 are already in use, so Caddy is not started."
  echo "Point your existing web server for $RELAY_DOMAIN to http://127.0.0.1:7070 (WebSockets on)."
  docker compose up -d --build relay
else
  docker compose --profile https up -d --build
fi

echo
echo "Server URL for the app:  https://$RELAY_DOMAIN"
echo "Key for the app:         $RELAY_KEY"
echo "Claude connector URL:    https://$RELAY_DOMAIN/$RELAY_KEY/mcp"
