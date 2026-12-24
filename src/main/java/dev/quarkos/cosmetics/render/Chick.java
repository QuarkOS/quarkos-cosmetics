package dev.quarkos.cosmetics.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.quarkos.cosmetics.config.ClientSettings;
import dev.quarkos.cosmetics.model.CosmeticModel;
import dev.quarkos.cosmetics.model.Slot;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * One delivered chick, geometry.chick. Bedrock pixels are scaled by 1/16 once
 * and drawn with cutout, same as the kite wings. The equipment slot is the perch.
 */
public final class Chick {
    public static final String ID = "quarkos:chick";
    private static final Logger LOGGER = LoggerFactory.getLogger("quarkos_cosmetics");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Identifier TEXTURE = Identifier.fromNamespaceAndPath("quarkos_cosmetics", "textures/cosmetics/chick.png");
    private static final String GEO = "/assets/quarkos_cosmetics/geckolib/models/chick.geo.json";
    private static final String ANIMATION = "/assets/quarkos_cosmetics/geckolib/animations/chick.animation.json";
    private static final float[] ZERO = new float[3];
    private static final float[] ONE = {1f, 1f, 1f};
    private static final String WALK_CLIP = "walk";
    private static final String SETTLE_CLIP = "settle";
    private static final String SLEEP_CLIP = "sleep";
    /** 1.25 s from the perch to the chest, inside the 1–1.5 s window. */
    private static final float TRAVEL_TICKS = 25f;
    private static final int SIT_AFTER_TICKS = 60;
    static final int SCAN_INTERVAL_TICKS = 4;
    private static final String LEFT_LEG = "left_leg";
    private static final String RIGHT_LEG = "right_leg";

    private static Model model;
    private static boolean failed;
    private static String heldClip;
    private static Float heldSeconds;
    private static Player bound;
    private static boolean boundHelmet;
    private static boolean boundHat;
    private static float boundLeftSleeve;
    private static float boundRightSleeve;
    private static Slot measuredSlot;
    private static PerchMeasurement perchMeasurement;
    private static final Map<UUID, Mood> MOODS = new LinkedHashMap<>();
    private static final Set<String> POSE_DET = new HashSet<>();
    private static final Set<String> BONE_DET = new HashSet<>();
    private static String logged = "";
    private static UUID drawPlayer;
    private static float drawAge = Float.NaN;
    private static int drawSubmits;
    private static int drawPaints;
    private static int drawTick = -1;
    private static String drawSlot = "";
    private static boolean drawChest;
    private static boolean loggedSecond;

    private Chick() {
    }

    public static boolean isPerch(Slot slot) {
        return slot != null && slot.isChickPerch();
    }

    public static boolean draws(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        if (ID.equals(id) || ClientSettings.get().isChickGallery(id)) {
            return true;
        }
        ModelLibrary.Resolved resolved = ModelLibrary.resolve(id);
        if (resolved == null) {
            return false;
        }
        for (CosmeticModel.Element element : resolved.model().elements) {
            if ("geometry.chick".equals(element.name())) {
                return true;
            }
        }
        return false;
    }

    /** Harness hold. A null clip follows the player. A null time plays the clip. */
    public static void hold(String clip, Float seconds) {
        heldClip = clip == null || clip.isBlank() ? null : clip;
        heldSeconds = seconds;
    }

    /** Drop a carried-over bed trip so the next shot starts on the perch. */
    public static void resetBed() {
        for (Mood mood : MOODS.values()) {
            mood.bed = Bed.PERCH;
            mood.trip = 0f;
            mood.lastBedTick = -1;
            mood.phaseTick = -1;
            mood.bedLogged = "";
        }
    }

    /** True once the in-bed settle has finished and the sleep loop is playing. */
    public static boolean asleep() {
        if (bound == null) {
            return false;
        }
        Mood mood = MOODS.get(bound.getUUID());
        return mood != null && mood.bed == Bed.ASLEEP;
    }

    public static void bind(Player player, boolean helmet, boolean hatLayer, ModelPart leftSleeve, ModelPart rightSleeve,
                            boolean skinShell) {
        bound = player;
        boundHelmet = helmet;
        boundHat = hatLayer;
        float sleeveDepth = skinShell ? SkinShell.DEPTH : 0.25f;
        boundLeftSleeve = leftSleeve.visible && !leftSleeve.skipDraw ? sleeveDepth : 0f;
        boundRightSleeve = rightSleeve.visible && !rightSleeve.skipDraw ? sleeveDepth : 0f;
    }

    public record PerchMeasurement(float gapPx, float widthRatio) {
    }

    public static void startPerchMeasurement(Slot slot) {
        measuredSlot = slot;
        perchMeasurement = null;
    }

    public static PerchMeasurement finishPerchMeasurement() {
        measuredSlot = null;
        return perchMeasurement;
    }

    public static void draw(PoseStack pose, CosmeticDrawer.Submitter submitter, int light, float age, Slot slot,
                            ModelPart part, ModelPart body, boolean measureSelf) {
        Model loaded = load();
        if (loaded == null) {
            return;
        }
        Sample sample = sample(loaded, slot, age);
        if (sample == null) {
            return;
        }
        String announce = sample.clip + "@" + slot.wire;
        if (!announce.equals(logged)) {
            logged = announce;
            LOGGER.info("chick playing {} at {}s on {}", sample.clip, sample.time, slot.wire);
        }
        float scale = loaded.perchScale;
        Place perch = perch(slot, part);
        Place place = place(pose, perch, body);
        boolean perched = place == perch;
        Map<String, Matrix4f> bones = boneTransforms(loaded, sample);
        Bounds animated = bounds(loaded, bones, null);
        float contactY = animated.minY;
        if (perched) {
            plantFeet(bones, animated, plantedWeight(sample));
            if ("happy".equals(sample.clip) || "happy".equals(sample.fromClip)) {
                contactY -= sample.position(loaded, "root")[1];
            }
        }
        noteSubmit(slot, age, place.world != null);
        pose.pushPose();
        if (place.world != null) {
            // The bed rotation is already on this stack. Drop it. Feet sit in world space.
            pose.setIdentity();
            pose.translate(place.world.x, place.world.y, place.world.z);
        } else {
            place.part.translateAndRotate(pose);
        }
        // Bedrock +Y is up. A 180° roll stands the chick up. A negative Y scale would
        // mirror it, flip the winding, and draw the inside faces.
        bedrock(pose);
        Matrix4f perchFrame = perched && measuredSlot == slot && measureSelf
                ? new Matrix4f(pose.last().pose()) : null;
        if (place.world == null) {
            // The roll negates X compared with a Y mirror. The perch stays on the same side.
            pose.translate(-place.x, place.y, place.z);
        }
        if (place.turn != null) {
            //? if >=26.3 {
            /*pose.rotate(place.turn);
            *///?} else {
            pose.mulPose(place.turn);
            //?}
        }
        pose.translate(0f, ChickPerch.anchorOffset(contactY, scale), 0f);
        pose.scale(scale, scale, scale);
        Matrix4f view = new Matrix4f(pose.last().pose());
        if (perchFrame != null) {
            Bounds placed = bounds(loaded, bones, perchFrame.invert().mul(view));
            float leftGap = placed.leftSoleY - perch.y;
            float rightGap = placed.rightSoleY - perch.y;
            float gap = Math.abs(leftGap) >= Math.abs(rightGap) ? leftGap : rightGap;
            perchMeasurement = new PerchMeasurement(gap, placed.width() / ChickPerch.HEAD_WIDTH_PX);
        }
        logPoseDet(slot, view);
        Matrix3f normals = new Matrix3f(pose.last().normal());
        submitter.submit(pose, TEXTURE, CosmeticDrawer.Pass.CUTOUT, consumer -> {
            int quads = render(consumer, view, normals, light, loaded, bones);
            notePaint(quads);
        });
        pose.popPose();
    }

