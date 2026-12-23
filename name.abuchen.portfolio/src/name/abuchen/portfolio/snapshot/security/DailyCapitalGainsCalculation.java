package name.abuchen.portfolio.snapshot.security;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.math.BigDecimal;
import java.math.RoundingMode;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CrossEntry;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.PortfolioSnapshot;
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

        /**
         * The lots of all portfolios in FIFO order, each tagged with the
         * portfolio that holds it (as CapitalGainsCalculation keeps one list
         * with the owner of each line item): a sale consumes the oldest lots
         * of its own portfolio, a transfer moves lots to the target portfolio
         * and keeps their place in the list (G-C2).
         */
        private final List<FifoItem> fifoQueue = new ArrayList<>();

        /**
         * Shares actually held per portfolio, which can be negative for short
         * positions. The FIFO inventory can differ from it: a short sale books
         * its proceeds without a lot, and the purchase that covers it adds a
         * lot without shares being held (see 92ee2d431).
         */
        private final Map<Portfolio, Long> sharesHeld = new HashMap<>();

        /**
         * Shares sold short and not covered yet, per portfolio (as
         * CapitalGainsCalculation since INT-393). A purchase in the same
         * portfolio covers them first (FIFO): its cost for those shares is
         * booked against the realized gain of the short sale and it adds no
         * lot for them.
         */
        private final Map<Portfolio, Long> openShortShares = new HashMap<>();

        /**
         * The shares that are valued: the long positions of the portfolios
         * (a short position has no market value, the fork's rule in
         * PortfolioSnapshot#getValue and the capital gains end value;
         * upstream values a short as shares × price, a negative amount, see
         * docs/CORNER-CASES.md G-F6).
         */
        private long valuedShares()
        {
            return sharesHeld.values().stream().mapToLong(shares -> Math.max(0, shares)).sum();
        }
    }

    /**
     * FIFO queue item for tracking buy transactions with full transaction details.
     */
    private static class FifoItem
    {
        /** the portfolio that holds the lot */
        private final Portfolio owner;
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

        public FifoItem(Portfolio owner, LocalDate date, long shares, long convertedGrossValueAmount,
                        long grossValueForexAmount, PortfolioTransaction transaction)
        {
            this.owner = owner;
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

        // Group the transactions of all portfolios by day and security, in
        // portfolio order (as SecurityPerformanceSnapshotBuilder collects the
        // line items). The interval is half-open, (start, end], as in
        // Interval#contains: the transactions dated on the start day are
        // already in the start snapshot (G-C7).
        Set<Security> securitySet = new HashSet<>(securities);
        Map<LocalDate, Map<Security, List<DayItem>>> transactionsByDate = new HashMap<>();
        for (Portfolio portfolio : client.getPortfolios())
        {
            for (PortfolioTransaction transaction : portfolio.getTransactions())
            {
                if (transaction.getSecurity() == null || !securitySet.contains(transaction.getSecurity()))
                    continue;
                if (!interval.contains(transaction.getDateTime()))
                    continue;

                transactionsByDate
                                .computeIfAbsent(transaction.getDateTime().toLocalDate(),
                                                d -> new LinkedHashMap<>())
                                .computeIfAbsent(transaction.getSecurity(), s -> new ArrayList<>())
                                .add(new DayItem(portfolio, transaction,
                                                CalculationLineItem.of(portfolio, transaction)));
            }
        }

        // the same order within a day as upstream (G-C3): by time if both
        // transactions have one, otherwise inbound, transfers, outbound; the
        // sort is stable, so portfolio order breaks ties
        CalculationLineItemComparator order = new CalculationLineItemComparator();

        // Iterate through each day in the interval
        LocalDate currentDate = interval.getStart();
        
        while (!currentDate.isAfter(interval.getEnd()))
        {
            // 1. Get all transactions for this day, grouped by security
            Map<Security, List<DayItem>> transactionsBySecurity = transactionsByDate.getOrDefault(currentDate,
                            Map.of());

            // 2. Process each security: transactions first, then unrealized gains
            for (Security security : securities)
            {
                SecurityCalculationData securityData = securitiesCalculationData.computeIfAbsent(security, s -> new SecurityCalculationData());
                
                // Process all transactions for this security on this day
                List<DayItem> items = transactionsBySecurity.get(security);
                if (items != null)
                {
                    items.sort((i1, i2) -> order.compare(i1.lineItem(), i2.lineItem()));
                    for (DayItem item : items)
                        processTransaction(item.portfolio(), item.transaction(), currentDate, securityData);
                }
                
                // Calculate unrealized gains for this security on this day
                calculateUnrealizedGainsForSecurity(security, currentDate, securityData);
            }

            currentDate = currentDate.plusDays(1);
        }
    }

    /**
     * A transaction of one day with its portfolio and the line item upstream
     * sorts by.
     */
    private record DayItem(Portfolio portfolio, PortfolioTransaction transaction, CalculationLineItem lineItem)
    {
    }

    /**
     * Initialize the FIFO queues with the positions of each portfolio at the
     * interval start (the snapshot includes the transactions dated on the
     * start day), as upstream adds one valuation at start per portfolio.
     */
    private void initializeCurrentPositions(List<Security> securities, Map<Security, SecurityCalculationData> securitiesCalculationData)
    {
        LocalDate intervalStart = interval.getStart();
        Set<Security> securitySet = new HashSet<>(securities);

        ClientSnapshot snapshot = ClientSnapshot.create(client, converter, intervalStart);

        for (PortfolioSnapshot portfolioSnapshot : snapshot.getPortfolios())
        {
            Portfolio portfolio = portfolioSnapshot.getPortfolio();

            for (SecurityPosition position : portfolioSnapshot.getPositions())
            {
                Security security = position.getSecurity();
                long currentShares = position.getShares();
                if (!securitySet.contains(security) || currentShares == 0)
                    continue;

                SecurityCalculationData securityData = securitiesCalculationData.computeIfAbsent(security,
                                s -> new SecurityCalculationData());
                securityData.sharesHeld.merge(portfolio, currentShares, Long::sum);

                // a short position at the start has no lot (its proceeds
                // were booked before the interval); a purchase in the
                // interval covers it
                if (currentShares < 0)
                {
                    securityData.openShortShares.merge(portfolio, -currentShares, Long::sum);
                    continue;
                }

                // the position valued at the start (in the security's
                // currency) is the cost basis of the lot
                Money currentValue = position.calculateValue();
                Money convertedValue = converter.convert(intervalStart, currentValue);

                securityData.fifoQueue.add(new FifoItem(portfolio, intervalStart, currentShares,
                                convertedValue.getAmount(), currentValue.getAmount(), null));
            }
        }
    }

    /**
     * Process a single transaction and update the FIFO queue for its security.
     */
    private void processTransaction(Portfolio portfolio, PortfolioTransaction transaction, LocalDate transactionDate,
                    SecurityCalculationData securityData)
    {
        switch (transaction.getType())
        {
            case BUY:
            case DELIVERY_INBOUND:
                processPurchase(portfolio, transaction, transactionDate, securityData, grossValue(transaction),
                                grossValueForex(transaction));
                securityData.sharesHeld.merge(portfolio, transaction.getShares(), Long::sum);
                break;

            case SELL:
            case DELIVERY_OUTBOUND:
                processRealizedGains(portfolio, transaction, transactionDate, securityData, grossValue(transaction),
                                grossValueForex(transaction));
                securityData.sharesHeld.merge(portfolio, -transaction.getShares(), Long::sum);
                break;

            case TRANSFER_IN:
                processTransferIn(portfolio, transaction, transactionDate, securityData);
                securityData.sharesHeld.merge(portfolio, transaction.getShares(), Long::sum);
                break;

            case TRANSFER_OUT:
                // the lots move with the TRANSFER_IN (as upstream)
                securityData.sharesHeld.merge(portfolio, -transaction.getShares(), Long::sum);
                break;

            default:
                break;
        }
    }

    /**
     * The gross value in the term currency. Prefers the exchange rate recorded
     * on the transaction (via getGrossValue(converter)) over the historic day
     * rate of the exchange-rate provider (as CapitalGainsCalculation does
     * since 2566fd355).
     */
    private Money grossValue(PortfolioTransaction transaction)
    {
        return transaction.getGrossValue(converter);
    }

    /** The gross value in the security's currency (see {@link #grossValue}). */
    private Money grossValueForex(PortfolioTransaction transaction)
    {
        String securityCurrency = transaction.getSecurity().getCurrencyCode();
        return termCurrency.equals(securityCurrency) ? transaction.getGrossValue(converter)
                        : transaction.getGrossValue(converter.with(securityCurrency));
    }

    /**
     * Moves the oldest lots of the source portfolio to the target portfolio,
     * as CapitalGainsCalculation does for TRANSFER_IN: the moved part keeps
     * its cost basis and its place in the FIFO order (G-C2). Open short
     * shares do not move (as upstream).
     */
    private void processTransferIn(Portfolio target, PortfolioTransaction transaction, LocalDate transactionDate,
                    SecurityCalculationData securityData)
    {
        CrossEntry crossEntry = transaction.getCrossEntry();
        if (crossEntry == null)
            return;
        Object source = crossEntry.getCrossOwner(transaction);

        long moved = transaction.getShares();

        // iterate on a copy because the list is changed
        for (FifoItem entry : new ArrayList<>(securityData.fifoQueue))
        {
            if (moved <= 0)
                break;

            if (entry.getRemainingShares() <= 0 || !entry.owner.equals(source))
                continue;

            long n = Math.min(moved, entry.getRemainingShares());
            long transferredValue = Math.round(n / (double) entry.getRemainingShares() * entry.getRemainingValue());
            long transferredValueForex = Math
                            .round(n / (double) entry.getRemainingShares() * entry.getRemainingValueForex());

            FifoItem transfer = new FifoItem(target, transactionDate, n, transferredValue, transferredValueForex,
                            transaction);

            int index = securityData.fifoQueue.indexOf(entry);
            securityData.fifoQueue.add(index + 1, transfer);

            if (n == entry.getRemainingShares())
            {
                securityData.fifoQueue.remove(index);
            }
            else
            {
                entry.reduceShares(n);
                entry.reduceValue(transferredValue);
                entry.reduceValueForex(transferredValueForex);
            }

            moved -= n;
        }
    }

    /**
     * Process a purchase: it first covers open short shares, then the rest is
     * added to the FIFO queue. The cost of the covering shares is booked as a
     * realized loss on the day of the purchase, against the proceeds booked
     * as realized gain at the short sale. A covered short therefore ends with
     * realized = proceeds - cover cost and no unrealized gain (INT-390).
     */
    private void processPurchase(Portfolio portfolio, PortfolioTransaction transaction, LocalDate transactionDate,
                    SecurityCalculationData securityData, Money convertedGrossValue, Money grossValueForex)
    {
        long shares = transaction.getShares();
        long value = convertedGrossValue.getAmount();
        long valueForex = grossValueForex.getAmount();

        long covered = Math.min(shares, securityData.openShortShares.getOrDefault(portfolio, 0L));
        if (covered > 0)
        {
            long coverCost = Math.round((double) covered / shares * value);
            long coverCostForex = Math.round((double) covered / shares * valueForex);

            realizedGainsPerDay
                            .computeIfAbsent(transactionDate,
                                            date -> new CapitalGainsRecord(transaction.getSecurity(), termCurrency))
                            .addCapitalGains(Money.of(termCurrency, -coverCost));
            book(transaction.getSecurity(), transactionDate, 0, -coverCost);

            securityData.openShortShares.merge(portfolio, -covered, Long::sum);
            value -= coverCost;
            valueForex -= coverCostForex;
        }

        long remaining = shares - covered;
        if (remaining > 0)
            securityData.fifoQueue
                            .add(new FifoItem(portfolio, transactionDate, remaining, value, valueForex, transaction));
    }

    /**
     * Process a sell transaction and calculate realized gains using FIFO logic.
     */
    private void processRealizedGains(Portfolio portfolio, PortfolioTransaction transaction, LocalDate transactionDate,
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

        // First, try to match against the existing FIFO items of the same
        // portfolio
        for (FifoItem fifoItem : securityData.fifoQueue)
        {
            if (sharesToSell <= 0)
                break;

            if (fifoItem.getRemainingShares() == 0 || !fifoItem.owner.equals(portfolio))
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
            securityData.openShortShares.merge(portfolio, sharesToSell, Long::sum);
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
        // SecurityPosition#calculateValue); the long positions are summed per
        // portfolio, as upstream values each portfolio's position at the end
        long shares = securityData.valuedShares();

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
        if (termCurrency.equals(security.getCurrencyCode()) || securityData.valuedShares() <= 0)
            return 0;

        // The cost basis of the FIFO queue in the security's currency, from
        // the exchange rate recorded on each transaction (as
        // CapitalGainsCalculation does since 2566fd355)
        long initialMarketValueFX = securityData.fifoQueue.stream().mapToLong(FifoItem::getRemainingValueForex).sum();

        // Calculate the initial value of the FIFO queue in termCurrency
        long initialValueAtInitialConversion = securityData.fifoQueue.stream().mapToLong(item -> item.getRemainingValue()).sum();

        // The cost basis valued at the day's closing rate, the same way as
        // CapitalGainsCalculation#finish (INT-421): the rate is the one
        // implied by the day's holding value (each portfolio's long position
        // valued separately, summed, then converted at the day's rate), and
        // the product is rounded HALF_DOWN. Converting the cost basis directly
        // at the day's rate left a residual of a few cents per day against
        // upstream's day-over-day difference.
        SecurityPrice price = security.getSecurityPrice(currentDate);
        long endForex = securityData.sharesHeld.values().stream().filter(shares -> shares > 0)
                        .mapToLong(shares -> calculatePositionValue(security, price, shares).getAmount()).sum();
        if (endForex == 0)
            return 0;
        long end = converter.convert(currentDate, Money.of(security.getCurrencyCode(), endForex)).getAmount();
        BigDecimal exchangeRate = BigDecimal.valueOf(end).divide(BigDecimal.valueOf(endForex), Values.MC);
        long initialValueAtCurrentConversion = BigDecimal.valueOf(initialMarketValueFX).multiply(exchangeRate)
                        .setScale(0, RoundingMode.HALF_DOWN).longValue();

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