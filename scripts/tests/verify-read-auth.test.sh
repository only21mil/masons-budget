#!/usr/bin/env bash

set -euo pipefail
unset CONVEX_URL

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
subject="$repo_root/scripts/verify-read-auth.sh"
test_dir="$(mktemp -d "${TMPDIR:-/tmp}/verify-read-auth-test.XXXXXX")"
real_chmod="$(command -v chmod)"
# shellcheck disable=SC2329  # invoked by trap
cleanup() { rm -rf "$test_dir"; }
trap cleanup EXIT INT TERM

mkdir "$test_dir/bin"
cat >"$test_dir/bin/chmod" <<STUB
#!/usr/bin/env bash
set -euo pipefail

# No child process, including chmod, may briefly inherit the known-good token.
[ -z "\${CONVEX_READ_TOKEN:-}" ] || exit 98
exec "$real_chmod" "\$@"
STUB
"$real_chmod" 700 "$test_dir/bin/chmod"

stub="$test_dir/curl-stub"
cat >"$stub" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
: > "${VERIFY_READ_AUTH_CURL_CALLED:-/dev/null}"

# The subject must remove the known-good credential from child environments.
if [ -n "${CONVEX_READ_TOKEN:-}" ]; then
  exit 97
fi

output=""
request=""
target_url=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --output)
      output="$2"
      shift 2
      ;;
    --data-binary)
      request="${2#@}"
      shift 2
      ;;
    --max-time|--header|--write-out)
      shift 2
      ;;
    --silent|--show-error)
      shift
      ;;
    *)
      target_url="$1"
      shift
      ;;
  esac
done

[ -n "$output" ] && [ -n "$request" ]
[ "$target_url" = "https://victors-macbook-pro.tail69757d.ts.net/api/query" ] || exit 96

token="$(node -e '
  const fs = require("node:fs");
  const request = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
  if (!["dataFiles:list", "tables:getOwnerRevisions", "marketQuotes:getSnapshot"].includes(request.path)) process.exit(91);
  if (request.path === "tables:getOwnerRevisions" && request.args?.viewer !== "victor") process.exit(90);
  process.stdout.write(request.args?.token ?? "");
' "$request")"

kind="known_good"
if [ -z "$token" ]; then
  kind="anonymous"
elif [[ "$token" == verify-read-auth-control-* ]]; then
  kind="control"
fi

success() {
  printf '%s' '{"status":"success","value":[{"name":"SERVER-AUTHORED-PRIVATE-DATA","version":7,"updatedAt":123}],"private":"SERVER-PAYLOAD-MUST-NOT-PRINT"}' >"$output"
  printf '%s' '200'
}

auth_rejection() {
  local message="$1"
  printf '{"status":"error","errorData":"%s","errorMessage":"SERVER-AUTHORED-ERROR-DETAIL"}' "$message" >"$output"
  printf '%s' '200'
}

structured_auth_rejection() {
  printf '%s' '{"status":"error","errorData":{"code":"READ_TOKEN_INVALID","message":"invalid read token"},"errorMessage":"SERVER-AUTHORED-ERROR-DETAIL"}' >"$output"
  printf '%s' '200'
}

structured_non_auth_rejection() {
  local mode="$1"
  if [ "$mode" = "string" ]; then
    printf '%s' '{"status":"error","errorData":"{\"code\":\"VALIDATION_FAILED\",\"message\":\"Unauthorized: invalid read token\"}","errorMessage":"Server Error"}' >"$output"
  else
    printf '%s' '{"status":"error","errorData":{"code":"VALIDATION_FAILED","message":"Unauthorized: invalid read token"},"errorMessage":"Server Error"}' >"$output"
  fi
  printf '%s' '200'
}

other_rejection() {
  printf '%s' '{"status":"error","errorData":"SERVER-AUTHORED-OUTAGE-DETAIL","errorMessage":"Server Error"}' >"$output"
  printf '%s' '200'
}

