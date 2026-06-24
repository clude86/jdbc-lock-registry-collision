package com.example.lock;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import org.junit.jupiter.api.Test;
import org.springframework.integration.jdbc.lock.JdbcLockRegistry;
import org.springframework.integration.jdbc.lock.LockRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression test for the shared-ReentrantLock collision bug introduced in
 * spring-integration-jdbc 6.5.9 (shipped with Spring Boot 3.5.15) via the fix for #11041.
 *
 * <p>Root cause: {@code JdbcLockRegistry.setCacheCapacity()} creates a {@code DefaultLockRegistry}
 * with the same capacity as the LRU cache (default 256). With only 256 slots, different lock keys
 * can hash to the same slot and share a single {@code ReentrantLock} instance.
 * {@code JdbcLock.unlock()} then incorrectly interprets {@code getHoldCount() > 1} as a reentrant
 * unlock and skips the {@code APP_LOCK} database delete for the second key — leaving the entry
 * orphaned until the TTL expires.
 *
 * <p>No database required — {@link LockRepository} is mocked.
 *
 * @see <a href="https://github.com/spring-projects/spring-integration/issues/11041">#11041</a>
 * and <a href="https://github.com/spring-projects/spring-integration/issues/11146">#11146</a>
 *
 */
class JdbcLockRegistryCollisionTest {

    /**
     * "KEY_A" and "beta" collide at slot 1 with mask=3 (4 slots):
     *
     * <pre>
     * pathOf("KEY_A") = "5df3f209-3c57-3770-b204-c77c0dd75a31", hashCode() &amp; 3 = 1
     * pathOf("beta")  = "987bcab0-1b92-3eb2-8078-77b224215c92", hashCode() &amp; 3 = 1
     *
     * setCacheCapacity(3) → mask = Integer.highestOneBit(4) - 1 = 3 → 4 slots (0–3)
     * </pre>
     */
    private static final String KEY_COARSE = "KEY_A";
    private static final String KEY_FINE   = "beta";

    /**
     * Regression guard: {@code delete()} must be called for both keys even when they share
     * a {@code DefaultLockRegistry} slot.
     *
     * <p><strong>Fails</strong> with spring-integration-jdbc 6.5.9: {@code getHoldCount()=2 > 1}
     * triggers the early return in {@code JdbcLock.unlock()} for {@code KEY_FINE}, so
     * {@code delete()} is never called for that key.
     *
     * <p><strong>Passes</strong> once the bug is fixed (each {@code JdbcLock} tracks its own
     * reentrancy independently of the shared {@code ReentrantLock}).
     */
    @Test
    void unlock_withCollidingKeys_dbEntryDeletedForBothKeys() throws Exception {
        LockRepository mockRepo = mock(LockRepository.class);
        when(mockRepo.acquire(anyString())).thenReturn(true);
        when(mockRepo.delete(anyString())).thenReturn(true);

        JdbcLockRegistry registry = new JdbcLockRegistry(mockRepo);
        // Force a 4-slot DefaultLockRegistry so KEY_COARSE and KEY_FINE collide at slot 1
        registry.setCacheCapacity(3);

        // Precondition: both keys must map to the same slot
        assertThat(pathOf(KEY_COARSE).hashCode() & 3)
                .as("KEY_COARSE and KEY_FINE must map to the same slot for the collision to occur")
                .isEqualTo(pathOf(KEY_FINE).hashCode() & 3);

        Lock lockCoarse = registry.obtain(KEY_COARSE);
        Lock lockFine   = registry.obtain(KEY_FINE);

        // Same thread acquires both locks (e.g. a coarse process lock + a fine resource lock)
        assertThat(lockCoarse.tryLock(1, TimeUnit.SECONDS)).isTrue();
        assertThat(lockFine.tryLock(1, TimeUnit.SECONDS)).isTrue();

        lockFine.unlock();
        lockCoarse.unlock();

        // Both DB entries must be deleted on unlock
        verify(mockRepo, atLeastOnce()).delete(pathOf(KEY_FINE));
        verify(mockRepo, atLeastOnce()).delete(pathOf(KEY_COARSE));
    }

    /**
     * Workaround verification: with a large capacity the two keys land in different slots,
     * the shared-lock collision cannot occur, and both DB entries are deleted correctly.
     *
     * <p>This test passes on both 6.5.9 (workaround applied) and a fixed version.
     */
    @Test
    void unlock_withLargeCapacity_dbEntryDeletedForBothKeys() throws Exception {
        LockRepository mockRepo = mock(LockRepository.class);
        when(mockRepo.acquire(anyString())).thenReturn(true);
        when(mockRepo.delete(anyString())).thenReturn(true);

        JdbcLockRegistry registry = new JdbcLockRegistry(mockRepo);
        // Workaround: 100 000 slots reduce collision probability to ~0.001%
        registry.setCacheCapacity(100_000);

        Lock lockCoarse = registry.obtain(KEY_COARSE);
        Lock lockFine   = registry.obtain(KEY_FINE);

        assertThat(lockCoarse.tryLock(1, TimeUnit.SECONDS)).isTrue();
        assertThat(lockFine.tryLock(1, TimeUnit.SECONDS)).isTrue();

        lockFine.unlock();
        lockCoarse.unlock();

        verify(mockRepo, atLeastOnce()).delete(pathOf(KEY_FINE));
        verify(mockRepo, atLeastOnce()).delete(pathOf(KEY_COARSE));
    }

    /**
     * Replicates {@code JdbcLockRegistry.pathFor()}:
     * {@code UUIDConverter.getUUID(input)} for a non-UUID string resolves to
     * {@code UUID.nameUUIDFromBytes(input.getBytes())}.
     */
    private static String pathOf(String key) {
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }
}