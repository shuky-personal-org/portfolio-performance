package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.Test;

import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.ui.api.crosscheck.CrossCheckService.Gains;
import name.abuchen.portfolio.ui.api.crosscheck.CrossCheckService.Part;
import name.abuchen.portfolio.ui.api.crosscheck.RowCollector.Key;

/**
 * INT-421 (b), (c): a portfolio-level mismatch gets breakdown rows: the
 * securities whose contribution differs (a retired or options security
 * marked as such), whether they explain the whole difference, and the fork
 * value calculated again without a cache (so a stale served value is labelled
 * as staleness).
 */
@SuppressWarnings("nls")
public class CrossCheckDiagnosticsTest
{
    private static long[] unrealized(double amount)
    {
        return new long[] { 0, 0, Values.Amount.factorize(amount), 0 };
    }

    private static Security security(String name)
    {
        var security = new Security(name, CurrencyUnit.USD);
        return security;
    }

    private static List<CrossCheckRow> diagnostics(RowCollector rows)
    {
        return rows.getRows().stream().filter(r -> CrossCheckService.AREA_DIAGNOSTICS.equals(r.getArea())).toList();
    }

    @Test
    public void mismatchIsBrokenDownBySecurity()
    {
        Security same = security("Same stock");
        Security retired = security("Old stock");
        retired.setRetired(true);
        Security option = security("AAPL option");
        option.setTickerSymbol("AAPL  230421C00150000");

        Gains fork = new Gains(Map.of(same, unrealized(1000), retired, unrealized(-130.39), option, unrealized(5)));
        Gains upstream = new Gains(Map.of(same, unrealized(1000), retired, unrealized(0), option, unrealized(5)));

        var rows = new RowCollector();
        Key key = new Key(CrossCheckService.AREA_PERFORMANCE, null, "portfolio", "fifo.unrealizedCapitalGains",
                        "SINCE_INCEPTION (2023-03-18..2026-12-18]");
        var row = rows.compare(key, fork.unrealizedAmount(), upstream.unrealizedAmount(), RowCollector.WHOLE);
        assertThat(row.getStatus(), is(CrossCheckRow.MISMATCH));

        CrossCheckService.breakdown(rows, row, Part.UNREALIZED, fork, upstream, "fork parts", "lazy records", null);

        var diagnostics = diagnostics(rows);
        // the one security that differs, the sum check, the fresh check
        assertThat(diagnostics.toString(), diagnostics.size(), is(3));

        var bySecurity = diagnostics.get(0);
        assertThat(bySecurity.getItemUuid(), is(retired.getUUID()));
        assertThat(bySecurity.getItemName(), is("Old stock [retired]"));
        assertThat(bySecurity.getStatus(), is(CrossCheckRow.MISMATCH));
        assertThat(bySecurity.getDelta(), is(-130.39));

        // the listed security explains the whole difference
        assertThat(diagnostics.get(1).toString(), diagnostics.get(1).getStatus(), is(CrossCheckRow.MATCH));
        // the served value is the fresh calculation
        assertThat(diagnostics.get(2).toString(), diagnostics.get(2).getStatus(), is(CrossCheckRow.MATCH));

        assertThat(CrossCheckService.label(option), is("AAPL option [option]"));
    }

    @Test
    public void staleServedValueIsLabelled()
    {
        Security a = security("A");
        Gains fork = new Gains(Map.of(a, unrealized(100)));
        Gains upstream = new Gains(Map.of(a, unrealized(100)));

        var rows = new RowCollector();
        // the served value (from a cache) is 17.26 below the fresh value
        var row = rows.compare(new Key("widgets", "w", "Dashboard / Performance Calculation", "FINAL_VALUE", "L1Y0"),
                        82.74, 100d, RowCollector.CENTS);

        CrossCheckService.breakdown(rows, row, Part.UNREALIZED, fork, upstream, "fork parts", "lazy records", 100d);

        var diagnostics = diagnostics(rows);
        // no security differs: the sum of deltas (0) does not explain -17.26
        var sum = diagnostics.stream().filter(r -> r.getField().contains("sum of the security deltas")).findFirst()
                        .orElseThrow();
        assertThat(sum.getStatus(), is(CrossCheckRow.MISMATCH));
        // and the served value differs from the fresh one: staleness
        var fresh = diagnostics.stream().filter(r -> r.getField().contains("fork (fresh)")).findFirst().orElseThrow();
        assertThat(fresh.getStatus(), is(CrossCheckRow.MISMATCH));
        assertThat(fresh.getUpstreamValue(), is(100d));
    }

    @Test
    public void matchingRowsHaveNoBreakdown()
    {
        Security a = security("A");
        Gains gains = new Gains(Map.of(a, unrealized(100)));
        var rows = new RowCollector();
        var row = rows.compare(new Key("performance", null, "portfolio", "x", "1Y"), 100d, 100d, RowCollector.CENTS);
        CrossCheckService.breakdown(rows, row, Part.UNREALIZED, gains, gains, "fork", "upstream", null);
        assertThat(diagnostics(rows).isEmpty(), is(true));
    }
}
