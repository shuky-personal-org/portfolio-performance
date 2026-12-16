package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * The per-security totals of {@link DailyCapitalGainsCalculation} that the
 * cross-check endpoint reads (EP-11 R11): they add up to the daily figures,
 * and for long positions in the base currency they equal upstream's FIFO
 * capital gains over the same interval.
 */
@SuppressWarnings("nls")
public class DailyCapitalGainsCalculationTotalsTest
{
    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    @Test
    public void totalsPerSecurityAddUpAndMatchUpstreamFifo()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        Security a = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2020-01-01", Values.Quote.factorize(100)) //
                        .addPrice("2020-03-01", Values.Quote.factorize(120)) //
                        .addPrice("2020-06-01", Values.Quote.factorize(110)) //
                        .addPrice("2020-12-31", Values.Quote.factorize(130)) //
                        .addTo(client);
        Security b = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2020-01-01", Values.Quote.factorize(50)) //
                        .addPrice("2020-12-31", Values.Quote.factorize(40)) //
                        .addTo(client);

        var account = new AccountBuilder(CurrencyUnit.EUR).deposit_("2020-01-01", Values.Amount.factorize(100000))
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .buy(a, "2020-01-02", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .buy(a, "2020-03-02", Values.Share.factorize(10), Values.Amount.factorize(1200)) //
                        .sell(a, "2020-06-02", Values.Share.factorize(15), Values.Amount.factorize(1650)) //
                        .buy(b, "2020-01-02", Values.Share.factorize(20), Values.Amount.factorize(1000)) //
                        .addTo(client);

        var converter = new TestCurrencyConverter();
        var interval = Interval.of(LocalDate.parse("2020-01-01"), LocalDate.parse("2020-12-31"));
        var daily = new DailyCapitalGainsCalculation(client, converter, interval);
        daily.calculate();

        var totalsA = daily.getTotals(a);
        var totalsB = daily.getTotals(b);

        assertThat(totalsA.realized().add(totalsB.realized()), is(daily.getTotalRealizedGains()));
        assertThat(totalsA.unrealized().add(totalsB.unrealized()), is(daily.getTotalUnrealizedGains()));

        // sold 10 @ 100 + 5 @ 120 = 1600 for 1650
        assertThat(totalsA.realized(), is(eur(50)));
        // 5 left @ 120 = 600, valued at 130
        assertThat(totalsA.unrealized(), is(eur(50)));
        assertThat(totalsB.realized(), is(eur(0)));
        assertThat(totalsB.unrealized(), is(eur(-200)));
        assertThat(totalsA.realizedForex(), is(eur(0)));
        assertThat(totalsA.unrealizedForex(), is(eur(0)));

        var upstream = LazySecurityPerformanceSnapshot.createUncapped(client, converter, interval);
        for (Security security : new Security[] { a, b })
        {
            var record = upstream.getRecord(security).orElseThrow();
            assertThat(daily.getTotals(security).realized(),
                            is(record.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains()));
            assertThat(daily.getTotals(security).unrealized(),
                            is(record.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains()));
        }
    }

    @Test
    public void securityWithoutActivityHasZeroTotals()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        Security idle = new SecurityBuilder(CurrencyUnit.EUR).addPrice("2020-01-01", Values.Quote.factorize(10))
                        .addTo(client);

        var daily = new DailyCapitalGainsCalculation(client, new TestCurrencyConverter(),
                        Interval.of(LocalDate.parse("2020-01-01"), LocalDate.parse("2020-01-31")));
        daily.calculate();

        assertThat(daily.getTotals(idle).realized(), is(eur(0)));
        assertThat(daily.getTotals(idle).unrealized(), is(eur(0)));
    }
}
