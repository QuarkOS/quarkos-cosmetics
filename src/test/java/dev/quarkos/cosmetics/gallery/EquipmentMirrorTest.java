package dev.quarkos.cosmetics.gallery;

import dev.quarkos.cosmetics.config.ClientSettings;
import dev.quarkos.cosmetics.model.Slot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EquipmentMirrorTest {
    private AtomicLong now;
    private List<String> refreshes;

    @BeforeEach
    void setUp() {
        EquipmentMirror.resetForTests();
        now = new AtomicLong(10_000L);
        refreshes = new ArrayList<>();
        EquipmentMirror.clock = now::get;
        EquipmentMirror.refresher = refreshes::add;
    }

    @AfterEach
    void tearDown() {
        EquipmentMirror.resetForTests();
    }

    @Test
    void nullUuidReturnsEmptyWithoutRefreshing() {
        assertTrue(EquipmentMirror.slots(null).isEmpty());
        assertTrue(refreshes.isEmpty());
        assertEquals(0, EquipmentMirror.size());
    }

    @Test
    void unknownPlayerReturnsEmptyAndDeduplicatesWhileInFlight() {
        UUID player = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        assertTrue(EquipmentMirror.slots(player).isEmpty());
        assertEquals(1, refreshes.size());

        // Subsequent frames while inflight must not enqueue duplicate polls.
        now.addAndGet(5_000L);
        assertTrue(EquipmentMirror.slots(player).isEmpty());
        assertEquals(1, refreshes.size());
    }

    @Test
    void failedAppliesExponentialBackoffUpToSixtySeconds() {
        UUID player = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        String key = ClientSettings.hyphenate(player.toString());

        // Initial poll at t=10_000.
        EquipmentMirror.slots(player);
        assertEquals(1, refreshes.size());

        long[] expectedDelays = {2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L};
        for (int i = 0; i < expectedDelays.length; i++) {
            long failTime = now.get();
            EquipmentMirror.failed(key);
            assertEquals(i + 1, EquipmentMirror.consecutiveFailures(key));
            assertEquals(failTime + expectedDelays[i], EquipmentMirror.nextFetchAt(key));

            // 1ms before backoff expires -> must not trigger refresh.
            now.set(failTime + expectedDelays[i] - 1L);
            EquipmentMirror.slots(player);
            assertEquals(i + 1, refreshes.size(), "Refreshed too early on failure #" + (i + 1));

            // At backoff expiry -> triggers next refresh.
            now.set(failTime + expectedDelays[i]);
            EquipmentMirror.slots(player);
            assertEquals(i + 2, refreshes.size(), "Did not refresh at backoff expiry on failure #" + (i + 1));
        }
    }

    @Test
    void acceptResetsBackoffAndRestoresTwoSecondCadence() {
        UUID player = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        String key = ClientSettings.hyphenate(player.toString());

        EquipmentMirror.slots(player);
        for (int i = 0; i < 4; i++) {
            EquipmentMirror.failed(key);
            now.set(EquipmentMirror.nextFetchAt(key));
            EquipmentMirror.slots(player);
        }
        assertEquals(4, EquipmentMirror.consecutiveFailures(key));

        String[] equipped = new String[Slot.values().length];
        equipped[Slot.HAT.ordinal()] = "hat-42";
        long acceptTime = now.get();
        EquipmentMirror.accept(key, new GalleryClient.Equipment(key, "PlayerC", equipped));

        assertEquals(0, EquipmentMirror.consecutiveFailures(key));
        assertEquals(acceptTime + EquipmentMirror.BASE_INTERVAL_MS, EquipmentMirror.nextFetchAt(key));
        assertEquals(Map.of(Slot.HAT, "hat-42"), EquipmentMirror.slots(player));

        int countBefore = refreshes.size();
        now.set(acceptTime + EquipmentMirror.BASE_INTERVAL_MS - 1L);
        EquipmentMirror.slots(player);
        assertEquals(countBefore, refreshes.size());

        now.set(acceptTime + EquipmentMirror.BASE_INTERVAL_MS);
        EquipmentMirror.slots(player);
        assertEquals(countBefore + 1, refreshes.size());
    }

    @Test
    void evictsUnseenEntriesAfterTtlExpiration() {
        UUID stalePlayer = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID activePlayer = UUID.fromString("00000000-0000-0000-0000-000000000002");
        String staleKey = ClientSettings.hyphenate(stalePlayer.toString());
        String activeKey = ClientSettings.hyphenate(activePlayer.toString());

        EquipmentMirror.slots(stalePlayer);
        EquipmentMirror.slots(activePlayer);
        assertEquals(2, EquipmentMirror.size());

        // Keep activePlayer seen at t=40_000; stalePlayer last seen at t=10_000.
        now.set(40_000L);
        EquipmentMirror.slots(activePlayer);
        assertTrue(EquipmentMirror.contains(staleKey));
        assertTrue(EquipmentMirror.contains(activeKey));

        // At t=70_001, stalePlayer has been unseen for 60_001ms (> 60s TTL).
        now.set(70_001L);
        EquipmentMirror.slots(activePlayer);
        assertFalse(EquipmentMirror.contains(staleKey));
        assertTrue(EquipmentMirror.contains(activeKey));
        assertEquals(1, EquipmentMirror.size());
    }

    @Test
    void evictsOldestUnseenEntriesWhenExceedingCap() {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < EquipmentMirror.MAX_HOLDERS; i++) {
            UUID uuid = new UUID(0L, i + 1L);
            keys.add(ClientSettings.hyphenate(uuid.toString()));
            now.set(10_000L + i);
            EquipmentMirror.slots(uuid);
        }
        assertEquals(EquipmentMirror.MAX_HOLDERS, EquipmentMirror.size());

        // Add 10 newer players within the same TTL window -> cap eviction removes the 10 oldest unseen entries.
        int extra = 10;
        List<String> newerKeys = new ArrayList<>();
        for (int i = 0; i < extra; i++) {
            UUID uuid = new UUID(1L, i + 1L);
            newerKeys.add(ClientSettings.hyphenate(uuid.toString()));
            now.set(20_000L + i);
            EquipmentMirror.slots(uuid);
        }

        assertEquals(EquipmentMirror.MAX_HOLDERS, EquipmentMirror.size());
        for (int i = 0; i < extra; i++) {
            assertFalse(EquipmentMirror.contains(keys.get(i)), "Expected oldest entry " + i + " to be evicted");
        }
        for (int i = extra; i < EquipmentMirror.MAX_HOLDERS; i++) {
            assertTrue(EquipmentMirror.contains(keys.get(i)), "Expected entry " + i + " to be retained");
        }
        for (String newerKey : newerKeys) {
            assertTrue(EquipmentMirror.contains(newerKey), "Expected newly seen entry to be retained");
        }
    }
}
