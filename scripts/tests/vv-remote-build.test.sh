#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
subject="$repo_root/scripts/vv-remote-build.sh"
test_dir="$(mktemp -d "${TMPDIR:-/tmp}/vv-remote-build-test.XXXXXX")"
# shellcheck disable=SC2329  # invoked by trap
cleanup() { rm -rf "$test_dir"; }
trap cleanup EXIT INT TERM

fail() {
  printf 'FAIL: %s\n' "$1" >&2
  exit 1
}

mkdir -p "$test_dir/bin" "$test_dir/log dir (1)"
cat > "$test_dir/bin/ssh" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
[ "${1:-}" = "--" ] || { printf 'ERROR: ssh invoked without -- separator\n' >&2; exit 94; }
shift
script="$2"
: > "${VV_SSH_CALLED:-/dev/null}"
printf '%s\n' "$script" >"$VV_CAPTURE"
# Append trailing stdin bytes after the approval note so removing `</dev/null`
# on xcodebuild fails the test instead of seeing EOF after `read -r`.
{ cat; printf 'EXTRA_STDIN_SENTINEL\n'; } | bash -c "$script"
STUB
cat > "$test_dir/bin/xcodebuild" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
# Verify stdin is redirected from /dev/null and receives no approval-note bytes.
if [ -n "$(cat)" ]; then
  printf 'ERROR: unexpected stdin received by xcodebuild\n' >&2
  exit 95
fi
printf '%s\n' '** SUCCEEDED'
STUB
chmod 700 "$test_dir/bin/ssh" "$test_dir/bin/xcodebuild"

hostile_note="Victor approved '*.md' \$(touch \"$test_dir/injected\") on 2026-12-15"
log_dir="$test_dir/log dir (1)"

run_approved_case() {
  local action="$1" expected_log="$2" mode="$3"
  local capture="$test_dir/remote-script-$action"
  local output
  if [ "$mode" = "flag" ]; then
    output="$({
      env -u VV_BUILD_APPROVAL_NOTE \
        VV_CAPTURE="$capture" \
        VV_MAC_HOST='victor@test.invalid' \
        VV_MAC_REPO=/tmp \
        VV_REMOTE_BUILD_LOG_DIR="$log_dir" \
        PATH="$test_dir/bin:$PATH" \
        "$subject" --approved --approval-note "$hostile_note" "$action"
    } 2>&1)"
  else
    output="$({
      VV_CAPTURE="$capture" \
      VV_MAC_HOST='victor@test.invalid' \
      VV_MAC_REPO=/tmp \
      VV_BUILD_APPROVAL_NOTE="$hostile_note" \
      VV_REMOTE_BUILD_LOG_DIR="$log_dir" \
      PATH="$test_dir/bin:$PATH" \
      "$subject" --approved "$action"
    } 2>&1)"
  fi
  [[ "$output" == *"Approval: ${hostile_note}"$'\n'* ]] || fail "$action did not print literal approval note"
  [[ "$output" == *'** SUCCEEDED'* ]] || fail "$action did not report SUCCEEDED"
  [[ -f "$log_dir/$expected_log" ]] || fail "$action did not write log $expected_log in metacharacter directory"
  [[ ! -e "$test_dir/injected" ]] || fail "$action executed injected command substitution"
  if grep -F "Victor approved" "$capture"; then fail "$action embedded approval note in remote shell source"; fi
  # shellcheck disable=SC2016  # literal generated remote source
  grep -Fq 'printf '\''Approval: %s\n'\'' "$approval_note"' "$capture" || fail "$action missing safe printf"
  printf 'ok - %s (%s)\n' "$action" "$mode"
}

run_approved_case ios-build vv-ios-build.log env
run_approved_case ios-test vv-ios-test.log flag
run_approved_case mac-build vv-mac-build.log flag

# Refusal: missing --approved
ssh_called="$test_dir/ssh-called-unapproved"
set +e
unapproved_out="$(
  VV_SSH_CALLED="$ssh_called" \
  VV_CAPTURE="$test_dir/unused" \
  VV_MAC_HOST='victor@test.invalid' \
  VV_MAC_REPO=/tmp \
  VV_BUILD_APPROVAL_NOTE="$hostile_note" \
  PATH="$test_dir/bin:$PATH" \
  "$subject" ios-build 2>&1
)"
unapproved_rc=$?
set -e
[ "$unapproved_rc" -eq 3 ] || fail "unapproved ios-build returned $unapproved_rc, expected 3: $unapproved_out"
[ ! -e "$ssh_called" ] || fail "unapproved ios-build invoked ssh"
printf 'ok - refuses unapproved xcodebuild before ssh\n'

# Refusal: multiline approval note
ssh_called_ml="$test_dir/ssh-called-multiline"
set +e
multiline_out="$(
  VV_SSH_CALLED="$ssh_called_ml" \
  VV_CAPTURE="$test_dir/unused" \
  VV_MAC_HOST='victor@test.invalid' \
  VV_MAC_REPO=/tmp \
  VV_BUILD_APPROVAL_NOTE=$'Line 1 approved\nLine 2 injected' \
  PATH="$test_dir/bin:$PATH" \
  "$subject" --approved ios-build 2>&1
)"
multiline_rc=$?
set -e
[ "$multiline_rc" -eq 2 ] || fail "multiline approval note returned $multiline_rc, expected 2: $multiline_out"
[ ! -e "$ssh_called_ml" ] || fail "multiline approval note invoked ssh"
printf 'ok - refuses multiline approval note before ssh\n'

printf '%s\n' 'vv-remote-build tests passed'
