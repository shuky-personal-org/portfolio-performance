package name.abuchen.portfolio.datatransfer.ibflex;

import static name.abuchen.portfolio.datatransfer.ExtractorTestUtilities.countAccountTransactions;
import static name.abuchen.portfolio.datatransfer.ExtractorTestUtilities.countBuySell;
import static name.abuchen.portfolio.datatransfer.ExtractorTestUtilities.countSecurities;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.collection.IsEmptyCollection.empty;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;

import org.junit.Test;

import name.abuchen.portfolio.datatransfer.Extractor;
import name.abuchen.portfolio.datatransfer.Extractor.Item;
import name.abuchen.portfolio.datatransfer.Extractor.TransactionItem;
import name.abuchen.portfolio.datatransfer.actions.AssertImportActions;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Transaction.Unit;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;

/**
 * Fork-only tests: IB Flex {@code <Transfer>} rows imported as deliveries and
 * cash transfers (upstream does not import Transfer rows). Kept in a separate
 * class so that upstream changes to {@link IBFlexStatementExtractorTest} can be
 * cherry-picked without conflicts.
 */
@SuppressWarnings("nls")
public class IBFlexStatementExtractorTransferTest
{
    private Extractor.InputFile createTempFile(InputStream input) throws IOException
    {
        File tempFile = Files.createTempFile("IBFlexStatementExtractorTransferTest", null).toFile();
        tempFile.deleteOnExit();
        try (FileOutputStream fos = new FileOutputStream(tempFile))
        {
            input.transferTo(fos);
        }
        return new Extractor.InputFile(tempFile);
    }
    @Test
    public void testIBFlexStatementFileTransfer01() throws IOException
    {
        var extractor = new IBFlexStatementExtractor(new Client());

        var activityStatement = getClass().getResourceAsStream("testIBFlexStatementFileTransfer01.xml");
        var tempFile = createTempFile(activityStatement);

        var errors = new ArrayList<Exception>();

        var results = extractor.extract(Collections.singletonList(tempFile), errors);

        assertThat(errors, empty());
        assertThat(countSecurities(results), is(1L));
        assertThat(countBuySell(results), is(0L));
        assertThat(countAccountTransactions(results), is(2L));
        assertThat(results.size(), is(3));
        new AssertImportActions().check(results, "USD");

        var portfolioTransfer = (PortfolioTransaction) results.stream().filter(TransactionItem.class::isInstance)
                        .map(Item::getSubject).filter(PortfolioTransaction.class::isInstance).findFirst()
                        .orElseThrow(IllegalArgumentException::new);

        assertThat(portfolioTransfer.getType(), is(PortfolioTransaction.Type.DELIVERY_INBOUND));
        assertThat(portfolioTransfer.getDateTime(), is(LocalDateTime.parse("2026-05-26T00:00")));
        assertThat(portfolioTransfer.getShares(), is(Values.Share.factorize(1)));
        assertThat(portfolioTransfer.getSecurity().getIsin(), is("IE00B3F81409"));
        assertThat(portfolioTransfer.getSecurity().getWkn(), is("297484323"));
        assertThat(portfolioTransfer.getMonetaryAmount(),
                        is(Money.of(CurrencyUnit.USD, Values.Amount.factorize(4.39))));
        assertThat(portfolioTransfer.getNote(),
                        is("INTERNAL transfer from U25885452 to U19253415 | Transaction-ID: 6007296419"));

        var accountTransfer = (AccountTransaction) results.stream().filter(TransactionItem.class::isInstance)
                        .map(Item::getSubject).filter(AccountTransaction.class::isInstance).findFirst()
                        .orElseThrow(IllegalArgumentException::new);

        assertThat(accountTransfer.getType(), is(AccountTransaction.Type.DEPOSIT));
        assertThat(accountTransfer.getDateTime(), is(LocalDateTime.parse("2026-05-26T00:00")));
        assertThat(accountTransfer.getMonetaryAmount(),
                        is(Money.of(CurrencyUnit.USD, Values.Amount.factorize(20000))));
        assertThat(accountTransfer.getNote(),
                        is("INTERNAL transfer from U25885452 to U19253415 | Transaction-ID: 6007296194"));
    }

