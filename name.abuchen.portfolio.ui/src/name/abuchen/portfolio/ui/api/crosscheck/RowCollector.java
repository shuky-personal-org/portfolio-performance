package name.abuchen.portfolio.ui.api.crosscheck;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Collects the rows of a cross-check and decides their status.
 * <p>
 * Matching: |fork - upstream| &lt;= 1e-6 * max(|fork|, |upstream|) + one
 * rounding unit of the served value. The rounding unit is 0.01 for money the
 * cross-check reads as exact amounts, 1 for the fork DTO fields that are
 * served in whole currency units (integer division of the amount), and 0 for
 * ratios and shares.
 */
public final class RowCollector
{
    public static final double RELATIVE_EPSILON = 1e-6;

    /** money read as an exact amount (cents) */
    public static final double CENTS = 0.01;
    /** money the fork serves in whole currency units (truncated) */
    public static final double WHOLE = 1.0;
    /** ratios, percentages, shares */
    public static final double NONE = 0.0;

    /** Identifies what a row compares. */
    public record Key(String area, String itemUuid, String itemName, String field, String period)
    {
        public Key withField(String otherField)
        {
            return new Key(area, itemUuid, itemName, otherField, period);
        }
    }

    private final List<CrossCheckRow> rows = Collections.synchronizedList(new ArrayList<>());

    public static boolean matches(Double fork, Double upstream, double roundingUnit)
    {
        if (fork == null || upstream == null)
            return false;
        if (fork.isNaN() && upstream.isNaN())
            return true;
        if (!Double.isFinite(fork) || !Double.isFinite(upstream))
            return fork.equals(upstream);

        double tolerance = RELATIVE_EPSILON * Math.max(Math.abs(fork), Math.abs(upstream)) + roundingUnit;
        // the 1e-9 absorbs the binary representation of the decimal unit
        return Math.abs(fork - upstream) <= tolerance + 1e-9;
    }

    /**
     * Compares the two values. A difference is 'expected' if the caller
     * passes the documented deviation that applies (it must have checked the
     * deviation's condition), else 'mismatch'.
     *
     * @param note
     *            optional context, kept on matches and mismatches as well
     */
    public CrossCheckRow compare(Key key, Double fork, Double upstream, double roundingUnit,
                    ExpectedDeviation expectedIfDifferent, String note)
    {
        String status;
        String reason;

        if (matches(fork, upstream, roundingUnit))
        {
            status = CrossCheckRow.MATCH;
            reason = note;
        }
        else if (expectedIfDifferent != null)
        {
            status = CrossCheckRow.EXPECTED;
            reason = expectedIfDifferent.getReason() + (note != null ? " (" + note + ")" : "");
        }
        else
        {
            status = CrossCheckRow.MISMATCH;
            reason = note;
        }

        return add(new CrossCheckRow(key.area(), key.itemUuid(), key.itemName(), key.field(), key.period(), fork,
                        upstream, status, reason));
    }

    public CrossCheckRow compare(Key key, Double fork, Double upstream, double roundingUnit)
    {
        return compare(key, fork, upstream, roundingUnit, null, null);
    }

    /** neither path has a value (e.g. no record for the period): agreement */
    public CrossCheckRow bothAbsent(Key key, String reason)
    {
        return add(new CrossCheckRow(key.area(), key.itemUuid(), key.itemName(), key.field(), key.period(), null,
                        null, CrossCheckRow.MATCH, reason));
    }

    public CrossCheckRow noUpstreamEquivalent(Key key, Double fork, String reason)
    {
        return add(new CrossCheckRow(key.area(), key.itemUuid(), key.itemName(), key.field(), key.period(), fork,
                        null, CrossCheckRow.NO_UPSTREAM_EQUIVALENT, "no upstream equivalent: " + reason));
    }

    /**
     * Compares with an absolute tolerance only (no relative part, no
     * rounding unit): 'match' when {@code |fork - upstream| <= tolerance},
     * else 'mismatch' (INT-439: the accumulated parts add up to the total).
     */
    public CrossCheckRow compareAbsolute(Key key, double fork, double upstream, double tolerance, String note)
    {
        boolean equal = Double.isFinite(fork) && Double.isFinite(upstream) && Math.abs(fork - upstream) <= tolerance;
        return add(new CrossCheckRow(key.area(), key.itemUuid(), key.itemName(), key.field(), key.period(), fork,
                        upstream, equal ? CrossCheckRow.MATCH : CrossCheckRow.MISMATCH, note));
    }

    public CrossCheckRow error(Key key, String message)
    {
        return add(new CrossCheckRow(key.area(), key.itemUuid(), key.itemName(), key.field(), key.period(), null,
                        null, CrossCheckRow.ERROR, message));
    }

    private CrossCheckRow add(CrossCheckRow row)
    {
        rows.add(row);
        return row;
    }

    /** the number of rows so far (a mark for {@link #rollbackTo(int)}) */
    public int size()
    {
        return rows.size();
    }

    /** removes the rows added after the mark (a comparison that is run again) */
    public void rollbackTo(int mark)
    {
        synchronized (rows)
        {
            while (rows.size() > mark)
                rows.remove(rows.size() - 1);
        }
    }

    /** appends the note to the reason of the mismatches added after the mark */
    public void annotateMismatchesFrom(int mark, String note)
    {
        synchronized (rows)
        {
            for (int i = mark; i < rows.size(); i++)
            {
                CrossCheckRow r = rows.get(i);
                if (!CrossCheckRow.MISMATCH.equals(r.getStatus()))
                    continue;
                rows.set(i, new CrossCheckRow(r.getArea(), r.getItemUuid(), r.getItemName(), r.getField(),
                                r.getPeriod(), r.getForkValue(), r.getUpstreamValue(), r.getStatus(),
                                r.getReason() != null ? r.getReason() + "; " + note : note));
            }
        }
    }

    public List<CrossCheckRow> getRows()
    {
        synchronized (rows)
        {
            return new ArrayList<>(rows);
        }
    }
}
