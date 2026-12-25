package name.abuchen.portfolio.ui.api.redis;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonObject;

import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.ClientProperties;
import name.abuchen.portfolio.model.InvestmentPlan;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.money.Values;
import redis.clients.jedis.JedisPubSub;
import name.abuchen.portfolio.ui.api.BackgroundJobs;
import name.abuchen.portfolio.ui.api.redis.CanaryFlexImport.Outcome;
import name.abuchen.portfolio.ui.api.service.FlexImportService;
import name.abuchen.portfolio.ui.api.service.PortfolioFileService;

@SuppressWarnings("nls")
public class CanaryFlexImportTest
{
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final String TRADE = """
                    <Trade accountId="U1" currency="USD" assetCategory="STK" symbol="TEST" conid="123"
                        description="Test" tradeDate="20250102" tradeTime="132000" buySell="BUY" quantity="1"
                        multiplier="1" netCash="-100" ibCommission="0" ibCommissionCurrency="USD" taxes="0"
                        levelOfDetail="EXECUTION" transactionID="%s" />
                    """;
    private volatile CountDownLatch waiting;
    private PortfolioFileService files;
    private Path reports;
    private Path target;
    private String id;
    private CanaryFlexImport handler;
    private final JsonObject event = new JsonObject();
    private final JsonObject config = new JsonObject();
    private final JsonObject accounts = new JsonObject();

    @Before
    public void prepare() throws Exception
    {
        files = new PortfolioFileService(folder.newFolder("canary").getPath())
        {
            @Override
            public <T> T withFileLock(Path path, FileOperation<T> operation) throws IOException
            {
                var signal = waiting;
                if (signal != null)
                    signal.countDown();
                return super.withFileLock(path, operation);
            }
        };
        id = files.createPortfolioFile("Example").getId();
        target = files.getPortfolioDirectory().resolve("Example.portfolio");
        var client = files.getPortfolio(id);
        new ClientProperties(client).setTwsInstanceId("second");
        var cash = new Account("Cash");
        cash.setCurrencyCode("USD");
        client.addAccount(cash);
        var portfolio = new Portfolio("Example");
        portfolio.setReferenceAccount(cash);
        client.addPortfolio(portfolio);
        files.saveFile(id);

        accounts.addProperty("USD", cash.getUUID());
        config.add("currencyAccountMap", accounts);
        config.add("currencySecondaryAccountMap", new JsonObject());
        config.addProperty("portfolioUUID", portfolio.getUUID());
        config.addProperty("secondaryPortfolioUUID", (String) null);
        config.addProperty("convertBuySellToDelivery", false);
        config.addProperty("removeDividends", false);
        config.addProperty("importNotes", false);
        event.addProperty("type", "flex_import_ready");
        event.addProperty("portfolio_id", id);
        event.addProperty("tws_instance_id", "second");
        event.add("import_config", config);
        reports = folder.newFolder("shared", id).toPath().getParent();
        report(1, TRADE.formatted("101") + TRADE.formatted("102"));
        handler = new CanaryFlexImport(files, reports);
    }

    private static final String STATEMENT = """
                    <FlexStatement accountId="%1$s" fromDate="20250102" toDate="20250102">
                    <AccountInformation accountId="%1$s" currency="USD" />
                    <Trades>%2$s</Trades></FlexStatement>
                    """;

    private Path report(int query, String trades) throws Exception
    {
        return statements(query, STATEMENT.formatted("U1", trades));
    }

    private Path statements(int query, String statements) throws Exception
    {
        String relative = id + "/flex_report_" + id + "_" + query + "_20250103_090000.xml";
        Path xml = Files.writeString(reports.resolve(relative), """
                        <FlexQueryResponse queryName="Test" type="AF"><FlexStatements>
                        %s</FlexStatements></FlexQueryResponse>
                        """.formatted(statements));
        event.addProperty("relative_path", relative);
        event.addProperty("file_path", "/producer/" + relative);
        event.addProperty("file_size", Files.size(xml));
        return xml;
    }

    private void count(int expected)
    {
        var client = files.getPortfolio(id);
        assertEquals(expected, client.getPortfolios().get(0).getTransactions().size());
        assertEquals(expected, client.getAccounts().get(0).getTransactions().size());
    }

