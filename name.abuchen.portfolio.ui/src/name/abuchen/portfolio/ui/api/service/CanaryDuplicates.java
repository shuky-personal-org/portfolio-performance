package name.abuchen.portfolio.ui.api.service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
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
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.Money;

/** The interactive duplicate warning matches every same-day fill. An unattended
 * import must instead consume existing executions one for one. */
final class CanaryDuplicates extends DetectDuplicatesAction
{
    private static final Pattern ID = Pattern.compile("(?:Transaction-ID|Trade-ID): ([^ |]+)");
    private static final Pattern REPORT_DATE = Pattern.compile("_(\\d{8}_\\d{6})\\.xml$");
    private static final DateTimeFormatter REPORT_TIME = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss")
                    .withResolverStyle(ResolverStyle.STRICT);
    private static final String REVISION = "rev:";
    private static final String MARKER = "#flex-";
    private static final String RECONCILED = "plan";
    private final Map<String, Set<String>> aliases = new HashMap<>();
    private final Map<PortfolioTransaction, Set<String>> learned = new HashMap<>();
    private final Set<PortfolioTransaction> consumed = new HashSet<>();
    private final Map<PortfolioTransaction, Set<String>> bookedIds = new HashMap<>();
    private final Map<Set<String>, PortfolioTransaction> owners = new HashMap<>();
    private final Map<Set<String>, BuySellEntry> pending = new HashMap<>();
    private final Set<Set<String>> ambiguous = new HashSet<>();
    private final Map<BuySellEntry, Set<PortfolioTransaction>> candidatesByEntry = new HashMap<>();
    private final Set<PortfolioTransaction> generated = new HashSet<>();
    private final Set<PortfolioTransaction> planHistory = new HashSet<>();
    private final Set<BuySellEntry> anonymousRows = new HashSet<>();
    private final Set<BuySellEntry> exactMatches = new HashSet<>();
    private final Portfolio portfolio;
    private final Map<BuySellEntry, PortfolioTransaction> planMatches = new HashMap<>();
    private final Client client;
    private final boolean delivery;
    private final LocalDateTime reportTime;
    private final boolean importNotes;

    CanaryDuplicates(Client client, boolean delivery, Portfolio portfolio, List<Extractor.Item> items)
    {
        this(client, delivery, portfolio, items, "", true);
    }

    CanaryDuplicates(Client client, boolean delivery, Portfolio portfolio, List<Extractor.Item> items,
                    String filename, boolean importNotes)
    {
        super(client);
        var timestamp = REPORT_DATE.matcher(filename);
        reportTime = timestamp.find() ? LocalDateTime.parse(timestamp.group(1), REPORT_TIME) : null;
        this.importNotes = importNotes;
        this.client = client;
        this.portfolio = portfolio;
        this.delivery = delivery;
        // Join identifiers before matching: a bridge row (transaction + trade ID) can occur
        // after either single-ID row. Never change a live transaction during validation.
        for (var booked : portfolio.getTransactions())
        {
            var keys = identifiers(booked);
            bookedIds.put(booked, keys);
            join(keys);
        }
        // A plan's settings describe future purchases. Keep historical owners visible
        // even when a broadcast mistakenly targets the new destination.
        for (var plan : client.getPlans())
            for (var transaction : plan.getTransactions())
                if (transaction instanceof PortfolioTransaction booking && planHistory.add(booking)
                                && !bookedIds.containsKey(booking))
                {
                    var ids = identifiers(booking);
                    bookedIds.put(booking, ids);
                    join(ids);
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
                if (!target(trade, owner, account) || !sameFill(trade, owner)
                                || (planHistory.contains(owner) && !ownedByTarget(owner, account)))
                    return conflict();
                var earlier = pending.putIfAbsent(ids, entry);
                if (earlier != null)
                    return sameUnits(trade, earlier.getPortfolioTransaction()) ? duplicate() : conflict();
                if (planHistory.contains(owner) && !sameUnits(trade, owner))
                {
                    if (!newerThan(owner))
                        return conflict();
                    entry.setSource(source(trade, ids, true));
                    planMatches.put(entry, owner);
                    return Status.OK_STATUS;
                }
                // A later confirmation of the same charges also supersedes older reports.
                if (!bookedIds.get(owner).containsAll(ids) || (reconciled(owner) && newerThan(owner)))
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
                    return same && sameUnits(trade, other) ? duplicate() : conflict();
                if (same && incomparable(ids, previous.getKey()))
                    return conflict();
            }
            pending.put(ids, entry);
            entry.setSource(source(trade, ids, false));
        }

