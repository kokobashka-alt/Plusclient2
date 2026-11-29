package wtf.onetap.module.render.pet;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

public final class ClawdRenderer {
    static final float PI = (float) Math.PI;

    static final int BODY = 0xFFDE886D;
    static final int EYE = 0xFF0A0A0A;
    static final int HAT = 0xFFF9A825;
    static final int HAT_LIGHT = 0xFFFBC02D;
    static final int HAT_DARK = 0xFFE69419;
    static final int STEEL = 0xFF9E9E9E;
    static final int WOOD = 0xFF795548;
    static final int SLATE = 0xFF546E7A;
    static final int SLATE_LIGHT = 0xFF78909C;
    static final int SLATE_DARK = 0xFF3A4B53;
    static final int SCREEN = 0xFF1C2A31;
    static final int LAMP = 0xFFFF5252;
    static final int LAMP_HIT = 0xFFFFF176;
    static final int SPARK = 0xFFFFE082;
    static final int DATA = 0xFF3292BE;
    static final int SWEAT = 0xFF3292BE;
    static final int ZZZ = 0xFF8EA3AC;
    static final int ALERT = 0xFFFE3C00;
    static final int METAL_DARK = 0xFF26282C;
    static final int PAPER = 0xFFFFFDF5;
    static final int RED = 0xFFB94236;
    static final int PURPLE = 0xFF6943AD;
    static final int PURPLE_DARK = 0xFF4B2F7A;
    static final int BLUE = 0xFF7CA4D0;
    static final int PINK = 0xFFC87392;
    static final int ORANGE = 0xFFDD8361;

    static final float BODY_HALF_X = 0.30f;
    static final float BODY_BOTTOM = 0.24f;
    static final float BODY_TOP = 0.72f;
    static final float BODY_HALF_Z = 0.215f;
    static final float BODY_CENTER = (BODY_BOTTOM + BODY_TOP) * 0.5f;
    static final float FRONT = BODY_HALF_Z + 0.002f;
    static final float SHOULDER_Y = 0.515f;
    static final float ARM_TOP = 0.515f;
    static final float ARM_BOTTOM = 0.325f;
    static final float ARM_HALF_Z = 0.085f;
    static final float ARM_END = 0.445f;
    static final float LEG_TOP = 0.24f;
    static final float LEG_HALF = 0.041f;
    static final float LEG_HALF_Z = 0.05f;
    static final float EYE_Y = 0.59f;
    static final float EYE_X = 0.19f;
    static final float EYE_HALF_W = 0.039f;
    static final float EYE_HALF_H = 0.044f;

    static final float[] LEG_X = {-0.113f, 0.113f, -0.261f, 0.261f};
    static final float[] LEG_Z = {0.12f, 0.12f, -0.12f, -0.12f};

    static final float BLOW = 30.0f;
    static final float ANVIL_X = 0.64f;
    static final float ANVIL_Z = 0.10f;

    private ClawdRenderer() {
    }

    static final class Geo {
        final PetWorld.Mesh mesh;
        final Vec3 cam;
        final float light;

        Geo(PetWorld.Mesh mesh, Vec3 cam, float light) {
            this.mesh = mesh;
            this.cam = cam;
            this.light = light;
        }

        void quad(Vector3f a, Vector3f b, Vector3f c, Vector3f d, int color, boolean glows) {
            int lit = glows ? color : shade(color, light);
            mesh.quad(world(a), lit, world(b), lit, world(c), lit, world(d), lit);
        }

        private Vec3 world(Vector3f v) {
            return new Vec3(cam.x + v.x, cam.y + v.y, cam.z + v.z);
        }
    }

