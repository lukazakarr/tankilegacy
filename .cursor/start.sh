#!/usr/bin/env bash
#
# Cloud Agent start phase for the tankilegacy repository.
#
# Per-boot reconciliation: make sure MariaDB is up and reachable before the
# game server terminal launches. It is idempotent and returns once the
# database is ready (it does not hold the foreground).
set -euo pipefail

DB_PASSWORD="Nout11#4456"

echo "[start] Ensuring MariaDB is running..."
sudo mkdir -p /var/run/mysqld
sudo chown mysql:mysql /var/run/mysqld

db_up() {
  sudo mariadb -e "SELECT 1" >/dev/null 2>&1 \
    || mysql -h 127.0.0.1 -u root -p"$DB_PASSWORD" -e "SELECT 1" >/dev/null 2>&1
}

if ! db_up; then
  sudo -b bash -c 'mariadbd-safe --datadir=/var/lib/mysql >/var/log/mariadb.log 2>&1'
fi

for _ in $(seq 1 30); do
  db_up && break
  sleep 1
done

if db_up; then
  echo "[start] MariaDB is ready on 127.0.0.1:3306."
else
  echo "[start] ERROR: MariaDB did not become ready in time." >&2
  exit 1
fi
