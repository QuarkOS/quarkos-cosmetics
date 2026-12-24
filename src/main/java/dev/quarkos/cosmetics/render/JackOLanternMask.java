package dev.quarkos.cosmetics.render;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

//? if >=26.3 {
/*import net.minecraft.util.LightCoordsUtil;

import static net.minecraft.util.LightCoordsUtil.FULL_BRIGHT;
*///?} else {
import net.minecraft.client.renderer.LightTexture;

import static net.minecraft.client.renderer.LightTexture.FULL_BRIGHT;
//?}

/** GeckoLib armor mask. A 180° roll and positive scale align the Bedrock cubes with the player head. */
public final class JackOLanternMask {
    public static final String ID = "quarkos:jack_o_lantern_mask";
    private static final Logger LOGGER = LoggerFactory.getLogger("quarkos_cosmetics");
    private static final Identifier GEO = Identifier.fromNamespaceAndPath("quarkos_cosmetics", "geo/jack_o_lantern_mask.geo.json");
    private static final Identifier TEXTURE = Identifier.fromNamespaceAndPath("quarkos_cosmetics", "textures/cosmetics/jack_o_lantern_mask.png");
    private static final Identifier GLOW = Identifier.fromNamespaceAndPath("quarkos_cosmetics", "textures/cosmetics/jack_o_lantern_mask_glow.png");
    /** One 80×80 candle frame, copied out of the strip. The entity sampler does not advance mcmeta. */
    private static final Identifier GLOW_FRAME = Identifier.fromNamespaceAndPath("quarkos_cosmetics", "dynamic/jack_o_lantern_glow_frame");
    /** The width and height of one frame in the vertical strips. */
    private static final float FRAME = 80f;
    static final int FRAMES = 24;
    /** Holds each candle frame for this many ticks. Matches the mcmeta frametime, with interpolation off. */
    private static final int FRAME_TICKS = 2;
    private static final String[] FACES = {"north", "south", "east", "west", "up", "down"};
    private static final float[] FACE_NX = {0f, 0f, 1f, -1f, 0f, 0f};
    private static final float[] FACE_NY = {0f, 0f, 0f, 0f, 1f, -1f};
    private static final float[] FACE_NZ = {-1f, 1f, 0f, 0f, 0f, 0f};
    static final int MENU = 3;
    //? if >=26.3 {
    /*static final boolean SHADE_MENU_CORES = true;
    *///?} else {
    static final boolean SHADE_MENU_CORES = false;
    //?}

    private static Model model;
    private static boolean failed;
    private static boolean loggedDet;
    /**
     * Combined-shader alpha. 255 is the shell texture. 128 is any carved glow texel.
     * The mask shader keeps dark red under the world's light and leaves orange and cream full bright.
     */
    private static int maskAlpha = 255;
    private static DynamicTexture glowFrame;
    private static int uploadedFrame = -1;
    /** Night spill on the rind around the carving. Off only for the comparison shot. */
    private static boolean spill = true;

    /** Comparison shots turn this off. The cores stay full bright either way. */
    public static void setSpill(boolean on) {
        spill = on;
    }

    public static void clearCache() {
        model = null;
        failed = false;
        uploadedFrame = -1;
    }

    /** One shell texel, in bedrock pixels. The candle cubes and the face grid share this step. */
    private static final float TEXEL = 0.9224f;

    private JackOLanternMask() {
    }

    public static void draw(PoseStack pose, CosmeticDrawer.Submitter submitter, int light, ModelPart head,
                            float offsetX, float offsetY, float offsetZ, boolean wardrobePreview) {
        Model loaded = load();
        if (loaded == null) {
            return;
        }
        int tick = Minecraft.getInstance().player == null ? 0 : Minecraft.getInstance().player.tickCount;
        tick = (int) dev.quarkos.cosmetics.harness.ClientHarness.releaseAge(tick);
        pose.pushPose();
        head.translateAndRotate(pose);
        // Call order is outer-first. The vertex sees the pixel translate, then the
        // uniform scale, then the roll. A negative Y scale would flip the winding.
        //? if >=26.3 {
        /*pose.rotate(new Quaternionf().rotationZ((float) Math.PI));
        *///?} else {
        pose.mulPose(new Quaternionf().rotationZ((float) Math.PI));
        //?}
        pose.scale(1f / 16f, 1f / 16f, 1f / 16f);
        pose.translate(-offsetX, -24f + offsetY, offsetZ);
        int frame = Math.floorMod(tick / FRAME_TICKS, FRAMES);
        //? if >=1.21.11 {
        if (wardrobePreview) {
            submitMenu(pose, submitter, loaded, frame);
            pose.popPose();
            return;
        }
        //?}
        Matrix4f view = new Matrix4f(pose.last().pose());
        uploadGlowFrame(loaded, frame);
        if (!loggedDet) {
            loggedDet = true;
            LOGGER.info("mask pose det {} candle frame {} of {}", String.format(Locale.ROOT, "%.8g", view.determinant()), frame, FRAMES);
        }
        Matrix3f normals = new Matrix3f(view);
        if (Math.abs(normals.determinant()) > 0.0000001f) {
            normals.invert().transpose();
        }
        //? if >=1.21.11 && <26.3 {
        if (deferred) {
            // The entity batch drops the mask on some frames. Redraw it after the world, pose held from this submit.
            hold(view, normals, frame, loaded, light);
        } else {
            submitLayers(submitter, pose, view, normals, light, loaded, frame);
        }
        //?} else {
        /*submitLayers(submitter, pose, view, normals, light, loaded, frame);
        *///?}
        pose.popPose();
    }

