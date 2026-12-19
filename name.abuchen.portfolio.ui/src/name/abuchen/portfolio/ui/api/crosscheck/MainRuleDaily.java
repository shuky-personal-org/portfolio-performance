package name.abuchen.portfolio.ui.api.crosscheck;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.CrossEntry;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.PortfolioSnapshot;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.snapshot.security.CalculationLineItem;
import name.abuchen.portfolio.snapshot.security.CalculationLineItemComparator;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-434: a faithful copy of how stable (main e239147) computes the daily
 * unrealized gain, with one switch per cause that the canary
 * (upstream-sync) changed. All switches off is main's
 * DailyCapitalGainsCalculation (copied from
 * {@code DailyCapitalGainsCalculation#calculate, initializeCurrentPositions,
 * processTransaction, processRealizedGains, calculateCurrentGain} of main);
 * all switches on follows the canary's code. Only the unrealized money
 * (value minus the FIFO cost, forex included) is computed, summed over all
 * securities: the daily gains add up to the gain of the last day, so the
 * accumulated value of day D is
 * {@code sum over securities of (value on D - remaining FIFO cost on D)}.
 * <p>
 * This is a diagnostic copy, like {@code ClientIndexUnrealizedSplitCausesTest}
 * (#92): nothing it computes is served.
 */
final class MainRuleDaily
{
    /**
     * The causes, in the fixed order in which the Cross-check switches them
     * from main's behaviour to the canary's, one at a time and cumulatively.
     */
    enum Cause
    {
        /**
         * (a) main values every day's holding at the exchange rate of the
         * interval end (main L335); the canary at the rate of each day
         * (#71, INT-398, INT-421; upstream-sync L585).
         */
        DAY_RATE("(a) each day's exchange rate instead of the interval-end rate (main :335, upstream-sync :585; "
                        + "#71, INT-398, INT-421)"),

        /**
         * (b) G-C7 (INT-402): main processes the transactions dated on the
         * window's first day although the start snapshot already contains
         * them.
         */
        START_DAY("(b) G-C7: transactions of the window's first day are in the start snapshot, not processed again "
                        + "(INT-402)"),

        /**
         * (c) G-C2: one FIFO queue per portfolio, lots move with transfers
         * and keep their place, and the start snapshot gives one lot per
         * portfolio; main has one queue over all portfolios and ignores
         * transfers.
         */
        PER_PORTFOLIO_FIFO("(c) G-C2: FIFO per portfolio, transfers move lots, start lots per portfolio"),

        /**
         * (d) G-C3: the order of the transactions of one day (upstream's
         * CalculationLineItemComparator); main sorts by time only.
         */
        ORDER("(d) G-C3: the order of one day's transactions as upstream (inbound, transfers, outbound)"),

        /**
         * (e1) the cost of a lot uses the exchange rate recorded on the
         * transaction (2566fd355; Transaction#getGrossValue(converter));
         * main converts the gross value at the rate of the day.
         */
        COST_RATE("(e1) the cost of a lot at the exchange rate recorded on the transaction (2566fd355, 29734ee58)"),

        /**
         * (e2) short selling (INT-390, INT-393) and the shares held
         * (92ee2d431): a short sale has no lot, a purchase covers open
         * shorts first, and a short position is not valued; main keeps the
         * unmatched part of a sale out and values the lots' shares.
         */
        SHORTS_AND_SHARES_HELD("(e2) short covers, shares held and a short has no market value (INT-390, INT-393, "
                        + "92ee2d431)");

        private final String description;

        Cause(String description)
        {
            this.description = description;
        }

        String description()
        {
            return description;
        }
    }

    private static final class Lot
    {
        final Portfolio owner;
        long shares;
        long value;

        Lot(Portfolio owner, long shares, long value)
        {
            this.owner = owner;
            this.shares = shares;
            this.value = value;
        }
    }

    private static final class Data
    {
        final List<Lot> queue = new ArrayList<>();
        final Map<Portfolio, Long> sharesHeld = new HashMap<>();
        final Map<Portfolio, Long> openShort = new HashMap<>();

        long valuedShares()
        {
            return sharesHeld.values().stream().mapToLong(s -> Math.max(0, s)).sum();
        }
    }

    private record Item(Portfolio portfolio, PortfolioTransaction transaction)
    {
    }

    private final Client client;
    private final CurrencyConverter converter;
    private final Interval window;
    private final Set<Cause> on;
    private long realized;

    MainRuleDaily(Client client, CurrencyConverter converter, Interval window, Set<Cause> switchedToCanary)
    {
        this.client = client;
        this.converter = converter;
        this.window = window;
        this.on = EnumSet.noneOf(Cause.class);
        this.on.addAll(switchedToCanary);
    }

    /**
     * The accumulated unrealized gains (all securities, forex included) on
     * the given days, in the term currency's smallest unit.
     */
    Map<LocalDate, Long> accumulatedUnrealized(Set<LocalDate> sampleDays)
    {
        Map<LocalDate, Long> answer = new LinkedHashMap<>();
        accumulated(sampleDays).forEach((day, v) -> answer.put(day, v[1]));
        return answer;
    }

    /**
     * The accumulated realized gains (all securities) on the given days, as
     * main's DailyCapitalGainsCalculation#processRealizedGains books them
     * (YTD, INT-437): the sale's proceeds against the relieved FIFO cost, the
     * unmatched part of a sale as a short sale's gain, and (with the canary's
     * short handling) the cost of a covering purchase as a loss.
     */
    Map<LocalDate, Long> accumulatedRealized(Set<LocalDate> sampleDays)
    {
        Map<LocalDate, Long> answer = new LinkedHashMap<>();
        accumulated(sampleDays).forEach((day, v) -> answer.put(day, v[0]));
        return answer;
    }

    /** per sample day: [0] realized, [1] unrealized, in the term currency's smallest unit */
    Map<LocalDate, long[]> accumulated(Set<LocalDate> sampleDays)
    {
        realized = 0;
        Map<LocalDate, long[]> answer = new LinkedHashMap<>();
        List<Security> securities = client.getSecurities();
        if (securities.isEmpty())
        {
            sampleDays.forEach(d -> answer.put(d, new long[2]));
            return answer;
        }

        Map<Security, Data> data = new HashMap<>();
        for (Security s : securities)
            data.put(s, new Data());
        initialize(securities, data);

        // the transactions per day and security, in the portfolio order
        Map<LocalDate, Map<Security, List<Item>>> byDate = new HashMap<>();
        List<Item> all = new ArrayList<>();
        Set<Security> securitySet = Set.copyOf(securities);
        for (Portfolio portfolio : client.getPortfolios())
            for (PortfolioTransaction t : portfolio.getTransactions())
            {
                if (t.getSecurity() == null || !securitySet.contains(t.getSecurity()))
                    continue;
                boolean inside = on.contains(Cause.START_DAY) ? window.contains(t.getDateTime())
                                : !t.getDateTime().toLocalDate().isBefore(window.getStart())
                                                && !t.getDateTime().toLocalDate().isAfter(window.getEnd());
                if (inside)
                    all.add(new Item(portfolio, t));
            }

        // main: all transactions sorted by time (stable, so the portfolio
        // order breaks ties)
        if (!on.contains(Cause.ORDER))
            all.sort(Comparator.comparing(i -> i.transaction().getDateTime()));
        for (Item item : all)
            byDate.computeIfAbsent(item.transaction().getDateTime().toLocalDate(), d -> new LinkedHashMap<>())
                            .computeIfAbsent(item.transaction().getSecurity(), s -> new ArrayList<>()).add(item);

        var comparator = new CalculationLineItemComparator();

        LocalDate last = sampleDays.stream().max(LocalDate::compareTo).orElse(window.getStart());
        for (LocalDate day = window.getStart(); !day.isAfter(last); day = day.plusDays(1))
        {
            Map<Security, List<Item>> today = byDate.getOrDefault(day, Map.of());
            long total = 0;
            boolean sample = sampleDays.contains(day);
            for (Security security : securities)
            {
                Data d = data.get(security);
                List<Item> items = today.get(security);
                if (items != null)
                {
                    if (on.contains(Cause.ORDER))
                        items.sort((i1, i2) -> comparator.compare(CalculationLineItem.of(i1.portfolio(), i1.transaction()),
                                        CalculationLineItem.of(i2.portfolio(), i2.transaction())));
                    for (Item item : items)
                        process(item.portfolio(), item.transaction(), d);
                }
                if (sample)
                    total += currentGain(security, day, d);
            }
            if (sample)
                answer.put(day, new long[] { realized, total });
        }
        return answer;
    }

    private void initialize(List<Security> securities, Map<Security, Data> data)
    {
        LocalDate start = window.getStart();
        ClientSnapshot snapshot = ClientSnapshot.create(client, converter, start);

        if (!on.contains(Cause.PER_PORTFOLIO_FIFO))
        {
            // main: one lot per security from the joint portfolio
            for (Security security : securities)
            {
                SecurityPosition position = snapshot.getJointPortfolio().getPositionsBySecurity().get(security);
                if (position == null || position.getShares() == 0)
                    continue;
                Money converted = converter.convert(start, position.calculateValue());
                data.get(security).queue.add(new Lot(null, position.getShares(), converted.getAmount()));
                if (on.contains(Cause.SHORTS_AND_SHARES_HELD))
                    // the shares held are kept per portfolio, see below
                    data.get(security).sharesHeld.put(null, position.getShares());
            }
            return;
        }

        for (PortfolioSnapshot ps : snapshot.getPortfolios())
            for (SecurityPosition position : ps.getPositions())
            {
                Data d = data.get(position.getSecurity());
                long shares = position.getShares();
                if (d == null || shares == 0)
                    continue;
                d.sharesHeld.merge(ps.getPortfolio(), shares, Long::sum);

                if (on.contains(Cause.SHORTS_AND_SHARES_HELD) && shares < 0)
                {
                    d.openShort.merge(ps.getPortfolio(), -shares, Long::sum);
                    continue;
                }
                Money converted = converter.convert(start, position.calculateValue());
                d.queue.add(new Lot(ps.getPortfolio(), shares, converted.getAmount()));
            }
    }

    private Portfolio ownerOf(Portfolio portfolio)
    {
        return on.contains(Cause.PER_PORTFOLIO_FIFO) ? portfolio : null;
    }

    private Money cost(PortfolioTransaction t)
    {
        return on.contains(Cause.COST_RATE) ? t.getGrossValue(converter)
                        : t.getGrossValue().with(converter.at(t.getDateTime()));
    }

    private void process(Portfolio portfolio, PortfolioTransaction t, Data d)
    {
        boolean shorts = on.contains(Cause.SHORTS_AND_SHARES_HELD);
        Portfolio owner = ownerOf(portfolio);
        // the shares held are tracked per portfolio only with the canary's
        // short handling; before that the key is irrelevant
        Portfolio heldKey = on.contains(Cause.PER_PORTFOLIO_FIFO) ? portfolio : null;

        switch (t.getType())
        {
            case BUY, DELIVERY_INBOUND ->
            {
                purchase(owner, t, d, cost(t), shorts);
                d.sharesHeld.merge(heldKey, t.getShares(), Long::sum);
            }
            case SELL, DELIVERY_OUTBOUND ->
            {
                sale(owner, t, d, shorts, cost(t));
                d.sharesHeld.merge(heldKey, -t.getShares(), Long::sum);
            }
            case TRANSFER_IN ->
            {
                // main ignores transfers
                if (on.contains(Cause.PER_PORTFOLIO_FIFO))
                {
                    transferIn(portfolio, t, d);
                    d.sharesHeld.merge(heldKey, t.getShares(), Long::sum);
                }
            }
            case TRANSFER_OUT ->
            {
                if (on.contains(Cause.PER_PORTFOLIO_FIFO))
                    d.sharesHeld.merge(heldKey, -t.getShares(), Long::sum);
            }
            default ->
            {
                // nothing
            }
        }
    }

    private void purchase(Portfolio owner, PortfolioTransaction t, Data d, Money gross, boolean shorts)
    {
        long shares = t.getShares();
        long value = gross.getAmount();

        if (shorts)
        {
            Portfolio shortKey = on.contains(Cause.PER_PORTFOLIO_FIFO) ? owner : null;
            long covered = Math.min(shares, d.openShort.getOrDefault(shortKey, 0L));
            if (covered > 0)
            {
                long coverCost = Math.round((double) covered / shares * value);
                d.openShort.merge(shortKey, -covered, Long::sum);
                realized -= coverCost;
                value -= coverCost;
            }
            long remaining = shares - covered;
            if (remaining > 0)
                d.queue.add(new Lot(owner, remaining, value));
            return;
        }
        d.queue.add(new Lot(owner, shares, value));
    }

    private void sale(Portfolio owner, PortfolioTransaction t, Data d, boolean shorts, Money proceeds)
    {
        long shares = t.getShares();
        long toSell = shares;

        for (Lot lot : d.queue)
        {
            if (toSell <= 0)
                break;
            if (lot.shares == 0 || (on.contains(Cause.PER_PORTFOLIO_FIFO) && !java.util.Objects.equals(lot.owner, owner)))
                continue;

            long from = Math.min(toSell, lot.shares);
            long cost = Math.round((double) from / lot.shares * lot.value);
            realized += Math.round((double) from / shares * proceeds.getAmount()) - cost;
            lot.shares -= from;
            lot.value -= cost;
            toSell -= from;
        }

        // the unmatched part is a short sale: its proceeds are a realized gain
        if (toSell > 0)
            realized += Math.round((double) toSell / shares * proceeds.getAmount());

        if (shorts && toSell > 0)
            d.openShort.merge(on.contains(Cause.PER_PORTFOLIO_FIFO) ? owner : null, toSell, Long::sum);
    }

    private void transferIn(Portfolio target, PortfolioTransaction t, Data d)
    {
        CrossEntry crossEntry = t.getCrossEntry();
        if (crossEntry == null)
            return;
        Object source = crossEntry.getCrossOwner(t);

        long moved = t.getShares();
        for (Lot lot : new ArrayList<>(d.queue))
        {
            if (moved <= 0)
                break;
            if (lot.shares <= 0 || !lot.owner.equals(source))
                continue;

            long n = Math.min(moved, lot.shares);
            long value = Math.round(n / (double) lot.shares * lot.value);
            int index = d.queue.indexOf(lot);
            d.queue.add(index + 1, new Lot(target, n, value));
            if (n == lot.shares)
            {
                d.queue.remove(index);
            }
            else
            {
                lot.shares -= n;
                lot.value -= value;
            }
            moved -= n;
        }
    }

    private long currentGain(Security security, LocalDate day, Data d)
    {
        SecurityPrice price = security.getSecurityPrice(day);
        long shares = on.contains(Cause.SHORTS_AND_SHARES_HELD) ? d.valuedShares()
                        : d.queue.stream().mapToLong(l -> l.shares).sum();
        long cost = d.queue.stream().mapToLong(l -> l.value).sum();

        long marketValue = BigDecimal.valueOf(shares) //
                        .movePointLeft(Values.Share.precision()) //
                        .multiply(BigDecimal.valueOf(price.getValue()), Values.MC) //
                        .movePointLeft(Values.Quote.precisionDeltaToMoney()) //
                        .setScale(0, RoundingMode.HALF_UP).longValue();
        Money value = Money.of(security.getCurrencyCode(), marketValue);

        LocalDate rateDay = on.contains(Cause.DAY_RATE) ? day : window.getEnd();
        return converter.convert(rateDay, value).getAmount() - cost;
    }
}
