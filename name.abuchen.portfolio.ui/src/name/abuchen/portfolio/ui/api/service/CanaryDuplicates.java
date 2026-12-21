package name.abuchen.portfolio.ui.api.service;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.datatransfer.Extractor;
import name.abuchen.portfolio.datatransfer.actions.DetectDuplicatesAction;
import name.abuchen.portfolio.datatransfer.actions.InsertAction;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;

/** The interactive duplicate warning matches every same-day fill. An unattended
 * import must instead consume existing executions one for one. */
final class CanaryDuplicates extends DetectDuplicatesAction
{
    private static final Pattern ID = Pattern.compile("(?:Transaction-ID|Trade-ID): ([^ |]+)");
    private static final String MARKER = "#flex-";
    private static final String RECONCILED = "plan";
    private final Map<String, Set<String>> aliases = new HashMap<>();
    private final Map<PortfolioTransaction, Set<String>> learned = new HashMap<>();
    private final Set<PortfolioTransaction> consumed = new HashSet<>();
    private final Map<PortfolioTransaction, Set<String>> bookedIds = new HashMap<>();
    private final Map<Set<String>, PortfolioTransaction> owners = new HashMap<>();
    private final Map<Set<String>, BuySellEntry> pending = new HashMap<>();
    private final Set<Set<String>> ambiguous = new HashSet<>();
    private final Map<BuySellEntry, Set<PortfolioTransaction>> planCandidates = new HashMap<>();
    private final Map<BuySellEntry, PortfolioTransaction> planMatches = new HashMap<>();
    private final Client client;
    private final boolean delivery;

    CanaryDuplicates(Client client, boolean delivery, Portfolio portfolio, List<Extractor.Item> items)
    {
        super(client);
        this.client = client;
        this.delivery = delivery;
        // Join identifiers before matching: a bridge row (transaction + trade ID) can occur
        // after either single-ID row. Never change a live transaction during validation.
        for (var booked : portfolio.getTransactions())
        {
            var keys = identifiers(booked);
            bookedIds.put(booked, keys);
            join(keys);
        }
        for (var item : items)
            if (item.getSubject() instanceof BuySellEntry entry)
                join(identifiers(entry.getPortfolioTransaction()));

        // An alias group must have exactly one owner before we can enrich a booking.
        bookedIds.forEach((booking, ids) -> {
            if (!ids.isEmpty())
            {
                var group = resolved(ids);
                if (owners.putIfAbsent(group, booking) != null)
                    ambiguous.add(group);
            }
        });
        for (var item : items)
            if (item.getSubject() instanceof BuySellEntry entry)
            {
                var owner = owners.get(keys(entry));
                if (owner != null)
                    consumed.add(owner);
            }
    }

    private void join(Set<String> ids)
    {
        if (ids.isEmpty())
            return;
        var group = new HashSet<>(ids);
        for (String id : ids)
            group.addAll(aliases.getOrDefault(id, Set.of()));
        group.forEach(id -> aliases.put(id, group));
    }

    private Set<String> keys(BuySellEntry entry)
    {
        return resolved(identifiers(entry.getPortfolioTransaction()));
    }

    // Use all links in the report for comparisons, but keep bookedIds unchanged until validation succeeds.
    private Set<String> resolved(Set<String> ids)
    {
        return ids.isEmpty() ? Set.of() : aliases.get(ids.iterator().next());
    }

    static boolean anonymous(Extractor.Item item)
    {
        return item.getSubject() instanceof BuySellEntry entry && identifiers(entry.getPortfolioTransaction()).isEmpty();
    }

