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
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

/**
 * Corner-case gaps of {@link DailyCapitalGainsCalculation} found by the
 * corner-case map (docs/CORNER-CASES.md, fork PR #76): G-C7 (interval start),
 * G-C2 (lots per portfolio, transfers) and G-C3 (order within a day). Each
 * test fails without the fix; the comment of each test gives the value before
 * the fix on {@code upstream-sync} and on {@code main}. The expected values
 * are computed by hand and checked against upstream's engine
 * ({@link LazySecurityPerformanceSnapshot}, i.e. CapitalGainsCalculation) on
 * the same client and interval.
 */
@SuppressWarnings("nls")
public class DailyCapitalGainsCalculationCornerCasesTest
{
    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static Money usd(double amount)
    {
        return Money.of(CurrencyUnit.USD, Values.Amount.factorize(amount));
    }

    private static LazySecurityPerformanceRecord upstream(Client client, CurrencyConverter converter,
                    Interval interval, Security security)
    {
        return LazySecurityPerformanceSnapshot.create(client, converter, interval, true).getRecord(security)
                        .orElseThrow();
    }

    /**
     * G-C7: a purchase dated on the interval start day (YTD with a trade on
     * Dec 31). The interval is (2020-12-31, 2021-01-04]: the purchase is part
     * of the position at the start (valued at 10 x 100 = 1,000) and must not
     * be processed again. Unrealized: 10 x 110 - 1,000 = +100.
     * <p>
     * Before the fix (upstream-sync before this PR and main, which has the
     * same filter): unrealized EUR 200.00 (20 shares held: the start position
     * plus the purchase again, 20 x 110 - 2,000).
     */
    @Test
    public void transactionOnTheIntervalStartIsCountedOnce()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var security = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2020-12-31", Values.Quote.factorize(100)) //
                        .addPrice("2021-01-04", Values.Quote.factorize(110)) //
                        .addTo(client);

        var account = new AccountBuilder(CurrencyUnit.EUR).deposit_("2020-12-01", Values.Amount.factorize(10000))
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .buy(security, "2020-12-31", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);

        var converter = new TestCurrencyConverter();
        var interval = Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-01-04"));

        var calculation = new DailyCapitalGainsCalculation(client, converter, interval);
        calculation.calculate();

        assertThat(calculation.getTotalRealizedGains(), is(eur(0)));
        assertThat(calculation.getTotalUnrealizedGains(), is(eur(100)));
        assertThat(calculation.getUnrealizedGains(LocalDate.parse("2021-01-04")), is(eur(100)));

