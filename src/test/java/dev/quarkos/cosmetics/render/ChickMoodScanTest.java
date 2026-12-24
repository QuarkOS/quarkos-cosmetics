package dev.quarkos.cosmetics.render;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChickMoodScanTest {
    @Test
    void gatesMoodSelectionByGameTickOnceInitialClipIsSet() {
        assertTrue(Chick.shouldUpdateMood(false, 10, 10));
        assertFalse(Chick.shouldUpdateMood(true, 10, 10));
        assertTrue(Chick.shouldUpdateMood(true, 11, 10));
        assertTrue(Chick.shouldUpdateMood(true, 0, 10));
    }

    @Test
    void reusesCachedScanOnSameTickAndWithinFourTickWindow() {
        Chick.Mood mood = new Chick.Mood();
        AtomicInteger queries = new AtomicInteger();

        Chick.NearbyScan initial = Chick.scanNearby(mood, 100, () -> {
            queries.incrementAndGet();
            return new Chick.NearbyScan(true, false);
        });
        assertEquals(new Chick.NearbyScan(true, false), initial);
        assertEquals(1, queries.get());

        // Same tick reuse (e.g. multiple render frames)
        for (int frame = 0; frame < 3; frame++) {
            Chick.NearbyScan reused = Chick.scanNearby(mood, 100, () -> {
                queries.incrementAndGet();
                return new Chick.NearbyScan(false, true);
            });
            assertEquals(new Chick.NearbyScan(true, false), reused);
        }
        assertEquals(1, queries.get());

        // Ticks 101, 102, 103 stay within the 4-tick interval
        for (int tick = 101; tick <= 103; tick++) {
            Chick.NearbyScan reused = Chick.scanNearby(mood, tick, () -> {
                queries.incrementAndGet();
                return new Chick.NearbyScan(false, true);
            });
            assertEquals(new Chick.NearbyScan(true, false), reused);
        }
        assertEquals(1, queries.get());

        // Tick 104 reaches SCAN_INTERVAL_TICKS (4) and refreshes
        Chick.NearbyScan refreshed = Chick.scanNearby(mood, 104, () -> {
            queries.incrementAndGet();
            return new Chick.NearbyScan(false, true);
        });
        assertEquals(new Chick.NearbyScan(false, true), refreshed);
        assertEquals(2, queries.get());
    }

    @Test
    void refreshesImmediatelyWhenTickCountResets() {
        Chick.Mood mood = new Chick.Mood();
        AtomicInteger queries = new AtomicInteger();

        Chick.scanNearby(mood, 250, () -> {
            queries.incrementAndGet();
            return new Chick.NearbyScan(true, false);
        });
        assertEquals(1, queries.get());

        Chick.NearbyScan afterReset = Chick.scanNearby(mood, 0, () -> {
            queries.incrementAndGet();
            return new Chick.NearbyScan(false, false);
        });
        assertEquals(new Chick.NearbyScan(false, false), afterReset);
        assertEquals(2, queries.get());
    }

    @Test
    void scansEntitiesInSinglePassAndExitsEarlyOnceBothFlagsAreFound() {
        record FakeEntity(boolean hostile, boolean dying) {
        }

        AtomicInteger inspected = new AtomicInteger();
        List<FakeEntity> entities = List.of(
                new FakeEntity(false, false),
                new FakeEntity(true, false),
                new FakeEntity(false, true),
                new FakeEntity(true, true),
                new FakeEntity(false, false)
        );

        Chick.NearbyScan result = Chick.scanEntities(
                entities,
                entity -> {
                    inspected.incrementAndGet();
                    return entity.hostile();
                },
                FakeEntity::dying
        );

        assertTrue(result.hostile());
        assertTrue(result.deathNearby());
        // Hostile predicate only evaluated on entities 0 and 1, and loop exits at entity 2 before reaching entities 3 and 4.
        assertEquals(2, inspected.get());

        Chick.NearbyScan none = Chick.scanEntities(
                List.of(new FakeEntity(false, false)),
                FakeEntity::hostile,
                FakeEntity::dying
        );
        assertFalse(none.hostile());
        assertFalse(none.deathNearby());
    }

    @Test
    void reducesEntityQueriesFrom180To5PerSecondAt60Fps() {
        final int ticksPerSecond = 20;
        final int framesPerTick = 3; // 60 FPS at 20 TPS
        final int baselineQueriesPerFrame = 3; // hostile + 2x deathNearby per frame

        int baselineQueries = ticksPerSecond * framesPerTick * baselineQueriesPerFrame;
        assertEquals(180, baselineQueries);

        Chick.Mood mood = new Chick.Mood();
        AtomicInteger optimizedQueries = new AtomicInteger();
        boolean hasClip = false;
        int lastTick = -1;

        for (int tick = 0; tick < ticksPerSecond; tick++) {
            for (int frame = 0; frame < framesPerTick; frame++) {
                if (Chick.shouldUpdateMood(hasClip, tick, lastTick)) {
                    Chick.scanNearby(mood, tick, () -> {
                        optimizedQueries.incrementAndGet();
                        return new Chick.NearbyScan(false, false);
                    });
                    hasClip = true;
                    lastTick = tick;
                }
            }
        }

        assertEquals(5, optimizedQueries.get());
    }
}
