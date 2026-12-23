package name.abuchen.portfolio.snapshot;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.IntPredicate;
import java.util.function.ToLongBiFunction;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.DuplicateHeaderMode;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.math.Risk.Drawdown;
import name.abuchen.portfolio.math.Risk.Volatility;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.filter.ClientClassificationFilter;
import name.abuchen.portfolio.snapshot.filter.ClientSecurityFilter;
import name.abuchen.portfolio.snapshot.filter.PortfolioClientFilter;
import name.abuchen.portfolio.util.Interval;
import name.abuchen.portfolio.util.TradeCalendar;
import name.abuchen.portfolio.util.TradeCalendarManager;

public class PerformanceIndex
{
    private final Client client;
    private final CurrencyConverter converter;
    private final Interval reportInterval;

    protected LocalDate[] dates;
    protected long[] totals;
    protected long[] inboundTransferals;
    protected long[] outboundTransferals;
    protected long[] taxes;
    protected long[] dividends;
    protected long[] fees;
    protected long[] interest;
    protected long[] interestCharge;
    protected long[] buys;
    protected long[] sells;
    protected long[] capitalGains;
    protected long[] realizedCapitalGains;
    protected long[] unrealizedCapitalGains;
    protected long[] realizedForexGains;
    protected long[] unrealizedForexGains;
    protected double[] accumulated;
    protected double[] delta;
    protected double[] accumulatedUnrealizedCapitalGains;
    protected double[] accumulatedRealizedCapitalGains;
    protected double[] accumulatedForexGains;
    protected double[] accumulatedEarnings;
    protected double[] accumulatedFeesAndTaxes;
    protected long[] feesAndTaxesChange;
    protected long[] cashForexGains;
    protected long[] feesAndTaxesMoney;

    private Drawdown drawdown;
    private Volatility volatility;
    private ClientPerformanceSnapshot performanceSnapshotFifo;
    private ClientPerformanceSnapshot performanceSnapshotMovingAverage;

    /* package */ PerformanceIndex(Client client, CurrencyConverter converter, Interval reportInterval)
    {
        this.client = client;
        this.converter = converter;
        this.reportInterval = reportInterval;
    }

    public static PerformanceIndex forClient(Client client, CurrencyConverter converter, Interval reportInterval,
                    List<Exception> warnings)
    {
        ClientIndex index = new ClientIndex(client, converter, reportInterval);
        index.calculate(warnings);
        return index;
    }

    public static PerformanceIndex forAccount(Client client, CurrencyConverter converter, Account account,
                    Interval reportInterval, List<Exception> warnings)
    {
        Client pseudoClient = new PortfolioClientFilter(Collections.emptyList(), Arrays.asList(account)).filter(client);
        return PerformanceIndex.forClient(pseudoClient, converter, reportInterval, warnings);
    }

    public static PerformanceIndex forPortfolio(Client client, CurrencyConverter converter, Portfolio portfolio,
                    Interval reportInterval, List<Exception> warnings)
    {
        Client pseudoClient = new PortfolioClientFilter(portfolio).filter(client);
        return PerformanceIndex.forClient(pseudoClient, converter, reportInterval, warnings);
    }

    public static PerformanceIndex forPortfolioPlusAccount(Client client, CurrencyConverter converter,
                    Portfolio portfolio, Interval reportInterval, List<Exception> warnings)
    {
        Client pseudoClient = new PortfolioClientFilter(portfolio, portfolio.getReferenceAccount()).filter(client);
        return PerformanceIndex.forClient(pseudoClient, converter, reportInterval, warnings);
    }

    public static PerformanceIndex forClassification(Client client, CurrencyConverter converter,
                    Classification classification, Interval reportInterval, List<Exception> warnings)
    {
        Client filteredClient = new ClientClassificationFilter(classification).filter(client);
        return PerformanceIndex.forClient(filteredClient, converter, reportInterval, warnings);
    }

    public static PerformanceIndex forInvestment(Client client, CurrencyConverter converter, Security security,
                    Interval reportInterval, List<Exception> warnings)
    {
        Client filteredClient = new ClientSecurityFilter(security).filter(client);
        return forClient(filteredClient, converter, reportInterval, warnings);
    }

