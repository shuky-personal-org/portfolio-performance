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
    private final Set<String> executions = new HashSet<>();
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

        // Reserve exact matches before allowing any value-only match.
        Set<String> incoming = new HashSet<>();
        for (var item : items)
            if (item.getSubject() instanceof BuySellEntry entry)
                incoming.addAll(keys(entry));
        bookedIds.forEach((booking, ids) -> {
            executions.addAll(ids);
            if (!Collections.disjoint(ids, incoming))
            {
                consumed.add(booking);
                var all = aliases.get(ids.iterator().next());
                if (!ids.containsAll(all))
                    learned.put(booking, all);
            }
        });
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
        var ids = identifiers(entry.getPortfolioTransaction());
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
        boolean known = !Collections.disjoint(ids, executions);
        executions.addAll(ids);
        if (known)
            return duplicate();
        if (!ids.isEmpty())
            entry.setSource(source(trade, ids, false));

        for (var booked : portfolio.getTransactions())
        {
            if (!consumed.contains(booked) && (ids.isEmpty() || bookedIds.get(booked).isEmpty()) && sameFill(trade, booked))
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
                        consumed.add(booked);
                        return matchPlan(entry, booked, ids);
                    }
                }
            }
        }

        return Status.OK_STATUS;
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
            ids.add(UUID.nameUUIDFromBytes(matcher.group().getBytes(StandardCharsets.UTF_8)).toString());
        return ids;
    }

    private static boolean sameFill(PortfolioTransaction trade, PortfolioTransaction booked)
    {
        Type delivery = trade.getType() == Type.BUY ? Type.DELIVERY_INBOUND : Type.DELIVERY_OUTBOUND;
        return (trade.getType() == booked.getType() || delivery == booked.getType())
                        && trade.getDateTime().equals(booked.getDateTime())
                        && trade.getCurrencyCode().equals(booked.getCurrencyCode())
                        && trade.getAmount() == booked.getAmount() && trade.getShares() == booked.getShares()
                        && Objects.equals(trade.getSecurity(), booked.getSecurity());
    }
}