    @Test
    public void importsCryptoFromSubAccountStatement() throws Exception
    {
        String crypto = """
                        <Trade accountId="U1-Z" currency="USD" assetCategory="CRYPTO" symbol="BTC.USD" conid="829325320"
                            description="Bitcoin" tradeDate="20250102" dateTime="20250102;030108" buySell="BUY"
                            quantity="0.42225272" multiplier="1" tradePrice="47365.68" netCash="-20036.29"
                            ibCommission="-36" ibCommissionCurrency="USD" taxes="0" levelOfDetail="EXECUTION"
                            tradeID="2694068" transactionID="40875393" />
                        """;
        statements(2, STATEMENT.formatted("U1", TRADE.formatted("201")) + STATEMENT.formatted("U1-Z", crypto));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        count(2);
        var bitcoin = files.getPortfolio(id).getSecurities().stream()
                        .filter(s -> "BTC-USD".equals(s.getTickerSymbol())).findFirst().orElseThrow();
        var purchase = files.getPortfolio(id).getPortfolios().get(0).getTransactions().stream()
                        .filter(t -> t.getSecurity() == bitcoin).findFirst().orElseThrow();
        assertEquals(42225272L, purchase.getShares());
        assertEquals(2003629L, purchase.getAmount());

        // statements of different accounts are still rejected
        statements(3, STATEMENT.formatted("U1", TRADE.formatted("301")) + STATEMENT.formatted("U2", TRADE.formatted("302")));
        assertEquals(Outcome.VALIDATION_FAILED, handler.receive(event.toString()));
        count(2);
    }

    @Test
    public void onlyExplicitPassiveServerOptIn()
    {
        for (String passive : new String[] { "on", "off" })
            for (String optIn : new String[] { "", "false", "true" })
                for (String redis : new String[] { "", "false", "true" })
                {
                    var env = Map.of("PP_BACKGROUND_JOBS", passive, "PP_CANARY_FLEX_IMPORT", optIn,
                                    "FLEX_IMPORT_VIA_REDIS", redis);
                    assertEquals(passive.equals("off") && optIn.equals("true") && redis.equals("true"),
                                    BackgroundJobs.canaryFlexEnabled(env::get));
                    assertEquals(passive.equals("on"), BackgroundJobs.isEnabled(env::get));
                    var scenario = new HashMap<>(env);
                    scenario.put("PP_SCENARIOS_COMMIT", "unknown");
                    assertFalse(BackgroundJobs.canaryFlexEnabled(scenario::get));
                }
        assertFalse(BackgroundJobs.canaryFlexEnabled(key -> null));
    }