    public static PerformanceIndex forSecurity(PerformanceIndex clientIndex, Security security)
    {
        SecurityIndex index = new SecurityIndex(clientIndex, security);
        index.calculate();
        return index;
    }

    /* package */
    Client getClient()
    {
        return client;
    }

    public Interval getReportInterval()
    {
        return reportInterval;
    }

    public String getCurrency()
    {
        return converter.getTermCurrency();
    }

    public CurrencyConverter getCurrencyConverter()
    {
        return converter;
    }

    /**
     * Returns the interval for which data exists. Might be different from
     * {@link #getReportInterval()} if the reporting interval extends into the
     * future.
     */
    public Interval getActualInterval()
    {
        return Interval.of(dates[0], dates[dates.length - 1]);
    }

    public LocalDate[] getDates()
    {
        return dates;
    }

    public double[] getAccumulatedPercentage()
    {
        return accumulated;
    }

    /**
     * Returns the final accumulated performance value for this performance
     * reporting period. It is the last element of the array returned by
     * {@link #getAccumulatedPercentage}.
     */
    public double getFinalAccumulatedPercentage()
    {
        return accumulated != null ? accumulated[accumulated.length - 1] : 0;
    }

    public double getFinalAccumulatedAnnualizedPercentage()
    {
        double accumulatedPercentage = getFinalAccumulatedPercentage();
        long days = getActualInterval().getDays();
        return Math.pow(1 + accumulatedPercentage, 365d / ((double) days)) - 1;
    }

    /**
     * Returns the final accumulated performance value for unrealized capital gains.
     */
    public double getFinalAccumulatedUnrealizedCapitalGainsPercentage()
    {
        return accumulatedUnrealizedCapitalGains != null && accumulatedUnrealizedCapitalGains.length > 0 
                ? accumulatedUnrealizedCapitalGains[accumulatedUnrealizedCapitalGains.length - 1] : 0;
    }

    /**
     * Returns the annualized accumulated performance value for unrealized capital gains.
     */
    public double getFinalAccumulatedUnrealizedCapitalGainsAnnualizedPercentage()
    {
        return getFinalAccumulatedUnrealizedCapitalGainsPercentage() * splitAnnualizationFactor();
    }

    /**
     * Returns the final accumulated performance value for realized capital gains.
     */
    public double getFinalAccumulatedRealizedCapitalGainsPercentage()
    {
        return accumulatedRealizedCapitalGains != null && accumulatedRealizedCapitalGains.length > 0 
                ? accumulatedRealizedCapitalGains[accumulatedRealizedCapitalGains.length - 1] : 0;
    }

    /**
     * Returns the annualized accumulated performance value for realized capital gains.
     */
    public double getFinalAccumulatedRealizedCapitalGainsAnnualizedPercentage()
    {
        return getFinalAccumulatedRealizedCapitalGainsPercentage() * splitAnnualizationFactor();
    }

    /**
     * Returns the final accumulated performance value for earnings (dividends + interest).
     */
    public double getFinalAccumulatedEarningsPercentage()
    {
        return accumulatedEarnings != null && accumulatedEarnings.length > 0 
                ? accumulatedEarnings[accumulatedEarnings.length - 1] : 0;
    }

    /**
     * Returns the final accumulated performance value for forex gains (realized + unrealized,
     * and since INT-439 the currency gains on foreign-currency cash).
     */
    public double getFinalAccumulatedForexGainsPercentage()
    {
        return accumulatedForexGains != null && accumulatedForexGains.length > 0 
                ? accumulatedForexGains[accumulatedForexGains.length - 1] : 0;
    }

    /**
     * Returns the annualized accumulated performance value for forex gains (realized + unrealized).
     */
    public double getFinalAccumulatedForexGainsAnnualizedPercentage()
    {
        return getFinalAccumulatedForexGainsPercentage() * splitAnnualizationFactor();
    }

