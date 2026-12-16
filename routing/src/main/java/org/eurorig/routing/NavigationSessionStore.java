package org.eurorig.routing;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * Thread-safe holder of the latest {@link NavigationState} snapshot, with an observer registry.
 * Updates are atomic compare-and-set: concurrent writers serialize, and listeners are notified
 * exactly once per actual change - identical snapshots are deduplicated away.
 */
public final class NavigationSessionStore {
    /** Notified on every real state change; exceptions inside a listener never break the store. */
    public interface Listener {
        void onNavigationStateChanged(NavigationState state);
    }

    private final AtomicReference<NavigationState> state = new AtomicReference<>(NavigationState.idle());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    /** The current snapshot; never null, always consistent. */
    public NavigationState current() { return state.get(); }

    /**
     * Atomically replaces the snapshot. {@code operator} receives the previous state and returns the
     * next one; when the result equals the previous state nothing is published and no listener fires.
     */
    public void update(UnaryOperator<NavigationState> operator) {
        NavigationState previous, next;
        do {
            previous = state.get();
            next = operator.apply(previous);
            if (next == null) throw new IllegalArgumentException("NavigationState update must not be null");
            if (next.equals(previous)) return; // no-op deduplication: no notification for identical snapshots
        } while (!state.compareAndSet(previous, next));
        notifyListeners(next);
    }

    /** Subscribes to state changes. Null listeners are ignored. */
    public void addListener(Listener listener) { if (listener != null) listeners.add(listener); }

    /** Unsubscribes; returns true when the listener was registered. */
    public boolean removeListener(Listener listener) { return listeners.remove(listener); }

    /** Returns to the idle default snapshot and notifies listeners of the change. */
    public void reset() { update(previous -> NavigationState.idle()); }

    private void notifyListeners(NavigationState next) {
        for (Listener listener : listeners) {
            try { listener.onNavigationStateChanged(next); }
            catch (RuntimeException ignored) { /* one failing observer must not break the others */ }
        }
    }

    /** Snapshot of registered listeners, for diagnostics. */
    public List<Listener> listeners() { return List.copyOf(listeners); }
}