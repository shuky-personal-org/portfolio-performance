package name.abuchen.portfolio.model;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Crash-safety of {@link ClientFactory} saves: the target file is replaced
 * atomically, a failed save leaves it untouched, and the previous version is
 * kept as <code>&lt;name&gt;.previous</code>.
 */
@SuppressWarnings("nls")
public class ClientFactoryAtomicSaveTest
{
    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    /** writes some bytes, then fails like a crash in the middle of a save */
    private static class FailingPersister implements ClientFactory.ClientPersister
    {
        private final boolean runtimeException;

        FailingPersister(boolean runtimeException)
        {
            this.runtimeException = runtimeException;
        }

        @Override
        public Client load(InputStream input) throws IOException
        {
            throw new UnsupportedOperationException();
        }

        @Override
        public void save(Client client, OutputStream output) throws IOException
        {
            output.write("<client><version>".getBytes(StandardCharsets.UTF_8));
            output.flush();

            if (runtimeException)
                throw new IllegalStateException("persister failed halfway");
            throw new IOException("persister failed halfway");
        }
    }

    private static Client client(String currency)
    {
        var client = new Client();
        client.setBaseCurrency(currency);
        return client;
    }

    private List<String> fileNames() throws IOException
    {
        try (Stream<Path> files = Files.list(tempFolder.getRoot().toPath()))
        {
            return files.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    private void assertNoTempFiles() throws IOException
    {
        for (String name : fileNames())
            assertFalse("temporary file left behind: " + name, name.endsWith(".tmp"));
    }

    @Test
    public void failingPersisterLeavesOriginalFileByteIdentical() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "Portfolio.xml");
        ClientFactory.saveAs(client("EUR"), file, null, EnumSet.of(SaveFlag.XML));
        byte[] original = Files.readAllBytes(file.toPath());
        assertTrue(original.length > 0);

        var client = client("USD");
        assertThrows(IOException.class,
                        () -> ClientFactory.writeFileAtomically(file, new FailingPersister(false), client));

        assertArrayEquals(original, Files.readAllBytes(file.toPath()));
        assertNoTempFiles();
        assertThat(fileNames(), is(List.of("Portfolio.xml")));
    }

