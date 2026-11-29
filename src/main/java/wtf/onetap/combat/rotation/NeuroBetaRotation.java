package wtf.onetap.combat.rotation;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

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

/**
 * Neuro (Beta) for Mojang 26.2 mappings.
 * Features:
 * - Normalized k-NN vector lookup over kinematics, target AABB & approach geometry
 * - CSV pattern recording & loading for personal PvP calibration
 * - Reaction delay buffer + sudden strafe/accel spike detection
 * - Critically damped 2nd-order spring + fatigue damping + adaptive micro-jitter
 * - Sensitivity / 0.15 step GCD soft quantization
 * - Vector-projected humanized MoveFix with deadzone & key hold cadence
 */
public class NeuroBetaRotation {

    public static final String MODULE_NAME = "Neuro (Beta)";
    private static final double VANILLA_MOUSE_STEP = 0.15;

    public record PatternSample(
            double normSpeedXz,
            double normSpeedY,
            double radialApproach,
            double lateralSpeed,
            double normDistance,
            double normYawErr,
            double normPitchErr,
            double targetAccelXz,
            double relAimX, // [-0.45 .. 0.45] across AABB width
            double relAimY, // [0.15 .. 0.92] across AABB height
            double relAimZ  // [-0.45 .. 0.45] across AABB depth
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

    public record TargetSnapshot(
            Vec3 pos,
            Vec3 vel,
            AABB box,
            int tick
    ) {}

    public record RotationResult(
            float yaw,
            float pitch,
            float forward,
            float strafe,
            Vec3 aimPoint,
            double predictedYawDelta,
            double predictedPitchDelta,
            boolean strafeSpikeDetected,
            PatternSample currentSample
    ) {}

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

    private final List<PatternSample> bank = new ArrayList<>();
    private final List<PatternSample> recordedSession = new ArrayList<>();
    private final Deque<TargetSnapshot> targetHistory = new ArrayDeque<>(20);
    private final Deque<Double> recentYawSteps = new ArrayDeque<>(16);

    private final int kNeighbors;
    private final double mouseSensitivity;

    // Rotation & spring state
    private boolean initialized = false;
    private double yaw;
    private double pitch;
    private double yawVel;
    private double pitchVel;

    // Hitbox offset & reaction buffer
    private double smoothOffsetX = 0.0;
    private double smoothOffsetY = 0.64;
    private double smoothOffsetZ = 0.0;
    private double laggedTargetYaw = 0.0;
    private double laggedTargetPitch = 0.0;
    private int reactionLagTicks = 0;

    // Anti-runaway yaw & fatigue
    private double netYawAccumulation = 0.0;
    private double fatigueLevel = 0.0;

    // Humanized MoveFix state
    private float activeForward = 0f;
    private float activeStrafe = 0f;
    private int moveCadenceTicks = 0;
    private int forwardPulseCooldown = 0;

    public NeuroBetaRotation(int kNeighbors, double mouseSensitivity) {
        this.kNeighbors = Mth.clamp(kNeighbors, 1, 16);
        this.mouseSensitivity = Mth.clamp(mouseSensitivity, 0.05, 2.0);
        seedDefaultPatterns();
    }

    public void reset() {
        initialized = false;
        yawVel = 0.0;
        pitchVel = 0.0;
        netYawAccumulation = 0.0;
        fatigueLevel = 0.0;
        reactionLagTicks = 0;
        moveCadenceTicks = 0;
        forwardPulseCooldown = 0;
        activeForward = 0f;
        activeStrafe = 0f;
        targetHistory.clear();
        recentYawSteps.clear();
    }

    public void addPattern(PatternSample sample) {
        if (sample != null) {
            bank.add(sample);
        }
    }

    public void recordManualSample(PatternSample sample) {
        if (sample != null) {
            bank.add(sample);
            recordedSession.add(sample);
        }
    }

    public int getPatternCount() {
        return bank.size();
    }

    public int getRecordedSessionCount() {
        return recordedSession.size();
    }

    public int savePatternsToCsv(Path filePath) throws IOException {
        Path parent = filePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        List<PatternSample> toSave = recordedSession.isEmpty() ? bank : recordedSession;
        try (BufferedWriter writer = Files.newBufferedWriter(filePath, StandardCharsets.UTF_8)) {
            writer.write(CSV_HEADER);
            writer.newLine();
            for (PatternSample s : toSave) {
                writer.write(s.toCsvLine());
                writer.newLine();
            }
        }
        return toSave.size();
    }

    public int appendRecordedToCsv(Path filePath) throws IOException {
        if (recordedSession.isEmpty()) {
            return 0;
        }
        Path parent = filePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        boolean exists = Files.exists(filePath);
        try (BufferedWriter writer = Files.newBufferedWriter(
                filePath,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
        )) {
            if (!exists) {
                writer.write(CSV_HEADER);
                writer.newLine();
            }
            for (PatternSample s : recordedSession) {
                writer.write(s.toCsvLine());
                writer.newLine();
            }
        }
        int count = recordedSession.size();
        recordedSession.clear();
        return count;
    }

    public int loadPatternsFromCsv(Path filePath, boolean clearExisting) throws IOException {
        if (!Files.exists(filePath)) {
            return 0;
        }
        List<PatternSample> loaded = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(filePath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                PatternSample parsed = PatternSample.fromCsvLine(line);
                if (parsed != null) {
                    loaded.add(parsed);
                }
            }
        }
        if (clearExisting) {
            bank.clear();
            seedDefaultPatterns();
        }
        bank.addAll(loaded);
        return loaded.size();
    }

