package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ClientFactory;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot.CategoryType;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.trades.Trade;
import name.abuchen.portfolio.snapshot.trades.TradeCollector;
import name.abuchen.portfolio.snapshot.trades.TradeGrouping;
import name.abuchen.portfolio.util.Interval;

/**
 * Proves the expected values of docs/corner-cases.json (EP-11, INT-401): for
 * every corner case and gap, the scenario file under
 * scenarios/corner-cases/ is loaded and each compare[] entry that names an
 * engineCheck is recomputed with upstream's engine (the core classes
 * LazySecurityPerformanceSnapshot, ClientPerformanceSnapshot, ClientSnapshot
 * and TradeCollector). The test fails if a file and its expected values
 * disagree.
 * <p>
 * Entries without an engineCheck (oracle "hand" with no engine getter, or
 * "none") are only checked structurally: derivation present, file valid.
 */
@SuppressWarnings("nls")
public class CornerCaseExpectedValuesTest
{
    private static final Set<String> ORACLES = Set.of("upstream-test", "upstream-engine", "hand", "none");

    private static Path root()
    {
        Path p = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 8 && p != null; i++)
        {
            if (Files.exists(p.resolve("docs").resolve("corner-cases.json")))
                return p;
            p = p.getParent();
        }
        throw new IllegalStateException("repository root with docs/corner-cases.json not found from "
                        + Paths.get("").toAbsolutePath());
    }

    private static Client load(Path file) throws IOException
    {
        String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        boolean idReferences = content.contains("<client id=");
        try (InputStream in = Files.newInputStream(file))
        {
            return ClientFactory.load(in, idReferences);
        }
    }

    private static String str(JsonObject o, String key)
    {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    private static double money(Money m)
    {
        return m.getAmount() / 100.0;
    }

    private static Security security(Client client, String name)
    {
        return client.getSecurities().stream().filter(s -> name.equals(s.getName())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("security not found: " + name));
    }

    private static double evaluate(Client client, JsonObject check, Map<String, Interval> periods) throws Exception
    {
        CurrencyConverter converter = new CurrencyConverterImpl(new ExchangeRateProviderFactory(client),
                        client.getBaseCurrency());

        String kind = str(check, "kind");
        switch (kind)
        {
            case "valuation":
                return money(ClientSnapshot.create(client, converter, LocalDate.parse(str(check, "date")))
                                .getMonetaryAssets());

            case "performance":
            {
                Interval interval = periods.get(str(check, "period"));
                boolean fifo = "fifo".equals(str(check, "method"));
                var snapshot = new ClientPerformanceSnapshot(client, converter, interval, fifo);
                String category = str(check, "category");
                if ("IRR".equals(category))
                    return snapshot.getPerformanceIRR();
                return money(snapshot.getValue(CategoryType.valueOf(category)));
            }

            case "record":
                return evaluateRecord(client, converter, check, periods);

            case "trades":
                return evaluateTrades(client, converter, check);

            default:
                throw new IllegalArgumentException("unknown engine check kind: " + kind);
        }
    }

    private static double evaluateRecord(Client client, CurrencyConverter converter, JsonObject check,
                    Map<String, Interval> periods)
    {
        Interval interval = periods.get(str(check, "period"));
        Security security = security(client, str(check, "security"));
        var snapshot = LazySecurityPerformanceSnapshot.create(client, converter, interval);
        Optional<LazySecurityPerformanceRecord> found = snapshot.getRecord(security);
        if (found.isEmpty())
            return 0.0;

        LazySecurityPerformanceRecord r = found.get();
        String metric = str(check, "metric");
        switch (metric)
        {
            case "sharesHeld":
                return r.getSharesHeld() / 100000000.0;
            case "marketValue":
                return money(r.getMarketValue());
            case "cost.fifo":
                return money(r.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED));
            case "cost.ma":
                return money(r.getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED));
            case "costPerShare.fifo":
            {
                Quote quote = r.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED);
                return quote == null ? 0.0 : quote.getAmount() / 100000000.0;
            }
            case "onHoldings.fifo":
                return money(r.getCapitalGainsOnHoldings(CostMethod.FIFO));
            case "onHoldings.ma":
                return money(r.getCapitalGainsOnHoldings(CostMethod.MOVING_AVERAGE));
            case "realized.fifo":
                return money(r.getRealizedCapitalGains(CostMethod.FIFO).getCapitalGains());
            case "realized.ma":
                return money(r.getRealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains());
            case "realizedForex.fifo":
                return money(r.getRealizedCapitalGains(CostMethod.FIFO).getForexCaptialGains());
            case "unrealized.fifo":
                return money(r.getUnrealizedCapitalGains(CostMethod.FIFO).getCapitalGains());
            case "unrealized.ma":
                return money(r.getUnrealizedCapitalGains(CostMethod.MOVING_AVERAGE).getCapitalGains());
            case "fees":
                return money(r.getFees());
            case "taxes":
                return money(r.getTaxes());
            case "dividends":
                return money(r.getSumOfDividends());
            case "dividendCount":
                return r.getDividendEventCount();
            case "totalRateOfReturnDiv.fifo":
                return r.getTotalRateOfReturnDiv(CostMethod.FIFO);
            case "delta":
                return money(r.getDelta());
            default:
                throw new IllegalArgumentException("unknown record metric: " + metric);
        }
    }

    private static double evaluateTrades(Client client, CurrencyConverter converter, JsonObject check) throws Exception
    {
        Security security = security(client, str(check, "security"));
        TradeGrouping grouping = TradeGrouping.valueOf(str(check, "grouping"));
        List<Trade> trades = new ArrayList<>(new TradeCollector(client, converter, grouping, new SnapshotCache())
                        .collect(security));

        String metric = str(check, "metric");
        if ("first.entryValue".equals(metric))
            return money(trades.get(0).getEntryValue());

        trades.sort(Comparator.comparing(Trade::getStart).thenComparing(t -> t.isClosed() ? 0 : 1));

        List<Trade> closed = trades.stream().filter(Trade::isClosed).toList();
        List<Trade> open = trades.stream().filter(t -> !t.isClosed()).toList();

        if (metric.startsWith("closedCountIn:"))
        {
            String name = metric.substring("closedCountIn:".length());
            return closed.stream().filter(t -> name.equals(t.getPortfolio().getName())).count();
        }

        switch (metric)
        {
            case "count":
                return trades.size();
            case "closedCount":
                return closed.size();
            case "openCount":
                return open.size();
            case "closed.profitLoss.sum":
                return closed.stream().mapToLong(t -> t.getProfitLoss().getAmount()).sum() / 100.0;
            case "closed.entryValue.sum":
                return closed.stream().mapToLong(t -> t.getEntryValue().getAmount()).sum() / 100.0;
            case "closed.shares.sum":
                return closed.stream().mapToLong(Trade::getShares).sum() / 100000000.0;
            case "open.shares.sum":
                return open.stream().mapToLong(Trade::getShares).sum() / 100000000.0;
            default:
                throw new IllegalArgumentException("unknown trade metric: " + metric);
        }
    }

    private static void checkEntry(Path root, JsonObject entry, List<String> failures) throws Exception
    {
        String id = str(entry, "id");
        JsonObject scenario = entry.getAsJsonObject("scenario");
        if (scenario == null)
        {
            failures.add(id + ": no scenario block");
            return;
        }

        JsonObject compareHolder = entry;
        var compare = compareHolder.getAsJsonArray("compare");

        String file = str(scenario, "file");
        if (file == null)
        {
            String reason = str(scenario, "noFileReason");
            if (reason == null || reason.isBlank())
                failures.add(id + ": neither a scenario file nor a written reason");
            return;
        }

        Path path = root.resolve(file);
        if (!Files.exists(path))
        {
            failures.add(id + ": scenario file missing: " + file);
            return;
        }

        Client client = load(path);
        LocalDate asOf = scenario.get("asOf") == null || scenario.get("asOf").isJsonNull() ? null
                        : LocalDate.parse(str(scenario, "asOf"));

        // determinism: no quote feed, prices inside the as-of range
        for (Security security : client.getSecurities())
        {
            String feed = security.getFeed();
            if (feed != null && !feed.isEmpty() && !"MANUAL".equals(feed))
                failures.add(id + ": security " + security.getName() + " has quote feed " + feed);
            if (security.getLatestFeed() != null && !security.getLatestFeed().isEmpty()
                            && !"MANUAL".equals(security.getLatestFeed()))
                failures.add(id + ": security " + security.getName() + " has latest feed " + security.getLatestFeed());
            if (security.getPrices().isEmpty() && security.getLatest() == null)
                failures.add(id + ": security " + security.getName() + " has no prices");
            if (asOf != null)
                for (SecurityPrice price : security.getPrices())
                    if (price.getDate().isAfter(asOf))
                        failures.add(id + ": security " + security.getName() + " has a price after asOf: "
                                        + price.getDate());
        }

        Map<String, Interval> periods = new HashMap<>();
        for (JsonElement p : entry.getAsJsonArray("periods"))
        {
            JsonObject po = p.getAsJsonObject();
            periods.put(str(po, "id"), Interval.of(LocalDate.parse(str(po, "start")), LocalDate.parse(str(po, "end"))));
        }

        for (JsonElement ce : compare)
        {
            JsonObject c = ce.getAsJsonObject();
            String where = id + " " + str(c, "endpoint") + " " + str(c, "field");

            String oracle = str(c, "oracle");
            if (oracle == null || !ORACLES.contains(oracle))
                failures.add(where + ": bad oracle " + oracle);
            if (str(c, "derivation") == null || str(c, "derivation").isBlank())
                failures.add(where + ": derivation missing");

            checkServing(client, c, where, failures);

            JsonElement check = c.get("engineCheck");
            JsonElement expected = c.get("expected");
            if (check == null || check.isJsonNull() || expected == null || expected.isJsonNull())
                continue;

            double tolerance = c.has("tolerance") ? c.get("tolerance").getAsDouble() : 0.01;
            double engine = evaluate(client, check.getAsJsonObject(), periods);
            double want = expected.getAsDouble();
            if (Math.abs(engine - want) > tolerance + 1e-9)
                failures.add(where + ": expected " + want + " but upstream's engine gives " + engine);
        }
    }

    /**
     * INT-422: a row served by a dashboard widget names the widget (in the
     * scenario file's dashboard); a row the API does not serve names the reason
     * and the tests that cover it.
     */
    private static void checkServing(Client client, JsonObject c, String where, List<String> failures)
    {
        String endpoint = str(c, "endpoint");

        if (endpoint.startsWith("trade") || endpoint.startsWith("record") || endpoint.startsWith("reference"))
        {
            String reason = str(c, "not_served_reason");
            if (reason == null || reason.isBlank())
                failures.add(where + ": not_served_reason missing");
            JsonElement covered = c.get("covered_by");
            if (covered == null || !covered.isJsonArray() || covered.getAsJsonArray().isEmpty())
                failures.add(where + ": covered_by (the unit test) missing");
        }

        JsonElement widgetElement = c.get("widget");
        if (widgetElement == null)
            return;

        JsonObject w = widgetElement.getAsJsonObject();
        var dashboard = client.getDashboards().filter(d -> str(w, "dashboard").equals(d.getName())).findFirst();
        if (dashboard.isEmpty())
        {
            failures.add(where + ": dashboard not in the scenario file: " + str(w, "dashboard"));
            return;
        }
        if (!str(w, "dashboardId").equals(dashboard.get().getId()))
            failures.add(where + ": dashboard id is " + dashboard.get().getId());

        var columns = dashboard.get().getColumns();
        int column = w.get("columnIndex").getAsInt();
        int index = w.get("widgetIndex").getAsInt();
        if (column >= columns.size() || index >= columns.get(column).getWidgets().size())
        {
            failures.add(where + ": widget " + column + "/" + index + " not in the dashboard");
            return;
        }
        var widget = columns.get(column).getWidgets().get(index);
        if (!str(w, "type").equals(widget.getType()))
            failures.add(where + ": widget type is " + widget.getType());
        for (var entry : w.getAsJsonObject("config").entrySet())
            if (!entry.getValue().getAsString().equals(widget.getConfiguration().get(entry.getKey())))
                failures.add(where + ": widget config " + entry.getKey() + " is "
                                + widget.getConfiguration().get(entry.getKey()));
        // the accumulated realized/unrealized series exist only in the
        // statement-of-assets series set (ASSET_CHART); the performance CHART
        // widget would silently fall back to Client-totals
        if (str(c, "field").startsWith("series[") && !"ASSET_CHART".equals(widget.getType()))
            failures.add(where + ": the series is only offered by an ASSET_CHART widget, not " + widget.getType());
        if (!endpoint.endsWith("widgetIndex=" + index))
            failures.add(where + ": endpoint does not name widget index " + index);
    }

    @Test
    public void expectedValuesAgreeWithUpstreamEngine() throws Exception
    {
        Path root = root();
        JsonObject json;
        try (Reader reader = Files.newBufferedReader(root.resolve("docs").resolve("corner-cases.json"),
                        StandardCharsets.UTF_8))
        {
            json = JsonParser.parseReader(reader).getAsJsonObject();
        }

        List<String> failures = new ArrayList<>();
        int entries = 0;

        for (JsonElement e : json.getAsJsonArray("corner_cases"))
        {
            entries++;
            try
            {
                checkEntry(root, e.getAsJsonObject(), failures);
            }
            catch (Exception ex)
            {
                failures.add(str(e.getAsJsonObject(), "id") + ": " + ex);
            }
        }

        for (JsonElement e : json.getAsJsonArray("gaps"))
        {
            entries++;
            try
            {
                checkEntry(root, e.getAsJsonObject(), failures);
            }
            catch (Exception ex)
            {
                failures.add(str(e.getAsJsonObject(), "id") + ": " + ex);
            }
        }

        // 24 corner cases CC-01..24 plus gaps G-C1..8 and G-F1..10
        assertThat(entries, is(42));
        assertThat(String.join("\n", failures), failures.isEmpty(), is(true));
    }
}
