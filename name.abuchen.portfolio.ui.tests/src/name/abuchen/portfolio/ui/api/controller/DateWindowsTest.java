package name.abuchen.portfolio.ui.api.controller;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.util.Interval;

/**
 * INT-404: the top movers window is (today - days, today] like upstream's
 * intervals (G-F3), and the DCA date is capped at today (G-F9).
 */
@SuppressWarnings("nls")
public class DateWindowsTest
{
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 17);

    /**
     * G-F3. Before: the start was today - (days - 1), so days=1 was
     * Interval.of(today, today) (no days, no movers) and days=3 covered 2 days.
     */
    @Test
    public void testTopMoversWindowCoversTheRequestedDays()
    {
        Interval one = PortfolioController.topMoversInterval(TODAY, 1);
        assertThat(one.getStart(), is(TODAY.minusDays(1)));
        assertThat(one.getEnd(), is(TODAY));
        // before: start = today, i.e. an empty interval
        assertThat(one.contains(TODAY), is(true));
        assertThat(one.contains(TODAY.minusDays(1)), is(false));

        Interval three = PortfolioController.topMoversInterval(TODAY, 3);
        // before: start = today - 2 (2 days)
        assertThat(three.getStart(), is(TODAY.minusDays(3)));
    }

    /** G-F9. Before: a future date was used as is (and echoed). */
    @Test
    public void testDcaDateIsCappedAtToday()
    {
        // before: 2027-03-01
        assertThat(TaxonomiesController.capDate(LocalDate.of(2027, 3, 1), TODAY), is(TODAY));
        assertThat(TaxonomiesController.capDate(TODAY, TODAY), is(TODAY));
        assertThat(TaxonomiesController.capDate(LocalDate.of(2026, 1, 1), TODAY), is(LocalDate.of(2026, 1, 1)));
    }
}
