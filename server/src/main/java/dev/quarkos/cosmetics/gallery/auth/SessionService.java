package dev.quarkos.cosmetics.gallery.auth;

import com.fasterxml.jackson.databind.JsonNode;
import dev.quarkos.cosmetics.gallery.ApiException;
import dev.quarkos.cosmetics.gallery.Ids;
import dev.quarkos.cosmetics.gallery.store.GalleryStore;
import dev.quarkos.cosmetics.gallery.store.StoredSession;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Issues a one-time serverId and trades a confirmed Mojang join for a gallery session.
 * A serverId this process did not issue is rejected. The Minecraft access token is never accepted.
 */
public final class SessionService {
    static final int MAX_REDEEMED_CHALLENGES = 10_000;
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int HMAC_KEY_BYTES = 32;
    private static final int PAYLOAD_BYTES = 8;
    private static final int TAG_BYTES = 8;
    private static final int TOKEN_BYTES = PAYLOAD_BYTES + TAG_BYTES;
    private static final Set<String> SESSION_FIELDS = Set.of("username", "serverId");

    private final GalleryStore store;
    private final MojangSessions mojang;
    private final Clock clock;
    private final Duration sessionTtl;
    private final Duration challengeTtl;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec hmacKey;
    private final Map<String, Instant> redeemed = new ConcurrentHashMap<>();

    public SessionService(GalleryStore store, MojangSessions mojang, Clock clock, Duration sessionTtl, Duration challengeTtl) {
        this.store = store;
        this.mojang = mojang;
        this.clock = clock;
        this.sessionTtl = sessionTtl;
        this.challengeTtl = challengeTtl;
        byte[] keyBytes = new byte[HMAC_KEY_BYTES];
        this.random.nextBytes(keyBytes);
        this.hmacKey = new SecretKeySpec(keyBytes, HMAC_ALGORITHM);
    }

    public Map<String, Object> issueChallenge() {
        Instant expiresAt = now().plus(challengeTtl).truncatedTo(ChronoUnit.SECONDS);
        long expiryEpoch = expiresAt.getEpochSecond();
        if (expiryEpoch < 0 || expiryEpoch > 0xFFFFFFFFL) {
            throw new IllegalStateException("Challenge expiry is outside the 32-bit unsigned epoch range.");
        }
        byte[] payload = new byte[PAYLOAD_BYTES];
        payload[0] = (byte) (expiryEpoch >>> 24);
        payload[1] = (byte) (expiryEpoch >>> 16);
        payload[2] = (byte) (expiryEpoch >>> 8);
        payload[3] = (byte) expiryEpoch;
        byte[] nonce = new byte[4];
        random.nextBytes(nonce);
        System.arraycopy(nonce, 0, payload, 4, 4);

        byte[] tag = hmacTag(payload);
        byte[] token = new byte[TOKEN_BYTES];
        System.arraycopy(payload, 0, token, 0, PAYLOAD_BYTES);
        System.arraycopy(tag, 0, token, PAYLOAD_BYTES, TAG_BYTES);
        String serverId = HexFormat.of().formatHex(token);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverId", serverId);
        body.put("expiresAt", expiresAt.toString());
        body.put("mojangJoinUrl", "https://sessionserver.mojang.com/session/minecraft/join");
        return body;
    }