    public static void render(PetWorld world, ClawdCompanion pet, double x, double y, double z, float yaw, float partial) {
        Claude module = pet.module();
        if (module == null) return;
        if (pet.skin() == ClawdCompanion.Skin.VERITY) {
            VerityRenderer.render(world, pet, x, y, z, yaw, partial);
            return;
        }
        float t = pet.animTime + partial;
        float st = pet.stateTicks + partial;
        float speed = pet.speed;
        float phase = pet.walkPhase + partial * pet.walkPhaseSpeed;
        float scale = module.scale.getFloat();
        ClawdCompanion.State state = pet.state;
        boolean still = speed < 0.03f;

        float bob = 0.0f, shakeX = 0.0f, shakeZ = 0.0f, drop = 0.0f;
        float bodyPitch = 0.0f, bodyRoll = 0.0f, bodyYaw = 0.0f, spin = 0.0f;
        float squashY = 1.0f, squashX = 1.0f;
        float eyeOpen = 1.0f, lookX = 0.0f, lookY = 0.0f;
        float[] legX = new float[4];
        float[] legZ = new float[4];
        float[] armLift = new float[2];
        float[] armSwing = new float[2];
        boolean happyEyes = false, wideEyes = false;
        boolean dots = false, exclaim = false, confetti = false;
        boolean headphones = false, notes = false;
        boolean coffee = false, robot = false;
        boolean hardHat = false, laptop = false, lyingDown = false, hideLegs = false;
        float strike = 0.0f, impact = -1.0f;

        switch (state) {
            case IDLE -> {
                float breath = Mth.sin(t * 0.075f);
                bob = breath * 0.005f;
                squashY = 1.0f + breath * 0.02f;
                squashX = 1.0f - breath * 0.01f;
                bodyPitch = Mth.sin(t * 0.05f) * 0.012f;
                eyeOpen = blink(t, 92.0f);
                armLift[0] = armLift[1] = 0.04f + breath * 0.01f;
            }
            case WALK -> {
                float amp = 0.65f * Math.min(1.0f, speed / 0.10f);
                gait(legX, phase, amp);
                bob = Math.abs(Mth.sin(phase)) * 0.018f;
                bodyPitch = 0.045f;
                bodyRoll = Mth.sin(phase) * 0.035f;
                armLift[0] = armLift[1] = 0.05f;
                armSwing[0] = -Mth.sin(phase) * 0.22f * amp;
                armSwing[1] = Mth.sin(phase) * 0.22f * amp;
                eyeOpen = blink(t, 110.0f);
            }
            case VICTORY -> {
                spin = st * 0.55f;
                bob = Math.abs(Mth.sin(st * 0.5f)) * 0.06f;
                armLift[0] = armLift[1] = 0.9f + Mth.sin(st * 0.6f) * 0.15f;
                happyEyes = true;
                gait(legX, st * 0.5f, 0.4f);
            }
            case ATTACK -> {
                float punch = t * 0.9f;
                bob = Math.abs(Mth.sin(punch)) * 0.03f;
                bodyPitch = 0.16f;
                bodyRoll = Mth.sin(punch) * 0.05f;
                armLift[0] = armLift[1] = 0.25f;
                armSwing[0] = -0.9f - Math.max(0, Mth.sin(punch)) * 0.9f;
                armSwing[1] = -0.9f - Math.max(0, -Mth.sin(punch)) * 0.9f;
                gait(legX, punch * 0.5f, 0.25f);
            }
            case RUN -> {
                gait(legX, phase, 0.85f);
                bob = Math.abs(Mth.sin(phase)) * 0.035f;
                bodyPitch = 0.12f;
                bodyRoll = Mth.sin(phase) * 0.06f;
                armLift[0] = armLift[1] = 0.18f;
                armSwing[0] = armSwing[1] = -0.55f + Mth.sin(phase) * 0.15f;
            }
            case JUMP -> {
                bodyPitch = -0.16f;
                squashY = 1.06f;
                squashX = 0.97f;
                legX[0] = -0.40f;
                legX[1] = -0.48f;
                legX[2] = 0.36f;
                legX[3] = 0.28f;
                armLift[0] = armLift[1] = 1.05f;
                armSwing[0] = armSwing[1] = -0.25f;
                eyeOpen = 1.1f;
                wideEyes = true;
            }
            case FALL -> {
                bodyPitch = 0.12f;
                bodyRoll = Mth.sin(t * 0.5f) * 0.05f;
                for (int i = 0; i < 4; i++) legX[i] = Mth.sin(t * 0.7f + i * 1.7f) * 0.3f;
                armLift[0] = armLift[1] = 0.95f + Mth.sin(t * 0.8f) * 0.15f;
                armSwing[0] = armSwing[1] = Mth.sin(t * 0.9f) * 0.2f;
                eyeOpen = 1.15f;
                wideEyes = true;
            }
            case GREETING -> {
                float wake = Mth.clamp(st / 12.0f, 0.0f, 1.0f);
                squashY = 0.84f + 0.16f * wake;
                squashX = 1.08f - 0.08f * wake;
                bodyPitch = -0.03f;
                float raise = Mth.clamp((st - 8.0f) / 8.0f, 0.0f, 1.0f);
                armLift[1] = 0.15f + 1.15f * raise + Mth.sin(st * 0.55f) * 0.32f * raise;
                armSwing[1] = -0.15f;
                armLift[0] = 0.04f;
                eyeOpen = st < 10.0f ? 0.0f : 1.0f;
                happyEyes = st > 12.0f;
                bob = Mth.sin(st * 0.25f) * 0.005f;
            }
            case THINKING -> {
                bob = Mth.sin(t * 0.08f) * 0.006f;
                bodyPitch = -0.045f;
                bodyRoll = 0.06f;
                bodyYaw = Mth.sin(t * 0.055f) * 0.08f;
                eyeOpen = blink(t, 130.0f);
                lookX = Mth.sin(t * 0.045f) * 0.018f;
                lookY = 0.012f;
                armLift[0] = 0.55f + Mth.sin(t * 0.3f) * 0.05f;
                armSwing[0] = -0.35f;
                armLift[1] = 0.06f;
                dots = true;
            }
            case BUILDING -> {
                float c = (st % BLOW) / BLOW;
                if (c < 0.55f) {
                    strike = -0.22f * Mth.sin(c / 0.55f * PI);
                } else if (c < 0.65f) {
                    float k = (c - 0.55f) / 0.10f;
                    strike = k * k;
                } else if (c < 0.80f) {
                    strike = 1.0f;
                    impact = (c - 0.65f) / 0.35f;
                } else {
                    strike = 1.0f - smooth((c - 0.80f) / 0.20f);
                    impact = (c - 0.65f) / 0.35f;
                }
                float hit = c >= 0.65f && c < 0.80f ? 1.0f - (c - 0.65f) / 0.15f : 0.0f;
                squashY = 1.0f - hit * 0.10f;
                squashX = 1.0f + hit * 0.05f;
                bodyPitch = 0.05f + strike * 0.05f;
                bodyRoll = -strike * 0.06f;
                armLift[1] = 0.45f - 0.80f * strike;
                armSwing[1] = -0.20f;
                armLift[0] = 0.06f;
                eyeOpen = hit > 0.4f ? 0.0f : blink(t, 97.0f);
                lookX = 0.012f;
                lookY = -0.006f;
                hardHat = true;
            }
            case DONE -> {
                bob = Math.abs(Mth.sin(st * 0.32f)) * 0.09f;
                bodyPitch = -0.08f;
                spin = Mth.sin(st * 0.16f) * 0.22f;
                armLift[1] = 1.30f;
                armLift[0] = 0.35f;
                armSwing[0] = armSwing[1] = -0.15f;
                happyEyes = true;
                confetti = true;
            }
            case ASLEEP -> {
                float breath = Mth.sin(t * 0.06f);
                squashY = 0.60f + breath * 0.05f;
                squashX = 1.14f - breath * 0.02f;
                drop = BODY_BOTTOM;
                eyeOpen = 0.0f;
                lyingDown = true;
                hideLegs = true;
            }
            case NOTIFY -> {
                float hopping = st > 4.0f && st < 52.0f ? 1.0f : 0.0f;
                bob = Math.abs(Mth.sin((st - 4.0f) * 0.30f)) * 0.14f * hopping;
                squashY = 1.0f + (hopping > 0 ? Mth.cos((st - 4.0f) * 0.60f) * 0.04f : 0.0f);
                float flap = Mth.sin(st * 1.3f);
                armLift[0] = armLift[1] = st < 3.0f ? 0.0f : 0.30f + flap * 0.30f * (hopping > 0 ? 1.0f : 0.3f);
                for (int i = 0; i < 4; i++) legX[i] = Mth.sin(st * 0.9f + i * 1.6f) * 0.18f * hopping;
                eyeOpen = 1.1f;
                wideEyes = true;
                exclaim = st < 56.0f;
            }
            case WAITING -> {
                bob = Mth.sin(t * 0.06f) * 0.008f;
                bodyRoll = Mth.sin(t * 0.05f) * 0.02f;
                armLift[0] = armLift[1] = -0.04f;
                legX[1] = Mth.sin(t * 0.22f) * 0.08f;
                eyeOpen = blink(t, 120.0f);
            }
            case TYPING -> {
                drop = 0.22f;
                hideLegs = true;
                bodyPitch = 0.06f;
                bob = Mth.sin(t * 0.2f) * 0.004f;
                armSwing[0] = -1.05f + Mth.sin(t * 1.4f) * 0.12f;
                armSwing[1] = -1.05f + Mth.sin(t * 1.4f + PI) * 0.12f;
                armLift[0] = armLift[1] = -0.05f;
                float glance = Mth.sin(t * 0.05f);
                lookX = Mth.clamp(glance * 2.0f, -1.0f, 1.0f) * 0.035f;
                lookY = -0.012f;
                eyeOpen = blink(t, 105.0f);
                laptop = true;
            }
            case DANCE -> {
                float beat = t * 0.42f;
                bob = Math.abs(Mth.sin(beat)) * 0.055f;
                bodyRoll = Mth.sin(beat) * 0.16f;
                bodyYaw = Mth.sin(t * 0.21f) * 0.45f;
                squashY = 1.0f - Math.abs(Mth.sin(beat)) * 0.05f;
                armLift[0] = 0.35f + Math.max(0.0f, Mth.sin(beat)) * 1.05f;
                armLift[1] = 0.35f + Math.max(0.0f, -Mth.sin(beat)) * 1.05f;
                armSwing[0] = armSwing[1] = -0.30f;
                for (int i = 0; i < 4; i++) {
                    legX[i] = Mth.sin(beat + i * PI * 0.5f) * 0.35f;
                    legZ[i] = Mth.cos(beat + i * PI * 0.5f) * 0.10f;
                }
                happyEyes = true;
                headphones = true;
                notes = true;
            }
            case COFFEE -> {
                bob = Mth.sin(t * 0.06f) * 0.004f;
                bodyPitch = 0.03f;
                armLift[0] = 0.05f;
                armLift[1] = 0.95f;
                armSwing[1] = -0.75f;
                eyeOpen = 0.85f;
                lookY = 0.006f;
                coffee = true;
            }
            case ROBOT -> {
                float servo = st * 0.35f;
                float freeze = 0.5f + 0.5f * Mth.sin(servo * 2.0f);
                squashY = 1.0f + freeze * 0.02f;
                squashX = 1.0f - freeze * 0.01f;
                bodyYaw = Mth.sin(servo) * 0.30f;
                armLift[0] = armLift[1] = 1.25f;
                armSwing[0] = armSwing[1] = -1.35f;
                legX[0] = legX[3] = Mth.sin(servo * 2.0f) * 0.10f;
                legX[1] = legX[2] = -Mth.sin(servo * 2.0f) * 0.10f;
                wideEyes = true;
                robot = true;
            }
        }

        boolean ownGait = state == ClawdCompanion.State.WALK || state == ClawdCompanion.State.RUN
            || state == ClawdCompanion.State.JUMP || state == ClawdCompanion.State.FALL
            || state == ClawdCompanion.State.DANCE || hideLegs
            || state == ClawdCompanion.State.COFFEE || state == ClawdCompanion.State.ROBOT;
        if (!ownGait && pet.onGround && speed > 0.02f) {
            gait(legX, phase, 0.55f * Math.min(1.0f, speed / 0.12f));
            bob += Math.abs(Mth.sin(phase)) * 0.015f;
        }

        Vec3 cam = world.camera();
        Geo g = new Geo(world.mesh(PetWorld.Layer.SURFACE), cam, light(module, x, y, z));
        float rx = (float) (x - cam.x), ry = (float) (y - cam.y), rz = (float) (z - cam.z);
        float yawRad = (float) Math.toRadians(-yaw);

        Matrix4f root = new Matrix4f()
            .translation(rx + shakeX * scale, ry + bob * scale, rz + shakeZ * scale)
            .rotateY(yawRad + spin)
            .scale(scale)
            .translate(0.0f, -drop, 0.0f);

        Matrix4f bodyM = new Matrix4f(root)
            .translate(0.0f, BODY_CENTER, 0.0f)
            .rotateX(bodyPitch).rotateY(bodyYaw).rotateZ(bodyRoll)
            .translate(0.0f, -BODY_CENTER, 0.0f)
            .translate(0.0f, BODY_BOTTOM, 0.0f)
            .scale(squashX, squashY, 1.0f + (1.0f - squashX) * 0.5f)
            .translate(0.0f, -BODY_BOTTOM, 0.0f);

        addBox(g, bodyM, -BODY_HALF_X, BODY_BOTTOM, -BODY_HALF_Z, BODY_HALF_X, BODY_TOP, BODY_HALF_Z, BODY);

        Matrix4f[] arms = new Matrix4f[2];
        if (lyingDown) {
            Matrix4f flat = new Matrix4f(root).translate(0.0f, drop, 0.0f);
            for (int i = 0; i < 2; i++) {
                float side = i == 0 ? -1.0f : 1.0f;
                float x0 = side * BODY_HALF_X * squashX;
                float x1 = x0 + side * 0.11f;
                addBox(g, flat, Math.min(x0, x1), 0.0f, -ARM_HALF_Z, Math.max(x0, x1), 0.10f, ARM_HALF_Z, BODY);
            }
            float top = (BODY_TOP - BODY_BOTTOM) * squashY;
            for (int i = 0; i < 4; i++) {
                float wiggle = Math.max(0.0f, Mth.sin(t * 0.13f + i * 2.3f)) * 0.012f;
                float lx = LEG_X[i] * squashX;
                float lz = LEG_Z[i] * 0.7f;
                addBox(g, flat, lx - LEG_HALF, top, lz - LEG_HALF_Z * 0.8f,
                    lx + LEG_HALF, top + 0.065f + wiggle, lz + LEG_HALF_Z * 0.8f, BODY);
            }
        } else {
            for (int i = 0; i < 2; i++) {
                float side = i == 0 ? -1.0f : 1.0f;
                Matrix4f arm = new Matrix4f(bodyM)
                    .translate(side * BODY_HALF_X, SHOULDER_Y, 0.0f)
                    .rotateZ(side * armLift[i])
                    .rotateX(armSwing[i])
                    .translate(-side * BODY_HALF_X, -SHOULDER_Y, 0.0f);
                arms[i] = arm;
                float x0 = Math.min(side * BODY_HALF_X, side * ARM_END);
                float x1 = Math.max(side * BODY_HALF_X, side * ARM_END);
                addBox(g, arm, x0, ARM_BOTTOM, -ARM_HALF_Z, x1, ARM_TOP, ARM_HALF_Z, BODY);
            }
        }

        if (!hideLegs) {
            for (int i = 0; i < 4; i++) {
                float lx = LEG_X[i], lz = LEG_Z[i];
                Matrix4f leg = new Matrix4f(root)
                    .translate(lx, LEG_TOP, lz)
                    .rotateX(legX[i]).rotateZ(legZ[i])
                    .translate(-lx, -LEG_TOP, -lz);
                addBox(g, leg, lx - LEG_HALF, 0.0f, lz - LEG_HALF_Z, lx + LEG_HALF, LEG_TOP, lz + LEG_HALF_Z, BODY);
            }
        }

        drawEyes(g, bodyM, eyeOpen, lookX, lookY, happyEyes, wideEyes);

        if (hardHat) {
            drawHardHat(g, bodyM);
            drawHammer(g, arms[1], strike);
            if (still) drawAnvil(g, root, impact);
            float c = (st % BLOW) / BLOW;
            if (((int) (st / BLOW)) % 2 == 0 && c > 0.15f && c < 0.70f) drawSweat(g, bodyM, (c - 0.15f) / 0.55f);
        }
        if (laptop) drawLaptop(g, new Matrix4f(root).translate(0.0f, drop, 0.0f), t);
        if (headphones) drawHeadphones(g, bodyM);
        if (coffee) drawCoffee(g, arms[1], t);
        if (robot) drawAntenna(g, bodyM);

        if (module.shadow.getValue() && pet.onGround) {
            float s = (lyingDown ? 1.15f : 1.0f) * scale;
            Matrix4f ground = new Matrix4f().translation(rx, ry + 0.015f, rz).rotateY(yawRad);
            addFlat(g, ground, 0.34f * s, 0.25f * s, 0x55000000);
        }

        if (dots) drawThinkingDots(g, billboard(rx, ry, rz, scale), t);
        if (lyingDown) drawSleepZs(g, billboard(rx, ry, rz, scale), t);
        if (exclaim) drawExclamation(g, billboard(rx, ry + bob * scale, rz, scale), st);
        if (notes) drawNotes(g, billboard(rx, ry, rz, scale), t);
        if (confetti) drawConfetti(g, rx, ry, rz, scale, st);

        g.mesh.submit();
    }

