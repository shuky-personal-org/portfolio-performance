package name.abuchen.portfolio.ui.api;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.util.Map;

import org.junit.Test;

public class BackgroundJobsAndBuildInfoTest
{
    @Test
    public void jobsAreOnByDefault()
    {
        assertThat(BackgroundJobs.isEnabled(n -> null), is(true));
        assertThat(BackgroundJobs.isEnabled(n -> ""), is(true));
        assertThat(BackgroundJobs.isEnabled(n -> "on"), is(true));
    }

    @Test
    public void jobsCanBeSwitchedOff()
    {
        assertThat(BackgroundJobs.isEnabled(n -> "off"), is(false));
        assertThat(BackgroundJobs.isEnabled(n -> " OFF "), is(false));
        assertThat(BackgroundJobs.isEnabled(n -> "false"), is(false));
        assertThat(BackgroundJobs.isEnabled(n -> "0"), is(false));
    }

    @Test
    public void buildInfoFromEnv()
    {
        Map<String, String> env = Map.of("PP_BUILD_BRANCH", "upstream-sync", "PP_BUILD_COMMIT", "abc123",
                        "PP_BUILD_TIME", "2026-12-14T10:00:00Z");
        Map<String, Object> info = BuildInfo.toMap(env::get);
        assertThat(info.get("branch"), is("upstream-sync"));
        assertThat(info.get("commit"), is("abc123"));
        assertThat(info.get("builtAt"), is("2026-12-14T10:00:00Z"));
        assertThat(info.containsKey("upstreamBase"), is(false));
    }

    @Test
    public void buildInfoDefaultsToUnknownAndIncludesUpstreamBase()
    {
        Map<String, Object> info = BuildInfo.toMap(n -> "PP_UPSTREAM_BASE".equals(n) ? "2cb81b1f8" : null);
        assertThat(info.get("branch"), is("unknown"));
        assertThat(info.get("upstreamBase"), is("2cb81b1f8"));
    }
}
