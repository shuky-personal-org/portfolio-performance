package name.abuchen.portfolio.ui.api.controller;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;

/**
 * The options earnings endpoint converts option trades into the base currency
 * with the exchange rate recorded on the transaction, as upstream's trades do
 * since 29734ee58 (EP-11 R10.2b, INT-390).
 */
@SuppressWarnings("nls")
public class OptionsControllerCurrencyTest
{
    private static final LocalDate DATE = LocalDate.parse("2015-01-09");

    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static Money usd(double amount)
    {
        return Money.of(CurrencyUnit.USD, Values.Amount.factorize(amount));
    }

    private static Security option(String currency)
    {
        var security = new SecurityBuilder(currency).addTo(new Client());
        security.setName("SPXW 16JAN15 2000 P");
        return security;
    }

    /**
     * USD option sold from a EUR account (gross value EUR 800 = USD 1,000,
     * fees EUR 8), base currency USD. Before, the amounts were converted with
     * the rate of the day (1.1813): EUR 792 = USD 935.59.
     */
    @Test
    public void usesTheExchangeRateOfTheTransaction()
    {
        var tx = new PortfolioTransaction(DATE.atStartOfDay(), CurrencyUnit.EUR, Values.Amount.factorize(792),
                        option(CurrencyUnit.USD), Values.Share.factorize(100), PortfolioTransaction.Type.SELL,
                        Values.Amount.factorize(8), 0);
        tx.addUnit(new Unit(Unit.Type.GROSS_VALUE, eur(800), usd(1000), BigDecimal.valueOf(0.8)));

        var converter = new TestCurrencyConverter(CurrencyUnit.USD);

        assertThat(OptionsController.toBaseCurrency(tx, tx.getMonetaryAmount(), converter), is(usd(990)));
        assertThat(OptionsController.toBaseCurrency(tx, tx.getUnitSum(Unit.Type.FEE), converter), is(usd(10)));
    }

    /**
     * Without an exchange rate on the transaction, the rate of the day is used
     * (unchanged).
     */
    @Test
    public void usesTheRateOfTheDayWithoutAnExchangeRateOnTheTransaction()
    {
        var tx = new PortfolioTransaction(DATE.atStartOfDay(), CurrencyUnit.EUR, Values.Amount.factorize(1000),
                        option(CurrencyUnit.USD), Values.Share.factorize(100), PortfolioTransaction.Type.SELL, 0, 0);

        // 1,000 EUR x 1.1813
        assertThat(OptionsController.toBaseCurrency(tx, tx.getMonetaryAmount(),
                        new TestCurrencyConverter(CurrencyUnit.USD)), is(usd(1181.30)));
    }

    /**
     * An option traded in a foreign currency from an account in that currency
     * (the usual IBKR case) is converted with the rate of the day (unchanged),
     * and an amount already in the base currency is kept.
     */
    @Test
    public void foreignOptionFromForeignAccountUsesTheRateOfTheDay()
    {
        var tx = new PortfolioTransaction(DATE.atStartOfDay(), CurrencyUnit.USD, Values.Amount.factorize(1000),
                        option(CurrencyUnit.USD), Values.Share.factorize(100), PortfolioTransaction.Type.SELL, 0, 0);

        // 1,000 USD / 1.1813 (inverse rate 0.8465250148)
        assertThat(OptionsController.toBaseCurrency(tx, tx.getMonetaryAmount(),
                        new TestCurrencyConverter(CurrencyUnit.EUR)), is(Money.of(CurrencyUnit.EUR, 84653)));

        assertThat(OptionsController.toBaseCurrency(tx, tx.getMonetaryAmount(),
                        new TestCurrencyConverter(CurrencyUnit.USD)), is(usd(1000)));
    }
}
