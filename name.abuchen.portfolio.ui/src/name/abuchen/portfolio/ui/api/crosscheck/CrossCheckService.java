package name.abuchen.portfolio.ui.api.crosscheck;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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

    public static final List<String> AREAS = List.of(AREA_SECURITIES, AREA_PERFORMANCE, AREA_DAILY, AREA_WIDGETS,
                    AREA_OPTIONS, AREA_EARNINGS, AREA_ACCOUNTS, AREA_TAXONOMIES);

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
        boolean timedOut;

        Context(String portfolioId, Client client, LocalDate today, Duration timeout)
        {
            this.portfolioId = portfolioId;
            this.client = client;
            this.factory = new ExchangeRateProviderFactory(client);
            this.converter = new CurrencyConverterImpl(factory, client.getBaseCurrency());
            this.today = today;
            this.deadline = System.nanoTime() + timeout.toNanos();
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
        runArea(ctx, areas, AREA_DAILY, () -> daily(ctx, dailySamples));
        runArea(ctx, areas, AREA_WIDGETS, () -> widgets(ctx, widgetPeriodCode));
        runArea(ctx, areas, AREA_OPTIONS, () -> options(ctx, periods));
        runArea(ctx, areas, AREA_EARNINGS, () -> earnings(ctx, periods));
        runArea(ctx, areas, AREA_ACCOUNTS, () -> accounts(ctx));
        runArea(ctx, areas, AREA_TAXONOMIES, () -> taxonomies(ctx));

        List<CrossCheckRow> rows = ctx.rows.getRows();

        Map<String, Long> summary = new LinkedHashMap<>();
        for (String status : List.of(CrossCheckRow.MATCH, CrossCheckRow.EXPECTED, CrossCheckRow.MISMATCH,
                        CrossCheckRow.NO_UPSTREAM_EQUIVALENT, CrossCheckRow.ERROR))
            summary.put(status, rows.stream().filter(r -> status.equals(r.getStatus())).count());
        summary.put("total", (long) rows.size());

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
            String a = area.trim().toLowerCase();
            if (!AREAS.contains(a))
                throw new IllegalArgumentException("Unknown area: " + area + " (known: " + AREAS + ")");
            answer.add(a);
        }
        return answer;
    }

    private static void runArea(Context ctx, Set<String> areas, String area, Runnable task)
    {
        if (!areas.contains(area))
            return;
        if (ctx.expired(area))
            return;
        try
        {
            task.run();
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
        REALIZED, UNREALIZED, TOTAL, FOREX, UNREALIZED_FOREX, UNREALIZED_WITHOUT_FOREX;

        long of(long[] a)
        {
            return switch (this)
            {
                case REALIZED -> a[0];
                case UNREALIZED -> a[2];
                case TOTAL -> a[0] + a[2];
                case FOREX -> a[1] + a[3];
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
        Client client = ctx.client;

        for (CrossCheckPeriod period : periods)
        {
            if (ctx.expired(area + ": " + period.label() + " and later periods"))
                return;

            Interval interval = period.interval();
            Key key = new Key(area, null, "portfolio", null, period.label());

            var upstreamRecords = LazySecurityPerformanceSnapshot.create(client, ctx.converter, interval);
            var shorts = ShortActivity.analyze(client, interval);
            Set<Security> shortSecurities = securitiesWith(shorts, ShortActivity::hadShort);
            Set<Security> crossSecurities = securitiesWith(shorts, ShortActivity::crossPortfolio);
            Set<Security> coveredSecurities = securitiesWith(shorts, ShortActivity::coveredInside);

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

                ctx.rows.compare(key.withField(prefix + "unrealizedCapitalGains"), forkUnrealized,
                                up.unrealizedAmount(), 2 * RowCollector.WHOLE,
                                scoped(forkUnrealized, up.unrealizedAmount(), 2 * RowCollector.WHOLE, Part.UNREALIZED,
                                                forkParts, up, shortSplit),
                                "fork: CAPITAL_GAINS + FOREX_CAPITAL_GAINS (forex split); upstream: sum of the lazy records");
                ctx.rows.compare(key.withField(prefix + "capitalGainsWithoutForex"), forkCapitalGains,
                                up.amount(Part.UNREALIZED_WITHOUT_FOREX), RowCollector.WHOLE,
                                unrealizedSumMatches ? ExpectedDeviation.FOREX_SPLIT : null, null);
                ctx.rows.compare(key.withField(prefix + "forexCapitalGains"), forkForex,
                                up.amount(Part.UNREALIZED_FOREX), RowCollector.WHOLE,
                                unrealizedSumMatches ? ExpectedDeviation.FOREX_SPLIT : null, null);
                ctx.rows.compare(key.withField(prefix + "realizedCapitalGains"), forkRealized, up.realizedAmount(),
                                RowCollector.WHOLE, scoped(sum(forkRealized), up.realizedAmount(), RowCollector.WHOLE,
                                                Part.REALIZED, forkParts, up, shortSplit),
                                null);
                ctx.rows.compare(key.withField(prefix + "totalCapitalGains"), forkUnrealized + sum(forkRealized),
                                up.totalAmount(), 3 * RowCollector.WHOLE);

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
                    }

                    // the fork's daily series (DailyCapitalGainsCalculation)
                    // summed over the period vs upstream's FIFO
                    Candidate cross = new Candidate(ExpectedDeviation.SHORT_CROSS_PORTFOLIO, crossSecurities, true);
                    Candidate split = new Candidate(ExpectedDeviation.SHORT_SELLING_SPLIT, shortSecurities,
                                    seriesTotalMatches);
                    String note = "fork: ClientIndex daily series (DailyCapitalGainsCalculation); upstream: CapitalGainsCalculation (FIFO)";
                    ctx.rows.compare(key.withField("dailySeries.realizedCapitalGains"), seriesRealized,
                                    up.realizedAmount(), RowCollector.CENTS,
                                    scoped(seriesRealized, up.realizedAmount(), RowCollector.CENTS, Part.REALIZED,
                                                    seriesParts, up, cross, split),
                                    note);
                    ctx.rows.compare(key.withField("dailySeries.unrealizedCapitalGains"), seriesUnrealized,
                                    up.unrealizedAmount(), RowCollector.CENTS,
                                    scoped(seriesUnrealized, up.unrealizedAmount(), RowCollector.CENTS,
                                                    Part.UNREALIZED, seriesParts, up, cross, split),
                                    note);
                    ctx.rows.compare(key.withField("dailySeries.totalCapitalGains"), seriesRealized + seriesUnrealized,
                                    up.totalAmount(), 2 * RowCollector.CENTS,
                                    scoped(seriesRealized + seriesUnrealized, up.totalAmount(),
                                                    2 * RowCollector.CENTS, Part.TOTAL, seriesParts, up, cross),
                                    note);
                }
                else
                {
                    // the daily series books a cover like FIFO; moving
                    // average books it as a lot (documented fork-internal
                    // difference). Expected only if the series matched
                    // upstream's FIFO total and the rest of the portfolio,
                    // without the covered shorts, matches moving average.
                    double seriesTotal = seriesRealized + seriesUnrealized;
                    ExpectedDeviation expected = scoped(seriesTotal, up.totalAmount(), 2 * RowCollector.CENTS,
                                    Part.TOTAL, seriesParts, up,
                                    new Candidate(ExpectedDeviation.SHORT_COVER_MOVING_AVERAGE, coveredSecurities,
                                                    seriesTotalMatches),
                                    new Candidate(ExpectedDeviation.SHORT_CROSS_PORTFOLIO, crossSecurities, true));
                    ctx.rows.compare(key.withField("dailySeries.totalCapitalGainsVsMovingAverage"), seriesTotal,
                                    up.totalAmount(), 2 * RowCollector.CENTS, expected,
                                    "fork: ClientIndex daily series (FIFO-like); upstream: CapitalGainsCalculationMovingAverage total");
                }
            }
        }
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
                        + (foreignSecurities ? "; the daily series values holdings at the rate of the window end"
                                        + " (UPSTREAM-SYNC-NOTES observation)" : "");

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
            ctx.rows.compare(key.withField("forexGains"), forkForex, up.forexAmount(), RowCollector.CENTS,
                            scoped(forkForex, up.forexAmount(), RowCollector.CENTS, Part.FOREX, forkParts, up, cross,
                                            split),
                            note);
            ctx.rows.compare(key.withField("totalCapitalGains"), forkRealized + forkUnrealized, up.totalAmount(),
                            2 * RowCollector.CENTS, scoped(forkRealized + forkUnrealized, up.totalAmount(),
                                            2 * RowCollector.CENTS, Part.TOTAL, forkParts, up, cross),
                            note);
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

                    try
                    {
                        Map<String, Object> data = widgetDataService.getWidgetData(widget, client, periodCode);
                        widget(ctx, key, widget, data, periodCode, setFor, upstreamCache);
                    }
                    catch (RuntimeException e)
                    {
                        ctx.rows.error(key, e.toString());
                    }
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
            calculationWidget(ctx, key, data);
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

        DataSeriesSet set = setFor.apply(DataSeries.UseCase.RETURN_VOLATILITY);
        String seriesUuid = widget.getConfiguration().get(Dashboard.Config.DATA_SERIES.name());
        DataSeries series = seriesUuid != null && !seriesUuid.isEmpty() ? set.lookup(seriesUuid) : null;
        if (series == null)
            series = set.getAvailableSeries().stream().filter(ds -> ds.getType() == DataSeries.Type.CLIENT)
                            .findFirst().orElse(null);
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

    private void calculationWidget(Context ctx, Key key, Map<String, Object> data)
    {
        Interval interval = intervalOf(data.get("reportingPeriod"));
        boolean fifo = !"MOVING_AVERAGE".equals(data.get("costMethod"));
        var cps = new ClientPerformanceSnapshot(ctx.client, ctx.converter, interval, fifo);
        Gains up = Gains.of(LazySecurityPerformanceSnapshot.create(ctx.client, ctx.converter, interval),
                        fifo ? CostMethod.FIFO : CostMethod.MOVING_AVERAGE);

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
                ctx.rows.compare(k.withField("CAPITAL_GAINS + FOREX_CAPITAL_GAINS"), fork, up.unrealizedAmount(),
                                RowCollector.CENTS, null, ExpectedDeviation.FOREX_SPLIT.getReason());
                compared.add(capitalGainsLabel);
                compared.add(forexLabel);
                continue;
            }
            if (type == CategoryType.REALIZED_CAPITAL_GAINS && forkByLabel.containsKey(label))
            {
                ctx.rows.compare(k.withField(type.name()), forkByLabel.get(label), up.realizedAmount(),
                                RowCollector.CENTS);
                compared.add(label);
                continue;
            }
            if (forkByLabel.containsKey(label))
            {
                ctx.rows.compare(k.withField(type.name()), forkByLabel.get(label), amount(cps.getValue(type)),
                                RowCollector.CENTS);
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
        Map<String, TaxonomyNode> byPairId = new HashMap<>();
        index(model.getVirtualRootNode(), byId, byPairId);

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
            TaxonomyNode node = rebalancing ? byId.get(id) : byPairId.get(id);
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

    /** by node id, and by parent id + child id (the taxonomy chart's slice id) */
    private static void index(TaxonomyNode node, Map<String, TaxonomyNode> byId, Map<String, TaxonomyNode> byPairId)
    {
        byId.putIfAbsent(node.getId(), node);
        for (TaxonomyNode child : node.getChildren())
        {
            byPairId.putIfAbsent(node.getId() + child.getId(), child);
            index(child, byId, byPairId);
        }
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

    private void accounts(Context ctx)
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
