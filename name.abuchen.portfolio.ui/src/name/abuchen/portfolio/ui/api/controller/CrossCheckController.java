package name.abuchen.portfolio.ui.api.controller;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.ui.api.crosscheck.CrossCheckService;

/**
 * Admin/debug cross-check of the fork's calculation paths against upstream's
 * engine (EP-11 R11). Read-only. Enabled only when the environment variable
 * {@code PP_CROSSCHECK} (or the system property {@code pp.crosscheck}) is
 * {@code on}, {@code true} or {@code 1}; set on pp-api-canary only. Without
 * the flag the endpoint answers 404 like an unknown path.
 * <p>
 * {@code GET /api/v1/portfolios/{id}/crosscheck?periods=1D,YTD,...&areas=securities,performance,...&dailySamples=120&timeoutSeconds=60&widgetPeriod=L1Y0}
 */
@Path("/api/v1/portfolios/{portfolioId}/crosscheck")
public class CrossCheckController extends BaseController
{
    public static final String ENV_FLAG = "PP_CROSSCHECK";
    public static final String PROPERTY_FLAG = "pp.crosscheck";

    public static boolean isEnabled()
    {
        String value = System.getenv(ENV_FLAG);
        if (value == null || value.isBlank())
            value = System.getProperty(PROPERTY_FLAG);
        if (value == null)
            return false;
        String v = value.trim().toLowerCase();
        return v.equals("on") || v.equals("true") || v.equals("1");
    }

    @GET
    @Path("")
    @Produces(MediaType.APPLICATION_JSON)
    public Response crossCheck(@PathParam("portfolioId") String portfolioId, @QueryParam("periods") String periods,
                    @QueryParam("areas") String areas, @QueryParam("dailySamples") Integer dailySamples,
                    @QueryParam("timeoutSeconds") Integer timeoutSeconds,
                    @QueryParam("widgetPeriod") String widgetPeriod)
    {
        if (!isEnabled())
            return Response.status(Response.Status.NOT_FOUND).build();

        try
        {
            Client client = portfolioFileService.getPortfolio(portfolioId);
            if (client == null)
                return createPreconditionRequiredResponse("PORTFOLIO_NOT_LOADED",
                                "Portfolio must be opened first before running the cross-check");

            Set<String> areaSet = areas == null || areas.isBlank() ? null
                            : new LinkedHashSet<>(Arrays.asList(areas.split(",")));

            var options = new CrossCheckService.Options(periods, areaSet,
                            dailySamples != null ? dailySamples : CrossCheckService.DEFAULT_DAILY_SAMPLES,
                            timeoutSeconds != null ? Duration.ofSeconds(timeoutSeconds)
                                            : CrossCheckService.DEFAULT_TIMEOUT,
                            widgetPeriod);

            logger.info("Cross-check for portfolio {} (periods {}, areas {})", portfolioId, periods, areas);
            Map<String, Object> result = new CrossCheckService().run(portfolioId, client, options);
            logger.info("Cross-check for portfolio {} done in {} ms: {}", portfolioId, result.get("durationMs"),
                            result.get("summary"));
            return Response.ok(result).build();
        }
        catch (IllegalArgumentException e)
        {
            return createErrorResponse(Response.Status.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
        }
        catch (Exception e)
        {
            logger.error("Cross-check failed for portfolio {}: {}", portfolioId, e.getMessage(), e);
            return createErrorResponse(Response.Status.INTERNAL_SERVER_ERROR, "Internal server error",
                            e.getMessage());
        }
    }
}
