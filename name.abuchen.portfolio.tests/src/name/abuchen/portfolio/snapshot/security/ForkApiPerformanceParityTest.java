package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.junit.BeforeClass;
import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot.CategoryType;
import name.abuchen.portfolio.util.Interval;

/**
 * Parity test for the Lazy* port (EP-11 R10.1, INT-372).
 * <p>
 * Records the per-security figures the fork's API reads (see
 * {@code SecurityPerformanceSnapshotCacheService} and
 * {@code SecurityController#calculateHoldingsData}) plus the capital gains
 * categories of {@link ClientPerformanceSnapshot} (FIFO and moving average,
 * with the fork's FOREX_CAPITAL_GAINS split) and the totals of
 * {@link DailyCapitalGainsCalculation} on a client with several currencies
 * (EUR base, USD securities bought from EUR and USD accounts with and without
 * forex units) and short positions (closed and open, USD and EUR).
 * <p>
 * The golden values were recorded on {@code upstream-sync} at d8d6c1191, i.e.
 * with the old SecurityPerformanceRecord/SecurityPerformanceSnapshot, before
 * the port (commit "Tests: record API per-security golden values before the
 * Lazy* port"). The port only changed the getters this test calls; the
 * golden values must not change.
 * <p>
 * Expected changes since then (EP-11 R10.2, INT-376), each traced to a
 * commit; every other value is unchanged:
 * <ul>
 * <li>2566fd355 (FIFO capital gains use the transaction exchange rate): the
 * FIFO split of the unrealized gains of the USD stocks bought from a EUR
 * account moves between CAPITAL_GAINS and FOREX_CAPITAL_GAINS, the sum stays
 * the same. A: forex EUR 24.46 -> 26.44 (capital gains EUR 100.36 -> 98.38),
 * F: forex EUR 4.03 -> 4.02 (capital gains EUR -129.45 -> -129.44); client
 * totals CAPITAL_GAINS EUR -35.09 -> -37.06, FOREX_CAPITAL_GAINS EUR 28.49
 * -> 30.46.</li>
 * <li>Average price per share, settled with 3d46df9cc (fork decision in
 * LazySecurityPerformanceRecord#getCostPerSharesHeld): the cost of the FIFO
 * inventory is divided by the shares of that inventory, and is zero if no
 * long shares are held. C (closed short): Long.MAX_VALUE (division by zero
 * shares held) -> 0. E (still short): -12.00 (cover lot cost / negative
 * shares held) -> 0. F (short, then net long 3): USD 85.00 (cost of the
 * 8-share buy / 3 shares held) -> USD 31.875 (the actual price of the 8-share
 * buy), EUR 72.01 -> 27.00375. Applies to the API's avgPricePerShare and to
 * fifo/movingAverageCostPerSharesHeld.</li>
 * <li>INT-390 (the same fixes in the fork's own FIFO,
 * DailyCapitalGainsCalculation, after 92ee2d431): a purchase that covers a
 * short sale adds no FIFO lot; the cost of the covering shares is booked
 * against the realized gain of the short sale, and only the shares held are
 * valued. C (closed short: cover USD 119 = EUR 100.81), E (2 of 5 covered:
 * EUR 36.00) and F (5 of the 8 shares bought cover the short: 5/8 of USD 255
 * = EUR 135.02) move from valued lots to realized. daily.totalRealizedGains
 * EUR 911.81 -> 639.98, daily.totalUnrealizedGains EUR 117.97 -> 131.74. The
 * old unrealized figure valued the cover lots at the quote (C 2 x USD 40, E
 * 2 x EUR 19, F 5 x USD 35); the sum of realized and unrealized drops by
 * that value (EUR 258.06) and is now the gain of the trades.</li>
 * <li>INT-393 (the same booking in the fork's FIFO CapitalGainsCalculation,
 * which feeds /performanceCalculation and ClientPerformanceSnapshot): the cover
 * of a short is booked against realized and adds no lot, so the split matches
 * DailyCapitalGainsCalculation. FIFO only; moving average is unchanged. C
 * (short open at the interval start, covered): realized EUR 0 -> -100.81.
 * E: realized 100.00 -> 64.00, unrealized -36.00 -> 0. F: realized EUR
 * 126.74 -> -8.28 and unrealized -125.42 -> 9.60 (forex 4.02 -> 1.51); in USD
 * 151.00 -> -8.38 and -150.00 -> 9.38. For E and F realized + unrealized
 * is unchanged; C gains its cover cost (-100.81), as the cover is inside the
 * interval and the short proceeds are not. fifo.absoluteDelta (sum of the
 * categories) follows: EUR 917.97 -> 817.16 (-100.81, only C); the moving
 * average figure stays 917.97 here (changed by INT-409, below).</li>
 * <li>INT-409 (G-C4, user decision 2026-12-17): the moving average books the
 * cover of a short against the realized gain as well (no lot, no forex gain
 * for the covered shares), so it equals FIFO for covered shorts. C (cover
 * cost EUR 100.81 was a lot, now realized): realized EUR 0 -> -100.81,
 * unrealized stays 0. E: realized 100.00 -> 64.00, unrealized -36.00
 * -> 0. F: realized EUR 126.74 -> -8.28, unrealized -125.42 -> 9.60 (forex
 * 4.02 -> 1.51). movingAverage.absoluteDelta EUR 917.97 -> 817.16, equal to
 * fifo.absoluteDelta.</li>
 * </ul>
 */
@SuppressWarnings("nls")
public class ForkApiPerformanceParityTest
{
    /** "today" of the API snapshots (the API uses LocalDate.now()) */
    private static final LocalDate TODAY = LocalDate.parse("2015-01-16");

    private static Client client;