    //? if >=1.21.11 && <26.3 {
    private static boolean deferred;
    private static Matrix4f heldView;
    private static Matrix3f heldNormals;
    private static int heldFrame;
    private static int heldLight;
    private static Model heldModel;
    private static boolean loggedFlush;
    /** Big enough for every lit face. The 8 KB builder overflowed and the mesh was dropped. */
    private static final com.mojang.blaze3d.vertex.ByteBufferBuilder GLOW_BYTES = new com.mojang.blaze3d.vertex.ByteBufferBuilder(1048576);

    /** The shell and the candle share one custom-geometry map, so the shell can paint over the flame. Draw the flame after entities instead. */
    public static void useDeferredGlow() {
        deferred = true;
    }

    public static void flush() {
        if (heldView == null || heldModel == null) {
            return;
        }
        // Entity positions are already camera-relative. The shader still multiplies by the
        // camera rotation, and that rotation is not on the stack once the entity batch ends.
        org.joml.Matrix4fStack stack = com.mojang.blaze3d.systems.RenderSystem.getModelViewStack();
        stack.pushMatrix();
        net.minecraft.client.Camera camera = Minecraft.getInstance().gameRenderer.getMainCamera();
        Matrix4f viewRotation = new Matrix4f().rotation(camera.rotation().conjugate());
        stack.identity().mul(viewRotation);
        com.mojang.blaze3d.systems.RenderSystem.disableScissorForRenderTypeDraws();
        if (!loggedFlush) {
            loggedFlush = true;
            LOGGER.info("mask glow flush frame {}", heldFrame);
        }
        // The world may still be aimed at another color target. The screenshot reads the main
        // target, so the candle has to land there or whole frames come back with the rind only.
        var main = net.minecraft.client.Minecraft.getInstance().getMainRenderTarget();
        var previousColor = com.mojang.blaze3d.systems.RenderSystem.outputColorTextureOverride;
        var previousDepth = com.mojang.blaze3d.systems.RenderSystem.outputDepthTextureOverride;
        com.mojang.blaze3d.systems.RenderSystem.outputColorTextureOverride = main.getColorTextureView();
        com.mojang.blaze3d.systems.RenderSystem.outputDepthTextureOverride = main.getDepthTextureView();
        GLOW_BYTES.clear();
        try {
            uploadGlowFrame(heldModel, heldFrame);
            var source = net.minecraft.client.renderer.MultiBufferSource.immediate(GLOW_BYTES);
            // One mesh. Two immediate draws dropped the candle, and the entity batch lets the rind cover it.
            var consumer = source.getBuffer(MaskGlow.combined(TEXTURE, glowSampler()));
            maskAlpha = 255;
            paint(consumer, heldView, heldNormals, heldLight, heldModel, heldFrame, 0);
            maskAlpha = 128;
            paint(consumer, heldView, heldNormals, heldLight, heldModel, heldFrame, 2);
            // Same alpha as the recess. A lower alpha was dropped, so the flame never reached the shader.
            // The shader tells the candle cores from the red by the texel's own green.
            paint(consumer, heldView, heldNormals, FULL_BRIGHT, heldModel, heldFrame, 1);
            maskAlpha = 255;
            source.endBatch();
            org.lwjgl.opengl.GL11.glFinish();
        } finally {
            com.mojang.blaze3d.systems.RenderSystem.outputColorTextureOverride = previousColor;
            com.mojang.blaze3d.systems.RenderSystem.outputDepthTextureOverride = previousDepth;
            GLOW_BYTES.clear();
            stack.popMatrix();
            // Drop the pose after this frame. Otherwise the last mask keeps painting on later cosmetics.
            heldView = null;
            heldNormals = null;
            heldModel = null;
        }
    }

    private static void hold(Matrix4f view, Matrix3f normals, int frame, Model loaded, int light) {
        heldView = new Matrix4f(view);
        heldNormals = new Matrix3f(normals);
        heldFrame = frame;
        heldLight = light;
        heldModel = loaded;
    }
    //?}