    /**
     * Captures a PvP pattern sample from manual aiming toward the target's bounding box.
     */
    public PatternSample captureCurrentSample(LocalPlayer player, Entity target, Vec3 manualAimPoint) {
        Vec3 eyePos = player.getEyePosition(1.0f);
        AABB box = target.getBoundingBox();
        Vec3 center = box.getCenter();
        Vec3 targetVel = target.getDeltaMovement();
        Vec3 playerVel = player.getDeltaMovement();

        double[] directAngles = computeAnglesToPoint(eyePos, center);
        double[] actualAngles = computeAnglesToPoint(eyePos, manualAimPoint);

        double distance = eyePos.distanceTo(center);
        Vec3 flatDir = new Vec3(center.x - eyePos.x, 0.0, center.z - eyePos.z);
        double flatLen = flatDir.length();
        Vec3 flatUnit = flatLen > 1e-6 ? flatDir.scale(1.0 / flatLen) : new Vec3(0.0, 0.0, 1.0);
        Vec3 flatRight = new Vec3(-flatUnit.z, 0.0, flatUnit.x);

        Vec3 relFlatVel = new Vec3(targetVel.x - playerVel.x, 0.0, targetVel.z - playerVel.z);
        double radialApproach = relFlatVel.dot(flatUnit);
        double lateralSpeed = Math.abs(relFlatVel.dot(flatRight));
        double speedXz = Math.hypot(playerVel.x, playerVel.z);

        double spanX = Math.max(1e-4, box.maxX - box.minX);
        double spanY = Math.max(1e-4, box.maxY - box.minY);
        double spanZ = Math.max(1e-4, box.maxZ - box.minZ);

        double relX = Mth.clamp(((manualAimPoint.x - box.minX) / spanX) - 0.5, -0.45, 0.45);
        double relY = Mth.clamp((manualAimPoint.y - box.minY) / spanY, 0.15, 0.92);
        double relZ = Mth.clamp(((manualAimPoint.z - box.minZ) / spanZ) - 0.5, -0.45, 0.45);

        return new PatternSample(
                Mth.clamp(speedXz / 0.45, 0.0, 2.0),
                Mth.clamp(playerVel.y / 0.60, -2.0, 2.0),
                Mth.clamp(radialApproach / 0.40, -2.0, 2.0),
                Mth.clamp(lateralSpeed / 0.40, 0.0, 2.0),
                Mth.clamp(distance / 6.0, 0.0, 2.0),
                Mth.clamp(Math.abs(Mth.wrapDegrees(directAngles[0] - actualAngles[0])) / 60.0, 0.0, 2.0),
                Mth.clamp(Math.abs(directAngles[1] - actualAngles[1]) / 45.0, 0.0, 2.0),
                Mth.clamp(computeTargetAccelXz() / 0.25, 0.0, 2.0),
                relX,
                relY,
                relZ
        );
    }

