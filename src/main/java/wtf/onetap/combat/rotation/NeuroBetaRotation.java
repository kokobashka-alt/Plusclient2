package wtf.onetap.combat.rotation;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

import wtf.onetap.annotation.RotationInfo;
import wtf.onetap.util.MinecraftAccess;
import wtf.onetap.util.Rotations;

@RotationInfo(name = "Neuro (Beta)", fps = 60)
public class NeuroBetaRotation implements MinecraftAccess, RotationMode {

    public record PatternSample(
            double normSpeedXz,
            double normSpeedY,
            double radialApproach,
            double lateralSpeed,
            double normDistance,
            double normYawErr,
            double normPitchErr,
            double targetAccelXz,
            double relAimX,
            double relAimY,
            double relAimZ
    ) {
        public double[] asVector() {
            return new double[]{
                    normSpeedXz,
                    normSpeedY,
                    radialApproach,
                    lateralSpeed,
                    normDistance,
                    normYawErr,
                    normPitchErr,
                    targetAccelXz
            };
        }

        public String toCsvLine() {
            return String.format(
                    Locale.ROOT,
                    "%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f",
                    normSpeedXz,
                    normSpeedY,
                    radialApproach,
                    lateralSpeed,
                    normDistance,
                    normYawErr,
                    normPitchErr,
                    targetAccelXz,
                    relAimX,
                    relAimY,
                    relAimZ
            );
        }

        public static PatternSample fromCsvLine(String line) {
            if (line == null || line.isBlank()) {
                return null;
            }
            String trimmed = line.trim();
            if (trimmed.startsWith("#") || trimmed.startsWith("normSpeedXz")) {
                return null;
            }
            String[] parts = trimmed.split(",");
            if (parts.length != 11) {
                return null;
            }
            try {
                return new PatternSample(
                        Double.parseDouble(parts[0].trim()),
                        Double.parseDouble(parts[1].trim()),
                        Double.parseDouble(parts[2].trim()),
                        Double.parseDouble(parts[3].trim()),
                        Double.parseDouble(parts[4].trim()),
                        Double.parseDouble(parts[5].trim()),
                        Double.parseDouble(parts[6].trim()),
                        Double.parseDouble(parts[7].trim()),
                        Double.parseDouble(parts[8].trim()),
                        Double.parseDouble(parts[9].trim()),
                        Double.parseDouble(parts[10].trim())
                );
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
    }

    private record TargetSnapshot(Vec3 pos, Vec3 vel, AABB box, int tick) {}

    private static final String CSV_HEADER =
            "normSpeedXz,normSpeedY,radialApproach,lateralSpeed,normDistance,normYawErr,normPitchErr,targetAccelXz,relAimX,relAimY,relAimZ";

    private static final double[] FEATURE_WEIGHTS = {
            2.1, // normSpeedXz
            1.6, // normSpeedY
            2.0, // radialApproach
            1.7, // lateralSpeed
            1.5, // normDistance
            1.3, // normYawErr
            1.1, // normPitchErr
            1.8  // targetAccelXz
    };

    private static final int K_NEIGHBORS = 5;
    private static final float MAX_STEP_YAW = 22.0F;
    private static final float MAX_STEP_PITCH = 14.0F;

    private final List<PatternSample> bank = new ArrayList<>();
    private final List<PatternSample> recorded = new ArrayList<>();
    private final Deque<TargetSnapshot> history = new ArrayDeque<>(20);

    private boolean initialized = false;
    private double simYaw;
    private double simPitch;
    private double velYaw;
    private double velPitch;

    private double offsetX = 0.0;
    private double offsetY = 0.64;
    private double offsetZ = 0.0;

    private double laggedYaw;
    private double laggedPitch;
    private int reactionLagTicks = 0;

    private double netYawAccum = 0.0;
    private double fatigue = 0.0;

    private float lastMoveForward = 0.0F;
    private float lastMoveStrafe = 0.0F;
    private int moveHoldTicks = 0;
    private int forwardPauseCooldown = 0;

    private boolean csvLoaded = false;

    public NeuroBetaRotation() {
        seedDefaultPatterns();
    }

    public static Path defaultCsvPath() {
        return FabricLoader.getInstance().getGameDir().resolve("onetap").resolve("neuro_beta_patterns.csv");
    }

    private void ensureCsvLoaded() {
        if (csvLoaded) {
            return;
        }
        csvLoaded = true;
        Path path = defaultCsvPath();
        if (!Files.exists(path)) {
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                PatternSample s = PatternSample.fromCsvLine(line);
                if (s != null) {
                    bank.add(s);
                }
            }
        } catch (IOException ignored) {
        }
    }

    public void recordSample(PatternSample sample) {
        if (sample != null) {
            bank.add(sample);
            recorded.add(sample);
        }
    }

    public int saveRecorded(Path targetFile) throws IOException {
        Path parent = targetFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        List<PatternSample> list = recorded.isEmpty() ? bank : recorded;
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write(CSV_HEADER);
            writer.newLine();
            for (PatternSample s : list) {
                writer.write(s.toCsvLine());
                writer.newLine();
            }
        }
        return list.size();
    }