    /**
     * Returns the annualized accumulated performance value for earnings (dividends + interest).
     */
    public double getFinalAccumulatedEarningsAnnualizedPercentage()
    {
        return getFinalAccumulatedEarningsPercentage() * splitAnnualizationFactor();
    }

    /**
     * Returns the final accumulated performance value for fees and taxes: the
     * part of each day's change that the other four parts do not carry (all
     * fees and taxes, plus rounding, see ClientIndex#calculateAccumulatedSplit).
     * With it the five parts add up to {@link #getFinalAccumulatedPercentage()}.
     */
    public double getFinalAccumulatedFeesAndTaxesPercentage()
    {
        return accumulatedFeesAndTaxes != null && accumulatedFeesAndTaxes.length > 0
                        ? accumulatedFeesAndTaxes[accumulatedFeesAndTaxes.length - 1] : 0;
    }

    /**
     * Returns the annualized accumulated performance value for fees and
     * taxes (see {@link #splitAnnualizationFactor()}).
     */
    public double getFinalAccumulatedFeesAndTaxesAnnualizedPercentage()
    {
        return getFinalAccumulatedFeesAndTaxesPercentage() * splitAnnualizationFactor();
    }

    /**
     * The money change per day of the fees and taxes part (index 0 is the
     * reference day, 0); null if the index has no split.
     */
    public long[] getFeesAndTaxesChange()
    {
        return feesAndTaxesChange;
    }

    /**
     * INT-439: the currency gains on foreign-currency cash per day (in the
     * forex part since the user decision of 2026-12-20); null if the index
     * has no split.
     */
    public long[] getCashForexGains()
    {
        return cashForexGains;
    }

    /**
     * INT-439: the fees and taxes per day as the FEES and TAXES money lines
     * count them (a cost is positive): {@link #getFees()} +
     * {@link #getTaxes()} + the fee units of interest. The fees and taxes
     * part's money ({@link #getFeesAndTaxesChange()}) is minus this, up to
     * rounding; null if the index has no split.
     */
    public long[] getFeesAndTaxesMoney()
    {
        return feesAndTaxesMoney;
    }

    /**
     * INT-439: the annualized parts are the parts scaled by
     * {@code totalAnnualized / total}, so they add up to
     * {@link #getFinalAccumulatedAnnualizedPercentage()} exactly as the parts
     * add up to the total. Annualizing each part on its own
     * ({@code (1 + part)^(365 / days) - 1}) does not add up, because the
     * power is not linear. When the total is (close to) 0 the factor is the
     * limit of the ratio, {@code 365 / days}; for an index without days it is
     * 0 (as before).
     */
    public double splitAnnualizationFactor()
    {
        long days = getActualInterval().getDays();
        if (days <= 0)
            return 0;
        double total = getFinalAccumulatedPercentage();
        if (Math.abs(total) < 1e-12)
            return 365d / days;
        double factor = getFinalAccumulatedAnnualizedPercentage() / total;
        return Double.isFinite(factor) ? factor : 0;
    }

    public double[] getDeltaPercentage()
    {
        return delta;
    }

    public long[] getTotals()
    {
        return totals;
    }

    public long[] getTransferals()
    {
        long[] transferals = new long[inboundTransferals.length];
        for (int ii = 0; ii < transferals.length; ii++)
            transferals[ii] = inboundTransferals[ii] - outboundTransferals[ii];

        return transferals;
    }

    public long[] getInboundTransferals()
    {
        return inboundTransferals;
    }

    public long[] getOutboundTransferals()
    {
        return outboundTransferals;
    }

    public Drawdown getDrawdown()
    {
        if (drawdown == null)
        {
            int startAt = 0;
            for (; startAt < totals.length; startAt++)
                if (totals[startAt] != 0)
                    break;

            if (startAt == totals.length)
                startAt = totals.length - 1;

            drawdown = new Drawdown(accumulated, dates, startAt);
        }

        return drawdown;
    }

    public Volatility getVolatility()
    {
        if (volatility == null)
            volatility = new Volatility(delta, filterReturnsForVolatilityCalculation());

        return volatility;
    }

