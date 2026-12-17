package name.abuchen.portfolio.ui.api.service;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import name.abuchen.portfolio.model.ClientFactory;

/**
 * Save safety of the API: saves of the same file are serialized, and the save
 * helper files (temporary file, previous version) are never listed.
 */
@SuppressWarnings("nls")
public class PortfolioFileServiceSaveSafetyTest
{
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private List<String> fileNames() throws Exception
    {
        try (Stream<Path> files = Files.list(folder.getRoot().toPath()))
        {
            return files.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    @Test
    public void concurrentLockedOperationsOnSameFileAreSerialized() throws Exception
    {
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var file = folder.getRoot().toPath().resolve("Same.portfolio");

        var active = new AtomicInteger();
        var maxActive = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try
        {
            List<Future<Object>> futures = new ArrayList<>();
            for (int ii = 0; ii < 32; ii++)
            {
                // alternate between equivalent spellings of the same path:
                // the lock is per canonical path
                Path path = ii % 2 == 0 ? file : folder.getRoot().toPath().resolve("sub/../Same.portfolio");
                futures.add(pool.submit(() -> service.withFileLock(path, () -> {
                    int now = active.incrementAndGet();
                    maxActive.accumulateAndGet(now, Math::max);
                    try
                    {
                        Thread.sleep(5);
                    }
                    catch (InterruptedException e)
                    {
                        Thread.currentThread().interrupt();
                    }
                    active.decrementAndGet();
                    return null;
                })));
            }
            for (var future : futures)
                future.get(30, TimeUnit.SECONDS);
        }
        finally
        {
            pool.shutdownNow();
        }

        assertThat(maxActive.get(), is(1));
        assertThat(service.getSavesInFlight(), is(0));
    }

    @Test
    public void saveFileWaitsForRunningSaveOfSameFile() throws Exception
    {
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var fileInfo = service.createPortfolioFile("Locked");
        var path = folder.getRoot().toPath().resolve("Locked.portfolio");

        var lockHeld = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try
        {
            // simulates a long running save (e.g. the price job)
            Future<Object> holder = pool.submit(() -> service.withFileLock(path, () -> {
                lockHeld.countDown();
                try
                {
                    release.await(30, TimeUnit.SECONDS);
                }
                catch (InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertTrue(lockHeld.await(30, TimeUnit.SECONDS));

            // an API request saving the same file must wait
            Future<?> apiSave = pool.submit(() -> {
                service.saveFile(fileInfo.getId());
                return null;
            });

            Thread.sleep(300);
            assertFalse("save must wait for the running save of the same file", apiSave.isDone());
            assertThat(service.getSavesInFlight(), is(2));
            assertFalse(service.awaitSavesFinished(50, TimeUnit.MILLISECONDS));

            release.countDown();
            holder.get(30, TimeUnit.SECONDS);
            apiSave.get(30, TimeUnit.SECONDS);
        }
        finally
        {
            release.countDown();
            pool.shutdownNow();
        }

        assertTrue(service.awaitSavesFinished(1, TimeUnit.SECONDS));
        assertThat(service.getSavesInFlight(), is(0));
    }

    @Test
    public void concurrentSavesOfSameFileLeaveValidFileAndNoTempFiles() throws Exception
    {
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var fileInfo = service.createPortfolioFile("Concurrent");

        ExecutorService pool = Executors.newFixedThreadPool(6);
        try
        {
            List<Future<?>> futures = new ArrayList<>();
            for (int ii = 0; ii < 24; ii++)
            {
                futures.add(pool.submit(() -> {
                    service.saveFile(fileInfo.getId());
                    return null;
                }));
            }
            for (var future : futures)
                future.get(60, TimeUnit.SECONDS);
        }
        finally
        {
            pool.shutdownNow();
        }

        var file = folder.getRoot().toPath().resolve("Concurrent.portfolio").toFile();
        ClientFactory.load(file, null, new NullProgressMonitor());

        assertThat(fileNames(), is(List.of("Concurrent.portfolio", "Concurrent.portfolio.previous")));
    }

    @Test
    public void scanSkipsEntriesThatCannotBeReadInsteadOfFailing() throws Exception
    {
        // Deterministic stand-in for an entry vanishing mid-scan (the cause of
        // the intermittent NoSuchFileException on .previous): a scan error on
        // one entry must not fail the lookup of another file.
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var fileInfo = service.createPortfolioFile("Scan");
        var locked = folder.newFolder("locked");
        Files.writeString(locked.toPath().resolve("x.portfolio"), "x");
        org.junit.Assume.assumeTrue(locked.setReadable(false) && locked.setExecutable(false)
                        && !Files.isReadable(locked.toPath()));
        try
        {
            assertThat(service.findFileById(fileInfo.getId()), is("Scan.portfolio"));
            assertThat(service.listPortfolioFiles().size(), is(1));
        }
        finally
        {
            locked.setReadable(true);
            locked.setExecutable(true);
        }
    }

    @Test
    public void listingIgnoresTemporaryAndPreviousFiles() throws Exception
    {
        var service = new PortfolioFileService(folder.getRoot().getAbsolutePath());
        var fileInfo = service.createPortfolioFile("Listed");
        service.saveFile(fileInfo.getId());

        // leftovers of a crashed save
        Files.writeString(folder.getRoot().toPath().resolve(".Listed.portfolio.abc123.tmp"), "partial");
        Files.writeString(folder.getRoot().toPath().resolve(".Other.xml.def456.tmp"), "partial");

        assertTrue(Files.exists(folder.getRoot().toPath().resolve("Listed.portfolio.previous")));

        var files = service.listPortfolioFiles();
        assertThat(files.size(), is(1));
        assertThat(files.get(0).getPath(), is("Listed.portfolio"));
        assertThat(service.findFileById(fileInfo.getId()), is("Listed.portfolio"));
    }
}
