package dev.quarkos.cosmetics.render;

import dev.quarkos.cosmetics.model.Slot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ModelLibraryAsyncTest {
    @BeforeEach
    @AfterEach
    void resetLibrary() {
        ModelLibrary.resetPacked();
    }

    @Test
    void readsReturnImmediatelyWhileLoadingAndPopulateAfterCommit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch committed = new CountDownLatch(1);
        AtomicInteger commits = new AtomicInteger();

        PackedCatalog.Assets gatedSource = path -> {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS), "loader gate was not released");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", ex);
            }
            return resource(path);
        };

        ModelLibrary.preload(gatedSource, Runnable::run, () -> {
            commits.incrementAndGet();
            committed.countDown();
        });
        assertTrue(entered.await(5, TimeUnit.SECONDS), "background loader did not start");
        assertTrue(ModelLibrary.isLoading());

        long startNanos = System.nanoTime();
        assertNull(ModelLibrary.resolve(PackedCatalog.KITE_WINGS));
        assertNull(ModelLibrary.packedById(PackedCatalog.KITE_WINGS));
        assertTrue(ModelLibrary.packed().isEmpty());
        assertTrue(ModelLibrary.packed(Slot.BACK).isEmpty());
        long elapsedNanos = System.nanoTime() - startNanos;
        assertTrue(elapsedNanos < TimeUnit.MILLISECONDS.toNanos(50),
                () -> "Non-blocking reads took too long: " + (elapsedNanos / 1_000_000.0) + " ms");

        release.countDown();
        assertTrue(committed.await(15, TimeUnit.SECONDS), "catalog did not commit");
        assertFalse(ModelLibrary.isLoading());
        assertEquals(1, commits.get());

        List<PackedCatalog.Result> expected = PackedCatalog.load(ModelLibraryAsyncTest::resource);
        List<ModelLibrary.Resolved> loaded = ModelLibrary.packed();
        assertEquals(58, loaded.size());
        assertEquals(
                expected.stream().map(PackedCatalog.Result::id).toList(),
                loaded.stream().map(ModelLibrary.Resolved::id).toList()
        );
        assertNotNull(ModelLibrary.resolve(PackedCatalog.KITE_WINGS));
        assertNotNull(ModelLibrary.packedById(PackedCatalog.KITE_WINGS));
        assertFalse(ModelLibrary.packed(Slot.BACK).isEmpty());
    }

    @Test
    void staleGenerationCompletionIsDiscardedAfterReset() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        Queue<Runnable> firstCommits = new ConcurrentLinkedQueue<>();
        Queue<Runnable> secondCommits = new ConcurrentLinkedQueue<>();
        AtomicInteger firstCallbacks = new AtomicInteger();
        AtomicInteger secondCallbacks = new AtomicInteger();

        PackedCatalog.Assets firstSource = path -> {
            firstEntered.countDown();
            try {
                assertTrue(releaseFirst.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", ex);
            }
            return resource(path);
        };

        var firstFuture = ModelLibrary.preload(firstSource, firstCommits::add, firstCallbacks::incrementAndGet);
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS));

        // Simulate clearPacked() / resource reload invalidating generation 1 before it finishes.
        ModelLibrary.resetPacked();
        var secondFuture = ModelLibrary.preload(path -> {
            throw new IOException("reloaded empty pack");
        }, secondCommits::add, secondCallbacks::incrementAndGet);

        releaseFirst.countDown();
        firstFuture.get(15, TimeUnit.SECONDS);
        secondFuture.get(15, TimeUnit.SECONDS);

        // Drain the stale generation's client commit first.
        Runnable staleCommit = firstCommits.poll();
        assertNotNull(staleCommit, "first load should have enqueued a commit");
        staleCommit.run();

        assertEquals(0, firstCallbacks.get(), "stale generation must not invoke onCommit");
        assertTrue(ModelLibrary.isLoading(), "stale generation must not clear current loading state");
        assertTrue(ModelLibrary.packed().isEmpty(), "stale generation must not publish packed models");

        // Now drain the current generation's client commit.
        Runnable currentCommit = secondCommits.poll();
        assertNotNull(currentCommit, "second load should have enqueued a commit");
        currentCommit.run();

        assertEquals(1, secondCallbacks.get());
        assertFalse(ModelLibrary.isLoading());
        assertTrue(ModelLibrary.packed().isEmpty());
        List<ModelLibrary.ModelCheck> checks = ModelLibrary.modelChecks();
        assertEquals(1, checks.size());
        assertEquals("<catalog>", checks.getFirst().id());
        assertFalse(checks.getFirst().loaded());
    }

    @Test
    void ioAndRuntimeErrorsCommitErrorSnapshotWithoutRetrying() throws Exception {
        assertErrorSnapshot(() -> {
            throw new IOException("boom io");
        }, "boom io");

        ModelLibrary.resetPacked();

        assertErrorSnapshot(() -> {
            throw new IllegalStateException("boom runtime");
        }, "boom runtime");
    }

    @Test
    void awaitLoadedCompletesWithoutDeadlockingClientCommitQueue() throws Exception {
        Queue<Runnable> pendingClientTasks = new ConcurrentLinkedQueue<>();
        AtomicInteger commits = new AtomicInteger();

        ModelLibrary.preload(ModelLibraryAsyncTest::resource, pendingClientTasks::add, commits::incrementAndGet);

        // Caller joins before the client commit queue is drained (as ClientHarness does on the client thread).
        ModelLibrary.awaitLoaded();

        assertFalse(ModelLibrary.isLoading());
        assertEquals(58, ModelLibrary.packed().size());
        assertNotNull(ModelLibrary.resolve(PackedCatalog.KITE_WINGS));

        // Draining the client commit queue afterward still runs the WardrobeScreen refresh callback once.
        Runnable commit = pendingClientTasks.poll();
        assertNotNull(commit);
        commit.run();
        assertEquals(1, commits.get());
    }

    private static void assertErrorSnapshot(ThrowingSource failure, String expectedMessage) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch committed = new CountDownLatch(1);

        ModelLibrary.preload(path -> {
            attempts.incrementAndGet();
            return failure.open();
        }, Runnable::run, committed::countDown);

        assertTrue(committed.await(10, TimeUnit.SECONDS), "error snapshot did not commit");
        assertFalse(ModelLibrary.isLoading());
        assertTrue(ModelLibrary.packed().isEmpty());
        assertNull(ModelLibrary.resolve(PackedCatalog.KITE_WINGS));
        assertNull(ModelLibrary.packedById(PackedCatalog.KITE_WINGS));
        assertEquals(1, attempts.get(), "failed load must not spin in a retry loop");

        List<ModelLibrary.ModelCheck> checks = ModelLibrary.modelChecks();
        assertEquals(1, checks.size());
        assertEquals("<catalog>", checks.getFirst().id());
        assertFalse(checks.getFirst().loaded());
        assertTrue(checks.getFirst().error().contains(expectedMessage));
    }

    @FunctionalInterface
    private interface ThrowingSource {
        InputStream open() throws IOException;
    }

    private static InputStream resource(String path) {
        return ModelLibraryAsyncTest.class.getResourceAsStream("/assets/quarkos_cosmetics/" + path);
    }
}
