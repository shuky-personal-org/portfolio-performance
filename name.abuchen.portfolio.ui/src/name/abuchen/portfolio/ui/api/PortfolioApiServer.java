package name.abuchen.portfolio.ui.api;

import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.StatisticsHandler;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.glassfish.jersey.servlet.ServletContainer;

import name.abuchen.portfolio.PortfolioLog;

public class PortfolioApiServer
{
    private static final int DEFAULT_PORT = 8080;
    private Server server;
    private StatisticsHandler statistics;

    public void start() throws Exception
    {
        start(DEFAULT_PORT);
    }

    public void start(int port) throws Exception
    {
        PortfolioLog.info("🚀 Starting Portfolio Performance API Server...");
        PortfolioLog.info("🌐 Port: " + port);
        
        // Create Jetty server
        server = new Server(port);
        
        // Create servlet context with context path in constructor
        ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
        context.setContextPath("/");
        
        // Configure JAX-RS servlet with Jersey configuration
        ServletHolder jerseyServlet = new ServletHolder(new ServletContainer(new name.abuchen.portfolio.ui.api.config.JerseyConfig()));
        jerseyServlet.setInitParameter("jersey.config.server.wadl.disable", "true");
        
        context.addServlet(jerseyServlet, "/*");
        
        // The statistics handler counts in-flight requests, which lets a
        // graceful stop wait for them (see stopGracefully)
        statistics = new StatisticsHandler();
        statistics.setHandler(context);
        server.setHandler(statistics);
        
        // Start server
        server.start();
        
        PortfolioLog.info("✅ Portfolio API Server started successfully!");
        PortfolioLog.info("📋 Available endpoints:");
        PortfolioLog.info("  GET /api/hello - Hello world endpoint");
        PortfolioLog.info("  GET /api/v1/portfolios - List all portfolios");
        PortfolioLog.info("  POST /api/v1/portfolios - Create a portfolio file");
        PortfolioLog.info("  GET /api/v1/portfolios/health - Health check");
        PortfolioLog.info("  GET /api/v1/version - Build info (branch, commit, builtAt)");
        PortfolioLog.info("  GET /api/v1/portfolios/{portfolioId} - Get portfolio by ID");
        PortfolioLog.info("  POST /api/v1/portfolios/{portfolioId}/duplicate - Duplicate a portfolio file");
        PortfolioLog.info("  DELETE /api/v1/portfolios/{portfolioId} - Move a portfolio file to deleted");
        PortfolioLog.info("  GET /api/v1/portfolios/{portfolioId}/widgetData - Get widget data");
        PortfolioLog.info("  GET /api/v1/portfolios/{portfolioId}/securities/{securityUuid}/prices - Get security prices");
        PortfolioLog.info("  POST /api/v1/portfolios/{portfolioId}/securities/{securityUuid}/prices - Add security price");
        PortfolioLog.info("  PUT /api/v1/portfolios/{portfolioId}/securities/{securityUuid}/prices/{date} - Update security price");
        PortfolioLog.info("  DELETE /api/v1/portfolios/{portfolioId}/securities/{securityUuid}/prices/{date} - Delete security price");
        if (name.abuchen.portfolio.ui.api.controller.CrossCheckController.isEnabled())
            PortfolioLog.info("  GET /api/v1/portfolios/{portfolioId}/crosscheck - Cross-check fork paths vs upstream engine (PP_CROSSCHECK on)");
        PortfolioLog.info("");
        PortfolioLog.info("🌐 Server running at: http://localhost:" + port);
    }

    public void stop()
    {
        if (server != null && server.isRunning())
        {
            try
            {
                server.stop();
                PortfolioLog.info("✅ Portfolio API Server stopped");
            }
            catch (Exception e)
            {
                PortfolioLog.error("❌ Error stopping server: " + e.getMessage());
            }
        }
    }

    /**
     * Stops accepting new connections and requests, then waits up to the given
     * time for in-flight requests to finish before the server stops.
     *
     * @param timeoutMillis maximum time to wait for in-flight requests
     */
    public void stopGracefully(long timeoutMillis)
    {
        if (server == null || !server.isRunning())
            return;

        PortfolioLog.info("🛑 HTTP server: no longer accepting requests, " + getActiveRequests()
                        + " request(s) in flight, waiting up to " + timeoutMillis + " ms");

        // Jetty closes the connectors first and then waits for the graceful
        // handlers (the statistics handler) up to the stop timeout
        server.setStopTimeout(Math.max(1L, timeoutMillis));
        try
        {
            server.stop();
            PortfolioLog.info("✅ HTTP server stopped (" + getActiveRequests() + " request(s) still in flight)");
        }
        catch (Exception e)
        {
            PortfolioLog.error("❌ Error stopping server gracefully: " + e.getMessage());
        }
    }

    /**
     * @return number of HTTP requests currently being processed
     */
    public int getActiveRequests()
    {
        return statistics != null ? statistics.getRequestsActive() : 0;
    }

    public boolean isRunning()
    {
        return server != null && server.isRunning();
    }

}
