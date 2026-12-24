package dev.quarkos.cosmetics.gallery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.quarkos.cosmetics.config.ClientSettings;
import dev.quarkos.cosmetics.model.Slot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GalleryWorkTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ClientSettings previousSettings;
    private HttpServer server;
    private ExecutorService serverExec;
    private String samplePngBase64;

    private final Set<String> resolvedModels = ConcurrentHashMap.newKeySet();
    private final AtomicInteger equipmentRequests = new AtomicInteger();
    private final AtomicInteger cosmeticRequests = new AtomicInteger();
    private final AtomicInteger listRequests = new AtomicInteger();

    private volatile CountDownLatch cosmeticEnterLatch;
    private volatile CountDownLatch cosmeticReleaseLatch;
    private volatile CountDownLatch equipmentEnterLatch;
    private volatile CountDownLatch equipmentReleaseLatch;
    private volatile AtomicInteger failFirstNCosmeticRequests;
    private volatile String equipmentHatId = "shared-hat";

    @BeforeEach
    void setUp() throws Exception {
        previousSettings = ClientSettings.get();
        EquipmentMirror.resetForTests();
        GalleryWork.resetForTests();
        resolvedModels.clear();
        equipmentRequests.set(0);
        cosmeticRequests.set(0);
        listRequests.set(0);
        cosmeticEnterLatch = null;
        cosmeticReleaseLatch = null;
        equipmentEnterLatch = null;
        equipmentReleaseLatch = null;
        failFirstNCosmeticRequests = new AtomicInteger(0);
        equipmentHatId = "shared-hat";

        samplePngBase64 = createSamplePngBase64();
        serverExec = Executors.newCachedThreadPool();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExec);
        server.createContext("/", this::handle);
        server.start();

        ClientSettings settings = new ClientSettings();
        settings.galleryUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ClientSettings.install(settings);

        GalleryWork.clientDispatcher = Runnable::run;
        GalleryWork.isModelResolved = resolvedModels::contains;
        GalleryWork.modelRememberer = detail -> resolvedModels.add(detail.listed().id());
        GalleryWork.screenRefresher = () -> {};
    }

    @AfterEach
    void tearDown() {
        if (cosmeticReleaseLatch != null) {
            cosmeticReleaseLatch.countDown();
        }
        if (equipmentReleaseLatch != null) {
            equipmentReleaseLatch.countDown();
        }
        GalleryWork.resetForTests();
        EquipmentMirror.resetForTests();
        ClientSettings.install(previousSettings);
        if (server != null) {
            server.stop(0);
        }
        if (serverExec != null) {
            serverExec.shutdownNow();
        }
    }

    @Test
    void concurrentFetchModelDeduplicatesAndClearsInFlightOnSuccess() throws Exception {
        String cosmeticId = "crown-dedup";
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch remembered = new CountDownLatch(1);
        cosmeticEnterLatch = entered;
        cosmeticReleaseLatch = release;
        GalleryWork.modelRememberer = detail -> {
            resolvedModels.add(detail.listed().id());
            remembered.countDown();
        };

        int callers = 10;
        ExecutorService callerPool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch submitted = new CountDownLatch(callers);
        try {
            for (int i = 0; i < callers; i++) {
                callerPool.execute(() -> {
                    try {
                        start.await();
                        GalleryWork.fetchModel(cosmeticId);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        submitted.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(submitted.await(5, TimeUnit.SECONDS));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(GalleryWork.isModelFetchInFlight(cosmeticId));
            assertEquals(1, cosmeticRequests.get());

            release.countDown();
            assertTrue(remembered.await(5, TimeUnit.SECONDS));
            assertTrue(waitUntil(() -> !GalleryWork.isModelFetchInFlight(cosmeticId), 5_000));
            assertEquals(1, cosmeticRequests.get());
            assertTrue(resolvedModels.contains(cosmeticId));

            // Subsequent calls for an already-resolved cosmetic must skip submission.
            GalleryWork.fetchModel(cosmeticId);
            assertEquals(1, cosmeticRequests.get());
        } finally {
            callerPool.shutdownNow();
        }
    }

    @Test
    void failedFetchModelClearsInFlightAndAllowsRetry() throws Exception {
        String cosmeticId = "flaky-hat";
        failFirstNCosmeticRequests.set(1);

        GalleryWork.fetchModel(cosmeticId);
        assertTrue(waitUntil(() -> cosmeticRequests.get() == 1 && !GalleryWork.isModelFetchInFlight(cosmeticId), 5_000));
        assertFalse(resolvedModels.contains(cosmeticId));

        CountDownLatch remembered = new CountDownLatch(1);
        GalleryWork.modelRememberer = detail -> {
            resolvedModels.add(detail.listed().id());
            remembered.countDown();
        };

        GalleryWork.fetchModel(cosmeticId);
        assertTrue(remembered.await(5, TimeUnit.SECONDS));
        assertTrue(waitUntil(() -> !GalleryWork.isModelFetchInFlight(cosmeticId), 5_000));
        assertEquals(2, cosmeticRequests.get());
        assertTrue(resolvedModels.contains(cosmeticId));
    }

    @Test
    void blockedBackgroundPollsDoNotDelayInteractiveWardrobeTasks() throws Exception {
        CountDownLatch twoPollsBlocked = new CountDownLatch(2);
        CountDownLatch releasePolls = new CountDownLatch(1);
        equipmentEnterLatch = twoPollsBlocked;
        equipmentReleaseLatch = releasePolls;

        // Saturate both threads of quarkos-gallery-poll plus queue additional polls.
        for (int i = 0; i < 4; i++) {
            GalleryWork.refreshEquipment(new UUID(2L, i + 1L).toString());
        }
        assertTrue(twoPollsBlocked.await(5, TimeUnit.SECONDS), "Expected 2 background polls to be actively blocked");

        AtomicReference<String> interactiveThreadName = new AtomicReference<>();
        AtomicReference<String> pollThreadName = new AtomicReference<>();
        CountDownLatch browseDone = new CountDownLatch(1);
        GalleryWork.clientDispatcher = runnable -> {
            String threadName = Thread.currentThread().getName();
            if ("quarkos-gallery".equals(threadName)) {
                interactiveThreadName.set(threadName);
            } else if ("quarkos-gallery-poll".equals(threadName)) {
                pollThreadName.set(threadName);
            }
            runnable.run();
            if (GalleryWork.browseStatus(Slot.HAT) == GalleryWork.BrowseStatus.READY) {
                browseDone.countDown();
            }
        };

        long startNanos = System.nanoTime();
        GalleryWork.browse(Slot.HAT, "");
        assertTrue(browseDone.await(2, TimeUnit.SECONDS), "Interactive browse was delayed by blocked background polls");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals("quarkos-gallery", interactiveThreadName.get());
        assertEquals(1, listRequests.get());
        assertTrue(elapsedMs < 1_000L, "Interactive browse took too long while polls were blocked: " + elapsedMs + "ms");

        releasePolls.countDown();
        assertTrue(waitUntil(() -> equipmentRequests.get() == 4 && "quarkos-gallery-poll".equals(pollThreadName.get()), 5_000));
        assertEquals("quarkos-gallery-poll", pollThreadName.get());
    }

    @Test
    void twentyPlayersWearingSharedCosmeticTriggerOnlyOneModelFetchAndKeepInteractiveFast() throws Exception {
        int players = 20;
        equipmentHatId = "shared-crown";

        CountDownLatch allAccepted = new CountDownLatch(players);
        CountDownLatch modelRemembered = new CountDownLatch(1);
        GalleryWork.clientDispatcher = runnable -> {
            runnable.run();
        };
        GalleryWork.modelRememberer = detail -> {
            resolvedModels.add(detail.listed().id());
            modelRemembered.countDown();
        };

        for (int i = 0; i < players; i++) {
            String uuid = new UUID(3L, i + 1L).toString();
            GalleryWork.refreshEquipment(uuid);
        }

        assertTrue(waitUntil(() -> equipmentRequests.get() == players, 10_000),
                "Expected all 20 equipment polls to complete");
        assertTrue(modelRemembered.await(5, TimeUnit.SECONDS),
                "Expected shared cosmetic model to be fetched and remembered");
        assertTrue(waitUntil(() -> !GalleryWork.isModelFetchInFlight("shared-crown"), 5_000));

        for (int i = 0; i < players; i++) {
            UUID uuid = new UUID(3L, i + 1L);
            assertTrue(waitUntil(() -> "shared-crown".equals(EquipmentMirror.slots(uuid).get(Slot.HAT)), 5_000));
            allAccepted.countDown();
        }
        assertTrue(allAccepted.await(5, TimeUnit.SECONDS));

        assertEquals(players, equipmentRequests.get());
        assertEquals(1, cosmeticRequests.get(), "20 players wearing 1 shared uncached cosmetic must trigger at most 1 model fetch");
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        try {
            if ("/v1/cosmetics".equals(path) && "GET".equals(exchange.getRequestMethod())) {
                listRequests.incrementAndGet();
                ObjectNode page = JSON.createObjectNode();
                page.putArray("items").add(summaryJson("listed-hat", "Straw hat", Slot.HAT.wire));
                page.putNull("nextCursor");
                write(exchange, 200, page.toString());
                return;
            }
            if (path.startsWith("/v1/equipment/") && "GET".equals(exchange.getRequestMethod())) {
                String uuid = path.substring("/v1/equipment/".length());
                equipmentRequests.incrementAndGet();
                CountDownLatch enter = equipmentEnterLatch;
                if (enter != null) {
                    enter.countDown();
                }
                CountDownLatch release = equipmentReleaseLatch;
                if (release != null) {
                    release.await(10, TimeUnit.SECONDS);
                }
                write(exchange, 200, equipmentJson(uuid, equipmentHatId));
                return;
            }
            if (path.startsWith("/v1/cosmetics/") && "GET".equals(exchange.getRequestMethod())) {
                String id = path.substring("/v1/cosmetics/".length());
                cosmeticRequests.incrementAndGet();
                CountDownLatch enter = cosmeticEnterLatch;
                if (enter != null) {
                    enter.countDown();
                }
                CountDownLatch release = cosmeticReleaseLatch;
                if (release != null) {
                    release.await(10, TimeUnit.SECONDS);
                }
                if (failFirstNCosmeticRequests.getAndUpdate(v -> Math.max(0, v - 1)) > 0) {
                    write(exchange, 500, "{\"error\":\"server_error\",\"message\":\"boom\"}");
                    return;
                }
                write(exchange, 200, cosmeticDetailJson(id, "Crown", Slot.HAT.wire));
                return;
            }
            write(exchange, 404, "{\"error\":\"not_found\",\"message\":\"not found\"}");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            write(exchange, 503, "{\"error\":\"interrupted\",\"message\":\"interrupted\"}");
        }
    }

    private String equipmentJson(String uuid, String hatId) {
        ObjectNode node = JSON.createObjectNode();
        node.put("playerUuid", uuid);
        node.put("playerName", "Player");
        node.putNull("updatedAt");
        ObjectNode slots = node.putObject("slots");
        for (Slot slot : Slot.values()) {
            if (slot == Slot.HAT && hatId != null) {
                slots.put(slot.wire, hatId);
            } else {
                slots.putNull(slot.wire);
            }
        }
        return node.toString();
    }

    private ObjectNode summaryJson(String id, String name, String slot) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", id);
        node.put("name", name);
        node.put("description", "Test cosmetic");
        node.put("slot", slot);
        ObjectNode author = node.putObject("author");
        author.put("uuid", "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        author.put("name", "Ada");
        node.put("elements", 1);
        node.put("triangles", 12);
        node.put("createdAt", "2026-10-26T00:00:00Z");
        node.put("href", "/v1/cosmetics/" + id);
        return node;
    }

    private String cosmeticDetailJson(String id, String name, String slot) throws IOException {
        ObjectNode detail = summaryJson(id, name, slot);
        String modelJson = """
                {"format":"cosmetics-model-1","textures":[{"name":"cloth","png":"data:image/png;base64,%s"}],"elements":[{"name":"brim","from":[2,8,2],"to":[14,10,14],"origin":[8,9,8],"rotation":[0,0,0],"faces":{"up":{"uv":[0,0,8,8],"texture":0}}}]}
                """.formatted(samplePngBase64);
        detail.set("model", JSON.readTree(modelJson));
        return detail.toString();
    }

    private static void write(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String createSamplePngBase64() throws IOException {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xFFFF3366);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", png));
        return Base64.getEncoder().encodeToString(png.toByteArray());
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }
}
