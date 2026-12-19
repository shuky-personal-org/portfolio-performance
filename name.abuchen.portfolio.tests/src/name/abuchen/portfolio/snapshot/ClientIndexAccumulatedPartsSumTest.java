package name.abuchen.portfolio.snapshot;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.AccountTransferEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-439 (user decision 2026-12-19): the accumulated TTWROR parts
 * (unrealized, realized, forex, earnings, fees and taxes) add up exactly to
 * the total, and the annualized parts to the annualized total, for every
 * period. Each day's part return is weighted by the growth of the total so
 * far ({@link PerformanceIndex#growthWeighted}); fees and taxes are a part of
 * their own. Worked example: evidence/performance-split-explained.md of
 * Epic EP-11.
 */
@SuppressWarnings("nls")
public class ClientIndexAccumulatedPartsSumTest
{
    private static final double EXACT = 1e-9;

    private static long[] cents(double... amounts)
    {
        return Arrays.stream(amounts).mapToLong(Values.Amount::factorize).toArray();
    }

    /** the total's accumulated TTWROR per day, as ClientIndex#calculate */
    private static double[] accumulated(long[] totals, long[] inbound, long[] outbound)
    {
        var result = new double[totals.length];
        for (int i = 1; i < totals.length; i++)
        {
            long base = totals[i - 1] + inbound[i];
            double delta = base == 0 ? 0 : (double) (totals[i] + outbound[i]) / (double) base - 1;
            result[i] = (result[i - 1] + 1) * (delta + 1) - 1;
        }
        return result;
    }

    private static double last(double[] values)
    {
        return values[values.length - 1];
    }

    private static double partsSum(PerformanceIndex index)
    {
        return index.getFinalAccumulatedUnrealizedCapitalGainsPercentage()
                        + index.getFinalAccumulatedRealizedCapitalGainsPercentage()
                        + index.getFinalAccumulatedForexGainsPercentage()
                        + index.getFinalAccumulatedEarningsPercentage()
                        + index.getFinalAccumulatedFeesAndTaxesPercentage();
    }

    private static double partsSumAnnualized(PerformanceIndex index)
    {
        return index.getFinalAccumulatedUnrealizedCapitalGainsAnnualizedPercentage()
                        + index.getFinalAccumulatedRealizedCapitalGainsAnnualizedPercentage()
                        + index.getFinalAccumulatedForexGainsAnnualizedPercentage()
                        + index.getFinalAccumulatedEarningsAnnualizedPercentage()
                        + index.getFinalAccumulatedFeesAndTaxesAnnualizedPercentage();
    }

    private static void assertPartsAddUp(PerformanceIndex index)
    {
        String label = index.getActualInterval().toString();
        assertThat(label, partsSum(index), closeTo(index.getFinalAccumulatedPercentage(), EXACT));
        double annualized = index.getFinalAccumulatedAnnualizedPercentage();
        assertThat(label, partsSumAnnualized(index), closeTo(annualized, EXACT * Math.max(1, Math.abs(annualized))));

        // INT-439 (2026-12-20): the fees and taxes part holds only fees and
        // taxes; what is left over (rounding, trade rates) is at most 1e-6
        // of the portfolio
        long[] change = index.getFeesAndTaxesChange();
        long[] money = index.getFeesAndTaxesMoney();
        var rest = new long[change.length];
        for (int i = 1; i < change.length; i++)
            rest[i] = change[i] + money[i];
        double restPart = last(PerformanceIndex.growthWeighted(rest, index.getTotals(),
                        index.getInboundTransferals(), index.getAccumulatedPercentage()));
        assertThat(label + " rest in fees and taxes", Math.abs(restPart), lessThan(1e-6));
    }

    private static PerformanceIndex index(Client client, CurrencyConverter converter, String start, String end)
    {
        var warnings = new ArrayList<Exception>();
        var index = PerformanceIndex.forClient(client, converter,
                        Interval.of(LocalDate.parse(start), LocalDate.parse(end)), warnings);
        assertThat(warnings.toString(), warnings.isEmpty(), is(true));
        return index;
    }

    /**
     * The worked example of evidence/performance-split-explained.md (USD
     * base, one EUR stock, start value 1,000). Day 1: price +20, currency
     * +10. Day 2 (start 1,030): price +10.30, dividend 6, fee 2. Total
     * 4.430%. Before INT-439 (each part chain-linked on its own, no fees and
     * taxes part) the parts were unrealized 3.020 + forex 1.000 + earnings
     * 0.583 = 4.603%; now unrealized 3.030 + forex 1.000 + earnings 0.600 +
     * fees and taxes -0.200 = 4.430%. The fees and taxes money is derived
     * by {@link ClientIndex#feesAndTaxesChange} from the day changes.
     */
    @Test
    public void workedExampleAddsUpTo4430()
    {
        long[] totals = cents(1000, 1030, 1044.30);
        long[] inbound = cents(0, 0, 0);
        long[] outbound = cents(0, 0, 0);
        long[] unrealized = cents(0, 20, 10.30); // without its currency part
        long[] forex = cents(0, 10, 0);
        long[] earnings = cents(0, 0, 6);
        long[] realized = cents(0, 0, 0);
        // derived by ClientIndex's rule (the rest of the day change), not fed
        // in: day 2 changes by 14.30 = 10.30 + 6 - 2, so the part is the fee
        long[] feesAndTaxes = ClientIndex.feesAndTaxesChange(totals, inbound, outbound, unrealized, realized, forex,
                        earnings);
        assertThat(Arrays.equals(feesAndTaxes, cents(0, 0, -2)), is(true));
        double[] acc = accumulated(totals, inbound, outbound);

        assertThat(last(acc), closeTo(0.0443, 1e-12));

        double u = last(PerformanceIndex.growthWeighted(unrealized, totals, inbound, acc));
        double f = last(PerformanceIndex.growthWeighted(forex, totals, inbound, acc));
        double e = last(PerformanceIndex.growthWeighted(earnings, totals, inbound, acc));
        double t = last(PerformanceIndex.growthWeighted(feesAndTaxes, totals, inbound, acc));

        assertThat(u, closeTo(0.0303, 1e-12));
        assertThat(f, closeTo(0.0100, 1e-12));
        assertThat(e, closeTo(0.0060, 1e-12));
        assertThat(t, closeTo(-0.0020, 1e-12));
        assertThat(u + f + e + t, closeTo(0.0443, 1e-12));

        // before: chain-linked on its own, no fees and taxes part: 4.603%
        double before = last(PerformanceIndex.chainLink(unrealized, totals, inbound))
                        + last(PerformanceIndex.chainLink(forex, totals, inbound))
                        + last(PerformanceIndex.chainLink(earnings, totals, inbound));
        assertThat(last(PerformanceIndex.chainLink(unrealized, totals, inbound)), closeTo(0.0302, 1e-12));
        assertThat(before, closeTo(0.04603, 1e-5));
    }

    /**
     * Cash only, a fee and a tax in the period, nothing else moves: the
     * whole (negative) total is the fees and taxes part. -100 / 10,000 = -1%,
     * then -50 / 9,900 weighted by 0.99 = -0.5%: -1.5%.
     */
    @Test
    public void periodWithFeesAndTaxesOnly()
    {
        var client = new Client();
        new AccountBuilder() //
                        .deposit_("2021-01-01", Values.Amount.factorize(10000)) //
                        .fees____("2021-01-05", Values.Amount.factorize(100)) //
                        .tax_____("2021-01-10", Values.Amount.factorize(50)) //
                        .addTo(client);

        var index = index(client, new TestCurrencyConverter(), "2021-01-02", "2021-01-31");

        assertThat(index.getFinalAccumulatedPercentage(), closeTo(-0.015, 1e-12));
        assertThat(index.getFinalAccumulatedFeesAndTaxesPercentage(), closeTo(-0.015, 1e-12));
        assertThat(index.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), is(0.0));
        assertThat(index.getFinalAccumulatedRealizedCapitalGainsPercentage(), is(0.0));
        assertThat(index.getFinalAccumulatedForexGainsPercentage(), is(0.0));
        assertThat(index.getFinalAccumulatedEarningsPercentage(), is(0.0));
        assertThat(Arrays.stream(index.getFeesAndTaxesChange()).sum(), is(Values.Amount.factorize(-150)));
        assertThat(Arrays.stream(index.getFeesAndTaxesMoney()).sum(), is(Values.Amount.factorize(150)));
        assertPartsAddUp(index);
    }

    /**
     * A USD stock in a EUR client while EUR/USD moves every day (Jan 2015 of
     * the test converter), its price moves too, with a dividend and a fee: forex and unrealized are both non-zero and the five parts add up
     * to the total.
     */
    @Test
    public void periodWithCurrencyMoves()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        var security = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-02", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-07", Values.Quote.factorize(104)) //
                        .addPrice("2015-01-12", Values.Quote.factorize(101)) //
                        .addPrice("2015-01-15", Values.Quote.factorize(107)) //
                        .addTo(client);

        // the lot is bought on the first day of the period (no cash
        // account debit, as ClientIndexUnrealizedSplitCausesTest); a fee and
        // a dividend inside the period
        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .fees____("2015-01-08", Values.Amount.factorize(5)) //
                        .dividend("2015-01-09", Values.Amount.factorize(12), security) //
                        .addTo(client);
        var portfolio = new PortfolioBuilder(account).addTo(client);

        long costEur = Values.Amount.factorize(830.36);
        long usd = Values.Amount.factorize(1000);
        var tx = new PortfolioTransaction(LocalDate.parse("2015-01-02").atStartOfDay(), CurrencyUnit.EUR, costEur,
                        security, Values.Share.factorize(10), PortfolioTransaction.Type.BUY, 0, 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, Money.of(CurrencyUnit.EUR, costEur),
                        Money.of(CurrencyUnit.USD, usd), BigDecimal.valueOf(1 / 1.2043)));
        portfolio.addTransaction(tx);

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var index = index(client, converter, "2015-01-02", "2015-01-16");

        assertThat(index.getFinalAccumulatedForexGainsPercentage(), not(closeTo(0, 1e-6)));
        assertThat(index.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), not(closeTo(0, 1e-6)));
        assertThat(index.getFinalAccumulatedEarningsPercentage(), greaterThan(0.0));
        assertPartsAddUp(index);

        // every sub-period adds up as well (D1, a week, the rest)
        assertPartsAddUp(index(client, converter, "2015-01-08", "2015-01-09"));
        assertPartsAddUp(index(client, converter, "2015-01-02", "2015-01-12"));
        assertPartsAddUp(index(client, converter, "2015-01-09", "2015-01-16"));
    }

    /**
     * A falling stock, a sale at a loss, a fee and a deposit in the middle of
     * the period: the total is negative and the parts still add up, for
     * several periods (D1, YTD-like, 1Y, since inception, a past year).
     */
    @Test
    public void negativeTotalPeriod()
    {
        var client = new Client();
        var security = new SecurityBuilder() //
                        .addPrice("2020-01-01", Values.Quote.factorize(100)) //
                        .addPrice("2020-06-01", Values.Quote.factorize(120)) //
                        .addPrice("2021-01-04", Values.Quote.factorize(90)) //
                        .addPrice("2021-03-01", Values.Quote.factorize(80)) //
                        .addPrice("2021-03-02", Values.Quote.factorize(78)) //
                        .addPrice("2021-06-01", Values.Quote.factorize(70)) //
                        .addTo(client);
        var account = new AccountBuilder() //
                        .deposit_("2020-01-01", Values.Amount.factorize(10000)) //
                        .deposit_("2021-04-01", Values.Amount.factorize(1000)) //
                        .fees____("2021-05-01", Values.Amount.factorize(25)) //
                        .interest("2021-05-15", Values.Amount.factorize(3)) //
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .buy(security, "2020-01-01", Values.Share.factorize(100), Values.Amount.factorize(10000)) //
                        .sell(security, "2021-03-01", Values.Share.factorize(20), Values.Amount.factorize(1600),
                                        Values.Amount.factorize(10)) //
                        .addTo(client);

        var converter = new TestCurrencyConverter();
        var year = index(client, converter, "2020-12-31", "2021-06-30");
        assertThat(year.getFinalAccumulatedPercentage(), lessThan(0.0));
        assertThat(year.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), lessThan(0.0));
        assertThat(year.getFinalAccumulatedRealizedCapitalGainsPercentage(), lessThan(0.0));
        assertThat(year.getFinalAccumulatedFeesAndTaxesPercentage(), lessThan(0.0));
        assertPartsAddUp(year);

        assertPartsAddUp(index(client, converter, "2021-03-01", "2021-03-02")); // D1
        assertPartsAddUp(index(client, converter, "2020-06-30", "2021-06-30")); // 1Y
        assertPartsAddUp(index(client, converter, "2019-12-31", "2021-06-30")); // since inception
        assertPartsAddUp(index(client, converter, "2019-12-31", "2020-12-31")); // a past year
    }

    /**
     * The annualization rule: each part times totalAnnualized / total; with
     * a total of 0 the limit 365 / days.
     */
    @Test
    public void annualizedPartsUseTheTotalsRatio()
    {
        var client = new Client();
        new AccountBuilder() //
                        .deposit_("2021-01-01", Values.Amount.factorize(10000)) //
                        .interest("2021-02-01", Values.Amount.factorize(100)) //
                        .fees____("2021-03-01", Values.Amount.factorize(50)) //
                        .addTo(client);

        // +1%, then -50 / 10,100: total +0.5%
        var index = index(client, new TestCurrencyConverter(), "2020-12-31", "2021-12-31");
        assertThat(index.getFinalAccumulatedPercentage(), closeTo(0.005, 1e-12));
        double factor = index.getFinalAccumulatedAnnualizedPercentage() / index.getFinalAccumulatedPercentage();
        assertThat(index.getFinalAccumulatedEarningsAnnualizedPercentage(),
                        closeTo(index.getFinalAccumulatedEarningsPercentage() * factor, 1e-12));
        assertThat(index.getFinalAccumulatedFeesAndTaxesAnnualizedPercentage(),
                        closeTo(index.getFinalAccumulatedFeesAndTaxesPercentage() * factor, 1e-12));
        assertPartsAddUp(index);
    }

    /**
     * +1% interest, then a fee of exactly the interest: the total is 0, the
     * parts are not (+1% and -1%); the annualized parts use the limit 365 /
     * days and still add up to the annualized total (0).
     */
    @Test
    public void zeroTotalWithNonZeroParts()
    {
        var client = new Client();
        new AccountBuilder() //
                        .deposit_("2021-01-01", Values.Amount.factorize(10000)) //
                        .interest("2021-02-01", Values.Amount.factorize(100)) //
                        .fees____("2021-03-01", Values.Amount.factorize(100)) //
                        .addTo(client);

        var index = index(client, new TestCurrencyConverter(), "2020-12-31", "2021-12-31");
        assertThat(index.getFinalAccumulatedPercentage(), closeTo(0, 1e-12));
        assertThat(index.getFinalAccumulatedEarningsPercentage(), closeTo(0.01, 1e-12));
        assertThat(index.getFinalAccumulatedFeesAndTaxesPercentage(), closeTo(-0.01, 1e-12));
        assertPartsAddUp(index);
    }

    /**
     * INT-439 (user decision 2026-12-20): currency gains on cash count in
     * forex. A EUR client with only a USD account holding 1,000 USD, no
     * trades, while EUR/USD moves every day (Jan 2015 of the test
     * converter): the whole total is the forex part, fees and taxes are 0.
     * 1,000 USD at 1.2043 is 830.36 EUR on 2015-01-02 and at 1.1588 is 862.96
     * EUR on 2015-01-16: total 862.96 / 830.36 - 1 = 3.926%.
     */
    @Test
    public void cashInForeignCurrencyCountsInForex()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        new AccountBuilder(CurrencyUnit.USD) //
                        .deposit_("2015-01-01", Values.Amount.factorize(1000)) //
                        .addTo(client);

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var index = index(client, converter, "2015-01-02", "2015-01-16");

        assertThat(index.getTotals()[0], is(Values.Amount.factorize(830.36)));
        assertThat(index.getTotals()[index.getTotals().length - 1], is(Values.Amount.factorize(862.96)));
        assertThat(index.getFinalAccumulatedPercentage(), closeTo(862.96 / 830.36 - 1, 1e-12));
        assertThat(index.getFinalAccumulatedForexGainsPercentage(),
                        closeTo(index.getFinalAccumulatedPercentage(), EXACT));
        assertThat(index.getFinalAccumulatedFeesAndTaxesPercentage(), is(0.0));
        assertThat(index.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), is(0.0));
        assertThat(index.getFinalAccumulatedRealizedCapitalGainsPercentage(), is(0.0));
        assertThat(index.getFinalAccumulatedEarningsPercentage(), is(0.0));
        assertThat(Arrays.stream(index.getCashForexGains()).sum(), is(Values.Amount.factorize(862.96) - Values.Amount.factorize(830.36)));
        assertThat(Arrays.stream(index.getFeesAndTaxesChange()).allMatch(v -> v == 0), is(true));
        assertPartsAddUp(index);
    }

    /**
     * A transfer between currencies at a rate other than the day's: 1,000 EUR
     * exchanged into 1,300 USD on 2015-01-05 (day rate 1.1915, so 1,300 USD
     * are 1,091.06 EUR), then the USD move with EUR/USD. The 91.06 EUR gain of
     * the exchange and the rate moves after it are forex; fees and taxes stay
     * 0.
     */
    @Test
    public void transferBetweenCurrenciesCountsInForex()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        var eur = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2015-01-01", Values.Amount.factorize(1000)) //
                        .addTo(client);
        var usd = new AccountBuilder(CurrencyUnit.USD).addTo(client);

        var entry = new AccountTransferEntry(eur, usd);
        entry.setDate(LocalDateTime.parse("2015-01-05T00:00"));
        entry.getSourceTransaction().setMonetaryAmount(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(1000)));
        entry.getTargetTransaction().setMonetaryAmount(Money.of(CurrencyUnit.USD, Values.Amount.factorize(1300)));
        entry.insert();

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var index = index(client, converter, "2015-01-02", "2015-01-16");

        long gain = converter.convert(LocalDate.parse("2015-01-05"),
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(1300))).getAmount()
                        - Values.Amount.factorize(1000);
        assertThat(index.getCashForexGains()[3], is(gain));
        assertThat(index.getFinalAccumulatedPercentage(), greaterThan(0.0));
        assertThat(index.getFinalAccumulatedForexGainsPercentage(),
                        closeTo(index.getFinalAccumulatedPercentage(), EXACT));
        assertThat(Arrays.stream(index.getFeesAndTaxesChange()).allMatch(v -> v == 0), is(true));
        assertPartsAddUp(index);
    }
}
