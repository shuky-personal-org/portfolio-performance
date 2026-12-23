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
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-403: short-selling gaps outside the daily calculation (docs/CORNER-CASES.md
 * G-C1, G-C5).
 */
@SuppressWarnings("nls")
public class ShortGapsOutsideDailyTest
{
    private static final Interval INTERVAL = Interval.of(LocalDate.parse("2020-12-31"),
                    LocalDate.parse("2021-03-01"));

    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static PortfolioTransaction tx(PortfolioTransaction.Type type,
                    name.abuchen.portfolio.model.Security security, String date, double shares, Money amount,
                    Money gross, Money forex, double exchangeRate)
    {
        var tx = new PortfolioTransaction(LocalDate.parse(date).atStartOfDay(), amount.getCurrencyCode(),
                        amount.getAmount(), security, Values.Share.factorize(shares), type, 0, 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, gross, forex, BigDecimal.valueOf(exchangeRate)));
        return tx;
    }

    private static LazySecurityPerformanceRecord record(Client client, name.abuchen.portfolio.model.Security security)
    {
        return LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), INTERVAL)
                        .getRecord(security).orElseThrow();
    }

    /** G-C1: sell 10 @50, buy 10 @40. Before the fix: -400 (the cover became a lot). */
    @Test
    public void coveredShortHasNoUnrealizedGain()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(50))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", Values.Share.factorize(10), Values.Amount.factorize(500)) //
                        .buy(security, "2021-02-01", Values.Share.factorize(10), Values.Amount.factorize(400)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getSharesHeld(), is(0L));
        // unchanged getter: documents the "before" value
        assertThat(r.getCapitalGainsOnHoldings(CostMethod.FIFO), is(eur(-400)));
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(0)));
    }

    /**
     * G-C1: sell 10 @50, buy 15 @40, price 45. Before the fix: 5 x 45 - 600 =
     * -375; now only the open 5 shares (cost 200) count: 25.
     */
    @Test
    public void partlyCoveredShortKeepsUnrealizedOnOpenPart()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(50))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", Values.Share.factorize(10), Values.Amount.factorize(500)) //
                        .buy(security, "2021-02-01", Values.Share.factorize(15), Values.Amount.factorize(600)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getCapitalGainsOnHoldings(CostMethod.FIFO), is(eur(-375)));
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(25)));
    }

    /** A long position is unchanged. */
    @Test
    public void longPositionUnchanged()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(40))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
        new PortfolioBuilder() //
                        .buy(security, "2021-01-01", Values.Share.factorize(10), Values.Amount.factorize(400)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(r.getCapitalGainsOnHoldings(CostMethod.FIFO)));
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(50)));
    }

    /**
     * G-C5: buy 5 @100, sell 10 @120. Before the fix: realized 1200 (the cost
     * of the 5 held shares was dropped); now 100 (held part) + 600 (short
     * part) = 700, like the FIFO.
     */
    @Test
    public void movingAverageSaleLargerThanHolding()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(120)).addTo(client);
        new PortfolioBuilder() //
                        .buy(security, "2021-01-01", Values.Share.factorize(5), Values.Amount.factorize(500)) //
                        .sell(security, "2021-02-01", Values.Share.factorize(10), Values.Amount.factorize(1200)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(700)));
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(700)));
    }

    private static long amt(double v)
    {
        return Values.Amount.factorize(v);
    }

    private static long sh(double v)
    {
        return Values.Share.factorize(v);
    }

    /**
     * (a) sell 10 @50, buy 10 @40 + fee 1 (total 401). Before the fix: -401.
     */
    @Test
    public void coveredShortWithFeeOnCoverHasNoUnrealizedGain()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(50))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .buy(security, "2021-02-01", sh(10), amt(401), amt(1), 0) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getCapitalGainsOnHoldings(CostMethod.FIFO), is(eur(-401)));
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(0)));
    }

    /**
     * (b) a short in an earlier period (before the interval), then a long buy
     * with fee 5: no short activity in the interval, the served value is
     * {@link LazySecurityPerformanceRecord#getCapitalGainsOnHoldings} (fee in
     * the cost): 10 x 45 - 405 = 45.
     */
    @Test
    public void shortInThePastThenLongWithFeeEqualsOldGetter()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2020-06-01", Values.Quote.factorize(50))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
        new PortfolioBuilder() //
                        .sell(security, "2020-06-01", sh(10), amt(500)) //
                        .buy(security, "2020-07-01", sh(10), amt(400)) //
                        .buy(security, "2021-02-01", sh(10), amt(405), amt(5), 0) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(r.getCapitalGainsOnHoldings(CostMethod.FIFO)));
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(45)));
    }

    /**
     * (b2) the same short and cover inside the interval, then a long buy with
     * fee 5 (20 shares, 805) and a sale of 10: the open 10 shares cost 400 +
     * 2.50 fee. The fee stays in the cost: 450 - 402.50 = 47.50. (The old
     * getter relieved the cover lot instead and gave -355.)
     */
    @Test
    public void shortInIntervalThenLongKeepsFeeOfOpenLots()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(50))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .buy(security, "2021-01-10", sh(10), amt(400)) //
                        .buy(security, "2021-02-01", sh(20), amt(805), amt(5), 0) //
                        .sell(security, "2021-02-10", sh(10), amt(450)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getCapitalGainsOnHoldings(CostMethod.FIFO), is(eur(-355)));
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(47.5)));
    }

    /**
     * (c) sell 10 @50, buy 15 for 606 (fee 6), price 45. Open part: 5 shares,
     * cost 200 + 2 fee (pro rata): 225 - 202 = 23. Before: 225 - 606 = -381.
     */
    @Test
    public void partlyCoveredShortWithFeeOnCoverBuy()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(50))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .buy(security, "2021-02-01", sh(15), amt(606), amt(6), 0) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getCapitalGainsOnHoldings(CostMethod.FIFO), is(eur(-381)));
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(23)));
    }

    /**
     * (d) USD security, EUR client: sell 1 (USD 500 = EUR 400), buy 2 (USD 200
     * = EUR 180 + EUR 2 fee), price USD 300 = EUR 258.89. The open lot costs
     * EUR 90 + 1 fee: 258.89 - 91 = 167.89.
     */
    @Test
    public void partlyCoveredForeignCurrencyShortWithFee()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        var option = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-05", Values.Quote.factorize(500)) //
                        .addPrice("2015-01-12", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(300)) //
                        .addTo(client);

        var portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.SELL, option, "2015-01-05", 1, eur(400), eur(400),
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(500)), 0.8));
        var buy = tx(PortfolioTransaction.Type.BUY, option, "2015-01-12", 2, eur(182), eur(180),
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(200)), 0.9);
        buy.addUnit(new Unit(Unit.Type.FEE, eur(2)));
        portfolio.addTransaction(buy);

        var interval = Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16"));
        var r = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(CurrencyUnit.EUR), interval)
                        .getRecord(option).orElseThrow();
        assertThat(r.getUnrealizedGainsOnHoldingsFifo(), is(eur(167.89)));
    }
}
