package dev.quarkos.cosmetics.gallery.store;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.quarkos.cosmetics.gallery.Jsons;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * File store keyed by cosmetic id, session token hash, and player UUID.
 * A later shared backend can replace this class without changing the HTTP API.
 */
public final class GalleryStore {
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS = PosixFilePermissions.fromString("rw-------");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-f]{64}");

    public record CreatedSession(String token, StoredSession session) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PersistedSession(String uuid, String name, String expiresAt) {
    }

    private final Path root;
    private final Jsons json;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Object lock = new Object();

    public GalleryStore(Path root, Jsons json) throws IOException {
        this(root, json, Clock.systemUTC());
    }

    public GalleryStore(Path root, Jsons json, Clock clock) throws IOException {
        this.root = root;
        this.json = json;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        Files.createDirectories(root.resolve("cosmetics"));
        Files.createDirectories(root.resolve("equipment"));
        createOwnerOnlyDirectory(root.resolve("sessions"));
        Files.createDirectories(root.resolve("reports"));
        sweepExpiredSessions(this.clock.instant());
    }

    public CreatedSession createSession(String uuid, String name, Instant expiresAt) {
        synchronized (lock) {
            sweepExpiredSessionsUnlocked(clock.instant());
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            String tokenHash = hashToken(token);
            String expiresAtText = expiresAt.toString();
            PersistedSession persisted = new PersistedSession(uuid, name, expiresAtText);
            write(sessionPathByHash(tokenHash), persisted, true);
            StoredSession session = new StoredSession(tokenHash, uuid, name, expiresAtText);
            return new CreatedSession(token, session);
        }
    }

    public Optional<StoredSession> findSession(String token, Instant now) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String tokenHash = hashToken(token);
        synchronized (lock) {
            Path path = sessionPathByHash(tokenHash);
            if (!Files.isRegularFile(path)) {
                return Optional.empty();
            }
            PersistedSession persisted = read(path, PersistedSession.class);
            if (persisted == null || persisted.expiresAt() == null) {
                return Optional.empty();
            }
            Instant expiresAt;
            try {
                expiresAt = Instant.parse(persisted.expiresAt());
            } catch (DateTimeParseException ex) {
                return Optional.empty();
            }
            if (!expiresAt.isAfter(now)) {
                delete(path);
                return Optional.empty();
            }
            return Optional.of(new StoredSession(tokenHash, persisted.uuid(), persisted.name(), persisted.expiresAt()));
        }
    }

    public void deleteSession(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        deleteSessionByHash(hashToken(token));
    }

    public void deleteSessionByHash(String tokenHash) {
        if (tokenHash == null || !SHA256_HEX.matcher(tokenHash).matches()) {
            return;
        }
        synchronized (lock) {
            delete(sessionPathByHash(tokenHash));
        }
    }

    public int sweepExpiredSessions(Instant now) {
        synchronized (lock) {
            return sweepExpiredSessionsUnlocked(now);
        }
    }

    private int sweepExpiredSessionsUnlocked(Instant now) {
        Path sessionsDir = root.resolve("sessions");
        if (!Files.isDirectory(sessionsDir)) {
            return 0;
        }
        int removed = 0;
        try (Stream<Path> files = Files.list(sessionsDir)) {
            for (Path path : files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .toList()) {
                PersistedSession persisted = read(path, PersistedSession.class);
                if (persisted == null || persisted.expiresAt() == null) {
                    continue;
                }
                Instant expiresAt;
                try {
                    expiresAt = Instant.parse(persisted.expiresAt());
                } catch (DateTimeParseException ex) {
                    continue;
                }
                if (!expiresAt.isAfter(now)) {
                    delete(path);
                    removed++;
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Could not sweep sessions.", ex);
        }
        return removed;
    }

    private Path sessionPathByHash(String tokenHash) {
        return root.resolve("sessions").resolve(tokenHash + ".json");
    }

    static String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable.", ex);
        }
    }

    private static void createOwnerOnlyDirectory(Path dir) throws IOException {
        Files.createDirectories(dir.getParent());
        if (!Files.exists(dir)) {
            try {
                Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMS));
            } catch (UnsupportedOperationException ex) {
                Files.createDirectories(dir);
            } catch (FileAlreadyExistsException ignored) {
                // Created concurrently; enforce permissions below.
            }
        }
        setPosixPermissions(dir, OWNER_DIR_PERMS);
    }

    private static void setPosixPermissions(Path path, Set<PosixFilePermission> permissions) throws IOException {
        try {
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g. Windows).
        }
    }

    public void saveCosmetic(StoredCosmetic cosmetic) {
        synchronized (lock) {
            write(cosmeticPath(cosmetic.id()), cosmetic);
        }
    }

    public Optional<StoredCosmetic> findCosmetic(String id) {
        synchronized (lock) {
            Path path = cosmeticPath(id);
            if (!Files.isRegularFile(path)) {
                return Optional.empty();
            }
            return Optional.ofNullable(read(path, StoredCosmetic.class));
        }
    }

    public List<StoredCosmetic> allCosmetics() {
        synchronized (lock) {
            List<StoredCosmetic> found = new ArrayList<>();
            try (Stream<Path> files = Files.list(root.resolve("cosmetics"))) {
                files.filter(path -> path.getFileName().toString().endsWith(".json")).forEach(path -> {
                    StoredCosmetic cosmetic = read(path, StoredCosmetic.class);
                    if (cosmetic != null) {
                        found.add(cosmetic);
                    }
                });
            } catch (IOException ex) {
                throw new IllegalStateException("Could not list cosmetics.", ex);
            }
            found.sort(Comparator.comparing(StoredCosmetic::createdAt).reversed().thenComparing(StoredCosmetic::id));
            return found;
        }
    }

    public int countByAuthor(String uuid, boolean publicOnly) {
        synchronized (lock) {
            int count = 0;
            for (StoredCosmetic cosmetic : allCosmeticsUnlocked()) {
                if (uuid.equals(cosmetic.authorUuid()) && (!publicOnly || "public".equals(cosmetic.status()))) {
                    count++;
                }
            }
            return count;
        }
    }

    public void saveEquipment(StoredEquipment equipment) {
        synchronized (lock) {
            write(root.resolve("equipment").resolve(equipment.playerUuid() + ".json"), equipment);
        }
    }

    public Optional<StoredEquipment> findEquipment(String uuid) {
        synchronized (lock) {
            Path path = root.resolve("equipment").resolve(uuid + ".json");
            if (!Files.isRegularFile(path)) {
                return Optional.empty();
            }
            return Optional.ofNullable(read(path, StoredEquipment.class));
        }
    }

    public List<StoredReport> reports(String cosmeticId) {
        synchronized (lock) {
            return readReports(cosmeticId);
        }
    }

    /** @return false when this player already reported the cosmetic */
    public boolean addReport(String cosmeticId, StoredReport report) {
        synchronized (lock) {
            List<StoredReport> reports = new ArrayList<>(readReports(cosmeticId));
            for (StoredReport existing : reports) {
                if (report.reporterUuid().equals(existing.reporterUuid())) {
                    return false;
                }
            }
            reports.add(report);
            write(root.resolve("reports").resolve(cosmeticId + ".json"), reports);
            return true;
        }
    }

    public void clearEquipped(String cosmeticId) {
        synchronized (lock) {
            try (Stream<Path> files = Files.list(root.resolve("equipment"))) {
                files.filter(path -> path.getFileName().toString().endsWith(".json")).forEach(path -> {
                    StoredEquipment equipment = read(path, StoredEquipment.class);
                    if (equipment == null || equipment.slots() == null) {
                        return;
                    }
                    Map<String, String> slots = new LinkedHashMap<>(equipment.slots());
                    boolean changed = false;
                    for (Map.Entry<String, String> entry : slots.entrySet()) {
                        if (cosmeticId.equals(entry.getValue())) {
                            entry.setValue(null);
                            changed = true;
                        }
                    }
                    if (changed) {
                        write(path, new StoredEquipment(equipment.playerUuid(), equipment.playerName(), slots, equipment.updatedAt()));
                    }
                });
            } catch (IOException ex) {
                throw new IllegalStateException("Could not update equipment.", ex);
            }
        }
    }

    public void stripModel(StoredCosmetic cosmetic) {
        synchronized (lock) {
            ObjectNode empty = json.object();
            StoredCosmetic stripped = new StoredCosmetic(
                    cosmetic.id(),
                    cosmetic.name(),
                    cosmetic.description(),
                    cosmetic.slot(),
                    cosmetic.authorUuid(),
                    cosmetic.authorName(),
                    0,
                    0,
                    cosmetic.status(),
                    cosmetic.takedownBy(),
                    cosmetic.createdAt(),
                    empty
            );
            write(cosmeticPath(cosmetic.id()), stripped);
        }
    }

    private List<StoredCosmetic> allCosmeticsUnlocked() {
        List<StoredCosmetic> found = new ArrayList<>();
        try (Stream<Path> files = Files.list(root.resolve("cosmetics"))) {
            files.filter(path -> path.getFileName().toString().endsWith(".json")).forEach(path -> {
                StoredCosmetic cosmetic = read(path, StoredCosmetic.class);
                if (cosmetic != null) {
                    found.add(cosmetic);
                }
            });
        } catch (IOException ex) {
            throw new IllegalStateException("Could not list cosmetics.", ex);
        }
        return found;
    }

    private List<StoredReport> readReports(String cosmeticId) {
        Path path = root.resolve("reports").resolve(cosmeticId + ".json");
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        try {
            JsonNode node = json.mapper().readTree(path.toFile());
            if (node == null || !node.isArray()) {
                return List.of();
            }
            List<StoredReport> reports = new ArrayList<>();
            for (JsonNode item : node) {
                reports.add(json.mapper().convertValue(item, StoredReport.class));
            }
            return reports;
        } catch (IOException ex) {
            return List.of();
        }
    }

    private Path cosmeticPath(String id) {
        return root.resolve("cosmetics").resolve(id + ".json");
    }

    private void write(Path path, Object value) {
        write(path, value, false);
    }

    private void write(Path path, Object value, boolean ownerOnly) {
        Path tmp = null;
        boolean moved = false;
        try {
            if (ownerOnly) {
                try {
                    tmp = Files.createTempFile(path.getParent(), path.getFileName().toString() + ".", ".tmp",
                            PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMS));
                } catch (UnsupportedOperationException ex) {
                    tmp = Files.createTempFile(path.getParent(), path.getFileName().toString() + ".", ".tmp");
                }
            } else {
                tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
            }
            Files.write(tmp, json.write(value));
            if (ownerOnly) {
                setPosixPermissions(tmp, OWNER_FILE_PERMS);
            }
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomic) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } catch (IOException ex) {
            throw new IllegalStateException("Could not write " + path.getFileName(), ex);
        } finally {
            if (!moved && tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort cleanup of temp file.
                }
            }
        }
    }

    private <T> T read(Path path, Class<T> type) {
        try {
            return json.mapper().readValue(path.toFile(), type);
        } catch (IOException ex) {
            System.err.println("Skipping unreadable gallery file " + path.getFileName());
            return null;
        }
    }

    private void delete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not delete " + path.getFileName(), ex);
        }
    }
}
