package name.abuchen.portfolio.ui.api;

import java.util.Locale;
import java.util.function.Function;

import name.abuchen.portfolio.PortfolioLog;

/**
 * Single switch for the fork's background side effects (Redis Flex import
 * listener and scheduled price update job). Controlled by the environment
 * variable {@value #ENV_NAME}; any of <code>off</code>, <code>false</code>,
 * <code>0</code>, <code>no</code>, <code>disabled</code> turns the jobs off.
 * The default (unset or any other value) keeps them on.
 */
public final class BackgroundJobs
{
    public static final String ENV_NAME = "PP_BACKGROUND_JOBS";

    private BackgroundJobs()
    {
    }

    /** ServerLauncher only. Never changes the scheduled jobs or desktop policy. */
    public static boolean canaryFlexEnabled(Function<String, String> env)
    {
        return !isEnabled(env) && env.apply("PP_SCENARIOS_COMMIT") == null
                        && "true".equalsIgnoreCase(env.apply("PP_CANARY_FLEX_IMPORT"))
                        && "true".equalsIgnoreCase(env.apply("FLEX_IMPORT_VIA_REDIS"));
    }

    public static boolean isEnabled()
    {
        return isEnabled(System::getenv);
    }

    public static boolean isEnabled(Function<String, String> env)
    {
        String value = env.apply(ENV_NAME);
        if (value == null)
            return true;

        switch (value.trim().toLowerCase(Locale.ROOT))
        {
            case "off":
            case "false":
            case "0":
            case "no":
            case "disabled":
                return false;
            default:
                return true;
        }
    }

    /**
     * @return true if the job may start; otherwise logs that it is skipped
     */
    public static boolean allow(String jobName)
    {
        if (isEnabled())
            return true;

        PortfolioLog.info("⏸️ PASSIVE MODE (" + ENV_NAME + "=off): " + jobName + " is NOT started");
        return false;
    }
}