    @BeforeClass
    public static void buildClient()
    {
        client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        CurrencyConverter converter = new TestCurrencyConverter();

        Security usdStock = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-02", Values.Quote.factorize(100)) //
                        .addPrice("2015-01-08", Values.Quote.factorize(110)) //
                        .addPrice("2015-01-14", Values.Quote.factorize(105)) //
                        .addPrice("2015-01-15", Values.Quote.factorize(108)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(112)) //
                        .addTo(client);
        usdStock.setName("A USD stock");

        Security eurStock = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2015-01-02", Values.Quote.factorize(50)) //
                        .addPrice("2015-01-09", Values.Quote.factorize(55)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(52)) //
                        .addTo(client);
        eurStock.setName("B EUR stock");

        Security closedShortOption = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-05", Values.Quote.factorize(150)) //
                        .addPrice("2015-01-12", Values.Quote.factorize(60)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(40)) //
                        .addTo(client);
        closedShortOption.setName("C USD short option (closed)");

        Security openShortOption = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-07", Values.Quote.factorize(150)) //
                        .addPrice("2015-01-14", Values.Quote.factorize(130)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(120)) //
                        .addTo(client);
        openShortOption.setName("D USD short option (open)");

        Security eurShort = new SecurityBuilder(CurrencyUnit.EUR) //
                        .addPrice("2015-01-06", Values.Quote.factorize(20)) //
                        .addPrice("2015-01-13", Values.Quote.factorize(18)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(19)) //
                        .addTo(client);
        eurShort.setName("E EUR short stock (partly covered)");

        Security flipToLong = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-06", Values.Quote.factorize(30)) //
                        .addPrice("2015-01-12", Values.Quote.factorize(32)) //
                        .addPrice("2015-01-16", Values.Quote.factorize(35)) //
                        .addTo(client);
        flipToLong.setName("F USD stock (short, then bought more than sold)");

        Account eurAccount = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_("2014-12-01", Values.Amount.factorize(10000)) //
                        .dividend("2015-01-15", Values.Amount.factorize(10), eurStock) //
                        .addTo(client);

        Account usdAccount = new AccountBuilder(CurrencyUnit.USD) //
                        .deposit_("2014-12-31", Values.Amount.factorize(10000)) //
                        .dividend("2015-01-14", Values.Amount.factorize(6), Values.Amount.factorize(1), usdStock) //
                        .addTo(client);

        Portfolio eurPortfolio = new PortfolioBuilder(eurAccount).addTo(client);
        Portfolio usdPortfolio = new PortfolioBuilder(usdAccount).addTo(client);

        // USD stock bought and partly sold from the EUR account (forex units)
        forex(eurPortfolio, eurAccount, converter, PortfolioTransaction.Type.BUY, usdStock, "2015-01-02", 10, 900);
        forex(eurPortfolio, eurAccount, converter, PortfolioTransaction.Type.SELL, usdStock, "2015-01-09", 4, 380);

        // USD stock bought from the USD account (no forex unit)
        trade(usdPortfolio, usdAccount, PortfolioTransaction.Type.BUY, usdStock, "2015-01-06", 5, 520, 2, 0);

        // part of it moves to the EUR portfolio
        PortfolioTransferEntry transfer = new PortfolioTransferEntry(usdPortfolio, eurPortfolio);
        transfer.setDate(LocalDate.parse("2015-01-13").atStartOfDay());
        transfer.setSecurity(usdStock);
        transfer.setShares(Values.Share.factorize(2));
        transfer.setAmount(Values.Amount.factorize(210));
        transfer.setCurrencyCode(CurrencyUnit.USD);
        transfer.insert();

        // EUR stock with fees and taxes
        trade(eurPortfolio, eurAccount, PortfolioTransaction.Type.BUY, eurStock, "2015-01-02", 20, 1000, 5, 0);
        trade(eurPortfolio, eurAccount, PortfolioTransaction.Type.SELL, eurStock, "2015-01-09", 5, 275, 2, 3);

        // short option, sold first and bought back (closed)
        trade(usdPortfolio, usdAccount, PortfolioTransaction.Type.SELL, closedShortOption, "2015-01-05", 2, 300, 1,
                        0);
        trade(usdPortfolio, usdAccount, PortfolioTransaction.Type.BUY, closedShortOption, "2015-01-12", 2, 120, 1, 0);

        // short option, still open
        trade(usdPortfolio, usdAccount, PortfolioTransaction.Type.SELL, openShortOption, "2015-01-07", 3, 450, 1, 0);

        // EUR short stock, partly covered
        trade(eurPortfolio, eurAccount, PortfolioTransaction.Type.SELL, eurShort, "2015-01-06", 5, 100, 0, 0);
        trade(eurPortfolio, eurAccount, PortfolioTransaction.Type.BUY, eurShort, "2015-01-13", 2, 36, 0, 0);

        // USD stock sold short and then bought back with more shares (net long)
        trade(usdPortfolio, usdAccount, PortfolioTransaction.Type.SELL, flipToLong, "2015-01-06", 5, 150, 1, 0);
        trade(usdPortfolio, usdAccount, PortfolioTransaction.Type.BUY, flipToLong, "2015-01-12", 8, 256, 1, 0);
    }

    private static void trade(Portfolio portfolio, Account account, PortfolioTransaction.Type type, Security security,
                    String date, double shares, double amount, double fees, double taxes)
    {
        BuySellEntry entry = new BuySellEntry(portfolio, account);
        entry.setType(type);
        entry.setSecurity(security);
        entry.setDate(LocalDate.parse(date).atStartOfDay());
        entry.setShares(Values.Share.factorize(shares));
        entry.setMonetaryAmount(Money.of(account.getCurrencyCode(), Values.Amount.factorize(amount)));
        if (fees != 0)
            entry.getPortfolioTransaction().addUnit(new Unit(Unit.Type.FEE,
                            Money.of(account.getCurrencyCode(), Values.Amount.factorize(fees))));
        if (taxes != 0)
            entry.getPortfolioTransaction().addUnit(new Unit(Unit.Type.TAX,
                            Money.of(account.getCurrencyCode(), Values.Amount.factorize(taxes))));
        entry.insert();
    }

    private static void forex(Portfolio portfolio, Account account, CurrencyConverter converter,
                    PortfolioTransaction.Type type, Security security, String date, double shares, double amount)
    {
        LocalDate day = LocalDate.parse(date);
        Money money = Money.of(account.getCurrencyCode(), Values.Amount.factorize(amount));
        BuySellEntry entry = new BuySellEntry(portfolio, account);
        entry.setType(type);
        entry.setSecurity(security);
        entry.setDate(day.atStartOfDay());
        entry.setShares(Values.Share.factorize(shares));
        entry.setMonetaryAmount(money);
        entry.getPortfolioTransaction().addUnit(new Unit(Unit.Type.GROSS_VALUE, money,
                        money.with(converter.with(security.getCurrencyCode()).at(day)),
                        converter.getRate(day, security.getCurrencyCode()).getValue()));
        entry.insert();
    }

    @Test
    public void apiPerSecurityFiguresAreUnchanged()
    {
        assertThat(String.join("\n", apiFigures()), is(GOLDEN_API.strip()));
    }

