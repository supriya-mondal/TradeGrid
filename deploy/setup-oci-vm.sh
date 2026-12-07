#!/usr/bin/env bash
set -euo pipefail

# TradeGrid reusable OCI Linux VM bootstrap script
# - Creates app, tradegrid DB, and log directories with proper ownership & permissions
# - Creates .env file (without overwriting existing secrets)
# - Creates and enables systemd service if not present already (or with --force-service)

FORCE_SERVICE=false
for arg in "$@"; do
  case "$arg" in
    --force-service)
      FORCE_SERVICE=true
      ;;
    -h|--help)
      cat <<'EOF'
Usage: sudo bash setup-oci-vm.sh [--force-service]

Optional environment overrides:
  APP_USER       Linux user running TradeGrid (default: SUDO_USER, else opc/ubuntu)
  APP_GROUP      Linux group (default: primary group of APP_USER)
  APP_DIR        Install root (default: /opt/tradegrid)
  DATA_DIR       SQLite DB directory (default: <APP_DIR>/data)
  LOG_DIR        Logs directory (default: <APP_DIR>/logs)
  ENV_FILE       Env file path (default: <APP_DIR>/.env)
  JAR_PATH       Backend fat JAR path (default: <APP_DIR>/trade-grid-backend.jar)
  SERVICE_NAME   Systemd unit name (default: tradegrid)
  PUBLIC_URL     Public HTTPS URL (default: https://tradegrid.supriyoslab.com)
  SERVER_PORT    Backend port (default: 9091)
  JAVA_BIN       Path to java binary (default: detected via command -v java)
EOF
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 1
      ;;
  esac
done

if [[ "${EUID}" -ne 0 ]]; then
  echo "ERROR: Please run with sudo: sudo bash $0" >&2
  exit 1
fi

if [[ -z "${APP_USER:-}" ]]; then
  if [[ -n "${SUDO_USER:-}" && "${SUDO_USER}" != "root" ]]; then
    APP_USER="${SUDO_USER}"
  elif id -u opc >/dev/null 2>&1; then
    APP_USER="opc"
  elif id -u ubuntu >/dev/null 2>&1; then
    APP_USER="ubuntu"
  else
    APP_USER="root"
  fi
fi

if ! id -u "${APP_USER}" >/dev/null 2>&1; then
  echo "ERROR: User '${APP_USER}' does not exist. Set APP_USER=<existing-user>." >&2
  exit 1
fi

APP_GROUP="${APP_GROUP:-$(id -gn "${APP_USER}")}"
APP_DIR="${APP_DIR:-/opt/tradegrid}"
DATA_DIR="${DATA_DIR:-${APP_DIR}/data}"
LOG_DIR="${LOG_DIR:-${APP_DIR}/logs}"
ENV_FILE="${ENV_FILE:-${APP_DIR}/.env}"
SERVICE_NAME="${SERVICE_NAME:-tradegrid}"
JAR_PATH="${JAR_PATH:-${APP_DIR}/trade-grid-backend.jar}"
PUBLIC_URL="${PUBLIC_URL:-https://tradegrid.supriyoslab.com}"
SERVER_PORT="${SERVER_PORT:-9091}"
JAVA_BIN="${JAVA_BIN:-$(command -v java || echo /usr/bin/java)}"
SERVICE_FILE="/etc/systemd/system/${SERVICE_NAME}.service"

echo "==> Configuring TradeGrid on $(hostname)"
echo "    User/Group : ${APP_USER}:${APP_GROUP}"
echo "    App Dir    : ${APP_DIR}"
echo "    DB Dir     : ${DATA_DIR}"
echo "    Log Dir    : ${LOG_DIR}"
echo "    Env File   : ${ENV_FILE}"
echo "    Service    : ${SERVICE_FILE}"

# 1. Create directories with proper ownership & permissions
install -d -m 0750 -o "${APP_USER}" -g "${APP_GROUP}" "${APP_DIR}" "${DATA_DIR}" "${LOG_DIR}"
chown -R "${APP_USER}:${APP_GROUP}" "${APP_DIR}"
chmod 0750 "${APP_DIR}" "${DATA_DIR}" "${LOG_DIR}"

# Ensure any existing SQLite database files are writable by APP_USER
if compgen -G "${DATA_DIR}/*" >/dev/null 2>&1; then
  chown "${APP_USER}:${APP_GROUP}" "${DATA_DIR}/"*
  chmod 0640 "${DATA_DIR}/"*
fi

# 2. Create .env file if missing (never overwrite existing secrets)
if [[ -f "${ENV_FILE}" ]]; then
  echo "==> Existing ${ENV_FILE} found; leaving untouched."
else
  if command -v openssl >/dev/null 2>&1; then
    GENERATED_SECRET="$(openssl rand -hex 32)"
  else
    GENERATED_SECRET="$(tr -dc 'A-Za-z0-9' </dev/urandom | head -c 48)"
  fi

  cat > "${ENV_FILE}" <<EOF
# TradeGrid OCI Runtime Environment
# Edit KITE_API_KEY and KITE_API_SECRET before starting the service.

SERVER_PORT=${SERVER_PORT}
DB_URL=jdbc:sqlite:${DATA_DIR}/tradegrid.db

# Zerodha Kite Connect
KITE_API_KEY=your_kite_api_key_here
KITE_API_SECRET=your_kite_api_secret_here
KITE_FRONTEND_REDIRECT_URL=${PUBLIC_URL}
KITE_TOKEN_ENCRYPTION_SECRET=${GENERATED_SECRET}

# CORS (comma-separated origins)
CORS_ALLOWED_ORIGINS=${PUBLIC_URL},http://localhost:${SERVER_PORT},http://127.0.0.1:${SERVER_PORT}

# Scheduler & Live Tick Thresholds (ms)
SCHEDULER_POOL_SIZE=6
STREAM_COALESCE_INTERVAL_MS=50
MTM_STALE_THRESHOLD_MS=3000
MTM_WATCHDOG_INTERVAL_MS=500
LIVE_POSITION_SYNC_MS=3000
INDEX_TICKER_REFRESH_MS=1000
RISK_EVAL_INTERVAL_MS=100
PAPER_SYNTHETIC_TICK_INTERVAL_MS=500
PAPER_TICK_POLL_MS=50
EOF
  echo "==> Created ${ENV_FILE} (with generated KITE_TOKEN_ENCRYPTION_SECRET)."
fi

chown "${APP_USER}:${APP_GROUP}" "${ENV_FILE}"
chmod 0600 "${ENV_FILE}"

# 3. Create systemd service if not present already (or --force-service)
if [[ -f "${SERVICE_FILE}" && "${FORCE_SERVICE}" != "true" ]]; then
  echo "==> Service ${SERVICE_FILE} already exists; skipping (pass --force-service to overwrite)."
else
  cat > "${SERVICE_FILE}" <<EOF
[Unit]
Description=TradeGrid Options Execution & Risk Manager
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${APP_USER}
Group=${APP_GROUP}
WorkingDirectory=${APP_DIR}
EnvironmentFile=${ENV_FILE}
ExecStart=${JAVA_BIN} -Xms256m -Xmx1024m -jar ${JAR_PATH}
Restart=always
RestartSec=5
SuccessExitStatus=143
StandardOutput=append:${LOG_DIR}/tradegrid.log
StandardError=append:${LOG_DIR}/tradegrid.err.log
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
EOF
  chmod 0644 "${SERVICE_FILE}"
  echo "==> Wrote systemd unit ${SERVICE_FILE}"
fi

systemctl daemon-reload
systemctl enable "${SERVICE_NAME}.service"

echo ""
echo "==> Setup complete!"
echo "Next steps:"
echo "  1. Edit Kite API credentials: sudo nano ${ENV_FILE}"
echo "  2. Copy built JAR to       : ${JAR_PATH}"
echo "  3. Start/restart service   : sudo systemctl restart ${SERVICE_NAME}"
echo "  4. Check status & logs     : sudo systemctl status ${SERVICE_NAME} && tail -f ${LOG_DIR}/tradegrid.log"
