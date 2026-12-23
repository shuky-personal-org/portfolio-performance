package name.abuchen.portfolio.ui.api.controller;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;

import java.time.LocalDate;
import java.util.List;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.AccountSnapshot;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.PortfolioSnapshot;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceSnapshot;
import name.abuchen.portfolio.util.Interval;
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

    /**
     * G-F6, INT-424. Two securities accounts share one deposit account (cash
     * 2000 - 1000 + 1000 = 2000). PA holds +10 shares, PB -10. The securities
     * accounts use the client total's rule (a short has no market value): PA
     * 1000, PB 0. INT-422 had valued PB at -1000 in the accounts only, which
     * on the real portfolio put the accounts 428k below the client total. The
     * client total nets the joint position to 0 shares (2000), so this
     * cross-account case keeps a gap of the short's value (3000 vs 2000), a
     * documented fork deviation (docs/CORNER-CASES.md G-F6).
     */
    @Test
    public void securitiesAccountValuesUseTheClientTotalsShortRule()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        var security = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2025-01-02", Values.Quote.factorize(100)) //
                        .addPrice("2025-01-31", Values.Quote.factorize(100)) //
                        .addTo(client);
        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2025-01-01", Values.Amount.factorize(2000)) //
                        .addTo(client);
        var pa = new PortfolioBuilder(account) //
                        .buy(security, "2025-01-02", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);
        var pb = new PortfolioBuilder(account) //
                        .sell(security, "2025-01-02", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var date = LocalDate.parse("2025-01-31");
        double valueA = SecurityAccountsController.marketValue(PortfolioSnapshot.create(pa, converter, date))
                        .getAmount() / Values.Amount.divider();
        double valueB = SecurityAccountsController.marketValue(PortfolioSnapshot.create(pb, converter, date))
                        .getAmount() / Values.Amount.divider();
        double cash = AccountsController.accountValue(AccountSnapshot.create(account, converter, date));
        double clientTotal = ClientSnapshot.create(client, converter, date).getMonetaryAssets().getAmount()
                        / Values.Amount.divider();

        assertThat(cash, closeTo(2000, 0.001));
        assertThat(valueA, closeTo(1000, 0.001));
        assertThat(valueB, closeTo(0, 0.001)); // INT-422: -1000
        assertThat(clientTotal, closeTo(2000, 0.001));
        assertThat(valueA + valueB + cash, closeTo(3000, 0.001));
    }

    /**
     * CC-10. Before: avgPricePerShare was left out (null) for a closed position;
     * upstream's getCostPerSharesHeld returns 0 without long shares and the API
     * now serves it.
     */
    @Test
    public void closedPositionServesAvgPricePerShareZero()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        var security = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2025-01-02", Values.Quote.factorize(50)) //
                        .addPrice("2025-02-28", Values.Quote.factorize(50)) //
                        .addTo(client);
        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2025-01-01", Values.Amount.factorize(1000)) //
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .sell(security, "2025-01-02", Values.Share.factorize(10), Values.Amount.factorize(500)) //
                        .buy(security, "2025-02-01", Values.Share.factorize(10), Values.Amount.factorize(400)) //
                        .addTo(client);

        var converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        var snapshot = LazySecurityPerformanceSnapshot.create(client, converter,
                        Interval.of(LocalDate.parse("1900-01-01"), LocalDate.parse("2025-02-28")));
        var record = snapshot.getRecord(security).orElseThrow();

        assertThat(record.getSharesHeld(), is(0L));
        var avg = SecurityController.avgPricePerShare(record);
        assertThat(avg == null, is(false)); // before: not served
        assertThat(avg, closeTo(0, 0.00001));
    }
}
