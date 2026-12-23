package name.abuchen.portfolio.ui.api.service;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.PortfolioTransaction;

/** Maximum coverage first, then the most same-day plan executions. */
record PlanAssignment(Map<BuySellEntry, Set<PortfolioTransaction>> candidates, Set<BuySellEntry> anonymousRows,
                Map<PortfolioTransaction, Set<String>> bookedIds, Set<PortfolioTransaction> generated)
{
    /** Return null rather than choosing an execution owner by report order. */
    Map<BuySellEntry, PortfolioTransaction> uniqueBest()
    {
        var best = solve(null);
        if (best.isEmpty())
            return best;

        // Probe for changes in actual ownership, not which ordinary duplicate
        // absorbed a copy. A lost owner and a newly assigned owner both lower
        // the probe score, even when the number of ordinary matches changes.
        var owners = outcomes(best);
        var alternative = outcomes(solve(owners));
        if (!owners.keySet().equals(alternative.keySet()))
            return null;
        return alternative.entrySet().stream().allMatch(e -> equivalent(e.getValue(), owners.get(e.getKey())))
                        ? best : null;
    }

    private Map<PortfolioTransaction, BuySellEntry> outcomes(Map<BuySellEntry, PortfolioTransaction> matches)
    {
        Map<PortfolioTransaction, BuySellEntry> owners = new HashMap<>();
        matches.forEach((row, booking) -> {
            if (!ordinaryCopy(row, booking))
                owners.put(booking, row);
        });
        return owners;
    }

    private boolean ordinaryCopy(BuySellEntry row, PortfolioTransaction booking)
    {
        // Ordinary candidates already match the exact fill and cash route. Only
        // collapse financially identical occurrences that cannot attach an ID.
        return anonymousRows.contains(row) && !generated.contains(booking)
                        && CanaryDuplicates.sameUnits(row.getPortfolioTransaction(), booking);
    }

    private boolean equivalent(BuySellEntry row, BuySellEntry other)
    {
        if (row == other)
            return true;
        if (other == null || !anonymousRows.contains(row) || !anonymousRows.contains(other))
            return false;
        var a = row.getPortfolioTransaction();
        var b = other.getPortfolioTransaction();
        return a.getType() == b.getType() && CanaryDuplicates.sameFill(a, b) && CanaryDuplicates.sameUnits(a, b)
                        && Objects.equals(a.getNote(), b.getNote());
    }

    private BigInteger cost(BuySellEntry row, PortfolioTransaction booking, Map<PortfolioTransaction, BuySellEntry> avoid)
    {
        var trade = row.getPortfolioTransaction();
        boolean anonymous = anonymousRows.contains(row);
        // One digit per priority, with no carry even across the whole assignment.
        var base = BigInteger.valueOf(candidates.size() + 1L);
        boolean shifted = !trade.getDateTime().toLocalDate().equals(booking.getDateTime().toLocalDate());
        boolean confirmation = anonymous && CanaryDuplicates.sameUnits(trade, booking);
        boolean keyed = !bookedIds.get(booking).isEmpty();
        boolean estimate = generated.contains(booking) && !keyed && !CanaryDuplicates.reconciled(booking);
        var rank = priority(base, shifted, anonymous, !CanaryDuplicates.sameFill(trade, booking),
                        anonymous && !confirmation, confirmation && estimate, anonymous && keyed,
                        confirmation && !CanaryDuplicates.reconciled(booking));
        if (avoid == null)
            return rank;
        // Neutral for ordinary copies, +1 for retaining an owner, -1 for a new one.
        int probe = ordinaryCopy(row, booking) ? 0 : equivalent(row, avoid.get(booking)) ? 1 : -1;
        return rank.multiply(base.shiftLeft(1)).add(BigInteger.valueOf(probe));
    }

    private static BigInteger priority(BigInteger base, boolean... penalties)
    {
        var result = BigInteger.ZERO;
        for (boolean penalty : penalties)
            result = result.multiply(base).add(penalty ? BigInteger.ONE : BigInteger.ZERO);
        return result;
    }

    private Map<BuySellEntry, PortfolioTransaction> solve(Map<PortfolioTransaction, BuySellEntry> avoid)
    {
        // Compare financial units once per edge, not on every path relaxation.
        Map<BuySellEntry, Map<PortfolioTransaction, BigInteger>> costs = new HashMap<>();
        candidates.forEach((row, bookings) -> {
            Map<PortfolioTransaction, BigInteger> edges = new HashMap<>();
            bookings.forEach(booking -> edges.put(booking, cost(row, booking, avoid)));
            costs.put(row, edges);
        });
        Map<BuySellEntry, PortfolioTransaction> matches = new HashMap<>();
        Map<PortfolioTransaction, BuySellEntry> owners = new HashMap<>();
        while (true)
        {
            // Shortest augmenting path from any unmatched execution to any free booking.
            // Reversing an existing assignment refunds its cost, so relax negative edges too.
            Map<BuySellEntry, BigInteger> distance = new HashMap<>();
            Map<PortfolioTransaction, BuySellEntry> predecessor = new HashMap<>();
            for (var row : candidates.keySet())
                if (!matches.containsKey(row))
                    distance.put(row, BigInteger.ZERO);

            PortfolioTransaction end = null;
            BigInteger minimum = null;
            boolean changed;
            do
            {
                changed = false;
                for (var row : candidates.keySet())
                {
                    if (!distance.containsKey(row))
                        continue;
                    for (var booking : candidates.get(row))
                    {
                        var owner = owners.get(booking);
                        if (owner == row)
                            continue;
                        var next = distance.get(row).add(costs.get(row).get(booking));
                        if (owner == null)
                        {
                            if (minimum == null || next.compareTo(minimum) < 0)
                            {
                                minimum = next;
                                end = booking;
                                predecessor.put(booking, row);
                            }
                        }
                        else
                        {
                            next = next.subtract(costs.get(owner).get(booking));
                            if (!distance.containsKey(owner) || next.compareTo(distance.get(owner)) < 0)
                            {
                                distance.put(owner, next);
                                predecessor.put(booking, row);
                                changed = true;
                            }
                        }
                    }
                }
            }
            while (changed);

            if (end == null)
                return matches;
            while (end != null)
            {
                var row = predecessor.get(end);
                owners.put(end, row);
                end = matches.put(row, end);
            }
        }
    }
}
