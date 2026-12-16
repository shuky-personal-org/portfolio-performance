package name.abuchen.portfolio.snapshot.security;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.math.BigDecimal;
import java.math.RoundingMode;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.TransactionOwner;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.MoneyCollectors;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.PortfolioLog;
import name.abuchen.portfolio.snapshot.trail.TrailRecord;
import name.abuchen.portfolio.util.Interval;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.SecurityPosition;


/**
 * Calculates capital gains per day using FIFO logic.
 * This provides accurate realized and unrealized capital gains.
 */
public class DailyCapitalGainsCalculation
{
    private final Map<LocalDate, CapitalGainsRecord> realizedGainsPerDay = new HashMap<>();
    private final Map<LocalDate, CapitalGainsRecord> unrealizedGainsPerDay = new HashMap<>();

    /**
     * Totals per security over the interval (realized, realized forex,
     * unrealized, unrealized forex), read by the cross-check endpoint (EP-11
     * R11). Only bookkeeping: the daily figures do not depend on it.
     */
    private final Map<Security, long[]> totalsBySecurity = new HashMap<>();

    /**
     * Opt-in (cross-check only): the same bookkeeping per security for these
     * days. Empty by default, because the charts run it over long intervals.
     */
    private java.util.Set<LocalDate> trackedDays = java.util.Set.of();
    private final Map<LocalDate, Map<Security, long[]>> totalsPerDay = new HashMap<>();
    private final Client client;
    private final CurrencyConverter converter;
    private final Interval interval;
    private final String termCurrency;

    public DailyCapitalGainsCalculation(Client client, CurrencyConverter converter, Interval interval)
    {
        this.client = client;
        this.converter = converter;
        // the actual interval should not extend into the future (#463, as
        // ClientIndex, ClientPerformanceSnapshot and
        // LazySecurityPerformanceSnapshot do)
        this.interval = interval.capEnd(LocalDate.now());
        this.termCurrency = converter.getTermCurrency();
    }

    /**
     * Data for tracking security gains calculations.
     */
    private static class SecurityCalculationData
    {
        private long previousGain;
        private long previousFxGain;
        private List<FifoItem> fifoQueue;

        /**
         * Shares actually held (across all portfolios), which can be negative
         * for short positions. The FIFO inventory can differ from it: a short
         * sale books its proceeds without a lot, and the purchase that covers
         * it adds a lot without shares being held (see 92ee2d431).
         */
        private long sharesHeld;

        /**
         * Shares sold short and not covered yet. A purchase covers them first
         * (FIFO): its cost for those shares is booked against the realized
         * gain of the short sale and it adds no lot for them.
         */
        private long openShortShares;

        public SecurityCalculationData()
        {
            this.previousGain = 0;
            this.previousFxGain = 0;
            this.fifoQueue = new ArrayList<>();
            this.sharesHeld = 0;
            this.openShortShares = 0;
        }
    }

    /**
     * FIFO queue item for tracking buy transactions with full transaction details.
     */
    private static class FifoItem
    {
        private final LocalDate date;
        private long remainingShares;
        private long remainingValue;

        /**
         * Lot cost basis in the security's currency, derived from the exchange
         * rate recorded on the transaction (as CapitalGainsCalculation does
         * since 2566fd355).
         */
        private long remainingValueForex;
        private final PortfolioTransaction transaction;

        public FifoItem(LocalDate date, long shares, long convertedGrossValueAmount, long grossValueForexAmount,
                        PortfolioTransaction transaction)
        {
            this.date = date;
            this.remainingShares = shares;
            this.remainingValue = convertedGrossValueAmount;
            this.remainingValueForex = grossValueForexAmount;
            this.transaction = transaction;
        }

        public long getRemainingShares()
        {
            return remainingShares;
        }

        public void reduceShares(long sharesToReduce)
        {
            this.remainingShares -= sharesToReduce;
        }

        public long getRemainingValue()
        {
            return remainingValue;
        }

        public void reduceValue(long valueToReduce)
        {
            this.remainingValue -= valueToReduce;
        }

        public long getRemainingValueForex()
        {
            return remainingValueForex;
        }