    @Test
    public void testIBFlexStatementFileTransfer02() throws IOException
    {
        var extractor = new IBFlexStatementExtractor(new Client());

        var activityStatement = getClass().getResourceAsStream("testIBFlexStatementFileTransfer02.xml");
        var tempFile = createTempFile(activityStatement);

        var errors = new ArrayList<Exception>();

        var results = extractor.extract(Collections.singletonList(tempFile), errors);

        assertThat(errors, empty());
        assertThat(countSecurities(results), is(1L));
        assertThat(countBuySell(results), is(0L));
        assertThat(countAccountTransactions(results), is(1L));
        assertThat(results.size(), is(2));
        new AssertImportActions().check(results, "USD");

        var portfolioTransfer = (PortfolioTransaction) results.stream().filter(TransactionItem.class::isInstance)
                        .findFirst().orElseThrow(IllegalArgumentException::new).getSubject();

        assertThat(portfolioTransfer.getType(), is(PortfolioTransaction.Type.DELIVERY_OUTBOUND));
        assertThat(portfolioTransfer.getDateTime(), is(LocalDateTime.parse("2026-05-26T00:00")));
        assertThat(portfolioTransfer.getShares(), is(Values.Share.factorize(2)));
        assertThat(portfolioTransfer.getSecurity().getIsin(), is("IE00B3F81409"));
        assertThat(portfolioTransfer.getMonetaryAmount(),
                        is(Money.of(CurrencyUnit.USD, Values.Amount.factorize(8.79))));
        assertThat(portfolioTransfer.getNote(),
                        is("INTERNAL transfer from U19253415 to U25885452 | Transaction-ID: 6007296420"));
    }

    @Test
    public void testIBFlexStatementFileTransfer03() throws IOException
    {
        var extractor = new IBFlexStatementExtractor(new Client());

        var activityStatement = getClass().getResourceAsStream("testIBFlexStatementFileTransfer03.xml");
        var tempFile = createTempFile(activityStatement);

        var errors = new ArrayList<Exception>();

        var results = extractor.extract(Collections.singletonList(tempFile), errors);

        assertThat(errors, empty());
        assertThat(countSecurities(results), is(2L));
        assertThat(countBuySell(results), is(0L));
        assertThat(countAccountTransactions(results), is(2L));
        assertThat(results.size(), is(4));
        new AssertImportActions().check(results, "USD");

        var transfers = results.stream().filter(TransactionItem.class::isInstance)
                        .map(i -> (PortfolioTransaction) i.getSubject()).toList();

        assertThat(transfers.size(), is(2));

        var eurTransfer = transfers.stream()
                        .filter(t -> CurrencyUnit.EUR.equals(t.getCurrencyCode())).findFirst()
                        .orElseThrow(IllegalArgumentException::new);
        assertThat(eurTransfer.getType(), is(PortfolioTransaction.Type.DELIVERY_INBOUND));
        assertThat(eurTransfer.getSecurity().getCurrencyCode(), is(CurrencyUnit.EUR));
        assertThat(eurTransfer.getSecurity().getWkn(), is("128884495"));
        assertThat(eurTransfer.getMonetaryAmount(),
                        is(Money.of(CurrencyUnit.EUR, Values.Amount.factorize(36714.56))));
        assertThat(eurTransfer.getUnit(Unit.Type.GROSS_VALUE).isPresent(), is(false));

        var usdTransfer = transfers.stream()
                        .filter(t -> CurrencyUnit.USD.equals(t.getCurrencyCode())).findFirst()
                        .orElseThrow(IllegalArgumentException::new);
        assertThat(usdTransfer.getType(), is(PortfolioTransaction.Type.DELIVERY_INBOUND));
        assertThat(usdTransfer.getSecurity().getCurrencyCode(), is(CurrencyUnit.USD));
        assertThat(usdTransfer.getSecurity().getWkn(), is("107968733"));
        assertThat(usdTransfer.getMonetaryAmount(),
                        is(Money.of(CurrencyUnit.USD, Values.Amount.factorize(234848.04))));
        assertThat(usdTransfer.getUnit(Unit.Type.GROSS_VALUE).isPresent(), is(false));
    }
}