    static void gait(float[] legX, float phase, float amp) {
        legX[0] = Mth.sin(phase) * amp;
        legX[1] = Mth.sin(phase + PI) * amp;
        legX[2] = Mth.sin(phase + PI) * amp;
        legX[3] = Mth.sin(phase) * amp;
    }

    static float light(Claude module, double x, double y, double z) {
        if (!module.lighting.getValue()) return 1.0f;
        Level level = Minecraft.getInstance().level;
        if (level == null) return 1.0f;
        int raw = level.getRawBrightness(BlockPos.containing(x, y + 0.3, z), level.getSkyDarken());
        float l = raw / 15.0f;
        return 0.28f + 0.72f * l * (2.0f - l);
    }

    static void drawEyes(Geo g, Matrix4f bodyM, float open, float lookX, float lookY, boolean happy, boolean wide) {
        for (int i = 0; i < 2; i++) {
            float cx = (i == 0 ? -EYE_X : EYE_X) + lookX;
            float cy = EYE_Y + lookY;
            if (happy) {
                addFlatQuad(g, bodyM, cx - 0.020f, cy - 0.004f, FRONT, 0.027f, 0.0085f, 0.55f, EYE);
                addFlatQuad(g, bodyM, cx + 0.020f, cy - 0.004f, FRONT, 0.027f, 0.0085f, -0.55f, EYE);
            } else if (open <= 0.08f) {
                addFlatQuad(g, bodyM, cx, cy - 0.020f, FRONT, EYE_HALF_W, 0.009f, 0.0f, EYE);
            } else {
                float halfH = EYE_HALF_H * Math.min(open, 1.0f) * (wide ? 1.15f : 1.0f);
                addFlatQuad(g, bodyM, cx, cy, FRONT, EYE_HALF_W, halfH, 0.0f, EYE);
            }
        }
    }

