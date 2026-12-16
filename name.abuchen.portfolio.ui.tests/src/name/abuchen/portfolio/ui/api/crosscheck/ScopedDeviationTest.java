package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

import java.util.Map;
import java.util.Set;

import org.junit.Test;

import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.ui.api.crosscheck.CrossCheckService.Candidate;
import name.abuchen.portfolio.ui.api.crosscheck.CrossCheckService.Gains;
import name.abuchen.portfolio.ui.api.crosscheck.CrossCheckService.Part;

/**
 * A portfolio-wide row is a documented deviation only if the difference lies
 * within the securities the deviation applies to (review INT-395 F1/F2).
 */
@SuppressWarnings("nls")
public class ScopedDeviationTest
{
    private final Security shorted = new Security("shorted", CurrencyUnit.EUR);
    private final Security unrelated = new Security("unrelated", CurrencyUnit.EUR);

    private static long[] realized(double amount)
    {
        return new long[] { Values.Amount.factorize(amount), 0, 0, 0 };
    }

    private static Gains gains(Security a, double amountA, Security b, double amountB)
    {
        return new Gains(Map.of(a, realized(amountA), b, realized(amountB)));
    }

    private ExpectedDeviation check(Gains fork, Gains upstream, boolean precondition)
    {
        return CrossCheckService.scoped(fork.realizedAmount(), upstream.realizedAmount(), 0.01, Part.REALIZED, fork,
                        upstream,
                        new Candidate(ExpectedDeviation.SHORT_CROSS_PORTFOLIO, Set.of(shorted), precondition));
    }

    @Test
    public void differenceWithinTheAffectedSecurityIsExpected()
    {
        assertThat(check(gains(shorted, 100, unrelated, 50), gains(shorted, 70, unrelated, 50), true),
                        is(ExpectedDeviation.SHORT_CROSS_PORTFOLIO));
    }

    @Test
    public void differenceInAnUnrelatedSecurityStaysAMismatch()
    {
        // the shorted security differs too, but so does the unrelated one
        assertThat(check(gains(shorted, 100, unrelated, 50), gains(shorted, 70, unrelated, 40), true),
                        is(nullValue()));
        // only the unrelated security differs
        assertThat(check(gains(shorted, 100, unrelated, 50), gains(shorted, 100, unrelated, 40), true),
                        is(nullValue()));
    }

    @Test
    public void unmetPreconditionIsNoWaiver()
    {
        assertThat(check(gains(shorted, 100, unrelated, 50), gains(shorted, 70, unrelated, 50), false),
                        is(nullValue()));
    }
}
