#!/usr/bin/env bash
set -euo pipefail

# Unified local runner for Miru's expanded 5-server mock suite & zero-production-change demo stack.
#
# Usage:
#   ./demo/dev-stack.sh start [--demo|--dev]   Start mocks, unmodified Miru, and demo edge proxy (or Vite in --dev)
#   ./demo/dev-stack.sh seed                   Seed golden demo dataset into demo/.data/miru-demo.db
#   ./demo/dev-stack.sh stop                   Stop all demo stack processes
#   ./demo/dev-stack.sh restart [--demo|--dev] Restart the stack
#   ./demo/dev-stack.sh status                 Show running status & URLs
#   ./demo/dev-stack.sh logs [all|mocks|backend|proxy|web]
#   ./demo/dev-stack.sh reset [--demo|--dev]   Wipe demo/.data/miru-demo.db and re-seed from scratch

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEMO_DIR="$ROOT_DIR/demo"
PID_DIR="$DEMO_DIR/.pids"
LOG_DIR="$DEMO_DIR/.logs"
DATA_DIR="$DEMO_DIR/.data"
GOLDEN_DB="$DATA_DIR/miru-demo.db"
RUNTIME_DIR="$DATA_DIR/runtime"
RUNTIME_DB="$RUNTIME_DIR/miru-demo.db"
STATIC_OVERLAY_DIR="$DATA_DIR/static-demo"
MODE_FILE="$PID_DIR/mode"

PROXY_PORT="${DEMO_PROXY_PORT:-8080}"
MIRU_PORT="${MIRU_PORT:-18080}"
WEB_PORT="${WEB_PORT:-5173}"
MOCK_PLEX_PORT="${MOCK_PLEX_PORT:-32400}"
MOCK_JELLYFIN_PORT="${MOCK_JELLYFIN_PORT:-8096}"
MOCK_SILO_PORT="${MOCK_SILO_PORT:-8090}"
MOCK_NAVIDROME_PORT="${MOCK_NAVIDROME_PORT:-4533}"
MOCK_DISPATCHARR_PORT="${MOCK_DISPATCHARR_PORT:-9191}"
MOCK_HEALTH_PORT="${MOCK_HEALTH_PORT:-19000}"

mkdir -p "$PID_DIR" "$LOG_DIR" "$DATA_DIR" "$RUNTIME_DIR"

export_miru_env() {
	local db_path="$1"
	local min_play_sec="$2"
	local static_dir="$3"
	export MIRU_HOST="${MIRU_HOST:-127.0.0.1}"
	export MIRU_PORT="$MIRU_PORT"
	export MIRU_TRUST_PROXY_HEADERS="true"
	export AUTH_MODE="none"
	export DB_ENGINE="sqlite"
	export SQLITE_PATH="$db_path"
	export ENABLE_MUSIC="true"
	export ENABLE_LIVE_TV="true"
	export MEDIA_SERVERS_POLL_INTERVAL_SECONDS="${MEDIA_SERVERS_POLL_INTERVAL_SECONDS:-5}"
	export MIN_PLAY_DURATION_SECONDS="$min_play_sec"
	export TELEMETRY_ENABLED="false"
	export UPDATE_CHECK_ENABLED="false"
	export BACKUP_AUTO_ENABLED="false"
	export ARTWORK_CACHE_DISK_MAX_MB="0"
	export STATIC_WEB_DIR="$static_dir"
	export MIRU_ENCRYPTION_KEY="${MIRU_ENCRYPTION_KEY:-miru-demo-local-encryption-key-0123456789abcdef}"

	# 1. Home Plex
	export MEDIA_SERVER_PLEX_TYPE="plex"
	export MEDIA_SERVER_PLEX_NAME="Home Plex"
	export MEDIA_SERVER_PLEX_SLUG="home-plex"
	export MEDIA_SERVER_PLEX_URL="http://127.0.0.1:${MOCK_PLEX_PORT}"
	export MEDIA_SERVER_PLEX_TOKEN="${MOCK_PLEX_TOKEN:-mock-plex-token}"

	# 2. Studio Jellyfin
	export MEDIA_SERVER_JELLYFIN_TYPE="jellyfin"
	export MEDIA_SERVER_JELLYFIN_NAME="Studio Jellyfin"
	export MEDIA_SERVER_JELLYFIN_SLUG="studio-jellyfin"
	export MEDIA_SERVER_JELLYFIN_URL="http://127.0.0.1:${MOCK_JELLYFIN_PORT}"
	export MEDIA_SERVER_JELLYFIN_TOKEN="${MOCK_JELLYFIN_API_KEY:-mock-jellyfin-apikey}"

	# 3. Cinema Silo
	export MEDIA_SERVER_SILO_TYPE="silo"
	export MEDIA_SERVER_SILO_NAME="Cinema Silo"
	export MEDIA_SERVER_SILO_SLUG="cinema-silo"
	export MEDIA_SERVER_SILO_URL="http://127.0.0.1:${MOCK_SILO_PORT}"
	export MEDIA_SERVER_SILO_TOKEN="${MOCK_SILO_API_KEY:-mock-silo-apikey}"

	# 4. Hi-Res Navidrome
	export MEDIA_SERVER_NAVIDROME_TYPE="navidrome"
	export MEDIA_SERVER_NAVIDROME_NAME="Hi-Res Navidrome"
	export MEDIA_SERVER_NAVIDROME_SLUG="hires-navidrome"
	export MEDIA_SERVER_NAVIDROME_URL="http://127.0.0.1:${MOCK_NAVIDROME_PORT}"
	export MEDIA_SERVER_NAVIDROME_USERNAME="${MOCK_NAVIDROME_USERNAME:-elena}"
	export MEDIA_SERVER_NAVIDROME_PASSWORD="${MOCK_NAVIDROME_PASSWORD:-mock-dev-password}"

	# 5. Live TV Dispatcharr
	export MEDIA_SERVER_DISPATCHARR_TYPE="dispatcharr"
	export MEDIA_SERVER_DISPATCHARR_NAME="Live TV Dispatcharr"
	export MEDIA_SERVER_DISPATCHARR_SLUG="livetv-dispatcharr"
	export MEDIA_SERVER_DISPATCHARR_URL="http://127.0.0.1:${MOCK_DISPATCHARR_PORT}"
	export MEDIA_SERVER_DISPATCHARR_TOKEN="${MOCK_DISPATCHARR_API_KEY:-mock-dispatcharr-apikey}"
}

