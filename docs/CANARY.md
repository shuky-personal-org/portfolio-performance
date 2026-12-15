# Canary branch policy (`upstream-sync`)

`upstream-sync` is the fork branch that carries upstream fixes ahead of `main`. Its build is the canary.

## Branches

- **`main`** — the stable fork. Its images are `:latest` and `:<sha>`. Merges to `main` notify investment-ops as `pp-api` / `pp-ui`.
- **`upstream-sync`** = `main` + upstream fixes (from `portfolio-performance/portfolio`, `master`).

## Rules

1. `main` is merged into `upstream-sync` regularly, so the canary always contains everything stable has.
2. Upstream commits come into `upstream-sync` as small pull requests. Each PR targets `upstream-sync`, not `main`, and is checked on the canary before it is considered done.
3. Nothing is merged from `upstream-sync` into `main` as part of this policy. Promotion to `main` is a separate, later decision.

## Automatic sync (`main` → `upstream-sync`)

`.github/workflows/sync-upstream-sync.yml` runs on every push to `main` (and on manual dispatch). It merges `main` into `upstream-sync` with a merge commit.

- **Clean merge:** pushed to `upstream-sync`. The push triggers the canary build and deploy (and re-seeds the canary's data copy).
- **Conflict:** nothing is pushed. The workflow opens or updates a PR from `sync/main-into-upstream-sync` into `upstream-sync` that lists the conflicting files, and the job fails. Resolve locally (`git checkout upstream-sync && git merge origin/main`, fix, push), then close the PR.
- **First run:** `docs/CANARY.md` was added separately on `main` and `upstream-sync` (add/add). That was resolved once by a manual merge commit (keeping the `main` version), so later syncs are clean. Syncs must stay merge commits: never squash or rebase a sync PR.
- **Already up to date:** no-op.
- Stable is never touched by the sync.

**Token:** the workflow needs the repo secret `SYNC_PUSH_TOKEN`, a PAT (contents and pull requests: write on this repo). `GITHUB_TOKEN` pushes do not trigger other workflows, so the canary build would not start. The job fails early if the secret is missing. If `upstream-sync` has branch protection, the PAT's owner must be allowed to push to it.

## Images and deployment

Pushes to `upstream-sync` (see `.github/workflows/build-and-push-api.yml`) do the following:

- push `ghcr.io/shuky-personal-org/portfolio-performance:canary` and `:canary-<sha>`;
- never touch `:latest` or `:<sha>` for stable;
- send `image-published` dispatches to investment-ops for `pp-api-canary` and `pp-ui-canary`.

investment-ops runs these as `pp-api-canary` / `pp-ui-canary`, next to stable `pp-api` / `pp-ui`. Stable keeps running unchanged. Until investment-ops knows these service names, the dispatches are ignored.

Pull requests into `upstream-sync` only build (no push and no dispatch).

## Build info

Both backends report branch and commit, so the running canary can be identified (see `/api/v1/version`).

## Related

- Canary data and background jobs (the canary works on its own copy of the portfolio folder, with background jobs off): tracked in the EP-11 decisions log.
