package name.abuchen.portfolio.ui.api.service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.snapshot.security.CalculationLineItem;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceRecord;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceSnapshot;
import name.abuchen.portfolio.util.Interval;

/**
 * Service responsible for caching {@link LazySecurityPerformanceSnapshot}
 * instances per portfolio and invalidating or refreshing them based on incoming
 * events.
 *
 * This cache relies on explicit events for structural or price changes. A full
 * rebuild happens on structural updates, while price-only updates trigger a
 * fast path that recreates the affected performance records.
 * <p>
 * The records calculate their figures lazily. When a bundle is built or
 * refreshed, the figures the API reads are calculated right away (in parallel
 * per snapshot, see {@link #warmUp}), before the bundle is published to
 * readers. Figures nobody reads (e.g. the rate of return of the all-time
 * snapshot) are never calculated, which keeps the cold-cache rebuild as cheap
 * as the indicator subsets of INT-5 did.
 */
public final class SecurityPerformanceSnapshotCacheService
{
    private static final Logger logger = LoggerFactory.getLogger(SecurityPerformanceSnapshotCacheService.class);

    private static final SecurityPerformanceSnapshotCacheService INSTANCE = new SecurityPerformanceSnapshotCacheService();

    private final ConcurrentMap<String, SnapshotCacheEntry> cache = new ConcurrentHashMap<>();

    /**
     * The clock that decides what "today" is. It uses the system default zone,
     * like the rest of the API. Replaceable for tests (INT-404, G-C6).
     */
    private volatile Clock clock = Clock.systemDefaultZone();

    private SecurityPerformanceSnapshotCacheService()
    {
    }

    public static SecurityPerformanceSnapshotCacheService getInstance()
    {
        return INSTANCE;
    }

