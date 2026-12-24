package dev.quarkos.cosmetics.gallery.store;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.quarkos.cosmetics.gallery.GalleryConfig;
import dev.quarkos.cosmetics.gallery.Jsons;
import dev.quarkos.cosmetics.gallery.Slots;
import dev.quarkos.cosmetics.gallery.catalog.GalleryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GalleryStoreTest {
    private static final String AUTHOR = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

    @TempDir
    Path temp;

    @Test
    void tracksStatusTransitionsAndServesWarmReadsFromMemory() throws Exception {
        Jsons json = new Jsons(262144);
        GalleryStore store = new GalleryStore(temp, json);
        String id = "00000000000000000000000000000001";

        StoredCosmetic published = cosmetic(json, id, "hat", "public", "A".repeat(1024));
        store.saveCosmetic(published);
        assertTrue(store.isCosmeticPublic(id));

        // Corrupt on-disk file to prove warm isCosmeticPublic() serves from memory without re-reading disk.
        Path file = temp.resolve("cosmetics").resolve(id + ".json");
        Files.writeString(file, "{corrupt", StandardCharsets.UTF_8);
        assertTrue(store.isCosmeticPublic(id));

        // Transition to taken_down via saveCosmetic() updates the cache immediately.
        StoredCosmetic hidden = cosmetic(json, id, "hat", "taken_down", "A".repeat(1024));
        store.saveCosmetic(hidden);
        assertFalse(store.isCosmeticPublic(id));

        // stripModel() keeps the cache synchronized with the stripped cosmetic's status.
        store.stripModel(hidden);
        assertFalse(store.isCosmeticPublic(id));

        // Re-publishing via stripModel() or saveCosmetic() updates status back to public.
        store.saveCosmetic(published);
        assertTrue(store.isCosmeticPublic(id));

        // Fresh store simulates restart; findCosmetic() populates statusById.
        GalleryStore restarted = new GalleryStore(temp, json);
        assertTrue(restarted.findCosmetic(id).isPresent());
        Files.delete(file);
        assertTrue(restarted.isCosmeticPublic(id));
    }

    @Test
    void reloadsStatusLazilyAfterRestart() throws Exception {
        Jsons json = new Jsons(262144);
        GalleryStore initial = new GalleryStore(temp, json);
        String pubId = "00000000000000000000000000000010";
        String takenDownId = "00000000000000000000000000000011";

        initial.saveCosmetic(cosmetic(json, pubId, "hat", "public", "B".repeat(4096)));
        initial.saveCosmetic(cosmetic(json, takenDownId, "back", "taken_down", ""));

        GalleryStore restarted = new GalleryStore(temp, json);
        assertTrue(restarted.isCosmeticPublic(pubId));
        assertFalse(restarted.isCosmeticPublic(takenDownId));

        // Deleting both files confirms both statuses are now cached in memory.
        Files.delete(temp.resolve("cosmetics").resolve(pubId + ".json"));
        Files.delete(temp.resolve("cosmetics").resolve(takenDownId + ".json"));
        assertTrue(restarted.isCosmeticPublic(pubId));
        assertFalse(restarted.isCosmeticPublic(takenDownId));
    }

    @Test
    void handlesMissingCorruptAndNullStatusWithoutCachingErrors() throws Exception {
        Jsons json = new Jsons(262144);
        GalleryStore store = new GalleryStore(temp, json);

        assertFalse(store.isCosmeticPublic(null));

        // Missing ID returns false and is not cached.
        String missingId = "00000000000000000000000000000020";
        assertFalse(store.isCosmeticPublic(missingId));
        Files.write(temp.resolve("cosmetics").resolve(missingId + ".json"),
                json.write(cosmetic(json, missingId, "hat", "public", "x")));
        assertTrue(store.isCosmeticPublic(missingId));

        // Corrupt JSON returns false and is not cached.
        String corruptId = "00000000000000000000000000000021";
        Path corruptPath = temp.resolve("cosmetics").resolve(corruptId + ".json");
        Files.writeString(corruptPath, "{not valid json", StandardCharsets.UTF_8);
        assertFalse(store.isCosmeticPublic(corruptId));
        Files.write(corruptPath, json.write(cosmetic(json, corruptId, "hat", "public", "x")));
        assertTrue(store.isCosmeticPublic(corruptId));

        // Null status field returns false without throwing NPE.
        String nullStatusId = "00000000000000000000000000000022";
        Files.writeString(temp.resolve("cosmetics").resolve(nullStatusId + ".json"),
                "{\"id\":\"" + nullStatusId + "\",\"status\":null}", StandardCharsets.UTF_8);
        assertFalse(store.isCosmeticPublic(nullStatusId));

        // JSON literal null returns false without throwing NPE.
        String nullBodyId = "00000000000000000000000000000023";
        Files.writeString(temp.resolve("cosmetics").resolve(nullBodyId + ".json"),
                "null", StandardCharsets.UTF_8);
        assertFalse(store.isCosmeticPublic(nullBodyId));
    }

    @Test
    void doesNotUpdateCacheWhenWriteFails() throws Exception {
        Jsons json = new Jsons(262144);
        GalleryStore store = new GalleryStore(temp, json);
        String id = "00000000000000000000000000000030";

        // Create a non-empty directory at the cosmetic target path so Files.move fails.
        Path blockingDir = temp.resolve("cosmetics").resolve(id + ".json");
        Files.createDirectories(blockingDir);
        Files.writeString(blockingDir.resolve("blocker.txt"), "x", StandardCharsets.UTF_8);

        StoredCosmetic cosmetic = cosmetic(json, id, "hat", "public", "x");
        assertThrows(IllegalStateException.class, () -> store.saveCosmetic(cosmetic));
        assertFalse(store.isCosmeticPublic(id));
    }

    @Test
    void equipmentDoesNotReReadCosmeticFilesAfterWarming() throws Exception {
        Jsons json = new Jsons(262144);
        GalleryConfig config = new GalleryConfig(
                "127.0.0.1", 0, temp, URI.create("http://127.0.0.1:9"),
                GalleryConfig.Limits.defaults(), 2, Duration.ofHours(12), Duration.ofSeconds(90)
        );
        GalleryStore writer = new GalleryStore(temp, json);

        Map<String, String> slots = new LinkedHashMap<>();
        List<Path> cosmeticFiles = new ArrayList<>();
        String payload = "Z".repeat(198 * 1024);
        int i = 0;
        for (String slot : Slots.ALL) {
            String id = String.format("%032x", ++i);
            writer.saveCosmetic(cosmetic(json, id, slot, "public", payload));
            slots.put(slot, id);
            cosmeticFiles.add(temp.resolve("cosmetics").resolve(id + ".json"));
        }
        writer.saveEquipment(new StoredEquipment(AUTHOR, "Ada", slots, "2026-10-26T12:00:00Z"));

        // Fresh store simulates restart; first equipment() call warms statusById lazily.
        GalleryStore restartedStore = new GalleryStore(temp, json);
        GalleryService service = new GalleryService(restartedStore, null, config, Clock.systemUTC());
        Map<String, Object> first = service.equipment(AUTHOR);
        @SuppressWarnings("unchecked")
        Map<String, String> firstSlots = (Map<String, String>) first.get("slots");
        assertEquals(slots, firstSlots);

        // Delete all 7 cosmetic JSON files from disk; warm equipment() must still return all 7 slots.
        for (Path file : cosmeticFiles) {
            Files.delete(file);
        }
        Map<String, Object> warm = service.equipment(AUTHOR);
        @SuppressWarnings("unchecked")
        Map<String, String> warmSlots = (Map<String, String>) warm.get("slots");
        assertEquals(slots, warmSlots);
    }

    @Test
    void concurrentStatusReadsAndWritesAreThreadSafe() throws Exception {
        Jsons json = new Jsons(262144);
        GalleryStore store = new GalleryStore(temp, json);
        List<String> ids = List.of(
                "00000000000000000000000000000040",
                "00000000000000000000000000000041",
                "00000000000000000000000000000042"
        );
        for (String id : ids) {
            store.saveCosmetic(cosmetic(json, id, "hat", "public", "data"));
        }

        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                tasks.add(() -> {
                    for (int iter = 0; iter < 200; iter++) {
                        for (String id : ids) {
                            store.isCosmeticPublic(id);
                            store.findCosmetic(id);
                        }
                    }
                    return null;
                });
            }
            for (int t = 0; t < 2; t++) {
                final int worker = t;
                tasks.add(() -> {
                    for (int iter = 0; iter < 50; iter++) {
                        String id = ids.get((iter + worker) % ids.size());
                        String status = (iter % 2 == 0) ? "taken_down" : "public";
                        StoredCosmetic c = cosmetic(json, id, "hat", status, "data");
                        store.saveCosmetic(c);
                        if ("taken_down".equals(status)) {
                            store.stripModel(c);
                        }
                    }
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // Verify final cached state matches on-disk state for every cosmetic.
        for (String id : ids) {
            boolean diskPublic = store.findCosmetic(id).map(c -> "public".equals(c.status())).orElse(false);
            assertEquals(diskPublic, store.isCosmeticPublic(id));
        }
    }

    private static StoredCosmetic cosmetic(Jsons json, String id, String slot, String status, String textureData) {
        ObjectNode model = json.object();
        model.put("format", "cosmetics-model-1");
        model.put("texture", textureData);
        return new StoredCosmetic(
                id,
                "Test " + slot,
                "desc",
                slot,
                AUTHOR,
                "Ada",
                1,
                12,
                status,
                "taken_down".equals(status) ? "author" : null,
                "2026-10-26T12:00:00Z",
                model
        );
    }
}
