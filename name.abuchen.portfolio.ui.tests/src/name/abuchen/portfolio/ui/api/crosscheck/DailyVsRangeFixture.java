package name.abuchen.portfolio.ui.api.crosscheck;

import java.math.BigDecimal;
import java.time.LocalDate;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;

/**
 * INT-434: a fixture that mimics the real pattern: a EUR client with USD accounts and a USD
 * security whose exchange rate moves (TestCurrencyConverter, 2015-01-02 to
 * 2015-01-16), two securities accounts, and one case per cause: a purchase on
 * the window's first day (G-C7), a transfer and a sale of the account's own lot
 * (G-C2) and a same-day sale and purchase in an empty account (G-C3), a short sale and its cover, and a EUR security bought from a USD account with a recorded amount.
 */
@SuppressWarnings("nls")
final class DailyVsRangeFixture
{
    static final LocalDate WINDOW_START = LocalDate.parse("2015-01-05");
    static final LocalDate WINDOW_END = LocalDate.parse("2015-01-16");

    private DailyVsRangeFixture()
    {
    }

    static Client client()
    {
        var client = new Client();
        var security = new SecurityBuilder(CurrencyUnit.USD).addTo(client);
        // a rising price in USD
        for (int day = 2; day <= 16; day++)
            security.addPrice(new name.abuchen.portfolio.model.SecurityPrice(
                            LocalDate.parse("2015-01-" + (day < 10 ? "0" + day : day)),
                            Values.Quote.factorize(100 + (day - 2) * 2.5 + (day % 4) * 3)));

        var a = portfolio(client, "A");
        var b = portfolio(client, "B");
        var c = portfolio(client, "C");

        trade(b, security, PortfolioTransaction.Type.BUY, "2015-01-02", 5); // the start position
        trade(b, security, PortfolioTransaction.Type.BUY, "2015-01-05", 2); // G-C7: the window's first day
        trade(a, security, PortfolioTransaction.Type.BUY, "2015-01-06", 5);
        transfer(a, b, security, "2015-01-08", 2); // G-C2: A's lot moves to B
        trade(b, security, PortfolioTransaction.Type.BUY, "2015-01-09", 5);
        // G-C2: A sells its own lot; one queue over all portfolios would sell B's oldest lot
        trade(a, security, PortfolioTransaction.Type.SELL, "2015-01-10", 3);
        // G-C3: the same day, the sale is listed before the purchase
        trade(c, security, PortfolioTransaction.Type.SELL, "2015-01-12", 2);
        trade(c, security, PortfolioTransaction.Type.BUY, "2015-01-12", 3);

        // short selling: the sale has no lot, the purchase covers it first
        var d = portfolio(client, "D");
        trade(d, security, PortfolioTransaction.Type.SELL, "2015-01-07", 2);
        trade(d, security, PortfolioTransaction.Type.BUY, "2015-01-13", 3);

        // a EUR security bought from a USD account with the EUR amount recorded
        // on the purchase (not the EUR value of the day's rate)
        var euroStock = new SecurityBuilder(CurrencyUnit.EUR).addTo(client);
        for (int day = 2; day <= 16; day++)
            euroStock.addPrice(new name.abuchen.portfolio.model.SecurityPrice(
                            LocalDate.parse("2015-01-" + (day < 10 ? "0" + day : day)),
                            Values.Quote.factorize(80 + (day - 2) * 1.5)));
        var f = portfolio(client, "F");
        long eurPaid = Values.Amount.factorize(Math.round(80 + 4 * 1.5) * 4 * 1.0);
        long usdPaid = Math.round(eurPaid * 1.30);
        var tx = new PortfolioTransaction(LocalDate.parse("2015-01-06").atStartOfDay(), CurrencyUnit.USD, usdPaid,
                        euroStock, Values.Share.factorize(4), PortfolioTransaction.Type.BUY, 0, 0);
        tx.addUnit(new Transaction.Unit(Transaction.Unit.Type.GROSS_VALUE, Money.of(CurrencyUnit.USD, usdPaid),
                        Money.of(CurrencyUnit.EUR, eurPaid), BigDecimal.valueOf(1.30)));
        f.addTransaction(tx);
        return client;
    }

    private static Portfolio portfolio(Client client, String name)
    {
        var account = new AccountBuilder(CurrencyUnit.USD).addTo(client);
        var portfolio = new Portfolio();
        portfolio.setName(name);
        portfolio.setReferenceAccount(account);
        client.addPortfolio(portfolio);
        return portfolio;
    }

    private static long value(Security security, String date, long shares)
    {
        double p = security.getSecurityPrice(LocalDate.parse(date)).getValue() / Values.Quote.divider();
        return Values.Amount.factorize(Math.round(p * shares * 100) / 100d);
    }

    private static void trade(Portfolio portfolio, Security security, PortfolioTransaction.Type type, String date,
                    long shares)
    {
        var entry = new BuySellEntry(portfolio, portfolio.getReferenceAccount());
        entry.setType(type);
        entry.setDate(LocalDate.parse(date).atStartOfDay());
        entry.setSecurity(security);
        entry.setShares(Values.Share.factorize(shares));
        entry.setCurrencyCode(CurrencyUnit.USD);
        entry.setAmount(value(security, date, shares));
        entry.insert();
    }

    private static void transfer(Portfolio from, Portfolio to, Security security, String date, long shares)
    {
        var entry = new PortfolioTransferEntry(from, to);
        entry.setDate(LocalDate.parse(date).atStartOfDay());
        entry.setSecurity(security);
        entry.setShares(Values.Share.factorize(shares));
        entry.setCurrencyCode(CurrencyUnit.USD);
        entry.setAmount(value(security, date, shares));
        entry.insert();
    }
}
