package name.abuchen.portfolio.ui.api.crosscheck;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.TransactionOwner;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.snapshot.SecurityPosition;
import name.abuchen.portfolio.snapshot.security.CalculationLineItem;
import name.abuchen.portfolio.snapshot.security.LazySecurityPerformanceRecord;

/**
 * Attribution only (INT-421 (e)): the realized FIFO gain of one security as
 * stable ({@code main}) calculates it, next to the canary's value, plus the
 * short covers the canary books against realized.
 * <p>
 * Stable logic is a replica of {@code CapitalGainsCalculation} on main
 * (e239147e9, the realized part): a sale beyond the lots of its portfolio
 * books the proceeds of the uncovered shares as realized, a purchase is always
 * a new lot (so a buy-back of a short is a lot, not a cover), a position at
 * the start is a lot even if it is short, and transactions are converted at
 * the rate of the day (not the transaction's own rate, 2566fd355). It runs
 * over the canary's line items of the same record (the builder and
 * {@code Interval} are the same on main).
 * <p>
 * Canary covers: the shares of a purchase that cover an open short of the same
 * portfolio (a short at the start or a sale beyond the lots), as
 * {@code CapitalGainsCalculation} on upstream-sync tracks them, with the cover
 * cost it books as negative realized (the purchase's gross value at the
 * transaction's rate).
 */
final class StableRealizedGains
{
    /** stable's realized gain, and the canary's short covers in the interval (amounts in the term currency) */
    record Result(long stableRealized, long coveredShares, long coverCost)
    {
        boolean hasCover()
        {
            return coveredShares > 0;
        }
    }

    private static final class Lot
    {
        long shares;
        long value;
        final TransactionOwner<?> owner;

        Lot(long shares, long value, TransactionOwner<?> owner)
        {
            this.shares = shares;
            this.value = value;
            this.owner = owner;
        }
    }

    private StableRealizedGains()
    {
    }

    static Result of(LazySecurityPerformanceRecord record, CurrencyConverter converter)
    {
        // stable: main's FIFO lots
        List<Lot> fifo = new ArrayList<>();
        long realized = 0;

        // canary: long shares and open short shares per portfolio (shares
        // only; the canary books a cover against realized, no lot)
        Map<TransactionOwner<?>, Long> canaryLong = new HashMap<>();
        Map<TransactionOwner<?>, Long> openShort = new HashMap<>();
        long coveredShares = 0;
        long coverCost = 0;

        for (CalculationLineItem item : record.getLineItems())
        {
            TransactionOwner<?> owner = item.getOwner();

            if (item instanceof CalculationLineItem.ValuationAtStart valuation)
            {
                SecurityPosition position = valuation.getSecurityPosition().orElseThrow(IllegalArgumentException::new);
                Money converted = valuation.getValue().with(converter.at(valuation.getDateTime()));
                fifo.add(new Lot(position.getShares(), converted.getAmount(), owner));

                if (position.getShares() < 0)
                    openShort.merge(owner, -position.getShares(), Long::sum);
                else
                    canaryLong.merge(owner, position.getShares(), Long::sum);
                continue;
            }

            if (!(item.getTransaction().orElse(null) instanceof PortfolioTransaction t))
                continue;

            long value = t.getGrossValue().with(converter.at(t.getDateTime())).getAmount();

            switch (t.getType())
            {
                case BUY, DELIVERY_INBOUND -> {
                    fifo.add(new Lot(t.getShares(), value, owner));

                    long covered = Math.min(t.getShares(), openShort.getOrDefault(owner, 0L));
                    if (covered > 0)
                    {
                        coveredShares += covered;
                        coverCost += Math.round(
                                        (double) covered / t.getShares() * t.getGrossValue(converter).getAmount());
                        openShort.merge(owner, -covered, Long::sum);
                    }
                    canaryLong.merge(owner, t.getShares() - covered, Long::sum);
                }
                case SELL, DELIVERY_OUTBOUND -> {
                    long sold = t.getShares();
                    for (Lot lot : fifo)
                    {
                        if (lot.shares == 0)
                            continue;
                        if (!lot.owner.equals(owner))
                            continue;
                        if (sold <= 0)
                            break;

                        long soldShares = Math.min(sold, lot.shares);
                        long start = Math.round((double) soldShares / lot.shares * lot.value);
                        long end = Math.round((double) soldShares / t.getShares() * value);
                        realized += end - start;

                        lot.shares -= soldShares;
                        lot.value -= start;
                        sold -= soldShares;
                    }
                    if (sold > 0)
                        realized += Math.round((double) sold / t.getShares() * value);

                    long fromLong = Math.min(t.getShares(), canaryLong.getOrDefault(owner, 0L));
                    canaryLong.merge(owner, -fromLong, Long::sum);
                    if (t.getShares() > fromLong)
                        openShort.merge(owner, t.getShares() - fromLong, Long::sum);
                }
                case TRANSFER_IN -> {
                    long moved = t.getShares();
                    TransactionOwner<?> source = t.getCrossEntry().getCrossOwner(t);

                    long canaryMoved = Math.min(moved, canaryLong.getOrDefault(source, 0L));
                    canaryLong.merge(source, -canaryMoved, Long::sum);
                    canaryLong.merge(owner, canaryMoved, Long::sum);

                    for (Lot entry : new ArrayList<>(fifo))
                    {
                        if (moved <= 0)
                            break;
                        if (!entry.owner.equals(source) || entry.shares == 0)
                            continue;

                        long n = Math.min(moved, entry.shares);
                        long transferred = Math.round(n / (double) entry.shares * entry.value);
                        Lot transfer = new Lot(n, transferred, owner);
                        if (n == entry.shares)
                        {
                            fifo.add(fifo.indexOf(entry) + 1, transfer);
                            fifo.remove(entry);
                        }
                        else
                        {
                            entry.value -= transferred;
                            entry.shares -= n;
                            fifo.add(fifo.indexOf(entry) + 1, transfer);
                        }
                        moved -= n;
                    }
                }
                default -> {
                    // TRANSFER_OUT is handled via TRANSFER_IN
                }
            }
        }

        return new Result(realized, coveredShares, coverCost);
    }
}
