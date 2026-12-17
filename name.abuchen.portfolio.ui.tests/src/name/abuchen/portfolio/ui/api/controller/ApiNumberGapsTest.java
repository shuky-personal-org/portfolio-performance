package name.abuchen.portfolio.ui.api.controller;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;

import java.time.LocalDate;
import java.util.List;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.AccountSnapshot;
import name.abuchen.portfolio.ui.api.dto.EarningsTransactionDto;
import name.abuchen.portfolio.ui.api.dto.SecurityDto;

/** INT-406: fork-only API number gaps G-F2, G-F4 and G-F5 (docs/CORNER-CASES.md). */
@SuppressWarnings("nls")
public class ApiNumberGapsTest
{
    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    private static EarningsTransactionDto earning(String type, double base)
    {
        var dto = new EarningsTransactionDto();
        dto.setType(type);
        dto.setAmountInBaseCurrency(base);
        dto.setGrossValueInBaseCurrency(base);
        return dto;
    }

    /** G-F2. Before: interest 100 + interest charge 30 gave a total of 130. */
    @Test
    public void interestChargeReducesTheEarningsTotal()
    {
        var list = List.of(earning("INTEREST", 100), earning("INTEREST_CHARGE", 30));
        assertThat(EarningController.netTotal(list, EarningsTransactionDto::getAmountInBaseCurrency),
                        closeTo(70, 0.0001));
        assertThat(EarningController.netTotal(list, EarningsTransactionDto::getGrossValueInBaseCurrency),
                        closeTo(70, 0.0001));
    }

    /** G-F4. Before: 12.99 was served as 12.0 and -0.75 as 0.0. */
    @Test
    public void moneyDoublesKeepTheCents()
    {
        assertThat(PortfolioController.createMoneyValueDto(eur(12.99), "EUR").getRawValue(), closeTo(12.99, 0.00001));
        assertThat(PortfolioController.createMoneyValueDto(eur(-0.75), "EUR").getRawValue(),
                        closeTo(-0.75, 0.00001));
    }

    /** G-F4. Before: 846.53 EUR was served as 846 and 1000.00 USD as 1000 (whole units). */
    @Test
    public void securityMoneyFieldsKeepTheCents()
    {
        var dto = new SecurityDto();
        SecurityController.setHoldingValues(dto, Money.of(CurrencyUnit.USD, Values.Amount.factorize(1000)),
                        new TestCurrencyConverter(CurrencyUnit.EUR), new TestCurrencyConverter(CurrencyUnit.USD),
                        LocalDate.parse("2015-01-09"));
        assertThat(dto.getTotalHoldingValueBaseCurrency(), closeTo(846.53, 0.00001));
        assertThat(dto.getTotalHoldingValueSecurityCurrency(), closeTo(1000.00, 0.00001));
    }

    /**
     * G-F5. The series stays in the base currency (pp-web's interest projection
     * divides base-currency interest by it); the label is the response field
     * valueCurrencyCode. Before: 1000 USD in a EUR client was served as 846.53
     * with only the account currency USD as label.
     */
    @Test
    public void accountValuesAreInTheBaseCurrency()
    {
        var client = new Client();
        var account = new AccountBuilder(CurrencyUnit.USD) //
                        .deposit_("2015-01-05", Values.Amount.factorize(1000)) //
                        .addTo(client);

        var snapshot = AccountSnapshot.create(account, new TestCurrencyConverter(CurrencyUnit.EUR),
                        LocalDate.parse("2015-01-09"));

        assertThat(AccountsController.accountValue(snapshot), closeTo(846.53, 0.00001));
        // the label of the series: base currency EUR next to the account currency USD
        assertThat(account.getCurrencyCode(), is("USD"));
        assertThat(AccountsController.valueCurrencyCode(client), is("EUR"));
    }
}