    public Map<String, Object> complete(JsonNode body) throws IOException {
        if (body == null || !body.isObject()) {
            throw new ApiException(400, "validation_failed", "Sign-in requires a JSON object with username and serverId.");
        }
        rejectForeignFields(body);
        String username = text(body, "username");
        String serverId = text(body, "serverId");
        if (!Ids.USERNAME.matcher(username).matches()) {
            throw new ApiException(400, "validation_failed", "Username must be 3 to 16 letters, digits, or underscores.");
        }
        if (!Ids.SERVER_ID.matcher(serverId).matches()) {
            throw new ApiException(400, "unknown_server_id",
                    "This serverId was not issued here. Request one from this service. Do not reuse another service's serverId.");
        }
        byte[] token = HexFormat.of().parseHex(serverId);
        byte[] payload = Arrays.copyOfRange(token, 0, PAYLOAD_BYTES);
        byte[] actualTag = Arrays.copyOfRange(token, PAYLOAD_BYTES, TOKEN_BYTES);
        byte[] expectedTag = hmacTag(payload);
        if (!MessageDigest.isEqual(expectedTag, actualTag)) {
            throw new ApiException(400, "unknown_server_id",
                    "This serverId is not an open challenge from this service.");
        }
        long expiryEpoch = ((long) (payload[0] & 0xFF) << 24)
                | ((long) (payload[1] & 0xFF) << 16)
                | ((long) (payload[2] & 0xFF) << 8)
                | ((long) (payload[3] & 0xFF));
        Instant expiry = Instant.ofEpochSecond(expiryEpoch);
        if (!expiry.isAfter(now())) {
            throw new ApiException(400, "expired_server_id", "That serverId expired. Request another.");
        }
        sweep();
        if (redeemed.containsKey(serverId)) {
            throw new ApiException(400, "unknown_server_id", "This serverId was already used.");
        }
        Optional<MojangSessions.Profile> profile = mojang.hasJoined(username, serverId);
        if (profile.isEmpty()) {
            throw new ApiException(401, "unauthorized",
                    "Mojang did not confirm that join. Call sessionserver join from the game, then try this serverId again.");
        }
        MojangSessions.Profile confirmed = profile.get();
        if (!username.equalsIgnoreCase(confirmed.name())) {
            throw new ApiException(401, "unauthorized", "Mojang confirmed a different player than the username sent here.");
        }
        sweep();
        if (redeemed.containsKey(serverId)) {
            throw new ApiException(400, "unknown_server_id", "This serverId was already used.");
        }
        if (redeemed.size() >= MAX_REDEEMED_CHALLENGES) {
            throw new ApiException(429, "too_many_challenges", "Too many sign-in completions in progress. Try again shortly.");
        }
        if (redeemed.putIfAbsent(serverId, expiry) != null) {
            throw new ApiException(400, "unknown_server_id", "This serverId was already used.");
        }
        String uuid = Ids.hyphenateMojangId(confirmed.id());
        Instant sessionExpiry = now().plus(sessionTtl);
        StoredSession session = store.createSession(uuid, confirmed.name(), sessionExpiry);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("token", session.token());
        response.put("tokenType", "Bearer");
        response.put("uuid", session.uuid());
        response.put("name", session.name());
        response.put("expiresAt", session.expiresAt());
        return response;
    }

    public StoredSession require(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new ApiException(401, "unauthorized", "Sign in with a gallery session.");
        }
        String token = authorization.substring("Bearer ".length());
        if (!token.equals(token.trim()) || !token.matches("[A-Za-z0-9_-]{20,128}")) {
            throw new ApiException(401, "unauthorized", "Sign in with a gallery session.");
        }
        StoredSession session = store.findSession(token, now()).orElseThrow(
                () -> new ApiException(401, "unauthorized", "That gallery session is missing or expired."));
        return session;
    }

    public Map<String, Object> whoami(StoredSession session) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uuid", session.uuid());
        body.put("name", session.name());
        body.put("expiresAt", session.expiresAt());
        return body;
    }

    public Map<String, Object> signOut(StoredSession session) {
        store.deleteSession(session.token());
        return Map.of("status", "signed_out");
    }

    private void rejectForeignFields(JsonNode body) {
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if ("accessToken".equals(name) || "access_token".equals(name) || "password".equals(name)) {
                throw new ApiException(400, "access_token_rejected",
                        "Send the Minecraft access token only to sessionserver join. This service does not accept or store it.");
            }
            if (!SESSION_FIELDS.contains(name)) {
                throw new ApiException(400, "validation_failed", "Unknown field.");
            }
        }
    }

    private static String text(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isTextual()) {
            throw new ApiException(400, "validation_failed", field + " is required.");
        }
        return node.asText();
    }

    private byte[] hmacTag(byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(hmacKey);
            byte[] full = mac.doFinal(payload);
            return Arrays.copyOf(full, TAG_BYTES);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable.", ex);
        }
    }

    private void sweep() {
        Instant current = now();
        redeemed.entrySet().removeIf(entry -> !entry.getValue().isAfter(current));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }
}
