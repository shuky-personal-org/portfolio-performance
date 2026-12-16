package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.is;

import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * Fork (EP-11 R10.2, settled together with upstream 3d46df9cc): the average
 * price per share and the dividend return on cost of positions that were sold
 * short. The FIFO inventory then holds the buy-to-cover lots, which differ
 * from the shares held.
 */
@SuppressWarnings("nls")
public class ShortPositionCostPerShareTest
{
    private static final Interval INTERVAL = Interval.of(LocalDate.parse("2023-12-31"),
                    LocalDate.parse("2024-12-31"));

    private LazySecurityPerformanceRecord record(Client client, Security security)
    {
        return LazySecurityPerformanceSnapshot.createUncapped(client, new TestCurrencyConverter(), INTERVAL)
                        .getRecord(security).orElseThrow();
    }

    @Test
    public void closedShortHasNoPricePerShare()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2024-01-01", Values.Quote.factorize(20)).addTo(client);
        Account account = new AccountBuilder().dividend("2024-03-01", Values.Amount.factorize(5), security)
                        .addTo(client);

        new PortfolioBuilder(account) //
                        .sellPrice(security, "2024-01-01", 3.0, 20.0) //
                        .buyPrice(security, "2024-06-01", 3.0, 5.0) //
                        .addTo(client);

        var r = record(client, security);

        assertThat(r.getSharesHeld(), is(0L));
        // was Long.MAX_VALUE (cover cost divided by zero shares held)
        assertThat(r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, 0)));
        assertThat(r.getCostPerSharesHeld(CostMethod.MOVING_AVERAGE, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, 0)));
        // F1: was 5 / 15 (dividends / cost of the buy-to-cover lot)
        assertThat(r.getTotalRateOfReturnDiv(CostMethod.FIFO), closeTo(0.0, 0.0000001));
        assertThat(r.getTotalRateOfReturnDiv(CostMethod.MOVING_AVERAGE), closeTo(0.0, 0.0000001));
    }

    @Test
    public void openShortHasNoPricePerShare()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2024-01-01", Values.Quote.factorize(20)).addTo(client);
        Account account = new AccountBuilder().dividend("2024-03-01", Values.Amount.factorize(5), security)
                        .addTo(client);

        new PortfolioBuilder(account) //
                        .sellPrice(security, "2024-01-01", 5.0, 20.0) //
                        .buyPrice(security, "2024-06-01", 2.0, 18.0) //
                        .addTo(client);

        var r = record(client, security);

        assertThat(r.getSharesHeld(), is(Values.Share.factorize(-3)));
        // was -12 (cost of the 2 covered shares divided by -3 shares held)
        assertThat(r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, 0)));
        // F1: was 5 / 36
        assertThat(r.getTotalRateOfReturnDiv(CostMethod.FIFO), closeTo(0.0, 0.0000001));
    }

    @Test
    public void shortThenNetLongUsesThePriceOfTheInventory()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2024-01-01", Values.Quote.factorize(30)).addTo(client);
        Account account = new AccountBuilder().dividend("2024-09-01", Values.Amount.factorize(8), security)
                        .addTo(client);

        new PortfolioBuilder(account) //
                        .sellPrice(security, "2024-01-01", 5.0, 30.0) //
                        .buyPrice(security, "2024-06-01", 8.0, 32.0) //
                        .addTo(client);

        var r = record(client, security);

        assertThat(r.getSharesHeld(), is(Values.Share.factorize(3)));
        // was 85.33 (cost of the 8-share buy divided by 3 shares held)
        assertThat(r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, Values.Quote.factorize(32))));
        assertThat(r.getCostPerSharesHeld(CostMethod.MOVING_AVERAGE, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, Values.Quote.factorize(32))));
        // long shares are held: dividends / cost of the inventory (unchanged)
        assertThat(r.getTotalRateOfReturnDiv(CostMethod.FIFO), closeTo(8.0 / 256.0, 0.0000001));
    }

    @Test
    public void longPositionIsUnchanged()
    {
        Client client = new Client();
        Security security = new SecurityBuilder().addPrice("2024-01-01", Values.Quote.factorize(10)).addTo(client);
        Account account = new AccountBuilder().dividend("2024-09-01", Values.Amount.factorize(4), security)
                        .addTo(client);

        new PortfolioBuilder(account) //
                        .buyPrice(security, "2024-01-01", 10.0, 10.0) //
                        .sellPrice(security, "2024-06-01", 6.0, 12.0) //
                        .addTo(client);

        var r = record(client, security);

        assertThat(r.getSharesHeld(), is(Values.Share.factorize(4)));
        assertThat(r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, Values.Quote.factorize(10))));
        assertThat(r.getTotalRateOfReturnDiv(CostMethod.FIFO), closeTo(4.0 / 40.0, 0.0000001));
    }
}
