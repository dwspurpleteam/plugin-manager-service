#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
mode=${1:-}
case "$mode" in
  grpc) health=false ;;
  health|mixed) health=true ;;
  *) echo "Usage: $0 grpc|health|mixed" >&2; exit 2 ;;
esac

mkdir -p build/load-tests
report="build/load-tests/$mode-$(date -u +%Y%m%dT%H%M%SZ)-$$.log"

(
  printf 'Report: %s\n' "$report"

  activations=${ACTIVATIONS:-100}
  per_call=${PER_CALL:-10}
  duration=${DURATION_SECONDS:-120}
  warmup=${WARMUP_SECONDS:-45}
  if [[ ! "$warmup" =~ ^(0|[1-9][0-9]{0,8})$ ]]; then
    echo "WARMUP_SECONDS must be a non-negative integer of at most 9 digits" >&2
    exit 2
  fi
  if [[ "$mode" == health ]]; then
    warmup=0
  fi
  rps=${RPS:-100}
  lifecycle_rate=${LIFECYCLE_RATE:-0}
  lifecycle_vus=${LIFECYCLE_VUS:-50}
  if [[ ! "$lifecycle_rate" =~ ^(0|[1-9][0-9]{0,8})$ ]]; then
    echo "LIFECYCLE_RATE must be a non-negative integer of at most 9 digits" >&2
    exit 2
  fi
  lifecycle=false
  if [[ "$lifecycle_rate" != 0 ]]; then
    lifecycle=true
  fi
  vus=${VUS:-100}
  grpc_p99=${GRPC_P99_MS:-250}
  probe_gap=${PROBE_MAX_GAP_MS:-45000}
  rpc=${RPC:-all}

  for value in "$activations" "$per_call" "$duration" "$rps" "$vus" "$grpc_p99" "$probe_gap" "$lifecycle_vus"; do
    if [[ ! "$value" =~ ^[1-9][0-9]{0,8}$ ]]; then
      echo "Numeric workload parameters must be positive integers of at most 9 digits" >&2
      exit 2
    fi
  done
  case "$rpc" in
    all|CheckEventPermission|CheckMediaPermission|CheckActionPermission) ;;
    *) echo "Unknown RPC: $rpc" >&2; exit 2 ;;
  esac

  runtime=${LOAD_TEST_RUNTIME:-jvm}
  compose_files=(-f deploy/load-test.compose.yaml)
  case "$runtime" in
    jvm)
      if [[ ! -f build/quarkus-app/quarkus-run.jar ]]; then
        echo 'Run ./gradlew assemble to build the service first' >&2
        exit 2
      fi
      ;;
    native)
      export LOAD_TEST_NATIVE_IMAGE=${LOAD_TEST_NATIVE_IMAGE:-plugin-manage-service:native}
      if ! docker image inspect "$LOAD_TEST_NATIVE_IMAGE" >/dev/null; then
        printf 'Build or pull the native image %s before running the load test\n' "$LOAD_TEST_NATIVE_IMAGE" >&2
        exit 2
      fi
      compose_files+=(-f deploy/load-test-native.compose.yaml)
      ;;
    *) echo 'LOAD_TEST_RUNTIME must be jvm or native' >&2; exit 2 ;;
  esac

  project=$(mktemp -d "${TMPDIR:-/tmp}/pm-load.XXXXXXXX")
  compose=(docker compose --ansi never --project-name "$(basename "$project" | tr '[:upper:].' '[:lower:]-')" "${compose_files[@]}")
  cleanup() {
    "${compose[@]}" down -v --remove-orphans >&2 || true
    rmdir "$project"
  }
  trap cleanup EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM

  if ! "${compose[@]}" up -d --wait manager; then
    "${compose[@]}" logs --tail 80 >&2
    exit 1
  fi

  "${compose[@]}" exec -T postgres psql -X -U load_test -d plugin_manager -v ON_ERROR_STOP=1 \
    -v "activations=$activations" -v "per_call=$per_call" -v "health=$health" -v "lifecycle=$lifecycle" < load-tests/seed.sql

  printf 'Mode=%s runtime=%s RPC=%s activations=%s per_call=%s warmup=%ss duration=%ss RPS=%s VUs=%s lifecycle_rate=%s lifecycle_VUs=%s probe_delay=%sms probe_status=%s\n' \
    "$mode" "$runtime" "$rpc" "$activations" "$per_call" "$warmup" "$duration" "$rps" "$vus" "$lifecycle_rate" "$lifecycle_vus" "${PROBE_DELAY_MS:-20}" "${PROBE_STATUS:-200}"

  if [[ "$runtime" == native ]]; then
    printf 'Native image: %s\n' "$LOAD_TEST_NATIVE_IMAGE"
  fi

  run_k6() {
    local phase_mode=$1 phase_duration=$2 phase_lifecycle_rate=$3
    shift 3
    "${compose[@]}" run --rm --no-deps -T \
      -e "MODE=$phase_mode" -e "ACTIVATIONS=$activations" -e "PER_CALL=$per_call" \
      -e "DURATION_SECONDS=$phase_duration" -e "RPS=$rps" -e "VUS=$vus" -e "RPC=$rpc" \
      -e "LIFECYCLE_RATE=$phase_lifecycle_rate" -e "LIFECYCLE_VUS=$lifecycle_vus" \
      -e "GRPC_P99_MS=$grpc_p99" -e "PROBE_MAX_GAP_MS=$probe_gap" \
      k6 run --no-color "$@" load-tests/scenarios.js
  }

  if [[ "$warmup" != 0 ]]; then
    printf '\n=== Warm-up (%s seconds, excluded from measurement) ===\n' "$warmup"
    run_k6 grpc "$warmup" 0 --no-thresholds
  fi

  printf '\n=== Measurement (%s seconds) ===\n' "$duration"
  result=0
  run_k6 "$mode" "$duration" "$lifecycle_rate" || result=$?

  if [[ "$health" == true ]]; then
    "${compose[@]}" exec -T postgres psql -X -U load_test -d plugin_manager -v ON_ERROR_STOP=1 <<'SQL'
SELECT state, failure_code, count(*) FROM plugin_activation GROUP BY state, failure_code;
SELECT count(*) FILTER (WHERE next_run_at <= now() AND (lease_until IS NULL OR lease_until <= now())) AS due_unclaimed,
       count(*) FILTER (WHERE lease_until > now()) AS leased,
       coalesce(round(max(extract(epoch FROM now() - next_run_at))
           FILTER (WHERE next_run_at <= now() AND (lease_until IS NULL OR lease_until <= now())) * 1000), 0)
           AS oldest_unclaimed_lag_ms
FROM activation_work WHERE kind = 'HEALTHCHECK';
SQL
  fi
  if [[ "$result" != 0 ]]; then
    "${compose[@]}" logs --tail 40 manager plugin-stub registry-stub >&2 || true
  fi
  exit "$result"
) 2>&1 | tee "$report"
