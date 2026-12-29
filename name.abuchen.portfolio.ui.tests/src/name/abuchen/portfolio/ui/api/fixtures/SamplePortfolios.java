package name.abuchen.portfolio.ui.api.fixtures;

import static name.abuchen.portfolio.junit.PortfolioBuilder.amountOf;
import static name.abuchen.portfolio.junit.PortfolioBuilder.quoteOf;
import static name.abuchen.portfolio.junit.PortfolioBuilder.sharesOf;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.ui.wizards.splits.StockSplitModel;

/**
 * The made-up "sample portfolios" of the API tests. Every client has the base
 * currency EUR; dates are in January 2015, for which TestCurrencyConverter has
 * exchange rates. Each method returns a new client.
 */
@SuppressWarnings("nls")
public final class SamplePortfolios
{
    private SamplePortfolios()
    {
    }

    /** Three buys (one of them an inbound delivery) of two securities. */
    public static Client plainBuys()
    {
        var client = new Client();
        Security alpha = security("Alpha", CurrencyUnit.EUR).addPrice("2015-01-16", quoteOf(60)).addTo(client);
        Security beta = security("Beta", CurrencyUnit.EUR).addPrice("2015-01-16", quoteOf(18)).addTo(client);

        new PortfolioBuilder() //
                        .buy(alpha, "2015-01-05", sharesOf(10), amountOf(501), amountOf(1), 0)
                        .inbound_delivery(beta, "2015-01-06", sharesOf(20), amountOf(400))
                        .buy(alpha, "2015-01-07", sharesOf(5), amountOf(278), amountOf(2), amountOf(1)) //
                        .addTo(client);
        return client;
    }

    /** Two lots, sold in two parts; the second sale spans both lots. */
    public static Client partialSells()
    {
        var client = new Client();
        Security gamma = security("Gamma", CurrencyUnit.EUR).addPrice("2015-01-16", quoteOf(130)).addTo(client);

        new PortfolioBuilder() //
                        .buy(gamma, "2015-01-05", sharesOf(10), amountOf(1010), amountOf(10), 0)
                        .buy(gamma, "2015-01-06", sharesOf(10), amountOf(1200))
                        .sell(gamma, "2015-01-07", sharesOf(4), amountOf(430), amountOf(4), amountOf(6))
                        .sell(gamma, "2015-01-09", sharesOf(8), amountOf(992), amountOf(8)) //
                        .addTo(client);
        return client;
    }

    /**
     * A 2:1 split on 2015-01-08, applied the way the split wizard of the
     * application does it: earlier transactions and quotes are rewritten.
     */
    public static Client splitAfterBuy()
    {
        var client = new Client();
        Security delta = security("Delta", CurrencyUnit.EUR) //
                        .addPrice("2015-01-07", quoteOf(104)) //
                        .addPrice("2015-01-16", quoteOf(58)) //
                        .addTo(client);

        new PortfolioBuilder() //
                        .buy(delta, "2015-01-05", sharesOf(10), amountOf(1000))
                        .buy(delta, "2015-01-09", sharesOf(3), amountOf(162))
                        .sell(delta, "2015-01-12", sharesOf(5), amountOf(300)) //
                        .addTo(client);

        var split = new StockSplitModel(client, delta);
        split.setExDate(LocalDate.parse("2015-01-08"));
        split.setNewShares(BigDecimal.valueOf(2));
        split.setOldShares(BigDecimal.ONE);
        split.applyChanges();

        return client;
    }

    /** A USD security, bought and partly delivered out in USD. */
    public static Client foreignCurrency()
    {
        var client = new Client();
        Security epsilon = security("Epsilon", CurrencyUnit.USD).addPrice("2015-01-16", quoteOf(127.468))
                        .addTo(client);

        Portfolio portfolio = new PortfolioBuilder().addTo(client);
        portfolio.addTransaction(usd(PortfolioTransaction.Type.DELIVERY_INBOUND, epsilon, "2015-01-09T00:00", 10,
                        1181.30));
        portfolio.addTransaction(usd(PortfolioTransaction.Type.DELIVERY_OUTBOUND, epsilon, "2015-01-12T00:00", 4,
                        590.20));
        return client;
    }

    /** A security with a price but no transactions. */
    public static Client noBuys()
    {
        var client = new Client();
        security("Zeta", CurrencyUnit.EUR).addPrice("2015-01-16", quoteOf(10)).addTo(client);
        new PortfolioBuilder().addTo(client);
        return client;
    }

    private static SecurityBuilder security(String name, String currency)
    {
        var builder = new SecurityBuilder(currency);
        builder.get().setName(name);
        return builder;
    }

    /**
     * A transaction in the currency of the USD security, hence without a gross
     * value unit (PortfolioBuilder books in EUR only).
     */
    private static PortfolioTransaction usd(PortfolioTransaction.Type type, Security security, String dateTime,
                    double shares, double amount)
    {
        return new PortfolioTransaction(LocalDateTime.parse(dateTime), CurrencyUnit.USD, amountOf(amount), security,
                        sharesOf(shares), type, 0, 0);
    }
}