    //? if >=1.21.11 {
    static void portrait(PoseStack pose, CosmeticDrawer.Submitter submitter, int light) {
        Model loaded = load();
        if (loaded == null) {
            return;
        }
        pose.pushPose();
        bedrock(pose);
        Matrix4f view = new Matrix4f(pose.last().pose());
        Matrix3f normals = new Matrix3f(pose.last().normal());
        Map<String, Matrix4f> bones = boneTransforms(loaded, new Sample("sit", 0, null, 0, 1f));
        submitter.submit(pose, TEXTURE, CosmeticDrawer.Pass.CUTOUT,
                consumer -> render(consumer, view, normals, light, loaded, bones));
        pose.popPose();
    }
    //?}

    /** Bedrock pixels, upright, no mirror. Uniform and positive on every axis. */
    private static void bedrock(PoseStack pose) {
        //? if >=26.3 {
        /*pose.rotate(new Quaternionf().rotationZ((float) Math.PI));
        *///?} else {
        pose.mulPose(new Quaternionf().rotationZ((float) Math.PI));
        //?}
        pose.scale(1f / 16f, 1f / 16f, 1f / 16f);
    }

    private static void noteSubmit(Slot slot, float age, boolean chest) {
        UUID id = bound == null ? null : bound.getUUID();
        int tick = bound == null ? -1 : bound.tickCount;
        if (drawPaints > 0 && (id == null || drawPlayer == null || !id.equals(drawPlayer) || drawAge != age)) {
            logDraws();
            drawSubmits = 0;
            drawPaints = 0;
            loggedSecond = false;
        }
        if (drawSubmits == 0) {
            drawPlayer = id;
            drawAge = age;
            drawTick = tick;
            drawSlot = slot.wire;
            drawChest = chest;
        }
        drawSubmits++;
        if (drawSubmits == 2 && !loggedSecond) {
            loggedSecond = true;
            LOGGER.info("chick second submit slot={} chest={} firstSlot={} firstChest={} tick={}",
                    slot.wire, chest, drawSlot, drawChest, tick);
            int shown = 0;
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                if (!frame.getClassName().startsWith("dev.quarkos")) {
                    continue;
                }
                LOGGER.info("chick second at {}", frame);
                if (++shown >= 8) {
                    break;
                }
            }
        }
    }

    private static void notePaint(int quads) {
        drawPaints++;
        if (drawPaints == 2) {
            LOGGER.info("chick second paint quads={} submits={} tick={}", quads, drawSubmits, drawTick);
        }
    }

    private static void logDraws() {
        LOGGER.info("chick draws {} player {} tick {}", drawPaints, drawPlayer, drawTick);
    }

    /** One line each for the head perch, the shoulder perch, the walk, and the chest. */
    private static void logPoseDet(Slot slot, Matrix4f view) {
        Mood mood = bound == null ? null : MOODS.get(bound.getUUID());
        Bed bed = mood == null ? Bed.PERCH : mood.bed;
        String state = switch (bed) {
            case TO_CHEST -> "walk";
            case SETTLE, ASLEEP -> "chest";
            case PERCH -> slot == Slot.HAT ? "head" : "shoulder";
            default -> null;
        };
        if (state == null || !POSE_DET.add(state)) {
            return;
        }
        float det = view.determinant();
        LOGGER.info("chick pose det {} = {}", state, String.format(Locale.ROOT, "%.8g", det));
    }

    /**
     * Head and shoulder stay on their parts. Once the player is in bed the chick leaves that
     * rotated standing frame: it walks in world space onto the top of the chest, feet down,
     * body level with world up, beak toward the pillow. After it arrives it sits. The bed
     * rotation never rides along.
     */
    private static Place place(PoseStack pose, Place perch, ModelPart body) {
        Mood mood = bound == null ? null : MOODS.get(bound.getUUID());
        if (heldClip != null || mood == null || mood.bed == Bed.PERCH) {
            return perch;
        }
        return bound.isSleeping() ? onChest(pose, body, perch, mood) : alongBody(pose, body, perch, mood);
    }

    /** Awake return trip. The player model is standing again, so body space is the perch frame. */
    private static Place alongBody(PoseStack pose, ModelPart body, Place perch, Mood mood) {
        Matrix4f toBody = bodyPixels(pose, body);
        Vector3f start = toBody(toBody, anchor(pose, perch.part, perch.x, perch.y, perch.z));
        Vector3f startUp = axis(pose, toBody, perch, 0f, 1f, 0f);
        Vector3f startBeak = axis(pose, toBody, perch, 0f, 0f, -1f);
        Vector3f outward = new Vector3f(0f, 0f, -1f);
        Vector3f surface = new Vector3f(0f, -4.5f, -2f);
        Vector3f chest = new Vector3f(surface).fma(0.1f, outward);
        Vector3f control = new Vector3f(chest).add(0f, 8f, -6f);
        boolean settled = mood.bed == Bed.SETTLE || mood.bed == Bed.ASLEEP;
        float s = settled ? 1f : smooth(mood.trip);
        Vector3f pos = settled ? new Vector3f(chest) : bezier(start, control, chest, s);
        Vector3f up;
        Vector3f beak;
        if (settled) {
            up = outward;
            beak = new Vector3f(0f, -1f, 0f);
        } else {
            float upBlend = smooth(Math.min(1f, s / 0.3f));
            up = new Vector3f(startUp).lerp(outward, upBlend);
            if (up.lengthSquared() < 1.0e-6f) {
                up.set(outward);
            }
            up.normalize();
            Vector3f tangent = bezierTangent(start, control, chest, Math.max(0.001f, Math.min(0.999f, s)));
            if (mood.bed == Bed.TO_PERCH) {
                tangent.negate();
            }
            beak = new Vector3f(tangent).fma(-tangent.dot(up), up);
            if (beak.lengthSquared() < 0.04f) {
                beak.set(startBeak).fma(-startBeak.dot(up), up);
            }
            float align = mood.bed == Bed.TO_PERCH || s <= 0.65f ? 0f : (s - 0.65f) / 0.35f;
            if (align > 0f) {
                Vector3f rest = new Vector3f(0f, -1f, 0f).fma(-new Vector3f(0f, -1f, 0f).dot(up), up);
                if (rest.lengthSquared() > 1.0e-4f && beak.lengthSquared() > 1.0e-4f) {
                    rest.normalize();
                    beak.normalize().lerp(rest, align);
                }
            }
        }
        return new Place(body, pos.x, pos.y, pos.z, facing(up, beak), null);
    }

    /**
     * In bed, the player renderer has already turned the standing model onto its side.
     * Put the chick on the chest in world space so that turn does not ride along.
     * The aim is pre-rolled: translate-space +Y is world down once the 180° roll lands.
     * The body stays level for the whole trip. The beak turns toward the pillow as it arrives.
     * Settle and sleep are the clips themselves: no extra bone pitch or position on top.
     */
    private static Place onChest(PoseStack pose, ModelPart body, Place perch, Mood mood) {
        Vector3f start = anchor(pose, perch.part, perch.x, perch.y, perch.z);
        Vector3f chest = anchor(pose, body, 0f, -4.5f, -2f);
        chest.y += 0.2f / 16f;
        Vector3f towardHead = new Vector3f(anchor(pose, body, 0f, 0f, 0f)).sub(anchor(pose, body, 0f, -8f, 0f));
        towardHead.y = 0f;
        if (towardHead.lengthSquared() < 1.0e-6f) {
            towardHead.set(0f, 0f, -1f);
        }
        towardHead.normalize();
        boolean arrived = mood.bed == Bed.SETTLE || mood.bed == Bed.ASLEEP;
        float s = arrived ? 1f : smooth(mood.trip);
        Vector3f control = new Vector3f(start).lerp(chest, 0.5f);
        control.y += 8f / 16f;
        Vector3f pos = arrived ? new Vector3f(chest) : bezier(start, control, chest, s);
        Vector3f up = new Vector3f(0f, -1f, 0f);
        Vector3f dir = new Vector3f(towardHead);
        if (!arrived) {
            Vector3f tangent = bezierTangent(start, control, chest, Math.max(0.001f, Math.min(0.999f, s)));
            if (mood.bed == Bed.TO_PERCH) {
                tangent.negate();
            }
            tangent.y = 0f;
            if (tangent.lengthSquared() > 1.0e-4f) {
                dir.set(tangent).normalize();
            }
            float align = s <= 0.65f ? 0f : (s - 0.65f) / 0.35f;
            if (align > 0f) {
                dir.lerp(towardHead, align).normalize();
            }
        }
        // The roll is applied after this aim. Pre-roll X and Y so the beak still
        // points at the pillow and the feet still point down, without a mirror.
        Vector3f aim = new Vector3f(-dir.x, -dir.y, dir.z);
        return new Place(body, 0f, 0f, 0f, facing(up, aim), pos);
    }

    private static Place perch(Slot slot, ModelPart part) {
        if (slot == Slot.HAT) {
            return new Place(part, 0f, ChickPerch.headSurfaceY(boundHelmet, boundHat), 0f, null, null);
        }
        boolean left = slot == Slot.SHOULDER_LEFT;
        // The slim arm's center keeps the feet within both arm widths. Its top is 2 px above the pivot.
        float x = left ? 0.5f : -0.5f;
        float sleeve = left ? boundLeftSleeve : boundRightSleeve;
        return new Place(part, x, 2f + sleeve, 0f, null, null);
    }

    private static boolean planted(String clip) {
        return "idle".equals(clip) || "peck".equals(clip) || "sit".equals(clip) || SLEEP_CLIP.equals(clip);
    }

    private static float plantedWeight(Sample sample) {
        if (planted(sample.clip)) {
            return 1f;
        }
        return planted(sample.fromClip) ? 1f - sample.blend : 0f;
    }

    private static void updateBed(Player player, Mood mood, Model loaded, float age) {
        int tick = player.tickCount;
        if (tick == mood.lastBedTick) {
            return;
        }
        int steps = mood.lastBedTick < 0 ? 1 : Math.max(1, tick - mood.lastBedTick);
        mood.lastBedTick = tick;
        boolean sleeping = player.isSleeping();
        Clip settle = loaded.clips.get(SETTLE_CLIP);
        double settleLen = settle == null || settle.length <= 0.0001 ? 0.8 : settle.length;
        int settleTicks = Math.max(1, (int) Math.round(settleLen * 20.0));
        switch (mood.bed) {
            case PERCH -> {
                if (sleeping) {
                    enter(mood, Bed.TO_CHEST, age);
                    mood.trip = 0f;
                }
            }
            case TO_CHEST -> {
                if (!sleeping) {
                    enter(mood, Bed.TO_PERCH, age);
                } else {
                    mood.trip = Math.min(1f, mood.trip + steps / TRAVEL_TICKS);
                    if (mood.trip >= 1f) {
                        enter(mood, Bed.SETTLE, age);
                    }
                }
            }
            case SETTLE -> {
                if (!sleeping) {
                    enter(mood, Bed.TO_PERCH, age);
                } else if (tick - mood.phaseTick >= settleTicks) {
                    enter(mood, Bed.ASLEEP, age);
                }
            }
            case ASLEEP -> {
                if (!sleeping) {
                    enter(mood, Bed.TO_PERCH, age);
                }
            }
            case TO_PERCH -> {
                if (sleeping) {
                    enter(mood, Bed.TO_CHEST, age);
                } else {
                    mood.trip = Math.max(0f, mood.trip - steps / TRAVEL_TICKS);
                    if (mood.trip <= 0f) {
                        enter(mood, Bed.PERCH, age);
                    }
                }
            }
        }
    }

    private static void enter(Mood mood, Bed bed, float age) {
        mood.bed = bed;
        mood.phaseAge = age;
        mood.phaseTick = mood.lastBedTick;
        if (!bed.name().equals(mood.bedLogged)) {
            mood.bedLogged = bed.name();
            LOGGER.info("chick bed {}", bed.name());
        }
    }

    /**
     * Walk, then the settle clip, then sleep. Settle and sleep start on their own keys,
     * with no leftover walk or sit scale and no bone rotation added on top.
     */
    private static Sample bedSample(Model loaded, Mood mood, float age) {
        if (mood.bed == Bed.SETTLE) {
            return authored(loaded, SETTLE_CLIP, age - mood.phaseAge, false);
        }
        if (mood.bed == Bed.ASLEEP) {
            return authored(loaded, SLEEP_CLIP, age - mood.phaseAge, true);
        }
        Clip clip = loaded.clips.get(WALK_CLIP);
        double length = clip == null || clip.length <= 0.0001 ? 0.6 : clip.length;
        String from = null;
        double fromTime = 0;
        float blend = 1f;
        if (mood.bed == Bed.TO_CHEST) {
            float stood = (age - mood.phaseAge) / 20f;
            if (stood < 0.2f) {
                blend = Math.max(0f, stood / 0.2f);
                from = "sit";
                Clip sit = loaded.clips.get("sit");
                double sitLength = sit == null || sit.length <= 0.0001 ? 1 : sit.length;
                fromTime = (age / 20.0) % sitLength;
            }
        }
        return new Sample(WALK_CLIP, (age / 20.0) % length, from, fromTime, blend);
    }

    /** One clip, from its own keys. {@code loop} wraps; otherwise the sample holds the last frame. */
    private static Sample authored(Model loaded, String name, float ageTicks, boolean loop) {
        Clip clip = loaded.clips.get(name);
        double length = clip == null || clip.length <= 0.0001 ? 1 : clip.length;
        double seconds = Math.max(0, ageTicks / 20.0);
        double time = loop ? seconds % length : Math.min(length, seconds);
        return new Sample(name, time, null, 0, 1f);
    }

    private static Vector3f anchor(PoseStack pose, ModelPart part, float x, float y, float z) {
        pose.pushPose();
        part.translateAndRotate(pose);
        bedrock(pose);
        pose.translate(-x, y, z);
        Vector3f point = new Vector3f();
        pose.last().pose().transformPosition(point);
        pose.popPose();
        return point;
    }

    private static Matrix4f bodyPixels(PoseStack pose, ModelPart body) {
        pose.pushPose();
        body.translateAndRotate(pose);
        bedrock(pose);
        Matrix4f inverse = new Matrix4f(pose.last().pose()).invert();
        pose.popPose();
        return inverse;
    }

    private static Vector3f toBody(Matrix4f inverseBody, Vector3f point) {
        return inverseBody.transformPosition(new Vector3f(point));
    }

    private static Vector3f axis(PoseStack pose, Matrix4f inverseBody, Place perch,
                                 float dx, float dy, float dz) {
        Vector3f origin = toBody(inverseBody, anchor(pose, perch.part, perch.x, perch.y, perch.z));
        Vector3f shifted = toBody(inverseBody, anchor(pose, perch.part, perch.x + dx, perch.y + dy, perch.z + dz));
        return shifted.sub(origin);
    }

    private static Vector3f bezier(Vector3f a, Vector3f b, Vector3f c, float s) {
        float u = 1f - s;
        return new Vector3f(a).mul(u * u).fma(2f * u * s, b).fma(s * s, c);
    }

    private static Vector3f bezierTangent(Vector3f a, Vector3f b, Vector3f c, float s) {
        Vector3f towardControl = new Vector3f(b).sub(a).mul(2f * (1f - s));
        return towardControl.fma(2f * s, new Vector3f(c).sub(b));
    }

    private static float smooth(float t) {
        float clamped = Math.max(0f, Math.min(1f, t));
        return clamped * clamped * (3f - 2f * clamped);
    }

    /** Bedrock +Y to {@code up}, beak (−Z) to {@code beak}, in the same space as the perch translate. */
    private static Quaternionf facing(Vector3f upIn, Vector3f beakIn) {
        Vector3f up = new Vector3f(upIn);
        if (up.lengthSquared() < 1.0e-6f) {
            up.set(0f, 1f, 0f);
        }
        up.normalize();
        Vector3f beak = new Vector3f(beakIn);
        if (beak.lengthSquared() < 1.0e-6f) {
            beak.set(0f, 0f, -1f);
        }
        beak.normalize().fma(-beak.dot(up), up);
        if (beak.lengthSquared() < 1.0e-6f) {
            Vector3f hint = Math.abs(up.y) < 0.9f ? new Vector3f(0f, 1f, 0f) : new Vector3f(1f, 0f, 0f);
            beak.set(hint).fma(-hint.dot(up), up);
        }
        beak.normalize();
        Vector3f right = beak.cross(up, new Vector3f());
        if (right.lengthSquared() < 1.0e-6f) {
            right.set(1f, 0f, 0f);
        }
        right.normalize();
        Vector3f back = right.cross(up, new Vector3f()).normalize();
        if (back.dot(beak) > 0f) {
            right.negate();
            back.set(right).cross(up).normalize();
        }
        // JOML's constructor is column-major: each basis vector is a row of arguments.
        Matrix3f basis = new Matrix3f(
                right.x, right.y, right.z,
                up.x, up.y, up.z,
                back.x, back.y, back.z);
        return new Quaternionf().setFromUnnormalized(basis);
    }

    private static Sample sample(Model loaded, Slot slot, float age) {
        if (heldClip != null) {
            Clip clip = loaded.clips.get(heldClip);
            double length = clip == null || clip.length <= 0.0001 ? 1 : clip.length;
            double time = heldSeconds != null ? heldSeconds : (age / 20.0) % length;
            return new Sample(heldClip, time, null, 0, 1f);
        }
        if (bound == null) {
            String resting = slot == Slot.HAT ? "sit" : "idle";
            return new Sample(resting, 0, null, 0, 1f);
        }
        Mood mood = MOODS.computeIfAbsent(bound.getUUID(), ignored -> new Mood());
        updateBed(bound, mood, loaded, age);
        if (mood.bed != Bed.PERCH) {
            return bedSample(loaded, mood, age);
        }
        if (shouldUpdateMood(mood.clip != null, bound.tickCount, mood.lastTick)) {
            String clip = choose(bound, mood, age);
            if (mood.clip != null && !mood.clip.equals(clip)) {
                mood.fromClip = mood.clip;
                mood.fromTime = mood.time;
                mood.blendTotal = blendTicks(mood.clip, clip);
                mood.blendLeft = mood.blendTotal;
            }
            if (bound.tickCount != mood.lastTick) {
                int steps = mood.lastTick < 0 ? 1 : Math.max(1, bound.tickCount - mood.lastTick);
                mood.lastTick = bound.tickCount;
                mood.blendLeft = Math.max(0, mood.blendLeft - steps);
            }
            mood.clip = clip;
        }
        mood.time = clock(loaded, mood, mood.clip, age);
        float blend = mood.blendTotal <= 0 ? 1f : 1f - mood.blendLeft / (float) mood.blendTotal;
        return new Sample(mood.clip, mood.time, mood.fromClip, mood.fromTime, blend);
    }

    private static String choose(Player player, Mood mood, float age) {
        int tick = player.tickCount;
        NearbyScan nearby = scanNearby(player, mood, tick);
        boolean hostile = nearby.hostile();
        boolean hurt = player.hurtTime > 0;
        boolean moving = moving(player);
        boolean sneaking = player.isShiftKeyDown() || player.isCrouching();
        if (moving || hurt || player.isSprinting()) {
            mood.stillSince = tick;
        } else if (mood.stillSince < 0) {
            mood.stillSince = tick;
        }
        int stillTicks = tick - mood.stillSince;
        boolean sleeping = player.isSleeping() || (!hostile && !hurt && stillTicks >= 600);
        boolean wet = player.isInWater();
        boolean rain = player.level().isRainingAt(player.blockPosition());
        if (mood.wasWet && !wet && tick >= mood.shakeReady) {
            start(mood, "shake", age, tick + 100);
        } else if (!mood.wasRaining && rain && !wet && tick >= mood.shakeReady) {
            start(mood, "shake", age, tick + 100);
        }
        mood.wasWet = wet;
        mood.wasRaining = rain;
        boolean eating = player.isUsingItem() && player.getUseItem().has(DataComponents.FOOD);
        boolean levelUp = mood.lastLevel >= 0 && player.experienceLevel > mood.lastLevel;
        boolean xp = mood.lastXp >= 0f && player.experienceProgress > mood.lastXp + 0.02f;
        boolean deathNearby = nearby.deathNearby();
        boolean kill = !mood.sawDeath && deathNearby;
        if ((eating && !mood.wasEating) || levelUp || xp || kill) {
            start(mood, "happy", age, mood.shakeReady);
        }
        mood.wasEating = eating;
        mood.lastLevel = player.experienceLevel;
        mood.lastXp = player.experienceProgress;
        mood.sawDeath = deathNearby;
        boolean scared = player.fallDistance > 3f
                || (player.isFallFlying() && player.getDeltaMovement().y < -0.4)
                || player.isOnFire()
                || player.isInLava()
                || (player.getHealth() > 0f && player.getHealth() < 6f);
        if (mood.wasScared && !scared) {
            mood.alertUntil = Math.max(mood.alertUntil, tick + 40);
        }
        mood.wasScared = scared;
        if (hostile || hurt) {
            mood.alertUntil = Math.max(mood.alertUntil, tick + 60);
        }
        String resting = sneaking || stillTicks >= SIT_AFTER_TICKS ? "sit" : moving ? WALK_CLIP : "idle";
        if ((resting.equals("idle") || resting.equals("sit")) && mood.oneshot == null && tick >= mood.nextPeck) {
            start(mood, "peck", age, mood.shakeReady);
            mood.nextPeck = tick + 160 + player.getRandom().nextInt(241);
        } else if (mood.nextPeck < 0) {
            mood.nextPeck = tick + 160 + player.getRandom().nextInt(241);
        }
        finishOneshot(mood, age);
        String clip = resting;
        if ("peck".equals(mood.oneshot)) {
            clip = "peck";
        }
        if (sleeping) {
            clip = "sleep";
        }
        if (tick < mood.alertUntil) {
            clip = "alert";
        }
        if ("happy".equals(mood.oneshot)) {
            clip = "happy";
        }
        if ("shake".equals(mood.oneshot)) {
            clip = "shake";
        }
        if (scared) {
            clip = "scared";
        }
        return clip;
    }

    private static void start(Mood mood, String clip, float age, int shakeReady) {
        mood.oneshot = clip;
        mood.oneshotAge = age;
        if ("shake".equals(clip)) {
            mood.shakeReady = shakeReady;
        }
    }

    private static void finishOneshot(Mood mood, float age) {
        if (mood.oneshot == null || model == null) {
            return;
        }
        Clip clip = model.clips.get(mood.oneshot);
        double length = clip == null ? 1 : clip.length;
        if ((age - mood.oneshotAge) / 20.0 >= length) {
            mood.oneshot = null;
        }
    }

    private static double clock(Model loaded, Mood mood, String clip, float age) {
        Clip animation = loaded.clips.get(clip);
        double length = animation == null || animation.length <= 0.0001 ? 1 : animation.length;
        if (clip.equals(mood.oneshot)) {
            return Math.min(length, Math.max(0, (age - mood.oneshotAge) / 20.0));
        }
        return (age / 20.0) % length;
    }

    private static int blendTicks(String from, String to) {
        if (from == null) {
            return 0;
        }
        if ("scared".equals(to)) {
            return 2;
        }
        if ("scared".equals(from)) {
            return 4;
        }
        if ("peck".equals(to) || "happy".equals(to) || "shake".equals(to)) {
            return 2;
        }
        return 5;
    }

    private static boolean moving(Player player) {
        double dx = player.getDeltaMovement().x;
        double dz = player.getDeltaMovement().z;
        return dx * dx + dz * dz > 0.0009 || player.isSprinting() || player.isSwimming() || Math.abs(player.xxa) > 0.01f || Math.abs(player.zza) > 0.01f;
    }

    record NearbyScan(boolean hostile, boolean deathNearby) {
    }

    static boolean shouldUpdateMood(boolean hasClip, int tick, int lastTick) {
        return !hasClip || tick != lastTick;
    }

    static boolean shouldRefreshScan(int tick, int lastScanTick) {
        return lastScanTick < 0 || tick < lastScanTick || tick - lastScanTick >= SCAN_INTERVAL_TICKS;
    }

    static <T> NearbyScan scanEntities(Iterable<T> entities, Predicate<T> isHostile, Predicate<T> isDying) {
        boolean hostile = false;
        boolean deathNearby = false;
        for (T entity : entities) {
            if (!hostile && isHostile.test(entity)) {
                hostile = true;
            }
            if (!deathNearby && isDying.test(entity)) {
                deathNearby = true;
            }
            if (hostile && deathNearby) {
                break;
            }
        }
        return new NearbyScan(hostile, deathNearby);
    }

    static NearbyScan scanNearby(Mood mood, int tick, Supplier<NearbyScan> scanner) {
        if (shouldRefreshScan(tick, mood.lastScanTick)) {
            NearbyScan result = scanner.get();
            mood.cachedHostile = result.hostile();
            mood.cachedDeathNearby = result.deathNearby();
            mood.lastScanTick = tick;
        }
        return new NearbyScan(mood.cachedHostile, mood.cachedDeathNearby);
    }

    private static NearbyScan scanNearby(Player player, Mood mood, int tick) {
        return scanNearby(mood, tick, () -> {
            AABB box = player.getBoundingBox().inflate(8);
            List<LivingEntity> nearby = player.level().getEntitiesOfClass(
                    LivingEntity.class,
                    box,
                    entity -> entity != player && (
                            (entity instanceof Monster && entity.isAlive() && entity.distanceToSqr(player) <= 64)
                                    || (entity.deathTime > 0 && entity.deathTime < 5)
                    ));
            return scanEntities(
                    nearby,
                    entity -> entity instanceof Monster && entity.isAlive() && entity.distanceToSqr(player) <= 64,
                    entity -> entity.deathTime > 0 && entity.deathTime < 5);
        });
    }

    private static Map<String, Matrix4f> boneTransforms(Model loaded, Sample sample) {
        Map<String, Matrix4f> worlds = new LinkedHashMap<>();
        for (Bone bone : loaded.bones.values()) {
            world(loaded, bone, sample, worlds);
        }
        return worlds;
    }

    private static Bounds bounds(Model loaded, Map<String, Matrix4f> bones, Matrix4f toPart) {
        Bounds bounds = new Bounds();
        Matrix4f combined = toPart == null ? null : new Matrix4f();
        Vector3f min = new Vector3f();
        Vector3f max = new Vector3f();
        for (Bone bone : loaded.bones.values()) {
            if (bone.cubes.isEmpty()) {
                continue;
            }
            Matrix4f local = bones.get(bone.name);
            Matrix4f transform = combined == null ? local : combined.set(toPart).mul(local);
            float boneMinY = Float.POSITIVE_INFINITY;
            for (Cube cube : bone.cubes) {
                float inflate = cube.inflate;
                transform.transformAab(cube.ox - inflate, cube.oy - inflate, cube.oz - inflate,
                        cube.ox + cube.sx + inflate, cube.oy + cube.sy + inflate, cube.oz + cube.sz + inflate, min, max);
                bounds.minX = Math.min(bounds.minX, min.x);
                bounds.maxX = Math.max(bounds.maxX, max.x);
                boneMinY = Math.min(boneMinY, min.y);
            }
            bounds.minY = Math.min(bounds.minY, boneMinY);
            if (LEFT_LEG.equals(bone.name)) {
                bounds.leftSoleY = boneMinY;
            } else if (RIGHT_LEG.equals(bone.name)) {
                bounds.rightSoleY = boneMinY;
            }
        }
        return bounds;
    }

    private static void plantFeet(Map<String, Matrix4f> bones, Bounds animated, float planted) {
        // In sit, the belly is below both tucked soles. Moving only the anchor would bury it.
        float lowestSole = Math.min(animated.leftSoleY, animated.rightSoleY);
        float leftOffset = ChickPerch.footOffset(animated.minY, lowestSole, animated.leftSoleY, planted);
        float rightOffset = ChickPerch.footOffset(animated.minY, lowestSole, animated.rightSoleY, planted);
        bones.get(LEFT_LEG).translateLocal(0f, leftOffset, 0f);
        bones.get(RIGHT_LEG).translateLocal(0f, rightOffset, 0f);
    }

    private static int render(VertexConsumer consumer, Matrix4f view, Matrix3f normals, int light, Model loaded,
                              Map<String, Matrix4f> bones) {
        int quads = 0;
        for (Bone bone : loaded.bones.values()) {
            if (bone.cubes.isEmpty()) {
                continue;
            }
            Matrix4f local = bones.get(bone.name);
            Matrix3f turn = new Matrix3f(local);
            if (Math.abs(turn.determinant()) > 0.0001f) {
                turn.invert().transpose();
            }
            Matrix4f combined = new Matrix4f(view).mul(local);
            for (Cube cube : bone.cubes) {
                quads += cube(consumer, combined, normals, turn, light, loaded, cube);
            }
        }
        return quads;
    }

    private static Matrix4f world(Model loaded, Bone bone, Sample sample, Map<String, Matrix4f> worlds) {
        Matrix4f cached = worlds.get(bone.name);
        if (cached != null) {
            return cached;
        }
        Matrix4f matrix = new Matrix4f();
        if (bone.parent != null) {
            Bone parent = loaded.bones.get(bone.parent);
            if (parent != null) {
                matrix.set(world(loaded, parent, sample, worlds));
            }
        }
        float[] position = sample.position(loaded, bone.name);
        float[] rotation = sample.rotation(loaded, bone.name);
        float[] scale = sample.scale(loaded, bone.name);
        // Bedrock pitch and yaw are the opposite sign from this pose stack. Z (wing flap) is not.
        float rx = (float) Math.toRadians(-(bone.rotation[0] + rotation[0]));
        float ry = (float) Math.toRadians(-(bone.rotation[1] + rotation[1]));
        float rz = (float) Math.toRadians(bone.rotation[2] + rotation[2]);
        matrix.translate(position[0], position[1], position[2]);
        matrix.translate(bone.pivot[0], bone.pivot[1], bone.pivot[2]);
        matrix.rotateZ(rz).rotateY(ry).rotateX(rx);
        matrix.scale(scale[0], scale[1], scale[2]);
        matrix.translate(-bone.pivot[0], -bone.pivot[1], -bone.pivot[2]);
        worlds.put(bone.name, matrix);
        if (matrix.determinant() < 0f && BONE_DET.add(bone.name)) {
            LOGGER.info("chick bone det {} = {}", bone.name, String.format(Locale.ROOT, "%.8g", matrix.determinant()));
        }
        return matrix;
    }

    /**
     * Box UVs and vertex order follow GeckoLib. The previous winding faced the other way, so the
     * beak and eyes were only visible from behind, and the side strips were swapped.
     * Geometry stays in bedrock space: beak on −Z, the player's look, left wing on +X. No X mirror.
     */
    private static int cube(VertexConsumer consumer, Matrix4f view, Matrix3f poseNormals, Matrix3f turn, int light,
                             Model loaded, Cube cube) {
        float inf = cube.inflate;
        float x0 = cube.ox - inf;
        float x1 = cube.ox + cube.sx + inf;
        float y0 = cube.oy - inf;
        float y1 = cube.oy + cube.sy + inf;
        float z0 = cube.oz - inf;
        float z1 = cube.oz + cube.sz + inf;
        double w = Math.floor(cube.sx);
        double h = Math.floor(cube.sy);
        double d = Math.floor(cube.sz);
        boolean mirror = cube.mirror;
        // East (+X) and west (−X). A mirrored cube exchanges those two quads.
        if (!mirror) {
            quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                    cube.u, cube.v + d, d, h,
                    x1, y1, z0, x1, y1, z1, x1, y0, z1, x1, y0, z0, 1, 0, 0);
            quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                    cube.u + d + w, cube.v + d, d, h,
                    x0, y1, z1, x0, y1, z0, x0, y0, z0, x0, y0, z1, -1, 0, 0);
        } else {
            quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                    cube.u, cube.v + d, d, h,
                    x0, y1, z1, x0, y1, z0, x0, y0, z0, x0, y0, z1, -1, 0, 0);
            quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                    cube.u + d + w, cube.v + d, d, h,
                    x1, y1, z0, x1, y1, z1, x1, y0, z1, x1, y0, z0, 1, 0, 0);
        }
        // North (−Z) is the beak and the face. South is the tail side.
        quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                cube.u + d, cube.v + d, w, h,
                x0, y1, z0, x1, y1, z0, x1, y0, z0, x0, y0, z0, 0, 0, -1);
        quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                cube.u + d + w + d, cube.v + d, w, h,
                x1, y1, z1, x0, y1, z1, x0, y0, z1, x1, y0, z1, 0, 0, 1);
        quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                cube.u + d, cube.v, w, d,
                x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, 0, 1, 0);
        quad(consumer, view, poseNormals, turn, light, loaded, mirror,
                cube.u + d + w, cube.v + d, w, -d,
                x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, 0, -1, 0);
        return 6;
    }

    private static void quad(VertexConsumer consumer, Matrix4f view, Matrix3f poseNormals, Matrix3f turn, int light,
                             Model loaded, boolean mirror, double u, double v, double uw, double vh,
                             float x0, float y0, float z0, float x1, float y1, float z1,
                             float x2, float y2, float z2, float x3, float y3, float z3,
                             float nx, float ny, float nz) {
        float u0 = (float) (u / loaded.textureWidth);
        float v0 = (float) (v / loaded.textureHeight);
        float u1 = (float) ((u + uw) / loaded.textureWidth);
        float v1 = (float) ((v + vh) / loaded.textureHeight);
        if (!mirror) {
            float swap = u0;
            u0 = u1;
            u1 = swap;
        }
        // The mirror exchanges UVs. The vertices and their outward normal stay on the same face.
        Vector3f normal = new Vector3f(nx, ny, nz);
        if (turn != null) {
            turn.transform(normal);
        }
        poseNormals.transform(normal);
        if (normal.lengthSquared() > 0.0001f) {
            normal.normalize();
        }
        vertex(consumer, view, x0, y0, z0, u0, v0, light, normal);
        vertex(consumer, view, x1, y1, z1, u1, v0, light, normal);
        vertex(consumer, view, x2, y2, z2, u1, v1, light, normal);
        vertex(consumer, view, x3, y3, z3, u0, v1, light, normal);
    }

    private static void vertex(VertexConsumer consumer, Matrix4f view, float x, float y, float z,
                               float u, float v, int light, Vector3f normal) {
        consumer.addVertex(view, x, y, z)
                .setColor(255, 255, 255, 255)
                .setUv(u, v)
                .setOverlay(OverlayTexture.pack(0, 10))
                .setLight(light)
                .setNormal(normal.x, normal.y, normal.z);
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
            LOGGER.error("chick failed to load", ex);
        }
        return model;
    }

    private static final class Sample {
        final String clip;
        final double time;
        final String fromClip;
        final double fromTime;
        final float blend;

        Sample(String clip, double time, String fromClip, double fromTime, float blend) {
            this.clip = clip;
            this.time = time;
            this.fromClip = fromClip;
            this.fromTime = fromTime;
            this.blend = blend;
        }

        float[] position(Model loaded, String bone) {
            return mix(loaded, bone, false, false);
        }

        float[] rotation(Model loaded, String bone) {
            return mix(loaded, bone, true, false);
        }

        float[] scale(Model loaded, String bone) {
            return mix(loaded, bone, false, true);
        }

        private float[] mix(Model loaded, String bone, boolean rotation, boolean scale) {
            float[] to = channel(loaded.clips.get(clip), bone, rotation, scale, time);
            if (fromClip == null || blend >= 0.999f) {
                return to;
            }
            float[] from = channel(loaded.clips.get(fromClip), bone, rotation, scale, fromTime);
            float t = Math.max(0f, Math.min(1f, blend));
            return new float[] {
                    from[0] + (to[0] - from[0]) * t,
                    from[1] + (to[1] - from[1]) * t,
                    from[2] + (to[2] - from[2]) * t
            };
        }

        private static float[] channel(Clip clip, String bone, boolean rotation, boolean scale, double time) {
            if (clip == null) {
                return scale ? ONE : ZERO;
            }
            Channel channel = clip.bones.get(bone);
            if (channel == null) {
                return scale ? ONE : ZERO;
            }
            Track track = scale ? channel.scale : rotation ? channel.rotation : channel.position;
            if (track.times.length == 0) {
                return scale ? ONE : ZERO;
            }
            return track.sample(time);
        }
    }

    private enum Bed {
        PERCH, TO_CHEST, SETTLE, ASLEEP, TO_PERCH
    }

    private static final class Bounds {
        float minX = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY;
        float minY = Float.POSITIVE_INFINITY;
        float leftSoleY = Float.POSITIVE_INFINITY;
        float rightSoleY = Float.POSITIVE_INFINITY;

        float width() {
            return maxX - minX;
        }
    }

    private static final class Place {
        final ModelPart part;
        final float x;
        final float y;
        final float z;
        final Quaternionf turn;
        /** Camera-space feet position. Set only while the player is in bed, so the bed rotation is not inherited. */
        final Vector3f world;

        Place(ModelPart part, float x, float y, float z, Quaternionf turn, Vector3f world) {
            this.part = part;
            this.x = x;
            this.y = y;
            this.z = z;
            this.turn = turn;
            this.world = world;
        }
    }

    static final class Mood {
        private String clip;
        private String fromClip;
        private double time;
        private double fromTime;
        private int blendLeft;
        private int blendTotal;
        private int lastTick = -1;
        private Bed bed = Bed.PERCH;
        private int lastBedTick = -1;
        private int phaseTick = -1;
        private float phaseAge;
        private float trip;
        private String bedLogged = "";
        private int stillSince = -1;
        private int nextPeck = -1;
        private int alertUntil;
        private boolean wasScared;
        private boolean wasWet;
        private boolean wasRaining;
        private int shakeReady;
        private String oneshot;
        private float oneshotAge;
        private int lastLevel = -1;
        private float lastXp = -1f;
        private boolean wasEating;
        private boolean sawDeath;
        private int lastScanTick = -1;
        private boolean cachedHostile;
        private boolean cachedDeathNearby;
    }

    private static final class Model {
        final float textureWidth;
        final float textureHeight;
        final Map<String, Bone> bones;
        final Map<String, Clip> clips;
        final float perchScale;

        Model(float textureWidth, float textureHeight, Map<String, Bone> bones, Map<String, Clip> clips) {
            this.textureWidth = textureWidth;
            this.textureHeight = textureHeight;
            this.bones = bones;
            this.clips = clips;
            Map<String, Matrix4f> rest = boneTransforms(this, new Sample("", 0, null, 0, 1f));
            this.perchScale = ChickPerch.scaleForWidth(bounds(this, rest, null).width());
        }

        static Model parse() {
            JsonNode geo = tree(GEO).path("minecraft:geometry").path(0);
            JsonNode description = geo.path("description");
            Map<String, Bone> bones = new LinkedHashMap<>();
            for (JsonNode node : geo.path("bones")) {
                Bone bone = Bone.read(node);
                bones.put(bone.name, bone);
            }
            Map<String, Clip> clips = new LinkedHashMap<>();
            JsonNode animations = tree(ANIMATION).path("animations");
            animations.fieldNames().forEachRemaining(name -> {
                String shortName = name.startsWith("animation.chick.") ? name.substring("animation.chick.".length()) : name;
                clips.put(shortName, Clip.read(animations.get(name)));
            });
            return new Model(description.path("texture_width").floatValue(), description.path("texture_height").floatValue(), bones, clips);
        }

        private static JsonNode tree(String path) {
            try (InputStream stream = Chick.class.getResourceAsStream(path)) {
                if (stream == null) {
                    throw new IllegalStateException("missing " + path);
                }
                return JSON.readTree(stream);
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("could not read " + path, ex);
            }
        }
    }

    private static final class Bone {
        final String name;
        final String parent;
        final float[] pivot;
        final float[] rotation;
        final List<Cube> cubes;

        Bone(String name, String parent, float[] pivot, float[] rotation, List<Cube> cubes) {
            this.name = name;
            this.parent = parent;
            this.pivot = pivot;
            this.rotation = rotation;
            this.cubes = cubes;
        }

        static Bone read(JsonNode node) {
            List<Cube> cubes = new ArrayList<>();
            boolean boneMirror = node.path("mirror").asBoolean(false);
            for (JsonNode cube : node.path("cubes")) {
                cubes.add(Cube.read(cube, boneMirror));
            }
            String parent = node.hasNonNull("parent") ? node.get("parent").asText() : null;
            return new Bone(node.path("name").asText(), parent, vec(node.get("pivot")), vec(node.get("rotation")), cubes);
        }
    }

    private static final class Cube {
        final float ox;
        final float oy;
        final float oz;
        final float sx;
        final float sy;
        final float sz;
        final float u;
        final float v;
        final float inflate;
        final boolean mirror;

        Cube(float ox, float oy, float oz, float sx, float sy, float sz, float u, float v, float inflate, boolean mirror) {
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.u = u;
            this.v = v;
            this.inflate = inflate;
            this.mirror = mirror;
        }

        static Cube read(JsonNode node, boolean boneMirror) {
            float[] origin = vec(node.get("origin"));
            float[] size = vec(node.get("size"));
            float[] uv = vec2(node.get("uv"));
            return new Cube(origin[0], origin[1], origin[2], size[0], size[1], size[2], uv[0], uv[1],
                    node.path("inflate").floatValue(), node.path("mirror").asBoolean(boneMirror));
        }
    }

    private static final class Clip {
        final double length;
        final Map<String, Channel> bones;

        Clip(double length, Map<String, Channel> bones) {
            this.length = length;
            this.bones = bones;
        }

        static Clip read(JsonNode node) {
            Map<String, Channel> bones = new LinkedHashMap<>();
            JsonNode boneNode = node.path("bones");
            boneNode.fieldNames().forEachRemaining(bone -> bones.put(bone, Channel.read(boneNode.get(bone))));
            return new Clip(node.path("animation_length").asDouble(), bones);
        }
    }

    private static final class Channel {
        final Track rotation;
        final Track position;
        final Track scale;

        Channel(Track rotation, Track position, Track scale) {
            this.rotation = rotation;
            this.position = position;
            this.scale = scale;
        }

        static Channel read(JsonNode node) {
            return new Channel(Track.read(node.get("rotation")), Track.read(node.get("position")), Track.read(node.get("scale")));
        }
    }

    private static final class Track {
        final float[] times;
        final float[][] values;
        final boolean catmull;

        Track(float[] times, float[][] values, boolean catmull) {
            this.times = times;
            this.values = values;
            this.catmull = catmull;
        }

        float[] sample(double time) {
            if (times.length == 0) {
                return ZERO;
            }
            if (time <= times[0]) {
                return values[0];
            }
            int index = times.length - 2;
            for (int i = 0; i < times.length - 1; i++) {
                if (time <= times[i + 1]) {
                    index = i;
                    break;
                }
            }
            float span = times[index + 1] - times[index];
            float progress = span <= 0.000001f ? 1f : (float) ((time - times[index]) / span);
            if (!catmull) {
                return lerp(values[index], values[index + 1], progress);
            }
            float[] p0 = values[Math.max(0, index - 1)];
            float[] p1 = values[index];
            float[] p2 = values[Math.min(values.length - 1, index + 1)];
            float[] p3 = values[Math.min(values.length - 1, index + 2)];
            float[] out = new float[3];
            float t = progress;
            float t2 = t * t;
            float t3 = t2 * t;
            for (int axis = 0; axis < 3; axis++) {
                out[axis] = 0.5f * ((2f * p1[axis])
                        + (-p0[axis] + p2[axis]) * t
                        + (2f * p0[axis] - 5f * p1[axis] + 4f * p2[axis] - p3[axis]) * t2
                        + (-p0[axis] + 3f * p1[axis] - 3f * p2[axis] + p3[axis]) * t3);
            }
            return out;
        }

        private static float[] lerp(float[] start, float[] end, float progress) {
            return new float[] {
                    start[0] + (end[0] - start[0]) * progress,
                    start[1] + (end[1] - start[1]) * progress,
                    start[2] + (end[2] - start[2]) * progress
            };
        }

        static Track read(JsonNode node) {
            if (node == null || !node.isObject()) {
                return new Track(new float[0], new float[0][], false);
            }
            List<Float> times = new ArrayList<>();
            List<float[]> values = new ArrayList<>();
            boolean[] catmull = {false};
            node.fieldNames().forEachRemaining(key -> {
                times.add(Float.parseFloat(key));
                JsonNode value = node.get(key);
                if (value != null && value.isObject() && "catmullrom".equals(value.path("lerp_mode").asText(""))) {
                    catmull[0] = true;
                }
                values.add(vec(value));
            });
            Integer[] order = new Integer[times.size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            java.util.Arrays.sort(order, java.util.Comparator.comparingDouble(index -> times.get(index)));
            float[] sortedTimes = new float[order.length];
            float[][] sortedValues = new float[order.length][];
            for (int i = 0; i < order.length; i++) {
                sortedTimes[i] = times.get(order[i]);
                sortedValues[i] = values.get(order[i]);
            }
            return new Track(sortedTimes, sortedValues, catmull[0]);
        }
    }

    private static float[] vec(JsonNode node) {
        if (node == null || node.isNull()) {
            return new float[3];
        }
        if (node.isObject()) {
            if (node.has("post")) {
                return vec(node.get("post"));
            }
            if (node.has("pre")) {
                return vec(node.get("pre"));
            }
            if (node.has("vector")) {
                return vec(node.get("vector"));
            }
            return new float[3];
        }
        if (!node.isArray()) {
            return new float[3];
        }
        return new float[] {num(node.get(0)), num(node.get(1)), num(node.get(2))};
    }

    private static float[] vec2(JsonNode node) {
        if (node == null || !node.isArray()) {
            return new float[2];
        }
        return new float[] {num(node.get(0)), num(node.get(1))};
    }

    private static float num(JsonNode node) {
        if (node == null || node.isNull()) {
            return 0f;
        }
        if (node.isNumber()) {
            return node.floatValue();
        }
        try {
            return Float.parseFloat(node.asText().trim());
        } catch (NumberFormatException ex) {
            return 0f;
        }
    }
}