case "${VERIFY_READ_AUTH_TEST_SCENARIO:?}" in
  enforced)
    if [ "$kind" = "known_good" ]; then success; else auth_rejection "Unauthorized: invalid read token"; fi
    ;;
  wrong_known_good)
    auth_rejection "Unauthorized: invalid read token"
    ;;
  structured_auth)
    structured_auth_rejection
    ;;
  structured_unconfigured)
    printf '%s' '{"status":"error","errorData":{"code":"CONFIG_MISSING","message":"read auth is not configured (fail-closed)."}}' >"$output"
    printf '%s' '200'
    ;;
  structured_non_auth_object)
    structured_non_auth_rejection object
    ;;
  structured_non_auth_string)
    structured_non_auth_rejection string
    ;;
  unconfigured)
    auth_rejection "Unauthorized: CONVEX_READ_TOKEN is not configured"
    ;;
  outage)
    other_rejection
    ;;
  open)
    success
    ;;
  wrong_credential_accepted)
    if [ "$kind" = "control" ]; then success; else auth_rejection "Unauthorized: invalid read token"; fi
    ;;
  transport_outage)
    printf '%s' 'SERVER-PAYLOAD-MUST-NOT-PRINT' >"$output"
    printf '%s' '503'
    ;;
  *)
    exit 92
    ;;
esac
STUB
chmod 700 "$stub"

fail() {
  printf 'FAIL: %s\n' "$1" >&2
  exit 1
}

assert_contains() {
  local haystack="$1" needle="$2"
  [[ "$haystack" == *"$needle"* ]] || fail "expected output to contain: $needle"
}

assert_not_contains() {
  local haystack="$1" needle="$2"
  [[ "$haystack" != *"$needle"* ]] || fail "output leaked forbidden text: $needle"
}

run_case() {
  local name="$1" scenario="$2" token_mode="$3" expected_rc="$4" expected_state="$5"
  local extra_arg="${6:-}"
  local output rc
  local -a args=(--url https://victors-macbook-pro.tail69757d.ts.net --expect enforced)
  if [ -n "$extra_arg" ]; then args+=("$extra_arg"); fi
  set +e
  if [ "$token_mode" = "present" ]; then
    output="$(
      CONVEX_READ_TOKEN='known-good-test-token-DO-NOT-PRINT' \
      VERIFY_READ_AUTH_CURL="$stub" \
      VERIFY_READ_AUTH_TEST_SCENARIO="$scenario" \
      PATH="$test_dir/bin:$PATH" \
      "$subject" "${args[@]}" 2>&1
    )"
    rc=$?
  else
    output="$(
      env -u CONVEX_READ_TOKEN \
        VERIFY_READ_AUTH_CURL="$stub" \
        VERIFY_READ_AUTH_TEST_SCENARIO="$scenario" \
        PATH="$test_dir/bin:$PATH" \
        "$subject" "${args[@]}" 2>&1
    )"
    rc=$?
  fi
  set -e

  [ "$rc" -eq "$expected_rc" ] || {
    printf '%s\n' "$output" >&2
    fail "$name returned $rc, expected $expected_rc"
  }
  assert_contains "$output" "STATE: $expected_state"
  assert_not_contains "$output" "known-good-test-token-DO-NOT-PRINT"
  assert_not_contains "$output" "SERVER-AUTHORED-PRIVATE-DATA"
  assert_not_contains "$output" "SERVER-PAYLOAD-MUST-NOT-PRINT"
  assert_not_contains "$output" "SERVER-AUTHORED-ERROR-DETAIL"
  assert_not_contains "$output" "SERVER-AUTHORED-OUTAGE-DETAIL"
  printf 'ok - %s\n' "$name"
}

run_rejected_url_case() {
  local label="$1" url="$2" output rc
  local marker="$test_dir/curl-called-$RANDOM"
  set +e
  output=$(env -u CONVEX_READ_TOKEN VERIFY_READ_AUTH_CURL="$stub" VERIFY_READ_AUTH_CURL_CALLED="$marker" VERIFY_READ_AUTH_TEST_SCENARIO=enforced PATH="$test_dir/bin:$PATH" "$subject" --url "$url" --expect enforced 2>&1)
  rc=$?
  set -e
  [ "$rc" -eq 2 ] || { printf 'FAIL: %s returned %s, expected 2\n%s\n' "$label" "$rc" "$output" >&2; exit 1; }
  [ ! -e "$marker" ] || { printf 'FAIL: %s invoked curl\n' "$label" >&2; exit 1; }
  printf 'ok - %s\n' "$label"
}