    public int appendRecorded(Path targetFile) throws IOException {
        if (recorded.isEmpty()) {
            return 0;
        }
        Path parent = targetFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        boolean exists = Files.exists(targetFile);
        try (BufferedWriter writer = Files.newBufferedWriter(
                targetFile,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
        )) {
            if (!exists) {
                writer.write(CSV_HEADER);
                writer.newLine();
            }
            for (PatternSample s : recorded) {
                writer.write(s.toCsvLine());
                writer.newLine();
            }
        }
        int count = recorded.size();
        recorded.clear();
        return count;
    }

    public Vec2 computeHumanMoveFix(float rawForward, float rawStrafe, double currentRotYaw, double targetYaw, double distance, boolean strafeSpike) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (forwardPauseCooldown > 0) {
            forwardPauseCooldown--;
        }

        double mag = Math.hypot(rawForward, rawStrafe);
        if (mag < 0.05) {
            lastMoveForward = 0.0F;
            lastMoveStrafe = 0.0F;
            return new Vec2(0.0F, 0.0F);
        }

        double desiredAngleRad = Math.toRadians(targetYaw) + Math.atan2(-rawStrafe, rawForward);
        double relAngle = desiredAngleRad - Math.toRadians(currentRotYaw);

        double projForward = Math.cos(relAngle) * mag;
        double projStrafe = -Math.sin(relAngle) * mag;

        double yawDiff = Math.abs(Mth.wrapDegrees(targetYaw - currentRotYaw));
        if (yawDiff < 3.0 && !strafeSpike && Math.abs(projStrafe) < 0.35) {
            projStrafe = 0.0;
        }

        if (distance < 1.8 && projForward > 0.0 && forwardPauseCooldown == 0 && rng.nextDouble() < 0.20) {
            projForward = 0.0;
            forwardPauseCooldown = rng.nextInt(5, 11);
        }

        if (moveHoldTicks > 0) {
            moveHoldTicks--;
            return new Vec2(lastMoveStrafe, lastMoveForward);
        }