    /**
     * The volatility calculation must exclude returns
     * <ul>
     * <li>on first day (because on the first day the return is always zero as
     * there is no previous day to compare to)</li>
     * <li>on days where there are no holdings including the first day it was
     * bought (for example if the investment vehicle was bought in the middle of
     * the reporting period)</li>
     * <li>on weekends or public holidays</li>
     * </ul>
     */
    private IntPredicate filterReturnsForVolatilityCalculation()
    {
        TradeCalendar calendar = TradeCalendarManager.getDefaultInstance();
        return index -> index > 0 && totals[index] != 0 && totals[index - 1] != 0 && !calendar.isHoliday(dates[index]);
    }

    /**
     * Returns the ClientPerformanceSnapshot if available. The snapshot is not
     * available for benchmarks and the consumer price indices.
     */
    public Optional<ClientPerformanceSnapshot> getClientPerformanceSnapshot()
    {
        return getClientPerformanceSnapshot(true);
    }

    /**
     * Returns the ClientPerformanceSnapshot if available with a choice between
     * FIFO (useFifo true) or Moving Average (useFifo = false) CapitalGains. The
     * snapshot is not available for benchmarks and the consumer price indices.
     */
    public Optional<ClientPerformanceSnapshot> getClientPerformanceSnapshot(boolean useFifo)
    {
        if (useFifo)
        {
            if (performanceSnapshotFifo == null)
                performanceSnapshotFifo = new ClientPerformanceSnapshot(client, converter, reportInterval, true);

            return Optional.of(performanceSnapshotFifo);
        }
        else
        {
            if (performanceSnapshotMovingAverage == null)
                performanceSnapshotMovingAverage = new ClientPerformanceSnapshot(client, converter, reportInterval,
                                false);
            return Optional.of(performanceSnapshotMovingAverage);
        }
    }

    public double getPerformanceIRR()
    {
        return getClientPerformanceSnapshot().map(ClientPerformanceSnapshot::getPerformanceIRR)
                        .orElseThrow(IllegalArgumentException::new);
    }

    public long[] getTaxes()
    {
        return taxes;
    }

    public long[] getDividends()
    {
        return dividends;
    }

    public long[] getFees()
    {
        return fees;
    }

    public long[] getInterest()
    {
        return interest;
    }

    public long[] getInterestCharge()
    {
        return interestCharge;
    }

    public long[] getBuys()
    {
        return buys;
    }

    public long[] getSells()
    {
        return sells;
    }

    public long[] getCapitalGains()
    {
        return capitalGains;
    }

    public long[] getRealizedCapitalGains()
    {
        return realizedCapitalGains;
    }

    public long[] getUnrealizedCapitalGains()
    {
        return unrealizedCapitalGains;
    }

    /**
     * The currency part of the realized capital gains per day (contained in
     * {@link #getRealizedCapitalGains()}); null if the index has no split.
     */
    public long[] getRealizedForexGains()
    {
        return realizedForexGains;
    }

    /**
     * The currency part of the unrealized capital gains per day (contained in
     * {@link #getUnrealizedCapitalGains()}); null if the index has no split.
     */
    public long[] getUnrealizedForexGains()
    {
        return unrealizedForexGains;
    }

    /**
     * Main's accumulated TTWROR split (ClientIndex on main, and the canary
     * before INT-439, which now uses
     * {@link #growthWeighted(long[], long[], long[], double[])}): each component is
     * chain-linked on its own over the days of the index. On day i the
     * component returns {@code change[i] / (totals[i - 1] + inbound[i])};
     * a day without a positive base keeps the previous value. Index 0 is the
     * reference day (0).
     *
     * @param change
     *            the money change of the component per day (index 0 ignored)
     * @param totals
     *            the valuation per day ({@link #getTotals()})
     * @param inbound
     *            the inbound transferals per day
     *            ({@link #getInboundTransferals()})
     */
    public static double[] chainLink(long[] change, long[] totals, long[] inbound)
    {
        var result = new double[totals.length];
        for (int index = 1; index < totals.length; index++)
        {
            long base = totals[index - 1] + inbound[index];
            if (base > 0)
            {
                double delta = (double) change[index] / (double) base;
                result[index] = ((result[index - 1] + 1) * (delta + 1)) - 1;
            }
            else
            {
                result[index] = result[index - 1];
            }
        }
        return result;
    }

