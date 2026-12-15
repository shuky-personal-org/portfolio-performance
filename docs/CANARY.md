# Canary branch policy (`upstream-sync`)

`upstream-sync` is the fork branch that carries upstream fixes ahead of `main`. Its build is the canary.

> **Owner:** this file lives on `main` only and is never edited on `upstream-sync` (it would conflict on every sync). Notes that apply only to `upstream-sync` (batch 1, ECB cache move) go into `docs/UPSTREAM-SYNC-NOTES.md`, which exists only on `upstream-sync`.

## Branches

- **`main`** — the stable fork. Its images are `:latest` and `:<sha>`. Merges to `main` notify investment-ops as `pp-api` / `pp-ui`.
- **`upstream-sync`** = `main` + upstream fixes (from `portfolio-performance/portfolio`, `master`).

## Rules

1. `main` is merged into `upstream-sync` regularly, so the canary always contains everything stable has.
2. Upstream commits come into `upstream-sync` as small pull requests. Each PR targets `upstream-sync`, not `main`, and is checked on the canary before it is considered done.
3. Nothing is merged from `upstream-sync` into `main` as part of this policy. Promotion to `main` is a separate, later decision.

## Automatic sync (`main` → `upstream-sync`)

`.github/workflows/sync-upstream-sync.yml` runs on every push to `main` (and on manual dispatch). It merges `main` into `upstream-sync` with a merge commit.

- **Clean merge:** pushed to `upstream-sync`. The workflow then starts the canary build itself (`gh workflow run build-and-push-api.yml --ref upstream-sync`), because a push made with `GITHUB_TOKEN` does not trigger other workflows. The build's deploy re-seeds the canary's data copy.
- **Conflict:** nothing is pushed. The workflow opens or updates a PR from `main` into `upstream-sync` that lists the conflicting files, and the job fails. Resolve locally (`git checkout upstream-sync && git merge origin/main`, fix, push), then close the PR.
- **Push rejected:** GitHub refuses `GITHUB_TOKEN` pushes that create or change files under `.github/workflows/` (the permission cannot be granted). When a merge touches workflow files, the push fails; the workflow then opens the same PR (`main` → `upstream-sync`) and the job fails. Merge that PR with a merge commit (not squash); a person's push triggers the canary build normally.
- **First run:** `docs/CANARY.md` was added separately on `main` and `upstream-sync`, so the first sync is expected to conflict on that file (add/add). Resolve it once, keeping the `main` version; later syncs are clean.
- **Already up to date:** no-op. No push, no build.
- Stable is never touched by the sync.

**Token:** none needed beyond the default `GITHUB_TOKEN` (`permissions: contents: write, actions: write`, plus `pull-requests: write` for the conflict PR; creating that PR also needs the repo setting "Allow GitHub Actions to create pull requests"). `workflow_dispatch` is the documented exception that `GITHUB_TOKEN` may trigger. If `upstream-sync` has branch protection, `github-actions[bot]` must be allowed to push to it. The image-published dispatch to investment-ops keeps using `OPSPROD_DISPATCH_TOKEN`.

## Images and deployment

Pushes to `upstream-sync` and `workflow_dispatch` runs on ref `upstream-sync` (how the sync starts the build) behave identically, because `.github/workflows/build-and-push-api.yml` only checks `github.ref`. Either one does the following:

- push `ghcr.io/shuky-personal-org/portfolio-performance:canary` and `:canary-<sha>`;
- never touch `:latest` or `:<sha>` for stable;
- send `image-published` dispatches to investment-ops for `pp-api-canary` and `pp-ui-canary`.

investment-ops runs these as `pp-api-canary` / `pp-ui-canary`, next to stable `pp-api` / `pp-ui`. Stable keeps running unchanged. Until investment-ops knows these service names, the dispatches are ignored.

Pull requests into `upstream-sync` only build (no push and no dispatch).

## Build info

Both backends report branch and commit, so the running canary can be identified (see `/api/v1/version`).

## Related

- Canary data and background jobs (the canary works on its own copy of the portfolio folder, with background jobs off): tracked in the EP-11 decisions log.
