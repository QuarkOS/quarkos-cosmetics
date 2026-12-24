package dev.quarkos.cosmetics.render;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Builds the six overlay boxes in vanilla ModelPart coordinates, in skin texels. */
public final class SkinShell {
    static final int SKIN_SIZE = 64;
    static final float DEPTH = 0.5f;
    // Vanilla's entity shader discards alpha below 0.1.
    private static final int MIN_ALPHA = 26;

    public enum Part {
        HEAD, BODY, LEFT_ARM, RIGHT_ARM, LEFT_LEG, RIGHT_LEG
    }

    public enum Face {
        // The low three corner bits select the maximum coordinate on X, Y and Z.
        DOWN(0, -1, 0, 5, 4, 0, 1),
        UP(0, 1, 0, 3, 2, 6, 7),
        WEST(-1, 0, 0, 0, 4, 6, 2),
        EAST(1, 0, 0, 5, 1, 3, 7),
        NORTH(0, 0, -1, 1, 0, 2, 3),
        SOUTH(0, 0, 1, 4, 5, 7, 6);

        final int x;
        final int y;
        final int z;
        private final int[] corners;

        Face(int x, int y, int z, int... corners) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.corners = corners;
        }

        int corner(int index) {
            return corners[index];
        }

        Face opposite() {
            return switch (this) {
                case DOWN -> UP;
                case UP -> DOWN;
                case WEST -> EAST;
                case EAST -> WEST;
                case NORTH -> SOUTH;
                case SOUTH -> NORTH;
            };
        }
    }

    /** A pre-scaled quad in model units (texels / 16) with per-corner UVs matching Face.corner(0..3). */
    public record Quad(
            Face face,
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ,
            float u0, float v0,
            float u1, float v1,
            float u2, float v2,
            float u3, float v3) {
        public float u(int cornerIndex) {
            return switch (cornerIndex) {
                case 0 -> u0;
                case 1 -> u1;
                case 2 -> u2;
                case 3 -> u3;
                default -> throw new IndexOutOfBoundsException(cornerIndex);
            };
        }

        public float v(int cornerIndex) {
            return switch (cornerIndex) {
                case 0 -> v0;
                case 1 -> v1;
                case 2 -> v2;
                case 3 -> v3;
                default -> throw new IndexOutOfBoundsException(cornerIndex);
            };
        }
    }

    private SkinShell() {
    }

    public static Map<Part, List<Quad>> build(int width, int height, int[] argb, boolean slim) {
        if (width != SKIN_SIZE || height != SKIN_SIZE || argb == null || argb.length < width * height) {
            return Map.of();
        }
        int armWidth = slim ? 3 : 4;
        Map<Part, List<Quad>> boxes = new EnumMap<>(Part.class);
        boxes.put(Part.HEAD, box(argb, 32, 0, -4, -8, -4, 8, 8, 8));
        boxes.put(Part.BODY, box(argb, 16, 32, -4, 0, -2, 8, 12, 4));
        boxes.put(Part.LEFT_ARM, box(argb, 48, 48, -1, -2, -2, armWidth, 12, 4));
        boxes.put(Part.RIGHT_ARM, box(argb, 40, 32, 1 - armWidth, -2, -2, armWidth, 12, 4));
        boxes.put(Part.LEFT_LEG, box(argb, 0, 48, -2, 0, -2, 4, 12, 4));
        boxes.put(Part.RIGHT_LEG, box(argb, 0, 32, -2, 0, -2, 4, 12, 4));
        return Map.copyOf(boxes);
    }

    private static List<Quad> box(int[] argb, int u, int v, int x, int y, int z,
                                  int width, int height, int depth) {
        List<Quad> quads = new ArrayList<>();
        int frontU = u + depth;
        int eastU = frontU + width;
        int sideV = v + depth;
        int maxX = x + width;
        int maxY = y + height;
        int maxZ = z + depth;

        // Vanilla model coordinates have Y down. V increases towards -Z on both horizontal faces.
        stamp(quads, argb, Face.DOWN, frontU, v, width, depth, x, y, maxZ - 1, Face.EAST, Face.NORTH);
        stamp(quads, argb, Face.UP, eastU, v, width, depth, x, maxY, maxZ - 1, Face.EAST, Face.NORTH);
        stamp(quads, argb, Face.WEST, u, sideV, depth, height, x, y, maxZ - 1, Face.NORTH, Face.UP);
        stamp(quads, argb, Face.NORTH, frontU, sideV, width, height, x, y, z, Face.EAST, Face.UP);
        stamp(quads, argb, Face.EAST, eastU, sideV, depth, height, maxX, y, z, Face.SOUTH, Face.UP);
        stamp(quads, argb, Face.SOUTH, eastU + depth, sideV, width, height, maxX - 1, y, maxZ, Face.WEST, Face.UP);
        return List.copyOf(quads);
    }

    private static void stamp(List<Quad> quads, int[] argb, Face face, int u, int v, int width, int height,
                              int x, int y, int z, Face uAxis, Face vAxis) {
        boolean[][] mask = new boolean[height][width];
        boolean anyVisible = false;
        for (int row = 0; row < height; row++) {
            int rowV = v + row;
            for (int col = 0; col < width; col++) {
                if (visible(argb, u + col, rowV)) {
                    mask[row][col] = true;
                    anyVisible = true;
                }
            }
        }
        if (!anyVisible) {
            return;
        }

        // 2D greedy meshing for coplanar outer faces.
        boolean[][] visited = new boolean[height][width];
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                if (!mask[row][col] || visited[row][col]) {
                    continue;
                }
                int runW = 1;
                while (col + runW < width && mask[row][col + runW] && !visited[row][col + runW]) {
                    runW++;
                }
                int runH = 1;
                outer:
                while (row + runH < height) {
                    for (int dx = 0; dx < runW; dx++) {
                        if (!mask[row + runH][col + dx] || visited[row + runH][col + dx]) {
                            break outer;
                        }
                    }
                    runH++;
                }
                for (int dy = 0; dy < runH; dy++) {
                    for (int dx = 0; dx < runW; dx++) {
                        visited[row + dy][col + dx] = true;
                    }
                }
                quads.add(quad(face, face, x, y, z, uAxis, vAxis, col, row, runW, runH,
                        (u + col) / (float) SKIN_SIZE, (u + col + runW) / (float) SKIN_SIZE,
                        (v + row) / (float) SKIN_SIZE, (v + row + runH) / (float) SKIN_SIZE,
                        true, true));
            }
        }

        // 1D run-length merging for horizontal extruded side walls (-vAxis and +vAxis).
        Face negV = vAxis.opposite();
        for (int row = 0; row < height; row++) {
            float vCenter = (v + row + 0.5f) / SKIN_SIZE;
            emitHorizontalSideRuns(quads, mask, face, negV, u, x, y, z, uAxis, vAxis, width, row, row - 1, vCenter);
            emitHorizontalSideRuns(quads, mask, face, vAxis, u, x, y, z, uAxis, vAxis, width, row, row + 1, vCenter);
        }

        // 1D run-length merging for vertical extruded side walls (-uAxis and +uAxis).
        Face negU = uAxis.opposite();
        for (int col = 0; col < width; col++) {
            float uCenter = (u + col + 0.5f) / SKIN_SIZE;
            emitVerticalSideRuns(quads, mask, face, negU, v, x, y, z, uAxis, vAxis, height, col, col - 1, uCenter);
            emitVerticalSideRuns(quads, mask, face, uAxis, v, x, y, z, uAxis, vAxis, height, col, col + 1, uCenter);
        }
    }

    private static void emitHorizontalSideRuns(List<Quad> quads, boolean[][] mask, Face boxFace, Face sideFace,
                                               int u, int x, int y, int z, Face uAxis, Face vAxis,
                                               int width, int row, int neighborRow, float vCenter) {
        int col = 0;
        while (col < width) {
            if (!mask[row][col] || (neighborRow >= 0 && neighborRow < mask.length && mask[neighborRow][col])) {
                col++;
                continue;
            }
            int start = col;
            col++;
            while (col < width && mask[row][col]
                    && (neighborRow < 0 || neighborRow >= mask.length || !mask[neighborRow][col])) {
                col++;
            }
            int runW = col - start;
            quads.add(quad(sideFace, boxFace, x, y, z, uAxis, vAxis, start, row, runW, 1,
                    (u + start) / (float) SKIN_SIZE, (u + start + runW) / (float) SKIN_SIZE,
                    vCenter, vCenter, true, false));
        }
    }

    private static void emitVerticalSideRuns(List<Quad> quads, boolean[][] mask, Face boxFace, Face sideFace,
                                             int v, int x, int y, int z, Face uAxis, Face vAxis,
                                             int height, int col, int neighborCol, float uCenter) {
        int width = mask[0].length;
        int row = 0;
        while (row < height) {
            if (!mask[row][col] || (neighborCol >= 0 && neighborCol < width && mask[row][neighborCol])) {
                row++;
                continue;
            }
            int start = row;
            row++;
            while (row < height && mask[row][col]
                    && (neighborCol < 0 || neighborCol >= width || !mask[row][neighborCol])) {
                row++;
            }
            int runH = row - start;
            quads.add(quad(sideFace, boxFace, x, y, z, uAxis, vAxis, col, start, 1, runH,
                    uCenter, uCenter,
                    (v + start) / (float) SKIN_SIZE, (v + start + runH) / (float) SKIN_SIZE,
                    false, true));
        }
    }

    private static Quad quad(Face quadFace, Face boxFace, int x, int y, int z, Face uAxis, Face vAxis,
                             int col, int row, int runW, int runH,
                             float uMin, float uMax, float vMin, float vMax,
                             boolean spanU, boolean spanV) {
        int endCol = col + runW - 1;
        int endRow = row + runH - 1;
        int firstX = x + col * uAxis.x + row * vAxis.x;
        int firstY = y + col * uAxis.y + row * vAxis.y;
        int firstZ = z + col * uAxis.z + row * vAxis.z;
        int lastX = x + endCol * uAxis.x + endRow * vAxis.x;
        int lastY = y + endCol * uAxis.y + endRow * vAxis.y;
        int lastZ = z + endCol * uAxis.z + endRow * vAxis.z;

        float minX = minBound(firstX, lastX, boxFace.x);
        float minY = minBound(firstY, lastY, boxFace.y);
        float minZ = minBound(firstZ, lastZ, boxFace.z);
        float maxX = maxBound(firstX, lastX, boxFace.x);
        float maxY = maxBound(firstY, lastY, boxFace.y);
        float maxZ = maxBound(firstZ, lastZ, boxFace.z);

        int c0 = quadFace.corner(0);
        int c1 = quadFace.corner(1);
        int c2 = quadFace.corner(2);
        int c3 = quadFace.corner(3);

        return new Quad(quadFace, minX, minY, minZ, maxX, maxY, maxZ,
                spanU ? (isAxisEnd(c0, uAxis) ? uMax : uMin) : uMin,
                spanV ? (isAxisEnd(c0, vAxis) ? vMax : vMin) : vMin,
                spanU ? (isAxisEnd(c1, uAxis) ? uMax : uMin) : uMin,
                spanV ? (isAxisEnd(c1, vAxis) ? vMax : vMin) : vMin,
                spanU ? (isAxisEnd(c2, uAxis) ? uMax : uMin) : uMin,
                spanV ? (isAxisEnd(c2, vAxis) ? vMax : vMin) : vMin,
                spanU ? (isAxisEnd(c3, uAxis) ? uMax : uMin) : uMin,
                spanV ? (isAxisEnd(c3, vAxis) ? vMax : vMin) : vMin);
    }

    private static float minBound(int first, int last, int normal) {
        if (normal == 0) {
            return Math.min(first, last) / 16f;
        }
        return (first + Math.min(normal, 0) * DEPTH) / 16f;
    }

    private static float maxBound(int first, int last, int normal) {
        if (normal == 0) {
            return (Math.max(first, last) + 1f) / 16f;
        }
        return (first + Math.max(normal, 0) * DEPTH) / 16f;
    }

    private static boolean isAxisEnd(int corner, Face axis) {
        boolean high = axis.x != 0 ? (corner & 1) != 0
                : axis.y != 0 ? (corner & 2) != 0
                : (corner & 4) != 0;
        return (axis.x + axis.y + axis.z) > 0 ? high : !high;
    }

    private static boolean visible(int[] argb, int u, int v) {
        return (argb[v * SKIN_SIZE + u] >>> 24) >= MIN_ALPHA;
    }
}
