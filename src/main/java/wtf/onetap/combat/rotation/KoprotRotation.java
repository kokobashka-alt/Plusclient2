package wtf.onetap.combat.rotation;

import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import wtf.onetap.util.MinecraftAccess;

/**
 * koprot (v2.5 Pink-Noise + Lagged Curved Multipoint + Exact GCD + Seamless Disengage)
 *
 * Исправления античит-детектов (Shard 2.1 / Grim / Polar / Matrix):
 * 1. Единый контур GCD-квантования с точным шагом Minecraft (f^3 * 1.2) без двойного округления.
 * 2. Задержка facingYawRad внутри VisuomotorPerceptionBuffer (устранён Zero-Lag Angular Lock на стрейфах).
 * 3. Строгая проверка попадания в реальный хитбокс (без раздутия inflate(0.035) за пределы бокса).
 * 4. Плавный выход из боя (SeamlessDisengageController) через update(null) без резкого snap-back.
 * 5. Плавный старт моторики при захвате цели без 0->max скачка ускорения на 2-м тике.
 */
public class KoprotRotation {

    // =========================================================================
    // 0. ГЕНЕРАТОР РОЗОВОГО ШУМА (1/f) ПО АЛГОРИТМУ ВОССА — МАККАРТНИ
    // =========================================================================

    private static final class VossMcCartneyPinkNoise {
        private static final int OCTAVES = 5;

        private final Random random;
        private final double[] octaveValues = new double[OCTAVES];
        private int tickCounter = 1;
        private double runningSum = 0.0;
        private double normFactor = 1.0;

        VossMcCartneyPinkNoise(Random random) {
            this.random = random;
            reset();
        }

        void reset() {
            this.tickCounter = 1 + this.random.nextInt(4096);
            this.runningSum = 0.0;
            double varianceSum = 0.0;
            for (int i = 0; i < OCTAVES; i++) {
                double weight = 1.0 + (OCTAVES - 1 - i) * 0.22;
                double sample = this.random.nextGaussian() * weight;
                this.octaveValues[i] = sample;
                this.runningSum += sample;
                varianceSum += weight * weight;
            }
            varianceSum += 0.35 * 0.35;
            this.normFactor = 1.0 / Math.sqrt(varianceSum);
        }

        double nextSample() {
            int changed = this.tickCounter ^ (this.tickCounter - 1);
            this.tickCounter++;
            if (this.tickCounter > 0x1FFFFFFF) {
                this.tickCounter = 1;
            }

            for (int i = 0; i < OCTAVES; i++) {
                if ((changed & (1 << i)) != 0) {
                    double weight = 1.0 + (OCTAVES - 1 - i) * 0.22;
                    this.runningSum -= this.octaveValues[i];
                    double nextVal = this.random.nextGaussian() * weight;
                    this.octaveValues[i] = nextVal;
                    this.runningSum += nextVal;
                }
            }

            double whiteResidual = this.random.nextGaussian() * 0.35;
            return (this.runningSum + whiteResidual) * this.normFactor;
        }
    }

    // =========================================================================
    // 1. КОНФИГУРАЦИЯ ПРОФИЛЯ ХВАТА
    // =========================================================================

    public enum GripProfile {
        /** 1 Баланс: универсальный хват (Claw/Palm) для долгих дуэлей */
        HYBRID_BALANCED(1.00, 1.00, 0.032, 0.14, 3, 4),
        /** 2 Коготь: быстрый агрессивный хват для близких стрейфов */
        CLAW_AGGRESSIVE(1.13, 1.16, 0.038, 0.17, 3, 4),
        /** 3 Ладонь: плавный тяжёлый хват для максимальной скрытности */
        PALM_RELAXED(0.86, 0.82, 0.024, 0.11, 3, 5);

        final double forearmGain;
        final double wristGain;
        final double wristArcCurvature;
        final double orthogonalArcBase;
        final int minReactionTicks;
        final int maxReactionTicks;

        GripProfile(double forearmGain, double wristGain, double wristArcCurvature,
                    double orthogonalArcBase, int minReactionTicks, int maxReactionTicks) {
            this.forearmGain = forearmGain;
            this.wristGain = wristGain;
            this.wristArcCurvature = wristArcCurvature;
            this.orthogonalArcBase = orthogonalArcBase;
            this.minReactionTicks = minReactionTicks;
            this.maxReactionTicks = maxReactionTicks;
        }
    }

    public static final class BiomechanicalConfig {
        public GripProfile gripProfile = GripProfile.HYBRID_BALANCED;
        public double baseReferenceErrorDeg = 44.0;
        public double maxYawSpeedDegPerTick = 26.5;
        public double maxPitchSpeedDegPerTick = 18.5;
        public double signalNoiseCoefficient = 0.045;
        public double clickImpulseYawDeg = 0.25;
        public double clickImpulsePitchDeg = 0.32;
        public double staticFrictionGcdRatio = 0.34;
        public double auditRiskDrainThreshold = 0.56;
        public int minDrainIntervalHits = 5;
        public int maxDrainIntervalHits = 9;
        public double velocitySkewBeta = 0.34;
        public double maxOrthogonalCurvature = 0.23;
        public double multipointCurveArcFactor = 0.38;
        /** Вероятность перелёта прицела мимо хитбокса при резком переводе (> 17.5 град) */
        public double overshootProbability = 0.24;
        /** Вероятность лёгкого недовода прицела перед финальной корректировкой */
        public double undershootProbability = 0.19;
        /** Амплитуда розового шума (1/f) в нейромышечном треморе (в градусах за тик) */
        public double pinkTremorAmplitudeDeg = 0.055;
        /** Амплитуда розового шума (1/f) в фовеальном дрейфе мультипоинта */
        public double pinkFovealDriftAmplitude = 0.034;
    }

    // =========================================================================
    // 2. ИНДИВИДУАЛЬНЫЙ БИОПРОФИЛЬ СЕССИИ (ЛОМАЕТ ПОВТОРЯЕМОСТЬ AIM+)
    // =========================================================================

    private static final class SessionBioPersona {
        double dominantHandSign = 1.0;
        double leftTurnGain = 1.0;
        double rightTurnGain = 1.0;
        double forearmOmegaBias = 1.0;
        double wristOmegaBias = 1.0;
        double dampingForearm = 0.96;
        double dampingWrist = 0.91;
        double preferredElevationBias = 0.0;
        double preferredAzimuthBias = 0.0;
        double personalSkewBeta = 0.34;
        double personalCurvatureScale = 1.0;
        double personalTremorBaseHz = 9.2;
        double personalClickKickScale = 1.0;
        double personalPinkNoiseScale = 1.0;
        int personaAgeTicks = 0;

        void randomize(Random rng, BiomechanicalConfig cfg) {
            this.dominantHandSign = rng.nextFloat() < 0.84F ? 1.0 : -1.0;
            double handAsymmetry = 0.06 + rng.nextDouble() * 0.08;
            if (this.dominantHandSign > 0) {
                this.leftTurnGain = 1.0 + handAsymmetry * 0.5;
                this.rightTurnGain = 1.0 - handAsymmetry * 0.5;
            } else {
                this.leftTurnGain = 1.0 - handAsymmetry * 0.5;
                this.rightTurnGain = 1.0 + handAsymmetry * 0.5;
            }

            this.forearmOmegaBias = 0.90 + rng.nextDouble() * 0.20;
            this.wristOmegaBias = 0.89 + rng.nextDouble() * 0.22;
            this.dampingForearm = 0.92 + rng.nextDouble() * 0.08;
            this.dampingWrist = 0.87 + rng.nextDouble() * 0.09;
            this.preferredElevationBias = -0.14 + rng.nextDouble() * 0.28;
            this.preferredAzimuthBias = -0.22 + rng.nextDouble() * 0.44;
            this.personalSkewBeta = Mth.clamp(cfg.velocitySkewBeta + (rng.nextDouble() - 0.5) * 0.14, 0.20, 0.46);
            this.personalCurvatureScale = 0.78 + rng.nextDouble() * 0.46;
            this.personalTremorBaseHz = 8.3 + rng.nextDouble() * 2.4;
            this.personalClickKickScale = 0.75 + rng.nextDouble() * 0.55;
            this.personalPinkNoiseScale = 0.82 + rng.nextDouble() * 0.38;
            this.personaAgeTicks = 0;
        }

        void driftSlowly(Random rng) {
            this.personaAgeTicks++;
            if (this.personaAgeTicks % 40 == 0) {
                this.forearmOmegaBias = Mth.clamp(this.forearmOmegaBias + rng.nextGaussian() * 0.018, 0.86, 1.14);
                this.wristOmegaBias = Mth.clamp(this.wristOmegaBias + rng.nextGaussian() * 0.020, 0.85, 1.16);
                this.preferredElevationBias = Mth.clamp(this.preferredElevationBias + rng.nextGaussian() * 0.03, -0.22, 0.24);
                this.preferredAzimuthBias = Mth.clamp(this.preferredAzimuthBias + rng.nextGaussian() * 0.04, -0.32, 0.32);
            }
        }
    }

    // =========================================================================
    // 3. СОСТОЯНИЕ И ПОДСИСТЕМЫ ROTATION ENGINE
    // =========================================================================

    private final Random random;
    private final BiomechanicalConfig config;
    private final SessionBioPersona persona;

    private final VisuomotorPerceptionBuffer perceptionBuffer;
    private final CurvedMultipointHitboxScanner multipointScanner;
    private final OvershootCorrectionController overshootController;
    private final DualActuatorMotorModel motorModel;
    private final NeuromuscularTremorSynthesizer tremorSynthesizer;
    private final ClickKinematicsAndRecoil clickKinematics;
    private final CognitiveFatigueAndArousal cognitiveState;
    private final MouseSensorEmulator sensorEmulator;
    private final ShardWindowSelfAuditor selfAuditor;

    private float currentYaw;
    private float currentPitch;
    private boolean initialized = false;

    private double lastAppliedDeltaYaw = 0.0;
    private double lastAppliedDeltaPitch = 0.0;

    private int ticksSinceAttack = 255;
    private int engagementTicks = 0;
    private int totalHitsInEngagement = 0;
    private int nextPlannedDrainHit = 6;
    private int bufferDrainTicksRemaining = 0;
    private boolean deepSessionDrainMode = false;
    private boolean attackPerformedThisTick = false;