    static void drawHardHat(Geo g, Matrix4f bodyM) {
        addBox(g, bodyM, -0.335f, 0.715f, -0.245f, 0.335f, 0.755f, 0.300f, HAT);
        addBox(g, bodyM, -0.255f, 0.755f, -0.195f, 0.255f, 0.835f, 0.195f, HAT_LIGHT);
        addBox(g, bodyM, -0.175f, 0.835f, -0.135f, 0.175f, 0.875f, 0.135f, HAT_LIGHT);
        addBox(g, bodyM, -0.035f, 0.755f, -0.205f, 0.035f, 0.890f, 0.205f, HAT_DARK);
        for (int i = 0; i < 2; i++) {
            float x = i == 0 ? -0.14f : 0.14f;
            addBox(g, bodyM, x - 0.025f, 0.755f, -0.200f, x + 0.025f, 0.845f, 0.200f, HAT);
        }
    }

    static void drawHammer(Geo g, Matrix4f rightArm, float strike) {
        if (rightArm == null) return;
        Matrix4f hammer = new Matrix4f(rightArm)
            .translate(ARM_END - 0.02f, 0.42f, 0.0f)
            .rotateZ(-0.25f - 1.60f * strike);
        addBox(g, hammer, -0.017f, -0.05f, -0.017f, 0.017f, 0.24f, 0.017f, WOOD);
        addBox(g, hammer, -0.085f, 0.20f, -0.035f, 0.050f, 0.27f, 0.035f, STEEL);
        addBox(g, hammer, 0.050f, 0.21f, -0.028f, 0.075f, 0.26f, 0.028f, shade(STEEL, 0.8f));
    }

