package org.eurorig.routing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * The session store must publish atomic, deduplicated snapshots and notify observers exactly once
 * per change - including under concurrent multi-threaded updates.
 */
public class NavigationSessionStoreTest {

    @Test public void concurrentUpdatesSerializeWithoutLostIncrements() throws InterruptedException {
        NavigationSessionStore store = new NavigationSessionStore();
        int threads = 8, updatesPerThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            pool.execute(() -> {
                try {
                    for (int i = 0; i < updatesPerThread; i++) {
                        store.update(previous -> NavigationState.builder()
                            .speedKmh(previous.speedKmh + 1).build());
                    }
                } finally { done.countDown(); }
            });
        }
        assertTrue("concurrent updates did not finish", done.await(30, TimeUnit.SECONDS));
        pool.shutdown();
        assertEquals("every concurrent increment must survive", threads * updatesPerThread,
            (int) Math.round(store.current().speedKmh));
    }

    @Test public void listenersAreNotifiedOncePerChangeAndUnsubscribeWorks() {
        NavigationSessionStore store = new NavigationSessionStore();
        AtomicInteger notifications = new AtomicInteger();
        List<NavigationState> received = new ArrayList<>();
        NavigationSessionStore.Listener listener = state -> { notifications.incrementAndGet(); received.add(state); };
        store.addListener(listener);

        store.update(previous -> NavigationState.builder().speedKmh(50).build());
        assertEquals("one real change means one notification", 1, notifications.get());
        assertEquals(store.current(), received.get(received.size() - 1));

        // Identical snapshot: deduplicated away, no second notification.
        store.update(previous -> NavigationState.builder().speedKmh(50).build());
        assertEquals("no-op updates must not notify", 1, notifications.get());

        assertTrue(store.removeListener(listener));
        assertFalse("unknown listener cannot be removed twice", store.removeListener(listener));
        store.update(previous -> NavigationState.builder().speedKmh(70).build());
        assertEquals("unsubscribed listeners receive nothing", 1, notifications.get());
    }

    @Test public void snapshotsAreImmutableAndIndependent() {
        List<String> warnings = new ArrayList<>(List.of("first warning"));
        NavigationState first = NavigationState.builder().warnings(warnings).build();
        // Mutating the caller's list after building must not leak into the snapshot.
        warnings.add("second warning");
        assertEquals("snapshot warnings are frozen at build time", List.of("first warning"), first.activeWarnings);
        assertThrows("snapshot warnings are unmodifiable", UnsupportedOperationException.class,
            () -> first.activeWarnings.add("injected"));

        NavigationState second = NavigationState.builder().speedKmh(90).build();
        assertEquals("distinct builds are distinct objects", false, first.equals(second));
        assertEquals(first, NavigationState.builder().warnings(List.of("first warning")).build());
        assertEquals("equal snapshots share a hash code",
            NavigationState.builder().speedKmh(90).build().hashCode(), second.hashCode());
    }

    @Test public void resetReturnsToIdleAndNotifies() {
        NavigationSessionStore store = new NavigationSessionStore();
        AtomicInteger notifications = new AtomicInteger();
        store.addListener(state -> notifications.incrementAndGet());
        store.update(previous -> NavigationState.builder().speedKmh(120).guidance("Turn right").build());
        assertEquals("custom state is published", 120.0, store.current().speedKmh, 0.0001);

        store.reset();
        assertEquals("reset returns the idle default", NavigationState.idle(), store.current());
        assertEquals("reset is a real change and notifies once", 2, notifications.get());
    }

    @Test public void updateRejectsNullResults() {
        NavigationSessionStore store = new NavigationSessionStore();
        assertThrows(IllegalArgumentException.class, () -> store.update(previous -> null));
        assertEquals("a rejected update leaves state untouched", NavigationState.idle(), store.current());
    }
}