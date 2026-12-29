package name.abuchen.portfolio.ui.api.controller;

import static name.abuchen.portfolio.junit.PortfolioBuilder.amountOf;
import static name.abuchen.portfolio.junit.PortfolioBuilder.quoteOf;
import static name.abuchen.portfolio.junit.PortfolioBuilder.sharesOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.ui.api.dto.RecentBuysDto;
import name.abuchen.portfolio.ui.api.fixtures.SamplePortfolios;
import name.abuchen.portfolio.ui.api.service.RecentBuysService;

/** INT-508: the result of the last N buys. All figures are hand-calculated. */
@SuppressWarnings("nls")
public class RecentBuysTest
{
    private static RecentBuysDto collect(Client client, int limit)
    {
        return RecentBuysService.collect(client, new TestCurrencyConverter(CurrencyUnit.EUR), limit);
    }

    private static void assertNumber(Double actual, double expected)
    {
        assertThat(actual, closeTo(expected, 0.00001));
    }

    private static void assertItem(RecentBuysDto.Item item, String name, String date, double shares, double buyPrice,
                    double buyValue, double priceNow)
    {
        assertThat(item.securityName(), is(name));
        assertThat(item.date(), is(date));
        assertNumber(item.shares(), shares);
        assertNumber(item.buyPrice(), buyPrice);
        assertNumber(item.buyValue(), buyValue);
        assertNumber(item.priceNow(), priceNow);
        assertThat(item.currency(), is(CurrencyUnit.EUR));
        assertThat(item.error(), is(nullValue()));
    }

    private static void assertResult(RecentBuysDto.Item item, double soldShares, double realized, double openShares,
                    double openValue, double unrealized, double total, double totalPct)
    {
        assertNumber(item.soldShares(), soldShares);
        assertNumber(item.realizedGain(), realized);
        assertNumber(item.openShares(), openShares);
        assertNumber(item.openValue(), openValue);
        assertNumber(item.unrealizedGain(), unrealized);
        assertNumber(item.totalGain(), total);
        assertNumber(item.totalGainPct(), totalPct);
    }

    private static void assertTotals(RecentBuysDto.Totals totals, double buyValue, double realized, double unrealized,
                    double total, double totalPct)
    {
        assertNumber(totals.buyValue(), buyValue);
        assertNumber(totals.realizedGain(), realized);
        assertNumber(totals.unrealizedGain(), unrealized);
        assertNumber(totals.totalGain(), total);
        assertNumber(totals.totalGainPct(), totalPct);
    }

    @Test
    public void plainBuysNewestFirst()
    {
        var result = collect(SamplePortfolios.plainBuys(), 10);

        assertThat(result.currency(), is(CurrencyUnit.EUR));
        assertThat(result.items().size(), is(3));

        // 278 paid incl. 2 fees and 1 tax: 55 per share; 5 x 60 = 300
        assertItem(result.items().get(0), "Alpha", "2015-01-07", 5, 55, 278, 60);
        assertResult(result.items().get(0), 0, 0, 5, 300, 22, 22, 22 * 100d / 278);

        // inbound delivery: 20 x 18 = 360 against 400
        assertItem(result.items().get(1), "Beta", "2015-01-06", 20, 20, 400, 18);
        assertResult(result.items().get(1), 0, 0, 20, 360, -40, -40, -10);

        // 501 paid incl. 1 fee: 10 x 60 = 600
        assertItem(result.items().get(2), "Alpha", "2015-01-05", 10, 50, 501, 60);
        assertResult(result.items().get(2), 0, 0, 10, 600, 99, 99, 99 * 100d / 501);

        // 278 + 400 + 501 = 1179; 22 - 40 + 99 = 81
        assertTotals(result.totals(), 1179, 0, 81, 81, 81 * 100d / 1179);
    }

    @Test
    public void limitKeepsTheNewestBuys()
    {
        var result = collect(SamplePortfolios.plainBuys(), 2);

        assertThat(result.items().stream().map(RecentBuysDto.Item::date).toList(),
                        is(List.of("2015-01-07", "2015-01-06")));
        // 278 + 400 = 678; 22 - 40 = -18
        assertTotals(result.totals(), 678, 0, -18, -18, -18 * 100d / 678);
    }

