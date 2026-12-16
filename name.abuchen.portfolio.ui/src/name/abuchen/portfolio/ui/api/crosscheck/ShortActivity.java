package name.abuchen.portfolio.ui.api.crosscheck;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.util.Interval;

/**
 * Short positions of a security relative to an interval, used to decide
 * whether a difference is one of the documented short-selling deviations
 * ({@link ExpectedDeviation}). Shares are tracked per portfolio (transfers
 * move shares between portfolios) and for the client.
 *
 * @param hadShort
 *            a portfolio was short at the start of the interval or went short
 *            inside it
 * @param crossPortfolio
 *            during the interval (at its start or after a transaction inside
 *            it), a portfolio was short while another portfolio held the
 *            security (a short covered or netted by a holding in another
 *            portfolio)
 * @param openAtStartCoveredInside
 *            a portfolio was short at the start of the interval and bought
 *            inside the interval while still short
 * @param coveredInside
 *            a portfolio bought inside the interval while short (a cover),
 *            whether the short was open at the start or opened inside
 */
public record ShortActivity(boolean hadShort, boolean crossPortfolio, boolean openAtStartCoveredInside,
                boolean coveredInside)
{
    public static final ShortActivity NONE = new ShortActivity(false, false, false, false);

    public boolean any()
    {
        return hadShort || crossPortfolio || openAtStartCoveredInside || coveredInside;
    }

    private record Entry(Portfolio portfolio, PortfolioTransaction transaction)
    {
    }

    public static Map<Security, ShortActivity> analyze(Client client, Interval interval)
    {
        Map<Security, List<Entry>> bySecurity = new HashMap<>();
        for (Portfolio portfolio : client.getPortfolios())
            for (PortfolioTransaction t : portfolio.getTransactions())
                if (t.getSecurity() != null && !t.getDateTime().toLocalDate().isAfter(interval.getEnd()))
                    bySecurity.computeIfAbsent(t.getSecurity(), s -> new java.util.ArrayList<>())
                                    .add(new Entry(portfolio, t));

        Map<Security, ShortActivity> answer = new HashMap<>();
        for (var e : bySecurity.entrySet())
        {
            var activity = analyze(e.getValue(), interval);
            if (activity.any())
                answer.put(e.getKey(), activity);
        }
        return answer;
    }

    private static ShortActivity analyze(List<Entry> entries, Interval interval)
    {
        entries.sort(Comparator.comparing(e -> e.transaction().getDateTime()));

        Map<Portfolio, Long> shares = new HashMap<>();
        Map<Portfolio, Boolean> shortAtStart = new HashMap<>();
        boolean startRecorded = false;
        boolean hadShort = false;
        boolean crossPortfolio = false;
        boolean openAtStartCoveredInside = false;
        boolean coveredInside = false;

        for (Entry e : entries)
        {
            var t = e.transaction();
            boolean inside = interval.contains(t.getDateTime());

            if (inside && !startRecorded)
            {
                recordStart(shares, shortAtStart);
                hadShort |= shortAtStart.containsValue(Boolean.TRUE);
                crossPortfolio |= shortAndLong(shares);
                startRecorded = true;
            }

            long before = shares.getOrDefault(e.portfolio(), 0L);
            long delta = switch (t.getType())
            {
                case BUY, DELIVERY_INBOUND, TRANSFER_IN -> t.getShares();
                case SELL, DELIVERY_OUTBOUND, TRANSFER_OUT -> -t.getShares();
            };
            long after = before + delta;
            shares.put(e.portfolio(), after);

            if (inside && delta > 0 && before < 0)
            {
                coveredInside = true;
                if (shortAtStart.getOrDefault(e.portfolio(), false))
                    openAtStartCoveredInside = true;
            }

            if (inside && after < 0)
                hadShort = true;

            if (inside && shortAndLong(shares))
                crossPortfolio = true;
        }

        if (!startRecorded)
        {
            recordStart(shares, shortAtStart);
            hadShort |= shortAtStart.containsValue(Boolean.TRUE);
            crossPortfolio |= shortAndLong(shares);
        }

        return new ShortActivity(hadShort, crossPortfolio, openAtStartCoveredInside, coveredInside);
    }

    private static boolean shortAndLong(Map<Portfolio, Long> shares)
    {
        return shares.values().stream().anyMatch(s -> s < 0) && shares.values().stream().anyMatch(s -> s > 0);
    }

    private static void recordStart(Map<Portfolio, Long> shares, Map<Portfolio, Boolean> shortAtStart)
    {
        shares.forEach((p, s) -> shortAtStart.put(p, s < 0));
    }
}
