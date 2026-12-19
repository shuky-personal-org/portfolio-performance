package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;

import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientSnapshot;

/**
 * INT-424: the securities accounts plus the cash accounts add up to the client
 * total (shorts valued at 0 on both sides, the fork's rule), and the
 * cross-check names each short position with the value upstream would give it.
 */
@SuppressWarnings("nls")
public class AccountsSumCheckTest
{
    private static final TestCurrencyConverter CONVERTER = new TestCurrencyConverter(CurrencyUnit.EUR);

    private static double amount(long value)
    {
        return value / Values.Amount.divider();
    }

    private static double clientTotal(Client client, LocalDate date)
    {
        return amount(ClientSnapshot.create(client, CONVERTER, date).getMonetaryAssets().getAmount());
    }

    private static double accountsPlusCash(Client client, LocalDate date)
    {
        return amount(AccountsSumCheck.accountsPlusCash(client, CONVERTER, date).getAmount());
    }

    /**
     * An open short next to a long position in the same securities account:
     * cash 1000 - 1000 (buy) + 250 (short sale) = 250, the long is worth 1100,
     * the short 5 × 60 = 300 is valued at 0. Accounts + cash = client total =
     * 1350; upstream would value the short at -300.
     */
    @Test
    public void openShortAddsUpToTheClientTotal()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        var longSecurity = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2025-01-02", Values.Quote.factorize(100)) //
                        .addPrice("2025-01-31", Values.Quote.factorize(110)) //
                        .addTo(client);
        var shortSecurity = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2025-01-02", Values.Quote.factorize(50)) //
                        .addPrice("2025-01-31", Values.Quote.factorize(60)) //
                        .addTo(client);
        shortSecurity.setName("Short Co");
        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2025-01-01", Values.Amount.factorize(1000)) //
                        .addTo(client);
        var portfolio = new PortfolioBuilder(account) //
                        .buy(longSecurity, "2025-01-02", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .sell(shortSecurity, "2025-01-02", Values.Share.factorize(5), Values.Amount.factorize(250)) //
                        .addTo(client);
        portfolio.setName("IBKR");

        var date = LocalDate.parse("2025-01-31");
        assertThat(clientTotal(client, date), closeTo(1350, 0.001));
        assertThat(accountsPlusCash(client, date), closeTo(1350, 0.001));

        var rows = new RowCollector();
        var sum = AccountsSumCheck.sumRow(rows, client, CONVERTER, date, "today");
        assertThat(sum.getStatus(), is(CrossCheckRow.MATCH));

        AccountsSumCheck.shortPositionRows(rows, client, CONVERTER, date, "today");
        var position = rows.getRows().stream()
                        .filter(r -> shortSecurity.getUUID().equals(r.getItemUuid())).findFirst().orElseThrow();
        assertThat(position.getArea(), is(CrossCheckService.AREA_DIAGNOSTICS));
        assertThat(position.getStatus(), is(CrossCheckRow.EXPECTED));
        assertThat(position.getForkValue(), closeTo(0, 0.001));
        assertThat(position.getUpstreamValue(), closeTo(-300, 0.001));
        assertThat(position.getReason(), containsString("Short Co: shares -5"));
        assertThat(position.getReason(), containsString("price 60"));

        // upstream's rule: 1350 - 300 = 1050, the difference is the documented deviation
        var upstreamRule = AccountsSumCheck.upstreamRuleRow(rows, client, CONVERTER, date, "today");
        assertThat(upstreamRule.getForkValue(), closeTo(1350, 0.001));
        assertThat(upstreamRule.getUpstreamValue(), closeTo(1050, 0.001));
        assertThat(upstreamRule.getStatus(), is(CrossCheckRow.EXPECTED));
        assertThat(upstreamRule.getReason(), containsString("Short Co -5"));

        var account_ = rows.getRows().stream().filter(r -> portfolio.getUUID().equals(r.getItemUuid())).findFirst()
                        .orElseThrow();
        assertThat(account_.getField(), is("short positions in securities account IBKR"));
        assertThat(account_.getUpstreamValue(), closeTo(-300, 0.001));
    }

    /**
     * A short put sold on 2026-11-19 that expired on 2026-11-20 without a
     * closing transaction: the position stays at -1 share. The client total
     * and the accounts both value it at 0 (cash 160 premium); upstream would
     * value it at -160 (the last price) forever, and the row says it expired.
     * A price at the underlying's level (7,291.92 for a 7,115 strike put) is
     * flagged as well.
     */
    @Test
    public void expiredShortOptionWithoutClosingTransaction()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        Security option = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2026-11-19", Values.Quote.factorize(160)) //
                        .addTo(client);
        option.setName("SPXW 20NOV26 7115 P");
        option.setTickerSymbol("SPXW  261120P07115000");
        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2026-11-01", Values.Amount.factorize(1000)) //
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .sell(option, "2026-11-19", Values.Share.factorize(1), Values.Amount.factorize(160)) //
                        .addTo(client);

