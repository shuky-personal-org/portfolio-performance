package name.abuchen.portfolio.ui.api.crosscheck;

import java.time.LocalDate;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;

/**
 * INT-437: a small EUR scenario for the YTD window (2014-12-31 .. 2015-01-09):
 * a position bought before the window, a purchase on the window's first day
 * (December 31, G-C7: it is in the start snapshot), a purchase on January 2, a
 * partial sale on January 5 (realized gain) and a short sale on January 7 that
 * is covered on January 8.
 */
@SuppressWarnings("nls")
final class DailyVsRangeYtdFixture
{
    static final LocalDate WINDOW_START = LocalDate.parse("2014-12-31");
    static final LocalDate WINDOW_END = LocalDate.parse("2015-01-09");

    private DailyVsRangeYtdFixture()
    {
    }

    static Client client()
    {
        var client = new Client();
        Security security = new SecurityBuilder(CurrencyUnit.EUR).addTo(client);
        for (var day = LocalDate.parse("2014-12-29"); !day.isAfter(WINDOW_END.plusDays(1)); day = day.plusDays(1))
            security.addPrice(new SecurityPrice(day, Values.Quote.factorize(50 + 2.5 * (day.toEpochDay() % 7))));

        var account = new AccountBuilder(CurrencyUnit.EUR).addTo(client);
        var portfolio = new Portfolio();
        portfolio.setName("P");
        portfolio.setReferenceAccount(account);
        client.addPortfolio(portfolio);

        trade(portfolio, security, PortfolioTransaction.Type.BUY, "2014-12-29", 4);
        trade(portfolio, security, PortfolioTransaction.Type.BUY, "2014-12-31", 6);
        trade(portfolio, security, PortfolioTransaction.Type.BUY, "2015-01-02", 5);
        trade(portfolio, security, PortfolioTransaction.Type.SELL, "2015-01-05", 8);
        trade(portfolio, security, PortfolioTransaction.Type.SELL, "2015-01-07", 10);
        trade(portfolio, security, PortfolioTransaction.Type.BUY, "2015-01-08", 4);
        return client;
    }

    private static void trade(Portfolio portfolio, Security security, PortfolioTransaction.Type type, String date,
                    long shares)
    {
        double price = security.getSecurityPrice(LocalDate.parse(date)).getValue() / Values.Quote.divider();
        var entry = new BuySellEntry(portfolio, portfolio.getReferenceAccount());
        entry.setType(type);
        entry.setDate(LocalDate.parse(date).atStartOfDay());
        entry.setSecurity(security);
        entry.setShares(Values.Share.factorize(shares));
        entry.setCurrencyCode(CurrencyUnit.EUR);
        entry.setAmount(Values.Amount.factorize(Math.round(price * shares * 100) / 100d));
        entry.insert();
    }
}