is_running() {
	local pidfile="$PID_DIR/$1.pid"
	if [[ -f "$pidfile" ]]; then
		local pid
		pid="$(cat "$pidfile")"
		if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
			return 0
		fi
		rm -f "$pidfile"
	fi
	return 1
}

wait_http() {
	local url="$1"
	local label="$2"
	local tries="${3:-90}"
	for ((i = 1; i <= tries; i++)); do
		if curl -fsS "$url" >/dev/null 2>&1; then
			return 0
		fi
		sleep 0.5
	done
	echo "[demo-stack] Timed out waiting for $label at $url" >&2
	return 1
}

prepare_patched_static_dir() {
	local src_dir="$ROOT_DIR/web/build"
	if [[ ! -f "$src_dir/index.html" ]]; then
		echo "$src_dir"
		return 0
	fi
	rm -rf "$STATIC_OVERLAY_DIR"
	mkdir -p "$STATIC_OVERLAY_DIR"
	cp -a "$src_dir"/. "$STATIC_OVERLAY_DIR"/
	bun "$DEMO_DIR/overlay/patch-index.mjs" \
		"$src_dir/index.html" \
		"$DEMO_DIR/overlay" \
		"$STATIC_OVERLAY_DIR" >/dev/null
	echo "$STATIC_OVERLAY_DIR"
}

prepare_runtime_db_copy() {
	mkdir -p "$RUNTIME_DIR"
	rm -f "$RUNTIME_DB" "$RUNTIME_DB-wal" "$RUNTIME_DB-shm" "$RUNTIME_DB-journal"
	cp "$GOLDEN_DB" "$RUNTIME_DB"
	chmod 0644 "$RUNTIME_DB"
}

start_mocks() {
	if is_running mocks; then
		echo "[mocks]   already running (pid $(cat "$PID_DIR/mocks.pid"))"
		return
	fi
	echo "[mocks]   starting Plex :${MOCK_PLEX_PORT}, Jellyfin :${MOCK_JELLYFIN_PORT}, Silo :${MOCK_SILO_PORT}, Navidrome :${MOCK_NAVIDROME_PORT}, Dispatcharr :${MOCK_DISPATCHARR_PORT}..."
	nohup env \
		MOCK_PLEX_PORT="$MOCK_PLEX_PORT" \
		MOCK_JELLYFIN_PORT="$MOCK_JELLYFIN_PORT" \
		MOCK_SILO_PORT="$MOCK_SILO_PORT" \
		MOCK_NAVIDROME_PORT="$MOCK_NAVIDROME_PORT" \
		MOCK_DISPATCHARR_PORT="$MOCK_DISPATCHARR_PORT" \
		MOCK_HEALTH_PORT="$MOCK_HEALTH_PORT" \
		bun "$DEMO_DIR/mocks/start.mjs" \
		>"$LOG_DIR/mocks.log" 2>&1 &
	echo $! >"$PID_DIR/mocks.pid"
	wait_http "http://127.0.0.1:${MOCK_HEALTH_PORT}/healthz" "mock suite" 30
	echo "[mocks]   ready (pid $(cat "$PID_DIR/mocks.pid"))"
}