    // Бесшовный выход из боя
    private int disengageTicksRemaining = 0;
    private int disengageTotalTicks = 1;
    private float disengageStartYaw = 0.0F;
    private float disengageStartPitch = 0.0F;
    private boolean lastHadTarget = false;

    public KoprotRotation() {
        this(new BiomechanicalConfig(), System.nanoTime() ^ 0x5DEECE66DL);
    }

    public KoprotRotation(BiomechanicalConfig config) {
        this(config, System.nanoTime() ^ 0x5DEECE66DL);
    }

    public KoprotRotation(BiomechanicalConfig config, long seed) {
        this.config = config != null ? config : new BiomechanicalConfig();
        this.random = new Random(seed);
        this.persona = new SessionBioPersona();
        this.persona.randomize(this.random, this.config);

        this.perceptionBuffer = new VisuomotorPerceptionBuffer(this.random, this.config);
        this.multipointScanner = new CurvedMultipointHitboxScanner(this.random, this.config, this.persona);
        this.overshootController = new OvershootCorrectionController(this.random, this.config, this.persona);
        this.motorModel = new DualActuatorMotorModel(this.random, this.config, this.persona);
        this.tremorSynthesizer = new NeuromuscularTremorSynthesizer(this.random, this.config, this.persona);
        this.clickKinematics = new ClickKinematicsAndRecoil(this.random, this.config, this.persona);
        this.cognitiveState = new CognitiveFatigueAndArousal(this.random);
        this.sensorEmulator = new MouseSensorEmulator(this.random, this.config);
        this.selfAuditor = new ShardWindowSelfAuditor();
    }

    public void reset() {
        this.initialized = false;
        this.lastAppliedDeltaYaw = 0.0;
        this.lastAppliedDeltaPitch = 0.0;
        this.ticksSinceAttack = 255;
        this.engagementTicks = 0;
        this.totalHitsInEngagement = 0;
        this.nextPlannedDrainHit = this.config.minDrainIntervalHits
                + this.random.nextInt(Math.max(1, this.config.maxDrainIntervalHits - this.config.minDrainIntervalHits + 1));
        this.bufferDrainTicksRemaining = 0;
        this.deepSessionDrainMode = false;
        this.attackPerformedThisTick = false;
        this.disengageTicksRemaining = 0;
        this.lastHadTarget = false;

        this.persona.randomize(this.random, this.config);
        this.perceptionBuffer.reset();
        this.multipointScanner.reset();
        this.overshootController.reset();
        this.motorModel.reset();
        this.tremorSynthesizer.reset();
        this.clickKinematics.reset();
        this.cognitiveState.reset();
        this.sensorEmulator.reset();
        this.selfAuditor.reset();
    }

