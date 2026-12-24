package dev.quarkos.cosmetics.gallery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.quarkos.cosmetics.gallery.auth.MojangSessions;
import dev.quarkos.cosmetics.gallery.store.CosmeticSummary;
import dev.quarkos.cosmetics.gallery.store.GalleryStore;
import dev.quarkos.cosmetics.gallery.store.StoredCosmetic;
import dev.quarkos.cosmetics.gallery.store.StoredEquipment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GalleryStoreCacheTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ADA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ADA_HYPHEN = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

    @TempDir
    Path temp;

    @Test
    void loadsSortedSummariesAtStartupAndSkipsUnreadableFiles() throws Exception {
        Path cosmeticsDir = temp.resolve("cosmetics");
        Files.createDirectories(cosmeticsDir);
        Jsons jsons = new Jsons(262144);

        StoredCosmetic older = cosmetic("00000000000000000000000000000001", "Older", "hat", ADA_HYPHEN, "public", "2026-10-26T10:00:00Z", smallModel());
        StoredCosmetic tieB = cosmetic("00000000000000000000000000000003", "Tie B", "hat", ADA_HYPHEN, "public", "2026-10-26T11:00:00Z", smallModel());
        StoredCosmetic tieA = cosmetic("00000000000000000000000000000002", "Tie A", "back", ADA_HYPHEN, "taken_down", "2026-10-26T11:00:00Z", smallModel());
        StoredCosmetic newest = cosmetic("00000000000000000000000000000004", "Newest", "ears", ADA_HYPHEN, "public", "2026-10-26T12:00:00Z", smallModel());

        for (StoredCosmetic item : List.of(older, tieB, tieA, newest)) {
            Files.write(cosmeticsDir.resolve(item.id() + ".json"), jsons.write(item));
        }
        Files.writeString(cosmeticsDir.resolve("corrupt.json"), "{not valid json", StandardCharsets.UTF_8);

        GalleryStore store = new GalleryStore(temp, jsons);
        List<CosmeticSummary> summaries = store.allCosmeticSummaries();
        assertEquals(List.of(newest.id(), tieA.id(), tieB.id(), older.id()),
                summaries.stream().map(CosmeticSummary::id).toList());
        assertEquals(3, store.countByAuthor(ADA_HYPHEN, true));
        assertEquals(4, store.countByAuthor(ADA_HYPHEN, false));

        StoredCosmetic takenDownNewest = new StoredCosmetic(
                newest.id(), newest.name(), newest.description(), newest.slot(),
                newest.authorUuid(), newest.authorName(), newest.elements(), newest.triangles(),
                "taken_down", "author", newest.createdAt(), newest.model());
        store.stripModel(takenDownNewest);

        CosmeticSummary updated = store.findCosmeticSummary(newest.id()).orElseThrow();
        assertEquals("taken_down", updated.status());
        assertEquals(0, updated.elements());
        assertEquals(0, updated.triangles());
        assertEquals(2, store.countByAuthor(ADA_HYPHEN, true));
        assertEquals(4, store.countByAuthor(ADA_HYPHEN, false));
    }

    @Test
    void listServesCachedMetadataWithoutReadingModelFilesAndUpdatesOnTakedown() throws Exception {
        Path dataDir = temp.resolve("cached-list");
        Jsons jsons = new Jsons(262144);
        GalleryStore seedStore = new GalleryStore(dataDir, jsons);

        StoredCosmetic first = cosmetic("10000000000000000000000000000001", "Alpha Hat", "hat", ADA_HYPHEN, "public", "2026-10-26T10:00:00Z", largeModel());
        StoredCosmetic second = cosmetic("10000000000000000000000000000002", "Beta Hat", "hat", ADA_HYPHEN, "public", "2026-10-26T11:00:00Z", largeModel());
        seedStore.saveCosmetic(first);
        seedStore.saveCosmetic(second);

        GalleryConfig cfg = config(dataDir);
        Clock clock = Clock.fixed(Instant.parse("2026-10-26T12:00:00Z"), ZoneOffset.UTC);
        GalleryServer server = GalleryServer.start(cfg, (user, serverId) -> Optional.of(new MojangSessions.Profile(ADA, user)), clock);
        HttpClient http = HttpClient.newHttpClient();
        try {
            // Corrupt the first cosmetic file on disk after startup to prove GET /v1/cosmetics does not read it.
            Files.writeString(dataDir.resolve("cosmetics").resolve(first.id() + ".json"), "{corrupted", StandardCharsets.UTF_8);

            HttpResponse<String> page1 = http.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/v1/cosmetics?slot=hat&limit=1")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page1.statusCode());
            JsonNode page1Json = MAPPER.readTree(page1.body());
            assertEquals(1, page1Json.get("items").size());
            assertEquals(second.id(), page1Json.get("items").get(0).get("id").asText());
            assertFalse(page1Json.get("items").get(0).has("model"));
            assertEquals("1", page1Json.get("nextCursor").asText());

            HttpResponse<String> page2 = http.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/v1/cosmetics?slot=hat&limit=1&cursor=1")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page2.statusCode());
            JsonNode page2Json = MAPPER.readTree(page2.body());
            assertEquals(1, page2Json.get("items").size());
            assertEquals(first.id(), page2Json.get("items").get(0).get("id").asText());
            assertTrue(page2Json.get("nextCursor").isNull());

            // GET /v1/cosmetics/{id} still loads the full model on demand for intact files.
            HttpResponse<String> detail = http.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/v1/cosmetics/" + second.id())).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, detail.statusCode());
            JsonNode detailJson = MAPPER.readTree(detail.body());
            assertEquals("cosmetics-model-1", detailJson.get("model").get("format").asText());

            // Sign in and take down the second cosmetic; verify it disappears from GET /v1/cosmetics immediately.
            String token = signIn(http, server.baseUrl(), "Ada");
            HttpResponse<String> takedown = http.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/v1/cosmetics/" + second.id() + "/takedown"))
                            .header("Authorization", "Bearer " + token)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, takedown.statusCode());

            HttpResponse<String> afterTakedown = http.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/v1/cosmetics?slot=hat&limit=10")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, afterTakedown.statusCode());
            JsonNode afterJson = MAPPER.readTree(afterTakedown.body());
            assertEquals(1, afterJson.get("items").size());
            assertEquals(first.id(), afterJson.get("items").get(0).get("id").asText());
        } finally {
            server.stop();
        }
    }

    @Test
    void concurrentCatalogReadsWithLargeModelsDoNotStallEquipmentLookups() throws Exception {
        Path dataDir = temp.resolve("concurrent-load");
        Jsons jsons = new Jsons(262144);
        GalleryStore seedStore = new GalleryStore(dataDir, jsons);
        ObjectNode bigModel = largeModel();
        String firstId = null;
        Instant base = Instant.parse("2026-10-26T00:00:00Z");
        for (int i = 0; i < 120; i++) {
            String id = String.format("%032x", i + 1);
            if (firstId == null) {
                firstId = id;
            }
            seedStore.saveCosmetic(cosmetic(id, "Cosmetic " + i, "hat", ADA_HYPHEN, "public",
                    base.plusSeconds(i).toString(), bigModel));
        }
        Map<String, String> slots = new LinkedHashMap<>();
        for (String slot : Slots.ALL) {
            slots.put(slot, "hat".equals(slot) ? firstId : null);
        }
        seedStore.saveEquipment(new StoredEquipment(ADA_HYPHEN, "Ada", slots, base.toString()));

        GalleryServer server = GalleryServer.start(config(dataDir), (u, s) -> Optional.empty(),
                Clock.fixed(Instant.parse("2026-10-26T12:00:00Z"), ZoneOffset.UTC));
        HttpClient http = HttpClient.newHttpClient();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            // Warm up JVM and HTTP client connection pool.
            assertEquals(200, get(http, server.baseUrl() + "/v1/cosmetics?limit=1").statusCode());
            assertEquals(200, get(http, server.baseUrl() + "/v1/equipment/" + ADA).statusCode());

            List<Future<TimedResponse>> catalogFutures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                catalogFutures.add(pool.submit(() -> timedGet(http, server.baseUrl() + "/v1/cosmetics?limit=1")));
            }
            List<TimedResponse> equipmentResponses = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                equipmentResponses.add(timedGet(http, server.baseUrl() + "/v1/equipment/" + ADA));
            }
            List<TimedResponse> catalogResponses = new ArrayList<>();
            for (Future<TimedResponse> future : catalogFutures) {
                catalogResponses.add(future.get());
            }

            for (TimedResponse res : catalogResponses) {
                assertEquals(200, res.status());
                JsonNode json = MAPPER.readTree(res.body());
                assertEquals(1, json.get("items").size());
                assertEquals(String.format("%032x", 120), json.get("items").get(0).get("id").asText());
                assertTrue(res.elapsedMs() < 100.0, "Catalog request took too long: " + res.elapsedMs() + "ms");
            }
            for (TimedResponse res : equipmentResponses) {
                assertEquals(200, res.status());
                JsonNode json = MAPPER.readTree(res.body());
                assertEquals(firstId, json.get("slots").get("hat").asText());
                assertTrue(res.elapsedMs() < 100.0, "Equipment request stalled: " + res.elapsedMs() + "ms");
            }
        } finally {
            pool.shutdownNow();
            server.stop();
        }
    }

    private static HttpResponse<String> get(HttpClient http, String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static TimedResponse timedGet(HttpClient http, String url) throws Exception {
        long start = System.nanoTime();
        HttpResponse<String> response = get(http, url);
        double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;
        return new TimedResponse(response.statusCode(), response.body(), elapsedMs);
    }

    private static String signIn(HttpClient http, String baseUrl, String username) throws Exception {
        HttpResponse<String> challenge = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/v1/session/challenges"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, challenge.statusCode());
        String serverId = MAPPER.readTree(challenge.body()).get("serverId").asText();
        HttpResponse<String> session = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/v1/session"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"username\":\"" + username + "\",\"serverId\":\"" + serverId + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, session.statusCode());
        return MAPPER.readTree(session.body()).get("token").asText();
    }

    private static StoredCosmetic cosmetic(
            String id, String name, String slot, String authorUuid, String status, String createdAt, JsonNode model) {
        return new StoredCosmetic(id, name, "handmade", slot, authorUuid, "Ada", 1, 12, status, null, createdAt, model);
    }

    private static ObjectNode smallModel() {
        ObjectNode model = MAPPER.createObjectNode();
        model.put("format", "cosmetics-model-1");
        model.set("elements", MAPPER.createArrayNode());
        return model;
    }

    private static ObjectNode largeModel() {
        ObjectNode model = MAPPER.createObjectNode();
        model.put("format", "cosmetics-model-1");
        ArrayNode elements = MAPPER.createArrayNode();
        // ~200 KiB JSON payload
        String padding = "x".repeat(3000);
        for (int i = 0; i < 64; i++) {
            ObjectNode el = MAPPER.createObjectNode();
            el.put("name", "part_" + i + "_" + padding);
            elements.add(el);
        }
        model.set("elements", elements);
        return model;
    }

    private static GalleryConfig config(Path data) {
        return new GalleryConfig(
                "127.0.0.1",
                0,
                data,
                URI.create("http://127.0.0.1:9"),
                new GalleryConfig.Limits(262144, 64, 768, 4, 128, 65536, 24, 48),
                2,
                Duration.ofHours(12),
                Duration.ofSeconds(90)
        );
    }

    private record TimedResponse(int status, String body, double elapsedMs) {
    }
}
