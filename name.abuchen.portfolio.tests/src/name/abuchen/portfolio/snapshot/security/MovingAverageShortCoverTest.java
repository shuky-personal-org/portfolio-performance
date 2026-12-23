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
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-409 (docs/CORNER-CASES.md G-C4, user decision 2026-12-17): in the moving
 * average, buying back a short is booked against the realized gain of the
 * short, like the FIFO (INT-390, INT-393, INT-403). No lot, no unrealized gain
 * for the covered shares; a cover larger than the short opens a long position
 * for the rest at its cost. The moving average calculation uses the gross
 * value (no fees in the cost), as it did before for long positions.
 */
@SuppressWarnings("nls")
public class MovingAverageShortCoverTest
{
    private static final Interval INTERVAL = Interval.of(LocalDate.parse("2020-12-31"),
                    LocalDate.parse("2021-03-01"));

    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static long amt(double v)
    {
        return Values.Amount.factorize(v);
    }

    private static long sh(double v)
    {
        return Values.Share.factorize(v);
    }

    private static LazySecurityPerformanceRecord record(Client client, Security security)
    {
        return LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), INTERVAL)
                        .getRecord(security).orElseThrow();
    }

    private static Security security(Client client)
    {
        return new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(50))
                        .addPrice("2021-03-01", Values.Quote.factorize(45)).addTo(client);
    }

    private static void assertSameAsFifo(LazySecurityPerformanceRecord r)
    {
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(),
                        is(r.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains()));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(),
                        is(r.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains()));
    }

    /**
     * Closed short: sell 10 @50, buy 10 @40. Before: realized 500 (the cover
     * cost was a lot, never booked), unrealized 0. Now: realized 100.
     */
    @Test
    public void closedShort()
    {
        var client = new Client();
        var security = security(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .buy(security, "2021-02-01", sh(10), amt(400)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(100)));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(0)));
        assertSameAsFifo(r);
    }

    /**
     * Partly covered short: sell 10 @50, buy 4 @40 (6 shares stay short).
     * Before: realized 500, unrealized -160 (the cover lot was valued against
     * a holding of zero). Now: realized 340, unrealized 0.
     */
    @Test
    public void partlyCoveredShort()
    {
        var client = new Client();
        var security = security(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .buy(security, "2021-02-01", sh(4), amt(160)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(340)));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(0)));
        assertSameAsFifo(r);
    }

    /**
     * Cover larger than the short: sell 10 @50, buy 15 @40 (600), price 45.
     * Before: realized 500, unrealized 5 x 45 - 600 = -375. Now: 10 of the 15
     * shares cover the short (cost 400, realized 100), the other 5 are a long
     * lot at cost 200: unrealized 225 - 200 = 25.
     */
    @Test
    public void coverLargerThanShortOpensLongPosition()
    {
        var client = new Client();
        var security = security(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .buy(security, "2021-02-01", sh(15), amt(600)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(100)));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(25)));
        assertSameAsFifo(r);
    }

    /**
     * A fee on the cover: sell 10 @50, buy 10 for 401 (gross 400, fee 1).
     * Before: realized 500, unrealized 0. Now: realized 100, as the FIFO (the
     * fee of the cover is not deducted from the realized gain), unrealized 0.
     */
    @Test
    public void feeOnTheCover()
    {
        var client = new Client();
        var security = security(client);
        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .buy(security, "2021-02-01", sh(10), amt(401), amt(1), 0) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(100)));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(0)));
        assertSameAsFifo(r);
    }

    /** G-C5 stays: buy 5 @100, sell 10 @120 realizes 700 (held cost relieved first). */
    @Test
    public void saleLargerThanHoldingStillRealizesShortGain()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(120)).addTo(client);
        new PortfolioBuilder() //
                        .buy(security, "2021-01-01", sh(5), amt(500)) //
                        .sell(security, "2021-02-01", sh(10), amt(1200)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(700)));
    }

    /**
     * USD security, EUR client: sell 1 (USD 500 = EUR 400), buy 2 (USD 200 =
     * EUR 180, fee EUR 2), price USD 300 = EUR 258.89. Before: realized 400,
     * unrealized 258.89 - 180 = 78.89. Now: 1 of the 2 shares covers the short
     * (cost EUR 90, realized 400 - 90 = 310), the open share costs EUR 90:
     * unrealized 258.89 - 90 = 168.89.
     */
    @Test
    public void foreignCurrencyCoverLargerThanShort()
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
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(310)));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(168.89)));
        assertSameAsFifo(r);
    }

    /**
     * Short in portfolio A, buy in portfolio B: B's purchase does not cover
     * A's short (as in the FIFO). sell 10 @50 in A, buy 10 @40 in B, price 45.
     * Before INT-409: realized 500, unrealized 50. With a count of open shorts
     * shared by all portfolios the result would be realized 100, unrealized
     * 450 (B's market value without cost).
     */
    @Test
    public void buyInAnotherPortfolioDoesNotCoverTheShort()
    {
        var client = new Client();
        var security = security(client);
        var account = new AccountBuilder().addTo(client);
        new PortfolioBuilder(account) //
                        .sell(security, "2021-01-01", sh(10), amt(500)) //
                        .addTo(client);
        new PortfolioBuilder(new AccountBuilder().addTo(client)) //
                        .buy(security, "2021-02-01", sh(10), amt(400)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(500)));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(50)));
        assertSameAsFifo(r);
    }

    /**
     * INT-411 (G-C8): the oversell rule (G-C5) applies per portfolio. B holds
     * 10 @100 (cost 1000), A short-sells 4 @120 (480), price 110. Before: the
     * holding was summed across portfolios, so A's sale relieved B's cost:
     * realized 480 - 400 = 80, B's cost 600, unrealized 1100 - 600 = 500 (B's
     * unrealized grew by 400). Now: A has no holding, so the whole sale is a
     * short gain (realized 480) and B's cost stays 1000 (unrealized 100), as in
     * the FIFO. Long-only holdings across portfolios keep the pooled average.
     */
    @Test
    public void shortSaleInOnePortfolioDoesNotRelieveCostOfAnother()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(110)).addTo(client);
        new PortfolioBuilder(new AccountBuilder().addTo(client)) //
                        .buy(security, "2021-01-01", sh(10), amt(1000)) //
                        .addTo(client);
        new PortfolioBuilder(new AccountBuilder().addTo(client)) //
                        .sell(security, "2021-02-01", sh(4), amt(480)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(480)));
        assertThat(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(100)));
        assertSameAsFifo(r);
    }

    /**
     * Pooled average cost, per-portfolio limit: buy 10 @100 in A, 10 @120 in
     * B (pooled average 110), sell 5 @130 in A. Realized 5 x 130 - 5 x 110 =
     * 100, as before INT-411 (the cost is not split per portfolio).
     */
    @Test
    public void longOnlyAcrossPortfoliosKeepsPooledAverageCost()
    {
        var client = new Client();
        var security = security(client);
        new PortfolioBuilder(new AccountBuilder().addTo(client)) //
                        .buy(security, "2021-01-01", sh(10), amt(1000)) //
                        .sell(security, "2021-02-01", sh(5), amt(650)) //
                        .addTo(client);
        new PortfolioBuilder(new AccountBuilder().addTo(client)) //
                        .buy(security, "2021-01-01", sh(10), amt(1200)) //
                        .addTo(client);

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(100)));
    }

    /**
     * Transfer moves the shares: buy 10 in A, transfer 4 to B, sell 6 in B.
     * B holds 4 only, so 4 shares relieve the cost and 2 are a short sale.
     * Buy 10 @100 (1000), sell 6 @120 (720): relieved 4 -> proceeds 480 -
     * cost 400 = 80, short 2 x 120 = 240; realized 320 (= FIFO).
     */
    @Test
    public void transferMovesTheSharesForTheLimit()
    {
        var client = new Client();
        var security = security(client);
        var a = new PortfolioBuilder(new AccountBuilder().addTo(client)) //
                        .buy(security, "2021-01-01", sh(10), amt(1000)) //
                        .addTo(client);
        var b = new PortfolioBuilder(new AccountBuilder().addTo(client)) //
                        .sell(security, "2021-02-01", sh(6), amt(720)) //
                        .addTo(client);
        var entry = new name.abuchen.portfolio.model.PortfolioTransferEntry(a, b);
        entry.setDate(LocalDate.parse("2021-01-15").atStartOfDay());
        entry.setSecurity(security);
        entry.setShares(sh(4));
        entry.setAmount(amt(400));
        entry.setCurrencyCode(CurrencyUnit.EUR);
        entry.insert();

        var r = record(client, security);
        assertThat(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains(), is(eur(320)));
        assertSameAsFifo(r);
    }

    private static PortfolioTransaction tx(PortfolioTransaction.Type type, Security security, String date,
                    double shares, Money amount, Money gross, Money forex, double exchangeRate)
    {
        var tx = new PortfolioTransaction(LocalDate.parse(date).atStartOfDay(), amount.getCurrencyCode(),
                        amount.getAmount(), security, Values.Share.factorize(shares), type, 0, 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, gross, forex, BigDecimal.valueOf(exchangeRate)));
        return tx;
    }
}