    @Override
    public Status process(BuySellEntry entry, Account account, Portfolio portfolio)
    {
        var trade = entry.getPortfolioTransaction();
        var ids = keys(entry);
        if (!ids.isEmpty())
        {
            if (ambiguous.contains(ids) || ids.size() > columns(ids).size())
                return conflict();
            var owner = owners.get(ids);
            if (owner != null)
            {
                if (!target(trade, owner, account) || !sameFill(trade, owner))
                    return conflict();
                if (!bookedIds.get(owner).containsAll(ids))
                    learned.put(owner, ids);
                return duplicate();
            }
            // A different ID in the same column distinguishes two executions. Disjoint
            // columns on an otherwise identical fill cannot prove either identity.
            for (var booking : bookedIds.entrySet())
                if (target(trade, booking.getKey(), account) && sameFill(trade, booking.getKey())
                                && incomparable(ids, resolved(booking.getValue())))
                    return conflict();
            for (var previous : pending.entrySet())
            {
                var other = previous.getValue().getPortfolioTransaction();
                boolean same = trade.getType() == other.getType() && sameFill(trade, other);
                if (ids.equals(previous.getKey()))
                    return same ? duplicate() : conflict();
                if (same && incomparable(ids, previous.getKey()))
                    return conflict();
            }
            pending.put(ids, entry);
            entry.setSource(source(trade, ids, false));
        }

        for (var booked : portfolio.getTransactions())
        {
            if (target(trade, booked, account) && !consumed.contains(booked)
                            && (ids.isEmpty() || bookedIds.get(booked).isEmpty()) && sameFill(trade, booked))
            {
                consumed.add(booked);
                if (bookedIds.get(booked).isEmpty() && eligiblePlanBooking(booked, account)
                                && client.getPlans().stream().anyMatch(plan -> plan.getPortfolio() == portfolio
                                                && plan.getAccount() == (delivery ? null : account)
                                                && plan.getTransactions().contains(booked)))
                    return matchPlan(entry, booked, ids);
                if (!ids.isEmpty())
                    learned.put(booked, ids);
                return duplicate();
            }
        }

        // Use the normal plan tolerance, but never let InsertAction search other portfolios or
        // reuse the same plan booking for a second execution.
        if (trade.getType() == Type.BUY)
        {
            for (var plan : client.getPlans())
            {
                if (plan.getPortfolio() != portfolio || plan.getAccount() != (delivery ? null : account) || plan.getSecurity() != trade.getSecurity())
                    continue;
                for (var candidate : plan.getTransactions())
                {
                    if (candidate instanceof PortfolioTransaction booked && eligiblePlanBooking(booked, account)
                                    && bookedIds.containsKey(booked) && bookedIds.get(booked).isEmpty()
                                    && !consumed.contains(booked) && findInvestmentPlanTransaction(trade, List.of(booked)) != null)
                    {
                        planCandidates.computeIfAbsent(entry, key -> new HashSet<>()).add(booked);
                    }
                }
            }
        }

        return Status.OK_STATUS;
    }

    // Exact matches are already reserved. Resolve tolerant matches across the whole report,
    // giving same-day executions priority over executions shifted by up to five days.
    boolean resolvePlans()
    {
        return assignPlans(true) && assignPlans(false);
    }

    private boolean assignPlans(boolean sameDay)
    {
        Map<BuySellEntry, Set<PortfolioTransaction>> remaining = new HashMap<>();
        planCandidates.forEach((entry, candidates) -> {
            if (planMatches.containsKey(entry))
                return;
            var date = entry.getPortfolioTransaction().getDateTime().toLocalDate();
            var available = new HashSet<>(candidates);
            available.removeAll(consumed);
            if (sameDay)
                available.removeIf(t -> !date.equals(t.getDateTime().toLocalDate()));
            if (!available.isEmpty())
                remaining.put(entry, available);
        });

        while (!remaining.isEmpty())
        {
            // Only a forced assignment is safe. A tie or two executions competing for
            // the same last booking must not turn into a new purchase by XML order.
            var forced = remaining.entrySet().stream().filter(e -> e.getValue().size() == 1).findFirst();
            if (forced.isEmpty())
                return false;
            var entry = forced.get().getKey();
            var booked = remaining.remove(entry).iterator().next();
            consumed.add(booked);
            matchPlan(entry, booked, keys(entry));
            for (var candidates : remaining.values())
                if (candidates.remove(booked) && candidates.isEmpty())
                    return false;
        }
        return true;
    }

