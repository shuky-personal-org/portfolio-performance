# Fork-only fixes: a plain-language guide (EP-11)

This file exists only on `upstream-sync` (like `UPSTREAM-SYNC-NOTES.md` and `CORNER-CASES.md`). Docs only, no code change.

It explains every fix of this Epic that did **not** come from upstream. Each section says what was wrong, shows a small before/after number, says why the new behaviour is right, where it lives, whether stable is still affected, and what it did to the real portfolio.

**How to read it**
- **Stable** = `main` (image `:latest`). **Canary** = `upstream-sync`.
- `file:line` on canary means `upstream-sync` at `65fda33a2` (PR #88). `main:` means `origin/main` at `e239147e9`.
- Paths are shortened: `core/` = `name.abuchen.portfolio/src/name/abuchen/portfolio/`, `api/` = `name.abuchen.portfolio.ui/src/name/abuchen/portfolio/ui/api/`, `tests/` = `name.abuchen.portfolio.tests/src/name/abuchen/portfolio/snapshot/security/`, `uitests/` = `name.abuchen.portfolio.ui.tests/src/name/abuchen/portfolio/ui/api/`.
- "Upstream" = `portfolio-performance/portfolio`. "Owner's decision" = a decision of the user, with its date, where upstream has no rule.
- **not verified** = I could not confirm it from the code or the docs in this repo. **not measured** = nobody ran it on the real portfolio.
- Real-portfolio figures marked "(Epic log)" come from the Epic's decision log and the owner's brief; the underlying exports are not in this repo, so I did not re-check them.

## Summary table

| # | Fix | Stable affected? | Size of the effect |
|---|---|---|---|
| 1 | Crash-safe saves, graceful shutdown | No (on stable) | Protects the file; no number |
| 2 | Save race in `findFileById` | No (on stable) | Save could fail; no number |
| 3 | Short buy-back in FIFO | Yes | Realized overstated by the cover cost; real: −9,115 |
| 4 | Moving average buy-back | Yes | 1200 → 200 in the example; real: not measured |
| 5 | `/securities` covered short | Yes | −401 → 0 in the example; not measured |
| 6 | MA oversell (G-C5, G-C8) | Yes | 1200 → 700; 80 → 480; not measured |
| 7 | USD base-currency conversion (#75) | No for `/securities`, yes for daily | 1000 → 846.53 |
| 8 | Daily: trade rate, shares held, no future | Yes | Currency gain 7.79 → 50; unrealized +40 → +15; not measured |
| 9 | Daily: short covers | Yes | 10000 → 2000; real: same −9,115 as row 3 (not added) |
| 10 | Daily: day rate, forex formula | Yes | 32.63 → 16.20; 0.02–0.06/day |
| 11 | Daily: first day twice (G-C7) | Yes | 200 → 100 |
| 12 | Daily: FIFO per portfolio (G-C2) | Yes | 1500 → 500 realized |
| 13 | Daily: same-day order (G-C3) | Yes | Split only; totals equal |
| 14 | Upstream calc fixes in fork code | Yes | See the list |
| 15 | Cache not rebuilt on date change (G-C6) | Yes | Stale YTD/daily after midnight |
| 16 | Off-by-one windows (G-F3) | Yes | `days=1` empty → 1 day |
| 17 | DCA date capped (G-F9) | Yes | 1000 → 0 |
| 18 | Widget picks lines by type (G-F1) | Yes | 92 → 99; 69 → 39 |
| 19 | Interest charges subtracted (G-F2) | Yes | 130 → 70; real −447 (Epic log) |
| 20 | Cents kept (G-F4) | Yes | 12.99 was served as 12; now 12.99 |
| 21 | Account series currency label (G-F5) | Yes | 846.53 (rate 1.1813) labelled "USD" → labelled EUR |
| 22 | Forex not double-counted (G-F10); parts add up to the total (INT-439) | Yes | 2025: 6.64% → 5.63%; example parts 4.603% → 4.430% = total |
| 23 | `avgPricePerShare` 0 closed (CC-10) | Yes | Missing → 0 |
| 24 | G-F6 negative shorts (#85, reverted #87) | No | Under #85 accounts + cash were 428,365.32 below the client total |
| 25 | Diagnostic: stable daily chart vs its range, split by cause (INT-434) | Yes (stable only) | Gap -25k to -360k; split on the canary run, not measured yet |

PRs: #66 INT-362, #70 INT-376, #71 INT-390, #72 INT-393, #75 INT-398, #77 INT-403, #78 INT-402, #80 INT-404, #81 INT-406, #82 INT-407, #83 INT-409, #84 INT-411, #85 INT-422, #86 INT-421, #87 INT-424, #88 INT-426, INT-439 (this PR).

---

# On stable (main)

## 1. Crash-safe portfolio saves and graceful shutdown

**What was wrong.** A save opened the portfolio file for writing in place (`new FileOutputStream(file)` empties it first). A crash, a full disk, or `docker stop` during the write left a truncated file. On a redeploy the JVM also never received SIGTERM, so a save in flight was cut off.

**Example.**
- Before: file 500 KB; the process dies after 120 KB written. The file is now 120 KB and unreadable.
- After: the new version is written to a temp file next to it, synced, and moved over the old one in one step. The old file stays as `<name>.previous`. If anything fails, the target is untouched (byte-identical).

**Why this is right.** No upstream rule (upstream's desktop saves in place). It is the fork's safety rule for a headless server. The decision date is not recorded in the repo: **not verified**. The task was INT-362.

**Where.**
- `core/model/ClientFactory.java:735` `writeFileAtomically`, with `ATOMIC_MOVE` at `:941`, `.previous` at `:913-930`, fsync at `:855` and `:955`.
- `api/service/PortfolioFileService.java:1133` `saveFile`, `:1166` `withFileLock` (one lock per file).
- `name.abuchen.portfolio.server/.../ServerLauncher.java:56` (20 s grace) and `:81` (shutdown hook); `scripts/start_pp_server.sh:75-86` forwards SIGTERM.
- Commits `81078108a`, `34a3b34c8`; PR #66.
- Tests: `ClientFactoryAtomicSaveTest#failingPersisterLeavesOriginalFileByteIdentical`, `#successfulSaveReplacesContentAndKeepsPreviousVersion`; `PortfolioFileServiceSaveSafetyTest#concurrentSavesOfSameFileLeaveValidFileAndNoTempFiles`, `#saveFileWaitsForRunningSaveOfSameFile`.

**Is stable still affected?** No. It is on `main` (merge `7d6621e6a`).

**Effect on the real portfolio.** No number changes. Not measured.

## 2. Save race (`findFileById` walks the folder before the save lock)

**What was wrong.** `saveFile` first calls `findFileById`, which walks the whole portfolio folder (`Files.walk`). That walk runs before the save lock is taken. While another save was replacing its temp file and `.previous`, the walk hit a vanished entry and threw, so the save failed although nothing was wrong with the data.

**Example.**
- Before: save A is moving `.<name>.x.tmp`. Save B walks the folder, sees the temp file, it vanishes, `NoSuchFileException`: B fails.
- After: the walk skips entries that vanish or cannot be read and goes on. It still fails if the portfolio folder itself is unreadable.

**Why this is right.** No upstream rule (upstream has no API server). It follows from the fork's own atomic saves (item 1): the folder changes under the scan by design. The decision date is not recorded: **not verified**.

**Where.**
- `api/service/PortfolioFileService.java:1143` (`findFileById` call) before `:1147` (`withFileLock`); the tolerant walk is `walkPortfolioDirectory` at `:1018`; used at `:561` and `:1061`.
- Commits `a6b336db4`, `d6efacf78`; PR #82 (INT-407).
- Test: `PortfolioFileServiceSaveSafetyTest#scanSkipsEntriesThatCannotBeReadInsteadOfFailing`; `#listingIgnoresTemporaryAndPreviousFiles`.

**Is stable still affected?** No. It is on `main` (merge `e239147e9`). `main:` same lines.

**Effect on the real portfolio.** No number. Not measured.

---

# Canary only

## 3. Short buy-back booked as realized in FIFO (`CapitalGainsCalculation`)

**What was wrong.** You sell shares you do not own (a short). The fork books the sale proceeds as realized gain at once. When you buy them back, stable adds the buy-back as a normal lot. So the cost of closing the short is never taken off the realized gain.

**Example** (`CapitalGainsCalculationShortCoverTest#fullyCoveredShort`): sell 100 @ 100 = 10,000; buy back 100 @ 80 = 8,000.
- Before (stable): realized 10,000, unrealized 0 (the lot is valued at 80). The real gain is 2,000.
- After (canary): realized 2,000, unrealized 0.

**Why this is right.** Upstream has no rule for a sale larger than the holding. This is the owner's short-selling model (PRD, fork-only feature): proceeds are realized at the sale, and the cover is booked against them. Decision date of the cover booking: **not verified** (the log has "DECISIONS 2026-12-16" for the per-portfolio part, quoted in `UPSTREAM-SYNC-NOTES.md`).

**Where.**
- Canary `core/snapshot/security/CapitalGainsCalculation.java:177-200` (BUY covers open shorts first), `:295-307` (sale larger than inventory opens a short).
- `main:core/snapshot/security/CapitalGainsCalculation.java:97-101` (BUY is a lot), `:165-175` (short sale).
- Commits `b30d43621`, `796239f06`; PR #72 (INT-393).
- Tests: `CapitalGainsCalculationShortCoverTest` (7 tests: `#fullyCoveredShort`, `#partlyCoveredShort` 6,800/0, `#coverLargerThanShortFlipsToLong`, …).

**Is stable still affected?** Yes: `main:CapitalGainsCalculation.java:97-101`.

**Effect on the real portfolio.** −9,115 realized (canary vs stable), all from 4 SPXW puts bought back: June −165; November −1,240, −1,640, −6,070 (Epic log). The November gap is fully explained by your stop-loss buy-backs.

## 4. Moving average books a buy-back as realized (G-C4)

**What was wrong.** Same as item 3, in the moving-average method (`useFifo=false`): the buy-back became a lot, and the realized gain of the short kept the whole proceeds.

**Example** (`corner-cases.json` G-C4): sell 1 @ 1,200; buy back 1 @ 1,000.
- Before: realized 1,200 (the 1,000 stayed in the cost).
- After: realized 200, unrealized 0.

**Why this is right.** Owner's decision, **2026-12-17**: the moving average books the cover like FIFO. Upstream books a moving-average cover as a lot, so upstream is not the oracle here.

**Where.**
- Canary `core/snapshot/security/CapitalGainsCalculationMovingAverage.java:81-98` (BUY covers open shorts), `:45` (open shorts per portfolio).
- `main:CapitalGainsCalculationMovingAverage.java:59-63`.
- Commits `ef90311a4`, `480ac94e8`; PR #83 (INT-409).
- Tests: `tests/MovingAverageShortCoverTest#closedShort` (sell 10 @ 50, buy 10 @ 40: realized 500 → 100), `#partlyCoveredShort`; `ForkApiPerformanceParityTest` case C (moving average 917.97 → 817.16 EUR = FIFO).

**Is stable still affected?** Yes: `main:CapitalGainsCalculationMovingAverage.java:59-63`.

**Effect on the real portfolio.** Not measured for the moving average (the −9,115 above is FIFO).

## 5. `/securities`: a covered short has unrealized 0 (G-C1)

**What was wrong.** `/securities` computed unrealized as market value minus the FIFO cost. After a short, the buy-back counts as a cost lot while the market value is 0 (nothing is held), so a closed short showed a loss.

**Example** (`ShortGapsOutsideDailyTest#coveredShortWithFeeOnCoverHasNoUnrealizedGain`): sell 10 @ 50, buy 10 @ 40 + fee 1.
- Before: `unrealizedGainsAllTime` = −401.
- After: 0. With a partial cover (`corner-cases.json` G-C1: sell 10 @ 50, buy 15 @ 40 + fee 3, price 45) it is 24 (before −378).

**Why this is right.** Owner's short-selling model: a covered short has unrealized 0 (item 3). Upstream's getter (`LazySecurityPerformanceRecord#getCapitalGainsOnHoldings`, `:255`) has no short handling. Open lots keep their buy fees in the cost, like upstream.

**Where.**
- Canary `api/controller/SecurityController.java:651`, `:666`, `:679`; `core/snapshot/security/LazySecurityPerformanceRecord.java:267` `getUnrealizedGainsOnHoldingsFifo`.
- `main:api/controller/SecurityController.java:625`, `:640`, `:653` (`getCapitalGainsOnHoldings`); `main:core/snapshot/security/CostCalculation.java:94,110` (BUY/SELL, no short branch).
- Commits `7c3365a94`, `5ef8f5eb5`; PR #77 (INT-403).
- Tests: `ShortGapsOutsideDailyTest#coveredShortHasNoUnrealizedGain`, `#partlyCoveredShortKeepsUnrealizedOnOpenPart`, `#partlyCoveredShortWithFeeOnCoverBuy`.

**Is stable still affected?** Yes: `main:SecurityController.java:625,640,653`. I did not run stable on this case; the claim is from reading its code (**not verified** by a run).

**Effect on the real portfolio.** Not measured.

## 6. Moving average: a sale larger than the holding (G-C5), and the oversell rule per portfolio (G-C8)

**What was wrong.**
- G-C5: a sale larger than the holding booked the whole proceeds as realized and dropped the cost of the shares you did hold.
- G-C8: the "holding" was summed over all portfolios, so a short sale in portfolio A relieved the cost of shares in portfolio B.

**Example.**
- G-C5 (`ShortGapsOutsideDailyTest#movingAverageSaleLargerThanHolding`): buy 5 @ 100, sell 10 @ 120. Before: realized 1,200. After: 700 (5 × 120 − 500 = 100, plus 5 × 120 = 600 short gain), same as FIFO.
- G-C8 (`MovingAverageShortCoverTest#shortSaleInOnePortfolioDoesNotRelieveCostOfAnother`): B holds 10 @ 100; A sells 4 @ 120. Before: realized 80, B's cost 600, unrealized 500. After: realized 480, B's cost 1,000, unrealized 100 (= FIFO).

**Why this is right.** Upstream drops the cost and books no gain for the oversold part, so upstream is not the oracle. The fork follows its own FIFO rule (items 3 and 5). Decision dates: G-C5 **not verified**; G-C8 follows the G-C4/G-C5 rule (2026-12-17 for G-C4). The average cost stays pooled across portfolios, like upstream; only the share limit is per portfolio.

**Where.**
- Canary `CapitalGainsCalculationMovingAverage.java:109-181` (SELL: relieve held cost first, excess is a short; `:113` remaining, `:181` open short).
- `main:CapitalGainsCalculationMovingAverage.java:65-72` (`remaining < 0` drops the cost and books the full proceeds).
- Commits `7c3365a94` (PR #77, INT-403) for G-C5; `2ae5ca5be`, `1b434ce97` (PR #84, INT-411) for G-C8.
- Tests as above, plus `#longOnlyAcrossPortfoliosKeepsPooledAverageCost`, `#transferMovesTheSharesForTheLimit`.

**Is stable still affected?** Yes: `main:CapitalGainsCalculationMovingAverage.java:65-72` (pooled holding, no oversell rule).

**Effect on the real portfolio.** Not measured.

## 7. Base-currency (USD) conversion of foreign-currency holdings (#75)

**What was wrong.** On the canary, `/securities` served `totalHoldingValueBaseCurrency` straight from the cached record, which is in the security currency (the Lazy port, `enforceBaseCurrency=false`). For a USD stock in a EUR client the "base" value was the USD amount. (The daily series part of #75 is item 10.)

**Example** (`SecurityControllerBaseCurrencyTest`): USD 1,000 in a EUR client. Rate 1.1813 on 2015-01-09, 1.1588 on 2015-01-16.
- Before: base value 1,000.
- After: 846.53 on 2015-01-09 and 862.96 on 2015-01-16. The security-currency value stays 1,000.

**Why this is right.** Upstream's client valuation converts each position into the base currency at the valuation date (`SecurityPerformanceSnapshotBuilder.java:171` `converterFor`; `ClientSnapshot` totals). The fork's cached record is in the security currency, so the controller converts it at the valuation date.

**Where.**
- Canary `api/controller/SecurityController.java:580-590` `setHoldingValues`.
- Commit `20c4fb4d5`; PR #75 (INT-398).
- Test: `uitests/controller/SecurityControllerBaseCurrencyTest#baseCurrencyValueIsConvertedAtTheValuationDate`; `CrossCheckScenariosTest#usdSecurityInEurClient`.

**Is stable still affected?** No for `/securities`. Stable uses the old eager `SecurityPerformanceRecord`, which is in the base currency (`main:SecurityController.java:607-613`). The notes in `UPSTREAM-SYNC-NOTES.md` say stable has "the same two bugs"; from the code only the daily part (item 10) applies to stable. I did not run stable: **not verified** by a run.

**Effect on the real portfolio.** Not measured (it never reached stable).

## 8. Daily calculation: trade exchange rate, shares held, no future dates (#71)

`DailyCapitalGainsCalculation` is the fork's own FIFO. It feeds the capital-gains chart series and `accumulatedPerformance`. Three upstream fixes were applied to it.

**What was wrong.**
- (a) It converted trades with the day rate instead of the rate on the transaction.
- (b) It valued the FIFO inventory, not the shares held (a buy that covers a short added a lot that is not held).
- (c) It recorded gains for days after today.

**Example** (`DailyCapitalGainsCalculationUpstreamFixesTest`).
- (a) `#forexGainsUseTheExchangeRateOfTheTrades`: USD stock bought from a EUR account, half sold at rate 0.9. Realized currency gain: before EUR 7.79, after EUR 50. Unrealized: before 15.71, after 31.48.
- (b) `#onlyTheSharesHeldAreValuedAfterAShortSale`: sold 5 short @ 30, bought 8 @ 30, price 35. Before: unrealized +40 (8 × 35 − 240), realized +150. After: realized 0, unrealized +15 (3 × 35 − 90).
- (c) `#noGainsAreDatedInTheFuture`: an interval ending in the future gets no entries after today.

**Why this is right.** Upstream: `2566fd355` (FIFO uses the transaction's rate: `CapitalGainsCalculation.java:150-162`, `getGrossValue(converter)`); `92ee2d431` (shares held from `SharesHeldCalculation`); `32f7cd872`/`71404a8f0`/`ca88b8da1` (`Interval#capEnd`: `LazySecurityPerformanceSnapshot.java:31`, `ClientPerformanceSnapshot.java:196`).

**Where.**
- Canary `core/snapshot/security/DailyCapitalGainsCalculation.java:355-369` (rate on the transaction), `:91,:111` (shares held per portfolio), `:64` (`capEnd`).
- `main:DailyCapitalGainsCalculation.java:224` (day rate), `:329` (FIFO queue sum); `main:ClientIndex.java` has no `capEnd` (canary `ClientIndex.java:37`).
- Commits `673fa4401`, `5f0640a6e`; PR #71 (INT-390).
- Tests: the three above.

**Is stable still affected?** Yes: `main:DailyCapitalGainsCalculation.java:224,:329`.

**Effect on the real portfolio.** Not measured per fix. The Epic log also reports daily forex matching on the canary. The since-inception −130.39 and L1Y0 widget −17.26 gaps are not credited to these fixes: their cause is unproven (`UPSTREAM-SYNC-NOTES.md:132`; the working hypothesis is price timing during the Cross-check run, not a calculation fix).

## 9. Daily calculation: short covers

**What was wrong.** Same cover problem as item 3, in the daily series: the buy-back became a lot valued at the quote, and the proceeds stayed realized. A closed short option showed profit after it was closed.

**Example.**
- `DailyCapitalGainsCalculationTest#testBasicShortSelling`: sell short 10,000, buy back 8,000. Realized 10,000 → 2,000; unrealized 0.
- `#closedShortOptionIsNotValuedAfterTheClose`: option sold for 500, closed for 100, quote 3 afterwards. Before: trade shows +700 (realized 500 + unrealized 200). After: realized 400, unrealized 0.
- Parity golden (`ForkApiPerformanceParityTest`): realized EUR 911.81 → 639.98, unrealized 117.97 → 131.74.

**Why this is right.** The owner's short-selling model (items 3 and 5), plus upstream's rule that only the shares held are valued (`92ee2d431`).

**Where.**
- Canary `DailyCapitalGainsCalculation.java:437-449` (cover booked against realized), `:100` (open shorts per portfolio).
- `main:DailyCapitalGainsCalculation.java:224-231` (every BUY is a FIFO lot).
- Commit `5f0640a6e`; PR #71.
- Tests above, and `DailyCapitalGainsCalculationTest#testShortSellingWithPriceIncrease` (realized −3,000), `#testPartialShortSelling`.

**Is stable still affected?** Yes: `main:DailyCapitalGainsCalculation.java:231`.

**Effect on the real portfolio.** The same −9,115 as item 3 (one amount seen through two code paths, not added twice): short-cover attribution matches in every period (Epic log).

## 10. Daily calculation: each day at that day's rate, and daily forex with upstream's formula

**What was wrong.**
- Each day's holdings were valued at the exchange rate of the interval end, not of that day.
- The daily forex gain converted the cost basis directly at the day's rate. Upstream multiplies it by the rate implied by the day's converted holding value and rounds HALF_DOWN. The difference was a few cents a day.

**Example.**
- Rate (`DailyCapitalGainsCalculationUpstreamFixesTest#unrealizedGainsUseTheExchangeRateOfEachDay`): USD 1,000 stock bought for EUR 830.33; rate 1.1813 on 2015-01-09. Unrealized on that day: before EUR 32.63 (valued at the later rate 1.1588), after EUR 16.20.
- Formula (`#dailyForexGainsUseTheRateOfEachDayLikeUpstream`): before, 0.02 to 0.06 off on 36 days of the real portfolio; after, within 0.01 every day.

**Why this is right.** Upstream's `CapitalGainsCalculation#finish` values each portfolio's position at the day's rate and converts the sum. The daily difference of two upstream totals is the reference.

**Where.**
- Canary `DailyCapitalGainsCalculation.java:585` (day rate), `:600-620` (formula, HALF_DOWN at `:620`).
- `main:DailyCapitalGainsCalculation.java:335` (interval-end rate), `:351` (direct conversion).
- Commits `20c4fb4d5` (PR #75, INT-398) and `8f9038a83` (PR #86, INT-421).
- Tests: the two above.

**Is stable still affected?** Yes: `main:DailyCapitalGainsCalculation.java:335,:351`.

**Effect on the real portfolio.** Cross-check after the fix: 12,606 values, 0 mismatches; daily forex matches (Epic log). Amount not measured separately.

## 11. Daily calculation: first day counted twice (G-C7)

**What was wrong.** The start snapshot already contains the transactions dated on the start day, and the loop processed them again. A trade on the interval start day counted double.

**Example** (`corner-cases.json` G-C7): YTD = (2024-12-31, 2025-01-02]. Buy 10 @ 100 on 2024-12-31; price 110 on 2025-01-02.
- Before: 20 shares, 2 lots: unrealized 200.
- After: 10 shares: unrealized 100.

**Why this is right.** Upstream's intervals are start-exclusive: `core/util/Interval.java:66-68` `contains` is `isAfter(start) && !isAfter(end)`.

**Where.**
- Canary `DailyCapitalGainsCalculation.java:200-212` (filtered with `Interval#contains`).
- `main:DailyCapitalGainsCalculation.java:139` (`!isBefore(start)`).
- Commit `4fd1154dc`; PR #78 (INT-402).
- Test: `DailyCapitalGainsCalculationCornerCasesTest#transactionOnTheIntervalStartIsCountedOnce`.

**Is stable still affected?** Yes: `main:DailyCapitalGainsCalculation.java:139`. It hits YTD with a Dec 31 trade, "1Y" with a trade exactly a year ago, and custom periods.

**Effect on the real portfolio.** Not measured.

## 12. Daily calculation: FIFO per portfolio (G-C2)

**What was wrong.** One FIFO queue per security across all portfolios, so a sale in portfolio B could consume a lot bought in portfolio A.

**Example** (`corner-cases.json` G-C2): A buys 10 @ 100, B buys 10 @ 200; B sells 10 @ 250.
- Before: realized 1,500 (A's lot), unrealized 600.
- After: realized 500 (B's lot), unrealized 1,600. The total (2,100) is the same.

**Why this is right.** Upstream matches FIFO lots per portfolio (the owner of the transaction): `CapitalGainsCalculation.java:125-133,:183`; test `Issue1498FifoCrossPortfolioTest`.

**Where.**
- Canary `DailyCapitalGainsCalculation.java:83` (lots carry their portfolio), `:389-410` (lots move on a transfer), `:91,:100` (per-portfolio shares and shorts).
- `main:DailyCapitalGainsCalculation.java:59,:213,:256` (single `fifoQueue` per security).
- Commit `4fd1154dc`; PR #78.
- Test: `DailyCapitalGainsCalculationCornerCasesTest#salesConsumeTheLotsOfTheirOwnPortfolio`.

**Is stable still affected?** Yes: `main:DailyCapitalGainsCalculation.java:59`. Only the realized/unrealized split moves.

**Effect on the real portfolio.** Not measured.

## 13. Daily calculation: same-day ordering (G-C3)

**What was wrong.** Transactions of one day were ordered by timestamp only. Upstream orders by time if both have one, otherwise by kind (inbound, transfers, outbound). The order decides what counts as a short and what as a long.

**Example** (`corner-cases.json` G-C3): 5 @ 100 held; on 2025-02-03 buy 10 @ 110 (10:00:00) and sell 10 @ 120 (10:00:05). Right answer: realized 150, unrealized 75. Before: not verified; the docs only say the totals agree and the split can differ in the rare case of a sale larger than the older lots.

**Why this is right.** Upstream sorts with `CalculationLineItemComparator`: `SecurityPerformanceSnapshotBuilder.java:58`. (The `updatedAt` sort in the original gap text was not what upstream's calculation uses.)

**Where.**
- Canary `DailyCapitalGainsCalculation.java:228` (comparator), `:248` (sort).
- `main:DailyCapitalGainsCalculation.java:141` (sort by `getDateTime()`).
- Commit `4fd1154dc`; PR #78.
- Test: `DailyCapitalGainsCalculationCornerCasesTest#sameDayTransactionsAreProcessedInUpstreamsOrder`.

**Is stable still affected?** Yes (`main:DailyCapitalGainsCalculation.java:141`), low severity.

**Effect on the real portfolio.** Not measured.

## 14. Upstream's calculation fixes applied to the fork's own FIFO, IRR and valuation code

The fork has calculation code next to upstream's. After the upstream fixes of PR #70, each was checked against every fork copy (table in `UPSTREAM-SYNC-NOTES.md`, "Batch 2, step 2b"). What was **changed** in fork code:

| Upstream fix | Fork code changed | Items |
|---|---|---|
| `2566fd355` FIFO uses the transaction rate | `DailyCapitalGainsCalculation` (`:355-369`) | 8a |
| `29734ee58` trades use the transaction rate | `OptionsController#toBaseCurrency` (`api/controller/OptionsController.java:400`, used at `:207,:215,:218`) | below |
| `92ee2d431` / `3d46df9cc` shares held | `DailyCapitalGainsCalculation` (`:91,:111,:437`) | 8b, 9 |
| `32f7cd872` / `ca88b8da1` / `71404a8f0` capEnd | `DailyCapitalGainsCalculation` (`:64`) | 8c |
| `3d46df9cc` cost per share of shorts | `LazySecurityPerformanceRecord#getCostPerSharesHeld` (`:307-326`), `getTotalRateOfReturnDiv` (`:366-371`) | 23 |

Checked and **no change needed** (the fork delegates to the fixed core code, or has no such logic):
- `2566fd355`: `CapitalGainsCalculation` short patch (already fixed in the cherry-pick), `ClientPerformanceSnapshot` forex split, `PortfolioController` `/performanceCalculation`, `PerformanceCalculationWidgetData`, `SecurityController`.
- `29734ee58`: `EarningController`, `AccountsController` (account transactions: upstream also converts at the day rate), `Trade`.
- `92ee2d431`: `SecurityController`, the cache warm-up, `SecurityAccountsController`, `TaxonomiesController`, rebalancing and taxonomy chart widgets.
- `feab3b86b` (dividend return across currencies) and `b4d94ce2c` (reverse-split rounding): not applicable, the fork has no such logic.
- `9f74f8065` (transfers internal in the IRR): `WidgetDataFactory` and `PortfolioController` delegate to `ClientIRRYield`.
- capEnd: `ClientIndex` additions, `PerformanceIndex` getters, `PortfolioController`, cache, the chart and calculation widgets. `/values` is not capped on purpose (it would change the series length).

**Example for the Options change** (`OptionsControllerCurrencyTest#usesTheExchangeRateOfTheTransaction`): it only differs when the option is in the base currency and the account is not, and the transaction has a gross-value unit with its own rate. Then the unit's rate is used instead of the day rate. The usual IBKR case (USD option, USD account) is unchanged.

**Why this is right.** The upstream commits above are the rule. Owner's request, 2026-12-15 (PRD R10.2b).

**Where.**
- Commits `673fa4401`, `5f0640a6e`; PR #71 (INT-390). Cherry-picks: PR #70.
- Tests: `DailyCapitalGainsCalculationUpstreamFixesTest` (8 tests), `OptionsControllerCurrencyTest` (3 tests: `#usesTheExchangeRateOfTheTransaction`, `#usesTheRateOfTheDayWithoutAnExchangeRateOnTheTransaction`, `#foreignOptionFromForeignAccountUsesTheRateOfTheDay`).

**Is stable still affected?** Yes for the Daily and Options rows: `main:DailyCapitalGainsCalculation.java:224`, `main:OptionsController.java:201,:209,:213` (`converter.at(tx.getDateTime())`).

**Effect on the real portfolio.** Not measured for Options.

## 15. Cache not rebuilt on a date change (G-C6)

**What was wrong.** The snapshot cache fixes its periods ("today", YTD, daily) when it is built. Nothing rebuilt it when the date changed.

**Example.** Built on Dec 31. On Jan 1, YTD is still last year's and "daily" is stale. Expected on 2025-01-02: `unrealizedGainsYTD` = 100.0 (10 × (110 − 100)) (`corner-cases.json` G-C6; clock dependent, no static file proves it).

**Why this is right.** Upstream has no such cache. Rule: periods end "today" (`Interval#capEnd`, items 8c). The fix rebuilds on the first request of a new day; other requests meanwhile get the previous bundle and do not wait.

**Where.**
- Canary `api/service/SecurityPerformanceSnapshotCacheService.java:223-250` (`ensureUpToDate` with `today`), `:64,:79-81` (injectable `Clock`).
- `main:SecurityPerformanceSnapshotCacheService.java:329` (`LocalDate.now()` at build), `:192` (no date check).
- Commits `605cb160d`, `1b4f55379`; PR #80 (INT-404).
- Test: `SecurityPerformanceSnapshotCacheServiceTest#testBundleIsRebuiltWhenTheDateChanges`.

**Is stable still affected?** Yes: `main:SecurityPerformanceSnapshotCacheService.java:329`. Not backported, by the owner's decision (date: **not verified**; the gap list says "by user decision").

**Effect on the real portfolio.** Not measured. A restart or a price update that rebuilds the cache hides it.

## 16. Off-by-one day windows (G-F3)

**What was wrong.** Intervals are start-exclusive, so "the last N days" must start N days back. `days=1` gave `(today, today]`, which is empty, and `days=3` covered two days. The cache's "daily" window `(today−2, today]` spanned two days.

**Example.**
- Before: `/topMovers?days=1` returns no movers (`corner-cases.json` G-F3: expected after the fix, S as gainer +10.0% for 100 → 110 on a backend with clock 2025-01-03).
- After: window `(today−days, today]`; "daily" = `(yesterday, today]`.
- INT-438 (canary): the per-security "daily" change (`dailyPriceChange`, `unrealizedGainsDaily`, `unrealizedGainsDailySecurityCurrency`) on a weekend or holiday is the last trading day's move (P, T], not 0. On Saturday 2026-12-19 a feed stamped VUSA's Friday close with that Saturday: that showed −2.08% with no trading; it now shows Friday's move once. Crypto (weekend history in the last 4 weeks), securities whose last quote is over 5 days old, and securities without transactions keep `(yesterday, today]`. On a Friday holiday a Saturday stamp equal to Thursday's close gives Thursday's move. Portfolio-level D1 is unchanged (0 on weekends).

**Why this is right.** Upstream's `Interval#contains` is start-exclusive (`Interval.java:66-68`), so N days back means `minusDays(N)`.

**Where.**
- Canary `api/controller/PortfolioController.java:874-876` (`topMoversInterval`), `:918`; `SecurityPerformanceSnapshotCacheService.java:382-385` `dailyInterval`.
- `main:PortfolioController.java:908-909` (`minusDays(days - 1L)`); `main:SecurityPerformanceSnapshotCacheService.java:335`.
- Commit `605cb160d`; PR #80.
- Tests: `DateWindowsTest#testTopMoversWindowCoversTheRequestedDays`; `SecurityPerformanceSnapshotCacheServiceTest#testDailyWindowIsOneDay`, and for INT-438 `SecurityPerformanceSnapshotCacheServiceTest#testDaily*` (`dailyInterval(Security, LocalDate)`).

**Is stable still affected?** Yes: `main:PortfolioController.java:908`. Note: `/topMovers` `startDate` is now the exclusive start (the day before the window), an API change.

**Effect on the real portfolio.** Not measured.

## 17. DCA date capped at today (G-F9)

**What was wrong.** `/taxonomies/{id}/dca?date=` accepted a future date, valued future-dated purchases at the latest price and echoed the future date.

**Example** (`corner-cases.json` G-F9): the only purchase is 10 shares dated 2099-01-01, price 100; `date=2099-12-31`.
- Before: `actualValue` 1,000.
- After: 0 (the date is capped at today, so the shares are not held yet).

**Why this is right.** Upstream: no valuation is dated in the future (`71404a8f0`, `ca88b8da1`; `ClientPerformanceSnapshot.java:196`, `LazySecurityPerformanceSnapshot.java:31`).

**Where.**
- Canary `api/controller/TaxonomiesController.java:585-588` `capDate`, `:650`.
- `main:TaxonomiesController.java:640-656` (no cap).
- Commit `605cb160d`; PR #80.
- Test: `DateWindowsTest#testDcaDateIsCappedAtToday`.

**Is stable still affected?** Yes: `main:TaxonomiesController.java:640`.

**Effect on the real portfolio.** Not measured.

## 18. Performance Calculation widget picks lines by type (G-F1)

**What was wrong.** The fork added the line `FOREX_CAPITAL_GAINS` (position 2). The API's "Relevant" and "Reduced" layouts still picked lines by position, so "Relevant" dropped the currency gains and "Reduced" folded the realized gains into "Other Movements".

**Example** (`PerformanceCalculationWidgetCategoriesTest`; lines 10, 20, 30, 40, −5, −3, +7):
- "Relevant" total: before 92, after 99.
- "Reduced" other movements: before 69, after 39 (realized gains 30 are their own line).

**Why this is right.** The widget should show each category once, as its name says; upstream's desktop widget has the same layout over the same categories. Owner's decision: none recorded; the desktop widget was not changed (**not verified** whether upstream's widget has the same issue).

**Where.**
- Canary `api/data/PerformanceCalculationWidgetData.java:185-192` (the type lists), `:194-220` (`byTypes`, used by both layouts).
- `main:PerformanceCalculationWidgetData.java:201-211` (`subList(showFirstXItems, count - showLastXItems)`), `:250-251` (`subList(1, 7)`).
- Commit `a4a5dc4dd`; PR #81 (INT-406).
- Test: `uitests/data/PerformanceCalculationWidgetCategoriesTest#relevantTotalIncludesTheCurrencyGains`, `#reducedOtherMovementsDoNotContainTheRealizedGains`.

**Is stable still affected?** Yes: `main:PerformanceCalculationWidgetData.java:201-211,:250-251`. Stable has `FOREX_CAPITAL_GAINS` too (`main:ClientPerformanceSnapshot.java:163`).

**Effect on the real portfolio.** Not measured.

## 19. Interest charges subtracted from earnings (G-F2)

**What was wrong.** `/earnings` added `INTEREST_CHARGE` amounts to the totals instead of subtracting them.

**Example** (`ApiNumberGapsTest#interestChargeReducesTheEarningsTotal`): interest 100, interest charge 30.
- Before: total 130.
- After: total 70.

**Why this is right.** Upstream's earnings (`ClientPerformanceSnapshot`, EARNINGS) count interest charges as negative. The row `INTEREST_CHARGE` stays in the list; only the totals are signed.

**Where.**
- Canary `api/controller/EarningController.java:190-192`, `:292-299` `netTotal`/`earningsSign`.
- `main:EarningController.java:190-194` (plain sums).
- Commit `a4a5dc4dd`; PR #81 (INT-406).
- Test: `ApiNumberGapsTest#interestChargeReducesTheEarningsTotal`.

**Is stable still affected?** Yes: `main:EarningController.java:190`.

**Effect on the real portfolio.** −447 (from the owner's brief; the export is not in this repo: **not verified**). What exactly −447 measures (canary minus stable on the earnings total, or the charge amount) is not stated in the brief.

## 20. Cents kept (G-F4)

**What was wrong.** Money fields were divided by `Values.Money.factor()` (whole units, integer division), so cents were dropped and rounded toward zero.

**Example** (`ApiNumberGapsTest#moneyDoublesKeepTheCents`, `#securityMoneyFieldsKeepTheCents`):
- 12.99 was served as 12.0, now 12.99.
- −0.75 was served as 0.0, now −0.75.
- 846.53 EUR was served as 846, 1000.00 USD as 1000.

**Why this is right.** Upstream keeps amounts in cents (`Values.Money`); the API should serve the real amount. Owner's decision: none recorded. The `SecurityDto` money fields are now `Double`; pp-web types them as `number`.

**Where.**
- Canary `api/controller/PortfolioController.java:656,:1008` and `SecurityController.java:588-589,:647-669` use `Values.Money.divider()`.
- `main:PortfolioController.java:656,:998` and `main:SecurityController.java:609-643` use `Values.Money.factor()`.
- Commit `a4a5dc4dd`; PR #81.
- Tests as above.

**Is stable still affected?** Yes: `main:PortfolioController.java:656,:998`; `main:SecurityController.java:609`. Some DTO fields are documented as whole units; those are still served as whole units.

**Effect on the real portfolio.** Up to one currency unit per field. Not measured on the real data.

## 21. Account value series currency label (G-F5)

**What was wrong.** `/accounts/{id}/values` returned values converted to the base currency, but the response labelled them with the account's currency.

**Example** (`ApiNumberGapsTest#accountValuesAreInTheBaseCurrency`): a 1,000 USD account in a EUR client; on 2015-01-09 the rate is 1.1813, so the value is 846.53 (the test asserts this). The 800 @ 1.25 figure is the hand example in `corner-cases.json` G-F5.
- Before: value 846.53 labelled "USD".
- After: 846.53, with `valueCurrencyCode` = EUR next to the account's `currencyCode` = USD.

**Why this is right.** The values come from `AccountSnapshot#getFunds()`, which converts to the client's base currency, as upstream's `ClientSnapshot` does. pp-web's interest projection divides base-currency interest by these values, so the value stayed in the base currency and the label was fixed.

**Where.**
- Canary `api/controller/AccountsController.java:242` (`valueCurrencyCode`), `:617-626`.
- `main:AccountsController.java:228` (no label field).
- Commits `a4a5dc4dd`, `b46e32946`; PR #81.
- Test: `ApiNumberGapsTest#accountValuesAreInTheBaseCurrency`.

**Is stable still affected?** Yes: `main:AccountsController.java:228-244`.

**Effect on the real portfolio.** Label only; not measured.

## 22. Forex no longer double-counted in the % split (G-F10)

**What was wrong.** In `accumulatedPerformance`, the unrealized % included the currency part, and the forex % added it again. The parts then summed to more than the total.

**Example** (`ClientIndexForexSplitTest#accumulatedCapitalGainsDoNotContainTheForexPart`; `corner-cases.json` G-F10): cost 800 EUR, value 1,000 EUR; all of it is currency.
- Before: unrealized 25% + forex 25%.
- After: unrealized 0% + forex 25%.

**Why this is right.** Upstream has only the total TTWROR and no split, so there is no upstream rule. The `/performanceCalculation` `CAPITAL_GAINS` money line already excludes the currency part. Owner's decision (2026-12-19): **the parts must add up exactly to the total** (INT-439, below).

**Where.**
- Canary `core/snapshot/ClientIndex.java:112-140` `calculateAccumulatedSplit` (unrealized and realized minus their forex part).
- `main:ClientIndex.java:124-135` (unrealized, forex included), `:151-157` (forex).
- Commits `a4a5dc4dd` (PR #81, INT-406), `3a944f428` (PR #88, INT-426).
- Tests: `ClientIndexForexSplitTest`, `ClientIndexAccumulatedSplitTest`.

**Is stable still affected?** Yes: `main:ClientIndex.java:124-157`.

**Effect on the real portfolio (corrected by INT-430).** 2025 unrealized: 6.64% (0.066436) on stable → 5.63% (0.056266) on canary, **−1.017 pp**. G-F10 alone does **not** carry all of it. Earlier text said "every money amount equal"; that is true for the totals but not for the *daily* money the % is built from. Two causes, with the 2025 numbers (stable 6.644, canary 5.627, and the Cross-check's recompute 9.992):

| Step | Value | Change | Cause |
|---|---|---|---|
| stable serves (main's % rule on main's daily money) | 6.644% | | |
| main's % rule on the canary's daily money (the Cross-check row) | 9.992% | **+3.348 pp** | (b) daily forex fixes (#71, INT-398, INT-421) |
| canary serves (currency part subtracted) | 5.627% | **−4.365 pp** | (a) G-F10, the currency part counted twice |
| total | | **−1.017 pp** | (a) + (b) |

The split is path dependent (the order stable → recompute → canary is the one the data allows, because the canary cannot run main's daily calculation). The currency part removed in (a), 4.365 pp, is close to the 2025 forex % of 4.15%.

Why (b): the Cross-check recompute applies main's % rule to the **canary's** daily arrays. Stable's `ClientIndex` runs main's own `DailyCapitalGainsCalculation`, which values every day's holding at the exchange rate of the **interval end** (`main:DailyCapitalGainsCalculation.java:335`, `converter.convert(interval.getEnd(), ...)`). For a position held at the interval start, its daily unrealized money therefore has the whole currency move on the first day (index 0, which the % loop skips) and none after. The canary values each day at that day's rate (`DailyCapitalGainsCalculation.java:585`, `currentDate`), so its daily unrealized carries the currency part day by day, and (a) then removes it. Test: `ClientIndexUnrealizedSplitCausesTest` (a faithful copy of main's formulas on a moving-rate scenario: stable 0%, main's rule on canary money above 3%, canary 0%).
- Open: the realized % moves too (multi-year realized −1.41 pp seen); it is fully explained by G-F10 plus short covers (Deep compare 2026-12-19 13:30), so only unrealized needed this correction.

### 22b. The parts add up exactly to the total (INT-439, canary only)

**What was wrong.** Even without the double count, the parts did not add up to the total, for two reasons: fees and taxes lower the total but no part carried them, and each part was chain-linked on its own, so the cross terms of compounding were lost.

**What changed.**
- A fifth part, **fees & taxes** (`accumulatedPerformance.feesAndTaxes`, `feesAndTaxesAnnualized`; new fields, nothing removed or renamed). Per day it is the day's change minus the other four parts: all fees and taxes, plus only rounding and the gap between a trade's recorded exchange rate and the day rate.
- **Forex includes the currency gains on cash** (user decision 2026-12-20): a foreign-currency account's balance gains or loses with the rate each day, and a transfer between currencies gains or loses the difference to the day rate. Before this, those gains sat in fees & taxes.
- **Earnings are gross**: dividends and interest before their fees and taxes, as the Earnings money line. Their fees and taxes are in fees & taxes.
- Every part is **growth weighted**: each day's part % is multiplied by how much the total has grown so far, `part += r(d) × (1 + total so far)`. Then Σ parts = total, exactly, for every period.
- Annualized parts: each part × `totalAnnualized / total` (if the total is 0: × 365 / days). They add up to `totalAnnualized`.
- Total %, annualized total % and every money amount are unchanged.

**Example** (the worked example, USD base, one EUR stock, start 1,000; `ClientIndexAccumulatedPartsSumTest#workedExampleAddsUpTo4430`). Day 1: price +20, currency +10. Day 2 (start 1,030): price +10.30, dividend 6, fee 2. Total 4.430%.

| Part | Before (canary, chain-linked) | After (growth weighted) |
|---|---|---|
| unrealized | 3.020% | 3.030% |
| realized | 0.000% | 0.000% |
| forex | 1.000% | 1.000% |
| earnings | 0.583% | 0.600% |
| fees & taxes | (none) | −0.200% |
| **sum** | **4.603%** | **4.430%** = total |

**Why this is right.** Upstream has no split, so there is no upstream rule. The owner asked for parts that add up (2026-12-19). Growth weighting is the standard way to make additive contributions of a compounded return (each day's contribution is measured in start-of-period money).

**Where.** Canary `core/snapshot/ClientIndex.java` `calculateAccumulatedSplit`; `core/snapshot/PerformanceIndex.java` `growthWeighted`, `splitAnnualizationFactor`, `getFinalAccumulatedFeesAndTaxes[Annualized]Percentage`, `getCashForexGains`, `getFeesAndTaxesMoney`; `ClientIndex#calculateCashForexGains`; API `PerformanceCalculationDto.AccumulatedPerformanceDto`, `PortfolioController`. Cross-check rows `accumulated parts sum = total`, `accumulated annualized parts sum = totalAnnualized` (match when |Σ parts − total| ≤ 1e-9), `accumulated.feesAndTaxes`, `feesAndTaxes money = -(fees + taxes)` (match within 1 unit). Tests: `ClientIndexAccumulatedPartsSumTest`, `CrossCheckScenariosTest`.

**Is stable still affected?** Yes: `main:ClientIndex.java:124-157` chain-links four parts and has no fees & taxes part. On the parity page and in Deep compare every part % differs between stable and canary now (the linking), in addition to G-F10 and the daily forex fixes; the money amounts stay equal.

**Cash currency gains (decided 2026-12-20).** On the USD/TWD portfolio the currency gains on cash count in forex, so "fees & taxes" means fees and taxes. The Cross-check row `feesAndTaxes money = -(fees + taxes)` checks this per period within 1 unit; its note shows the small rest (rounding, trade rates) and the cash currency gains in forex next to the `cashCurrencyGains` money line.

**Example with cash** (`ClientIndexAccumulatedPartsSumTest#cashInForeignCurrencyCountsInForex`): a EUR portfolio holding only 1,000 USD in cash, 2015-01-02 to 2015-01-16, EUR/USD from 1.2043 to 1.1588. Value 830.36 → 862.96 EUR, total 862.96 / 830.36 − 1 = 3.926%; forex 3.926%, every other part 0, fees & taxes 0.

## 23. `avgPricePerShare` is 0 for a closed position (CC-10)

**What was wrong.** For a position with no long shares, `/securities` left out `avgPricePerShare` (it was set only when `sharesHeld > 0`).

**Example** (`ApiNumberGapsTest#closedPositionServesAvgPricePerShareZero`): a closed position.
- Before: field missing.
- After: 0.

**Why this is right.** Upstream: `LazySecurityPerformanceRecord#getCostPerSharesHeld` returns 0 when no long shares are held (upstream behaviour from `3d46df9cc`/`92ee2d431`; the fork's version is at `:307-326`). The API now serves what the record gives.

**Where.**
- Canary `api/controller/SecurityController.java:568-571` `avgPricePerShare`, `:633`; `core/snapshot/security/LazySecurityPerformanceRecord.java:307-326`.
- `main:SecurityController.java:600-603` (only when `sharesHeld > 0`).
- Commit `50553935d`; PR #85 (INT-422). The short-position cost rule is in `27c6ccf68` (PR #70).
- Tests: `ApiNumberGapsTest#closedPositionServesAvgPricePerShareZero`; `tests/ShortPositionCostPerShareTest` (4 tests: `#closedShortHasNoPricePerShare`, …).

**Is stable still affected?** Yes: `main:SecurityController.java:600-603` omits the field. For a short-then-net-long position stable's average price was not checked: **not verified**.

**Effect on the real portfolio.** Not measured (the field is absent vs 0).

## 24. G-F6 negative short valuation: added in #85, reverted in #87

**What was wrong (in #85).** `/securityaccounts` valued an open short as shares × price (negative), as upstream does. The client total still values shorts at 0. So the accounts did not add up to the client total.

**Example.**
- Test scenario (`corner-cases.json` G-F6): +10 shares in A and −10 in B, cash 2,000. Client total 2,000 (the joint portfolio nets to 0 shares). The accounts sum to 3,000 with shorts at 0 (A 1,000 + B 0 + cash 2,000); this documented gap stays.
- Real portfolio under #85, two separate gaps: accounts + cash (4,883,681.53) were **428,365.32 below** the client total (5,312,046.85); and the IBKR securities account alone (`currentValue` 3,043,720.33) was **428,362.00 below** its value under the 0 rule (3,472,082.33).

**Why #85 was added.** To follow upstream: it values shorts negative on every path (`ClientSnapshot.java:123`, `PortfolioSnapshot.java:147-153`, `SecurityPosition.java:97-105`, `ClientSnapshotIterator.java:230`, `ClientPerformanceSnapshot.java:337,:353`, upstream master `237c3b4fe`).

**Why #87 reverted it.** The fork values shorts at 0 on all paths (`PortfolioSnapshot.java:150`, `SecurityPosition.java:99`, `ClientSnapshotIterator.java:230`) because its short-selling model books the proceeds as realized at the sale (`CapitalGainsCalculation.java:295-307`). Valuing shorts negative in the client total would count the proceeds twice. This is a change of the fork's model, not a client-total fix. So the accounts now use the client total's rule, and a counted Cross-check row (`SHORT_VALUED_ZERO`) shows the gap to upstream's rule. Decision: "shorts stay valued at 0 (pending the user's look at the positions)", 2026-12-19.

**Open point.** The Cross-check's "upstream engine" is the fork's own core, so a FINAL_VALUE match (5,312,035.56) does not prove the total equals upstream's. The next step is for the Cross-check to name the IBKR short positions: stale expired or assigned options (add closing transactions in the file, no code), or real open shorts (both stable and canary overstate net worth by about 428k; your decision).

**Where.**
- #85: commits `8ef5c50b9`, `50553935d`. #87: commits `d1cabc5a2`, `571d6839a`; PR #87 (INT-424).
- Canary `api/controller/SecurityAccountsController.java:227,:275-277` (`marketValue` = `snapshot.getValue()`), `core/snapshot/PortfolioSnapshot.java:150`.
- Tests: `ApiNumberGapsTest#securitiesAccountValuesUseTheClientTotalsShortRule`; `AccountsSumCheckTest`.

**Is stable still affected?** No. Stable never had #85. It values shorts at 0 (`main:PortfolioSnapshot.java:150`, `main:SecurityAccountsController.java:227`), the same as the canary now. The 428k is the difference to upstream's rule, and it exists on both.

**Effect on the real portfolio.** 428,365.32 (Deep compare 2026-12-19). Which positions make it up: **not verified**, waiting on the Cross-check run.

---

# Diagnostic: why stable's daily chart sits below its own range (INT-434)

## 25. Daily chart vs range on stable: the split by cause

Not a fix: a Cross-check section (`dailyVsRange`, canary only, no served number changes) that explains the gap between stable's daily-accumulated unrealized (Mobile 'Statement of Assets - Chart', 1Y) and `/performanceCalculation` unrealized (-225,300 on 01-16, -359,558 on 05-08, -25,620 at the end, 2025-12-19..2026-12-19). On the canary the two are equal to the cent.

The gap is the sum of the causes in §8 to §13, which the section separates by switching them from main's behaviour to the canary's, one at a time in this order: (a) each day's exchange rate instead of the interval-end rate (§10, `main:DailyCapitalGainsCalculation.java:335` vs `:585`), (b) the window's first day counted twice (§11, G-C7), (c) FIFO per portfolio and transfers (§12, G-C2), (d) same-day order (§13, G-C3), (e) the rate recorded on a transaction and short covers / shares held (§8, §9). Each row is `expected` when main's rule plus these causes reproduces the canary's range value within 1 unit, otherwise a mismatch.

Example (fixture, 2015-01-13, USD security with a moving rate): main's rule 205.43; (a) -33.38; (b) -36.05; (c) +85.96; (d) -9.73; (e1) +31.36; (e2) 0.00; = 243.59 = the canary's range, residual 0.00. The contributions have different signs, so they partly cancel; the order they are applied in changes each one's size, not the total.

**Where.** `api/crosscheck/MainRuleDaily.java` (the faithful copy of main's rule with a switch per cause), `api/crosscheck/CrossCheckService.java` (`dailyVsRange`), `uitests/.../DailyVsRangeCausesTest`.

INT-437: the section also runs for YTD (Dec 31 of last year to today), for realized, unrealized and total, with rows prefixed `YTD `; a residual above 1 unit shows as a mismatch.

**Is stable still affected?** Yes, this is how stable behaves; the canary is not affected.

**Effect on the real portfolio.** The split for 01-16, 05-08 and the end date is **not measured yet**; it comes from one `areas=dailyVsRange` Cross-check run on the canary. Realized +585 is G-C7 (§11).
