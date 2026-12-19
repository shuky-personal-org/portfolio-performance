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
                        Interval.of(DailyVsRangeFixture.WINDOW_START, DailyVsRangeFixture.WINDOW_END), 3);
    }

    @Test
    public void everySampleIsExplainedByTheCauses()
    {
        var rows = rows();
        var main = rows.stream().filter(r -> CrossCheckService.AREA_DAILY_VS_RANGE.equals(r.getArea())
                        && r.getField().startsWith("unrealized: main's rule")).toList();
        assertThat(main.size(), is(4)); // 3 samples + the end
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
        // the end date values at its own rate on both sides, so (a) shows on an earlier sample
        LocalDate end = LocalDate.parse("2015-01-14");
        for (var cause : MainRuleDaily.Cause.values())
        {
            var contribution = rows.stream().filter(r -> r.getField().equals("dailyVsRange cause " + cause.name())
                            && r.getPeriod().startsWith(end.toString())).findFirst().orElseThrow();
            // the fixture has no recorded rates and no short
            boolean exercised = cause != MainRuleDaily.Cause.COST_RATE
                            && cause != MainRuleDaily.Cause.SHORTS_AND_SHARES_HELD;
            assertThat(cause + " " + contribution, Math.abs(contribution.getForkValue()) > 0.0, is(exercised));
        }
        var residual = rows.stream().filter(r -> r.getField().equals("dailyVsRange residual")
                        && r.getPeriod().startsWith(end.toString())).findFirst().orElseThrow();
        assertThat(residual.toString(), residual.getForkValue(), closeTo(0.0, 1.0));
    }
}
