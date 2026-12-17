package name.abuchen.portfolio.ui.api.dto;

import java.time.Instant;

/**
 * Data Transfer Object for Security serialization.
 * Contains security information for API responses.
 */
public class SecurityDto {
    
    private String uuid;
    private String name;
    private String currencyCode;
    private String targetCurrencyCode;
    private String isin;
    private String tickerSymbol;
    private String wkn;
    private String note;
    private boolean isRetired;
    private String feed;
    private String feedURL;
    private String latestFeed;
    private String latestFeedURL;
    private int pricesCount;
    private Instant updatedAt;
    private Double lastPrice;
    private Double dailyPriceChange;
    
    // Holdings information
    private Double sharesHeld;
    private Double avgPricePerShare;
    private Double totalHoldingValueSecurityCurrency;
    private Double totalHoldingValueBaseCurrency;
    private Double unrealizedGainsAllTime;
    private Double unrealizedGainsAllTimeSecurityCurrency;
    private Double unrealizedGainsYTD;
    private Double unrealizedGainsYTDSecurityCurrency;
    private Double unrealizedGainsDaily;
    private Double unrealizedGainsDailySecurityCurrency;
    private Double totalEarnings;
    
    // Constructors
    public SecurityDto() {}
    
    public SecurityDto(String uuid, String name) {
        this.uuid = uuid;
        this.name = name;
    }
    
    // Getters and Setters
    public String getUuid() {
        return uuid;
    }
    
    public void setUuid(String uuid) {
        this.uuid = uuid;
    }
    
    public String getName() {
        return name;
    }
    
    public void setName(String name) {
        this.name = name;
    }
    
    public String getCurrencyCode() {
        return currencyCode;
    }
    
    public void setCurrencyCode(String currencyCode) {
        this.currencyCode = currencyCode;
    }
    
    public String getTargetCurrencyCode() {
        return targetCurrencyCode;
    }
    
    public void setTargetCurrencyCode(String targetCurrencyCode) {
        this.targetCurrencyCode = targetCurrencyCode;
    }
    
    public String getIsin() {
        return isin;
    }
    
    public void setIsin(String isin) {
        this.isin = isin;
    }
    
    public String getTickerSymbol() {
        return tickerSymbol;
    }
    
    public void setTickerSymbol(String tickerSymbol) {
        this.tickerSymbol = tickerSymbol;
    }
    
    public String getWkn() {
        return wkn;
    }
    
    public void setWkn(String wkn) {
        this.wkn = wkn;
    }
    
    public String getNote() {
        return note;
    }
    
    public void setNote(String note) {
        this.note = note;
    }
    
    public boolean isRetired() {
        return isRetired;
    }
    
    public void setRetired(boolean retired) {
        isRetired = retired;
    }
    
    public String getFeed() {
        return feed;
    }
    
    public void setFeed(String feed) {
        this.feed = feed;
    }
    
    public String getFeedURL() {
        return feedURL;
    }
    
    public void setFeedURL(String feedURL) {
        this.feedURL = feedURL;
    }
    
    public String getLatestFeed() {
        return latestFeed;
    }
    
    public void setLatestFeed(String latestFeed) {
        this.latestFeed = latestFeed;
    }
    
    public String getLatestFeedURL() {
        return latestFeedURL;
    }
    
    public void setLatestFeedURL(String latestFeedURL) {
        this.latestFeedURL = latestFeedURL;
    }
    
    public int getPricesCount() {
        return pricesCount;
    }
    
    public void setPricesCount(int pricesCount) {
        this.pricesCount = pricesCount;
    }
    
    public Instant getUpdatedAt() {
        return updatedAt;
    }
    
    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
    
    public Double getLastPrice() {
        return lastPrice;
    }
    
    public void setLastPrice(Double lastPrice) {
        this.lastPrice = lastPrice;
    }
    
    public Double getDailyPriceChange() {
        return dailyPriceChange;
    }
    
    public void setDailyPriceChange(Double dailyPriceChange) {
        this.dailyPriceChange = dailyPriceChange;
    }
    
    public Double getSharesHeld() {
        return sharesHeld;
    }
    
    public void setSharesHeld(Double sharesHeld) {
        this.sharesHeld = sharesHeld;
    }
    
    public Double getAvgPricePerShare() {
        return avgPricePerShare;
    }
    
    public void setAvgPricePerShare(Double avgPricePerShare) {
        this.avgPricePerShare = avgPricePerShare;
    }
    
    public Double getTotalHoldingValueSecurityCurrency() {
        return totalHoldingValueSecurityCurrency;
    }
    
    public void setTotalHoldingValueSecurityCurrency(Double totalHoldingValueSecurityCurrency) {
        this.totalHoldingValueSecurityCurrency = totalHoldingValueSecurityCurrency;
    }
    
    public Double getTotalHoldingValueBaseCurrency() {
        return totalHoldingValueBaseCurrency;
    }
    
    public void setTotalHoldingValueBaseCurrency(Double totalHoldingValueBaseCurrency) {
        this.totalHoldingValueBaseCurrency = totalHoldingValueBaseCurrency;
    }
    
    public Double getUnrealizedGainsAllTime() {
        return unrealizedGainsAllTime;
    }
    
    public void setUnrealizedGainsAllTime(Double unrealizedGainsAllTime) {
        this.unrealizedGainsAllTime = unrealizedGainsAllTime;
    }

    public Double getUnrealizedGainsAllTimeSecurityCurrency() {
        return unrealizedGainsAllTimeSecurityCurrency;
    }

    public void setUnrealizedGainsAllTimeSecurityCurrency(Double unrealizedGainsAllTimeSecurityCurrency) {
        this.unrealizedGainsAllTimeSecurityCurrency = unrealizedGainsAllTimeSecurityCurrency;
    }
    
    public Double getUnrealizedGainsYTD() {
        return unrealizedGainsYTD;
    }
    
    public void setUnrealizedGainsYTD(Double unrealizedGainsYTD) {
        this.unrealizedGainsYTD = unrealizedGainsYTD;
    }

    public Double getUnrealizedGainsYTDSecurityCurrency() {
        return unrealizedGainsYTDSecurityCurrency;
    }

    public void setUnrealizedGainsYTDSecurityCurrency(Double unrealizedGainsYTDSecurityCurrency) {
        this.unrealizedGainsYTDSecurityCurrency = unrealizedGainsYTDSecurityCurrency;
    }
    
    public Double getUnrealizedGainsDaily() {
        return unrealizedGainsDaily;
    }
    
    public void setUnrealizedGainsDaily(Double unrealizedGainsDaily) {
        this.unrealizedGainsDaily = unrealizedGainsDaily;
    }

    public Double getUnrealizedGainsDailySecurityCurrency() {
        return unrealizedGainsDailySecurityCurrency;
    }

    public void setUnrealizedGainsDailySecurityCurrency(Double unrealizedGainsDailySecurityCurrency) {
        this.unrealizedGainsDailySecurityCurrency = unrealizedGainsDailySecurityCurrency;
    }
    
    public Double getTotalEarnings() {
        return totalEarnings;
    }
    
    public void setTotalEarnings(Double totalEarnings) {
        this.totalEarnings = totalEarnings;
    }
}

