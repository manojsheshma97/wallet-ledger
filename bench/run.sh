#!/bin/bash
# Measures the service on this computer, about two minutes each. Stop the app first.
#   ./bench/run.sh service   speed, repeated requests, Kafka and bank failures
#   ./bench/run.sh locking   five ways to lock, in PostgreSQL only
# Writes src/main/resources/static/measured-*.json, which the Developer page reads.
# Uses its own databases and Kafka topic, so your wallets are not touched.
cd "$(dirname "$0")/.." || exit 1
case "$1" in service|locking) ;; *) echo "Choose: ./bench/run.sh service, or ./bench/run.sh locking"; exit 1;; esac
for PORT in 8080 8088 8090; do
  if nc -z localhost $PORT 2>/dev/null; then echo "Port $PORT is in use. Run ./stop.sh first."; exit 1; fi
done
trap ./stop.sh EXIT
if [ "$1" = locking ]; then
  docker compose up -d --wait postgres || exit 1
  java bench/Measure.java locking
  exit
fi
sql() { docker compose exec -T postgres psql -q -U wallet "$@"; }
docker compose up -d --wait || exit 1
sql -c 'DROP DATABASE IF EXISTS wallet_bench WITH (FORCE)' -c 'CREATE DATABASE wallet_bench' || exit 1
mkdir -p target
# optimizedLaunch starts faster but keeps Java from running at full speed, so it is off.
DB_URL=jdbc:postgresql://localhost:5434/wallet_bench SERVER_PORT=8088 EVENTS_TOPIC=wallet-events-bench \
  mvn -q spring-boot:run -Dspring-boot.run.optimizedLaunch=false > target/bench.log 2>&1 &
for _ in $(seq 120); do curl -sf localhost:8088/actuator/health >/dev/null && break; sleep 0.5; done
java bench/Measure.java service || exit 1
sql -c 'DROP DATABASE IF EXISTS wallet_bench WITH (FORCE)'
