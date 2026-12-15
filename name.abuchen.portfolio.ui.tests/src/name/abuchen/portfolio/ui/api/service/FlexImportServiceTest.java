package name.abuchen.portfolio.ui.api.service;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import name.abuchen.portfolio.model.Account;
import name.abuchen.portfolio.model.AccountTransaction;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Values;

/**
 * Since upstream "IBFlex: allow importing multiple accounts at once" the
 * extractor pre-assigns a portfolio/account when a client portfolio is named
 * after the IB account id or alias. The API must still import into the
 * accounts and portfolio given in the request.
 */
@SuppressWarnings("nls")
public class FlexImportServiceTest
{
    private static final String FLEX = """
                    <FlexQueryResponse queryName="PP" type="AF">
                      <FlexStatements count="1">
                        <FlexStatement accountId="U19253415" fromDate="20260527" toDate="20260527" period="LastBusinessDay" whenGenerated="20260528;182515">
                          <AccountInformation accountId="U19253415" acctAlias="Main" currency="USD" />
                          <Transfers>
                            <Transfer accountId="U19253415" acctAlias="Main" currency="USD" fxRateToBase="1" assetCategory="CASH" symbol="--" description="--" reportDate="20260527" date="20260526" dateTime="20260526;234057" type="INTERNAL" direction="IN" account="U25885452" quantity="0" positionAmount="0" positionAmountInBase="0" cashTransfer="20000" transactionID="6007296194" levelOfDetail="TRANSFER" />
                          </Transfers>
                        </FlexStatement>
                      </FlexStatements>
                    </FlexQueryResponse>
                    """;

    private static Account account(Client client, String name)
    {
        var account = new Account(name);
        account.setCurrencyCode(CurrencyUnit.USD);
        client.addAccount(account);
        return account;
    }

    private static Portfolio portfolio(Client client, String name, Account reference)
    {
        var portfolio = new Portfolio(name);
        portfolio.setReferenceAccount(reference);
        client.addPortfolio(portfolio);
        return portfolio;
    }

    private static File flexFile() throws IOException
    {
        var file = Files.createTempFile("FlexImportServiceTest", ".xml").toFile();
        file.deleteOnExit();
        Files.writeString(file.toPath(), FLEX, StandardCharsets.UTF_8);
        return file;
    }

    @Test
    public void importUsesRequestedAccountEvenIfPortfolioNameMatchesIbAccount() throws IOException
    {
        var client = new Client();

        // matched by the extractor via acctAlias="Main"
        var matchedAccount = account(client, "IB");
        portfolio(client, "Main", matchedAccount);

        // requested by the API caller
        var requestedAccount = account(client, "Requested");
        var requestedPortfolio = portfolio(client, "Requested Portfolio", requestedAccount);

        Map<String, String> currencyAccountMap = Map.of(CurrencyUnit.USD, requestedAccount.getUUID());

        var result = new FlexImportService().importFlexReport(client, flexFile(), currencyAccountMap,
                        new HashMap<>(), requestedPortfolio.getUUID(), null, false, false, true);

        assertThat(result.getErrors().toString(), result.getItemsImported(), is(1));
        assertThat(matchedAccount.getTransactions(), hasSize(0));
        assertThat(requestedAccount.getTransactions(), hasSize(1));

        var deposit = requestedAccount.getTransactions().get(0);
        assertThat(deposit.getType(), is(AccountTransaction.Type.DEPOSIT));
        assertThat(deposit.getAmount(), is(Values.Amount.factorize(20000)));
    }

    @Test
    public void securityTransferIsNotPreassignedToPortfolioNamedAfterIbAccount() throws IOException
    {
        var client = new Client();

        // matched by the extractor via acctAlias="Main"
        var matchedAccount = account(client, "IB");
        var matchedPortfolio = portfolio(client, "Main", matchedAccount);

        var requestedAccount = account(client, "Requested");
        var requestedPortfolio = portfolio(client, "Requested Portfolio", requestedAccount);

        var xml = FLEX.replace("assetCategory=\"CASH\" symbol=\"--\"",
                        "assetCategory=\"STK\" isin=\"IE00B3F81409\" conid=\"297484323\" symbol=\"AGGG\"")
                        .replace("quantity=\"0\" positionAmount=\"0\" positionAmountInBase=\"0\" cashTransfer=\"20000\"",
                                        "quantity=\"1\" positionAmount=\"4.393\" positionAmountInBase=\"4.393\" cashTransfer=\"0\"");
        var file = flexFile();
        Files.writeString(file.toPath(), xml, StandardCharsets.UTF_8);

        var preview = new FlexImportService().previewFlexReport(client, file,
                        Map.of(CurrencyUnit.USD, requestedAccount.getUUID()), new HashMap<>(),
                        requestedPortfolio.getUUID(), null);

        var deliveries = preview.getEntries().stream().filter(e -> e.getShares() != null).toList();
        assertThat(deliveries, hasSize(1));
        assertThat(matchedPortfolio.getUUID().equals(deliveries.get(0).getPortfolioPrimaryUUID()), is(false));

        var result = new FlexImportService().importFlexReport(client, file,
                        Map.of(CurrencyUnit.USD, requestedAccount.getUUID()), new HashMap<>(),
                        requestedPortfolio.getUUID(), null, false, false, true);

        assertThat(result.getErrors().toString(), result.getItemsImported() > 0, is(true));
        assertThat(matchedPortfolio.getTransactions(), hasSize(0));
        assertThat(requestedPortfolio.getTransactions(), hasSize(1));
    }
}
