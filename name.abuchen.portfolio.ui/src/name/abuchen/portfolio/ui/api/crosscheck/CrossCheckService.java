package name.abuchen.portfolio.ui.api.crosscheck;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import javax.ws.rs.core.Response;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Dashboard;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Transaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.model.Taxonomy;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.AccountSnapshot;
import name.abuchen.portfolio.snapshot.AssetCategory;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot.CategoryType;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.PerformanceIndex;
import name.abuchen.portfolio.snapshot.PortfolioSnapshot;
import name.abuchen.portfolio.snapshot.ReportingPeriod;
import name.abuchen.portfolio.snapshot.security.CapitalGainsRecord;
import name.abuchen.portfolio.snapshot.security.DailyCapitalGainsCalculation;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceRecord;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceSnapshot;
import name.abuchen.portfolio.ui.api.controller.AccountsController;
import name.abuchen.portfolio.ui.api.controller.EarningController;
import name.abuchen.portfolio.ui.api.controller.OptionsController;
import name.abuchen.portfolio.ui.api.controller.PortfolioController;
import name.abuchen.portfolio.ui.api.controller.SecurityAccountsController;
import name.abuchen.portfolio.ui.api.controller.SecurityController;
import name.abuchen.portfolio.ui.api.controller.TaxonomiesController;
import name.abuchen.portfolio.ui.api.crosscheck.RowCollector.Key;
import name.abuchen.portfolio.ui.api.dto.AccountDto;
import name.abuchen.portfolio.ui.api.dto.EarningsTransactionDto;
import name.abuchen.portfolio.ui.api.dto.OptionTransactionDto;
import name.abuchen.portfolio.ui.api.dto.PerformanceCalculationDto;
import name.abuchen.portfolio.ui.api.dto.PerformanceCalculationDto.MoneyValueDto;
import name.abuchen.portfolio.ui.api.dto.PortfolioDto;
import name.abuchen.portfolio.ui.api.dto.SecurityDto;
import name.abuchen.portfolio.ui.api.service.SecurityPerformanceSnapshotCacheService;
import name.abuchen.portfolio.ui.api.service.SecurityPerformanceSnapshotCacheService.SecurityPerformanceSnapshotBundle;
import name.abuchen.portfolio.ui.api.service.WidgetDataService;
import name.abuchen.portfolio.ui.util.UI;
import name.abuchen.portfolio.ui.views.dataseries.DataSeries;
import name.abuchen.portfolio.ui.views.dataseries.DataSeries.ClientDataSeries;
import name.abuchen.portfolio.ui.views.dataseries.DataSeriesCache;
import name.abuchen.portfolio.ui.views.dataseries.DataSeriesSet;
import name.abuchen.portfolio.ui.views.dataseries.DerivedDataSeries;
import name.abuchen.portfolio.ui.views.taxonomy.DonutChartBuilder;
import name.abuchen.portfolio.ui.views.taxonomy.TaxonomyModel;
import name.abuchen.portfolio.ui.views.taxonomy.TaxonomyNode;
import name.abuchen.portfolio.util.ArraysUtil;
import name.abuchen.portfolio.util.Interval;

/**
 * Cross-check (EP-11 R11, canary only): computes each number twice in one
 * request, once via the fork's own path (what the fork's controllers,
 * services, DailyCapitalGainsCalculation and *WidgetData serve) and once via
 * upstream's engine (LazySecurityPerformanceSnapshot, CapitalGainsCalculation,
 * CostCalculation, ClientPerformanceSnapshot, PerformanceIndex, TaxonomyModel,
 * GroupByTaxonomy), and returns both with the difference.
 * <p>
 * Read-only: it never writes to the client and only reads the API's snapshot
 * cache. It runs on the calling thread without global locks; the widget area
 * goes through the fork's widget service, which hops to the UI thread per
 * widget like every widget request. The work is capped (periods, daily
 * samples, widgets) and stops at the deadline; what was not checked is
 * listed in {@code skipped}.
 * <p>
 * Note: "upstream's engine" is the core of {@code upstream-sync}, which
 * carries the fork's core patches (short-selling gains, the FOREX split in
 * ClientPerformanceSnapshot). The cross-check therefore sums the lazy records
 * itself where the fork patched ClientPerformanceSnapshot.
 */
public final class CrossCheckService
{
    private static final Logger logger = LoggerFactory.getLogger(CrossCheckService.class);

    public static final String AREA_SECURITIES = "securities";
    public static final String AREA_PERFORMANCE = "performance";
    public static final String AREA_DAILY = "daily";
    public static final String AREA_WIDGETS = "widgets";
    public static final String AREA_OPTIONS = "options";
    public static final String AREA_EARNINGS = "earnings";
    public static final String AREA_ACCOUNTS = "accounts";
    public static final String AREA_TAXONOMIES = "taxonomies";
    /**
     * INT-434: stable's daily-accumulated unrealized (main's rule) against
     * the canary's range value, split by cause
     */
    public static final String AREA_DAILY_VS_RANGE = "dailyVsRange";
    /** per-security realized gains of each compared period (INT-421 (e)) */
    public static final String AREA_REALIZED = "realized";
    /**
     * Breakdown rows of portfolio-level mismatches (INT-421 (b), (c)): not an
     * area of its own (it can't be selected), not counted in the summary's
     * statuses.
     */
    public static final String AREA_DIAGNOSTICS = "diagnostics";

    public static final List<String> AREAS = List.of(AREA_SECURITIES, AREA_PERFORMANCE, AREA_REALIZED, AREA_DAILY,
                    AREA_WIDGETS, AREA_OPTIONS, AREA_EARNINGS, AREA_ACCOUNTS, AREA_TAXONOMIES, AREA_DAILY_VS_RANGE);

    /** at most this many breakdown rows per portfolio-level mismatch */
    static final int MAX_BREAKDOWN_ROWS = 25;

    public static final int DEFAULT_DAILY_SAMPLES = 120;
    public static final int MAX_DAILY_SAMPLES = 400;
    public static final int MAX_WIDGETS = 200;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(180);

    /** the all-time interval of the API snapshot cache */
    private static final LocalDate ALL_TIME_START = LocalDate.of(1900, 1, 1);

    /**
     * @param periods
     *            comma-separated period codes, see {@link CrossCheckPeriod}
     * @param areas
     *            the areas to check (null or empty: all)
     * @param dailySamples
     *            number of sampled days of the daily area
     * @param widgetPeriodCode
     *            reporting period of widgets that have none configured
     */
    public record Options(String periods, Set<String> areas, int dailySamples, Duration timeout,
                    String widgetPeriodCode)
    {
        public static Options defaults()
        {
            return new Options(null, null, DEFAULT_DAILY_SAMPLES, DEFAULT_TIMEOUT, null);
        }
    }

    private static final class Context
    {
        final String portfolioId;
        final Client client;
        final ExchangeRateProviderFactory factory;
        final CurrencyConverter converter;
        final LocalDate today;
        final long deadline;
        final RowCollector rows = new RowCollector();
        final List<String> skipped = new ArrayList<>();
        /** the FIFO gains per security of each period, shared by performance and realized */
        final Map<String, PeriodGains> periodGains = new HashMap<>();
        /** INT-438: upstream's daily snapshots per non-default window, built once per window */
        final Map<Interval, OwnDay> ownDays = new HashMap<>();
        boolean timedOut;

        Context(String portfolioId, Client client, LocalDate today, Duration timeout)
        {
            this(portfolioId, client, today, timeout, null);
        }

        /** with the given converter (tests: fixed exchange rates) */
        Context(String portfolioId, Client client, LocalDate today, Duration timeout, CurrencyConverter converter)
        {
            this.portfolioId = portfolioId;
            this.client = client;
            this.factory = new ExchangeRateProviderFactory(client);
            this.converter = converter != null ? converter
                            : new CurrencyConverterImpl(factory, client.getBaseCurrency());
            this.today = today;
            this.deadline = System.nanoTime() + timeout.toNanos();
        }

        /** true once the deadline passed (without recording anything) */
        boolean pastDeadline()
        {
            return System.nanoTime() > deadline;
        }

        /** true (and records what was skipped) once the deadline passed */
        boolean expired(String what)
        {
            if (System.nanoTime() > deadline)
            {
                timedOut = true;
                skipped.add(what);
                return true;
            }
            return false;
        }

        String base()
        {
            return client.getBaseCurrency();
        }
    }

    /**
     * Runs the cross-check.
     *
     * @throws IllegalArgumentException
     *             for invalid options (periods, areas)
     */
    public Map<String, Object> run(String portfolioId, Client client, Options options)
    {
        long startedAt = System.currentTimeMillis();
        LocalDateTime snapshotAt = LocalDateTime.now();
        LocalDate today = snapshotAt.toLocalDate();

        List<CrossCheckPeriod> periods = CrossCheckPeriod.parse(options.periods(), client, today);
        Set<String> areas = resolveAreas(options.areas());
        int dailySamples = Math.max(1, Math.min(MAX_DAILY_SAMPLES,
                        options.dailySamples() > 0 ? options.dailySamples() : DEFAULT_DAILY_SAMPLES));
        Duration timeout = options.timeout() == null || options.timeout().isNegative() || options.timeout().isZero()
                        ? DEFAULT_TIMEOUT
                        : options.timeout().compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : options.timeout();
        String widgetPeriodCode = options.widgetPeriodCode() != null && !options.widgetPeriodCode().isBlank()
                        ? options.widgetPeriodCode()
                        : new ReportingPeriod.LastX(1, 0).getCode();

        Context ctx = new Context(portfolioId, client, today, timeout);

        runArea(ctx, areas, AREA_SECURITIES, () -> securities(ctx));
        runArea(ctx, areas, AREA_PERFORMANCE, () -> performance(ctx, periods));
        runArea(ctx, areas, AREA_REALIZED, () -> realized(ctx, periods));
        runArea(ctx, areas, AREA_DAILY, () -> daily(ctx, dailySamples));
        runArea(ctx, areas, AREA_WIDGETS, () -> widgets(ctx, widgetPeriodCode));
        runArea(ctx, areas, AREA_OPTIONS, () -> options(ctx, periods));
        runArea(ctx, areas, AREA_EARNINGS, () -> earnings(ctx, periods));
        runArea(ctx, areas, AREA_ACCOUNTS, () -> accounts(ctx, periods));
        runArea(ctx, areas, AREA_TAXONOMIES, () -> taxonomies(ctx));
        runArea(ctx, areas, AREA_DAILY_VS_RANGE, () -> {
            dailyVsRange(ctx, dailyVsRangeWindow(ctx.today), 13);
            // YTD (INT-437): the same causes for realized, unrealized and total
            Interval ytd = dailyVsRangeYtdWindow(ctx.today);
            dailyVsRange(ctx, ytd, dailyVsRangeYtdSamples(ytd, 13), "YTD ",
                            List.of(SERIES_REALIZED, SERIES_UNREALIZED, SERIES_TOTAL));
        });

        List<CrossCheckRow> rows = ctx.rows.getRows();

        // the diagnostics rows explain other rows' mismatches; they are not
        // counted again
        List<CrossCheckRow> checked = rows.stream().filter(r -> !AREA_DIAGNOSTICS.equals(r.getArea())).toList();
        Map<String, Long> summary = new LinkedHashMap<>();
        for (String status : List.of(CrossCheckRow.MATCH, CrossCheckRow.EXPECTED, CrossCheckRow.MISMATCH,
                        CrossCheckRow.NO_UPSTREAM_EQUIVALENT, CrossCheckRow.ERROR))
            summary.put(status, checked.stream().filter(r -> status.equals(r.getStatus())).count());
        summary.put("total", (long) checked.size());
        summary.put(AREA_DIAGNOSTICS, (long) (rows.size() - checked.size()));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("portfolioId", portfolioId);
        response.put("baseCurrency", client.getBaseCurrency());
        response.put("snapshotAt", snapshotAt.toString());
        response.put("periods", periods.stream().map(p -> Map.of("code", p.code(), "start",
                        p.interval().getStart().toString(), "end", p.interval().getEnd().toString()))
                        .collect(Collectors.toList()));
        response.put("areas", areas);
        response.put("durationMs", System.currentTimeMillis() - startedAt);
        response.put("timedOut", ctx.timedOut);
        response.put("skipped", ctx.skipped);
        response.put("tolerance", "|fork - upstream| <= 1e-6 * max(|fork|, |upstream|) + rounding unit "
                        + "(0.01 for exact money, 1 per fork DTO money field served in whole units, 0 for ratios and shares)");
        response.put("expectedDeviations", Arrays.stream(ExpectedDeviation.values())
                        .map(d -> Map.of("id", d.name(), "reason", d.getReason())).collect(Collectors.toList()));
        response.put("summary", summary);
        response.put("rows", rows);
        return response;
    }

    private static Set<String> resolveAreas(Set<String> requested)
    {
        if (requested == null || requested.isEmpty())
            return new LinkedHashSet<>(AREAS);

        Set<String> answer = new LinkedHashSet<>();
        for (String area : requested)
        {
            // case-insensitive: the ids are camel case since 'dailyVsRange'
            String a = AREAS.stream().filter(known -> known.equalsIgnoreCase(area.trim())).findFirst()
                            .orElseThrow(() -> new IllegalArgumentException(
                                            "Unknown area: " + area + " (known: " + AREAS + ")"));
            answer.add(a);
        }
        return answer;
    }

    /** the areas that keep one price moment per period or widget themselves */
    private static final Set<String> AREAS_WITH_UNITS = Set.of(AREA_PERFORMANCE, AREA_REALIZED, AREA_WIDGETS);

