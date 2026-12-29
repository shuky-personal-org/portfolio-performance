package name.abuchen.portfolio.ui.api.controller;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.junit.Assert.assertArrayEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TaxonomyBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ClientFactory;
import name.abuchen.portfolio.model.Dashboard;
import name.abuchen.portfolio.model.SaveFlag;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot;
import name.abuchen.portfolio.snapshot.PerformanceIndex;
import name.abuchen.portfolio.ui.api.dto.ComputeWidgetRequest;
import name.abuchen.portfolio.ui.api.service.PortfolioFileService;
import name.abuchen.portfolio.ui.api.service.WidgetDataService;
import name.abuchen.portfolio.ui.api.util.SystemDashboard;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-507: a widget computed from its settings answers like the same widget on
 * a dashboard.
 */
@SuppressWarnings("nls")
public class WidgetComputeTest
{
    private static final LocalDate TODAY = LocalDate.now();

    private static String portfolioId;
    private static Path file;

    private static String daysAgo(int days)
    {
        return TODAY.minusDays(days).toString();
    }

    @BeforeClass
    public static void openTestPortfolio() throws Exception
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var assets = new TaxonomyBuilder().addClassification("equity").addClassification("bonds").addTo(client);
        assets.setName("Asset Classes");
        assets.getClassificationById("equity").setWeight(6000);
        assets.getClassificationById("bonds").setWeight(4000);
        var currencies = new TaxonomyBuilder().addClassification("eur").addTo(client);
        currencies.setName("Currency");

        var stockBuilder = new SecurityBuilder(CurrencyUnit.EUR).assign(assets, "equity").assign(currencies, "eur");
        var bondBuilder = new SecurityBuilder(CurrencyUnit.EUR).assign(assets, "bonds").assign(currencies, "eur");
        for (int i = 500; i >= 0; i--)
        {
            stockBuilder.addPrice(daysAgo(i), Values.Quote.factorize(100 + (500 - i) / 10d));
            bondBuilder.addPrice(daysAgo(i), Values.Quote.factorize(50 + (i % 7)));
        }
        Security stock = stockBuilder.addTo(client);
        stock.setName("Stock");
        Security bond = bondBuilder.addTo(client);
        bond.setName("Bond");

        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_(daysAgo(450), Values.Amount.factorize(100000)) //
                        .deposit_(daysAgo(150), Values.Amount.factorize(5000)) //
                        .dividend(daysAgo(120), Values.Amount.factorize(80), stock) //
                        .addTo(client);
        account.setName("Cash");

        var portfolio = new PortfolioBuilder(account) //
                        .buy(stock, daysAgo(400), Values.Share.factorize(100), Values.Amount.factorize(11000)) //
                        .buy(bond, daysAgo(200), Values.Share.factorize(50), Values.Amount.factorize(2600)) //
                        .sell(stock, daysAgo(130), Values.Share.factorize(30), Values.Amount.factorize(4100)) //
                        .addTo(client);
        portfolio.setName("Depot");

