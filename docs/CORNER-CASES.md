# Corner cases: fork calculation functions vs imported upstream rules (INT-400)

This file exists only on `upstream-sync`. Its machine-readable twin is `docs/corner-cases.json`: the same corner cases, fork functions and gaps, keyed by the same ids. A later task turns the JSON into runnable scenarios.

**Question (user request, 2026-12-17):** do the fork's own calculation functions handle every corner case that fork PRs #65, #69, #70 and #73 imported from upstream the same way upstream's engine does?

**Short answer:** mostly yes. The imported rules live in the core engine, and most fork functions call that engine, so the fixes reach them. INT-390 (#71), INT-393 (#72) and INT-398 (#75) ported the fixes into the fork's own copies. The audit found **7 gaps tied to an imported corner case** (G-C4 is fixed in INT-409, G-C8 in INT-411) and **10 fork-only defects** that the matrix surfaced along the way. They are listed in "Gap list" below and not fixed here.

**Method:** the branch was read at `75e73dca7` (head of `upstream-sync` after #75). Fork functions: `git diff 2cb81b1f8 HEAD` (the upstream merge-base) minus the upstream cherry-picks. Corner cases: every `cherry picked from` commit in the four PRs. Every verdict cites the code it was read from. Paths are abbreviated as follows:
- `core/` = `name.abuchen.portfolio/src/name/abuchen/portfolio/`
- `api/` = `name.abuchen.portfolio.ui/src/name/abuchen/portfolio/ui/api/`
- `tests/` = `name.abuchen.portfolio.tests/src/`
- `uitests/` = `name.abuchen.portfolio.ui.tests/src/name/abuchen/portfolio/ui/`

**Verdicts:**
- **delegates:** the fork function calls the fixed core code. The citation is the call.
- **ported:** the fork has its own copy of the logic, and a fork PR brought the fix into it. The PR and the test are named.
- **not applicable:** the rule cannot affect this function. The reason is given.
- **GAP:** the fork function handles the case differently from upstream's rule, or from the fork's own declared rule. A gap id points to the gap list.

## 1. Fork calculation functions

| Id | Function (file : method / line) | Origin | Serves |
|---|---|---|---|
| F-DAILY | `core/snapshot/security/DailyCapitalGainsCalculation.java`: `calculate` L169, `initializeCurrentPositions` L233, `processTransaction` L287, `processPurchase` L327, `processRealizedGains` L359, `calculateCurrentGain` L463, `calculateCurrentFxGain` L485, `getTotals` L664/L685 | fork-only | `ClientIndex` capital-gains arrays → chart series, `/performanceCalculation` `accumulatedPerformance`, `/crosscheck` |
| F-FIFO | `core/snapshot/security/CapitalGainsCalculation.java`: `visit(ValuationAtStart)` L94 (short open at start), `visit(TransactionItem)` L125 (cover L150-184, short remainder L262-274) | fork patch on upstream | Lazy records (FIFO realized/unrealized), `ClientPerformanceSnapshot`, `/performanceCalculation` FIFO |
| F-MA | `core/snapshot/security/CapitalGainsCalculationMovingAverage.java`: `visit(TransactionItem)` L58-64 (a sale larger than the holding), `finish` L147 (only long positions valued) | fork patch on upstream | `/performanceCalculation?useFifo=false`, calculation widget with `COST_METHOD` = moving average |
| F-CPS-FOREX | `core/snapshot/ClientPerformanceSnapshot.java`: `addCapitalGainsFifo` L374, `addCapitalGainsMovingAverage` L389, `addCapitalGains` L398 (FOREX_CAPITAL_GAINS split) | fork patch on upstream | `/performanceCalculation`, calculation and indicator widgets |
| F-CLIENTINDEX | `core/snapshot/ClientIndex.java`: `calculate` L34-164 (the `accumulated*` arrays), `calculateCapitalGains` L278, `distribute*FromDailyCalculation`, `calculateTotalCapitalGains` L359 | fork additions | `PerformanceIndex` fork getters, chart series CAPITAL_GAINS / REALIZED / UNREALIZED |
| F-PERFINDEX | `core/snapshot/PerformanceIndex.java`: `getFinalAccumulated{Unrealized,Realized}CapitalGains[Annualized]Percentage`, `…Earnings…`, `…ForexGains…`, `…FeesAndTaxes…` (INT-439), `splitAnnualizationFactor`, `growthWeighted`, `chainLink` | fork-only | `/performanceCalculation` `accumulatedPerformance` |
| F-LAZY-REC | `core/snapshot/security/LazySecurityPerformanceRecord.java`: `getCostPerSharesHeld` L284 (0 without long shares), `getTotalRateOfReturnDiv` L337 (needs long shares) | fork patch on upstream | `SecurityController` `avgPricePerShare` |
| F-LAZY-SNAP | `core/snapshot/security/LazySecurityPerformanceSnapshot.java`: `create(..., enforceBaseCurrency)` L28 (caps), `createUncapped` L34/L43, `withRecreatedRecords` L97; `SecurityPerformanceSnapshotBuilder#converterFor` L168 | fork additions | API snapshot cache |
| F-POSITION | `core/snapshot/SecurityPosition.java#calculateValue` L97-100 (no value for shares ≤ 0), `PortfolioSnapshot#getValue` L150 (filter shares > 0), `ClientSnapshotIterator` L230 (skip shares ≤ 0) | fork patch on upstream | every valuation (totals, holdings, taxonomy) |
| F-TRADE-MA | `core/snapshot/trades/Trade.java#getMovingAverageCost` L501 (keeps `createUncapped`) | fork reconcile of upstream | desktop (VNC) trades views only, not the API |
| F-PC-PERF | `api/controller/PortfolioController.java#getPerformanceCalculation` L695 (interval L715-749, `useFifo` L752, `createMoneyValueDto` L997) | fork-only | `/performanceCalculation` |
| F-PC-TOTAL | `PortfolioController#getTotalValue` L632 | fork-only | `/totalValue` |
| F-PC-TOPMOVERS | `PortfolioController#getTopMovers` L878, `createTopMoverEntry` L969 | fork-only | `/topMovers` |
| F-SEC | `api/controller/SecurityController.java#calculateHoldingsData` L593, `setHoldingValues` L571 | fork-only | `/securities`, `/securities/{uuid}`: `sharesHeld`, `avgPricePerShare`, `totalHoldingValue*`, `totalEarnings`, `unrealizedGains{AllTime,YTD,Daily}*`, `dailyPriceChange` |
| F-CACHE | `api/service/SecurityPerformanceSnapshotCacheService.java#buildSnapshots` L327, `refreshSnapshots` L368, `reprice` L401, `warmUp` L428/L443 | fork-only | the Lazy snapshots that F-SEC reads |
| F-OPT | `api/controller/OptionsController.java#getOptionsEarnings` L68, `toBaseCurrency` L400 | fork-only | `/options/earnings` (contracts, price per contract, fees, total, `*InBaseCurrency`) |
| F-EARN | `api/controller/EarningController.java#getEarnings` L56 | fork-only | `/earnings` (amount, gross, taxes, fees and the totals) |
| F-ACC | `api/controller/AccountsController.java#getAccountValues` L173, `convertAccountToDtoWithValues` L561; `api/service/AccountValueAdjustmentService#setValue` L18 | fork-only | `/accounts`, `/accounts/{id}/values`, `PUT /accounts/{id}/value` |
| F-SACC | `api/controller/SecurityAccountsController.java#getSecurityAccountValues` L170, `convertPortfolioToDtoWithValue` L475 | fork-only | `/securityaccounts`, `/securityaccounts/{id}/values` |
| F-TAX | `api/controller/TaxonomiesController.java#getTaxonomyDca` L598, `convertClassification` L815 | fork-only | `/taxonomies/{id}/dca` (taxonomy, DCA and target ratios) |
| F-W-IND | `api/factory/WidgetDataFactory.java` (indicator functions), `api/data/IndicatorWidgetData.java#generateData` L132, `api/service/WidgetDataService#getWidgetData` L50 | fork copy of the desktop widgets | indicator widgets (TTWROR, IRR, drawdown, volatility, …) |
| F-W-CHART | `api/data/ChartWidgetData.java#generateData` L62, `buildSeriesData` L122 | fork copy | chart widgets |
| F-W-CALC | `api/data/PerformanceCalculationWidgetData.java#generateData` L55, `createReducedCategories` L195, `createRelevantCategories` L229 | fork copy | calculation widget |
| F-W-REBAL | `api/data/RebalancingChartWidgetData.java#generateData` L47 | fork copy | rebalancing chart |
| F-W-TAXCHART | `api/data/TaxonomyChartWidgetData.java#generateData` L49 | fork copy | taxonomy donut |

The following fork code has no calculation:
- `DashboardController`, `WidgetController` (pass-through), `TransactionsController` (unit conversion only).
- `Security#getLatestTwoSecurityPrices` (fork rule at `core/model/Security.java` L584): the desktop uses it, the API does not.
- `CrossCheckService` (`api/crosscheck/`): it is the checker, not a served number.
- Nothing under `api/` uses `Trade`, `TradeCollector`, `TradeGrouping` or `Apportionment` (grep finds no match).

## 2. Imported corner cases

Only the commits that change a number or a calculation rule are listed. The fork commit is the `-x` cherry-pick on `upstream-sync`. Test classes are relative to `tests/` unless marked `uitests/`.

| Id | Upstream commit (fork commit, PR) | Rule | Upstream tests | Fixture |
|---|---|---|---|---|
| CC-01 | `704b9bb8e` (`35f339fd3`, #65) | Daily valuation looks up each exchange rate once per currency and day and walks the prices forward. The results are unchanged: each day's total equals `ClientSnapshot.create(date)`. | `name/abuchen/portfolio/snapshot/ClientSnapshotIteratorTest`: `testSameDayRateConverterReturnsRatesOfDelegate`, `testSameDayRateConverterLooksUpRateOncePerCurrencyAndDay`, `testValuationLooksUpRateOncePerCurrencyAndDay`, `testPriceCursorReturnsSamePriceAsSecurity` | built in code |
| CC-02 | `53f6cbe0a` (`ffa8e3e36`, #65) | Same-time transactions are ordered by `updatedAt`. An unset `updatedAt` sorts as 0, before same-day transactions that have one (`CalculationLineItem#getOrderingHint`). | `…/snapshot/security/CalculationLineItemTest`: `testSortByDateWithoutUpdatedAtFromXml`, `testSortByDateWithoutUpdatedAtFromBinary`; `…/model/ClientFactoryTest`: `testSaveBinaryWithoutUpdatedAt` | `client.xml` written by the test |
| CC-03 | `4dc70e490` (`562dcac03`, #69) | Cost getters take a `CostMethod` (FIFO or MOVING_AVERAGE). FIFO and moving-average cost come from one `CostCalculation`. | `…/security/CostCalculationTest`: `testFifoBuySellTransactions`, `testFifoBuySellTransactions2`, `testFifoBuySellTransactionsWithForex`, `testWhenSharesHeldGoToZero`, `testThatRoundingDifferencesAreRemovedIfZeroSharesHeld`; `…/trades/TradeCollector2Test#testMovingAverageEntryCost`; `uitests/views/IssuePerformanceIndicatorsWithPartialAssignmentTest` | built in code; the UI test loads `uitests/views/IssuePerformanceIndicatorsWithPartialAssignment.xml` |
| CC-04 | `86044c14b` + `452a8ea2e` (`086ff529f`, `304af1a4d`, #69) | Fees and taxes in the cost basis: `TaxesAndFees.INCLUDED` / `NOT_INCLUDED`. `getCostPerSharesHeld(CostMethod, TaxesAndFees)`. | `scenarios/SecurityTaxAndFeeAccountTransactionsTestCase#testAdidas`; `scenarios/SecurityPerformanceTaxRefundTestCase`: `testSecurityPerformanceTaxRefund`, `testSecurityPerformanceTaxRefundAllSold` | `security_tax_and_fee_account_transactions.xml`, `security_performance_tax_refund.xml`, `security_performance_tax_refund_all_sold.xml` |
| CC-05 | `e84e9d09f` + `c6181a7bd` (`5b6a79a77`, `f5ff589f3`, #69) | Security transfers between portfolios keep the lot's cost and date. FIFO lots are matched per portfolio (owner). | `issues/Issue371PurchaseValueWithTransfersTest`, `issues/Issue672CapitalGainsIfSecurityIsTransferredTest`, `issues/Issue1498FifoCrossPortfolioTest` (all `testPurchaseValueOfSecurityPositionWithTransfers`); `issues/Issue4446FIFOMultipleTransfers`: `testDefaultSnapshot`, `testFIFOWithTransferAndSameDayPurchase`; `…/security/CapitalGainsCalculationTest#testPartialTransfersAndTrailMatches` | `Issue371PurchaseValueWithTransfers.xml`, `Issue672CapitalGainsIfSecurityIsTransferred.xml`, `Issue1498FifoCrossPortfolio.xml`, `Issue4446FIFOMultipleTransfers.xml`, `Issue4446FIFOTransferWithSameDayPurchase.xml` |
| CC-06 | `e84e9d09f` + `c6181a7bd` (#69) | FIFO cost and position of a security with many buys and sells (pinned metrics). | `issues/Issue1909FIFOCalculationOfSecurityPositionTest#testDefaultSnapshot`; `…/security/SecurityPerformanceSnapshotTest`: `testBigPurchases`, `testBigPurchases2` | `Issue1909FIFOCalculationOfSecurityPosition.xml` |
| CC-07 | `e84e9d09f` + `c6181a7bd` (#69) | Dividends of a security held in several accounts and portfolios: dividend count, rate of return per year, personal dividend yield. | `issues/Issue1879DividendRateOfReturnPerYearWithSecurityInMultipleAccountsTest#testPurchaseValueOfSecurityPositionWithTransfers` | `Issue1879DividendRateOfReturnPerYearWithSecurityInMultipleAccounts.xml` |
| CC-08 | `e84e9d09f` + `c6181a7bd` (#69) | A security with missing historical quotes is valued with the last known price. | `scenarios/SecurityTestCase#testSecurityPerformanceWithMissingHistoricalQuotes` | `security_performance_with_missing_historical_quotes.xml` |
| CC-09 | `92ee2d431` (`7888d4e06`, #69) | Shares held come from the holdings (`SharesHeldCalculation`), even if the position is temporarily negative, not from the FIFO inventory. | `…/security/SharesHeldCalculationTest#testSharesHeldIfSecurityIsTemporarilyNegative` | built in code |
| CC-10 | `3d46df9cc` (`95f4d0a46`, #70) | Short trades: the IRR uses the collateral per lot, and the cost never divides by zero. | `…/trades/TradeTest`: `testShort`, `testShortMultipleSells`, `testLong`, `testLongMultipleBuys`, `testLongUnclosed` | built in code |
| CC-11 | `feab3b86b` (`eb75b98a2`, #70) | The dividend rate of return is correct when the dividend currency differs from the security currency. | `…/security/DividendCalculationTest#rateOfReturnWithCurrencyMismatchBugTest` | built in code |
| CC-12 | `b4d94ce2c` (`c5b2c89e6`, #70) | A reverse split rewrites shares and prices without rounding errors. | `uitests/wizards/splits/StockSplitModelTest`: `testReverseSplitNoRoundingError`, `testRoundTripSplitAndReverseSplit`, `testNonTrivialRatios` | built in code |
| CC-13 | `2566fd355` (`fe1634837`, #70) | FIFO cost and realized gains use the exchange rate recorded on the transaction. Forex gain = relieved security-currency cost × the sale's own rate − relieved term-currency cost. | `…/security/CapitalGainsCalculationTest`: `testFifoBuySellTransactions3`, `testFifoBuySellTransactions3ReportedInSecurityCurrency`; `…/snapshot/ClientPerformanceSnapshotTest#testRealizedAndUnrealizedForexCapitalGainsWithMultiplePortfolios`; `scenarios/CurrencyTestCase#testFIFOPurchasePriceWithForex` | `currency_sample.xml` (CurrencyTestCase) |
| CC-14 | `29734ee58` (`6b255b7cf`, #70) | Trades in a foreign currency use the transaction's exchange rate. | `…/trades/TradeTest`: `testForeignCurrencySecurityReportedInAccountCurrency`, `testForeignCurrencySecurityReportedInSecurityCurrency`, `testForeignCurrencyClosedTradeReportedInSecurityCurrency` | built in code |
| CC-15 | `9f74f8065` (`b77ac6b2f`, #70) | Transfers between accounts, including ones in another currency, are internal in the IRR. | `…/snapshot/ClientPerformanceSnapshotTest#testIRRWithTransferBetweenAccountsInOtherCurrency` | built in code |
| CC-16 | `32f7cd872` (`459bd9ac1`, #70) | `Interval#capEnd`: a reporting interval that ends in the future is capped at today (`ClientIndex`). | `name/abuchen/portfolio/util/IntervalTest#testCapEnd` | none |
| CC-17 | `71404a8f0` (`4b6f3430f`, #70) | No security valuation is dated in the future. The moving-average cost of a trade still includes purchases dated in the future (uncapped). | `…/security/SecurityPerformanceSnapshotTest#testReportingPeriodExtendingIntoTheFuture`; `…/trades/TradeTest#testMovingAverageCostIncludesPurchasesDatedInTheFuture` | built in code |
| CC-18 | `ca88b8da1` (`828fc78a0`, #70) | No client valuation at the end is dated in the future (`ClientPerformanceSnapshot`). | `…/snapshot/ClientPerformanceSnapshotTest#testReportingPeriodExtendingIntoTheFuture` | built in code |
| CC-19 | `58690a075` (`ca463ecd2`, #73) | Lot-based trades, lot matching: one trade per lot, and a sale is split across every lot it consumes. | `…/trades/TradeCollector7Test`: `testOpenLotsCreateOneTradeEach`, `testSaleIsSplitAcrossAllConsumedLots`, `testPartiallyConsumedLot`, `testSingleLotSaleKeepsTheRealClosingTransaction`, `testDeliveriesAsOpeningAndClosingTransactions`, `testTotalsAreIdenticalIfNothingIsSplit`, `testMovingAverageCostUsesTheRealClosingTransaction` | built in code |
| CC-20 | `58690a075` (#73) | Lot-based trades, same-day order: a same-day lot is available to a same-day sale (purchases sort before sales without a time) but never preferred over an older lot. A time counts only if both transactions have one. | `TradeCollector7Test`: `testSameDayLotIsAvailableButNotPreferred`, `testSameDayLotIsAvailableForSameDaySale`, `testSameDayTimeIsIgnoredIfOnlyOneTransactionHasATime`, `testSameDayLotsWithTimeAreSortedByTime`, `testSameDayLotsOfSameTypeKeepInputOrder`, `testBuyTransferAndSellOnOneDay` | built in code |
| CC-21 | `58690a075` (#73) | Lot-based trades, shorts: a short position is split per opening sale, and a partial cover closes the oldest short first. | `TradeCollector7Test`: `testShortPositionIsSplitPerOpeningSell`, `testShortPositionWithPartialCover` | built in code |
| CC-22 | `58690a075` (#73) | Lot-based trades, transfers: a lot moved whole is attributed to the receiving portfolio. A partial transfer splits the lot. | `TradeCollector7Test`: `testWholeLotTransferIsAttributedToTheReceivingPortfolio`, `testPartialTransferOfBuySellEntry`, `testPartialTransferWithoutCrossEntry` | built in code |
| CC-23 | `3b281287d` + `8ca89514f` (`f3433cc6a`, `73a3cb357`, #73) | Exact (lossless) apportionment: split trades conserve shares, amounts and units, with no rounding drift. | `name/abuchen/portfolio/math/ApportionmentTest` (12 tests); `TradeCollector7Test`: `testRepeatedPartialSalesConserveTheLot`, `testPartialTransferConservesTheLot`, `testTotalsAreIdenticalIfSalesAreSplit`, `testSplitSaleConservesSharesAmountAndUnits` | built in code |
| CC-24 | `913b67143` (`8f9d5bcdd`, #73) | The moving-average cost of a short trade is undefined (`null`/NaN) and never divides by zero. Long trades are unchanged. | `TradeCollector7Test`: `testMovingAverageCostOfShortTradesIsUndefined`, `testMovingAverageCostOfLongTradesStaysDefined`; `TradeTest#testShortMovingAverageCostIsUndefinedAndDoesNotDivideByZero` | built in code |

The fork's own adaptations travel with these cases:
- `0dc920b66` (#65) and `6e363c71a` (#69): upstream's unrealized totals = fork `CAPITAL_GAINS + FOREX_CAPITAL_GAINS`.
- `27c6ccf68` (#70): average price of shorts.
- `c217a3c1c` (#69): Lazy port, `enforceBaseCurrency`.

The `ForkApiPerformanceParityTest` goldens pin them.

**Imported but excluded (they change no number):**
- `4a1f38584`, `ab1fa67bc`, `42e0a7ab9`: HTTP connection reuse.
- `3fec230fa`: trade-calendar holidays made thread-safe. Same holidays, no rule change.
- `8b3e6b33d`: view recalculation throttle.
- `dc5e5ad08`, `5045f8047`: `ConcurrentModificationException` fixes in investment plans and the balance chart.
- `86b6eb860`: ECB cache location.
- `15d927aea`: `LazyValue` hidden from the API (refactor).
- The IB Flex fixes of batch 1 came with #63, not #65, and are import rules, not calculation rules.

## 3. Matrix

Each row is a (corner case × fork function) pair that applies. "n/a" pairs are listed only where the task asked for an explicit check.

### CC-01 Daily valuation (no number change)
| Fork function | Verdict | Code |
|---|---|---|
| F-CLIENTINDEX totals | delegates | `ClientIndex.java` L69 `new ClientSnapshotIterator(..)`, `nextValuation` per day |
| F-W-IND, F-W-CHART | delegates | `PerformanceIndex` → `ClientIndex` (above) |
| F-DAILY unrealized gains | ported (equivalent own valuation) | `DailyCapitalGainsCalculation.java` L463-482: `security.getSecurityPrice(day)` × `max(0, sharesHeld)`, converted at the day's rate (`converter.convert(currentDate, ..)`, INT-398 #75; `DailyCapitalGainsCalculationUpstreamFixesTest#unrealizedGainsUseTheExchangeRateOfEachDay`) |
| F-ACC `/values`, F-SACC `/values` | ported (own loop, same numbers) | `AccountsController.java` L225-234 and `SecurityAccountsController.java` L225-234 create one snapshot per day instead of iterating. Slower, same values. For the currency label see **G-F5**. |

### CC-02 Ordering of same-time transactions (`updatedAt`)
| Fork function | Verdict | Code |
|---|---|---|
| F-FIFO, F-MA, F-LAZY-REC, F-SEC, F-PC-PERF | delegates | `SecurityPerformanceSnapshotBuilder.java` L58 sorts with `CalculationLineItem.BY_DATE` (date, then `getOrderingHint`) |
| F-DAILY | ~~GAP G-C3~~ **fixed in #78** | Was: `DailyCapitalGainsCalculation.java` L194 sorted by `getDateTime()` only. Now sorts each day's transactions per security with upstream's `CalculationLineItemComparator` (the comparator `SecurityPerformanceSnapshotBuilder` L58 actually uses: by time if both have one, otherwise inbound, transfers, outbound; stable in portfolio order). Upstream's calculation does not use `updatedAt`; only the UI's `CalculationLineItem.BY_DATE` does. |

### CC-03 Cost by cost method
| Fork function | Verdict | Code |
|---|---|---|
| F-PC-PERF money values | delegates | `PortfolioController.java` L752/L762 `getClientPerformanceSnapshot(useFifo)` → `ClientPerformanceSnapshot.java` L374/L389 |
| F-PC-PERF `accumulatedPerformance` % | **GAP G-F7** (fork-only) | The percentages come from `ClientIndex` → F-DAILY (FIFO) whatever `useFifo` says (`ClientIndex.java` L281). |
| F-W-CALC | delegates | `PerformanceCalculationWidgetData.java` L70-77 (`COST_METHOD` config → `getClientPerformanceSnapshot(useFifo)`) |
| F-SEC | delegates (FIFO only) | `SecurityController.java` L621 `getCostPerSharesHeld(CostMethod.FIFO, ..)`, L643 `getCapitalGainsOnHoldings(CostMethod.FIFO)` |

### CC-04 Fees and taxes in the cost basis
| Fork function | Verdict | Code |
|---|---|---|
| F-SEC `avgPricePerShare` | delegates (`NOT_INCLUDED`, a deliberate choice); a closed or short position serves 0 (CC-10, INT-422: the field was left out before). Test: `ApiNumberGapsTest#closedPositionServesAvgPricePerShareZero` | `SecurityController.java` L619-625 |
| F-SEC `unrealizedGains*` | delegates (`INCLUDED`) | `LazySecurityPerformanceRecord.java` L253-256. Note **G-F8**: `avgPricePerShare` and `unrealizedGains*` use different fee bases. |
| F-DAILY | ported (same basis as upstream FIFO) | `DailyCapitalGainsCalculation.java` L293 `getGrossValue(converter)` (fees and taxes excluded), like `CapitalGainsCalculation.java` L136 |
| F-FIFO, F-MA | delegates | Both use `getGrossValue(converter)` (`CapitalGainsCalculation.java` L136-137, `CapitalGainsCalculationMovingAverage.java` L41-42) |
| F-EARN | not applicable | `/earnings` reports each transaction's taxes and fees separately and sums them; no cost basis is involved |

### CC-05 Transfers between portfolios
| Fork function | Verdict | Code |
|---|---|---|
| F-FIFO | delegates | `CapitalGainsCalculation.java` L278-341: TRANSFER_IN moves the lot and keeps its date and cost. Sales match lots per owner (L196). |
| F-SEC, F-CACHE | delegates | `CostCalculation.java` L152-209 (lots per owner), `SharesHeldCalculation` |
| F-DAILY | ~~GAP G-C2~~ **fixed in #78** | Was: transfers ignored and **one FIFO queue per security** across all portfolios. Now each lot carries its portfolio (one list in FIFO order, as `CapitalGainsCalculation`), a sale consumes its own portfolio's oldest lots, TRANSFER_IN moves lots like upstream, and shares held and open shorts are per portfolio (the long positions of the portfolios are valued). Shorts across portfolios therefore follow the FIFO rule too. |
| F-SACC per-portfolio value | delegates: shorts valued at 0, the client total's rule (**G-F6**; INT-422's negative valuation reverted in INT-424) | `SecurityAccountsController#marketValue` = `PortfolioSnapshot#getValue` |
| F-W-* (per-portfolio / classification filters) | delegates | `PerformanceIndex.forPortfolio/forClassification` → `ClientIndex` on a filtered client (`PerformanceIndex.java` L94-115). Transfers out of the filter become deliveries. F-DAILY then runs on the filtered client (G-C2 applies within it). |

### CC-06 FIFO cost of a long history (Issue1909, big purchases)
| Fork function | Verdict | Code |
|---|---|---|
| F-SEC, F-CACHE, F-LAZY-REC | delegates | `SecurityController.java` L616-647 → Lazy record (`CostCalculation`) |
| F-DAILY | ported (own FIFO, same matching for a single portfolio) | `DailyCapitalGainsCalculation.java` L375-423. Proportional relief with `Math.round`, like `CapitalGainsCalculation.java` L199-201. |

### CC-07 Dividends with a security in several accounts
| Fork function | Verdict | Code |
|---|---|---|
| F-SEC `totalEarnings` | delegates (sum), then converted at today's rate (`ENFORCE_BASE_CURRENCY`, an expected deviation) | `SecurityController.java` L635-640 → `getSumOfDividends` |
| F-EARN | not applicable to the rate of return | Own sum of account transactions (`EarningController.java` L150-201). No yield is computed. For the interest charge, see **G-F2**. |
| F-LAZY-REC `getTotalRateOfReturnDiv` | ported (fork guard) | L337-347: requires long shares held (#69, review note F1) |

### CC-08 Missing historical quotes
| Fork function | Verdict | Code |
|---|---|---|
| F-DAILY | delegates | `DailyCapitalGainsCalculation.java` L464 `security.getSecurityPrice(currentDate)` (last known price), the same lookup as `SecurityPosition` |
| F-SEC, F-CLIENTINDEX, F-W-* | delegates | Lazy record / `ClientSnapshotIterator` |

### CC-09 Shares held, temporarily negative
| Fork function | Verdict | Code |
|---|---|---|
| F-SEC `sharesHeld`, F-CACHE | delegates | `SecurityController.java` L616-617 → `LazySecurityPerformanceRecord#getSharesHeld` (`SharesHeldCalculation`) |
| F-DAILY | ported (#71, INT-390) | `DailyCapitalGainsCalculation.java` L84 `sharesHeld`, L303/L310, valued as `max(0, held)` at L471. Tests: `DailyCapitalGainsCalculationUpstreamFixesTest#onlyTheSharesHeldAreValuedAfterAShortSale`, `#closedShortOptionIsNotValuedAfterTheClose` |
| F-SACC, F-TAX, F-W-REBAL, F-W-TAXCHART | delegates | Positions from `PortfolioSnapshot`/`ClientSnapshot` (actual shares); shorts are valued at 0 (F-POSITION) |

### CC-10 Short positions (IRR, cost; with the fork's short-selling rule)
| Fork function | Verdict | Code |
|---|---|---|
| F-FIFO | ported (#72, INT-393) | `CapitalGainsCalculation.java` L150-184: a cover is booked against realized, no lot is added. Tests: `tests/…/security/CapitalGainsCalculationShortCoverTest` (7 tests) |
| F-DAILY | ported (#71, INT-390) | `DailyCapitalGainsCalculation.java` L334-349, L426-437. Tests: `DailyCapitalGainsCalculationTest#testBasicShortSelling` … `#testShortSellingWithoutCovering`, `DailyCapitalGainsCalculationUpstreamFixesTest#closedShortOptionIsNotValuedAfterTheClose` |
| F-LAZY-REC `getCostPerSharesHeld` | ported (#70) | L284-300: 0 when no long shares are held. Test: `ShortPositionCostPerShareTest` (4 tests) |
| F-MA | **G-C4** (a cover was booked as a lot; fixed in INT-409: booked against realized like FIFO) and **G-C5** (a sale larger than the holding drops the cost; fixed in INT-403) | `CapitalGainsCalculationMovingAverage.java` (BUY / SELL cases) |
| F-SEC `unrealizedGains*` | **GAP G-C1** | `SecurityController.java` L643-675 → `getCapitalGainsOnHoldings` = market value − `CostCalculation` FIFO cost (`LazySecurityPerformanceRecord.java` L253-256). `CostCalculation.java` L95-150 has no short handling: the covering buy becomes a lot, and the market value is 0. |
| F-OPT | ported as a cash flow | `OptionsController.java` L172-177: the total is the signed net cash flow, so sell to open + buy to close = proceeds − cover cost |
| F-PC-PERF, F-W-CALC | delegates | → F-FIFO / F-MA |
| Trade IRR (`3d46df9cc` itself) | not applicable | Only in `Trade`. The API exposes no trades (section 1). |

### CC-11 Dividend rate of return across currencies
| Fork function | Verdict | Code |
|---|---|---|
| F-SEC, F-EARN, F-W-* | not applicable | No dividend rate of return is served. `totalEarnings` is a sum (`SecurityController.java` L635-640). |

### CC-12 Reverse split rounding
| Fork function | Verdict | Code |
|---|---|---|
| all | not applicable (the data is fixed upstream) | The split wizard (`StockSplitModel`, upstream) rewrites the stored shares and prices. Every fork function reads the rewritten transactions; none has split logic. F-DAILY's start position also reads the rewritten shares (`DailyCapitalGainsCalculation.java` L246-251). |

### CC-13 FIFO uses the transaction's exchange rate
| Fork function | Verdict | Code |
|---|---|---|
| F-FIFO short remainder | ported (#70) | `CapitalGainsCalculation.java` L262-270 (`value` = `getGrossValue(converter)`) |
| F-DAILY | ported (#71, INT-390) | `DailyCapitalGainsCalculation.java` L293-296 and L398-409. Tests: `DailyCapitalGainsCalculationUpstreamFixesTest#realizedGainsUseTheExchangeRateOfTheTrades`, `#forexGainsUseTheExchangeRateOfTheTrades` |
| F-CPS-FOREX, F-PC-PERF, F-W-CALC | delegates | `ClientPerformanceSnapshot.java` L398 → Lazy records. Split: `CAPITAL_GAINS` = unrealized − forex, `FOREX_CAPITAL_GAINS` = forex (`FOREX_SPLIT`, expected) |
| F-SEC security-currency fields | delegates | `CostCalculation.java` L97-98 `getMonetaryAmount(converter)` |
| F-SEC base-currency fields | ported (#75, INT-398), `ENFORCE_BASE_CURRENCY` expected | `SecurityController.java` L571-580 converts the record at the valuation date. Test: `uitests/api/controller/SecurityControllerBaseCurrencyTest` |
| F-W-CALC layouts "Reduced"/"Relevant" | **GAP G-F1** (fork-only, a consequence of the FOREX split) | `PerformanceCalculationWidgetData.java` L198-224 and L243-251 pick lines by position |

### CC-14 Trades use the transaction's exchange rate
| Fork function | Verdict | Code |
|---|---|---|
| F-OPT | ported (#71, INT-390) | `OptionsController.java` L400-423 `toBaseCurrency`. Test: `uitests/api/controller/OptionsControllerCurrencyTest` (3 tests) |
| F-EARN, F-ACC | not applicable | Account transactions. Upstream also converts them at the day rate (`ClientPerformanceSnapshot.java` L444). |
| F-TRADE-MA | delegates | `Trade.java` (upstream fix) |

### CC-15 Account transfers are internal in the IRR
| Fork function | Verdict | Code |
|---|---|---|
| F-W-IND IRR, Sharpe ratio | delegates | `WidgetDataFactory.java` L78-81, L272 `getPerformanceIRR()` → `ClientPerformanceSnapshot` → `ClientIRRYield` |
| F-PC-PERF | not applicable | No IRR field. `useFifo` does not affect an IRR. |
| F-CLIENTINDEX accumulated % | not applicable | Daily deltas: an account transfer does not change the total |

### CC-16 / CC-17 / CC-18 Periods that end in the future
| Fork function | Verdict | Code |
|---|---|---|
| F-DAILY | ported (#71, INT-390) | `DailyCapitalGainsCalculation.java` L65 `interval.capEnd(LocalDate.now())`. Test: `DailyCapitalGainsCalculationUpstreamFixesTest#noGainsAreDatedInTheFuture` |
| F-CLIENTINDEX, F-PERFINDEX | delegates | `ClientIndex.java` L37 `capEnd`. Annualization uses `getActualInterval()` (capped). |
| F-LAZY-SNAP | ported (#70) | `LazySecurityPerformanceSnapshot.java` L28-31 caps every `create`. The overload with explicit valuations (L53/L62) is uncapped on purpose. |
| F-PC-PERF, F-W-IND, F-W-CHART, F-W-CALC | delegates | `ClientPerformanceSnapshot.java` L196 `capEnd`, `ClientIndex` L37. The echoed `reportingPeriod` is the requested one (documented in UPSTREAM-SYNC-NOTES). |
| F-CACHE | delegates (intervals end today) | `SecurityPerformanceSnapshotCacheService.java` L335-341. But see **G-C6**: "today" is frozen when the cache is built. |
| F-TAX `/dca?date=` | G-F9 fixed in INT-404 | `TaxonomiesController#capDate`: the date is capped at today |
| F-ACC, F-SACC `/values` | not applicable (by design) | A daily series to the requested `endDate`. Capping would change the length of the series (API contract, UPSTREAM-SYNC-NOTES). |
| F-TRADE-MA | ported (#70) | `Trade.java` L501 `createUncapped`. Test: `TradeTest#testMovingAverageCostIncludesPurchasesDatedInTheFuture` |
| F-PC-TOPMOVERS | delegates (ends today), see **G-F3** for the start | `PortfolioController.java` L907-909 |

### CC-19 … CC-24 Lot-based trades (#73): explicit check
`Trade`, `TradeCollector`, `TradeGrouping` and `Apportionment` are used only by the desktop. Nothing under `api/` and no fork core function builds trades. The pairs the task names are checked below by comparing each lot-matching rule with the matching logic of the fork's own FIFO.

| Corner case | F-DAILY | F-FIFO | Controllers / widgets |
|---|---|---|---|
| CC-19 sale split across lots | not applicable to trades. The equivalent own logic is consistent: a sale relieves the lots in FIFO order, proportionally with `Math.round` per lot (`DailyCapitalGainsCalculation.java` L375-423), like upstream FIFO (`CapitalGainsCalculation.java` L191-245). | delegates (upstream FIFO, unchanged by #73) | not applicable: no trades served (TRADES_* widgets are empty placeholders, `WidgetDataFactory.java` L346-350) |
| CC-20 same-day order | not applicable to trades. Own order: upstream's `CalculationLineItemComparator` since #78 (before: by timestamp, L194). The totals agree with TradeCollector: with no older lot, a same-day sale before the buy is booked as short + cover = proceeds − cost (L334-349). See G-C3 for same-timestamp ordering. | delegates (`BY_DATE` + ordering hint) | not applicable |
| CC-21 shorts per opening sale | not applicable to trades. Own rule: open short shares **per portfolio** since #78 (before: per security, L91, L436). | ported, open short shares **per portfolio** (`CapitalGainsCalculation.java` L91) | not applicable. The Daily-vs-FIFO difference is the expected `SHORT_CROSS_PORTFOLIO`. |
| CC-22 transfers attribute lots | ~~GAP G-C2~~ fixed in #78 (per-portfolio lots, moved on TRANSFER_IN) | delegates (L278-341) | not applicable |
| CC-23 exact apportionment | not applicable. Rounding of ±1 unit per relieved lot, like upstream FIFO. Apportionment is for trades only. | delegates | not applicable |
| CC-24 short moving-average cost undefined | not applicable | not applicable | F-MA is the fork's moving average for `/performanceCalculation`, not `Trade`: no division by zero (`CapitalGainsCalculationMovingAverage.java` L58-64), but see G-C5. F-TRADE-MA: delegates (desktop: `TradesTableViewer`, `TradesProfitLossWidget` show empty cells, #73 `8f9d5bcdd`). |

### Cross-cutting checks the task asked for
| Topic | Result |
|---|---|
| Lot-based trades in DailyCapitalGainsCalculation, the fork FIFO and the controllers | Not used by any of them (section CC-19…24). One related gap: G-C2 (Daily had no per-portfolio lots), fixed in #78. |
| Splits | Not applicable everywhere: data rewritten by the wizard, no split logic in fork code (CC-12) |
| Transfers between portfolios | F-FIFO, F-SEC: delegate. F-DAILY: G-C2, fixed in #78. Shorts: expected `SHORT_CROSS_PORTFOLIO`. Per-portfolio valuation of opposite positions: **G-F6**. |
| Fees and taxes in the cost basis | The realized/unrealized capital-gains paths (F-DAILY, F-FIFO, F-MA) all use gross values, fees and taxes excluded. `/securities` `unrealizedGains*` (F-SEC) use the `CostCalculation` cost **with** fees and taxes (`TaxesAndFees.INCLUDED`, the upstream definition of capital gains on holdings), so they differ from F-DAILY by the purchase fees and taxes. Its `avgPricePerShare` excludes them (**G-F8**). |
| Foreign-currency trades | Ported in F-DAILY (#71, #75), F-OPT (#71) and F-SEC (#75). Expected: `FOREX_SPLIT`, `ENFORCE_BASE_CURRENCY`. Fork-only: **G-F1**, **G-F5**. |
| Short and option positions | Ported in F-FIFO (#72), F-DAILY (#71), F-LAZY-REC (#70) and F-OPT (#71). Gaps: **G-C1** (SecurityController unrealized), **G-C5** (moving average). G-C4 is fixed (INT-409). Expected: `SHORT_CROSS_PORTFOLIO`. |
| Periods that end in the future | Capped everywhere except `/dca?date=` (**G-F9**) and, by design, `/values`. The cache's "today" is frozen (**G-C6**). |
| Interval start (start-exclusive intervals) | G-C7 (F-DAILY counted transactions dated on the interval start twice): fixed in #78 |

## 4. Gap list

The list is ordered by severity. Gaps marked **C** break an imported corner-case rule, or the fork rule that replaces it. Gaps marked **F** are fork-only defects that the matrix surfaced; they are not tied to an upstream commit. None was fixed in PR #76; a gap fixed later is marked "fixed in #<PR>".

Severity:
- **high:** a wrong number in normal use on the real portfolio.
- **medium:** a wrong number in a plausible case.
- **low:** an edge case or a presentation issue.

| Id | Sev. | Fork function (code) | Corner case | Failing scenario | Fix idea (one line) |
|---|---|---|---|---|---|
| G-C7 (fixed in #78) | high | F-DAILY `initializeCurrentPositions` L238 + filter L192 | CC-16…18 (interval semantics), CC-09 | The start snapshot (`ClientSnapshot.create(start)`) already contains the transactions dated on the start day, and the filter `!isBefore(start)` processes them again. Example: YTD = (Dec 31, today], buy 10 @100 on Dec 31 → 20 shares held, 2 lots. On Jan 1 at 110 the unrealized gain is +200 instead of +100. Hits YTD with a Dec 31 trade, "1Y" with a trade exactly a year ago, custom periods. | Filter transactions with `isAfter(interval.getStart())` (start-exclusive, like `Interval#contains`). |
| G-C1 | medium | F-SEC `unrealizedGains{AllTime,YTD,Daily}` L643-675 → `LazySecurityPerformanceRecord#getCapitalGainsOnHoldings` L253, `CostCalculation` L95-150 | CC-10 (fork short rule: covered short has unrealized = 0) | Sell 10 @50, then buy 10 @40 + fee 1: `sharesHeld` 0, `unrealizedGainsAllTime` = −401 (expected 0). Sell 10, then buy 15: unrealized = 5 × price − cost of 15. The cross-check cannot see it, because its upstream side calls the same getter. | Serve `getUnrealizedCapitalGains(FIFO)` (short-aware F-FIFO) minus forex, or teach `CostCalculation` about open short shares. **Fixed in INT-403** (`LazySecurityPerformanceRecord#getUnrealizedGainsOnHoldingsFifo`, used by `SecurityController`; test `ShortGapsOutsideDailyTest`). Securities with short activity use the short-aware FIFO unrealized. After #77, open lots keep their buy fees and taxes in the cost (a covered short has unrealized 0); the value differs from `getCapitalGainsOnHoldings(FIFO)` only where a cover used to become a lot. The cross-check marks a covered-short `/securities` unrealized row as `expected` (`SHORT_SELLING_SPLIT`) only when there is a short in the row's window and an independent total check against `DailyCapitalGainsCalculation` passes (small fee tolerance); the upstream side is still `getCapitalGainsOnHoldings(FIFO)`. |
| G-C6 (fixed in INT-404) | medium | F-CACHE `buildSnapshots` L335-341, `ensureUpToDate` | CC-16…18 ("today" capping) | The intervals are fixed when the cache is built. Nothing rebuilds the cache on a date change, and `ScheduledPriceUpdateService` / POST `/updatePrices` do not invalidate it. Built on Dec 31: on Jan 1, YTD is still last year's and "daily" is stale. | Store the build date in the bundle and rebuild when `LocalDate.now()` differs. **Fixed:** the bundle carries its date, and the first request on a new day rebuilds (the others get the previous bundle meanwhile, no waiting on the lock); injectable `Clock`; test `SecurityPerformanceSnapshotCacheServiceTest#testBundleIsRebuiltWhenTheDateChanges`. Main has the same code (`SecurityPerformanceSnapshotCacheService.java:329`), not backported by user decision. |
| G-C5 | medium | F-MA `visit` L58-64 | CC-10 / CC-24 (shorts) | A sale larger than the holding books the whole proceeds as realized and drops the cost of the shares held. Buy 5 @100, sell 10 @120 → realized 1200 (FIFO: 100 + 600 = 700). Served by `/performanceCalculation?useFifo=false`. | Relieve the held cost first, then book proceeds × (sold − held)/sold as the short gain. **Fixed in INT-403** (held cost relieved first, excess proceeds realized as short gain; test `ShortGapsOutsideDailyTest#movingAverageSaleLargerThanHolding`, before 1200, now 700). Note: upstream itself drops the cost and books no gain; the fix follows the fork FIFO rule. |
| G-C2 (fixed in #78) | medium | F-DAILY L186-198, L313-316 | CC-05, CC-22 | One FIFO queue per security across portfolios. Buy 10 @100 in A, buy 10 @200 in B, sell 10 from B @250: Daily realizes 1500 (A's lot), upstream FIFO 500 (B's lot). Same total, different realized/unrealized split. | Key the FIFO queue by (security, portfolio) and move lots on TRANSFER_IN, like `CapitalGainsCalculation`. |
| G-C3 (fixed in #78) | low | F-DAILY L194 | CC-02 | Same-timestamp transactions are not ordered by `updatedAt`. It matters only when a same-timestamp sale exceeds the older lots (short vs long classification). The totals agree. | Sort with `Transaction.BY_DATE` plus `updatedAt`, as `CalculationLineItem.BY_DATE` does. (#78: upstream's calculation sorts with `CalculationLineItemComparator`, not `BY_DATE`; #78 uses that comparator.) |
| G-C4 | low | F-MA (BUY case) | CC-10 | A cover was booked as a lot in the moving average (`SHORT_COVER_MOVING_AVERAGE`, expected deviation). | **Fixed in INT-409** (user decision 2026-12-17): the moving average books the cover against the realized gain of the short like the FIFO (#71/#72/#77); a closed short has unrealized 0, a partly covered one keeps unrealized only on the open part, a cover larger than the short opens a long lot for the rest. Closed short (sell 1200, buy 1000): realized 1200 -> 200. Hand oracle in `corner-cases.json` (G-C4). Tests: `MovingAverageShortCoverTest`, `ForkApiPerformanceParityTest` (case C: moving average 917.97 -> 817.16 = FIFO). `/securities` and the daily series have no moving-average variant. Main has the same old code (`CapitalGainsCalculationMovingAverage.java` L59-62). |
| G-C8 | medium | F-MA (SELL case, `CapitalGainsCalculationMovingAverage.java` holding per portfolio) | CC-10 / CC-24 (shorts) | The G-C5 oversell rule used the holding summed across portfolios. Portfolio B holds 10 @100 and portfolio A short-sells 4 @120: A's sale relieved B's cost (realized 480 - 400 = 80, B's cost 600, unrealized 1100 - 600 = 500). | **Fixed in INT-411**: the shares are counted per portfolio for the limit of a sale (a transfer moves its shares); the average cost stays pooled across portfolios, as upstream, so long-only holdings are unchanged. A sale larger than the holding of its own portfolio realizes the excess as short gain and relieves no more cost than its own shares, like the FIFO. Now realized 480, B's cost 1000, unrealized 100 (= FIFO). Hand oracle in `corner-cases.json` (G-C8). Test: `MovingAverageShortCoverTest#shortSaleInOnePortfolioDoesNotRelieveCostOfAnother` (before values in its comment, asserts moving average = FIFO). G-C4 and G-C5 results are unchanged for a single portfolio. Main has the same old code (see PR). |
| G-F1 (fixed in INT-406) | medium | F-W-CALC `createReducedCategories` L195-224, `createRelevantCategories` L229-251 (desktop `PerformanceCalculationWidget` has the same issue) | FOREX split (fork, `d1b3d19ef`) | Lines are picked by position. Inserting `FOREX_CAPITAL_GAINS` at position 2 drops `CURRENCY_GAINS` from "Relevant" (the footer is off by the currency gains) and folds realized gains into "Other Movements" in "Reduced". | Select the lines by `CategoryType`, not by index. **Fixed in INT-406** (API `PerformanceCalculationWidgetData`; "Relevant" now includes `CURRENCY_GAINS`, "Reduced" shows realized gains as its own line and "Other Movements" = earnings, fees, taxes, currency gains; test `PerformanceCalculationWidgetCategoriesTest`). The desktop widget is not changed. Main has the same code (`PerformanceCalculationWidgetData.java`, `createReducedCategories`/`createRelevantCategories`). |
| G-F2 (fixed in INT-406) | medium | F-EARN `getEarnings` L98-108, totals L190-201 | none (fork-only) | `INTEREST_CHARGE` amounts are added, not subtracted. Interest 100 + charge 30 → total 130; upstream earnings = 70 (`ClientPerformanceSnapshot`). | Negate `INTEREST_CHARGE` amounts in the totals. **Fixed in INT-406** (`EarningController#netTotal`; `totalAmountInBaseCurrency` and `totalGrossValueInBaseCurrency`, before 130 now 70; test `ApiNumberGapsTest`). Main has the same code. |
| G-F3 (fixed in INT-404) | medium | F-PC-TOPMOVERS L907-909; F-CACHE daily interval L341 | none (interval start-exclusive) | `days=1` → `Interval.of(today, today)` is empty, so no movers. `days=3` covers 2 days. The cache's "daily" `(today-2, today]` spans 2 calendar days: on Tuesday it shows Fri→Tue, on Sunday 0. | Use `minusDays(days)`, and start "daily" at the previous trading day. **Fixed:** `topMoversInterval` = (today-days, today]; "daily" = (yesterday, today]. **INT-438 (canary):** the per-security "daily" fields (`dailyPriceChange`, `unrealizedGainsDaily[SecurityCurrency]`) no longer show 0 on weekends and holidays (or a feed's Saturday-stamped Friday close as a second move): each security is measured over (P, T], its last trading day T (a Saturday/Sunday quote counts as the preceding Friday unless the security has weekend history in the last 4 weeks) and the previous history date P. Securities with weekend prices (crypto) and weekdays with T = today keep (yesterday, today]; so do securities whose last quote is more than 5 days old (broken feed, retired). If Friday has no quote and the Saturday stamp equals the last quote before it, the stamp is that day's close (Friday holiday: Thursday's move; a flat Friday is read the same way). Only securities with transactions get their own window. Portfolio-level D1 / "Delta (1 Day)" are unchanged and still show 0 on a weekend. Test `DateWindowsTest`, `SecurityPerformanceSnapshotCacheServiceTest#testDailyWindowIsOneDay`. `/topMovers` `startDate` is now the exclusive start (the day before the window). The cross-check uses the same `dailyInterval`. |
| G-F4 (fixed in INT-406) | medium | F-PC-PERF / F-SEC money fields (`PortfolioController.java` L656, L997; `SecurityController.java` L579-580, L639, L646-675) | none | `long / Values.Money.factor()` truncates toward zero: 12.99 → 12, −0.75 → 0. The whole-unit DTO fields are documented. The double `rawValue`/`totalValue` lose cents. | Divide by `Values.Money.divider()` for the double fields. **Fixed in INT-406** (`MoneyValueDto.rawValue`, `/totalValue`, and the `SecurityDto` money fields, now `Double` with cents; pp-web types them as `number`; tests `ApiNumberGapsTest`). Main has the same code. |
| G-F5 (fixed in INT-406) | medium | F-ACC `getAccountValues` L225-241 | none | Values come from `AccountSnapshot#getFunds()` (converted to the base currency), but the series is labelled with the account currency. A 1000 USD account in a EUR client shows 900 "USD"; `currentValue` shows 1000. | Use `getUnconvertedFunds()`, or label the series with the base currency. **Fixed in INT-406** (label fix, review round 1: `values[].value` stays in the base currency, because pp-web's interest projection divides base-currency interest by it; the response now carries `valueCurrencyCode` = base currency next to the account's `currencyCode`; test `ApiNumberGapsTest#accountValuesAreInTheBaseCurrency`). Main has the same code. |
| G-F6 (fork deviation, INT-424) | low | F-SACC `getSecurityAccountValues`, `currentValue` (`SecurityAccountsController#marketValue`); F-POSITION `PortfolioSnapshot#getValue` L150 | CC-09 / shorts | +10 shares in portfolio A and −10 in B (one shared deposit account, cash 2000): A = 1000, B = 0, so securities accounts + cash accounts = 3000 while the client total is 2000 (`ClientSnapshot#getMonetaryAssets` values the *joint* portfolio, where +10 and −10 net to 0 shares). INT-422 valued shorts negative in `/securityaccounts` only. On the real portfolio (Deep compare 2026-12-19, UNEXPLAINED 2) that put accounts + cash (4,883,681.53) **428,365.32 below** the client total (5,312,046.85), and the IBKR securities account alone (`currentValue` 3,043,720.33) **428,362.00 below** its value under the 0 rule (3,472,082.33), because the client total still values every net-short position at 0. | **Rule settled by upstream (INT-424):** upstream values a short as a negative amount on every path: `ClientSnapshot.java` L123 adds `getJointPortfolio().getValue()`; `PortfolioSnapshot.java` L147-153 sums `calculateValue` of all positions (L60 drops only shares == 0); `SecurityPosition.java` L97-105 `shares × price`, no sign check; `ClientSnapshotIterator.java` L230 skips only `shares == 0`; `ClientPerformanceSnapshot.java` L337/L353 take the start/end value from `ClientSnapshot#getMonetaryAssets` (upstream master 237c3b4fe). The fork values shorts at 0 on all of those paths, on main and upstream-sync alike (`583649196` PortfolioSnapshot L150, `a29b48267` SecurityPosition L99 and ClientSnapshotIterator L230), as part of its short-selling model: a short sale's proceeds are booked as a realized gain at the sale (`CapitalGainsCalculation.java` L294-308) and a cover is booked against it. Valuing shorts negative in the client total would leave that realized gain without a matching value change in `ClientPerformanceSnapshot`, so it is not a client-total fix but a change of the fork's short-selling model (a PRD fork-only feature) and is left for a decision. INT-424 therefore reverted INT-422: the accounts use the client total's rule (shorts at 0), so accounts + cash = client total except for a security held long in one account and short in another (this case; the Cross-check names it). The expected 2000 is the client total and is re-derived from the engine (`CornerCaseExpectedValuesTest`, `ClientSnapshot#getMonetaryAssets`, the same value on upstream's engine: 1000 − 1000 + 2000); the accounts sum is 3000 on main and canary (documented, not pinned). Note on the Cross-check's 'upstream engine': it runs the core classes of the fork's own build (`ClientPerformanceSnapshot`, `ClientSnapshot`, `PortfolioSnapshot` with the fork's L150 filter), so a FINAL_VALUE match with the fork's API (5,312,035.56 on both, 2026-12-19) shows the two fork paths agree, not that upstream's unpatched code would; the 428k is the value upstream's rule gives the net-short positions. The counted row `totalValue vs the client total by upstream's short rule` (accounts area, `SHORT_VALUED_ZERO` when the client is net short) shows that difference and names the positions. Tests: `ApiNumberGapsTest#securitiesAccountValuesUseTheClientTotalsShortRule`, `AccountsSumCheckTest` (open short, expired short option without a closing transaction, this case; upstream's rule gives 2000 here too, because the joint portfolio nets to 0 shares). |
| G-F7 | low | F-PC-PERF `accumulatedPerformance` (`ClientIndex.java` L281) | CC-03 | `useFifo=false` serves moving-average money values but FIFO-based percentages. | Label the percentages as FIFO, or document it. |
| G-F8 | low | F-SEC L621 vs L643 | CC-04 | `avgPricePerShare` excludes fees and taxes, `unrealizedGains*` include them, so (price − avg) × shares ≠ unrealized. | Pick one `TaxesAndFees` basis, or serve both. |
| G-F9 (fixed in INT-404) | low | F-TAX `getTaxonomyDca` L634-641 | CC-16…18 | `?date=` in the future values future-dated transactions at the latest price and rate and echoes the future date. | Cap the date at today (`Interval#capEnd` semantics). **Fixed:** `TaxonomiesController#capDate`; test `DateWindowsTest#testDcaDateIsCappedAtToday`. |
| G-F10 (fixed in INT-406) | low | F-CLIENTINDEX L113-149 | FOREX split | The accumulated unrealized % includes the currency part, and the accumulated forex % adds it again. Summing them double-counts it. `/performanceCalculation`'s CAPITAL_GAINS line subtracts it. | Subtract the forex part from unrealized/realized in the accumulated series, or document the overlap. **Fixed in INT-406** (`ClientIndex` accumulated series; before 25% unrealized + 25% forex, now 0% + 25%; test `ClientIndexForexSplitTest`). The money series (`getUnrealizedCapitalGains()` etc.) are unchanged. Main has the same code. **INT-426:** on the real portfolio this is the 2025 `accumulatedPerformance.unrealizedCapitalGains` 0.066436 (main) -> 0.056266 (canary) (Deep compare 2026-12-19, UNEXPLAINED 1). **INT-430:** G-F10 carries −4.365 pp of the −1.017 pp; the daily forex fixes carry +3.348 pp (see FORK-FIXES-GUIDE section 22). Classified as `ACCUMULATED_SPLIT_WITHOUT_FOREX`: the Cross-check rows `accumulated.* vs main's rule on the canary's money (forex included)` recompute main's rule over the same money and are `expected` only when the gap is the currency part; without currency gains they must `match` (`ClientIndexAccumulatedSplitTest`, `CrossCheckScenariosTest#accumulatedSplitWithoutCurrencyMatchesMainsRule`). Open: only the unrealized % moves with its money line; the `realizedCapitalGains` money line (`ClientPerformanceSnapshot.java` L402-413) keeps its currency part while the realized % leaves it out, and `forexCapitalGains` money is unrealized only while the forex % holds both (decision for the user). **INT-439 (user decision 2026-12-19, canary only): the parts add up exactly to the total.** A fifth part `accumulatedPerformance.feesAndTaxes` (+ annualized) carries the rest of each day's change (all fees and taxes, plus rounding); since the 2026-12-20 decision the currency gains on foreign-currency cash are in forex and earnings are gross (Cross-check row `feesAndTaxes money = -(fees + taxes)`, within 1 unit); each part is growth weighted (`PerformanceIndex#growthWeighted`), so Σ parts = total for every period, and the annualized parts are scaled by totalAnnualized / total. Worked example: before unrealized 3.020 + forex 1.000 + earnings 0.583 = 4.603% vs total 4.430%; after 3.030 + 1.000 + 0.600 − 0.200 = 4.430%. Money and total unchanged. Cross-check rows `accumulated parts sum = total` / `accumulated annualized parts sum = totalAnnualized` (match within 1e-9); the 'vs main's rule' rows now link main's money growth weighted too and stay `expected`; `accumulated.residual (ttwror - parts)` retired. Tests `ClientIndexAccumulatedPartsSumTest`, `CrossCheckScenariosTest`. Stable keeps chain-linked parts without fees and taxes. |

Observations, not gaps:
- `/values` values each day from scratch (`AccountsController.java` L225-234, `SecurityAccountsController.java` L225-234): a speed issue only.
- `ChartWidgetData.java` L253-264 drops a capital-gains series for a benchmark without warning.

## 5. Notes for the next task (runnable scenarios)

- `docs/corner-cases.json` lists, per corner case:
  - the upstream tests and fixtures to replay;
  - the fork functions to run on the same client;
  - the fields that must agree, with the tolerance the cross-check uses (`ui/api/crosscheck/RowCollector`): 0.01 for exact money, 1 unit for whole-unit DTO fields, 1e-6 relative for ratios.
- The fixtures are in `tests/issues/` and `tests/scenarios/`. Cases marked "built in code" need the client from the test's builder code (`PortfolioBuilder`, `SecurityBuilder`, `AccountBuilder`).
- Expected deviations are not gaps: `FOREX_SPLIT`, `SHORT_SELLING_SPLIT`, `ENFORCE_BASE_CURRENCY`, `SHORT_CROSS_PORTFOLIO`, `SHORT_VALUED_ZERO`, `SHORT_NETTED_IN_CLIENT_TOTAL`, `ACCUMULATED_SPLIT_WITHOUT_FOREX` (`SHORT_COVER_MOVING_AVERAGE` was removed in INT-409) (`api/crosscheck/ExpectedDeviation.java`). A scenario must compare under the same rule: sum `CAPITAL_GAINS + FOREX_CAPITAL_GAINS`, and compare in the security currency for `enforceBaseCurrency=false`.
- G-C1 and G-C7 are not visible to the current cross-check. Its upstream side reads the same `getCapitalGainsOnHoldings` (G-C1), and its daily windows are built from the same interval start (G-C7). A scenario needs an independent oracle: the upstream test's expected values, or hand-computed numbers.

## 6. Scenario files and expected values (INT-401)

`scenarios/corner-cases/<id>.xml` holds one deterministic portfolio per corner case and gap. `docs/corner-cases.json` lists per case the scenario, periods, endpoints and fields to compare, the expected value and its oracle (`upstream-test`, `upstream-engine`, `hand`). `CornerCaseExpectedValuesTest` proves the values with upstream's engine. For G-C1 and G-C7 (and every `hand` entry) a runner must use the JSON value, not `/crosscheck`.

## 7. Rows that are checkable and rows that stay "not served" (INT-422)

The first Corner cases run (main e239147e9 vs canary d56047323, 42 cases, 133 fields) had 36 fields "not served" because the JSON named no request that serves them. After INT-422:

**Pointed at the request that serves them.** Each scenario file below has a dashboard "Corner cases" (id `corner-cases-dashboard`, openable by main) whose widget the row names in `widget` (type, column and widget index, reporting period code, and what to read):

| Rows | Request | Field |
|---|---|---|
| CC-01 `totalUnrealizedGains`; CC-02, G-C2, G-C3, G-C7 `totalRealizedGains` / `totalUnrealizedGains` (8 rows, the daily capital gains of `DailyCapitalGainsCalculation`, #78) | `GET /api/v1/portfolios/{id}/dashboards/{dashboardId}/widgets/data?columnIndex=0&widgetIndex=0` (ASSET_CHART widget with the two accumulated series; the performance CHART widget does not offer them and falls back to Client-totals) | `series[Client-realized_capital_gains_accumulated].data[last].value` and `series[Client-unrealized_capital_gains_accumulated].data[last].value` |
| CC-15 IRR indicator | same URL (IRR widget) | `rawValue` |
| G-F1 Performance Calculation widget lines | same URL, widget 0 (FULL) and 1 (RELEVANT) | the "Currency gains" category `rawValue` (cents) |

`/performanceCalculation` `accumulatedPerformance` serves the same daily series only as percentages (ratio of the total), so it cannot be compared with an amount; the amounts come from the chart widget.

**Stay "not served"**, with `not_served_reason` and `covered_by` in the JSON (the unit test that covers the row; `CornerCaseExpectedValuesTest` fails if either is missing):

| Case | Field | Expected | Reason | Covered by |
|---|---|---|---|---|
| CC-04 | `fees` | 10.0 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); SecurityTaxAndFeeAccountTransactionsTestCase (testAdidas); SecurityPerformanceTaxRefundTestCase (testSecurityPerformanceTaxRefund, testSecurityPerformanceTaxRefundAllSold) |
| CC-04 | `taxes` | 5.0 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); SecurityTaxAndFeeAccountTransactionsTestCase (testAdidas); SecurityPerformanceTaxRefundTestCase (testSecurityPerformanceTaxRefund, testSecurityPerformanceTaxRefundAllSold) |
| CC-05 | `first trade entryValue` | 1000.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); Issue371PurchaseValueWithTransfersTest (testPurchaseValueOfSecurityPositionWithTransfers); Issue672CapitalGainsIfSecurityIsTransferredTest (testPurchaseValueOfSecurityPositionWithTransfers); Issue1498FifoCrossPortfolioTest (testPurchaseValueOfSecurityPositionWithTransfers); Issue4446FIFOMultipleTransfers (testDefaultSnapshot, testFIFOWithTransferAndSameDayPurchase); CapitalGainsCalculationTest (testPartialTransfersAndTrailMatches) |
| CC-06 | `onHoldings.movingAverage` | 1305.0 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); Issue1909FIFOCalculationOfSecurityPositionTest (testDefaultSnapshot); SecurityPerformanceSnapshotTest (testBigPurchases, testBigPurchases2) |
| CC-07 | `sumOfDividends` | 80.0 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); Issue1879DividendRateOfReturnPerYearWithSecurityInMultipleAccountsTest (testPurchaseValueOfSecurityPositionWithTransfers) |
| CC-07 | `dividendEventCount` | 2.0 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); Issue1879DividendRateOfReturnPerYearWithSecurityInMultipleAccountsTest (testPurchaseValueOfSecurityPositionWithTransfers) |
| CC-07 | `totalRateOfReturnDiv` | 0.09646689979500783 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); Issue1879DividendRateOfReturnPerYearWithSecurityInMultipleAccountsTest (testPurchaseValueOfSecurityPositionWithTransfers) |
| CC-11 | `totalRateOfReturnDiv` | 0.05 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); DividendCalculationTest (rateOfReturnWithCurrencyMismatchBugTest) |
| CC-13 | `realizedForexGain` | 200.0 | A record figure of upstream's engine (LazySecurityPerformanceRecord) that the fork API does not serve as a field. | CornerCaseExpectedValuesTest (engineCheck record); CapitalGainsCalculationTest (testFifoBuySellTransactions3, testFifoBuySellTransactions3ReportedInSecurityCurrency); ClientPerformanceSnapshotTest (testRealizedAndUnrealizedForexCapitalGainsWithMultiplePortfolios); CurrencyTestCase (testFIFOPurchasePriceWithForex, testClientSnapshot) |
| CC-14 | `closed trades profitLoss` | 300.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeTest (testForeignCurrencySecurityReportedInAccountCurrency, testForeignCurrencySecurityReportedInSecurityCurrency, testForeignCurrencyClosedTradeReportedInSecurityCurrency) |
| CC-14 | `first trade entryValue` | 800.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeTest (testForeignCurrencySecurityReportedInAccountCurrency, testForeignCurrencySecurityReportedInSecurityCurrency, testForeignCurrencyClosedTradeReportedInSecurityCurrency) |
| CC-19 | `count` | 3.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testOpenLotsCreateOneTradeEach, testSaleIsSplitAcrossAllConsumedLots, testPartiallyConsumedLot, testSingleLotSaleKeepsTheRealClosingTransaction, testDeliveriesAsOpeningAndClosingTransactions, testTotalsAreIdenticalIfNothingIsSplit, testMovingAverageCostUsesTheRealClosingTransaction) |
| CC-19 | `closed profitLoss` | 250.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testOpenLotsCreateOneTradeEach, testSaleIsSplitAcrossAllConsumedLots, testPartiallyConsumedLot, testSingleLotSaleKeepsTheRealClosingTransaction, testDeliveriesAsOpeningAndClosingTransactions, testTotalsAreIdenticalIfNothingIsSplit, testMovingAverageCostUsesTheRealClosingTransaction) |
| CC-19 | `open shares` | 5.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testOpenLotsCreateOneTradeEach, testSaleIsSplitAcrossAllConsumedLots, testPartiallyConsumedLot, testSingleLotSaleKeepsTheRealClosingTransaction, testDeliveriesAsOpeningAndClosingTransactions, testTotalsAreIdenticalIfNothingIsSplit, testMovingAverageCostUsesTheRealClosingTransaction) |
| CC-20 | `count` | 3.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testSameDayLotIsAvailableButNotPreferred, testSameDayLotIsAvailableForSameDaySale, testSameDayTimeIsIgnoredIfOnlyOneTransactionHasATime, testSameDayLotsWithTimeAreSortedByTime, testSameDayLotsOfSameTypeKeepInputOrder, testBuyTransferAndSellOnOneDay) |
| CC-20 | `closed profitLoss` | 250.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testSameDayLotIsAvailableButNotPreferred, testSameDayLotIsAvailableForSameDaySale, testSameDayTimeIsIgnoredIfOnlyOneTransactionHasATime, testSameDayLotsWithTimeAreSortedByTime, testSameDayLotsOfSameTypeKeepInputOrder, testBuyTransferAndSellOnOneDay) |
| CC-21 | `count` | 2.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testShortPositionIsSplitPerOpeningSell, testShortPositionWithPartialCover) |
| CC-21 | `closed count` | 1.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testShortPositionIsSplitPerOpeningSell, testShortPositionWithPartialCover) |
| CC-21 | `closed profitLoss` | 100.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testShortPositionIsSplitPerOpeningSell, testShortPositionWithPartialCover) |
| CC-22 | `closed trades in portfolio P2` | 1.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testWholeLotTransferIsAttributedToTheReceivingPortfolio, testPartialTransferOfBuySellEntry, testPartialTransferWithoutCrossEntry) |
| CC-22 | `closed profitLoss` | 200.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testWholeLotTransferIsAttributedToTheReceivingPortfolio, testPartialTransferOfBuySellEntry, testPartialTransferWithoutCrossEntry) |
| CC-23 | `closed count` | 3.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); ApportionmentTest ((12 tests)); TradeCollector7Test (testRepeatedPartialSalesConserveTheLot, testPartialTransferConservesTheLot, testTotalsAreIdenticalIfSalesAreSplit, testSplitSaleConservesSharesAmountAndUnits) |
| CC-23 | `closed entryValue sum` | 100.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); ApportionmentTest ((12 tests)); TradeCollector7Test (testRepeatedPartialSalesConserveTheLot, testPartialTransferConservesTheLot, testTotalsAreIdenticalIfSalesAreSplit, testSplitSaleConservesSharesAmountAndUnits) |
| CC-23 | `closed shares sum` | 3.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); ApportionmentTest ((12 tests)); TradeCollector7Test (testRepeatedPartialSalesConserveTheLot, testPartialTransferConservesTheLot, testTotalsAreIdenticalIfSalesAreSplit, testSplitSaleConservesSharesAmountAndUnits) |
| CC-24 | `closed profitLoss` | 100.0 | The fork API serves no trade list: TradeCollector/Trade are used by the desktop trades views only (docs/CORNER-CASES.md section 1). Core only. | CornerCaseExpectedValuesTest (engineCheck trades); TradeCollector7Test (testMovingAverageCostOfShortTradesIsUndefined, testMovingAverageCostOfLongTradesStaysDefined); TradeTest (testShortMovingAverageCostIsUndefinedAndDoesNotDivideByZero) |
| G-C1 | `unrealizedGains (short-aware FIFO)` | 25.0 | A reference figure of upstream's engine that the fork API does not serve. | CornerCaseExpectedValuesTest (engineCheck record) |
