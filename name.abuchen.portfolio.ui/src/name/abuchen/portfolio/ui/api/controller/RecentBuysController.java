package name.abuchen.portfolio.ui.api.controller;

import javax.ws.rs.DefaultValue;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.ui.api.service.ExchangeRateProviderLoader;
import name.abuchen.portfolio.ui.api.service.RecentBuysService;

/**
 * Read-only result of the last N buys across all securities of a portfolio
 * file.
 */
@Path("/api/v1/portfolios/{portfolioId}/recentBuys")
public class RecentBuysController extends BaseController
{
    private static final int MAX_LIMIT = 100;

    @GET
    @Path("")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getRecentBuys(@PathParam("portfolioId") String portfolioId,
                    @QueryParam("limit") @DefaultValue("10") String limit)
    {
        // parsed here: a non-numeric int query parameter would answer 404
        int count;
        try
        {
            count = Integer.parseInt(limit);
        }
        catch (NumberFormatException e)
        {
            count = 0;
        }

        if (count < 1 || count > MAX_LIMIT)
            return createErrorResponse(Response.Status.BAD_REQUEST, "Invalid request",
                            "limit must be a whole number from 1 to " + MAX_LIMIT);

        try
        {
            Client client = portfolioFileService.getPortfolio(portfolioId);

            if (client == null)
                return createPreconditionRequiredResponse("PORTFOLIO_NOT_LOADED",
                                "Portfolio must be opened first before accessing recent buys");

            ExchangeRateProviderLoader.ensureLoaded();
            var converter = new CurrencyConverterImpl(new ExchangeRateProviderFactory(client),
                            client.getBaseCurrency());

            return Response.ok(RecentBuysService.collect(client, converter, count)).build();
        }
        catch (Exception e)
        {
            logger.error("Unexpected error getting recent buys for portfolio {}: {}", portfolioId, e.getMessage(), e);
            return createErrorResponse(Response.Status.INTERNAL_SERVER_ERROR, "Internal server error", e.getMessage());
        }
    }
}