    static void drawAnvil(Geo g, Matrix4f root, float impact) {
        Matrix4f m = new Matrix4f(root).translate(ANVIL_X, 0.0f, ANVIL_Z);
        addBox(g, m, -0.105f, 0.0f, -0.085f, 0.105f, 0.045f, 0.085f, SLATE);
        addBox(g, m, -0.075f, 0.045f, -0.065f, 0.075f, 0.135f, 0.065f, SLATE_LIGHT);
        addBox(g, m, -0.085f, 0.135f, -0.075f, 0.085f, 0.150f, 0.075f, SLATE_DARK);
        boolean flash = impact >= 0.0f && impact < 0.55f;
        addBox(g, m, -0.035f, 0.150f, -0.035f, 0.035f, 0.195f, 0.035f, flash ? LAMP_HIT : LAMP, true);
        if (impact < 0.0f || impact > 0.75f) return;
        for (int i = 0; i < 7; i++) {
            float ang = i * 0.9f + 0.4f;
            float r = impact * (0.18f + (i % 3) * 0.05f);
            float px = Mth.cos(ang) * r;
            float pz = Mth.sin(ang) * r * 0.8f;
            float py = 0.21f + impact * 0.30f - impact * impact * 0.42f + (i % 2) * 0.03f;
            float size = 0.014f * (1.0f - impact);
            addBox(g, m, px - size, py - size, pz - size, px + size, py + size, pz + size, i % 3 == 0 ? 0xFFFFFFFF : SPARK, true);
        }
    }