    /**
     * Replaces the clock that decides what "today" is. For tests only; pass
     * {@code null} to restore the system clock.
     */
    public void setClock(Clock clock)
    {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    /**
     * Returns the latest cached (or lazily recomputed) snapshots for the given
     * portfolio. The caller must provide the already-loaded {@link Client}
     * instance.
     *
     * @param portfolioId
     *            the portfolio identifier
     * @param client
     *            cached {@link Client} instance
     * @return bundle containing daily, YTD and all-time snapshots
     */
    public SecurityPerformanceSnapshotBundle getSnapshots(String portfolioId, Client client)
    {
        Objects.requireNonNull(portfolioId, "portfolioId"); //$NON-NLS-1$
        Objects.requireNonNull(client, "client"); //$NON-NLS-1$

        SnapshotCacheEntry entry = cache.computeIfAbsent(portfolioId, id -> new SnapshotCacheEntry());
        return entry.ensureUpToDate(portfolioId, client, null, LocalDate.now(clock));
    }

    /**
     * Returns the latest cached (or lazily recomputed) snapshots for the given
     * portfolio, ensuring that each security in the provided list has a record
     * in each snapshot. If any security is missing from any snapshot, the
     * snapshots will be rebuilt.
     *
     * @param portfolioId
     *            the portfolio identifier
     * @param client
     *            cached {@link Client} instance
     * @param securities
     *            list of securities that must have records in each snapshot
     * @return bundle containing daily, YTD and all-time snapshots
     */
    public SecurityPerformanceSnapshotBundle getSnapshots(String portfolioId, Client client, List<Security> securities)
    {
        Objects.requireNonNull(portfolioId, "portfolioId"); //$NON-NLS-1$
        Objects.requireNonNull(client, "client"); //$NON-NLS-1$

        SnapshotCacheEntry entry = cache.computeIfAbsent(portfolioId, id -> new SnapshotCacheEntry());
        return entry.ensureUpToDate(portfolioId, client, securities, LocalDate.now(clock));
    }

    /**
     * Marks the cached snapshots for the given portfolio as needing a refresh due
     * to price updates on a subset of securities. The actual recalculation happens
     * lazily on the next {@link #getSnapshots(String, Client)} call.
     *
     * @param portfolioId
     *            portfolio identifier
     * @param securityUuids
     *            collection of security UUIDs whose prices changed (may be empty to
     *            indicate a broad price update)
     */
    public void handlePriceUpdate(String portfolioId, Collection<String> securityUuids)
    {
        if (portfolioId == null)
            return;

        SnapshotCacheEntry entry = cache.get(portfolioId);
        if (entry != null)
        {
            entry.markPricesDirty(securityUuids);
        }
    }

    /**
     * Clears the cached snapshots for the given portfolio. Used when structural
     * changes (transactions, securities, configuration) occur.
     *
     * @param portfolioId
     *            portfolio identifier
     */
    public void handlePortfolioUpdate(String portfolioId)
    {
        if (portfolioId == null)
            return;

        cache.remove(portfolioId);
        logger.debug("Cleared snapshot cache for portfolio {}", portfolioId); //$NON-NLS-1$
    }

    /**
     * Clears all cached snapshot data.
     */
    public void clearAll()
    {
        cache.clear();
        logger.info("Cleared all cached security performance snapshots"); //$NON-NLS-1$
    }

    /**
     * Bundle wrapper containing the snapshots required by controllers.
     */
    public static final class SecurityPerformanceSnapshotBundle
    {
        private final LazySecurityPerformanceSnapshot allTime;
        private final LazySecurityPerformanceSnapshot yearToDate;
        private final LazySecurityPerformanceSnapshot daily;
        private final LocalDate date;
        /** INT-438: security UUID to its own daily interval, only if not the default */
        private final Map<String, Interval> ownDailyIntervals;
        private final Map<Interval, LazySecurityPerformanceSnapshot> ownDailySnapshots;

        private SecurityPerformanceSnapshotBundle(LazySecurityPerformanceSnapshot allTime,
                        LazySecurityPerformanceSnapshot yearToDate, LazySecurityPerformanceSnapshot daily,
                        LocalDate date)
        {
            this(allTime, yearToDate, daily, date, Map.of(), Map.of());
        }

        private SecurityPerformanceSnapshotBundle(LazySecurityPerformanceSnapshot allTime,
                        LazySecurityPerformanceSnapshot yearToDate, LazySecurityPerformanceSnapshot daily,
                        LocalDate date, Map<String, Interval> ownDailyIntervals,
                        Map<Interval, LazySecurityPerformanceSnapshot> ownDailySnapshots)
        {
            this.ownDailyIntervals = ownDailyIntervals;
            this.ownDailySnapshots = ownDailySnapshots;
            this.date = date;
            this.allTime = allTime;
            this.yearToDate = yearToDate;
            this.daily = daily;
        }

        public LazySecurityPerformanceSnapshot allTime()
        {
            return allTime;
        }

        public LazySecurityPerformanceSnapshot yearToDate()
        {
            return yearToDate;
        }

        public LazySecurityPerformanceSnapshot daily()
        {
            return daily;
        }

        /**
         * INT-438: the record of the security's "daily" change. Normally that
         * is the record of {@link #daily()} (yesterday to today). On days
         * without a quote of its own (weekends, holidays) it is the record of
         * the last trading day's move; see
         * {@link SecurityPerformanceSnapshotCacheService#dailyInterval(Security, LocalDate)}.
         */
        public Optional<LazySecurityPerformanceRecord> dailyRecord(Security security)
        {
            Interval own = ownDailyIntervals.get(security.getUUID());
            if (own != null)
            {
                LazySecurityPerformanceSnapshot snapshot = ownDailySnapshots.get(own);
                if (snapshot != null)
                {
                    Optional<LazySecurityPerformanceRecord> record = snapshot.getRecord(security);
                    if (record.isPresent())
                        return record;
                }
            }
            return daily.getRecord(security);
        }

        /** the day "today" was when the bundle was built (G-C6) */
        public LocalDate date()
        {
            return date;
        }
    }

    private static final class SnapshotCacheEntry
    {
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private volatile SecurityPerformanceSnapshotBundle snapshots;
        private final Set<String> dirtySecurityIds = ConcurrentHashMap.newKeySet();

        SecurityPerformanceSnapshotBundle ensureUpToDate(String portfolioId, Client client, List<Security> requiredSecurities,
                        LocalDate today)
        {
            logger.debug("Ensuring up to date security performance snapshots for portfolio {}", portfolioId); //$NON-NLS-1$
            
            // Check if we need to verify security records
            boolean needsSecurityCheck = requiredSecurities != null && !requiredSecurities.isEmpty();

            // The periods end "today". When the date has changed since the
            // bundle was built (e.g. after Jan 1), rebuild. Without blocking:
            // the first request rebuilds, the others that arrive meanwhile
            // are served the previous bundle instead of waiting for the lock.
            SecurityPerformanceSnapshotBundle current = snapshots;
            if (current != null && !today.equals(current.date()))
            {
                if (!lock.writeLock().tryLock())
                    return current;
                try
                {
                    if (snapshots != null && !today.equals(snapshots.date()))
                    {
                        logger.info("Date changed to {}, rebuilding security performance snapshots for portfolio {}", //$NON-NLS-1$
                                        today, portfolioId);
                        snapshots = buildSnapshots(client, today);
                        dirtySecurityIds.clear();
                    }
                }
                finally
                {
                    lock.writeLock().unlock();
                }
            }
            
            // Fast-path: if we already have snapshots and there are no pending price updates, 
            // check if all required securities are present (read-only check).
            if (snapshots != null && dirtySecurityIds.isEmpty())
            {
                if (!needsSecurityCheck || hasAllSecurityRecords(snapshots, requiredSecurities, client))
                {
                    logger.debug("Returning cached security performance snapshots for portfolio {}", portfolioId); //$NON-NLS-1$
                    return snapshots;
                }
                // If securities are missing, fall through to rebuild
                logger.info("Some required securities are missing from snapshots, forcing rebuild for portfolio {}", portfolioId); //$NON-NLS-1$
            }

            // A refresh is required; take the write lock so only one thread rebuilds or refreshes the snapshots.
            lock.writeLock().lock();
            try
            {
                // Double-check after acquiring lock
                if (snapshots != null && dirtySecurityIds.isEmpty())
                {
                    if (!needsSecurityCheck || hasAllSecurityRecords(snapshots, requiredSecurities, client))
                    {
                        logger.debug("Returning cached security performance snapshots for portfolio {}", portfolioId); //$NON-NLS-1$
                        return snapshots;
                    }
                    // Force rebuild by clearing snapshots
                    snapshots = null;
                }

                // If the cache entry is empty, rebuild the snapshots from scratch.
                if (snapshots == null)
                {
                    logger.info("Rebuilding security performance snapshots for portfolio {}", portfolioId); //$NON-NLS-1$
                    snapshots = buildSnapshots(client, today);
                    dirtySecurityIds.clear();
                    
                    // After rebuild, verify all required securities are present
                    if (needsSecurityCheck && !hasAllSecurityRecords(snapshots, requiredSecurities, client))
                    {
                        logger.warn("Some required securities are still missing after rebuild for portfolio {}", portfolioId); //$NON-NLS-1$
                    }
                }
                else if (!dirtySecurityIds.isEmpty())
                {
                    logger.info("Refreshing security performance snapshots for portfolio {}", portfolioId); //$NON-NLS-1$
                    Set<String> affected = Set.copyOf(dirtySecurityIds);
                    snapshots = refreshSnapshots(client, snapshots, affected, today);
                    dirtySecurityIds.clear();
                    
                    // After refresh, verify all required securities are present
                    if (needsSecurityCheck && !hasAllSecurityRecords(snapshots, requiredSecurities, client))
                    {
                        logger.info("Some required securities are missing after refresh, forcing rebuild for portfolio {}", portfolioId); //$NON-NLS-1$
                        snapshots = buildSnapshots(client, today);
                        dirtySecurityIds.clear();
                    }
                }

                return snapshots;
            }
            finally
            {
                lock.writeLock().unlock();
            }
        }

        /**
         * Checks if all required securities have records in each snapshot of the bundle.
         * Only checks securities that have transactions or shares held, as securities
         * without any activity won't have records in snapshots.
         *
         * @param bundle
         *            the snapshot bundle to check
         * @param requiredSecurities
         *            list of securities that must have records
         * @param client
         *            the client instance to check for transactions
         * @return true if all securities with activity have records in all snapshots, false otherwise
         */
        private boolean hasAllSecurityRecords(SecurityPerformanceSnapshotBundle bundle, List<Security> requiredSecurities, Client client)
        {
            if (bundle == null || bundle.allTime() == null || bundle.yearToDate() == null || bundle.daily() == null)
            {
                return false;
            }

            for (Security security : requiredSecurities)
            {
                if (security == null)
                    continue;

                // Skip securities that don't have any transactions - they won't have records
                if (!security.hasTransactions(client))
                {
                    logger.debug("Security {} has no transactions, skipping record check", security.getName()); //$NON-NLS-1$
                    continue;
                }

                boolean hasAllTime = bundle.allTime().getRecord(security).isPresent();
                boolean hasYearToDate = bundle.yearToDate().getRecord(security).isPresent();
                boolean hasDaily = bundle.daily().getRecord(security).isPresent();

                if (!hasAllTime || !hasYearToDate || !hasDaily)
                {
                    logger.debug("Security {} is missing from snapshots - allTime: {}, yearToDate: {}, daily: {}", //$NON-NLS-1$
                        security.getName(), hasAllTime, hasYearToDate, hasDaily);
                    return false;
                }
            }

            return true;
        }

        void markPricesDirty(Collection<String> securityUuids)
        {
            if (securityUuids == null || securityUuids.isEmpty())
                return;

            dirtySecurityIds.addAll(securityUuids);
        }
    }

    /**
     * The "daily" window: (yesterday, today]. Intervals are start-exclusive
     * like upstream's, so this is one day (G-F3). Shared with the cross-check.
     */
    public static Interval dailyInterval(LocalDate today)
    {
        return Interval.of(today.minusDays(1), today);
    }

    /**
     * INT-438: the "daily" window of one security. On a day when the security
     * has no quote of its own (weekend, holiday) it is the last trading day's
     * move: (P, T], where T is the date of its latest quote and P its last
     * history date before T. A Saturday or Sunday stamp counts as the
     * preceding Friday when the security has no weekend history in the last
     * four weeks; if the history has no Friday quote, the stamped quote is
     * Friday's close and ends the window. Securities with weekend prices
     * (crypto) and securities quoted today keep {@link #dailyInterval(LocalDate)}.
     */
    public static Interval dailyInterval(Security security, LocalDate today)
    {
        Interval normal = dailyInterval(today);

        List<SecurityPrice> history = security.getPrices();
        LocalDate latest = history.isEmpty() ? null : history.get(history.size() - 1).getDate();
        if (security.getLatest() != null && security.getLatest().getDate() != null
                        && (latest == null || security.getLatest().getDate().isAfter(latest)))
            latest = security.getLatest().getDate();

        if (latest == null)
            return normal;

        LocalDate tradingDay = latest;
        LocalDate end = latest;

        if (isWeekend(latest))
        {
            LocalDate friday = latest.minusDays(latest.getDayOfWeek() == DayOfWeek.SATURDAY ? 1 : 2);

            // weekend quotes in the last four weeks, other than this weekend's
            LocalDate from = today.minusDays(28);
            for (SecurityPrice price : history)
            {
                LocalDate d = price.getDate();
                if (!d.isBefore(from) && isWeekend(d) && d.isBefore(friday))
                    return normal;
            }

            tradingDay = friday;
            boolean hasFriday = history.stream().anyMatch(p -> p.getDate().equals(friday));
            end = hasFriday ? friday : latest;

            if (!hasFriday)
            {
                // Friday is a holiday: a stamp equal to the last quote before
                // the weekend is that day's close (e.g. Thursday's)
                long stamp = security.getLatest() != null && latest.equals(security.getLatest().getDate())
                                ? security.getLatest().getValue()
                                : history.get(history.size() - 1).getValue();
                SecurityPrice last = null;
                for (SecurityPrice price : history)
                    if (price.getDate().isBefore(latest))
                        last = price;
                if (last != null && last.getValue() == stamp)
                {
                    tradingDay = last.getDate();
                    end = last.getDate();
                }
            }
        }

        // quoted today (or later): the normal day
        if (!tradingDay.isBefore(today))
            return normal;

        // quotes stopped (broken feed, retired security): not today's change.
        // The longest gap with trading is a holiday weekend, about 5 days.
        if (tradingDay.isBefore(today.minusDays(5)))
            return normal;

        LocalDate before = null;
        for (SecurityPrice price : history)
        {
            if (price.getDate().isBefore(tradingDay))
                before = price.getDate();
            else
                break;
        }

        return before == null ? normal : Interval.of(before, end);
    }

    private static boolean isWeekend(LocalDate date)
    {
        return date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

    /** the securities of the client whose daily window is not the normal one */
    private static Map<String, Interval> ownDailyIntervals(Client client, LocalDate today)
    {
        Interval normal = dailyInterval(today);
        Map<String, Interval> result = new java.util.HashMap<>();
        for (Security security : client.getSecurities())
        {
            // watchlist-only and retired securities have no daily record
            if (!security.hasTransactions(client))
                continue;

            Interval interval = dailyInterval(security, today);
            if (!interval.equals(normal))
                result.put(security.getUUID(), interval);
        }
        return result;
    }

    private static SecurityPerformanceSnapshotBundle buildSnapshots(Client client, LocalDate today)
    {
        long startedAt = System.currentTimeMillis();
        try
        {
            ExchangeRateProviderFactory factory = new ExchangeRateProviderFactory(client);
            CurrencyConverter converter = new CurrencyConverterImpl(factory, client.getBaseCurrency());

            Interval allTimeInterval = Interval.of(LocalDate.of(1900, 1, 1), today);

            LocalDate yearStart = LocalDate.of(today.getYear(), 1, 1);
            Interval ytdInterval = Interval.of(yearStart.minusDays(1), today);

            Interval dailyInterval = dailyInterval(today);

            CompletableFuture<LazySecurityPerformanceSnapshot> allTimeFuture = CompletableFuture
                            .supplyAsync(() -> warmUp(LazySecurityPerformanceSnapshot.create(client, converter,
                                            allTimeInterval, false), Kind.ALL_TIME));
            CompletableFuture<LazySecurityPerformanceSnapshot> yearToDateFuture = CompletableFuture
                            .supplyAsync(() -> warmUp(LazySecurityPerformanceSnapshot.create(client, converter,
                                            ytdInterval, false), Kind.YEAR_TO_DATE));
            CompletableFuture<LazySecurityPerformanceSnapshot> dailyFuture = CompletableFuture
                            .supplyAsync(() -> warmUp(LazySecurityPerformanceSnapshot.create(client, converter,
                                            dailyInterval, false), Kind.DAILY));

            Map<String, Interval> own = ownDailyIntervals(client, today);
            Map<Interval, LazySecurityPerformanceSnapshot> ownSnapshots = new java.util.HashMap<>();
            own.values().stream().distinct().forEach(interval -> ownSnapshots.put(interval, warmUp(
                            LazySecurityPerformanceSnapshot.create(client, converter, interval, false), Kind.DAILY)));

            SecurityPerformanceSnapshotBundle bundle = new SecurityPerformanceSnapshotBundle(allTimeFuture.join(),
                            yearToDateFuture.join(), dailyFuture.join(), today, own, ownSnapshots);

            logger.info("Built security performance snapshots for portfolio in {} ms", //$NON-NLS-1$
                            System.currentTimeMillis() - startedAt);

            return bundle;
        }
        catch (Exception ex)
        {
            logger.error("Failed to build security performance snapshots: {}", ex.getMessage(), ex); //$NON-NLS-1$
            return new SecurityPerformanceSnapshotBundle(null, null, null, today);
        }
    }

    private static SecurityPerformanceSnapshotBundle refreshSnapshots(Client client,
                    SecurityPerformanceSnapshotBundle bundle, Set<String> affectedSecurityIds, LocalDate today)
    {
        Set<Security> affected = client.getSecurities().stream()
                        .filter(security -> affectedSecurityIds.contains(security.getUUID()))
                        .collect(Collectors.toSet());

        if (affected.isEmpty())
            return bundle;

        // a failed build has no snapshots to refresh; build them again
        if (bundle.allTime == null || bundle.yearToDate == null || bundle.daily == null)
            return buildSnapshots(client, today);

        // a new quote can move the security's last trading day: rebuild then
        for (Security security : affected)
        {
            if (!security.hasTransactions(client))
                continue;

            Interval expected = dailyInterval(security, today);
            Interval current = bundle.ownDailyIntervals.getOrDefault(security.getUUID(), dailyInterval(today));
            if (!expected.equals(current))
                return buildSnapshots(client, today);
        }

        affected.forEach(security -> logger.info("Refreshing security performance snapshots for security {}", //$NON-NLS-1$
                        security.getName()));

        // the records are immutable once published: recreate the records of
        // the affected securities with re-priced valuations at the end and
        // publish a new bundle
        return new SecurityPerformanceSnapshotBundle(
                        warmUp(bundle.allTime.withRecreatedRecords(affected, item -> reprice(item)), Kind.ALL_TIME,
                                        affected),
                        warmUp(bundle.yearToDate.withRecreatedRecords(affected, item -> reprice(item)),
                                        Kind.YEAR_TO_DATE, affected),
                        warmUp(bundle.daily.withRecreatedRecords(affected, item -> reprice(item)), Kind.DAILY,
                                        affected),
                        bundle.date, bundle.ownDailyIntervals,
                        bundle.ownDailySnapshots.entrySet().stream()
                                        .collect(Collectors.toMap(Map.Entry::getKey,
                                                        e -> warmUp(e.getValue().withRecreatedRecords(affected,
                                                                        item -> reprice(item)), Kind.DAILY,
                                                                        affected))));
    }

    /**
     * Re-prices a valuation at the end of the period with the latest price of
     * the security at that date. All other line items are kept as they are.
     */
    private static CalculationLineItem reprice(CalculationLineItem item)
    {
        if (!(item instanceof CalculationLineItem.ValuationAtEnd valuation))
            return item;

        if (!(valuation.getOwner() instanceof Portfolio portfolio))
            return item;

        Optional<SecurityPosition> positionOpt = valuation.getSecurityPosition();
        if (positionOpt.isEmpty())
            return item;

        SecurityPosition position = positionOpt.get();
        LocalDateTime timestamp = valuation.getDateTime();
        SecurityPrice priceAtDate = position.getSecurity().getSecurityPrice(timestamp.toLocalDate());
        if (priceAtDate == null)
            return item;

        return CalculationLineItem.atEnd(portfolio, position.withPrice(priceAtDate), timestamp);
    }

    /** which snapshot of the bundle; decides the figures the API reads */
    private enum Kind
    {
        ALL_TIME, YEAR_TO_DATE, DAILY
    }

    private static LazySecurityPerformanceSnapshot warmUp(LazySecurityPerformanceSnapshot snapshot, Kind kind)
    {
        return warmUp(snapshot, kind, null);
    }

    /**
     * Calculates the figures that {@code SecurityController} reads, so that
     * readers of a published bundle only read cached values. Mirrors the
     * indicator subsets the eager snapshots used to calculate (INT-5):
     * all-time = costs and dividends, year-to-date = costs, daily = costs and
     * rate of return.
     *
     * @param securities
     *            if not null, only the records of these securities
     */
    private static LazySecurityPerformanceSnapshot warmUp(LazySecurityPerformanceSnapshot snapshot, Kind kind,
                    Set<Security> securities)
    {
        for (LazySecurityPerformanceRecord r : snapshot.getRecords())
        {
            if (securities != null && !securities.contains(r.getSecurity()))
                continue;

            r.getSharesHeld();
            r.getMarketValue();
            r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED);
            r.getCapitalGainsOnHoldings(CostMethod.FIFO);

            if (kind == Kind.ALL_TIME)
                r.getSumOfDividends();
            if (kind == Kind.DAILY)
                r.getTrueTimeWeightedRateOfReturn();
        }
        return snapshot;
    }
}
