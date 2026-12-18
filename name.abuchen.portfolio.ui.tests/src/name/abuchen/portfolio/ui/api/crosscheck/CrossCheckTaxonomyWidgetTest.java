package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.eclipse.jface.preference.PreferenceStore;
import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TaxonomyBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Dashboard;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Taxonomy;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.ui.api.data.RebalancingChartWidgetData;
import name.abuchen.portfolio.ui.api.data.TaxonomyChartWidgetData;
import name.abuchen.portfolio.ui.api.data.Widget;
import name.abuchen.portfolio.ui.views.dashboard.DashboardData;

/**
 * INT-421 (a): the cross-check of the taxonomy and rebalancing chart widgets
 * finds every slice of the fork's widget data in upstream's model. On the real
 * portfolio, the 'Asset Classes' and 'Currency' charts without securities
 * served slices with the id of a top-level classification twice (upstream's
 * DonutChartBuilder pairs such a node with itself), which the cross-check
 * reported as 'node ... not in upstream's TaxonomyModel'.
 */
@SuppressWarnings("nls")
public class CrossCheckTaxonomyWidgetTest
{
    private static final LocalDate TODAY = LocalDate.now();

    /** an 'Asset Classes' taxonomy: two top-level classes, one with sub-classes, and one unassigned security */
    private static Client client()
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        Taxonomy taxonomy = new TaxonomyBuilder() //
                        .addClassification("equity") //
                        .addClassification("equity", "equity-us") //
                        .addClassification("equity", "equity-eu") //
                        .addClassification("bonds") //
                        .addTo(client);
        taxonomy.setName("Asset Classes");

        String start = TODAY.minusDays(30).toString();
        String end = TODAY.toString();

        Security us = new SecurityBuilder().addPrice(start, Values.Quote.factorize(100))
                        .addPrice(end, Values.Quote.factorize(110)).assign(taxonomy, "equity-us").addTo(client);
        us.setName("US stock");
        // assigned twice (50% each): upstream's builder merges it into a new node
        Security split = new SecurityBuilder().addPrice(start, Values.Quote.factorize(50))
                        .addPrice(end, Values.Quote.factorize(55)).assign(taxonomy, "equity-us", 5000)
                        .assign(taxonomy, "equity-eu", 5000).addTo(client);
        split.setName("Split stock");
        Security bond = new SecurityBuilder().addPrice(start, Values.Quote.factorize(1000))
                        .addPrice(end, Values.Quote.factorize(1001)).assign(taxonomy, "bonds").addTo(client);
        bond.setName("Bond");
        Security unassigned = new SecurityBuilder().addPrice(start, Values.Quote.factorize(20))
                        .addPrice(end, Values.Quote.factorize(21)).addTo(client);
        unassigned.setName("Unassigned stock");

        var account = new AccountBuilder().deposit_(start, Values.Amount.factorize(100000)).addTo(client);
        new PortfolioBuilder(account) //
                        .buy(us, start, Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                        .buy(split, start, Values.Share.factorize(20), Values.Amount.factorize(1000)) //
                        .buy(bond, start, Values.Share.factorize(3), Values.Amount.factorize(3000)) //
                        .buy(unassigned, start, Values.Share.factorize(50), Values.Amount.factorize(1000)) //
                        .addTo(client);
        return client;
    }

    private static DashboardData dashboardData(Client client)
    {
        DashboardData data = mock(DashboardData.class);
        when(data.getClient()).thenReturn(client);
        when(data.getExchangeRateProviderFactory()).thenReturn(new ExchangeRateProviderFactory(client));
        when(data.getPreferences()).thenReturn(new PreferenceStore());
        return data;
    }

    private static Dashboard.Widget widget(String type, Taxonomy taxonomy, Map<String, String> flags)
    {
        var widget = new Dashboard.Widget();
        widget.setType(type);
        widget.setLabel(taxonomy.getName());
        widget.getConfiguration().put("TAXONOMY", taxonomy.getId());
        widget.getConfiguration().putAll(flags);
        return widget;
    }

    private static List<CrossCheckRow> check(Map<String, String> flags, boolean rebalancing)
    {
        Client client = client();
        Taxonomy taxonomy = client.getTaxonomies().get(0);
        var widget = widget(rebalancing ? "REBALANCING_CHART" : "TAXONOMY_CHART", taxonomy, flags);
        var apiWidget = new Widget(widget.getLabel(), widget.getType(), new HashMap<>(widget.getConfiguration()));

        Map<String, Object> data = rebalancing
                        ? new RebalancingChartWidgetData(apiWidget, dashboardData(client)).generateData()
                        : new TaxonomyChartWidgetData(apiWidget, dashboardData(client)).generateData();
        assertThat(String.valueOf(data), data.get("error") == null, is(true));

        return CrossCheckService.taxonomyWidgetRows(client, widget, data, rebalancing);
    }

    private static void assertAllMatch(List<CrossCheckRow> rows, int minimumRows)
    {
        String failing = rows.stream().filter(r -> !CrossCheckRow.MATCH.equals(r.getStatus()))
                        .map(CrossCheckRow::toString).collect(Collectors.joining("\n"));
        assertThat(failing, failing.isEmpty(), is(true));
        assertThat(String.valueOf(rows), rows.size() >= minimumRows, is(true));
    }

    @Test
    public void chartWithoutSecuritiesFindsTheTopLevelSlices()
    {
        // the real portfolio's case: each top-level class is one slice whose
        // id is the class id twice
        var rows = check(Map.of("FLAG_INCLUDE_SECURITIES", "false", "FLAG_INCLUDE_UNASSIGNED", "true"), false);
        assertAllMatch(rows, 3);
        assertThat(String.valueOf(rows), rows.stream().anyMatch(r -> r.getItemUuid().endsWith("#equityequity")),
                        is(true));
    }

    @Test
    public void chartWithSecuritiesFindsMergedAssignments()
    {
        var rows = check(Map.of(), false);
        // US stock, Split stock (merged), Bond, Unassigned stock
        assertAllMatch(rows, 4);
    }

    @Test
    public void rebalancingChartFindsItsCategories()
    {
        assertAllMatch(check(Map.of(), true), 2);
    }
}
