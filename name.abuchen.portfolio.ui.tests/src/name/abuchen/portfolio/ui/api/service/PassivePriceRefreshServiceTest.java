package name.abuchen.portfolio.ui.api.service;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import java.util.EnumSet;

import org.junit.Test;

import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.ui.jobs.priceupdate.UpdatePricesJob.Target;

@SuppressWarnings("nls")
public class PassivePriceRefreshServiceTest
{
    private static final long MIN = 60_000L;

    @Test
    public void newlyLoadedPortfolioGetsLatestAndHistoricAtOnce()
    {
        assertThat(PassivePriceRefreshService.dueTargets(null, 1_000_000L),
                        is(EnumSet.of(Target.LATEST, Target.HISTORIC)));
    }

    @Test
    public void nothingIsDueBeforeTheLatestInterval()
    {
        long now = 100 * MIN;
        assertThat(PassivePriceRefreshService.dueTargets(new long[] { now - 4 * MIN, now - 4 * MIN }, now)
                        .isEmpty(), is(true));
    }

    @Test
    public void latestIsDueAfterFiveMinutesHistoricAfterThirty()
    {
        long now = 100 * MIN;
        assertThat(PassivePriceRefreshService.dueTargets(new long[] { now - 5 * MIN, now - 10 * MIN }, now),
                        is(EnumSet.of(Target.LATEST)));
        assertThat(PassivePriceRefreshService.dueTargets(new long[] { now - MIN, now - 30 * MIN }, now),
                        is(EnumSet.of(Target.LATEST, Target.HISTORIC)));
    }

    @Test
    public void optionContractsAndRetiredSecuritiesAreSkipped()
    {
        Security active = new Security("A", "EUR");
        active.setTickerSymbol("VUSA");
        Security option = new Security("O", "USD");
        option.setTickerSymbol("SPX   261218P03100000");
        Security retired = new Security("R", "EUR");
        retired.setRetired(true);

        assertThat(PassivePriceRefreshService.ONLY_ACTIVE.test(active), is(true));
        assertThat(PassivePriceRefreshService.ONLY_ACTIVE.test(option), is(false));
        assertThat(PassivePriceRefreshService.ONLY_ACTIVE.test(retired), is(false));
    }

    @Test
    public void fingerprintChangesWhenLatestOrHistoryChanges()
    {
        name.abuchen.portfolio.model.Client client = new name.abuchen.portfolio.model.Client();
        Security security = new Security("A", "EUR");
        client.addSecurity(security);
        int empty = PassivePriceRefreshService.priceFingerprint(client);

        security.setLatest(new name.abuchen.portfolio.model.LatestSecurityPrice(java.time.LocalDate.of(2026, 12, 19),
                        100_00000000L));
        int withLatest = PassivePriceRefreshService.priceFingerprint(client);
        assertThat(withLatest == empty, is(false));

        security.addPrice(new name.abuchen.portfolio.model.SecurityPrice(java.time.LocalDate.of(2026, 12, 18),
                        99_00000000L));
        assertThat(PassivePriceRefreshService.priceFingerprint(client) == withLatest, is(false));
        assertThat(PassivePriceRefreshService.priceFingerprint(client),
                        is(PassivePriceRefreshService.priceFingerprint(client)));
    }
}