    static void drawSweat(Geo g, Matrix4f bodyM, float life) {
        float y = 0.70f - life * 0.10f;
        float x = -0.335f - life * 0.02f;
        addBox(g, bodyM, x - 0.016f, y - 0.026f, 0.10f, x + 0.016f, y + 0.022f, 0.13f, SWEAT, true);
        addBox(g, bodyM, x - 0.008f, y + 0.022f, 0.108f, x + 0.008f, y + 0.040f, 0.122f, SWEAT, true);
    }

    static void drawLaptop(Geo g, Matrix4f root, float t) {
        float hingeZ = 0.42f;
        addBox(g, root, -0.21f, 0.0f, 0.17f, 0.21f, 0.028f, hingeZ, SLATE);
        addBox(g, root, -0.17f, 0.028f, 0.24f, 0.17f, 0.032f, 0.39f, SLATE_DARK);
        addBox(g, root, -0.05f, 0.028f, 0.19f, 0.05f, 0.031f, 0.235f, SLATE_LIGHT);

        Matrix4f lid = new Matrix4f(root).translate(0.0f, 0.02f, hingeZ).rotateX(0.12f);
        addBox(g, lid, -0.21f, 0.0f, -0.022f, 0.21f, 0.36f, 0.0f, SLATE_LIGHT);
        addBox(g, lid, -0.21f, 0.0f, -0.024f, 0.21f, 0.018f, -0.022f, SLATE);
        addFlatQuadBack(g, lid, 0.0f, 0.19f, -0.024f, 0.185f, 0.155f, SCREEN);
        int lines = 6;
        float written = (t * 0.08f) % (lines + 2);
        for (int i = 0; i < lines; i++) {
            float fill = Mth.clamp(written - i, 0.0f, 1.0f);
            if (fill <= 0) continue;
            float w = (0.06f + ((i * 37) % 5) * 0.022f) * fill;
            int color = i % 3 == 0 ? ORANGE : DATA;
            addFlatQuadBack(g, lid, -0.155f + w, 0.31f - i * 0.042f, -0.026f, w, 0.009f, color);
        }

        for (int i = 0; i < 12; i++) {
            float life = (t * 0.022f + i * 0.0833f) % 1.0f;
            float side = i % 2 == 0 ? -1.0f : 1.0f;
            float px = side * (0.20f + life * 0.42f + (i % 3) * 0.03f);
            float py = 0.24f + life * 0.38f + Mth.sin(life * PI * 2 + i) * 0.03f + (i % 4) * 0.025f;
            float pz = hingeZ - 0.05f - life * 0.10f;
            int alpha = (int) (255 * (1.0f - life) * Math.min(1.0f, life * 6.0f));
            if (alpha < 8) continue;
            int color = (alpha << 24) | (DATA & 0xFFFFFF);
            float size = 0.022f;
            addBox(g, root, px - size, py - size, pz - size, px + size, py + size, pz + size, color, true);
        }
    }

