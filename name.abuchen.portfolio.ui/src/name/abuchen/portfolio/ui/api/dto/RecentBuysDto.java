package name.abuchen.portfolio.ui.api.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The result of the last N buys. Money and prices are decimal units of
 * {@code currency} (the client's base currency), percentages are in percent.
 */
public record RecentBuysDto(String currency, List<Item> items, Totals totals)
{
    /**
     * One buy. The result fields (soldShares to totalGainPct) are null, and
     * {@code error} is set, if the transactions of the security cannot be
     * matched into lots.
     *
     * @param buyPrice
     *            price per share without fees and taxes
     * @param buyValue
     *            cost including fees and taxes
     */
    public record Item(String securityName, String securityId, @JsonInclude(JsonInclude.Include.NON_NULL) String isin,
                    String date, double shares, double buyPrice, double buyValue, double priceNow, Double soldShares,
                    Double realizedGain, Double openShares, Double openValue, Double unrealizedGain, Double totalGain,
                    Double totalGainPct, String currency,
                    @JsonInclude(JsonInclude.Include.NON_NULL) String error)
    {
    }

    /** Sums over the items which have a result. */
    public record Totals(double buyValue, double realizedGain, double unrealizedGain, double totalGain,
                    double totalGainPct)
    {
    }
}