    public RotationResult tick(
            Minecraft mc,
            LocalPlayer player,
            Entity target,
            double dt,
            float rawForward,
            float rawStrafe
    ) {
        double safeDt = Mth.clamp(dt, 0.005, 0.1);
        ThreadLocalRandom rng = ThreadLocalRandom.current();

        if (!initialized) {
            this.yaw = Mth.wrapDegrees(player.getYRot());
            this.pitch = Mth.clamp(player.getXRot(), -89.9f, 89.9f);
            this.laggedTargetYaw = this.yaw;
            this.laggedTargetPitch = this.pitch;
            this.initialized = true;
        }

        Vec3 eyePos = player.getEyePosition(1.0f);
        AABB box = target.getBoundingBox();
        Vec3 targetVel = target.getDeltaMovement();
        Vec3 playerVel = player.getDeltaMovement();

        recordTargetSnapshot(new TargetSnapshot(target.position(), targetVel, box, player.tickCount));
        double targetAccelXz = computeTargetAccelXz();
        boolean strafeSpike = targetAccelXz > 0.14;

        if (strafeSpike && reactionLagTicks <= 0) {
            reactionLagTicks = rng.nextInt(1, 4);
        }

        Vec3 rawCenter = box.getCenter();
        double[] directAngles = computeAnglesToPoint(eyePos, rawCenter);
        double directYaw = directAngles[0];
        double directPitch = directAngles[1];

        double distance = eyePos.distanceTo(rawCenter);
        Vec3 flatDir = new Vec3(rawCenter.x - eyePos.x, 0.0, rawCenter.z - eyePos.z);
        double flatLen = flatDir.length();
        Vec3 flatUnit = flatLen > 1e-6 ? flatDir.scale(1.0 / flatLen) : new Vec3(0.0, 0.0, 1.0);
        Vec3 flatRight = new Vec3(-flatUnit.z, 0.0, flatUnit.x);

        Vec3 relFlatVel = new Vec3(targetVel.x - playerVel.x, 0.0, targetVel.z - playerVel.z);
        double radialApproach = relFlatVel.dot(flatUnit);
        double lateralSpeed = Math.abs(relFlatVel.dot(flatRight));
        double speedXz = Math.hypot(playerVel.x, playerVel.z);

        double yawErrDeg = Math.abs(Mth.wrapDegrees(directYaw - this.yaw));
        double pitchErrDeg = Math.abs(directPitch - this.pitch);

        PatternSample liveSample = new PatternSample(
                Mth.clamp(speedXz / 0.45, 0.0, 2.0),
                Mth.clamp(playerVel.y / 0.60, -2.0, 2.0),
                Mth.clamp(radialApproach / 0.40, -2.0, 2.0),
                Mth.clamp(lateralSpeed / 0.40, 0.0, 2.0),
                Mth.clamp(distance / 6.0, 0.0, 2.0),
                Mth.clamp(yawErrDeg / 60.0, 0.0, 2.0),
                Mth.clamp(pitchErrDeg / 45.0, 0.0, 2.0),
                Mth.clamp(targetAccelXz / 0.25, 0.0, 2.0),
                0.0,
                0.64,
                0.0
        );

        // 1. Vector k-NN lookup for hitbox aim point offsets
        double[] knnOffsets = queryNearestOffsets(liveSample.asVector());
        double offsetLerp = 1.0 - Math.exp(-11.0 * safeDt);
        smoothOffsetX += (knnOffsets[0] - smoothOffsetX) * offsetLerp;
        smoothOffsetY += (knnOffsets[1] - smoothOffsetY) * offsetLerp;
        smoothOffsetZ += (knnOffsets[2] - smoothOffsetZ) * offsetLerp;

        double overshootBiasYaw = 0.0;
        double overshootBiasPitch = 0.0;
        if (strafeSpike && rng.nextDouble() < 0.28) {
            double sign = Math.signum(relFlatVel.dot(flatRight));
            overshootBiasYaw = sign * rng.nextDouble(0.8, 2.4);
            overshootBiasPitch = rng.nextDouble(-1.1, 1.1);
        }

        Vec3 aimPoint = new Vec3(
                Mth.lerp(0.5 + smoothOffsetX, box.minX, box.maxX),
                Mth.lerp(Mth.clamp(smoothOffsetY, 0.12, 0.94), box.minY, box.maxY),
                Mth.lerp(0.5 + smoothOffsetZ, box.minZ, box.maxZ)
        );

        double[] aimAngles = computeAnglesToPoint(eyePos, aimPoint);
        double desiredYaw = Mth.wrapDegrees(aimAngles[0] + overshootBiasYaw);
        double desiredPitch = Mth.clamp(aimAngles[1] + overshootBiasPitch, -89.9, 89.9);

        // 2. Reaction delay buffer
        if (reactionLagTicks > 0) {
            reactionLagTicks--;
        } else {
            double lagFollow = 1.0 - Math.exp(-18.0 * safeDt);
            laggedTargetYaw = Mth.wrapDegrees(laggedTargetYaw + Mth.wrapDegrees(desiredYaw - laggedTargetYaw) * lagFollow);
            laggedTargetPitch += (desiredPitch - laggedTargetPitch) * lagFollow;
        }

        // 3. Fatigue & critically damped spring oscillator
        double stepMag = Math.hypot(yawVel, pitchVel) * safeDt;
        fatigueLevel = Mth.clamp(fatigueLevel + (stepMag > 3.5 ? 0.015 : -0.008), 0.0, 1.0);

        double omega = 14.5 - fatigueLevel * 2.2;
        double zeta = 0.94 + fatigueLevel * 0.08;

        double errYaw = Mth.wrapDegrees(laggedTargetYaw - this.yaw);
        double errPitch = laggedTargetPitch - this.pitch;

        if (Math.abs(netYawAccumulation + errYaw) > 900.0) {
            errYaw *= 0.6;
        }

        double accelYaw = omega * omega * errYaw - 2.0 * zeta * omega * yawVel;
        double accelPitch = omega * omega * errPitch - 2.0 * zeta * omega * pitchVel;

        yawVel += accelYaw * safeDt;
        pitchVel += accelPitch * safeDt;

        double speedNorm = Mth.clamp(Math.hypot(yawVel, pitchVel) / 260.0, 0.10, 1.0);
        double jitterYaw = rng.nextGaussian() * 0.19 * speedNorm;
        double jitterPitch = rng.nextGaussian() * 0.13 * speedNorm;

        double rawDeltaYaw = yawVel * safeDt + jitterYaw;
        double rawDeltaPitch = pitchVel * safeDt + jitterPitch;

        // 4. Sensitivity / GCD soft quantization
        double quantizedDeltaYaw = quantizeBySensitivity(rawDeltaYaw);
        double quantizedDeltaPitch = quantizeBySensitivity(rawDeltaPitch);

        double nextYaw = Mth.wrapDegrees(this.yaw + quantizedDeltaYaw);
        double nextPitch = Mth.clamp(this.pitch + quantizedDeltaPitch, -89.9, 89.9);

        double actualStepYaw = Mth.wrapDegrees(nextYaw - this.yaw);
        netYawAccumulation = Mth.clamp(netYawAccumulation + actualStepYaw, -1080.0, 1080.0);
        recordYawStep(actualStepYaw);

        this.yaw = nextYaw;
        this.pitch = nextPitch;

        // 5. Humanized MoveFix
        float[] moveOut = computeHumanMoveFix(
                rawForward,
                rawStrafe,
                this.yaw,
                directYaw,
                distance,
                strafeSpike,
                rng
        );

        PatternSample finalSample = new PatternSample(
                liveSample.normSpeedXz(),
                liveSample.normSpeedY(),
                liveSample.radialApproach(),
                liveSample.lateralSpeed(),
                liveSample.normDistance(),
                liveSample.normYawErr(),
                liveSample.normPitchErr(),
                liveSample.targetAccelXz(),
                smoothOffsetX,
                smoothOffsetY,
                smoothOffsetZ
        );

        return new RotationResult(
                (float) this.yaw,
                (float) this.pitch,
                moveOut[0],
                moveOut[1],
                aimPoint,
                quantizedDeltaYaw,
                quantizedDeltaPitch,
                strafeSpike,
                finalSample
        );
    }

