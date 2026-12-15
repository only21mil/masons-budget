#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
subject="$repo_root/scripts/vv-remote-build.sh"
test_dir="$(mktemp -d "${TMPDIR:-/tmp}/vv-remote-build-test.XXXXXX")"
# shellcheck disable=SC2329  # invoked by trap
cleanup() { rm -rf "$test_dir"; }
trap cleanup EXIT INT TERM
mkdir "$test_dir/bin"
cat > "$test_dir/bin/ssh" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
script="$2"
printf '%s\n' "$script" >"$VV_CAPTURE"
bash -c "$script"
STUB
cat > "$test_dir/bin/xcodebuild" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' '** SUCCEEDED'
STUB
chmod 700 "$test_dir/bin/ssh" "$test_dir/bin/xcodebuild"

hostile_note="Victor approved '*.md' \$(touch \"$test_dir/injected\") on 2026-12-15"
output="$({
  VV_CAPTURE="$test_dir/remote-script" \
  VV_MAC_HOST='victor@test.invalid' \
  VV_MAC_REPO=/tmp \
  VV_BUILD_APPROVAL_NOTE="$hostile_note" \
  VV_REMOTE_BUILD_LOG_DIR="$test_dir" \
  PATH="$test_dir/bin:$PATH" \
  "$subject" --approved ios-build
} 2>&1)"

[[ "$output" == *"Approval: ${hostile_note}"$'\n'* ]]
[[ "$output" == *'** SUCCEEDED'* ]]
[[ -f "$test_dir/vv-ios-build.log" ]]
[[ ! -e "$test_dir/injected" ]]
if grep -F "Victor approved" "$test_dir/remote-script"; then exit 1; fi
# shellcheck disable=SC2016  # literal generated remote source
grep -Fq 'printf '\''Approval: %s\n'\'' "$approval_note"' "$test_dir/remote-script"
printf '%s\n' 'vv-remote-build tests passed'
