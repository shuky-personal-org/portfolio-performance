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
 * INT-393: the fork's FIFO {@link CapitalGainsCalculation} books the cover of
 * a short against realized (no lot), like
 * {@link DailyCapitalGainsCalculation} (INT-390). The realized/unrealized
 * split of both must agree.
 */
@SuppressWarnings("nls")
public class CapitalGainsCalculationShortCoverTest
{
    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static PortfolioTransaction tx(PortfolioTransaction.Type type, Security security, String date,
                    double shares, Money amount, Money forex, double exchangeRate)
    {
        var tx = new PortfolioTransaction(LocalDate.parse(date).atStartOfDay(), amount.getCurrencyCode(),
                        amount.getAmount(), security, Values.Share.factorize(shares), type, 0, 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, amount, forex, BigDecimal.valueOf(exchangeRate)));
        return tx;
    }

    private static void assertSplit(Client client, Security security, Interval interval, Money realized,
                    Money unrealized)
    {
        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);

        var record = LazySecurityPerformanceSnapshot.create(client, converter, interval).getRecord(security)
                        .orElseThrow(IllegalArgumentException::new);
        var fifoRealized = record.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains();
        var fifoUnrealized = record.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains();

        assertThat(fifoRealized, is(realized));
        assertThat(fifoUnrealized, is(unrealized));

        var daily = new DailyCapitalGainsCalculation(client, converter, interval);
        daily.calculate();

        assertThat(fifoRealized, is(daily.getTotalRealizedGains()));
        assertThat(fifoUnrealized, is(daily.getTotalUnrealizedGains()));
    }

    @Test
    public void fullyCoveredShort()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(80)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", Values.Share.factorize(100), Values.Amount.factorize(10000)) //
                        .buy(security, "2021-02-01", Values.Share.factorize(100), Values.Amount.factorize(8000)) //
                        .addTo(client);

        assertSplit(client, security, Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-03-01")),
                        eur(2000), eur(0));
    }

    @Test
    public void partlyCoveredShort()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(80)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", Values.Share.factorize(100), Values.Amount.factorize(10000)) //
                        .buy(security, "2021-02-01", Values.Share.factorize(40), Values.Amount.factorize(3200)) //
                        .addTo(client);

        // proceeds 10000 less the cover cost 3200; a short has no market value
        assertSplit(client, security, Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-03-01")),
                        eur(6800), eur(0));
    }

    @Test
    public void coverLargerThanShortFlipsToLong()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(90)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", Values.Share.factorize(100), Values.Amount.factorize(10000)) //
                        .buy(security, "2021-02-01", Values.Share.factorize(150), Values.Amount.factorize(12000)) //
                        .addTo(client);

        // cover 100 shares for 8000 -> realized 2000; the remaining 50 shares
        // cost 4000 and are worth 4500
        assertSplit(client, security, Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-03-01")),
                        eur(2000), eur(500));
    }

    @Test
    public void coveredForeignCurrencyShortHasNoForexGain()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var option = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-05", Values.Quote.factorize(500)) //
                        .addPrice("2015-01-12", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(300)) //
                        .addTo(client);

        var portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.SELL, option, "2015-01-05", 1, eur(400),
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(500)), 0.8));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, option, "2015-01-12", 1, eur(90),
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(100)), 0.9));

        var interval = Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16"));
        assertSplit(client, option, interval, eur(310), eur(0));

        var record = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(CurrencyUnit.EUR),
                        interval).getRecord(option).orElseThrow(IllegalArgumentException::new);
        assertThat(record.getUnrealizedCapitalGains(CostMethod.FIFO).getForexCaptialGains(), is(eur(0)));
    }

    @Test
    public void coverLargerThanForeignCurrencyShortFlipsToLong()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var option = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-05", Values.Quote.factorize(500)) //
                        .addPrice("2015-01-12", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(300)) //
                        .addTo(client);

        var portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.SELL, option, "2015-01-05", 1, eur(400),
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(500)), 0.8));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, option, "2015-01-12", 2, eur(180),
                        Money.of(CurrencyUnit.USD, Values.Amount.factorize(200)), 0.9));

        // cover 1 of 2: realized 400 - 90; the other lot costs EUR 90 / USD 100
        // and is worth USD 300 = EUR 258.89 (30000 / 1.1588); the currency
        // gain is only on that lot: 100 * (25889 / 30000) - 90 = -3.70
        var interval = Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16"));
        assertSplit(client, option, interval, eur(310), eur(168.89));

        var record = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(CurrencyUnit.EUR),
                        interval).getRecord(option).orElseThrow(IllegalArgumentException::new);
        assertThat(record.getRealizedCapitalGains(CostMethod.FIFO).getForexCaptialGains(), is(eur(0)));
        assertThat(record.getUnrealizedCapitalGains(CostMethod.FIFO).getForexCaptialGains(), is(eur(-3.70)));
    }

    @Test
    public void shortOpenAtIntervalStartIsCovered()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(80)).addTo(client);

        new PortfolioBuilder() //
                        .sell(security, "2021-01-01", Values.Share.factorize(100), Values.Amount.factorize(10000)) //
                        .buy(security, "2021-02-01", Values.Share.factorize(100), Values.Amount.factorize(8000)) //
                        .addTo(client);

        // the proceeds fall before the interval: only the cover cost is booked
        assertSplit(client, security, Interval.of(LocalDate.parse("2021-01-15"), LocalDate.parse("2021-03-01")),
                        eur(-8000), eur(0));
    }

    @Test
    public void purchaseInAnotherPortfolioDoesNotCoverTheShort()
    {
        var client = new Client();
        var security = new SecurityBuilder().addPrice("2021-01-01", Values.Quote.factorize(100))
                        .addPrice("2021-03-01", Values.Quote.factorize(90)).addTo(client);

        var account = new AccountBuilder().addTo(client);
        new PortfolioBuilder(account) //
                        .sell(security, "2021-01-01", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .buy(security, "2021-02-01", Values.Share.factorize(10), Values.Amount.factorize(800)) //
                        .addTo(client);

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var record = LazySecurityPerformanceSnapshot
                        .create(client, converter,
                                        Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-03-01")))
                        .getRecord(security).orElseThrow(IllegalArgumentException::new);

        // the short's proceeds stay realized; the long lot keeps its cost
        // basis: 10 x 90 - 800 = 100
        assertThat(record.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(1000)));
        assertThat(record.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(100)));
    }
}
