package dev.quarkos.cosmetics.gallery;

import dev.quarkos.cosmetics.config.ClientSettings;
import dev.quarkos.cosmetics.model.Slot;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Other players' equipped cosmetics, refreshed from the gallery about every two seconds. */
public final class EquipmentMirror {
    public static final int MAX_PLAYERS = 512;
    private static final Map<String, Holder> HOLDERS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Holder> eldest) {
            return size() > MAX_PLAYERS;
        }
    };

    private EquipmentMirror() {
    }

    public static Map<Slot, String> slots(UUID uuid) {
        if (uuid == null) {
            return Map.of();
        }
        String key = ClientSettings.hyphenate(uuid.toString());
        Holder holder = getOrCreate(key);
        long now = System.currentTimeMillis();
        boolean refresh = false;
        synchronized (holder) {
            if (!holder.inflight && now - holder.fetchedAt > 2000L) {
                holder.inflight = true;
                refresh = true;
            }
        }
        if (refresh) {
            GalleryWork.refreshEquipment(key);
        }
        return holder.slots;
    }

    public static void accept(String uuid, GalleryClient.Equipment equipment) {
        if (uuid == null || uuid.isBlank()) {
            return;
        }
        Holder holder = getOrCreate(uuid);
        EnumMap<Slot, String> next = new EnumMap<>(Slot.class);
        for (Slot slot : Slot.values()) {
            String id = equipment.id(slot);
            if (id != null && !id.isBlank()) {
                next.put(slot, id);
            }
        }
        synchronized (holder) {
            holder.slots = Map.copyOf(next);
            holder.fetchedAt = System.currentTimeMillis();
            holder.inflight = false;
        }
    }

    public static void failed(String uuid) {
        if (uuid == null) {
            return;
        }
        Holder holder;
        synchronized (HOLDERS) {
            holder = HOLDERS.get(uuid);
        }
        if (holder != null) {
            synchronized (holder) {
                holder.fetchedAt = System.currentTimeMillis();
                holder.inflight = false;
            }
        }
    }

    private static Holder getOrCreate(String key) {
        synchronized (HOLDERS) {
            Holder holder = HOLDERS.get(key);
            if (holder == null) {
                holder = new Holder();
                HOLDERS.put(key, holder);
            }
            return holder;
        }
    }

    static int size() {
        synchronized (HOLDERS) {
            return HOLDERS.size();
        }
    }

    static boolean contains(String uuid) {
        synchronized (HOLDERS) {
            return HOLDERS.containsKey(uuid);
        }
    }

    static void clear() {
        synchronized (HOLDERS) {
            HOLDERS.clear();
        }
    }

    private static final class Holder {
        private volatile Map<Slot, String> slots = Map.of();
        private volatile long fetchedAt;
        private volatile boolean inflight;
    }
}
