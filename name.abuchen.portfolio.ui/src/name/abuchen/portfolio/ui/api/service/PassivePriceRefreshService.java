package name.abuchen.portfolio.ui.api.service;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.ui.jobs.priceupdate.UpdatePricesJob;
import name.abuchen.portfolio.ui.jobs.priceupdate.UpdatePricesJob.Target;

/**
 * Read-only price refresh for the passive canary (PP_BACKGROUND_JOBS=off with
 * PP_PRICE_REFRESH=on, set only on pp-api-canary).
 * <p>
 * Stable keeps its latest and previous-close prices in memory (Redis price
 * events every moment, the scheduled LATEST/HISTORIC update) and writes the
 * file only after the HISTORIC update, so a copy of the file lags stable. This
 * service asks the same quote feeds as stable for the LATEST and HISTORIC
 * prices of every loaded portfolio and keeps them <b>in memory only</b>: it
 * never calls {@code saveFile}, never sets {@code lastPriceUpdateTime} and
 * never touches exchange rates (the passive ECB refresh does that). Nothing is
 * written to the canary's own file copy either, and stable is not involved at
 * all.
 */
public class PassivePriceRefreshService
{
    private static final Logger logger = LoggerFactory.getLogger(PassivePriceRefreshService.class);

    static final long TICK_SECONDS = 60;
    static final long LATEST_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(5);
    static final long HISTORIC_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(30);

    /** Same filter as the scheduled update: active securities, no option contracts. */
    static final Predicate<Security> ONLY_ACTIVE = s -> !s.isRetired() && (s.getTickerSymbol() == null
                    || !s.getTickerSymbol().replaceAll("\\s+", "").matches(".*\\d{6}[CP]\\d{8}")); //$NON-NLS-1$ //$NON-NLS-2$

    private final PortfolioFileService portfolioFileService;
    private final ScheduledExecutorService scheduler;
    private final Map<String, long[]> lastRun = new HashMap<>(); // id -> {latest, historic}

    public PassivePriceRefreshService(PortfolioFileService portfolioFileService)
    {
        this.portfolioFileService = portfolioFileService;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "pp-passive-price-refresh"); //$NON-NLS-1$
            t.setDaemon(true);
            return t;
        });
    }

    public void start()
    {
        logger.info("PASSIVE MODE: refreshing latest and historic prices in memory only (no save)"); //$NON-NLS-1$
        // a portfolio is loaded on first request, so check every minute: a
        // newly loaded portfolio is refreshed (LATEST + HISTORIC) at once
        scheduler.scheduleWithFixedDelay(this::tick, 0, TICK_SECONDS, TimeUnit.SECONDS);
    }

    public void stop()
    {
        scheduler.shutdownNow();
    }

    /**
     * What is due for a portfolio at {@code now}: everything the first time,
     * then LATEST every 5 minutes and HISTORIC (with LATEST) every 30 minutes.
     */
    static Set<Target> dueTargets(long[] last, long now)
    {
        if (last == null)
            return EnumSet.of(Target.LATEST, Target.HISTORIC);
        if (now - last[1] >= HISTORIC_INTERVAL_MILLIS)
            return EnumSet.of(Target.LATEST, Target.HISTORIC);
        if (now - last[0] >= LATEST_INTERVAL_MILLIS)
            return EnumSet.of(Target.LATEST);
        return EnumSet.noneOf(Target.class);
    }

    /** Changes when any latest price or price history of the client changes. */
    static int priceFingerprint(Client client)
    {
        int h = 1;
        for (Security s : client.getSecurities())
        {
            h = 31 * h + java.util.Objects.hashCode(s.getLatest());
            h = 31 * h + s.getPrices().size();
            h = 31 * h + java.util.Objects.hashCode(s.getPrices().isEmpty() ? null
                            : s.getPrices().get(s.getPrices().size() - 1));
        }
        return h;
    }

    private void tick()
    {
        try
        {
            long now = System.currentTimeMillis();
            Set<String> ids = portfolioFileService.getCachedPortfolioIds();
            lastRun.keySet().retainAll(ids);
            for (String id : ids)
            {
                Set<Target> due = dueTargets(lastRun.get(id), now);
                if (due.isEmpty())
                    continue;

                Client client = portfolioFileService.getPortfolio(id);
                if (client == null)
                    continue;

                long[] last = lastRun.computeIfAbsent(id, k -> new long[] { now, now });
                last[0] = now;
                if (due.contains(Target.HISTORIC))
                    last[1] = now;

                int before = priceFingerprint(client);
                UpdatePricesJob job = new UpdatePricesJob(client, ONLY_ACTIVE, due);
                job.schedule();
                job.join();
                if (priceFingerprint(client) != before)
                    // the daily snapshot (dailyPriceChange) is cached: drop it
                    // so the next request is built from the refreshed prices
                    SecurityPerformanceSnapshotCacheService.getInstance().handlePortfolioUpdate(id);
                logger.info("Passive price refresh {} for portfolio {} done (not saved)", due, id); //$NON-NLS-1$
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
        catch (Exception e)
        {
            logger.error("Passive price refresh failed: {}", e.getMessage(), e); //$NON-NLS-1$
        }
    }
}