        // If a plan can also own this execution, choosing an ordinary exact match
        // locally could hide either a unique full assignment or a tie.
        var candidates = new HashSet<PortfolioTransaction>();
        if (!collectPlanCandidates(trade, account, candidates, !ids.isEmpty()))
            return conflict();
        for (var booked : portfolio.getTransactions())
        {
            if (target(trade, booked, account) && !consumed.contains(booked)
                            && (ids.isEmpty() || bookedIds.get(booked).isEmpty()) && sameFill(trade, booked))
            {
                if (!candidates.isEmpty())
                {
                    candidates.add(booked);
                    continue;
                }
                consumed.add(booked);
                if (!ids.isEmpty())
                    learned.put(booked, ids);
                return duplicate();
            }
        }

        if (!candidates.isEmpty())
        {
            candidatesByEntry.put(entry, candidates);
            if (ids.isEmpty())
                anonymousRows.add(entry);
        }
        return Status.OK_STATUS;
    }

    private boolean collectPlanCandidates(PortfolioTransaction trade, Account account, Set<PortfolioTransaction> candidates,
                    boolean identified)
    {
        if (trade.getType() != Type.BUY)
            return true;

        for (var booked : planHistory)
        {
            // Completed plans can confirm exact fills, never shifted ones. Only
            // anonymous rows can match a keyed booking here (known IDs went first).
            if (consumed.contains(booked) || (identified && !bookedIds.get(booked).isEmpty())
                            || (booked.getType() != Type.BUY && booked.getType() != Type.DELIVERY_INBOUND))
                continue;
            if (reconciled(booked) || !bookedIds.get(booked).isEmpty())
            {
                if (!sameFill(trade, booked))
                    continue;
            }
            else if (findInvestmentPlanTransaction(trade, List.of(booked)) == null)
                continue;
            if (!target(trade, booked, account) || !ownedByTarget(booked, account))
                return false;
            generated.add(booked);
            candidates.add(booked);
        }
        return true;
    }

    private boolean ownedByTarget(PortfolioTransaction booked, Account account)
    {
        if (!portfolio.getTransactions().contains(booked) || client.getPortfolios().stream()
                        .anyMatch(p -> p != portfolio && p.getTransactions().contains(booked)))
            return false;
        if (delivery)
            return booked.getCrossEntry() == null;
        if (!(booked.getCrossEntry() instanceof BuySellEntry buy) || buy.getPortfolio() != portfolio
                        || buy.getAccount() != account || buy.getPortfolioTransaction() != booked)
            return false;
        var debit = buy.getAccountTransaction();
        return account.getTransactions().contains(debit) && client.getAccounts().stream()
                        .noneMatch(a -> a != account && a.getTransactions().contains(debit));
    }

    boolean resolvePlans()
    {
        var matches = new PlanAssignment(candidatesByEntry, anonymousRows, bookedIds, generated).uniqueBest();
        if (matches == null)
            return false;
        for (var match : matches.entrySet())
        {
            var entry = match.getKey();
            var booked = match.getValue();
            var ids = anonymousRows.contains(entry) ? bookedIds.get(booked) : keys(entry);
            var trade = entry.getPortfolioTransaction();
            if (sameFill(trade, booked) && (!generated.contains(booked) || sameUnits(trade, booked)))
            {
                // Keep existing notes, charges and any previously known keys intact.
                exactMatches.add(entry);
                if (!bookedIds.get(booked).containsAll(ids)
                                || (generated.contains(booked) && (!reconciled(booked) || newerThan(booked))))
                    learned.put(booked, ids);
            }
            else
            {
                if ((reconciled(booked) || !bookedIds.get(booked).isEmpty()) && !newerThan(booked))
                    return false;
                entry.setSource(source(trade, ids, true));
                planMatches.put(entry, booked);
            }
        }
        return true;
    }

    private record FinancialUnit(Unit.Type type, Money amount, Money forex, BigDecimal rate)
    {
    }

    private static Map<FinancialUnit, Integer> units(PortfolioTransaction trade)
    {
        // Flex emits zero fee/tax placeholders that generated purchases may omit.
        Map<FinancialUnit, Integer> result = new HashMap<>();
        trade.getUnits().filter(unit -> unit.getAmount().getAmount() != 0 || unit.getForex() != null).forEach(unit -> {
            var rate = unit.getExchangeRate();
            var key = new FinancialUnit(unit.getType(), unit.getAmount(), unit.getForex(),
                            rate == null ? null : rate.stripTrailingZeros());
            result.merge(key, 1, Integer::sum);
        });
        return result;
    }

    static boolean sameUnits(PortfolioTransaction trade, PortfolioTransaction booked)
    {
        return units(trade).equals(units(booked));
    }

    boolean applyLearnedKeys()
    {
        learned.forEach((booking, keys) -> {
            String updated = source(booking, keys, generated.contains(booking) || reconciled(booking));
            if (booking.getCrossEntry() instanceof BuySellEntry buy)
                buy.setSource(updated);
            else
                booking.setSource(updated);
        });
        return !learned.isEmpty();
    }

    static boolean reconciled(PortfolioTransaction trade)
    {
        return Objects.toString(trade.getSource(), "").contains(MARKER + RECONCILED);
    }

    private static LocalDateTime revision(PortfolioTransaction trade)
    {
        String source = Objects.toString(trade.getSource(), "");
        int index = source.lastIndexOf("," + REVISION);
        if (!reconciled(trade) || index < source.lastIndexOf(MARKER))
            return null;
        return LocalDateTime.parse(source.substring(index + 1 + REVISION.length()), REPORT_TIME);
    }

    private boolean newerThan(PortfolioTransaction booking)
    {
        var previous = revision(booking);
        return previous != null && reportTime != null && reportTime.isAfter(previous);
    }

    private String source(PortfolioTransaction trade, Set<String> ids, boolean plan)
    {
        String original = Objects.toString(trade.getSource(), "");
        int suffix = original.lastIndexOf(MARKER);
        String prefix = suffix < 0 ? original : original.substring(0, suffix);
        String metadata = prefix + MARKER + (plan ? RECONCILED + "," : "") + String.join(",", ids);
        if (!plan)
            return metadata;
        // Persist the producer timestamp on the booking, not the notification arrival time.
        var previous = revision(trade);
        var latest = previous != null && (reportTime == null || previous.isAfter(reportTime)) ? previous : reportTime;
        return latest == null ? metadata : metadata + "," + REVISION + REPORT_TIME.format(latest);
    }

    boolean metadataOnly(Extractor.Item item)
    {
        return item.getSubject() instanceof BuySellEntry entry && exactMatches.contains(entry);
    }

    boolean reconcile(Extractor.Item item)
    {
        if (metadataOnly(item))
            return true;
        if (item.getSubject() instanceof BuySellEntry entry && planMatches.containsKey(entry))
        {
            var booked = planMatches.get(entry);
            var trade = entry.getPortfolioTransaction();
            if (!importNotes && sameFill(trade, booked))
            {
                // A charge-only revision must not overwrite either leg's annotation.
                booked.clearUnits();
                booked.addUnits(trade.getUnits());
                if (booked.getCrossEntry() instanceof BuySellEntry buy)
                    buy.setSource(trade.getSource());
                else
                    booked.setSource(trade.getSource());
            }
            else
                InsertAction.updateInvestmentPlanTransaction(booked, trade);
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
            keys.removeIf(key -> key.isEmpty() || key.startsWith(REVISION));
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

    static boolean sameFill(PortfolioTransaction trade, PortfolioTransaction booked)
    {
        return trade.getDateTime().equals(booked.getDateTime())
                        && trade.getCurrencyCode().equals(booked.getCurrencyCode())
                        && trade.getAmount() == booked.getAmount() && trade.getShares() == booked.getShares()
                        && Objects.equals(trade.getSecurity(), booked.getSecurity());
    }
}