run_rejected_env_url_case() {
  local label="$1" env_url="$2" extra_url="${3:-}" output rc
  local marker="$test_dir/curl-called-env-$RANDOM"
  local -a args=(--expect enforced)
  if [ -n "$extra_url" ]; then args=(--url "$extra_url" --expect enforced); fi
  set +e
  output=$(env -u CONVEX_READ_TOKEN CONVEX_URL="$env_url" VERIFY_READ_AUTH_CURL="$stub" VERIFY_READ_AUTH_CURL_CALLED="$marker" VERIFY_READ_AUTH_TEST_SCENARIO=enforced PATH="$test_dir/bin:$PATH" "$subject" "${args[@]}" 2>&1)
  rc=$?
  set -e
  [ "$rc" -eq 2 ] || { printf 'FAIL: %s returned %s, expected 2\n%s\n' "$label" "$rc" "$output" >&2; exit 1; }
  [ ! -e "$marker" ] || { printf 'FAIL: %s invoked curl\n' "$label" >&2; exit 1; }
  printf 'ok - %s\n' "$label"
}

run_rejected_url_case "legacy cloud URL rejected" "https://keen-elephant-452.convex.cloud"
run_rejected_url_case "retired Framework Desktop URL rejected" "https://framework-desktop.tail69757d.ts.net"
run_rejected_url_case "non-HTTPS URL rejected" "http://victors-macbook-pro.tail69757d.ts.net"
run_rejected_env_url_case "wrong CONVEX_URL rejected" "https://framework-desktop.tail69757d.ts.net"
run_rejected_env_url_case "wrong CONVEX_URL with valid --url rejected" "https://framework-desktop.tail69757d.ts.net" "https://victors-macbook-pro.tail69757d.ts.net"

default_output="$(
  env -u CONVEX_URL \
    CONVEX_READ_TOKEN='known-good-test-token-DO-NOT-PRINT' \
    VERIFY_READ_AUTH_CURL="$stub" \
    VERIFY_READ_AUTH_TEST_SCENARIO=enforced \
    PATH="$test_dir/bin:$PATH" \
    "$subject" --expect enforced 2>&1
)"
assert_contains "$default_output" "STATE: ENFORCED"
printf 'ok - default MBP URL without --url\n'

run_case "verified enforcement" enforced present 0 ENFORCED --verbose
run_case "missing known-good credential" enforced absent 2 CLOSED-UNCONFIRMED
run_case "wrong supplied known-good credential" wrong_known_good present 1 WRONG-KNOWN-GOOD
run_case "structured read token rejection" structured_auth present 1 WRONG-KNOWN-GOOD
run_case "deployment token unconfigured" unconfigured present 1 TOKEN-UNCONFIGURED
run_case "structured deployment token unconfigured" structured_unconfigured present 1 TOKEN-UNCONFIGURED
run_case "structured validation error object is not auth" structured_non_auth_object present 1 OUTAGE
run_case "structured validation error JSON string is not auth" structured_non_auth_string present 1 OUTAGE
run_case "server outage" outage present 1 OUTAGE
run_case "transport outage" transport_outage present 1 OUTAGE
run_case "anonymous reads open" open present 1 OPEN
run_case "wrong credential accepted" wrong_credential_accepted present 1 OPEN

for probe in tables marketQuotes; do
  probe_output="$(
    CONVEX_READ_TOKEN='known-good-test-token-DO-NOT-PRINT' \
    VERIFY_READ_AUTH_CURL="$stub" \
    VERIFY_READ_AUTH_TEST_SCENARIO=enforced \
    PATH="$test_dir/bin:$PATH" \
    "$subject" --probe "$probe" --expect enforced 2>&1
  )"
  assert_contains "$probe_output" "probe: ${probe}:"
done
set +e
invalid_probe_output="$(env -u CONVEX_READ_TOKEN VERIFY_READ_AUTH_CURL="$stub" VERIFY_READ_AUTH_TEST_SCENARIO=enforced PATH="$test_dir/bin:$PATH" "$subject" --probe invalid 2>&1)"
invalid_probe_rc=$?
set -e
[ "$invalid_probe_rc" -eq 2 ] || fail "invalid --probe returned $invalid_probe_rc, expected 2"
assert_contains "$invalid_probe_output" "--probe must be dataFiles, tables, or marketQuotes"

printf '%s\n' "verify-read-auth tests passed"
