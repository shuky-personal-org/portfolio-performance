package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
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
}
