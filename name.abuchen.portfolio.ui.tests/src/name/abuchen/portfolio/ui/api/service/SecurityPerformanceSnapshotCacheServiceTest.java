package name.abuchen.portfolio.ui.api.service;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.number.IsCloseTo.closeTo;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.LatestSecurityPrice;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceRecord;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceSnapshot;
import name.abuchen.portfolio.ui.api.service.SecurityPerformanceSnapshotCacheService.SecurityPerformanceSnapshotBundle;

/**
 * Tests the API's snapshot cache on top of the lazy security performance
 * records (INT-372): the bundle is built in the currency of each security, the
 * price-only fast path gives the same figures as a full rebuild, and a
 * published bundle is never modified.
 */
@SuppressWarnings("nls")
public class SecurityPerformanceSnapshotCacheServiceTest
{
    private final SecurityPerformanceSnapshotCacheService service = SecurityPerformanceSnapshotCacheService
                    .getInstance();

    private final String portfolioId = "test-" + UUID.randomUUID();

    @After
    public void clearCache()
    {
        service.handlePortfolioUpdate(portfolioId);
        service.setClock(null);
    }

    private static String daysAgo(int days)
    {
        return LocalDate.now().minusDays(days).toString();
    }

    private static Client createClient()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var stock = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice(daysAgo(40), Values.Quote.factorize(100)) //
                        .addPrice(daysAgo(10), Values.Quote.factorize(110)) //
                        .addPrice(daysAgo(1), Values.Quote.factorize(115)) //
                        .addTo(client);
        stock.setName("stock");

        var other = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice(daysAgo(40), Values.Quote.factorize(20)) //
                        .addTo(client);
        other.setName("other");

        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_(daysAgo(60), Values.Amount.factorize(10000)) //
                        .dividend(daysAgo(5), Values.Amount.factorize(12), stock) //
                        .addTo(client);

        new PortfolioBuilder(account) //
                        .buy(stock, daysAgo(40), Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .sell(stock, daysAgo(20), Values.Share.factorize(2), Values.Amount.factorize(210)) //
                        .buy(other, daysAgo(40), Values.Share.factorize(5), Values.Amount.factorize(100)) //
                        .addTo(client);

        return client;
    }

    private static Security byName(Client client, String name)
    {
        return client.getSecurities().stream().filter(s -> name.equals(s.getName())).findFirst().orElseThrow();
    }

    private static Clock clockAt(LocalDate date)
    {
        ZoneId zone = ZoneId.systemDefault();
        return Clock.fixed(Instant.from(date.atTime(12, 0).atZone(zone)), zone);
    }

    /**
     * G-C6. Before (main and upstream-sync until INT-404): a bundle built on
     * day D was returned on day D+1 unchanged (same instance, periods still
     * ending on D), so YTD and "daily" went stale after midnight/Jan 1.
     */
    @Test
    public void testBundleIsRebuiltWhenTheDateChanges()
    {
        var client = createClient();
        var stock = byName(client, "stock");
        var today = LocalDate.now();

        service.setClock(clockAt(today));
        var first = service.getSnapshots(portfolioId, client, List.of(stock));
        assertThat(first.date(), is(today));
        assertThat(service.getSnapshots(portfolioId, client, List.of(stock)), is(sameInstance(first)));

        service.setClock(clockAt(today.plusDays(1)));
        var next = service.getSnapshots(portfolioId, client, List.of(stock));

        // before: sameInstance(first), date = today
        assertThat(next, is(not(sameInstance(first))));
        assertThat(next.date(), is(today.plusDays(1)));
        assertThat(service.getSnapshots(portfolioId, client, List.of(stock)), is(sameInstance(next)));
    }

    /** G-F3. Before: (today - 2, today], two days. */
    @Test
    public void testDailyWindowIsOneDay()
    {
        var today = LocalDate.of(2026, 12, 17);
        var interval = SecurityPerformanceSnapshotCacheService.dailyInterval(today);
        assertThat(interval.getStart(), is(today.minusDays(1)));
        assertThat(interval.getEnd(), is(today));
    }

