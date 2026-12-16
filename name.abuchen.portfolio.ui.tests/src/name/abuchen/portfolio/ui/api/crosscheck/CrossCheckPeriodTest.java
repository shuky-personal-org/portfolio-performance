package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.LocalDate;
import java.util.HashSet;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class CrossCheckPeriodTest
{
    private static final LocalDate TODAY = LocalDate.parse("2026-12-16");

    @Test
    public void defaultPeriods()
    {
        var client = new Client();
        new AccountBuilder().deposit_("2020-05-04", 100).addTo(client);

        var periods = CrossCheckPeriod.parse(null, client, TODAY);

        assertThat(periods.size(), is(7));
        assertThat(periods.get(0).interval(), is(Interval.of(LocalDate.parse("2026-12-15"), TODAY)));
        assertThat(periods.get(1).interval(), is(Interval.of(LocalDate.parse("2025-12-31"), TODAY)));
        assertThat(periods.get(2).interval(), is(Interval.of(LocalDate.parse("2025-12-16"), TODAY)));
        assertThat(periods.get(3).interval(), is(Interval.of(LocalDate.parse("2023-12-16"), TODAY)));
        assertThat(periods.get(4).interval(), is(Interval.of(LocalDate.parse("2020-05-03"), TODAY)));
        assertThat(periods.get(5).interval(),
                        is(Interval.of(LocalDate.parse("2024-12-31"), LocalDate.parse("2025-12-31"))));
        assertThat(periods.get(6).interval(),
                        is(Interval.of(LocalDate.parse("2023-12-31"), LocalDate.parse("2024-12-31"))));
        assertThat(periods.get(1).label(), is("YTD (2025-12-31..2026-12-16]"));
    }

    @Test
    public void customRange()
    {
        var periods = CrossCheckPeriod.parse("ytd, 2024-03-31_2024-06-30", new Client(), TODAY);
        assertThat(periods.size(), is(2));
        assertThat(periods.get(1).interval(),
                        is(Interval.of(LocalDate.parse("2024-03-31"), LocalDate.parse("2024-06-30"))));
    }

    @Test(expected = IllegalArgumentException.class)
    public void unknownCode()
    {
        CrossCheckPeriod.parse("2W", new Client(), TODAY);
    }

    @Test(expected = IllegalArgumentException.class)
    public void tooManyPeriods()
    {
        CrossCheckPeriod.parse("1D,1D,1D,1D,1D,1D,1D,1D,1D,1D,1D,1D,1D", new Client(), TODAY);
    }

    @Test
    public void sampleDaysAreTheLast90DaysPlusMonthEnds()
    {
        var days = CrossCheckService.sampleDays(TODAY, 120);
        assertThat(days.size(), is(120));
        assertThat(new HashSet<>(days).size(), is(120));
        assertThat(days.get(0), is(TODAY));
        assertThat(days.get(89), is(TODAY.minusDays(89)));
        // the month-ends before the 90 days
        assertThat(days.get(90), is(LocalDate.parse("2026-08-31")));
        assertThat(days.get(91), is(LocalDate.parse("2026-07-31")));

        assertThat(CrossCheckService.sampleDays(TODAY, 10).size(), is(10));
    }
}