        var service = PortfolioFileService.getInstance();
        String name = "widget-compute-test-" + UUID.randomUUID() + ".xml";
        file = service.getPortfolioDirectory().resolve(name);
        ClientFactory.saveAs(client, file.toFile(), null, EnumSet.of(SaveFlag.XML));
        portfolioId = service.openFile(name, null).getId();
    }

    @AfterClass
    public static void deleteTestPortfolio() throws Exception
    {
        if (file != null)
        {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".previous"));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> compute(String type, Map<String, String> configuration, String periodCode)
    {
        var response = new WidgetController.ComputeResource().computeWidget(portfolioId,
                        request(type, configuration, periodCode));
        assertThat(String.valueOf(response.getEntity()), response.getStatus(), is(200));

        var data = (Map<String, Object>) response.getEntity();
        assertThat(String.valueOf(data), data.get("error"), nullValue());
        assertThat(data.get("widgetType"), is(type));
        return data;
    }

    private static ComputeWidgetRequest request(String type, Map<String, String> configuration, String periodCode)
    {
        var request = new ComputeWidgetRequest();
        request.setType(type);
        request.setConfiguration(configuration);
        request.setReportingPeriodCode(periodCode);
        return request;
    }

    /** the response without what only tells the two endpoints apart */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> comparable(Object entity)
    {
        // a Map, not a JsonNode: the bundle does not import Jackson's node package
        Map<String, Object> json = new ObjectMapper().registerModule(new JavaTimeModule()).convertValue(entity,
                        Map.class);
        // widgetId is the label of the widget
        json.keySet().removeAll(
                        List.of("portfolioId", "dashboardId", "columnIndex", "widgetIndex", "widgetId", "timestamp"));
        return json;
    }

    @Test
    public void computeEqualsTheIndexBasedEndpoint()
    {
        var types = Set.of("TOTAL_SUM", "CALCULATION", "ASSET_CHART", "REBALANCING_CHART", "TAXONOMY_CHART");
        List<String> compared = new ArrayList<>();

        var columns = SystemDashboard.getDashboard().getColumns();
        for (int column = 0; column < columns.size(); column++)
        {
            var widgets = columns.get(column).getWidgets();
            for (int index = 0; index < widgets.size(); index++)
            {
                Dashboard.Widget widget = widgets.get(index);
                if (!types.contains(widget.getType()))
                    continue;

                var expected = new WidgetController().getWidgetData(portfolioId, SystemDashboard.ID, column, index,
                                null);
                assertThat(expected.getStatus(), is(200));

                var actual = compute(widget.getType(), new HashMap<>(widget.getConfiguration()), null);

                assertThat(widget.getLabel(), comparable(actual), is(comparable(expected.getEntity())));
                compared.add(widget.getType());
            }
        }

        assertThat(compared.stream().collect(Collectors.toSet()), is(types));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void fromToPeriodGivesTheFiguresOfThatRange() throws Exception
    {
        LocalDate from = TODAY.minusDays(300);
        LocalDate to = TODAY.minusDays(100);
        String code = "F" + from + "_" + to;

        var client = PortfolioFileService.getInstance().getPortfolio(portfolioId);
        var converter = new CurrencyConverterImpl(new ExchangeRateProviderFactory(client), CurrencyUnit.EUR);
        var interval = Interval.of(from, to);

        var calculation = compute("CALCULATION", Map.of(), code);
        assertThat(calculation.get("reportingPeriod"), is(Map.of("start", from.toString(), "end", to.toString())));

        long[] expected = new ClientPerformanceSnapshot(client, converter, interval).getCategories().stream()
                        .mapToLong(c -> c.getValuation().getAmount()).toArray();
        long[] actual = ((List<Map<String, Object>>) calculation.get("categories")).stream()
                        .mapToLong(c -> (Long) c.get("rawValue")).toArray();
        assertArrayEquals(expected, actual);

        var ttwror = compute("TTWROR", Map.of(), code);
        var index = PerformanceIndex.forClient(client, converter, interval, new ArrayList<>());
        assertThat((Double) ttwror.get("rawValue"), closeTo(index.getFinalAccumulatedPercentage(), 1e-10));

        // the range matters: the default period answers differently
        assertThat(comparable(compute("CALCULATION", Map.of(), null)), is(not(comparable(calculation))));
    }

    @Test
    public void sinceCodeIsTheRangeUntilToday()
    {
        LocalDate from = TODAY.minusDays(90);

        assertThat(comparable(compute("CALCULATION", Map.of(), "S" + from)),
                        is(comparable(compute("CALCULATION", Map.of(), "F" + from + "_" + TODAY))));
    }

    @Test
    public void computeWritesNothing() throws Exception
    {
        var before = Files.readAllBytes(file);

        compute("TOTAL_SUM", null, null);

        assertArrayEquals(before, Files.readAllBytes(file));
        var client = PortfolioFileService.getInstance().getPortfolio(portfolioId);
        assertThat(client.getDashboards().count(), is(0L));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void unknownTypeIsABadRequest()
    {
        for (String type : new String[] { "NOPE", "total_sum", null })
        {
            var response = new WidgetController.ComputeResource().computeWidget(portfolioId,
                            request(type, Map.of(), null));
            assertThat(response.getStatus(), is(400));
            assertThat(((Map<String, Object>) response.getEntity()).get("error"), is("unknown widget type"));
        }
    }

    @Test
    public void badPeriodCodeIsABadRequest()
    {
        var resource = new WidgetController.ComputeResource();
        for (String code : new String[] { "nope", "F2026-01-01", "Sx", "F2026-02-01_2026-01-01" })
        {
            assertThat(code, resource.computeWidget(portfolioId, request("TOTAL_SUM", Map.of(), code)).getStatus(),
                            is(400));
            assertThat(code, resource.computeWidget(portfolioId,
                            request("TOTAL_SUM", Map.of("REPORTING_PERIOD", code), null)).getStatus(), is(400));
        }
    }

    @Test
    public void serviceErrorsCarryErrorAndMessage()
    {
        var widget = new Dashboard.Widget();
        widget.setType("NOPE");
        widget.setLabel("NOPE");

        var data = new WidgetDataService().getWidgetData(widget, new Client(), null);

        assertThat(data.get("error"), notNullValue());
        assertThat(data.get("message"), is(data.get("error")));
        assertThat(data.get("widgetType"), is("NOPE"));
    }
}