        public void reduceValueForex(long valueToReduce)
        {
            this.remainingValueForex -= valueToReduce;
        }

        public boolean isFullyUsed()
        {
            return remainingShares <= 0;
        }
    }

    /**
     * Calculate daily capital gains for all securities.
     */
    public void calculate()
    {
        clear();
        
        // Get all securities from client
        List<Security> securities = client.getSecurities();
        if (securities.isEmpty())
        {
            return;
        }

        Map<Security, SecurityCalculationData> securitiesCalculationData = new HashMap<>();

        // Initialize current positions at interval start
        initializeCurrentPositions(securities, securitiesCalculationData);

        // Group transactions across all portfolios date range, sorted by date
        Map<LocalDate, List<PortfolioTransaction>> transactionsByDate = client.getPortfolios().stream()
            .flatMap(portfolio -> portfolio.getTransactions().stream())
            .filter(transaction -> transaction.getSecurity() != null)
            .filter(transaction -> securities.contains(transaction.getSecurity()))
            .filter(transaction -> {
                LocalDate transactionDate = transaction.getDateTime().toLocalDate();
                return !transactionDate.isBefore(interval.getStart()) && !transactionDate.isAfter(interval.getEnd());
            })
            .sorted((t1, t2) -> t1.getDateTime().compareTo(t2.getDateTime()))
            .collect(Collectors.groupingBy(
                transaction -> transaction.getDateTime().toLocalDate(),
                Collectors.toList()
            ));

        // Iterate through each day in the interval
        LocalDate currentDate = interval.getStart();
        
        while (!currentDate.isAfter(interval.getEnd()))
        {
            // 1. Get all transactions for this day and group by security
            List<PortfolioTransaction> dayTransactions = transactionsByDate.getOrDefault(currentDate, new ArrayList<>());
            Map<Security, List<PortfolioTransaction>> transactionsBySecurity = dayTransactions.stream()
                .collect(Collectors.groupingBy(PortfolioTransaction::getSecurity));

            // 2. Process each security: transactions first, then unrealized gains
            for (Security security : securities)
            {
                SecurityCalculationData securityData = securitiesCalculationData.computeIfAbsent(security, s -> new SecurityCalculationData());
                
                // Process all transactions for this security on this day
                for (PortfolioTransaction transaction : transactionsBySecurity.getOrDefault(security, new ArrayList<>()))
                {
                    processTransaction(transaction, currentDate, securityData);
                }
                
                // Calculate unrealized gains for this security on this day
                calculateUnrealizedGainsForSecurity(security, currentDate, securityData);
            }

            currentDate = currentDate.plusDays(1);
        }
    }

    /**
     * Initialize FIFO queues with existing positions from one day before the interval start date.
     * This ensures we have the correct starting point for unrealized gains calculation.
     */
    private void initializeCurrentPositions(List<Security> securities, Map<Security, SecurityCalculationData> securitiesCalculationData)
    {
        LocalDate oneDayBeforeInterval = interval.getStart();
        
        // Get client snapshot for the day before interval starts
        ClientSnapshot snapshot = ClientSnapshot.create(client, converter, oneDayBeforeInterval);
        
        for (Security security : securities)
        {
            SecurityCalculationData securityData = securitiesCalculationData.computeIfAbsent(security, s -> new SecurityCalculationData());
            
            // Get current position for this security from the snapshot
            // Use the joint portfolio to get positions by security
            SecurityPosition position = snapshot.getJointPortfolio().getPositionsBySecurity().get(security);
            
            if (position != null && position.getShares() != 0)
            {
                long currentShares = position.getShares();
                securityData.sharesHeld = currentShares;

                // a short position at the start has no lot (its proceeds
                // were booked before the interval); a purchase in the
                // interval covers it
                if (currentShares < 0)
                {
                    securityData.openShortShares = -currentShares;
                    continue;
                }

                // Create a FifoItem representing the current position
                // We'll use the current market value as the basis for unrealized gains calculation

                // Calculate the current value using the position's price
                // (in the security's currency)
                Money currentValue = position.calculateValue();
                Money convertedValue = converter.convert(oneDayBeforeInterval, currentValue);
                long currentValueAmount = convertedValue.getAmount();
                
                // Create FifoItem for the current position
                FifoItem currentPosition = new FifoItem(
                    oneDayBeforeInterval,    // buy date (one day before interval)
                    currentShares,           // original shares
                    currentValueAmount,      // original value
                    currentValue.getAmount(), // original value in the security's currency
                    null);                   // no specific transaction for starting position
                
                securityData.fifoQueue.add(currentPosition);
            }
        }
    }

