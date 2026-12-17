package name.abuchen.portfolio.ui.api.crosscheck;

/**
 * The documented, intended deviations of the fork's calculation paths from
 * upstream's engine (EP-11 R11). This is the only list of them in the code;
 * docs/UPSTREAM-SYNC-NOTES.md ("Cross-check endpoint") lists the same entries.
 * A cross-check row is 'expected' only with one of these reasons, and only
 * under the condition documented on the entry.
 */
public enum ExpectedDeviation
{
    /**
     * The fork splits the unrealized forex gain out of CAPITAL_GAINS into
     * FOREX_CAPITAL_GAINS. Upstream has one line, so the cross-check compares
     * the sum; a single part is 'expected' when the sum matches.
     */
    FOREX_SPLIT("Fork forex split (d1b3d19ef, 09067d216): unrealized forex gains are a separate FOREX_CAPITAL_GAINS line; "
                    + "upstream has one CAPITAL_GAINS line, the sum is compared"),

    /**
     * Covered shorts (fork PRs #71/#72): the fork's FIFO and daily paths book
     * the cover against realized (unrealized 0 for a closed short). 'Expected'
     * only when realized + unrealized matches upstream.
     */
    SHORT_SELLING_SPLIT("Fork short-selling semantics (00fb09180, PR #71/#72/#77): a cover is booked against realized, "
                    + "unrealized is 0 for a closed short; the realized + unrealized total matches upstream"),

    /**
     * The fork's API calculates the per-security records in the security
     * currency ({@code enforceBaseCurrency == false}) and converts the result
     * to the base currency at today's rate. Upstream's desktop calculates in
     * the base currency with the historic rates. 'Expected' only when the
     * fork value matches upstream's engine run in the security currency.
     */
    ENFORCE_BASE_CURRENCY("Fork enforceBaseCurrency=false (11b07e083, c217a3c1c): figures are calculated in the security currency "
                    + "(base-currency figures converted at today's rate); matches upstream's engine in the security currency"),

    /**
     * A short in one portfolio covered by a purchase in another portfolio:
     * the FIFO matches shorts per portfolio, the daily calculation nets them
     * per security (DECISIONS 2026-12-16 18:13).
     */
    SHORT_CROSS_PORTFOLIO("Fork-internal difference (PR #72, DECISIONS 2026-12-16 18:13): a short in one portfolio is covered "
                    + "by a buy in another portfolio; FIFO matches shorts per portfolio, DailyCapitalGainsCalculation nets per security"),

    /**
     * A short covered inside the period: moving average still books the cover
     * as a lot, while FIFO (and the daily series) book the cover cost, so
     * split and total differ by the cover cost. Documented for a short open at
     * the period start (ForkApiPerformanceParityTest case C: FIFO 817.16 vs
     * moving average 917.97 EUR); the cross-check found the same difference
     * for a short opened and covered inside the period, so the condition is
     * "a cover inside the period". Applies only to the FIFO-like daily series
     * compared with the moving-average total, and only if that series matches
     * FIFO and the rest of the portfolio matches (see
     * CrossCheckService#scoped).
     */
    SHORT_COVER_MOVING_AVERAGE("Fork-internal difference (PR #72 addendum, DECISIONS 2026-12-16 18:13): a short covered "
                    + "inside the period (e.g. open at the period start); moving average books the cover as a lot, FIFO books the "
                    + "cover cost, so split and total differ by the cover cost (ForkApiPerformanceParityTest case C: 817.16 vs 917.97 EUR)");

    private final String reason;

    ExpectedDeviation(String reason)
    {
        this.reason = reason;
    }

    public String getReason()
    {
        return reason;
    }
}
