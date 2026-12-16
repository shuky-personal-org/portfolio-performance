package name.abuchen.portfolio.ui.api.crosscheck;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.time.LocalDate;

import org.junit.Test;

import name.abuchen.portfolio.junit.AccountBuilder;
import name.abuchen.portfolio.junit.PortfolioBuilder;
import name.abuchen.portfolio.junit.SecurityBuilder;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.util.Interval;

@SuppressWarnings("nls")
public class ShortActivityTest
{
    private static final long SHARES = Values.Share.factorize(10);
    private static final long AMOUNT = Values.Amount.factorize(1000);

    private static Interval interval(String start, String end)
    {
        return Interval.of(LocalDate.parse(start), LocalDate.parse(end));
    }

    @Test
    public void longPositionHasNoShortActivity()
    {
        var client = new Client();
        Security s = new SecurityBuilder().addTo(client);
        var account = new AccountBuilder().addTo(client);
        new PortfolioBuilder(account).buy(s, "2020-01-02", SHARES, AMOUNT).sell(s, "2020-02-02", SHARES, AMOUNT)
                        .addTo(client);

        assertThat(ShortActivity.analyze(client, interval("2019-12-31", "2020-12-31")).containsKey(s), is(false));
    }

    @Test
    public void shortOpenAtStartAndCoveredInside()
    {
        var client = new Client();
        Security s = new SecurityBuilder().addTo(client);
        var account = new AccountBuilder().addTo(client);
        new PortfolioBuilder(account).sell(s, "2020-01-02", SHARES, AMOUNT).buy(s, "2020-06-02", SHARES, AMOUNT)
                        .addTo(client);

        var activity = ShortActivity.analyze(client, interval("2020-03-31", "2020-12-31")).get(s);
        assertThat(activity.hadShort(), is(true));
        assertThat(activity.openAtStartCoveredInside(), is(true));
        assertThat(activity.crossPortfolio(), is(false));
        assertThat(activity.coveredInside(), is(true));

        // opened and covered inside the interval
        var inside = ShortActivity.analyze(client, interval("2019-12-31", "2020-12-31")).get(s);
        assertThat(inside.hadShort(), is(true));
        assertThat(inside.openAtStartCoveredInside(), is(false));
        assertThat(inside.coveredInside(), is(true));

        // covered before the interval
        assertThat(ShortActivity.analyze(client, interval("2020-06-30", "2020-12-31")).containsKey(s), is(false));
    }

    @Test
    public void shortInOnePortfolioCoveredInAnother()
    {
        var client = new Client();
        Security s = new SecurityBuilder().addTo(client);
        var account = new AccountBuilder().addTo(client);
        new PortfolioBuilder(account).sell(s, "2020-01-02", SHARES, AMOUNT).addTo(client);
        new PortfolioBuilder(account).buy(s, "2020-02-02", SHARES, AMOUNT).addTo(client);

        var activity = ShortActivity.analyze(client, interval("2019-12-31", "2020-12-31")).get(s);
        assertThat(activity.hadShort(), is(true));
        assertThat(activity.crossPortfolio(), is(true));
    }
}