    static void drawHeadphones(Geo g, Matrix4f bodyM) {
        addBox(g, bodyM, -0.24f, 0.72f, -0.02f, 0.24f, 0.75f, 0.02f, PURPLE_DARK);
        for (int i = 0; i < 2; i++) {
            float side = i == 0 ? -1.0f : 1.0f;
            float x0 = side * BODY_HALF_X;
            addBox(g, bodyM, Math.min(x0, x0 + side * 0.05f), 0.545f, -0.05f,
                Math.max(x0, x0 + side * 0.05f), 0.70f, 0.05f, PURPLE);
            addBox(g, bodyM, Math.min(x0, x0 + side * 0.028f), 0.575f, -0.03f,
                Math.max(x0, x0 + side * 0.028f), 0.67f, 0.03f, PURPLE_DARK);
        }
    }

    static void drawCoffee(Geo g, Matrix4f rightArm, float t) {
        if (rightArm == null) return;
        Matrix4f mug = new Matrix4f(rightArm).translate(ARM_END + 0.02f, 0.40f, 0.0f);
        addBox(g, mug, -0.045f, -0.055f, -0.045f, 0.045f, 0.055f, 0.045f, PAPER);
        addBox(g, mug, -0.052f, 0.020f, -0.020f, 0.052f, 0.062f, 0.020f, RED);
        for (int i = 0; i < 3; i++) {
            float rise = (t * 0.012f + i * 0.31f) % 1.0f;
            float sway = Mth.sin(t * 0.08f + i * 2.1f) * 0.014f;
            float wy = 0.070f + rise * 0.16f;
            addBox(g, mug, sway - 0.008f, wy, -0.008f, sway + 0.008f, wy + 0.016f, 0.008f, 0x99FFFFFF, true);
        }
    }

    static void drawAntenna(Geo g, Matrix4f bodyM) {
        addBox(g, bodyM, -0.012f, 0.72f, -0.012f, 0.012f, 0.80f, 0.012f, METAL_DARK);
        addBox(g, bodyM, -0.030f, 0.80f, -0.030f, 0.030f, 0.855f, 0.030f, RED, true);
    }

    static void drawThinkingDots(Geo g, Matrix4f b, float t) {
        for (int i = 0; i < 3; i++) {
            float dy = Mth.sin(t * 0.22f + i * 0.9f) * 0.02f;
            addFlatQuad(g, b, (i - 1) * 0.075f, 0.92f + dy, 0.0f, 0.018f, 0.018f, 0.0f, BODY);
        }
    }

    static void drawSleepZs(Geo g, Matrix4f b, float t) {
        for (int i = 0; i < 2; i++) {
            float life = (t / 70.0f + i * 0.5f) % 1.0f;
            float size = 0.022f + life * 0.045f;
            float cx = 0.10f + life * 0.16f + Mth.sin(life * PI * 2) * 0.02f;
            float cy = 0.42f + life * 0.55f;
            int alpha = (int) (255 * Math.min(1.0f, life * 8.0f) * Math.min(1.0f, (1.0f - life) * 4.0f));
            if (alpha < 8) continue;
            addZ(g, b, cx, cy, size, (alpha << 24) | (ZZZ & 0xFFFFFF));
        }
    }

    static void addZ(Geo g, Matrix4f m, float cx, float cy, float size, int color) {
        addFlatQuad(g, m, cx, cy + size * 0.9f, 0.0f, size, size * 0.28f, 0.0f, color, true);
        addFlatQuad(g, m, cx, cy, 0.0f, size * 1.15f, size * 0.28f, 0.75f, color, true);
        addFlatQuad(g, m, cx, cy - size * 0.9f, 0.0f, size, size * 0.28f, 0.0f, color, true);
    }

    static void drawExclamation(Geo g, Matrix4f b, float st) {
        float pop = st < 4.0f ? st / 4.0f * 1.25f : st < 7.0f ? 1.25f - (st - 4.0f) / 3.0f * 0.25f : 1.0f;
        float fade = Mth.clamp((56.0f - st) / 10.0f, 0.0f, 1.0f);
        int color = ((int) (255 * fade) << 24) | (ALERT & 0xFFFFFF);
        float y = 1.02f + Math.abs(Mth.sin(st * 0.35f)) * 0.025f;
        addFlatQuad(g, b, 0.0f, y + 0.06f * pop, 0.0f, 0.022f * pop, 0.065f * pop, 0.0f, color, true);
        addFlatQuad(g, b, 0.0f, y - 0.05f * pop, 0.0f, 0.022f * pop, 0.022f * pop, 0.0f, color, true);
    }

    static void drawNotes(Geo g, Matrix4f b, float t) {
        for (int i = 0; i < 2; i++) {
            float side = i == 0 ? -1.0f : 1.0f;
            float fy = 0.95f + Mth.sin(t * 0.35f + i * PI) * 0.04f;
            float cx = side * (0.38f + Mth.sin(t * 0.2f + i) * 0.03f);
            addFlatQuad(g, b, cx, fy, 0.0f, 0.008f, 0.045f, 0.0f, BLUE);
            addFlatQuad(g, b, cx - 0.016f, fy - 0.038f, 0.0f, 0.020f, 0.014f, -0.3f, BLUE);
            addFlatQuad(g, b, cx + 0.014f, fy + 0.040f, 0.0f, 0.018f, 0.010f, -0.6f, BLUE);
        }
    }