    /**
     * Process a single transaction and update the FIFO queue for its security.
     */
    private void processTransaction(PortfolioTransaction transaction, LocalDate transactionDate, SecurityCalculationData securityData)
    {
        // prefer the exchange rate recorded on the transaction (via
        // getGrossValue(converter)) over the historic day rate of the
        // exchange-rate provider, in both the term and the security currency
        // (as CapitalGainsCalculation does since 2566fd355)
        Money convertedGrossValue = transaction.getGrossValue(converter);
        String securityCurrency = transaction.getSecurity().getCurrencyCode();
        Money grossValueForex = termCurrency.equals(securityCurrency) ? convertedGrossValue
                        : transaction.getGrossValue(converter.with(securityCurrency));

        switch (transaction.getType())
        {
            case BUY:
            case DELIVERY_INBOUND:
                processPurchase(transaction, transactionDate, securityData, convertedGrossValue, grossValueForex);
                securityData.sharesHeld += transaction.getShares();
                break;

            case SELL:
            case DELIVERY_OUTBOUND:
                processRealizedGains(transaction, transactionDate, securityData, convertedGrossValue,
                                grossValueForex);
                securityData.sharesHeld -= transaction.getShares();
                break;

            default:
                // transfers between portfolios do not change the holdings
                // of the client
                break;
        }
    }

    /**
     * Process a purchase: it first covers open short shares, then the rest is
     * added to the FIFO queue. The cost of the covering shares is booked as a
     * realized loss on the day of the purchase, against the proceeds booked
     * as realized gain at the short sale. A covered short therefore ends with
     * realized = proceeds - cover cost and no unrealized gain (INT-390).
     */
    private void processPurchase(PortfolioTransaction transaction, LocalDate transactionDate,
                    SecurityCalculationData securityData, Money convertedGrossValue, Money grossValueForex)
    {
        long shares = transaction.getShares();
        long value = convertedGrossValue.getAmount();
        long valueForex = grossValueForex.getAmount();

        long covered = Math.min(shares, securityData.openShortShares);
        if (covered > 0)
        {
            long coverCost = Math.round((double) covered / shares * value);
            long coverCostForex = Math.round((double) covered / shares * valueForex);

            realizedGainsPerDay
                            .computeIfAbsent(transactionDate,
                                            date -> new CapitalGainsRecord(transaction.getSecurity(), termCurrency))
                            .addCapitalGains(Money.of(termCurrency, -coverCost));
            book(transaction.getSecurity(), transactionDate, 0, -coverCost);

            securityData.openShortShares -= covered;
            value -= coverCost;
            valueForex -= coverCostForex;
        }

        long remaining = shares - covered;
        if (remaining > 0)
            securityData.fifoQueue.add(new FifoItem(transactionDate, remaining, value, valueForex, transaction));
    }

