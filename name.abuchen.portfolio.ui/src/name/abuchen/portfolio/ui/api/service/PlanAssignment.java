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
                Map<PortfolioTransaction, Set<String>> bookedIds)
{
    /** Return null rather than choosing an execution owner by report order. */
    Map<BuySellEntry, PortfolioTransaction> uniqueBest()
    {
        var best = solve(Map.of());
        if (best.isEmpty())
            return best;

        // Penalize reuse of each booking's original execution, including equivalent
        // anonymous copies. Swapping copies cannot hide a genuinely different optimum.
        Map<PortfolioTransaction, BuySellEntry> owners = new HashMap<>();
        best.forEach((row, booking) -> owners.put(booking, row));
        var alternative = solve(owners);
        return alternative.entrySet().stream().allMatch(e -> equivalent(e.getKey(), owners.get(e.getValue())))
                        ? best : null;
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
        return priority(base, shifted, anonymous, !CanaryDuplicates.sameFill(trade, booking),
                        anonymous && !confirmation, anonymous && !bookedIds.get(booking).isEmpty(),
                        confirmation && !CanaryDuplicates.reconciled(booking), equivalent(row, avoid.get(booking)));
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
