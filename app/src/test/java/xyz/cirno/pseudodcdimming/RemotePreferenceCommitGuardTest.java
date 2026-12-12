package xyz.cirno.pseudodcdimming;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RemotePreferenceCommitGuardTest {
    private static final Config ORIGINAL = new Config(true, 0.091f, false);

    @Test
    public void failedEditCannotLeakIntoAnotherEditAfterReopeningSettings() {
        var guard = new RemotePreferenceCommitGuard<Config>();
        var cache = new FakeRemotePreferences(ORIGINAL);
        var discarded = new Config(false, ORIGINAL.floor(), ORIGINAL.duplicateGain());

        assertFalse(guard.commit(cache, ORIGINAL, discarded, proposed -> cache.commit(proposed, false)));
        assertEquals(discarded, cache.cached);
        assertEquals(ORIGINAL, cache.persisted);
        assertTrue(guard.isUnconfirmed(cache));

        var reopened = guard.read(cache, () -> cache.cached);
        assertEquals(ORIGINAL, reopened);

        var revised = new Config(reopened.enabled(), 0.08f, reopened.duplicateGain());
        assertTrue(guard.commit(cache, reopened, revised, proposed -> cache.commit(proposed, true)));
        assertEquals(revised, cache.persisted);
        assertEquals(revised, guard.read(cache, () -> cache.cached));
        assertFalse(guard.isUnconfirmed(cache));
    }

    @Test
    public void exceptionAfterLocalUpdateKeepsLastConfirmedSnapshot() {
        var guard = new RemotePreferenceCommitGuard<Config>();
        var cache = new FakeRemotePreferences(ORIGINAL);
        var attempted = new Config(true, ORIGINAL.floor(), true);

        assertThrows(IllegalStateException.class, () -> guard.commit(cache, ORIGINAL, attempted, proposed -> {
            cache.cached = proposed;
            throw new IllegalStateException("Framework disappeared during commit");
        }));
        assertTrue(guard.isUnconfirmed(cache));
        assertEquals(ORIGINAL, guard.read(cache, () -> cache.cached));
    }

    @Test
    public void aFreshFrameworkSnapshotResolvesAnAmbiguousCommit() {
        var guard = new RemotePreferenceCommitGuard<Config>();
        var cache = new FakeRemotePreferences(ORIGINAL);
        var attempted = new Config(false, ORIGINAL.floor(), false);

        assertFalse(guard.commit(cache, ORIGINAL, attempted, proposed -> {
            cache.commit(proposed, true);
            return false; // The server persisted the write, but the acknowledgement was lost.
        }));
        assertEquals(ORIGINAL, guard.read(cache, () -> cache.cached));

        var rebound = new FakeRemotePreferences(cache.persisted);
        assertFalse(guard.isUnconfirmed(rebound));
        assertEquals(attempted, guard.read(rebound, () -> rebound.cached));
        assertEquals(ORIGINAL, guard.read(cache, () -> cache.cached));
    }

    private record Config(boolean enabled, float floor, boolean duplicateGain) {}

    private static final class FakeRemotePreferences {
        private Config cached;
        private Config persisted;

        private FakeRemotePreferences(Config initial) {
            cached = initial;
            persisted = initial;
        }

        private boolean commit(Config proposed, boolean confirmed) {
            cached = proposed;
            if (confirmed) persisted = proposed;
            return confirmed;
        }
    }
}
