package name.abuchen.portfolio.ui.api.service;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.HashSet;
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
    private final Set<PortfolioTransaction> consumed = new HashSet<>();
    private final Map<PortfolioTransaction, Set<String>> bookedIds = new HashMap<>();
    private final Set<String> executions = new HashSet<>();
    private final Map<BuySellEntry, PortfolioTransaction> planMatches = new HashMap<>();
    private final Client client;
    private final boolean keepNotes;

    CanaryDuplicates(Client client, boolean keepNotes, Portfolio portfolio, List<Extractor.Item> items)
    {
        super(client);
        this.client = client;
        this.keepNotes = keepNotes;
        // Reserve every exact match before any value-only comparison, independent of report order.
        for (var booked : portfolio.getTransactions())
        {
            var ids = identifiers(booked);
            bookedIds.put(booked, ids);
            executions.addAll(ids);
        }
        for (var item : items)
        {
            if (item.getSubject() instanceof BuySellEntry entry)
            {
                var ids = identifiers(entry.getPortfolioTransaction());
                if (!Collections.disjoint(ids, executions))
                {
                    bookedIds.forEach((booking, keys) -> {
                        if (!Collections.disjoint(ids, keys))
                            consumed.add(booking);
                    });
                }
            }
        }
    }

    @Override
    public Status process(BuySellEntry entry, Account account, Portfolio portfolio)
    {
        var trade = entry.getPortfolioTransaction();
        var ids = identifiers(trade);
        boolean known = !Collections.disjoint(ids, executions);
        executions.addAll(ids);
        if (known)
            return duplicate();
        if (!keepNotes && !ids.isEmpty())
            entry.setSource(Objects.toString(entry.getSource(), "") + MARKER + String.join(",", ids));

        // Use the normal plan tolerance, but never let InsertAction search other portfolios or
        // reuse the same plan booking for a second execution.
        if (trade.getType() == Type.BUY)
        {
            for (var plan : client.getPlans())
            {
                if (plan.getPortfolio() != portfolio || plan.getAccount() != account || plan.getSecurity() != trade.getSecurity())
                    continue;
                for (var candidate : plan.getTransactions())
                {
                    if (candidate instanceof PortfolioTransaction booked && booked.getType() == Type.BUY
                                    && bookedIds.containsKey(booked) && bookedIds.get(booked).isEmpty()
                                    && !consumed.contains(booked) && booked.getCrossEntry() instanceof BuySellEntry buy
                                    && buy.getAccount() == account && findInvestmentPlanTransaction(trade, List.of(booked)) != null)
                    {
                        consumed.add(booked);
                        if (ids.isEmpty() && sameFill(trade, booked))
                            return duplicate();
                        planMatches.put(entry, booked);
                        return new Status(Status.Code.WARNING, Messages.InvestmentPlanItemImportToolTip);
                    }
                }
            }
        }

        for (var booked : portfolio.getTransactions())
        {
            if (!consumed.contains(booked) && (ids.isEmpty() || bookedIds.get(booked).isEmpty()) && sameFill(trade, booked))
            {
                consumed.add(booked);
                return duplicate();
            }
        }
        return Status.OK_STATUS;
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
            return Set.of(source.substring(source.lastIndexOf(MARKER) + MARKER.length()).split(","));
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
