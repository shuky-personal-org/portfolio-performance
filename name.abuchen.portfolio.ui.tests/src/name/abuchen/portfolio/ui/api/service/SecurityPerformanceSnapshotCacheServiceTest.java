package name.abuchen.portfolio.ui.api.service;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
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

        var before = service.getSnapshots(portfolioId, client, List.of(stock, other));
        var marketValueBefore = before.allTime().getRecord(stock).orElseThrow().getMarketValue();

        stock.addPrice(new SecurityPrice(LocalDate.now(), Values.Quote.factorize(130)));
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
