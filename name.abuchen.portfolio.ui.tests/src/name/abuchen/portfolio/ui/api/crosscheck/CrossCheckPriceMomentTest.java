package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.LatestSecurityPrice;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot.CategoryType;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceSnapshot;
import name.abuchen.portfolio.ui.api.crosscheck.RowCollector.Key;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-421 (b), (c): on the canary, RedisPriceUpdateListener applies live
 * prices to the open client while the cross-check runs. A price that changes
 * between the upstream and the fork calculation of the same comparison made
 * the since-inception unrealized gains (-130.39) and a widget's final value
 * (-17.26) differ although both paths calculate the same. A comparison is now
 * run again when a price changed under it, so both sides use one price
 * moment; a comparison whose prices never settle is labelled.
 */
@SuppressWarnings("nls")
public class CrossCheckPriceMomentTest
{
    private static final LocalDate TODAY = LocalDate.now();
    private static final Interval INCEPTION = Interval.of(TODAY.minusDays(40), TODAY);

    private static Client client()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        Security security = new SecurityBuilder() //
                        .addPrice(TODAY.minusDays(39).toString(), Values.Quote.factorize(100)) //
                        .addPrice(TODAY.minusDays(1).toString(), Values.Quote.factorize(120)) //
                        .addTo(client);
        security.setName("Live stock");
        var account = new AccountBuilder().deposit_(TODAY.minusDays(39).toString(), Values.Amount.factorize(10000))
                        .addTo(client);
        new PortfolioBuilder(account)
                        .buy(security, TODAY.minusDays(39).toString(), Values.Share.factorize(10),
                                        Values.Amount.factorize(1000))
                        .addTo(client);
        return client;
    }

    /** a live price update as RedisPriceUpdateListener applies it */
    private static void tick(Client client, double price)
    {
        client.getSecurities().get(0).setLatest(new LatestSecurityPrice(TODAY, Values.Quote.factorize(price)));
    }

    /**
     * The performance comparison in small: upstream's lazy records first,
     * then the fork's /performanceCalculation (ClientPerformanceSnapshot);
     * the listener applies a price in between while {@code ticks} counts
     * down.
     */
    private static void compare(Client client, RowCollector rows, AtomicInteger ticks)
    {
        var converter = new CurrencyConverterImpl(new ExchangeRateProviderFactory(client), client.getBaseCurrency());
        double upstream = LazySecurityPerformanceSnapshot.create(client, converter, INCEPTION).getRecords().stream()
                        .mapToLong(r -> r.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains().getAmount())
                        .sum() / Values.Amount.divider();

        if (ticks.getAndDecrement() > 0)
            tick(client, 120 + ticks.get() + 1);

        var cps = new ClientPerformanceSnapshot(client, converter, INCEPTION, true);
        double fork = (cps.getValue(CategoryType.CAPITAL_GAINS).getAmount()
                        + cps.getValue(CategoryType.FOREX_CAPITAL_GAINS).getAmount()) / Values.Amount.divider();

        rows.compare(new Key(CrossCheckService.AREA_PERFORMANCE, null, "portfolio", "fifo.unrealizedCapitalGains",
                        "SINCE_INCEPTION"), fork, upstream, RowCollector.WHOLE);
    }

    private static CrossCheckRow row(List<CrossCheckRow> rows, String area)
    {
        return rows.stream().filter(r -> area.equals(r.getArea())).findFirst().orElseThrow();
    }

    @Test
    public void aPriceChangeDuringTheComparisonIsRunAgain()
    {
        Client client = client();
        var ticks = new AtomicInteger(1);

        var rows = CrossCheckService.atOnePriceMoment(client, "performance SINCE_INCEPTION",
                        r -> compare(client, r, ticks));

        // the first run (a price arrived between the two sides) was dropped
        var performance = rows.stream().filter(r -> CrossCheckService.AREA_PERFORMANCE.equals(r.getArea())).toList();
        assertThat(rows.toString(), performance.size(), is(1));
        assertThat(performance.get(0).toString(), performance.get(0).getStatus(), is(CrossCheckRow.MATCH));

        var diagnostics = row(rows, CrossCheckService.AREA_DIAGNOSTICS);
        assertThat(diagnostics.getReason(), containsString("run 2 times"));
    }

    @Test
    public void pricesThatNeverSettleAreLabelled()
    {
        Client client = client();
        var ticks = new AtomicInteger(1000);

        var rows = CrossCheckService.atOnePriceMoment(client, "performance SINCE_INCEPTION",
                        r -> compare(client, r, ticks));

        var performance = row(rows, CrossCheckService.AREA_PERFORMANCE);
        assertThat(performance.getStatus(), is(CrossCheckRow.MISMATCH));
        assertThat(performance.getReason(), containsString("the price of Live stock changed during this comparison"));

        var diagnostics = row(rows, CrossCheckService.AREA_DIAGNOSTICS);
        assertThat(diagnostics.getReason(), containsString(CrossCheckService.PRICE_MOMENT_ATTEMPTS + " attempts"));
    }

    @Test
    public void withoutPriceChangesTheComparisonRunsOnce()
    {
        Client client = client();
        var ticks = new AtomicInteger(0);

        var rows = CrossCheckService.atOnePriceMoment(client, "performance SINCE_INCEPTION",
                        r -> compare(client, r, ticks));

        assertThat(rows.toString(), rows.size(), is(1));
        assertThat(rows.get(0).getStatus(), is(CrossCheckRow.MATCH));
    }
}