    /**
     * Process a sell transaction and calculate realized gains using FIFO logic.
     */
    private void processRealizedGains(PortfolioTransaction transaction, LocalDate transactionDate, 
                                      SecurityCalculationData securityData, Money convertedGrossValue,
                                      Money grossValueForex)
    {
        long value = convertedGrossValue.getAmount();
        long valueForex = grossValueForex.getAmount();

        Security security = transaction.getSecurity();
        long shares = transaction.getShares();
        long sharesToSell = shares;
        
        // Get or create CapitalGainsRecord for this date
        CapitalGainsRecord realizedGainsForDate = realizedGainsPerDay.computeIfAbsent(transactionDate, 
            date -> new CapitalGainsRecord(security, termCurrency));

        // First, try to match against existing FIFO items
        for (FifoItem fifoItem : securityData.fifoQueue)
        {
            if (sharesToSell <= 0)
                break;

            if (fifoItem.getRemainingShares() == 0)
                continue;

            long sharesFromThisItem = Math.min(sharesToSell, fifoItem.getRemainingShares());
            
            // Calculate buy value for these shares using the same fraction logic as CapitalGainsCalculation
            long start = Math.round((double) sharesFromThisItem / fifoItem.remainingShares * fifoItem.remainingValue);
            long startForex = Math.round(
                            (double) sharesFromThisItem / fifoItem.remainingShares * fifoItem.remainingValueForex);
            
            // Calculate sell value for these shares using the same fraction logic
            long end = Math.round((double) sharesFromThisItem / shares * value);
            
            // Calculate forex gains for realized gains
            long forexGain = 0L;

            // valueForex can be zero because an outbound delivery can be zero
            // value
            if (!termCurrency.equals(transaction.getSecurity().getCurrencyCode()) && valueForex != 0)
            {
                // the relieved cost basis in the security's currency, valued
                // at the exchange rate recorded on the sale, less the relieved
                // cost basis in the term currency (as CapitalGainsCalculation
                // does since 2566fd355)
                BigDecimal exchangeRate = BigDecimal.valueOf(value).divide(BigDecimal.valueOf(valueForex),
                                Values.MC);
                long relievedForexInTerm = BigDecimal.valueOf(startForex).multiply(exchangeRate)
                                .setScale(0, RoundingMode.HALF_DOWN).longValue();
                forexGain = relievedForexInTerm - start;
            }
            
            // Add to realized gains
            realizedGainsForDate.addCapitalGains(Money.of(termCurrency, end - start));
            realizedGainsForDate.addForexCaptialGains(Money.of(termCurrency, forexGain));
            book(security, transactionDate, 0, end - start);
            book(security, transactionDate, 1, forexGain);

            // Update FIFO item
            fifoItem.reduceShares(sharesFromThisItem);
            fifoItem.reduceValue(start);
            fifoItem.reduceValueForex(startForex);

            sharesToSell -= sharesFromThisItem;
        }

        // Handle short selling (remaining shares after exhausting FIFO queue)
        if (sharesToSell > 0)
        {
            // Calculate short selling gain
            long shortSellingGain = Math.round((double) sharesToSell / shares * value);
            
            // Add to realized gains
            realizedGainsForDate.addCapitalGains(Money.of(termCurrency, shortSellingGain));
            book(security, transactionDate, 0, shortSellingGain);

            // a later purchase covers these shares
            securityData.openShortShares += sharesToSell;
        }
    }

    /**
     * Calculate unrealized gains for a specific security on a specific date.
     */
    private void calculateUnrealizedGainsForSecurity(Security security, LocalDate currentDate, SecurityCalculationData securityData)
    {
        long currentGain = calculateCurrentGain(security, currentDate, securityData);
        long gainDiff = currentGain - securityData.previousGain;
        securityData.previousGain = currentGain;

        long currentFxGain = calculateCurrentFxGain(security, currentDate, securityData);
        long fxGainDiff = currentFxGain - securityData.previousFxGain;
        securityData.previousFxGain = currentFxGain;

        // Record relative (daily) unrealized gains
        CapitalGainsRecord unrealizedGainsForDate = unrealizedGainsPerDay.computeIfAbsent(currentDate, 
            date -> new CapitalGainsRecord(security, termCurrency));
        unrealizedGainsForDate.addCapitalGains(Money.of(termCurrency, gainDiff));
        unrealizedGainsForDate.addForexCaptialGains(Money.of(termCurrency, fxGainDiff));  

        book(security, currentDate, 2, gainDiff);
        book(security, currentDate, 3, fxGainDiff);
    }