        lastMoveForward = quantizeAxis((float) projForward);
        lastMoveStrafe = quantizeAxis((float) projStrafe);
        moveHoldTicks = rng.nextInt(2, 5);
        return new Vec2(lastMoveStrafe, lastMoveForward);
    }

    private static float quantizeAxis(float v) {
        if (Math.abs(v) < 0.22F) {
            return 0.0F;
        }
        return v > 0.0F ? 1.0F : -1.0F;
    }

    @Override
    public Rotations m_9(
            float lastYaw,
            float lastPitch,
            Rotations baseRotations,
            AABB aABB,
            boolean flag,
            float floatValue3,
            float dtSeconds,
            LivingEntity livingEntity,
            Vec3 vec3,
            boolean flag2
    ) {
        LocalPlayer player = MinecraftAccess.MINECRAFT.player;
        if (player == null) {
            return baseRotations;
        }
        ensureCsvLoaded();

        double dt = Mth.clamp(dtSeconds > 0.0F ? dtSeconds : 0.05F, 0.005F, 0.1F);
        ThreadLocalRandom rng = ThreadLocalRandom.current();

        if (!initialized) {
            simYaw = Mth.wrapDegrees(lastYaw);
            simPitch = Mth.clamp(lastPitch, -89.9F, 89.9F);
            laggedYaw = simYaw;
            laggedPitch = simPitch;
            initialized = true;
        }

        Vec3 eye = player.getEyePosition(1.0F);
        AABB box = livingEntity != null ? livingEntity.getBoundingBox() : aABB;
        Vec3 targetVel = livingEntity != null ? livingEntity.getDeltaMovement() : Vec3.ZERO;
        Vec3 playerVel = player.getDeltaMovement();

        if (livingEntity != null) {
            recordSnapshot(new TargetSnapshot(livingEntity.position(), targetVel, box, player.tickCount));
        }

        double accelXz = computeTargetAccelXz();
        boolean strafeSpike = accelXz > 0.14;
        if (strafeSpike && reactionLagTicks <= 0) {
            reactionLagTicks = rng.nextInt(1, 4);
        }

        Vec3 center = box != null ? box.getCenter() : (vec3 != null ? vec3 : eye.add(0.0, 0.0, 3.0));
        double[] direct = anglesTo(eye, center);
        double directYaw = direct[0];
        double directPitch = direct[1];

        double distance = eye.distanceTo(center);
        Vec3 flatDir = new Vec3(center.x - eye.x, 0.0, center.z - eye.z);
        double flatLen = flatDir.length();
        Vec3 flatUnit = flatLen > 1e-6 ? flatDir.scale(1.0 / flatLen) : new Vec3(0.0, 0.0, 1.0);
        Vec3 flatRight = new Vec3(-flatUnit.z, 0.0, flatUnit.x);

        Vec3 relFlatVel = new Vec3(targetVel.x - playerVel.x, 0.0, targetVel.z - playerVel.z);
        double radialApproach = relFlatVel.dot(flatUnit);
        double lateralSpeed = Math.abs(relFlatVel.dot(flatRight));
        double speedXz = Math.hypot(playerVel.x, playerVel.z);

        double yawErr = Math.abs(Mth.wrapDegrees(directYaw - simYaw));
        double pitchErr = Math.abs(directPitch - simPitch);

        double[] query = new double[]{
                Mth.clamp(speedXz / 0.45, 0.0, 2.0),
                Mth.clamp(playerVel.y / 0.60, -2.0, 2.0),
                Mth.clamp(radialApproach / 0.40, -2.0, 2.0),
                Mth.clamp(lateralSpeed / 0.40, 0.0, 2.0),
                Mth.clamp(distance / 6.0, 0.0, 2.0),
                Mth.clamp(yawErr / 60.0, 0.0, 2.0),
                Mth.clamp(pitchErr / 45.0, 0.0, 2.0),
                Mth.clamp(accelXz / 0.25, 0.0, 2.0)
        };

        double[] knn = queryOffsets(query);
        double lerpFactor = 1.0 - Math.exp(-11.0 * dt);
        offsetX += (knn[0] - offsetX) * lerpFactor;
        offsetY += (knn[1] - offsetY) * lerpFactor;
        offsetZ += (knn[2] - offsetZ) * lerpFactor;

        Vec3 aimTarget = box != null
                ? new Vec3(
                        Mth.lerp(0.5 + offsetX, box.minX, box.maxX),
                        Mth.lerp(Mth.clamp(offsetY, 0.12, 0.94), box.minY, box.maxY),
                        Mth.lerp(0.5 + offsetZ, box.minZ, box.maxZ)
                )
                : center;

        double[] aimAngles = anglesTo(eye, aimTarget);
        double desiredYaw = aimAngles[0];
        double desiredPitch = aimAngles[1];

        if (strafeSpike && rng.nextDouble() < 0.28) {
            double sign = Math.signum(relFlatVel.dot(flatRight));
            desiredYaw = Mth.wrapDegrees(desiredYaw + sign * rng.nextDouble(0.8, 2.2));
            desiredPitch = Mth.clamp(desiredPitch + rng.nextDouble(-1.0, 1.0), -89.9, 89.9);
        }

        if (reactionLagTicks > 0) {
            reactionLagTicks--;
        } else {
            double lagAlpha = 1.0 - Math.exp(-18.0 * dt);
            laggedYaw = Mth.wrapDegrees(laggedYaw + Mth.wrapDegrees(desiredYaw - laggedYaw) * lagAlpha);
            laggedPitch += (desiredPitch - laggedPitch) * lagAlpha;
        }

        double stepMag = Math.hypot(velYaw, velPitch) * dt;
        fatigue = Mth.clamp(fatigue + (stepMag > 3.5 ? 0.015 : -0.008), 0.0, 1.0);

        double omega = 14.5 - fatigue * 2.2;
        double zeta = 0.94 + fatigue * 0.08;

        double errYaw = Mth.wrapDegrees(laggedYaw - simYaw);
        double errPitch = laggedPitch - simPitch;

        if (Math.abs(netYawAccum + errYaw) > 900.0) {
            errYaw *= 0.6;
        }

        double accYaw = omega * omega * errYaw - 2.0 * zeta * omega * velYaw;
        double accPitch = omega * omega * errPitch - 2.0 * zeta * omega * velPitch;

        velYaw += accYaw * dt;
        velPitch += accPitch * dt;

        double speedFactor = Mth.clamp(Math.hypot(velYaw, velPitch) / 260.0, 0.10, 1.0);
        double jitterYaw = rng.nextGaussian() * 0.18 * speedFactor;
        double jitterPitch = rng.nextGaussian() * 0.12 * speedFactor;

        double dYaw = Mth.clamp(velYaw * dt + jitterYaw, -MAX_STEP_YAW, MAX_STEP_YAW);
        double dPitch = Mth.clamp(velPitch * dt + jitterPitch, -MAX_STEP_PITCH, MAX_STEP_PITCH);

        double nextYaw = Mth.wrapDegrees(simYaw + dYaw);
        double nextPitch = Mth.clamp(simPitch + dPitch, -89.9, 89.9);

        netYawAccum = Mth.clamp(netYawAccum + Mth.wrapDegrees(nextYaw - simYaw), -1080.0, 1080.0);
        simYaw = nextYaw;
        simPitch = nextPitch;

        Vec2 moveVec = player.input != null ? player.input.getMoveVector() : Vec2.ZERO;
        float rawFwd = moveVec.y;
        float rawStr = moveVec.x;
        computeHumanMoveFix(rawFwd, rawStr, simYaw, directYaw, distance, strafeSpike);

        return new Rotations((float) simYaw, (float) simPitch);
        
    }

    @Override
    public Rotations m_5(float lastYaw, float lastPitch, Rotations rotations, AABB aABB, boolean flag, float floatValue3, float dtSeconds) {
        return this.m_9(lastYaw, lastPitch, rotations, aABB, flag, floatValue3, dtSeconds, null, null, false);
    }

    @Override
    public void m_1_void() {
        resetState();
    }

    @Override
    public void m_8_void() {
        resetState();
    }

    private void resetState() {
        initialized = false;
        velYaw = 0.0;
        velPitch = 0.0;
        netYawAccum = 0.0;
        fatigue = 0.0;
        reactionLagTicks = 0;
        moveHoldTicks = 0;
        forwardPauseCooldown = 0;
        lastMoveForward = 0.0F;
        lastMoveStrafe = 0.0F;
        history.clear();
    }

    private double[] queryOffsets(double[] query) {
        if (bank.isEmpty()) {
            return new double[]{0.0, 0.64, 0.0};
        }

        record Scored(PatternSample s, double dist) {}
        List<Scored> scored = new ArrayList<>(bank.size());
        for (PatternSample s : bank) {
            double[] v = s.asVector();
            double sumSq = 0.0;
            for (int i = 0; i < query.length; i++) {
                double diff = (query[i] - v[i]) * FEATURE_WEIGHTS[i];
                sumSq += diff * diff;
            }
            scored.add(new Scored(s, Math.sqrt(sumSq)));
        }

        scored.sort(Comparator.comparingDouble(Scored::dist));

        int n = Math.min(K_NEIGHBORS, scored.size());
        double wSum = 0.0;
        double sumX = 0.0, sumY = 0.0, sumZ = 0.0;
        for (int i = 0; i < n; i++) {
            Scored item = scored.get(i);
            double w = 1.0 / (Math.pow(item.dist(), 1.35) + 0.04);
            wSum += w;
            sumX += item.s().relAimX() * w;
            sumY += item.s().relAimY() * w;
            sumZ += item.s().relAimZ() * w;
        }

        if (wSum <= 1e-9) {
            return new double[]{0.0, 0.64, 0.0};
        }
        return new double[]{sumX / wSum, sumY / wSum, sumZ / wSum};
    }

    private void recordSnapshot(TargetSnapshot snap) {
        if (history.size() >= 20) {
            history.removeFirst();
        }
        history.addLast(snap);
    }

    private double computeTargetAccelXz() {
        if (history.size() < 3) {
            return 0.0;
        }
        List<TargetSnapshot> list = new ArrayList<>(history);
        TargetSnapshot last = list.get(list.size() - 1);
        TargetSnapshot prev = list.get(list.size() - 2);
        return Math.hypot(last.vel().x - prev.vel().x, last.vel().z - prev.vel().z);
    }

    private static double[] anglesTo(Vec3 from, Vec3 to) {
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double yaw = Mth.wrapDegrees(Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        double pitch = Mth.clamp(-Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz))), -89.9, 89.9);
        return new double[]{yaw, pitch};
    }

    private void seedDefaultPatterns() {
        bank.add(new PatternSample(0.45, 0.00,  0.18, 0.20, 0.52, 0.12, 0.10, 0.10, -0.14, 0.72,  0.04));
        bank.add(new PatternSample(0.60, 0.70,  0.25, 0.35, 0.48, 0.22, 0.25, 0.30,  0.16, 0.56, -0.05));
        bank.add(new PatternSample(0.30, -0.55, -0.15, 0.45, 0.60, 0.35, 0.20, 0.65, -0.08, 0.78,  0.07));
        bank.add(new PatternSample(0.72, 0.00,  0.40, 0.15, 0.38, 0.08, 0.08, 0.05,  0.12, 0.52,  0.02));
        bank.add(new PatternSample(0.22, 0.35, -0.25, 0.55, 0.68, 0.50, 0.30, 0.75,  0.02, 0.66, -0.08));
        bank.add(new PatternSample(0.50, -0.20,  0.10, 0.60, 0.45, 0.28, 0.15, 0.80, -0.18, 0.62,  0.06));
        bank.add(new PatternSample(0.65, 0.45,  0.30, 0.25, 0.42, 0.15, 0.18, 0.20,  0.10, 0.74, -0.03));
        bank.add(new PatternSample(0.15, 0.00, -0.35, 0.10, 0.75, 0.65, 0.35, 0.12,  0.00, 0.64,  0.00));
    }
}
