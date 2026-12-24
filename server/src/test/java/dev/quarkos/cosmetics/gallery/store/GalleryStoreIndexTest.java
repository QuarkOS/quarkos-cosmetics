package dev.quarkos.cosmetics.gallery.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.quarkos.cosmetics.gallery.GalleryConfig;
import dev.quarkos.cosmetics.gallery.Jsons;
import dev.quarkos.cosmetics.gallery.catalog.GalleryService;
import dev.quarkos.cosmetics.gallery.catalog.ModelValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GalleryStoreIndexTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ADA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String BEA = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
    private static final String CAM = "cccccccc-cccc-cccc-cccc-cccccccccccc";

    @TempDir
    Path temp;

    @Test
    void listAndCountByAuthorDoNotScanDiskAfterConstruction() throws Exception {
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(temp, jsons);
        GalleryService service = newService(store, temp, 2);

        StoredCosmetic first = cosmetic("00000000000000000000000000000001", "Straw Hat", "Sunny", "hat", ADA, "Ada", "public", "2026-10-26T12:00:00.000Z");
        store.saveCosmetic(first);

        // Write an external JSON file directly to cosmetics/ bypassing GalleryStore.
        StoredCosmetic external = cosmetic("00000000000000000000000000000002", "External Hat", "Sneaky", "hat", ADA, "Ada", "public", "2026-10-26T12:01:00.000Z");
        Files.write(temp.resolve("cosmetics").resolve(external.id() + ".json"), jsons.write(external));

        // If list() or countByAuthor() scanned disk, they would pick up external.json.
        assertEquals(1, store.countByAuthor(ADA, true));
        assertEquals(1, store.countByAuthor(ADA, false));
        assertEquals(1, store.allCosmeticMetadata().size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> itemsBeforeDelete = (List<Map<String, Object>>) service.list(null, null, null, null).get("items");
        assertEquals(1, itemsBeforeDelete.size());
        assertEquals(first.id(), itemsBeforeDelete.get(0).get("id"));

        // Remove the cosmetics directory entirely; index-backed reads must still succeed without touching disk.
        Files.delete(temp.resolve("cosmetics").resolve(first.id() + ".json"));
        Files.delete(temp.resolve("cosmetics").resolve(external.id() + ".json"));
        Files.delete(temp.resolve("cosmetics"));

        assertEquals(1, store.countByAuthor(ADA, true));
        assertEquals(1, store.countByAuthor(ADA, false));
        assertEquals(1, store.allCosmeticMetadata().size());
        Map<String, Object> listed = service.list(null, "hat", null, "20");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> itemsAfterDelete = (List<Map<String, Object>>) listed.get("items");
        assertEquals(1, itemsAfterDelete.size());
        assertEquals(first.id(), itemsAfterDelete.get(0).get("id"));
        assertNull(listed.get("nextCursor"));
    }

    @Test
    void ordersMetadataByCreatedAtDescThenIdAscAndPaginatesAccurately() throws Exception {
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(temp, jsons);
        GalleryService service = newService(store, temp, 2);

        String idOld = "00000000000000000000000000000005";
        String idTieA = "00000000000000000000000000000001";
        String idTieB = "00000000000000000000000000000002";
        String idNew = "00000000000000000000000000000004";
        String idHidden = "00000000000000000000000000000003";

        store.saveCosmetic(cosmetic(idOld, "Alpha Hat", "first", "hat", ADA, "Ada", "public", "2026-10-26T12:00:00.000Z"));
        store.saveCosmetic(cosmetic(idTieB, "Beta Hat", "tied b", "hat", ADA, "Ada", "public", "2026-10-26T12:05:00.000Z"));
        store.saveCosmetic(cosmetic(idTieA, "Gamma Hat", "tied a", "hat", ADA, "Ada", "public", "2026-10-26T12:05:00.000Z"));
        store.saveCosmetic(cosmetic(idNew, "Delta Hat", "newest", "hat", ADA, "Ada", "public", "2026-10-26T12:10:00.000Z"));
        store.saveCosmetic(cosmetic(idHidden, "Hidden Hat", "removed", "hat", ADA, "Ada", "taken_down", "2026-10-26T12:15:00.000Z"));

        // Page 1: limit=2 -> [idNew, idTieA], nextCursor="2"
        Map<String, Object> page1 = service.list(null, "hat", null, "2");
        assertEquals(List.of(idNew, idTieA), idsOf(page1));
        assertEquals("2", page1.get("nextCursor"));

        // Page 2: cursor=2, limit=2 -> [idTieB, idOld], exact boundary => nextCursor=null
        Map<String, Object> page2 = service.list(null, "hat", "2", "2");
        assertEquals(List.of(idTieB, idOld), idsOf(page2));
        assertNull(page2.get("nextCursor"));

        // Page 3: cursor=4, limit=2 -> [], nextCursor=null
        Map<String, Object> page3 = service.list(null, "hat", "4", "2");
        assertEquals(List.of(), idsOf(page3));
        assertNull(page3.get("nextCursor"));

        // Case-insensitive query matching description
        Map<String, Object> filtered = service.list("TIED", "hat", null, "1");
        assertEquals(List.of(idTieA), idsOf(filtered));
        assertEquals("1", filtered.get("nextCursor"));

        Map<String, Object> filteredPage2 = service.list("TIED", "hat", "1", "1");
        assertEquals(List.of(idTieB), idsOf(filteredPage2));
        assertNull(filteredPage2.get("nextCursor"));
    }

    @Test
    void authorCountsStayAccurateAcrossPublishTakedownsAndRestart() throws Exception {
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(temp, jsons);
        GalleryService service = newService(store, temp, 2);

        StoredSession adaSession = new StoredSession("tok-ada", ADA, "Ada", "2026-10-27T00:00:00Z");
        StoredSession beaSession = new StoredSession("tok-bea", BEA, "Bea", "2026-10-27T00:00:00Z");
        StoredSession camSession = new StoredSession("tok-cam", CAM, "Cam", "2026-10-27T00:00:00Z");

        String id1 = (String) service.publish(adaSession, publishBody("Hat One", "hat")).get("id");
        String id2 = (String) service.publish(adaSession, publishBody("Hat Two", "hat")).get("id");
        String id3 = (String) service.publish(adaSession, publishBody("Hat Three", "hat")).get("id");

        assertEquals(3, store.countByAuthor(ADA, true));
        assertEquals(3, store.countByAuthor(ADA, false));
        assertEquals(0, store.countByAuthor(BEA, true));

        // Author takedown (calls saveCosmetic + stripModel)
        service.takedown(adaSession, id1, MAPPER.readTree("{\"note\":\"bye\"}"));
        assertEquals(2, store.countByAuthor(ADA, true));
        assertEquals(3, store.countByAuthor(ADA, false));

        // Report-threshold takedown (threshold=2)
        service.report(beaSession, id2, MAPPER.readTree("{\"reason\":\"spam\"}"));
        assertEquals(2, store.countByAuthor(ADA, true));
        assertEquals(3, store.countByAuthor(ADA, false));

        service.report(camSession, id2, MAPPER.readTree("{\"reason\":\"spam\"}"));
        assertEquals(1, store.countByAuthor(ADA, true));
        assertEquals(3, store.countByAuthor(ADA, false));

        // Re-saving an existing cosmetic must not drift counts
        StoredCosmetic existing = store.findCosmetic(id3).orElseThrow();
        assertNotNull(existing.model());
        assertEquals("cosmetics-model-1", existing.model().get("format").asText());
        store.saveCosmetic(existing);
        assertEquals(1, store.countByAuthor(ADA, true));
        assertEquals(3, store.countByAuthor(ADA, false));

        // Full restart: new GalleryStore rebuilds index from cosmetics/*.json
        GalleryStore restarted = new GalleryStore(temp, jsons);
        assertEquals(1, restarted.countByAuthor(ADA, true));
        assertEquals(3, restarted.countByAuthor(ADA, false));
        GalleryService restartedService = newService(restarted, temp, 2);
        assertEquals(List.of(id3), idsOf(restartedService.list(null, null, null, null)));

        // findCosmetic still loads the full model payload from disk
        Map<String, Object> detail = restartedService.get(id3);
        JsonNode model = (JsonNode) detail.get("model");
        assertTrue(model != null && "cosmetics-model-1".equals(model.get("format").asText()));
    }

    private static GalleryService newService(GalleryStore store, Path dataDir, int reportThreshold) {
        GalleryConfig config = new GalleryConfig(
                "127.0.0.1",
                0,
                dataDir,
                URI.create("http://127.0.0.1:9"),
                GalleryConfig.Limits.defaults(),
                reportThreshold,
                Duration.ofHours(12),
                Duration.ofSeconds(90)
        );
        Clock fixed = Clock.fixed(Instant.parse("2026-10-26T12:00:00Z"), ZoneOffset.UTC);
        return new GalleryService(store, new ModelValidator(config.limits()), config, fixed);
    }

    private static StoredCosmetic cosmetic(
            String id,
            String name,
            String description,
            String slot,
            String authorUuid,
            String authorName,
            String status,
            String createdAt
    ) throws Exception {
        JsonNode model = MAPPER.readTree("{\"format\":\"cosmetics-model-1\",\"elements\":[{\"name\":\"cube\",\"from\":[0,0,0],\"to\":[8,8,8],\"faces\":{\"north\":{}}}]}");
        return new StoredCosmetic(id, name, description, slot, authorUuid, authorName, 1, 2, status, null, createdAt, model);
    }

    private static JsonNode publishBody(String name, String slot) throws Exception {
        return MAPPER.readTree("{\"name\":\"" + name + "\",\"description\":\"handmade\",\"slot\":\"" + slot + "\",\"model\":{"
                + "\"format\":\"cosmetics-model-1\",\"elements\":[{\"name\":\"cube\",\"from\":[0,0,0],\"to\":[8,8,8],"
                + "\"faces\":{\"north\":{},\"south\":{},\"east\":{},\"west\":{},\"up\":{},\"down\":{}}}]}}");
    }

    @SuppressWarnings("unchecked")
    private static List<String> idsOf(Map<String, Object> listResponse) {
        List<Map<String, Object>> items = (List<Map<String, Object>>) listResponse.get("items");
        return items.stream().map(m -> (String) m.get("id")).toList();
    }
}