    private long calculateCurrentGain(Security security, LocalDate currentDate, SecurityCalculationData securityData) {
        SecurityPrice currentPriceFx = security.getSecurityPrice(currentDate);

        // value the shares actually held (see 92ee2d431). Purchases that
        // cover a short sale add no lot, so the FIFO inventory holds the same
        // shares; the shares held also guard the start-of-interval case. A
        // short position has no market value (as ClientSnapshotIterator and
        // SecurityPosition#calculateValue)
        long shares = Math.max(0, securityData.sharesHeld);

        // Calculate the initial market value of the FIFO queue
        long initialMarketValue = securityData.fifoQueue.stream().mapToLong(item -> item.getRemainingValue()).sum();

        // Calculate the current market value of the FIFO queue in termCurrency
        // at the exchange rate of the day that is valued (not of the interval
        // end), as upstream values holdings with the rate of each valuation date
        long currentMarketValue = converter.convert(currentDate, calculatePositionValue(security, currentPriceFx, shares)).getAmount();

        // Calculate the current gain
        return currentMarketValue - initialMarketValue;
    }

    private long calculateCurrentFxGain(Security security, LocalDate currentDate, SecurityCalculationData securityData) {
        // without a holding there is no currency gain on holdings (as
        // CapitalGainsCalculation, which needs a holding value at the end)
        if (termCurrency.equals(security.getCurrencyCode()) || securityData.sharesHeld <= 0)
            return 0;

        // The cost basis of the FIFO queue in the security's currency, from
        // the exchange rate recorded on each transaction (as
        // CapitalGainsCalculation does since 2566fd355)
        long initialMarketValueFX = securityData.fifoQueue.stream().mapToLong(FifoItem::getRemainingValueForex).sum();

        // Calculate the initial value of the FIFO queue in termCurrency
        long initialValueAtInitialConversion = securityData.fifoQueue.stream().mapToLong(item -> item.getRemainingValue()).sum();

        // Calculate the current value of the FIFO queue in termCurrency
        long initialValueAtCurrentConversion = converter.convert(currentDate, Money.of(security.getCurrencyCode(), initialMarketValueFX)).getAmount();

        // Calculate the current FX gain by subtracting the initial value from the current value
        return initialValueAtCurrentConversion - initialValueAtInitialConversion;
    }

    /**
     * Calculate the value of a position in the security's currency.
     */
    public Money calculatePositionValue(Security security, SecurityPrice price,  long shares)
    {
        long marketValue = BigDecimal.valueOf(shares) //
                        .movePointLeft(Values.Share.precision())
                        .multiply(BigDecimal.valueOf(price.getValue()), Values.MC)
                        .movePointLeft(Values.Quote.precisionDeltaToMoney()) //
                        .setScale(0, RoundingMode.HALF_UP).longValue();
        return Money.of(security.getCurrencyCode(), marketValue);
    }

    /**
     * Get the realized gains for a specific date.
     */
    public Money getRealizedGains(LocalDate date)
    {
        CapitalGainsRecord record = realizedGainsPerDay.get(date);
        if (record != null)
        {
            return record.getCapitalGains();
        }
        return Money.of(termCurrency, 0L);
    }

    /**
     * Get the unrealized gains for a specific date.
     */
    public Money getUnrealizedGains(LocalDate date)
    {
        CapitalGainsRecord record = unrealizedGainsPerDay.get(date);
        if (record != null)
        {
            return record.getCapitalGains();
        }
        return Money.of(termCurrency, 0L);
    }

    /**
     * Get the realized forex gains for a specific date.
     */
    public Money getRealizedForexGains(LocalDate date)
    {
        CapitalGainsRecord record = realizedGainsPerDay.get(date);
        if (record != null)
        {
            return record.getForexCaptialGains();
        }
        return Money.of(termCurrency, 0L);
    }

    /**
     * Get the unrealized forex gains for a specific date.
     */
    public Money getUnrealizedForexGains(LocalDate date)
    {
        CapitalGainsRecord record = unrealizedGainsPerDay.get(date);
        if (record != null)
        {
            return record.getForexCaptialGains();
        }
        return Money.of(termCurrency, 0L);
    }

    /**
     * Get all dates that have realized gains.
     */
    public List<LocalDate> getDatesWithRealizedGains()
    {
        return new ArrayList<>(realizedGainsPerDay.keySet());
    }

    /**
     * Get all dates that have unrealized gains.
     */
    public List<LocalDate> getDatesWithUnrealizedGains()
    {
        return new ArrayList<>(unrealizedGainsPerDay.keySet());
    }

