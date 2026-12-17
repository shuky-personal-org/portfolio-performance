package name.abuchen.portfolio.snapshot.security;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.MessageFormat;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import name.abuchen.portfolio.Messages;
import name.abuchen.portfolio.PortfolioLog;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.TransactionOwner;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.MoneyCollectors;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.SecurityPosition;

/* package */class CapitalGainsCalculationMovingAverage extends AbstractCapitalGainsCalculation
{
    /**
     * Shares and average cost held in one portfolio. The moving average is
     * kept per portfolio, like the FIFO: a sale in one portfolio never relieves
     * the cost of another portfolio (INT-411, G-C8).
     */
    private static final class Holding
    {
        private long shares = 0;
        private long cost = 0;
        private long costForex = 0;
    }

    private final Map<TransactionOwner<?>, Holding> holdings = new HashMap<>();

    private Holding holding(TransactionOwner<?> owner)
    {
        return holdings.computeIfAbsent(owner, o -> new Holding());
    }

    /**
     * Shares sold short and not covered yet. A purchase covers them first: the
     * cost of those shares is booked against the realized gain of the short
     * sale and no lot enters the average cost, as in
     * {@link CapitalGainsCalculation} (INT-409, G-C4). Covered shares carry no
     * forex gain. Kept per portfolio, like the FIFO: a purchase in one
     * portfolio does not cover a short of another (the valuation at the end is
     * per portfolio as well).
     */
    private final Map<TransactionOwner<?>, Long> openShortShares = new HashMap<>();

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.ValuationAtStart valuation)
    {
        SecurityPosition position = valuation.getSecurityPosition().orElseThrow(IllegalArgumentException::new);

        // a short position at the start has no cost (its proceeds were booked
        // before the interval); a purchase in the interval covers it
        if (position.getShares() < 0)
        {
            openShortShares.merge(valuation.getOwner(), -position.getShares(), Long::sum);
            return;
        }

        Money value = valuation.getValue();
        Money converted = value.with(converter.at(valuation.getDateTime()));

        var holding = holding(valuation.getOwner());
        holding.cost += converted.getAmount();
        holding.costForex += value.getAmount();
        holding.shares += position.getShares();
    }

    @Override
    public void visit(CurrencyConverter converter, CalculationLineItem.TransactionItem transactionItem,
                    PortfolioTransaction t)
    {
        String termCurrency = getTermCurrency();
        String securityCurrency = getSecurity().getCurrencyCode();

        long netAmountForex = t.getGrossValue(converter.with(securityCurrency)).getAmount();
        long netAmount = t.getGrossValue(converter).getAmount();

        var holding = holding(transactionItem.getOwner());

        switch (t.getType())
        {
            case BUY, DELIVERY_INBOUND:
                long buyShares = t.getShares();
                long covered = Math.min(buyShares, openShortShares.getOrDefault(transactionItem.getOwner(), 0L));
                long lotAmount = netAmount;
                long lotAmountForex = netAmountForex;

                if (covered > 0)
                {
                    // book the cover cost against the realized gain of the
                    // short sale; no lot and no forex gain for covered shares.
                    // Only the rest of the purchase (if any) opens a long lot
                    long coverCost = covered == buyShares ? netAmount
                                    : Math.round((double) covered / buyShares * netAmount);
                    long coverCostForex = covered == buyShares ? netAmountForex
                                    : Math.round((double) covered / buyShares * netAmountForex);

                    realizedCapitalGains.addCapitalGains(Money.of(termCurrency, -coverCost));
                    openShortShares.merge(transactionItem.getOwner(), -covered, Long::sum);
                    lotAmount -= coverCost;
                    lotAmountForex -= coverCostForex;
                }

                holding.cost += lotAmount;
                holding.costForex += lotAmountForex;
                holding.shares += buyShares - covered;
                break;

            case SELL, DELIVERY_OUTBOUND:
                long sold = t.getShares();
                long relieved = Math.max(0, Math.min(sold, holding.shares));
                long remaining = holding.shares - relieved;

                // a sale larger than the holding: the held shares relieve the
                // average cost, the excess is a short sale whose proceeds are
                // realized (as in CapitalGainsCalculation, INT-403)
                long relievedAmount = relieved == sold ? netAmount
                                : Math.round((double) relieved / sold * netAmount);
                long shortAmount = netAmount - relievedAmount;

                long averageCosts = 0;
                long averageCostsForex = 0;
                long gain = shortAmount;
                long gainForex = 0L;

                if (relieved > 0)
                {
                    averageCosts = relieved == holding.shares ? holding.cost
                                    : Math.round(holding.cost / (double) holding.shares * relieved);
                    averageCostsForex = relieved == holding.shares ? holding.costForex
                                    : Math.round(holding.costForex / (double) holding.shares * relieved);

                    gain += relievedAmount - averageCosts;

                    // netAmountForex can be zero because an outbound delivery
                    // can be zero value
                    if (!termCurrency.equals(securityCurrency) && netAmountForex != 0)
                    {
                        // Calculate currency gains as the difference between
                        // the average costs in the security currency with the
                        // current exchange rate and the average costs in the
                        // term currency.

                        // Essentially the delta if the user held the amount in
                        // a foreign account converted with the average exchange
                        // rate

                        // [average costs in USD] * [sale transaction exchange
                        // rate] - [average costs in EUR]

                        // calculate the exchange rate out of netAmount /
                        // netAmountForex because
                        // a) we want to take the actual exchange rate of the
                        // transaction and
                        // b) the account currency might be different that the
                        // reporting currency

                        var exchangeRate = BigDecimal.valueOf(netAmount / (double) netAmountForex)
                                        .setScale(Values.MC.getPrecision(), Values.MC.getRoundingMode());

                        gainForex = BigDecimal.valueOf(averageCostsForex) //
                                        .multiply(exchangeRate) //
                                        .subtract(BigDecimal.valueOf(averageCosts)) //
                                        .setScale(0, RoundingMode.HALF_DOWN).longValue();
                    }
                }

                realizedCapitalGains.addCapitalGains(Money.of(termCurrency, gain));
                realizedCapitalGains.addForexCaptialGains(Money.of(termCurrency, gainForex));

                holding.cost -= averageCosts;
                holding.costForex -= averageCostsForex;
                holding.shares = remaining;

                // the excess of the sale is a short position that a later
                // purchase covers
                if (sold > relieved)
                    openShortShares.merge(transactionItem.getOwner(), sold - relieved, Long::sum);
                break;
            case TRANSFER_IN:
                // the shares keep their average cost: move it from the source
                // portfolio to the receiving one (cost and forex cost pro rata)
                TransactionOwner<?> source = t.getCrossEntry() != null ? t.getCrossEntry().getCrossOwner(t) : null;
                if (source != null && !source.equals(transactionItem.getOwner()))
                {
                    var from = holding(source);
                    long moved = Math.max(0, Math.min(t.getShares(), from.shares));
                    if (moved > 0)
                    {
                        long movedCost = moved == from.shares ? from.cost
                                        : Math.round(from.cost / (double) from.shares * moved);
                        long movedCostForex = moved == from.shares ? from.costForex
                                        : Math.round(from.costForex / (double) from.shares * moved);
                        from.cost -= movedCost;
                        from.costForex -= movedCostForex;
                        from.shares -= moved;
                        holding.cost += movedCost;
                        holding.costForex += movedCostForex;
                        holding.shares += moved;
                    }
                }
                break;
            case TRANSFER_OUT:
                // handled via TRANSFER_IN
                break;
            default:
                throw new UnsupportedOperationException();
        }
    }

    @Override
    public void finish(CurrencyConverter converter, List<CalculationLineItem> lineItems)
    {
        // calculate the unrealized capital gains in one go (i.e. looking at all
        // ValuationAtEnd objects at once instead of individually inside the
        // #visit method) in order to avoid a) rounding errors and b) splitting
        // up the trails into very many fractions

        String termCurrency = getTermCurrency();
        String securityCurrency = getSecurity().getCurrencyCode();

        var valuationsAtEnd = lineItems.stream() //
                        .filter(item -> item instanceof CalculationLineItem.ValuationAtEnd)
                        .map(item -> (CalculationLineItem.ValuationAtEnd) item) //
                        .toList();

        if (valuationsAtEnd.isEmpty())
        {
            // no holdings at the end of the period -> no unrealized capital
            // gains -> nothing to do
            return;
        }

        LocalDateTime valuationAtEndDate = valuationsAtEnd.get(0).getDateTime();

        Money endValue = valuationsAtEnd.stream()
                        .filter(item -> item.getSecurityPosition().orElseThrow(IllegalArgumentException::new).getShares() > 0)
                        .map(item -> item.getSecurityPosition().orElseThrow(IllegalArgumentException::new).calculateValue())
                        .collect(MoneyCollectors.sum(getSecurity().getCurrencyCode()));
        Money convertedEndValue = endValue.with(converter.at(valuationAtEndDate));

        var netAmount = convertedEndValue.getAmount();
        var netAmountForex = endValue.getAmount();

        long movingAverageNetCost = holdings.values().stream().mapToLong(h -> h.cost).sum();
        long movingAverageNetCostForex = holdings.values().stream().mapToLong(h -> h.costForex).sum();

        long gain = netAmount - movingAverageNetCost;
        long gainForex = 0L;

        // netAmountForex can be zero because an outbound delivery can be zero
        // value
        if (!termCurrency.equals(securityCurrency) && netAmountForex != 0)
        {
            var exchangeRate = BigDecimal.valueOf(netAmount / (double) netAmountForex)
                            .setScale(Values.MC.getPrecision(), Values.MC.getRoundingMode());

            gainForex = BigDecimal.valueOf(movingAverageNetCostForex) //
                            .multiply(exchangeRate) //
                            .subtract(BigDecimal.valueOf(movingAverageNetCost)) //
                            .setScale(0, RoundingMode.HALF_DOWN).longValue();
        }

        unrealizedCapitalGains.addCapitalGains(Money.of(termCurrency, gain));
        unrealizedCapitalGains.addForexCaptialGains(Money.of(termCurrency, gainForex));
    }
}