    @Test
    public void subscriberStartsWithoutReadingHistory() throws Exception
    {
        var subscribed = new CompletableFuture<JedisPubSub>();
        var redis = new RedisConnectionConfig(true, "localhost", 6379, 0, Optional.empty(), Optional.empty(), 100, 10);
        var listener = new RedisFlexImportListener(files, redis, handler)
        {
            @Override
            void subscribe(JedisPubSub subscriber, String channel)
            {
                if ("flex:import_ready".equals(channel))
                    subscribed.complete(subscriber);
                try
                {
                    new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                }
                catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                }
            }
        };
        listener.start();
        try
        {
            var subscriber = subscribed.get(5, TimeUnit.SECONDS);
            count(0);
            report(2, TRADE.formatted("201"));
            subscriber.onMessage("flex:import_ready", event.toString());
            count(1);
        }
        finally
        {
            listener.stop();
        }
    }

    @Test
    public void reservesExactMatchesBeforeAnonymousFills() throws Exception
    {
        report(2, TRADE.formatted("") + TRADE.formatted("A"));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        byte[] initial = Files.readAllBytes(target);
        for (String first : new String[] { "A", "" })
        {
            for (String trades : new String[] { TRADE.formatted(first) + TRADE.formatted("B"),
                            TRADE.formatted("B") + TRADE.formatted(first) })
            {
                Files.write(target, initial);
                files.openFile("Example.portfolio", null);
                report(3, trades);
                assertEquals(Outcome.METADATA_SAVED, handler.receive(event.toString()));
                files.openFile("Example.portfolio", null);
                assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
                count(2);
            }
        }
    }

    @Test
    public void learnedKeysSurviveReopenWithOrWithoutNotes() throws Exception
    {
        byte[] initial = Files.readAllBytes(target);
        for (boolean notes : new boolean[] { true, false })
        {
            Files.write(target, initial);
            files.openFile("Example.portfolio", null);
            config.addProperty("importNotes", notes);
            report(2, TRADE.formatted(""));
            assertEquals(Outcome.SAVED, handler.receive(event.toString()));
            report(3, TRADE.formatted("91"));
            assertEquals(Outcome.METADATA_SAVED, handler.receive(event.toString()));
            files.openFile("Example.portfolio", null);
            report(4, TRADE.formatted("92"));
            assertEquals(Outcome.SAVED, handler.receive(event.toString()));
            count(2);
            report(5, TRADE.formatted("91").replace("transactionID", "tradeID=\"41\" transactionID"));
            assertEquals(Outcome.METADATA_SAVED, handler.receive(event.toString()));
            files.openFile("Example.portfolio", null);
            report(6, TRADE.formatted("41").replace("transactionID", "tradeID"));
            assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
            count(2);
        }
    }

    @Test
    public void sameReportLinksExistingExecutionAndAddsDistinctFill() throws Exception
    {
        report(2, TRADE.formatted("91"));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        byte[] initial = Files.readAllBytes(target);
        String bridge = TRADE.formatted("91").replace("transactionID", "tradeID=\"41\" transactionID");
        String other = TRADE.formatted("42").replace("transactionID", "tradeID");
        for (String rows : new String[] { bridge + other, other + bridge })
        {
            Files.write(target, initial);
            files.openFile("Example.portfolio", null);
            report(3, rows);
            assertEquals(Outcome.SAVED, handler.receive(event.toString()));
            files.openFile("Example.portfolio", null);
            assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
            count(2);
            assertEquals(-20000L, files.getPortfolio(id).getAccounts().get(0).getCurrentAmount(java.time.LocalDateTime.MAX));
        }
    }

    @Test
    public void preservesBothExecutionKeysWithoutNotes() throws Exception
    {
        report(2, TRADE.formatted("91").replace("transactionID", "tradeID=\"41\" transactionID"));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        files.openFile("Example.portfolio", null);
        report(3, TRADE.formatted("41").replace("transactionID", "tradeID"));
        assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
        report(4, TRADE.formatted("91") + TRADE.formatted("92"));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        count(2);
    }

    @Test
    public void exactAndShiftedDateOnlyExecutionsInEitherXmlOrder() throws Exception
    {
        String dateOnly = TRADE.replace(" tradeTime=\"132000\"", "");
        String sixth = dateOnly.replace("20250102", "20250106");
        String exact = sixth.formatted("501");
        String shifted = dateOnly.replace("20250102", "20250109").formatted("502");
        byte[] initial = generatedPlans(sixth.formatted(""));
        for (String rows : new String[] { shifted + exact, exact + shifted })
        {
            Files.write(target, initial);
            files.openFile("Example.portfolio", null);
            report(3, rows);
            assertEquals(Outcome.SAVED, handler.receive(event.toString()));
            files.openFile("Example.portfolio", null);
            assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
            count(2);
            var saved = files.getPortfolio(id);
            assertEquals(-20000L, saved.getAccounts().get(0).getCurrentAmount(LocalDateTime.MAX));
            assertEquals(Values.Share.factorize(2), saved.getPortfolios().get(0).getTransactions().stream()
                            .mapToLong(t -> t.getShares()).sum());
            var booking = saved.getPlans().get(0).getTransactions().get(0);
            assertEquals(LocalDate.of(2025, 1, 6).atStartOfDay(), booking.getDateTime());
            String key = UUID.nameUUIDFromBytes("Transaction-ID: 501".getBytes(StandardCharsets.UTF_8)).toString();
            assertTrue(booking.getSource().contains(key));
        }
    }

    @Test
    public void fridayAndMondayPlansReconcileInEitherXmlOrder() throws Exception
    {
        reconcileTwoPlans(0);
    }

    @Test
    public void januarySixthAndNinthExecutionsReconcileInEitherXmlOrder() throws Exception
    {
        reconcileTwoPlans(3);
    }

    private byte[] generatedPlans(String trades) throws Exception
    {
        report(2, trades);
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        var client = files.getPortfolio(id);
        var portfolio = client.getPortfolios().get(0);
        for (var booking : portfolio.getTransactions())
        {
            var day = booking.getDateTime().toLocalDate();
            ((BuySellEntry) booking.getCrossEntry()).setDate(day.atStartOfDay());
            var plan = new InvestmentPlan("Plan " + day);
            plan.setType(InvestmentPlan.Type.PURCHASE_OR_DELIVERY);
            plan.setStart(day);
            plan.setPortfolio(portfolio);
            plan.setAccount(client.getAccounts().get(0));
            plan.setSecurity(booking.getSecurity());
            plan.getTransactions().add(booking);
            client.addPlan(plan);
        }
        files.saveFile(id);
        return Files.readAllBytes(target);
    }

    private void reconcileTwoPlans(int shift) throws Exception
    {
        String earlier = TRADE.formatted("501").replace("20250102", "2025010" + (3 + shift));
        String later = TRADE.formatted("502").replace("20250102", "2025010" + (6 + shift));
        byte[] initial = generatedPlans(TRADE.formatted("").replace("20250102", "20250103")
                        + TRADE.formatted("").replace("20250102", "20250106"));
        for (String rows : new String[] { later + earlier, earlier + later })
        {
            Files.write(target, initial);
            files.openFile("Example.portfolio", null);
            report(3, rows);
            assertEquals(Outcome.SAVED, handler.receive(event.toString()));
            files.openFile("Example.portfolio", null);
            assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
            count(2);
            var saved = files.getPortfolio(id);
            assertEquals(-20000L, saved.getAccounts().get(0).getCurrentAmount(LocalDateTime.MAX));
            assertEquals(2, saved.getPlans().size());
            for (var plan : saved.getPlans())
            {
                var booking = plan.getTransactions().get(0);
                assertEquals(plan.getStart().plusDays(shift).atTime(13, 20), booking.getDateTime());
                assertEquals(Values.Share.factorize(1), booking.getShares());
                String key = "Transaction-ID: " + (plan.getStart().getDayOfMonth() == 3 ? "501" : "502");
                assertTrue(booking.getSource().contains(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString()));
            }
        }
    }

    @Test
    public void reconcilesFridayPlanWithMondayExecution() throws Exception
    {
        reconcilePlan(false, "501");
    }

    @Test
    public void anonymousPlanExecutionIsNotReusedForTuesday() throws Exception
    {
        reconcilePlan(false, "");
        report(4, TRADE.formatted("").replace("20250102", "20250107"));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        files.openFile("Example.portfolio", null);
        count(2);
    }

    @Test
    public void accountlessPlanReconcilesAsDelivery() throws Exception
    {
        reconcilePlan(true, "502");
    }

    private void reconcilePlan(boolean delivery, String execution) throws Exception
    {
        config.addProperty("convertBuySellToDelivery", delivery);
        report(2, TRADE.formatted("").replace("20250102", "20250103"));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        var client = files.getPortfolio(id);
        var portfolio = client.getPortfolios().get(0);
        var booking = portfolio.getTransactions().get(0);
        var plan = new InvestmentPlan("Monthly");
        plan.setType(InvestmentPlan.Type.PURCHASE_OR_DELIVERY);
        plan.setStart(LocalDate.of(2025, 1, 3));
        plan.setPortfolio(portfolio);
        if (!delivery)
            plan.setAccount(client.getAccounts().get(0));
        plan.setSecurity(booking.getSecurity());
        plan.getTransactions().add(booking);
        client.addPlan(plan);
        report(3, TRADE.formatted(execution).replace("20250102", "20250106").replace("quantity=\"1\"", "quantity=\"1.1\""));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        assertEquals(LocalDate.of(2025, 1, 6), booking.getDateTime().toLocalDate());
        files.openFile("Example.portfolio", null);
        assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
        assertEquals(1, files.getPortfolio(id).getPortfolios().get(0).getTransactions().size());
        assertEquals(delivery ? 0 : 1, files.getPortfolio(id).getAccounts().get(0).getTransactions().size());
    }

    @Test
    public void manualAndLiveImportSerializeBeforeDuplicateCheck() throws Exception
    {
        var xml = report(2, TRADE.formatted("601"));
        try (var pool = Executors.newSingleThreadExecutor())
        {
            var live = new CompletableFuture<Outcome>();
            var manual = files.importManualFlex(id, client -> {
                waiting = new CountDownLatch(1);
                pool.submit(() -> live.complete(handler.receive(event.toString())));
                try
                {
                    awaitLockAttempt();
                }
                catch (IOException e)
                {
                    throw new AssertionError(e);
                }
                assertFalse(live.isDone());
                return new FlexImportService().importFlexReport(client, xml.toFile(),
                                Map.of("USD", accounts.get("USD").getAsString()), Map.of(),
                                config.get("portfolioUUID").getAsString(), null, false, false, true);
            });
            assertTrue(manual.isSuccess());
            assertEquals(Outcome.NOTHING_NEW, live.get(10, TimeUnit.SECONDS));
            files.openFile("Example.portfolio", null);
            count(1);
        }
    }

    @Test
    public void replacementDuringLockWaitCannotRedirectRead() throws Exception
    {
        Path report = reports.resolve(event.get("relative_path").getAsString());
        Path replacement = Files.writeString(folder.getRoot().toPath().resolve("replacement.xml"),
                        Files.readString(report).replace("-100", "-900"));
        try (var pool = Executors.newSingleThreadExecutor())
        {
            var result = files.withFileLock(target, () -> {
                waiting = new CountDownLatch(1);
                var pending = pool.submit(() -> handler.receive(event.toString()));
                awaitLockAttempt();
                Files.delete(report);
                Files.createSymbolicLink(report, replacement);
                return pending;
            });
            assertEquals(Outcome.SAVED, result.get(10, TimeUnit.SECONDS));
            count(2);
            assertEquals(10000L, files.getPortfolio(id).getAccounts().get(0).getTransactions().get(0).getAmount());
        }
    }

    private void awaitLockAttempt() throws IOException
    {
        try
        {
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    @Test
    public void waitingSaveCannotOverwriteNewClient() throws Exception
    {
        try (var pool = Executors.newSingleThreadExecutor())
        {
            var stale = files.withFileLock(target, () -> {
                waiting = new CountDownLatch(1);
                var pending = pool.submit(() -> {
                    try
                    {
                        files.saveFile(id);
                        return false;
                    }
                    catch (IOException expected)
                    {
                        return true;
                    }
                });
                awaitLockAttempt();
                files.openFile("Example.portfolio", null);
                assertEquals(Outcome.SAVED, handler.receive(event.toString()));
                return pending;
            });
            assertTrue(stale.get(10, TimeUnit.SECONDS));
            files.openFile("Example.portfolio", null);
            count(2);
        }
    }

    @Test
    public void concurrentReopenReadsCommittedImport() throws Exception
    {
        try (var pool = Executors.newSingleThreadExecutor())
        {
            var reload = files.withFileLock(target, () -> {
                waiting = new CountDownLatch(1);
                var pending = pool.submit(() -> files.openFile("Example.portfolio", null));
                awaitLockAttempt();
                assertEquals(Outcome.SAVED, handler.receive(event.toString()));
                return pending;
            });
            reload.get(10, TimeUnit.SECONDS);
            count(2);
            files.saveFile(id);
            files.openFile("Example.portfolio", null);
            count(2);
        }
    }

    @Test
    public void liveOnlyIndependentFilesAndOverlappingExecutionsSurviveReopen() throws Exception
    {
        Path stable = Files.copy(target, folder.newFolder("stable").toPath().resolve(target.getFileName()));
        byte[] original = Files.readAllBytes(stable);
        // The old report exists at startup but its fills must not appear.
        count(0);
        Path xml = report(2, TRADE.formatted("201") + TRADE.formatted("202"));
        byte[] shared = Files.readAllBytes(xml);
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        count(2);
        assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
        assertArrayEquals(shared, Files.readAllBytes(xml));
        files.clearCache();
        files.openFile("Example.portfolio", null);
        assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
        count(2);
        report(3, TRADE.formatted("202") + TRADE.formatted("203"));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        files.openFile("Example.portfolio", null);
        assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
        count(3);
        assertArrayEquals(original, Files.readAllBytes(stable));
    }

    @Test
    public void normalAndPassiveConsumersUseOneReportWithSeparateFiles() throws Exception
    {
        Path stable = folder.newFolder("stable").toPath();
        Path copy = Files.copy(target, stable.resolve(target.getFileName()));
        var normal = new PortfolioFileService(stable.toString());
        normal.openFile("Example.portfolio", null);
        var xml = reports.resolve(event.get("relative_path").getAsString());
        var result = new FlexImportService().importFlexReport(normal.getPortfolio(id), xml.toFile(),
                        Map.of("USD", accounts.get("USD").getAsString()), Map.of(),
                        config.get("portfolioUUID").getAsString(), null, false, false, true);
        assertTrue(result.isSuccess());
        normal.saveFile(id);
        byte[] saved = Files.readAllBytes(copy);
        count(0);
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        count(2);
        assertArrayEquals(saved, Files.readAllBytes(copy));
    }

    @Test
    public void partialMappingDoesNotEvenInsertSecurity() throws Exception
    {
        var cash = new Account("Euro");
        cash.setCurrencyCode("EUR");
        files.getPortfolio(id).addAccount(cash);
        accounts.remove("USD");
        accounts.addProperty("EUR", cash.getUUID());
        assertEquals(Outcome.VALIDATION_FAILED, handler.receive(event.toString()));
        assertTrue(files.getPortfolio(id).getSecurities().isEmpty());
        count(0);
    }

    @Test
    public void withoutIdsConsumesIdenticalFillsOneForOne() throws Exception
    {
        config.addProperty("importNotes", true);
        report(2, TRADE.formatted("").repeat(2));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        files.openFile("Example.portfolio", null);
        report(3, TRADE.formatted("").repeat(3));
        assertEquals(Outcome.SAVED, handler.receive(event.toString()));
        assertEquals(Outcome.NOTHING_NEW, handler.receive(event.toString()));
        count(3);
    }

    @Test
    public void rejectsWrongInstanceAndMappingsBeforeMutation()
    {
        event.addProperty("tws_instance_id", "default");
        assertEquals(Outcome.INSTANCE_MISMATCH, handler.receive(event.toString()));
        event.addProperty("tws_instance_id", "second");
        config.addProperty("secondaryPortfolioUUID", "unknown");
        assertEquals(Outcome.INVALID_MAPPING, handler.receive(event.toString()));
        config.remove("secondaryPortfolioUUID");
        config.getAsJsonObject("currencySecondaryAccountMap").addProperty("USD", "unknown");
        assertEquals(Outcome.INVALID_MAPPING, handler.receive(event.toString()));
        config.add("currencySecondaryAccountMap", new JsonObject());
        accounts.add("EUR", accounts.remove("USD"));
        assertEquals(Outcome.INVALID_MAPPING, handler.receive(event.toString()));
        accounts.remove("EUR");
        assertEquals(Outcome.INVALID_MAPPING, handler.receive(event.toString()));
        accounts.addProperty("USD", "unknown");
        assertEquals(Outcome.INVALID_MAPPING, handler.receive(event.toString()));
        count(0);
    }

    @Test
    public void rejectsUnavailableTargetsAndUnsafePaths() throws Exception
    {
        String valid = event.toString();
        for (String path : new String[] { "../report.xml", "/tmp/report.xml", "other/report.xml" })
        {
            event.addProperty("relative_path", path);
            assertEquals(Outcome.UNSAFE_OR_MISSING_REPORT, handler.receive(event.toString()));
        }
        Path link = report(4, TRADE.formatted("401"));
        Path outside = Files.move(link, folder.getRoot().toPath().resolve("outside.xml"));
        Files.createSymbolicLink(link, outside);
        assertEquals(Outcome.UNSAFE_OR_MISSING_REPORT, handler.receive(event.toString()));
        files.clearCache();
        assertEquals(Outcome.TARGET_UNAVAILABLE, handler.receive(valid));
        assertTrue(files.getCachedPortfolioIds().isEmpty());
        files.openFile("Example.portfolio", null);
        Files.delete(target);
        assertEquals(Outcome.TARGET_UNAVAILABLE, handler.receive(valid));
        count(0);
    }
}
