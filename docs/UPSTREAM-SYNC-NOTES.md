# Upstream-sync notes (this file exists only on `upstream-sync`)

**Rule:** `docs/CANARY.md` is owned by `main`. Never edit it on `upstream-sync`; branch-specific notes go here. Sync PRs must be merged as merge commits, never squash or rebase. This file exists only on `upstream-sync`; do not add it to `main`.

## Batch 1 (PRs #63, #65)

- **IB Flex fixes (Tier 1 B):** each `FlexStatement` is parsed separately; multiple accounts can be imported at once; canceled trades are skipped or kept when unmatched; commission adjustments, dividend reversals (reported as failed items), thousand separators, time-zone date-times and extra date formats are handled. The fork keeps its Transfer rows and the Flex import targets taken from the request (`3a70ea2ca`).
- **Stability and speed (Tier 1 C):** `ConcurrentModificationException` fixes (investment plans, balance chart), safe trade-calendar holiday lookups, throttled view recalculation during price updates, HTTP connection reuse (gated behind an experiment), faster daily valuation, an unset `updatedAt` stays unset on protobuf save.
- **Tests:** CI job "Upstream stability tests" runs the upstream core/UI tests on pull requests into `upstream-sync`. Fork adaptation: `CAPITAL_GAINS + FOREX_CAPITAL_GAINS` equals upstream's expected unrealized totals (the fork only splits the forex part out).

## ECB cache move

The ECB exchange-rate cache lives in the state location, where an update cannot delete it. The fork's `ECB_DATA_DIR` override still wins. On promotion to `main`, stable's cache moves to the workspace volume (a one-time full download).

## Atomic saves (#66)

Merged from `main`: `ClientFactory.writeFile` writes a temp file, fsyncs, keeps `<name>.previous` and uses ATOMIC_MOVE; saves are serialized per file in pp-api; SIGTERM drains for 20 s.

## Batch 2, step 1: Lazy* port (INT-372, no number change)

- Upstream's replacement of `SecurityPerformanceRecord`/`SecurityPerformanceSnapshot` with `LazySecurityPerformanceRecord`/`LazySecurityPerformanceSnapshot` is cherry-picked (`4dc70e490`, `86044c14b`, `15d927aea`, `e84e9d09f`, `c6181a7bd`, `452a8ea2e`), plus `92ee2d431` (shares held from `SharesHeldCalculation`, as the eager record did).
- Average price per share: the port first kept the fork's rule (divide by the shares held). This was replaced in step 2 (INT-376, settled with `3d46df9cc`): `LazySecurityPerformanceRecord.getCostPerSharesHeld` divides the cost by the FIFO inventory shares, and is 0 when no long shares are held. See "Batch 2, step 2" below.
- Fork additions on the lazy classes: `enforceBaseCurrency` overloads and `withRecreatedRecords` (API cache price-only fast path). The API cache calculates the figures it reads before publishing a bundle and never mutates a published bundle.
- `ForkApiPerformanceParityTest` holds golden values recorded on `upstream-sync` before the port (multi-currency and short positions). It must stay green unchanged; a number-changing fix updates it in the same PR with the reason.

## Batch 2, step 2: calculation fixes that change numbers (INT-376)

Cherry-picked with `-x`, in upstream order: `3d46df9cc` (short-trade IRR and cost), `feab3b86b` (dividend return across currencies), `b4d94ce2c` (reverse-split rounding), `2566fd355` (FIFO uses the transaction exchange rate), `29734ee58` (trades use the transaction exchange rate), `9f74f8065` (account transfers are internal in the IRR), `32f7cd872` (`Interval#capEnd` in `ClientIndex`), `71404a8f0`, `ca88b8da1` (no valuation dated into the future). `92ee2d431` was already in (Lazy* port).

