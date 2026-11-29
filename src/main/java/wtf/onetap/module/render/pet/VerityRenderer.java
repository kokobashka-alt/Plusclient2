package wtf.onetap.module.render.pet;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static wtf.onetap.module.render.pet.ClawdRenderer.*;

final class VerityRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("ruhtles-verity");
    private static final float VOXEL = 0.6f / 16;
    private static final float RADIUS = 8 * VOXEL;
    private static final float OFFSET_X = 24, OFFSET_Y = 56, OFFSET_Z = 0;

    private record Box(float x0, float y0, float z0, float x1, float y1, float z1, int color) {
    }

    private static List<Box> boxes;

    private VerityRenderer() {
    }

    private static List<Box> boxes() {
        if (boxes != null) return boxes;
        List<Box> list = new ArrayList<>();
        try (InputStream json = VerityRenderer.class.getResourceAsStream("/assets/onetap/verity_pet.json");
             InputStream png = VerityRenderer.class.getResourceAsStream("/assets/onetap/verity_pet.png")) {
            if (json == null || png == null) throw new IllegalStateException("verity_pet is missing");
            BufferedImage texture = ImageIO.read(png);
            JsonObject root = JsonParser.parseString(new String(json.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            for (JsonElement boneElement : root.getAsJsonObject("geometry").getAsJsonArray("bones")) {
                JsonObject bone = boneElement.getAsJsonObject();
                if (!bone.has("cubes")) continue;
                for (JsonElement cubeElement : bone.getAsJsonArray("cubes")) {
                    JsonObject cube = cubeElement.getAsJsonObject();
                    JsonArray o = cube.getAsJsonArray("origin");
                    JsonArray s = cube.getAsJsonArray("size");
                    JsonArray uv = cube.getAsJsonArray("uv");
                    float ox = o.get(0).getAsFloat() - OFFSET_X, oy = o.get(1).getAsFloat() - OFFSET_Y, oz = o.get(2).getAsFloat() - OFFSET_Z;
                    float sx = s.get(0).getAsFloat(), sy = s.get(1).getAsFloat(), sz = s.get(2).getAsFloat();
                    int u = uv.get(0).getAsInt() + (int) sz, v = uv.get(1).getAsInt() + (int) sz;
                    int color = 0xFF000000 | texture.getRGB(Math.min(u, texture.getWidth() - 1), Math.min(v, texture.getHeight() - 1));
                    list.add(new Box(ox * VOXEL, (oy + 8) * VOXEL, -(oz + sz) * VOXEL,
                        (ox + sx) * VOXEL, (oy + sy + 8) * VOXEL, -oz * VOXEL, color));
                }
            }
        } catch (Exception e) {
            LOGGER.error("Could not load Verity", e);
        }
        boxes = list;
        return boxes;
    }

    static void render(PetWorld world, ClawdCompanion pet, double x, double y, double z, float yaw, float partial) {
        Claude module = pet.module();
        float t = pet.animTime + partial;
        float st = pet.stateTicks + partial;
        float speed = pet.speed;
        float phase = pet.walkPhase + partial * pet.walkPhaseSpeed;
        float scale = module.scale.getFloat();
        boolean still = speed < 0.03f;

        float bob = 0, pitch = -0.28f, roll = 0, turn = 0, squashY = 1, squashX = 1;
        boolean hat = false, laptop = false, zs = false, exclaim = false, dots = false, notes = false, confetti = false;
        float impact = -1;

        switch (pet.state) {
            case WALK, RUN -> {
                float hop = Math.abs(Mth.sin(phase * 0.5f));
                bob = hop * (pet.state == ClawdCompanion.State.RUN ? 0.16f : 0.10f);
                squashY = 0.90f + hop * 0.16f;
                squashX = 1.05f - hop * 0.08f;
                roll = Mth.sin(phase * 0.5f) * 0.10f;
                pitch = -0.18f;
            }
            case JUMP -> {
                squashY = 1.10f;
                squashX = 0.94f;
                pitch = -0.40f;
            }
            case FALL -> {
                squashY = 1.04f;
                roll = Mth.sin(t * 0.5f) * 0.08f;
            }
            case GREETING -> {
                float wake = Mth.clamp(st / 12.0f, 0, 1);
                squashY = 0.85f + 0.15f * wake;
                squashX = 1.08f - 0.08f * wake;
                bob = st > 10 ? Math.abs(Mth.sin((st - 10) * 0.3f)) * 0.08f : 0;
                turn = Mth.sin(st * 0.3f) * 0.2f * wake;
            }
            case THINKING -> {
                roll = 0.12f;
                turn = Mth.sin(t * 0.05f) * 0.15f;
                bob = Mth.sin(t * 0.08f) * 0.006f;
                dots = true;
            }
            case BUILDING -> {
                float c = (st % BLOW) / BLOW;
                float lean;
                if (c < 0.55f) lean = -0.10f * Mth.sin(c / 0.55f * PI);
                else if (c < 0.65f) lean = (c - 0.55f) / 0.10f;
                else if (c < 0.80f) lean = 1;
                else lean = 1 - smooth((c - 0.80f) / 0.20f);
                if (c >= 0.65f) impact = (c - 0.65f) / 0.35f;
                roll = -lean * 0.45f;
                float hit = c >= 0.65f && c < 0.80f ? 1 - (c - 0.65f) / 0.15f : 0;
                squashY = 1 - hit * 0.12f;
                squashX = 1 + hit * 0.06f;
                hat = true;
            }
            case DONE -> {
                bob = Math.abs(Mth.sin(st * 0.32f)) * 0.10f;
                turn = Mth.sin(st * 0.16f) * 0.3f;
                confetti = true;
            }
            case ASLEEP -> {
                float breath = Mth.sin(t * 0.06f);
                squashY = 0.86f + breath * 0.03f;
                squashX = 1.07f - breath * 0.015f;
                pitch = 0.20f;
                zs = true;
            }
            case NOTIFY -> {
                float hopping = st > 4 && st < 52 ? 1 : 0;
                bob = Math.abs(Mth.sin((st - 4) * 0.30f)) * 0.16f * hopping;
                squashY = 1 + (hopping > 0 ? Mth.cos((st - 4) * 0.60f) * 0.06f : 0);
                roll = Mth.sin(st * 0.6f) * 0.08f * hopping;
                exclaim = st < 56;
            }
            case TYPING -> {
                pitch = -0.12f;
                bob = 0.03f + Mth.sin(t * 0.25f) * 0.006f;
                turn = Mth.clamp(Mth.sin(t * 0.05f) * 2, -1, 1) * 0.12f;
                laptop = true;
            }
            case DANCE -> {
                float beat = t * 0.42f;
                bob = Math.abs(Mth.sin(beat)) * 0.07f;
                roll = Mth.sin(beat) * 0.22f;
                turn = Mth.sin(t * 0.21f) * 0.5f;
                squashY = 1 - Math.abs(Mth.sin(beat)) * 0.06f;
                notes = true;
            }
            case ROBOT -> turn = Math.round(Mth.sin(st * 0.2f) * 2) * 0.25f;
            default -> {
                float breath = Mth.sin(t * 0.075f);
                bob = 0.01f + breath * 0.008f;
                squashY = 1 + breath * 0.025f;
                squashX = 1 - breath * 0.012f;
                turn = Mth.sin(t * 0.03f) * 0.10f;
            }
        }

        Vec3 cam = world.camera();
        Geo g = new Geo(world.mesh(PetWorld.Layer.SURFACE), cam, light(module, x, y, z));
        float rx = (float) (x - cam.x), ry = (float) (y - cam.y), rz = (float) (z - cam.z);
        float yawRad = (float) Math.toRadians(-yaw);

        Matrix4f root = new Matrix4f().translation(rx, ry + bob * scale, rz).rotateY(yawRad).scale(scale);
        Matrix4f ball = new Matrix4f(root)
            .translate(0, RADIUS, 0)
            .rotateY(turn).rotateX(pitch).rotateZ(roll)
            .translate(0, -RADIUS, 0)
            .scale(squashX, squashY, squashX);
        for (Box b : boxes()) addBox(g, ball, b.x0, b.y0, b.z0, b.x1, b.y1, b.z1, b.color);

        if (hat) {
            drawHardHat(g, new Matrix4f(ball).translate(0, 0.47f - 0.715f, 0).scale(0.95f));
            if (still) drawAnvil(g, new Matrix4f(root).translate(-0.04f, 0, 0), impact);
        }
        if (laptop) drawLaptop(g, new Matrix4f().translation(rx, ry, rz).rotateY(yawRad).scale(scale).translate(0, 0, 0.16f).scale(0.85f), t);

        if (module.shadow.getValue() && pet.onGround) {
            Matrix4f ground = new Matrix4f().translation(rx, ry + 0.015f, rz).rotateY(yawRad);
            float s = scale * (1.0f - Math.min(bob * 2, 0.3f));
            addFlat(g, ground, 0.30f * s, 0.30f * s, 0x55000000);
        }
        if (dots) drawThinkingDots(g, billboard(rx, ry - 0.2f * scale, rz, scale), t);
        if (zs) drawSleepZs(g, billboard(rx, ry - 0.12f * scale, rz, scale), t);
        if (exclaim) drawExclamation(g, billboard(rx, ry + (bob - 0.25f) * scale, rz, scale), st);
        if (notes) drawNotes(g, billboard(rx, ry - 0.15f * scale, rz, scale), t);
        if (confetti) drawConfetti(g, rx, ry - 0.2f * scale, rz, scale, st);

        g.mesh.submit();
    }
}