        // upstream's interval semantics give the same figure
        var record = upstream(client, converter, interval, security);
        assertThat(record.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(0)));
        assertThat(record.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(100)));
    }

    /**
     * G-C2: lots are matched per portfolio and move with a transfer. A buys 10
     * for 1,000 (01-04), B buys 10 for 2,000 (01-05), 5 shares move from A to
     * B (01-06, with their cost of 500 and their place in the FIFO order,
     * before B's own lot), B sells 10 for 2,500 (01-07), A sells 5 for 1,250
     * (01-08).
     * <p>
     * 01-07: B's oldest lots are the 5 moved shares (cost 500) and 5 of its
     * own (cost 1,000): 2,500 - 1,500 = 1,000. 01-08: A's remaining 5 shares
     * (cost 500): 1,250 - 500 = 750. The total (1,750) is the same as before,
     * the split per day is not.
     * <p>
     * Before the fix (upstream-sync before this PR and main: one FIFO queue
     * per security across portfolios, transfers ignored): realized EUR
     * 1,500.00 on 01-07 (A's lot of 1,000) and EUR 250.00 on 01-08 (half of
     * B's lot).
     */
    @Test
    public void salesConsumeTheLotsOfTheirOwnPortfolio()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var security = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2021-01-04", Values.Quote.factorize(100)) //
                        .addPrice("2021-01-05", Values.Quote.factorize(200)) //
                        .addPrice("2021-01-07", Values.Quote.factorize(250)) //
                        .addTo(client);

        Account account = new AccountBuilder(CurrencyUnit.EUR)
                        .deposit_("2020-12-01", Values.Amount.factorize(10000)).addTo(client);

        Portfolio a = new PortfolioBuilder(account) //
                        .buy(security, "2021-01-04", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .sell(security, "2021-01-08", Values.Share.factorize(5), Values.Amount.factorize(1250)) //
                        .addTo(client);
        Portfolio b = new PortfolioBuilder(account) //
                        .buy(security, "2021-01-05", Values.Share.factorize(10), Values.Amount.factorize(2000)) //
                        .sell(security, "2021-01-07", Values.Share.factorize(10), Values.Amount.factorize(2500)) //
                        .addTo(client);

        PortfolioTransferEntry transfer = new PortfolioTransferEntry(a, b);
        transfer.setDate(LocalDate.parse("2021-01-06").atStartOfDay());
        transfer.setSecurity(security);
        transfer.setShares(Values.Share.factorize(5));
        transfer.setAmount(Values.Amount.factorize(500));
        transfer.setCurrencyCode(CurrencyUnit.EUR);
        transfer.insert();

        var converter = new TestCurrencyConverter();
        var interval = Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-01-31"));

        var calculation = new DailyCapitalGainsCalculation(client, converter, interval);
        calculation.calculate();

        assertThat(calculation.getRealizedGains(LocalDate.parse("2021-01-07")), is(eur(1000)));
        assertThat(calculation.getRealizedGains(LocalDate.parse("2021-01-08")), is(eur(750)));
        assertThat(calculation.getTotalRealizedGains(), is(eur(1750)));

        // B's remaining 5 shares (cost 1,000) at 250
        assertThat(calculation.getTotalUnrealizedGains(), is(eur(250)));

        // upstream: the sale of 01-07 alone, and the whole period
        var upTo0107 = upstream(client, converter,
                        Interval.of(LocalDate.parse("2020-12-31"), LocalDate.parse("2021-01-07")), security);
        assertThat(upTo0107.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(1000)));

        var whole = upstream(client, converter, interval, security);
        assertThat(whole.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(1750)));
        assertThat(whole.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(250)));
    }

    private static PortfolioTransaction tx(PortfolioTransaction.Type type, Security security, String date,
                    double shares, Money amount, Money forex, double exchangeRate)
    {
        var tx = new PortfolioTransaction(LocalDate.parse(date).atStartOfDay(), amount.getCurrencyCode(),
                        amount.getAmount(), security, Values.Share.factorize(shares), type, 0, 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, amount, forex, BigDecimal.valueOf(exchangeRate)));
        return tx;
    }

    /**
     * G-C3: a sale and a purchase on the same day without a time, the sale
     * recorded first. Upstream sorts such transactions inbound first
     * (CalculationLineItemComparator), so the sale consumes the lot of the
     * purchase. A USD security in a EUR client: bought for USD 1,000 = EUR
     * 800 (rate 0.8), sold for USD 1,500 = EUR 1,350 (rate 0.9). Realized
     * 1,350 - 800 = EUR 550, of which currency gain USD 1,000 x 0.9 - 800 =
     * EUR 100.
     * <p>
     * Before the fix (upstream-sync before this PR): the sale was processed
     * first as a short sale and the purchase covered it, realized forex EUR
     * 0.00 (realized EUR 550.00). main: realized forex EUR 0.00 as well
     * (realized EUR 1,350.00, as main books no cover and keeps the purchase
     * as a lot).
     */
    @Test
    public void sameDayTransactionsAreProcessedInUpstreamsOrder()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var security = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-02", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-09", Values.Quote.factorize(150)) //
                        .addTo(client);

        Portfolio portfolio = new PortfolioBuilder(new AccountBuilder(CurrencyUnit.EUR).addTo(client)).addTo(client);
        portfolio.addTransaction(tx(PortfolioTransaction.Type.SELL, security, "2015-01-09", 10, eur(1350),
                        usd(1500), 0.9));
        portfolio.addTransaction(tx(PortfolioTransaction.Type.BUY, security, "2015-01-09", 10, eur(800), usd(1000),
                        0.8));

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var interval = Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16"));

        var calculation = new DailyCapitalGainsCalculation(client, converter, interval);
        calculation.calculate();

        LocalDate day = LocalDate.parse("2015-01-09");
        assertThat(calculation.getRealizedGains(day), is(eur(550)));
        assertThat(calculation.getRealizedForexGains(day), is(eur(100)));
        assertThat(calculation.getTotalUnrealizedGains(), is(eur(0)));

        var record = upstream(client, converter, interval, security);
        assertThat(record.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains(), is(eur(550)));
        assertThat(record.getRealizedCapitalGains(CostMethod.FIFO).getForexCaptialGains(), is(eur(100)));
    }
}
