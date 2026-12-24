package dev.quarkos.cosmetics.model;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CosmeticModelTest {
    @Test
    void parsesEmbeddedPngAndBuildsAPublishBodyWithoutSecrets() throws Exception {
        CosmeticModel model = CosmeticModel.parse(sample(png()));
        assertEquals(CosmeticModel.Motion.FLAP, CosmeticModel.motion(model.elements.get(0).name()));
        assertEquals(8, model.textures.get(0).width());
        String body = model.publishBody("Lantern cap", "Paper.", Slot.HAT, "hat", png());
        assertTrue(body.contains("\"format\":\"cosmetics-model-1\""));
        assertTrue(body.contains("\"slot\":\"hat\""));
        assertFalse(body.contains("accessToken"));
        assertFalse(body.contains("http://"));
    }

    @Test
    void rejectsRemoteTexturesAndOutOfRangeCubes() {
        assertThrows(ModelException.class, () -> CosmeticModel.parse("""
                {"format":"cosmetics-model-1","textures":[{"name":"x","png":"https://example.test/a.png"}],"elements":[{"from":[0,0,0],"to":[1,1,1]}]}
                """));
        assertThrows(ModelException.class, () -> CosmeticModel.parse("""
                {"format":"cosmetics-model-1","elements":[{"from":[0,0,0],"to":[80,1,1]}]}
                """));
    }

    @Test
    void acceptsValidBoundaryAndColorTypePngs() throws Exception {
        CosmeticModel oneByOne = CosmeticModel.parse(sample(png(1, 1, BufferedImage.TYPE_INT_RGB)));
        assertEquals(1, oneByOne.textures.get(0).width());
        assertEquals(1, oneByOne.textures.get(0).height());

        CosmeticModel maxEdge = CosmeticModel.parse(sample(png(128, 128, BufferedImage.TYPE_INT_ARGB)));
        assertEquals(128, maxEdge.textures.get(0).width());
        assertEquals(128, maxEdge.textures.get(0).height());

        byte[] r = new byte[]{0, (byte) 255};
        byte[] g = new byte[]{0, (byte) 128};
        byte[] b = new byte[]{0, 64};
        BufferedImage indexed = new BufferedImage(4, 4, BufferedImage.TYPE_BYTE_INDEXED, new IndexColorModel(8, 2, r, g, b));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(indexed, "png", out));
        CosmeticModel indexedModel = CosmeticModel.parse(sample(out.toByteArray()));
        assertEquals(4, indexedModel.textures.get(0).width());
        assertEquals(4, indexedModel.textures.get(0).height());
    }

    @Test
    void rejectsNonPngFormats() throws Exception {
        BufferedImage rgb = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(rgb, "jpg", jpeg));
        ModelException jpegEx = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(jpeg.toByteArray())));
        assertEquals("model.textures[0].png", jpegEx.path);

        ByteArrayOutputStream gif = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(rgb, "gif", gif));
        ModelException gifEx = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(gif.toByteArray())));
        assertEquals("model.textures[0].png", gifEx.path);
    }

    @Test
    void rejectsTruncatedAndMalformedIhdrHeaders() throws Exception {
        byte[] valid = png(8, 8, BufferedImage.TYPE_INT_ARGB);

        for (int len : new int[]{0, 8, 28}) {
            byte[] truncated = Arrays.copyOf(valid, len);
            ModelException ex = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(truncated)));
            assertEquals("model.textures[0].png", ex.path);
        }

        byte[] badChunkLength = valid.clone();
        badChunkLength[11] = 12;
        ModelException lenEx = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(badChunkLength)));
        assertEquals("model.textures[0].png", lenEx.path);

        byte[] badChunkType = valid.clone();
        badChunkType[12] = 'X';
        ModelException typeEx = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(badChunkType)));
        assertEquals("model.textures[0].png", typeEx.path);

        byte[] grayscale = valid.clone();
        grayscale[25] = 0;
        ModelException colorEx = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(grayscale)));
        assertEquals("model.textures[0].png", colorEx.path);

        byte[] sixteenBit = valid.clone();
        sixteenBit[24] = 16;
        ModelException depthEx = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(sixteenBit)));
        assertEquals("model.textures[0].png", depthEx.path);
    }

    @Test
    void rejectsZeroAndNegativeIhdrDimensions() throws Exception {
        byte[] valid = png(8, 8, BufferedImage.TYPE_INT_ARGB);

        int[][] invalidDims = {
                {0, 8},
                {8, 0},
                {-1, 8},
                {8, -1},
                {Integer.MIN_VALUE, 1},
                {1, Integer.MIN_VALUE},
                {129, 8},
                {8, 129}
        };
        for (int[] dims : invalidDims) {
            byte[] mutated = valid.clone();
            writeInt(mutated, 16, dims[0]);
            writeInt(mutated, 20, dims[1]);
            ModelException ex = assertThrows(ModelException.class, () -> CosmeticModel.parse(sample(mutated)));
            assertEquals("model.textures[0].png", ex.path);
        }
    }

    @Test
    void rejectsOversized4096x4096PngBeforeDecoding() throws Exception {
        byte[] oversized = buildZeroRgbPng(4096, 4096);
        assertTrue(oversized.length <= 65536, "Expected sub-64-KiB PNG, got " + oversized.length);
        String json = sample(oversized);

        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = bean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        ModelException ex = assertThrows(ModelException.class, () -> CosmeticModel.parse(json));
        long allocated = bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before;

        assertEquals("model.textures[0].png", ex.path);
        assertTrue(allocated < 16L * 1024 * 1024, "Allocated " + allocated + " bytes");
    }

    private static String sample(byte[] png) {
        String b64 = Base64.getEncoder().encodeToString(png);
        return """
                {"format":"cosmetics-model-1","textures":[{"name":"cloth","png":"data:image/png;base64,%s"}],"elements":[{"name":"wing_left_flap","from":[0,0,0],"to":[8,8,1],"faces":{"north":{"uv":[0,0,8,8],"texture":0}}}]}
                """.formatted(b64);
    }

    private static byte[] png() throws Exception {
        return png(8, 8, BufferedImage.TYPE_INT_ARGB);
    }

    private static byte[] png(int width, int height, int type) throws Exception {
        BufferedImage image = new BufferedImage(width, height, type);
        image.setRGB(0, 0, 0xFFCC44FF);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", out));
        return out.toByteArray();
    }

    private static void writeInt(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 24);
        bytes[offset + 1] = (byte) (value >>> 16);
        bytes[offset + 2] = (byte) (value >>> 8);
        bytes[offset + 3] = (byte) value;
    }

    private static byte[] buildZeroRgbPng(int width, int height) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a});

        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        DataOutputStream ihdrData = new DataOutputStream(ihdr);
        ihdrData.writeInt(width);
        ihdrData.writeInt(height);
        ihdrData.writeByte(8); // bit depth
        ihdrData.writeByte(2); // color type: RGB
        ihdrData.writeByte(0); // compression
        ihdrData.writeByte(0); // filter
        ihdrData.writeByte(0); // interlace
        writeChunk(out, "IHDR", ihdr.toByteArray());

        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        byte[] scanline = new byte[1 + width * 3];
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(compressed, deflater)) {
            for (int y = 0; y < height; y++) {
                dos.write(scanline);
            }
        } finally {
            deflater.end();
        }
        writeChunk(out, "IDAT", compressed.toByteArray());
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        DataOutputStream dos = new DataOutputStream(out);
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        dos.writeInt(data.length);
        dos.write(typeBytes);
        dos.write(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        dos.writeInt((int) crc.getValue());
    }
}