    /**
     * INT-439: the fork's accumulated TTWROR split (ClientIndex), growth
     * weighted. On day d the part returns
     * {@code r(d) = change[d] / (totals[d - 1] + inbound[d])}, the same base
     * as the total's daily return, and it adds {@code r(d)} weighted by the
     * growth of the total so far:
     * {@code result[d] = result[d - 1] + r(d) * (1 + accumulated[d - 1])}.
     * If the parts' money changes add up to the day's change, their r(d) add
     * up to the total's daily return, and the weighted sum telescopes:
     * {@code sum over d of delta(d) * (1 + acc(d - 1)) = acc(last)}. So the
     * parts add up to the total exactly (to floating precision) for every
     * period. A day with a base of 0 adds nothing (the total's daily return
     * is 0 then too, see ClientIndex#calculate).
     *
     * @param change
     *            the money change of the part per day (index 0 ignored)
     * @param totals
     *            the valuation per day ({@link #getTotals()})
     * @param inbound
     *            the inbound transferals per day
     *            ({@link #getInboundTransferals()})
     * @param accumulated
     *            the total's accumulated TTWROR per day
     *            ({@link #getAccumulatedPercentage()})
     */
    public static double[] growthWeighted(long[] change, long[] totals, long[] inbound, double[] accumulated)
    {
        var result = new double[totals.length];
        for (int index = 1; index < totals.length; index++)
        {
            long base = totals[index - 1] + inbound[index];
            double r = base != 0 ? (double) change[index] / (double) base : 0;
            result[index] = result[index - 1] + r * (1 + accumulated[index - 1]);
        }
        return result;
    }

    /**
     * Calculates the absolute invested capital, i.e. starting with the first
     * transaction recorded for the client.
     */
    public long[] calculateAbsoluteInvestedCapital()
    {
        ToLongBiFunction<Money, LocalDateTime> convertIfNecessary = (amount, date) -> {
            if (amount.getCurrencyCode().equals(getCurrencyConverter().getTermCurrency()))
                return amount.getAmount();
            else
                return getCurrencyConverter().convert(date, amount).getAmount();
        };

        long startValue = 0;
        Interval interval = getActualInterval();

        LocalDate intervalStart = interval.getStart();

        for (Account account : getClient().getAccounts())
            startValue += account.getTransactions() //
                            .stream() //
                            .filter(t -> t.getType() == AccountTransaction.Type.DEPOSIT
                                            || t.getType() == AccountTransaction.Type.REMOVAL)
                            .filter(t -> !t.getDateTime().toLocalDate().isAfter(intervalStart)) //
                            .mapToLong(t -> {
                                if (t.getType() == AccountTransaction.Type.DEPOSIT)
                                    return convertIfNecessary.applyAsLong(t.getMonetaryAmount(), t.getDateTime());
                                else if (t.getType() == AccountTransaction.Type.REMOVAL)
                                    return -convertIfNecessary.applyAsLong(t.getMonetaryAmount(), t.getDateTime());
                                else
                                    return 0;
                            }).sum();

        for (Portfolio portfolio : getClient().getPortfolios())
            startValue += portfolio.getTransactions() //
                            .stream() //
                            .filter(t -> t.getType() == PortfolioTransaction.Type.DELIVERY_INBOUND
                                            || t.getType() == PortfolioTransaction.Type.DELIVERY_OUTBOUND)
                            .filter(t -> !t.getDateTime().toLocalDate().isAfter(intervalStart)) //
                            .mapToLong(t -> {
                                if (t.getType() == PortfolioTransaction.Type.DELIVERY_INBOUND)
                                    return convertIfNecessary.applyAsLong(t.getMonetaryAmount(), t.getDateTime());
                                else if (t.getType() == PortfolioTransaction.Type.DELIVERY_OUTBOUND)
                                    return -convertIfNecessary.applyAsLong(t.getMonetaryAmount(), t.getDateTime());
                                else
                                    return 0;
                            }).sum();

        return calculateInvestedCapital(startValue);
    }