    private double quantizeBySensitivity(double deltaDeg) {
        double f = mouseSensitivity * 0.6 + 0.2;
        double gcdUnit = (f * f * f) * 8.0 * VANILLA_MOUSE_STEP;
        if (gcdUnit <= 1e-7) {
            return deltaDeg;
        }
        double snapped = Math.round(deltaDeg / gcdUnit) * gcdUnit;
        return Mth.lerp(0.75, deltaDeg, snapped);
    }

    private double[] queryNearestOffsets(double[] queryVec) {
        if (bank.isEmpty()) {
            return new double[]{0.0, 0.62, 0.0};
        }

record ScoredSample(PatternSample sample, double distance) {}
        List<ScoredSample> scored = new ArrayList<>(bank.size());

        for (PatternSample s : bank) {
            double[] v = s.asVector();
            double sum = 0.0;
            for (int i = 0; i < queryVec.length; i++) {
                double d = (queryVec[i] - v[i]) * FEATURE_WEIGHTS[i];
                sum += d * d;
            }
            scored.add(new ScoredSample(s, Math.sqrt(sum)));
        }

        scored.sort(Comparator.comparingDouble(ScoredSample::distance));

        int limit = Math.min(kNeighbors, scored.size());
        double weightTotal = 0.0;
        double sumX = 0.0;
        double sumY = 0.0;
        double sumZ = 0.0;

        for (int i = 0; i < limit; i++) {
            ScoredSample entry = scored.get(i);
            double w = 1.0 / (Math.pow(entry.distance(), 1.35) + 0.04);
            weightTotal += w;
            sumX += entry.sample().relAimX() * w;
            sumY += entry.sample().relAimY() * w;
            sumZ += entry.sample().relAimZ() * w;
        }

        if (weightTotal <= 1e-9) {
            return new double[]{0.0, 0.62, 0.0};
        }

        return new double[]{
                sumX / weightTotal,
                sumY / weightTotal,
                sumZ / weightTotal
        };
    }

