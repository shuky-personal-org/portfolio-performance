package name.abuchen.portfolio.snapshot.security;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.util.Interval;

public class LazySecurityPerformanceSnapshot
{
    /** Caps the interval at today, leaving out later transactions (#463). */
    public static LazySecurityPerformanceSnapshot create(Client client, CurrencyConverter converter, Interval interval)
    {
        return create(client, converter, interval, true);
    }

    /**
     * Fork: with {@code enforceBaseCurrency == false} each record is
     * calculated in the currency of its security (used by the fork's API).
     * Caps the interval at today like {@link #create(Client, CurrencyConverter, Interval)}.
     */
    public static LazySecurityPerformanceSnapshot create(Client client, CurrencyConverter converter, Interval interval,
                    boolean enforceBaseCurrency)
    {
        return createUncapped(client, converter, interval.capEnd(LocalDate.now()), enforceBaseCurrency);
    }

    public static LazySecurityPerformanceSnapshot createUncapped(Client client, CurrencyConverter converter,
                    Interval interval)
    {
        return createUncapped(client, converter, interval, true);
    }

    /**
     * Fork: see {@link #create(Client, CurrencyConverter, Interval, boolean)}.
     */
    public static LazySecurityPerformanceSnapshot createUncapped(Client client, CurrencyConverter converter,
                    Interval interval, boolean enforceBaseCurrency)
    {
        var records = new SecurityPerformanceSnapshotBuilder<LazySecurityPerformanceRecord>(client, converter, interval,
                        enforceBaseCurrency).create(LazySecurityPerformanceRecord.class);

        return new LazySecurityPerformanceSnapshot(records);
    }

    /** Does not cap the interval: it must match the given valuations. */
    public static LazySecurityPerformanceSnapshot create(Client client, CurrencyConverter converter, Interval interval,
                    ClientSnapshot valuationAtStart, ClientSnapshot valuationAtEnd)
    {
        return create(client, converter, interval, true, valuationAtStart, valuationAtEnd);
    }

    /**
     * Fork: see {@link #create(Client, CurrencyConverter, Interval, boolean)}.
     */
    public static LazySecurityPerformanceSnapshot create(Client client, CurrencyConverter converter, Interval interval,
                    boolean enforceBaseCurrency, ClientSnapshot valuationAtStart, ClientSnapshot valuationAtEnd)
    {
        var records = new SecurityPerformanceSnapshotBuilder<LazySecurityPerformanceRecord>(client, converter, interval,
                        enforceBaseCurrency).create(LazySecurityPerformanceRecord.class, valuationAtStart,
                                        valuationAtEnd);

        return new LazySecurityPerformanceSnapshot(records);
    }

    private List<LazySecurityPerformanceRecord> records;

    private LazySecurityPerformanceSnapshot(List<LazySecurityPerformanceRecord> records)
    {
        this.records = records;
    }

    public List<LazySecurityPerformanceRecord> getRecords()
    {
        return records;
    }

    public Optional<LazySecurityPerformanceRecord> getRecord(Security security)
    {
        return records.stream().filter(r -> security.equals(r.getSecurity())).findAny();
    }

    /**
     * Fork (API snapshot cache, price-only fast path): returns a new snapshot
     * in which the records of the given securities are recreated from their
     * line items, each mapped by {@code lineItemMapper} (e.g. re-priced
     * valuations at the end). The recreated records start without cached
     * values, so every figure is calculated again on access. All other
     * records are shared with this snapshot. This snapshot is not modified.
     */
    public LazySecurityPerformanceSnapshot withRecreatedRecords(Set<Security> securities,
                    UnaryOperator<CalculationLineItem> lineItemMapper)
    {
        var updated = records.stream().map(r -> {
            if (!securities.contains(r.getSecurity()))
                return r;

            var copy = new LazySecurityPerformanceRecord(r.client, r.security, r.converter, r.interval);
            r.getLineItems().forEach(item -> copy.addLineItem(lineItemMapper.apply(item)));
            return copy;
        }).toList();

        return new LazySecurityPerformanceSnapshot(updated);
    }
}
