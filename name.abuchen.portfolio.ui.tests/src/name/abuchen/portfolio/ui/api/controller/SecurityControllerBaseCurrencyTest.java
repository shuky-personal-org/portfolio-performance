package name.abuchen.portfolio.ui.api.controller;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;

import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.ui.api.dto.SecurityDto;

/**
 * The cached security record is in the security currency
 * (enforceBaseCurrency=false); the served base-currency market value must be
 * that value converted to the client's base currency (INT-398). The API serves
 * decimal currency units with cents (INT-406).
 */
@SuppressWarnings("nls")
public class SecurityControllerBaseCurrencyTest
{
    private static Money usd(double amount)
    {
        return Money.of(CurrencyUnit.USD, Values.Amount.factorize(amount));
    }

    /**
     * USD 1,000 in a EUR client: 2015-01-09 rate 1.1813 (EUR 846.53),
     * 2015-01-16 rate 1.1588 (EUR 862.96). Before the fix the base value was
     * the unconverted USD 1,000.
     */
    @Test
    public void baseCurrencyValueIsConvertedAtTheValuationDate()
    {
        var dto = new SecurityDto();
        SecurityController.setHoldingValues(dto, usd(1000), new TestCurrencyConverter(CurrencyUnit.EUR),
                        new TestCurrencyConverter(CurrencyUnit.USD), LocalDate.parse("2015-01-09"));

        assertThat(dto.getTotalHoldingValueBaseCurrency(), closeTo(846.53, 0.00001));
        assertThat(dto.getTotalHoldingValueSecurityCurrency(), closeTo(1000, 0.00001));

        var later = new SecurityDto();
        SecurityController.setHoldingValues(later, usd(1000), new TestCurrencyConverter(CurrencyUnit.EUR),
                        new TestCurrencyConverter(CurrencyUnit.USD), LocalDate.parse("2015-01-16"));

        assertThat(later.getTotalHoldingValueBaseCurrency(), closeTo(862.96, 0.00001));
        assertThat(later.getTotalHoldingValueSecurityCurrency(), closeTo(1000, 0.00001));
    }

    @Test
    public void sameCurrencyIsUnchangedAndMissingValueIsNotSet()
    {
        var dto = new SecurityDto();
        SecurityController.setHoldingValues(dto,
                        Money.of(CurrencyUnit.EUR, Values.Amount.factorize(500)),
                        new TestCurrencyConverter(CurrencyUnit.EUR), new TestCurrencyConverter(CurrencyUnit.EUR),
                        LocalDate.parse("2015-01-09"));
        assertThat(dto.getTotalHoldingValueBaseCurrency(), closeTo(500, 0.00001));

        var none = new SecurityDto();
        SecurityController.setHoldingValues(none, null, new TestCurrencyConverter(CurrencyUnit.EUR),
                        new TestCurrencyConverter(CurrencyUnit.USD), LocalDate.parse("2015-01-09"));
        assertThat(none.getTotalHoldingValueBaseCurrency(), is(nullValue()));
    }
}
