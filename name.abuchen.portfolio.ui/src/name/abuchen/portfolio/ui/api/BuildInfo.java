package name.abuchen.portfolio.ui.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Build metadata baked into the Docker image via build args / env variables
 * (PP_BUILD_BRANCH, PP_BUILD_COMMIT, PP_BUILD_TIME, PP_UPSTREAM_BASE).
 */
public final class BuildInfo
{
    private BuildInfo()
    {
    }

    public static Map<String, Object> toMap()
    {
        return toMap(System::getenv);
    }

    public static Map<String, Object> toMap(Function<String, String> env)
    {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("branch", value(env, "PP_BUILD_BRANCH")); //$NON-NLS-1$ //$NON-NLS-2$
        info.put("commit", value(env, "PP_BUILD_COMMIT")); //$NON-NLS-1$ //$NON-NLS-2$
        info.put("builtAt", value(env, "PP_BUILD_TIME")); //$NON-NLS-1$ //$NON-NLS-2$

        String upstreamBase = env.apply("PP_UPSTREAM_BASE"); //$NON-NLS-1$
        if (upstreamBase != null && !upstreamBase.isBlank())
            info.put("upstreamBase", upstreamBase.trim()); //$NON-NLS-1$

        return info;
    }

    private static String value(Function<String, String> env, String name)
    {
        String v = env.apply(name);
        return v == null || v.isBlank() ? "unknown" : v.trim(); //$NON-NLS-1$
    }
}
