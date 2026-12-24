package dev.quarkos.cosmetics.config;

import dev.quarkos.cosmetics.model.Slot;
import dev.quarkos.cosmetics.model.Worn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientSettingsTest {
    @TempDir
    Path gameDir;

    @Test
    void stripsSecretsAndRestoresEquipment() throws Exception {
        Path file = ClientSettings.configFile(gameDir);
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                galleryUrl=http://127.0.0.1:39221/v1/
                hideOthers=true
                skinLayers=false
                skinDistance=32
                uuid=aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa
                equipped.hat=quarkos:lantern_cap
                category.tail=false
                disabled=quarkos:paper_boat
                accessToken=should-not-survive
                password=nope
                """);
        ClientSettings settings = ClientSettings.load(gameDir);
        assertEquals("http://127.0.0.1:39221", settings.galleryUrl);
        assertTrue(settings.hideOthers);
        assertFalse(settings.skinLayers);
        assertEquals(32, settings.skinDistance);
        assertEquals("hat", settings.chickPerch);
        assertEquals("quarkos:lantern_cap", settings.equippedId(Slot.HAT));
        assertEquals(TintColor.DEFAULT, settings.tint(Slot.HAT));
        assertEquals(TintColor.DEFAULT, settings.tint(Slot.EARS));
        assertFalse(settings.categoryOn.get(Slot.TAIL));
        assertTrue(settings.disabled.contains("quarkos:paper_boat"));
        String saved = Files.readString(ClientSettings.configFile(gameDir));
        assertFalse(saved.contains("accessToken"));
        assertFalse(saved.contains("should-not-survive"));
        assertFalse(saved.contains("password"));
        assertFalse(saved.contains("tint."));
        assertTrue(saved.contains("chickPerch=hat"));
    }

    @Test
    void movesAndRestoresTheChickAcrossPerches() {
        ClientSettings settings = new ClientSettings();
        settings.setChickPerch(Slot.HAT);
        settings.setChickPerch(Slot.SHOULDER_LEFT);
        assertEquals("", settings.equippedId(Slot.HAT));
        assertEquals("quarkos:chick", settings.equippedId(Slot.SHOULDER_LEFT));

        settings.equip(Slot.HAT, "quarkos:lantern_cap");
        settings.chickGallery.put(Slot.SHOULDER_RIGHT, "published-chick");
        settings.setChickPerch(Slot.SHOULDER_RIGHT);
        settings.equip(Slot.SHOULDER_RIGHT, "published-chick");
        settings.equip(Slot.SHOULDER_LEFT, "quarkos:bee_buddy_shoulder");
        settings.equip(Slot.BACK, "quarkos:kite_wings");
        settings.equip(Slot.TAIL, "quarkos:fox_tail");
        settings.equip(Slot.BODY, "quarkos:energy_core_chest");
        settings.save(gameDir);

        ClientSettings restored = ClientSettings.load(gameDir);
        assertEquals("shoulder_right", restored.chickPerch);
        assertEquals("published-chick", restored.equippedId(Slot.SHOULDER_RIGHT));
        assertEquals("quarkos:lantern_cap", restored.equippedId(Slot.HAT));
        assertEquals("quarkos:bee_buddy_shoulder", restored.equippedId(Slot.SHOULDER_LEFT));
        assertEquals("quarkos:kite_wings", restored.equippedId(Slot.BACK));
        assertEquals("quarkos:fox_tail", restored.equippedId(Slot.TAIL));
        assertEquals("quarkos:energy_core_chest", restored.equippedId(Slot.BODY));
    }

    @Test
    void loadsEachTintIndependentlyAndDropsDefaultKeys() throws Exception {
        Path file = ClientSettings.configFile(gameDir);
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                tint.hat=#7bbfff
                tint.ears=bad
                tint.back=#000000
                skinDistance=24
                category.ears=false
                equipped.ears=quarkos:fox_tips
                """);
        ClientSettings original = ClientSettings.load(gameDir);
        assertEquals(0x7BBFFF, original.tint(Slot.HAT));
        assertEquals(TintColor.DEFAULT, original.tint(Slot.EARS));
        assertEquals(TintColor.DEFAULT, original.tint(Slot.BACK));
        original.setTint(Slot.EARS, 0x00AB23);
        original.save(gameDir);

        ClientSettings restored = ClientSettings.load(gameDir);
        assertEquals(0x7BBFFF, restored.tint(Slot.HAT));
        assertEquals(0x00AB23, restored.tint(Slot.EARS));
        assertEquals(24, restored.skinDistance);
        assertEquals("quarkos:fox_tips", restored.equippedId(Slot.EARS));
        assertFalse(restored.categoryOn.get(Slot.EARS));
        restored.setTint(Slot.HAT, TintColor.DEFAULT);
        restored.save(gameDir);

        assertEquals(TintColor.DEFAULT, ClientSettings.load(gameDir).tint(Slot.HAT));
        String saved = Files.readString(file);
        assertFalse(saved.contains("tint.hat"));
        assertFalse(saved.contains("tint.back"));
        Properties properties = new Properties();
        properties.load(new StringReader(saved));
        assertEquals("#00AB23", properties.getProperty("tint.ears"));
    }

    @Test
    void propertyThenEnvThenFile() {
        assertEquals("https://example.test", ClientSettings.resolveGalleryUrl("https://example.test/v1", "https://env.example", "https://file.example", "https://client.example"));
        assertEquals("https://env.example", ClientSettings.resolveGalleryUrl(" ", "https://env.example/", "https://file.example", ""));
        assertEquals("http://127.0.0.1:39221", ClientSettings.resolveGalleryUrl(null, null, "http://127.0.0.1:39221/v1", "https://client.example"));
        assertEquals("https://client.example", ClientSettings.resolveGalleryUrl(null, null, null, "https://client.example/"));
        assertEquals(ClientSettings.DEFAULT_GALLERY, ClientSettings.resolveGalleryUrl(null, null, null, null));
    }

    @Test
    void rejectsNonLoopbackHttpAndInvalidGalleryUrls() {
        assertEquals(ClientSettings.DEFAULT_GALLERY, ClientSettings.resolveGalleryUrl("http://remote-gallery.invalid:8080", null, null, null));
        assertEquals(ClientSettings.DEFAULT_GALLERY, ClientSettings.resolveGalleryUrl(null, "ftp://example.test", null, null));
        assertEquals(ClientSettings.DEFAULT_GALLERY, ClientSettings.resolveGalleryUrl(null, null, "http:///path", null));
        assertEquals(ClientSettings.DEFAULT_GALLERY, ClientSettings.resolveGalleryUrl(null, null, null, "http://user:pass@127.0.0.1:39221"));
        assertEquals(ClientSettings.DEFAULT_GALLERY, ClientSettings.resolveGalleryUrl("http://127.0.0.1@evil.test", null, null, null));
        assertEquals("http://localhost:39221", ClientSettings.resolveGalleryUrl("http://localhost:39221/v1/", null, null, null));
        assertEquals("HTTP://LOCALHOST:39221", ClientSettings.resolveGalleryUrl("HTTP://LOCALHOST:39221", null, null, null));
        assertEquals("http://[::1]:39221", ClientSettings.resolveGalleryUrl("http://[::1]:39221/", null, null, null));
    }

    @Test
    void elytraHidesBackAndTailsKeepsTheSlotEmpty() {
        Map<Slot, String> equipped = new EnumMap<>(Slot.class);
        for (Slot slot : Slot.values()) {
            equipped.put(slot, "");
        }
        equipped.put(Slot.BACK, "quarkos:kite_wings");
        equipped.put(Slot.TAIL, "quarkos:bead_chain");
        equipped.put(Slot.HAT, "quarkos:lantern_cap");
        var hidden = Worn.plan(equipped, Set.of(), Map.of(), true, true, true, false, false);
        assertTrue(hidden.stream().noneMatch(item -> item.slot() == Slot.BACK));
        assertTrue(hidden.stream().noneMatch(item -> item.slot() == Slot.TAIL));
        assertEquals(3f, hidden.stream().filter(item -> item.slot() == Slot.HAT).findFirst().orElseThrow().offsetY());
        var shown = Worn.plan(equipped, Set.of("quarkos:lantern_cap"), Map.of(Slot.TAIL, false), false, false, false, true, true);
        assertTrue(shown.stream().anyMatch(item -> item.slot() == Slot.BACK && item.offsetZ() == 2f));
        assertTrue(shown.stream().noneMatch(item -> item.slot() == Slot.HAT || item.slot() == Slot.TAIL));
    }
}