    public void update(Entity target) {
        LocalPlayer player = MinecraftAccess.MINECRAFT.player;
        if (player == null) {
            reset();
            return;
        }

        if (!this.initialized) {
            this.currentYaw = player.getYRot();
            this.currentPitch = player.getXRot();
            this.initialized = true;
        }

        if (this.ticksSinceAttack < 255) {
            this.ticksSinceAttack++;
        }
        if (this.bufferDrainTicksRemaining > 0) {
            this.bufferDrainTicksRemaining--;
            if (this.bufferDrainTicksRemaining == 0) {
                this.deepSessionDrainMode = false;
            }
        }

        boolean hasValidTarget = target != null && target.isAlive();
        this.persona.driftSlowly(this.random);
        this.cognitiveState.tick(hasValidTarget, this.ticksSinceAttack);
        this.clickKinematics.tick(player, this.ticksSinceAttack);

        if (!hasValidTarget) {
            this.engagementTicks = 0;
            if (this.lastHadTarget) {
                startSeamlessDisengage();
            }
            this.lastHadTarget = false;
            stepSeamlessDisengage(player);
            recordTickToAuditor(false);
            this.attackPerformedThisTick = false;
            return;
        }

        if (!this.lastHadTarget) {
            this.disengageTicksRemaining = 0;
            this.engagementTicks = 0;
            if (this.ticksSinceAttack > 100) {
                this.persona.randomize(this.random, this.config);
                this.multipointScanner.reset();
                this.overshootController.reset();
                this.motorModel.reset();
            }
        }
        this.lastHadTarget = true;
        this.engagementTicks++;

        this.perceptionBuffer.observeTarget(player, target, this.cognitiveState);

        Vec3 perceivedOrigin = this.perceptionBuffer.getPerceivedTargetOrigin(target);
        AABB perceivedBox = this.perceptionBuffer.getPerceivedBoundingBox(target, perceivedOrigin);
        double laggedFacingYawRad = this.perceptionBuffer.getPerceivedFacingYawRad(player, perceivedBox);

        boolean drainActive = isBufferDrainActive();
        Vec3 aimPoint = this.multipointScanner.computeCurvedMultipointAim(
                player,
                target,
                perceivedBox,
                laggedFacingYawRad,
                this.currentYaw,
                this.currentPitch,
                this.ticksSinceAttack,
                drainActive,
                this.cognitiveState
        );

        Vec3 eyePos = player.getEyePosition();
        Vec3 deltaVec = aimPoint.subtract(eyePos);
        double horizDist = Math.hypot(deltaVec.x, deltaVec.z);
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(deltaVec.z, deltaVec.x)) - 90.0);
        float desiredPitch = (float) (-Math.toDegrees(Math.atan2(deltaVec.y, horizDist)));
        desiredPitch = Mth.clamp(desiredPitch, -89.4F, 89.4F);

        double baseErrorYaw = Mth.wrapDegrees(desiredYaw - this.currentYaw);
        double baseErrorPitch = desiredPitch - this.currentPitch;

        OvershootOffset errorBias = this.overshootController.updateAndGetBias(
                baseErrorYaw,
                baseErrorPitch,
                drainActive,
                this.ticksSinceAttack
        );
        double errorYaw = baseErrorYaw + errorBias.biasYaw;
        double errorPitch = baseErrorPitch + errorBias.biasPitch;

        boolean imminentAttack = isAttackImminent(player, target, baseErrorYaw, baseErrorPitch);
        this.clickKinematics.setPreClickTension(imminentAttack);

        double gripTension = this.clickKinematics.getCurrentGripTension();
        double fatigueFactor = this.cognitiveState.getFatigueLevel();
        this.tremorSynthesizer.step(gripTension, fatigueFactor, Math.hypot(baseErrorYaw, baseErrorPitch));

        MotorStepOutput motorOut = this.motorModel.step(
                errorYaw,
                errorPitch,
                this.currentPitch,
                this.ticksSinceAttack,
                this.engagementTicks,
                drainActive,
                this.deepSessionDrainMode,
                errorBias.inCorrectionPause,
                gripTension,
                this.cognitiveState,
                this.tremorSynthesizer
        );

        double rawDeltaYaw = motorOut.deltaYaw + this.clickKinematics.consumeImpulseYaw();
        double rawDeltaPitch = motorOut.deltaPitch + this.clickKinematics.consumeImpulsePitch();

        QuantizedMouseDelta quantized = this.sensorEmulator.quantize(
                rawDeltaYaw,
                rawDeltaPitch,
                Math.hypot(baseErrorYaw, baseErrorPitch)
        );

        this.currentYaw += (float) quantized.deltaYaw;
        this.currentPitch = Mth.clamp(this.currentPitch + (float) quantized.deltaPitch, -89.8F, 89.8F);

        this.lastAppliedDeltaYaw = quantized.deltaYaw;
        this.lastAppliedDeltaPitch = quantized.deltaPitch;

        recordTickToAuditor(this.attackPerformedThisTick);
        this.attackPerformedThisTick = false;

        double risk = this.selfAuditor.getRollingSuspicionRisk();
        if (risk > this.config.auditRiskDrainThreshold && this.bufferDrainTicksRemaining == 0) {
            this.deepSessionDrainMode = risk > 0.72;
            this.bufferDrainTicksRemaining = this.deepSessionDrainMode
                    ? (15 + this.random.nextInt(8))
                    : (8 + this.random.nextInt(6));
        }
    }

    public void notifyAttackPerformed() {
        this.ticksSinceAttack = 0;
        this.attackPerformedThisTick = true;
        this.totalHitsInEngagement++;

        this.clickKinematics.onMouseClickDown(this.motorModel.getCombinedYawVelocity());
        this.multipointScanner.onHitLanded();
        this.overshootController.onAttackEvent();
        this.motorModel.onImpulseEvent();
        this.cognitiveState.onSuccessfulHit();

        this.selfAuditor.markAttackOnLastTick();

        if (this.totalHitsInEngagement > 0 && this.totalHitsInEngagement % (16 + this.random.nextInt(6)) == 0) {
            this.deepSessionDrainMode = true;
            this.bufferDrainTicksRemaining = 16 + this.random.nextInt(7);
        } else if (this.totalHitsInEngagement >= this.nextPlannedDrainHit && this.bufferDrainTicksRemaining == 0) {
            this.deepSessionDrainMode = false;
            this.bufferDrainTicksRemaining = 7 + this.random.nextInt(5);
            int step = this.config.minDrainIntervalHits
                    + this.random.nextInt(Math.max(1, this.config.maxDrainIntervalHits - this.config.minDrainIntervalHits + 1));
            this.nextPlannedDrainHit = this.totalHitsInEngagement + step;
        }
    }

    public void notifyAttackSwingMiss() {
        this.ticksSinceAttack = 0;
        this.attackPerformedThisTick = true;
        this.clickKinematics.onMouseClickDown(this.motorModel.getCombinedYawVelocity() * 1.15);
        this.multipointScanner.onSwingMissed();
        this.overshootController.onAttackEvent();
        this.motorModel.onImpulseEvent();
        this.selfAuditor.markAttackOnLastTick();
    }

    public boolean shouldJitterAttackTick() {
        if (this.cognitiveState.isInMicroAttentionLapse()) {
            return true;
        }
        if (this.deepSessionDrainMode && this.random.nextFloat() < 0.45F) {
            return true;
        }
        if (isBufferDrainActive() && this.random.nextFloat() < 0.34F) {
            return true;
        }
        return this.selfAuditor.getRollingSuspicionRisk() > 0.52 && this.random.nextFloat() < 0.28F;
    }

    /**
     * Строгая проверка луча в реальный хитбокс цели без искусственного расширения,
     * чтобы исключить промахи мимо серверного AABB (HitBox / Direction flag).
     */
    public boolean isCrosshairOnTarget(Entity target, double reach) {
        LocalPlayer player = MinecraftAccess.MINECRAFT.player;
        if (player == null || target == null || !target.isAlive()) {
            return false;
        }
        Vec3 eyePos = player.getEyePosition();
        Vec3 lookDir = getLookVector(this.currentYaw, this.currentPitch);
        Vec3 endPos = eyePos.add(lookDir.scale(reach));

        AABB targetBox = target.getBoundingBox();
        if (targetBox.contains(eyePos)) {
            return true;
        }
        Optional<Vec3> hit = targetBox.clip(eyePos, endPos);
        return hit.isPresent();
    }

    /**
     * Проверяет, находится ли прицел в узкой зоне рядом с хитбоксом (для правдоподобных промахов при стрейфе).
     */
    public boolean isCrosshairNearTarget(Entity target, double reach, double marginBlocks) {
        LocalPlayer player = MinecraftAccess.MINECRAFT.player;
        if (player == null || target == null || !target.isAlive()) {
            return false;
        }
        Vec3 eyePos = player.getEyePosition();
        Vec3 lookDir = getLookVector(this.currentYaw, this.currentPitch);
        Vec3 endPos = eyePos.add(lookDir.scale(reach));

        AABB expandedBox = target.getBoundingBox().inflate(marginBlocks);
        if (expandedBox.contains(eyePos)) {
            return true;
        }
        return expandedBox.clip(eyePos, endPos).isPresent();
    }

    public float getYaw() {
        return this.currentYaw;
    }

    public float getPitch() {
        return this.currentPitch;
    }

    public double getCurrentAuditRisk() {
        return this.selfAuditor.getRollingSuspicionRisk();
    }

    public boolean isBufferDrainActive() {
        return this.bufferDrainTicksRemaining > 0;
    }

    public boolean isEngagedOrDisengaging() {
        return this.lastHadTarget || this.disengageTicksRemaining > 0;
    }

    public boolean isDisengaging() {
        return !this.lastHadTarget && this.disengageTicksRemaining > 0;
    }

    // =========================================================================
    // 4. БЕСШОВНЫЙ ВЫХОД ИЗ БОЯ (ЗАМЕНА РЕЗКОГО STARTRETURN)
    // =========================================================================

    private void startSeamlessDisengage() {
        this.disengageTotalTicks = 7 + this.random.nextInt(5);
        this.disengageTicksRemaining = this.disengageTotalTicks;
        this.disengageStartYaw = this.currentYaw;
        this.disengageStartPitch = this.currentPitch;
        this.overshootController.reset();
    }

    private void stepSeamlessDisengage(LocalPlayer player) {
        this.tremorSynthesizer.step(0.16, this.cognitiveState.getFatigueLevel(), 0.0);

        if (this.disengageTicksRemaining > 0) {
            float clientYaw = player.getYRot();
            float clientPitch = player.getXRot();

            double yawDiff = Mth.wrapDegrees(clientYaw - this.disengageStartYaw);
            float targetYaw = this.disengageStartYaw + (float) yawDiff;

            double progress = 1.0 - ((double) this.disengageTicksRemaining / this.disengageTotalTicks);
            double smooth = 0.5 * (1.0 - Math.cos(Math.PI * progress));

            float desiredYaw = Mth.lerp((float) smooth, this.disengageStartYaw, targetYaw);
            float desiredPitch = Mth.lerp((float) smooth, this.disengageStartPitch, clientPitch);

            double rawDy = Mth.wrapDegrees(desiredYaw - this.currentYaw) + this.tremorSynthesizer.getYawTremor() * 0.45;
            double rawDp = (desiredPitch - this.currentPitch) + this.tremorSynthesizer.getPitchTremor() * 0.45;

            QuantizedMouseDelta quantized = this.sensorEmulator.quantize(rawDy, rawDp, Math.abs(yawDiff));
            this.currentYaw += (float) quantized.deltaYaw;
            this.currentPitch = Mth.clamp(this.currentPitch + (float) quantized.deltaPitch, -89.8F, 89.8F);
            this.lastAppliedDeltaYaw = quantized.deltaYaw;
            this.lastAppliedDeltaPitch = quantized.deltaPitch;

            this.disengageTicksRemaining--;
        } else {
            MotorStepOutput idleOut = this.motorModel.stepIdle(this.tremorSynthesizer);
            float clientYaw = player.getYRot();
            float clientPitch = player.getXRot();
            double syncYaw = Mth.wrapDegrees(clientYaw - this.currentYaw) * 0.65 + idleOut.deltaYaw * 0.25;
            double syncPitch = (clientPitch - this.currentPitch) * 0.65 + idleOut.deltaPitch * 0.25;

            QuantizedMouseDelta quantized = this.sensorEmulator.quantize(syncYaw, syncPitch, 0.0);
            this.currentYaw += (float) quantized.deltaYaw;
            this.currentPitch = Mth.clamp(this.currentPitch + (float) quantized.deltaPitch, -89.8F, 89.8F);
            this.lastAppliedDeltaYaw = quantized.deltaYaw;
            this.lastAppliedDeltaPitch = quantized.deltaPitch;
        }
    }

    private boolean isAttackImminent(LocalPlayer player, Entity target, double errorYaw, double errorPitch) {
        double angularError = Math.hypot(errorYaw, errorPitch);
        if (angularError > 14.0) {
            return false;
        }
        float cooldown = player.getAttackStrengthScale(0.5F);
        double distSq = player.getEyePosition().distanceToSqr(target.position());
        return cooldown >= 0.82F && distSq <= 16.0;
    }

    private void recordTickToAuditor(boolean attacked) {
        this.selfAuditor.pushTick(
                this.lastAppliedDeltaYaw,
                this.lastAppliedDeltaPitch,
                attacked,
                this.ticksSinceAttack,
                this.perceptionBuffer.wasRecentStrafeReversal()
        );
    }

    private static Vec3 getLookVector(float yawDeg, float pitchDeg) {
        float pitchRad = pitchDeg * ((float) Math.PI / 180.0F);
        float yawRad = -yawDeg * ((float) Math.PI / 180.0F);
        float cosYaw = Mth.cos(yawRad);
        float sinYaw = Mth.sin(yawRad);
        float cosPitch = Mth.cos(pitchRad);
        float sinPitch = Mth.sin(pitchRad);
        return new Vec3(sinYaw * cosPitch, -sinPitch, cosYaw * cosPitch);
    }

    // =========================================================================
    // 5. КОНТРОЛЛЕР ЕСТЕСТВЕННЫХ ПЕРЕЛЁТОВ (OVERSHOOT / UNDERSHOOT)
    // =========================================================================

    private static final class OvershootOffset {
        final double biasYaw;
        final double biasPitch;
        final boolean inCorrectionPause;

        OvershootOffset(double biasYaw, double biasPitch, boolean inCorrectionPause) {
            this.biasYaw = biasYaw;
            this.biasPitch = biasPitch;
            this.inCorrectionPause = inCorrectionPause;
        }
    }

    private static final class OvershootCorrectionController {
        private final Random random;
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;

        private double activeBiasYaw = 0.0;
        private double activeBiasPitch = 0.0;
        private int holdTicks = 0;
        private int cooldownTicks = 0;
        private boolean isOvershootState = false;

        OvershootCorrectionController(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.random = random;
            this.config = config;
            this.persona = persona;
        }

        void reset() {
            this.activeBiasYaw = 0.0;
            this.activeBiasPitch = 0.0;
            this.holdTicks = 0;
            this.cooldownTicks = 0;
            this.isOvershootState = false;
        }

        void onAttackEvent() {
            this.activeBiasYaw *= 0.45;
            this.activeBiasPitch *= 0.45;
        }

        OvershootOffset updateAndGetBias(double baseErrorYaw, double baseErrorPitch,
                                         boolean drainActive, int ticksSinceAttack) {
            if (this.cooldownTicks > 0) {
                this.cooldownTicks--;
            }

            double absErr = Math.hypot(baseErrorYaw, baseErrorPitch);

            if (this.holdTicks <= 0 && Math.abs(this.activeBiasYaw) < 0.15 && Math.abs(this.activeBiasPitch) < 0.15) {
                if (this.cooldownTicks == 0 && absErr > 17.5 && ticksSinceAttack >= 3) {
                    double roll = this.random.nextDouble();
                    double boost = drainActive ? 1.35 : 1.0;

                    if (roll < this.config.overshootProbability * boost) {
                        double dirSign = Math.signum(baseErrorYaw == 0.0 ? 1.0 : baseErrorYaw);
                        double handFactor = (dirSign * this.persona.dominantHandSign < 0) ? 1.18 : 0.88;
                        double overshootMag = (2.2 + this.random.nextDouble() * 3.4) * handFactor;

                        this.activeBiasYaw = dirSign * overshootMag;
                        this.activeBiasPitch = (this.random.nextGaussian() * 0.85)
                                + Math.signum(baseErrorPitch) * (0.35 + this.random.nextDouble() * 0.7);
                        this.holdTicks = 2 + this.random.nextInt(2);
                        this.isOvershootState = true;
                        this.cooldownTicks = 18 + this.random.nextInt(14);
                    } else if (roll < (this.config.overshootProbability + this.config.undershootProbability) * boost) {
                        double dirSign = Math.signum(baseErrorYaw == 0.0 ? 1.0 : baseErrorYaw);
                        double undershootMag = 1.8 + this.random.nextDouble() * 2.2;

                        this.activeBiasYaw = -dirSign * undershootMag;
                        this.activeBiasPitch = -Math.signum(baseErrorPitch) * (0.4 + this.random.nextDouble() * 0.9);
                        this.holdTicks = 2 + this.random.nextInt(2);
                        this.isOvershootState = false;
                        this.cooldownTicks = 16 + this.random.nextInt(12);
                    }
                }
            }

            boolean pauseCorrection = false;
            if (this.holdTicks > 0) {
                this.holdTicks--;
                if (this.isOvershootState && this.holdTicks == 0) {
                    pauseCorrection = true;
                }
            } else {
                double decay = this.isOvershootState ? 0.56 : 0.48;
                this.activeBiasYaw *= decay;
                this.activeBiasPitch *= decay;
                if (Math.abs(this.activeBiasYaw) < 0.08) {
                    this.activeBiasYaw = 0.0;
                }
                if (Math.abs(this.activeBiasPitch) < 0.08) {
                    this.activeBiasPitch = 0.0;
                }
            }

            return new OvershootOffset(this.activeBiasYaw, this.activeBiasPitch, pauseCorrection);
        }
    }

    // =========================================================================
    // 6. БУФЕР ЗРИТЕЛЬНО-МОТОРНОЙ ЗАДЕРЖКИ И ДЕТЕКТОР СТРЕЙФОВ
    // =========================================================================

    private static final class VisuomotorPerceptionBuffer {
        private static final int CAPACITY = 16;

        private final Random random;
        private final BiomechanicalConfig config;

        private final Vec3[] posRing = new Vec3[CAPACITY];
        private final Vec3[] velRing = new Vec3[CAPACITY];
        private final Vec3[] playerEyeRing = new Vec3[CAPACITY];
        private int cursor = 0;
        private int count = 0;
        private int trackedEntityId = -1;

        private int activeReactionDelayTicks = 3;
        private int ticksSinceStrafeReversal = 99;
        private Vec3 preReversalVelocity = Vec3.ZERO;

        VisuomotorPerceptionBuffer(Random random, BiomechanicalConfig config) {
            this.random = random;
            this.config = config;
        }

        void reset() {
            this.cursor = 0;
            this.count = 0;
            this.trackedEntityId = -1;
            this.activeReactionDelayTicks = this.config.gripProfile.minReactionTicks;
            this.ticksSinceStrafeReversal = 99;
            this.preReversalVelocity = Vec3.ZERO;
            Arrays.fill(this.posRing, null);
            Arrays.fill(this.velRing, null);
            Arrays.fill(this.playerEyeRing, null);
        }

        void observeTarget(LocalPlayer player, Entity target, CognitiveFatigueAndArousal cognitive) {
            Vec3 currentPos = target.position();
            Vec3 currentEye = player.getEyePosition();

            if (target.getId() != this.trackedEntityId) {
                this.trackedEntityId = target.getId();
                this.cursor = 0;
                this.count = 0;
                this.ticksSinceStrafeReversal = 99;
                this.preReversalVelocity = Vec3.ZERO;
                this.activeReactionDelayTicks = sampleReactionTicks(cognitive);
            }

            if (this.ticksSinceStrafeReversal < 99) {
                this.ticksSinceStrafeReversal++;
            }

            Vec3 instantVel = Vec3.ZERO;
            if (this.count > 0) {
                int prevIdx = (this.cursor - 1 + CAPACITY) % CAPACITY;
                Vec3 prevPos = this.posRing[prevIdx];
                Vec3 prevVel = this.velRing[prevIdx];
                instantVel = currentPos.subtract(prevPos);

                double prevHorizSq = prevVel.x * prevVel.x + prevVel.z * prevVel.z;
                double currHorizSq = instantVel.x * instantVel.x + instantVel.z * instantVel.z;
                if (prevHorizSq > 1.5E-4 && currHorizSq > 1.5E-4) {
                    double dotHoriz = prevVel.x * instantVel.x + prevVel.z * instantVel.z;
                    if (dotHoriz < 0.0) {
                        this.preReversalVelocity = prevVel;
                        this.ticksSinceStrafeReversal = 0;
                        this.activeReactionDelayTicks = sampleReactionTicks(cognitive);
                    }
                }

                if (prevVel.y <= 0.05 && instantVel.y > 0.28) {
                    this.activeReactionDelayTicks = Math.max(this.activeReactionDelayTicks, sampleReactionTicks(cognitive));
                }
            }

            this.posRing[this.cursor] = currentPos;
            this.velRing[this.cursor] = instantVel;
            this.playerEyeRing[this.cursor] = currentEye;
            this.cursor = (this.cursor + 1) % CAPACITY;
            if (this.count < CAPACITY) {
                this.count++;
            }
        }

        Vec3 getPerceivedTargetOrigin(Entity fallbackTarget) {
            if (this.count == 0) {
                return fallbackTarget.position();
            }
            int effectiveDelay = Math.min(this.activeReactionDelayTicks, this.count - 1);
            int delayedIdx = (this.cursor - 1 - effectiveDelay + CAPACITY * 2) % CAPACITY;

            Vec3 delayedPos = this.posRing[delayedIdx];
            Vec3 delayedVel = this.velRing[delayedIdx];

            double forwardPredictionGain = (this.ticksSinceStrafeReversal <= effectiveDelay) ? 0.68 : 0.45;
            Vec3 perceived = delayedPos.add(delayedVel.scale(effectiveDelay * forwardPredictionGain));

            if (this.ticksSinceStrafeReversal <= effectiveDelay && this.preReversalVelocity.lengthSqr() > 1.0E-4) {
                double inertiaWeight = 1.0 - ((double) this.ticksSinceStrafeReversal / (effectiveDelay + 1));
                perceived = perceived.add(this.preReversalVelocity.scale(inertiaWeight * 0.48));
            }

            return perceived;
        }

        AABB getPerceivedBoundingBox(Entity target, Vec3 perceivedOrigin) {
            Vec3 actualOrigin = target.position();
            Vec3 shift = perceivedOrigin.subtract(actualOrigin);
            return target.getBoundingBox().move(shift);
        }

        /**
         * Вычисляет угол наблюдения с учётом задержки зрительно-моторного буфера,
         * чтобы орбитальные стрейфы на близкой дистанции не давали Zero-Lag Angular Lock.
         */
        double getPerceivedFacingYawRad(LocalPlayer player, AABB perceivedBox) {
            Vec3 laggedEye = player.getEyePosition();
            if (this.count > 0) {
                int effectiveDelay = Math.min(this.activeReactionDelayTicks, this.count - 1);
                int delayedIdx = (this.cursor - 1 - effectiveDelay + CAPACITY * 2) % CAPACITY;
                if (this.playerEyeRing[delayedIdx] != null) {
                    laggedEye = this.playerEyeRing[delayedIdx];
                }
            }
            double centerX = (perceivedBox.minX + perceivedBox.maxX) * 0.5;
            double centerZ = (perceivedBox.minZ + perceivedBox.maxZ) * 0.5;
            Vec3 toPlayerHoriz = new Vec3(laggedEye.x - centerX, 0.0, laggedEye.z - centerZ);
            return toPlayerHoriz.lengthSqr() > 1.0E-6
                    ? Math.atan2(toPlayerHoriz.z, toPlayerHoriz.x)
                    : 0.0;
        }

        boolean wasRecentStrafeReversal() {
            return this.ticksSinceStrafeReversal <= 4;
        }

        private int sampleReactionTicks(CognitiveFatigueAndArousal cognitive) {
            int minT = this.config.gripProfile.minReactionTicks;
            int maxT = this.config.gripProfile.maxReactionTicks;
            int base = minT + this.random.nextInt(Math.max(1, maxT - minT + 1));
            if (cognitive.getFatigueLevel() > 0.55 && this.random.nextFloat() < 0.40F) {
                base += 1;
            }
            return Mth.clamp(base, 2, 6);
        }
    }

    // =========================================================================
    // 7. ЧЕЛОВЕЧНЫЙ КРИВОЛИНЕЙНЫЙ МУЛЬТИПОИНТ (СУПЕРЭЛЛИПСОИД + БЕЗЬЕ + PINK 1/f)
    // =========================================================================

    private static final class CurvedMultipointHitboxScanner {

        private static final double[][] ELLIPSOID_NODES = {
                {0.00, 0.22, 0.55, 1.32},  // 0: Центр верхней грудины
                {-0.52, 0.28, 0.72, 1.15}, // 1: Левая ключица
                {0.52, 0.28, 0.72, 1.15},  // 2: Правая ключица
                {0.00, 0.54, 0.48, 1.04},  // 3: Нижняя часть шеи
                {0.00, -0.18, 0.58, 1.02}, // 4: Солнечное сплетение
                {-0.95, 0.14, 0.82, 0.96}, // 5: Левый дельтоид
                {0.95, 0.14, 0.82, 0.96},  // 6: Правый дельтоид
                {-0.62, -0.24, 0.76, 0.92},// 7: Левые верхние рёбра
                {0.62, -0.24, 0.76, 0.92}, // 8: Правые верхние рёбра
                {-1.38, 0.08, 0.88, 0.86}, // 9: Левый фланг
                {1.38, 0.08, 0.88, 0.86},  // 10: Правый фланг
                {0.00, -0.52, 0.62, 0.80}, // 11: Центр корпуса (high-ground)
                {0.00, 0.72, 0.42, 0.78}   // 12: Верхняя шея/голова (low-ground)
        };

        private final Random random;
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;

        private final VossMcCartneyPinkNoise pinkX;
        private final VossMcCartneyPinkNoise pinkY;
        private final VossMcCartneyPinkNoise pinkZ;

        private int activeNodeIndex = 0;
        private int holdTicksRemaining = 0;

        private Vec3 bezierStartNorm = new Vec3(0.0, 0.22, 0.30);
        private Vec3 bezierControlNorm = new Vec3(0.05, 0.26, 0.38);
        private Vec3 bezierEndNorm = new Vec3(0.0, 0.22, 0.30);
        private double bezierProgress = 1.0;
        private double bezierStepPerTick = 0.18;
        private double curveBowDirection = 1.0;

        private double fovealDriftX = 0.0;
        private double fovealDriftY = 0.0;
        private double fovealDriftZ = 0.0;

        private int trackedTargetId = -1;

        CurvedMultipointHitboxScanner(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.random = random;
            this.config = config;
            this.persona = persona;
            this.pinkX = new VossMcCartneyPinkNoise(random);
            this.pinkY = new VossMcCartneyPinkNoise(random);
            this.pinkZ = new VossMcCartneyPinkNoise(random);
        }

        void reset() {
            this.pinkX.reset();
            this.pinkY.reset();
            this.pinkZ.reset();
            this.activeNodeIndex = 0;
            this.holdTicksRemaining = 0;
            this.bezierStartNorm = new Vec3(0.0, 0.22, 0.30);
            this.bezierControlNorm = new Vec3(0.05, 0.26, 0.38);
            this.bezierEndNorm = new Vec3(0.0, 0.22, 0.30);
            this.bezierProgress = 1.0;
            this.bezierStepPerTick = 0.18;
            this.curveBowDirection = 1.0;
            this.fovealDriftX = 0.0;
            this.fovealDriftY = 0.0;
            this.fovealDriftZ = 0.0;
            this.trackedTargetId = -1;
        }

        Vec3 computeCurvedMultipointAim(LocalPlayer player, Entity target, AABB perceivedBox,
                                        double facingYawRad,
                                        float currentYaw, float currentPitch,
                                        int ticksSinceAttack, boolean drainActive,
                                        CognitiveFatigueAndArousal cognitive) {
            Vec3 eyePos = player.getEyePosition();
            Vec3 boxCenter = new Vec3(
                    (perceivedBox.minX + perceivedBox.maxX) * 0.5,
                    perceivedBox.minY + (perceivedBox.maxY - perceivedBox.minY) * 0.52,
                    (perceivedBox.minZ + perceivedBox.maxZ) * 0.5
            );

            if (target.getId() != this.trackedTargetId) {
                this.trackedTargetId = target.getId();
                this.holdTicksRemaining = 0;
                this.bezierProgress = 1.0;
            }

            if (this.holdTicksRemaining <= 0 || (drainActive && this.holdTicksRemaining == 3)) {
                int chosenNode = selectBestCurvedMultipoint(
                        eyePos,
                        perceivedBox,
                        facingYawRad,
                        currentYaw,
                        currentPitch,
                        drainActive
                );
                if (chosenNode != this.activeNodeIndex || this.bezierProgress >= 1.0) {
                    launchCurvedBezierTransition(chosenNode, facingYawRad, drainActive);
                }
                this.activeNodeIndex = chosenNode;
                this.holdTicksRemaining = drainActive
                        ? (4 + this.random.nextInt(5))
                        : (6 + this.random.nextInt(10));
            } else {
                this.holdTicksRemaining--;
            }

            Vec3 liveEndNorm = nodeToLocalNormalized(this.activeNodeIndex, facingYawRad, drainActive);
            this.bezierEndNorm = this.bezierEndNorm.lerp(liveEndNorm, 0.22);

            if (this.bezierProgress < 1.0) {
                double speedScale = (ticksSinceAttack <= 2) ? 0.45 : 1.0;
                this.bezierProgress = Math.min(1.0, this.bezierProgress + this.bezierStepPerTick * speedScale);
            }

            double s = 0.5 * (1.0 - Math.cos(Math.PI * this.bezierProgress));
            double oneMinusS = 1.0 - s;

            Vec3 curvedNorm = this.bezierStartNorm.scale(oneMinusS * oneMinusS)
                    .add(this.bezierControlNorm.scale(2.0 * oneMinusS * s))
                    .add(this.bezierEndNorm.scale(s * s));

            double pinkScale = this.config.pinkFovealDriftAmplitude
                    * this.persona.personalPinkNoiseScale
                    * (1.0 + 0.45 * cognitive.getFatigueLevel())
                    * (drainActive ? 1.25 : 1.0);
            double pSampleX = this.pinkX.nextSample() * pinkScale;
            double pSampleY = this.pinkY.nextSample() * pinkScale * 0.80;
            double pSampleZ = this.pinkZ.nextSample() * pinkScale;

            this.fovealDriftX = stepOU(this.fovealDriftX, 0.16, 0.018) + pSampleX * 0.45;
            this.fovealDriftY = stepOU(this.fovealDriftY, 0.14, 0.015) + pSampleY * 0.45;
            this.fovealDriftZ = stepOU(this.fovealDriftZ, 0.16, 0.018) + pSampleZ * 0.45;

            double halfX = (perceivedBox.maxX - perceivedBox.minX) * 0.5;
            double halfY = (perceivedBox.maxY - perceivedBox.minY) * 0.5;
            double halfZ = (perceivedBox.maxZ - perceivedBox.minZ) * 0.5;

            double nx = Mth.clamp(curvedNorm.x + this.fovealDriftX, -0.84, 0.84);
            double ny = Mth.clamp(curvedNorm.y + this.fovealDriftY, -0.62, 0.82);
            double nz = Mth.clamp(curvedNorm.z + this.fovealDriftZ, -0.84, 0.84);

            double radialNorm = Math.pow(Math.abs(nx), 2.4) + Math.pow(Math.abs(nz), 2.4);
            if (radialNorm > 0.72) {
                double shrink = Math.pow(0.72 / radialNorm, 1.0 / 2.4);
                nx *= shrink;
                nz *= shrink;
            }

            return new Vec3(
                    boxCenter.x + nx * halfX,
                    boxCenter.y + ny * halfY,
                    boxCenter.z + nz * halfZ
            );
        }

        void onHitLanded() {
            if (this.random.nextFloat() < 0.46F) {
                this.holdTicksRemaining = 0;
            }
        }

        void onSwingMissed() {
            this.holdTicksRemaining = 0;
            this.activeNodeIndex = 0;
        }

        private int selectBestCurvedMultipoint(Vec3 eyePos, AABB box, double facingYawRad,
                                               float currentYaw, float currentPitch, boolean drainActive) {
            double halfX = (box.maxX - box.minX) * 0.5;
            double halfY = (box.maxY - box.minY) * 0.5;
            double halfZ = (box.maxZ - box.minZ) * 0.5;
            Vec3 center = new Vec3(
                    (box.minX + box.maxX) * 0.5,
                    box.minY + halfY * 1.04,
                    (box.minZ + box.maxZ) * 0.5
            );

            double eyeDeltaY = eyePos.y - center.y;
            int bestIndex = 0;
            double bestScore = -1.0E9;

            for (int i = 0; i < ELLIPSOID_NODES.length; i++) {
                Vec3 norm = nodeToLocalNormalized(i, facingYawRad, drainActive);
                Vec3 worldPt = new Vec3(
                        center.x + norm.x * halfX,
                        center.y + norm.y * halfY,
                        center.z + norm.z * halfZ
                );

                Vec3 toPt = worldPt.subtract(eyePos);
                double dist = toPt.length();
                double horiz = Math.hypot(toPt.x, toPt.z);
                float ptYaw = (float) (Math.toDegrees(Math.atan2(toPt.z, toPt.x)) - 90.0);
                float ptPitch = (float) (-Math.toDegrees(Math.atan2(toPt.y, horiz)));

                double angularDist = Math.hypot(
                        Mth.wrapDegrees(ptYaw - currentYaw),
                        ptPitch - currentPitch
                );

                double baseWeight = ELLIPSOID_NODES[i][3];

                if (drainActive && (i == 5 || i == 6 || i == 9 || i == 10)) {
                    baseWeight += 0.48;
                }

                if (eyeDeltaY > 0.7 && (i == 4 || i == 11)) {
                    baseWeight += 0.25;
                } else if (eyeDeltaY < -0.7 && (i == 3 || i == 12)) {
                    baseWeight += 0.25;
                }

                double angularPenalty = angularDist * 0.035;
                double reachBonus = -dist * 0.14;
                double hysteresisBonus = (i == this.activeNodeIndex && !drainActive) ? 0.16 : 0.0;
                double humanJitter = this.random.nextGaussian() * 0.19;

                double score = baseWeight - angularPenalty + reachBonus + hysteresisBonus + humanJitter;
                if (score > bestScore) {
                    bestScore = score;
                    bestIndex = i;
                }
            }

            return bestIndex;
        }

        private void launchCurvedBezierTransition(int nextNodeIndex, double facingYawRad, boolean drainActive) {
            double s = 0.5 * (1.0 - Math.cos(Math.PI * this.bezierProgress));
            double oneMinusS = 1.0 - s;
            Vec3 currentPosNorm = this.bezierStartNorm.scale(oneMinusS * oneMinusS)
                    .add(this.bezierControlNorm.scale(2.0 * oneMinusS * s))
                    .add(this.bezierEndNorm.scale(s * s));

            Vec3 nextEndNorm = nodeToLocalNormalized(nextNodeIndex, facingYawRad, drainActive);
            Vec3 mid = currentPosNorm.add(nextEndNorm).scale(0.5);
            Vec3 chord = nextEndNorm.subtract(currentPosNorm);
            double chordLen = chord.length();

            if (this.random.nextFloat() < 0.65F) {
                this.curveBowDirection = -this.curveBowDirection;
            }

            Vec3 radialOut = new Vec3(Math.cos(facingYawRad), 0.0, Math.sin(facingYawRad));
            Vec3 tangentSide = new Vec3(-Math.sin(facingYawRad), 0.0, Math.cos(facingYawRad));

            double arcMagnitude = this.config.multipointCurveArcFactor
                    * this.persona.personalCurvatureScale * (0.14 + chordLen * 0.45);
            Vec3 controlOffset = radialOut.scale(arcMagnitude * 0.65)
                    .add(tangentSide.scale(this.curveBowDirection * arcMagnitude * 0.55))
                    .add(0.0, (this.random.nextBoolean() ? 1.0 : -0.7) * arcMagnitude * 0.35, 0.0);

            this.bezierStartNorm = currentPosNorm;
            this.bezierEndNorm = nextEndNorm;
            this.bezierControlNorm = mid.add(controlOffset);
            this.bezierProgress = 0.0;
            this.bezierStepPerTick = 0.13 + this.random.nextDouble() * 0.12;
        }

        private Vec3 nodeToLocalNormalized(int nodeIndex, double facingYawRad, boolean drainActive) {
            double[] node = ELLIPSOID_NODES[Mth.clamp(nodeIndex, 0, ELLIPSOID_NODES.length - 1)];
            double azimuth = node[0] + this.persona.preferredAzimuthBias * 0.45;
            double elevation = Mth.clamp(node[1] + this.persona.preferredElevationBias * 0.55, -0.60, 0.80);
            double radial = node[2] * (drainActive ? 1.14 : 0.94);

            double worldAngle = facingYawRad + azimuth;
            double nx = Math.cos(worldAngle) * radial * Math.cos(elevation * 0.65);
            double nz = Math.sin(worldAngle) * radial * Math.cos(elevation * 0.65);
            double ny = elevation;

            return new Vec3(nx, ny, nz);
        }

        private double stepOU(double val, double theta, double sigma) {
            double decay = Math.exp(-theta);
            double diff = sigma * Math.sqrt((1.0 - decay * decay) / (2.0 * theta));
            return val * decay + diff * this.random.nextGaussian();
        }
    }

    // =========================================================================
    // 8. ДВУХКОНТУРНАЯ ТРИГОНОМЕТРИЧЕСКАЯ МОДЕЛЬ «ПРЕДПЛЕЧЬЕ + КИСТЬ»
    // =========================================================================

    private static final class MotorStepOutput {
        final double deltaYaw;
        final double deltaPitch;

        MotorStepOutput(double deltaYaw, double deltaPitch) {
            this.deltaYaw = deltaYaw;
            this.deltaPitch = deltaPitch;
        }
    }

    private static final class DualActuatorMotorModel {
        private final Random random;
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;

        private double forearmVelYaw = 0.0;
        private double forearmVelPitch = 0.0;
        private double wristVelYaw = 0.0;
        private double wristVelPitch = 0.0;
        private double smoothedStiffnessScale = 1.0;

        private double ouCurvatureKappa = 0.12;
        private double ouCurveShapeAlpha = 0.45;
        private double ouSkewBeta = 0.34;

        DualActuatorMotorModel(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.random = random;
            this.config = config;
            this.persona = persona;
        }

        void reset() {
            this.forearmVelYaw = 0.0;
            this.forearmVelPitch = 0.0;
            this.wristVelYaw = 0.0;
            this.wristVelPitch = 0.0;
            this.smoothedStiffnessScale = 0.38;
            this.ouCurvatureKappa = this.persona.dominantHandSign
                    * this.config.gripProfile.orthogonalArcBase * this.persona.personalCurvatureScale;
            this.ouCurveShapeAlpha = this.random.nextDouble() * Math.PI * 0.5;
            this.ouSkewBeta = this.persona.personalSkewBeta;
        }

        void onImpulseEvent() {
            if (this.random.nextFloat() < 0.48F) {
                this.ouCurvatureKappa = -this.ouCurvatureKappa * (0.72 + 0.55 * this.random.nextDouble());
            }
        }

        MotorStepOutput step(double rawErrorYaw, double rawErrorPitch, float currentPitchDeg,
                             int ticksSinceAttack, int engagementTicks,
                             boolean drainActive, boolean deepDrain,
                             boolean inCorrectionPause, double gripTension,
                             CognitiveFatigueAndArousal cognitive,
                             NeuromuscularTremorSynthesizer tremor) {
            double rawTotalError = Math.hypot(rawErrorYaw, rawErrorPitch);

            double targetKappa = Math.signum(this.ouCurvatureKappa == 0.0 ? this.persona.dominantHandSign : this.ouCurvatureKappa)
                    * this.config.gripProfile.orthogonalArcBase * this.persona.personalCurvatureScale;
            this.ouCurvatureKappa = stepOU(this.ouCurvatureKappa - targetKappa, 0.13, 0.048) + targetKappa;
            this.ouCurvatureKappa = Mth.clamp(
                    this.ouCurvatureKappa,
                    -this.config.maxOrthogonalCurvature,
                    this.config.maxOrthogonalCurvature
            );
            this.ouCurveShapeAlpha = stepOU(this.ouCurveShapeAlpha, 0.11, 0.19);
            this.ouSkewBeta = Mth.clamp(
                    stepOU(this.ouSkewBeta - this.persona.personalSkewBeta, 0.16, 0.045) + this.persona.personalSkewBeta,
                    0.18,
                    0.48
            );

            double u = Mth.clamp(rawTotalError / this.config.baseReferenceErrorDeg, 0.06, 0.94);

            double effectiveErrorYaw = rawErrorYaw;
            double effectiveErrorPitch = rawErrorPitch;
            if (rawTotalError > 1.2) {
                double invLen = 1.0 / rawTotalError;
                double normalYaw = -rawErrorPitch * invLen;
                double normalPitch = rawErrorYaw * invLen;

                double archEnvelope = Math.sin(Math.PI * u);
                double shapeBlend = Math.cos(this.ouCurveShapeAlpha)
                        + 0.65 * Math.sin(this.ouCurveShapeAlpha) * Math.sin(2.0 * Math.PI * u);
                double orthogonalDeflection = this.ouCurvatureKappa * rawTotalError * archEnvelope * shapeBlend;

                effectiveErrorYaw += normalYaw * orthogonalDeflection;
                effectiveErrorPitch += normalPitch * orthogonalDeflection;
            }

            double totalError = Math.hypot(effectiveErrorYaw, effectiveErrorPitch);
            double forearmShare = Mth.clamp((totalError - 6.0) / 28.0, 0.18, 0.85);
            double wristShare = 1.0 - forearmShare;

            double modulatedPhase = Math.PI * u + this.ouSkewBeta * Math.sin(Math.PI * u);
            double asymmetricBell = Math.max(0.08, Math.sin(modulatedPhase));

            double directionalTurnGain = (rawErrorYaw < 0.0) ? this.persona.leftTurnGain : this.persona.rightTurnGain;

            double targetStiffness = 1.0;
            // Плавный разгон в первые 3 тика захвата цели, чтобы избежать резкого скачка ускорения
            if (engagementTicks <= 3) {
                targetStiffness *= (0.42 + 0.19 * engagementTicks);
            }
            if (ticksSinceAttack >= 1 && ticksSinceAttack <= 4) {
                targetStiffness *= (0.40 + 0.13 * ticksSinceAttack);
            }
            if (deepDrain) {
                targetStiffness *= 0.48;
            } else if (drainActive) {
                targetStiffness *= 0.62;
            }
            if (inCorrectionPause) {
                targetStiffness *= 0.35;
            }
            targetStiffness *= (1.0 - 0.18 * cognitive.getFatigueLevel());
            targetStiffness *= (1.0 + 0.09 * gripTension);

            this.smoothedStiffnessScale += (targetStiffness - this.smoothedStiffnessScale) * 0.40;

            double pitchRad = Math.toRadians(currentPitchDeg);
            double cosPitch = Math.max(0.45, Math.cos(pitchRad));
            double sphericalYawScale = 1.0 + 0.55 * ((1.0 / cosPitch) - 1.0);

            double omegaForearmYaw = (0.24 + 0.34 * asymmetricBell)
                    * this.config.gripProfile.forearmGain * this.persona.forearmOmegaBias
                    * directionalTurnGain * this.smoothedStiffnessScale * sphericalYawScale;
            double omegaForearmPitch = (0.20 + 0.28 * asymmetricBell)
                    * this.config.gripProfile.forearmGain * this.persona.forearmOmegaBias
                    * this.smoothedStiffnessScale;
            double zetaForearm = this.persona.dampingForearm;

            double omegaWristYaw = (0.42 + 0.38 * asymmetricBell)
                    * this.config.gripProfile.wristGain * this.persona.wristOmegaBias
                    * directionalTurnGain * this.smoothedStiffnessScale * sphericalYawScale;
            double omegaWristPitch = (0.36 + 0.32 * asymmetricBell)
                    * this.config.gripProfile.wristGain * this.persona.wristOmegaBias
                    * this.smoothedStiffnessScale;
            double zetaWrist = this.persona.dampingWrist;

            double errForearmYaw = effectiveErrorYaw * forearmShare;
            double errForearmPitch = effectiveErrorPitch * forearmShare;
            double accForearmYaw = (omegaForearmYaw * omegaForearmYaw * errForearmYaw)
                    - (2.0 * zetaForearm * omegaForearmYaw * this.forearmVelYaw);
            double accForearmPitch = (omegaForearmPitch * omegaForearmPitch * errForearmPitch)
                    - (2.0 * zetaForearm * omegaForearmPitch * this.forearmVelPitch);

            double errWristYaw = effectiveErrorYaw * wristShare;
            double errWristPitch = effectiveErrorPitch * wristShare;
            double accWristYaw = (omegaWristYaw * omegaWristYaw * errWristYaw)
                    - (2.0 * zetaWrist * omegaWristYaw * this.wristVelYaw);
            double accWristPitch = (omegaWristPitch * omegaWristPitch * errWristPitch)
                    - (2.0 * zetaWrist * omegaWristPitch * this.wristVelPitch);

            double effortYaw = Math.abs(accForearmYaw + accWristYaw);
            double effortPitch = Math.abs(accForearmPitch + accWristPitch);
            double motorNoiseYaw = this.random.nextGaussian()
                    * (this.config.signalNoiseCoefficient * effortYaw + 0.014);
            double motorNoisePitch = this.random.nextGaussian()
                    * (this.config.signalNoiseCoefficient * effortPitch + 0.011);

            this.forearmVelYaw += accForearmYaw;
            this.forearmVelPitch += accForearmPitch;
            this.wristVelYaw += accWristYaw + motorNoiseYaw;
            this.wristVelPitch += accWristPitch + motorNoisePitch;

            double combinedYaw = this.forearmVelYaw + this.wristVelYaw + tremor.getYawTremor();
            double combinedPitch = this.forearmVelPitch + this.wristVelPitch + tremor.getPitchTremor();

            double wristArcPitch = -combinedYaw * this.persona.dominantHandSign
                    * this.config.gripProfile.wristArcCurvature * Math.sin(asymmetricBell * Math.PI * 0.5);
            combinedPitch += wristArcPitch;

            combinedYaw = Mth.clamp(combinedYaw, -this.config.maxYawSpeedDegPerTick, this.config.maxYawSpeedDegPerTick);
            combinedPitch = Mth.clamp(combinedPitch, -this.config.maxPitchSpeedDegPerTick, this.config.maxPitchSpeedDegPerTick);

            return new MotorStepOutput(combinedYaw, combinedPitch);
        }

        MotorStepOutput stepIdle(NeuromuscularTremorSynthesizer tremor) {
            this.forearmVelYaw *= 0.52;
            this.forearmVelPitch *= 0.52;
            this.wristVelYaw *= 0.44;
            this.wristVelPitch *= 0.44;
            this.smoothedStiffnessScale += (1.0 - this.smoothedStiffnessScale) * 0.25;

            double dy = this.forearmVelYaw + this.wristVelYaw + tremor.getYawTremor() * 0.45;
            double dp = this.forearmVelPitch + this.wristVelPitch + tremor.getPitchTremor() * 0.45;
            return new MotorStepOutput(dy, dp);
        }

        double getCombinedYawVelocity() {
            return this.forearmVelYaw + this.wristVelYaw;
        }

        private double stepOU(double current, double theta, double sigma) {
            double decay = Math.exp(-theta);
            double diff = sigma * Math.sqrt((1.0 - decay * decay) / (2.0 * theta));
            return current * decay + diff * this.random.nextGaussian();
        }
    }

    // =========================================================================
    // 9. МНОГОПОЛОСНЫЙ НЕЙРОМЫШЕЧНЫЙ ТРЕМОР (OU + ГАРМОНИКА 9 ГЦ + PINK 1/f)
    // =========================================================================

    private static final class NeuromuscularTremorSynthesizer {
        private final Random random;
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;

        private final VossMcCartneyPinkNoise pinkYaw;
        private final VossMcCartneyPinkNoise pinkPitch;

        private double slowDriftYaw = 0.0;
        private double slowDriftPitch = 0.0;
        private double fastTremorYaw = 0.0;
        private double fastTremorPitch = 0.0;
        private double pinkComponentYaw = 0.0;
        private double pinkComponentPitch = 0.0;
        private double tremorPhaseRad = 0.0;
        private double tremorFreqHz = 9.4;

        NeuromuscularTremorSynthesizer(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.random = random;
            this.config = config;
            this.persona = persona;
            this.pinkYaw = new VossMcCartneyPinkNoise(random);
            this.pinkPitch = new VossMcCartneyPinkNoise(random);
        }

        void reset() {
            this.pinkYaw.reset();
            this.pinkPitch.reset();
            this.slowDriftYaw = 0.0;
            this.slowDriftPitch = 0.0;
            this.fastTremorYaw = 0.0;
            this.fastTremorPitch = 0.0;
            this.pinkComponentYaw = 0.0;
            this.pinkComponentPitch = 0.0;
            this.tremorPhaseRad = this.random.nextDouble() * Math.PI * 2.0;
            this.tremorFreqHz = this.persona.personalTremorBaseHz;
        }

        void step(double gripTension, double fatigueLevel, double angularErrorDeg) {
            this.tremorFreqHz = Mth.clamp(
                    this.tremorFreqHz + this.random.nextGaussian() * 0.20,
                    8.0,
                    11.4
            );
            this.tremorPhaseRad += 2.0 * Math.PI * this.tremorFreqHz * 0.05;
            if (this.tremorPhaseRad > Math.PI * 2.0) {
                this.tremorPhaseRad -= Math.PI * 2.0;
            }

            double proximityAtten = (angularErrorDeg > 0.0 && angularErrorDeg < 1.2)
                    ? (0.68 + 0.26 * (angularErrorDeg / 1.2))
                    : 1.0;

            double amplitudeScale = (0.75 + 0.55 * gripTension + 0.42 * fatigueLevel) * proximityAtten;

            this.slowDriftYaw = stepOU(this.slowDriftYaw, 0.24, 0.085 * amplitudeScale);
            this.slowDriftPitch = stepOU(this.slowDriftPitch, 0.26, 0.075 * amplitudeScale);

            double targetPinkYaw = this.pinkYaw.nextSample()
                    * this.config.pinkTremorAmplitudeDeg * this.persona.personalPinkNoiseScale * amplitudeScale;
            double targetPinkPitch = this.pinkPitch.nextSample()
                    * this.config.pinkTremorAmplitudeDeg * 0.82 * this.persona.personalPinkNoiseScale * amplitudeScale;
            this.pinkComponentYaw += (targetPinkYaw - this.pinkComponentYaw) * 0.55;
            this.pinkComponentPitch += (targetPinkPitch - this.pinkComponentPitch) * 0.55;

            double sharedBurst = this.random.nextGaussian();
            this.fastTremorYaw = stepOU(this.fastTremorYaw, 0.78, 0.125 * amplitudeScale)
                    + Math.sin(this.tremorPhaseRad) * 0.032 * amplitudeScale;
            this.fastTremorPitch = stepOU(this.fastTremorPitch, 0.80, 0.098 * amplitudeScale)
                    + Math.cos(this.tremorPhaseRad * 0.97) * 0.026 * amplitudeScale
                    + sharedBurst * 0.020 * amplitudeScale;
        }

        double getYawTremor() {
            return this.slowDriftYaw + this.fastTremorYaw + this.pinkComponentYaw;
        }

        double getPitchTremor() {
            return this.slowDriftPitch + this.fastTremorPitch + this.pinkComponentPitch;
        }

        private double stepOU(double current, double theta, double sigma) {
            double decay = Math.exp(-theta);
            double diffusion = sigma * Math.sqrt((1.0 - decay * decay) / (2.0 * theta));
            return current * decay + diffusion * this.random.nextGaussian();
        }
    }

    // =========================================================================
    // 10. КИНЕМАТИКА КЛИКА, НАПРЯЖЕНИЕ ХВАТА И ФЛИНЧ ОТ УРОНА
    // =========================================================================

    private static final class ClickKinematicsAndRecoil {
        private final Random random;
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;

        private double gripTension = 0.25;
        private boolean preClickTension = false;

        private double pendingImpulseYaw = 0.0;
        private double pendingImpulsePitch = 0.0;

        private double recoilReturnYaw = 0.0;
        private double recoilReturnPitch = 0.0;

        private int lastObservedHurtTime = 0;

        ClickKinematicsAndRecoil(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.random = random;
            this.config = config;
            this.persona = persona;
        }

        void reset() {
            this.gripTension = 0.25;
            this.preClickTension = false;
            this.pendingImpulseYaw = 0.0;
            this.pendingImpulsePitch = 0.0;
            this.recoilReturnYaw = 0.0;
            this.recoilReturnPitch = 0.0;
            this.lastObservedHurtTime = 0;
        }

        void setPreClickTension(boolean imminent) {
            this.preClickTension = imminent;
        }

        void tick(LocalPlayer player, int ticksSinceAttack) {
            double targetTension = this.preClickTension ? 0.78 : 0.25;
            if (ticksSinceAttack <= 2) {
                targetTension = 0.95;
            } else if (ticksSinceAttack <= 6) {
                targetTension = 0.45;
            }
            this.gripTension += (targetTension - this.gripTension) * 0.35;

            int currentHurtTime = player.hurtTime;
            if (currentHurtTime > this.lastObservedHurtTime && currentHurtTime >= 8) {
                double flinchYaw = this.random.nextGaussian() * 0.58;
                double flinchPitch = -0.35 - Math.abs(this.random.nextGaussian()) * 0.48;
                this.pendingImpulseYaw += flinchYaw;
                this.pendingImpulsePitch += flinchPitch;
                this.recoilReturnYaw -= flinchYaw * 0.45;
                this.recoilReturnPitch -= flinchPitch * 0.45;
            }
            this.lastObservedHurtTime = currentHurtTime;

            if (Math.abs(this.recoilReturnYaw) > 1.0E-4 || Math.abs(this.recoilReturnPitch) > 1.0E-4) {
                double stepY = this.recoilReturnYaw * 0.38;
                double stepP = this.recoilReturnPitch * 0.38;
                this.pendingImpulseYaw += stepY;
                this.pendingImpulsePitch += stepP;
                this.recoilReturnYaw -= stepY;
                this.recoilReturnPitch -= stepP;
            }
        }

        void onMouseClickDown(double currentYawVelocity) {
            double scale = this.persona.personalClickKickScale;
            double yawKick = (this.config.clickImpulseYawDeg * scale * (0.55 + 0.9 * this.random.nextDouble()))
                    + Math.signum(currentYawVelocity) * 0.14;
            double pitchKick = this.config.clickImpulsePitchDeg * scale * (0.45 + 0.95 * this.random.nextDouble());

            this.pendingImpulseYaw += yawKick;
            this.pendingImpulsePitch += pitchKick;

            this.recoilReturnYaw -= yawKick * 0.52;
            this.recoilReturnPitch -= pitchKick * 0.48;
        }

        double consumeImpulseYaw() {
            double out = this.pendingImpulseYaw;
            this.pendingImpulseYaw = 0.0;
            return out;
        }

        double consumeImpulsePitch() {
            double out = this.pendingImpulsePitch;
            this.pendingImpulsePitch = 0.0;
            return out;
        }

        double getCurrentGripTension() {
            return this.gripTension;
        }
    }

    // =========================================================================
    // 11. КОГНИТИВНОЕ СОСТОЯНИЕ: АДРЕНАЛИН И УТОМЛЕНИЕ
    // =========================================================================

    private static final class CognitiveFatigueAndArousal {
        private final Random random;

        private int continuousCombatTicks = 0;
        private double fatigueLevel = 0.0;
        private double arousalLevel = 0.3;
        private int microAttentionLapseTicks = 0;

        CognitiveFatigueAndArousal(Random random) {
            this.random = random;
        }

        void reset() {
            this.continuousCombatTicks = 0;
            this.fatigueLevel = 0.0;
            this.arousalLevel = 0.3;
            this.microAttentionLapseTicks = 0;
        }

        void tick(boolean inCombat, int ticksSinceAttack) {
            if (this.microAttentionLapseTicks > 0) {
                this.microAttentionLapseTicks--;
            }

            if (inCombat) {
                this.continuousCombatTicks++;
                if (this.continuousCombatTicks > 240) {
                    this.fatigueLevel = Math.min(1.0, this.fatigueLevel + 0.00095);
                }
                if (this.continuousCombatTicks > 200 && this.microAttentionLapseTicks == 0
                        && ticksSinceAttack >= 6 && this.random.nextFloat() < 0.007F) {
                    this.microAttentionLapseTicks = 1 + this.random.nextInt(2);
                }
                this.arousalLevel = Math.max(0.25, this.arousalLevel - 0.004);
            } else {
                this.continuousCombatTicks = Math.max(0, this.continuousCombatTicks - 3);
                this.fatigueLevel = Math.max(0.0, this.fatigueLevel - 0.003);
                this.arousalLevel = Math.max(0.20, this.arousalLevel - 0.01);
            }
        }

        void onSuccessfulHit() {
            this.arousalLevel = Math.min(1.0, this.arousalLevel + 0.12);
        }

        double getFatigueLevel() {
            return this.fatigueLevel;
        }

        boolean isInMicroAttentionLapse() {
            return this.microAttentionLapseTicks > 0;
        }
    }

    // =========================================================================
    // 12. ЭМУЛЯТОР СЕНСОРА МЫШИ (ТОЧНЫЙ MINECRAFT GCD + СТАТИЧЕСКОЕ ТРЕНИЕ)
    // =========================================================================

    private static final class QuantizedMouseDelta {
        final double deltaYaw;
        final double deltaPitch;

        QuantizedMouseDelta(double deltaYaw, double deltaPitch) {
            this.deltaYaw = deltaYaw;
            this.deltaPitch = deltaPitch;
        }
    }

    private static final class MouseSensorEmulator {
        private final Random random;
        private final BiomechanicalConfig config;

        private double remainderYaw = 0.0;
        private double remainderPitch = 0.0;

        private double usbBoundaryCarryYaw = 0.0;
        private double usbBoundaryCarryPitch = 0.0;

        MouseSensorEmulator(Random random, BiomechanicalConfig config) {
            this.random = random;
            this.config = config;
        }

        void reset() {
            this.remainderYaw = 0.0;
            this.remainderPitch = 0.0;
            this.usbBoundaryCarryYaw = 0.0;
            this.usbBoundaryCarryPitch = 0.0;
        }

        QuantizedMouseDelta quantize(double rawDeltaYaw, double rawDeltaPitch, double angularErrorDeg) {
            double gcd = computeMinecraftGcdStep();

            double boundaryLeak = 0.015 + this.random.nextDouble() * 0.028;
            double effectiveYaw = rawDeltaYaw * (1.0 - boundaryLeak) + this.usbBoundaryCarryYaw;
            double effectivePitch = rawDeltaPitch * (1.0 - boundaryLeak) + this.usbBoundaryCarryPitch;
            this.usbBoundaryCarryYaw = rawDeltaYaw * boundaryLeak;
            this.usbBoundaryCarryPitch = rawDeltaPitch * boundaryLeak;

            double staticThreshold = gcd * this.config.staticFrictionGcdRatio;
            if (angularErrorDeg < 2.6 && Math.abs(effectiveYaw) < staticThreshold) {
                this.remainderYaw += effectiveYaw;
                effectiveYaw = 0.0;
            }
            if (angularErrorDeg < 2.6 && Math.abs(effectivePitch) < staticThreshold) {
                this.remainderPitch += effectivePitch;
                effectivePitch = 0.0;
            }

            double totalYaw = effectiveYaw + this.remainderYaw;
            double totalPitch = effectivePitch + this.remainderPitch;

            long countsYaw = Math.round(totalYaw / gcd);
            long countsPitch = Math.round(totalPitch / gcd);

            double quantizedYaw = countsYaw * gcd;
            double quantizedPitch = countsPitch * gcd;

            this.remainderYaw = totalYaw - quantizedYaw;
            this.remainderPitch = totalPitch - quantizedPitch;

            return new QuantizedMouseDelta(quantizedYaw, quantizedPitch);
        }

        private double computeMinecraftGcdStep() {
            double sensitivity = 0.5;
            if (MinecraftAccess.MINECRAFT.options != null && MinecraftAccess.MINECRAFT.options.sensitivity() != null) {
                sensitivity = MinecraftAccess.MINECRAFT.options.sensitivity().get();
            }
            double f = sensitivity * 0.6 + 0.2;
            return f * f * f * 1.2;
        }
    }

    // =========================================================================
    // 13. ОНЛАЙН-АУДИТОР 32-ТИКОВОГО ОКНА И ПОВТОРЯЕМОСТИ AIM+
    // =========================================================================

    private static final class ShardWindowSelfAuditor {
        private static final int WINDOW_SIZE = 32;

        private final double[] deltaYawWin = new double[WINDOW_SIZE];
        private final double[] deltaPitchWin = new double[WINDOW_SIZE];
        private final boolean[] attackWin = new boolean[WINDOW_SIZE];
        private final int[] ticksSinceAttackWin = new int[WINDOW_SIZE];
        private final double[] accelYawWin = new double[WINDOW_SIZE];
        private final double[] accelPitchWin = new double[WINDOW_SIZE];
        private final boolean[] strafeReversalWin = new boolean[WINDOW_SIZE];

        private final double[] sessionMeanSpeedHist = new double[8];
        private final double[] sessionPitchRatioHist = new double[8];
        private int histCursor = 0;
        private int histCount = 0;
        private int evalStrideCounter = 0;

        private int writeIdx = 0;
        private int filled = 0;
        private double prevDeltaYaw = 0.0;
        private double prevDeltaPitch = 0.0;
        private double rollingSuspicionRisk = 0.0;

        void reset() {
            Arrays.fill(this.deltaYawWin, 0.0);
            Arrays.fill(this.deltaPitchWin, 0.0);
            Arrays.fill(this.attackWin, false);
            Arrays.fill(this.ticksSinceAttackWin, 255);
            Arrays.fill(this.accelYawWin, 0.0);
            Arrays.fill(this.accelPitchWin, 0.0);
            Arrays.fill(this.strafeReversalWin, false);
            Arrays.fill(this.sessionMeanSpeedHist, 0.0);
            Arrays.fill(this.sessionPitchRatioHist, 0.0);
            this.histCursor = 0;
            this.histCount = 0;
            this.evalStrideCounter = 0;
            this.writeIdx = 0;
            this.filled = 0;
            this.prevDeltaYaw = 0.0;
            this.prevDeltaPitch = 0.0;
            this.rollingSuspicionRisk = 0.0;
        }

        void pushTick(double deltaYaw, double deltaPitch, boolean attackThisTick,
                      int ticksSinceAttack, boolean strafeReversal) {
            double accelYaw = deltaYaw - this.prevDeltaYaw;
            double accelPitch = deltaPitch - this.prevDeltaPitch;
            this.prevDeltaYaw = deltaYaw;
            this.prevDeltaPitch = deltaPitch;

            this.deltaYawWin[this.writeIdx] = deltaYaw;
            this.deltaPitchWin[this.writeIdx] = deltaPitch;
            this.attackWin[this.writeIdx] = attackThisTick;
            this.ticksSinceAttackWin[this.writeIdx] = ticksSinceAttack;
            this.accelYawWin[this.writeIdx] = accelYaw;
            this.accelPitchWin[this.writeIdx] = accelPitch;
            this.strafeReversalWin[this.writeIdx] = strafeReversal;

            this.writeIdx = (this.writeIdx + 1) % WINDOW_SIZE;
            if (this.filled < WINDOW_SIZE) {
                this.filled++;
            }

            if (this.filled == WINDOW_SIZE) {
                evaluateWindowInvariants();
            }
        }

        void markAttackOnLastTick() {
            if (this.filled == 0) {
                return;
            }
            int lastIdx = (this.writeIdx - 1 + WINDOW_SIZE) % WINDOW_SIZE;
            this.attackWin[lastIdx] = true;
            this.ticksSinceAttackWin[lastIdx] = 0;
        }

        double getRollingSuspicionRisk() {
            return this.rollingSuspicionRisk;
        }

        private void evaluateWindowInvariants() {
            double risk = 0.0;

            int attackCount = 0;
            double preHitSpeedSum = 0.0;
            double postHitSpeedSum = 0.0;
            int postHitSamples = 0;

            double yawAbsSum = 0.0;
            double pitchAbsSum = 0.0;
            int instantReversalsOnStrafe = 0;
            int accelSignFlips = 0;

            for (int i = 0; i < WINDOW_SIZE; i++) {
                int idx = (this.writeIdx + i) % WINDOW_SIZE;
                double dy = Math.abs(this.deltaYawWin[idx]);
                double dp = Math.abs(this.deltaPitchWin[idx]);
                yawAbsSum += dy;
                pitchAbsSum += dp;

                if (i > 0) {
                    int prevIdx = (this.writeIdx + i - 1) % WINDOW_SIZE;
                    if (this.accelYawWin[idx] * this.accelYawWin[prevIdx] < -0.25) {
                        accelSignFlips++;
                    }
                    if (this.strafeReversalWin[idx] && this.deltaYawWin[idx] * this.deltaYawWin[prevIdx] < -1.5) {
                        instantReversalsOnStrafe++;
                    }
                }

                if (this.attackWin[idx]) {
                    attackCount++;
                    for (int k = 1; k <= 2 && (i - k) >= 0; k++) {
                        int preIdx = (this.writeIdx + i - k) % WINDOW_SIZE;
                        preHitSpeedSum += Math.abs(this.deltaYawWin[preIdx]);
                    }
                    for (int k = 1; k <= 3 && (i + k) < WINDOW_SIZE; k++) {
                        int postIdx = (this.writeIdx + i + k) % WINDOW_SIZE;
                        postHitSpeedSum += Math.abs(this.deltaYawWin[postIdx]);
                        postHitSamples++;
                    }
                }
            }

            if (attackCount > 0 && preHitSpeedSum > 2.0 && postHitSamples > 0) {
                double retentionRatio = (postHitSpeedSum / postHitSamples) / (preHitSpeedSum / (attackCount * 2.0));
                if (retentionRatio < 0.28) {
                    risk += 0.34;
                }
            }

            double pitchRatio = yawAbsSum > 1.0 ? (pitchAbsSum / yawAbsSum) : 0.2;
            if (yawAbsSum > 24.0 && pitchRatio < 0.04) {
                risk += 0.28;
            }

            if (instantReversalsOnStrafe >= 2) {
                risk += 0.30;
            }

            if (accelSignFlips >= 22) {
                risk += 0.26;
            }

            if (attackCount >= 4) {
                risk += 0.22;
            }

            this.evalStrideCounter++;
            if (attackCount > 0 && this.evalStrideCounter % 16 == 0) {
                double meanSpeed = yawAbsSum / WINDOW_SIZE;
                this.sessionMeanSpeedHist[this.histCursor] = meanSpeed;
                this.sessionPitchRatioHist[this.histCursor] = pitchRatio;
                this.histCursor = (this.histCursor + 1) % 8;
                if (this.histCount < 8) {
                    this.histCount++;
                }

                if (this.histCount >= 6) {
                    double speedVar = computeVariance(this.sessionMeanSpeedHist, this.histCount);
                    double ratioVar = computeVariance(this.sessionPitchRatioHist, this.histCount);
                    if (speedVar < 0.22 && ratioVar < 0.0018) {
                        risk += 0.36;
                    }
                }
            }

            double clampedRisk = Mth.clamp(risk, 0.0, 1.0);
            this.rollingSuspicionRisk = this.rollingSuspicionRisk * 0.72 + clampedRisk * 0.28;
        }

        private static double computeVariance(double[] arr, int n) {
            double sum = 0.0;
            for (int i = 0; i < n; i++) {
                sum += arr[i];
            }
            double mean = sum / n;
            double sq = 0.0;
            for (int i = 0; i < n; i++) {
                double d = arr[i] - mean;
                sq += d * d;
            }
            return sq / n;
        }
    }
}