    private static void runArea(Context ctx, Set<String> areas, String area, Runnable task)
    {
        if (!areas.contains(area))
            return;
        if (ctx.expired(area))
            return;
        try
        {
            if (AREAS_WITH_UNITS.contains(area))
                task.run();
            else
                // the two long areas are run at most twice
                atOnePriceMoment(ctx, area, task,
                                AREA_SECURITIES.equals(area) || AREA_DAILY.equals(area) ? 2 : PRICE_MOMENT_ATTEMPTS);
        }
        catch (RuntimeException e)
        {
            logger.warn("Cross-check area {} failed: {}", area, e.getMessage(), e);
            ctx.rows.error(new Key(area, null, null, "area", null), "area failed: " + e);
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static double amount(Money money)
    {
        return money.getAmount() / Values.Amount.divider();
    }

    private static Double amountOrNull(Money money)
    {
        return money == null ? null : amount(money);
    }

    private static Double toDouble(Number n)
    {
        return n == null ? null : n.doubleValue();
    }

    private static Double raw(MoneyValueDto dto)
    {
        return dto == null ? null : dto.getRawValue();
    }

    private static double sum(Double... values)
    {
        double s = 0;
        for (Double v : values)
            s += v != null ? v : 0;
        return s;
    }

    /** sum of the elements 1..n-1: element 0 is the valuation day before the period */
    private static long sumFromSecond(long[] values)
    {
        if (values == null)
            return 0;
        long s = 0;
        for (int i = 1; i < values.length; i++)
            s += values[i];
        return s;
    }

    private static Object entity(Response response, String what)
    {
        if (response.getStatus() != 200)
            throw new IllegalStateException(what + " returned HTTP " + response.getStatus() + ": "
                            + response.getEntity());
        return response.getEntity();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapEntity(Response response, String what)
    {
        return (Map<String, Object>) entity(response, what);
    }

    /** the parts of a gains row; amounts are [realized, realized forex, unrealized, unrealized forex] */
    enum Part
    {
        REALIZED, UNREALIZED, TOTAL, FOREX, REALIZED_FOREX, UNREALIZED_FOREX, UNREALIZED_WITHOUT_FOREX;

        long of(long[] a)
        {
            return switch (this)
            {
                case REALIZED -> a[0];
                case UNREALIZED -> a[2];
                case TOTAL -> a[0] + a[2];
                case FOREX -> a[1] + a[3];
                case REALIZED_FOREX -> a[1];
                case UNREALIZED_FOREX -> a[3];
                case UNREALIZED_WITHOUT_FOREX -> a[2] - a[3];
            };
        }
    }

    /**
     * Gains per security, as amounts [realized, realized forex, unrealized,
     * unrealized forex] in the term currency.
     */
    record Gains(Map<Security, long[]> bySecurity)
    {
        static final Gains EMPTY = new Gains(Map.of());

        /** the lazy records of upstream's engine for one cost method */
        static Gains of(LazySecurityPerformanceSnapshot snapshot, CostMethod method)
        {
            Map<Security, long[]> map = new HashMap<>();
            for (LazySecurityPerformanceRecord rec : snapshot.getRecords())
            {
                CapitalGainsRecord realized = rec.getRealizedCapitalGains(method);
                CapitalGainsRecord unrealized = rec.getUnrealizedCapitalGains(method);
                map.put(rec.getSecurity(), new long[] { realized.getCapitalGains().getAmount(),
                                realized.getForexCaptialGains().getAmount(), unrealized.getCapitalGains().getAmount(),
                                unrealized.getForexCaptialGains().getAmount() });
            }
            return new Gains(map);
        }

        /** the per-security positions of a ClientPerformanceSnapshot (the fork's /performanceCalculation) */
        static Gains of(ClientPerformanceSnapshot cps)
        {
            Map<Security, long[]> map = new HashMap<>();
            for (var p : cps.getCategoryByType(CategoryType.REALIZED_CAPITAL_GAINS).getPositions())
                if (p.getSecurity() != null)
                {
                    long[] a = map.computeIfAbsent(p.getSecurity(), x -> new long[4]);
                    a[0] += p.getValue().getAmount();
                    a[1] += p.getForexGain() != null ? p.getForexGain().getAmount() : 0;
                }
            for (var p : cps.getCategoryByType(CategoryType.CAPITAL_GAINS).getPositions())
                if (p.getSecurity() != null)
                    map.computeIfAbsent(p.getSecurity(), x -> new long[4])[2] += p.getValue().getAmount();
            for (var p : cps.getCategoryByType(CategoryType.FOREX_CAPITAL_GAINS).getPositions())
                if (p.getSecurity() != null)
                {
                    long[] a = map.computeIfAbsent(p.getSecurity(), x -> new long[4]);
                    a[2] += p.getValue().getAmount();
                    a[3] += p.getValue().getAmount();
                }
            return new Gains(map);
        }

        /** the per-security totals of a DailyCapitalGainsCalculation (all days, or one tracked day) */
        static Gains of(DailyCapitalGainsCalculation calc, Iterable<Security> securities, LocalDate day)
        {
            Map<Security, long[]> map = new HashMap<>();
            for (Security security : securities)
            {
                var t = day == null ? calc.getTotals(security) : calc.getTotals(security, day);
                long[] a = { t.realized().getAmount(), t.realizedForex().getAmount(), t.unrealized().getAmount(),
                                t.unrealizedForex().getAmount() };
                if (a[0] != 0 || a[1] != 0 || a[2] != 0 || a[3] != 0)
                    map.put(security, a);
            }
            return new Gains(map);
        }

        Gains minus(Gains other)
        {
            Map<Security, long[]> map = new HashMap<>();
            bySecurity.forEach((s, a) -> map.put(s, a.clone()));
            other.bySecurity.forEach((s, a) -> {
                long[] m = map.computeIfAbsent(s, x -> new long[4]);
                for (int i = 0; i < 4; i++)
                    m[i] -= a[i];
            });
            return new Gains(map);
        }

        long sum(Part part)
        {
            return bySecurity.values().stream().mapToLong(part::of).sum();
        }

        double amount(Part part)
        {
            return sum(part) / Values.Amount.divider();
        }

        double amount(Part part, Security security)
        {
            long[] a = bySecurity.get(security);
            return a == null ? 0 : part.of(a) / Values.Amount.divider();
        }

        double realizedAmount()
        {
            return amount(Part.REALIZED);
        }

        double unrealizedAmount()
        {
            return amount(Part.UNREALIZED);
        }

        double totalAmount()
        {
            return amount(Part.TOTAL);
        }

        double forexAmount()
        {
            return amount(Part.FOREX);
        }
    }

    /** a documented deviation that may explain a portfolio-wide row, for the securities it applies to */
    record Candidate(ExpectedDeviation deviation, Set<Security> affected, boolean precondition)
    {
    }

    /**
     * A portfolio-wide difference is a documented deviation only if the
     * deviation's own precondition holds and the rest of the portfolio, without
     * the securities the deviation applies to, matches on both paths (so a
     * difference in an unrelated security stays a mismatch).
     */
    static ExpectedDeviation scoped(double fork, double upstream, double unit, Part part, Gains forkParts,
                    Gains upstreamParts, Candidate... candidates)
    {
        for (Candidate c : candidates)
        {
            if (c == null || !c.precondition() || c.affected().isEmpty())
                continue;
            double f = fork;
            double u = upstream;
            for (Security s : c.affected())
            {
                f -= forkParts.amount(part, s);
                u -= upstreamParts.amount(part, s);
            }
            if (RowCollector.matches(f, u, unit))
                return c.deviation();
        }
        return null;
    }

    private static Set<Security> securitiesWith(Map<Security, ShortActivity> shorts,
                    java.util.function.Predicate<ShortActivity> predicate)
    {
        return shorts.entrySet().stream().filter(e -> predicate.test(e.getValue())).map(Map.Entry::getKey)
                        .collect(Collectors.toSet());
    }

    // ------------------------------------------------------------------
    // one price moment (INT-421 (b), (c))
    // ------------------------------------------------------------------

    /** a comparison is run at most this often while prices change under it */
    static final int PRICE_MOMENT_ATTEMPTS = 3;

    /** the latest and the last historical price of a security, as text */
    static String priceState(Security security)
    {
        var latest = security.getLatest();
        var prices = security.getPrices();
        var last = prices.isEmpty() ? null : prices.get(prices.size() - 1);
        return (latest != null ? latest.getDate() + "@" + latest.getValue() : "-") + "|" + prices.size() + "|"
                        + (last != null ? last.getDate() + "@" + last.getValue() : "-");
    }

    static Map<Security, String> priceStates(Client client)
    {
        Map<Security, String> answer = new HashMap<>();
        for (Security security : client.getSecurities())
            answer.put(security, priceState(security));
        return answer;
    }

    static Set<Security> changedPrices(Map<Security, String> before, Map<Security, String> after)
    {
        Set<Security> changed = new LinkedHashSet<>();
        after.forEach((s, state) -> {
            if (!state.equals(before.get(s)))
                changed.add(s);
        });
        before.keySet().stream().filter(s -> !after.containsKey(s)).forEach(changed::add);
        return changed;
    }

    /** for tests: runs the work at one price moment on a fresh context and returns its rows */
    static List<CrossCheckRow> atOnePriceMoment(Client client, String unit,
                    java.util.function.Consumer<RowCollector> work)
    {
        Context ctx = new Context("price-moment", client, LocalDate.now(), DEFAULT_TIMEOUT);
        atOnePriceMoment(ctx, unit, () -> work.accept(ctx.rows));
        return ctx.rows.getRows();
    }

    /**
     * Runs one comparison (a period, a widget, an area) so that the fork and
     * the upstream values come from the same prices. The canary's
     * RedisPriceUpdateListener can apply live prices to the open client
     * (PP_BACKGROUND_JOBS=off does not stop it), so a price that changes
     * between the upstream and the fork calculation of the same comparison
     * shows up as a difference in the unrealized gains and the holding values
     * only (the realized gains don't depend on today's price). If any price
     * changed while the comparison ran, its rows are dropped and it is run
     * again; after {@value #PRICE_MOMENT_ATTEMPTS} attempts (or at the
     * deadline) the rows stay, their mismatches name the securities whose
     * price changed, and a diagnostics row records it.
     */
    static void atOnePriceMoment(Context ctx, String unit, Runnable work)
    {
        atOnePriceMoment(ctx, unit, work, PRICE_MOMENT_ATTEMPTS);
    }

    static void atOnePriceMoment(Context ctx, String unit, Runnable work, int maxAttempts)
    {
        for (int attempt = 1;; attempt++)
        {
            int mark = ctx.rows.size();
            int skipped = ctx.skipped.size();
            Map<Security, String> before = priceStates(ctx.client);

            work.run();

            Set<Security> changed = changedPrices(before, priceStates(ctx.client));
            if (changed.isEmpty())
            {
                if (attempt > 1)
                    ctx.rows.bothAbsent(new Key(AREA_DIAGNOSTICS, null, "portfolio", "price moment", unit),
                                    "run " + attempt + " times: prices changed during the earlier runs (live "
                                                    + "price updates); the rows are from one price moment");
                return;
            }

            String names = changed.stream().limit(10).map(Security::getName).collect(Collectors.joining(", "))
                            + (changed.size() > 10 ? " and " + (changed.size() - 10) + " more" : "");
            if (attempt < maxAttempts && !ctx.pastDeadline())
            {
                ctx.rows.rollbackTo(mark);
                while (ctx.skipped.size() > skipped)
                    ctx.skipped.remove(ctx.skipped.size() - 1);
                continue;
            }

            String note = "the price of " + names + " changed during this comparison (live price updates): fork "
                            + "and upstream may be from different price moments";
            ctx.rows.annotateMismatchesFrom(mark, note);
            ctx.rows.noUpstreamEquivalent(new Key(AREA_DIAGNOSTICS, null, "portfolio", "price moment", unit),
                            (double) changed.size(), note + " (" + attempt + " attempts)");
            return;
        }
    }

    // ------------------------------------------------------------------
    // diagnostics (INT-421)
    // ------------------------------------------------------------------

    /** the FIFO gains per security of one period on the paths the performance area compares */
    record PeriodGains(Gains performanceCalculation, Gains dailySeries, Gains upstream,
                    Map<Security, String> priceStates)
    {
    }

    /** options contracts as SecurityController recognises them (6 digits + C/P + 8 digits) */
    static boolean isOptionsContract(Security security)
    {
        String ticker = security.getTickerSymbol();
        return ticker != null && ticker.replaceAll("\\s+", "").matches(".*\\d{6}[CP]\\d{8}");
    }

    /** the security's name, marked if SecurityController does not serve it */
    static String label(Security security)
    {
        String name = security.getName();
        if (isOptionsContract(security))
            return name + " [option]";
        if (security.isRetired())
            return name + " [retired]";
        return name;
    }

    /**
     * For a portfolio-level mismatch: one diagnostics row per security whose
     * contribution differs (largest difference first), then a row that
     * compares the sum of these differences with the portfolio-level
     * difference (a remainder is not per security, e.g. a portfolio total
     * that is not the sum of its securities), and a row with the fork value
     * calculated again from scratch ({@code fresh}, without any cache): if
     * the served value differs from it, the difference is staleness, not
     * calculation.
     *
     * @param fresh
     *            the fork value calculated again without a cache, or null if
     *            the served value is itself calculated from scratch
     */
    static void breakdown(RowCollector rows, CrossCheckRow row, Part part, Gains fork, Gains upstream, String forkLabel,
                    String upstreamLabel, Double fresh)
    {
        if (row == null || !CrossCheckRow.MISMATCH.equals(row.getStatus()))
            return;

        String parent = row.getArea() + " / " + row.getItemName() + " / " + row.getField();
        Set<Security> securities = new LinkedHashSet<>(fork.bySecurity().keySet());
        securities.addAll(upstream.bySecurity().keySet());

        record Item(Security security, double fork, double upstream)
        {
            double delta()
            {
                return fork - upstream;
            }
        }

        List<Item> differing = securities.stream()
                        .map(s -> new Item(s, fork.amount(part, s), upstream.amount(part, s)))
                        .filter(i -> !RowCollector.matches(i.fork(), i.upstream(), RowCollector.NONE))
                        .sorted((a, b) -> Double.compare(Math.abs(b.delta()), Math.abs(a.delta()))).toList();

        String note = "breakdown of " + parent + " (portfolio delta " + row.getDelta() + "); fork: " + forkLabel
                        + "; upstream: " + upstreamLabel;
        for (int i = 0; i < differing.size() && i < MAX_BREAKDOWN_ROWS; i++)
        {
            Item item = differing.get(i);
            rows.compare(new Key(AREA_DIAGNOSTICS, item.security().getUUID(), label(item.security()),
                            "breakdown " + row.getField() + " [" + part + "]", row.getPeriod()), item.fork(),
                            item.upstream(), RowCollector.CENTS, null, note);
        }
        if (differing.size() > MAX_BREAKDOWN_ROWS)
            rows.noUpstreamEquivalent(new Key(AREA_DIAGNOSTICS, null, "portfolio",
                            "breakdown " + row.getField() + " [more securities]", row.getPeriod()),
                            (double) (differing.size() - MAX_BREAKDOWN_ROWS),
                            "further securities with a difference are not listed (" + parent + ")");

        double sumOfDeltas = differing.stream().mapToDouble(Item::delta).sum();
        rows.compare(new Key(AREA_DIAGNOSTICS, null, "portfolio",
                        "breakdown " + row.getField() + " [sum of the security deltas vs the portfolio delta]",
                        row.getPeriod()), sumOfDeltas, row.getDelta(), RowCollector.WHOLE, null,
                        "match: the listed securities explain the portfolio-level difference; mismatch: part of it "
                                        + "is not in the per-security values (" + parent + ")");

        double forkParts = fork.amount(part);
        rows.compare(new Key(AREA_DIAGNOSTICS, null, "portfolio",
                        "breakdown " + row.getField() + " [fork served vs fork (fresh)]", row.getPeriod()),
                        row.getForkValue(), fresh != null ? fresh : forkParts, RowCollector.WHOLE, null,
                        "fork (fresh): " + (fresh != null ? "calculated again without the snapshot cache"
                                        : "the sum of the fork's per-security values, calculated again (this path "
                                                        + "reads no cache)")
                                        + "; mismatch with a matching security breakdown: the served value is stale "
                                        + "(cache), not a calculation difference (" + parent + ")");
    }

    // ------------------------------------------------------------------
    // 1. securities
    // ------------------------------------------------------------------

    private void securities(Context ctx)
    {
        String area = AREA_SECURITIES;
        Client client = ctx.client;
        LocalDate today = ctx.today;

        // fork path 1: the values SecurityController serves (it reads the
        // API's snapshot cache)
        Map<String, SecurityDto> served = new HashMap<>();
        try
        {
            Object list = mapEntity(new SecurityController().getAllSecurities(ctx.portfolioId, true),
                            "GET securities").get("securities");
            if (list instanceof List<?> l)
                for (Object o : l)
                    if (o instanceof SecurityDto dto)
                        served.put(dto.getUuid(), dto);
        }
        catch (RuntimeException e)
        {
            ctx.rows.error(new Key(area, null, null, "SecurityController", "ALL_TIME"), e.getMessage());
        }

        // fork path 2: the snapshot cache (read-only; the bundle the
        // controller just used)
        SecurityPerformanceSnapshotBundle bundle = SecurityPerformanceSnapshotCacheService.getInstance()
                        .getSnapshots(ctx.portfolioId, client);

        // fork path 3: DailyCapitalGainsCalculation since inception
        Interval inception = CrossCheckPeriod.of("SINCE_INCEPTION", client, today).interval();
        DailyCapitalGainsCalculation daily = new DailyCapitalGainsCalculation(client, ctx.converter, inception);
        daily.calculate();

        // upstream's engine, same intervals as the cache
        Interval allTime = Interval.of(ALL_TIME_START, today);
        Interval ytd = Interval.of(LocalDate.of(today.getYear(), 1, 1).minusDays(1), today);
        Interval lastDay = SecurityPerformanceSnapshotCacheService.dailyInterval(today);

        var upBase = LazySecurityPerformanceSnapshot.create(client, ctx.converter, allTime);
        var upSec = LazySecurityPerformanceSnapshot.create(client, ctx.converter, allTime, false);
        var upBaseYtd = LazySecurityPerformanceSnapshot.create(client, ctx.converter, ytd);
        var upSecYtd = LazySecurityPerformanceSnapshot.create(client, ctx.converter, ytd, false);
        var upBaseDay = LazySecurityPerformanceSnapshot.create(client, ctx.converter, lastDay);
        var upSecDay = LazySecurityPerformanceSnapshot.create(client, ctx.converter, lastDay, false);

        Map<Security, ShortActivity> shorts = ShortActivity.analyze(client, allTime);
        var shortsByPeriod = new PeriodShorts(shorts, ShortActivity.analyze(client, ytd),
                        ShortActivity.analyze(client, lastDay), allTime, ytd, lastDay);

        for (LazySecurityPerformanceRecord rec : upBase.getRecords())
        {
            Security security = rec.getSecurity();
            if (!security.hasTransactions(client))
                continue;
            if (ctx.expired(area + ": " + security.getName() + " and later securities"))
                return;

            Key key = new Key(area, security.getUUID(), security.getName(), null, "ALL_TIME");
            boolean sameCurrency = client.getBaseCurrency().equals(security.getCurrencyCode());
            LazySecurityPerformanceRecord sec = upSec.getRecord(security).orElse(null);

            SecurityDto dto = served.get(security.getUUID());
            if (dto != null)
                securityControllerRows(ctx, key, dto, rec, sec, sameCurrency, upBaseYtd, upSecYtd, upBaseDay,
                                upSecDay, security, shortsByPeriod);
            else
                ctx.rows.noUpstreamEquivalent(key.withField("securityController"), null,
                                "not served by SecurityController (retired or options contract); daily and cache rows only");

            // snapshot cache freshness: the cached all-time record vs a fresh
            // run of the same engine with the same settings (security
            // currency); a difference means the cache missed an invalidation
            var cached = bundle != null && bundle.allTime() != null ? bundle.allTime().getRecord(security) : null;
            if (cached != null && cached.isPresent())
            {
                var fresh = sec != null ? sec : rec;
                String note = "cache freshness: cached all-time record vs a fresh LazySecurityPerformanceSnapshot"
                                + " (enforceBaseCurrency=false), both in " + security.getCurrencyCode();
                for (var taxesAndFees : TaxesAndFees.values())
                    ctx.rows.compare(key.withField(taxesAndFees == TaxesAndFees.INCLUDED ? "cache.fifoCost"
                                    : "cache.fifoCostNet"), amount(cached.get().getCost(CostMethod.FIFO, taxesAndFees)),
                                    amount(fresh.getCost(CostMethod.FIFO, taxesAndFees)), RowCollector.CENTS, null,
                                    note);
            }

            dailyRows(ctx, key, daily.getTotals(security), rec, shorts.getOrDefault(security, ShortActivity.NONE));
        }
    }

    private void securityControllerRows(Context ctx, Key key, SecurityDto dto, LazySecurityPerformanceRecord rec,
                    LazySecurityPerformanceRecord sec, boolean sameCurrency, LazySecurityPerformanceSnapshot upBaseYtd,
                    LazySecurityPerformanceSnapshot upSecYtd, LazySecurityPerformanceSnapshot upBaseDay,
                    LazySecurityPerformanceSnapshot upSecDay, Security security, PeriodShorts periodShorts)
    {
        long shares = rec.getSharesHeld();
        ctx.rows.compare(key.withField("sharesHeld"), dto.getSharesHeld(), shares / Values.Share.divider(),
                        RowCollector.NONE);

        // the fork serves the average price only with long shares held
        if (shares > 0)
        {
            Quote upPrice = rec.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED);
            Quote secPrice = sec != null ? sec.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED)
                            : null;
            Double upValue = upPrice != null ? upPrice.getAmount() / Values.Quote.divider() : null;
            Double secValue = secPrice != null ? secPrice.getAmount() / Values.Quote.divider() : null;
            ExpectedDeviation expected = null;
            String note = null;
            if (!sameCurrency && !RowCollector.matches(dto.getAvgPricePerShare(), upValue, RowCollector.NONE)
                            && RowCollector.matches(dto.getAvgPricePerShare(), secValue, RowCollector.NONE))
            {
                expected = ExpectedDeviation.ENFORCE_BASE_CURRENCY;
                note = "upstream engine in " + security.getCurrencyCode() + ": " + secValue;
            }
            ctx.rows.compare(key.withField("avgPricePerShare"), dto.getAvgPricePerShare(), upValue,
                            RowCollector.NONE, expected, note);
        }

        // served in whole currency units
        ctx.rows.compare(key.withField("marketValueSecurityCurrency"), toDouble(dto.getTotalHoldingValueSecurityCurrency()),
                        sec != null ? amount(sec.getMarketValue()) : null, RowCollector.WHOLE, null,
                        "upstream engine run in the security currency (enforceBaseCurrency=false)");

        Double servedBase = toDouble(dto.getTotalHoldingValueBaseCurrency());
        Double upBaseValue = amount(rec.getMarketValue());
        String baseNote = null;
        if (!sameCurrency && sec != null && !RowCollector.matches(servedBase, upBaseValue, RowCollector.WHOLE)
                        && RowCollector.matches(servedBase, amount(sec.getMarketValue()), RowCollector.WHOLE))
            baseNote = "the served base-currency value equals the market value in the security currency "
                            + security.getCurrencyCode() + " (the cached record is in the security currency)";
        ctx.rows.compare(key.withField("marketValueBaseCurrency"), servedBase, upBaseValue, RowCollector.WHOLE, null,
                        baseNote);

        var allTimeShort = periodShorts.allTime().get(security);
        compareCurrencyAware(ctx, key.withField("unrealizedGainAllTime"), toDouble(dto.getUnrealizedGainsAllTime()),
                        rec.getCapitalGainsOnHoldings(CostMethod.FIFO),
                        sec != null ? sec.getCapitalGainsOnHoldings(CostMethod.FIFO) : null, sameCurrency,
                        RowCollector.WHOLE, shortAware(ctx, security, periodShorts.allTimeInterval(), allTimeShort, rec,
                                        sec, toDouble(dto.getUnrealizedGainsAllTimeSecurityCurrency())));
        compareSecurityCurrencyUnrealized(ctx, key.withField("unrealizedGainAllTimeSecurityCurrency"),
                        toDouble(dto.getUnrealizedGainsAllTimeSecurityCurrency()), sec, security,
                        periodShorts.allTimeInterval(), allTimeShort);

        compareCurrencyAware(ctx, key.withField("dividends"), toDouble(dto.getTotalEarnings()),
                        rec.getSumOfDividends(), sec != null ? sec.getSumOfDividends() : null, sameCurrency,
                        RowCollector.WHOLE);

        periodGainRows(ctx, new Key(key.area(), key.itemUuid(), key.itemName(), null, "YTD"), security,
                        toDouble(dto.getUnrealizedGainsYTD()), toDouble(dto.getUnrealizedGainsYTDSecurityCurrency()),
                        upBaseYtd, upSecYtd, sameCurrency, periodShorts.ytd().get(security),
                        periodShorts.ytdInterval());
        // INT-438: a security without a quote today is served its last trading
        // day's move; compare it with upstream's engine over that window
        Interval ownDay = SecurityPerformanceSnapshotCacheService.dailyInterval(security, ctx.today);
        if (!ownDay.equals(periodShorts.dayInterval()))
        {
            OwnDay own = ctx.ownDays.computeIfAbsent(ownDay, d -> new OwnDay(
                            LazySecurityPerformanceSnapshot.create(ctx.client, ctx.converter, d),
                            LazySecurityPerformanceSnapshot.create(ctx.client, ctx.converter, d, false),
                            ShortActivity.analyze(ctx.client, d)));
            periodGainRows(ctx, new Key(key.area(), key.itemUuid(), key.itemName(), null, "DAILY"), security,
                            toDouble(dto.getUnrealizedGainsDaily()),
                            toDouble(dto.getUnrealizedGainsDailySecurityCurrency()), own.base(), own.sec(),
                            sameCurrency, own.shorts().get(security), ownDay);
            return;
        }
        periodGainRows(ctx, new Key(key.area(), key.itemUuid(), key.itemName(), null, "DAILY"), security,
                        toDouble(dto.getUnrealizedGainsDaily()),
                        toDouble(dto.getUnrealizedGainsDailySecurityCurrency()), upBaseDay, upSecDay, sameCurrency,
                        periodShorts.day().get(security), periodShorts.dayInterval());
    }

    private void periodGainRows(Context ctx, Key key, Security security, Double servedBase, Double servedSecurity,
                    LazySecurityPerformanceSnapshot upBase, LazySecurityPerformanceSnapshot upSec,
                    boolean sameCurrency, ShortActivity shortActivity,
                    Interval interval)
    {
        var base = upBase.getRecord(security);
        var sec = upSec.getRecord(security);
        if (base.isEmpty())
        {
            if (servedBase == null && servedSecurity == null)
                ctx.rows.bothAbsent(key.withField("unrealizedGain"),
                                "no record on either path (no holding or activity in the period)");
            else
                ctx.rows.compare(key.withField("unrealizedGain"), servedBase, null, RowCollector.WHOLE, null,
                                "upstream engine has no record for the period");
            return;
        }
        compareCurrencyAware(ctx, key.withField("unrealizedGain"), servedBase,
                        base.get().getCapitalGainsOnHoldings(CostMethod.FIFO),
                        sec.map(r -> r.getCapitalGainsOnHoldings(CostMethod.FIFO)).orElse(null), sameCurrency,
                        RowCollector.WHOLE, shortAware(ctx, security, interval, shortActivity, base.get(),
                                        sec.orElse(null), servedSecurity));
        compareSecurityCurrencyUnrealized(ctx, key.withField("unrealizedGainSecurityCurrency"), servedSecurity,
                        sec.orElse(null), security, interval, shortActivity);
    }

    private record OwnDay(LazySecurityPerformanceSnapshot base, LazySecurityPerformanceSnapshot sec,
                    Map<Security, ShortActivity> shorts)
    {
    }

    /** ShortActivity of the security in the all-time, YTD and daily windows */
    private record PeriodShorts(Map<Security, ShortActivity> allTime, Map<Security, ShortActivity> ytd,
                    Map<Security, ShortActivity> day, Interval allTimeInterval, Interval ytdInterval,
                    Interval dayInterval)
    {
    }

    /**
     * The served unrealized gain of a security with a covered short
     * (INT-403, G-C1): upstream's getter books the cover as a lot, the fork
     * serves the short-aware value (cover against realized, a closed short has
     * unrealized 0). The short-aware values of the engine's records are the
     * candidates the served value is compared with.
     */
    private record ShortCandidate(ShortActivity activity, Money base, Money security)
    {
    }

    private static ShortCandidate shortAware(Context ctx, Security security, Interval interval,
                    ShortActivity activity, LazySecurityPerformanceRecord base, LazySecurityPerformanceRecord sec,
                    Double servedSecurity)
    {
        if (activity == null || !(activity.hadShort() || activity.coveredInside()) || sec == null
                        || !shortTotalMatches(ctx, security, interval, sec, servedSecurity))
            return null;
        return new ShortCandidate(activity, base.getUnrealizedGainsOnHoldingsFifo(),
                        sec.getUnrealizedGainsOnHoldingsFifo());
    }

    /**
     * The realized + unrealized total of the fork (served unrealized plus the
     * engine's realized gains, security currency) against upstream's total,
     * which is independent of how a cover is booked: the end value less the
     * start value of the long shares, plus the sales, less the purchases of
     * the window (gross values). The fork's unrealized value keeps the fees
     * and taxes of the open lots, so the totals may differ by at most the
     * fees and taxes of the window's purchases.
     */
    private static boolean shortTotalMatches(Context ctx, Security security, Interval interval,
                    LazySecurityPerformanceRecord sec, Double servedSecurity)
    {
        if (servedSecurity == null)
            return false;

        var converter = ctx.converter.with(security.getCurrencyCode());
        long startShares = 0;
        double sales = 0;
        double purchases = 0;
        double feesAndTaxes = 0;

        for (var portfolio : ctx.client.getPortfolios())
        {
            for (var t : portfolio.getTransactions())
            {
                if (!security.equals(t.getSecurity()))
                    continue;

                boolean buy = t.getType() == PortfolioTransaction.Type.BUY
                                || t.getType() == PortfolioTransaction.Type.DELIVERY_INBOUND;
                boolean sale = t.getType() == PortfolioTransaction.Type.SELL
                                || t.getType() == PortfolioTransaction.Type.DELIVERY_OUTBOUND;
                if (!buy && !sale)
                    continue;

                var date = t.getDateTime().toLocalDate();
                if (date.isAfter(interval.getEnd()))
                    continue;

                if (!date.isAfter(interval.getStart()))
                {
                    startShares += buy ? t.getShares() : -t.getShares();
                    continue;
                }

                double gross = amount(t.getGrossValue(converter));
                if (buy)
                {
                    purchases += gross;
                    feesAndTaxes += amount(t.getUnitSum(Transaction.Unit.Type.FEE, converter))
                                    + amount(t.getUnitSum(Transaction.Unit.Type.TAX, converter));
                }
                else
                {
                    sales += gross;
                }
            }
        }

        double startValue = 0;
        if (startShares > 0)
            startValue = startShares / Values.Share.divider()
                            * security.getSecurityPrice(interval.getStart()).getValue() / Values.Quote.divider();

        double endValue = amount(sec.getMarketValue());
        double upstreamTotal = endValue - startValue + sales - purchases;
        double forkTotal = servedSecurity + amount(sec.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains());
        double difference = upstreamTotal - forkTotal;
        return difference >= -RowCollector.WHOLE && difference <= feesAndTaxes + RowCollector.WHOLE;
    }

    private void compareSecurityCurrencyUnrealized(Context ctx, Key key, Double served,
                    LazySecurityPerformanceRecord sec, Security security, Interval interval, ShortActivity activity)
    {
        Double up = sec != null ? amount(sec.getCapitalGainsOnHoldings(CostMethod.FIFO)) : null;
        var candidate = shortAware(ctx, security, interval, activity, sec, sec, served);
        ExpectedDeviation expected = null;
        String note = null;
        if (candidate != null && !RowCollector.matches(served, up, RowCollector.WHOLE)
                        && RowCollector.matches(served, amount(candidate.security()), RowCollector.WHOLE))
        {
            expected = ExpectedDeviation.SHORT_SELLING_SPLIT;
            note = SHORT_UNREALIZED_NOTE + amount(candidate.security());
        }
        ctx.rows.compare(key, served, up, RowCollector.WHOLE, expected, note);
    }

    private static final String SHORT_UNREALIZED_NOTE = "covered short: upstream's getCapitalGainsOnHoldings books the cover "
                    + "as a lot; the fork serves the short-aware FIFO unrealized (cover against realized): ";

    /**
     * Compares a base-currency value of the fork with upstream's engine in the
     * base currency. If they differ and the fork value is upstream's engine
     * run in the security currency converted at today's rate, the difference
     * is the documented {@link ExpectedDeviation#ENFORCE_BASE_CURRENCY}.
     */
    private void compareCurrencyAware(Context ctx, Key key, Double fork, Money upstreamBase, Money upstreamSecurity,
                    boolean sameCurrency, double unit)
    {
        compareCurrencyAware(ctx, key, fork, upstreamBase, upstreamSecurity, sameCurrency, unit, null);
    }

    private void compareCurrencyAware(Context ctx, Key key, Double fork, Money upstreamBase, Money upstreamSecurity,
                    boolean sameCurrency, double unit, ShortCandidate shortCandidate)
    {
        Double up = amountOrNull(upstreamBase);
        ExpectedDeviation expected = null;
        String note = null;

        if (!sameCurrency && upstreamSecurity != null && !RowCollector.matches(fork, up, unit))
        {
            Money converted = ctx.converter.convert(ctx.today, upstreamSecurity);
            if (RowCollector.matches(fork, amount(converted), unit))
                expected = ExpectedDeviation.ENFORCE_BASE_CURRENCY;
            note = "upstream engine in " + upstreamSecurity.getCurrencyCode() + ": " + amount(upstreamSecurity)
                            + ", at today's rate " + amount(converted) + " " + converted.getCurrencyCode();
        }

        if (expected == null && shortCandidate != null && !RowCollector.matches(fork, up, unit))
        {
            Double shortBase = amountOrNull(shortCandidate.base());
            Double shortSecurity = shortCandidate.security() != null
                            ? amount(ctx.converter.convert(ctx.today, shortCandidate.security()))
                            : null;
            if (RowCollector.matches(fork, shortBase, unit) || RowCollector.matches(fork, shortSecurity, unit))
            {
                expected = ExpectedDeviation.SHORT_SELLING_SPLIT;
                note = SHORT_UNREALIZED_NOTE + shortBase;
            }
        }

        ctx.rows.compare(key, fork, up, unit, expected, note);
    }

    /** DailyCapitalGainsCalculation totals of one security vs upstream's FIFO */
    private void dailyRows(Context ctx, Key key, DailyCapitalGainsCalculation.SecurityTotals totals,
                    LazySecurityPerformanceRecord rec, ShortActivity shorts)
    {
        CapitalGainsRecord upRealized = rec.getRealizedCapitalGains(CostMethod.FIFO);
        CapitalGainsRecord upUnrealized = rec.getUnrealizedCapitalGains(CostMethod.FIFO);

        double forkRealized = amount(totals.realized());
        double forkUnrealized = amount(totals.unrealized());
        double upR = amount(upRealized.getCapitalGains());
        double upU = amount(upUnrealized.getCapitalGains());

        boolean totalMatches = RowCollector.matches(forkRealized + forkUnrealized, upR + upU, 2 * RowCollector.CENTS);
        ExpectedDeviation split = shorts.crossPortfolio() ? ExpectedDeviation.SHORT_CROSS_PORTFOLIO
                        : shorts.hadShort() && totalMatches ? ExpectedDeviation.SHORT_SELLING_SPLIT : null;
        ExpectedDeviation total = shorts.crossPortfolio() ? ExpectedDeviation.SHORT_CROSS_PORTFOLIO : null;

        String note = "fork: DailyCapitalGainsCalculation since inception; upstream: CapitalGainsCalculation (FIFO)";
        ctx.rows.compare(key.withField("daily.realizedGain"), forkRealized, upR, RowCollector.CENTS, split, note);
        ctx.rows.compare(key.withField("daily.unrealizedGain"), forkUnrealized, upU, RowCollector.CENTS, split, note);
        ctx.rows.compare(key.withField("daily.totalGain"), forkRealized + forkUnrealized, upR + upU,
                        2 * RowCollector.CENTS, total, note);
        ctx.rows.compare(key.withField("daily.realizedForexGain"), amount(totals.realizedForex()),
                        amount(upRealized.getForexCaptialGains()), RowCollector.CENTS, split, note);
        ctx.rows.compare(key.withField("daily.unrealizedForexGain"), amount(totals.unrealizedForex()),
                        amount(upUnrealized.getForexCaptialGains()), RowCollector.CENTS, split, note);
    }

    // ------------------------------------------------------------------
    // 2. portfolio performance
    // ------------------------------------------------------------------

    private void performance(Context ctx, List<CrossCheckPeriod> periods)
    {
        String area = AREA_PERFORMANCE;

        for (CrossCheckPeriod period : periods)
        {
            if (ctx.expired(area + ": " + period.label() + " and later periods"))
                return;
            atOnePriceMoment(ctx, area + " " + period.label(), () -> performancePeriod(ctx, period));
        }
    }

    private void performancePeriod(Context ctx, CrossCheckPeriod period)
    {
        String area = AREA_PERFORMANCE;
        Client client = ctx.client;

        Interval interval = period.interval();
        Key key = new Key(area, null, "portfolio", null, period.label());

        var upstreamRecords = LazySecurityPerformanceSnapshot.create(client, ctx.converter, interval);
        var shorts = ShortActivity.analyze(client, interval);
        Set<Security> shortSecurities = securitiesWith(shorts, ShortActivity::hadShort);
        Set<Security> crossSecurities = securitiesWith(shorts, ShortActivity::crossPortfolio);

        // the fork's ClientIndex (DailyCapitalGainsCalculation series),
        // as the charts, widgets and /performanceCalculation use it
        PerformanceIndex forkIndex = PerformanceIndex.forClient(client, ctx.converter, interval,
                        new ArrayList<>());
        double seriesRealized = sumFromSecond(forkIndex.getRealizedCapitalGains()) / Values.Amount.divider();
        double seriesUnrealized = sumFromSecond(forkIndex.getUnrealizedCapitalGains()) / Values.Amount.divider();

        // the same series per security (same interval as ClientIndex,
        // without the valuation day before the period, which ClientIndex
        // leaves out of its sums)
        DailyCapitalGainsCalculation periodDaily = new DailyCapitalGainsCalculation(client, ctx.converter,
                        interval);
        periodDaily.setTrackedDays(List.of(interval.getStart()));
        periodDaily.calculate();
        Gains seriesParts = Gains.of(periodDaily, client.getSecurities(), null)
                        .minus(Gains.of(periodDaily, client.getSecurities(), interval.getStart()));

        Gains upFifo = Gains.of(upstreamRecords, CostMethod.FIFO);
        boolean seriesTotalMatches = RowCollector.matches(seriesRealized + seriesUnrealized, upFifo.totalAmount(),
                        2 * RowCollector.CENTS);

        for (boolean fifo : new boolean[] { true, false })
        {
            CostMethod method = fifo ? CostMethod.FIFO : CostMethod.MOVING_AVERAGE;
            String prefix = fifo ? "fifo." : "movingAverage.";

            PerformanceCalculationDto dto;
            try
            {
                dto = (PerformanceCalculationDto) entity(new PortfolioController().getPerformanceCalculation(
                                ctx.portfolioId, null, interval.getStart().toString(),
                                interval.getEnd().toString(), fifo), "GET performanceCalculation");
            }
            catch (RuntimeException e)
            {
                ctx.rows.error(key.withField(prefix + "performanceCalculation"), e.getMessage());
                continue;
            }

            Gains up = fifo ? upFifo : Gains.of(upstreamRecords, method);
            var cps = new ClientPerformanceSnapshot(client, ctx.converter, interval, fifo);
            // per security, the positions behind the served lines
            Gains forkParts = Gains.of(cps);

            Double forkCapitalGains = raw(dto.getCapitalGains());
            Double forkForex = raw(dto.getForexCapitalGains());
            Double forkRealized = raw(dto.getRealizedCapitalGains());
            double forkUnrealized = sum(forkCapitalGains, forkForex);

            boolean unrealizedSumMatches = RowCollector.matches(forkUnrealized, up.unrealizedAmount(),
                            2 * RowCollector.WHOLE);
            boolean totalMatches = RowCollector.matches(forkUnrealized + sum(forkRealized), up.totalAmount(),
                            3 * RowCollector.WHOLE);
            Candidate shortSplit = new Candidate(ExpectedDeviation.SHORT_SELLING_SPLIT, shortSecurities,
                            totalMatches);

            if (fifo)
                ctx.periodGains.put(period.label(),
                                new PeriodGains(forkParts, seriesParts, up, priceStates(client)));

            String cpsLabel = "ClientPerformanceSnapshot positions (/performanceCalculation)";
            String upLabel = "lazy records (" + method + ")";

            var row = ctx.rows.compare(key.withField(prefix + "unrealizedCapitalGains"), forkUnrealized,
                            up.unrealizedAmount(), 2 * RowCollector.WHOLE,
                            scoped(forkUnrealized, up.unrealizedAmount(), 2 * RowCollector.WHOLE, Part.UNREALIZED,
                                            forkParts, up, shortSplit),
                            "fork: CAPITAL_GAINS + FOREX_CAPITAL_GAINS (forex split); upstream: sum of the lazy records");
            breakdown(ctx.rows, row, Part.UNREALIZED, forkParts, up, cpsLabel, upLabel, null);
            row = ctx.rows.compare(key.withField(prefix + "capitalGainsWithoutForex"), forkCapitalGains,
                            up.amount(Part.UNREALIZED_WITHOUT_FOREX), RowCollector.WHOLE,
                            unrealizedSumMatches ? ExpectedDeviation.FOREX_SPLIT : null, null);
            breakdown(ctx.rows, row, Part.UNREALIZED_WITHOUT_FOREX, forkParts, up, cpsLabel, upLabel, null);
            row = ctx.rows.compare(key.withField(prefix + "forexCapitalGains"), forkForex,
                            up.amount(Part.UNREALIZED_FOREX), RowCollector.WHOLE,
                            unrealizedSumMatches ? ExpectedDeviation.FOREX_SPLIT : null, null);
            breakdown(ctx.rows, row, Part.UNREALIZED_FOREX, forkParts, up, cpsLabel, upLabel, null);
            row = ctx.rows.compare(key.withField(prefix + "realizedCapitalGains"), forkRealized, up.realizedAmount(),
                            RowCollector.WHOLE, scoped(sum(forkRealized), up.realizedAmount(), RowCollector.WHOLE,
                                            Part.REALIZED, forkParts, up, shortSplit),
                            null);
            breakdown(ctx.rows, row, Part.REALIZED, forkParts, up, cpsLabel, upLabel, null);
            row = ctx.rows.compare(key.withField(prefix + "totalCapitalGains"), forkUnrealized + sum(forkRealized),
                            up.totalAmount(), 3 * RowCollector.WHOLE);
            breakdown(ctx.rows, row, Part.TOTAL, forkParts, up, cpsLabel, upLabel, null);

            if (fifo)
            {
                categoryRow(ctx, key.withField("initialValue"), dto.getInitialValue(), cps,
                                CategoryType.INITIAL_VALUE);
                categoryRow(ctx, key.withField("earnings"), dto.getEarnings(), cps, CategoryType.EARNINGS);
                categoryRow(ctx, key.withField("fees"), dto.getFees(), cps, CategoryType.FEES);
                categoryRow(ctx, key.withField("taxes"), dto.getTaxes(), cps, CategoryType.TAXES);
                categoryRow(ctx, key.withField("cashCurrencyGains"), dto.getCashCurrencyGains(), cps,
                                CategoryType.CURRENCY_GAINS);
                categoryRow(ctx, key.withField("performanceNeutralTransfers"),
                                dto.getPerformanceNeutralTransfers(), cps, CategoryType.TRANSFERS);
                categoryRow(ctx, key.withField("finalValue"), dto.getFinalValue(), cps,
                                CategoryType.FINAL_VALUE);

                var acc = dto.getAccumulatedPerformance();
                ctx.rows.compare(key.withField("ttwror"), acc != null ? acc.getTotal() : null,
                                forkIndex.getFinalAccumulatedPercentage(), RowCollector.NONE);
                ctx.rows.compare(key.withField("ttwrorAnnualized"), acc != null ? acc.getTotalAnnualized() : null,
                                forkIndex.getFinalAccumulatedAnnualizedPercentage(), RowCollector.NONE);
                ctx.rows.compare(key.withField("irr"), forkIndex.getPerformanceIRR(), cps.getPerformanceIRR(),
                                RowCollector.NONE, null,
                                "fork: PerformanceIndex#getPerformanceIRR (IRR widget); upstream: ClientPerformanceSnapshot");

                if (acc != null)
                {
                    ctx.rows.noUpstreamEquivalent(key.withField("accumulated.unrealizedCapitalGains"),
                                    acc.getUnrealizedCapitalGains(), "fork-only TTWROR split (ClientIndex)");
                    ctx.rows.noUpstreamEquivalent(key.withField("accumulated.realizedCapitalGains"),
                                    acc.getRealizedCapitalGains(), "fork-only TTWROR split (ClientIndex)");
                    ctx.rows.noUpstreamEquivalent(key.withField("accumulated.forexGains"), acc.getForexGains(),
                                    "fork-only TTWROR split (ClientIndex)");
                    ctx.rows.noUpstreamEquivalent(key.withField("accumulated.earnings"), acc.getEarnings(),
                                    "fork-only TTWROR split (ClientIndex)");
                    ctx.rows.noUpstreamEquivalent(key.withField("accumulated.feesAndTaxes"), acc.getFeesAndTaxes(),
                                    "fork-only TTWROR split (ClientIndex): fees and taxes, plus rounding "
                                                    + "(INT-439; cash currency gains are in forex)");
                    accumulatedSplitRows(ctx, key, acc, forkIndex, dto);
                }

                // the fork's daily series (DailyCapitalGainsCalculation)
                // summed over the period vs upstream's FIFO
                Candidate cross = new Candidate(ExpectedDeviation.SHORT_CROSS_PORTFOLIO, crossSecurities, true);
                Candidate split = new Candidate(ExpectedDeviation.SHORT_SELLING_SPLIT, shortSecurities,
                                seriesTotalMatches);
                String note = "fork: ClientIndex daily series (DailyCapitalGainsCalculation); upstream: CapitalGainsCalculation (FIFO)";
                String seriesLabel = "DailyCapitalGainsCalculation per security over the period";
                var row2 = ctx.rows.compare(key.withField("dailySeries.realizedCapitalGains"), seriesRealized,
                                up.realizedAmount(), RowCollector.CENTS,
                                scoped(seriesRealized, up.realizedAmount(), RowCollector.CENTS, Part.REALIZED,
                                                seriesParts, up, cross, split),
                                note);
                breakdown(ctx.rows, row2, Part.REALIZED, seriesParts, up, seriesLabel, upLabel, null);
                row2 = ctx.rows.compare(key.withField("dailySeries.unrealizedCapitalGains"), seriesUnrealized,
                                up.unrealizedAmount(), RowCollector.CENTS,
                                scoped(seriesUnrealized, up.unrealizedAmount(), RowCollector.CENTS,
                                                Part.UNREALIZED, seriesParts, up, cross, split),
                                note);
                breakdown(ctx.rows, row2, Part.UNREALIZED, seriesParts, up, seriesLabel, upLabel, null);
                row2 = ctx.rows.compare(key.withField("dailySeries.totalCapitalGains"),
                                seriesRealized + seriesUnrealized, up.totalAmount(), 2 * RowCollector.CENTS,
                                scoped(seriesRealized + seriesUnrealized, up.totalAmount(),
                                                2 * RowCollector.CENTS, Part.TOTAL, seriesParts, up, cross),
                                note);
                breakdown(ctx.rows, row2, Part.TOTAL, seriesParts, up, seriesLabel, upLabel, null);
            }
            else
            {
                // moving average books a cover against the realized gain
                // of the short like FIFO and the daily series (INT-409,
                // G-C4), so the two must agree; there is no waiver for
                // covered shorts any more. Only a short covered by a buy
                // in another portfolio can still differ.
                double seriesTotal = seriesRealized + seriesUnrealized;
                ExpectedDeviation expected = scoped(seriesTotal, up.totalAmount(), 2 * RowCollector.CENTS,
                                Part.TOTAL, seriesParts, up,
                                new Candidate(ExpectedDeviation.SHORT_CROSS_PORTFOLIO, crossSecurities, true));
                ctx.rows.compare(key.withField("dailySeries.totalCapitalGainsVsMovingAverage"), seriesTotal,
                                up.totalAmount(), 2 * RowCollector.CENTS, expected,
                                "fork: ClientIndex daily series (FIFO-like); upstream: CapitalGainsCalculationMovingAverage total");
            }
        }
    }

    /**
     * Realized gains per security for each compared period (INT-421 (e)):
     * which securities carry a period's realized gains on the fork's paths
     * (the /performanceCalculation positions and the daily series) and in
     * upstream's engine (FIFO lazy records), retired and options contracts
     * included. Only securities with a realized gain on one of the paths.
     */
    private void realized(Context ctx, List<CrossCheckPeriod> periods)
    {
        for (CrossCheckPeriod period : periods)
        {
            if (ctx.expired(AREA_REALIZED + ": " + period.label() + " and later periods"))
                return;
            atOnePriceMoment(ctx, AREA_REALIZED + " " + period.label(), () -> realizedPeriod(ctx, period));
        }
    }

    private void realizedPeriod(Context ctx, CrossCheckPeriod period)
    {
        Client client = ctx.client;

        // the performance area's gains if they are from the current prices,
        // else calculated again
        PeriodGains cached = ctx.periodGains.get(period.label());
        PeriodGains gains = cached != null && cached.priceStates().equals(priceStates(client)) ? cached
                        : periodGains(ctx, period.interval());

        var shorts = ShortActivity.analyze(client, period.interval());
        Set<Security> crossSecurities = securitiesWith(shorts, ShortActivity::crossPortfolio);

        Set<Security> securities = new LinkedHashSet<>();
        for (Gains g : List.of(gains.performanceCalculation(), gains.dailySeries(), gains.upstream()))
            g.bySecurity().forEach((s, a) -> {
                if (Part.REALIZED.of(a) != 0)
                    securities.add(s);
            });

        List<Security> sorted = new ArrayList<>(securities);
        sorted.sort((a, b) -> Double.compare(Math.abs(gains.upstream().amount(Part.REALIZED, b)),
                        Math.abs(gains.upstream().amount(Part.REALIZED, a))));

        for (Security security : sorted)
        {
            Key key = new Key(AREA_REALIZED, security.getUUID(), label(security), null, period.label());
            double up = gains.upstream().amount(Part.REALIZED, security);
            double upTotalOfSecurity = gains.upstream().amount(Part.TOTAL, security);
            ShortActivity activity = shorts.getOrDefault(security, ShortActivity.NONE);
            ctx.rows.compare(key.withField("realized (performanceCalculation FIFO)"),
                            gains.performanceCalculation().amount(Part.REALIZED, security), up, RowCollector.CENTS,
                            shortWaiver(activity, gains.performanceCalculation().amount(Part.TOTAL, security),
                                            upTotalOfSecurity),
                            "fork: ClientPerformanceSnapshot realized position; upstream: lazy record (FIFO)");
            ctx.rows.compare(key.withField("realized (daily series)"),
                            gains.dailySeries().amount(Part.REALIZED, security), up, RowCollector.CENTS,
                            shortWaiver(activity, gains.dailySeries().amount(Part.TOTAL, security), upTotalOfSecurity),
                            "fork: DailyCapitalGainsCalculation over the period; upstream: lazy record (FIFO)");
            ctx.rows.compare(key.withField("realizedForex (performanceCalculation FIFO)"),
                            gains.performanceCalculation().amount(Part.REALIZED_FOREX, security),
                            gains.upstream().amount(Part.REALIZED_FOREX, security), RowCollector.CENTS, null,
                            "realized forex part of the realized gain");
        }

        double forkTotal = gains.dailySeries().realizedAmount();
        double upTotal = gains.upstream().realizedAmount();
        ctx.rows.compare(new Key(AREA_REALIZED, null, "portfolio", "realized (daily series), all securities",
                        period.label()), forkTotal, upTotal, RowCollector.CENTS,
                        scoped(forkTotal, upTotal, RowCollector.CENTS, Part.REALIZED, gains.dailySeries(),
                                        gains.upstream(),
                                        new Candidate(ExpectedDeviation.SHORT_CROSS_PORTFOLIO, crossSecurities, true),
                                        new Candidate(ExpectedDeviation.SHORT_SELLING_SPLIT,
                                                        securitiesWith(shorts, ShortActivity::hadShort),
                                                        RowCollector.matches(gains.dailySeries().totalAmount(),
                                                                        gains.upstream().totalAmount(),
                                                                        2 * RowCollector.CENTS))),
                        "the sum of the rows above");

        stableVsCanary(ctx, period);
    }

    /**
     * Attribution of Deep compare's realized difference between stable and
     * canary (INT-421 (e)): per security, the canary's realized FIFO gain
     * (the lazy record) next to stable's logic ({@link StableRealizedGains},
     * a replica of main's calculation on the same line items), the canary's
     * short covers labelled with their cost, and what remains of the
     * difference after the covers. Diagnostics rows: a difference here is
     * intended (G-C1, 2566fd355, G-C4), not a cross-check mismatch.
     */
    private static void stableVsCanary(Context ctx, CrossCheckPeriod period)
    {
        var snapshot = LazySecurityPerformanceSnapshot.create(ctx.client, ctx.converter, period.interval());

        record Line(Security security, double canary, double stable, double coverCost, long coveredShares)
        {
            double remainder()
            {
                return canary - stable + coverCost;
            }
        }

        List<Line> lines = new ArrayList<>();
        for (LazySecurityPerformanceRecord rec : snapshot.getRecords())
        {
            var result = StableRealizedGains.of(rec, ctx.converter);
            double canary = amount(rec.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains());
            double stable = result.stableRealized() / Values.Amount.divider();
            if (canary == 0 && stable == 0 && !result.hasCover())
                continue;
            lines.add(new Line(rec.getSecurity(), canary, stable, result.coverCost() / Values.Amount.divider(),
                            result.coveredShares()));
        }
        lines.sort((a, b) -> Double.compare(Math.abs(b.canary() - b.stable()), Math.abs(a.canary() - a.stable())));

        String field = "realized: canary (fork column) vs stable logic (upstream column)";
        for (Line line : lines)
        {
            String name = label(line.security()) + (line.coveredShares() > 0 ? " [short cover]" : "");
            String reason = line.coveredShares() > 0
                            ? "short cover: " + Values.Share.format(line.coveredShares()) + " shares bought back for "
                                            + line.coverCost() + ", booked as realized -" + line.coverCost()
                                            + " on the canary and as a lot on stable; remainder after the cover "
                                            + line.remainder()
                            : "no short cover; the difference (if any) is from other batch-2 fixes, e.g. the "
                                            + "transaction's exchange rate in FIFO (2566fd355)";
            ctx.rows.compare(new Key(AREA_DIAGNOSTICS, line.security().getUUID(), name, field, period.label()),
                            line.canary(), line.stable(), RowCollector.CENTS, null, reason);
        }

        double canaryTotal = lines.stream().mapToDouble(Line::canary).sum();
        double stableTotal = lines.stream().mapToDouble(Line::stable).sum();
        double covers = lines.stream().mapToDouble(Line::coverCost).sum();
        ctx.rows.compare(new Key(AREA_DIAGNOSTICS, null, "portfolio", field, period.label()), canaryTotal, stableTotal,
                        RowCollector.CENTS, null, "all securities; short covers on the canary: " + covers);

        List<Line> rest = lines.stream().filter(l -> Math.abs(l.remainder()) >= 0.005).toList();
        String remainders = rest.isEmpty() ? "none"
                        : rest.stream().limit(15).map(l -> label(l.security()) + " " + l.remainder())
                                        .collect(Collectors.joining(", "))
                                        + (rest.size() > 15 ? " and " + (rest.size() - 15) + " more" : "");
        ctx.rows.compare(new Key(AREA_DIAGNOSTICS, null, "portfolio",
                        "realized canary - stable: explained by short covers (fork: -cover cost; upstream: the "
                                        + "difference)",
                        period.label()), -covers, canaryTotal - stableTotal, RowCollector.CENTS * Math.max(1, lines.size()),
                        null, "match: the short covers explain the whole difference; remainder per security: "
                                        + remainders);
    }

    /** the documented deviation of a security's realized row with a short in the period, if its condition holds */
    private static ExpectedDeviation shortWaiver(ShortActivity activity, double forkTotal, double upstreamTotal)
    {
        if (activity.crossPortfolio())
            return ExpectedDeviation.SHORT_CROSS_PORTFOLIO;
        if (activity.hadShort() && RowCollector.matches(forkTotal, upstreamTotal, 2 * RowCollector.CENTS))
            return ExpectedDeviation.SHORT_SELLING_SPLIT;
        return null;
    }

    /** the gains of {@link PeriodGains} for an interval the performance area has not computed */
    private static PeriodGains periodGains(Context ctx, Interval interval)
    {
        Client client = ctx.client;
        var cps = new ClientPerformanceSnapshot(client, ctx.converter, interval, true);
        DailyCapitalGainsCalculation daily = new DailyCapitalGainsCalculation(client, ctx.converter, interval);
        daily.setTrackedDays(List.of(interval.getStart()));
        daily.calculate();
        Gains series = Gains.of(daily, client.getSecurities(), null)
                        .minus(Gains.of(daily, client.getSecurities(), interval.getStart()));
        return new PeriodGains(Gains.of(cps), series,
                        Gains.of(LazySecurityPerformanceSnapshot.create(client, ctx.converter, interval), CostMethod.FIFO),
                        priceStates(client));
    }

    private static void categoryRow(Context ctx, Key key, MoneyValueDto served, ClientPerformanceSnapshot cps,
                    CategoryType type)
    {
        ctx.rows.compare(key, raw(served), amount(cps.getValue(type)), RowCollector.WHOLE);
    }

    // ------------------------------------------------------------------
    // 3. daily capital gains
    // ------------------------------------------------------------------

    /** the last 90 days plus month-ends before them, newest first */
    static List<LocalDate> sampleDays(LocalDate today, int samples)
    {
        Set<LocalDate> days = new LinkedHashSet<>();
        for (int i = 0; i < 90 && days.size() < samples; i++)
            days.add(today.minusDays(i));

        LocalDate monthEnd = today.minusDays(90).withDayOfMonth(1).minusDays(1);
        for (int i = 0; i < 36 && days.size() < samples; i++)
        {
            days.add(monthEnd);
            monthEnd = monthEnd.withDayOfMonth(1).minusDays(1);
        }
        return new ArrayList<>(days);
    }

    /**
     * The fork's daily series (one DailyCapitalGainsCalculation over the
     * sampled window, as the charts get it) per sampled day D vs upstream's
     * CapitalGainsCalculation for the same day: the FIFO gains over (S, D]
     * minus those over (S, D-1], so both use the same cost basis (S is the
     * start of the window).
     */
    private void daily(Context ctx, int samples)
    {
        String area = AREA_DAILY;
        Client client = ctx.client;

        List<LocalDate> days = sampleDays(ctx.today, samples);
        LocalDate start = days.stream().min(LocalDate::compareTo).orElse(ctx.today).minusDays(1);

        // start the window on a day without transactions (needed before
        // INT-402, when the calculation processed the transactions of its
        // start day again, G-C7; kept so that the sampled windows stay the
        // same)
        Set<LocalDate> transactionDays = client.getPortfolios().stream().flatMap(p -> p.getTransactions().stream())
                        .map(t -> t.getDateTime().toLocalDate()).collect(Collectors.toSet());
        while (transactionDays.contains(start))
            start = start.minusDays(1);

        Interval window = Interval.of(start, ctx.today);
        DailyCapitalGainsCalculation calc = new DailyCapitalGainsCalculation(client, ctx.converter, window);
        calc.setTrackedDays(days);
        calc.calculate();

        boolean foreignSecurities = client.getSecurities().stream()
                        .anyMatch(s -> s.getCurrencyCode() != null && !client.getBaseCurrency().equals(s.getCurrencyCode()));
        String note = "fork: daily series over (" + start + ", " + ctx.today + "]; upstream: FIFO over (" + start
                        + ", D] minus (" + start + ", D-1]"
                        + (foreignSecurities ? "; both value each day's holdings and the forex gain at that day's rate"
                                        + " (INT-398, INT-421)" : "");

        Map<LocalDate, Gains> cumulative = new HashMap<>();
        final LocalDate windowStart = start;
        java.util.function.Function<LocalDate, Gains> upTo = d -> d.isAfter(windowStart)
                        ? cumulative.computeIfAbsent(d, x -> Gains.of(LazySecurityPerformanceSnapshot.create(client,
                                        ctx.converter, Interval.of(windowStart, x)), CostMethod.FIFO))
                        : Gains.EMPTY;

        for (LocalDate day : days)
        {
            if (ctx.expired(area + ": " + day + " and earlier days"))
                return;

            Key key = new Key(area, null, "portfolio", null, day.toString());

            double forkRealized = amount(calc.getRealizedGains(day));
            double forkUnrealized = amount(calc.getUnrealizedGains(day));
            double forkForex = amount(calc.getRealizedForexGains(day)) + amount(calc.getUnrealizedForexGains(day));
            Gains forkParts = Gains.of(calc, client.getSecurities(), day);

            Gains up = upTo.apply(day).minus(upTo.apply(day.minusDays(1)));

            var shorts = ShortActivity.analyze(client, Interval.of(day.minusDays(1), day));
            Set<Security> shortSecurities = securitiesWith(shorts, ShortActivity::hadShort);
            Set<Security> crossSecurities = securitiesWith(shorts, ShortActivity::crossPortfolio);
            boolean totalMatches = RowCollector.matches(forkRealized + forkUnrealized, up.totalAmount(),
                            2 * RowCollector.CENTS);
            Candidate cross = new Candidate(ExpectedDeviation.SHORT_CROSS_PORTFOLIO, crossSecurities, true);
            Candidate split = new Candidate(ExpectedDeviation.SHORT_SELLING_SPLIT, shortSecurities, totalMatches);

            ctx.rows.compare(key.withField("realizedCapitalGains"), forkRealized, up.realizedAmount(),
                            RowCollector.CENTS, scoped(forkRealized, up.realizedAmount(), RowCollector.CENTS,
                                            Part.REALIZED, forkParts, up, cross, split),
                            note);
            ctx.rows.compare(key.withField("unrealizedCapitalGains"), forkUnrealized, up.unrealizedAmount(),
                            RowCollector.CENTS, scoped(forkUnrealized, up.unrealizedAmount(), RowCollector.CENTS,
                                            Part.UNREALIZED, forkParts, up, cross, split),
                            note);
            String dayLabel = "DailyCapitalGainsCalculation of the day";
            String upDayLabel = "FIFO over (" + start + ", D] minus (" + start + ", D-1]";
            var row = ctx.rows.compare(key.withField("forexGains"), forkForex, up.forexAmount(), RowCollector.CENTS,
                            scoped(forkForex, up.forexAmount(), RowCollector.CENTS, Part.FOREX, forkParts, up, cross,
                                            split),
                            note);
            breakdown(ctx.rows, row, Part.FOREX, forkParts, up, dayLabel, upDayLabel, null);
            row = ctx.rows.compare(key.withField("totalCapitalGains"), forkRealized + forkUnrealized, up.totalAmount(),
                            2 * RowCollector.CENTS, scoped(forkRealized + forkUnrealized, up.totalAmount(),
                                            2 * RowCollector.CENTS, Part.TOTAL, forkParts, up, cross),
                            note);
            breakdown(ctx.rows, row, Part.TOTAL, forkParts, up, dayLabel, upDayLabel, null);
        }
    }

    /** INT-439: the parts must add up to the total within this */
    static final double PARTS_SUM_TOLERANCE = 1e-9;

    /** INT-439: the fees and taxes part's money matches the money lines within 1 unit */
    static final double FEES_AND_TAXES_MONEY_TOLERANCE = 1.0;

    /**
     * INT-426: the accumulated split against main's rule. Upstream has no
     * split (only the total TTWROR), so the reference is main's money rule
     * recomputed over the same daily money series: the unrealized and
     * realized parts with their currency part (before G-F10, INT-406). The
     * canary subtracts it, because the forex part reports it again. A
     * difference is 'expected' only when the served value equals the canary
     * rule recomputed here (the gap is exactly the currency part).
     * <p>
     * INT-439: the canary links the parts growth weighted
     * ({@link PerformanceIndex#growthWeighted}), main chain-links each part
     * on its own ({@link PerformanceIndex#chainLink}). The 'vs main's rule'
     * rows apply main's money rule (forex included) with the canary's
     * linking, so they still isolate G-F10 alone: without currency gains
     * they match, with them the gap is exactly the growth-weighted currency
     * part. The linking change is shown in the 'parts sum = total' rows:
     * the canary's five parts add up to the total, main's chain-linked four
     * do not (the note gives main's sum).
     * <p>
     * INT-430: "main's rule" here is main's rule applied to the CANARY's
     * daily money arrays, not what stable serves. Stable's ClientIndex runs
     * main's own DailyCapitalGainsCalculation, which values every day's
     * holding at the rate of the interval end (main L335), so its daily
     * unrealized money carries another currency part than the canary's (#71,
     * INT-398, INT-421: each day at that day's rate). The gap between what
     * stable serves and the canary therefore is (a) this row's gap (G-F10,
     * the currency part counted twice), (b) the daily forex fixes and, since
     * INT-439, (c) the growth weighting; (b) and (c) are not rows here because
     * this endpoint has no stable data.
     */
    private static void accumulatedSplitRows(Context ctx, Key key,
                    PerformanceCalculationDto.AccumulatedPerformanceDto acc, PerformanceIndex index,
                    PerformanceCalculationDto dto)
    {
        long[] totals = index.getTotals();
        long[] inbound = index.getInboundTransferals();
        long[] unrealized = index.getUnrealizedCapitalGains();
        long[] realized = index.getRealizedCapitalGains();
        long[] unrealizedForex = index.getUnrealizedForexGains();
        long[] realizedForex = index.getRealizedForexGains();
        double[] accumulated = index.getAccumulatedPercentage();
        if (totals == null || inbound == null || unrealized == null || realized == null || unrealizedForex == null
                        || realizedForex == null || accumulated == null)
            return;

        double mainUnrealized = last(PerformanceIndex.growthWeighted(unrealized, totals, inbound, accumulated));
        double mainRealized = last(PerformanceIndex.growthWeighted(realized, totals, inbound, accumulated));
        double canaryUnrealized = last(PerformanceIndex.growthWeighted(minus(unrealized, unrealizedForex), totals,
                        inbound, accumulated));
        double canaryRealized = last(PerformanceIndex.growthWeighted(minus(realized, realizedForex), totals, inbound,
                        accumulated));

        splitRow(ctx, key.withField("accumulated.unrealizedCapitalGains vs main's rule on the canary's money (forex included)"),
                        acc.getUnrealizedCapitalGains(), mainUnrealized, canaryUnrealized,
                        "; like the money line capitalGains (CAPITAL_GAINS without forex)");
        splitRow(ctx, key.withField("accumulated.realizedCapitalGains vs main's rule on the canary's money (forex included)"),
                        acc.getRealizedCapitalGains(), mainRealized, canaryRealized,
                        "; unlike the money line realizedCapitalGains, which keeps its currency part "
                                        + "(REALIZED_CAPITAL_GAINS; the forex money line is unrealized only)");

        // INT-439: the five parts add up to the total, and the annualized
        // parts to the annualized total
        double parts = acc.getUnrealizedCapitalGains() + acc.getRealizedCapitalGains() + acc.getForexGains()
                        + acc.getEarnings() + acc.getFeesAndTaxes();
        double mainChainLinked = last(PerformanceIndex.chainLink(unrealized, totals, inbound))
                        + last(PerformanceIndex.chainLink(realized, totals, inbound))
                        + last(PerformanceIndex.chainLink(plus(realizedForex, unrealizedForex), totals, inbound))
                        + last(PerformanceIndex.chainLink(plus(index.getDividends(), index.getInterest()), totals,
                                        inbound));
        partsSumRow(ctx, key.withField("accumulated parts sum = total"), parts, acc.getTotal(),
                        String.format(Locale.US,
                                        "fork: unrealized + realized + forex + earnings + feesAndTaxes, each part "
                                                        + "growth weighted (INT-439); upstream column: the served total "
                                                        + "(ttwror); main's rule (four parts, each chain-linked on its own, "
                                                        + "forex counted twice, no fees and taxes part) sums to %.6f "
                                                        + "on the same money, %+.4f pp from the total",
                                        mainChainLinked, (mainChainLinked - acc.getTotal()) * 100));

        double partsAnnualized = acc.getUnrealizedCapitalGainsAnnualized() + acc.getRealizedCapitalGainsAnnualized()
                        + acc.getForexGainsAnnualized() + acc.getEarningsAnnualized()
                        + acc.getFeesAndTaxesAnnualized();
        // the annualized factor can be very large for short periods (D1:
        // 1.1^365), so the tolerance scales with the annualized total
        ctx.rows.compareAbsolute(key.withField("accumulated annualized parts sum = totalAnnualized"),
                        partsAnnualized, acc.getTotalAnnualized(),
                        PARTS_SUM_TOLERANCE * Math.max(1, Math.abs(acc.getTotalAnnualized())),
                        String.format(Locale.US,
                                        "fork: each part scaled by totalAnnualized / total "
                                                        + "(PerformanceIndex#splitAnnualizationFactor, INT-439); upstream "
                                                        + "column: the served ttwrorAnnualized; match within 1e-9 x "
                                                        + "max(1, |totalAnnualized|); parts - total = %.3e",
                                        partsAnnualized - acc.getTotalAnnualized()));

        // INT-439 (user decision 2026-12-20): the fees and taxes part holds
        // only fees and taxes; the cash currency gains are in forex
        long[] feesAndTaxesChange = index.getFeesAndTaxesChange();
        if (feesAndTaxesChange != null && dto != null)
        {
            double partMoney = sumFromSecond(feesAndTaxesChange) / Values.Amount.divider();
            double fees = rawValue(dto.getFees());
            double taxes = rawValue(dto.getTaxes());
            double ownFeesAndTaxes = sumFromSecond(index.getFeesAndTaxesMoney()) / Values.Amount.divider();
            double cashForex = sumFromSecond(index.getCashForexGains()) / Values.Amount.divider();
            ctx.rows.compareAbsolute(key.withField("feesAndTaxes money = -(fees + taxes)"), partMoney,
                            -(fees + taxes), FEES_AND_TAXES_MONEY_TOLERANCE,
                            String.format(Locale.US,
                                            "fork: the money behind accumulated.feesAndTaxes (the day changes no "
                                                            + "other part carries, INT-439); upstream column: minus the "
                                                            + "fees %.2f and taxes %.2f money lines; match within 1 unit; "
                                                            + "the index's own fees and taxes %.2f (rest %.2f: rounding "
                                                            + "and trade rates); cash currency gains in the forex part "
                                                            + "%.2f (money line cashCurrencyGains %.2f)",
                                            fees, taxes, ownFeesAndTaxes, partMoney + ownFeesAndTaxes, cashForex,
                                            rawValue(dto.getCashCurrencyGains())));
        }
    }

    private static void partsSumRow(Context ctx, Key key, double parts, double total, String note)
    {
        // |parts - total| <= 1e-9, no relative tolerance: the sum is exact to
        // floating precision
        ctx.rows.compareAbsolute(key, parts, total, PARTS_SUM_TOLERANCE,
                        note + String.format(Locale.US, "; parts - total = %.3e", parts - total));
    }

    private static double rawValue(MoneyValueDto value)
    {
        return value != null ? value.getRawValue() : 0;
    }

    private static long[] plus(long[] a, long[] b)
    {
        var result = new long[a.length];
        for (int i = 0; i < a.length; i++)
            result[i] = a[i] + b[i];
        return result;
    }

    private static void splitRow(Context ctx, Key key, double served, double mainRule, double canaryRule,
                    String moneyNote)
    {
        boolean canaryRuleHolds = RowCollector.matches(served, canaryRule, RowCollector.NONE);
        ctx.rows.compare(key, served, mainRule, RowCollector.NONE,
                        canaryRuleHolds ? ExpectedDeviation.ACCUMULATED_SPLIT_WITHOUT_FOREX : null,
                        String.format(Locale.US,
                                        "fork: served (canary rule recomputed %.6f); upstream column: main's money rule "
                                                        + "(forex included) over the CANARY's daily money series, growth "
                                                        + "weighted as the canary links it (INT-439; not what stable serves: "
                                                        + "stable chain-links each part and its own daily money has another "
                                                        + "currency part, INT-430); cause (a), the currency part counted "
                                                        + "twice, %+.4f pp%s",
                                        canaryRule, (served - mainRule) * 100, moneyNote));
    }

    private static long[] minus(long[] a, long[] b)
    {
        var result = new long[a.length];
        for (int i = 0; i < a.length; i++)
            result[i] = a[i] - b[i];
        return result;
    }

    private static double last(double[] values)
    {
        return values.length > 0 ? values[values.length - 1] : 0;
    }

    // ------------------------------------------------------------------
    // 3b. daily chart vs range: stable's rule (INT-434)
    // ------------------------------------------------------------------

    /** the chart's window: one year back from today, as the mobile 'Statement of Assets - Chart' (1Y) */
    static Interval dailyVsRangeWindow(LocalDate today)
    {
        return Interval.of(today.minusYears(1), today);
    }

    /**
     * The sample dates, spaced evenly as pp-web's Daily vs range card does:
     * the window start + round(days * i / count) for i = 1..count; the last
     * one is the end.
     */
    static List<LocalDate> dailyVsRangeSamples(Interval window, int count)
    {
        long total = java.time.temporal.ChronoUnit.DAYS.between(window.getStart(), window.getEnd());
        Set<LocalDate> days = new LinkedHashSet<>();
        for (int i = 1; i <= count; i++)
            days.add(window.getStart().plusDays(Math.round((double) total * i / count)));
        return new ArrayList<>(days);
    }

    /**
     * The rows of the section for the given window and a converter (for
     * tests: fixed exchange rates).
     */
    static List<CrossCheckRow> dailyVsRangeRows(Client client, CurrencyConverter converter, Interval window,
                    int sampleCount)
    {
        Context ctx = new Context("daily-vs-range", client, window.getEnd(), DEFAULT_TIMEOUT, converter);
        new CrossCheckService().dailyVsRange(ctx, window, sampleCount);
        return ctx.rows.getRows();
    }

    /**
     * Why stable's daily-accumulated unrealized differs from its own range
     * value (INT-434). For the chart's window and the sample dates, the
     * unrealized the way main's DailyCapitalGainsCalculation computes it
     * ({@link MainRuleDaily}, a faithful copy), then each cause switched to
     * the canary's behaviour in a fixed order: (a) the exchange rate of each
     * day, (b) G-C7, (c) G-C2 per-portfolio FIFO, (d) G-C3 order, (e) the
     * rate recorded on a transaction and short covers / shares held. The
     * reference is the canary's range value (FIFO over (start, D]), which
     * the canary's daily accumulation matches. A row is 'expected' when the
     * residual (reference - main's rule - the causes) is within 1 unit.
     * Diagnostics rows give each cause's contribution.
     */
    private void dailyVsRange(Context ctx, Interval window, int sampleCount)
    {
        // 1Y: the unrealized series only (INT-434; the rows pp-web's card reads)
        dailyVsRange(ctx, window, dailyVsRangeSamples(window, sampleCount), "", List.of(SERIES_UNREALIZED));
    }

    private static final String SERIES_REALIZED = "realized";
    private static final String SERIES_UNREALIZED = "unrealized";
    private static final String SERIES_TOTAL = "total";

    /** YTD (INT-437): from the last day of the previous year to today, as the mobile chart's YTD */
    static Interval dailyVsRangeYtdWindow(LocalDate today)
    {
        return Interval.of(LocalDate.of(today.getYear() - 1, 12, 31), today);
    }

    /** YTD sample dates: the evenly spaced ones plus January 1 and 2 (the year boundary) and the end */
    static List<LocalDate> dailyVsRangeYtdSamples(Interval window, int count)
    {
        Set<LocalDate> days = new java.util.TreeSet<>(dailyVsRangeSamples(window, count));
        for (int d = 1; d <= 2; d++)
        {
            LocalDate day = LocalDate.of(window.getEnd().getYear(), 1, d);
            if (day.isAfter(window.getStart()) && !day.isAfter(window.getEnd()))
                days.add(day);
        }
        days.add(window.getEnd());
        return new ArrayList<>(days);
    }

    /**
     * The rows of the YTD section for a converter (tests: fixed rates):
     * realized, unrealized and total.
     */
    static List<CrossCheckRow> dailyVsRangeYtdRows(Client client, CurrencyConverter converter, Interval window,
                    int sampleCount)
    {
        Context ctx = new Context("daily-vs-range-ytd", client, window.getEnd(), DEFAULT_TIMEOUT, converter);
        new CrossCheckService().dailyVsRange(ctx, window, dailyVsRangeYtdSamples(window, sampleCount), "YTD ",
                        List.of(SERIES_REALIZED, SERIES_UNREALIZED, SERIES_TOTAL));
        return ctx.rows.getRows();
    }

    private void dailyVsRange(Context ctx, Interval window, List<LocalDate> samples, String prefix,
                    List<String> seriesNames)
    {
        String area = AREA_DAILY_VS_RANGE;
        Client client = ctx.client;
        Set<LocalDate> sampleSet = new LinkedHashSet<>(samples);
        String period = prefix + window.getStart() + ".." + window.getEnd();

        // the canary's own daily accumulation over the same window
        DailyCapitalGainsCalculation canaryDaily = new DailyCapitalGainsCalculation(client, ctx.converter, window);
        canaryDaily.calculate();

        // main's rule, then each cause switched to the canary's, cumulatively
        MainRuleDaily.Cause[] causes = MainRuleDaily.Cause.values();
        List<Map<LocalDate, long[]>> steps = new ArrayList<>();
        Set<MainRuleDaily.Cause> switched = EnumSet.noneOf(MainRuleDaily.Cause.class);
        steps.add(new MainRuleDaily(client, ctx.converter, window, switched).accumulated(sampleSet));
        for (MainRuleDaily.Cause cause : causes)
        {
            if (ctx.expired(area + ": cause " + cause))
                return;
            switched.add(cause);
            steps.add(new MainRuleDaily(client, ctx.converter, window, switched).accumulated(sampleSet));
        }

        for (LocalDate day : samples)
        {
            if (ctx.expired(area + ": " + day + " and later days"))
                return;

            Gains rangeGains = day.isAfter(window.getStart())
                            ? Gains.of(LazySecurityPerformanceSnapshot.create(client, ctx.converter,
                                            Interval.of(window.getStart(), day)), CostMethod.FIFO)
                            : null;

            for (String series : seriesNames)
            {
                java.util.function.Function<long[], Long> pick = switch (series)
                {
                    case SERIES_REALIZED -> v -> v[0];
                    case SERIES_UNREALIZED -> v -> v[1];
                    default -> v -> v[0] + v[1];
                };
                double range = rangeGains == null ? 0
                                : switch (series)
                                {
                                    case SERIES_REALIZED -> rangeGains.realizedAmount();
                                    case SERIES_UNREALIZED -> rangeGains.unrealizedAmount();
                                    default -> rangeGains.realizedAmount() + rangeGains.unrealizedAmount();
                                };
                double canaryAccumulated = switch (series)
                {
                    case SERIES_REALIZED -> amount(canaryDaily.getTotalRealizedGainsUpTo(day));
                    case SERIES_UNREALIZED -> amount(canaryDaily.getTotalUnrealizedGainsUpTo(day));
                    default -> amount(canaryDaily.getTotalRealizedGainsUpTo(day))
                                    + amount(canaryDaily.getTotalUnrealizedGainsUpTo(day));
                };
                java.util.function.IntFunction<Double> at = i -> pick.apply(steps.get(i).get(day))
                                / (double) Values.Amount.divider();

                Key key = new Key(area, null, "portfolio", prefix + series + ": main's rule vs the canary's range",
                                day.toString());
                Key canaryKey = new Key(area, null, "portfolio",
                                prefix + series + ": canary daily accumulated vs range", day.toString());

                double mainRule = at.apply(0);
                double afterCauses = at.apply(steps.size() - 1);
                double residual = range - afterCauses;
                boolean explained = RowCollector.matches(afterCauses, range, 1.0);

                StringBuilder note = new StringBuilder();
                note.append(String.format(Locale.US, "main's rule %.2f", mainRule));
                for (int i = 0; i < causes.length; i++)
                    note.append(String.format(Locale.US, "; %s %+.2f", causes[i].description(),
                                    at.apply(i + 1) - at.apply(i)));
                note.append(String.format(Locale.US, "; = %.2f; residual vs the canary's range %.2f", afterCauses,
                                residual));
                if (!explained)
                    note.append(" - NOT EXPLAINED by the listed causes: a cause is missing (see the residual)");
                ctx.rows.compare(key, mainRule, range, RowCollector.CENTS,
                                explained ? ExpectedDeviation.DAILY_VS_RANGE_STABLE_RULE : null, note.toString());

                ctx.rows.compare(canaryKey, canaryAccumulated, range, RowCollector.CENTS, null,
                                "fork: the canary's DailyCapitalGainsCalculation accumulated over the window; upstream: "
                                                + "FIFO over (" + window.getStart() + ", D]");

                for (int i = 0; i < causes.length; i++)
                    ctx.rows.noUpstreamEquivalent(
                                    new Key(AREA_DIAGNOSTICS, null, "portfolio",
                                                    prefix + "dailyVsRange cause " + causes[i].name()
                                                                    + (prefix.isEmpty() ? "" : " (" + series + ")"),
                                                    day.toString() + " (" + period + ")"),
                                    at.apply(i + 1) - at.apply(i),
                                    "contribution of " + causes[i].description() + " to stable's daily-accumulated "
                                                    + series + " (switched on cumulatively, in this order)");
                ctx.rows.noUpstreamEquivalent(
                                new Key(AREA_DIAGNOSTICS, null, "portfolio",
                                                prefix + "dailyVsRange residual"
                                                                + (prefix.isEmpty() ? "" : " (" + series + ")"),
                                                day.toString() + " (" + period + ")"),
                                residual, "the canary's range value minus main's rule and all causes");
            }
        }
    }

    // ------------------------------------------------------------------
    // 4. widgets
    // ------------------------------------------------------------------

    /** upstream formulas of the desktop's indicator widgets (WidgetFactory) */
    private static final Map<String, java.util.function.Function<PerformanceIndex, Double>> INDICATORS = new HashMap<>();

    static
    {
        INDICATORS.put("TOTAL_SUM", index -> last(index.getTotals()) / Values.Amount.divider());
        INDICATORS.put("TTWROR", PerformanceIndex::getFinalAccumulatedPercentage);
        INDICATORS.put("TTWROR_ANNUALIZED", PerformanceIndex::getFinalAccumulatedAnnualizedPercentage);
        INDICATORS.put("IRR", PerformanceIndex::getPerformanceIRR);
        INDICATORS.put("ABSOLUTE_CHANGE", index -> {
            long[] t = index.getTotals();
            return (t[t.length - 1] - t[0]) / Values.Amount.divider();
        });
        INDICATORS.put("DELTA", index -> last(index.calculateDelta()) / Values.Amount.divider());
        INDICATORS.put("ABSOLUTE_DELTA", index -> last(index.calculateAbsoluteDelta()) / Values.Amount.divider());
        INDICATORS.put("SAVINGS", index -> sumFromSecond(index.getTransferals()) / Values.Amount.divider());
        INDICATORS.put("INVESTED_CAPITAL", index -> last(index.calculateInvestedCapital()) / Values.Amount.divider());
        INDICATORS.put("ABSOLUTE_INVESTED_CAPITAL",
                        index -> last(index.calculateAbsoluteInvestedCapital()) / Values.Amount.divider());
        INDICATORS.put("MAXDRAWDOWN", index -> index.getDrawdown().getMaxDrawdown());
        INDICATORS.put("VOLATILITY", index -> index.getVolatility().getStandardDeviation());
        INDICATORS.put("SEMIVOLATILITY", index -> index.getVolatility().getSemiDeviation());
    }

    private static long last(long[] values)
    {
        return values == null || values.length == 0 ? 0 : values[values.length - 1];
    }

    private static Double rawNumber(Object value)
    {
        if (value instanceof Money money)
            return amount(money);
        if (value instanceof Number n)
            return n.doubleValue();
        return null;
    }

    private void widgets(Context ctx, String defaultPeriodCode)
    {
        String area = AREA_WIDGETS;
        Client client = ctx.client;

        // the desktop's data series and the cache that computes them; the
        // series sets are built on the UI thread (they read system colors)
        Map<DataSeries.UseCase, DataSeriesSet> sets = new HashMap<>();
        DataSeriesCache upstreamCache = new DataSeriesCache(client, ctx.factory);
        java.util.function.Function<DataSeries.UseCase, DataSeriesSet> setFor = useCase -> sets.computeIfAbsent(
                        useCase, u -> UI.sync(() -> new DataSeriesSet(client,
                                        new org.eclipse.jface.preference.PreferenceStore(), u)));

        WidgetDataService widgetDataService = new WidgetDataService();
        int count = 0;
        // the prices the upstream cache was filled with: a widget that is run
        // again after a price change must not reuse indices of older prices
        List<Map<Security, String>> cachePrices = new ArrayList<>(List.of(priceStates(client)));

        for (Dashboard dashboard : client.getDashboards().toList())
        {
            int columnIndex = 0;
            for (Dashboard.Column column : dashboard.getColumns())
            {
                int widgetIndex = 0;
                for (Dashboard.Widget widget : column.getWidgets())
                {
                    String uuid = dashboard.getId() + "/" + columnIndex + "/" + widgetIndex++;
                    String name = dashboard.getName() + " / " + widget.getLabel();
                    String configured = widget.getConfiguration().get(Dashboard.Config.REPORTING_PERIOD.name());
                    String periodCode = configured != null && !configured.isBlank() ? configured : defaultPeriodCode;
                    Key key = new Key(area, uuid, name, widget.getType(), periodCode);

                    if (++count > MAX_WIDGETS)
                    {
                        ctx.skipped.add(area + ": widgets after the first " + MAX_WIDGETS);
                        return;
                    }
                    if (ctx.expired(area + ": " + name + " and later widgets"))
                        return;

                    atOnePriceMoment(ctx, area + " " + name, () -> {
                        Map<Security, String> prices = priceStates(client);
                        if (!prices.equals(cachePrices.get(0)))
                        {
                            upstreamCache.clear();
                            cachePrices.set(0, prices);
                        }
                        try
                        {
                            Map<String, Object> data = widgetDataService.getWidgetData(widget, client, periodCode);
                            widget(ctx, key, widget, data, periodCode, setFor, upstreamCache);
                        }
                        catch (RuntimeException e)
                        {
                            ctx.rows.error(key, e.toString());
                        }
                    });
                }
                columnIndex++;
            }
        }
    }

    private void widget(Context ctx, Key key, Dashboard.Widget widget, Map<String, Object> data, String periodCode,
                    java.util.function.Function<DataSeries.UseCase, DataSeriesSet> setFor, DataSeriesCache cache)
    {
        if (data == null)
        {
            ctx.rows.error(key, "no widget data");
            return;
        }
        if (data.get("error") != null || (data.get("message") != null && data.get("type") == null))
        {
            ctx.rows.error(key, "fork widget data: " + (data.get("error") != null ? data.get("error")
                            : data.get("message")));
            return;
        }

        Object type = data.get("type");
        if ("indicator".equals(type))
            indicatorWidget(ctx, key, widget, data, periodCode, setFor, cache);
        else if ("performanceCalculation".equals(type))
            calculationWidget(ctx, key, widget, data, setFor, cache);
        else if ("chart".equals(type))
            chartWidget(ctx, key, data, setFor, cache);
        else if ("taxonomyChart".equals(type) || "rebalancingChart".equals(type))
            taxonomyWidget(ctx, key, widget, data, "rebalancingChart".equals(type));
        else
            ctx.rows.noUpstreamEquivalent(key, null, "widget type " + widget.getType() + " ("
                            + type + ") has no calculated value the cross-check compares");
    }

    private void indicatorWidget(Context ctx, Key key, Dashboard.Widget widget, Map<String, Object> data,
                    String periodCode, java.util.function.Function<DataSeries.UseCase, DataSeriesSet> setFor,
                    DataSeriesCache cache)
    {
        Double fork = rawNumber(data.get("rawValue"));
        var formula = INDICATORS.get(widget.getType());
        if (formula == null)
        {
            ctx.rows.noUpstreamEquivalent(key, fork,
                            "the cross-check has no upstream formula for indicator " + widget.getType());
            return;
        }

        DataSeries series = widgetSeries(widget, setFor);
        if (series == null)
        {
            ctx.rows.error(key, "no data series");
            return;
        }

        Interval interval;
        try
        {
            interval = ReportingPeriod.from(periodCode).toInterval(ctx.today);
        }
        catch (java.io.IOException e)
        {
            ctx.rows.error(key, "invalid reporting period " + periodCode + ": " + e.getMessage());
            return;
        }
        Double upstream = formula.apply(cache.lookup(series, interval));
        boolean money = data.get("rawValue") instanceof Money;
        ctx.rows.compare(key.withField(widget.getType() + " [" + series.getLabel() + "]"), fork, upstream,
                        money ? RowCollector.CENTS : RowCollector.NONE);
    }

    private static Interval intervalOf(Object reportingPeriod)
    {
        if (reportingPeriod instanceof Map<?, ?> m && m.get("start") != null && m.get("end") != null)
            return Interval.of(LocalDate.parse(m.get("start").toString()), LocalDate.parse(m.get("end").toString()));
        throw new IllegalStateException("widget data has no reportingPeriod");
    }

    /**
     * The data series of a widget as the fork's *WidgetData resolve it (the
     * configured DATA_SERIES, else the first client series of the desktop's
     * RETURN_VOLATILITY set, as DashboardData uses it).
     */
    private static DataSeries widgetSeries(Dashboard.Widget widget,
                    java.util.function.Function<DataSeries.UseCase, DataSeriesSet> setFor)
    {
        DataSeriesSet set = setFor.apply(DataSeries.UseCase.RETURN_VOLATILITY);
        String seriesUuid = widget.getConfiguration().get(Dashboard.Config.DATA_SERIES.name());
        DataSeries series = seriesUuid != null && !seriesUuid.isEmpty() ? set.lookup(seriesUuid) : null;
        if (series == null)
            series = set.getAvailableSeries().stream().filter(ds -> ds.getType() == DataSeries.Type.CLIENT)
                            .findFirst().orElse(null);
        return series;
    }

    /** per security, the positions of the widget's CAPITAL_GAINS and FOREX_CAPITAL_GAINS lines */
    private static Gains widgetUnrealizedPositions(Context ctx, Object categories, Set<String> labels)
    {
        Map<String, Security> byUuid = new HashMap<>();
        ctx.client.getSecurities().forEach(s -> byUuid.put(s.getUUID(), s));

        Map<Security, long[]> map = new HashMap<>();
        if (categories instanceof List<?> list)
            for (Object c : list)
                if (c instanceof Map<?, ?> m && labels.contains(String.valueOf(m.get("label")))
                                && m.get("positions") instanceof List<?> positions)
                    for (Object p : positions)
                        if (p instanceof Map<?, ?> pos && pos.get("rawValue") instanceof Number n
                                        && byUuid.get(String.valueOf(pos.get("securityUuid"))) != null)
                            map.computeIfAbsent(byUuid.get(String.valueOf(pos.get("securityUuid"))),
                                            x -> new long[4])[2] += n.longValue();
        return new Gains(map);
    }

    /** the market value per security of a client snapshot, as gains rows (unrealized part) */
    private static Gains holdings(ClientSnapshot snapshot)
    {
        Map<Security, long[]> map = new HashMap<>();
        snapshot.getPositionsByVehicle().forEach((vehicle, position) -> {
            if (vehicle instanceof Security security)
                map.computeIfAbsent(security, x -> new long[4])[2] += position.getValuation().getAmount();
        });
        return new Gains(map);
    }

    /**
     * The performance calculation widget vs upstream's engine. The upstream
     * side uses the widget's own data series (DataSeriesCache, as the
     * desktop's widget does): a widget on a pre-tax or filtered series values
     * a different client than the whole portfolio (INT-421 (c)).
     */
    private void calculationWidget(Context ctx, Key key, Dashboard.Widget widget, Map<String, Object> data,
                    java.util.function.Function<DataSeries.UseCase, DataSeriesSet> setFor, DataSeriesCache cache)
    {
        Interval interval = intervalOf(data.get("reportingPeriod"));
        boolean fifo = !"MOVING_AVERAGE".equals(data.get("costMethod"));
        CostMethod method = fifo ? CostMethod.FIFO : CostMethod.MOVING_AVERAGE;

        DataSeries series = widgetSeries(widget, setFor);
        ClientPerformanceSnapshot cps = series != null
                        ? cache.lookup(series, interval).getClientPerformanceSnapshot(fifo).orElse(null)
                        : null;
        String seriesNote = series != null ? "data series '" + series.getLabel() + "' (" + series.getType() + ")"
                        : "no data series";
        if (cps == null)
        {
            ctx.rows.noUpstreamEquivalent(key.withField("performanceCalculation"), null,
                            "the widget's " + seriesNote + " has no ClientPerformanceSnapshot");
            return;
        }
        // the client the widget's series values (the filtered client of a
        // pre-tax or client-filter series)
        Client seriesClient = cps.getClient();
        Gains up = Gains.of(LazySecurityPerformanceSnapshot.create(seriesClient, ctx.converter, interval), method);

        Map<String, Double> forkByLabel = new HashMap<>();
        if (data.get("categories") instanceof List<?> categories)
            for (Object c : categories)
                if (c instanceof Map<?, ?> m && m.get("label") != null && m.get("rawValue") instanceof Number n)
                    forkByLabel.put(m.get("label").toString(), n.doubleValue() / Values.Amount.divider());

        Key k = new Key(key.area(), key.itemUuid(), key.itemName(), null,
                        key.period() + " (" + interval.getStart() + ".." + interval.getEnd() + "] "
                                        + (fifo ? "FIFO" : "MOVING_AVERAGE"));

        String capitalGainsLabel = cps.getCategoryByType(CategoryType.CAPITAL_GAINS).getLabel();
        String forexLabel = cps.getCategoryByType(CategoryType.FOREX_CAPITAL_GAINS).getLabel();
        Set<String> compared = new TreeSet<>();

        for (CategoryType type : CategoryType.values())
        {
            if (type == CategoryType.FOREX_CAPITAL_GAINS)
                continue;
            String label = cps.getCategoryByType(type).getLabel();
            if (type == CategoryType.CAPITAL_GAINS)
            {
                if (!forkByLabel.containsKey(capitalGainsLabel))
                    continue;
                double fork = forkByLabel.get(capitalGainsLabel) + forkByLabel.getOrDefault(forexLabel, 0d);
                var row = ctx.rows.compare(k.withField("CAPITAL_GAINS + FOREX_CAPITAL_GAINS"), fork,
                                up.unrealizedAmount(), RowCollector.CENTS, null,
                                ExpectedDeviation.FOREX_SPLIT.getReason() + "; " + seriesNote);
                breakdown(ctx.rows, row, Part.UNREALIZED,
                                widgetUnrealizedPositions(ctx, data.get("categories"),
                                                Set.of(capitalGainsLabel, forexLabel)),
                                up, "the widget's CAPITAL_GAINS + FOREX_CAPITAL_GAINS positions",
                                "lazy records (" + method + ") of the " + seriesNote, Gains.of(cps).unrealizedAmount());
                compared.add(capitalGainsLabel);
                compared.add(forexLabel);
                continue;
            }
            if (type == CategoryType.REALIZED_CAPITAL_GAINS && forkByLabel.containsKey(label))
            {
                ctx.rows.compare(k.withField(type.name()), forkByLabel.get(label), up.realizedAmount(),
                                RowCollector.CENTS, null, seriesNote);
                compared.add(label);
                continue;
            }
            if (forkByLabel.containsKey(label))
            {
                var row = ctx.rows.compare(k.withField(type.name()), forkByLabel.get(label),
                                amount(cps.getValue(type)), RowCollector.CENTS, null, seriesNote);
                if (type == CategoryType.FINAL_VALUE && CrossCheckRow.MISMATCH.equals(row.getStatus()))
                {
                    // the widget's data has no per-security final values:
                    // these rows only compare the holdings of the widget's
                    // series with those of the whole client at the same end
                    // (a security set difference); the breakdown's sum and
                    // fresh rows don't apply, because their deltas are not
                    // the widget's difference
                    var wholeClient = ClientSnapshot.create(ctx.client, ctx.converter,
                                    cps.getEndClientSnapshot().getTime());
                    Gains seriesHoldings = holdings(cps.getEndClientSnapshot());
                    Gains wholeHoldings = holdings(wholeClient);
                    Set<Security> vehicles = new LinkedHashSet<>(seriesHoldings.bySecurity().keySet());
                    vehicles.addAll(wholeHoldings.bySecurity().keySet());
                    int listed = 0;
                    for (Security security : vehicles)
                    {
                        double inSeries = seriesHoldings.amount(Part.UNREALIZED, security);
                        double inWhole = wholeHoldings.amount(Part.UNREALIZED, security);
                        if (RowCollector.matches(inSeries, inWhole, RowCollector.NONE)
                                        || listed++ >= MAX_BREAKDOWN_ROWS)
                            continue;
                        ctx.rows.compare(new Key(AREA_DIAGNOSTICS, security.getUUID(), label(security),
                                        "FINAL_VALUE holding: widget's series vs the whole client", k.period()),
                                        inSeries, inWhole, RowCollector.CENTS, null,
                                        "a holding the widget's " + seriesNote + " values differently from the "
                                                        + "whole client at " + wholeClient.getTime());
                    }
                    ctx.rows.compare(new Key(AREA_DIAGNOSTICS, k.itemUuid(), k.itemName(),
                                    "FINAL_VALUE vs the whole client's assets", k.period()), forkByLabel.get(label),
                                    amount(wholeClient.getMonetaryAssets()), RowCollector.CENTS, null,
                                    "match: the widget's value is the whole client's, so the difference is "
                                                    + "between the whole client and the " + seriesNote
                                                    + "; mismatch: the widget values neither");
                }
                compared.add(label);
            }
        }

        Set<String> others = new TreeSet<>(forkByLabel.keySet());
        others.removeAll(compared);
        if (!others.isEmpty())
            ctx.rows.noUpstreamEquivalent(k.withField("layout lines"), null,
                            "lines of the widget's layout without a 1:1 upstream category: " + others);
    }

    private void chartWidget(Context ctx, Key key, Map<String, Object> data,
                    java.util.function.Function<DataSeries.UseCase, DataSeriesSet> setFor, DataSeriesCache cache)
    {
        Interval interval = intervalOf(data.get("reportingPeriod"));
        DataSeries.UseCase useCase = DataSeries.UseCase.valueOf(String.valueOf(data.get("useCase")));
        DataSeriesSet set = setFor.apply(useCase);

        if (!(data.get("series") instanceof List<?> seriesList))
            return;

        Gains fifoGains = null;

        for (Object o : seriesList)
        {
            if (!(o instanceof Map<?, ?> s))
                continue;
            String uuid = String.valueOf(s.get("uuid"));
            Key k = new Key(key.area(), key.itemUuid() + "#" + uuid, key.itemName() + " / " + s.get("label"),
                            "lastPoint", key.period() + " (" + interval.getStart() + ".." + interval.getEnd() + "]");

            Double fork = null;
            if (s.get("data") instanceof List<?> points && !points.isEmpty()
                            && points.get(points.size() - 1) instanceof Map<?, ?> p)
                fork = rawNumber(p.get("value"));

            DataSeries series = set.lookup(uuid);
            if (series == null)
            {
                ctx.rows.noUpstreamEquivalent(k, fork, "data series " + uuid + " not in the desktop's series set");
                continue;
            }

            PerformanceIndex index = cache.lookup(series, interval);
            if (useCase == DataSeries.UseCase.PERFORMANCE)
            {
                ctx.rows.compare(k, fork, index.getFinalAccumulatedPercentage(), RowCollector.NONE);
                continue;
            }

            Object instance = series.getInstance();
            ClientDataSeries aspect = instance instanceof DerivedDataSeries derived ? derived.getAspect()
                            : instance instanceof ClientDataSeries c ? c : null;

            if (aspect == null || series.getType() != DataSeries.Type.CLIENT
                            && series.getType() != DataSeries.Type.DERIVED_DATA_SERIES)
            {
                ctx.rows.compare(k, fork, last(index.getTotals()) / Values.Amount.divider(), RowCollector.CENTS);
                continue;
            }

            switch (aspect)
            {
                case CAPITAL_GAINS_ACCUMULATED, REALIZED_CAPITAL_GAINS_ACCUMULATED,
                                UNREALIZED_CAPITAL_GAINS_ACCUMULATED -> {
                    if (fifoGains == null)
                        fifoGains = Gains.of(LazySecurityPerformanceSnapshot.create(ctx.client, ctx.converter,
                                        interval), CostMethod.FIFO);
                    double up = switch (aspect)
                    {
                        case REALIZED_CAPITAL_GAINS_ACCUMULATED -> fifoGains.realizedAmount();
                        case UNREALIZED_CAPITAL_GAINS_ACCUMULATED -> fifoGains.unrealizedAmount();
                        default -> fifoGains.totalAmount();
                    };
                    ctx.rows.compare(k.withField("lastPoint " + aspect.name()), fork, up, RowCollector.CENTS, null,
                                    "fork: accumulated ClientIndex daily series; upstream: CapitalGainsCalculation (FIFO) over the chart period");
                }
                case CAPITAL_GAINS, REALIZED_CAPITAL_GAINS, UNREALIZED_CAPITAL_GAINS -> ctx.rows
                                .noUpstreamEquivalent(k.withField("lastPoint " + aspect.name()), fork,
                                                "per-day value of the fork's daily series; see area daily");
                default -> {
                    Double up = assetSeriesLast(aspect, index);
                    if (up == null)
                        ctx.rows.noUpstreamEquivalent(k.withField("lastPoint " + aspect.name()), fork,
                                        "the cross-check has no upstream formula for " + aspect);
                    else
                        ctx.rows.compare(k.withField("lastPoint " + aspect.name()), fork, up, RowCollector.CENTS);
                }
            }
        }
    }

    /** the desktop's statement-of-assets series, last point */
    private static Double assetSeriesLast(ClientDataSeries aspect, PerformanceIndex index)
    {
        long[] values = switch (aspect)
        {
            case TOTALS -> index.getTotals();
            case TRANSFERALS -> index.getTransferals();
            case INVESTED_CAPITAL -> index.calculateInvestedCapital();
            case ABSOLUTE_INVESTED_CAPITAL -> index.calculateAbsoluteInvestedCapital();
            case ABSOLUTE_DELTA -> index.calculateDelta();
            case ABSOLUTE_DELTA_ALL_RECORDS -> index.calculateAbsoluteDelta();
            case TAXES -> index.getTaxes();
            case DIVIDENDS -> index.getDividends();
            case INTEREST -> index.getInterest();
            case INTEREST_CHARGE -> index.getInterestCharge();
            case FEES -> index.getFees();
            default -> null;
        };
        if (values != null)
            return last(values) / Values.Amount.divider();

        long[] accumulate = switch (aspect)
        {
            case TRANSFERALS_ACCUMULATED -> index.getTransferals();
            case TAXES_ACCUMULATED -> index.getTaxes();
            case DIVIDENDS_ACCUMULATED -> index.getDividends();
            case INTEREST_ACCUMULATED -> index.getInterest();
            case INTEREST_CHARGE_ACCUMULATED -> index.getInterestCharge();
            case FEES_ACCUMULATED -> index.getFees();
            case EARNINGS_ACCUMULATED -> add(index.getDividends(), index.getInterest());
            default -> null;
        };
        if (accumulate != null)
        {
            double[] acc = ArraysUtil.accumulateAndToDouble(accumulate, Values.Amount.divider());
            return acc.length == 0 ? 0d : acc[acc.length - 1];
        }

        if (aspect == ClientDataSeries.EARNINGS)
            return last(add(index.getDividends(), index.getInterest())) / Values.Amount.divider();

        return null;
    }

    private static long[] add(long[] a, long[] b)
    {
        long[] answer = new long[a.length];
        for (int i = 0; i < a.length; i++)
            answer[i] = a[i] + b[i];
        return answer;
    }

    /**
     * The rows of one taxonomy or rebalancing chart widget for the given fork
     * widget data (for tests: the widget area otherwise needs the UI thread).
     */
    static List<CrossCheckRow> taxonomyWidgetRows(Client client, Dashboard.Widget widget, Map<String, Object> data,
                    boolean rebalancing)
    {
        Context ctx = new Context("taxonomy-widget", client, LocalDate.now(), DEFAULT_TIMEOUT);
        new CrossCheckService().taxonomyWidget(ctx,
                        new Key(AREA_WIDGETS, "widget", widget.getLabel(), widget.getType(), "today"), widget, data,
                        rebalancing);
        return ctx.rows.getRows();
    }

    private void taxonomyWidget(Context ctx, Key key, Dashboard.Widget widget, Map<String, Object> data,
                    boolean rebalancing)
    {
        String filter = widget.getConfiguration().get("CLIENT_FILTER");
        if (filter != null && !filter.isBlank())
        {
            ctx.rows.noUpstreamEquivalent(key, null, "widget uses a client filter, which the cross-check does not reproduce");
            return;
        }

        Object taxonomyId = data.get("taxonomyId");
        Taxonomy taxonomy = ctx.client.getTaxonomies().stream().filter(t -> t.getId().equals(taxonomyId))
                        .findFirst().orElse(null);
        if (taxonomy == null)
        {
            ctx.rows.error(key, "taxonomy " + taxonomyId + " not found");
            return;
        }

        // upstream: the desktop's TaxonomyModel, built here independently
        TaxonomyModel model = new TaxonomyModel(ctx.factory, ctx.client, taxonomy);
        Map<String, TaxonomyNode> byId = new HashMap<>();
        index(model.getVirtualRootNode(), byId);
        Map<String, TaxonomyNode> bySliceId = rebalancing ? Map.of()
                        : sliceIndex(model, !Boolean.FALSE.equals(data.get("includeUnassigned")),
                                        !Boolean.FALSE.equals(data.get("includeSecurities")));

        Key k = new Key(key.area(), key.itemUuid(), key.itemName() + " (" + taxonomy.getName() + ")", null,
                        "today");
        String listKey = rebalancing ? "categories" : "slices";
        if (!(data.get(listKey) instanceof List<?> list))
            return;

        for (Object o : list)
        {
            if (!(o instanceof Map<?, ?> m))
                continue;
            String id = String.valueOf(m.get("id"));
            String label = String.valueOf(m.get(rebalancing ? "name" : "label"));
            TaxonomyNode node = rebalancing ? byId.get(id) : bySliceId.get(id);
            Key row = new Key(k.area(), k.itemUuid() + "#" + id, k.itemName() + " / " + label, null, k.period());
            if (node == null)
            {
                ctx.rows.error(row.withField("actual"), "node " + id + " not in upstream's TaxonomyModel");
                continue;
            }
            ctx.rows.compare(row.withField("actual"), rawNumber(m.get(rebalancing ? "actualValue" : "value")),
                            amount(node.getActual()), RowCollector.CENTS);
            if (rebalancing)
                ctx.rows.compare(row.withField("target"), rawNumber(m.get("targetValue")),
                                node.getTarget() != null ? amount(node.getTarget()) : null, RowCollector.CENTS);
        }
    }

    /** by node id (the rebalancing chart's category id) */
    private static void index(TaxonomyNode node, Map<String, TaxonomyNode> byId)
    {
        byId.putIfAbsent(node.getId(), node);
        for (TaxonomyNode child : node.getChildren())
            index(child, byId);
    }

    /**
     * The taxonomy chart's slices by slice id, from upstream's
     * DonutChartBuilder#computeNodeList (the desktop's donut chart), with the
     * widget's flags. The slice id is the id of the pair's left node plus the
     * id of its right node. For a top-level classification without its
     * securities the builder pairs the node with itself (id + id), and
     * investment vehicles assigned several times are merged into a new node,
     * so the slices can't be found by walking the model's tree (INT-421 (a)).
     */
    static Map<String, TaxonomyNode> sliceIndex(TaxonomyModel model, boolean includeUnassigned,
                    boolean includeSecurities)
    {
        model.setExcludeUnassignedCategoryInCharts(!includeUnassigned);
        model.setExcludeSecuritiesInPieChart(!includeSecurities);

        Map<String, TaxonomyNode> answer = new HashMap<>();
        for (var pair : new DonutChartBuilder().computeNodeList(model))
            answer.putIfAbsent(pair.getLeft().getId() + pair.getRight().getId(), pair.getRight());
        return answer;
    }

    // ------------------------------------------------------------------
    // 5. options, earnings, accounts, taxonomies
    // ------------------------------------------------------------------

    private void options(Context ctx, List<CrossCheckPeriod> periods)
    {
        String area = AREA_OPTIONS;
        Client client = ctx.client;

        Map<String, PortfolioTransaction> portfolioTx = new HashMap<>();
        for (Portfolio p : client.getPortfolios())
            for (PortfolioTransaction t : p.getTransactions())
                portfolioTx.put(t.getUUID(), t);
        Map<String, AccountTransaction> accountTx = new HashMap<>();
        for (Account a : client.getAccounts())
            for (AccountTransaction t : a.getTransactions())
                accountTx.put(t.getUUID(), t);

        for (CrossCheckPeriod period : periods)
        {
            if (ctx.expired(area + ": " + period.label() + " and later periods"))
                return;

            Interval interval = period.interval();
            Key key = new Key(area, null, "options", null, period.label());

            Map<String, Object> served;
            try
            {
                served = mapEntity(new OptionsController().getOptionsEarnings(ctx.portfolioId,
                                interval.getStart().plusDays(1).toString(), interval.getEnd().toString()),
                                "GET options/earnings");
            }
            catch (RuntimeException e)
            {
                ctx.rows.error(key.withField("options/earnings"), e.getMessage());
                continue;
            }

            // upstream: the conversion upstream uses for the same
            // transactions (portfolio transactions with the transaction's
            // exchange rate, account transactions with the rate of the day)
            long upTotal = 0;
            long upFees = 0;
            int missing = 0;
            if (served.get("optionsEarnings") instanceof List<?> list)
            {
                for (Object o : list)
                {
                    if (!(o instanceof OptionTransactionDto dto))
                        continue;
                    PortfolioTransaction pt = portfolioTx.get(dto.getUuid());
                    AccountTransaction at = accountTx.get(dto.getUuid());
                    if (pt != null)
                    {
                        long value = pt.getMonetaryAmount(ctx.converter).getAmount();
                        upTotal += pt.getType() == PortfolioTransaction.Type.BUY ? -value : value;
                        upFees += pt.getUnitSum(Unit.Type.FEE, ctx.converter).getAmount();
                    }
                    else if (at != null)
                    {
                        long value = at.getMonetaryAmount().with(ctx.converter.at(at.getDateTime())).getAmount();
                        upTotal -= value;
                        upFees += value;
                    }
                    else
                    {
                        missing++;
                    }
                }
            }

            String note = missing > 0 ? missing + " served transactions not found in the client" : null;
            ctx.rows.compare(key.withField("totalAmountInBaseCurrency"),
                            toDouble((Number) served.get("totalAmountInBaseCurrency")),
                            upTotal / Values.Amount.divider(), RowCollector.CENTS, null, note);
            ctx.rows.compare(key.withField("totalFeesInBaseCurrency"),
                            toDouble((Number) served.get("totalFeesInBaseCurrency")), upFees / Values.Amount.divider(),
                            RowCollector.CENTS, null, note);
            ctx.rows.noUpstreamEquivalent(key.withField("totalContracts"),
                            toDouble((Number) served.get("totalContracts")),
                            "options contracts and option P&L by contract are fork-only");
        }
    }

    private void earnings(Context ctx, List<CrossCheckPeriod> periods)
    {
        String area = AREA_EARNINGS;
        Client client = ctx.client;

        for (CrossCheckPeriod period : periods)
        {
            if (ctx.expired(area + ": " + period.label() + " and later periods"))
                return;

            Interval interval = period.interval();
            Key key = new Key(area, null, "earnings", null, period.label());
            String start = interval.getStart().plusDays(1).toString();
            String end = interval.getEnd().toString();

            // upstream: the ClientIndex arrays (day rate), without day 0
            PerformanceIndex index = PerformanceIndex.forClient(client, ctx.converter, interval, new ArrayList<>());

            try
            {
                Map<String, Object> dividends = mapEntity(
                                new EarningController().getEarnings(ctx.portfolioId, start, end, "DIVIDENDS"),
                                "GET earnings?type=DIVIDENDS");
                ctx.rows.compare(key.withField("dividends"),
                                toDouble((Number) dividends.get("totalAmountInBaseCurrency")),
                                sumFromSecond(index.getDividends()) / Values.Amount.divider(), RowCollector.CENTS);

                Map<String, Object> interest = mapEntity(
                                new EarningController().getEarnings(ctx.portfolioId, start, end, "INTEREST"),
                                "GET earnings?type=INTEREST");
                double signed = 0;
                if (interest.get("earnings") instanceof List<?> list)
                    for (Object o : list)
                        if (o instanceof EarningsTransactionDto dto)
                            signed += "INTEREST_CHARGE".equals(dto.getType()) ? -dto.getAmountInBaseCurrency()
                                            : dto.getAmountInBaseCurrency();
                ctx.rows.compare(key.withField("interest"), signed,
                                sumFromSecond(index.getInterest()) / Values.Amount.divider(), RowCollector.CENTS, null,
                                "fork: INTEREST minus INTEREST_CHARGE items (the served total adds charges as positive)");
            }
            catch (RuntimeException e)
            {
                ctx.rows.error(key.withField("earnings"), e.getMessage());
            }
        }
    }

    private void accounts(Context ctx, List<CrossCheckPeriod> periods)
    {
        String area = AREA_ACCOUNTS;
        Client client = ctx.client;
        ClientSnapshot snapshot = ClientSnapshot.create(client, ctx.converter, ctx.today);

        try
        {
            Object list = mapEntity(new AccountsController().getAllAccounts(ctx.portfolioId), "GET accounts")
                            .get("accounts");
            Map<String, AccountDto> served = new HashMap<>();
            if (list instanceof List<?> l)
                for (Object o : l)
                    if (o instanceof AccountDto dto)
                        served.put(dto.getUuid(), dto);

            for (Account account : client.getAccounts())
            {
                Key key = new Key(area, account.getUUID(), account.getName(), null, "today");
                AccountDto dto = served.get(account.getUUID());
                if (dto == null)
                {
                    ctx.rows.error(key.withField("currentValue"), "account not served");
                    continue;
                }
                AccountSnapshot upstream = AccountSnapshot.create(account, ctx.converter, ctx.today);
                ctx.rows.compare(key.withField("currentValue"), dto.getCurrentValue(),
                                amount(upstream.getUnconvertedFunds()), RowCollector.CENTS);
                ctx.rows.compare(key.withField("currentValueInBaseCurrency"), dto.getCurrentValueInBaseCurrency(),
                                amount(upstream.getFunds()), RowCollector.CENTS);
            }
        }
        catch (RuntimeException e)
        {
            ctx.rows.error(new Key(area, null, null, "accounts", "today"), e.getMessage());
        }

        try
        {
            Object list = mapEntity(new SecurityAccountsController().getAllSecurityAccounts(ctx.portfolioId),
                            "GET securityaccounts").get("securityAccounts");
            Map<String, PortfolioDto> served = new HashMap<>();
            if (list instanceof List<?> l)
                for (Object o : l)
                    if (o instanceof PortfolioDto dto)
                        served.put(dto.getUuid(), dto);

            for (PortfolioSnapshot ps : snapshot.getPortfolios())
            {
                Portfolio portfolio = ps.getPortfolio();
                Key key = new Key(area, portfolio.getUUID(), portfolio.getName(), "securityAccount.currentValue",
                                "today");
                PortfolioDto dto = served.get(portfolio.getUUID());
                ctx.rows.compare(key, dto != null ? dto.getCurrentValue() : null, amount(ps.getValue()),
                                RowCollector.CENTS);
            }
        }
        catch (RuntimeException e)
        {
            ctx.rows.error(new Key(area, null, null, "securityaccounts", "today"), e.getMessage());
        }

        try
        {
            Map<String, Object> total = mapEntity(new PortfolioController().getTotalValue(ctx.portfolioId),
                            "GET totalValue");
            PerformanceIndex index = PerformanceIndex.forClient(client, ctx.converter,
                            Interval.of(ctx.today.minusDays(1), ctx.today), new ArrayList<>());
            ctx.rows.compare(new Key(area, null, "portfolio", "totalValue", "today"),
                            toDouble((Number) total.get("totalValue")), last(index.getTotals()) / Values.Amount.divider(),
                            RowCollector.WHOLE, null,
                            "fork: served in whole currency units; upstream: PerformanceIndex totals of today");
        }
        catch (RuntimeException e)
        {
            ctx.rows.error(new Key(area, null, "portfolio", "totalValue", "today"), e.getMessage());
        }

        accountsSumRows(ctx, periods);
    }

    /**
     * INT-424: securities accounts + cash accounts against the client total
     * today and at the day-end of each period, and the short positions
     * (shares &lt; 0) of each securities account today, where the fork (0) and
     * upstream (shares × price) value differently.
     */
    private static void accountsSumRows(Context ctx, List<CrossCheckPeriod> periods)
    {
        Map<LocalDate, String> dates = new LinkedHashMap<>();
        dates.put(ctx.today, "today");
        for (CrossCheckPeriod period : periods)
        {
            LocalDate end = period.interval().getEnd().isAfter(ctx.today) ? ctx.today : period.interval().getEnd();
            dates.merge(end, period.label() + " day-end", (a, b) -> a + ", " + b);
        }

        for (var entry : dates.entrySet())
        {
            if (ctx.expired(AREA_ACCOUNTS + ": accounts + cash vs client total on " + entry.getKey()))
                return;
            try
            {
                AccountsSumCheck.sumRow(ctx.rows, ctx.client, ctx.converter, entry.getKey(), entry.getValue());
            }
            catch (RuntimeException e)
            {
                ctx.rows.error(new Key(AREA_ACCOUNTS, null, "portfolio",
                                "securities accounts + cash accounts vs client total", entry.getValue()),
                                e.getMessage());
            }
        }

        try
        {
            AccountsSumCheck.upstreamRuleRow(ctx.rows, ctx.client, ctx.converter, ctx.today, "today");
        }
        catch (RuntimeException e)
        {
            ctx.rows.error(new Key(AREA_ACCOUNTS, null, "portfolio",
                            "totalValue vs the client total by upstream's short rule", "today"), e.getMessage());
        }

        try
        {
            AccountsSumCheck.shortPositionRows(ctx.rows, ctx.client, ctx.converter, ctx.today, "today");
        }
        catch (RuntimeException e)
        {
            ctx.rows.error(new Key(AREA_DIAGNOSTICS, null, "portfolio", "short positions", "today"), e.getMessage());
        }
    }

    private void taxonomies(Context ctx)
    {
        String area = AREA_TAXONOMIES;
        Client client = ctx.client;
        ClientSnapshot snapshot = ClientSnapshot.create(client, ctx.converter, ctx.today);

        for (Taxonomy taxonomy : client.getTaxonomies())
        {
            if (ctx.expired(area + ": " + taxonomy.getName() + " and later taxonomies"))
                return;

            Key key = new Key(area, taxonomy.getId(), taxonomy.getName(), "dca.totalValue", "today");
            try
            {
                Map<String, Object> served = mapEntity(
                                new TaxonomiesController().getTaxonomyDca(ctx.portfolioId, taxonomy.getId(), null),
                                "GET taxonomies/dca");

                // upstream: GroupByTaxonomy (core), assigned part
                var grouped = snapshot.groupByTaxonomy(taxonomy);
                long unassigned = grouped.getCategories()
                                .filter(c -> Classification.UNASSIGNED_ID.equals(c.getClassification().getId()))
                                .map(AssetCategory::getValuation).mapToLong(Money::getAmount).sum();
                ctx.rows.compare(key, toDouble((Number) served.get("totalValue")),
                                (grouped.getValuation().getAmount() - unassigned) / Values.Amount.divider(),
                                RowCollector.CENTS, null,
                                "fork: TaxonomyModel classification root; upstream: GroupByTaxonomy without unassigned");
            }
            catch (RuntimeException e)
            {
                ctx.rows.error(key, e.getMessage());
            }
        }
    }
}
