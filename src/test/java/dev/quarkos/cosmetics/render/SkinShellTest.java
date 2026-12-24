package dev.quarkos.cosmetics.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.quarkos.cosmetics.render.SkinShell.Face;
import dev.quarkos.cosmetics.render.SkinShell.Part;
import dev.quarkos.cosmetics.render.SkinShell.Quad;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkinShellTest {
    private static final float EPS = 1e-5f;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void allOverlayTexelsLandOnTheMatchingModelPart(boolean slim) {
        int[] pixels = new int[64 * 64];
        Arrays.fill(pixels, 0xFFFFFFFF);
        Map<Part, List<Quad>> shell = SkinShell.build(64, 64, pixels, slim);

        checkBoxEquivalence(shell.get(Part.HEAD), pixels, -4, -8, -4, 8, 8, 8, 40, 0);
        checkBoxEquivalence(shell.get(Part.BODY), pixels, -4, 0, -2, 8, 12, 4, 20, 32);
        checkBoxEquivalence(shell.get(Part.LEFT_ARM), pixels, -1, -2, -2, slim ? 3 : 4, 12, 4, 52, 48);
        checkBoxEquivalence(shell.get(Part.RIGHT_ARM), pixels, slim ? -2 : -3, -2, -2, slim ? 3 : 4, 12, 4, 44, 32);
        checkBoxEquivalence(shell.get(Part.LEFT_LEG), pixels, -2, 0, -2, 4, 12, 4, 4, 48);
        checkBoxEquivalence(shell.get(Part.RIGHT_LEG), pixels, -2, 0, -2, 4, 12, 4, 4, 32);
        // 6 body parts * 6 box faces * (1 outer + 4 perimeter side strips) = 180 quads.
        assertEquals(180, totalQuads(shell));
    }

    @Test
    void onlyVisibleOverlayTexelsProduceQuadsAndMergeContiguousRuns() {
        int[] pixels = new int[64 * 64];
        pixels[35 * 64 + 4] = 0x00FFFFFF; // Fully transparent, in the pants' top face.
        pixels[36 * 64 + 4] = 0x19FFFFFF; // Below the entity shader's alpha threshold.
        pixels[36 * 64 + 5] = 0x1AFFFFFF; // Just above the threshold.
        pixels[36 * 64 + 6] = 0xFFFFFFFF;
        pixels[16 * 64 + 4] = 0xFFFFFFFF; // Base skin.
        pixels[33 * 64 + 39] = 0xFFFFFFFF; // Unused skin area.
        Map<Part, List<Quad>> shell = SkinShell.build(64, 64, pixels, false);

        // Two horizontally adjacent visible texels merge into 1 outer quad + 4 side walls = 5 quads.
        List<Quad> rightLeg = shell.get(Part.RIGHT_LEG);
        assertEquals(5, rightLeg.size());
        assertEquals(5, totalQuads(shell));

        // Verify the merged outer NORTH quad spans u=[5/64, 7/64], v=[36/64, 37/64].
        List<Quad> outerNorth = rightLeg.stream().filter(q -> q.face() == Face.NORTH).toList();
        assertEquals(1, outerNorth.size());
        Quad outer = outerNorth.getFirst();
        assertEquals(-1f / 16f, outer.minX(), EPS);
        assertEquals(1f / 16f, outer.maxX(), EPS);
        assertEquals(0f / 16f, outer.minY(), EPS);
        assertEquals(1f / 16f, outer.maxY(), EPS);
        assertEquals(-2.5f / 16f, outer.minZ(), EPS);
        assertEquals(-2f / 16f, outer.maxZ(), EPS);
        assertUvBounds(outer, 5f / 64f, 7f / 64f, 36f / 64f, 37f / 64f);

        // Verify horizontal side walls (DOWN and UP) span u=[5/64, 7/64] with v pinned at (36.5 / 64).
        for (Face side : List.of(Face.DOWN, Face.UP)) {
            List<Quad> sideQuads = rightLeg.stream().filter(q -> q.face() == side).toList();
            assertEquals(1, sideQuads.size(), side.name());
            Quad q = sideQuads.getFirst();
            assertUvBounds(q, 5f / 64f, 7f / 64f, 36.5f / 64f, 36.5f / 64f);
        }

        // Verify vertical side walls: WEST at u=5.5/64, EAST at u=6.5/64; no shared interior wall.
        List<Quad> west = rightLeg.stream().filter(q -> q.face() == Face.WEST).toList();
        assertEquals(1, west.size());
        assertUvBounds(west.getFirst(), 5.5f / 64f, 5.5f / 64f, 36f / 64f, 37f / 64f);

        List<Quad> east = rightLeg.stream().filter(q -> q.face() == Face.EAST).toList();
        assertEquals(1, east.size());
        assertUvBounds(east.getFirst(), 6.5f / 64f, 6.5f / 64f, 36f / 64f, 37f / 64f);

        // Verify no SOUTH face was emitted.
        assertTrue(rightLeg.stream().noneMatch(q -> q.face() == Face.SOUTH));
    }

    @Test
    void invalidSkinDimensionsAndMissingPixelsProduceNoShell() {
        assertTrue(SkinShell.build(64, 32, new int[64 * 32], false).isEmpty());
        assertTrue(SkinShell.build(64, 64, new int[64 * 64 - 1], false).isEmpty());
        assertTrue(SkinShell.build(64, 64, null, true).isEmpty());
    }

    @Test
    void fullyTransparentSkinProducesEmptyPartLists() {
        Map<Part, List<Quad>> shell = SkinShell.build(64, 64, new int[64 * 64], false);
        assertEquals(Part.values().length, shell.size());
        assertEquals(0, totalQuads(shell));
    }

    @Test
    void bothTrianglesOfEveryFacePointOutward() {
        for (Face face : Face.values()) {
            int[] normal = {face.x, face.y, face.z};
            for (int i = 1; i <= 2; i++) {
                int[] a = edge(face.corner(0), face.corner(i));
                int[] b = edge(face.corner(0), face.corner(i + 1));
                assertArrayEquals(normal, new int[] {
                        a[1] * b[2] - a[2] * b[1],
                        a[2] * b[0] - a[0] * b[2],
                        a[0] * b[1] - a[1] * b[0]
                }, face.name());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void patternedOverlayPreservesExactVisualEquivalenceAcrossAllSixFaces(boolean slim) {
        // Non-trivial pattern with L-shapes, holes, and borders exercising all negative & positive axes.
        int[] pixels = new int[64 * 64];
        for (int v = 0; v < 64; v++) {
            for (int u = 0; u < 64; u++) {
                boolean opaque = ((u / 2 + v / 3) % 2 == 0) && !((u % 5 == 2) && (v % 4 == 1));
                pixels[v * 64 + u] = opaque ? (0xFF000000 | (u << 16) | (v << 8) | ((u ^ v) & 0xFF)) : 0;
            }
        }
        Map<Part, List<Quad>> shell = SkinShell.build(64, 64, pixels, slim);

        checkBoxEquivalence(shell.get(Part.HEAD), pixels, -4, -8, -4, 8, 8, 8, 40, 0);
        checkBoxEquivalence(shell.get(Part.BODY), pixels, -4, 0, -2, 8, 12, 4, 20, 32);
        checkBoxEquivalence(shell.get(Part.LEFT_ARM), pixels, -1, -2, -2, slim ? 3 : 4, 12, 4, 52, 48);
        checkBoxEquivalence(shell.get(Part.RIGHT_ARM), pixels, slim ? -2 : -3, -2, -2, slim ? 3 : 4, 12, 4, 44, 32);
        checkBoxEquivalence(shell.get(Part.LEFT_LEG), pixels, -2, 0, -2, 4, 12, 4, 4, 48);
        checkBoxEquivalence(shell.get(Part.RIGHT_LEG), pixels, -2, 0, -2, 4, 12, 4, 4, 32);
    }

    @Test
    void checkerboardFallsBackCleanlyToSingleTexelQuads() {
        int[] pixels = new int[64 * 64];
        for (int v = 0; v < 64; v++) {
            for (int u = 0; u < 64; u++) {
                if (((u + v) & 1) == 0) {
                    pixels[v * 64 + u] = 0xFFFFFFFF;
                }
            }
        }
        Map<Part, List<Quad>> shell = SkinShell.build(64, 64, pixels, false);

        checkBoxEquivalence(shell.get(Part.HEAD), pixels, -4, -8, -4, 8, 8, 8, 40, 0);
        checkBoxEquivalence(shell.get(Part.BODY), pixels, -4, 0, -2, 8, 12, 4, 20, 32);
        checkBoxEquivalence(shell.get(Part.LEFT_ARM), pixels, -1, -2, -2, 4, 12, 4, 52, 48);
        checkBoxEquivalence(shell.get(Part.RIGHT_ARM), pixels, -3, -2, -2, 4, 12, 4, 44, 32);
        checkBoxEquivalence(shell.get(Part.LEFT_LEG), pixels, -2, 0, -2, 4, 12, 4, 4, 48);
        checkBoxEquivalence(shell.get(Part.RIGHT_LEG), pixels, -2, 0, -2, 4, 12, 4, 4, 32);
        // 50% of 1,632 texels = 816 isolated texels, each with 1 outer + 4 side quads = 4,080 quads.
        assertEquals(4080, totalQuads(shell));
    }

    @Test
    void quadCountRegressionForSolidAndStripedOverlays() {
        int[] solid = new int[64 * 64];
        Arrays.fill(solid, 0xFFFFFFFF);
        int solidQuads = totalQuads(SkinShell.build(64, 64, solid, false));
        assertEquals(180, solidQuads, "100%-opaque standard skin should emit exactly 180 quads");

        int[] striped = new int[64 * 64];
        for (int v = 0; v < 64; v++) {
            if ((v / 2) % 2 == 0) {
                Arrays.fill(striped, v * 64, (v + 1) * 64, 0xFFFFFFFF);
            }
        }
        int stripedQuads = totalQuads(SkinShell.build(64, 64, striped, false));
        assertTrue(stripedQuads < 600,
                () -> "50% 2px-striped skin should emit fewer than 600 quads, got " + stripedQuads);
    }

    @Test
    void meshDrawSkinEmitsExpectedVerticesAndNormalsWithoutMutatingQuads() {
        int[] pixels = new int[64 * 64];
        pixels[36 * 64 + 5] = 0xFFFFFFFF;
        pixels[36 * 64 + 6] = 0xFF00FF00;
        List<Quad> quads = SkinShell.build(64, 64, pixels, false).get(Part.RIGHT_LEG);

        List<float[]> emitted = new ArrayList<>();
        VertexConsumer recorder = recordingConsumer(emitted);
        PoseStack poseStack = new PoseStack();

        MeshDraw.skin(recorder, poseStack.last(), 0x00F000F0, 0, 0xFFFFFFFF, List.of());
        assertEquals(0, emitted.size());

        MeshDraw.skin(recorder, poseStack.last(), 0x00F000F0, 0, 0xFFFFFFFF, quads);
        assertEquals(quads.size() * 4, emitted.size());

        for (int q = 0; q < quads.size(); q++) {
            Quad quad = quads.get(q);
            Face face = quad.face();
            for (int c = 0; c < 4; c++) {
                float[] vtx = emitted.get(q * 4 + c);
                int corner = face.corner(c);
                assertEquals((corner & 1) == 0 ? quad.minX() : quad.maxX(), vtx[0], EPS);
                assertEquals((corner & 2) == 0 ? quad.minY() : quad.maxY(), vtx[1], EPS);
                assertEquals((corner & 4) == 0 ? quad.minZ() : quad.maxZ(), vtx[2], EPS);
                assertEquals(quad.u(c), vtx[3], EPS);
                assertEquals(quad.v(c), vtx[4], EPS);
                assertEquals(face.x, vtx[5], EPS);
                assertEquals(face.y, vtx[6], EPS);
                assertEquals(face.z, vtx[7], EPS);
            }
        }
    }

    /**
     * Verifies exact visual equivalence between greedy-meshed quads and the unmerged per-texel
     * reference model for all six faces of a body-part box (including negative uAxis/vAxis faces).
     */
    private static void checkBoxEquivalence(List<Quad> quads, int[] pixels, int x, int y, int z,
                                            int width, int height, int depth, int frontU, int topV) {
        int eastU = frontU + width;
        int sideV = topV + depth;
        int maxX = x + width;
        int maxY = y + height;
        int maxZ = z + depth;

        List<ExpectedFace> expected = new ArrayList<>();
        collectExpectedFaces(expected, pixels, Face.DOWN, frontU, topV, width, depth, x, y, maxZ - 1, Face.EAST, Face.NORTH);
        collectExpectedFaces(expected, pixels, Face.UP, eastU, topV, width, depth, x, maxY, maxZ - 1, Face.EAST, Face.NORTH);
        collectExpectedFaces(expected, pixels, Face.WEST, frontU - depth, sideV, depth, height, x, y, maxZ - 1, Face.NORTH, Face.UP);
        collectExpectedFaces(expected, pixels, Face.NORTH, frontU, sideV, width, height, x, y, z, Face.EAST, Face.UP);
        collectExpectedFaces(expected, pixels, Face.EAST, eastU, sideV, depth, height, maxX, y, z, Face.SOUTH, Face.UP);
        collectExpectedFaces(expected, pixels, Face.SOUTH, eastU + depth, sideV, width, height, maxX - 1, y, maxZ, Face.WEST, Face.UP);

        // Total surface area of merged quads must equal total area of unmerged expected faces.
        double expectedArea = expected.stream().mapToDouble(ExpectedFace::area).sum();
        double actualArea = quads.stream().mapToDouble(SkinShellTest::quadArea).sum();
        assertEquals(expectedArea, actualArea, 1e-6, "Total surface area mismatch");

        // Every expected texel face center must be covered by exactly one matching Quad with exact UV.
        for (ExpectedFace ef : expected) {
            int matches = 0;
            for (Quad q : quads) {
                if (q.face() != ef.face) {
                    continue;
                }
                if (!containsPointOnFace(q, ef.cx, ef.cy, ef.cz)) {
                    continue;
                }
                matches++;
                float[] uv = interpolateUv(q, ef.cx, ef.cy, ef.cz);
                assertEquals((ef.u + 0.5f) / 64f, uv[0], EPS,
                        () -> "U mismatch for " + ef.face + " at texel (" + ef.u + "," + ef.v + ")");
                assertEquals((ef.v + 0.5f) / 64f, uv[1], EPS,
                        () -> "V mismatch for " + ef.face + " at texel (" + ef.u + "," + ef.v + ")");
            }
            assertEquals(1, matches,
                    () -> "Expected exactly 1 quad covering " + ef.face + " texel (" + ef.u + "," + ef.v + ")");
        }
    }

    private record ExpectedFace(Face face, float cx, float cy, float cz, int u, int v, double area) {
    }

    private static void collectExpectedFaces(List<ExpectedFace> out, int[] pixels, Face boxFace,
                                             int u, int v, int width, int height,
                                             int x, int y, int z, Face uAxis, Face vAxis) {
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                int tu = u + col;
                int tv = v + row;
                if ((pixels[tv * 64 + tu] >>> 24) < 26) {
                    continue;
                }
                int tx = x + col * uAxis.x + row * vAxis.x;
                int ty = y + col * uAxis.y + row * vAxis.y;
                int tz = z + col * uAxis.z + row * vAxis.z;
                float minX = (tx + Math.min(boxFace.x, 0) * SkinShell.DEPTH) / 16f;
                float minY = (ty + Math.min(boxFace.y, 0) * SkinShell.DEPTH) / 16f;
                float minZ = (tz + Math.min(boxFace.z, 0) * SkinShell.DEPTH) / 16f;
                float maxX = (tx + (boxFace.x == 0 ? 1f : Math.max(boxFace.x, 0) * SkinShell.DEPTH)) / 16f;
                float maxY = (ty + (boxFace.y == 0 ? 1f : Math.max(boxFace.y, 0) * SkinShell.DEPTH)) / 16f;
                float maxZ = (tz + (boxFace.z == 0 ? 1f : Math.max(boxFace.z, 0) * SkinShell.DEPTH)) / 16f;

                addExpectedFace(out, boxFace, minX, minY, minZ, maxX, maxY, maxZ, tu, tv);
                if (col == 0 || (pixels[tv * 64 + (tu - 1)] >>> 24) < 26) {
                    addExpectedFace(out, uAxis.opposite(), minX, minY, minZ, maxX, maxY, maxZ, tu, tv);
                }
                if (col == width - 1 || (pixels[tv * 64 + (tu + 1)] >>> 24) < 26) {
                    addExpectedFace(out, uAxis, minX, minY, minZ, maxX, maxY, maxZ, tu, tv);
                }
                if (row == 0 || (pixels[(tv - 1) * 64 + tu] >>> 24) < 26) {
                    addExpectedFace(out, vAxis.opposite(), minX, minY, minZ, maxX, maxY, maxZ, tu, tv);
                }
                if (row == height - 1 || (pixels[(tv + 1) * 64 + tu] >>> 24) < 26) {
                    addExpectedFace(out, vAxis, minX, minY, minZ, maxX, maxY, maxZ, tu, tv);
                }
            }
        }
    }

    private static void addExpectedFace(List<ExpectedFace> out, Face f,
                                        float minX, float minY, float minZ,
                                        float maxX, float maxY, float maxZ, int u, int v) {
        float cx = f.x == 0 ? (minX + maxX) * 0.5f : (f.x < 0 ? minX : maxX);
        float cy = f.y == 0 ? (minY + maxY) * 0.5f : (f.y < 0 ? minY : maxY);
        float cz = f.z == 0 ? (minZ + maxZ) * 0.5f : (f.z < 0 ? minZ : maxZ);
        double dx = maxX - minX;
        double dy = maxY - minY;
        double dz = maxZ - minZ;
        double area = f.x != 0 ? dy * dz : f.y != 0 ? dx * dz : dx * dy;
        out.add(new ExpectedFace(f, cx, cy, cz, u, v, area));
    }

    private static double quadArea(Quad q) {
        double dx = q.maxX() - q.minX();
        double dy = q.maxY() - q.minY();
        double dz = q.maxZ() - q.minZ();
        Face f = q.face();
        return f.x != 0 ? dy * dz : f.y != 0 ? dx * dz : dx * dy;
    }

    private static boolean containsPointOnFace(Quad q, float px, float py, float pz) {
        Face f = q.face();
        if (f.x != 0) {
            float plane = f.x < 0 ? q.minX() : q.maxX();
            return Math.abs(px - plane) < EPS
                    && py > q.minY() - EPS && py < q.maxY() + EPS
                    && pz > q.minZ() - EPS && pz < q.maxZ() + EPS;
        }
        if (f.y != 0) {
            float plane = f.y < 0 ? q.minY() : q.maxY();
            return Math.abs(py - plane) < EPS
                    && px > q.minX() - EPS && px < q.maxX() + EPS
                    && pz > q.minZ() - EPS && pz < q.maxZ() + EPS;
        }
        float plane = f.z < 0 ? q.minZ() : q.maxZ();
        return Math.abs(pz - plane) < EPS
                && px > q.minX() - EPS && px < q.maxX() + EPS
                && py > q.minY() - EPS && py < q.maxY() + EPS;
    }

    private static float[] interpolateUv(Quad q, float px, float py, float pz) {
        Face f = q.face();
        // Bilinear interpolation across the quad's two in-plane axes using corner positions and UVs.
        float tx = q.maxX() > q.minX() ? (px - q.minX()) / (q.maxX() - q.minX()) : 0f;
        float ty = q.maxY() > q.minY() ? (py - q.minY()) / (q.maxY() - q.minY()) : 0f;
        float tz = q.maxZ() > q.minZ() ? (pz - q.minZ()) / (q.maxZ() - q.minZ()) : 0f;

        float u = 0f;
        float v = 0f;
        for (int i = 0; i < 4; i++) {
            int corner = f.corner(i);
            float wx = f.x != 0 ? 1f : ((corner & 1) == 0 ? 1f - tx : tx);
            float wy = f.y != 0 ? 1f : ((corner & 2) == 0 ? 1f - ty : ty);
            float wz = f.z != 0 ? 1f : ((corner & 4) == 0 ? 1f - tz : tz);
            float w = wx * wy * wz;
            u += w * q.u(i);
            v += w * q.v(i);
        }
        return new float[] {u, v};
    }

    private static void assertUvBounds(Quad q, float expectedMinU, float expectedMaxU,
                                       float expectedMinV, float expectedMaxV) {
        float minU = Math.min(Math.min(q.u0(), q.u1()), Math.min(q.u2(), q.u3()));
        float maxU = Math.max(Math.max(q.u0(), q.u1()), Math.max(q.u2(), q.u3()));
        float minV = Math.min(Math.min(q.v0(), q.v1()), Math.min(q.v2(), q.v3()));
        float maxV = Math.max(Math.max(q.v0(), q.v1()), Math.max(q.v2(), q.v3()));
        assertEquals(expectedMinU, minU, EPS);
        assertEquals(expectedMaxU, maxU, EPS);
        assertEquals(expectedMinV, minV, EPS);
        assertEquals(expectedMaxV, maxV, EPS);
    }

    private static int totalQuads(Map<Part, List<Quad>> shell) {
        return shell.values().stream().mapToInt(List::size).sum();
    }

    private static VertexConsumer recordingConsumer(List<float[]> emitted) {
        return (VertexConsumer) Proxy.newProxyInstance(
                VertexConsumer.class.getClassLoader(),
                new Class<?>[] {VertexConsumer.class},
                (proxy, method, args) -> {
                    if ("addVertex".equals(method.getName()) && args != null && args.length == 11) {
                        emitted.add(new float[] {
                                (Float) args[0], (Float) args[1], (Float) args[2],
                                (Float) args[4], (Float) args[5],
                                (Float) args[8], (Float) args[9], (Float) args[10]
                        });
                        return null;
                    }
                    return proxy;
                });
    }

    @Test
    void benchmarkFiftySimulatedPlayersThroughput() {
        int[] solid = new int[64 * 64];
        Arrays.fill(solid, 0xFFFFFFFF);
        Map<Part, List<Quad>> merged = SkinShell.build(64, 64, solid, false);
        List<List<Quad>> mergedParts = Arrays.stream(Part.values()).map(merged::get).toList();
        List<List<LegacyVoxel>> legacyParts = buildLegacySolidParts(solid);

        PoseStack poseStack = new PoseStack();
        poseStack.translate(1.5f, 0.25f, -2.0f);
        PoseStack.Pose pose = poseStack.last();

        SinkVertexConsumer sink = new SinkVertexConsumer();
        int players = 50;
        int warmupFrames = 20;
        int measuredFrames = 200;

        for (int f = 0; f < warmupFrames; f++) {
            for (int p = 0; p < players; p++) {
                for (List<LegacyVoxel> part : legacyParts) {
                    drawLegacy(sink, pose, 0x00F000F0, 0, 0xFFFFFFFF, part);
                }
                for (List<Quad> part : mergedParts) {
                    MeshDraw.skin(sink, pose, 0x00F000F0, 0, 0xFFFFFFFF, part);
                }
            }
        }

        sink.vertices = 0;
        long legacyStart = System.nanoTime();
        for (int f = 0; f < measuredFrames; f++) {
            for (int p = 0; p < players; p++) {
                for (List<LegacyVoxel> part : legacyParts) {
                    drawLegacy(sink, pose, 0x00F000F0, 0, 0xFFFFFFFF, part);
                }
            }
        }
        long legacyNanos = System.nanoTime() - legacyStart;
        long legacyVerticesPerPlayer = sink.vertices / ((long) measuredFrames * players);

        sink.vertices = 0;
        long mergedStart = System.nanoTime();
        for (int f = 0; f < measuredFrames; f++) {
            for (int p = 0; p < players; p++) {
                for (List<Quad> part : mergedParts) {
                    MeshDraw.skin(sink, pose, 0x00F000F0, 0, 0xFFFFFFFF, part);
                }
            }
        }
        long mergedNanos = System.nanoTime() - mergedStart;
        long mergedVerticesPerPlayer = sink.vertices / ((long) measuredFrames * players);

        assertEquals(2656L * 4L, legacyVerticesPerPlayer);
        assertEquals(180L * 4L, mergedVerticesPerPlayer);
        double legacyMsPerFrame = legacyNanos / (measuredFrames * 1_000_000.0);
        double mergedMsPerFrame = mergedNanos / (measuredFrames * 1_000_000.0);
        double speedup = (double) legacyNanos / Math.max(1L, mergedNanos);
        System.out.printf("50-player SkinShell microbenchmark (%d frames): legacy=%.3f ms/frame (%d verts/player), "
                        + "greedy=%.3f ms/frame (%d verts/player), speedup=%.2fx, sink=%.1f%n",
                measuredFrames, legacyMsPerFrame, legacyVerticesPerPlayer,
                mergedMsPerFrame, mergedVerticesPerPlayer, speedup, sink.checksum);
        assertTrue(mergedNanos < legacyNanos,
                () -> "Expected greedy MeshDraw.skin (" + mergedNanos + " ns) to outperform legacy (" + legacyNanos + " ns)");
    }

    private record LegacyVoxel(Face face, int x, int y, int z, int u, int v, int exposedFaces) {
        float minX() { return x + Math.min(face.x, 0) * SkinShell.DEPTH; }
        float minY() { return y + Math.min(face.y, 0) * SkinShell.DEPTH; }
        float minZ() { return z + Math.min(face.z, 0) * SkinShell.DEPTH; }
        float maxX() { return x + (face.x == 0 ? 1f : Math.max(face.x, 0) * SkinShell.DEPTH); }
        float maxY() { return y + (face.y == 0 ? 1f : Math.max(face.y, 0) * SkinShell.DEPTH); }
        float maxZ() { return z + (face.z == 0 ? 1f : Math.max(face.z, 0) * SkinShell.DEPTH); }
    }

    private static List<List<LegacyVoxel>> buildLegacySolidParts(int[] argb) {
        return List.of(
                legacyBox(argb, 32, 0, -4, -8, -4, 8, 8, 8),
                legacyBox(argb, 16, 32, -4, 0, -2, 8, 12, 4),
                legacyBox(argb, 48, 48, -1, -2, -2, 4, 12, 4),
                legacyBox(argb, 40, 32, -3, -2, -2, 4, 12, 4),
                legacyBox(argb, 0, 48, -2, 0, -2, 4, 12, 4),
                legacyBox(argb, 0, 32, -2, 0, -2, 4, 12, 4)
        );
    }

    private static List<LegacyVoxel> legacyBox(int[] argb, int u, int v, int x, int y, int z,
                                               int width, int height, int depth) {
        List<LegacyVoxel> voxels = new ArrayList<>();
        int frontU = u + depth;
        int eastU = frontU + width;
        int sideV = v + depth;
        legacyStamp(voxels, argb, Face.DOWN, frontU, v, width, depth, x, y, z + depth - 1, Face.EAST, Face.NORTH);
        legacyStamp(voxels, argb, Face.UP, eastU, v, width, depth, x, y + height, z + depth - 1, Face.EAST, Face.NORTH);
        legacyStamp(voxels, argb, Face.WEST, u, sideV, depth, height, x, y, z + depth - 1, Face.NORTH, Face.UP);
        legacyStamp(voxels, argb, Face.NORTH, frontU, sideV, width, height, x, y, z, Face.EAST, Face.UP);
        legacyStamp(voxels, argb, Face.EAST, eastU, sideV, depth, height, x + width, y, z, Face.SOUTH, Face.UP);
        legacyStamp(voxels, argb, Face.SOUTH, eastU + depth, sideV, width, height, x + width - 1, y, z + depth, Face.WEST, Face.UP);
        return voxels;
    }

    private static void legacyStamp(List<LegacyVoxel> voxels, int[] argb, Face face, int u, int v, int width, int height,
                                    int x, int y, int z, Face uAxis, Face vAxis) {
        for (int row = 0; row < height; row++) {
            int rowV = v + row;
            for (int col = 0; col < width; col++) {
                int tu = u + col;
                if ((argb[rowV * 64 + tu] >>> 24) < 26) {
                    continue;
                }
                int faces = 1 << face.ordinal();
                if (col == 0 || (argb[rowV * 64 + (tu - 1)] >>> 24) < 26) faces |= 1 << uAxis.opposite().ordinal();
                if (col == width - 1 || (argb[rowV * 64 + (tu + 1)] >>> 24) < 26) faces |= 1 << uAxis.ordinal();
                if (row == 0 || (argb[(rowV - 1) * 64 + tu] >>> 24) < 26) faces |= 1 << vAxis.opposite().ordinal();
                if (row == height - 1 || (argb[(rowV + 1) * 64 + tu] >>> 24) < 26) faces |= 1 << vAxis.ordinal();
                voxels.add(new LegacyVoxel(face,
                        x + col * uAxis.x + row * vAxis.x,
                        y + col * uAxis.y + row * vAxis.y,
                        z + col * uAxis.z + row * vAxis.z,
                        tu, rowV, faces));
            }
        }
    }

    private static void drawLegacy(VertexConsumer consumer, PoseStack.Pose pose, int light, int overlay, int color,
                                   List<LegacyVoxel> voxels) {
        Face[] allFaces = Face.values();
        Vector3f[] normals = new Vector3f[allFaces.length];
        for (Face face : allFaces) {
            normals[face.ordinal()] = pose.normal().transform(new Vector3f(face.x, face.y, face.z)).normalize();
        }
        Matrix4f view = pose.pose();
        Vector3f position = new Vector3f();
        for (LegacyVoxel voxel : voxels) {
            float x0 = voxel.minX() / 16f;
            float y0 = voxel.minY() / 16f;
            float z0 = voxel.minZ() / 16f;
            float x1 = voxel.maxX() / 16f;
            float y1 = voxel.maxY() / 16f;
            float z1 = voxel.maxZ() / 16f;
            float u = (voxel.u() + 0.5f) / SkinShell.SKIN_SIZE;
            float v = (voxel.v() + 0.5f) / SkinShell.SKIN_SIZE;
            for (Face face : allFaces) {
                if ((voxel.exposedFaces() & (1 << face.ordinal())) == 0) {
                    continue;
                }
                Vector3f normal = normals[face.ordinal()];
                for (int i = 0; i < 4; i++) {
                    int corner = face.corner(i);
                    view.transformPosition((corner & 1) == 0 ? x0 : x1, (corner & 2) == 0 ? y0 : y1,
                            (corner & 4) == 0 ? z0 : z1, position);
                    consumer.addVertex(position.x, position.y, position.z, color, u, v, overlay, light,
                            normal.x, normal.y, normal.z);
                }
            }
        }
    }

    private static final class SinkVertexConsumer implements VertexConsumer {
        long vertices;
        double checksum;

        @Override
        public void addVertex(float x, float y, float z, int color, float u, float v, int packedOverlay,
                              int packedLight, float normalX, float normalY, float normalZ) {
            vertices++;
            checksum += x + y + z + u + v + normalX + normalY + normalZ;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        public VertexConsumer setColor(int color) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        public VertexConsumer setLineWidth(float width) { return this; }
    }

    private static int[] edge(int from, int to) {
        return new int[] {(to & 1) - (from & 1), (to >> 1 & 1) - (from >> 1 & 1), (to >> 2) - (from >> 2)};
    }
}
