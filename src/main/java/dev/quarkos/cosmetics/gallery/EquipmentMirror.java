package dev.quarkos.cosmetics.gallery;

import dev.quarkos.cosmetics.config.ClientSettings;
import dev.quarkos.cosmetics.model.Slot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Other players' equipped cosmetics, refreshed from the gallery about every two seconds. */
public final class EquipmentMirror {
    static final long BASE_INTERVAL_MS = 2_000L;
    static final long MAX_BACKOFF_MS = 60_000L;
    static final long STALE_TTL_MS = 60_000L;
    static final long EVICT_SWEEP_INTERVAL_MS = 10_000L;
    static final int MAX_HOLDERS = 256;

    private static final ConcurrentHashMap<String, Holder> HOLDERS = new ConcurrentHashMap<>();
    private static final AtomicLong LAST_EVICT_AT = new AtomicLong(Long.MIN_VALUE);

    /** Tests only: overridable clock and refresh hook. */
    static volatile LongSupplier clock = System::currentTimeMillis;
    static volatile Consumer<String> refresher = GalleryWork::refreshEquipment;

    private EquipmentMirror() {
    }

    public static Map<Slot, String> slots(UUID uuid) {
        if (uuid == null) {
            return Map.of();
        }
        String key = ClientSettings.hyphenate(uuid.toString());
        long now = clock.getAsLong();
        Holder holder = HOLDERS.computeIfAbsent(key, ignored -> new Holder(now));
        holder.lastSeenAt = now;
        maybeEvict(now, key);
        boolean shouldRefresh = false;
        synchronized (holder) {
            if (!holder.inflight && now >= holder.nextFetchAt) {
                holder.inflight = true;
                shouldRefresh = true;
            }
        }
        if (shouldRefresh) {
            try {
                refresher.accept(key);
            } catch (RuntimeException ex) {
                synchronized (holder) {
                    holder.inflight = false;
                }
                throw ex;
            }
        }
        return holder.slots;
    }

    public static void accept(String uuid, GalleryClient.Equipment equipment) {
        long now = clock.getAsLong();
        Holder holder = HOLDERS.computeIfAbsent(uuid, ignored -> new Holder(now));
        EnumMap<Slot, String> next = new EnumMap<>(Slot.class);
        for (Slot slot : Slot.values()) {
            String id = equipment.id(slot);
            if (id != null && !id.isBlank()) {
                next.put(slot, id);
            }
        }
        synchronized (holder) {
            holder.slots = Map.copyOf(next);
            holder.failures = 0;
            holder.nextFetchAt = now + BASE_INTERVAL_MS;
            holder.inflight = false;
        }
    }

    public static void failed(String uuid) {
        Holder holder = HOLDERS.get(uuid);
        if (holder != null) {
            long now = clock.getAsLong();
            synchronized (holder) {
                holder.failures++;
                int shift = Math.min(holder.failures - 1, 5);
                long backoff = Math.min(MAX_BACKOFF_MS, BASE_INTERVAL_MS << shift);
                holder.nextFetchAt = now + backoff;
                holder.inflight = false;
            }
        }
    }

    private static void maybeEvict(long now, String activeKey) {
        boolean overCap = HOLDERS.size() > MAX_HOLDERS;
        long prev = LAST_EVICT_AT.get();
        if (!overCap && prev != Long.MIN_VALUE && now - prev < EVICT_SWEEP_INTERVAL_MS) {
            return;
        }
        if (!overCap && !LAST_EVICT_AT.compareAndSet(prev, now)) {
            return;
        }
        if (overCap) {
            LAST_EVICT_AT.set(now);
        }
        for (Map.Entry<String, Holder> entry : HOLDERS.entrySet()) {
            Holder holder = entry.getValue();
            if (now - holder.lastSeenAt > STALE_TTL_MS) {
                HOLDERS.remove(entry.getKey(), holder);
            }
        }
        int excess = HOLDERS.size() - MAX_HOLDERS;
        if (excess <= 0) {
            return;
        }
        List<EvictCandidate> candidates = new ArrayList<>(HOLDERS.size());
        for (Map.Entry<String, Holder> entry : HOLDERS.entrySet()) {
            if (!entry.getKey().equals(activeKey)) {
                Holder holder = entry.getValue();
                candidates.add(new EvictCandidate(entry.getKey(), holder, holder.lastSeenAt));
            }
        }
        candidates.sort(Comparator.comparingLong(EvictCandidate::lastSeenAt));
        int removed = 0;
        for (EvictCandidate candidate : candidates) {
            if (removed >= excess) {
                break;
            }
            if (HOLDERS.remove(candidate.key, candidate.holder)) {
                removed++;
            }
        }
    }

    static void resetForTests() {
        HOLDERS.clear();
        LAST_EVICT_AT.set(Long.MIN_VALUE);
        clock = System::currentTimeMillis;
        refresher = GalleryWork::refreshEquipment;
    }

    static int size() {
        return HOLDERS.size();
    }

    static boolean contains(String key) {
        return HOLDERS.containsKey(key);
    }

    static int consecutiveFailures(String key) {
        Holder holder = HOLDERS.get(key);
        if (holder == null) {
            return 0;
        }
        synchronized (holder) {
            return holder.failures;
        }
    }

    static long nextFetchAt(String key) {
        Holder holder = HOLDERS.get(key);
        if (holder == null) {
            return Long.MIN_VALUE;
        }
        synchronized (holder) {
            return holder.nextFetchAt;
        }
    }

    private record EvictCandidate(String key, Holder holder, long lastSeenAt) {
    }

    private static final class Holder {
        private volatile Map<Slot, String> slots = Map.of();
        private volatile long lastSeenAt;
        private long nextFetchAt = Long.MIN_VALUE;
        private int failures;
        private boolean inflight;

        private Holder(long now) {
            this.lastSeenAt = now;
        }
    }
}
