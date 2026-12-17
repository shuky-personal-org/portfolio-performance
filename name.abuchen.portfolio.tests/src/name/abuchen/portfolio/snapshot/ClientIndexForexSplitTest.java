package name.abuchen.portfolio.snapshot;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.closeTo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;

import org.junit.Test;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ClientFactory;
import name.abuchen.portfolio.money.CurrencyConverterImpl;
import name.abuchen.portfolio.money.ExchangeRateProviderFactory;
import name.abuchen.portfolio.util.Interval;

/**
 * INT-406, G-F10: the accumulated unrealized (and realized) capital gains
 * percentages exclude the currency part, so that they do not add up twice with
 * the accumulated forex percentage. Scenario: scenarios/corner-cases/G-F10.xml
 * (cost 800 EUR, value 1000 EUR, the whole gain is currency).
 */
@SuppressWarnings("nls")
public class ClientIndexForexSplitTest
{
    private static Path root()
    {
        Path p = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 8 && p != null; i++)
        {
            if (Files.exists(p.resolve("scenarios").resolve("corner-cases").resolve("G-F10.xml")))
                return p;
            p = p.getParent();
        }
        throw new IllegalStateException("scenarios/corner-cases/G-F10.xml not found");
    }

    @Test
    public void accumulatedCapitalGainsDoNotContainTheForexPart() throws IOException
    {
        Path file = root().resolve("scenarios").resolve("corner-cases").resolve("G-F10.xml");
        boolean idReferences = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).contains("<client id=");
        Client client;
        try (InputStream in = Files.newInputStream(file))
        {
            client = ClientFactory.load(in, idReferences);
        }

        var converter = new CurrencyConverterImpl(new ExchangeRateProviderFactory(client), client.getBaseCurrency());
        var index = PerformanceIndex.forClient(client, converter,
                        Interval.of(LocalDate.parse("2025-01-01"), LocalDate.parse("2025-01-31")), new ArrayList<>());

        assertThat(index.getFinalAccumulatedForexGainsPercentage(), closeTo(0.25, 0.0005));
        // before: 0.25 (the currency part again), so unrealized + forex was 0.50
        assertThat(index.getFinalAccumulatedUnrealizedCapitalGainsPercentage(), closeTo(0.0, 0.0005));
    }
}
