package dev.quarkos.cosmetics.render;

import dev.quarkos.cosmetics.model.CosmeticModel;
import dev.quarkos.cosmetics.model.Slot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ModelLibraryTest {
    @AfterEach
    void tearDown() {
        ModelLibrary.clearGallery();
    }

    @Test
    void galleryCacheEvictsLeastRecentlyUsedModels() throws Exception {
        ModelLibrary.clearGallery();
        CosmeticModel model = sampleModel();
        for (int i = 0; i < ModelLibrary.MAX_GALLERY_MODELS; i++) {
            ModelLibrary.remember("model_" + i, "Model " + i, "", Slot.HAT, model);
        }
        assertEquals(ModelLibrary.MAX_GALLERY_MODELS, ModelLibrary.gallerySize());

        // Access model_0 so model_1 becomes the least recently used entry.
        assertNotNull(ModelLibrary.resolve("model_0"));

        String overflow = "model_" + ModelLibrary.MAX_GALLERY_MODELS;
        ModelLibrary.remember(overflow, "Overflow", "", Slot.HAT, model);

        assertEquals(ModelLibrary.MAX_GALLERY_MODELS, ModelLibrary.gallerySize());
        assertNotNull(ModelLibrary.resolve("model_0"));
        assertNull(ModelLibrary.resolve("model_1"));
        assertNotNull(ModelLibrary.resolve(overflow));
    }

    private static CosmeticModel sampleModel() throws Exception {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xFF33AAFF);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        String b64 = Base64.getEncoder().encodeToString(out.toByteArray());
        return CosmeticModel.parse("""
                {"format":"cosmetics-model-1","textures":[{"name":"cloth","png":"data:image/png;base64,%s"}],"elements":[{"name":"cube","from":[0,0,0],"to":[4,4,4]}]}
                """.formatted(b64));
    }
}
