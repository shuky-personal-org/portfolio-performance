package name.abuchen.portfolio.ui.api.controller;

import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import name.abuchen.portfolio.ui.api.BuildInfo;

/**
 * Unauthenticated build info: {branch, commit, builtAt[, upstreamBase]}.
 */
@Path("/api/v1/version")
public class VersionController
{
    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Response version()
    {
        return Response.ok(BuildInfo.toMap()).build();
    }
}