    /**
     * Get the total realized gains across all dates.
     */
    public Money getTotalRealizedGains()
    {
        long total = realizedGainsPerDay.values().stream()
            .mapToLong(record -> record.getCapitalGains().getAmount())
            .sum();
        return Money.of(termCurrency, total);
    }

    /**
     * Get the total unrealized gains across all dates.
     */
    public Money getTotalUnrealizedGains()
    {
        long total = unrealizedGainsPerDay.values().stream()
            .mapToLong(record -> record.getCapitalGains().getAmount())
            .sum();
        return Money.of(termCurrency, total);
    }

    /**
     * Get the total unrealized gains up to a specific date (inclusive).
     * This sums all daily unrealized gains from the start of the interval up to the given date.
     */
    public Money getTotalUnrealizedGainsUpTo(LocalDate date)
    {
        long total = unrealizedGainsPerDay.entrySet().stream()
            .filter(entry -> !entry.getKey().isAfter(date))
            .mapToLong(entry -> entry.getValue().getCapitalGains().getAmount())
            .sum();
        return Money.of(termCurrency, total);
    }

    /**
     * Get the total realized gains up to a specific date (inclusive).
     * This sums all daily realized gains from the start of the interval up to the given date.
     */
    public Money getTotalRealizedGainsUpTo(LocalDate date)
    {
        long total = realizedGainsPerDay.entrySet().stream()
            .filter(entry -> !entry.getKey().isAfter(date))
            .mapToLong(entry -> entry.getValue().getCapitalGains().getAmount())
            .sum();
        return Money.of(termCurrency, total);
    }

    /** index: 0 realized, 1 realized forex, 2 unrealized, 3 unrealized forex */
    private void book(Security security, LocalDate date, int index, long amount)
    {
        totalsBySecurity.computeIfAbsent(security, s -> new long[4])[index] += amount;
        if (amount != 0 && trackedDays.contains(date))
            totalsPerDay.computeIfAbsent(date, d -> new HashMap<>()).computeIfAbsent(security, s -> new long[4])[index] += amount;
    }

    private SecurityTotals toTotals(long[] t)
    {
        return new SecurityTotals(Money.of(termCurrency, t[0]), Money.of(termCurrency, t[1]),
                        Money.of(termCurrency, t[2]), Money.of(termCurrency, t[3]));
    }

    /**
     * Fork (cross-check endpoint): also keep the totals per security for the
     * given days, see {@link #getTotals(Security, LocalDate)}. Call before
     * {@link #calculate()}.
     */
    public void setTrackedDays(java.util.Collection<LocalDate> days)
    {
        this.trackedDays = java.util.Set.copyOf(days);
    }

    /**
     * Fork (cross-check endpoint): the gains of the given security booked on
     * the given day (unrealized: the change of that day). The day must be one
     * of {@link #setTrackedDays(java.util.Collection)}.
     */
    public SecurityTotals getTotals(Security security, LocalDate date)
    {
        if (!trackedDays.contains(date))
            throw new IllegalStateException("totals of " + date + " are not tracked");
        return toTotals(totalsPerDay.getOrDefault(date, Map.of()).getOrDefault(security, new long[4]));
    }

    /**
     * Totals of one security over the interval, in the term currency.
     * Unrealized is the change of the unrealized gain over the interval (the
     * sum of the daily changes). Forex amounts are part of the gains, as in
     * {@link CapitalGainsRecord}.
     */
    public record SecurityTotals(Money realized, Money realizedForex, Money unrealized, Money unrealizedForex)
    {
    }

    /**
     * Fork (cross-check endpoint, EP-11 R11): the totals of the given
     * security over the interval, or zero if it had no activity.
     */
    public SecurityTotals getTotals(Security security)
    {
        return toTotals(totalsBySecurity.getOrDefault(security, new long[4]));
    }

    /**
     * Clear all calculated gains.
     */
    public void clear()
    {
        realizedGainsPerDay.clear();
        unrealizedGainsPerDay.clear();
        totalsBySecurity.clear();
        totalsPerDay.clear();
    }
} 