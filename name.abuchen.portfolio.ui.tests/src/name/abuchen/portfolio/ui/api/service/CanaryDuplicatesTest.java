package name.abuchen.portfolio.ui.api.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import name.abuchen.portfolio.datatransfer.Extractor;
import name.abuchen.portfolio.datatransfer.ImportAction.Status.Code;
import name.abuchen.portfolio.datatransfer.actions.InsertAction;
import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.BuySellEntry;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.ClientFactory;
import name.abuchen.portfolio.model.InvestmentPlan;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.SaveFlag;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;

@SuppressWarnings("nls")
public class CanaryDuplicatesTest
{
    private static final String TX = "Transaction-ID: 91";
    private static final String TRADE = "Trade-ID: 41";
    private static final String BOTH = TRADE + " | " + TX;
    private Client client;
    private int reportNumber;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private void reset()
    {
        client = new Client();
        var security = new Security("Example", "USD");
        security.setTickerSymbol("EX");
        client.addSecurity(security);
        for (String name : List.of("A", "B"))
        {
            var cash = new Account(name);
            cash.setCurrencyCode("USD");
            client.addAccount(cash);
        }
        var portfolio = new Portfolio("Example");
        portfolio.setReferenceAccount(account(0));
        client.addPortfolio(portfolio);
    }

    private Portfolio portfolio()
    {
        return client.getPortfolios().get(0);
    }

    private Account account(int index)
    {
        return client.getAccounts().get(index);
    }

