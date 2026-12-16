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
