package name.abuchen.portfolio.ui.api.crosscheck;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.AccountSnapshot;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.PortfolioSnapshot;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.ui.api.controller.SecurityAccountsController;
import name.abuchen.portfolio.ui.api.crosscheck.RowCollector.Key;

/**
 * INT-424: checks that the securities accounts plus the cash accounts add up
 * to the client total, and names every short position (shares &lt; 0), the
 * positions on which the fork and upstream value differently.
 * <p>
 * The fork values a short at 0 (PortfolioSnapshot#getValue,
 * SecurityPosition#calculateValue, ClientSnapshotIterator); upstream counts it
 * as {@code shares × price}, a negative amount. The short rows show that
 * amount, the price it uses and why the position may not exist any more (an
 * expired option without a closing transaction, a stale price, the
 * underlying's price on an option).
 */
final class AccountsSumCheck
{
    /** options tickers as SecurityController recognises them: YYMMDD + C/P + strike × 1000 (8 digits) */
    private static final Pattern OPTION_TICKER = Pattern.compile(".*(\\d{6})([CP])(\\d{8})$");

    /** a price older than this many days on the valuation date is flagged */
    static final int STALE_PRICE_DAYS = 7;

    private AccountsSumCheck()
    {
    }

    /** the value upstream's SecurityPosition#calculateValue gives the position (negative for a short) */
    static Money upstreamValue(SecurityPosition position)
    {
        long amount = BigDecimal.valueOf(position.getShares()) //
                        .movePointLeft(Values.Share.precision())
                        .multiply(BigDecimal.valueOf(position.getPrice().getValue()), Values.MC)
                        .movePointLeft(Values.Quote.precisionDeltaToMoney()) //
                        .setScale(0, RoundingMode.HALF_UP).longValue();
        return Money.of(position.getInvestmentVehicle().getCurrencyCode(), amount);
    }

    /** expiry and strike of an options contract, parsed from its ticker */
    record OptionTerms(LocalDate expiry, char type, double strike)
    {
    }

    static OptionTerms optionTerms(Security security)
    {
        String ticker = security.getTickerSymbol();
        if (ticker == null)
            return null;
        var m = OPTION_TICKER.matcher(ticker.replaceAll("\\s+", ""));
        if (!m.matches())
            return null;
        try
        {
            String d = m.group(1);
            LocalDate expiry = LocalDate.of(2000 + Integer.parseInt(d.substring(0, 2)),
                            Integer.parseInt(d.substring(2, 4)), Integer.parseInt(d.substring(4, 6)));
            return new OptionTerms(expiry, m.group(2).charAt(0), Long.parseLong(m.group(3)) / 1000d);
        }
        catch (DateTimeException | NumberFormatException e)
        {
            return null;
        }
    }

    /**
     * The flags that explain why a short may be valued wrongly or may not
     * exist any more.
     */
    static List<String> flags(SecurityPosition position, LocalDate date)
    {
        List<String> flags = new ArrayList<>();
        Security security = position.getSecurity();
        double price = position.getPrice().getValue() / Values.Quote.divider();

        OptionTerms terms = optionTerms(security);
        if (terms != null)
        {
            if (terms.expiry().isBefore(date))
                flags.add("option expired on " + terms.expiry() + " but the position is still open (no closing, "
                                + "expiry or assignment transaction)");
            if (terms.strike() > 0 && price >= terms.strike())
                flags.add("price " + Values.Quote.format(position.getPrice().getValue()) + " is at or above the strike "
                                + terms.strike() + ": likely the underlying's price, not the option's");
        }

        var quote = security.getSecurityPrice(date);
        if (quote.getValue() == 0L)
            flags.add("no quote on or before " + date + ": price of the last transaction");
        else if (position.getPrice().getDate() != null
                        && position.getPrice().getDate().isBefore(date.minusDays(STALE_PRICE_DAYS)))
            flags.add("price is stale (from " + position.getPrice().getDate() + ")");

        return flags;
    }

