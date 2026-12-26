#!/bin/sh
# Starts the databases, the app and its fake bank. Open http://localhost:8080. Stop it with ./stop.sh
cd "$(dirname "$0")" || exit 1
if nc -z localhost 8080 2>/dev/null; then
  echo "Port 8080 is in use, so the app may already be running. Open http://localhost:8080"
  exit 1
fi
docker compose up -d --wait || exit 1
exec mvn -q spring-boot:run
