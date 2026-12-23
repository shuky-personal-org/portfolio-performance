package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * The fork's own FIFO ({@link DailyCapitalGainsCalculation}, used by the
 * ClientIndex capital gains series of the charts) gets the fixes that upstream
 * made to {@link CapitalGainsCalculation} (EP-11 R10.2b, INT-390). Each test
 * fails without the fix.
 */
@SuppressWarnings("nls")
public class DailyCapitalGainsCalculationUpstreamFixesTest
{
    private static PortfolioTransaction tx(PortfolioTransaction.Type type, Security security, String date,
                    double shares, Money amount, Money forex, double exchangeRate)
    {
        var tx = new PortfolioTransaction(LocalDate.parse(date).atStartOfDay(), amount.getCurrencyCode(),
                        amount.getAmount(), security, Values.Share.factorize(shares), type, 0, 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, amount, forex, BigDecimal.valueOf(exchangeRate)));
        return tx;
    }

    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static Money usd(double amount)
    {
        return Money.of(CurrencyUnit.USD, Values.Amount.factorize(amount));
    }

    private static Money sumOfUnrealizedForexGains(DailyCapitalGainsCalculation calculation, String currency)
    {
        long sum = calculation.getDatesWithUnrealizedGains().stream()
                        .mapToLong(date -> calculation.getUnrealizedForexGains(date).getAmount()).sum();
        return Money.of(currency, sum);
    }

    /**
     * 2566fd355 (FIFO uses the transaction exchange rate): a USD security
     * bought and sold from a EUR account, each trade with its own exchange
     * rate, reported in USD. The cost and the proceeds are the USD amounts of
     * the trades, not the EUR amounts converted with the rate of the day.
     * Before: 1,100 EUR x 1.1813 - 1,000 EUR x 1.2043 = USD 95.13.
     */
    @Test
    public void realizedGainsUseTheExchangeRateOfTheTrades()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.USD);

        var security = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-02", Values.Quote.factorize(125)) //
                        .addPrice("2015-01-09", Values.Quote.factorize(137.5)) //
                        .addTo(client);

        Portfolio portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, security, "2015-01-02", 10, eur(1000), usd(1250),
                        0.8));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.SELL, security, "2015-01-09", 10, eur(1100),
                        usd(1375), 0.8));

        var calculation = new DailyCapitalGainsCalculation(client, new TestCurrencyConverter(CurrencyUnit.USD),
                        Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16")));
        calculation.calculate();

        // 1,375 - 1,250
        assertThat(calculation.getTotalRealizedGains(), is(usd(125)));
        assertThat(calculation.getTotalUnrealizedGains(), is(usd(0)));
    }

    /**
     * 2566fd355 (FIFO uses the transaction exchange rate): the currency gains
     * of a USD security bought from a EUR account (reported in EUR) start from
     * the USD amount of the purchase, not from the EUR cost converted back
     * with the rate of the day. Realized: the sold half cost USD 500 = EUR 400
     * and is sold at the rate of the sale (0.9): 450 - 400 = EUR 50 (before:
     * EUR 7.79). Unrealized: the other half (USD 500) at the rate of
     * 2015-01-16 (1 / 1.1588): 431.48 - 400 = EUR 31.48 (before: EUR 15.71).
     */
    @Test
    public void forexGainsUseTheExchangeRateOfTheTrades()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var security = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-02", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-09", Values.Quote.factorize(110)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(112)) //
                        .addTo(client);

        Portfolio portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, security, "2015-01-02", 10, eur(800), usd(1000),
                        0.8));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.SELL, security, "2015-01-09", 5, eur(495), usd(550),
                        0.9));

        var calculation = new DailyCapitalGainsCalculation(client, new TestCurrencyConverter(CurrencyUnit.EUR),
                        Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16")));
        calculation.calculate();

        // the EUR amounts are unchanged: 495 - 800 / 2
        assertThat(calculation.getTotalRealizedGains(), is(eur(95)));

        assertThat(calculation.getRealizedForexGains(LocalDate.parse("2015-01-09")), is(eur(50)));
        assertThat(sumOfUnrealizedForexGains(calculation, CurrencyUnit.EUR), is(eur(31.48)));
    }

    /**
     * 92ee2d431 (shares held from the holdings, not from the FIFO inventory),
     * short option: sold to open for 500, bought to close for 100, and the
     * quote moves on after the close. A covered short carries no unrealized
     * gains: the cover cost is booked against the realized gain of the short
     * sale (realized 500 - 100 = 400, unrealized 0). Before, the closing
     * purchase added a FIFO lot valued at the quote (100 x 3 - 100 = +200)
     * and the trade showed +700.
     */
    @Test
    public void closedShortOptionIsNotValuedAfterTheClose()
    {
        var client = new Client();

        var option = new SecurityBuilder() //
                        .addPrice("2021-01-04", Values.Quote.factorize(5)) //
                        .addPrice("2021-01-11", Values.Quote.factorize(1)) //
                        .addPrice("2021-01-18", Values.Quote.factorize(3)) //
                        .addTo(client);

        new PortfolioBuilder() //
                        .sell(option, "2021-01-04", Values.Share.factorize(100), Values.Amount.factorize(500)) //
                        .buy(option, "2021-01-11", Values.Share.factorize(100), Values.Amount.factorize(100)) //
                        .addTo(client);

        var calculation = new DailyCapitalGainsCalculation(client, new TestCurrencyConverter(),
                        Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-01-31")));
        calculation.calculate();

        // the fork's short-selling gain: the proceeds are realized at the sale
        assertThat(calculation.getTotalRealizedGainsUpTo(LocalDate.parse("2021-01-10")), is(eur(500)));

        // the cover cost is booked against it at the close
        assertThat(calculation.getRealizedGains(LocalDate.parse("2021-01-11")), is(eur(-100)));
        assertThat(calculation.getTotalRealizedGains(), is(eur(400)));
        assertThat(calculation.getTotalUnrealizedGains(), is(eur(0)));

        // while the option was open, nothing was valued
        assertThat(calculation.getTotalUnrealizedGainsUpTo(LocalDate.parse("2021-01-10")), is(eur(0)));
    }

    /**
     * 92ee2d431 (shares held), short then net long: sold 5 short at 30, then
     * bought 8 at 30 (5 cover the short, 3 are held). The 5 covering shares
     * (150) are booked against the short sale: realized 150 - 150 = 0. Only
     * the 3 held shares form a lot: 3 x 35 - 90 = +15 unrealized. Before, all
     * 8 shares were a FIFO lot and valued (8 x 35 - 240 = +40), and the short
     * proceeds stayed realized (+150).
     */
    @Test
    public void onlyTheSharesHeldAreValuedAfterAShortSale()
    {
        var client = new Client();

        var security = new SecurityBuilder() //
                        .addPrice("2021-01-04", Values.Quote.factorize(30)) //
                        .addPrice("2021-01-18", Values.Quote.factorize(35)) //
                        .addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2021-01-04", Values.Share.factorize(5), Values.Amount.factorize(150)) //
                        .buy(security, "2021-01-11", Values.Share.factorize(8), Values.Amount.factorize(240)) //
                        .addTo(client);

        var calculation = new DailyCapitalGainsCalculation(client, new TestCurrencyConverter(),
                        Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-01-31")));
        calculation.calculate();

        assertThat(calculation.getTotalRealizedGains(), is(eur(0)));
        assertThat(calculation.getTotalUnrealizedGains(), is(eur(15)));
    }

    /**
     * Reviewer nit F2: a closed short option in a foreign currency (USD
     * option, EUR account and base currency, each trade with its own
     * exchange rate) has no unrealized gains and no currency gains on
     * holdings after the close, even though the exchange rate keeps moving.
     * Realized: 400 - 90 = EUR 310. Before, the closing purchase added a lot
     * of EUR 90 (USD 100) whose value and currency gain were counted until
     * the end of the period.
     */
    @Test
    public void closedForeignShortOptionHasNoGainsOnHoldings()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var option = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-05", Values.Quote.factorize(500)) //
                        .addPrice("2015-01-12", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(300)) //
                        .addTo(client);

        Portfolio portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.SELL, option, "2015-01-05", 1, eur(400), usd(500), 0.8));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, option, "2015-01-12", 1, eur(90), usd(100), 0.9));

        var calculation = new DailyCapitalGainsCalculation(client, new TestCurrencyConverter(CurrencyUnit.EUR),
                        Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16")));
        calculation.calculate();

        assertThat(calculation.getTotalRealizedGains(), is(eur(310)));
        assertThat(calculation.getTotalUnrealizedGains(), is(eur(0)));
        assertThat(sumOfUnrealizedForexGains(calculation, CurrencyUnit.EUR), is(eur(0)));
        assertThat(calculation.getRealizedForexGains(LocalDate.parse("2015-01-12")), is(eur(0)));
    }

    /**
     * 32f7cd872 (Interval#capEnd): no daily gains are dated after today, even
     * if the interval ends in the future (as ClientIndex, which caps the
     * interval it passes in).
     */
    @Test
    public void noGainsAreDatedInTheFuture()
    {
        var today = LocalDate.now();
        var client = new Client();

        var security = new SecurityBuilder() //
                        .addPrice(today.minusDays(10).toString(), Values.Quote.factorize(10)) //
                        .addTo(client);

        new PortfolioBuilder() //
                        .buy(security, today.minusDays(5).toString(), Values.Share.factorize(1),
                                        Values.Amount.factorize(8)) //
                        .addTo(client);

        var calculation = new DailyCapitalGainsCalculation(client, new TestCurrencyConverter(),
                        Interval.of(today.minusDays(7), today.plusDays(30)));
        calculation.calculate();

        assertThat(calculation.getDatesWithUnrealizedGains().contains(today), is(true));
        assertThat(calculation.getDatesWithUnrealizedGains().stream().anyMatch(date -> date.isAfter(today)),
                        is(false));
        assertThat(calculation.getTotalUnrealizedGains(), is(eur(2)));
    }

    /**
     * INT-398: each day's unrealized gain of a USD holding in a EUR client is
     * valued with the exchange rate of that day, not of the end of the window
     * (as upstream's CapitalGainsCalculation / snapshot with the client's
     * converter for the same day). USD 1,000 of stock at a constant price,
     * bought on 2015-01-02 for EUR 830.33 (rate 1 / 1.2043); the USD/EUR rate
     * moves from 1.2043 to 1.1813 (2015-01-09) to 1.1588 (2015-01-16). The
     * cumulative unrealized gain on 2015-01-09 is 1,000 / 1.1813 - 830.33 =
     * EUR 16.20 (before: valued at the rate of 2015-01-16, EUR 32.63).
     */
    @Test
    public void unrealizedGainsUseTheExchangeRateOfEachDay()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var security = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-02", Values.Quote.factorize(100)) //
                        .addTo(client);

        Portfolio portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, security, "2015-01-02", 10,
                        Money.of(CurrencyUnit.EUR, 83033), usd(1000), 1 / 1.2043));

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var calculation = new DailyCapitalGainsCalculation(client, converter,
                        Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16")));
        calculation.calculate();

        for (var day : new String[] { "2015-01-09", "2015-01-16" })
        {
            var date = LocalDate.parse(day);
            long cumulative = calculation.getDatesWithUnrealizedGains().stream().filter(d -> !d.isAfter(date))
                            .mapToLong(d -> calculation.getUnrealizedGains(d).getAmount()).sum();
            long expected = converter.convert(date, usd(1000)).getAmount() - 83033;
            assertThat(day, Math.abs(cumulative - expected) <= 2, is(true));
        }
        // 1,000 / 1.1813 - 830.33
        long onJan9 = calculation.getDatesWithUnrealizedGains().stream().filter(d -> !d.isAfter(LocalDate.parse("2015-01-09")))
                        .mapToLong(d -> calculation.getUnrealizedGains(d).getAmount()).sum();
        assertThat(onJan9, is(1620L));
    }

    /** upstream's forex gain (realized + unrealized) over (start, end], FIFO */
    private static long upstreamForex(Client client, TestCurrencyConverter converter, LocalDate start, LocalDate end)
    {
        if (!end.isAfter(start))
            return 0;
        return LazySecurityPerformanceSnapshot.createUncapped(client, converter, Interval.of(start, end)).getRecords()
                        .stream()
                        .mapToLong(r -> r.getRealizedCapitalGains(CostMethod.FIFO).getForexCaptialGains().getAmount()
                                        + r.getUnrealizedCapitalGains(CostMethod.FIFO).getForexCaptialGains()
                                                        .getAmount())
                        .sum();
    }

    /**
     * INT-421 (d): each day's forex gain of the daily series equals upstream's
     * difference of the FIFO forex gain over (S, D] and (S, D-1], with the
     * rate moving every day. Upstream values the cost basis in the security
     * currency at the rate implied by the day's converted holding value
     * (rounded HALF_DOWN, CapitalGainsCalculation#finish); converting the cost
     * basis directly at the day's rate left 0.02 to 0.06 per day on the real
     * portfolio. Two USD securities in a EUR client, held at the start of the
     * window and bought again inside it with the trade's own rate.
     */
    @Test
    public void dailyForexGainsUseTheRateOfEachDayLikeUpstream()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var a = new SecurityBuilder(CurrencyUnit.USD);
        var b = new SecurityBuilder(CurrencyUnit.USD);
        LocalDate first = LocalDate.parse("2015-01-02");
        LocalDate last = LocalDate.parse("2015-01-16");
        int i = 0;
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1), i++)
        {
            a.addPrice(d.toString(), Values.Quote.factorize(123.457 + 1.13 * Math.sin(i)));
            b.addPrice(d.toString(), Values.Quote.factorize(37.731 - 0.77 * Math.cos(i / 2d)));
        }
        Security securityA = a.addTo(client);
        Security securityB = b.addTo(client);

        Portfolio portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        // held at the start of the window
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, securityA, "2015-01-02", 7.5,
                        Money.of(CurrencyUnit.EUR, 77_123), usd(928.81), 1 / 1.2043));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, securityB, "2015-01-02", 33,
                        Money.of(CurrencyUnit.EUR, 102_777), usd(1237.73), 1 / 1.2043));
        // bought inside the window with the trade's rate
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, securityA, "2015-01-07", 3.25,
                        Money.of(CurrencyUnit.EUR, 33_901), usd(401.11), 1 / 1.1831));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, securityB, "2015-01-12", 11,
                        Money.of(CurrencyUnit.EUR, 35_011), usd(413.27), 1 / 1.1804));

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        LocalDate start = LocalDate.parse("2015-01-04");
        var calculation = new DailyCapitalGainsCalculation(client, converter, Interval.of(start, last));
        calculation.calculate();

        long total = 0;
        for (LocalDate day = start.plusDays(1); !day.isAfter(last); day = day.plusDays(1))
        {
            long fork = calculation.getUnrealizedForexGains(day).getAmount()
                            + calculation.getRealizedForexGains(day).getAmount();
            long upstream = upstreamForex(client, converter, start, day)
                            - upstreamForex(client, converter, start, day.minusDays(1));
            assertThat(day + ": fork " + fork + ", upstream " + upstream, Math.abs(fork - upstream) <= 1, is(true));
            total += Math.abs(upstream);
        }
        // the rate moved: the days carry forex gains
        assertThat(total > 0, is(true));
    }
}