    private float[] computeHumanMoveFix(
            float rawForward,
            float rawStrafe,
            double currentRotYaw,
            double targetYaw,
            double distance,
            boolean strafeSpike,
            ThreadLocalRandom rng
    ) {
        if (forwardPulseCooldown > 0) {
            forwardPulseCooldown--;
        }

        double moveMag = Math.hypot(rawForward, rawStrafe);
        if (moveMag < 0.05) {
            activeForward = 0f;
            activeStrafe = 0f;
            return new float[]{0f, 0f};
        }

        double desiredWorldAngleRad = Math.toRadians(targetYaw) + Math.atan2(-rawStrafe, rawForward);
        double rotYawRad = Math.toRadians(currentRotYaw);
        double relAngle = desiredWorldAngleRad - rotYawRad;

        double projForward = Math.cos(relAngle) * moveMag;
        double projStrafe = -Math.sin(relAngle) * moveMag;

        double yawDiffDeg = Math.abs(Mth.wrapDegrees(targetYaw - currentRotYaw));
        if (yawDiffDeg < 3.0 && !strafeSpike && Math.abs(projStrafe) < 0.35) {
            projStrafe = 0.0;
        }

        if (distance < 1.80 && projForward > 0.0 && forwardPulseCooldown == 0 && rng.nextDouble() < 0.20) {
            projForward = 0.0;
            forwardPulseCooldown = rng.nextInt(5, 11);
        }

        if (moveCadenceTicks > 0) {
            moveCadenceTicks--;
            return new float[]{activeForward, activeStrafe};
        }

        activeForward = quantizeMoveAxis((float) projForward);
        activeStrafe = quantizeMoveAxis((float) projStrafe);
        moveCadenceTicks = rng.nextInt(2, 5);

        return new float[]{activeForward, activeStrafe};
    }

    private static float quantizeMoveAxis(float val) {
        if (Math.abs(val) < 0.22f) {
            return 0f;
        }
        return val > 0f ? 1f : -1f;
    }

    private void recordTargetSnapshot(TargetSnapshot snapshot) {
        if (targetHistory.size() >= 20) {
            targetHistory.removeFirst();
        }
        targetHistory.addLast(snapshot);
    }

    private void recordYawStep(double step) {
        if (recentYawSteps.size() >= 16) {
            recentYawSteps.removeFirst();
        }
        recentYawSteps.addLast(step);
    }

    private double computeTargetAccelXz() {
        if (targetHistory.size() < 3) {
            return 0.0;
        }
        List<TargetSnapshot> list = new ArrayList<>(targetHistory);
        TargetSnapshot last = list.get(list.size() - 1);
        TargetSnapshot prev = list.get(list.size() - 2);
        double dvx = last.vel().x - prev.vel().x;
        double dvz = last.vel().z - prev.vel().z;
        return Math.hypot(dvx, dvz);
    }

    private static double[] computeAnglesToPoint(Vec3 from, Vec3 to) {
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double horiz = Math.hypot(dx, dz);
        double yawDeg = Math.toDegrees(Math.atan2(-dx, dz));
        double pitchDeg = -Math.toDegrees(Math.atan2(dy, horiz));
        return new double[]{Mth.wrapDegrees(yawDeg), Mth.clamp(pitchDeg, -89.9, 89.9)};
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
