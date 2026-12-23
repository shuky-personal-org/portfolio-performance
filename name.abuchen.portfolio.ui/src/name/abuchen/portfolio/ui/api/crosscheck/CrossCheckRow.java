package name.abuchen.portfolio.ui.api.crosscheck;

/**
 * One compared quantity of the cross-check: the value the fork's own path
 * serves and the value of upstream's engine, for the same item, field and
 * period.
 */
public final class CrossCheckRow
{
    public static final String MATCH = "match";
    public static final String EXPECTED = "expected";
    public static final String MISMATCH = "mismatch";
    /** the fork serves a value that upstream has no calculation for */
    public static final String NO_UPSTREAM_EQUIVALENT = "no_upstream_equivalent";
    /** one of the two paths failed; the reason has the message */
    public static final String ERROR = "error";

    private final String area;
    private final String itemUuid;
    private final String itemName;
    private final String field;
    private final String period;
    private final Double forkValue;
    private final Double upstreamValue;
    private final Double delta;
    private final String status;
    private final String reason;

    public CrossCheckRow(String area, String itemUuid, String itemName, String field, String period, Double forkValue,
                    Double upstreamValue, String status, String reason)
    {
        this.area = area;
        this.itemUuid = itemUuid;
        this.itemName = itemName;
        this.field = field;
        this.period = period;
        this.forkValue = finiteOrNull(forkValue);
        this.upstreamValue = finiteOrNull(upstreamValue);
        this.delta = this.forkValue != null && this.upstreamValue != null ? this.forkValue - this.upstreamValue : null;
        this.status = status;
        this.reason = reason;
    }

    /** JSON has no NaN or infinity */
    private static Double finiteOrNull(Double value)
    {
        return value != null && Double.isFinite(value) ? value : null;
    }

    public String getArea()
    {
        return area;
    }

    public String getItemUuid()
    {
        return itemUuid;
    }

    public String getItemName()
    {
        return itemName;
    }

    public String getField()
    {
        return field;
    }

    public String getPeriod()
    {
        return period;
    }

    public Double getForkValue()
    {
        return forkValue;
    }

    public Double getUpstreamValue()
    {
        return upstreamValue;
    }

    public Double getDelta()
    {
        return delta;
    }

    public String getStatus()
    {
        return status;
    }

    public String getReason()
    {
        return reason;
    }

    @Override
    public String toString()
    {
        return area + " | " + itemName + " | " + field + " | " + period + " | fork=" + forkValue + " upstream="
                        + upstreamValue + " | " + status + (reason != null ? " | " + reason : "");
    }
}
