package dev.quarkos.cosmetics.render;

import com.mojang.blaze3d.platform.NativeImage;
import dev.quarkos.cosmetics.config.WardrobeScreen;
import dev.quarkos.cosmetics.model.CosmeticModel;
import dev.quarkos.cosmetics.model.Slot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public final class ModelLibrary {
    private static final Logger LOGGER = LoggerFactory.getLogger("quarkos_cosmetics");
    private static final Map<String, Resolved> GALLERY = new LinkedHashMap<>();
    private static final Set<Identifier> PACKED_STRIPS = new HashSet<>();
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final Object LOAD_LOCK = new Object();
    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "quarkos-catalog-loader");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile Snapshot snapshot = Snapshot.EMPTY;
    private static volatile CompletableFuture<Snapshot> inFlight;
    private static long inFlightGeneration = -1L;
    private static long notifiedGeneration = -1L;

    private record Snapshot(Map<String, Resolved> packed, List<PackedCatalog.Result> catalog, boolean loaded) {
        static final Snapshot EMPTY = new Snapshot(Map.of(), List.of(), false);
    }

    private ModelLibrary() {
    }

    public record Resolved(String id, String name, String description, Slot slot, CosmeticModel model,
                           Identifier texture, int width, int height, byte[] png, PackedCatalog.Item builtin) {
        public boolean blockato() {
            return builtin != null && builtin.entry().blockato();
        }

        boolean blockbench() {
            return builtin != null && builtin.blockbench() != null;
        }
    }

    public record ModelCheck(String id, String slot, boolean loaded, int cubes, String animation, String error) {
    }

    public static List<ModelCheck> modelChecks() {
        awaitLoaded();
        return snapshot.catalog().stream().map(result -> {
            PackedCatalog.Item item = result.item();
            if (item == null) {
                return new ModelCheck(result.id(), result.slot(), false, 0, "none", result.error());
            }
            boolean ready = switch (result.id()) {
                case Chick.ID -> Chick.modelReady();
                case JackOLanternMask.ID -> JackOLanternMask.modelReady();
                case PackedCatalog.KITE_WINGS -> KiteWings.modelReady();
                default -> true;
            };
            return new ModelCheck(result.id(), result.slot(), ready, item.cubes(), item.animation(),
                    ready ? null : "renderer could not load the model");
        }).toList();
    }

    public static boolean isLoading() {
        return !snapshot.loaded() && inFlight != null;
    }

    public static void preload() {
        if (snapshot.loaded() || inFlight != null) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return;
        }
        ResourceManager resources = minecraft.getResourceManager();
        preload(path -> {
            var resource = resources.getResource(location(path));
            return resource.isEmpty() ? null : resource.get().open();
        }, minecraft::execute, ModelLibrary::refreshWardrobeScreen);
    }

    static CompletableFuture<Snapshot> preload(PackedCatalog.Assets assets, Executor commitExecutor, Runnable onCommit) {
        final long gen;
        final CompletableFuture<Snapshot> future;
        synchronized (LOAD_LOCK) {
            if (snapshot.loaded()) {
                return CompletableFuture.completedFuture(snapshot);
            }
            if (inFlight != null) {
                return inFlight;
            }
            gen = GENERATION.get();
            future = new CompletableFuture<>();
            inFlight = future;
            inFlightGeneration = gen;
        }
        LOADER.execute(() -> {
            Snapshot built = loadSnapshot(assets);
            future.complete(built);
            commitExecutor.execute(() -> {
                if (commitOnClient(gen, built, future) && onCommit != null) {
                    onCommit.run();
                }
            });
        });
        return future;
    }

    public static void awaitLoaded() {
        while (!snapshot.loaded()) {
            preload();
            CompletableFuture<Snapshot> future;
            long gen;
            synchronized (LOAD_LOCK) {
                if (snapshot.loaded()) {
                    return;
                }
                future = inFlight;
                gen = inFlightGeneration;
            }
            if (future == null) {
                return;
            }
            Snapshot built = future.join();
            synchronized (LOAD_LOCK) {
                if (gen == GENERATION.get()) {
                    if (!snapshot.loaded()) {
                        snapshot = built;
                    }
                    if (inFlight == future) {
                        inFlight = null;
                        inFlightGeneration = -1L;
                    }
                    return;
                }
            }
        }
    }

    public static void clearPacked() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft != null) {
            var textures = minecraft.getTextureManager();
            PACKED_STRIPS.forEach(textures::release);
        }
        PACKED_STRIPS.clear();
        resetPacked();
        preload();
    }

    static void resetPacked() {
        synchronized (LOAD_LOCK) {
            GENERATION.incrementAndGet();
            snapshot = Snapshot.EMPTY;
            inFlight = null;
            inFlightGeneration = -1L;
        }
    }

    static Identifier location(String path) {
        return Identifier.fromNamespaceAndPath("quarkos_cosmetics", path);
    }

    public static List<Resolved> packed() {
        Snapshot current = currentSnapshot();
        return current.packed().isEmpty() ? List.of() : List.copyOf(current.packed().values());
    }

    public static Resolved packedById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        return currentSnapshot().packed().get(id);
    }

    public static Resolved resolve(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        Resolved packed = currentSnapshot().packed().get(id);
        if (packed != null) {
            return packed;
        }
        synchronized (GALLERY) {
            return GALLERY.get(id);
        }
    }

    public static void remember(String id, String name, String description, Slot slot, CosmeticModel model) {
        if (model.textures.isEmpty()) {
            return;
        }
        CosmeticModel.Texture texture = model.textures.get(0);
        Identifier location = Identifier.fromNamespaceAndPath("quarkos_cosmetics", "textures/gallery/" + id + ".png");
        register(location, texture.png());
        Resolved resolved = new Resolved(id, name, description, slot, model, location,
                texture.width(), texture.height(), texture.png(), null);
        synchronized (GALLERY) {
            GALLERY.put(id, resolved);
        }
    }

    private static Snapshot currentSnapshot() {
        Snapshot current = snapshot;
        if (!current.loaded()) {
            preload();
            current = snapshot;
        }
        return current;
    }

    private static boolean commitOnClient(long gen, Snapshot built, CompletableFuture<Snapshot> future) {
        synchronized (LOAD_LOCK) {
            if (gen != GENERATION.get()) {
                return false;
            }
            if (!snapshot.loaded()) {
                snapshot = built;
            }
            if (inFlight == future) {
                inFlight = null;
                inFlightGeneration = -1L;
            }
            if (notifiedGeneration == gen) {
                return false;
            }
            notifiedGeneration = gen;
            return true;
        }
    }

    private static void refreshWardrobeScreen() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return;
        }
        //? if >=26.3 {
        /*if (minecraft.gui.screen() instanceof WardrobeScreen wardrobe) {
        *///?} else {
        if (minecraft.screen instanceof WardrobeScreen wardrobe) {
        //?}
            wardrobe.rebuild();
        }
    }

    private static Snapshot loadSnapshot(PackedCatalog.Assets assets) {
        try {
            List<PackedCatalog.Result> results = PackedCatalog.load(assets);
            Map<String, Resolved> packed = new LinkedHashMap<>();
            for (PackedCatalog.Result result : results) {
                PackedCatalog.Item item = result.item();
                if (item == null) {
                    LOGGER.error("{} failed to load: {}", result.id(), result.error());
                    continue;
                }
                PackedCatalog.Entry entry = item.entry();
                PackedCatalog.Texture base = item.base();
                packed.put(entry.id(), new Resolved(entry.id(), entry.name(), entry.description(), entry.slot(),
                        item.packed(), location(base.path()), base.frames().width(), base.frames().height(), base.png(), item));
            }
            return new Snapshot(Collections.unmodifiableMap(packed), List.copyOf(results), true);
        } catch (IOException | RuntimeException ex) {
            LOGGER.error("Could not load the cosmetics catalog", ex);
            return new Snapshot(Map.of(), List.of(new PackedCatalog.Result("<catalog>", "none", null, ex.toString())), true);
        }
    }

    static Identifier blockbenchTexture(PackedCatalog.Texture texture, boolean legacy) {
        if (legacy || !texture.frames().usesStrip()) {
            return location(texture.path());
        }
        // GeckoLib replaces a resource texture with one frame. These UVs address the full strip.
        Identifier strip = location("dynamic/blockbench/" + texture.path());
        if (!PACKED_STRIPS.contains(strip)) {
            try {
                uploadTexture(strip, texture.png());
            } catch (IOException ex) {
                throw new IllegalStateException("Could not upload Blockbench strip " + texture.path(), ex);
            }
            PACKED_STRIPS.add(strip);
        }
        return strip;
    }

    public static void register(Identifier location, byte[] png) {
        try {
            uploadTexture(location, png);
        } catch (IOException ignored) {
            // The cosmetic stays invisible until a valid PNG arrives.
        }
    }

    private static void uploadTexture(Identifier location, byte[] png) throws IOException {
        NativeImage image = NativeImage.read(new java.io.ByteArrayInputStream(png));
        //? if >=1.21.11 {
        DynamicTexture texture = new DynamicTexture(() -> location.toString(), image);
        //?} else {
        DynamicTexture texture = new DynamicTexture(image);
        //?}
        Minecraft.getInstance().getTextureManager().register(location, texture);
    }

    public static List<Resolved> packed(Slot slot) {
        List<Resolved> list = new ArrayList<>();
        for (Resolved resolved : packed()) {
            if (resolved.slot == slot) {
                list.add(resolved);
            } else if (Chick.ID.equals(resolved.id) && Chick.isPerch(slot)) {
                list.add(resolved);
            }
        }
        return list;
    }
}