    /**
     * Copy the selected glow frame into an 80×80 texture so the world pass samples the
     * same frame that selected its carved texels.
     */
    private static void uploadGlowFrame(Model loaded, int frame) {
        SkinImages.Pixels glow = loaded == null ? null : loaded.glowPixels;
        if (glow == null || glow.width() < (int) FRAME || glow.height() < (int) FRAME * FRAMES) {
            return;
        }
        int index = Math.floorMod(frame, FRAMES);
        if (glowFrame != null && uploadedFrame == index) {
            return;
        }
        NativeImage image = glowFrame == null ? new NativeImage((int) FRAME, (int) FRAME, false) : glowFrame.getPixels();
        if (image == null) {
            return;
        }
        int y0 = index * (int) FRAME;
        for (int y = 0; y < (int) FRAME; y++) {
            for (int x = 0; x < (int) FRAME; x++) {
                int argb = glow.argb()[(y0 + y) * glow.width() + x];
                //? if >=1.21.11 {
                image.setPixel(x, y, argb);
                //?} else {
                /*int alpha = (argb >>> 24) & 255;
                int red = (argb >> 16) & 255;
                int green = (argb >> 8) & 255;
                int blue = argb & 255;
                int abgr = (alpha << 24) | (blue << 16) | (green << 8) | red;
                image.setPixelRGBA(x, y, abgr);
                *///?}
            }
        }
        if (glowFrame == null) {
            //? if >=1.21.11 {
            glowFrame = new DynamicTexture(() -> GLOW_FRAME.toString(), image);
            //?} else {
            glowFrame = new DynamicTexture(image);
            //?}
            Minecraft.getInstance().getTextureManager().register(GLOW_FRAME, glowFrame);
        }
        glowFrame.upload();
        uploadedFrame = index;
    }

    private static Identifier glowSampler() {
        return glowFrame == null ? GLOW : GLOW_FRAME;
    }

    /**
     * Shell texture under the world's light, then the carved glow texels on the same faces.
     * The 25 candle quads are not a face-plane overlay.
     */
    private static void submitLayers(CosmeticDrawer.Submitter submitter, PoseStack pose, Matrix4f view, Matrix3f normals,
                                     int light, Model loaded, int frame) {
        maskAlpha = 255;
        Identifier glow = glowSampler();
        submitter.submit(pose, TEXTURE, CosmeticDrawer.Pass.CUTOUT, consumer -> paint(consumer, view, normals, light, loaded, frame, 0));
        submitter.submit(pose, glow, CosmeticDrawer.Pass.CUTOUT, consumer -> paint(consumer, view, normals, light, loaded, frame, 2));
        submitter.submit(pose, glow, CosmeticDrawer.Pass.GLOW, consumer -> paint(consumer, view, normals, FULL_BRIGHT, loaded, frame, 1));
    }

    //? if >=1.21.11 {
    static void portrait(PoseStack pose, CosmeticDrawer.Submitter submitter) {
        Model loaded = load();
        if (loaded == null) {
            return;
        }
        pose.pushPose();
        //? if >=26.3 {
        /*pose.rotate(new Quaternionf().rotationZ((float) Math.PI));
        *///?} else {
        pose.mulPose(new Quaternionf().rotationZ((float) Math.PI));
        //?}
        pose.scale(1f / 16f, 1f / 16f, 1f / 16f);
        submitMenu(pose, submitter, loaded, 0);
        pose.popPose();
    }

    private static void submitMenu(PoseStack pose, CosmeticDrawer.Submitter submitter, Model loaded, int frame) {
        if (loaded.shellPixels == null) {
            return;
        }
        Matrix4f view = new Matrix4f(pose.last().pose());
        Matrix3f normals = new Matrix3f(pose.last().normal());
        submitter.submit(pose, null, CosmeticDrawer.Pass.MASK_MENU,
                consumer -> paint(consumer, view, normals, FULL_BRIGHT, loaded, frame, MENU, 255));
    }
    //?}

    /** World batches select one of the shell, bright cores, or red recesses. */
    private static void paint(VertexConsumer consumer, Matrix4f view, Matrix3f normals, int light, Model loaded, int frame, int kind) {
        paint(consumer, view, normals, light, loaded, frame, kind, kind == 0 ? 255 : maskAlpha, spill);
    }

    private static void paint(VertexConsumer consumer, Matrix4f view, Matrix3f normals, int light, Model loaded,
                              int frame, int kind, int alpha) {
        paint(consumer, view, normals, light, loaded, frame, kind, alpha, spill);
    }

