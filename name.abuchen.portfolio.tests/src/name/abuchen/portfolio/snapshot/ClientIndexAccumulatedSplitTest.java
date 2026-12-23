package name.abuchen.portfolio.snapshot;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-426: the accumulated TTWROR split of ClientIndex
 * (/performanceCalculation accumulatedPerformance.*). The only difference of
 * the canary's rule (G-F10, INT-406) to main's is that the unrealized and
 * realized parts leave out their currency part. Without currency gains the
 * split must not move between the two code paths, with or without a short
 * cover; with currency gains the gap is exactly the currency part (see
 * {@link ClientIndexForexSplitTest}).
 * <p>
 * INT-439: the canary links each part growth weighted
 * ({@link PerformanceIndex#growthWeighted}); main chain-links each part on its
 * own ({@link #mainRule}). The money comparison here uses the canary's linking
 * on both sides, so it isolates G-F10; the parts summing to the total is
 * {@link ClientIndexAccumulatedPartsSumTest}.
 */
@SuppressWarnings("nls")
public class ClientIndexAccumulatedSplitTest
{
    private static final double EPSILON = 1e-12;

    /**
     * Main's rule, a copy of the loop in ClientIndex#calculate on main
     * (e239147e9, ClientIndex.java L124-147): the part's money change per day
     * over the previous day's valuation plus the inbound transferals,
     * chain-linked; the currency part stays in.
     */
    static double mainRule(long[] change, long[] totals, long[] inbound)
    {
        double accumulated = 0;
        long valuation = totals[0];
        for (int index = 1; index < totals.length; index++)
        {
            long base = valuation + inbound[index];
            if (base > 0)
            {
                double delta = (double) change[index] / (double) base;
                accumulated = ((accumulated + 1) * (delta + 1)) - 1;
            }
            valuation = totals[index];
        }
        return accumulated;
    }

    private static double last(double[] values)
    {
        return values[values.length - 1];
    }

    private static long sum(long[] values)
    {
        return Arrays.stream(values).skip(1).sum();
    }

    private static PerformanceIndex index(Client client, String start, String end)
    {
        var warnings = new ArrayList<Exception>();
        var index = PerformanceIndex.forClient(client, new TestCurrencyConverter(),
                        Interval.of(LocalDate.parse(start), LocalDate.parse(end)), warnings);
        assertThat(warnings.toString(), warnings.isEmpty(), is(true));
        return index;
    }

    private static void assertSplitMatchesMainsRule(PerformanceIndex index)
    {
        long[] totals = index.getTotals();
        long[] inbound = index.getInboundTransferals();

        // no currency gains: the currency part main kept in is 0
        assertThat(sum(index.getUnrealizedForexGains()), is(0L));
        assertThat(sum(index.getRealizedForexGains()), is(0L));
        assertThat(index.getFinalAccumulatedForexGainsPercentage(), closeTo(0, EPSILON));

        // INT-439: main's money rule (forex included) with the canary's
        // growth-weighted linking, as the Cross-check rows recompute it
        double[] accumulated = index.getAccumulatedPercentage();
        assertThat(index.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), closeTo(
                        last(PerformanceIndex.growthWeighted(index.getUnrealizedCapitalGains(), totals, inbound,
                                        accumulated)),
                        EPSILON));
        assertThat(index.getFinalAccumulatedRealizedCapitalGainsPercentage(), closeTo(
                        last(PerformanceIndex.growthWeighted(index.getRealizedCapitalGains(), totals, inbound,
                                        accumulated)),
                        EPSILON));
    }

    /**
     * A long position held through the period, no sale: no realized change,
     * no currency. Realized % is 0 on both rules and unrealized % is the same
     * on both. The only movement is the price, so unrealized % is also the
     * total TTWROR (10,000 to 10,500: +5 %), the parts add up to the total.
     */
    @Test
    public void periodWithoutRealizedChangeDoesNotMove()
    {
        var client = new Client();
        var security = new SecurityBuilder() //
                        .addPrice("2021-01-01", Values.Quote.factorize(100)) //
                        .addPrice("2021-02-01", Values.Quote.factorize(110)) //
                        .addPrice("2021-03-01", Values.Quote.factorize(105)) //
                        .addTo(client);
        var account = new AccountBuilder().deposit_("2021-01-01", Values.Amount.factorize(10000)).addTo(client);
        new PortfolioBuilder(account) //
                        .buy(security, "2021-01-01", Values.Share.factorize(100), Values.Amount.factorize(10000)) //
                        .addTo(client);

        var index = index(client, "2021-01-15", "2021-03-01");

        assertThat(sum(index.getRealizedCapitalGains()), is(0L));
        assertThat(index.getFinalAccumulatedRealizedCapitalGainsPercentage(), closeTo(0, EPSILON));
        assertSplitMatchesMainsRule(index);

        assertThat(index.getFinalAccumulatedPercentage(), closeTo(0.05, 1e-9));
        assertThat(index.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), closeTo(0.05, 1e-9));
    }

    /**
     * A short sold inside the period and bought back by a stop-loss at a
     * higher price (as the user's SPXW covers in Nov 2026). The canary books
     * the cover against realized (proceeds 10,000 less the cover 11,000 =
     * -1,000; no unrealized). Main booked the buy-back as a lot, so its
     * realized money differs, but over the same money both rules give the
     * same realized %: the short cover changes the split only through its
     * money value, and the % moves in the direction of the money.
     */
    @Test
    public void shortCoverMovesTheSplitOnlyThroughItsMoney()
    {
        var client = new Client();
        var security = new SecurityBuilder() //
                        .addPrice("2021-01-01", Values.Quote.factorize(100)) //
                        .addPrice("2021-02-10", Values.Quote.factorize(110)) //
                        .addPrice("2021-03-01", Values.Quote.factorize(120)) //
                        .addTo(client);
        var account = new AccountBuilder().deposit_("2021-01-01", Values.Amount.factorize(10000)).addTo(client);
        new PortfolioBuilder(account) //
                        .sell(security, "2021-01-20", Values.Share.factorize(100), Values.Amount.factorize(10000)) //
                        .buy(security, "2021-02-10", Values.Share.factorize(100), Values.Amount.factorize(11000)) //
                        .addTo(client);

        var index = index(client, "2021-01-15", "2021-03-01");

        assertThat(sum(index.getRealizedCapitalGains()), is(Values.Amount.factorize(-1000)));
        assertThat(sum(index.getUnrealizedCapitalGains()), is(0L));
        assertSplitMatchesMainsRule(index);

        assertThat(index.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), closeTo(0, EPSILON));
        assertThat(index.getFinalAccumulatedRealizedCapitalGainsPercentage(), lessThan(0.0));
    }

    /**
     * The shared helper is main's loop: same value for any series.
     */
    @Test
    public void chainLinkIsMainsLoop()
    {
        long[] totals = { 1000, 1100, 0, 0, 900, 950 };
        long[] inbound = { 0, 0, 0, 0, 500, 0 };
        long[] change = { 7, 100, -50, 25, 30, 50 };

        var linked = PerformanceIndex.chainLink(change, totals, inbound);

        assertThat(linked[0], is(0.0));
        assertThat(linked[linked.length - 1], closeTo(mainRule(change, totals, inbound), EPSILON));
        assertThat(linked[1], closeTo(0.1, EPSILON));
        // day 3: base 0 + 0 is not positive, the value carries over (its
        // change of 25 is ignored, as in main's loop)
        assertThat(linked[3], is(linked[2]));
        // day 4: base 0 + 500 > 0 again
        assertThat(linked[4], closeTo((linked[3] + 1) * (1 + 30 / 500d) - 1, EPSILON));
    }
}
