# Canary branch policy (`upstream-sync`)

## Independent branches

- **`main`** — the stable fork. Its images are `:latest` and `:<sha>`.
- **`upstream-sync`** — the independent canary branch, used for reviewed upstream fixes (from `portfolio-performance/portfolio`, `master`) and canary-specific work. It need not contain every stable change.

Neither branch automatically merges into the other, opens sync PRs, or initiates the other branch's build. Transfer selected changes in either direction only through an explicit, reviewed PR targeting the receiving branch (for example, cherry-pick onto a topic branch). Promotion to `main` is a separate reviewed PR and deployment decision.

## Build and dispatch matrix

`.github/workflows/build-and-push-api.yml` uses the actual Git ref, not the PR base, to decide whether to publish and which services to notify.

| Event / ref | Build | Published tags | `image-published` services in investment-ops |
| --- | --- | --- | --- |
| PR targeting either branch | Yes | None | None |
| Push to `main` | Stable | `:latest`, `:<sha>` | `pp-api`, `pp-ui` only |
| Manual build on `main` | Stable | `:latest`, `:<sha>` | `pp-api`, `pp-ui` only |
| Push to `upstream-sync` | Canary | `:canary`, `:canary-<sha>` | `pp-api-canary`, `pp-ui-canary` only |
| Manual build on `upstream-sync` | Canary | `:canary`, `:canary-<sha>` | `pp-api-canary`, `pp-ui-canary` only |
| Push to other branches / tags | No | None | None |
| Manual build on other available refs | Build only | None | None |

All tags use `ghcr.io/shuky-personal-org/portfolio-performance`. Test workflows retain their existing PR path filters and manual triggers (`save-safety-tests.yml`, and `ibflex-tests.yml` / `upstream-stability-tests.yml` where present). No test workflow publishes or transfers code.

## Retired sync workflow and promotion guard

`sync-upstream-sync.yml` is deleted on `main` by INT-444. At review time the identical old file still exists on `upstream-sync`: its push trigger matches only `main`, but its `workflow_dispatch` has no ref guard and explicitly fetches and merges `origin/main` into `upstream-sync`. Deleting it on the default branch alone is not a sufficient retirement policy (old refs and manual dispatch/re-runs must not be relied on for safety).

The registered workflow (ID `455350830`) was disabled repository-wide for INT-444; keep it disabled. Do not manually dispatch or re-run historical sync jobs. Do not merge an old sync PR. Before any promotion, inspect the **resulting tree** of the promotion PR and ensure `.github/workflows/sync-upstream-sync.yml` remains absent (including when resolving conflicts or replacing files from canary). Review all workflow changes for cross-branch writes or dispatches; do not re-enable the retired workflow. Remove the residual file on `upstream-sync` in a future explicit reviewed canary PR, outside the old-stable fallback window, since a push there legitimately starts a canary build.

### Verify the retirement on the main push

Baseline recorded before INT-444 (2026-12-21):

- `main`: `e239147e9aa05be34e7735ddb0bade333fbdde1d`
- `upstream-sync`: `cd884cda1d5897976cc06305ffe7b5535b88453a`

1. Immediately before the owner merges the retirement PR, confirm the stable `pp-api` / `pp-ui` image hold and independent data policy are in place in investment-ops. Record the current branch refs (if other reviewed changes landed, use this fresh baseline instead):

   ```sh
   git ls-remote https://github.com/shuky-personal-org/portfolio-performance.git refs/heads/main refs/heads/upstream-sync
   ```

2. Verify retirement of the registered sync workflow (expect `disabled_manually`; after deletion GitHub may no longer list it). If still active, disable it before merging. Check there are no queued or running old sync jobs or open automatic sync PRs.

   ```sh
   gh api repos/shuky-personal-org/portfolio-performance/actions/workflows/455350830 --jq .state
   ```

   ```sh
   gh run list -R shuky-personal-org/portfolio-performance -w 455350830 --limit 20 --json databaseId,status,event,headBranch,createdAt
   ```

   ```sh
   gh pr list -R shuky-personal-org/portfolio-performance --base upstream-sync --head main --state open
   ```

3. After the owner merges and the main build finishes, repeat the ref command: `main` must advance to the reviewed merge result; `upstream-sync` must equal the pre-merge SHA. Verify Actions runs around the merge time (expect only the main push build, no new sync workflow or canary build caused by it):

   ```sh
   gh run list -R shuky-personal-org/portfolio-performance --limit 30 --json workflowName,event,headBranch,headSha,status,createdAt
   ```

   Open the main build's logs in Actions: only the stable notify steps should execute, both canary notify steps should be skipped. Repeat the open sync PR check (expect none). The stable image may publish, but the stable hold must prevent it moving the deployed pins. No canary dispatch, data refresh or portfolio operation is part of this check.

## Persistent portfolio data and deployment

investment-ops runs `pp-api-canary` / `pp-ui-canary` next to stable `pp-api` / `pp-ui`. The stable and canary portfolio directories are separate and persistent. Deploy, restart, first start, re-pin, promotion and rollback must never seed or copy portfolio data. In particular the old stable image on the canary after promotion is an isolated browser fallback, not a live stable replica.

Only an explicit operator-requested manual refresh may replace canary data from stable (never the reverse); see `make canary-refresh` in investment-ops' `docs/RUNBOOK.md`. It replaces canary data, so do not run it as part of a code transfer or verification. Keep canary background jobs passive: no duplicate Flex imports or stable writes. Background jobs, other users and widgets stay on stable.

## Build info

Both backends report branch and commit, so the running build can be identified (see `/api/v1/version`).