    /**
     * Diagnostics rows (not counted in the summary) on the given date: per
     * securities account with shorts, one row with the positions listed, and
     * one row per short position. fork = the value the fork serves (0),
     * upstream = shares × price.
     */
    static void shortPositionRows(RowCollector rows, Client client, CurrencyConverter converter, LocalDate date,
                    String period)
    {
        for (Portfolio portfolio : client.getPortfolios())
        {
            PortfolioSnapshot snapshot = PortfolioSnapshot.create(portfolio, converter, date);
            List<SecurityPosition> shorts = snapshot.getPositions().stream().filter(p -> p.getShares() < 0)
                            .sorted((a, b) -> Long.compare(upstreamValue(a).with(converter.at(date)).getAmount(),
                                            upstreamValue(b).with(converter.at(date)).getAmount()))
                            .toList();
            if (shorts.isEmpty())
                continue;

            String field = "short positions in securities account " + portfolio.getName();
            double total = 0;
            List<String> listed = new ArrayList<>();
            int index = 0;
            for (SecurityPosition position : shorts)
            {
                Money value = upstreamValue(position);
                double base = value.with(converter.at(date)).getAmount() / Values.Amount.divider();
                total += base;

                Security security = position.getSecurity();
                List<String> flags = flags(position, date);
                String line = CrossCheckService.label(security) + ": shares "
                                + Values.Share.format(position.getShares()) + ", price "
                                + Values.Quote.format(position.getPrice().getValue()) + " "
                                + security.getCurrencyCode() + " of " + position.getPrice().getDate() + ", value "
                                + Values.Money.format(value)
                                + (value.getCurrencyCode().equals(client.getBaseCurrency()) ? ""
                                                : " (" + String.format("%.2f", base) + " " + client.getBaseCurrency()
                                                                + ")")
                                + (flags.isEmpty() ? "" : "; " + String.join("; ", flags));
                listed.add(line);

                if (index++ < CrossCheckService.MAX_BREAKDOWN_ROWS)
                    rows.compare(new Key(CrossCheckService.AREA_DIAGNOSTICS, security.getUUID(),
                                    CrossCheckService.label(security), field, period), 0d, base, RowCollector.CENTS,
                                    ExpectedDeviation.SHORT_VALUED_ZERO, line);
            }

            rows.compare(new Key(CrossCheckService.AREA_DIAGNOSTICS, portfolio.getUUID(), portfolio.getName(), field,
                            period), 0d, total, RowCollector.CENTS, ExpectedDeviation.SHORT_VALUED_ZERO,
                            shorts.size() + " short position(s), upstream value " + String.format("%.2f", total) + " "
                                            + client.getBaseCurrency() + ": " + String.join(" | ", listed));
        }
    }

    /**
     * The client total by upstream's rule (upstream master 237c3b4fe:
     * ClientSnapshot L123 adds the joint portfolio's getValue, which sums
     * SecurityPosition#calculateValue = shares × price of every position, a
     * short included). The fork's client total plus the upstream value of the
     * joint portfolio's net-short positions.
     */
    static Money upstreamRuleClientTotal(ClientSnapshot snapshot, CurrencyConverter converter, LocalDate date)
    {
        long shorts = snapshot.getJointPortfolio().getPositions().stream().filter(p -> p.getShares() < 0)
                        .mapToLong(p -> upstreamValue(p).with(converter.at(date)).getAmount()).sum();
        return snapshot.getMonetaryAssets().add(Money.of(snapshot.getCurrencyCode(), shorts));
    }

    /**
     * Counted row (accounts area): the fork's client total against the client
     * total by upstream's rule. Equal without a net-short position; with one
     * the difference is {@link ExpectedDeviation#SHORT_VALUED_ZERO}, so a
     * future open short shows up as 'expected' with the positions named,
     * not silently.
     */
    static CrossCheckRow upstreamRuleRow(RowCollector rows, Client client, CurrencyConverter converter, LocalDate date,
                    String period)
    {
        ClientSnapshot snapshot = ClientSnapshot.create(client, converter, date);
        var netShorts = snapshot.getJointPortfolio().getPositions().stream().filter(p -> p.getShares() < 0)
                        .toList();
        String note = "fork: ClientSnapshot#getMonetaryAssets (shorts at 0); upstream: the same plus shares × price "
                        + "of the client's net-short positions (upstream ClientSnapshot L123, SecurityPosition L97-105)";
        if (!netShorts.isEmpty())
        {
            List<String> names = new ArrayList<>();
            for (SecurityPosition p : netShorts)
                names.add(CrossCheckService.label(p.getSecurity()) + " " + Values.Share.format(p.getShares()) + " × "
                                + Values.Quote.format(p.getPrice().getValue()) + " = " + String.format("%.2f",
                                                upstreamValue(p).with(converter.at(date)).getAmount()
                                                                / Values.Amount.divider()));
            note += "; net-short positions: " + String.join(", ", names)
                            + " (per account: diagnostics 'short positions in securities account')";
        }
        return rows.compare(new Key(CrossCheckService.AREA_ACCOUNTS, null, "portfolio",
                        "totalValue vs the client total by upstream's short rule", period),
                        snapshot.getMonetaryAssets().getAmount() / Values.Amount.divider(),
                        upstreamRuleClientTotal(snapshot, converter, date).getAmount() / Values.Amount.divider(),
                        RowCollector.CENTS, netShorts.isEmpty() ? null : ExpectedDeviation.SHORT_VALUED_ZERO, note);
    }