    static void paint(VertexConsumer consumer, Matrix4f view, Matrix3f normals, int light, Model loaded,
                      int frame, int kind, int alpha, boolean applySpill) {
        BakedPass pass = loaded.pass(frame, kind);
        int quadCount = pass.quadCount;
        if (quadCount == 0) {
            return;
        }
        float[] transformedNormals = new float[FACES.length * 3];
        Vector3f tmpNormal = new Vector3f();
        for (int i = 0; i < FACES.length; i++) {
            tmpNormal.set(FACE_NX[i], FACE_NY[i], FACE_NZ[i]);
            normals.transform(tmpNormal);
            if (tmpNormal.lengthSquared() > 0.0001f) {
                tmpNormal.normalize();
            }
            int base = i * 3;
            transformedNormals[base] = tmpNormal.x;
            transformedNormals[base + 1] = tmpNormal.y;
            transformedNormals[base + 2] = tmpNormal.z;
        }
        boolean menu = kind == MENU;
        boolean core = kind == MaskTexels.CORE;
        boolean useSpill = applySpill && !menu && !core;
        int worldBlock = useSpill ? blockLight(light) : 0;
        int worldSky = useSpill ? skyLight(light) : 0;
        int defaultColor = (alpha << 24) | 0xffffff;
        int overlay = OverlayTexture.pack(0, 10);
        float[] positions = pass.positions;
        float[] uvs = pass.uvs;
        byte[] faceIndices = pass.faceIndices;
        byte[] spillBlocks = pass.spillBlocks;
        int[] menuColors = pass.menuColors;
        Vector3f tmpPos = new Vector3f();
        for (int q = 0; q < quadCount; q++) {
            int color = menu ? menuColors[q] : defaultColor;
            int texelLight;
            if (core) {
                texelLight = FULL_BRIGHT;
            } else if (menu) {
                texelLight = spillBlocks[q] != 0 ? FULL_BRIGHT : light;
            } else if (useSpill) {
                int sb = spillBlocks[q];
                texelLight = sb > worldBlock ? packLight(sb, worldSky) : light;
            } else {
                texelLight = light;
            }
            int nBase = faceIndices[q] * 3;
            float nx = transformedNormals[nBase];
            float ny = transformedNormals[nBase + 1];
            float nz = transformedNormals[nBase + 2];
            int uvBase = q * 2;
            float tu = uvs[uvBase];
            float tv = uvs[uvBase + 1];
            int pBase = q * 12;
            vertex(consumer, view, tmpPos, positions[pBase], positions[pBase + 1], positions[pBase + 2], tu, tv, overlay, texelLight, color, nx, ny, nz);
            vertex(consumer, view, tmpPos, positions[pBase + 3], positions[pBase + 4], positions[pBase + 5], tu, tv, overlay, texelLight, color, nx, ny, nz);
            vertex(consumer, view, tmpPos, positions[pBase + 6], positions[pBase + 7], positions[pBase + 8], tu, tv, overlay, texelLight, color, nx, ny, nz);
            vertex(consumer, view, tmpPos, positions[pBase + 9], positions[pBase + 10], positions[pBase + 11], tu, tv, overlay, texelLight, color, nx, ny, nz);
        }
    }

    static BakedPass bakePass(Model loaded, int frame, int kind) {
        int normalizedFrame = Math.floorMod(frame, FRAMES);
        QuadBuilder builder = new QuadBuilder(kind == MENU);
        for (Cube cube : loaded.cubes) {
            bakeCube(builder, loaded, cube, normalizedFrame, kind);
        }
        return builder.build();
    }

    private static void bakeCube(QuadBuilder builder, Model loaded, Cube cube, int frame, int kind) {
        // The 25 candle quads sit at z -6.1, in front of the carving, and their north UVs are
        // one texel each. They are not in the 60-element model. Drawing them caps the holes.
        if (cube.z0 <= -6.05f) {
            return;
        }
        float x0 = cube.x0;
        float y0 = cube.y0;
        float z0 = cube.z0;
        float x1 = cube.x1;
        float y1 = cube.y1;
        float z1 = cube.z1;
        // Same outward winding and face order as the chick cubes, in bedrock space.
        bakeFace(builder, loaded, cube, frame, kind, 2, x1, y1, z0, x1, y1, z1, x1, y0, z1, x1, y0, z0);
        bakeFace(builder, loaded, cube, frame, kind, 3, x0, y1, z1, x0, y1, z0, x0, y0, z0, x0, y0, z1);
        bakeFace(builder, loaded, cube, frame, kind, 0, x0, y1, z0, x1, y1, z0, x1, y0, z0, x0, y0, z0);
        bakeFace(builder, loaded, cube, frame, kind, 1, x1, y1, z1, x0, y1, z1, x0, y0, z1, x1, y0, z1);
        bakeFace(builder, loaded, cube, frame, kind, 4, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0);
        bakeFace(builder, loaded, cube, frame, kind, 5, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1);
    }

    private static void bakeFace(QuadBuilder builder, Model loaded, Cube cube, int frame, int kind, int faceIndex,
                                 float x0, float y0, float z0, float x1, float y1, float z1,
                                 float x2, float y2, float z2, float x3, float y3, float z3) {
        Uv uv = cube.faces[faceIndex];
        if (uv == null) {
            return;
        }
        float nx = FACE_NX[faceIndex];
        float ny = FACE_NY[faceIndex];
        float nz = FACE_NZ[faceIndex];
        bakeTexels(builder, loaded, frame, faceIndex, nx, ny, nz, kind, uv,
                x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3);
    }