find_shadow_jar() {
	local jar="$ROOT_DIR/miru-app/build/libs/miru-all.jar"
	if [[ -f "$jar" ]]; then
		echo "$jar"
		return 0
	fi
	return 1
}

start_backend() {
	local db_path="$1"
	local min_play_sec="$2"
	local static_dir="$3"
	if is_running backend; then
		echo "[backend] already running (pid $(cat "$PID_DIR/backend.pid"))"
		return
	fi
	export_miru_env "$db_path" "$min_play_sec" "$static_dir"
	if jar="$(find_shadow_jar)"; then
		echo "[backend] starting unmodified Miru from $jar on http://127.0.0.1:${MIRU_PORT}..."
		nohup java -Xms256m -Xmx768m -jar "$jar" >"$LOG_DIR/backend.log" 2>&1 &
	else
		echo "[backend] miru-all.jar not found; starting via ./gradlew :miru-app:run..."
		nohup "$ROOT_DIR/gradlew" -p "$ROOT_DIR" :miru-app:run --console=plain >"$LOG_DIR/backend.log" 2>&1 &
	fi
	echo $! >"$PID_DIR/backend.pid"
	wait_http "http://127.0.0.1:${MIRU_PORT}/readyz" "Miru backend" 120
	echo "[backend] ready (pid $(cat "$PID_DIR/backend.pid"))"
}

start_proxy() {
	if is_running proxy; then
		echo "[proxy]   already running (pid $(cat "$PID_DIR/proxy.pid"))"
		return
	fi
	echo "[proxy]   starting read-only demo edge proxy on http://127.0.0.1:${PROXY_PORT} -> http://127.0.0.1:${MIRU_PORT}..."
	nohup env \
		DEMO_PROXY_BIND_HOST="127.0.0.1" \
		DEMO_PROXY_PORT="$PROXY_PORT" \
		DEMO_UPSTREAM_URL="http://127.0.0.1:${MIRU_PORT}" \
		bun "$DEMO_DIR/proxy/server.mjs" \
		>"$LOG_DIR/proxy.log" 2>&1 &
	echo $! >"$PID_DIR/proxy.pid"
	wait_http "http://127.0.0.1:${PROXY_PORT}/proxy-healthz" "demo edge proxy" 30
	echo "[proxy]   ready (pid $(cat "$PID_DIR/proxy.pid"))"
}

start_web() {
	if is_running web; then
		echo "[web]     already running (pid $(cat "$PID_DIR/web.pid"))"
		return
	fi
	echo "[web]     starting SvelteKit Vite dev server on http://127.0.0.1:${WEB_PORT}..."
	nohup env MIRU_API_TARGET="http://127.0.0.1:${MIRU_PORT}" \
		bun --cwd "$ROOT_DIR/web" run dev -- --host 127.0.0.1 --port "$WEB_PORT" \
		>"$LOG_DIR/web.log" 2>&1 &
	echo $! >"$PID_DIR/web.pid"
	wait_http "http://127.0.0.1:${WEB_PORT}/" "Vite dev server" 60
	echo "[web]     ready (pid $(cat "$PID_DIR/web.pid"))"
}

stop_service() {
	local name="$1"
	local pidfile="$PID_DIR/$name.pid"
	if [[ ! -f "$pidfile" ]]; then
		return
	fi
	local pid
	pid="$(cat "$pidfile")"
	if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
		echo "[$name] stopping pid $pid..."
		kill -TERM "$pid" 2>/dev/null || true
		for _ in {1..30}; do
			if ! kill -0 "$pid" 2>/dev/null; then break; fi
			sleep 0.25
		done
		kill -KILL "$pid" 2>/dev/null || true
	fi
	rm -f "$pidfile"
}

unlock_golden_db() {
	if [[ -f "$GOLDEN_DB" ]]; then
		chmod 0644 "$GOLDEN_DB" 2>/dev/null || true
	fi
}

finalize_golden_db() {
	if [[ -f "$GOLDEN_DB" ]]; then
		bun "$DEMO_DIR/seed/seed-demo.mjs" --finalize-db="$GOLDEN_DB"
		chmod 0444 "$GOLDEN_DB"
	fi
}

run_seed() {
	local was_demo="false"
	if [[ -f "$MODE_FILE" && "$(cat "$MODE_FILE")" == "demo" ]]; then
		was_demo="true"
	fi

	start_mocks
	stop_service proxy
	stop_service backend
	unlock_golden_db
	start_backend "$GOLDEN_DB" "30" "$ROOT_DIR/web/build"

	bun "$DEMO_DIR/seed/seed-demo.mjs" \
		--miru-url="http://127.0.0.1:${MIRU_PORT}" \
		--db-path="$GOLDEN_DB"

	if [[ "$was_demo" == "true" ]]; then
		echo "[seed]    finalizing immutable golden DB & restarting demo stack..."
		stop_service backend
		finalize_golden_db
		prepare_runtime_db_copy
		local static_dir
		static_dir="$(prepare_patched_static_dir)"
		start_backend "$RUNTIME_DB" "2147483647" "$static_dir"
		start_proxy
	fi
}

