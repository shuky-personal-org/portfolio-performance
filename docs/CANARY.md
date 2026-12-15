# Canary branch policy (`upstream-sync`)

`upstream-sync` is the fork branch that carries upstream fixes ahead of `main`. Its build is the canary.

## Branches

- **`main`** — the stable fork. Its images are `:latest` and `:<sha>`. Merges to `main` notify investment-ops as `pp-api` / `pp-ui`.
- **`upstream-sync`** = `main` + upstream fixes (from `portfolio-performance/portfolio`, `master`).

## Rules

1. `main` is merged into `upstream-sync` regularly, so the canary always contains everything stable has.
2. Upstream commits come into `upstream-sync` as small pull requests. Each PR targets `upstream-sync`, not `main`, and is checked on the canary before it is considered done.
3. Nothing is merged from `upstream-sync` into `main` as part of this policy. Promotion to `main` is a separate, later decision.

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
