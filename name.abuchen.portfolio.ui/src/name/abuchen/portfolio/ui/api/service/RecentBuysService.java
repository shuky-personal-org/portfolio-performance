package name.abuchen.portfolio.ui.api.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Quote;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.security.SnapshotCache;
import name.abuchen.portfolio.snapshot.trades.Trade;
import name.abuchen.portfolio.snapshot.trades.TradeCollector;
import name.abuchen.portfolio.snapshot.trades.TradeCollectorException;
import name.abuchen.portfolio.snapshot.trades.TradeGrouping;
import name.abuchen.portfolio.ui.api.dto.RecentBuysDto;

/**
 * What became of the last N buys (purchases and inbound deliveries).
 * <p>
 * Lot matching and money maths are those of the trades view
 * ({@link TradeCollector}, one trade per lot): FIFO per securities account,
 * transfers move lots, gains are net of fees and taxes, open lots are valued at
 * the latest price. Stock splits need no handling here: applying a split in
 * Portfolio Performance rewrites the shares of earlier transactions and the
 * earlier quotes.
 */
public final class RecentBuysService
{
    private static final Logger logger = LoggerFactory.getLogger(RecentBuysService.class);

    private static final class Result
    {
        private long soldShares;
        private long openShares;
        private long realizedGain;
        private long unrealizedGain;
        private long openValue;
    }

    private RecentBuysService()
    {
    }

    /**
     * @param converter
     *            converter into the currency of the response
     */
    public static RecentBuysDto collect(Client client, CurrencyConverter converter, int limit)
    {
        Comparator<TransactionPair<PortfolioTransaction>> newestFirst = Comparator
                        .<TransactionPair<PortfolioTransaction>, LocalDateTime>comparing(
                                        p -> p.getTransaction().getDateTime())
                        .thenComparing(p -> p.getTransaction().getUpdatedAt(),
                                        Comparator.nullsFirst(Comparator.naturalOrder()))
                        .reversed()
                        .thenComparing(p -> p.getTransaction().getUUID());

        List<TransactionPair<PortfolioTransaction>> buys = new ArrayList<>();
        for (Portfolio portfolio : client.getPortfolios())
        {
            for (PortfolioTransaction t : portfolio.getTransactions())
            {
                if (t.getType() == PortfolioTransaction.Type.BUY
                                || t.getType() == PortfolioTransaction.Type.DELIVERY_INBOUND)
                    buys.add(new TransactionPair<>(portfolio, t));
            }
        }
        buys.sort(newestFirst);
        if (buys.size() > limit)
            buys = buys.subList(0, limit);

        Map<PortfolioTransaction, Result> results = new IdentityHashMap<>();
        buys.forEach(p -> results.put(p.getTransaction(), new Result()));

        Map<Security, String> errors = new HashMap<>();
        var snapshotCache = new SnapshotCache();

        for (Security security : buys.stream().map(p -> p.getTransaction().getSecurity()).distinct().toList())
        {
            try
            {
                var collector = new TradeCollector(client, converter, TradeGrouping.PER_LOT, snapshotCache);
                for (Trade trade : collector.collect(security))
                    add(results, collector, trade);
            }
            catch (TradeCollectorException e)
            {
                logger.warn("Cannot match the lots of {}: {}", security.getName(), e.getMessage());
                errors.put(security, e.getMessage());
            }
        }

        var today = LocalDate.now();
        String currency = converter.getTermCurrency();

        List<RecentBuysDto.Item> items = new ArrayList<>();
        long totalBuyValue = 0;
        long totalRealized = 0;
        long totalUnrealized = 0;

        for (var pair : buys)
        {
            PortfolioTransaction t = pair.getTransaction();
            Security security = t.getSecurity();
            Result result = results.get(t);
            String error = errors.get(security);

            long buyValue = t.getMonetaryAmount(converter).getAmount();
            Quote priceNow = converter.convert(today, Quote.of(security.getCurrencyCode(),
                            security.getSecurityPrice(today).getValue()));

            Double soldShares = null;
            Double realized = null;
            Double openShares = null;
            Double openValue = null;
            Double unrealized = null;
            Double totalGain = null;
            Double totalGainPct = null;

            if (error == null)
            {
                soldShares = shares(result.soldShares);
                realized = money(result.realizedGain);
                openShares = shares(result.openShares);
                openValue = money(result.openValue);
                unrealized = money(result.unrealizedGain);
                totalGain = money(result.realizedGain + result.unrealizedGain);
                totalGainPct = percent(result.realizedGain + result.unrealizedGain, buyValue);

                totalBuyValue += buyValue;
                totalRealized += result.realizedGain;
                totalUnrealized += result.unrealizedGain;
            }

            String isin = security.getIsin();
            items.add(new RecentBuysDto.Item(security.getName(), security.getUUID(),
                            isin == null || isin.isBlank() ? null : isin, t.getDateTime().toLocalDate().toString(),
                            shares(t.getShares()), t.getGrossPricePerShare(converter).getAmount()
                                            / Values.Quote.divider(),
                            money(buyValue), priceNow.getAmount() / Values.Quote.divider(), soldShares, realized,
                            openShares, openValue, unrealized, totalGain, totalGainPct, currency, error));
        }

        var totals = new RecentBuysDto.Totals(money(totalBuyValue), money(totalRealized), money(totalUnrealized),
                        money(totalRealized + totalUnrealized),
                        percent(totalRealized + totalUnrealized, totalBuyValue));

        return new RecentBuysDto(currency, items, totals);
    }

    /**
     * Books the trade on the recent buy it contains, if any. In a long trade
     * that is the lot; in a short trade it is the purchase covering the short
     * sale.
     */
    private static void add(Map<PortfolioTransaction, Result> results, TradeCollector collector, Trade trade)
    {
        for (var pair : trade.getTransactions())
        {
            Result result = results.get(collector.getOrigin(pair.getTransaction()));
            if (result == null)
                continue;

            if (trade.isClosed())
            {
                result.soldShares += trade.getShares();
                result.realizedGain += trade.getProfitLoss().getAmount();
            }
            else
            {
                result.openShares += trade.getShares();
                result.openValue += trade.getExitValue().getAmount();
                result.unrealizedGain += trade.getProfitLoss().getAmount();
            }
        }
    }

    private static double shares(long shares)
    {
        return shares / Values.Share.divider();
    }

    private static double money(long amount)
    {
        return amount / Values.Amount.divider();
    }

    private static double percent(long gain, long cost)
    {
        return cost == 0 ? 0 : gain * 100d / cost;
    }
}
