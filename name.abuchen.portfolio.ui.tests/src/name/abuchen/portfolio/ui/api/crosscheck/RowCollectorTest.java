package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

import org.junit.Test;

import name.abuchen.portfolio.ui.api.crosscheck.RowCollector.Key;

@SuppressWarnings("nls")
public class RowCollectorTest
{
    private static final Key KEY = new Key("area", "uuid", "name", "field", "YTD");

    @Test
    public void matchesWithinRelativeEpsilonPlusRoundingUnit()
    {
        assertThat(RowCollector.matches(100.0, 100.0, RowCollector.NONE), is(true));
        // relative 1e-6 of 1,000,000 = 1
        assertThat(RowCollector.matches(1_000_000.0, 1_000_000.9, RowCollector.NONE), is(true));
        assertThat(RowCollector.matches(1_000_000.0, 1_000_002.0, RowCollector.NONE), is(false));
        // one cent
        assertThat(RowCollector.matches(10.00, 10.01, RowCollector.CENTS), is(true));
        assertThat(RowCollector.matches(10.00, 10.02, RowCollector.CENTS), is(false));
        // whole units (fork DTO fields truncated to whole currency units)
        assertThat(RowCollector.matches(1234.0, 1234.99, RowCollector.WHOLE), is(true));
        assertThat(RowCollector.matches(1234.0, 1236.0, RowCollector.WHOLE), is(false));
        // missing values never match, NaN matches NaN
        assertThat(RowCollector.matches(null, 1.0, RowCollector.WHOLE), is(false));
        assertThat(RowCollector.matches(Double.NaN, Double.NaN, RowCollector.NONE), is(true));
    }

    @Test
    public void statusMatchExpectedMismatch()
    {
        var rows = new RowCollector();

        var match = rows.compare(KEY, 1.0, 1.0, RowCollector.NONE, ExpectedDeviation.FOREX_SPLIT, null);
        assertThat(match.getStatus(), is(CrossCheckRow.MATCH));
        assertThat(match.getDelta(), is(0.0));

        var expected = rows.compare(KEY, 1.0, 2.0, RowCollector.NONE, ExpectedDeviation.SHORT_SELLING_SPLIT,
                        "note");
        assertThat(expected.getStatus(), is(CrossCheckRow.EXPECTED));
        assertThat(expected.getReason().startsWith(ExpectedDeviation.SHORT_SELLING_SPLIT.getReason()), is(true));
        assertThat(expected.getDelta(), is(-1.0));

        var mismatch = rows.compare(KEY, 1.0, 2.0, RowCollector.NONE);
        assertThat(mismatch.getStatus(), is(CrossCheckRow.MISMATCH));

        var none = rows.noUpstreamEquivalent(KEY, 5.0, "fork-only");
        assertThat(none.getStatus(), is(CrossCheckRow.NO_UPSTREAM_EQUIVALENT));
        assertThat(none.getUpstreamValue(), is(nullValue()));
        assertThat(none.getReason(), is("no upstream equivalent: fork-only"));

        assertThat(rows.getRows().size(), is(4));
    }

    @Test
    public void nonFiniteValuesAreSerializedAsNull()
    {
        var row = new CrossCheckRow("a", null, null, "f", null, Double.NaN, Double.POSITIVE_INFINITY,
                        CrossCheckRow.MISMATCH, null);
        assertThat(row.getForkValue(), is(nullValue()));
        assertThat(row.getUpstreamValue(), is(nullValue()));
        assertThat(row.getDelta(), is(nullValue()));
    }

    @Test
    public void everyExpectedDeviationNamesItsSource()
    {
        for (ExpectedDeviation d : ExpectedDeviation.values())
            assertThat(d.name(), d.getReason().matches(".*(PR #7\\d|INT-\\d+|[0-9a-f]{9}).*"), is(true));
    }

    /** INT-439: the parts sum rows use an absolute tolerance only */
    @Test
    public void compareAbsoluteHasNoRelativeTolerance()
    {
        var rows = new RowCollector();
        assertThat(rows.compareAbsolute(KEY, 0.0443, 0.0443 + 1e-10, 1e-9, "n").getStatus(),
                        is(CrossCheckRow.MATCH));
        // within the relative 1e-6 of compare(), but more than 1e-9 apart
        assertThat(RowCollector.matches(1000.0, 1000.0 + 1e-7, RowCollector.NONE), is(true));
        assertThat(rows.compareAbsolute(KEY, 1000.0, 1000.0 + 1e-7, 1e-9, "n").getStatus(),
                        is(CrossCheckRow.MISMATCH));
        assertThat(rows.compareAbsolute(KEY, Double.NaN, 0.0, 1e-9, "n").getStatus(), is(CrossCheckRow.MISMATCH));
    }
}