- Conflicts: `3d46df9cc` only in the TradeTest Javadoc (took upstream). `71404a8f0` in `LazySecurityPerformanceSnapshot` (the fork's `enforceBaseCurrency` overloads) and `Trade` (the fork's older `getMovingAverageCost`). Every `create` overload now caps at today, and `createUncapped` has the same two overloads; the moving-average cost of a trade uses `createUncapped`, as upstream does. The fork's `ClientIndex` additions are kept (`32f7cd872` applied cleanly).
- Fork short-selling gains: `CapitalGainsCalculation` keeps booking the part of a sale that exceeds the FIFO inventory as a realized gain. Since `2566fd355` that amount uses the transaction exchange rate, like every other sale. `3d46df9cc` only changes `Trade` (IRR collateral per lot, no division by zero), which the fork had not changed.
- Fork decision (settled with `3d46df9cc`): `getCostPerSharesHeld` divides the cost by the shares of the FIFO inventory (upstream behaviour), and is zero if no long shares are held. `getTotalRateOfReturnDiv` also requires long shares held (reviewer note F1 of PR #69). Long positions are unchanged.
- Tests: `ForkApiPerformanceParityTest` golden values updated for `2566fd355` and for the average-price decision (listed in its Javadoc). `ShortPositionCostPerShareTest` pins the short cases. CI also runs `IntervalTest` and `StockSplitModelTest`.
- Left for the next task (the fork's parallel code, R10.2b): `DailyCapitalGainsCalculation` converts with the day rate (`2566fd355`); the API controllers that convert with `converter.at(tx.getDateTime())` (Earning, Options); `PortfolioController` reporting periods ending in the future (`ca88b8da1` caps them inside `ClientPerformanceSnapshot`, but the fork's own uses of the interval do not).

## Batch 2, step 2b: the same fixes in the fork's own calculation code (INT-390)

The fork has calculation code that runs next to upstream's (EP-11 R10.2b). Each upstream fix of step 2 was checked against every fork-owned place with the same logic. "Delegates" means the fork calls the upstream code that step 2 already fixed, so the fix reaches it without a change here.

| Upstream fix | Fork location | Same bug? | What was changed |
|---|---|---|---|
| `2566fd355` FIFO uses the transaction exchange rate | `DailyCapitalGainsCalculation` (the fork's FIFO: ClientIndex capital gains series, chart widgets, `accumulatedPerformance` of `/performanceCalculation`) | **Yes.** Lots and sales were converted with the day rate (`grossValue.with(converter.at(..))`), and currency gains came from converting the term cost back to the security currency at the day rate of the purchase. | Lots carry the cost in the term and the security currency from `getGrossValue(converter)`. Realized currency gain = relieved security-currency cost x the sale's own rate (net / net forex) - relieved term cost. Unrealized currency gain starts from the carried security-currency cost. Same formulas as `CapitalGainsCalculation`. |
| `2566fd355` | `CapitalGainsCalculation` fork patch (short-selling gain) | No (fixed in step 2): the short-sale proceeds use the transaction rate since the cherry-pick. | None. |
| `2566fd355` | `ClientPerformanceSnapshot` FOREX_CAPITAL_GAINS split, `PortfolioController` `/performanceCalculation` (FIFO and moving average), `PerformanceCalculationWidgetData` | No, delegates to `CapitalGainsCalculation(MovingAverage)`. | None. |
| `2566fd355` | `SecurityController` (FIFO cost per share, unrealized gains in security currency) via `SecurityPerformanceSnapshotCacheService` | No, delegates to `LazySecurityPerformanceRecord` (records in the security currency). The base-currency figures convert the security-currency result at today's rate, by design (not a FIFO conversion). | None. |
| `29734ee58` trades use the transaction exchange rate | `OptionsController` `/options/earnings` (total, fees, price per contract in base currency) | **Yes**, same pattern: portfolio transactions converted with the day rate. It only differs when the option is in the base currency and the account is not, with a gross-value unit. | New `OptionsController#toBaseCurrency`: uses the unit's rate in that case, else the day rate as before. The usual IBKR case (USD option, USD account) is unchanged. |
| `29734ee58` | `EarningController` (`/earnings`), `OptionsController` exposure fees, `AccountsController` | No: account transactions. Upstream also converts them with the day rate (the unit's rate is account to security currency, not to the base currency). | None. |
| `29734ee58` | `Trade` (fork's older `getMovingAverageCost`) | No (step 2). The fork's API does not use trades. | None. |
| `3d46df9cc` short-trade IRR and cost | `Trade` | Not applicable: only `Trade`, no fork copy. The fork's API exposes no trades. | None. |
| `3d46df9cc` / `92ee2d431` shares held (holdings, not the FIFO inventory) | `DailyCapitalGainsCalculation` unrealized gains | **Yes.** It valued the FIFO inventory: a purchase that covers a short sale adds a lot that is not held. A closed short option was valued at its (stale) quote after the close, and the trade showed sale proceeds + (quote - cover cost) instead of proceeds - cover cost. A short-then-net-long position valued all FIFO shares. | Tracks the shares held (negative for shorts) and values `max(0, held)`. A short at the interval start gets no lot. No currency gain on holdings when nothing is held (as `CapitalGainsCalculation`). The fork's short-selling gain (proceeds realized) is kept. Daily realized + unrealized now add up like the FIFO `ClientPerformanceSnapshot`. |
| `92ee2d431` | `SecurityController` `sharesHeld`, `avgPricePerShare`; `SecurityPerformanceSnapshotCacheService` warm-up | No, delegates to `LazySecurityPerformanceRecord` (step 1/2). | None. |
| `92ee2d431` | `SecurityAccountsController` holdings, `TaxonomiesController`, `TaxonomyChartWidgetData`, `RebalancingChartWidgetData` | No: holdings from `PortfolioSnapshot`/`ClientSnapshot` positions (actual shares), not a FIFO. | None. |
| `feab3b86b` dividend return across currencies | `EarningController`, `SecurityController` `totalEarnings`, `WidgetDataFactory` | Not applicable: the fork calculates no dividend rate of return. `totalEarnings` is the record's sum of dividends (upstream). | None. |
| `b4d94ce2c` reverse-split rounding | API, core | Not applicable: the fork has no split logic (`StockSplitModel` is upstream's wizard, fixed in step 2). | None. |
| `9f74f8065` transfers internal in the IRR | `WidgetDataFactory` IRR indicator, `PortfolioController` | No, delegates to `ClientIRRYield` via `PerformanceIndex#getPerformanceIRR`. The fork has no IRR of its own. | None. |
| `32f7cd872`/`ca88b8da1`/`71404a8f0` capEnd, no valuation in the future | `DailyCapitalGainsCalculation` | Partly: its only caller (`ClientIndex`) caps the interval, but the class iterated up to any end date given, recording gains on future dates. | Caps the interval at today in the constructor. |
| capEnd | `ClientIndex` fork additions (accumulated realized/unrealized/forex/earnings %), `PerformanceIndex` fork getters | No: computed inside the capped `ClientIndex#calculate`; annualization uses `getActualInterval()` (capped). | None. |
| capEnd | `PortfolioController` `/performanceCalculation` (custom or reporting-period end in the future), `/topMovers` | No, delegates: `ClientPerformanceSnapshot` and `ClientIndex` cap. `finalValueDate` comes from the capped snapshot. | None. |
| capEnd | `SecurityPerformanceSnapshotCacheService` (all-time, YTD, daily) | No: intervals end today; `create` caps anyway. | None. |
| capEnd | `ChartWidgetData`, `PerformanceCalculationWidgetData`, `IndicatorWidgetData` | No: they compute via `PerformanceIndex`/`ClientPerformanceSnapshot` (capped). The `reportingPeriod` they echo is the requested period, as the desktop widgets show it; upstream did not change the desktop widgets for these fixes. | None (API output shape kept). |
| capEnd | `AccountsController` / `SecurityAccountsController` `/values` | No: a daily balance series, not a period valuation; it ends at the requested `endDate` (default today). Capping would change the series length (API contract). | None. |

Observations outside these fixes (not changed, follow-up candidates):
- `DailyCapitalGainsCalculation` values the holding of every day at the exchange rate of the interval end (`converter.convert(interval.getEnd(), ..)`), while its currency gains use the rate of the day.
- `DailyCapitalGainsCalculation` starts from a `ClientSnapshot` at the interval start, which already includes that day's transactions, and then processes them again. `ClientIndex` intervals usually start on a day without transactions (the day before the period).

Tests (each fails without the fix): `DailyCapitalGainsCalculationUpstreamFixesTest` (USD trade with its own rate reported in USD; currency gains from the trade rates; closed short option; short then net long; no future dates), `OptionsControllerCurrencyTest`. Updated: `DailyCapitalGainsCalculationTest#testBasicShortSelling` (final unrealized 0 -> -8000) and the `ForkApiPerformanceParityTest` golden `daily.totalUnrealizedGains` (EUR 117.97 -> -140.09, reason in its Javadoc).
