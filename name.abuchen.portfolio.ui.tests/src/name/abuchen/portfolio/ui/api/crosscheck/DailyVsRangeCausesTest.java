package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

import java.time.LocalDate;
import java.util.List;

import org.junit.Test;

import name.abuchen.portfolio.junit.TestCurrencyConverter;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-434: the Cross-check section 'Daily chart vs range: stable's rule' on a
 * fixture with a foreign-currency security and a moving rate: every sample
 * is 'expected' (the residual after the causes is within 1 unit), the
 * canary's daily accumulation equals its range value, and the causes
 * contribute where the fixture exercises them.
 */
@SuppressWarnings("nls")
public class DailyVsRangeCausesTest
{
    private static List<CrossCheckRow> rows()
    {
        return CrossCheckService.dailyVsRangeRows(DailyVsRangeFixture.client(),
                        new TestCurrencyConverter(CurrencyUnit.EUR),
                        Interval.of(DailyVsRangeFixture.WINDOW_START, DailyVsRangeFixture.WINDOW_END), 4);
    }

    @Test
    public void everySampleIsExplainedByTheCauses()
    {
        var rows = rows();
        var main = rows.stream().filter(r -> CrossCheckService.AREA_DAILY_VS_RANGE.equals(r.getArea())
                        && r.getField().startsWith("unrealized: main's rule")).toList();
        assertThat(main.size(), is(4)); // 4 evenly spaced dates, the last is the end
        for (var row : main)
        {
            assertThat(row.toString(), row.getStatus(),
                            org.hamcrest.Matchers.anyOf(is(CrossCheckRow.EXPECTED), is(CrossCheckRow.MATCH)));
        }
        assertThat(main.stream().filter(r -> CrossCheckRow.EXPECTED.equals(r.getStatus())).count(),
                        greaterThan(0L));
        for (var row : main.stream().filter(r -> CrossCheckRow.EXPECTED.equals(r.getStatus())).toList())
            assertThat(row.toString(), row.getReason().startsWith(ExpectedDeviation.DAILY_VS_RANGE_STABLE_RULE.getReason()),
                            is(true));
    }

    @Test
    public void theCanaryDailyEqualsItsRange()
    {
        var daily = rows().stream().filter(r -> r.getField().startsWith("unrealized: canary daily accumulated"))
                        .toList();
        assertThat(daily.size(), is(4));
        for (var row : daily)
            assertThat(row.toString(), row.getStatus(), is(CrossCheckRow.MATCH));
    }

    @Test
    public void eachCauseContributesAndTheResidualIsZero()
    {
        var rows = rows();
        // the fixture exercises every cause, including the recorded rate (e1)
        // and the short cover (e2)
        for (var cause : MainRuleDaily.Cause.values())
        {
            var contributions = rows.stream().filter(r -> r.getField().equals("dailyVsRange cause " + cause.name()))
                            .toList();
            assertThat(cause.name(), contributions.size(), is(4));
            assertThat(cause + " " + contributions, contributions.stream().anyMatch(r -> Math.abs(r.getForkValue()) > 0.0),
                            is(true));
        }
        var residuals = rows.stream().filter(r -> r.getField().equals("dailyVsRange residual")).toList();
        assertThat(residuals.size(), is(4));
        for (var residual : residuals)
            assertThat(residual.toString(), residual.getForkValue(), closeTo(0.0, 1.0));
    }

    @Test
    public void sampleDatesAreSpacedEvenlyAsTheCard()
    {
        var window = CrossCheckService.dailyVsRangeWindow(LocalDate.parse("2026-12-19"));
        var days = CrossCheckService.dailyVsRangeSamples(window, 13);
        assertThat(days.size(), is(13));
        assertThat(days.get(0), is(LocalDate.parse("2026-01-16")));
        assertThat(days.get(4), is(LocalDate.parse("2026-05-08")));
        assertThat(days.get(12), is(LocalDate.parse("2026-12-19")));
        // round(365 * 7 / 13) = 197: one day after 28 * 7 = 196
        assertThat(days.get(6), is(LocalDate.parse("2025-12-19").plusDays(197)));
    }

    private static List<CrossCheckRow> ytdRows()
    {
        return CrossCheckService.dailyVsRangeYtdRows(DailyVsRangeYtdFixture.client(),
                        new TestCurrencyConverter(CurrencyUnit.EUR),
                        Interval.of(DailyVsRangeYtdFixture.WINDOW_START, DailyVsRangeYtdFixture.WINDOW_END), 4);
    }

    /** INT-437: YTD rows for realized, unrealized and total, with the January 1 and 2 and end dates */
    @Test
    public void ytdHasRowsForAllThreeSeriesAtTheListedDates()
    {
        var rows = ytdRows();
        var days = CrossCheckService.dailyVsRangeYtdSamples(Interval.of(DailyVsRangeYtdFixture.WINDOW_START,
                        DailyVsRangeYtdFixture.WINDOW_END), 4);
        assertThat(days.contains(LocalDate.parse("2015-01-01")), is(true));
        assertThat(days.contains(LocalDate.parse("2015-01-02")), is(true));
        assertThat(days.get(days.size() - 1), is(DailyVsRangeYtdFixture.WINDOW_END));
        for (var series : List.of("realized", "unrealized", "total"))
        {
            var main = rows.stream()
                            .filter(r -> r.getField().equals("YTD " + series + ": main's rule vs the canary's range"))
                            .toList();
            assertThat(series, main.size(), is(days.size()));
            for (var row : main)
                assertThat(row.toString(), row.getStatus(),
                                org.hamcrest.Matchers.anyOf(is(CrossCheckRow.EXPECTED), is(CrossCheckRow.MATCH)));
            var daily = rows.stream()
                            .filter(r -> r.getField().equals("YTD " + series + ": canary daily accumulated vs range"))
                            .toList();
            assertThat(series, daily.size(), is(days.size()));
            for (var row : daily)
                assertThat(row.toString(), row.getStatus(), is(CrossCheckRow.MATCH));
        }
    }

    /** the December 31 purchase is processed twice by main's rule (G-C7), which moves realized or unrealized */
    @Test
    public void ytdCausesExplainTheYearBoundaryAndTheResidualIsZero()
    {
        var rows = ytdRows();
        var residuals = rows.stream().filter(r -> r.getField().startsWith("YTD dailyVsRange residual")).toList();
        assertThat(residuals.size(), is(3 * CrossCheckService.dailyVsRangeYtdSamples(
                        Interval.of(DailyVsRangeYtdFixture.WINDOW_START, DailyVsRangeYtdFixture.WINDOW_END), 4).size()));
        for (var residual : residuals)
            assertThat(residual.toString(), residual.getForkValue(), closeTo(0.0, 1.0));
        // G-C7 contributes on the day-start purchase, the short cover on the realized series
        assertThat(rows.stream().anyMatch(r -> r.getField().equals("YTD dailyVsRange cause START_DAY (unrealized)")
                        && Math.abs(r.getForkValue()) > 0.0), is(true));
        assertThat(rows.stream().anyMatch(
                        r -> r.getField().equals("YTD dailyVsRange cause SHORTS_AND_SHARES_HELD (realized)")
                                        && Math.abs(r.getForkValue()) > 0.0),
                        is(true));
    }
}