    @Test
    public void fullRecordFiguresAreUnchanged()
    {
        assertThat(String.join("\n", fullRecordFigures()), is(GOLDEN_RECORDS.strip()));
    }

    @Test
    public void clientPerformanceCapitalGainsAreUnchanged()
    {
        assertThat(String.join("\n", clientPerformanceFigures()), is(GOLDEN_CLIENT.strip()));
    }

    /**
     * Mirrors SecurityPerformanceSnapshotCacheService#buildSnapshots and
     * SecurityController#calculateHoldingsData with a fixed "today". Before
     * the port the snapshots calculated only the indicator subsets of INT-5
     * (all-time: costs + dividends, YTD: costs, daily: costs + rate of
     * return); the lazy records calculate what is read.
     */
    private List<String> apiFigures()
    {
        CurrencyConverter baseConverter = new TestCurrencyConverter(CurrencyUnit.EUR);

        Interval allTime = Interval.of(LocalDate.of(1900, 1, 1), TODAY);
        Interval ytd = Interval.of(LocalDate.of(TODAY.getYear(), 1, 1).minusDays(1), TODAY);
        Interval daily = Interval.of(TODAY.minusDays(2), TODAY);

        var allTimeSnapshot = LazySecurityPerformanceSnapshot.create(client, baseConverter, allTime, false);
        var ytdSnapshot = LazySecurityPerformanceSnapshot.create(client, baseConverter, ytd, false);
        var dailySnapshot = LazySecurityPerformanceSnapshot.create(client, baseConverter, daily, false);

        List<String> lines = new ArrayList<>();
        for (Security security : sortedSecurities())
        {
            String p = security.getName() + ".";
            CurrencyConverter securityConverter = baseConverter.with(security.getCurrencyCode());

            Optional<LazySecurityPerformanceRecord> record = allTimeSnapshot.getRecord(security);
            lines.add(p + "allTime.present=" + record.isPresent());
            record.ifPresent(r -> {
                lines.add(p + "sharesHeld=" + r.getSharesHeld());
                lines.add(p + "avgPricePerShare=" + quote(r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED)));
                lines.add(p + "marketValue=" + m(r.getMarketValue()));
                lines.add(p + "marketValueSecurityCurrency="
                                + m(securityConverter.convert(TODAY, r.getMarketValue())));
                lines.add(p + "sumOfDividends=" + m(r.getSumOfDividends()));
                lines.add(p + "sumOfDividendsBase=" + m(baseConverter.convert(TODAY, r.getSumOfDividends())));
                lines.add(p + "unrealizedAllTime=" + m(r.getCapitalGainsOnHoldings(CostMethod.FIFO)));
                lines.add(p + "unrealizedAllTimeBase=" + m(baseConverter.convert(TODAY, r.getCapitalGainsOnHoldings(CostMethod.FIFO))));
            });

            Optional<LazySecurityPerformanceRecord> ytdRecord = ytdSnapshot.getRecord(security);
            lines.add(p + "ytd.present=" + ytdRecord.isPresent());
            ytdRecord.ifPresent(r -> {
                lines.add(p + "unrealizedYTD=" + m(r.getCapitalGainsOnHoldings(CostMethod.FIFO)));
                lines.add(p + "unrealizedYTDBase=" + m(baseConverter.convert(TODAY, r.getCapitalGainsOnHoldings(CostMethod.FIFO))));
            });

            Optional<LazySecurityPerformanceRecord> dailyRecord = dailySnapshot.getRecord(security);
            lines.add(p + "daily.present=" + dailyRecord.isPresent());
            dailyRecord.ifPresent(r -> {
                lines.add(p + "unrealizedDaily=" + m(r.getCapitalGainsOnHoldings(CostMethod.FIFO)));
                lines.add(p + "unrealizedDailyBase=" + m(baseConverter.convert(TODAY, r.getCapitalGainsOnHoldings(CostMethod.FIFO))));
                lines.add(p + "dailyPriceChange=" + num(r.getTrueTimeWeightedRateOfReturn()));
            });
        }
        return lines;
    }

    /**
     * All figures of fully calculated records, in base currency (as used by
     * the views and ClientPerformanceSnapshot) and in security currency (as
     * used by the API).
     */
    private List<String> fullRecordFigures()
    {
        CurrencyConverter converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        Interval interval = Interval.of(LocalDate.parse("2015-01-05"), TODAY);

        List<String> lines = new ArrayList<>();
        for (boolean enforceBaseCurrency : new boolean[] { true, false })
        {
            var snapshot = LazySecurityPerformanceSnapshot.create(client, converter, interval, enforceBaseCurrency);
            for (Security security : sortedSecurities())
            {
                String p = (enforceBaseCurrency ? "base." : "security.") + security.getName() + ".";
                Optional<LazySecurityPerformanceRecord> record = snapshot.getRecord(security);
                lines.add(p + "present=" + record.isPresent());
                record.ifPresent(r -> {
                    lines.add(p + "sharesHeld=" + r.getSharesHeld());
                    lines.add(p + "marketValue=" + m(r.getMarketValue()));
                    lines.add(p + "fifoCost=" + m(r.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED)));
                    lines.add(p + "movingAverageCost=" + m(r.getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED)));
                    lines.add(p + "fifoCostPerSharesHeld=" + quote(r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED)));
                    lines.add(p + "movingAverageCostPerSharesHeld=" + quote(r.getCostPerSharesHeld(CostMethod.MOVING_AVERAGE, TaxesAndFees.NOT_INCLUDED)));
                    lines.add(p + "capitalGainsOnHoldings=" + m(r.getCapitalGainsOnHoldings(CostMethod.FIFO)));
                    lines.add(p + "capitalGainsOnHoldingsPercent=" + num(r.getCapitalGainsOnHoldingsPercent(CostMethod.FIFO)));
                    lines.add(p + "capitalGainsOnHoldingsMovingAverage=" + m(r.getCapitalGainsOnHoldings(CostMethod.MOVING_AVERAGE)));
                    lines.add(p + "fees=" + m(r.getFees()));
                    lines.add(p + "taxes=" + m(r.getTaxes()));
                    lines.add(p + "sumOfDividends=" + m(r.getSumOfDividends()));
                    lines.add(p + "dividendEventCount=" + r.getDividendEventCount());
                    lines.add(p + "irr=" + num(r.getIrr()));
                    lines.add(p + "ttwror=" + num(r.getTrueTimeWeightedRateOfReturn()));
                    lines.add(p + "delta=" + m(r.getDelta()));
                    lines.add(p + "deltaPercent=" + num(r.getDeltaPercent()));
                    lines.add(p + "realized=" + gains(r.getRealizedCapitalGains(CostMethod.FIFO)));
                    lines.add(p + "unrealized=" + gains(r.getUnrealizedCapitalGains(CostMethod.FIFO)));
                    lines.add(p + "realizedMovingAvg=" + gains(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE)));
                    lines.add(p + "unrealizedMovingAvg=" + gains(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE)));
                });
            }
        }
        return lines;
    }

    private List<String> clientPerformanceFigures()
    {
        CurrencyConverter converter = new TestCurrencyConverter(CurrencyUnit.EUR);
        Interval interval = Interval.of(LocalDate.parse("2015-01-05"), TODAY);

        List<String> lines = new ArrayList<>();
        for (boolean useFifo : new boolean[] { true, false })
        {
            var snapshot = new ClientPerformanceSnapshot(client, converter, interval, useFifo);
            String p = useFifo ? "fifo." : "movingAverage.";
            for (CategoryType type : new CategoryType[] { CategoryType.CAPITAL_GAINS, CategoryType.FOREX_CAPITAL_GAINS,
                            CategoryType.REALIZED_CAPITAL_GAINS, CategoryType.FINAL_VALUE })
            {
                var category = snapshot.getCategoryByType(type);
                lines.add(p + type + "=" + m(category.getValuation()));
                for (var position : category.getPositions())
                    lines.add(p + type + "." + position.getLabel() + "=" + m(position.getValue()) + " forex="
                                    + m(position.getForexGain()));
            }
            lines.add(p + "absoluteDelta=" + m(snapshot.getAbsoluteDelta()));
        }

        DailyCapitalGainsCalculation daily = new DailyCapitalGainsCalculation(client, converter,
                        Interval.of(LocalDate.parse("2014-12-31"), TODAY));
        daily.calculate();
        lines.add("daily.totalRealizedGains=" + m(daily.getTotalRealizedGains()));
        lines.add("daily.totalUnrealizedGains=" + m(daily.getTotalUnrealizedGains()));

        return lines;
    }

    private static List<Security> sortedSecurities()
    {
        return client.getSecurities().stream().sorted(Comparator.comparing(Security::getName)).toList();
    }

    private static String gains(CapitalGainsRecord gains)
    {
        return m(gains.getCapitalGains()) + " forex=" + m(gains.getForexCaptialGains());
    }

    private static String m(Money money)
    {
        return money == null ? "null" : money.getCurrencyCode() + " " + money.getAmount();
    }

    private static String quote(Quote quote)
    {
        return quote == null ? "null" : quote.getCurrencyCode() + " " + quote.getAmount();
    }

    private static String num(double value)
    {
        return String.format(java.util.Locale.ROOT, "%.10f", value);
    }

    // @formatter:off
    private static final String GOLDEN_API = """
                    A USD stock.allTime.present=true
                    A USD stock.sharesHeld=1100000000
                    A USD stock.avgPricePerShare=USD 10621090909
                    A USD stock.marketValue=USD 123200
                    A USD stock.marketValueSecurityCurrency=USD 123200
                    A USD stock.sumOfDividends=USD 700
                    A USD stock.sumOfDividendsBase=EUR 604
                    A USD stock.unrealizedAllTime=USD 6168
                    A USD stock.unrealizedAllTimeBase=EUR 5323
                    A USD stock.ytd.present=true
                    A USD stock.unrealizedYTD=USD 6168
                    A USD stock.unrealizedYTDBase=EUR 5323
                    A USD stock.daily.present=true
                    A USD stock.unrealizedDaily=USD 7700
                    A USD stock.unrealizedDailyBase=EUR 6645
                    A USD stock.dailyPriceChange=0.0666666667
                    B EUR stock.allTime.present=true
                    B EUR stock.sharesHeld=1500000000
                    B EUR stock.avgPricePerShare=EUR 4975000000
                    B EUR stock.marketValue=EUR 78000
                    B EUR stock.marketValueSecurityCurrency=EUR 78000
                    B EUR stock.sumOfDividends=EUR 1000
                    B EUR stock.sumOfDividendsBase=EUR 1000
                    B EUR stock.unrealizedAllTime=EUR 3000
                    B EUR stock.unrealizedAllTimeBase=EUR 3000
                    B EUR stock.ytd.present=true
                    B EUR stock.unrealizedYTD=EUR 3000
                    B EUR stock.unrealizedYTDBase=EUR 3000
                    B EUR stock.daily.present=true
                    B EUR stock.unrealizedDaily=EUR -4500
                    B EUR stock.unrealizedDailyBase=EUR -4500
                    B EUR stock.dailyPriceChange=-0.0430853994
                    C USD short option (closed).allTime.present=true
                    C USD short option (closed).sharesHeld=0
                    C USD short option (closed).avgPricePerShare=USD 0
                    C USD short option (closed).marketValue=USD 0
                    C USD short option (closed).marketValueSecurityCurrency=USD 0
                    C USD short option (closed).sumOfDividends=USD 0
                    C USD short option (closed).sumOfDividendsBase=EUR 0
                    C USD short option (closed).unrealizedAllTime=USD -12000
                    C USD short option (closed).unrealizedAllTimeBase=EUR -10356
                    C USD short option (closed).ytd.present=true
                    C USD short option (closed).unrealizedYTD=USD -12000
                    C USD short option (closed).unrealizedYTDBase=EUR -10356
                    C USD short option (closed).daily.present=false
                    D USD short option (open).allTime.present=true
                    D USD short option (open).sharesHeld=-300000000
                    D USD short option (open).avgPricePerShare=USD 0
                    D USD short option (open).marketValue=USD 0
                    D USD short option (open).marketValueSecurityCurrency=USD 0
                    D USD short option (open).sumOfDividends=USD 0
                    D USD short option (open).sumOfDividendsBase=EUR 0
                    D USD short option (open).unrealizedAllTime=USD 0
                    D USD short option (open).unrealizedAllTimeBase=EUR 0
                    D USD short option (open).ytd.present=true
                    D USD short option (open).unrealizedYTD=USD 0
                    D USD short option (open).unrealizedYTDBase=EUR 0
                    D USD short option (open).daily.present=true
                    D USD short option (open).unrealizedDaily=USD 0
                    D USD short option (open).unrealizedDailyBase=EUR 0
                    D USD short option (open).dailyPriceChange=0.0000000000
                    E EUR short stock (partly covered).allTime.present=true
                    E EUR short stock (partly covered).sharesHeld=-300000000
                    E EUR short stock (partly covered).avgPricePerShare=EUR 0
                    E EUR short stock (partly covered).marketValue=EUR 0
                    E EUR short stock (partly covered).marketValueSecurityCurrency=EUR 0
                    E EUR short stock (partly covered).sumOfDividends=EUR 0
                    E EUR short stock (partly covered).sumOfDividendsBase=EUR 0
                    E EUR short stock (partly covered).unrealizedAllTime=EUR -3600
                    E EUR short stock (partly covered).unrealizedAllTimeBase=EUR -3600
                    E EUR short stock (partly covered).ytd.present=true
                    E EUR short stock (partly covered).unrealizedYTD=EUR -3600
                    E EUR short stock (partly covered).unrealizedYTDBase=EUR -3600
                    E EUR short stock (partly covered).daily.present=true
                    E EUR short stock (partly covered).unrealizedDaily=EUR 0
                    E EUR short stock (partly covered).unrealizedDailyBase=EUR 0
                    E EUR short stock (partly covered).dailyPriceChange=0.0000000000
                    F USD stock (short, then bought more than sold).allTime.present=true
                    F USD stock (short, then bought more than sold).sharesHeld=300000000
                    F USD stock (short, then bought more than sold).avgPricePerShare=USD 3187500000
                    F USD stock (short, then bought more than sold).marketValue=USD 10500
                    F USD stock (short, then bought more than sold).marketValueSecurityCurrency=USD 10500
                    F USD stock (short, then bought more than sold).sumOfDividends=USD 0
                    F USD stock (short, then bought more than sold).sumOfDividendsBase=EUR 0
                    F USD stock (short, then bought more than sold).unrealizedAllTime=USD -15100
                    F USD stock (short, then bought more than sold).unrealizedAllTimeBase=EUR -13031
                    F USD stock (short, then bought more than sold).ytd.present=true
                    F USD stock (short, then bought more than sold).unrealizedYTD=USD -15100
                    F USD stock (short, then bought more than sold).unrealizedYTDBase=EUR -13031
                    F USD stock (short, then bought more than sold).daily.present=true
                    F USD stock (short, then bought more than sold).unrealizedDaily=USD 900
                    F USD stock (short, then bought more than sold).unrealizedDailyBase=EUR 777
                    F USD stock (short, then bought more than sold).dailyPriceChange=0.0937500000
                    """;

    private static final String GOLDEN_RECORDS = """
                    base.A USD stock.present=true
                    base.A USD stock.sharesHeld=1100000000
                    base.A USD stock.marketValue=EUR 106317
                    base.A USD stock.fifoCost=EUR 94003
                    base.A USD stock.movingAverageCost=EUR 93554
                    base.A USD stock.fifoCostPerSharesHeld=EUR 8530454545
                    base.A USD stock.movingAverageCostPerSharesHeld=EUR 8493727273
                    base.A USD stock.capitalGainsOnHoldings=EUR 12314
                    base.A USD stock.capitalGainsOnHoldingsPercent=0.1309958193
                    base.A USD stock.capitalGainsOnHoldingsMovingAverage=EUR 12763
                    base.A USD stock.fees=EUR 168
                    base.A USD stock.taxes=EUR 85
                    base.A USD stock.sumOfDividends=EUR 594
                    base.A USD stock.dividendEventCount=1
                    base.A USD stock.irr=203.0371641718
                    base.A USD stock.ttwror=0.1494638050
                    base.A USD stock.delta=EUR 17253
                    base.A USD stock.deltaPercent=0.1352391553
                    base.A USD stock.realized=EUR 4429 forex=EUR 290
                    base.A USD stock.unrealized=EUR 12482 forex=EUR 2644
                    base.A USD stock.realizedMovingAvg=EUR 4025 forex=EUR 293
                    base.A USD stock.unrealizedMovingAvg=EUR 12886 forex=EUR 2634
                    base.B EUR stock.present=true
                    base.B EUR stock.sharesHeld=1500000000
                    base.B EUR stock.marketValue=EUR 78000
                    base.B EUR stock.fifoCost=EUR 75000
                    base.B EUR stock.movingAverageCost=EUR 75000
                    base.B EUR stock.fifoCostPerSharesHeld=EUR 5000000000
                    base.B EUR stock.movingAverageCostPerSharesHeld=EUR 5000000000
                    base.B EUR stock.capitalGainsOnHoldings=EUR 3000
                    base.B EUR stock.capitalGainsOnHoldingsPercent=0.0400000000
                    base.B EUR stock.capitalGainsOnHoldingsMovingAverage=EUR 3000
                    base.B EUR stock.fees=EUR 200
                    base.B EUR stock.taxes=EUR 300
                    base.B EUR stock.sumOfDividends=EUR 1000
                    base.B EUR stock.dividendEventCount=1
                    base.B EUR stock.irr=12.8572214898
                    base.B EUR stock.ttwror=0.0554768044
                    base.B EUR stock.delta=EUR 6500
                    base.B EUR stock.deltaPercent=0.0650000000
                    base.B EUR stock.realized=EUR 3000 forex=EUR 0
                    base.B EUR stock.unrealized=EUR 3000 forex=EUR 0
                    base.B EUR stock.realizedMovingAvg=EUR 3000 forex=EUR 0
                    base.B EUR stock.unrealizedMovingAvg=EUR 3000 forex=EUR 0
                    base.C USD short option (closed).present=true
                    base.C USD short option (closed).sharesHeld=0
                    base.C USD short option (closed).marketValue=EUR 0
                    base.C USD short option (closed).fifoCost=EUR 10166
                    base.C USD short option (closed).movingAverageCost=EUR 10166
                    base.C USD short option (closed).fifoCostPerSharesHeld=EUR 0
                    base.C USD short option (closed).movingAverageCostPerSharesHeld=EUR 0
                    base.C USD short option (closed).capitalGainsOnHoldings=EUR -10166
                    base.C USD short option (closed).capitalGainsOnHoldingsPercent=-1.0000000000
                    base.C USD short option (closed).capitalGainsOnHoldingsMovingAverage=EUR -10166
                    base.C USD short option (closed).fees=EUR 85
                    base.C USD short option (closed).taxes=EUR 0
                    base.C USD short option (closed).sumOfDividends=EUR 0
                    base.C USD short option (closed).dividendEventCount=0
                    base.C USD short option (closed).irr=NaN
                    base.C USD short option (closed).ttwror=-1.0000000000
                    base.C USD short option (closed).delta=EUR -10166
                    base.C USD short option (closed).deltaPercent=-1.0000000000
                    base.C USD short option (closed).realized=EUR -10081 forex=EUR 0
                    base.C USD short option (closed).unrealized=EUR 0 forex=EUR 0
                    base.C USD short option (closed).realizedMovingAvg=EUR -10081 forex=EUR 0
                    base.C USD short option (closed).unrealizedMovingAvg=EUR 0 forex=EUR 0
                    base.D USD short option (open).present=true
                    base.D USD short option (open).sharesHeld=-300000000
                    base.D USD short option (open).marketValue=EUR 0
                    base.D USD short option (open).fifoCost=EUR 0
                    base.D USD short option (open).movingAverageCost=EUR 0
                    base.D USD short option (open).fifoCostPerSharesHeld=EUR 0
                    base.D USD short option (open).movingAverageCostPerSharesHeld=EUR 0
                    base.D USD short option (open).capitalGainsOnHoldings=EUR 0
                    base.D USD short option (open).capitalGainsOnHoldingsPercent=0.0000000000
                    base.D USD short option (open).capitalGainsOnHoldingsMovingAverage=EUR 0
                    base.D USD short option (open).fees=EUR 85
                    base.D USD short option (open).taxes=EUR 0
                    base.D USD short option (open).sumOfDividends=EUR 0
                    base.D USD short option (open).dividendEventCount=0
                    base.D USD short option (open).irr=NaN
                    base.D USD short option (open).ttwror=0.0000000000
                    base.D USD short option (open).delta=EUR 38036
                    base.D USD short option (open).deltaPercent=Infinity
                    base.D USD short option (open).realized=EUR 38120 forex=EUR 0
                    base.D USD short option (open).unrealized=EUR 0 forex=EUR 0
                    base.D USD short option (open).realizedMovingAvg=EUR 38120 forex=EUR 0
                    base.D USD short option (open).unrealizedMovingAvg=EUR 0 forex=EUR 0
                    base.E EUR short stock (partly covered).present=true
                    base.E EUR short stock (partly covered).sharesHeld=-300000000
                    base.E EUR short stock (partly covered).marketValue=EUR 0
                    base.E EUR short stock (partly covered).fifoCost=EUR 3600
                    base.E EUR short stock (partly covered).movingAverageCost=EUR 3600
                    base.E EUR short stock (partly covered).fifoCostPerSharesHeld=EUR 0
                    base.E EUR short stock (partly covered).movingAverageCostPerSharesHeld=EUR 0
                    base.E EUR short stock (partly covered).capitalGainsOnHoldings=EUR -3600
                    base.E EUR short stock (partly covered).capitalGainsOnHoldingsPercent=-1.0000000000
                    base.E EUR short stock (partly covered).capitalGainsOnHoldingsMovingAverage=EUR -3600
                    base.E EUR short stock (partly covered).fees=EUR 0
                    base.E EUR short stock (partly covered).taxes=EUR 0
                    base.E EUR short stock (partly covered).sumOfDividends=EUR 0
                    base.E EUR short stock (partly covered).dividendEventCount=0
                    base.E EUR short stock (partly covered).irr=NaN
                    base.E EUR short stock (partly covered).ttwror=-1.0000000000
                    base.E EUR short stock (partly covered).delta=EUR 6400
                    base.E EUR short stock (partly covered).deltaPercent=1.7777777778
                    base.E EUR short stock (partly covered).realized=EUR 6400 forex=EUR 0
                    base.E EUR short stock (partly covered).unrealized=EUR 0 forex=EUR 0
                    base.E EUR short stock (partly covered).realizedMovingAvg=EUR 6400 forex=EUR 0
                    base.E EUR short stock (partly covered).unrealizedMovingAvg=EUR 0 forex=EUR 0
                    base.F USD stock (short, then bought more than sold).present=true
                    base.F USD stock (short, then bought more than sold).sharesHeld=300000000
                    base.F USD stock (short, then bought more than sold).marketValue=EUR 9061
                    base.F USD stock (short, then bought more than sold).fifoCost=EUR 21688
                    base.F USD stock (short, then bought more than sold).movingAverageCost=EUR 21688
                    base.F USD stock (short, then bought more than sold).fifoCostPerSharesHeld=EUR 2700375000
                    base.F USD stock (short, then bought more than sold).movingAverageCostPerSharesHeld=EUR 2700375000
                    base.F USD stock (short, then bought more than sold).capitalGainsOnHoldings=EUR -12627
                    base.F USD stock (short, then bought more than sold).capitalGainsOnHoldingsPercent=-0.5822113611
                    base.F USD stock (short, then bought more than sold).capitalGainsOnHoldingsMovingAverage=EUR -12627
                    base.F USD stock (short, then bought more than sold).fees=EUR 169
                    base.F USD stock (short, then bought more than sold).taxes=EUR 0
                    base.F USD stock (short, then bought more than sold).sumOfDividends=EUR 0
                    base.F USD stock (short, then bought more than sold).dividendEventCount=0
                    base.F USD stock (short, then bought more than sold).irr=0.4066944399
                    base.F USD stock (short, then bought more than sold).ttwror=-0.5822113611
                    base.F USD stock (short, then bought more than sold).delta=EUR -37
                    base.F USD stock (short, then bought more than sold).deltaPercent=-0.0017060125
                    base.F USD stock (short, then bought more than sold).realized=EUR -828 forex=EUR 0
                    base.F USD stock (short, then bought more than sold).unrealized=EUR 960 forex=EUR 151
                    base.F USD stock (short, then bought more than sold).realizedMovingAvg=EUR -828 forex=EUR 0
                    base.F USD stock (short, then bought more than sold).unrealizedMovingAvg=EUR 960 forex=EUR 151
                    security.A USD stock.present=true
                    security.A USD stock.sharesHeld=1100000000
                    security.A USD stock.marketValue=USD 123200
                    security.A USD stock.fifoCost=USD 112000
                    security.A USD stock.movingAverageCost=USD 111467
                    security.A USD stock.fifoCostPerSharesHeld=USD 10163636364
                    security.A USD stock.movingAverageCostPerSharesHeld=USD 10120000000
                    security.A USD stock.capitalGainsOnHoldings=USD 11200
                    security.A USD stock.capitalGainsOnHoldingsPercent=0.1000000000
                    security.A USD stock.capitalGainsOnHoldingsMovingAverage=USD 11733
                    security.A USD stock.fees=USD 200
                    security.A USD stock.taxes=USD 100
                    security.A USD stock.sumOfDividends=USD 700
                    security.A USD stock.dividendEventCount=1
                    security.A USD stock.irr=78.8168061884
                    security.A USD stock.ttwror=0.1179528375
                    security.A USD stock.delta=USD 16689
                    security.A USD stock.deltaPercent=0.1097960526
                    security.A USD stock.realized=USD 4889 forex=USD 0
                    security.A USD stock.unrealized=USD 11400 forex=USD 0
                    security.A USD stock.realizedMovingAvg=USD 4409 forex=USD 0
                    security.A USD stock.unrealizedMovingAvg=USD 11880 forex=USD 0
                    security.B EUR stock.present=true
                    security.B EUR stock.sharesHeld=1500000000
                    security.B EUR stock.marketValue=EUR 78000
                    security.B EUR stock.fifoCost=EUR 75000
                    security.B EUR stock.movingAverageCost=EUR 75000
                    security.B EUR stock.fifoCostPerSharesHeld=EUR 5000000000
                    security.B EUR stock.movingAverageCostPerSharesHeld=EUR 5000000000
                    security.B EUR stock.capitalGainsOnHoldings=EUR 3000
                    security.B EUR stock.capitalGainsOnHoldingsPercent=0.0400000000
                    security.B EUR stock.capitalGainsOnHoldingsMovingAverage=EUR 3000
                    security.B EUR stock.fees=EUR 200
                    security.B EUR stock.taxes=EUR 300
                    security.B EUR stock.sumOfDividends=EUR 1000
                    security.B EUR stock.dividendEventCount=1
                    security.B EUR stock.irr=12.8572214898
                    security.B EUR stock.ttwror=0.0554768044
                    security.B EUR stock.delta=EUR 6500
                    security.B EUR stock.deltaPercent=0.0650000000
                    security.B EUR stock.realized=EUR 3000 forex=EUR 0
                    security.B EUR stock.unrealized=EUR 3000 forex=EUR 0
                    security.B EUR stock.realizedMovingAvg=EUR 3000 forex=EUR 0
                    security.B EUR stock.unrealizedMovingAvg=EUR 3000 forex=EUR 0
                    security.C USD short option (closed).present=true
                    security.C USD short option (closed).sharesHeld=0
                    security.C USD short option (closed).marketValue=USD 0
                    security.C USD short option (closed).fifoCost=USD 12000
                    security.C USD short option (closed).movingAverageCost=USD 12000
                    security.C USD short option (closed).fifoCostPerSharesHeld=USD 0
                    security.C USD short option (closed).movingAverageCostPerSharesHeld=USD 0
                    security.C USD short option (closed).capitalGainsOnHoldings=USD -12000
                    security.C USD short option (closed).capitalGainsOnHoldingsPercent=-1.0000000000
                    security.C USD short option (closed).capitalGainsOnHoldingsMovingAverage=USD -12000
                    security.C USD short option (closed).fees=USD 100
                    security.C USD short option (closed).taxes=USD 0
                    security.C USD short option (closed).sumOfDividends=USD 0
                    security.C USD short option (closed).dividendEventCount=0
                    security.C USD short option (closed).irr=NaN
                    security.C USD short option (closed).ttwror=-1.0000000000
                    security.C USD short option (closed).delta=USD -12000
                    security.C USD short option (closed).deltaPercent=-1.0000000000
                    security.C USD short option (closed).realized=USD -11900 forex=USD 0
                    security.C USD short option (closed).unrealized=USD 0 forex=USD 0
                    security.C USD short option (closed).realizedMovingAvg=USD -11900 forex=USD 0
                    security.C USD short option (closed).unrealizedMovingAvg=USD 0 forex=USD 0
                    security.D USD short option (open).present=true
                    security.D USD short option (open).sharesHeld=-300000000
                    security.D USD short option (open).marketValue=USD 0
                    security.D USD short option (open).fifoCost=USD 0
                    security.D USD short option (open).movingAverageCost=USD 0
                    security.D USD short option (open).fifoCostPerSharesHeld=USD 0
                    security.D USD short option (open).movingAverageCostPerSharesHeld=USD 0
                    security.D USD short option (open).capitalGainsOnHoldings=USD 0
                    security.D USD short option (open).capitalGainsOnHoldingsPercent=0.0000000000
                    security.D USD short option (open).capitalGainsOnHoldingsMovingAverage=USD 0
                    security.D USD short option (open).fees=USD 100
                    security.D USD short option (open).taxes=USD 0
                    security.D USD short option (open).sumOfDividends=USD 0
                    security.D USD short option (open).dividendEventCount=0
                    security.D USD short option (open).irr=NaN
                    security.D USD short option (open).ttwror=0.0000000000
                    security.D USD short option (open).delta=USD 45000
                    security.D USD short option (open).deltaPercent=Infinity
                    security.D USD short option (open).realized=USD 45100 forex=USD 0
                    security.D USD short option (open).unrealized=USD 0 forex=USD 0
                    security.D USD short option (open).realizedMovingAvg=USD 45100 forex=USD 0
                    security.D USD short option (open).unrealizedMovingAvg=USD 0 forex=USD 0
                    security.E EUR short stock (partly covered).present=true
                    security.E EUR short stock (partly covered).sharesHeld=-300000000
                    security.E EUR short stock (partly covered).marketValue=EUR 0
                    security.E EUR short stock (partly covered).fifoCost=EUR 3600
                    security.E EUR short stock (partly covered).movingAverageCost=EUR 3600
                    security.E EUR short stock (partly covered).fifoCostPerSharesHeld=EUR 0
                    security.E EUR short stock (partly covered).movingAverageCostPerSharesHeld=EUR 0
                    security.E EUR short stock (partly covered).capitalGainsOnHoldings=EUR -3600
                    security.E EUR short stock (partly covered).capitalGainsOnHoldingsPercent=-1.0000000000
                    security.E EUR short stock (partly covered).capitalGainsOnHoldingsMovingAverage=EUR -3600
                    security.E EUR short stock (partly covered).fees=EUR 0
                    security.E EUR short stock (partly covered).taxes=EUR 0
                    security.E EUR short stock (partly covered).sumOfDividends=EUR 0
                    security.E EUR short stock (partly covered).dividendEventCount=0
                    security.E EUR short stock (partly covered).irr=NaN
                    security.E EUR short stock (partly covered).ttwror=-1.0000000000
                    security.E EUR short stock (partly covered).delta=EUR 6400
                    security.E EUR short stock (partly covered).deltaPercent=1.7777777778
                    security.E EUR short stock (partly covered).realized=EUR 6400 forex=EUR 0
                    security.E EUR short stock (partly covered).unrealized=EUR 0 forex=EUR 0
                    security.E EUR short stock (partly covered).realizedMovingAvg=EUR 6400 forex=EUR 0
                    security.E EUR short stock (partly covered).unrealizedMovingAvg=EUR 0 forex=EUR 0
                    security.F USD stock (short, then bought more than sold).present=true
                    security.F USD stock (short, then bought more than sold).sharesHeld=300000000
                    security.F USD stock (short, then bought more than sold).marketValue=USD 10500
                    security.F USD stock (short, then bought more than sold).fifoCost=USD 25600
                    security.F USD stock (short, then bought more than sold).movingAverageCost=USD 25600
                    security.F USD stock (short, then bought more than sold).fifoCostPerSharesHeld=USD 3187500000
                    security.F USD stock (short, then bought more than sold).movingAverageCostPerSharesHeld=USD 3187500000
                    security.F USD stock (short, then bought more than sold).capitalGainsOnHoldings=USD -15100
                    security.F USD stock (short, then bought more than sold).capitalGainsOnHoldingsPercent=-0.5898437500
                    security.F USD stock (short, then bought more than sold).capitalGainsOnHoldingsMovingAverage=USD -15100
                    security.F USD stock (short, then bought more than sold).fees=USD 200
                    security.F USD stock (short, then bought more than sold).taxes=USD 0
                    security.F USD stock (short, then bought more than sold).sumOfDividends=USD 0
                    security.F USD stock (short, then bought more than sold).dividendEventCount=0
                    security.F USD stock (short, then bought more than sold).irr=1.1149931176
                    security.F USD stock (short, then bought more than sold).ttwror=-0.5898437500
                    security.F USD stock (short, then bought more than sold).delta=USD -100
                    security.F USD stock (short, then bought more than sold).deltaPercent=-0.0039062500
                    security.F USD stock (short, then bought more than sold).realized=USD -838 forex=USD 0
                    security.F USD stock (short, then bought more than sold).unrealized=USD 938 forex=USD 0
                    security.F USD stock (short, then bought more than sold).realizedMovingAvg=USD -838 forex=USD 0
                    security.F USD stock (short, then bought more than sold).unrealizedMovingAvg=USD 938 forex=USD 0
                    """;

    private static final String GOLDEN_CLIENT = """
                    fifo.CAPITAL_GAINS=EUR 13647
                    fifo.CAPITAL_GAINS.A USD stock=EUR 9838 forex=null
                    fifo.CAPITAL_GAINS.B EUR stock=EUR 3000 forex=null
                    fifo.CAPITAL_GAINS.F USD stock (short, then bought more than sold)=EUR 809 forex=null
                    fifo.FOREX_CAPITAL_GAINS=EUR 2795
                    fifo.FOREX_CAPITAL_GAINS.A USD stock=EUR 2644 forex=null
                    fifo.FOREX_CAPITAL_GAINS.F USD stock (short, then bought more than sold)=EUR 151 forex=null
                    fifo.REALIZED_CAPITAL_GAINS=EUR 41040
                    fifo.REALIZED_CAPITAL_GAINS.A USD stock=EUR 4429 forex=EUR 290
                    fifo.REALIZED_CAPITAL_GAINS.B EUR stock=EUR 3000 forex=EUR 0
                    fifo.REALIZED_CAPITAL_GAINS.C USD short option (closed)=EUR -10081 forex=EUR 0
                    fifo.REALIZED_CAPITAL_GAINS.D USD short option (open)=EUR 38120 forex=EUR 0
                    fifo.REALIZED_CAPITAL_GAINS.E EUR short stock (partly covered)=EUR 6400 forex=EUR 0
                    fifo.REALIZED_CAPITAL_GAINS.F USD stock (short, then bought more than sold)=EUR -828 forex=EUR 0
                    fifo.FINAL_VALUE=EUR 1940103
                    fifo.absoluteDelta=EUR 81716
                    movingAverage.CAPITAL_GAINS=EUR 14061
                    movingAverage.CAPITAL_GAINS.A USD stock=EUR 10252 forex=null
                    movingAverage.CAPITAL_GAINS.B EUR stock=EUR 3000 forex=null
                    movingAverage.CAPITAL_GAINS.F USD stock (short, then bought more than sold)=EUR 809 forex=null
                    movingAverage.FOREX_CAPITAL_GAINS=EUR 2785
                    movingAverage.FOREX_CAPITAL_GAINS.A USD stock=EUR 2634 forex=null
                    movingAverage.FOREX_CAPITAL_GAINS.F USD stock (short, then bought more than sold)=EUR 151 forex=null
                    movingAverage.REALIZED_CAPITAL_GAINS=EUR 40636
                    movingAverage.REALIZED_CAPITAL_GAINS.A USD stock=EUR 4025 forex=EUR 293
                    movingAverage.REALIZED_CAPITAL_GAINS.B EUR stock=EUR 3000 forex=EUR 0
                    movingAverage.REALIZED_CAPITAL_GAINS.C USD short option (closed)=EUR -10081 forex=EUR 0
                    movingAverage.REALIZED_CAPITAL_GAINS.D USD short option (open)=EUR 38120 forex=EUR 0
                    movingAverage.REALIZED_CAPITAL_GAINS.E EUR short stock (partly covered)=EUR 6400 forex=EUR 0
                    movingAverage.REALIZED_CAPITAL_GAINS.F USD stock (short, then bought more than sold)=EUR -828 forex=EUR 0
                    movingAverage.FINAL_VALUE=EUR 1940103
                    movingAverage.absoluteDelta=EUR 81716
                    daily.totalRealizedGains=EUR 63998
                    daily.totalUnrealizedGains=EUR 13174
                    """;
    // @formatter:on
}
