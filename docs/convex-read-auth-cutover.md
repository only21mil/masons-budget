# Convex Read-Auth Cutover and Rollback Runbook

Read authentication is no longer awaiting cutover. The 2026-07-26 cutover
recorded production as `ENFORCED` and recorded `ALLOW_TOKENLESS_READ` as removed.
This document preserves the original `STATE: OPEN` output as historical evidence
and keeps the rollback/rotation mechanics that still apply.

**No production probe was run while updating this document.** Treat the status
below as the recorded 2026-07-26 result, not a fresh runtime observation.
Remaining auth hardening belongs under
[umbrella issue #46](https://github.com/only21mil/masons-budget/issues/46).

Companion script: `scripts/verify-read-auth.sh`.

---

## Current recorded posture

- Convex `validateReadToken` gates `dataFiles:get`, `getVersions`, `list`, and
  `listTodoTombstones`.
- The 2026-07-26 cutover recorded all four checks passing: no token blocked,
  wrong token blocked, the correct token listed 13 files, and tokenless
  `dataFiles:get` blocked.
- The same cutover recorded `ALLOW_TOKENLESS_READ` as absent.
- Clients must receive `CONVEX_READ_TOKEN` through their approved runtime
  configuration. Never hardcode, bundle, commit, print, or document its value.
- `CONVEX_SYNC_TOKEN` and `ALLOW_TOKENLESS_SYNC` use the same precedence for
  writes. Read auth does not authorize a production mutation.

To establish current evidence in an approved operational session, run:

```bash
CONVEX_READ_TOKEN="$THE_TOKEN" scripts/verify-read-auth.sh --expect enforced
```

The token and `--expect enforced` must be on the same invocation. The script
certifies `ENFORCED` only when the anonymous and deliberately wrong credentials
are rejected and that supplied known-good credential succeeds.

---

## Historical pre-cutover transcript — not current status

The following was captured before the gate was deployed and before the hatch was
removed. Keep it for provenance; never quote it as the deployment's present
posture.

```text
$ scripts/verify-read-auth.sh
verify-read-auth: https://keen-elephant-452.convex.cloud
  probe: dataFiles:list (metadata only — never dataFiles:get)
  unauthenticated query: ACCEPTED (13 data files visible)
STATE: OPEN
```

At that point, the deployment URL alone was sufficient to list/read the
household data, and the deployed function validators rejected an added `token`
argument. The cutover therefore had to deploy token-aware validators while an
escape hatch kept old clients working, configure readers, then remove the hatch.
That sequence is complete; it remains useful only for rollback and rotation.

---

## Auth posture and rollout

The function code still honors `ALLOW_TOKENLESS_READ` and
`ALLOW_TOKENLESS_SYNC`; neither env var may be set on the deployment, and
`scripts/vv-deploy-preflight.mjs` fails hard if either is present. Check posture
with `npx convex env list` or the preflight, not by reading the function code.

Precedence warning: a set hatch outranks the token, so while either env var is
set, a configured `CONVEX_READ_TOKEN` or `CONVEX_SYNC_TOKEN` proves nothing.

The Linux desktop app must be updated to the Wave 0 build before Gate 0A is
deployed. Gate 0A adds `updatedAtMs` to `*FromDevice` upsert results, and the
desktop client must understand that response shape before the gate is enabled.

---

## Incident rollback

Every production config change is approval-gated. Once Gate 0A has backfilled
pairing proofs (clearing `proofHash`) or any Android v2 bootstrap row
(`contract: 2`) exists, a plain pre-Wave-0 tag checkout plus the Wave 0
`convex/schema.ts` fails TypeScript because `convex/dataFiles.ts:692` requires
`proofHash: string`. Incident rollback therefore uses fix-forward or a
pre-verified prepared rollback branch. Never use a plain tag checkout after
backfill. Both hatch env vars stay unset.

```bash
git checkout <prepared-rollback-branch>
npx convex deploy
CONVEX_SELF_HOSTED_URL="https://victors-macbook-pro.tail69757d.ts.net" node scripts/vv-deploy-preflight.mjs --pre-wave0
```
The redeploy does not change environment credentials or reopen tokenless reads.
After it completes, run the pre-Wave-0 preflight, then run the read-auth
verification with the approved known-good token and confirm both hatch env vars
are absent from the deployment environment.

### Roll forward

After redeploying the Wave 0 functions, pass the default preflight first, then
repair revisions before Wave 0 mobile clients resume:

```bash
CONVEX_SELF_HOSTED_URL="https://victors-macbook-pro.tail69757d.ts.net" node scripts/vv-deploy-preflight.mjs
npx convex run revisions:bumpAllDomains '{}'
```

After Gate 0A, record a tag named `wave0-gate0a-<UTC date>` at the verified
deployment commit. Keep that tag with the prepared rollback branch evidence.

---

## Token rotation

Rotation uses dual acceptance and never opens a tokenless window:

1. Obtain Victor's approval for the production config change.
2. Set `CONVEX_READ_TOKEN_NEXT` to the new value on the deployment. During the
   rotation preflight, pass `--allow-next-tokens` while the `_NEXT` value is
   intentionally present.
3. Roll the new value to every reader through approved runtime configuration and exercise every reader.
4. Promote `CONVEX_READ_TOKEN` to the new value, then remove `CONVEX_READ_TOKEN_NEXT`.
5. Verify the old token is rejected and the new token is accepted, while anonymous and wrong-token probes remain rejected.
6. Confirm `ALLOW_TOKENLESS_READ` and `ALLOW_TOKENLESS_SYNC` are absent, then record the verification output.

---

## Client failure symptoms

Under Gate 0B, re-pair any pre-Wave-0 child iPhone whose saved local profile
does not agree with its server-bound profile.

- **Swift:** Convex returns HTTP 200 with a function error; the app may show empty
  or stale screens rather than a network failure. The current `MC2Reader` name is
  legacy blob compatibility, not a live MC2 service.
- **Linux/Android:** any production row/blob reader must attach the runtime token
  on every query and must not fall back to fixtures after an auth failure.
- **Verify script:** `CLOSED-UNCONFIRMED` means the rejecting gate has not been
  validated with a known-good credential; `OPEN` when enforcement is expected
  means an anonymous or deliberately wrong credential was admitted; `OUTAGE`,
  `TOKEN-UNCONFIGURED`, and `WRONG-KNOWN-GOOD` are rollback or diagnosis
  triggers, not evidence of enforcement.
- **Deployment log:** a `PERMISSIVE:` line outside an approved incident/rotation
  window means reads are open and requires immediate reconciliation.

MC2 mission-control is gone and cannot be part of an auth validation or rollback
plan. Swift `MC2*` symbols survive only to decode the existing Convex blobs.

---

## What the verification script proves

It does:

- Query only `dataFiles:list`, `tables:getOwnerRevisions`, or
  `marketQuotes:getSnapshot` for the normal probes; it never fetches financial
  payloads with `dataFiles:get`. Use `verify-read-auth.sh --probe
  dataFiles|tables|marketQuotes` to select the metadata probe.
- Compare unauthenticated, deliberately wrong-token, and optional known-good
  behavior.
- Classify seven states:
  - `OPEN`: an anonymous or deliberately wrong credential succeeded.
  - `ENFORCED`: anonymous and wrong credentials were rejected by the auth gate,
    and the supplied known-good credential succeeded.
  - `TOKEN-UNCONFIGURED`: the auth gate reported that the deployment token is
    not configured.
  - `WRONG-KNOWN-GOOD`: the auth gate rejected the supplied known-good
    credential.
  - `OUTAGE`: a probe failed for a non-auth or transport reason.
  - `CLOSED-UNCONFIRMED`: anonymous and wrong credentials were rejected, but no
    known-good credential was supplied.
  - `UNKNOWN`: the probe results contradicted the expected gate behavior.
- Support `--expect open|enforced` as an operational gate.
- Keep token values out of argv and remove its mode-0600 request temp directory.

It does not:

- Prove that a particular client sends a token.
- Prove current production posture unless it was run in the current approved
  session and its output was inspected.
- Authorize a deployment, environment mutation, migration, or app release.
- Make the historical `STATE: OPEN` transcript current.
