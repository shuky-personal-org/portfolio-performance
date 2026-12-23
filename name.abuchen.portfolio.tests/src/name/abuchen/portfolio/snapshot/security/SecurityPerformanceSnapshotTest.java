package name.abuchen.portfolio.snapshot.security;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

import java.time.LocalDate;
import java.util.Set;

import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CostMethod;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.model.TaxesAndFees;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class SecurityPerformanceSnapshotTest
{

    @Test
    public void testBigPurchases()
    {
        Client client = new Client();

        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder()
                        .buy(security, "2018-05-01", Values.Share.factorize(500000), Values.Amount.factorize(450000))
                        .sell(security, "2018-05-08", Values.Share.factorize(500000), Values.Amount.factorize(494500))
                        .addTo(client);

        final Interval interval = Interval.of(LocalDate.parse("2018-04-01"), LocalDate.parse("2018-06-01"));
        LazySecurityPerformanceSnapshot snapshot = LazySecurityPerformanceSnapshot.create(client,
                        new TestCurrencyConverter(), interval);

        assertThat(snapshot.getRecords(), hasSize(1));

        LazySecurityPerformanceRecord record = snapshot.getRecords().get(0);
        assertThat(record.getSecurity(), is(security));

        assertThat(record.getSharesHeld(), is(0L));

        assertThat(record.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED), is(Money.of(CurrencyUnit.EUR, 0)));
        assertThat(record.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, 0)));

        assertThat(record.getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED), is(Money.of(CurrencyUnit.EUR, 0)));
        assertThat(record.getCostPerSharesHeld(CostMethod.MOVING_AVERAGE, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, 0)));
    }

    @Test
    public void testBigPurchases2()
    {
        Client client = new Client();

        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder()
                        .buy(security, "2018-05-01", Values.Share.factorize(500000), Values.Amount.factorize(450000))
                        .sell(security, "2018-05-08", Values.Share.factorize(1), Values.Amount.factorize(0.989))
                        .addTo(client);

        Interval reportingPeriod = Interval.of(LocalDate.parse("2018-04-01"), LocalDate.parse("2018-06-01"));
        LazySecurityPerformanceSnapshot snapshot = LazySecurityPerformanceSnapshot.create(client,
                        new TestCurrencyConverter(), reportingPeriod);

        assertThat(snapshot.getRecords(), hasSize(1));

        LazySecurityPerformanceRecord record = snapshot.getRecords().get(0);
        assertThat(record.getSecurity(), is(security));

        assertThat(record.getSharesHeld(), is(Values.Share.factorize(499999)));

        assertThat(record.getCost(CostMethod.FIFO, TaxesAndFees.INCLUDED),
                        is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(450000 - 0.9))));
        assertThat(record.getCostPerSharesHeld(CostMethod.FIFO, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, Values.Quote.factorize(0.9))));

        assertThat(record.getCost(CostMethod.MOVING_AVERAGE, TaxesAndFees.INCLUDED),
                        is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(450000 - 0.9))));
        assertThat(record.getCostPerSharesHeld(CostMethod.MOVING_AVERAGE, TaxesAndFees.NOT_INCLUDED),
                        is(Quote.of(CurrencyUnit.EUR, Values.Quote.factorize(0.9))));

        SecurityPosition position = ClientSnapshot.create(client, new TestCurrencyConverter(), reportingPeriod.getEnd())
                        .getPositionsByVehicle().get(security).getPosition();

        assertThat(position.getShares(), is(record.getSharesHeld()));
        assertThat(position.calculateValue(), is(record.getMarketValue()));
    }

    /**
     * Fork (INT-5, ported to the lazy records in INT-372): the API reads only
     * the holdings figures of the all-time snapshot. Reading only those must
     * give the same values as a record whose figures are all calculated.
     */
    @Test
    public void testHoldingsFiguresIndependentOfOtherFigures()
    {
        Client client = new Client();

        Security security = new SecurityBuilder().addTo(client);

        new PortfolioBuilder()
                        .buy(security, "2024-01-10", Values.Share.factorize(10), Values.Amount.factorize(1000))
                        .buy(security, "2024-06-01", Values.Share.factorize(5), Values.Amount.factorize(600))
                        .addTo(client);

        new AccountBuilder().dividend("2024-03-01", Values.Amount.factorize(25), security).addTo(client);

        Interval interval = Interval.of(LocalDate.parse("2024-01-01"), LocalDate.parse("2024-12-31"));
        var fullRecord = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), interval)
                        .getRecords().get(0);
        // calculate everything else first
        fullRecord.getTrueTimeWeightedRateOfReturn();
        fullRecord.getIrr();
        fullRecord.getDelta();
        fullRecord.getRealizedCapitalGains(CostMethod.FIFO);
        fullRecord.getTotalRateOfReturnDiv(CostMethod.MOVING_AVERAGE);

        var holdingsRecord = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), interval)
                        .getRecords().get(0);

        assertThat(holdingsRecord.getSharesHeld(), is(fullRecord.getSharesHeld()));
        assertThat(holdingsRecord.getMarketValue(), is(fullRecord.getMarketValue()));
        assertThat(holdingsRecord.getCapitalGainsOnHoldings(CostMethod.FIFO),
                        is(fullRecord.getCapitalGainsOnHoldings(CostMethod.FIFO)));
        assertThat(holdingsRecord.getSumOfDividends(), is(fullRecord.getSumOfDividends()));
    }

    /**
     * Fork: with enforceBaseCurrency == false the records are calculated in
     * the currency of the security (used by the API).
     */
    @Test
    public void testSecurityCurrencyRecords()
    {
        Client client = new Client();

        Security security = new SecurityBuilder(CurrencyUnit.USD) //
                        .addPrice("2015-01-16", Values.Quote.factorize(120)) //
                        .addTo(client);

        new PortfolioBuilder().buy(security, "2015-01-02", Values.Share.factorize(10), Values.Amount.factorize(1000))
                        .addTo(client);

        Interval interval = Interval.of(LocalDate.parse("2015-01-01"), LocalDate.parse("2015-01-16"));

        var baseRecord = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), interval)
                        .getRecords().get(0);
        var securityRecord = LazySecurityPerformanceSnapshot
                        .create(client, new TestCurrencyConverter(), interval, false).getRecords().get(0);

        assertThat(baseRecord.getMarketValue().getCurrencyCode(), is(CurrencyUnit.EUR));
        assertThat(securityRecord.getMarketValue(),
                        is(Money.of(CurrencyUnit.USD, Values.Amount.factorize(1200))));
    }

    /**
     * Fork (API snapshot cache, price-only fast path): recreated records with
     * re-priced valuations give the same figures as a new snapshot, and the
     * original snapshot keeps its values.
     */
    @Test
    public void testRecreatedRecordsMatchNewSnapshot()
    {
        Client client = new Client();

        Security security = new SecurityBuilder() //
                        .addPrice("2024-12-30", Values.Quote.factorize(110)) //
                        .addTo(client);
        Security other = new SecurityBuilder() //
                        .addPrice("2024-12-30", Values.Quote.factorize(50)) //
                        .addTo(client);

        new PortfolioBuilder()
                        .buy(security, "2024-01-10", Values.Share.factorize(10), Values.Amount.factorize(1000))
                        .buy(other, "2024-01-10", Values.Share.factorize(10), Values.Amount.factorize(400))
                        .addTo(client);

        Interval interval = Interval.of(LocalDate.parse("2024-01-01"), LocalDate.parse("2024-12-31"));
        var snapshot = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), interval);
        var before = snapshot.getRecord(security).orElseThrow();
        assertThat(before.getMarketValue(), is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(1100))));

        security.addPrice(new SecurityPrice(LocalDate.parse("2024-12-31"),
                        Values.Quote.factorize(130)));

        var refreshed = snapshot.withRecreatedRecords(Set.of(security), item -> {
            if (item instanceof CalculationLineItem.ValuationAtEnd valuation
                            && valuation.getOwner() instanceof Portfolio portfolio)
            {
                var position = valuation.getSecurityPosition().orElseThrow();
                return CalculationLineItem.atEnd(portfolio,
                                position.withPrice(security.getSecurityPrice(LocalDate.parse("2024-12-31"))),
                                valuation.getDateTime());
            }
            return item;
        });
        var fresh = LazySecurityPerformanceSnapshot.create(client, new TestCurrencyConverter(), interval);

        var after = refreshed.getRecord(security).orElseThrow();
        var expected = fresh.getRecord(security).orElseThrow();

        assertThat(after.getMarketValue(), is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(1300))));
        assertThat(after.getMarketValue(), is(expected.getMarketValue()));
        assertThat(after.getCapitalGainsOnHoldings(CostMethod.FIFO),
                        is(expected.getCapitalGainsOnHoldings(CostMethod.FIFO)));
        assertThat(after.getSharesHeld(), is(expected.getSharesHeld()));

        // the original snapshot is not modified, other records are shared
        assertThat(snapshot.getRecord(security).orElseThrow().getMarketValue(),
                        is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(1100))));
        assertThat(refreshed.getRecord(other).orElseThrow(), is(snapshot.getRecord(other).orElseThrow()));
    }

    // #463
    @Test
    public void testReportingPeriodExtendingIntoTheFuture()
    {
        var today = LocalDate.parse("2024-05-10");

        try (MockedStatic<LocalDate> mockedStatic = Mockito.mockStatic(LocalDate.class, invocation -> {
            if (invocation.getMethod().getName().equals("now"))
                return today;
            else
                return invocation.callRealMethod();
        }))
        {
            var client = new Client();

            var security = new SecurityBuilder() //
                            .addPrice("2024-03-11", Values.Quote.factorize(100)) //
                            .addPrice("2024-05-10", Values.Quote.factorize(110)) //
                            .addTo(client);

            new PortfolioBuilder() //
                            .buy(security, "2024-03-11", Values.Share.factorize(10), Values.Amount.factorize(1000)) //
                            .addTo(client);

            var converter = new TestCurrencyConverter();
            var startOfYear = LocalDate.parse("2023-12-31");

            var currentYear = LazySecurityPerformanceSnapshot
                            .create(client, converter, Interval.of(startOfYear, LocalDate.parse("2024-12-31")))
                            .getRecords().get(0);
            var untilToday = LazySecurityPerformanceSnapshot
                            .create(client, converter, Interval.of(startOfYear, today)).getRecords().get(0);

            var valuationAtEnd = currentYear.getLineItems().stream()
                            .filter(CalculationLineItem.ValuationAtEnd.class::isInstance).findFirst().orElseThrow();
            assertThat(valuationAtEnd.getDateTime().toLocalDate(), is(today));

            assertThat(currentYear.getMarketValue(), is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(1100))));
            assertThat(currentYear.getIrr(), closeTo(untilToday.getIrr(), 0.000001));
        }
    }
}
