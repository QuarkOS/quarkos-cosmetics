package dev.quarkos.cosmetics.gallery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.quarkos.cosmetics.gallery.auth.MojangSessions;
import dev.quarkos.cosmetics.gallery.store.GalleryStore;
import dev.quarkos.cosmetics.gallery.store.StoredCosmetic;
import dev.quarkos.cosmetics.gallery.store.StoredEquipment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GalleryConcurrencyTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ADA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String BEA = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String ADA_HYPHEN = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
    private static final String BEA_HYPHEN = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";

    @TempDir
    Path temp;

    @Test
    void concurrentEquipmentLookupsDoNotStallBehindCatalogScans() throws Exception {
        Path dataDir = temp.resolve("perf");
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(dataDir, jsons);

        ObjectNode model = multiCubeModel(8);
        Map<String, String> equippedSlots = new LinkedHashMap<>();
        Instant baseTime = Instant.parse("2026-10-26T12:00:00Z");

        for (int i = 0; i < 300; i++) {
            String slot = Slots.ALL.get(i % Slots.ALL.size());
            String id = String.format("%032x", i + 1);
            store.saveCosmetic(new StoredCosmetic(
                    id,
                    "Cosmetic " + i,
                    "Heavy catalog item " + i,
                    slot,
                    ADA_HYPHEN,
                    "Ada",
                    8,
                    96,
                    "public",
                    null,
                    baseTime.plusSeconds(i).toString(),
                    model
            ));
            equippedSlots.putIfAbsent(slot, id);
        }
        store.saveEquipment(new StoredEquipment(ADA_HYPHEN, "Ada", equippedSlots, baseTime.toString()));

        GalleryConfig config = config(dataDir, 5, 24, 48);
        GalleryServer server = new GalleryServer(config, store, new ThreadSafeMojang(), Clock.fixed(baseTime, ZoneOffset.UTC));
        server.start();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            HttpClient http = HttpClient.newHttpClient();
            // Warm up JVM and measure an isolated catalog scan for a hardware-independent baseline
            for (int i = 0; i < 5; i++) {
                Response warm = send(http, server, "GET", "/v1/equipment/" + ADA_HYPHEN, null, null);
                assertEquals(200, warm.status);
            }
            double[] scanSamplesMs = new double[5];
            for (int i = 0; i < scanSamplesMs.length; i++) {
                long t0 = System.nanoTime();
                Response scan = send(http, server, "GET", "/v1/cosmetics?limit=20", null, null);
                long t1 = System.nanoTime();
                assertEquals(200, scan.status);
                scanSamplesMs[i] = (t1 - t0) / 1_000_000.0;
            }
            Arrays.sort(scanSamplesMs);
            double medianScanMs = scanSamplesMs[scanSamplesMs.length / 2];

            AtomicBoolean running = new AtomicBoolean(true);
            CountDownLatch started = new CountDownLatch(4);
            CountDownLatch firstScansDone = new CountDownLatch(4);
            AtomicInteger bgCompleted = new AtomicInteger();
            AtomicInteger bgErrors = new AtomicInteger();

            for (int t = 0; t < 4; t++) {
                pool.submit(() -> {
                    HttpClient bgClient = HttpClient.newHttpClient();
                    started.countDown();
                    while (running.get()) {
                        try {
                            Response resp = send(bgClient, server, "GET", "/v1/cosmetics?limit=20", null, null);
                            if (resp.status != 200) {
                                bgErrors.incrementAndGet();
                            }
                            bgCompleted.incrementAndGet();
                            firstScansDone.countDown();
                        } catch (Exception ex) {
                            if (running.get()) {
                                bgErrors.incrementAndGet();
                            }
                        }
                    }
                });
            }

            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(firstScansDone.await(15, TimeUnit.SECONDS));

            double[] latenciesMs = new double[30];
            for (int i = 0; i < latenciesMs.length; i++) {
                long t0 = System.nanoTime();
                Response resp = send(http, server, "GET", "/v1/equipment/" + ADA_HYPHEN, null, null);
                long t1 = System.nanoTime();
                latenciesMs[i] = (t1 - t0) / 1_000_000.0;
                assertEquals(200, resp.status);
                for (Map.Entry<String, String> entry : equippedSlots.entrySet()) {
                    assertEquals(entry.getValue(), resp.json.path("slots").path(entry.getKey()).asText());
                }
            }

            running.set(false);
            pool.shutdown();
            assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));

            assertEquals(0, bgErrors.get(), "Background catalog scans must not fail");
            assertTrue(bgCompleted.get() >= 4, "Background catalog scans must have run");

            Arrays.sort(latenciesMs);
            double p50 = latenciesMs[(int) Math.ceil(0.50 * latenciesMs.length) - 1];
            double p95 = latenciesMs[(int) Math.ceil(0.95 * latenciesMs.length) - 1];
            // Under a global monitor, equipment() acquires the lock 8 times behind 4 catalog scan threads,
            // pushing p50 well past a single catalog scan duration (typically 3x-6x) and p95 even higher.
            // With ReadWriteLock, equipment lookups run concurrently with catalog scans so p50 stays well
            // below a single scan duration and p95 tolerates occasional GC/scheduling jitter.
            double maxAllowedP50 = Math.max(25.0, medianScanMs * 0.75);
            double maxAllowedP95 = Math.max(75.0, medianScanMs * 2.0);
            assertTrue(p50 < maxAllowedP50 && p95 < maxAllowedP95,
                    String.format("Expected equipment lookup p50 < %.2f ms and p95 < %.2f ms (medianScan=%.2f ms), got p50=%.2f ms p95=%.2f ms max=%.2f ms",
                            maxAllowedP50, maxAllowedP95, medianScanMs, p50, p95, latenciesMs[latenciesMs.length - 1]));
        } finally {
            pool.shutdownNow();
            server.stop();
        }
    }

    @Test
    void concurrentPublishRespectsMaxPublicPerPlayer() throws Exception {
        Path dataDir = temp.resolve("pub-limit");
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(dataDir, jsons);
        ThreadSafeMojang mojang = new ThreadSafeMojang();
        GalleryServer server = new GalleryServer(config(dataDir, 5, 3, 20), store, mojang, new ThreadSafeClock());
        server.start();
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String ada = signIn(http, server, mojang, "Ada", ADA);

            int threads = 12;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();

            for (int i = 0; i < threads; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    HttpClient client = HttpClient.newHttpClient();
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return send(client, server, "POST", "/v1/cosmetics", modelBody("Hat " + idx, "hat"), ada);
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            int created = 0;
            int limited = 0;
            for (Future<Response> f : futures) {
                Response r = f.get(15, TimeUnit.SECONDS);
                if (r.status == 201) {
                    created++;
                } else if (r.status == 409) {
                    assertEquals("limit_reached", r.json.path("error").asText());
                    limited++;
                } else {
                    throw new AssertionError("Unexpected status: " + r.status + " body=" + r.raw);
                }
            }

            assertEquals(3, created);
            assertEquals(threads - 3, limited);
            assertEquals(3, store.countByAuthor(ADA_HYPHEN, true));
            assertAllJsonValidAndNoTempFiles(dataDir);
        } finally {
            pool.shutdownNow();
            server.stop();
        }
    }

    @Test
    void concurrentPublishRespectsMaxRecordsPerPlayer() throws Exception {
        Path dataDir = temp.resolve("rec-limit");
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(dataDir, jsons);
        ThreadSafeMojang mojang = new ThreadSafeMojang();
        GalleryServer server = new GalleryServer(config(dataDir, 5, 10, 4), store, mojang, new ThreadSafeClock());
        server.start();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String ada = signIn(http, server, mojang, "Ada", ADA);

            // Publish 2 and take both down so 0 public, 2 total stored records remain.
            for (int i = 0; i < 2; i++) {
                Response created = send(http, server, "POST", "/v1/cosmetics", modelBody("Old " + i, "hat"), ada);
                assertEquals(201, created.status);
                Response down = send(http, server, "POST", "/v1/cosmetics/" + created.json.path("id").asText() + "/takedown", "{}", ada);
                assertEquals(200, down.status);
            }
            assertEquals(0, store.countByAuthor(ADA_HYPHEN, true));
            assertEquals(2, store.countByAuthor(ADA_HYPHEN, false));

            int threads = 10;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();

            for (int i = 0; i < threads; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    HttpClient client = HttpClient.newHttpClient();
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return send(client, server, "POST", "/v1/cosmetics", modelBody("New " + idx, "ears"), ada);
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            int created = 0;
            int limited = 0;
            for (Future<Response> f : futures) {
                Response r = f.get(15, TimeUnit.SECONDS);
                if (r.status == 201) {
                    created++;
                } else if (r.status == 409) {
                    assertEquals("limit_reached", r.json.path("error").asText());
                    limited++;
                } else {
                    throw new AssertionError("Unexpected status: " + r.status + " body=" + r.raw);
                }
            }

            assertEquals(2, created);
            assertEquals(threads - 2, limited);
            assertEquals(2, store.countByAuthor(ADA_HYPHEN, true));
            assertEquals(4, store.countByAuthor(ADA_HYPHEN, false));
            assertAllJsonValidAndNoTempFiles(dataDir);
        } finally {
            pool.shutdownNow();
            server.stop();
        }
    }

    @Test
    void concurrentDuplicateReportsReturnConflict() throws Exception {
        Path dataDir = temp.resolve("dup-report");
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(dataDir, jsons);
        ThreadSafeMojang mojang = new ThreadSafeMojang();
        GalleryServer server = new GalleryServer(config(dataDir, 5, 24, 48), store, mojang, new ThreadSafeClock());
        server.start();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String ada = signIn(http, server, mojang, "Ada", ADA);
            String bea = signIn(http, server, mojang, "Bea", BEA);

            Response created = send(http, server, "POST", "/v1/cosmetics", modelBody("Crown", "hat"), ada);
            assertEquals(201, created.status);
            String id = created.json.path("id").asText();

            int threads = 10;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();

            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    HttpClient client = HttpClient.newHttpClient();
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return send(client, server, "POST", "/v1/cosmetics/" + id + "/reports", "{\"reason\":\"spam\"}", bea);
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            int accepted = 0;
            int conflicts = 0;
            for (Future<Response> f : futures) {
                Response r = f.get(15, TimeUnit.SECONDS);
                if (r.status == 201) {
                    accepted++;
                } else if (r.status == 409) {
                    assertEquals("conflict", r.json.path("error").asText());
                    conflicts++;
                } else {
                    throw new AssertionError("Unexpected status: " + r.status + " body=" + r.raw);
                }
            }

            assertEquals(1, accepted);
            assertEquals(threads - 1, conflicts);
            assertEquals(1, store.reports(id).size());
            assertAllJsonValidAndNoTempFiles(dataDir);
        } finally {
            pool.shutdownNow();
            server.stop();
        }
    }

    @Test
    void concurrentTakedownAndEquipmentReadsNeverExposeTakenDownOrCorruptFiles() throws Exception {
        Path dataDir = temp.resolve("takedown-race");
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(dataDir, jsons);
        ThreadSafeMojang mojang = new ThreadSafeMojang();
        GalleryServer server = new GalleryServer(config(dataDir, 5, 24, 48), store, mojang, new ThreadSafeClock());
        server.start();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String ada = signIn(http, server, mojang, "Ada", ADA);
            String bea = signIn(http, server, mojang, "Bea", BEA);

            List<String> targetSlots = List.of("hat", "ears", "shoulder_left", "shoulder_right");
            List<String> toTakeDown = new ArrayList<>();
            for (String slot : targetSlots) {
                Response created = send(http, server, "POST", "/v1/cosmetics", modelBody("Item " + slot.replace('_', ' '), slot), ada);
                assertEquals(201, created.status);
                String id = created.json.path("id").asText();
                toTakeDown.add(id);
                assertEquals(200, send(http, server, "PUT", "/v1/equipment",
                        "{\"slot\":\"" + slot + "\",\"cosmeticId\":\"" + id + "\"}", ada).status);
                assertEquals(200, send(http, server, "PUT", "/v1/equipment",
                        "{\"slot\":\"" + slot + "\",\"cosmeticId\":\"" + id + "\"}", bea).status);
            }

            Response keepBack = send(http, server, "POST", "/v1/cosmetics", modelBody("Keep back", "back"), ada);
            assertEquals(201, keepBack.status);
            String backId = keepBack.json.path("id").asText();

            Set<String> completedTakedowns = ConcurrentHashMap.newKeySet();
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicReference<Throwable> failure = new AtomicReference<>();

            // 4 reader threads continuously reading equipment and cosmetics
            List<Future<?>> readers = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                int readerIdx = r;
                readers.add(pool.submit(() -> {
                    HttpClient client = HttpClient.newHttpClient();
                    while (running.get() && failure.get() == null) {
                        try {
                            String playerUuid = (readerIdx % 2 == 0) ? ADA_HYPHEN : BEA_HYPHEN;
                            // Snapshot completed takedowns BEFORE issuing the request so any ID already
                            // taken down must never appear in the response.
                            Set<String> mustBeAbsent = Set.copyOf(completedTakedowns);
                            Response eq = send(client, server, "GET", "/v1/equipment/" + playerUuid, null, null);
                            if (eq.status != 200 || eq.json == null) {
                                failure.compareAndSet(null, new AssertionError("Bad equipment status: " + eq.status));
                                return;
                            }
                            JsonNode slotsNode = eq.json.path("slots");
                            for (String takenDownId : mustBeAbsent) {
                                slotsNode.fields().forEachRemaining(entry -> {
                                    if (takenDownId.equals(entry.getValue().asText(null))) {
                                        failure.compareAndSet(null, new AssertionError(
                                                "Returned taken-down cosmetic " + takenDownId + " in slot " + entry.getKey()));
                                    }
                                });
                            }
                            String sampleId = toTakeDown.get(readerIdx % toTakeDown.size());
                            Response detail = send(client, server, "GET", "/v1/cosmetics/" + sampleId, null, null);
                            if (detail.status != 200 && detail.status != 404) {
                                failure.compareAndSet(null, new AssertionError("Bad cosmetic detail status: " + detail.status));
                                return;
                            }
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                            return;
                        }
                    }
                }));
            }

            // Concurrent equip updater on a separate slot
            Future<?> equipUpdater = pool.submit(() -> {
                HttpClient client = HttpClient.newHttpClient();
                boolean toggle = true;
                while (running.get() && failure.get() == null) {
                    try {
                        String val = toggle ? "\"" + backId + "\"" : "null";
                        Response res = send(client, server, "PUT", "/v1/equipment",
                                "{\"slot\":\"back\",\"cosmeticId\":" + val + "}", bea);
                        if (res.status != 200) {
                            failure.compareAndSet(null, new AssertionError("Bad equip update status: " + res.status));
                            return;
                        }
                        toggle = !toggle;
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                        return;
                    }
                }
            });

            // Trigger takedowns sequentially while readers and equip updater run concurrently
            for (String id : toTakeDown) {
                Thread.sleep(20);
                Response down = send(http, server, "POST", "/v1/cosmetics/" + id + "/takedown", "{\"note\":\"bye\"}", ada);
                assertEquals(200, down.status);
                completedTakedowns.add(id);
            }
            Thread.sleep(100);
            running.set(false);

            for (Future<?> f : readers) {
                f.get(15, TimeUnit.SECONDS);
            }
            equipUpdater.get(15, TimeUnit.SECONDS);

            if (failure.get() != null) {
                throw new AssertionError("Concurrent reader/writer failure", failure.get());
            }

            // Final verification: all taken-down items are 404 and cleared from equipment
            for (String id : toTakeDown) {
                assertEquals(404, send(http, server, "GET", "/v1/cosmetics/" + id, null, null).status);
            }
            for (String uuid : List.of(ADA_HYPHEN, BEA_HYPHEN)) {
                Response eq = send(http, server, "GET", "/v1/equipment/" + uuid, null, null);
                assertEquals(200, eq.status);
                for (String slot : targetSlots) {
                    assertTrue(eq.json.path("slots").path(slot).isNull(), "Slot " + slot + " should be cleared for " + uuid);
                }
            }
            assertAllJsonValidAndNoTempFiles(dataDir);
        } finally {
            pool.shutdownNow();
            server.stop();
        }
    }

    @Test
    void concurrentExpiredSessionReadsCleanUpFileSafely() throws Exception {
        Path dataDir = temp.resolve("expired-session");
        Jsons jsons = new Jsons(262144);
        GalleryStore store = new GalleryStore(dataDir, jsons);
        ThreadSafeMojang mojang = new ThreadSafeMojang();
        ThreadSafeClock clock = new ThreadSafeClock();
        GalleryServer server = new GalleryServer(config(dataDir, 5, 24, 48), store, mojang, clock);
        server.start();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String token = signIn(http, server, mojang, "Ada", ADA);
            Path sessionFile = dataDir.resolve("sessions").resolve(token + ".json");
            assertTrue(Files.isRegularFile(sessionFile));

            clock.advance(Duration.ofHours(13));

            int threads = 8;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    HttpClient client = HttpClient.newHttpClient();
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return send(client, server, "GET", "/v1/session", null, token);
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            for (Future<Response> f : futures) {
                Response r = f.get(15, TimeUnit.SECONDS);
                assertEquals(401, r.status);
            }
            assertFalse(Files.exists(sessionFile), "Expired session file should be deleted");
            assertAllJsonValidAndNoTempFiles(dataDir);
        } finally {
            pool.shutdownNow();
            server.stop();
        }
    }

    private static void assertAllJsonValidAndNoTempFiles(Path root) throws Exception {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                assertFalse(name.endsWith(".tmp"), "Leftover temp file: " + file);
                if (name.endsWith(".json")) {
                    JsonNode parsed = MAPPER.readTree(file.toFile());
                    assertNotNull(parsed, "Unparseable JSON file: " + file);
                }
            }
        }
    }

    private static String signIn(HttpClient http, GalleryServer server, ThreadSafeMojang mojang, String name, String rawUuid) throws Exception {
        Response challenge = send(http, server, "POST", "/v1/session/challenges", null, null);
        assertEquals(201, challenge.status);
        String serverId = challenge.json.path("serverId").asText();
        mojang.allow(name, serverId, rawUuid);
        Response session = send(http, server, "POST", "/v1/session",
                "{\"username\":\"" + name + "\",\"serverId\":\"" + serverId + "\"}", null);
        assertEquals(200, session.status);
        return session.json.path("token").asText();
    }

    private static Response send(HttpClient http, GalleryServer server, String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(server.baseUrl() + path));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else if ("POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method)) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.GET();
        }
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String raw = response.body() == null ? "" : response.body();
        JsonNode json = null;
        if (raw.startsWith("{") || raw.startsWith("[")) {
            json = MAPPER.readTree(raw);
        }
        return new Response(response.statusCode(), raw, json);
    }

    private static String modelBody(String name, String slot) {
        return "{\"name\":\"" + name + "\",\"description\":\"handmade\",\"slot\":\"" + slot + "\",\"model\":{"
                + "\"format\":\"cosmetics-model-1\",\"elements\":[{\"name\":\"cube\",\"from\":[0,0,0],\"to\":[8,8,8],"
                + "\"faces\":{\"north\":{},\"south\":{},\"east\":{},\"west\":{},\"up\":{},\"down\":{}}}]}}";
    }

    private static ObjectNode multiCubeModel(int cubes) {
        ObjectNode model = MAPPER.createObjectNode();
        model.put("format", "cosmetics-model-1");
        ArrayNode elements = model.putArray("elements");
        for (int i = 0; i < cubes; i++) {
            ObjectNode el = elements.addObject();
            el.put("name", "cube_" + i);
            ArrayNode from = el.putArray("from");
            from.add(0).add(i).add(0);
            ArrayNode to = el.putArray("to");
            to.add(8).add(i + 1).add(8);
            ObjectNode faces = el.putObject("faces");
            for (String dir : List.of("north", "south", "east", "west", "up", "down")) {
                faces.putObject(dir);
            }
        }
        return model;
    }

    private static GalleryConfig config(Path data, int reports, int maxPublic, int maxRecords) {
        return new GalleryConfig(
                "127.0.0.1",
                0,
                data,
                URI.create("http://127.0.0.1:9"),
                new GalleryConfig.Limits(262144, 64, 768, 4, 128, 65536, maxPublic, maxRecords),
                reports,
                Duration.ofHours(12),
                Duration.ofSeconds(90)
        );
    }

    private record Response(int status, String raw, JsonNode json) {
    }

    private static final class ThreadSafeMojang implements MojangSessions {
        private final Map<String, Profile> joined = new ConcurrentHashMap<>();

        void allow(String username, String serverId, String rawUuid) {
            joined.put(username + "\n" + serverId, new Profile(rawUuid, username));
        }

        @Override
        public Optional<Profile> hasJoined(String username, String serverId) {
            return Optional.ofNullable(joined.get(username + "\n" + serverId));
        }
    }

    private static final class ThreadSafeClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-26T12:00:00Z"));

        void advance(Duration delta) {
            now.updateAndGet(current -> current.plus(delta));
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
