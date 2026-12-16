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
| `3d46df9cc` / `92ee2d431` shares held (holdings, not the FIFO inventory) | `DailyCapitalGainsCalculation` unrealized gains | **Yes.** It valued the FIFO inventory: a purchase that covers a short sale adds a lot that is not held. A closed short option was valued at its (stale) quote after the close, and the trade showed sale proceeds + (quote - cover cost) instead of proceeds - cover cost. A short-then-net-long position valued all FIFO shares. | Tracks the shares held (negative for shorts) and the open short shares. A purchase covers open short shares first: their cost is booked as a realized loss on the cover day, against the proceeds booked at the short sale, and they add no FIFO lot. A covered short therefore ends with realized = proceeds - cover cost and unrealized = 0. Only `max(0, held)` is valued; a short at the interval start is open short shares, not a lot. No currency gain on holdings when nothing is held, and the currency gain covers only lots of held shares (reviewer nit F1). The fork's short-selling gain (proceeds realized at the sale) is kept. Since INT-393 the FIFO `CapitalGainsCalculation` (`ClientPerformanceSnapshot`, `/performanceCalculation`) books a cover the same way, so the split agrees for covered shorts (FIFO only; moving average still books covers as lots). Differences: the FIFO tracks open shorts per portfolio (lots are matched per portfolio), the daily series per security; a short already open at the interval start gives a realized loss of the cover cost in both, so the total of that security moves by the cover cost (the proceeds fall before the interval). |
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

Tests (each fails without the fix): `DailyCapitalGainsCalculationUpstreamFixesTest` (USD trade with its own rate reported in USD; currency gains from the trade rates; closed short option; short then net long; closed USD short option with a EUR base, no gains on holdings; no future dates), `OptionsControllerCurrencyTest`. Updated for the cover booking: `DailyCapitalGainsCalculationTest` short tests (`testBasicShortSelling`: realized 10000 -> 2000, unrealized stays 0; `testShortSellingWithPriceIncrease`: realized -3000; `testPartialShortSelling`: 4900 / 1700; `testShortSellingWithExistingLongPosition`: 1250) and the `ForkApiPerformanceParityTest` daily goldens (realized EUR 911.81 -> 639.98, unrealized EUR 117.97 -> 131.74, reason in its Javadoc).

## Batch 2, step 3: lot-based trades, core only (INT-394)
Cherry-picked with `-x`: 58690a075 (lot-based trades, `TradeGrouping`, `SnapshotCache`), 3b281287d (`Apportionment`), 8ca89514f (split trades with exact apportionment), 913b67143 (short-trade moving-average cost is `null`/NaN).
- Skipped: da396b59c (REST API), `TradeCategory`/`TradeCategoryTest` (taxonomy grouping of trades, not in the fork), `TradeDetailsView` and its test, the trade-grouping menu in `TradesPane`, UI messages, the `PaymentsViewModel`/`AbstractTradesWidget` edits, the Finnish message files (the fork has none).
- Reconciled: `Trade.getMovingAverageCost` keeps the fork's `createUncapped` (71404a8f0) inside the new `SnapshotCache` lookup.
- Desktop only, to avoid NPEs on the now-null short moving-average values: `TradesTableViewer` (empty cells) and `TradesProfitLossWidget` (ignore nulls).
- Default grouping is `COMBINED`, the previous behaviour; the fork's `TradeCollector(client, converter)` constructor still works.
- The fork's API (`name.abuchen.portfolio.ui/.../api/**`) does not use `TradeCollector`, `Trade` or `TradeGrouping`: its output is unchanged.
- What changes for the user: only the desktop (VNC) trades views. Shorts show no moving-average cost, return or profit. Split trades are now apportioned exactly (no rounding drift). No parity-page number changes.

## Cross-check endpoint (INT-395, EP-11 R11, canary only)

`GET /api/v1/portfolios/{id}/crosscheck` computes each number twice in one request: via the fork's own path (what the fork's controllers, the API snapshot cache, `DailyCapitalGainsCalculation` and the `*WidgetData` classes serve) and via upstream's engine (`LazySecurityPerformanceSnapshot`, `CapitalGainsCalculation`, `CostCalculation`, `ClientPerformanceSnapshot`, `PerformanceIndex`, `TaxonomyModel`, `GroupByTaxonomy`). Read-only; no CI comparison job (user decision 2026-12-16).

- **Switch:** off unless `PP_CROSSCHECK=on` (also `true`/`1`; tests use the system property `pp.crosscheck`). Without it the path answers 404. Enable it on `pp-api-canary` only (investment-ops, `envs/prod/compose.canary.yml`, environment of `pp-api-canary`: `PP_CROSSCHECK: "on"`).
- **Parameters:** `periods` (comma-separated; default `1D,YTD,1Y,3Y,SINCE_INCEPTION,PAST_YEAR_1,PAST_YEAR_2`; custom `YYYY-MM-DD_YYYY-MM-DD`, start exclusive; at most 12), `areas` (`securities,performance,daily,widgets,options,earnings,accounts,taxonomies`, default all), `dailySamples` (default 120, max 400: the last 90 days, then month-ends), `timeoutSeconds` (default 60, max 180), `widgetPeriod` (reporting period of widgets without one; default `L1Y0`).
- **Work limits:** runs on the request thread without global locks, reads the API snapshot cache read-only, and stops at the deadline (`timedOut`, `skipped` list what was not checked). Widgets go through the fork's widget service, which hops to the UI thread per widget like every widget request; at most 200 widgets.
- **Rows:** `area`, `itemUuid`, `itemName`, `field`, `period`, `forkValue`, `upstreamValue`, `delta`, `status`, `reason`. Status: `match`, `expected`, `mismatch`, `no_upstream_equivalent` (the fork serves a value upstream has no calculation for, e.g. the TTWROR split, options contracts), `error` (one path failed).
- **Matching:** `|fork - upstream| <= 1e-6 * max(|fork|, |upstream|) + rounding unit`. The unit is 0.01 for money read as exact amounts, 1 for fork DTO money fields that are served in whole currency units (`SecurityDto` amounts, `/performanceCalculation` raw values and `/totalValue` use integer division), 0 for ratios and shares.
- **"Upstream's engine"** is the core of this branch, which carries the fork's core patches (short-selling gains in `CapitalGainsCalculation`, the FOREX split in `ClientPerformanceSnapshot`). Where the fork patched `ClientPerformanceSnapshot`, the cross-check sums the lazy records itself.

