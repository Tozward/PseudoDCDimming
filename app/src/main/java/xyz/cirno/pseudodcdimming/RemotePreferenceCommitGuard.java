package xyz.cirno.pseudodcdimming;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Confines optimistic remote preference caches to the client display worker. */
final class RemotePreferenceCommitGuard<T> {
    private final Map<Object, Unconfirmed<T>> failures = new WeakHashMap<>();

    boolean isUnconfirmed(Object cache) {
        return failures.containsKey(cache);
    }

    T read(Object cache, Supplier<T> readCache) {
        var failure = failures.get(cache);
        return failure == null ? readCache.get() : failure.lastConfirmed();
    }

    boolean commit(Object cache, T previous, T proposed, Predicate<T> writeCache) {
        // libxposed updates this cache before the framework acknowledges the write.
        boolean confirmed = false;
        try {
            confirmed = writeCache.test(proposed);
            return confirmed;
        } finally {
            if (confirmed) failures.remove(cache);
            else failures.putIfAbsent(cache, new Unconfirmed<>(previous));
        }
    }

    private record Unconfirmed<T>(T lastConfirmed) {}
}
