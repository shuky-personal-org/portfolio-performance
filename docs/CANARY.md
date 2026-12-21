# Canary branch policy (`upstream-sync`)

`upstream-sync` is the fork branch that carries upstream fixes ahead of `main`. Its build is the canary.

## Branches

- **`main`** — the stable fork. Its images are `:latest` and `:<sha>`. Merges to `main` notify investment-ops as `pp-api` / `pp-ui`.
- **`upstream-sync`** — independent canary with reviewed upstream fixes (from `portfolio-performance/portfolio`, `master`).

## Rules

1. No automatic sync or sync PRs. Transfer changes between branches only by explicit review.
2. Upstream commits come into `upstream-sync` as small pull requests. Each PR targets `upstream-sync`, not `main`, and is checked on the canary before it is considered done.
3. Nothing is merged from `upstream-sync` into `main` as part of this policy. Promotion to `main` is a separate, later decision.

## Live Flex notifications (R14)

Off by default. Only the passive headless `pp-api-canary` should opt in. In a separate ops change keep
`PP_BACKGROUND_JOBS=off`, `REDIS_ENABLED=true`, the independent writable Canary portfolio volume and
`FLEX_REPORTS_DIR=/app/out/flex` (shared read-only mount). Set **both** `PP_CANARY_FLEX_IMPORT=true` and
`FLEX_IMPORT_VIA_REDIS=true`. Remove the opt-in or restore `FLEX_IMPORT_VIA_REDIS=false` to stop it on
restart. Do not enable the scheduled jobs. Desktop and scenario backends (`PP_SCENARIOS_COMMIT`) do not
use this exception. Active Stable retains its existing listener policy. The old fallback image stays passive.
There is no portfolio seeding on startup or deployment; any refresh from Stable is explicitly manual.

`tws_api`'s `FlexExportScheduler` calls `FlexLogic.generate_flex_report`, then publishes
`flex_import_ready` on `flex:import_ready`. `RedisPubSub._with_instance` supplies `tws_instance_id`.
Canary reads only the notified `relative_path` (`<portfolio_id>/flex_report_<portfolio_id>_<query>_<timestamp>.xml`),
not the producer's `file_path`. One statement only: the event supplies a single mapping, not per-IB-account
routing. The producer is trusted to bind the query to the correct IB account; there is no independent IB
account ID in the event. The API must already have the matching portfolio open (including unlocking it if
encrypted). The instance matcher always runs, including its existing primary/default compatibility rule.
The `import_config` portfolio UUIDs and both currency-to-account maps must resolve locally. Invalid entries
or missing currencies abort before insertion. Only the cached file is saved, under its normal atomic save lock.

`Canary Flex: SAVED` means the save completed; `METADATA_SAVED` means an overlap supplied additional execution IDs or confirmed a later report timestamp without adding trades;
`NOTHING_NEW` means no new items or keys were selected. Manual and live imports share the same per-file
lock while enabled.
Trade executions reserve matches on either IB trade or transaction ID (opaque source keys independent of notes) before one-to-one
matching by fill when IDs are absent. Matches must have the intended booking type and, for cash
trades, the mapped cash account. Otherwise-identical fills with only incomparable IDs (trade vs transaction)
fail validation until a report links them. A link to multiple existing bookings also fails validation;
no bookings are merged or rewritten automatically. Generated plan purchases reconcile only in the mapped portfolio and cash account.
Across a report, maximize the number of one-to-one plan matches first, then prefer same-day executions.
If multiple assignments still tie, validation fails before any booking is changed.
Canary records the producer filename timestamp (`YYYYMMDD_HHMMSS`) on reconciled plan bookings.
Conflicting charges require a strictly newer report; stale, tied or missing timestamps fail validation.
When note import is off, charge-only revisions leave the original annotations intact. Without IDs, equally sized sets of indistinguishable fills cannot be
distinguished from repeats. Other bookings use the existing duplicate checks. `TARGET_UNAVAILABLE`,
`INSTANCE_MISMATCH`, invalid mapping/report and validation outcomes mean skipped. For `IMPORT_OR_SAVE_FAILED`,
inspect the Canary file and in-memory state before further edits; a failed save may leave unsaved changes.
Redis Pub/Sub has **no replay**: disconnected, uncached or skipped events are missed. No scan, backfill,
download, republish or acknowledgement. Open the portfolio in Canary before the next scheduled report;
review any gap manually rather than re-sending an event to both subscribers.

## Images and deployment

Pushes to `upstream-sync` and `workflow_dispatch` runs on ref `upstream-sync` behave identically, because `.github/workflows/build-and-push-api.yml` only checks `github.ref`. Either one does the following:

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
