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

## Exchange rates and prices on the canary

- **Where rates live.** The ECB rate cache (`ecb_exchange_rates.pb`) is not in the portfolio file. `ECBExchangeRateProvider` keeps it in the platform state location, i.e. inside the backend's `WORKSPACE_DIR` (or `ECB_DATA_DIR` if set). Each backend has its own workspace folder.
- **What passive mode disables.** `PP_BACKGROUND_JOBS=off` stops `ScheduledPriceUpdateService`, the only place that calls `update()` + `save()` on the exchange rate providers (`updateExchangeRates()`). So a canary's cache never refreshes itself.
- **Cause of the frozen rates (INT-432).** "Refresh canary data from stable" (pp-web, `pp-canary-seed`) copied only the portfolio folder, so the canary kept its own workspace's cache, last written on 2026-12-16 (EUR→USD 1.0733 vs stable 1.0704).
- **Fix (fork, this PR).** Copying stable's cache does not work: stable runs `main`, which keeps its cache in the OSGi bundle data area inside the container (unless `ECB_DATA_DIR` is set), not in the workspace volume. Instead, in passive mode with `PP_ECB_REFRESH=on` (set only on `pp-api-canary`; scenario backends are passive too but offline, so they do not set it) `ServerLauncher.startPassiveExchangeRateRefresh()` downloads the ECB rates itself at startup and then hourly (`update()` + `save()` of the exchange rate providers only) into the canary's own cache. It touches no portfolio file, no prices and nothing of stable's, and the refresh restarts the canary, so a refresh fetches fresh rates. ECB publishes once a day, so stable and canary serve the same rates for a given day.
- **How to verify.** After a refresh, EUR→USD for today on the canary equals stable's (parity page, or a Deep compare: exchange-rate rows exact, canary EUR/ILS account values move with stable's).
- **Prices: cause (INT-435).** Stable keeps latest prices in memory (Redis price events, scheduled LATEST update hourly) and the previous-close history (HISTORIC update, every 6 h) too, and writes the portfolio file only after the HISTORIC update. The refresh copies that file, so the canary starts with a latest price and history that can be hours behind stable. Passive mode (`PP_BACKGROUND_JOBS=off`) stops the scheduled update, and the canary restarts on every refresh. `RedisPriceUpdateListener` already runs on the canary (passive mode does not turn it off, `REDIS_ENABLED=true`), but it only sets a *latest* price, only for a security whose price changed after the canary subscribed, and only for loaded portfolios. It never adds history. `dailyPriceChange` is not read from the security but from the cached daily snapshot (`SecurityPerformanceSnapshotCacheService`), built on the first request from the file's prices and rebuilt only when a price event, a portfolio change or a new day invalidates it. So VUSA and IGLN could show a matching `lastPrice` (read directly) and still a daily change of 0: the cache held the file's old prices. Thinly traded ETFs (VUSA, IDTL, IGLN, MINT) get no price event to invalidate it.
- **Prices: fix (INT-435).** With `PP_PRICE_REFRESH=on` (set only on `pp-api-canary`; never on stable or the scenario backends) and passive mode, `PassivePriceRefreshService` asks the same quote feeds as stable for the LATEST and HISTORIC prices of each loaded portfolio: immediately when a portfolio is first loaded, then LATEST every 5 min and HISTORIC every 30 min. After each fetch that changed a price, the service drops the portfolio's cached snapshots so `dailyPriceChange` is rebuilt from the new prices. The result stays **in memory**: no `saveFile`, no `lastPriceUpdateTime`, no exchange rates (the ECB refresh above does those), no Redis writes. It is read-only towards stable (stable's file, Redis keys and process are not involved) and towards the canary's own file copy. Kept: the Redis listener, so Redis events still apply between polls.
- **Why this option.** Subscribing to the Redis channel read-only is already in place and cannot provide the previous close. Reading stable's file or API would touch stable's data path and be as stale as the file. Fetching from the feeds gives both latest and previous close with the least coupling. Cost: the canary also queries the quote feeds (and the TWS price feed) for the same securities as stable.
- **How to verify.** After a refresh and a few minutes (the first fetch runs right after the first request loads the portfolio), run Deep compare: no `lastPrice` or `dailyPriceChange` differences except price moves since the refresh. The canary log shows `Passive price refresh [LATEST, HISTORIC] for portfolio ... done (not saved)`.

## Related

- Canary data and background jobs (the canary works on its own copy of the portfolio folder, with background jobs off): tracked in the EP-11 decisions log.
