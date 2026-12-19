package name.abuchen.portfolio.snapshot;

import java.text.MessageFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.model.Transaction.Unit.Type;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Dates;
import name.abuchen.portfolio.util.Interval;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot.CategoryType;
import name.abuchen.portfolio.PortfolioLog;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.snapshot.security.DailyCapitalGainsCalculation;
import java.util.ArrayList;
import java.util.stream.Collectors;

/* package */class ClientIndex extends PerformanceIndex
{
    /* package */ ClientIndex(Client client, CurrencyConverter converter, Interval reportInterval)
    {
        super(client, converter, reportInterval);
    }

    /* package */void calculate(List<Exception> warnings)
    {
        // the actual interval should not extend into the future
        Interval interval = getReportInterval().capEnd(LocalDate.now());

        // reported via forum: if the user selects as 'since' date something in
        // the future, then #getDays will return something negative. Ensure the
        // 'size' is at least 1 which will create an empty ClientIndex
        int size = Math.max(1, (int) interval.getDays() + 1);

        dates = new LocalDate[size];
        totals = new long[size];
        delta = new double[size];
        accumulated = new double[size];
        inboundTransferals = new long[size];
        outboundTransferals = new long[size];
        taxes = new long[size];
        dividends = new long[size];
        interest = new long[size];
        interestCharge = new long[size];
        buys = new long[size];
        sells = new long[size];
        fees = new long[size];
        capitalGains = new long[size];
        realizedCapitalGains = new long[size];
        unrealizedCapitalGains = new long[size];
        realizedForexGains = new long[size];
        unrealizedForexGains = new long[size];

        collectTransferalsAndTaxes(interval);

        // Calculate capital gains first so we have the data for the accumulated calculations
        calculateCapitalGains(interval);

        var snapshot = new ClientSnapshotIterator(getClient(), getCurrencyConverter());

        // first value = reference value
        dates[0] = interval.getStart();
        delta[0] = 0;
        accumulated[0] = 0;
        long valuation = totals[0] = snapshot.nextValuation(dates[0]);

        // calculate series
        int index = 1;
        LocalDate date = interval.getStart().plusDays(1);
        while (date.compareTo(interval.getEnd()) <= 0)
        {
            dates[index] = date;

            long thisValuation = totals[index] = snapshot.nextValuation(dates[index]);

            if (valuation + inboundTransferals[index] == 0)
            {
                delta[index] = 0;

                long thisDelta = thisValuation - inboundTransferals[index] + outboundTransferals[index] - valuation;
                if (thisDelta != 0)
                {
                    warnings.add(new RuntimeException(MessageFormat.format(Messages.MsgDeltaWithoutAssets,
                                    Values.Amount.format(thisDelta),
                                    date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)))));
                }
            }
            else
            {
                delta[index] = (double) (thisValuation + outboundTransferals[index])
                                / (double) (valuation + inboundTransferals[index]) - 1;
            }

            accumulated[index] = ((accumulated[index - 1] + 1) * (delta[index] + 1)) - 1;

            date = date.plusDays(1);
            valuation = thisValuation;
            index++;
        }

        calculateAccumulatedSplit();
    }

    /**
     * The fork's accumulated TTWROR split. The unrealized and realized gains
     * contain their currency part, which the forex series reports on its own:
     * it is subtracted so the parts do not count it twice (G-F10, INT-406).
     * Main's rule (before INT-406) kept it in both; the Cross-check recomputes
     * that rule from {@link #getRealizedForexGains()} and
     * {@link #getUnrealizedForexGains()} (INT-426).
     * <p>
     * INT-439 (user decision 2026-12-19: the parts add up exactly to the
     * total):
     * <ul>
     * <li>a fifth part, fees and taxes, carries the rest of each day's change:
     * {@code totals[d] + outbound[d] - totals[d - 1] - inbound[d]} less
     * unrealized, realized, forex and earnings. That is the fees and taxes not
     * already netted into the other parts (fees and taxes of trades and
     * account fees and taxes; dividends are booked net), and whatever else no
     * part carries (mainly the currency gains of foreign-currency cash, which
     * the daily capital gains calculation does not cover). The five money
     * changes therefore add up to the day's change in every day.</li>
     * <li>each part is growth weighted
     * ({@link PerformanceIndex#growthWeighted(long[], long[], long[], double[])}),
     * not chain-linked on its own, so the parts add up to the total for every
     * period.</li>
     * </ul>
     * The money series are unchanged.
     */
    private void calculateAccumulatedSplit()
    {
        int size = totals.length;
        var unrealizedChange = new long[size];
        var realizedChange = new long[size];
        var forexChange = new long[size];
        var earningsChange = new long[size];
        for (int i = 1; i < size; i++)
        {
            unrealizedChange[i] = unrealizedCapitalGains[i] - unrealizedForexGains[i];
            realizedChange[i] = realizedCapitalGains[i] - realizedForexGains[i];
            forexChange[i] = realizedForexGains[i] + unrealizedForexGains[i];
            earningsChange[i] = dividends[i] + interest[i];
        }
        feesAndTaxesChange = feesAndTaxesChange(totals, inboundTransferals, outboundTransferals, unrealizedChange,
                        realizedChange, forexChange, earningsChange);

        accumulatedUnrealizedCapitalGains = growthWeighted(unrealizedChange, totals, inboundTransferals, accumulated);
        accumulatedRealizedCapitalGains = growthWeighted(realizedChange, totals, inboundTransferals, accumulated);
        accumulatedForexGains = growthWeighted(forexChange, totals, inboundTransferals, accumulated);
        accumulatedEarnings = growthWeighted(earningsChange, totals, inboundTransferals, accumulated);
        accumulatedFeesAndTaxes = growthWeighted(feesAndTaxesChange, totals, inboundTransferals, accumulated);
    }

    /**
     * The money change per day of the fees and taxes part: the day's change
     * {@code totals[d] + outbound[d] - totals[d - 1] - inbound[d]} less the
     * other four parts' money (INT-439). Index 0 (the reference day) is 0.
     */
    /* package */ static long[] feesAndTaxesChange(long[] totals, long[] inbound, long[] outbound,
                    long[] unrealized, long[] realized, long[] forex, long[] earnings)
    {
        var result = new long[totals.length];
        for (int i = 1; i < totals.length; i++)
        {
            long dayChange = totals[i] + outbound[i] - totals[i - 1] - inbound[i];
            result[i] = dayChange - unrealized[i] - realized[i] - forex[i] - earnings[i];
        }
        return result;
    }

    protected void addValue(long[] array, String currencyCode, long value, Interval interval, LocalDate time)
    {
        if (value == 0)
            return;

        int ii = Dates.daysBetween(interval.getStart(), time);

        if (!currencyCode.equals(getCurrencyConverter().getTermCurrency()))
            array[ii] += getCurrencyConverter().convert(time, Money.of(currencyCode, value)).getAmount();
        else
            array[ii] += value;
    }

    private void collectTransferalsAndTaxes(Interval interval)
    {
        for (Account account : getClient().getAccounts())
        {
            account.getTransactions() //
                            .stream() //
                            .filter(t -> !t.getDateTime().toLocalDate().isBefore(interval.getStart())
                                            && !t.getDateTime().toLocalDate().isAfter(interval.getEnd()))
                            .forEach(t -> { // NOSONAR
                                LocalDate d = t.getDateTime().toLocalDate();
                                switch (t.getType())
                                {
                                    case DEPOSIT:
                                        addValue(inboundTransferals, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case REMOVAL:
                                        addValue(outboundTransferals, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case TAXES:
                                        addValue(taxes, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case TAX_REFUND:
                                        addValue(taxes, t.getCurrencyCode(), -t.getAmount(), interval, d);
                                        break;
                                    case DIVIDENDS:
                                        addValue(taxes, t.getCurrencyCode(), t.getUnitSum(Unit.Type.TAX).getAmount(),
                                                        interval, d);
                                        addValue(dividends, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        addValue(fees, t.getCurrencyCode(), t.getUnitSum(Type.FEE).getAmount(),
                                                        interval, d);
                                        break;
                                    case INTEREST:
                                        addValue(taxes, t.getCurrencyCode(), t.getUnitSum(Unit.Type.TAX).getAmount(),
                                                        interval, d);
                                        addValue(interest, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case INTEREST_CHARGE:
                                        addValue(interest, t.getCurrencyCode(), -t.getAmount(), interval, d);
                                        addValue(interestCharge, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case FEES:
                                        addValue(fees, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case FEES_REFUND:
                                        addValue(fees, t.getCurrencyCode(), -t.getAmount(), interval, d);
                                        break;
                                    default:
                                        // do nothing
                                        break;
                                }
                            });

        }

        for (Portfolio portfolio : getClient().getPortfolios())
        {
            portfolio.getTransactions() //
                            .stream() //
                            .filter(t -> !t.getDateTime().toLocalDate().isBefore(interval.getStart())
                                            && !t.getDateTime().toLocalDate().isAfter(interval.getEnd()))
                            .forEach(t -> {
                                LocalDate d = t.getDateTime().toLocalDate();
                                // collect taxes
                                addValue(taxes, t.getCurrencyCode(), t.getUnitSum(Unit.Type.TAX).getAmount(), //
                                                interval, d);

                                // collect fees
                                addValue(fees, t.getCurrencyCode(), t.getUnitSum(Unit.Type.FEE).getAmount(), //
                                                interval, d);

                                // collect transferals
                                switch (t.getType())
                                {
                                    case DELIVERY_INBOUND:
                                        addValue(inboundTransferals, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case DELIVERY_OUTBOUND:
                                        addValue(outboundTransferals, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case BUY:
                                        addValue(buys, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    case SELL:
                                        addValue(sells, t.getCurrencyCode(), t.getAmount(), interval, d);
                                        break;
                                    default:
                                        break;
                                }
                            });

        }
    }

    private void calculateCapitalGains(Interval interval)
    {
        // Use the new DailyCapitalGainsCalculation for accurate FIFO-based gains
        DailyCapitalGainsCalculation dailyCalc = new DailyCapitalGainsCalculation(
            getClient(), getCurrencyConverter(), interval);
        dailyCalc.calculate();
        
        // Distribute realized gains from the daily calculation
        distributeRealizedGainsFromDailyCalculation(interval, dailyCalc);
        
        // Distribute unrealized gains from the daily calculation
        distributeUnrealizedGainsFromDailyCalculation(interval, dailyCalc);
        
        // Distribute forex gains from the daily calculation
        distributeForexGainsFromDailyCalculation(interval, dailyCalc);
        
        // Calculate total capital gains (realized + unrealized)
        calculateTotalCapitalGains(interval, dailyCalc);
    }
    
    private void distributeRealizedGainsFromDailyCalculation(Interval interval, DailyCapitalGainsCalculation dailyCalc)
    {
        // Get all dates that have realized gains
        List<LocalDate> datesWithGains = dailyCalc.getDatesWithRealizedGains();
        
        // Add the gains to the arrays on their specific dates
        for (LocalDate date : datesWithGains)
        {
            Money gainsForDate = dailyCalc.getRealizedGains(date);
            if (gainsForDate.getAmount() != 0)
            {
                addValue(realizedCapitalGains, gainsForDate.getCurrencyCode(), 
                        gainsForDate.getAmount(), interval, date);
            }
        }
    }
    
    private void distributeUnrealizedGainsFromDailyCalculation(Interval interval, DailyCapitalGainsCalculation dailyCalc)
    {
        // Get all dates that have unrealized gains
        List<LocalDate> datesWithUnrealizedGains = dailyCalc.getDatesWithUnrealizedGains();
        
        // Add the unrealized gains to the arrays on their specific dates
        for (LocalDate date : datesWithUnrealizedGains)
        {
            Money unrealizedGainsForDate = dailyCalc.getUnrealizedGains(date);
            if (unrealizedGainsForDate.getAmount() != 0)
            {
                addValue(unrealizedCapitalGains, unrealizedGainsForDate.getCurrencyCode(), 
                        unrealizedGainsForDate.getAmount(), interval, date);
            }
        }
    }

    private void distributeForexGainsFromDailyCalculation(Interval interval, DailyCapitalGainsCalculation dailyCalc)
    {
        // Get all dates that have realized forex gains
        List<LocalDate> datesWithRealizedGains = dailyCalc.getDatesWithRealizedGains();
        for (LocalDate date : datesWithRealizedGains)
        {
            Money forexGainsForDate = dailyCalc.getRealizedForexGains(date);
            if (forexGainsForDate.getAmount() != 0)
            {
                addValue(realizedForexGains, forexGainsForDate.getCurrencyCode(), 
                        forexGainsForDate.getAmount(), interval, date);
            }
        }
        
        // Get all dates that have unrealized forex gains
        List<LocalDate> datesWithUnrealizedGains = dailyCalc.getDatesWithUnrealizedGains();
        for (LocalDate date : datesWithUnrealizedGains)
        {
            Money forexGainsForDate = dailyCalc.getUnrealizedForexGains(date);
            if (forexGainsForDate.getAmount() != 0)
            {
                addValue(unrealizedForexGains, forexGainsForDate.getCurrencyCode(), 
                        forexGainsForDate.getAmount(), interval, date);
            }
        }
    }

    private void calculateTotalCapitalGains(Interval interval, DailyCapitalGainsCalculation dailyCalc)
    {
        // Calculate total capital gains (realized + unrealized) for each day
        int daysInInterval = (int) interval.getDays() + 1;
        if (daysInInterval > 0)
        {
            for (int i = 0; i < daysInInterval; i++)
            {
                LocalDate date = interval.getStart().plusDays(i);
                Money realizedGains = dailyCalc.getRealizedGains(date);
                Money unrealizedGains = dailyCalc.getUnrealizedGains(date);
                Money totalGains = realizedGains.add(unrealizedGains);
                
                this.capitalGains[i] = totalGains.getAmount();
            }
        }
    }

}
