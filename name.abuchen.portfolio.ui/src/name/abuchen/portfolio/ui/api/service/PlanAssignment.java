package name.abuchen.portfolio.ui.api.service;

import java.util.HashMap;
import java.util.Map;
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

        // Among equally good assignments, minimize reuse of the first solution's edges.
        // Any distinct optimum must reuse fewer, so two solves suffice to detect ambiguity.
        var alternative = solve(best);
        return best.equals(alternative) ? best : null;
    }

    private long cost(BuySellEntry row, PortfolioTransaction booking, Map<BuySellEntry, PortfolioTransaction> avoid)
    {
        var date = row.getPortfolioTransaction().getDateTime().toLocalDate();
        // Each priority outweighs all lower priorities across the whole report:
        // same day, identified row, anonymous booking for an anonymous row, tie probe.
        long base = candidates.size() + 1L;
        long cost = date.equals(booking.getDateTime().toLocalDate()) ? 0 : base * base * base;
        if (anonymousRows.contains(row))
            cost += base * base + (bookedIds.get(booking).isEmpty() ? 0 : base);
        return cost + (avoid.get(row) == booking ? 1 : 0);
    }

    private Map<BuySellEntry, PortfolioTransaction> solve(Map<BuySellEntry, PortfolioTransaction> avoid)
    {
        Map<BuySellEntry, PortfolioTransaction> matches = new HashMap<>();
        Map<PortfolioTransaction, BuySellEntry> owners = new HashMap<>();
        while (true)
        {
            // Shortest augmenting path from any unmatched execution to any free booking.
            // Reversing an existing assignment refunds its cost, so relax negative edges too.
            Map<BuySellEntry, Long> distance = new HashMap<>();
            Map<PortfolioTransaction, BuySellEntry> predecessor = new HashMap<>();
            for (var row : candidates.keySet())
                if (!matches.containsKey(row))
                    distance.put(row, 0L);

            PortfolioTransaction end = null;
            long minimum = Long.MAX_VALUE;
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
                        long next = distance.get(row) + cost(row, booking, avoid);
                        if (owner == null)
                        {
                            if (next < minimum)
                            {
                                minimum = next;
                                end = booking;
                                predecessor.put(booking, row);
                            }
                        }
                        else
                        {
                            next -= cost(owner, booking, avoid);
                            if (next < distance.getOrDefault(owner, Long.MAX_VALUE))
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