cmd_start() {
	local mode="demo"
	for arg in "$@"; do
		case "$arg" in
			--dev) mode="dev" ;;
			--demo) mode="demo" ;;
		esac
	done
	echo "$mode" >"$MODE_FILE"

	start_mocks

	if [[ ! -f "$GOLDEN_DB" ]]; then
		echo "[demo-stack] First run detected — bootstrapping & seeding $GOLDEN_DB..."
		start_backend "$GOLDEN_DB" "30" "$ROOT_DIR/web/build"
		bun "$DEMO_DIR/seed/seed-demo.mjs" \
			--miru-url="http://127.0.0.1:${MIRU_PORT}" \
			--db-path="$GOLDEN_DB"
		if [[ "$mode" == "demo" ]]; then
			stop_service backend
			finalize_golden_db
		fi
	elif [[ "$mode" == "demo" && -w "$GOLDEN_DB" ]]; then
		finalize_golden_db
	fi

	if [[ "$mode" == "demo" ]]; then
		prepare_runtime_db_copy
		local static_dir
		static_dir="$(prepare_patched_static_dir)"
		start_backend "$RUNTIME_DB" "2147483647" "$static_dir"
		start_proxy
		echo ""
		echo "Miru public demo preview (read-only edge proxy + unmodified Miru) is running:"
		echo "  Public Demo UI: http://127.0.0.1:${PROXY_PORT}"
		echo "  Internal Miru:  http://127.0.0.1:${MIRU_PORT} (not exposed publicly)"
		echo "  Golden Seed DB: $GOLDEN_DB (chmod 0444)"
		if [[ ! -f "$ROOT_DIR/web/build/index.html" ]]; then
			echo "  NOTE: web/build/index.html not built yet. Run 'cd web && bun run build' or use '--dev'."
		fi
	else
		unlock_golden_db
		start_backend "$GOLDEN_DB" "30" "$ROOT_DIR/web/build"
		start_web
		echo ""
		echo "Miru demo stack (editable dev mode) is running:"
		echo "  Web UI (Vite):  http://127.0.0.1:${WEB_PORT}"
		echo "  Backend API:    http://127.0.0.1:${MIRU_PORT}"
	fi
	echo "  Mock Health:    http://127.0.0.1:${MOCK_HEALTH_PORT}/status"
}

cmd_stop() {
	stop_service proxy
	stop_service web
	stop_service backend
	stop_service mocks
	echo "[demo-stack] All services stopped."
}

cmd_status() {
	local mode="unknown"
	[[ -f "$MODE_FILE" ]] && mode="$(cat "$MODE_FILE")"
	echo "Mode: $mode  |  Golden DB: $GOLDEN_DB"
	for svc in mocks backend proxy web; do
		if is_running "$svc"; then
			echo "  [UP]   $svc (pid $(cat "$PID_DIR/$svc.pid"))"
		else
			echo "  [DOWN] $svc"
		fi
	done
}

cmd_logs() {
	local target="${1:-all}"
	case "$target" in
		all) tail -n 80 -f "$LOG_DIR"/*.log ;;
		mocks|backend|proxy|web) tail -n 120 -f "$LOG_DIR/$target.log" ;;
		*) echo "Unknown log target: $target (use all|mocks|backend|proxy|web)" >&2; exit 1 ;;
	esac
}

cmd_reset() {
	cmd_stop
	unlock_golden_db
	rm -f "$GOLDEN_DB" "$GOLDEN_DB-wal" "$GOLDEN_DB-shm" "$GOLDEN_DB-journal"
	rm -rf "$RUNTIME_DIR" "$STATIC_OVERLAY_DIR"
	mkdir -p "$RUNTIME_DIR"
	echo "[demo-stack] Cleared $GOLDEN_DB"
	cmd_start "$@"
}

SUBCMD="${1:-help}"
shift || true

case "$SUBCMD" in
	start)   cmd_start "$@" ;;
	stop)    cmd_stop ;;
	restart) cmd_stop; cmd_start "$@" ;;
	seed)    run_seed ;;
	reset)   cmd_reset "$@" ;;
	status)  cmd_status ;;
	logs)    cmd_logs "$@" ;;
	*)
		echo "Usage: $0 {start [--demo|--dev]|stop|restart [--demo|--dev]|seed|reset [--demo|--dev]|status|logs [all|mocks|backend|proxy|web]}"
		exit 1
		;;
esac
