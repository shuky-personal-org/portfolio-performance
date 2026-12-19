package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.AfterClass;
import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ClientFactory;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.SaveFlag;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.ui.api.controller.CrossCheckController;
import name.abuchen.portfolio.ui.api.service.PortfolioFileService;

/**
 * Cross-check scenarios beyond the single EUR portfolio of
 * {@link CrossCheckServiceTest}: a short across two portfolios, a USD
 * security in a EUR client, and a real difference (a stale snapshot cache)
 * that must come out as a mismatch.
 */
@SuppressWarnings("nls")
public class CrossCheckScenariosTest
{
    private static final String AREAS = "securities,performance,daily,earnings,accounts";

    private static final LocalDate TODAY = LocalDate.now();

    private static final List<Path> files = new ArrayList<>();

    @AfterClass
    public static void deleteTestPortfolios() throws Exception
    {
        System.clearProperty(CrossCheckController.PROPERTY_FLAG);
        for (Path file : files)
        {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".previous"));
        }
    }

    /** a date the given days ago that is not the start of a checked period */
    private static String daysAgo(int days)
    {
        LocalDate date = TODAY.minusDays(days);
        while ((date.getMonthValue() == 12 && date.getDayOfMonth() == 31) || date.equals(TODAY.minusDays(1))
                        || date.equals(TODAY.minusYears(1)) || date.equals(TODAY.minusYears(3)))
            date = date.minusDays(1);
        return date.toString();
    }

    private static SecurityBuilder prices(SecurityBuilder builder, double base, double swing, double period)
    {
        for (int i = 800; i >= 0; i--)
            builder.addPrice(TODAY.minusDays(i).toString(), Values.Quote
                            .factorize(Math.round((base + swing * Math.sin(i / period)) * 100) / 100d));
        return builder;
    }

    private static long price(Security security, String date, long shares)
    {
        double p = security.getSecurityPrice(LocalDate.parse(date)).getValue() / Values.Quote.divider();
        return Values.Amount.factorize(Math.round(p * shares * 100) / 100d);
    }

    /** PortfolioBuilder books in EUR only */
    private static void usdTrade(name.abuchen.portfolio.model.Portfolio portfolio, Security security,
                    PortfolioTransaction.Type type, String date, long shares)
    {
        var entry = new name.abuchen.portfolio.model.BuySellEntry(portfolio, portfolio.getReferenceAccount());
        entry.setType(type);
        entry.setDate(LocalDate.parse(date).atStartOfDay());
        entry.setSecurity(security);
        entry.setShares(Values.Share.factorize(shares));
        entry.setCurrencyCode(CurrencyUnit.USD);
        entry.setAmount(price(security, date, shares));
        entry.insert();
    }

    private static String open(Client client) throws Exception
    {
        var service = PortfolioFileService.getInstance();
        String name = "crosscheck-scenario-" + UUID.randomUUID() + ".xml";
        Path file = service.getPortfolioDirectory().resolve(name);
        files.add(file);
        ClientFactory.saveAs(client, file.toFile(), null, EnumSet.of(SaveFlag.XML));
        return service.openFile(name, null).getId();
    }

    @SuppressWarnings("unchecked")
    private static List<CrossCheckRow> run(String portfolioId, String areas)
    {
        System.setProperty(CrossCheckController.PROPERTY_FLAG, "on");
        var response = new CrossCheckController().crossCheck(portfolioId, null, areas, 30, 170, null);
        assertThat(String.valueOf(response.getEntity()), response.getStatus(), is(200));
        var result = (Map<String, Object>) response.getEntity();
        assertThat("timed out: " + result.get("skipped"), result.get("timedOut"), is(false));
        return (List<CrossCheckRow>) result.get("rows");
    }

    private static List<CrossCheckRow> withStatus(List<CrossCheckRow> rows, String... statuses)
    {
        var wanted = List.of(statuses);
        return rows.stream().filter(r -> wanted.contains(r.getStatus())).toList();
    }

    private static String status(List<CrossCheckRow> rows, String item, String field)
    {
        return rows.stream().filter(r -> item.equals(r.getItemName()) && field.equals(r.getField()))
                        .map(CrossCheckRow::getStatus).findFirst().orElse("missing");
    }

    private static String describe(List<CrossCheckRow> rows)
    {
        return rows.stream().map(CrossCheckRow::toString).collect(Collectors.joining("\n"));
    }

    private static void assertDocumentedReasons(List<CrossCheckRow> rows)
    {
        for (CrossCheckRow row : withStatus(rows, CrossCheckRow.EXPECTED))
            assertThat(row.toString(), java.util.Arrays.stream(ExpectedDeviation.values())
                            .anyMatch(d -> row.getReason().startsWith(d.getReason())), is(true));
    }

    /**
     * A short in one portfolio while another portfolio holds the security
     * long: only the documented cross-portfolio deviation may differ, and
     * the long-only security next to it must match exactly.
     */
    @Test
    public void shortAcrossPortfolios() throws Exception
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        Security shared = prices(new SecurityBuilder(CurrencyUnit.EUR), 80, 8, 9).addTo(client);
        shared.setName("Shared EUR stock");
        Security other = prices(new SecurityBuilder(CurrencyUnit.EUR), 40, 4, 13).addTo(client);
        other.setName("Other EUR stock");

        var account = new AccountBuilder(CurrencyUnit.EUR).deposit_(daysAgo(800), Values.Amount.factorize(100000))
                        .addTo(client);

        String buyLong = daysAgo(600);
        String buyOther = daysAgo(500);
        String sellOther = daysAgo(40);
        String shortSale = daysAgo(120);
        String cover = daysAgo(20);

        new PortfolioBuilder(account) //
                        .buy(shared, buyLong, Values.Share.factorize(20), price(shared, buyLong, 20)) //
                        .buy(other, buyOther, Values.Share.factorize(30), price(other, buyOther, 30)) //
                        .sell(other, sellOther, Values.Share.factorize(10), price(other, sellOther, 10)) //
                        .addTo(client).setName("Long depot");
        new PortfolioBuilder(account) //
                        .sell(shared, shortSale, Values.Share.factorize(10), price(shared, shortSale, 10)) //
                        .buy(shared, cover, Values.Share.factorize(10), price(shared, cover, 10)) //
                        .addTo(client).setName("Short depot");

        var rows = run(open(client), AREAS);
        System.out.println("CROSSCHECK-SCENARIO cross-portfolio\n" + describe(withStatus(rows,
                        CrossCheckRow.EXPECTED, CrossCheckRow.MISMATCH, CrossCheckRow.ERROR)));

        var failing = withStatus(rows, CrossCheckRow.MISMATCH, CrossCheckRow.ERROR);
        assertThat(describe(failing), failing.isEmpty(), is(true));
        assertDocumentedReasons(rows);

        // the long-only security never needs a waiver
        var waived = rows.stream().filter(r -> "Other EUR stock".equals(r.getItemName()))
                        .filter(r -> CrossCheckRow.EXPECTED.equals(r.getStatus())).toList();
        assertThat(describe(waived), waived.isEmpty(), is(true));
    }

    /**
     * A USD security in a EUR client (rates from an exchange-rate security):
     * every row is compared, differences only where documented or reported
     * as mismatch with both values, never as error.
     */
    @Test
    public void usdSecurityInEurClient() throws Exception
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        Security rate = prices(new SecurityBuilder(CurrencyUnit.USD), 0.9, 0.05, 17).addTo(client);
        rate.setTargetCurrencyCode(CurrencyUnit.EUR);
        rate.setName("USD/EUR");

        Security usd = prices(new SecurityBuilder(CurrencyUnit.USD), 150, 15, 8).addTo(client);
        usd.setName("USD stock");

        var account = new AccountBuilder(CurrencyUnit.USD).deposit_(daysAgo(800), Values.Amount.factorize(100000))
                        .addTo(client);

        var portfolio = new name.abuchen.portfolio.model.Portfolio("USD depot");
        portfolio.setReferenceAccount(account);
        client.addPortfolio(portfolio);
        usdTrade(portfolio, usd, PortfolioTransaction.Type.BUY, daysAgo(700), 50);
        usdTrade(portfolio, usd, PortfolioTransaction.Type.SELL, daysAgo(150), 20);
        usdTrade(portfolio, usd, PortfolioTransaction.Type.BUY, daysAgo(25), 10);

        var rows = run(open(client), AREAS);
        System.out.println("CROSSCHECK-SCENARIO usd\n" + describe(withStatus(rows, CrossCheckRow.EXPECTED,
                        CrossCheckRow.MISMATCH, CrossCheckRow.ERROR)));

        var errors = withStatus(rows, CrossCheckRow.ERROR);
        assertThat(describe(errors), errors.isEmpty(), is(true));
        assertDocumentedReasons(rows);
        assertThat(rows.stream().anyMatch(r -> "USD stock".equals(r.getItemName())), is(true));
        for (CrossCheckRow row : withStatus(rows, CrossCheckRow.MISMATCH))
            assertThat(row.toString(), row.getForkValue() != null && row.getUpstreamValue() != null, is(true));

        // INT-398: the served base-currency market value is converted to the
        // base currency, as upstream's engine does
        assertThat(describe(rows), status(rows, "USD stock", "marketValueBaseCurrency"), is(CrossCheckRow.MATCH));
        // the cache-freshness rows compare like with like (both in USD)
        assertThat(describe(rows), status(rows, "USD stock", "cache.fifoCost"), is(CrossCheckRow.MATCH));
        assertThat(describe(rows), status(rows, "USD stock", "cache.fifoCostNet"), is(CrossCheckRow.MATCH));

        // the whole scenario has no mismatch
        var mismatches = withStatus(rows, CrossCheckRow.MISMATCH);
        assertThat(describe(mismatches), mismatches.isEmpty(), is(true));

        // N3 (#74): the enforceBaseCurrency deviation comes out as 'expected'
        // with its documented reason
        assertThat("ENFORCE_BASE_CURRENCY rows\n" + describe(withStatus(rows, CrossCheckRow.EXPECTED)),
                        rows.stream().anyMatch(r -> CrossCheckRow.EXPECTED.equals(r.getStatus())
                                        && r.getReason() != null && r.getReason()
                                                        .startsWith(ExpectedDeviation.ENFORCE_BASE_CURRENCY.getReason())),
                        is(true));

        // N3 (#74), forex split: the rows the FOREX_SPLIT deviation applies to
        // are compared, and are 'match' or 'expected', never 'mismatch'. In
        // this scenario the fork's CAPITAL_GAINS / FOREX_CAPITAL_GAINS split
        // equals upstream's own forex part, so the rows are 'match'; the
        // deviation is only waived (and only then 'expected') when a part
        // differs while the sum matches (RowCollectorTest, CrossCheckServiceTest).
        var splitRows = rows.stream().filter(r -> r.getField() != null
                        && (r.getField().endsWith("capitalGainsWithoutForex")
                                        || r.getField().endsWith("forexCapitalGains")))
                        .toList();
        assertThat(describe(rows), splitRows.isEmpty(), is(false));
        for (CrossCheckRow row : splitRows)
            assertThat(row.toString(), row.getStatus(),
                            org.hamcrest.CoreMatchers.anyOf(is(CrossCheckRow.MATCH), is(CrossCheckRow.EXPECTED)));

        // INT-426: with currency gains the accumulated unrealized part
        // differs from main's rule (forex included) by the currency part and
        // is 'expected' with ACCUMULATED_SPLIT_WITHOUT_FOREX
        var accumulatedRows = accumulatedSplitRows(rows);
        assertThat(describe(rows), accumulatedRows.isEmpty(), is(false));
        assertThat(describe(accumulatedRows), accumulatedRows.stream()
                        .anyMatch(r -> CrossCheckRow.EXPECTED.equals(r.getStatus()) && r.getReason()
                                        .startsWith(ExpectedDeviation.ACCUMULATED_SPLIT_WITHOUT_FOREX.getReason())),
                        is(true));

        // INT-439: with currency gains the five parts add up to the total
        assertPartsSumRowsMatch(rows);
    }

    /**
     * INT-439: every period has a 'parts sum = total' and an annualized
     * 'parts sum = totalAnnualized' row, and each one matches
     * (|parts - total| <= 1e-9); the fees and taxes part has its rows and
     * its money matches -(fees + taxes).
     */
    private static void assertPartsSumRowsMatch(List<CrossCheckRow> rows)
    {
        var sums = rows.stream().filter(r -> "accumulated parts sum = total".equals(r.getField())).toList();
        var annualized = rows.stream()
                        .filter(r -> "accumulated annualized parts sum = totalAnnualized".equals(r.getField()))
                        .toList();
        assertThat(describe(rows), sums.isEmpty(), is(false));
        assertThat(describe(rows), annualized.size(), is(sums.size()));
        for (CrossCheckRow row : sums)
            assertThat(row.toString(), row.getStatus(), is(CrossCheckRow.MATCH));
        for (CrossCheckRow row : annualized)
            assertThat(row.toString(), row.getStatus(), is(CrossCheckRow.MATCH));
        assertThat(describe(rows), rows.stream().filter(r -> "accumulated.feesAndTaxes".equals(r.getField())).count(),
                        is((long) sums.size()));

        // INT-439 (2026-12-20): the fees and taxes part's money is minus the
        // fees and taxes money lines within 1 unit (cash currency gains are
        // in forex)
        var money = rows.stream().filter(r -> "feesAndTaxes money = -(fees + taxes)".equals(r.getField())).toList();
        assertThat(describe(rows), money.size(), is(sums.size()));
        for (CrossCheckRow row : money)
            assertThat(row.toString(), row.getStatus(), is(CrossCheckRow.MATCH));
    }

    private static List<CrossCheckRow> accumulatedSplitRows(List<CrossCheckRow> rows)
    {
        return rows.stream().filter(r -> r.getField() != null && r.getField().endsWith("vs main's rule on the canary's money (forex included)"))
                        .toList();
    }

    /**
     * INT-426: without currency gains the accumulated split must not move
     * between main's rule and the canary's, in a period without a realized
     * change and in one with a short cover (stop-loss buy-back above the
     * sale price): every 'vs main's rule' row is a match.
     */
    @Test
    public void accumulatedSplitWithoutCurrencyMatchesMainsRule() throws Exception
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        Security shorted = prices(new SecurityBuilder(CurrencyUnit.EUR), 80, 8, 9).addTo(client);
        shorted.setName("Stop-loss short stock");
        Security longOnly = prices(new SecurityBuilder(CurrencyUnit.EUR), 40, 4, 13).addTo(client);
        longOnly.setName("Long only stock");

        var account = new AccountBuilder(CurrencyUnit.EUR).deposit_(daysAgo(800), Values.Amount.factorize(100000))
                        .addTo(client);
        String buy = daysAgo(700);
        String shortSale = daysAgo(120);
        String cover = daysAgo(20);

        new PortfolioBuilder(account) //
                        .buy(longOnly, buy, Values.Share.factorize(30), price(longOnly, buy, 30)) //
                        .sell(shorted, shortSale, Values.Share.factorize(10), price(shorted, shortSale, 10)) //
                        .buy(shorted, cover, Values.Share.factorize(10), price(shorted, cover, 10) + 5000) //
                        .addTo(client);

        var rows = run(open(client), "performance");

        var accumulatedRows = accumulatedSplitRows(rows);
        // unrealized and realized per checked period
        assertThat(describe(rows), accumulatedRows.size() >= 4, is(true));
        for (CrossCheckRow row : accumulatedRows)
            assertThat(row.toString(), row.getStatus(), is(CrossCheckRow.MATCH));
        // INT-439: with a short cover the five parts add up to the total too
        assertPartsSumRowsMatch(rows);
        var errors = withStatus(rows, CrossCheckRow.ERROR);
        assertThat(describe(errors), errors.isEmpty(), is(true));
    }

    /**
     * A security sold short and covered (INT-403, G-C1): the /securities
     * unrealized rows differ from upstream's getCapitalGainsOnHoldings (which
     * books the cover as a lot) and are 'expected' with upstream's value kept,
     * because the realized + unrealized total matches. A long-only security
     * next to it matches.
     */
    @Test
    public void coveredShortUnrealizedIsExpected() throws Exception
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        Security shorted = prices(new SecurityBuilder(CurrencyUnit.EUR), 80, 8, 9).addTo(client);
        shorted.setName("Covered short stock");
        Security longOnly = prices(new SecurityBuilder(CurrencyUnit.EUR), 40, 4, 13).addTo(client);
        longOnly.setName("Long only stock");

        var account = new AccountBuilder(CurrencyUnit.EUR).deposit_(daysAgo(800), Values.Amount.factorize(100000))
                        .addTo(client);
        String shortSale = daysAgo(120);
        String cover = daysAgo(20);
        String buy = daysAgo(500);

        new PortfolioBuilder(account) //
                        .sell(shorted, shortSale, Values.Share.factorize(10), price(shorted, shortSale, 10)) //
                        .buy(shorted, cover, Values.Share.factorize(10), price(shorted, cover, 10)) //
                        .buy(longOnly, buy, Values.Share.factorize(30), price(longOnly, buy, 30)) //
                        .addTo(client);

        var rows = run(open(client), "securities");

        var row = rows.stream().filter(r -> "Covered short stock".equals(r.getItemName())
                        && "unrealizedGainAllTime".equals(r.getField())).findFirst().orElseThrow();
        assertThat(row.toString(), row.getStatus(), is(CrossCheckRow.EXPECTED));
        assertThat(row.toString(), row.getReason().startsWith(ExpectedDeviation.SHORT_SELLING_SPLIT.getReason()),
                        is(true));
        // upstream's value is kept (the cover booked as a lot), the fork's is 0
        assertThat(row.toString(), row.getForkValue(), is(0.0));
        assertThat(row.toString(), row.getUpstreamValue() != null && row.getUpstreamValue() < -1, is(true));

        assertThat(status(rows, "Covered short stock", "unrealizedGainAllTimeSecurityCurrency"),
                        is(CrossCheckRow.EXPECTED));
        assertThat(status(rows, "Long only stock", "unrealizedGainAllTime"), is(CrossCheckRow.MATCH));
        var failing = withStatus(rows, CrossCheckRow.MISMATCH, CrossCheckRow.ERROR);
        assertThat(describe(failing), failing.isEmpty(), is(true));
    }

    /**
     * A real difference: a transaction added behind the API snapshot cache's
     * back (no invalidation event) leaves the cache stale; the securities
     * area must report it as a mismatch, not as match or expected.
     */
    @Test
    public void staleSnapshotCacheIsAMismatch() throws Exception
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        Security stock = prices(new SecurityBuilder(CurrencyUnit.EUR), 60, 6, 10).addTo(client);
        stock.setName("Cached EUR stock");

        var account = new AccountBuilder(CurrencyUnit.EUR).deposit_(daysAgo(800), Values.Amount.factorize(100000))
                        .addTo(client);
        String buy = daysAgo(300);
        new PortfolioBuilder(account) //
                        .buy(stock, buy, Values.Share.factorize(10), price(stock, buy, 10)) //
                        .addTo(client);

        String portfolioId = open(client);

        // warm the cache: everything matches
        var before = run(portfolioId, "securities");
        assertThat(describe(withStatus(before, CrossCheckRow.MISMATCH)),
                        withStatus(before, CrossCheckRow.MISMATCH).isEmpty(), is(true));

        // change the loaded client without telling the cache
        var loaded = PortfolioFileService.getInstance().getPortfolio(portfolioId);
        var portfolio = loaded.getPortfolios().get(0);
        var loadedStock = loaded.getSecurities().stream().filter(s -> s.getUUID().equals(stock.getUUID()))
                        .findFirst().orElseThrow();
        String buy2 = daysAgo(100);
        var tx = new PortfolioTransaction();
        tx.setType(PortfolioTransaction.Type.DELIVERY_INBOUND);
        tx.setDateTime(LocalDate.parse(buy2).atStartOfDay());
        tx.setSecurity(loadedStock);
        tx.setShares(Values.Share.factorize(5));
        tx.setMonetaryAmount(name.abuchen.portfolio.money.Money.of(CurrencyUnit.EUR, price(loadedStock, buy2, 5)));
        portfolio.addTransaction(tx);

        var after = run(portfolioId, "securities");
        var mismatches = withStatus(after, CrossCheckRow.MISMATCH);
        System.out.println("CROSSCHECK-SCENARIO stale cache\n" + describe(mismatches));
        assertThat(describe(after), mismatches.stream().anyMatch(r -> "Cached EUR stock".equals(r.getItemName())),
                        is(true));
        // the long-only security has no short: its unrealized row is a mismatch
        assertThat(describe(after), status(after, "Cached EUR stock", "unrealizedGainAllTime"),
                        is(CrossCheckRow.MISMATCH));
        // a real difference is never waived as a documented deviation
        assertThat(describe(withStatus(after, CrossCheckRow.EXPECTED)),
                        withStatus(after, CrossCheckRow.EXPECTED).isEmpty(), is(true));
    }

    /** INT-434: the section 'Daily chart vs range: stable's rule' is in the endpoint's JSON */
    @Test
    public void dailyVsRangeSectionIsServed() throws Exception
    {
        var rows = run(open(DailyVsRangeFixture.client()), CrossCheckService.AREA_DAILY_VS_RANGE);

        var section = rows.stream().filter(r -> CrossCheckService.AREA_DAILY_VS_RANGE.equals(r.getArea())).toList();
        // 1Y: 13 sample dates, two rows each; YTD (INT-437): three series, two rows each, the 13 evenly
        // spaced dates plus January 1 and 2 and the end when they are not among them
        long ytdRows = section.stream().filter(r -> r.getField().startsWith("YTD ")).count();
        assertThat(describe(rows), ytdRows % 6, is(0L));
        assertThat(describe(rows), ytdRows > 0, is(true));
        assertThat(describe(rows), section.size() - ytdRows, is(26L));
        assertThat(describe(withStatus(rows, CrossCheckRow.MISMATCH, CrossCheckRow.ERROR)),
                        withStatus(rows, CrossCheckRow.MISMATCH, CrossCheckRow.ERROR).size(), is(0));
        assertDocumentedReasons(rows);
    }
}