    @Test
    public void testBundleContainsApiFigures()
    {
        var client = createClient();
        var stock = byName(client, "stock");

        var bundle = service.getSnapshots(portfolioId, client, List.of(stock));

        var record = bundle.allTime().getRecord(stock).orElseThrow();
        assertThat(record.getSharesHeld(), is(Values.Share.factorize(8)));
        assertThat(record.getMarketValue(), is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(8 * 115))));
        assertThat(record.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED).getAmount(),
                        is(Values.Quote.factorize(100)));
        assertThat(record.getCapitalGainsOnHoldings(CostMethod.FIFO),
                        is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(8 * 115 - 800))));
        assertThat(record.getSumOfDividends(), is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(12))));

        // cached: the same bundle is returned while nothing changed
        assertThat(service.getSnapshots(portfolioId, client, List.of(stock)), is(sameInstance(bundle)));
    }

    @Test
    public void testPriceUpdateGivesSameFiguresAsRebuild()
    {
        var client = createClient();
        var stock = byName(client, "stock");
        var other = byName(client, "other");

        // Reprice an existing quote. Adding the first quote of the day can move the
        // daily window and require a full rebuild (testDailyNewQuoteMovesTheLastTradingDay).
        var today = LocalDate.now();
        service.setClock(clockAt(today));
        stock.addPrice(new SecurityPrice(today, Values.Quote.factorize(115)));
        var before = service.getSnapshots(portfolioId, client, List.of(stock, other));
        var marketValueBefore = before.allTime().getRecord(stock).orElseThrow().getMarketValue();

        assertThat(marketValueBefore, is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(8 * 115))));
        stock.addPrice(new SecurityPrice(today, Values.Quote.factorize(130)));
        service.handlePriceUpdate(portfolioId, List.of(stock.getUUID()));

        var refreshed = service.getSnapshots(portfolioId, client, List.of(stock, other));

        // a new bundle is published; the old one keeps its values
        assertThat(refreshed, is(not(sameInstance(before))));
        assertThat(before.allTime().getRecord(stock).orElseThrow().getMarketValue(), is(marketValueBefore));
        assertThat(refreshed.allTime().getRecord(stock).orElseThrow().getMarketValue(),
                        is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(8 * 130))));

        // records of other securities are reused
        assertThat(refreshed.allTime().getRecord(other).orElseThrow(),
                        is(sameInstance(before.allTime().getRecord(other).orElseThrow())));

        service.handlePortfolioUpdate(portfolioId);
        var rebuilt = service.getSnapshots(portfolioId, client, List.of(stock, other));

        assertSameApiFigures(refreshed, rebuilt, stock);
        assertSameApiFigures(refreshed, rebuilt, other);
    }

    // ---- INT-438: the per-security daily change on non-trading days ----

    /** a client with 10 shares of one EUR security with the given history */
    private Client dailyClient(String[][] prices)
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var builder = new SecurityBuilder(CurrencyUnit.EUR);
        for (String[] p : prices)
            builder.addPrice(p[0], Values.Quote.factorize(Double.parseDouble(p[1])));
        var security = builder.addTo(client);
        security.setName("daily");

        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2026-01-02", Values.Amount.factorize(100000)) //
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .buy(security, "2026-01-05", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);
        return client;
    }

    private LazySecurityPerformanceRecord dailyRecordOn(Client client, String today)
    {
        var date = LocalDate.parse(today);
        service.setClock(clockAt(date));
        var security = byName(client, "daily");
        return service.getSnapshots(portfolioId, client, List.of(security)).dailyRecord(security).orElseThrow();
    }

    private static void assertMove(LazySecurityPerformanceRecord record, double percent, double gain)
    {
        assertThat(record.getTrueTimeWeightedRateOfReturn() * 100, is(closeTo(percent, 1e-6)));
        assertThat(record.getUnrealizedGainsOnHoldingsFifo().getAmount() / Values.Money.divider(),
                        is(closeTo(gain, 1e-6)));
    }

    /**
     * Saturday 2026-12-19: Friday's close (110) is stamped with Saturday as
     * the latest quote. Before: (Fri, Sat] = 0, or with a Saturday history
     * entry a move on a day without trading. After: Thu to Fri, +10%, once.
     */
    @Test
    public void testDailySaturdayWithFridayCloseStampedSaturday()
    {
        var client = dailyClient(new String[][] { { "2026-12-17", "100" }, { "2026-12-18", "110" } });
        byName(client, "daily").setLatest(new LatestSecurityPrice(LocalDate.parse("2026-12-19"),
                        Values.Quote.factorize(110)));

        assertMove(dailyRecordOn(client, "2026-12-19"), 10, 100);
    }

    /** The Saturday stamp is the only record of Friday's close. */
    @Test
    public void testDailySaturdayStampWithoutFridayInHistory()
    {
        var client = dailyClient(new String[][] { { "2026-12-17", "100" } });
        byName(client, "daily").setLatest(new LatestSecurityPrice(LocalDate.parse("2026-12-19"),
                        Values.Quote.factorize(110)));

        assertMove(dailyRecordOn(client, "2026-12-19"), 10, 100);
    }

    /** The stamp is also in the history (a feed that saves it): still once. */
    @Test
    public void testDailySaturdayStampInHistoryIsNotDoubleCounted()
    {
        var client = dailyClient(new String[][] { { "2026-12-17", "100" }, { "2026-12-18", "110" },
                        { "2026-12-19", "110" } });

        assertMove(dailyRecordOn(client, "2026-12-19"), 10, 100);
    }

    /** Monday holiday: Friday's move (105 vs 100), not 0. */
    @Test
    public void testDailyMondayHoliday()
    {
        var client = dailyClient(new String[][] { { "2026-12-10", "100" }, { "2026-12-11", "105" } });

        assertMove(dailyRecordOn(client, "2026-12-14"), 5, 50);
    }

    /** Crypto has weekend prices and keeps its real one-day change. */
    @Test
    public void testDailyCryptoOnSundayKeepsOneDay()
    {
        var client = dailyClient(new String[][] { { "2026-12-05", "90" }, { "2026-12-06", "92" },
                        { "2026-12-10", "98" }, { "2026-12-11", "100" }, { "2026-12-12", "102" },
                        { "2026-12-13", "104" } });

        assertMove(dailyRecordOn(client, "2026-12-13"), (104d / 102 - 1) * 100, 20);
        assertThat(SecurityPerformanceSnapshotCacheService.dailyInterval(byName(client, "daily"),
                        LocalDate.parse("2026-12-13")),
                        is(SecurityPerformanceSnapshotCacheService.dailyInterval(LocalDate.parse("2026-12-13"))));
    }

    /** A normal Wednesday with today's quote: (Tue, Wed], as before. */
    @Test
    public void testDailyWednesdayIsUnchanged()
    {
        var client = dailyClient(new String[][] { { "2026-12-14", "100" }, { "2026-12-15", "102" },
                        { "2026-12-16", "105" } });
        var today = LocalDate.parse("2026-12-16");

        assertThat(SecurityPerformanceSnapshotCacheService.dailyInterval(byName(client, "daily"), today),
                        is(SecurityPerformanceSnapshotCacheService.dailyInterval(today)));

        var record = dailyRecordOn(client, "2026-12-16");
        assertMove(record, (105d / 102 - 1) * 100, 30);
        // the same record as the bundle's own daily snapshot
        var bundle = service.getSnapshots(portfolioId, client, List.of(byName(client, "daily")));
        assertThat(record, is(sameInstance(bundle.daily().getRecord(byName(client, "daily")).orElseThrow())));
    }

    /** F1: quotes that stopped weeks ago are not today's change. */
    @Test
    public void testDailyStaleQuoteIsNotTodaysChange()
    {
        var client = dailyClient(new String[][] { { "2026-11-02", "100" }, { "2026-11-03", "110" } });
        var today = LocalDate.parse("2026-12-16");

        assertThat(SecurityPerformanceSnapshotCacheService.dailyInterval(byName(client, "daily"), today),
                        is(SecurityPerformanceSnapshotCacheService.dailyInterval(today)));
    }

    /** F2: Friday is a holiday, the Saturday stamp is Thursday's close. */
    @Test
    public void testDailyFridayHolidayWithSaturdayStamp()
    {
        var client = dailyClient(new String[][] { { "2026-12-09", "100" }, { "2026-12-10", "110" } });
        byName(client, "daily").setLatest(new LatestSecurityPrice(LocalDate.parse("2026-12-12"),
                        Values.Quote.factorize(110)));

        assertMove(dailyRecordOn(client, "2026-12-12"), 10, 100);
    }

    /** A price update that moves the last trading day rebuilds the windows. */
    @Test
    public void testDailyNewQuoteMovesTheLastTradingDay()
    {
        var client = dailyClient(new String[][] { { "2026-12-10", "100" }, { "2026-12-11", "105" } });
        assertMove(dailyRecordOn(client, "2026-12-14"), 5, 50);

        var security = byName(client, "daily");
        security.addPrice(new SecurityPrice(LocalDate.parse("2026-12-14"), Values.Quote.factorize(110)));
        service.handlePriceUpdate(portfolioId, List.of(security.getUUID()));

        var record = service.getSnapshots(portfolioId, client, List.of(security)).dailyRecord(security).orElseThrow();
        assertMove(record, (110d / 105 - 1) * 100, 50);
    }

    private static void assertSameApiFigures(SecurityPerformanceSnapshotBundle actual,
                    SecurityPerformanceSnapshotBundle expected, Security security)
    {
        assertSameFigures(actual.allTime(), expected.allTime(), security);
        assertSameFigures(actual.yearToDate(), expected.yearToDate(), security);
        assertSameFigures(actual.daily(), expected.daily(), security);

        assertThat(actual.allTime().getRecord(security).orElseThrow().getSumOfDividends(),
                        is(expected.allTime().getRecord(security).orElseThrow().getSumOfDividends()));
        assertThat(actual.daily().getRecord(security).orElseThrow().getTrueTimeWeightedRateOfReturn(),
                        is(expected.daily().getRecord(security).orElseThrow().getTrueTimeWeightedRateOfReturn()));
    }

    private static void assertSameFigures(LazySecurityPerformanceSnapshot actual,
                    LazySecurityPerformanceSnapshot expected, Security security)
    {
        LazySecurityPerformanceRecord a = actual.getRecord(security).orElseThrow();
        LazySecurityPerformanceRecord e = expected.getRecord(security).orElseThrow();

        assertThat(a.getSharesHeld(), is(e.getSharesHeld()));
        assertThat(a.getMarketValue(), is(e.getMarketValue()));
        assertThat(a.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        is(e.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED)));
        assertThat(a.getCapitalGainsOnHoldings(CostMethod.FIFO), is(e.getCapitalGainsOnHoldings(CostMethod.FIFO)));
    }
}
