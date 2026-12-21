package name.abuchen.portfolio.ui.api.service;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.datatransfer.actions.DetectDuplicatesAction;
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
    private final Map<PortfolioTransaction, String> bookedIds = new HashMap<>();
    private final Set<String> executions = new HashSet<>();
    private final boolean keepNotes;

    CanaryDuplicates(Client client, boolean keepNotes)
    {
        super(client);
        this.keepNotes = keepNotes;
    }

    @Override
    public Status process(BuySellEntry entry, Account account, Portfolio portfolio)
    {
        var trade = entry.getPortfolioTransaction();
        String id = execution(trade);
        if (id != null)
        {
            if (!executions.add(id))
                return duplicate();
            // Preserve an opaque execution key across saves even if notes are disabled.
            if (!keepNotes)
                entry.setSource(Objects.toString(entry.getSource(), "") + MARKER + id);
        }

        for (var booked : portfolio.getTransactions())
        {
            if (consumed.contains(booked))
                continue;
            String previous = bookedIds.computeIfAbsent(booked, CanaryDuplicates::execution);
            if (id != null && previous != null ? id.equals(previous) : sameFill(trade, booked))
            {
                consumed.add(booked);
                return duplicate();
            }
        }
        return Status.OK_STATUS;
    }

    private static Status duplicate()
    {
        return new Status(Status.Code.WARNING, Messages.LabelPotentialDuplicate);
    }

    private static String execution(PortfolioTransaction trade)
    {
        String source = trade.getSource();
        if (source != null && source.contains(MARKER))
            return source.substring(source.lastIndexOf(MARKER) + MARKER.length());
        var matcher = ID.matcher(Objects.toString(trade.getNote(), ""));
        if (!matcher.find())
            return null;
        // extractNote emits Trade-ID before Transaction-ID. Prefer the per-transaction key.
        String key = matcher.group();
        if (matcher.find())
            key = matcher.group();
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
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
