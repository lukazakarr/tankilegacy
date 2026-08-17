#!/usr/bin/env bash
#
# Cloud Agent install phase for the tankilegacy repository.
#
# Prepares durable, source-derived state after checkout:
#   * system toolchain (JDK 17 + MariaDB) when missing
#   * the "flashtanki" database (schema + credentials the server expects)
#   * the FlashTanki Kotlin game-server fat jar
#
# It is idempotent: safe to run repeatedly and against a warm snapshot.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SERVER_DIR="$REPO_ROOT/Flash-Tanki-main"
GRADLE_VERSION="7.4.1"
GRADLE_HOME="$HOME/.gradle-dist/gradle-${GRADLE_VERSION}"
JAVA_17_HOME="/usr/lib/jvm/java-17-openjdk-amd64"

# Credentials the server hard-codes in
# Flash-Tanki-main/src/main/resources/META-INF/persistence.xml
DB_NAME="flashtanki"
DB_PASSWORD="Nout11#4456"

echo "[install] Repository root: $REPO_ROOT"

# ---------------------------------------------------------------------------
# 1. System packages (JDK 17 for the Gradle 7.4.1 toolchain + MariaDB)
# ---------------------------------------------------------------------------
NEED_PKGS=()
[ -d "$JAVA_17_HOME" ] || NEED_PKGS+=(openjdk-17-jdk-headless)
command -v mariadbd >/dev/null 2>&1 || command -v mysqld >/dev/null 2>&1 || NEED_PKGS+=(mariadb-server mariadb-client)
command -v unzip >/dev/null 2>&1 || NEED_PKGS+=(unzip)
command -v curl  >/dev/null 2>&1 || NEED_PKGS+=(curl)

if [ "${#NEED_PKGS[@]}" -gt 0 ]; then
  echo "[install] Installing system packages: ${NEED_PKGS[*]}"
  sudo apt-get update -y
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y "${NEED_PKGS[@]}"
else
  echo "[install] System packages already present."
fi

export JAVA_HOME="$JAVA_17_HOME"
export PATH="$JAVA_HOME/bin:$PATH"
java -version

# ---------------------------------------------------------------------------
# 2. MariaDB: ensure it is running, then provision database + credentials
# ---------------------------------------------------------------------------
echo "[install] Provisioning MariaDB database '$DB_NAME'..."
sudo mkdir -p /var/run/mysqld
sudo chown mysql:mysql /var/run/mysqld

if ! sudo mariadbd-safe --help >/dev/null 2>&1 && ! command -v mysqld_safe >/dev/null 2>&1; then
  echo "[install] ERROR: MariaDB server binary not found" >&2
  exit 1
fi

# Start a temporary server if none is answering.
if ! (sudo mariadb -e "SELECT 1" >/dev/null 2>&1 || mysql -u root -p"$DB_PASSWORD" -e "SELECT 1" >/dev/null 2>&1); then
  echo "[install] Starting MariaDB..."
  sudo -b bash -c 'mariadbd-safe --datadir=/var/lib/mysql >/var/log/mariadb-install.log 2>&1'
  for _ in $(seq 1 30); do
    (sudo mariadb -e "SELECT 1" >/dev/null 2>&1 || mysql -u root -p"$DB_PASSWORD" -e "SELECT 1" >/dev/null 2>&1) && break
    sleep 1
  done
fi

# Run admin SQL, preferring passwordless unix-socket auth (fresh install),
# falling back to password auth (already-provisioned snapshot).
db_admin() {
  if sudo mariadb -e "SELECT 1" >/dev/null 2>&1; then
    sudo mariadb "$@"
  else
    mysql -u root -p"$DB_PASSWORD" "$@"
  fi
}

# The JDBC URL uses 127.0.0.1; reverse DNS maps that to 'localhost', so the
# server authenticates as root@localhost. Give both host forms the password.
db_admin <<SQL
CREATE DATABASE IF NOT EXISTS \`$DB_NAME\` CHARACTER SET utf8;
ALTER USER 'root'@'localhost' IDENTIFIED VIA mysql_native_password USING PASSWORD('$DB_PASSWORD');
CREATE USER IF NOT EXISTS 'root'@'127.0.0.1' IDENTIFIED BY '$DB_PASSWORD';
GRANT ALL PRIVILEGES ON *.* TO 'root'@'127.0.0.1' WITH GRANT OPTION;
FLUSH PRIVILEGES;
SQL

# Import the base schema only on a fresh database. The dump's ADD CONSTRAINT
# statements are not re-runnable, and Hibernate (hbm2ddl=update) reconciles the
# schema on every boot anyway, so importing once is sufficient.
TABLE_COUNT="$(mysql -h 127.0.0.1 -u root -p"$DB_PASSWORD" -N -B \
  -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME';" 2>/dev/null || echo 0)"
if [ "${TABLE_COUNT:-0}" -eq 0 ]; then
  echo "[install] Importing base schema..."
  mysql -h 127.0.0.1 -u root -p"$DB_PASSWORD" "$DB_NAME" < "$SERVER_DIR/flashtanki.sql"
else
  echo "[install] Schema already present ($TABLE_COUNT tables); skipping import."
fi
echo "[install] Database ready."

# ---------------------------------------------------------------------------
# 3. Build the FlashTanki server fat jar
# ---------------------------------------------------------------------------
# The repository .gitignore excludes *.jar, so the Gradle wrapper jar is not
# checked in. Fetch a pinned Gradle distribution and build with it directly.
if [ ! -x "$GRADLE_HOME/bin/gradle" ]; then
  echo "[install] Downloading Gradle ${GRADLE_VERSION}..."
  mkdir -p "$HOME/.gradle-dist"
  curl -sSL -o "/tmp/gradle-${GRADLE_VERSION}-bin.zip" \
    "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"
  unzip -q -o "/tmp/gradle-${GRADLE_VERSION}-bin.zip" -d "$HOME/.gradle-dist"
fi

echo "[install] Building server (shadowJar)..."
cd "$SERVER_DIR"
"$GRADLE_HOME/bin/gradle" shadowJar --no-daemon

echo "[install] Build complete: $SERVER_DIR/build/libs/flashtanki-server-1.0.0-all.jar"
echo "[install] Done."
