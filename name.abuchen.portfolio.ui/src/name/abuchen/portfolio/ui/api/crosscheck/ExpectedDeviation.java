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
     * INT-424: the fork values a short position at 0 (583649196, a29b48267:
     * PortfolioSnapshot#getValue, SecurityPosition#calculateValue,
     * ClientSnapshotIterator), upstream counts shares × price. Used on the
     * short-position diagnostics rows and on the counted row 'totalValue vs
     * the client total by upstream's short rule' when the client is net
     * short in a security.
     */
    SHORT_VALUED_ZERO("Fork short-selling model (583649196, a29b48267, INT-424): a short position has no market value, in the "
                    + "client total and the securities accounts alike (its proceeds are a realized gain at the sale); upstream's "
                    + "PortfolioSnapshot#getValue counts it as shares × price, a negative amount"),

    /**
     * INT-424 (G-F6): a security held long in one securities account and
     * short in another. The client total values the joint portfolio, where
     * the two net, while each account values its short at 0, so the accounts
     * exceed the client total by exactly the netted part.
     */
    SHORT_NETTED_IN_CLIENT_TOTAL("Fork short-selling model (G-F6, INT-424): a security held long in one securities account and "
                    + "short in another nets in the client total's joint portfolio, while each account values its short at 0; the "
                    + "accounts exceed the client total by the netted long value"),

    /**
     * INT-426 (G-F10, INT-406 a4a5dc4dd): the fork's accumulated TTWROR split
     * (ClientIndex) leaves the currency part out of the unrealized and
     * realized parts, because the forex part reports it. Main counted it in
     * both. 'Expected' only when the served part equals the canary rule
     * recomputed over the same daily money series, so the gap to main's
     * rule is exactly the currency part. Note: the realized money line
     * (ClientPerformanceSnapshot REALIZED_CAPITAL_GAINS) still contains its
     * currency part and FOREX_CAPITAL_GAINS is unrealized only, so only the
     * unrealized % moves with its money line.
     */
    ACCUMULATED_SPLIT_WITHOUT_FOREX("Fork accumulated split (G-F10, INT-406 a4a5dc4dd, INT-426): the unrealized and realized "
                    + "TTWROR parts exclude their currency part, which the forex part reports; main's rule counted it twice "
                    + "(in the part and in forex). The reference is main's money rule (forex included) over the canary's money, "
                    + "growth weighted as the canary links its parts since INT-439, so the gap is exactly the currency part; "
                    + "it is not stable's served value (INT-430: other daily money; INT-439: stable chain-links each part). "
                    + "The unrealized % then moves with the capitalGains money line; the "
                    + "realized money line still contains its currency part (open decision)"),

    /**
     * INT-434: stable's daily-accumulated unrealized (main's
     * DailyCapitalGainsCalculation) sits below its own range value. 'Expected'
     * only when main's rule plus the listed causes, switched to the canary's
     * behaviour one at a time, reproduces the canary's range value within 1
     * unit (the residual).
     */
    DAILY_VS_RANGE_STABLE_RULE("Stable's daily-accumulated realized, unrealized or total (main's DailyCapitalGainsCalculation) differs from the "
                    + "range value by the listed causes (INT-434): the interval-end exchange rate (main :335 vs upstream-sync :585), "
                    + "G-C7, G-C2 per-portfolio FIFO, G-C3 order, the recorded transaction rate, short covers and shares held; the "
                    + "canary's daily accumulation equals its range value; the residual after the causes is within 1 unit");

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