    static void drawConfetti(Geo g, float x, float y, float z, float scale, float st) {
        int[] palette = {BLUE, PINK, ORANGE, PAPER, PURPLE};
        for (int i = 0; i < 18; i++) {
            float life = (st * 0.030f + i * 0.217f) % 1.0f;
            float ang = i * 2.399f + st * 0.05f;
            float r = 0.30f + (i % 4) * 0.07f;
            float px = Mth.cos(ang) * r;
            float pz = Mth.sin(ang) * r * 0.7f;
            float py = 1.15f - life * 0.85f + Mth.sin(st * 0.2f + i) * 0.02f;
            Matrix4f piece = new Matrix4f().translation(x + px * scale, y + py * scale, z + pz * scale)
                .scale(scale).rotateY(ang * 2.0f).rotateX(st * 0.15f + i);
            addBox(g, piece, -0.014f, -0.014f, -0.014f, 0.014f, 0.014f, 0.014f, palette[i % palette.length], true);
        }
    }

    static Matrix4f billboard(float x, float y, float z, float scale) {
        float angle = (float) Math.atan2(-x, -z);
        return new Matrix4f().translation(x, y, z).rotateY(angle).scale(scale);
    }

    static float blink(float t, float period) {
        float p = t % period;
        if (p < 2.0f) return 1.0f - p * 0.5f;
        if (p < 4.0f) return (p - 2.0f) * 0.5f;
        return 1.0f;
    }

    static float smooth(float k) {
        k = Mth.clamp(k, 0.0f, 1.0f);
        return k * k * (3.0f - 2.0f * k);
    }

    static void addBox(Geo g, Matrix4f m, float x0, float y0, float z0, float x1, float y1, float z1, int color) {
        addBox(g, m, x0, y0, z0, x1, y1, z1, color, false);
    }

    static void addBox(Geo g, Matrix4f m, float x0, float y0, float z0, float x1, float y1, float z1,
                               int color, boolean glows) {
        Vector3f a = p(m, x0, y0, z0), b = p(m, x1, y0, z0), c = p(m, x1, y1, z0), d = p(m, x0, y1, z0);
        Vector3f e = p(m, x0, y0, z1), f = p(m, x1, y0, z1), h = p(m, x1, y1, z1), k = p(m, x0, y1, z1);
        g.quad(a, b, c, d, shade(color, 0.76f), glows);
        g.quad(e, f, h, k, color, glows);
        g.quad(d, c, h, k, shade(color, 1.12f), glows);
        g.quad(a, b, f, e, shade(color, 0.60f), glows);
        g.quad(a, e, k, d, shade(color, 0.86f), glows);
        g.quad(b, c, h, f, shade(color, 0.86f), glows);
    }

    static Vector3f p(Matrix4f m, float x, float y, float z) {
        return m.transformPosition(new Vector3f(x, y, z));
    }

    static void addFlat(Geo g, Matrix4f m, float halfX, float halfZ, int color) {
        g.quad(p(m, -halfX, 0, -halfZ), p(m, halfX, 0, -halfZ), p(m, halfX, 0, halfZ), p(m, -halfX, 0, halfZ), color, true);
    }

    static void addFlatQuadBack(Geo g, Matrix4f m, float cx, float cy, float cz, float halfW, float halfH, int color) {
        addFlatQuad(g, m, cx, cy, cz, halfW, halfH, 0.0f, color, true);
    }

    static void addFlatQuad(Geo g, Matrix4f m, float cx, float cy, float cz,
                                    float halfW, float halfH, float angle, int color) {
        addFlatQuad(g, m, cx, cy, cz, halfW, halfH, angle, color, false);
    }

    static void addFlatQuad(Geo g, Matrix4f m, float cx, float cy, float cz,
                                    float halfW, float halfH, float angle, int color, boolean glows) {
        float c = Mth.cos(angle), s = Mth.sin(angle);
        float ux = c * halfW, uy = s * halfW;
        float vx = -s * halfH, vy = c * halfH;
        g.quad(p(m, cx + ux + vx, cy + uy + vy, cz), p(m, cx - ux + vx, cy - uy + vy, cz),
            p(m, cx - ux - vx, cy - uy - vy, cz), p(m, cx + ux - vx, cy + uy - vy, cz), color, glows);
    }

    static int shade(int color, float factor) {
        int a = color >>> 24;
        int r = Math.min(255, Math.round(((color >> 16) & 0xFF) * factor));
        int g = Math.min(255, Math.round(((color >> 8) & 0xFF) * factor));
        int b = Math.min(255, Math.round((color & 0xFF) * factor));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
