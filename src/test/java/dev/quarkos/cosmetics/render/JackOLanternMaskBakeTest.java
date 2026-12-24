package dev.quarkos.cosmetics.render;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JackOLanternMaskBakeTest {
    private static final float FRAME = 80f;
    private static final int FRAMES = JackOLanternMask.FRAMES;
    private static final float TEXEL = 0.9224f;
    private static final float SHELL_OVERLAP = 0.05f;
    private static final float SPILL_RADIUS = 1.55f;
    private static final int SPILL_STEPS = 3;
    private static final int SPILL_FIRST_DROP = 5;
    private static final int SPILL_STEP_DROP = 2;

    private static JackOLanternMask.Model model;

    @BeforeAll
    static void loadBundledModel() throws IOException {
        SkinImages.Pixels glow = readPng("/assets/quarkos_cosmetics/textures/cosmetics/jack_o_lantern_mask_glow.png");
        SkinImages.Pixels shell = readPng("/assets/quarkos_cosmetics/textures/cosmetics/jack_o_lantern_mask.png");
        try (InputStream geo = JackOLanternMaskBakeTest.class.getResourceAsStream("/assets/quarkos_cosmetics/geo/jack_o_lantern_mask.geo.json")) {
            assertNotNull(geo, "bundled jack_o_lantern_mask.geo.json missing");
            model = JackOLanternMask.Model.parse(geo, glow, shell);
        }
        assertEquals(85, model.cubes.size());
        assertEquals(25 * 6, model.openings.length);
    }

    @Test
    void matchesUncachedEmitterBitForBitAcrossKindsSpillAndAlpha() {
        Matrix4f view = new Matrix4f()
                .rotate(new Quaternionf().rotationZ((float) Math.PI))
                .scale(1f / 16f, 1f / 16f, 1f / 16f)
                .translate(-0.5f, -24f, 0.25f)
                .rotateY(0.35f)
                .rotateX(-0.2f);
        Matrix3f normals = new Matrix3f(view).invert().transpose();

        int[] frames = {0, 1, 7, 12, 23, -1, 25};
        int[] kinds = {MaskTexels.SHELL, MaskTexels.CORE, MaskTexels.RECESS, JackOLanternMask.MENU};
        int[] alphas = {255, 128};
        boolean[] spillStates = {true, false};
        int fullBright = JackOLanternMask.packLight(15, 15);
        int[] lights = {
                JackOLanternMask.packLight(0, 15),
                JackOLanternMask.packLight(6, 15),
                JackOLanternMask.packLight(14, 15),
                fullBright
        };

        RecordingVertexConsumer expected = new RecordingVertexConsumer();
        RecordingVertexConsumer actual = new RecordingVertexConsumer();

        for (int frame : frames) {
            int worldQuads = 0;
            for (int kind : kinds) {
                for (boolean spill : spillStates) {
                    for (int alpha : alphas) {
                        for (int light : lights) {
                            expected.reset();
                            actual.reset();
                            referencePaint(expected, view, normals, light, model, frame, kind, alpha, spill);
                            JackOLanternMask.paint(actual, view, normals, light, model, frame, kind, alpha, spill);
                            assertVerticesBitExact(expected, actual,
                                    "frame=" + frame + " kind=" + kind + " spill=" + spill + " alpha=" + alpha + " light=" + light);
                        }
                    }
                }
                if (kind != JackOLanternMask.MENU) {
                    worldQuads += model.pass(frame, kind).quadCount;
                }
            }
            assertEquals(2709, worldQuads, "expected 2,709 world texel quads for frame " + frame);
        }
    }

    @Test
    void cachesBakedPassesAndValidatesSpillBlockBounds() {
        for (int kind = 0; kind <= JackOLanternMask.MENU; kind++) {
            JackOLanternMask.BakedPass p0 = model.pass(0, kind);
            assertSame(p0, model.pass(0, kind));
            assertSame(p0, model.pass(FRAMES, kind));
            assertSame(model.pass(23, kind), model.pass(-1, kind));
            assertTrue(p0.quadCount > 0);
            assertEquals(p0.quadCount * 12, p0.positions.length);
            assertEquals(p0.quadCount * 2, p0.uvs.length);
            assertEquals(p0.quadCount, p0.faceIndices.length);
            assertEquals(p0.quadCount, p0.spillBlocks.length);
            if (kind == JackOLanternMask.MENU) {
                assertNotNull(p0.menuColors);
                assertEquals(p0.quadCount, p0.menuColors.length);
            } else {
                assertNull(p0.menuColors);
            }
            for (int q = 0; q < p0.quadCount; q++) {
                assertTrue(p0.faceIndices[q] >= 0 && p0.faceIndices[q] < 6);
                assertTrue(p0.spillBlocks[q] >= 0 && p0.spillBlocks[q] <= 15);
            }
        }

        // Inside the first opening box -> positive spill on shell, dimmer on recess.
        float ox = (model.openings[0] + model.openings[3]) * 0.5f;
        float oy = (model.openings[1] + model.openings[4]) * 0.5f;
        float oz = (model.openings[2] + model.openings[5]) * 0.5f;
        byte shellSpill = JackOLanternMask.spillBlock(model, 0, MaskTexels.SHELL, ox, oy, oz);
        byte recessSpill = JackOLanternMask.spillBlock(model, 0, MaskTexels.RECESS, ox, oy, oz);
        assertTrue(shellSpill > 0 && shellSpill <= 15);
        assertEquals(Math.max(0, shellSpill - 2), recessSpill);
        assertEquals(0, JackOLanternMask.spillBlock(model, 0, MaskTexels.SHELL, 100f, 100f, 100f));
    }

    @Test
    void cachedPaintIsSignificantlyFasterThanUncached() {
        Matrix4f view = new Matrix4f()
                .rotate(new Quaternionf().rotationZ((float) Math.PI))
                .scale(1f / 16f, 1f / 16f, 1f / 16f)
                .translate(0f, -24f, 0f);
        Matrix3f normals = new Matrix3f(view).invert().transpose();
        int nightLight = JackOLanternMask.packLight(0, 15);
        int fullBright = JackOLanternMask.packLight(15, 15);
        CountingVertexConsumer sink = new CountingVertexConsumer();

        // Pre-warm all 24 frames in cache and warm up JIT on both paths.
        for (int f = 0; f < FRAMES; f++) {
            model.pass(f, MaskTexels.SHELL);
            model.pass(f, MaskTexels.RECESS);
            model.pass(f, MaskTexels.CORE);
        }
        for (int i = 0; i < 240; i++) {
            int f = i % FRAMES;
            referencePaint(sink, view, normals, nightLight, model, f, MaskTexels.SHELL, 255, true);
            referencePaint(sink, view, normals, nightLight, model, f, MaskTexels.RECESS, 128, true);
            referencePaint(sink, view, normals, fullBright, model, f, MaskTexels.CORE, 128, true);
            JackOLanternMask.paint(sink, view, normals, nightLight, model, f, MaskTexels.SHELL, 255, true);
            JackOLanternMask.paint(sink, view, normals, nightLight, model, f, MaskTexels.RECESS, 128, true);
            JackOLanternMask.paint(sink, view, normals, fullBright, model, f, MaskTexels.CORE, 128, true);
        }

        int iterations = 120;
        long bestUncachedNs = Long.MAX_VALUE;
        long bestCachedNs = Long.MAX_VALUE;
        int cachedVertices = 0;
        for (int round = 0; round < 3; round++) {
            long uncachedStart = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                int f = i % FRAMES;
                referencePaint(sink, view, normals, nightLight, model, f, MaskTexels.SHELL, 255, true);
                referencePaint(sink, view, normals, nightLight, model, f, MaskTexels.RECESS, 128, true);
                referencePaint(sink, view, normals, fullBright, model, f, MaskTexels.CORE, 128, true);
            }
            bestUncachedNs = Math.min(bestUncachedNs, System.nanoTime() - uncachedStart);

            sink.count = 0;
            long cachedStart = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                int f = i % FRAMES;
                JackOLanternMask.paint(sink, view, normals, nightLight, model, f, MaskTexels.SHELL, 255, true);
                JackOLanternMask.paint(sink, view, normals, nightLight, model, f, MaskTexels.RECESS, 128, true);
                JackOLanternMask.paint(sink, view, normals, fullBright, model, f, MaskTexels.CORE, 128, true);
            }
            bestCachedNs = Math.min(bestCachedNs, System.nanoTime() - cachedStart);
            cachedVertices = sink.count;
        }

        assertEquals(iterations * 2709 * 4, cachedVertices);
        double speedup = (double) bestUncachedNs / Math.max(1L, bestCachedNs);
        System.out.printf("JackOLanternMask %d frames: uncached=%.2f ms (%.3f ms/frame), cached=%.2f ms (%.3f ms/frame), speedup=%.1fx (checksum=%d)%n",
                iterations, bestUncachedNs / 1e6, bestUncachedNs / 1e6 / iterations,
                bestCachedNs / 1e6, bestCachedNs / 1e6 / iterations, speedup, sink.checksum);
        assertTrue(speedup >= 1.5,
                "Expected cached paint to be significantly faster than uncached, got " + speedup + "x");
    }

    private static SkinImages.Pixels readPng(String path) throws IOException {
        try (InputStream stream = JackOLanternMaskBakeTest.class.getResourceAsStream(path)) {
            assertNotNull(stream, "missing test resource " + path);
            BufferedImage image = ImageIO.read(stream);
            int w = image.getWidth();
            int h = image.getHeight();
            int[] argb = new int[w * h];
            image.getRGB(0, 0, w, h, argb, 0, w);
            return new SkinImages.Pixels(w, h, argb);
        }
    }

    private static void assertVerticesBitExact(RecordingVertexConsumer expected, RecordingVertexConsumer actual, String label) {
        assertEquals(expected.count, actual.count, "vertex count mismatch for " + label);
        for (int i = 0; i < expected.count; i++) {
            assertEquals(Float.floatToIntBits(expected.x[i]), Float.floatToIntBits(actual.x[i]), "x mismatch at v" + i + " " + label);
            assertEquals(Float.floatToIntBits(expected.y[i]), Float.floatToIntBits(actual.y[i]), "y mismatch at v" + i + " " + label);
            assertEquals(Float.floatToIntBits(expected.z[i]), Float.floatToIntBits(actual.z[i]), "z mismatch at v" + i + " " + label);
            assertEquals(Float.floatToIntBits(expected.u[i]), Float.floatToIntBits(actual.u[i]), "u mismatch at v" + i + " " + label);
            assertEquals(Float.floatToIntBits(expected.v[i]), Float.floatToIntBits(actual.v[i]), "v mismatch at v" + i + " " + label);
            assertEquals(Float.floatToIntBits(expected.nx[i]), Float.floatToIntBits(actual.nx[i]), "nx mismatch at v" + i + " " + label);
            assertEquals(Float.floatToIntBits(expected.ny[i]), Float.floatToIntBits(actual.ny[i]), "ny mismatch at v" + i + " " + label);
            assertEquals(Float.floatToIntBits(expected.nz[i]), Float.floatToIntBits(actual.nz[i]), "nz mismatch at v" + i + " " + label);
            assertEquals(expected.color[i], actual.color[i], "color mismatch at v" + i + " " + label);
            assertEquals(expected.overlay[i], actual.overlay[i], "overlay mismatch at v" + i + " " + label);
            assertEquals(expected.light[i], actual.light[i], "light mismatch at v" + i + " " + label);
        }
    }

    // --- Reference uncached implementation mirroring the pre-optimization JackOLanternMask ---

    private static void referencePaint(VertexConsumer consumer, Matrix4f view, Matrix3f normals, int light,
                                       JackOLanternMask.Model loaded, int frame, int kind, int alpha, boolean spill) {
        for (JackOLanternMask.Cube cube : loaded.cubes) {
            float x0 = cube.x0, y0 = cube.y0, z0 = cube.z0;
            float x1 = cube.x1, y1 = cube.y1, z1 = cube.z1;
            referenceFace(consumer, view, normals, light, loaded, cube, frame, kind, alpha, spill, "east", x1, y1, z0, x1, y1, z1, x1, y0, z1, x1, y0, z0, 1, 0, 0);
            referenceFace(consumer, view, normals, light, loaded, cube, frame, kind, alpha, spill, "west", x0, y1, z1, x0, y1, z0, x0, y0, z0, x0, y0, z1, -1, 0, 0);
            referenceFace(consumer, view, normals, light, loaded, cube, frame, kind, alpha, spill, "north", x0, y1, z0, x1, y1, z0, x1, y0, z0, x0, y0, z0, 0, 0, -1);
            referenceFace(consumer, view, normals, light, loaded, cube, frame, kind, alpha, spill, "south", x1, y1, z1, x0, y1, z1, x0, y0, z1, x1, y0, z1, 0, 0, 1);
            referenceFace(consumer, view, normals, light, loaded, cube, frame, kind, alpha, spill, "up", x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, 0, 1, 0);
            referenceFace(consumer, view, normals, light, loaded, cube, frame, kind, alpha, spill, "down", x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, 0, -1, 0);
        }
    }

    private static void referenceFace(VertexConsumer consumer, Matrix4f view, Matrix3f normals, int light,
                                      JackOLanternMask.Model loaded, JackOLanternMask.Cube cube,
                                      int frame, int kind, int alpha, boolean spill, String name,
                                      float x0, float y0, float z0, float x1, float y1, float z1,
                                      float x2, float y2, float z2, float x3, float y3, float z3,
                                      float nx, float ny, float nz) {
        if (cube.z0 <= -6.05f) {
            return;
        }
        JackOLanternMask.Uv uv = cube.uv(name);
        if (uv == null) {
            return;
        }
        Vector3f normal = new Vector3f(nx, ny, nz);
        normals.transform(normal);
        if (normal.lengthSquared() > 0.0001f) {
            normal.normalize();
        }
        referenceEmitTexels(consumer, view, light, loaded, frame, normal, nx, ny, nz, alpha, kind, spill, uv,
                x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3);
    }

    private static int referenceCarveClass(JackOLanternMask.Model loaded, int frame, float su, float sv) {
        SkinImages.Pixels glow = loaded.glowPixels;
        if (glow != null) {
            int x = Math.min(glow.width() - 1, Math.max(0, (int) Math.floor(su)));
            int y = Math.min(glow.height() - 1, Math.max(0, Math.floorMod(frame, FRAMES) * (int) FRAME + (int) Math.floor(sv)));
            int glowKind = MaskTexels.glowKind(glow.argb()[y * glow.width() + x]);
            if (glowKind != MaskTexels.SHELL) {
                return glowKind;
            }
        }
        SkinImages.Pixels shellPixels = loaded.shellPixels;
        if (shellPixels == null) {
            return 0;
        }
        int sx = Math.min(shellPixels.width() - 1, Math.max(0, (int) Math.floor(su)));
        int sy = Math.min((int) FRAME - 1, Math.max(0, (int) Math.floor(sv)));
        int shell = shellPixels.argb()[sy * shellPixels.width() + sx];
        if (((shell >>> 24) & 255) < 10) {
            return -1;
        }
        return 0;
    }

    private static void referenceEmitTexels(VertexConsumer consumer, Matrix4f view, int light,
                                            JackOLanternMask.Model loaded, int frame,
                                            Vector3f normal, float nx, float ny, float nz,
                                            int alpha, int kind, boolean spill, JackOLanternMask.Uv uv,
                                            float x0, float y0, float z0, float x1, float y1, float z1,
                                            float x2, float y2, float z2, float x3, float y3, float z3) {
        float uSpan = uv.u2 - uv.u1;
        float vSpan = uv.v2 - uv.v1;
        if (Math.abs(uSpan) < 1.0e-4f || Math.abs(vSpan) < 1.0e-4f) {
            return;
        }
        float uMin = Math.min(uv.u1, uv.u2);
        float uMax = Math.max(uv.u1, uv.u2);
        float vMin = Math.min(uv.v1, uv.v2);
        float vMax = Math.max(uv.v1, uv.v2);
        int tx0 = (int) Math.floor(uMin);
        int tx1 = (int) Math.ceil(uMax - 1.0e-4f);
        int ty0 = (int) Math.floor(vMin);
        int ty1 = (int) Math.ceil(vMax - 1.0e-4f);
        if (tx1 <= tx0) {
            tx1 = tx0 + 1;
        }
        if (ty1 <= ty0) {
            ty1 = ty0 + 1;
        }
        boolean menu = kind == JackOLanternMask.MENU;
        float faceShade = menu ? MaskTexels.daylight(nx, ny, nz) : 1f;
        for (int ty = ty0; ty < ty1; ty++) {
            float sv0 = Math.max(vMin, ty);
            float sv1 = Math.min(vMax, ty + 1f);
            if (sv1 <= sv0) {
                continue;
            }
            float va = (sv0 - uv.v1) / vSpan;
            float vb = (sv1 - uv.v1) / vSpan;
            float vLo = Math.min(va, vb);
            float vHi = Math.max(va, vb);
            for (int tx = tx0; tx < tx1; tx++) {
                float su0 = Math.max(uMin, tx);
                float su1 = Math.min(uMax, tx + 1f);
                if (su1 <= su0) {
                    continue;
                }
                float ua = (su0 - uv.u1) / uSpan;
                float ub = (su1 - uv.u1) / uSpan;
                float uLo = Math.min(ua, ub);
                float uHi = Math.max(ua, ub);
                int surface = kind;
                int color = (alpha << 24) | 0xffffff;
                if (menu) {
                    int glow = loaded.glowPixels == null ? 0
                            : MaskTexels.framePixel(loaded.glowPixels.argb(), loaded.glowPixels.width(), (int) FRAME, frame, tx, ty);
                    surface = MaskTexels.glowKind(glow);
                    int texel = surface == MaskTexels.SHELL
                            ? (loaded.shellPixels == null ? 0
                                : MaskTexels.framePixel(loaded.shellPixels.argb(), loaded.shellPixels.width(), (int) FRAME, frame, tx, ty))
                            : glow;
                    float shade = surface == MaskTexels.CORE && !JackOLanternMask.SHADE_MENU_CORES ? 1f : faceShade;
                    color = MaskTexels.cutoutColor(texel, shade);
                    if (color == 0) {
                        continue;
                    }
                } else if (referenceCarveClass(loaded, frame, tx + 0.5f, ty + 0.5f) != kind) {
                    continue;
                }
                float[] p00 = referenceBilerp(uLo, vLo, x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3);
                float[] p10 = referenceBilerp(uHi, vLo, x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3);
                float[] p11 = referenceBilerp(uHi, vHi, x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3);
                float[] p01 = referenceBilerp(uLo, vHi, x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3);
                int texelLight = surface == MaskTexels.CORE ? JackOLanternMask.packLight(15, 15) : light;
                if (!menu && surface != MaskTexels.CORE && spill) {
                    float cx = (p00[0] + p10[0] + p11[0] + p01[0]) * 0.25f;
                    float cy = (p00[1] + p10[1] + p11[1] + p01[1]) * 0.25f;
                    float cz = (p00[2] + p10[2] + p11[2] + p01[2]) * 0.25f;
                    texelLight = referenceSpillLight(loaded, frame, light, surface, cx, cy, cz);
                }
                float tu = (tx + 0.5f) / FRAME;
                float tv = (ty + 0.5f) / FRAME;
                float overlap = surface == MaskTexels.SHELL ? SHELL_OVERLAP : 0.02f;
                float bias = surface == MaskTexels.CORE ? 0.08f : surface == MaskTexels.RECESS ? 0.04f : 0f;
                referenceEmit(consumer, view, texelLight, normal, bias, nx, ny, nz, color, tu, tv, overlap,
                        p00[0], p00[1], p00[2], p10[0], p10[1], p10[2],
                        p11[0], p11[1], p11[2], p01[0], p01[1], p01[2]);
            }
        }
    }

    private static int referenceSpillLight(JackOLanternMask.Model loaded, int frame, int world, int kind,
                                           float x, float y, float z) {
        float[] openings = loaded.openings;
        float dist = Float.MAX_VALUE;
        for (int i = 0; i < openings.length; i += 6) {
            float dx = outside(x, openings[i], openings[i + 3]);
            float dy = outside(y, openings[i + 1], openings[i + 4]);
            float dz = outside(z, openings[i + 2], openings[i + 5]);
            float d = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (d < dist) {
                dist = d;
            }
        }
        if (dist == Float.MAX_VALUE) {
            return world;
        }
        float texels = dist / TEXEL;
        if (texels >= SPILL_RADIUS) {
            return world;
        }
        int step = (int) Math.floor(texels / (SPILL_RADIUS / SPILL_STEPS));
        if (step >= SPILL_STEPS) {
            step = SPILL_STEPS - 1;
        }
        int candle = 0;
        if (loaded.frameLight != null && loaded.frameLight.length > 0) {
            candle = loaded.frameLight[Math.floorMod(frame, loaded.frameLight.length)];
        }
        int drop = SPILL_FIRST_DROP + step * SPILL_STEP_DROP + (kind == 2 ? 2 : 0);
        int block = candle - drop;
        if (block <= 0 || block <= JackOLanternMask.blockLight(world)) {
            return world;
        }
        return JackOLanternMask.packLight(block, JackOLanternMask.skyLight(world));
    }

    private static float outside(float p, float a, float b) {
        if (p < a) {
            return a - p;
        }
        if (p > b) {
            return p - b;
        }
        return 0f;
    }

    private static float[] referenceBilerp(float u, float v,
                                           float x0, float y0, float z0, float x1, float y1, float z1,
                                           float x2, float y2, float z2, float x3, float y3, float z3) {
        float x = (1f - v) * ((1f - u) * x0 + u * x1) + v * ((1f - u) * x3 + u * x2);
        float y = (1f - v) * ((1f - u) * y0 + u * y1) + v * ((1f - u) * y3 + u * y2);
        float z = (1f - v) * ((1f - u) * z0 + u * z1) + v * ((1f - u) * z3 + u * z2);
        return new float[] {x, y, z};
    }

    private static void referenceEmit(VertexConsumer consumer, Matrix4f view, int light, Vector3f normal,
                                      float bias, float nx, float ny, float nz, int color,
                                      float tu, float tv, float overlap,
                                      float x0, float y0, float z0, float x1, float y1, float z1,
                                      float x2, float y2, float z2, float x3, float y3, float z3) {
        float[] xs = {x0, x1, x2, x3};
        float[] ys = {y0, y1, y2, y3};
        float[] zs = {z0, z1, z2, z3};
        float cx = (x0 + x1 + x2 + x3) * 0.25f;
        float cy = (y0 + y1 + y2 + y3) * 0.25f;
        float cz = (z0 + z1 + z2 + z3) * 0.25f;
        for (int i = 0; i < 4; i++) {
            float dx = xs[i] - cx;
            float dy = ys[i] - cy;
            float dz = zs[i] - cz;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len > 1.0e-4f && overlap > 0f) {
                float scale = overlap / len;
                xs[i] += dx * scale;
                ys[i] += dy * scale;
            }
        }
        int overlay = OverlayTexture.pack(0, 10);
        for (int i = 0; i < 4; i++) {
            consumer.addVertex(view, xs[i] + nx * bias, ys[i] + ny * bias, zs[i] + nz * bias)
                    .setColor(color)
                    .setUv(tu, tv)
                    .setOverlay(overlay)
                    .setLight(light)
                    .setNormal(normal.x, normal.y, normal.z);
        }
    }

    private static final class RecordingVertexConsumer implements VertexConsumer {
        int count;
        float[] x = new float[16384];
        float[] y = new float[16384];
        float[] z = new float[16384];
        float[] u = new float[16384];
        float[] v = new float[16384];
        float[] nx = new float[16384];
        float[] ny = new float[16384];
        float[] nz = new float[16384];
        int[] color = new int[16384];
        int[] overlay = new int[16384];
        int[] light = new int[16384];
        private int current = -1;

        void reset() {
            count = 0;
            current = -1;
        }

        private void ensure(int needed) {
            if (needed <= x.length) {
                return;
            }
            int next = x.length * 2;
            x = Arrays.copyOf(x, next);
            y = Arrays.copyOf(y, next);
            z = Arrays.copyOf(z, next);
            u = Arrays.copyOf(u, next);
            v = Arrays.copyOf(v, next);
            nx = Arrays.copyOf(nx, next);
            ny = Arrays.copyOf(ny, next);
            nz = Arrays.copyOf(nz, next);
            color = Arrays.copyOf(color, next);
            overlay = Arrays.copyOf(overlay, next);
            light = Arrays.copyOf(light, next);
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            ensure(count + 1);
            current = count++;
            this.x[current] = x;
            this.y[current] = y;
            this.z[current] = z;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            this.color[current] = ((a & 255) << 24) | ((r & 255) << 16) | ((g & 255) << 8) | (b & 255);
            return this;
        }

        @Override
        public VertexConsumer setColor(int argb) {
            this.color[current] = argb;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.u[current] = u;
            this.v[current] = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            this.overlay[current] = (u & 0xFFFF) | ((v & 0xFFFF) << 16);
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            this.light[current] = (u & 0xFFFF) | ((v & 0xFFFF) << 16);
            return this;
        }

        @Override
        public VertexConsumer setOverlay(int overlay) {
            this.overlay[current] = overlay;
            return this;
        }

        @Override
        public VertexConsumer setLight(int light) {
            this.light[current] = light;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float nx, float ny, float nz) {
            this.nx[current] = nx;
            this.ny[current] = ny;
            this.nz[current] = nz;
            return this;
        }

        public VertexConsumer setLineWidth(float width) {
            return this;
        }

        public VertexConsumer setUv3(float u, float v) {
            return this;
        }
    }

    private static final class CountingVertexConsumer implements VertexConsumer {
        int count;
        long checksum;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            count++;
            checksum += (long) x + (long) y + (long) z;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return this;
        }

        @Override
        public VertexConsumer setColor(int argb) {
            checksum += argb;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setOverlay(int overlay) {
            return this;
        }

        @Override
        public VertexConsumer setLight(int light) {
            checksum += light;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float nx, float ny, float nz) {
            return this;
        }

        public VertexConsumer setLineWidth(float width) {
            return this;
        }

        public VertexConsumer setUv3(float u, float v) {
            return this;
        }
    }
}