    private Status matchPlan(BuySellEntry entry, PortfolioTransaction booked, Set<String> ids)
    {
        entry.setSource(source(entry.getPortfolioTransaction(), ids, true));
        planMatches.put(entry, booked);
        return new Status(Status.Code.WARNING, Messages.InvestmentPlanItemImportToolTip);
    }

    private boolean eligiblePlanBooking(PortfolioTransaction booked, Account account)
    {
        if (reconciled(booked))
            return false;
        if (delivery)
            return booked.getType() == Type.DELIVERY_INBOUND && booked.getCrossEntry() == null;
        return booked.getType() == Type.BUY && booked.getCrossEntry() instanceof BuySellEntry buy
                        && buy.getAccount() == account;
    }

    boolean applyLearnedKeys()
    {
        learned.forEach((booking, keys) -> {
            String updated = source(booking, keys, reconciled(booking));
            if (booking.getCrossEntry() instanceof BuySellEntry buy)
                buy.setSource(updated);
            else
                booking.setSource(updated);
        });
        return !learned.isEmpty();
    }

    private static boolean reconciled(PortfolioTransaction trade)
    {
        return Objects.toString(trade.getSource(), "").contains(MARKER + RECONCILED);
    }

    private static String source(PortfolioTransaction trade, Set<String> ids, boolean plan)
    {
        String original = Objects.toString(trade.getSource(), "");
        int suffix = original.lastIndexOf(MARKER);
        String prefix = suffix < 0 ? original : original.substring(0, suffix);
        return prefix + MARKER + (plan ? RECONCILED + "," : "") + String.join(",", ids);
    }

    boolean reconcile(Extractor.Item item)
    {
        if (item.getSubject() instanceof BuySellEntry entry && planMatches.containsKey(entry))
        {
            InsertAction.updateInvestmentPlanTransaction(planMatches.get(entry), entry.getPortfolioTransaction());
            return true;
        }
        return false;
    }

    private static Status duplicate()
    {
        return new Status(Status.Code.WARNING, Messages.LabelPotentialDuplicate);
    }

    private static Set<String> identifiers(PortfolioTransaction trade)
    {
        String source = trade.getSource();
        if (source != null && source.contains(MARKER))
        {
            var keys = new HashSet<>(List.of(source.substring(source.lastIndexOf(MARKER) + MARKER.length()).split(",")));
            keys.remove(RECONCILED);
            return keys;
        }
        var matcher = ID.matcher(Objects.toString(trade.getNote(), ""));
        Set<String> ids = new HashSet<>();
        while (matcher.find())
        {
            String column = matcher.group().startsWith("Trade-ID") ? "trade:" : "transaction:";
            ids.add(column + UUID.nameUUIDFromBytes(matcher.group().getBytes(StandardCharsets.UTF_8)));
        }
        return ids;
    }

    private static Status conflict()
    {
        return new Status(Status.Code.ERROR, "Ambiguous Flex execution identity");
    }

    private static Set<String> columns(Set<String> ids)
    {
        Set<String> columns = new HashSet<>();
        for (String id : ids)
            columns.add(id.substring(0, id.indexOf(':') + 1));
        return columns;
    }

    private static boolean incomparable(Set<String> left, Set<String> right)
    {
        return !right.isEmpty() && Collections.disjoint(columns(left), columns(right));
    }

    private boolean target(PortfolioTransaction trade, PortfolioTransaction booked, Account account)
    {
        if (delivery)
        {
            Type expected = trade.getType() == Type.BUY ? Type.DELIVERY_INBOUND : Type.DELIVERY_OUTBOUND;
            return booked.getType() == expected && booked.getCrossEntry() == null;
        }
        return booked.getType() == trade.getType() && booked.getCrossEntry() instanceof BuySellEntry buy
                        && buy.getAccount() == account;
    }

    private static boolean sameFill(PortfolioTransaction trade, PortfolioTransaction booked)
    {
        return trade.getDateTime().equals(booked.getDateTime())
                        && trade.getCurrencyCode().equals(booked.getCurrencyCode())
                        && trade.getAmount() == booked.getAmount() && trade.getShares() == booked.getShares()
                        && Objects.equals(trade.getSecurity(), booked.getSecurity());
    }
}