    /**
     * 0 is a shell texel. 1 is an orange or cream core, green at least 64: the small flame inside
     * the eyes and the mouth. 2 is any other opaque glow texel, the dark-red recess. -1 is a clear
     * hole. The cut stays on that texel's own UV.
     */
    private static int carveClass(Model loaded, int frame, float su, float sv) {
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

    /**
     * Split a face on texel boundaries. Each texel keeps its own UV. The shell uses the world's
     * light. Carved texels use the glow strip's own colour. Yellow and cream cores are full bright.
     */
    private static void bakeTexels(QuadBuilder builder, Model loaded, int frame, int faceIndex,
                                   float nx, float ny, float nz, int kind, Uv uv,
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
        boolean menu = kind == MENU;
        // Keep the level's daylight shade on each outward face as the menu camera orbits.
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
                int menuColor = 0;
                if (menu) {
                    int glow = menuTexel(loaded.glowPixels, frame, tx, ty);
                    surface = MaskTexels.glowKind(glow);
                    int texel = surface == MaskTexels.SHELL ? menuTexel(loaded.shellPixels, frame, tx, ty) : glow;
                    float shade = surface == MaskTexels.CORE && !SHADE_MENU_CORES ? 1f : faceShade;
                    menuColor = MaskTexels.cutoutColor(texel, shade);
                    if (menuColor == 0) {
                        continue;
                    }
                } else if (carveClass(loaded, frame, tx + 0.5f, ty + 0.5f) != kind) {
                    continue;
                }
                float p00x = bilerpAxis(uLo, vLo, x0, x1, x2, x3);
                float p00y = bilerpAxis(uLo, vLo, y0, y1, y2, y3);
                float p00z = bilerpAxis(uLo, vLo, z0, z1, z2, z3);
                float p10x = bilerpAxis(uHi, vLo, x0, x1, x2, x3);
                float p10y = bilerpAxis(uHi, vLo, y0, y1, y2, y3);
                float p10z = bilerpAxis(uHi, vLo, z0, z1, z2, z3);
                float p11x = bilerpAxis(uHi, vHi, x0, x1, x2, x3);
                float p11y = bilerpAxis(uHi, vHi, y0, y1, y2, y3);
                float p11z = bilerpAxis(uHi, vHi, z0, z1, z2, z3);
                float p01x = bilerpAxis(uLo, vHi, x0, x1, x2, x3);
                float p01y = bilerpAxis(uLo, vHi, y0, y1, y2, y3);
                float p01z = bilerpAxis(uLo, vHi, z0, z1, z2, z3);
                float cx = (p00x + p10x + p11x + p01x) * 0.25f;
                float cy = (p00y + p10y + p11y + p01y) * 0.25f;
                float cz = (p00z + p10z + p11z + p01z) * 0.25f;
                byte spillBlock;
                if (menu) {
                    spillBlock = (byte) (surface == MaskTexels.CORE ? 15 : 0);
                } else if (surface != MaskTexels.CORE) {
                    spillBlock = spillBlock(loaded, frame, surface, cx, cy, cz);
                } else {
                    spillBlock = 0;
                }
                // The world samplers address one 80×80 frame. Sample the center of each texel.
                float tu = (tx + 0.5f) / FRAME;
                float tv = (ty + 0.5f) / FRAME;
                float overlap = surface == MaskTexels.SHELL ? SHELL_OVERLAP : 0.02f;
                // The flame sits a hair in front of the red recess so the two do not fight for depth.
                float bias = surface == MaskTexels.CORE ? 0.08f : surface == MaskTexels.RECESS ? 0.04f : 0f;
                builder.addQuad(faceIndex, spillBlock, menuColor, tu, tv, bias, nx, ny, nz, overlap,
                        cx, cy, cz, p00x, p00y, p00z, p10x, p10y, p10z, p11x, p11y, p11z, p01x, p01y, p01z);
            }
        }
    }

    private static int menuTexel(SkinImages.Pixels strip, int frame, int x, int y) {
        return strip == null ? 0 : MaskTexels.framePixel(strip.argb(), strip.width(), (int) FRAME, frame, x, y);
    }

    /**
     * Spill reaches this many texels past a carving quad. Three steps, so the rind is banded
     * and the outer band is gone on the dim candle frame.
     */
    private static final float SPILL_RADIUS = 1.55f;
    private static final int SPILL_STEPS = 3;
    /** Closest shell step sits this many block-light levels under the candle. Cores stay full bright. */
    private static final int SPILL_FIRST_DROP = 5;
    private static final int SPILL_STEP_DROP = 2;

    /**
     * Block-light level for a shell or recess texel near the eyes and mouth, or 0 outside the radius.
     * Day sky light is left alone. A recess is one step dimmer than the rind at the same distance.
     */
    static byte spillBlock(Model loaded, int frame, int kind, float x, float y, float z) {
        // Sky light level stays 15 on the surface at night. The lightmap darkens that column.
        // Block light is what still glows, so the spill is extra block light, not a sky test.
        float dist = openingDistance(loaded, x, y, z);
        if (dist == Float.MAX_VALUE) {
            return 0;
        }
        float texels = dist / TEXEL;
        if (texels >= SPILL_RADIUS) {
            return 0;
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
        return block > 0 ? (byte) block : 0;
    }

    static int blockLight(int packed) {
        //? if >=26.3 {
        /*return LightCoordsUtil.block(packed);
        *///?} else {
        return LightTexture.block(packed);
        //?}
    }

    static int skyLight(int packed) {
        //? if >=26.3 {
        /*return LightCoordsUtil.sky(packed);
        *///?} else {
        return LightTexture.sky(packed);
        //?}
    }

    static int packLight(int block, int sky) {
        //? if >=26.3 {
        /*return LightCoordsUtil.pack(block, sky);
        *///?} else {
        return LightTexture.pack(block, sky);
        //?}
    }

    /**
     * In-plane only. Neighbors share a covered edge so a raster crack cannot show the dark
     * cavity. Z is not grown, so the margin is not a second surface at a new depth.
     */
    private static final float SHELL_OVERLAP = 0.05f;

    /** Distance from a point to the nearest carving box. Zero means the point is inside one. */
    private static float openingDistance(Model loaded, float x, float y, float z) {
        float[] openings = loaded.openings;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < openings.length; i += 6) {
            float dx = outside(x, openings[i], openings[i + 3]);
            float dy = outside(y, openings[i + 1], openings[i + 4]);
            float dz = outside(z, openings[i + 2], openings[i + 5]);
            float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist < best) {
                best = dist;
            }
        }
        return best;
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

    private static float bilerpAxis(float u, float v, float a0, float a1, float a2, float a3) {
        return (1f - v) * ((1f - u) * a0 + u * a1) + v * ((1f - u) * a3 + u * a2);
    }

    private static void vertex(VertexConsumer consumer, Matrix4f view, Vector3f tmpPos, float x, float y, float z,
                               float u, float v, int overlay, int light, int color,
                               float nx, float ny, float nz) {
        view.transformPosition(x, y, z, tmpPos);
        consumer.addVertex(tmpPos.x, tmpPos.y, tmpPos.z)
                .setColor(color)
                .setUv(u, v)
                .setOverlay(overlay)
                .setLight(light)
                .setNormal(nx, ny, nz);
    }

    static boolean modelReady() {
        return load() != null;
    }

    private static Model load() {
        if (model != null || failed) {
            return model;
        }
        try {
            model = Model.parse();
        } catch (RuntimeException ex) {
            failed = true;
            LOGGER.error("jack-o'-lantern mask failed to load", ex);
        }
        return model;
    }

    static final class BakedPass {
        final int quadCount;
        final float[] positions;
        final float[] uvs;
        final byte[] faceIndices;
        final byte[] spillBlocks;
        final int[] menuColors;

        BakedPass(int quadCount, float[] positions, float[] uvs, byte[] faceIndices, byte[] spillBlocks, int[] menuColors) {
            this.quadCount = quadCount;
            this.positions = positions;
            this.uvs = uvs;
            this.faceIndices = faceIndices;
            this.spillBlocks = spillBlocks;
            this.menuColors = menuColors;
        }
    }

    private static final class QuadBuilder {
        private static final int INITIAL_CAPACITY = 64;
        private int count;
        private float[] positions = new float[INITIAL_CAPACITY * 12];
        private float[] uvs = new float[INITIAL_CAPACITY * 2];
        private byte[] faceIndices = new byte[INITIAL_CAPACITY];
        private byte[] spillBlocks = new byte[INITIAL_CAPACITY];
        private int[] menuColors;

        QuadBuilder(boolean menu) {
            this.menuColors = menu ? new int[INITIAL_CAPACITY] : null;
        }

        void addQuad(int faceIndex, byte spillBlock, int menuColor, float tu, float tv,
                     float bias, float nx, float ny, float nz, float overlap,
                     float cx, float cy, float cz,
                     float x0, float y0, float z0, float x1, float y1, float z1,
                     float x2, float y2, float z2, float x3, float y3, float z3) {
            ensureCapacity(count + 1);
            int pBase = count * 12;
            writeCorner(pBase, x0, y0, z0, cx, cy, cz, overlap, bias, nx, ny, nz);
            writeCorner(pBase + 3, x1, y1, z1, cx, cy, cz, overlap, bias, nx, ny, nz);
            writeCorner(pBase + 6, x2, y2, z2, cx, cy, cz, overlap, bias, nx, ny, nz);
            writeCorner(pBase + 9, x3, y3, z3, cx, cy, cz, overlap, bias, nx, ny, nz);
            int uvBase = count * 2;
            uvs[uvBase] = tu;
            uvs[uvBase + 1] = tv;
            faceIndices[count] = (byte) faceIndex;
            spillBlocks[count] = spillBlock;
            if (menuColors != null) {
                menuColors[count] = menuColor;
            }
            count++;
        }

        private void writeCorner(int offset, float x, float y, float z,
                                 float cx, float cy, float cz, float overlap,
                                 float bias, float nx, float ny, float nz) {
            // Push each corner out so neighboring quads overlap and the rasterizer cannot leave a crack.
            float dx = x - cx;
            float dy = y - cy;
            float dz = z - cz;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len > 1.0e-4f && overlap > 0f) {
                float scale = overlap / len;
                x += dx * scale;
                y += dy * scale;
                // Z stays put. Growing it laid the next strip on this one and the two hatched.
            }
            positions[offset] = x + nx * bias;
            positions[offset + 1] = y + ny * bias;
            positions[offset + 2] = z + nz * bias;
        }

        private void ensureCapacity(int needed) {
            if (needed <= faceIndices.length) {
                return;
            }
            int next = Math.max(needed, faceIndices.length * 2);
            positions = java.util.Arrays.copyOf(positions, next * 12);
            uvs = java.util.Arrays.copyOf(uvs, next * 2);
            faceIndices = java.util.Arrays.copyOf(faceIndices, next);
            spillBlocks = java.util.Arrays.copyOf(spillBlocks, next);
            if (menuColors != null) {
                menuColors = java.util.Arrays.copyOf(menuColors, next);
            }
        }

        BakedPass build() {
            return new BakedPass(
                    count,
                    java.util.Arrays.copyOf(positions, count * 12),
                    java.util.Arrays.copyOf(uvs, count * 2),
                    java.util.Arrays.copyOf(faceIndices, count),
                    java.util.Arrays.copyOf(spillBlocks, count),
                    menuColors == null ? null : java.util.Arrays.copyOf(menuColors, count)
            );
        }
    }

    static final class Model {
        final float textureWidth;
        final float textureHeight;
        final List<Cube> cubes;
        /** Glow strip. The alpha mask is the same on every bundled frame. */
        final SkinImages.Pixels glowPixels;
        /** Shell strip. The world uses frame zero for its alpha mask. */
        final SkinImages.Pixels shellPixels;
        /** x0, y0, z0, x1, y1, z1 of each carving cube. */
        final float[] openings;
        /** Block light of a bright candle frame, one entry per glow frame. Rings subtract from this. */
        final int[] frameLight;
        /** Cached baked quad arrays indexed by normalized frame (0..23) and pass kind (0..3). */
        final BakedPass[][] bakedPasses = new BakedPass[FRAMES][4];

        Model(float textureWidth, float textureHeight, List<Cube> cubes, SkinImages.Pixels glowPixels,
              SkinImages.Pixels shellPixels, float[] openings, int[] frameLight) {
            this.textureWidth = textureWidth;
            this.textureHeight = textureHeight;
            this.cubes = cubes;
            this.glowPixels = glowPixels;
            this.shellPixels = shellPixels;
            this.openings = openings;
            this.frameLight = frameLight;
        }

        BakedPass pass(int frame, int kind) {
            int index = Math.floorMod(frame, FRAMES);
            BakedPass cached = bakedPasses[index][kind];
            if (cached == null) {
                cached = bakePass(this, index, kind);
                bakedPasses[index][kind] = cached;
            }
            return cached;
        }

        static Model parse() {
            var resource = Minecraft.getInstance().getResourceManager().getResource(GEO);
            if (resource.isEmpty()) {
                throw new IllegalStateException("missing " + GEO);
            }
            try (InputStream stream = resource.get().open()) {
                return parse(stream, SkinImages.read(GLOW), SkinImages.read(TEXTURE));
            } catch (Exception ex) {
                throw new IllegalStateException("missing " + GEO, ex);
            }
        }

        static Model parse(InputStream geoStream, SkinImages.Pixels glowPixels, SkinImages.Pixels shellPixels) {
            com.fasterxml.jackson.databind.JsonNode root;
            try {
                root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(geoStream);
            } catch (Exception ex) {
                throw new IllegalStateException("missing " + GEO, ex);
            }
            com.fasterxml.jackson.databind.JsonNode geometry = root.path("minecraft:geometry").path(0);
            com.fasterxml.jackson.databind.JsonNode description = geometry.path("description");
            float width = (float) description.path("texture_width").asDouble(80);
            float height = (float) description.path("texture_height").asDouble(80);
            boolean[] glow = glowMask(glowPixels);
            List<Cube> cubes = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode bone : geometry.path("bones")) {
                if (!"armorHead".equals(bone.path("name").asText())) {
                    continue;
                }
                for (com.fasterxml.jackson.databind.JsonNode cube : bone.path("cubes")) {
                    cubes.add(Cube.read(cube, glow, (int) width));
                }
            }
            if (cubes.isEmpty()) {
                throw new IllegalStateException("armorHead has no cubes");
            }
            int lit = 0;
            int texels = 0;
            for (boolean on : glow) {
                if (on) {
                    texels++;
                }
            }
            for (Cube cube : cubes) {
                for (Uv face : cube.faces) {
                    if (face != null && face.glow) {
                        lit++;
                    }
                }
            }
            float[] openings = openingsOf(cubes);
            int[] frameLight = frameLight(glowPixels);
            LOGGER.info("mask cubes {} glow faces {} glow texels {} candle steps {}", cubes.size(), lit, texels, java.util.Arrays.toString(frameLight));
            return new Model(width, height, cubes, glowPixels, shellPixels, openings, frameLight);
        }

        private static float[] openingsOf(List<Cube> cubes) {
            int count = 0;
            for (Cube cube : cubes) {
                if (cube.z0 <= -6.05f) {
                    count++;
                }
            }
            float[] openings = new float[count * 6];
            int i = 0;
            for (Cube cube : cubes) {
                if (cube.z0 > -6.05f) {
                    continue;
                }
                openings[i++] = cube.x0;
                openings[i++] = cube.y0;
                openings[i++] = cube.z0;
                openings[i++] = cube.x1;
                openings[i++] = cube.y1;
                openings[i++] = cube.z1;
            }
            return openings;
        }

        /** Brightest opaque texel of each glow frame, as a block-light level. Frames do not blend. */
        private static int[] frameLight(SkinImages.Pixels pixels) {
            int[] levels = new int[FRAMES];
            if (pixels == null) {
                java.util.Arrays.fill(levels, 15);
                return levels;
            }
            int frame = (int) FRAME;
            for (int f = 0; f < FRAMES; f++) {
                int y0 = f * frame;
                float max = 0f;
                if (y0 + frame <= pixels.height()) {
                    for (int y = 0; y < frame; y++) {
                        for (int x = 0; x < frame && x < pixels.width(); x++) {
                            int argb = pixels.argb()[(y0 + y) * pixels.width() + x];
                            if (((argb >>> 24) & 255) == 0) {
                                continue;
                            }
                            int red = (argb >> 16) & 255;
                            int green = (argb >> 8) & 255;
                            int blue = argb & 255;
                            float luma = 0.299f * red + 0.587f * green + 0.114f * blue;
                            if (luma > max) {
                                max = luma;
                            }
                        }
                    }
                }
                int level = Math.round(max * 15f / 240f);
                if (level < 0) {
                    level = 0;
                } else if (level > 15) {
                    level = 15;
                }
                levels[f] = level;
            }
            return levels;
        }

        /** Frame 0 of the glow strip. The lit mask is the same rectangle on every frame. */
        private static boolean[] glowMask(SkinImages.Pixels pixels) {
            if (pixels == null) {
                return new boolean[0];
            }
            boolean[] mask = new boolean[pixels.width() * Math.min(pixels.width(), pixels.height())];
            int frame = Math.min(pixels.width(), pixels.height());
            for (int y = 0; y < frame; y++) {
                for (int x = 0; x < pixels.width(); x++) {
                    int argb = pixels.argb()[y * pixels.width() + x];
                    mask[y * pixels.width() + x] = ((argb >>> 24) & 255) > 0;
                }
            }
            return mask;
        }
    }

    static final class Uv {
        final float u1;
        final float v1;
        final float u2;
        final float v2;
        final boolean glow;

        Uv(float u1, float v1, float u2, float v2, boolean glow) {
            this.u1 = u1;
            this.v1 = v1;
            this.u2 = u2;
            this.v2 = v2;
            this.glow = glow;
        }
    }

    static final class Cube {
        final float x0;
        final float y0;
        final float z0;
        final float x1;
        final float y1;
        final float z1;
        final Uv[] faces = new Uv[FACES.length];

        Cube(float x0, float y0, float z0, float x1, float y1, float z1) {
            this.x0 = x0;
            this.y0 = y0;
            this.z0 = z0;
            this.x1 = x1;
            this.y1 = y1;
            this.z1 = z1;
        }

        Uv uv(String name) {
            for (int i = 0; i < FACES.length; i++) {
                if (FACES[i].equals(name)) {
                    return faces[i];
                }
            }
            return null;
        }

        static Cube read(com.fasterxml.jackson.databind.JsonNode node, boolean[] glow, int frame) {
            float[] origin = vec(node.get("origin"));
            float[] size = vec(node.get("size"));
            Cube cube = new Cube(origin[0], origin[1], origin[2], origin[0] + size[0], origin[1] + size[1], origin[2] + size[2]);
            com.fasterxml.jackson.databind.JsonNode uv = node.path("uv");
            for (int i = 0; i < FACES.length; i++) {
                com.fasterxml.jackson.databind.JsonNode face = uv.path(FACES[i]);
                if (!face.isObject()) {
                    continue;
                }
                float u = (float) face.path("uv").path(0).asDouble();
                float v = (float) face.path("uv").path(1).asDouble();
                float uw = (float) face.path("uv_size").path(0).asDouble();
                float vh = (float) face.path("uv_size").path(1).asDouble();
                cube.faces[i] = new Uv(u, v, u + uw, v + vh, lit(glow, frame, u, v, u + uw, v + vh));
            }
            return cube;
        }

        private static boolean lit(boolean[] glow, int frame, float u1, float v1, float u2, float v2) {
            if (glow.length == 0 || frame <= 0) {
                return false;
            }
            int x0 = Math.max(0, (int) Math.floor(Math.min(u1, u2)));
            int y0 = Math.max(0, (int) Math.floor(Math.min(v1, v2)));
            int x1 = Math.min(frame - 1, (int) Math.ceil(Math.max(u1, u2)) - 1);
            int y1 = Math.min(frame - 1, (int) Math.ceil(Math.max(v1, v2)) - 1);
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    if (glow[y * frame + x]) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static float[] vec(com.fasterxml.jackson.databind.JsonNode node) {
            return new float[] {
                    (float) node.get(0).asDouble(),
                    (float) node.get(1).asDouble(),
                    (float) node.get(2).asDouble()
            };
        }
    }
}