    @Test
    public void runtimeExceptionDuringPersistLeavesOriginalFileByteIdentical() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "Portfolio.portfolio");
        ClientFactory.saveAs(client("EUR"), file, null, EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED));
        byte[] original = Files.readAllBytes(file.toPath());

        var client = client("USD");
        assertThrows(IllegalStateException.class,
                        () -> ClientFactory.writeFileAtomically(file, new FailingPersister(true), client));

        assertArrayEquals(original, Files.readAllBytes(file.toPath()));
        assertNoTempFiles();
    }

    @Test
    public void failingSaveOfNewFileCreatesNothing() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "New.xml");

        var client = client("USD");
        assertThrows(IOException.class,
                        () -> ClientFactory.writeFileAtomically(file, new FailingPersister(false), client));

        assertThat(fileNames(), is(List.of()));
    }

    @Test
    public void successfulSaveReplacesContentAndKeepsPreviousVersion() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "Portfolio.xml");
        var client = client("EUR");
        ClientFactory.saveAs(client, file, null, EnumSet.of(SaveFlag.XML));
        byte[] first = Files.readAllBytes(file.toPath());

        client.setBaseCurrency("USD");
        ClientFactory.save(client, file);
        byte[] second = Files.readAllBytes(file.toPath());

        assertFalse(java.util.Arrays.equals(first, second));
        assertThat(ClientFactory.load(file, null, new NullProgressMonitor()).getBaseCurrency(), is("USD"));

        var previous = new File(tempFolder.getRoot(), "Portfolio.xml.previous");
        assertTrue(previous.exists());
        assertArrayEquals(first, Files.readAllBytes(previous.toPath()));
        assertThat(ClientFactory.load(previous, null, new NullProgressMonitor()).getBaseCurrency(), is("EUR"));

        // the next save replaces the older previous version
        client.setBaseCurrency("CHF");
        ClientFactory.save(client, file);

        assertArrayEquals(second, Files.readAllBytes(previous.toPath()));
        assertThat(ClientFactory.load(file, null, new NullProgressMonitor()).getBaseCurrency(), is("CHF"));

        assertNoTempFiles();
        assertThat(fileNames(), is(List.of("Portfolio.xml", "Portfolio.xml.previous")));
    }

    @Test
    public void firstSaveCreatesNoPreviousVersion() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "Fresh.portfolio");
        ClientFactory.saveAs(client("EUR"), file, null, EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED));

        assertThat(fileNames(), is(List.of("Fresh.portfolio")));
    }

    @Test
    public void allFormatsRoundTrip() throws IOException
    {
        // the ZIP and encryption persisters close the stream they get: the
        // atomic save must still force and move the complete file
        var formats = List.of(EnumSet.copyOf(ClientFileType.XML.getFlags()), //
                        EnumSet.copyOf(ClientFileType.XML_ZIP.getFlags()), //
                        EnumSet.copyOf(ClientFileType.XML_AES256.getFlags()), //
                        EnumSet.of(SaveFlag.BINARY), //
                        EnumSet.copyOf(ClientFileType.BINARY.getFlags()), //
                        EnumSet.copyOf(ClientFileType.BINARY_AES256.getFlags()));

        int index = 0;
        for (EnumSet<SaveFlag> flags : formats)
        {
            var file = new File(tempFolder.getRoot(), "Format" + index++ + ".portfolio");
            char[] password = flags.contains(SaveFlag.ENCRYPTED) ? "secret".toCharArray() : null;

            ClientFactory.saveAs(client("EUR"), file, password, EnumSet.copyOf(flags));
            ClientFactory.saveAs(client("USD"), file, password, EnumSet.copyOf(flags));

            var loaded = ClientFactory.load(file, password, new NullProgressMonitor());
            assertThat(flags.toString(), loaded.getBaseCurrency(), is("USD"));
        }

        assertNoTempFiles();
    }

    @Test
    public void saveKeepsPosixPermissionsOfOriginalFile() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "Portfolio.xml");
        ClientFactory.saveAs(client("EUR"), file, null, EnumSet.of(SaveFlag.XML));

        assumeTrue(Files.getFileStore(file.toPath()).supportsFileAttributeView(PosixFileAttributeView.class));

        var permissions = PosixFilePermissions.fromString("rw-rw----");
        Files.setPosixFilePermissions(file.toPath(), permissions);

        ClientFactory.saveAs(client("USD"), file, null, EnumSet.of(SaveFlag.XML));

        assertThat(Files.getPosixFilePermissions(file.toPath()), is(permissions));
    }

    @Test
    public void saveKeepsOwnerAndGroupOfOriginalFile() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "Owned.portfolio");
        ClientFactory.saveAs(client("EUR"), file, null, EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED));

        assumeTrue(Files.getFileStore(file.toPath()).supportsFileAttributeView(PosixFileAttributeView.class));

        // where possible, move the file to another group of the current user
        // (new files get the primary group, so this proves the copy)
        var view = Files.getFileAttributeView(file.toPath(), PosixFileAttributeView.class);
        var primaryGroup = view.readAttributes().group();
        var lookup = file.toPath().getFileSystem().getUserPrincipalLookupService();
        for (String candidate : List.of("docker", "adm", "users", "staff", "wheel", "systemd-journal"))
        {
            try
            {
                var group = lookup.lookupPrincipalByGroupName(candidate);
                if (group.equals(primaryGroup))
                    continue;
                view.setGroup(group);
                break;
            }
            catch (IOException | UnsupportedOperationException | SecurityException e)
            {
                // not a member of that group: try the next one
            }
        }

        var before = Files.readAttributes(file.toPath(), PosixFileAttributes.class);

        ClientFactory.save(client("USD"), file);

        var after = Files.readAttributes(file.toPath(), PosixFileAttributes.class);
        assertThat(after.owner(), is(before.owner()));
        assertThat(after.group(), is(before.group()));
        assertThat(ClientFactory.load(file, null, new NullProgressMonitor()).getBaseCurrency(), is("USD"));
    }

    @Test
    public void saveUpdatesFlagsOnlyOnSuccess() throws IOException
    {
        var file = new File(tempFolder.getRoot(), "Portfolio.portfolio");
        var client = client("EUR");

        ClientFactory.saveAs(client, file, null, EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED));
        assertThat(client.getSaveFlags(), is(EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED)));

        // exportAs must not change the flags of the client
        var export = new File(tempFolder.getRoot(), "Export.xml");
        ClientFactory.exportAs(client, export, null, EnumSet.of(SaveFlag.XML));
        assertThat(client.getSaveFlags(), is(EnumSet.of(SaveFlag.BINARY, SaveFlag.COMPRESSED)));
    }

    @Test
    public void recognizesSaveHelperFiles()
    {
        assertTrue(ClientFactory.isSaveHelperFile(".Shuky.portfolio.k3j2h1.tmp"));
        assertTrue(ClientFactory.isSaveHelperFile("Shuky.portfolio.previous"));
        assertTrue(ClientFactory.isSaveHelperFile("Shuky.portfolio.PREVIOUS"));
        assertFalse(ClientFactory.isSaveHelperFile("Shuky.portfolio"));
        assertFalse(ClientFactory.isSaveHelperFile("Shuky.xml"));
        assertFalse(ClientFactory.isSaveHelperFile(null));
    }
}