    @Test
    public void partlySoldAcrossTwoLots()
    {
        var result = collect(SamplePortfolios.partialSells(), 10);

        assertThat(result.items().size(), is(2));

        // second lot: the second sale takes 2 shares for 992 x 2/8 = 248
        // against 240; 8 stay open at 130 = 1040 against 960
        assertItem(result.items().get(0), "Gamma", "2015-01-06", 10, 120, 1200, 130);
        assertResult(result.items().get(0), 2, 8, 8, 1040, 80, 88, 88 * 100d / 1200);

        // first lot: 4 shares sold for 430 against 404 (26), then 6 shares for
        // 992 x 6/8 = 744 against 606 (138)
        assertItem(result.items().get(1), "Gamma", "2015-01-05", 10, 100, 1010, 130);
        assertResult(result.items().get(1), 10, 164, 0, 0, 0, 164, 164 * 100d / 1010);

        assertTotals(result.totals(), 2210, 172, 80, 252, 252 * 100d / 2210);
    }

    @Test
    public void splitAfterTheBuy()
    {
        var result = collect(SamplePortfolios.splitAfterBuy(), 10);

        assertThat(result.items().size(), is(2));

        // bought after the split: 3 x 58 = 174 against 162
        assertItem(result.items().get(0), "Delta", "2015-01-09", 3, 54, 162, 58);
        assertResult(result.items().get(0), 0, 0, 3, 174, 12, 12, 12 * 100d / 162);

        // 10 shares at 100 are 20 shares at 50; 5 sold for 300 against 250,
        // 15 open at 58 = 870 against 750
        assertItem(result.items().get(1), "Delta", "2015-01-05", 20, 50, 1000, 58);
        assertResult(result.items().get(1), 5, 50, 15, 870, 120, 170, 17);

        assertTotals(result.totals(), 1162, 50, 132, 182, 182 * 100d / 1162);
    }

    @Test
    public void securityInAnotherCurrency()
    {
        var result = collect(SamplePortfolios.foreignCurrency(), 10);

        assertThat(result.items().size(), is(1));
        // USD 1181.30 at 1.1813 = EUR 1000; USD 127.468 at today's rate
        // (1.1588, the last one) = EUR 110
        assertItem(result.items().get(0), "Epsilon", "2015-01-09", 10, 100, 1000, 110);
        // 4 shares out for USD 590.20 at 1.1804 = EUR 500 against 400; 6 open
        // at 110 = 660 against 600
        assertResult(result.items().get(0), 4, 100, 6, 660, 60, 160, 16);
        assertTotals(result.totals(), 1000, 100, 60, 160, 16);
    }

    @Test
    public void noBuys()
    {
        var result = collect(SamplePortfolios.noBuys(), 10);

        assertThat(result.items().isEmpty(), is(true));
        assertTotals(result.totals(), 0, 0, 0, 0, 0);
    }

    @Test
    public void transferredLotKeepsItsBuy()
    {
        var client = new Client();
        Security security = new SecurityBuilder().addPrice("2015-01-16", quoteOf(12)).addTo(client);
        Portfolio source = new PortfolioBuilder(new AccountBuilder().addTo(client))
                        .buy(security, "2015-01-05", sharesOf(10), amountOf(100)).addTo(client);
        Portfolio target = new PortfolioBuilder(new AccountBuilder().addTo(client)).addTo(client);

        var transfer = new PortfolioTransferEntry(source, target);
        transfer.setSecurity(security);
        transfer.setDate(LocalDateTime.parse("2015-01-06T00:00"));
        transfer.setShares(sharesOf(4));
        transfer.setAmount(amountOf(40));
        transfer.setCurrencyCode(CurrencyUnit.EUR);
        transfer.insert();

        var result = collect(client, 10);

        // the transfer is no buy; both halves of the lot stay with the purchase
        assertThat(result.items().size(), is(1));
        assertResult(result.items().get(0), 0, 0, 10, 120, 20, 20, 20);
    }

    @Test
    public void unmatchableSecurityIsReportedAndLeftOutOfTheTotals()
    {
        var client = SamplePortfolios.plainBuys();
        Security broken = new SecurityBuilder().addPrice("2015-01-16", quoteOf(12)).addTo(client);
        new PortfolioBuilder() //
                        .buy(broken, "2015-01-08", sharesOf(5), amountOf(50))
                        .sell(broken, "2015-01-09", sharesOf(10), amountOf(100)) //
                        .addTo(client);

        var result = collect(client, 10);

        assertThat(result.items().size(), is(4));
        assertThat(result.items().get(0).error(), is(notNullValue()));
        assertThat(result.items().get(0).totalGain(), is(nullValue()));
        assertNumber(result.items().get(0).buyValue(), 50);
        assertTotals(result.totals(), 1179, 0, 81, 81, 81 * 100d / 1179);
    }

    @Test
    public void limitOutOfRangeIsABadRequest()
    {
        for (String limit : List.of("0", "101", "-1", "ten", ""))
            assertThat(limit, new RecentBuysController().getRecentBuys("unknown", limit).getStatus(), is(400));
    }
}
