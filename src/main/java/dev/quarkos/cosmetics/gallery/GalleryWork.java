package dev.quarkos.cosmetics.gallery;

import dev.quarkos.cosmetics.config.ClientSettings;
import dev.quarkos.cosmetics.config.WardrobeScreen;
import dev.quarkos.cosmetics.model.ModelException;
import dev.quarkos.cosmetics.model.Slot;
import dev.quarkos.cosmetics.render.Chick;
import dev.quarkos.cosmetics.render.ModelLibrary;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Gallery calls leave the client thread. The bearer token stays in memory.
 * The Minecraft access token is read only for the Mojang join step.
 */
public final class GalleryWork {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "quarkos-gallery");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService PREVIEW_EXEC = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "quarkos-gallery-preview");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService POLL_EXEC = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "quarkos-gallery-poll");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile String bearer;
    private static volatile String status = "Gallery idle.";
    private static volatile List<GalleryClient.Listed> browse = List.of();
    private static volatile SignInStatus signInStatus = SignInStatus.SIGNED_OUT;
    private static volatile BrowseView browseView = new BrowseView(null, BrowseStatus.IDLE);
    private static int reportIndex;
    private static final Set<String> PREVIEW_REQUESTS = new HashSet<>();
    private static final Set<String> INFLIGHT_MODELS = ConcurrentHashMap.newKeySet();

    /** Tests only: overridable client-thread and model-library hooks. */
    static volatile Consumer<Runnable> clientDispatcher = runnable -> Minecraft.getInstance().execute(runnable);
    static volatile Predicate<String> isModelResolved = id -> ModelLibrary.resolve(id) != null;
    static volatile Consumer<GalleryClient.Detail> modelRememberer = GalleryWork::remember;
    static volatile Runnable screenRefresher = GalleryWork::refreshWardrobeScreen;

    public enum SignInStatus { SIGNED_OUT, SIGNING_IN, SIGNED_IN, ERROR }

    public enum BrowseStatus { IDLE, LOADING, READY, ERROR }

    private record BrowseView(Slot slot, BrowseStatus status) {
    }

    private GalleryWork() {
    }

    public static String status() {
        return status;
    }

    public static List<GalleryClient.Listed> browse() {
        return browse;
    }

    public static boolean signedIn() {
        return bearer != null && !bearer.isBlank();
    }

    public static SignInStatus signInStatus() {
        return signInStatus;
    }

    public static BrowseStatus browseStatus(Slot slot) {
        BrowseView view = browseView;
        return view.slot() == slot ? view.status() : BrowseStatus.IDLE;
    }

    public static void dropSession() {
        bearer = null;
        signInStatus = SignInStatus.SIGNED_OUT;
    }

    public static void signIn() {
        Minecraft minecraft = Minecraft.getInstance();
        var user = minecraft.getUser();
        String name = user.getName();
        UUID profile = user.getProfileId();
        String accessToken = user.getAccessToken();
        status = "Signing in…";
        signInStatus = SignInStatus.SIGNING_IN;
        EXEC.execute(() -> {
            try {
                GalleryClient.Session session = client().signIn(name, accessToken, profile);
                onClient(() -> {
                    bearer = session.token();
                    ClientSettings settings = ClientSettings.get();
                    settings.uuid = session.uuid();
                    settings.playerName = session.name();
                    settings.save(minecraft.gameDirectory.toPath());
                    status = "Signed in as " + session.name() + ".";
                    signInStatus = SignInStatus.SIGNED_IN;
                    refreshScreen();
                });
            } catch (Exception ex) {
                fail(ex, () -> signInStatus = SignInStatus.ERROR);
            }
        });
    }

    public static void browse(Slot slot, String query) {
        BrowseView request = new BrowseView(slot, BrowseStatus.LOADING);
        browseView = request;
        PREVIEW_REQUESTS.clear();
        status = "Loading the gallery…";
        EXEC.execute(() -> {
            try {
                GalleryClient.Page page = client().list(query, slot, null, 20);
                onClient(() -> {
                    if (browseView != request) {
                        return;
                    }
                    browse = List.copyOf(page.items());
                    finishBrowse(request, BrowseStatus.READY);
                    status = browse.isEmpty() ? "Nothing published for this slot yet." : browse.size() + " gallery cosmetics.";
                    refreshScreen();
                });
            } catch (Exception ex) {
                fail(ex, () -> finishBrowse(request, BrowseStatus.ERROR));
            }
        });
    }

    /** The listing contains only metadata. Fetch a model when its card becomes visible. */
    public static void loadPreview(String id) {
        BrowseView view = browseView;
        if (view.status() != BrowseStatus.READY || ModelLibrary.resolve(id) != null || !PREVIEW_REQUESTS.add(id)) {
            return;
        }
        String url = ClientSettings.get().galleryUrl;
        PREVIEW_EXEC.execute(() -> {
            // Requests queued for an old search can be skipped before opening a connection.
            if (browseView != view) {
                return;
            }
            try {
                GalleryClient.Detail detail = new GalleryClient(url).cosmetic(id);
                onClient(() -> {
                    if (url.equals(ClientSettings.get().galleryUrl) && ModelLibrary.resolve(id) == null) {
                        remember(detail);
                        refreshScreen();
                    }
                });
            } catch (Exception ignored) {
                // The slot icon stays until the gallery is searched again.
            }
        });
    }

    private static void finishBrowse(BrowseView request, BrowseStatus status) {
        if (browseView == request) {
            browseView = new BrowseView(request.slot(), status);
        }
    }

    public static void equip(Slot slot, String cosmeticId) {
        if (!signedIn()) {
            status = "Sign in before equipping a gallery cosmetic.";
            refreshScreen();
            return;
        }
        String token = bearer;
        EXEC.execute(() -> {
            try {
                GalleryClient client = client();
                client.equip(token, slot, cosmeticId);
                GalleryClient.Detail detail = client.cosmetic(cosmeticId);
                onClient(() -> {
                    remember(detail);
                    ClientSettings.get().equip(slot, cosmeticId);
                    save();
                    status = "Equipped " + detail.listed().name() + ".";
                    refreshScreen();
                });
            } catch (Exception ex) {
                fail(ex);
            }
        });
    }

    public static void clear(Slot slot) {
        ClientSettings.get().equip(slot, "");
        save();
        if (!signedIn()) {
            status = "Cleared " + slot.wire + ".";
            refreshScreen();
            return;
        }
        String token = bearer;
        EXEC.execute(() -> {
            try {
                client().equip(token, slot, null);
                onClient(() -> {
                    status = "Cleared " + slot.wire + ".";
                    refreshScreen();
                });
            } catch (Exception ex) {
                fail(ex);
            }
        });
    }

    public static void publishPacked(String packedId) {
        if (!signedIn()) {
            status = "Sign in before publishing.";
            refreshScreen();
            return;
        }
        ModelLibrary.Resolved resolved = ModelLibrary.resolve(packedId);
        if (resolved == null || resolved.png() == null) {
            status = "Equip a packed cosmetic before publishing.";
            refreshScreen();
            return;
        }
        final String body;
        try {
            body = resolved.model().publishBody(resolved.name(), resolved.description(), resolved.slot(), "texture", resolved.png());
        } catch (ModelException ex) {
            status = ex.getMessage();
            refreshScreen();
            return;
        }
        String token = bearer;
        Slot slot = resolved.slot();
        EXEC.execute(() -> {
            try {
                GalleryClient client = client();
                GalleryClient.Listed listed = client.publish(token, body);
                client.equip(token, slot, listed.id());
                GalleryClient.Detail detail = client.cosmetic(listed.id());
                onClient(() -> {
                    remember(detail);
                    ClientSettings.get().equip(slot, listed.id());
                    save();
                    status = "Published " + listed.name() + ".";
                    browse(slot, "");
                });
            } catch (Exception ex) {
                fail(ex);
            }
        });
    }

    public static void report(String cosmeticId) {
        if (cosmeticId == null || cosmeticId.isBlank()) {
            status = "Select a gallery cosmetic to report.";
            refreshScreen();
            return;
        }
        if (!signedIn()) {
            status = "Sign in before reporting.";
            refreshScreen();
            return;
        }
        String[] reasons = {"spam", "stolen", "inappropriate", "malicious", "other"};
        String reason = reasons[reportIndex % reasons.length];
        reportIndex++;
        String token = bearer;
        EXEC.execute(() -> {
            try {
                GalleryClient.Report report = client().report(token, cosmeticId, reason, "Reported from the wardrobe.");
                onClient(() -> {
                    status = "Report " + report.status() + " (" + reason + ").";
                    refreshScreen();
                });
            } catch (Exception ex) {
                fail(ex);
            }
        });
    }

    /** Publishes the one chick into the perch slot when signed in. The slot is the sync field. */
    public static void syncChick(Slot perch) {
        if (!Chick.isPerch(perch)) {
            return;
        }
        ClientSettings settings = ClientSettings.get();
        settings.setChickPerch(perch);
        save();
        if (!signedIn()) {
            status = "Chick on " + perch.wire + ".";
            refreshScreen();
            return;
        }
        String token = bearer;
        EXEC.execute(() -> {
            try {
                GalleryClient client = client();
                String id = settings.chickGallery.get(perch);
                if (id == null || id.isBlank()) {
                    ModelLibrary.Resolved resolved = ModelLibrary.resolve(Chick.ID);
                    if (resolved == null || resolved.png() == null) {
                        throw new GalleryException(400, "validation_failed", "The chick model is not loaded.");
                    }
                    String body = resolved.model().publishBody(resolved.name(), resolved.description(), perch, "texture", resolved.png());
                    id = client.publish(token, body).id();
                    settings.chickGallery.put(perch, id);
                }
                GalleryClient.Equipment wearing = client.equip(token, perch, id);
                for (Slot other : Slot.values()) {
                    String otherChick = settings.chickGallery.get(other);
                    if (other != perch && otherChick != null && otherChick.equals(wearing.id(other))) {
                        client.equip(token, other, null);
                    }
                }
                GalleryClient.Detail detail = client.cosmetic(id);
                String equippedId = id;
                onClient(() -> {
                    remember(detail);
                    if (ClientSettings.get() != settings || !perch.wire.equals(settings.chickPerch)
                            || !Chick.ID.equals(settings.equippedId(perch))) {
                        return;
                    }
                    settings.equip(perch, equippedId);
                    save();
                    status = "Chick on " + perch.wire + ".";
                    refreshScreen();
                });
            } catch (Exception ex) {
                fail(ex);
            }
        });
    }

    public static void refreshEquipment(String uuid) {
        POLL_EXEC.execute(() -> {
            try {
                GalleryClient.Equipment equipment = client().equipment(uuid);
                onClient(() -> {
                    EquipmentMirror.accept(uuid, equipment);
                    for (Slot slot : Slot.values()) {
                        String id = equipment.id(slot);
                        if (id != null && !id.isBlank() && !isModelResolved.test(id)) {
                            fetchModel(id);
                        }
                    }
                });
            } catch (Exception ex) {
                onClient(() -> EquipmentMirror.failed(uuid));
            }
        });
    }

    static void fetchModel(String id) {
        if (id == null || id.isBlank() || isModelResolved.test(id) || !INFLIGHT_MODELS.add(id)) {
            return;
        }
        boolean submitted = false;
        try {
            POLL_EXEC.execute(() -> {
                boolean handedOff = false;
                try {
                    if (isModelResolved.test(id)) {
                        return;
                    }
                    GalleryClient.Detail detail = client().cosmetic(id);
                    onClient(() -> {
                        try {
                            modelRememberer.accept(detail);
                        } finally {
                            INFLIGHT_MODELS.remove(id);
                        }
                    });
                    handedOff = true;
                } catch (Exception ignored) {
                    // A missing model leaves that slot empty until the next refresh.
                } finally {
                    if (!handedOff) {
                        INFLIGHT_MODELS.remove(id);
                    }
                }
            });
            submitted = true;
        } finally {
            if (!submitted) {
                INFLIGHT_MODELS.remove(id);
            }
        }
    }

    static boolean isModelFetchInFlight(String id) {
        return INFLIGHT_MODELS.contains(id);
    }

    static void resetForTests() {
        INFLIGHT_MODELS.clear();
        PREVIEW_REQUESTS.clear();
        browse = List.of();
        browseView = new BrowseView(null, BrowseStatus.IDLE);
        status = "Gallery idle.";
        clientDispatcher = runnable -> Minecraft.getInstance().execute(runnable);
        isModelResolved = id -> ModelLibrary.resolve(id) != null;
        modelRememberer = GalleryWork::remember;
        screenRefresher = GalleryWork::refreshWardrobeScreen;
    }

    private static void remember(GalleryClient.Detail detail) {
        Slot slot = Slot.parse(detail.listed().slot()).orElse(null);
        if (slot == null) {
            return;
        }
        ModelLibrary.remember(detail.listed().id(), detail.listed().name(), detail.listed().description(), slot, detail.model());
    }

    private static GalleryClient client() {
        return new GalleryClient(ClientSettings.get().galleryUrl);
    }

    private static void save() {
        Minecraft minecraft = Minecraft.getInstance();
        ClientSettings.get().save(minecraft.gameDirectory.toPath());
    }

    private static void fail(Exception ex) {
        fail(ex, () -> {});
    }

    private static void fail(Exception ex, Runnable updateView) {
        String message = ex instanceof GalleryException gallery ? gallery.getMessage() : "The gallery request failed.";
        if (message == null || message.toLowerCase(java.util.Locale.ROOT).contains("accesstoken")) {
            message = "The gallery request failed.";
        }
        String text = message;
        onClient(() -> {
            updateView.run();
            status = text;
            refreshScreen();
        });
    }

    private static void onClient(Runnable runnable) {
        clientDispatcher.accept(runnable);
    }

    private static void refreshScreen() {
        screenRefresher.run();
    }

    private static void refreshWardrobeScreen() {
        Minecraft minecraft = Minecraft.getInstance();
        //? if >=26.3 {
        /*if (minecraft.gui.screen() instanceof WardrobeScreen wardrobe) {
        *///?} else {
        if (minecraft.screen instanceof WardrobeScreen wardrobe) {
        //?}
            wardrobe.rebuild();
        }
    }
}