What each area compares:

| Area | Fork path | Upstream engine |
|---|---|---|
| securities | `SecurityController` (shares held, average price, market value, unrealized all-time/YTD/daily, dividends), the snapshot cache (FIFO cost), `DailyCapitalGainsCalculation` since inception per security (realized, unrealized, forex) | `LazySecurityPerformanceSnapshot` in the base currency (and in the security currency for the `enforceBaseCurrency` rows), same intervals as the cache |
| performance | `/performanceCalculation` FIFO and moving average; `ClientIndex` daily series (sum over the period); IRR as the IRR widget gets it | lazy records summed per cost method; `ClientPerformanceSnapshot` (initial/final value, earnings, fees, taxes, currency gains, transfers, IRR); `PerformanceIndex` TTWROR |
| daily | one `DailyCapitalGainsCalculation` over the sampled window, value of day D | FIFO over (window start, D] minus (window start, D-1] (same cost basis) |
| widgets | every dashboard widget via the fork's widget service | the desktop's formulas: `DataSeriesSet`/`DataSeriesCache` (indicators, charts), `ClientPerformanceSnapshot` + lazy records (calculation), `TaxonomyModel` (taxonomy and rebalancing charts) |
| options | `/options/earnings` totals | the same transactions converted the upstream way (`getMonetaryAmount(converter)`, account transactions at the day rate); option contracts have no upstream equivalent |
| earnings | `/earnings` dividends and interest | `ClientIndex` dividends and interest arrays |
| accounts | `/accounts`, `/securityaccounts`, `/totalValue` | `AccountSnapshot`, `ClientSnapshot`, `PerformanceIndex` totals |
| taxonomies | `/taxonomies/{id}/dca` total | `GroupByTaxonomy` without the unassigned category |

### Expected deviations (the only list; code: `ui/api/crosscheck/ExpectedDeviation.java`)

| Id | Reason | When a row is 'expected' |
|---|---|---|
| `FOREX_SPLIT` | Fork forex split (`d1b3d19ef`, `09067d216`): unrealized forex gains are a separate `FOREX_CAPITAL_GAINS` line; upstream has one `CAPITAL_GAINS` line. | The sum `CAPITAL_GAINS + FOREX_CAPITAL_GAINS` is compared; a single part only when the sum matches. |
| `SHORT_SELLING_SPLIT` | Fork short-selling semantics (`00fb09180`, PR #71/#72): a cover is booked against realized, unrealized is 0 for a closed short. | The realized/unrealized split differs for a security or period with a short, and realized + unrealized matches. |
| `ENFORCE_BASE_CURRENCY` | Fork `enforceBaseCurrency=false` (`11b07e083`, `c217a3c1c`): per-security figures in the security currency, base-currency figures converted at today's rate. | The fork value differs from upstream in the base currency but matches upstream's engine run in the security currency (converted at today's rate). |
| `SHORT_CROSS_PORTFOLIO` | Fork-internal (PR #72, DECISIONS 2026-12-16 18:13): a short in one portfolio covered by a buy in another; FIFO matches shorts per portfolio, the daily calculation nets per security. | A portfolio was short while another held the security. |
| `SHORT_COVER_MOVING_AVERAGE` | Fork-internal (PR #72 addendum): moving average books a cover as a lot, FIFO and the daily series book the cover cost; split and total differ by the cover cost (ForkApiPerformanceParityTest case C: 817.16 vs 917.97 EUR). | Only the row comparing the FIFO-like daily series with the moving-average total, when a short was covered inside the period. Documented for a short open at the period start; the cross-check's test showed the same difference for a short opened and covered inside the period. |

Likely findings, from reading the code (not intended deviations, so not on the list; to be confirmed on the canary): `SecurityController` serves `totalHoldingValueBaseCurrency` from the cached record, which is in the security currency, so it should show as `mismatch` for foreign-currency securities (the row's reason says so when the value equals the security-currency market value); the daily series values holdings at the rate of the window end (observation above), so per-day unrealized gains of foreign-currency holdings differ.

Fork core change: `DailyCapitalGainsCalculation#getTotals(Security)` (bookkeeping only; the daily figures are unchanged, `DailyCapitalGainsCalculationTest` and `ForkApiPerformanceParityTest` pass unchanged). Tests: `DailyCapitalGainsCalculationTotalsTest`, `ui/api/crosscheck/*Test` (`CrossCheckServiceTest` runs all areas but widgets end to end on a test portfolio and requires 0 mismatches).
