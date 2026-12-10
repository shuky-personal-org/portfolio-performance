package name.abuchen.portfolio.ui.api.redis;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

import java.util.Optional;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import name.abuchen.portfolio.ui.api.service.PortfolioFileService;

public class RedisFlexImportListenerTest
{
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static RedisConnectionConfig disabledRedis()
    {
        return new RedisConnectionConfig(false, "localhost", 6379, 0, Optional.empty(), Optional.empty(), 1000,
                        1000);
    }

    @Test
    public void loadsPortfolioFromDiskWhenNotCached() throws Exception
    {
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var fileInfo = service.createPortfolioFile("FlexTarget");
        service.clearCache();
        assertThat(service.getPortfolio(fileInfo.getId()), is(nullValue()));

        var listener = new RedisFlexImportListener(service, disabledRedis());
        var client = listener.loadPortfolio(fileInfo.getId());

        assertThat(client, is(notNullValue()));
        assertThat(service.getPortfolio(fileInfo.getId()), is(client));
    }

    @Test
    public void returnsCachedPortfolio() throws Exception
    {
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var fileInfo = service.createPortfolioFile("FlexCached");
        var cached = service.getPortfolio(fileInfo.getId());

        var listener = new RedisFlexImportListener(service, disabledRedis());

        assertThat(listener.loadPortfolio(fileInfo.getId()), is(cached));
    }

    @Test
    public void returnsNullForUnknownPortfolio()
    {
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var listener = new RedisFlexImportListener(service, disabledRedis());

        assertThat(listener.loadPortfolio("does-not-exist"), is(nullValue()));
    }
}