    private void reopen() throws Exception
    {
        var file = folder.newFile(UUID.randomUUID() + ".portfolio");
        ClientFactory.saveAs(client, file, null, EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED));
        client = ClientFactory.load(file, null, new NullProgressMonitor());
    }

    private BuySellEntry fill(String note)
    {
        var entry = new BuySellEntry();
        entry.setType(Type.BUY);
        entry.setSecurity(client.getSecurities().get(0));
        entry.setDate(LocalDateTime.of(2025, 1, 2, 13, 20));
        entry.setCurrencyCode("USD");
        entry.setAmount(10000);
        entry.setShares(Values.Share.factorize(1));
        entry.setNote(note);
        return entry;
    }

    private Code receive(String note, int cash, boolean delivery)
    {
        var entry = fill(note);
        var action = new CanaryDuplicates(client, delivery, portfolio(), List.of(new Extractor.BuySellEntryItem(entry)));
        var code = action.process(entry, account(cash), portfolio()).getCode();
        if (code == Code.OK)
        {
            entry.setNote(null);
            var insert = new InsertAction(client);
            insert.setConvertBuySellToDelivery(delivery);
            insert.process(entry, account(cash), portfolio());
        }
        if (code != Code.ERROR)
            action.applyLearnedKeys();
        return code;
    }

    private void balances(int purchases, int a, int b)
    {
        assertEquals(purchases, portfolio().getTransactions().size());
        assertEquals(Values.Share.factorize(purchases), portfolio().getTransactions().stream().mapToLong(t -> t.getShares()).sum());
        assertEquals(-10000L * a, account(0).getCurrentAmount(LocalDateTime.MAX));
        assertEquals(-10000L * b, account(1).getCurrentAmount(LocalDateTime.MAX));
    }

    private void owns(int index, String key, boolean expected)
    {
        String digest = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
        var booking = portfolio().getTransactions().get(index);
        String source = booking.getSource();
        assertEquals(expected, source != null && source.contains(digest));
        if (booking.getCrossEntry() instanceof BuySellEntry buy)
            assertEquals(source, buy.getAccountTransaction().getSource());
    }

    private void generatedBuy(int day)
    {
        var generated = fill(null);
        var date = LocalDateTime.of(2025, 1, day, 0, 0);
        generated.setDate(date);
        new InsertAction(client).process(generated, account(0), portfolio());
        var plan = new InvestmentPlan("Plan " + day);
        plan.setStart(date.toLocalDate());
        plan.setType(InvestmentPlan.Type.PURCHASE_OR_DELIVERY);
        plan.setPortfolio(portfolio());
        plan.setAccount(account(0));
        plan.setSecurity(client.getSecurities().get(0));
        plan.getTransactions().add(generated.getPortfolioTransaction());
        client.addPlan(plan);
    }

    @Test
    public void reconcilesSameDayExecutionsInBothOrders() throws Exception
    {
        reconcilePair(0);
    }

    @Test
    public void forcedShiftedExecutionTakesPriorityOverSameDay() throws Exception
    {
        reconcilePair(3);
    }

    private void reconcilePair(int shift) throws Exception
    {
        for (boolean laterFirst : List.of(true, false))
        {
            reset();
            generatedBuy(3);
            generatedBuy(6);
            var earlier = fill(TX);
            earlier.setDate(LocalDateTime.of(2025, 1, 3 + shift, 13, 20));
            var later = fill("Transaction-ID: 92");
            later.setDate(LocalDateTime.of(2025, 1, 6 + shift, 13, 20));
            var rows = laterFirst ? List.of(later, earlier) : List.of(earlier, later);
            var items = rows.stream().<Extractor.Item>map(Extractor.BuySellEntryItem::new).toList();
            var action = new CanaryDuplicates(client, false, portfolio(), items);
            for (var row : rows)
                assertEquals(Code.OK, action.process(row, account(0), portfolio()).getCode());
            assertTrue(action.resolvePlans());
            for (var item : items)
                assertTrue(action.reconcile(item));
            reopen();
            balances(2, 2, 0);
            owns(0, TX, true);
            owns(1, "Transaction-ID: 92", true);
        }
    }

    @Test
    public void exactPlanMatchPrecedesToleranceInBothOrders() throws Exception
    {
        for (boolean shiftedFirst : List.of(true, false))
        {
            reset();
            generatedBuy(6);
            var exact = fill(TX);
            exact.setDate(LocalDateTime.of(2025, 1, 6, 0, 0));
            var shifted = fill("Transaction-ID: 92");
            shifted.setDate(LocalDateTime.of(2025, 1, 9, 0, 0));
            var rows = shiftedFirst ? List.of(shifted, exact) : List.of(exact, shifted);
            var items = rows.stream().<Extractor.Item>map(Extractor.BuySellEntryItem::new).toList();
            var action = new CanaryDuplicates(client, false, portfolio(), items);
            for (var row : rows)
                assertEquals(Code.OK, action.process(row, account(0), portfolio()).getCode());
            assertTrue(action.resolvePlans());
            assertTrue(action.reconcile(new Extractor.BuySellEntryItem(exact)));
            assertFalse(action.reconcile(new Extractor.BuySellEntryItem(shifted)));
            assertTrue(action.applyLearnedKeys());
            new InsertAction(client).process(shifted, account(0), portfolio());
            reopen();
            balances(2, 2, 0);
            owns(0, TX, true);
            owns(1, "Transaction-ID: 92", true);
        }
    }

    private FlexImportService.ImportResult importXml(String trades) throws Exception
    {
        return importXml(trades, portfolio(), account(0));
    }

    private FlexImportService.ImportResult importXml(String trades, Portfolio target, Account cash) throws Exception
    {
        return importXml(trades, target, cash, "flex_report_test_20250110_0900%02d.xml".formatted(++reportNumber));
    }

    private FlexImportService.ImportResult importXml(String trades, Portfolio target, Account cash, String name) throws Exception
    {
        var file = new java.io.File(folder.getRoot(), name);
        Files.writeString(file.toPath(), """
                        <FlexQueryResponse queryName="Test" type="AF"><FlexStatements count="1">
                          <FlexStatement accountId="U1" fromDate="20250101" toDate="20250110">
                            <AccountInformation accountId="U1" currency="USD" />
                            <Trades>%s</Trades>
                          </FlexStatement>
                        </FlexStatements></FlexQueryResponse>
                        """.formatted(trades));
        try (var input = Files.newInputStream(file.toPath()))
        {
            return new FlexImportService().importCanaryReport(client, file, input,
                            Map.of("USD", cash.getUUID()), Map.of(), target.getUUID(), null, false, false, false);
        }
    }

    private void importXml(String trades, int expected) throws Exception
    {
        var result = importXml(trades);
        assertTrue(result.getErrors().toString(), result.getErrors().isEmpty());
        assertEquals(expected, result.getItemsImported());
    }

    private static final String DATE_ONLY = """
                        <Trade accountId="U1" currency="USD" assetCategory="STK" symbol="EX" conid="123"
                            description="Example" tradeDate="2025010%d" buySell="BUY" quantity="1"
                            multiplier="1" netCash="-100" ibCommission="0" ibCommissionCurrency="USD" taxes="0"
                            levelOfDetail="EXECUTION" transactionID="%s" />
                        """;

    @Test
    public void exactGeneratedBuyReplacesPlanChargesBeforeLearningId() throws Exception
    {
        reset();
        generatedBuy(6);
        var booking = portfolio().getTransactions().get(0);
        booking.addUnit(new Unit(Unit.Type.TAX, Money.of("USD", 125)));
        reopen();
        String charged = DATE_ONLY.formatted(6, "91").replace("ibCommission=\"0\"", "ibCommission=\"-1\"")
                        .replace("taxes=\"0\"", "taxes=\"-0.25\"");
        importXml(charged, 1);
        reopen();
        importXml(charged, 0);
        balances(1, 1, 0);
        owns(0, TX, true);
        assertCharges();

        String other = DATE_ONLY.formatted(6, "92");
        importXml(other + charged, 1);
        reopen();
        importXml(charged + other, 0);
        balances(2, 2, 0);
        owns(0, TX, true);
        owns(1, "Transaction-ID: 92", true);
        assertCharges();
        assertEquals(0, portfolio().getTransactions().get(1).getUnitSum(Unit.Type.FEE).getAmount());
    }

    @Test
    public void correctedChargesUpdateOnlyGeneratedPurchases() throws Exception
    {
        reset();
        generatedBuy(6);
        String original = DATE_ONLY.formatted(6, "91");
        String corrected = original.replace("ibCommission=\"0\"", "ibCommission=\"-1\"")
                        .replace("taxes=\"0\"", "taxes=\"-0.25\"");
        importXml(original, 0);
        reopen();
        assertFalse(importXml(original + corrected).getErrors().isEmpty());
        importXml(corrected, 1);
        reopen();
        importXml(corrected, 0);
        balances(1, 1, 0);
        assertCharges();

        reset();
        importXml(original, 1);
        reopen();
        importXml(corrected, 0);
        balances(1, 1, 0);
        assertEquals(Money.of("USD", 10000), portfolio().getTransactions().get(0).getGrossValue());
    }

    @Test
    public void oldNotificationCannotUndoChargeCorrection() throws Exception
    {
        reset();
        generatedBuy(6);
        String original = DATE_ONLY.formatted(6, "91");
        String corrected = original.replace("ibCommission=\"0\"", "ibCommission=\"-1\"")
                        .replace("taxes=\"0\"", "taxes=\"-0.25\"");
        String first = "flex_report_test_20250110_080000.xml";
        assertTrue(importXml(original, portfolio(), account(0), first).isSuccess());
        reopen();
        importXml(corrected, 1);
        reopen();
        assertFalse(importXml(original, portfolio(), account(0), first).getErrors().isEmpty());
        assertFalse(importXml(original, portfolio(), account(0), "no_timestamp.xml").getErrors().isEmpty());
        assertFalse(importXml(original, portfolio(), account(0), "other_20250110_090001.xml").getErrors().isEmpty());
        reopen();
        balances(1, 1, 0);
        owns(0, TX, true);
        assertCharges();
        // A genuinely later report can also reduce charges.
        importXml(original, 1);
        reopen();
        assertEquals(Money.of("USD", 10000), portfolio().getTransactions().get(0).getGrossValue());
    }

    private void assertPurchases(long debit, long... fees)
    {
        assertEquals(fees.length, portfolio().getTransactions().size());
        assertEquals(fees.length, account(0).getTransactions().size());
        assertEquals(-debit, account(0).getCurrentAmount(LocalDateTime.MAX));
        for (int i = 0; i < fees.length; i++)
        {
            var purchase = portfolio().getTransactions().get(i);
            assertEquals(Values.Share.factorize(1), purchase.getShares());
            assertEquals(fees[i], purchase.getUnitSum(Unit.Type.FEE).getAmount());
        }
    }

    @Test
    public void anonymousOverlapConfirmsExactExecutionBeforeEstimate() throws Exception
    {
        reset();
        generatedBuy(6);
        var first = DATE_ONLY.formatted(6, "91").replace("buySell=", "tradeTime=\"132000\" buySell=")
                        .replace("ibCommission=\"0\"", "ibCommission=\"-1\"");
        importXml(first, 1);
        generatedBuy(6);
        ((BuySellEntry) portfolio().getTransactions().get(1).getCrossEntry()).setAmount(9950);
        reopen();
        var anonymous = first.replace("transactionID=\"91\"", "transactionID=\"\"");
        for (var report : List.of(anonymous, anonymous, first))
        {
            importXml(report, 0);
            assertPurchases(19950, 100, 0);
            reopen();
            assertPurchases(19950, 100, 0);
            owns(0, TX, true);
            var estimate = portfolio().getTransactions().get(1);
            assertEquals(9950, estimate.getAmount());
            assertEquals(LocalDateTime.of(2025, 1, 6, 0, 0), estimate.getDateTime());
            assertFalse(String.valueOf(estimate.getSource()).contains("#flex-plan"));
        }
        var second = DATE_ONLY.formatted(6, "92").replace("buySell=", "tradeTime=\"145000\" buySell=");
        importXml(first + second, 1);
        reopen();
        importXml(second + first, 0);
        assertPurchases(20000, 100, 0);
        owns(1, "Transaction-ID: 92", true);
    }

    @Test
    public void anonymousConfirmationLeavesIdenticalEstimateOpen() throws Exception
    {
        reset();
        generatedBuy(6);
        var first = DATE_ONLY.formatted(6, "91");
        importXml(first, 0);
        generatedBuy(6);
        reopen();
        importXml(DATE_ONLY.formatted(6, ""), 0);
        reopen();
        assertPurchases(20000, 0, 0);
        owns(0, TX, true);
        assertFalse(String.valueOf(portfolio().getTransactions().get(1).getSource()).contains("#flex-plan"));

        var second = DATE_ONLY.formatted(6, "92").replace("buySell=", "tradeTime=\"145000\" buySell=")
                        .replace("netCash=\"-100\"", "netCash=\"-99.50\"");
        importXml(second, 1);
        assertPurchases(19950, 0, 0);
        reopen();
        importXml(second, 0);
        importXml(first + second, 0);
        assertPurchases(19950, 0, 0);
        owns(0, TX, true);
        owns(1, "Transaction-ID: 92", true);
    }

    @Test
    public void partialAnonymousOverlapDoesNotBlockNewTrade() throws Exception
    {
        reset();
        generatedBuy(6);
        var row = DATE_ONLY.formatted(6, "").replace("ibCommission=\"0\"", "ibCommission=\"-1\"");
        importXml(row, 1);
        importXml(row.repeat(3), 2);
        reopen();
        assertPurchases(30000, 100, 100, 100);
        var overlap = row.repeat(2) + DATE_ONLY.formatted(9, "92");
        importXml(overlap, 1);
        assertPurchases(40000, 100, 100, 100, 0);
        reopen();
        importXml(overlap, 0);
        assertPurchases(40000, 100, 100, 100, 0);
        owns(3, "Transaction-ID: 92", true);
    }

    @Test
    public void identicalAnonymousOccurrencesConsumeCompletedPlanOnce() throws Exception
    {
        reset();
        generatedBuy(6);
        var row = DATE_ONLY.formatted(6, "").replace("ibCommission=\"0\"", "ibCommission=\"-1\"");
        importXml(row, 1);
        reopen();
        importXml(row + row, 1);
        assertPurchases(20000, 100, 100);
        for (var report : List.of(row + row, row, row + row))
        {
            reopen();
            importXml(report, 0);
            assertPurchases(20000, 100, 100);
        }
    }

    @Test
    public void historicalExecutionRequiresOrderedChargeCorrectionEvenWithoutId() throws Exception
    {
        reset();
        generatedBuy(6);
        var purchase = portfolio().getTransactions().get(0);
        ((BuySellEntry) purchase.getCrossEntry()).setNote(TX);
        purchase.addUnit(new Unit(Unit.Type.FEE, Money.of("USD", 100)));
        reopen();
        var identified = DATE_ONLY.formatted(6, "91");
        var anonymous = DATE_ONLY.formatted(6, "");
        for (var report : List.of(identified, anonymous, anonymous, identified + DATE_ONLY.formatted(7, "92")))
        {
            assertFalse(importXml(report).getErrors().isEmpty());
            assertPurchases(10000, 100);
            reopen();
            assertPurchases(10000, 100);
            assertEquals(TX, portfolio().getTransactions().get(0).getNote());
        }
    }

    @Test
    public void anonymousAndIdentifiedRowsCannotShareOnePlanBooking() throws Exception
    {
        var anonymous = DATE_ONLY.formatted(6, "");
        var identified = DATE_ONLY.formatted(6, "91");
        for (var report : List.of(identified + anonymous, anonymous + identified))
        {
            reset();
            generatedBuy(6);
            importXml(anonymous, 0);
            reopen();
            importXml(report, 1);
            balances(2, 2, 0);
            owns(0, TX, true);
            owns(1, TX, false);
            reopen();
            importXml(report, 0);
            importXml(identified, 0);
            importXml(anonymous, 0);
            reopen();
            balances(2, 2, 0);
            owns(0, TX, true);
            owns(1, TX, false);
        }
    }

    @Test
    public void anonymousConfirmationProtectsChargesAcrossReopen() throws Exception
    {
        reset();
        generatedBuy(6);
        var anonymous = DATE_ONLY.formatted(6, "");
        var charged = DATE_ONLY.formatted(6, "91").replace("ibCommission=\"0\"", "ibCommission=\"-1\"")
                        .replace("taxes=\"0\"", "taxes=\"-0.25\"");
        assertTrue(importXml(anonymous, portfolio(), account(0), "first_20250110_080000.xml").isSuccess());
        var confirmation = importXml(anonymous, portfolio(), account(0), "confirmed_20250110_100000.xml");
        assertTrue(confirmation.isSuccess());
        assertEquals(0, confirmation.getItemsImported());
        reopen();
        assertFalse(importXml(charged, portfolio(), account(0), "late_20250110_090000.xml").getErrors().isEmpty());
        balances(1, 1, 0);
        owns(0, TX, false);
        assertEquals(Money.of("USD", 10000), portfolio().getTransactions().get(0).getGrossValue());
        assertEquals(1, importXml(charged, portfolio(), account(0), "new_20250110_110000.xml").getItemsImported());
        reopen();
        balances(1, 1, 0);
        owns(0, TX, true);
        assertCharges();
    }

    @Test
    public void firstIdentifierAlsoCorrectsAnonymousPlanCharges() throws Exception
    {
        reset();
        generatedBuy(6);
        importXml(DATE_ONLY.formatted(6, ""), 0);
        reopen();
        String charged = DATE_ONLY.formatted(6, "91").replace("ibCommission=\"0\"", "ibCommission=\"-1\"")
                        .replace("taxes=\"0\"", "taxes=\"-0.25\"");
        importXml(charged, 1);
        reopen();
        balances(1, 1, 0);
        owns(0, TX, true);
        assertCharges();
        importXml(charged, 0);
    }

    @Test
    public void chargeCorrectionPreservesAnnotationsWhenNotesDisabled() throws Exception
    {
        reset();
        generatedBuy(6);
        String original = DATE_ONLY.formatted(6, "91");
        importXml(original, 0);
        var booking = portfolio().getTransactions().get(0);
        booking.setNote("Purchase annotation");
        var debit = account(0).getTransactions().get(0);
        debit.setNote("Cash annotation");
        importXml(original.replace("ibCommission=\"0\"", "ibCommission=\"-1\""), 1);
        assertEquals("Purchase annotation", booking.getNote());
        assertEquals("Cash annotation", debit.getNote());
        // Binary portfolios serialize a buy/sell pair with one shared note.
        debit.setNote(booking.getNote());
        reopen();
        importXml(original.replace("ibCommission=\"0\"", "ibCommission=\"-2\""), 1);
        reopen();
        assertEquals("Purchase annotation", portfolio().getTransactions().get(0).getNote());
        assertEquals("Purchase annotation", account(0).getTransactions().get(0).getNote());
        assertEquals(Money.of("USD", 200), portfolio().getTransactions().get(0).getUnitSum(Unit.Type.FEE));
    }

    private void assertCharges()
    {
        var booking = portfolio().getTransactions().get(0);
        assertEquals(Money.of("USD", 100), booking.getUnitSum(Unit.Type.FEE));
        assertEquals(Money.of("USD", 25), booking.getUnitSum(Unit.Type.TAX));
        assertEquals(Money.of("USD", 9875), booking.getGrossValue());
    }

    @Test
    public void historicalBuyAfterFundingAccountChange() throws Exception
    {
        historicalRoute(true);
    }

    @Test
    public void historicalBuyAfterPortfolioChange() throws Exception
    {
        historicalRoute(false);
    }

    private void historicalRoute(boolean changeAccount) throws Exception
    {
        reset();
        generatedBuy(6);
        var future = new Portfolio("Future");
        future.setReferenceAccount(account(0));
        client.addPortfolio(future);
        var plan = client.getPlans().get(0);
        if (changeAccount)
            plan.setAccount(account(1));
        else
            plan.setPortfolio(future);
        reopen();
        String xml = DATE_ONLY.formatted(6, "91").replace("buySell=", "tradeTime=\"132000\" buySell=");
        importXml(xml, 1);
        reopen();
        importXml(xml, 0);
        balances(1, 1, 0);
        owns(0, TX, true);
        var booking = portfolio().getTransactions().get(0);
        assertEquals(LocalDateTime.of(2025, 1, 6, 13, 20), booking.getDateTime());
        String other = xml.replace("transactionID=\"91\"", "transactionID=\"92\"");
        importXml(xml + other, 1);
        reopen();
        importXml(other + xml, 0);
        balances(2, 2, 0);
        owns(0, TX, true);
        owns(1, "Transaction-ID: 92", true);
        assertTrue(client.getPortfolios().get(1).getTransactions().isEmpty());
        assertEquals(account(changeAccount ? 1 : 0), client.getPlans().get(0).getAccount());
        assertEquals(client.getPortfolios().get(changeAccount ? 0 : 1), client.getPlans().get(0).getPortfolio());
    }

    @Test
    public void rejectsConflictingHistoricalOwnersBeforeMutation() throws Exception
    {
        reset();
        generatedBuy(6);
        var future = new Portfolio("Future");
        future.setReferenceAccount(account(0));
        client.addPortfolio(future);
        var plan = client.getPlans().get(0);
        plan.setAccount(account(1));
        plan.setPortfolio(future);
        reopen();
        String xml = DATE_ONLY.formatted(6, "91").replace("buySell=", "tradeTime=\"132000\" buySell=");
        assertFalse(importXml(xml, portfolio(), account(1)).getErrors().isEmpty());
        assertFalse(importXml(xml, client.getPortfolios().get(1), account(0)).getErrors().isEmpty());
        reopen();
        balances(1, 1, 0);
        owns(0, TX, false);
        assertTrue(client.getPortfolios().get(1).getTransactions().isEmpty());
    }

    @Test
    public void historicalBuyStillMatchesAfterPlanChangesSecurity() throws Exception
    {
        historicalBuyAfterEdit(DATE_ONLY.formatted(6, "91"), 0);
    }

    @Test
    public void timedBuyStillMatchesAfterPlanChangesSecurity() throws Exception
    {
        historicalBuyAfterEdit(DATE_ONLY.formatted(6, "91").replace("buySell=", "tradeTime=\"132000\" buySell="), 1);
    }

    private void historicalBuyAfterEdit(String xml, int expected) throws Exception
    {
        reset();
        generatedBuy(6);
        var replacement = new Security("Replacement", "USD");
        replacement.setTickerSymbol("NEW");
        client.addSecurity(replacement);
        client.getPlans().get(0).setSecurity(replacement);
        reopen();
        importXml(xml, expected);
        reopen();
        importXml(xml, 0);
        balances(1, 1, 0);
        owns(0, TX, true);
        assertEquals("EX", portfolio().getTransactions().get(0).getSecurity().getTickerSymbol());
        assertEquals("NEW", client.getPlans().get(0).getSecurity().getTickerSymbol());
    }

    private java.io.File mixedPurchases(int planDay) throws Exception
    {
        reset();
        var ordinary = fill(null);
        ordinary.setDate(LocalDateTime.of(2025, 1, 6, 0, 0));
        new InsertAction(client).process(ordinary, account(0), portfolio());
        generatedBuy(planDay);
        var initial = folder.newFile("initial.portfolio");
        ClientFactory.saveAs(client, initial, null, EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED));
        return initial;
    }

    @Test
    public void ordinaryAndGeneratedPurchasesHaveUniqueFullAssignment() throws Exception
    {
        var initial = mixedPurchases(6);
        String a = DATE_ONLY.formatted(6, "91");
        String b = DATE_ONLY.formatted(9, "92");
        for (String rows : List.of(a + b, b + a))
        {
            client = ClientFactory.load(initial, null, new NullProgressMonitor());
            importXml(rows, 1);
            reopen();
            importXml(rows, 0);
            importXml(a, 0);
            importXml(b, 0);
            balances(2, 2, 0);
            var plan = client.getPlans().get(0).getTransactions().get(0);
            int index = portfolio().getTransactions().indexOf(plan);
            owns(index, "Transaction-ID: 92", true);
            owns(index, TX, false);
            owns(1 - index, TX, true);
            owns(1 - index, "Transaction-ID: 92", false);
            assertEquals(LocalDateTime.of(2025, 1, 9, 0, 0), plan.getDateTime());
        }
    }

    @Test
    public void ordinaryAndGeneratedBuyCannotClaimInterchangeableIds() throws Exception
    {
        assertAmbiguousOwnership(6);
    }

    @Test
    public void shiftedPlanAndOrdinaryBuyCannotClaimInterchangeableIds() throws Exception
    {
        assertAmbiguousOwnership(3);
    }

    private void assertAmbiguousOwnership(int planDay) throws Exception
    {
        var initial = mixedPurchases(planDay);
        String a = DATE_ONLY.formatted(6, "91");
        String b = DATE_ONLY.formatted(6, "92");
        for (String rows : List.of(a + b, b + a))
        {
            client = ClientFactory.load(initial, null, new NullProgressMonitor());
            var result = importXml(rows);
            assertFalse(result.getErrors().isEmpty());
            assertEquals(0, result.getItemsImported());
            reopen();
            balances(2, 2, 0);
            for (int i = 0; i < 2; i++)
            {
                owns(i, TX, false);
                owns(i, "Transaction-ID: 92", false);
            }
        }
    }

    @Test
    public void dateOnlyXmlMaximizesPlanCoverageBeforeExactDates() throws Exception
    {
        String sixth = DATE_ONLY.formatted(6, "91");
        String ninth = DATE_ONLY.formatted(9, "92");
        for (String rows : List.of(sixth + ninth, ninth + sixth))
        {
            reset();
            generatedBuy(3);
            generatedBuy(6);
            reopen();
            importXml(rows, 2);
            reopen();
            importXml(rows, 0);
            importXml(ninth, 0);
            importXml(sixth, 0);
            reopen();
            balances(2, 2, 0);
            assertEquals(2, client.getPlans().size());
            for (var plan : client.getPlans())
            {
                var booking = plan.getTransactions().get(0);
                assertEquals(plan.getStart().plusDays(3).atStartOfDay(), booking.getDateTime());
                int index = portfolio().getTransactions().indexOf(booking);
                owns(index, TX, plan.getStart().getDayOfMonth() == 3);
                owns(index, "Transaction-ID: 92", plan.getStart().getDayOfMonth() == 6);
            }
        }
    }

    @Test
    public void rejectsEquallyEligiblePlansWithoutMutation()
    {
        reset();
        generatedBuy(3);
        generatedBuy(3);
        var row = fill(TX);
        row.setDate(LocalDateTime.of(2025, 1, 6, 13, 20));
        var action = new CanaryDuplicates(client, false, portfolio(), List.of(new Extractor.BuySellEntryItem(row)));
        action.process(row, account(0), portfolio());
        assertFalse(action.resolvePlans());
        balances(2, 2, 0);
        owns(0, TX, false);
        owns(1, TX, false);
    }

    @Test
    public void isolatesAccountsAndDeliveries() throws Exception
    {
        for (boolean delivery : List.of(false, true))
        {
            reset();
            assertEquals(Code.OK, receive(null, 0, delivery));
            reopen();
            String original = portfolio().getTransactions().get(0).getSource();
            assertEquals(Code.OK, receive(TX, 1, false));
            reopen();
            assertEquals(Code.WARNING, receive(TX, 1, false));
            assertEquals(Code.ERROR, receive(BOTH, 0, delivery));
            reopen();
            balances(2, delivery ? 0 : 1, 1);
            assertEquals(original, portfolio().getTransactions().get(0).getSource());
            owns(0, TX, false);
            owns(1, TX, true);
            owns(1, TRADE, false);
        }
    }

    @Test
    public void incomparableKeysRequireBridgeInEitherOrder() throws Exception
    {
        for (String first : List.of(TX, TRADE))
        {
            reset();
            String second = first.equals(TX) ? TRADE : TX;
            assertEquals(Code.OK, receive(first, 0, false));
            reopen();
            assertEquals(Code.ERROR, receive(second, 0, false));
            reopen();
            assertEquals(Code.ERROR, receive(second, 0, false));
            balances(1, 1, 0);
            owns(0, second, false);
            assertEquals(Code.WARNING, receive(BOTH, 0, false));
            reopen();
            for (String note : List.of(second, first, BOTH))
                assertEquals(Code.WARNING, receive(note, 0, false));
            balances(1, 1, 0);
            owns(0, TX, true);
            owns(0, TRADE, true);
        }
    }

    @Test
    public void cashPurchaseCannotAbsorbADelivery() throws Exception
    {
        reset();
        assertEquals(Code.OK, receive(null, 0, false));
        reopen();
        assertEquals(Code.OK, receive(TX, 0, true));
        reopen();
        assertEquals(Code.WARNING, receive(TX, 0, true));
        balances(2, 1, 0);
        owns(0, TX, false);
        owns(1, TX, true);
        assertEquals(Type.DELIVERY_INBOUND, portfolio().getTransactions().get(1).getType());
    }

    @Test
    public void incomparableRowsInOneReportFailBeforeInsertion()
    {
        for (String first : List.of(TX, TRADE))
        {
            reset();
            var a = fill(first);
            var b = fill(first.equals(TX) ? TRADE : TX);
            var action = new CanaryDuplicates(client, false, portfolio(),
                            List.of(new Extractor.BuySellEntryItem(a), new Extractor.BuySellEntryItem(b)));
            assertEquals(Code.OK, action.process(a, account(0), portfolio()).getCode());
            assertEquals(Code.ERROR, action.process(b, account(0), portfolio()).getCode());
            assertFalse(action.applyLearnedKeys());
            balances(0, 0, 0);
        }
    }

    @Test
    public void bridgeDistinguishesAnotherIdenticalFillInEitherOrder() throws Exception
    {
        String other = "Trade-ID: 42";
        for (boolean bridgeFirst : List.of(true, false))
        {
            reset();
            assertEquals(Code.OK, receive(TX, 0, false));
            reopen();
            var bridge = fill(BOTH);
            var distinct = fill(other);
            var rows = bridgeFirst ? List.of(bridge, distinct) : List.of(distinct, bridge);
            var action = new CanaryDuplicates(client, false, portfolio(),
                            rows.stream().<Extractor.Item>map(Extractor.BuySellEntryItem::new).toList());
            for (var row : rows)
                assertEquals(row == bridge ? Code.WARNING : Code.OK, action.process(row, account(0), portfolio()).getCode());
            distinct.setNote(null);
            new InsertAction(client).process(distinct, account(0), portfolio());
            assertTrue(action.applyLearnedKeys());
            reopen();
            assertEquals(Code.WARNING, receive(TRADE, 0, false));
            assertEquals(Code.WARNING, receive(other, 0, false));
            balances(2, 2, 0);
            owns(0, TX, true);
            owns(0, TRADE, true);
            owns(0, other, false);
            owns(1, TX, false);
            owns(1, TRADE, false);
            owns(1, other, true);
        }
    }

    @Test
    public void bridgeCannotClaimTwoExistingPurchases() throws Exception
    {
        reset();
        for (String note : List.of(TX, TRADE))
            new InsertAction(client).process(fill(note), account(0), portfolio());
        reopen();
        var entry = fill(BOTH);
        var action = new CanaryDuplicates(client, false, portfolio(), List.of(new Extractor.BuySellEntryItem(entry)));
        assertEquals(Code.ERROR, action.process(entry, account(0), portfolio()).getCode());
        assertFalse(action.applyLearnedKeys());
        reopen();
        balances(2, 2, 0);
        owns(0, TRADE, false);
        owns(1, TX, false);
        assertTrue(portfolio().getTransactions().stream().allMatch(t -> t.getSource() == null));
    }

    @Test
    public void distinctIdsInSameColumnPreserveIdenticalPurchases() throws Exception
    {
        reset();
        String other = "Transaction-ID: 92";
        assertEquals(Code.OK, receive(TX, 0, false));
        assertEquals(Code.OK, receive(other, 0, false));
        reopen();
        assertEquals(Code.WARNING, receive(other, 0, false));
        assertEquals(Code.WARNING, receive(TX, 0, false));
        balances(2, 2, 0);
        owns(0, TX, true);
        owns(0, other, false);
        owns(1, TX, false);
        owns(1, other, true);
    }
}