    /**
     * Calculates the invested capital for the given reporting period.
     */
    public long[] calculateInvestedCapital()
    {
        return calculateInvestedCapital(totals[0]);
    }

    private long[] calculateInvestedCapital(long startValue)
    {
        long[] investedCapital = new long[inboundTransferals.length];

        investedCapital[0] = startValue;
        long current = startValue;
        for (int ii = 1; ii < investedCapital.length; ii++)
            current = investedCapital[ii] = current + inboundTransferals[ii] - outboundTransferals[ii];

        return investedCapital;
    }

    /**
     * Calculates the delta as difference between the current valuation and the
     * invested capital since the first transaction.
     */
    public long[] calculateAbsoluteDelta()
    {
        return calculateDelta(calculateAbsoluteInvestedCapital());
    }

    /**
     * Calculates the delta as difference between the total valuation and the
     * invested capital for the given reporting period.
     */
    public long[] calculateDelta()
    {
        return calculateDelta(calculateInvestedCapital());
    }

    private long[] calculateDelta(long[] investedCapital)
    {
        long[] answer = investedCapital;

        for (int ii = 0; ii < answer.length; ii++)
            answer[ii] = totals[ii] - answer[ii];

        return answer;
    }

    public Optional<LocalDate> getFirstDataPoint()
    {
        for (int ii = 0; ii < totals.length; ii++)
        {
            if (totals[ii] != 0)
                return Optional.of(dates[ii]);
        }

        return Optional.empty();
    }

    public void exportTo(File file) throws IOException
    {
        exportTo(file, index -> true);
    }

    public void exportVolatilityData(File file) throws IOException
    {
        exportTo(file, filterReturnsForVolatilityCalculation());
    }

    private void exportTo(File file, IntPredicate filter) throws IOException
    {
        CSVFormat csvformat = CSVFormat.DEFAULT.builder() //
                        .setDelimiter(';').setQuote('"').setRecordSeparator("\r\n") //$NON-NLS-1$
                        .setDuplicateHeaderMode(DuplicateHeaderMode.ALLOW_ALL).build();

        try (CSVPrinter printer = new CSVPrinter(
                        new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8), csvformat))
        {
            printer.printRecord(Messages.CSVColumn_Date, //
                            Messages.CSVColumn_Value, //
                            Messages.CSVColumn_InboundTransferals, //
                            Messages.CSVColumn_OutboundTransferals, //
                            Messages.CSVColumn_DeltaInPercent, //
                            Messages.CSVColumn_CumulatedPerformanceInPercent);

            for (int ii = 0; ii < totals.length; ii++)
            {
                if (!filter.test(ii))
                    continue;

                printer.print(dates[ii].toString());
                printer.print(Values.Amount.format(totals[ii]));
                printer.print(Values.Amount.format(inboundTransferals[ii]));
                printer.print(Values.Amount.format(outboundTransferals[ii]));
                printer.print(Values.Percent.format(delta[ii]));
                printer.print(Values.Percent.format(accumulated[ii]));
                printer.println();
            }
        }
    }

    /**
     * Returns the performance for the given interval. If the interval does not
     * intersect with the performance time period, i.e. is before or after the
     * performance time period, then zero is returned.
     */
    public double getPerformance(Interval interval)
    {
        int startIndex = Arrays.binarySearch(this.getDates(), interval.getStart());
        int endIndex = Arrays.binarySearch(this.getDates(), interval.getEnd());

        // return zero if the interval does not intersect
        if (startIndex < 0 && startIndex == endIndex)
            return 0;

        // return zero if start is after end
        if (Math.abs(startIndex) > Math.abs(endIndex))
            return 0;

        double startValue = this.getAccumulatedPercentage()[startIndex >= 0 ? startIndex : 0];
        double endValue = this.getAccumulatedPercentage()[endIndex >= 0 ? endIndex : this.getDates().length - 1];

        return ((endValue + 1) / (startValue + 1)) - 1;
    }
}