        var date = LocalDate.parse("2026-12-10");
        assertThat(clientTotal(client, date), closeTo(1160, 0.001));
        assertThat(accountsPlusCash(client, date), closeTo(1160, 0.001));

        var rows = new RowCollector();
        assertThat(AccountsSumCheck.sumRow(rows, client, CONVERTER, date, "today").getStatus(),
                        is(CrossCheckRow.MATCH));

        AccountsSumCheck.shortPositionRows(rows, client, CONVERTER, date, "today");
        var position = rows.getRows().stream().filter(r -> option.getUUID().equals(r.getItemUuid())).findFirst()
                        .orElseThrow();
        assertThat(position.getUpstreamValue(), closeTo(-160, 0.001));
        // upstream's rule keeps valuing the expired option: 1160 - 160 = 1000
        assertThat(AccountsSumCheck.upstreamRuleRow(rows, client, CONVERTER, date, "today").getUpstreamValue(),
                        closeTo(1000, 0.001));
        assertThat(position.getReason(), containsString("[option]"));
        assertThat(position.getReason(), containsString("option expired on 2026-11-20"));
        assertThat(position.getReason(), containsString("price is stale (from 2026-11-19)"));

        // the underlying's price on the option
        option.addPrice(new name.abuchen.portfolio.model.SecurityPrice(LocalDate.parse("2026-12-10"),
                        Values.Quote.factorize(7291.92)));
        assertThat(String.join("; ", AccountsSumCheck.flags(
                        name.abuchen.portfolio.snapshot.PortfolioSnapshot
                                        .create(client.getPortfolios().get(0), CONVERTER, date).getPositions().get(0),
                        date)), containsString("likely the underlying's price"));
        assertThat(clientTotal(client, date), closeTo(accountsPlusCash(client, date), 0.001));
    }

    /**
     * G-F6: +10 in PA, -10 in PB, one deposit account with 2000. The client
     * total nets the joint position to 0 shares (2000); the accounts value PB's
     * short at 0 (PA 1000 + PB 0 + cash 2000 = 3000). The gap is exactly the
     * netted long value, so the row is the documented deviation and names the
     * security; any other gap stays a mismatch.
     */
    @Test
    public void longAndShortInDifferentAccountsIsNamed()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);
        var security = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2025-01-02", Values.Quote.factorize(100)) //
                        .addPrice("2025-01-31", Values.Quote.factorize(100)) //
                        .addTo(client);
        security.setName("S");
        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2025-01-01", Values.Amount.factorize(2000)) //
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .buy(security, "2025-01-02", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);
        new PortfolioBuilder(account) //
                        .sell(security, "2025-01-02", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .addTo(client);

        var date = LocalDate.parse("2025-01-31");
        assertThat(clientTotal(client, date), closeTo(2000, 0.001));
        assertThat(accountsPlusCash(client, date), closeTo(3000, 0.001));

        var row = AccountsSumCheck.sumRow(new RowCollector(), client, CONVERTER, date, "today");
        assertThat(row.getStatus(), is(CrossCheckRow.EXPECTED));
        assertThat(row.getReason(), containsString("S 10 shares netted"));

        // G-F6 by upstream's rule: the joint portfolio nets +10 and -10 to 0
        // shares (no position), so the client total is 2000 under both rules
        var upstreamRule = AccountsSumCheck.upstreamRuleRow(new RowCollector(), client, CONVERTER, date, "today");
        assertThat(upstreamRule.getUpstreamValue(), closeTo(2000, 0.001));
        assertThat(upstreamRule.getStatus(), is(CrossCheckRow.MATCH));

        var offsets = AccountsSumCheck.offsets(client, CONVERTER, date);
        assertThat(offsets.size(), is(1));
        assertThat(amount(offsets.get(0).gap()), closeTo(1000, 0.001));
    }

    @Test
    public void parsesOptionTerms()
    {
        var security = new Security("SPXW 25NOV26 6830 P", CurrencyUnit.USD);
        security.setTickerSymbol("SPXW  261125P06830000");
        var terms = AccountsSumCheck.optionTerms(security);
        assertThat(terms.expiry(), is(LocalDate.parse("2026-11-25")));
        assertThat(terms.type(), is('P'));
        assertThat(terms.strike(), closeTo(6830, 0.0001));

        security.setTickerSymbol("AAPL");
        assertThat(AccountsSumCheck.optionTerms(security) == null, is(true));
    }
}
