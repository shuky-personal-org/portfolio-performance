package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TaxonomyBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ClientFactory;
import name.abuchen.portfolio.model.SaveFlag;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.ui.api.controller.CrossCheckController;
import name.abuchen.portfolio.ui.api.service.PortfolioFileService;

/**
 * Runs the cross-check end to end on a small EUR portfolio (long position
 * with partial sales, a dividend, interest, a short covered later, a
 * taxonomy): the fork's paths agree with upstream's engine, the covered short
 * only differs where documented, and the endpoint is off without the flag.
 * The widget area needs the UI thread and is not part of this test.
 */
@SuppressWarnings("nls")
public class CrossCheckServiceTest
{
    private static final String AREAS = "securities,performance,realized,daily,options,earnings,accounts,taxonomies";

    private static final LocalDate TODAY = LocalDate.now();

    private static Path file;
    private static String portfolioId;

    /** a date the given days ago that is not the start of a checked period */
    private static String daysAgo(int days)
    {
        LocalDate date = TODAY.minusDays(days);
        while ((date.getMonthValue() == 12 && date.getDayOfMonth() == 31) || date.equals(TODAY.minusDays(1))
                        || date.equals(TODAY.minusYears(1)) || date.equals(TODAY.minusYears(3)))
            date = date.minusDays(1);
        return date.toString();
    }

    private static double price(Security security, String date)
    {
        return security.getSecurityPrice(LocalDate.parse(date)).getValue() / Values.Quote.divider();
    }

    private static long amount(double value)
    {
        return Values.Amount.factorize(Math.round(value * 100) / 100d);
    }

    @BeforeClass
    public static void openTestPortfolio() throws Exception
    {
        var client = new Client();
        client.setBaseCurrency(CurrencyUnit.EUR);

        var taxonomy = new TaxonomyBuilder().addClassification("equity").addTo(client);

        var longBuilder = new SecurityBuilder(CurrencyUnit.EUR).assign(taxonomy, "equity");
        var shortBuilder = new SecurityBuilder(CurrencyUnit.EUR);
        for (int i = 800; i >= 0; i--)
        {
            String date = TODAY.minusDays(i).toString();
            longBuilder.addPrice(date, Values.Quote.factorize(Math.round((100 + 10 * Math.sin(i / 7d)) * 100) / 100d));
            shortBuilder.addPrice(date, Values.Quote.factorize(Math.round((50 + 5 * Math.cos(i / 11d)) * 100) / 100d));
        }
        Security longStock = longBuilder.addTo(client);
        longStock.setName("Long EUR stock");
        Security shortStock = shortBuilder.addTo(client);
        shortStock.setName("Short EUR stock");

        var account = new AccountBuilder(CurrencyUnit.EUR) //
                        .deposit_(daysAgo(800), Values.Amount.factorize(100000)) //
                        .dividend(daysAgo(100), Values.Amount.factorize(50), longStock) //
                        .interest(daysAgo(60), Values.Amount.factorize(12)) //
                        .addTo(client);
        account.setName("Cash");

        String buy1 = daysAgo(700);
        String sell1 = daysAgo(200);
        String buy2 = daysAgo(30);
        String sell2 = daysAgo(3);
        String shortSale = daysAgo(400);
        String cover = daysAgo(50);

        var portfolio = new PortfolioBuilder(account) //
                        .buy(longStock, buy1, Values.Share.factorize(100), amount(100 * price(longStock, buy1) + 5),
                                        Values.Amount.factorize(5), 0) //
                        .sell(longStock, sell1, Values.Share.factorize(40), amount(40 * price(longStock, sell1))) //
                        .buy(longStock, buy2, Values.Share.factorize(20), amount(20 * price(longStock, buy2))) //
                        .sell(longStock, sell2, Values.Share.factorize(10), amount(10 * price(longStock, sell2))) //
                        .sell(shortStock, shortSale, Values.Share.factorize(10),
                                        amount(10 * price(shortStock, shortSale))) //
                        .buy(shortStock, cover, Values.Share.factorize(10), amount(10 * price(shortStock, cover))) //
                        .addTo(client);
        portfolio.setName("Depot");

        var service = PortfolioFileService.getInstance();
        String name = "crosscheck-test-" + UUID.randomUUID() + ".xml";
        file = service.getPortfolioDirectory().resolve(name);
        ClientFactory.saveAs(client, file.toFile(), null, EnumSet.of(SaveFlag.XML));
        portfolioId = service.openFile(name, null).getId();
    }

