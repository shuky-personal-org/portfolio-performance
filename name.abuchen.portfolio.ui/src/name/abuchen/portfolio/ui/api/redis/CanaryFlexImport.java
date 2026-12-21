package name.abuchen.portfolio.ui.api.redis;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.util.Set;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.ui.api.service.FlexImportService;
import name.abuchen.portfolio.ui.api.service.PortfolioFileService;
import name.abuchen.portfolio.ui.api.service.SecurityPerformanceSnapshotCacheService;

/** One live broadcast, one cached target. Never use the producer's absolute file_path. */
record CanaryFlexImport(PortfolioFileService files, Path reports)
{
    enum Outcome
    {
        INVALID_EVENT, UNSAFE_OR_MISSING_REPORT, TARGET_UNAVAILABLE, INSTANCE_MISMATCH, INVALID_MAPPING,
        VALIDATION_FAILED, NOTHING_NEW, METADATA_SAVED, SAVED, IMPORT_OR_SAVE_FAILED
    }

    Outcome receive(String message)
    {
        Outcome failure = Outcome.INVALID_EVENT;
        try
        {
            JsonObject event = JsonParser.parseString(message).getAsJsonObject();
            String id = string(event.get("portfolio_id"));
            if (!"flex_import_ready".equals(string(event.get("type"))) || !id.matches("[0-9a-f]{64}"))
                return Outcome.INVALID_EVENT;

            String instance = string(event.get(TwsInstanceEventMatcher.EVENT_PROPERTY));
            String relative = string(event.get("relative_path"));
            // FlexLogic writes <portfolio_id>/flex_report_<portfolio_id>_<query>_<timestamp>.xml.
            if (!relative.matches(id + "/flex_report_" + id + "_[A-Za-z0-9_-]+\\.xml"))
                return Outcome.UNSAFE_OR_MISSING_REPORT;
            failure = Outcome.INVALID_MAPPING;
            JsonObject config = event.get("import_config").getAsJsonObject();
            String portfolio = string(config.get("portfolioUUID"));
            JsonElement secondary = config.get("secondaryPortfolioUUID");
            String other = secondary == null || secondary.isJsonNull() ? null : string(secondary);
            var accounts = accounts(config, "currencyAccountMap");
            var others = accounts(config, "currencySecondaryAccountMap");
            boolean delivery = flag(config, "convertBuySellToDelivery");
            boolean dividends = flag(config, "removeDividends");
            boolean notes = flag(config, "importNotes");

            failure = Outcome.UNSAFE_OR_MISSING_REPORT;
            Path report = Path.of(relative);
            try (SeekableByteChannel input = openReport(report))
            {
                if (event.has("file_size") && input.size() != event.get("file_size").getAsLong())
                    return failure;
                failure = Outcome.IMPORT_OR_SAVE_FAILED;
                Outcome status = files.updateCachedPortfolio(id, Outcome.TARGET_UNAVAILABLE, client -> {
                    if (!TwsInstanceEventMatcher.matches(instance, client))
                        return Outcome.INSTANCE_MISMATCH;
                    if (!hasPortfolio(client, portfolio) || (other != null && !hasPortfolio(client, other))
                                    || accounts.isEmpty() || !valid(client, accounts) || !valid(client, others))
                        return Outcome.INVALID_MAPPING;

                    var result = new FlexImportService().importCanaryReport(client, report.toFile(),
                                    Channels.newInputStream(input), accounts, others,
                                    portfolio, other, delivery, dividends, notes);
                    if (!result.getErrors().isEmpty())
                        return Outcome.VALIDATION_FAILED;
                    if (result.getItemsImported() > 0)
                        return Outcome.SAVED;
                    return result.isSuccess() ? Outcome.METADATA_SAVED : Outcome.NOTHING_NEW;
                }, outcome -> outcome == Outcome.SAVED || outcome == Outcome.METADATA_SAVED);
                if (status == Outcome.SAVED)
                    SecurityPerformanceSnapshotCacheService.getInstance().handlePortfolioUpdate(id);
                return status;
            }
        }
        catch (IOException | RuntimeException e)
        {
            // No exception text: parser, file and service errors can contain account data or paths.
            return failure;
        }
    }

    // Pin the file before waiting for the portfolio lock. The extractor never reopens the path.
    private SeekableByteChannel openReport(Path report) throws IOException
    {
        try (var root = Files.newDirectoryStream(reports))
        {
            if (!(root instanceof SecureDirectoryStream<Path> secure))
                throw new IOException("Secure directory access unavailable");
            try (var folder = secure.newDirectoryStream(report.getParent(), LinkOption.NOFOLLOW_LINKS))
            {
                Path name = report.getFileName();
                var attributes = folder.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.readAttributes().isRegularFile())
                    throw new IOException("Not a regular report");
                return folder.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
            }
        }
    }

    private static boolean hasPortfolio(Client client, String uuid)
    {
        return client.getPortfolios().stream().anyMatch(p -> uuid.equals(p.getUUID()) && !p.isRetired());
    }

    private static boolean valid(Client client, Map<String, String> mapping)
    {
        return mapping.entrySet().stream().allMatch(entry -> client.getAccounts().stream()
                        .anyMatch(a -> !a.isRetired() && entry.getValue().equals(a.getUUID())
                                        && entry.getKey().equals(a.getCurrencyCode())));
    }

    private static Map<String, String> accounts(JsonObject config, String key)
    {
        Map<String, String> result = new HashMap<>();
        config.get(key).getAsJsonObject().entrySet().forEach(e -> result.put(e.getKey(), string(e.getValue())));
        return result;
    }

    private static String string(JsonElement value)
    {
        if (!value.getAsJsonPrimitive().isString() || value.getAsString().isBlank())
            throw new IllegalArgumentException();
        return value.getAsString();
    }

    private static boolean flag(JsonObject config, String key)
    {
        var value = config.getAsJsonPrimitive(key);
        if (!value.isBoolean())
            throw new IllegalArgumentException();
        return value.getAsBoolean();
    }
}
