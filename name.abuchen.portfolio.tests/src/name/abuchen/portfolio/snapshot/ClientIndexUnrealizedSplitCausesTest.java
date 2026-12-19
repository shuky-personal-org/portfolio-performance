package name.abuchen.portfolio.snapshot;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThan;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-430: why stable's 2025 accumulated unrealized % (6.644 %) differs from
 * the Cross-check's recompute of "main's rule" (9.992 %), and how the
 * stable-to-canary gap (-1.017 pp) splits into two causes:
 * <ol>
 * <li>(a) G-F10: the currency part is subtracted from the unrealized % (the
 * forex % reports it);</li>
 * <li>(b) the daily forex fixes (#71, INT-398, INT-421): the canary's
 * DailyCapitalGainsCalculation values each day's holding at that day's
 * exchange rate, while main's values every day at the rate of the interval
 * end, so main's daily unrealized money carries a different (smaller, in
 * this scenario no) currency part per day.</li>
 * </ol>
 * The Cross-check's "main's rule" row therefore is main's % rule over the
 * canary's money, not what stable serves. {@link MainDaily} is a faithful copy
 * of main's calculateCurrentGain/calculateCurrentFxGain (e239147e9,
 * DailyCapitalGainsCalculation L326-358) for a buy-and-hold position.
 */
@SuppressWarnings("nls")
public class ClientIndexUnrealizedSplitCausesTest
{
    /** Main's per-day unrealized gain and currency gain of one long lot. */
    private static final class MainDaily
    {
        final long[] unrealized;
        final long[] forex;

        MainDaily(TestCurrencyConverter converter, LocalDate start, int days, LocalDate end, long costEur,
                        long usdValue)
        {
            unrealized = new long[days];
            forex = new long[days];
            long previousGain = 0;
            long previousFx = 0;
            for (int i = 0; i < days; i++)
            {
                LocalDate day = start.plusDays(i);

                // main: the lot is valued at the rate of the interval END on
                // every day (L334)
                long current = converter.convert(end, Money.of(CurrencyUnit.USD, usdValue)).getAmount();
                long gain = current - costEur;
                unrealized[i] = gain - previousGain;
                previousGain = gain;

                // main: the cost converted to USD at the buy date, back at
                // the rate of the day (L343-352)
                long fx = converter.convert(day, Money.of(CurrencyUnit.USD,
                                converter.with(CurrencyUnit.USD).convert(start, Money.of(CurrencyUnit.EUR, costEur))
                                                .getAmount()))
                                .getAmount() - costEur;
                forex[i] = fx - previousFx;
                previousFx = fx;
            }
        }
    }

    @Test
    public void unrealizedGapSplitsIntoDoubleCountAndDailyForexFixes()
    {
        var client = new Client();
        var security = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-02", Values.Quote.factorize(100)) //
                        .addTo(client);

        var portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        long costEur = Values.Amount.factorize(830.36);
        long usd = Values.Amount.factorize(1000);
        var tx = new PortfolioTransaction(LocalDate.parse("2015-01-02").atStartOfDay(), CurrencyUnit.EUR, costEur,
                        security, Values.Share.factorize(10), PortfolioTransaction.Type.BUY, 0, 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, Money.of(CurrencyUnit.EUR, costEur),
                        Money.of(CurrencyUnit.USD, usd), BigDecimal.valueOf(1 / 1.2043)));
        portfolio.addTransaction(tx);

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var start = LocalDate.parse("2015-01-02");
        var end = LocalDate.parse("2015-01-16");
        var index = PerformanceIndex.forClient(client, converter, Interval.of(start, end), new ArrayList<>());

        long[] totals = index.getTotals();
        long[] inbound = index.getInboundTransferals();
        var main = new MainDaily(converter, start, totals.length, end, costEur, usd);

        // the canary's money: price flat, so the whole gain is currency
        long[] canaryUnrealized = index.getUnrealizedCapitalGains();
        long[] canaryForex = index.getUnrealizedForexGains();

        // same total money on both daily calculations (what the Deep compare
        // saw: "the money and forex % match")
        long mainTotal = Arrays.stream(main.unrealized).sum();
        long canaryTotal = Arrays.stream(canaryUnrealized).sum();
        assertThat((double) mainTotal, closeTo(canaryTotal, 2));
        assertThat((double) mainTotal, greaterThan(0.0));

        // what stable serves: main's rule over main's own daily money
        double stable = ClientIndexAccumulatedSplitTest.mainRule(main.unrealized, totals, inbound);
        // what the Cross-check row recomputes: main's rule over the CANARY's money
        double mainsRuleOnCanaryMoney = ClientIndexAccumulatedSplitTest.mainRule(canaryUnrealized, totals, inbound);
        // what the canary serves: its money minus the currency part
        double canary = index.getFinalAccumulatedUnrealizedCapitalGainsPercentage();

        // main books the whole currency move on the first day (valued at the
        // end rate from day 0), and the % loop starts at day 1: stable's
        // unrealized % carries none of it here
        assertThat(stable, closeTo(0.0, 1e-9));
        assertThat(mainsRuleOnCanaryMoney, greaterThan(0.03));
        assertThat(canary, closeTo(0.0, 1e-3));

        double doubleCount = canary - mainsRuleOnCanaryMoney; // (a) G-F10
        double dailyForexFixes = mainsRuleOnCanaryMoney - stable; // (b)
        assertThat(doubleCount, lessThan(0.0));
        assertThat(dailyForexFixes, greaterThan(0.0));
        // the two causes add up to the stable-to-canary gap
        assertThat(doubleCount + dailyForexFixes, closeTo(canary - stable, 1e-12));
        // (a) is exactly the currency part main's rule would have kept in
        assertThat(-doubleCount, closeTo(
                        ClientIndexAccumulatedSplitTest.mainRule(canaryForex, totals, inbound), 1e-3));
    }
}