    @AfterClass
    public static void deleteTestPortfolio() throws Exception
    {
        System.clearProperty(CrossCheckController.PROPERTY_FLAG);
        if (file != null)
        {
            Files.deleteIfExists(file);
            Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".previous"));
        }
    }

    @Test
    public void endpointAnswers404WithoutTheFlag()
    {
        // CI does not set PP_CROSSCHECK
        if (System.getenv(CrossCheckController.ENV_FLAG) != null)
            return;

        System.clearProperty(CrossCheckController.PROPERTY_FLAG);
        var response = new CrossCheckController().crossCheck(portfolioId, null, null, null, null, null);
        assertThat(response.getStatus(), is(404));
    }

    @Test
    public void unknownAreaIsABadRequest()
    {
        System.setProperty(CrossCheckController.PROPERTY_FLAG, "on");
        var response = new CrossCheckController().crossCheck(portfolioId, null, "nope", null, null, null);
        assertThat(response.getStatus(), is(400));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void forkPathsAgreeWithUpstreamEngine() throws Exception
    {
        System.setProperty(CrossCheckController.PROPERTY_FLAG, "on");
        var response = new CrossCheckController().crossCheck(portfolioId, null, AREAS, 60, 170, null);
        assertThat(String.valueOf(response.getEntity()), response.getStatus(), is(200));

        var result = (Map<String, Object>) response.getEntity();
        var rows = (List<CrossCheckRow>) result.get("rows");

        // the sample response of the PR
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule())
                        .enable(SerializationFeature.INDENT_OUTPUT);
        System.out.println("CROSSCHECK-SAMPLE-BEGIN");
        System.out.println(mapper.writeValueAsString(result));
        System.out.println("CROSSCHECK-SAMPLE-END");

        assertThat("timed out: " + result.get("skipped"), result.get("timedOut"), is(false));

        var failing = rows.stream()
                        // diagnostics rows explain differences (e.g. canary vs stable), they are no check
                        .filter(r -> !CrossCheckService.AREA_DIAGNOSTICS.equals(r.getArea()))
                        .filter(r -> CrossCheckRow.MISMATCH.equals(r.getStatus())
                                        || CrossCheckRow.ERROR.equals(r.getStatus()))
                        .map(CrossCheckRow::toString).collect(Collectors.joining("\n"));
        assertThat(failing, failing.isEmpty(), is(true));

        // every area produced rows
        for (String area : AREAS.split(","))
            assertThat(area, rows.stream().anyMatch(r -> area.equals(r.getArea())), is(true));

        // expected rows always carry a documented reason
        for (CrossCheckRow row : rows)
            if (CrossCheckRow.EXPECTED.equals(row.getStatus()))
                assertThat(row.toString(), java.util.Arrays.stream(ExpectedDeviation.values())
                                .anyMatch(d -> row.getReason().startsWith(d.getReason())), is(true));

        // both securities, the closed short included, are checked
        for (String name : List.of("Long EUR stock", "Short EUR stock"))
            assertThat(name, rows.stream().anyMatch(r -> AREAS.startsWith(r.getArea()) && name.equals(r.getItemName())),
                            is(true));
    }

    /**
     * INT-421 (e): the realized area lists the realized gains of each compared
     * period per security, on both fork paths and upstream's engine; the sum
     * row of each period equals upstream's total.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void realizedGainsArePerSecurityAndPeriod()
    {
        System.setProperty(CrossCheckController.PROPERTY_FLAG, "on");
        var response = new CrossCheckController().crossCheck(portfolioId, "1Y,SINCE_INCEPTION", "realized", 60, 170,
                        null);
        assertThat(String.valueOf(response.getEntity()), response.getStatus(), is(200));
        var rows = (List<CrossCheckRow>) ((Map<String, Object>) response.getEntity()).get("rows");

        for (String period : List.of("1Y", "SINCE_INCEPTION"))
        {
            // the partial sales of the long stock are realized in both periods
            var longRows = rows.stream().filter(r -> "Long EUR stock".equals(r.getItemName())
                            && r.getPeriod().startsWith(period + " ")).toList();
            assertThat(period + " " + longRows, longRows.stream()
                            .anyMatch(r -> "realized (performanceCalculation FIFO)".equals(r.getField())
                                            && r.getUpstreamValue() != null && r.getUpstreamValue() != 0),
                            is(true));
            assertThat(period + " " + longRows,
                            longRows.stream().anyMatch(r -> "realized (daily series)".equals(r.getField())), is(true));

            var sum = rows.stream().filter(r -> CrossCheckService.AREA_REALIZED.equals(r.getArea())
                            && "portfolio".equals(r.getItemName())
                            && r.getPeriod().startsWith(period + " ")).findFirst().orElseThrow();
            assertThat(sum.toString(), CrossCheckRow.MISMATCH.equals(sum.getStatus()), is(false));
        }

        var failing = rows.stream().filter(r -> !CrossCheckService.AREA_DIAGNOSTICS.equals(r.getArea()))
                        .filter(r -> CrossCheckRow.MISMATCH.equals(r.getStatus())
                                        || CrossCheckRow.ERROR.equals(r.getStatus()))
                        .map(CrossCheckRow::toString)
                        .collect(Collectors.joining("\n"));
        assertThat(failing, failing.isEmpty(), is(true));
    }

    /**
     * INT-421 (e), Deep compare attribution: a short bought back inside the
     * period is booked against realized on the canary and as a lot on stable
     * (main), so canary - stable is minus the cover cost for that security,
     * and the covers explain the whole difference. The test portfolio's
     * short (sold 400 days ago, covered 50 days ago) is open at the start of
     * the custom window around the cover; since inception the sale is in the
     * window as well.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void shortCoversExplainCanaryVsStableRealized()
    {
        System.setProperty(CrossCheckController.PROPERTY_FLAG, "on");
        String window = TODAY.minusDays(60) + "_" + TODAY.minusDays(40);
        var response = new CrossCheckController().crossCheck(portfolioId, window + ",SINCE_INCEPTION", "realized", 60,
                        170, null);
        assertThat(String.valueOf(response.getEntity()), response.getStatus(), is(200));
        var rows = (List<CrossCheckRow>) ((Map<String, Object>) response.getEntity()).get("rows");

        var client = PortfolioFileService.getInstance().getPortfolio(portfolioId);
        Security shortStock = client.getSecurities().stream().filter(s -> "Short EUR stock".equals(s.getName()))
                        .findFirst().orElseThrow();
        // the cover's purchase amount as the test portfolio books it
        double coverCost = Math.round(10 * price(shortStock, daysAgo(50)) * 100) / 100d;

        for (String period : List.of(window, "SINCE_INCEPTION"))
        {
            var attribution = rows.stream().filter(r -> CrossCheckService.AREA_DIAGNOSTICS.equals(r.getArea())
                            && r.getPeriod().startsWith(period + " (")).toList();

            var shortRow = attribution.stream().filter(r -> shortStock.getUUID().equals(r.getItemUuid()))
                            .findFirst().orElseThrow(() -> new AssertionError(period + " " + attribution));
            assertThat(shortRow.getItemName(), is("Short EUR stock [short cover]"));
            // canary - stable = - cover cost
            assertThat(shortRow.toString(), Math.abs(shortRow.getDelta() + coverCost) < 0.015, is(true));

            var explained = attribution.stream().filter(r -> r.getField().startsWith("realized canary - stable"))
                            .findFirst().orElseThrow();
            assertThat(explained.toString(), explained.getStatus(), is(CrossCheckRow.MATCH));
            assertThat(explained.getReason(), containsString("remainder per security: none"));
        }
    }
}