    /** the sum of the securities accounts and the cash accounts, as /securityaccounts and /accounts serve them */
    static Money accountsPlusCash(Client client, CurrencyConverter converter, LocalDate date)
    {
        long sum = 0;
        for (Portfolio portfolio : client.getPortfolios())
            sum += SecurityAccountsController.marketValue(PortfolioSnapshot.create(portfolio, converter, date))
                            .getAmount();
        for (Account account : client.getAccounts())
            sum += AccountSnapshot.create(account, converter, date).getFunds().getAmount();
        return Money.of(converter.getTermCurrency(), sum);
    }

    /** a security held long in one securities account and short in another on the date */
    record Offset(Security security, long nettedShares, long accountsValue, long clientTotalValue)
    {
        /** the part of the accounts' value the client total does not have (base currency, in cents) */
        long gap()
        {
            return accountsValue - clientTotalValue;
        }
    }

    /**
     * The securities held long in one securities account and short in another
     * on the date: the client total values the joint portfolio, where they
     * net, before a short is valued at 0; the accounts value each short at 0
     * on its own. They are the one source of a gap between the two under the
     * shared rule.
     */
    static List<Offset> offsets(Client client, CurrencyConverter converter, LocalDate date)
    {
        return offsets(client, ClientSnapshot.create(client, converter, date), converter, date);
    }

    private static List<Offset> offsets(Client client, ClientSnapshot snapshot, CurrencyConverter converter,
                    LocalDate date)
    {
        Map<Security, long[]> bySecurity = new LinkedHashMap<>();
        for (Portfolio portfolio : client.getPortfolios())
            for (SecurityPosition p : PortfolioSnapshot.create(portfolio, converter, date).getPositions())
            {
                // [long shares, short shares (negative), long value in the base currency]
                long[] values = bySecurity.computeIfAbsent(p.getSecurity(), s -> new long[3]);
                if (p.getShares() > 0)
                {
                    values[0] += p.getShares();
                    values[2] += p.calculateValue().with(converter.at(date)).getAmount();
                }
                else
                {
                    values[1] += p.getShares();
                }
            }

        List<Offset> result = new ArrayList<>();
        Map<Security, SecurityPosition> joint = null;
        for (var entry : bySecurity.entrySet())
        {
            long[] v = entry.getValue();
            if (v[0] <= 0 || v[1] >= 0)
                continue;
            if (joint == null)
                joint = snapshot.getJointPortfolio().getPositionsBySecurity();
            SecurityPosition position = joint.get(entry.getKey());
            long jointValue = position == null ? 0 : position.calculateValue().with(converter.at(date)).getAmount();
            result.add(new Offset(entry.getKey(), Math.min(v[0], -v[1]), v[2], jointValue));
        }
        return result;
    }

    /**
     * One row per date (counted, accounts area): securities accounts + cash
     * accounts against the client total (ClientSnapshot#getMonetaryAssets,
     * served as /totalValue). A difference is expected only if it is exactly
     * the netted value of the securities held long in one account and short
     * in another ({@link ExpectedDeviation#SHORT_NETTED_IN_CLIENT_TOTAL}).
     */
    static CrossCheckRow sumRow(RowCollector rows, Client client, CurrencyConverter converter, LocalDate date,
                    String period)
    {
        double accounts = accountsPlusCash(client, converter, date).getAmount() / Values.Amount.divider();
        ClientSnapshot snapshot = ClientSnapshot.create(client, converter, date);
        double total = snapshot.getMonetaryAssets().getAmount() / Values.Amount.divider();

        StringBuilder note = new StringBuilder("day-end ").append(date)
                        .append("; fork: sum of /securityaccounts values + /accounts values in the base currency; "
                                        + "reference: client total (ClientSnapshot#getMonetaryAssets, /totalValue)");

        List<Offset> offsets = offsets(client, snapshot, converter, date);
        ExpectedDeviation expected = null;
        if (!offsets.isEmpty())
        {
            double explained = offsets.stream().mapToLong(Offset::gap).sum() / Values.Amount.divider();
            if (RowCollector.matches(accounts - total, explained, RowCollector.CENTS))
                expected = ExpectedDeviation.SHORT_NETTED_IN_CLIENT_TOTAL;

            List<String> names = new ArrayList<>();
            for (Offset o : offsets)
                names.add(CrossCheckService.label(o.security()) + " " + Values.Share.format(o.nettedShares())
                                + " shares netted, " + String.format("%.2f", o.gap() / Values.Amount.divider()));
            note.append("; held long in one securities account and short in another (the client total nets them, "
                            + "the accounts value the short at 0), together ").append(String.format("%.2f", explained))
                            .append(": ").append(String.join(", ", names));
        }

        return rows.compare(new Key(CrossCheckService.AREA_ACCOUNTS, null, "portfolio",
                        "securities accounts + cash accounts vs client total", period), accounts, total,
                        RowCollector.CENTS, expected, note.toString());
    }
}
