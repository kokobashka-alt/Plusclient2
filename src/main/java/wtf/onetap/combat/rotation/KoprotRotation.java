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
 * koprot (v3.1 Unified Single-File Engine: Stroke-and-Coast + Minimum-Jerk +
 * Continuous AR(2) Tremor with Boundary Reflection + Speed-Coupled AABB Drift + Post-GCD Raycast)
 *
 * Полностью автономный однофайловый класс ротации без вспомогательных файлов:
 * 1. Непрерывный широкополосный AR(2)-тремор с мягким отражением от границ коридора
 *    (не обнуляется на хитбоксе и в тик удара, без синусоидальных пиков в FFT).
 * 2. Моторика 3-го порядка (Minimum-Jerk) с разной жёсткостью на хитбоксе и при довороте,
 *    ограничением рывка (jerk), инерцией сопровождения (follow-through) и микро-перелётами.
 * 3. Импульсно-паузовая кинематика (Stroke-and-Coast) + вертикальный deadband по Pitch.
 * 4. Анатомический мультипоинт корпуса с непрерывным дрейфом точки от скорости цели
 *    и фильтрацией вертикальных прыжков.
 * 5. Квантование под сетку чувствительности мыши (GCD) + raycast по внутреннему контуру AABB
 *    и вариативная задержка реакции клика 0..1 тик.
 */
public class KoprotRotation {

    // =========================================================================
    // 0. ШИРОКОПОЛОСНЫЙ АВТОРЕГРЕССИОННЫЙ ПРОЦЕСС AR(2) С ОТРАЖЕНИЕМ ГРАНИЦ
    // =========================================================================

    private static final class DampedAR2Process {
        private final Random random;
        private double phi1;
        private double phi2;
        private double sigma;
        private double x1 = 0.0;
        private double x2 = 0.0;

        DampedAR2Process(Random random, double phi1, double phi2, double sigma) {
            this.random = random;
            this.phi1 = phi1;
            this.phi2 = phi2;
            this.sigma = sigma;
        }

        void configure(double phi1, double phi2, double sigma) {
            this.phi1 = phi1;
            this.phi2 = phi2;
            this.sigma = sigma;
        }

        void reset() {
            this.x1 = 0.0;
            this.x2 = 0.0;
        }

        double next(double scale) {
            double stepSigma = this.sigma * scale;
            double eps = this.random.nextGaussian() * stepSigma;
            double maxBound = Math.max(0.045, stepSigma * 3.8);

            // Мягкое отражение инновации к центру при приближении к границе коридора
            double predicted = this.phi1 * this.x1 + this.phi2 * this.x2;
            if (Math.abs(predicted + eps) > maxBound) {
                eps = -Math.copySign(Math.abs(eps), predicted);
            }

            double nextVal = Mth.clamp(predicted + eps, -maxBound, maxBound);
            this.x2 = this.x1;
            this.x1 = nextVal;
            return nextVal;
        }
    }

    // =========================================================================
    // 1. КОНФИГУРАЦИЯ ПРОФИЛЯ ХВАТА
    // =========================================================================

    public enum GripProfile {
        /** 1 Баланс: универсальный хват (Claw/Palm) */
        HYBRID_BALANCED(1.00, 1.00, 0.022, 3.1, 5.4, 3, 4),
        /** 2 Коготь: быстрый хват для плотных стрейфов */
        CLAW_AGGRESSIVE(1.12, 1.14, 0.028, 2.6, 4.6, 3, 4),
        /** 3 Ладонь: спокойный тяжёлый хват с длинными паузами фиксации */
        PALM_RELAXED(0.87, 0.84, 0.016, 3.7, 6.3, 3, 5);

        final double forearmGain;
        final double wristGain;
        final double wristCrossCoupling;
        final double yawReacquireThresholdDeg;
        final double pitchDeadbandDeg;
        final int minReactionTicks;
        final int maxReactionTicks;

        GripProfile(double forearmGain, double wristGain, double wristCrossCoupling,
                    double yawReacquireThresholdDeg, double pitchDeadbandDeg,
                    int minReactionTicks, int maxReactionTicks) {
            this.forearmGain = forearmGain;
            this.wristGain = wristGain;
            this.wristCrossCoupling = wristCrossCoupling;
            this.yawReacquireThresholdDeg = yawReacquireThresholdDeg;
            this.pitchDeadbandDeg = pitchDeadbandDeg;
            this.minReactionTicks = minReactionTicks;
            this.maxReactionTicks = maxReactionTicks;
        }
    }

    public static final class BiomechanicalConfig {
        public GripProfile gripProfile = GripProfile.HYBRID_BALANCED;
        public double maxYawSpeedDegPerTick = 25.5;
        public double maxPitchSpeedDegPerTick = 16.5;
        public double maxYawJerkDegPerTick3 = 7.8;
        public double maxPitchJerkDegPerTick3 = 5.2;
        public double signalNoiseCoefficient = 0.038;
        public double clickImpulseYawDeg = 0.19;
        public double clickImpulsePitchDeg = 0.24;
        public double auditRiskDrainThreshold = 0.56;
        public int minDrainIntervalHits = 6;
        public int maxDrainIntervalHits = 11;
        public double overshootProbability = 0.21;
        public double undershootProbability = 0.18;
        public double arTremorSigmaDeg = 0.038;
        public double hitboxSafeInsetBlocks = 0.015;
    }

    // =========================================================================
    // 2. МЕДЛЕННО ДРЕЙФУЮЩИЙ БИОПРОФИЛЬ СЕССИИ (МАСШТАБ МИНУТ)
    // =========================================================================

    private static final class SessionBioPersona {
        double dominantHandSign = 1.0;
        double leftTurnGain = 1.0;
        double rightTurnGain = 1.0;
        double forearmGainBias = 1.0;
        double wristGainBias = 1.0;
        double preferredElevationBias = 0.0;
        double preferredAzimuthBias = 0.0;
        double personalArcCurvature = 0.09;
        double personalCoastScale = 1.0;
        double personalPitchDeadbandScale = 1.0;
        double personalClickKickScale = 1.0;
        double arPhi1 = 0.56;
        double arPhi2 = -0.18;
        int sessionTicks = 0;

        void randomize(Random rng) {
            this.dominantHandSign = rng.nextFloat() < 0.85F ? 1.0 : -1.0;
            double handAsymmetry = 0.05 + rng.nextDouble() * 0.07;
            if (this.dominantHandSign > 0) {
                this.leftTurnGain = 1.0 + handAsymmetry * 0.5;
                this.rightTurnGain = 1.0 - handAsymmetry * 0.5;
            } else {
                this.leftTurnGain = 1.0 - handAsymmetry * 0.5;
                this.rightTurnGain = 1.0 + handAsymmetry * 0.5;
            }

            this.forearmGainBias = 0.92 + rng.nextDouble() * 0.16;
            this.wristGainBias = 0.91 + rng.nextDouble() * 0.18;
            this.preferredElevationBias = -0.06 + rng.nextDouble() * 0.22;
            this.preferredAzimuthBias = -0.18 + rng.nextDouble() * 0.36;
            this.personalArcCurvature = this.dominantHandSign * (0.05 + rng.nextDouble() * 0.08);
            this.personalCoastScale = 0.86 + rng.nextDouble() * 0.30;
            this.personalPitchDeadbandScale = 0.85 + rng.nextDouble() * 0.32;
            this.personalClickKickScale = 0.72 + rng.nextDouble() * 0.48;
            this.arPhi1 = 0.48 + rng.nextDouble() * 0.16;
            this.arPhi2 = -(0.12 + rng.nextDouble() * 0.12);
            this.sessionTicks = 0;
        }

        void driftSlowly(Random rng) {
            this.sessionTicks++;
            if (this.sessionTicks % 160 == 0) {
                this.forearmGainBias = Mth.clamp(this.forearmGainBias + rng.nextGaussian() * 0.015, 0.88, 1.12);
                this.wristGainBias = Mth.clamp(this.wristGainBias + rng.nextGaussian() * 0.016, 0.87, 1.14);
                this.preferredElevationBias = Mth.clamp(this.preferredElevationBias + rng.nextGaussian() * 0.025, -0.16, 0.22);
                this.preferredAzimuthBias = Mth.clamp(this.preferredAzimuthBias + rng.nextGaussian() * 0.030, -0.26, 0.26);
                this.personalCoastScale = Mth.clamp(this.personalCoastScale + rng.nextGaussian() * 0.03, 0.80, 1.24);
                this.personalPitchDeadbandScale = Mth.clamp(this.personalPitchDeadbandScale + rng.nextGaussian() * 0.035, 0.80, 1.25);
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
    private final TorsoMultipointSelector multipointSelector;
    private final FixationCoastController fixationController;
    private final OvershootCorrectionController overshootController;
    private final MinimumJerkMotorController motorController;
    private final BroadbandARTremorGenerator tremorGenerator;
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
    private int ticksOnTarget = 0;
    private int ticksSinceLeftTarget = 99;
    private int requiredConfirmTicks = 0;
    private int pendingClickJitterTicks = -1;
    private int totalHitsInEngagement = 0;
    private int nextPlannedDrainHit = 7;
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
        this.persona.randomize(this.random);

        this.perceptionBuffer = new VisuomotorPerceptionBuffer(this.random, this.config);
        this.multipointSelector = new TorsoMultipointSelector(this.random, this.persona);
        this.fixationController = new FixationCoastController(this.random, this.config, this.persona);
        this.overshootController = new OvershootCorrectionController(this.random, this.config, this.persona);
        this.motorController = new MinimumJerkMotorController(this.random, this.config, this.persona);
        this.tremorGenerator = new BroadbandARTremorGenerator(this.random, this.config, this.persona);
        this.clickKinematics = new ClickKinematicsAndRecoil(this.random, this.config, this.persona);
        this.cognitiveState = new CognitiveFatigueAndArousal(this.random);
        this.sensorEmulator = new MouseSensorEmulator(this.random);
        this.selfAuditor = new ShardWindowSelfAuditor();
    }

    public void reset() {
        this.initialized = false;
        this.lastAppliedDeltaYaw = 0.0;
        this.lastAppliedDeltaPitch = 0.0;
        this.ticksSinceAttack = 255;
        this.engagementTicks = 0;
        this.ticksOnTarget = 0;
        this.ticksSinceLeftTarget = 99;
        this.requiredConfirmTicks = 0;
        this.pendingClickJitterTicks = -1;
        this.totalHitsInEngagement = 0;
        this.nextPlannedDrainHit = this.config.minDrainIntervalHits
                + this.random.nextInt(Math.max(1, this.config.maxDrainIntervalHits - this.config.minDrainIntervalHits + 1));
        this.bufferDrainTicksRemaining = 0;
        this.deepSessionDrainMode = false;
        this.attackPerformedThisTick = false;
        this.disengageTicksRemaining = 0;
        this.lastHadTarget = false;

        this.persona.randomize(this.random);
        this.perceptionBuffer.reset();
        this.multipointSelector.reset();
        this.fixationController.reset();
        this.overshootController.reset();
        this.motorController.reset();
        this.tremorGenerator.reset();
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
            this.ticksOnTarget = 0;
            this.ticksSinceLeftTarget = 99;
            this.pendingClickJitterTicks = -1;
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
            this.ticksOnTarget = 0;
            this.ticksSinceLeftTarget = 99;
            this.pendingClickJitterTicks = -1;
            this.fixationController.reset();
            if (this.ticksSinceAttack > 120) {
                this.persona.randomize(this.random);
                this.multipointSelector.reset();
                this.overshootController.reset();
                this.motorController.reset();
                this.tremorGenerator.reset();
            }
        }
        this.lastHadTarget = true;
        this.engagementTicks++;

        // 1. Зрительно-моторная задержка восприятия цели и положения игрока
        this.perceptionBuffer.observeTarget(player, target, this.cognitiveState);
        Vec3 perceivedOrigin = this.perceptionBuffer.getPerceivedTargetOrigin(target);
        AABB perceivedBox = this.perceptionBuffer.getPerceivedBoundingBox(target, perceivedOrigin);
        double laggedFacingYawRad = this.perceptionBuffer.getPerceivedFacingYawRad(player, perceivedBox);
        double targetHorizSpeed = this.perceptionBuffer.getObservedHorizontalSpeed();

        // 2. Выбор анатомической точки на корпусе с непрерывным дрейфом от скорости цели
        boolean drainActive = isBufferDrainActive();
        Vec3 aimPoint = this.multipointSelector.computeAimPoint(
                player,
                target,
                perceivedBox,
                laggedFacingYawRad,
                targetHorizSpeed,
                this.currentYaw,
                this.currentPitch,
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

        // 3. Проверка наведения на внутренний контур хитбокса до шага доводки
        boolean onRealHitboxBeforeStep = isCrosshairOnTarget(target, 6.0);

        // 4. Контроллер импульсов и естественных пауз фиксации (Stroke-and-Coast)
        CoastDecision coast = this.fixationController.evaluate(
                baseErrorYaw,
                baseErrorPitch,
                onRealHitboxBeforeStep,
                this.perceptionBuffer.wasRecentStrafeReversal(),
                drainActive,
                this.cognitiveState
        );

        if (coast.isCoasting) {
            this.motorController.decayDuringCoast();
            this.tremorGenerator.decayDuringCoast();

            double impulseY = this.clickKinematics.consumeImpulseYaw();
            double impulseP = this.clickKinematics.consumeImpulsePitch();
            if (Math.abs(impulseY) > 1.0E-4 || Math.abs(impulseP) > 1.0E-4) {
                QuantizedMouseDelta qClick = this.sensorEmulator.quantize(impulseY, impulseP, true);
                this.currentYaw += (float) qClick.deltaYaw;
                this.currentPitch = Mth.clamp(this.currentPitch + (float) qClick.deltaPitch, -89.8F, 89.8F);
                this.lastAppliedDeltaYaw = qClick.deltaYaw;
                this.lastAppliedDeltaPitch = qClick.deltaPitch;
            } else {
                this.sensorEmulator.decayRemainders();
                this.lastAppliedDeltaYaw = 0.0;
                this.lastAppliedDeltaPitch = 0.0;
            }

            updateHitboxTrackingState(isCrosshairOnTarget(target, 6.0));
            recordTickToAuditor(this.attackPerformedThisTick);
            this.attackPerformedThisTick = false;
            updateAuditDrainState();
            return;
        }

        // 5. Перелёт / недовод на крупных переводах
        OvershootOffset errorBias = this.overshootController.updateAndGetBias(
                baseErrorYaw,
                baseErrorPitch,
                drainActive,
                this.ticksSinceAttack
        );
        double errorYaw = baseErrorYaw + errorBias.biasYaw;
        double errorPitch = coast.suppressPitch ? 0.0 : (baseErrorPitch + errorBias.biasPitch);

        boolean imminentAttack = isAttackImminent(player, target, baseErrorYaw, baseErrorPitch);
        this.clickKinematics.setPreClickTension(imminentAttack);

        // 6. Непрерывный AR(2)-тремор (не глушится на хитбоксе и в момент удара)
        double gripTension = this.clickKinematics.getCurrentGripTension();
        double fatigueFactor = this.cognitiveState.getFatigueLevel();
        this.tremorGenerator.step(gripTension, fatigueFactor, Math.hypot(baseErrorYaw, baseErrorPitch));

        // 7. Моторика 3-го порядка (Minimum-Jerk) с учётом положения прицела на хитбоксе и follow-through
        MotorStepOutput motorOut = this.motorController.step(
                errorYaw,
                errorPitch,
                this.currentPitch,
                onRealHitboxBeforeStep,
                this.ticksSinceAttack,
                this.engagementTicks,
                drainActive,
                this.deepSessionDrainMode,
                errorBias.inCorrectionPause,
                coast.suppressPitch,
                gripTension,
                this.cognitiveState,
                this.tremorGenerator
        );

        double rawDeltaYaw = motorOut.deltaYaw + this.clickKinematics.consumeImpulseYaw();
        double rawDeltaPitch = (coast.suppressPitch ? 0.0 : motorOut.deltaPitch) + this.clickKinematics.consumeImpulsePitch();

        // 8. Квантование под шаг чувствительности мыши (GCD)
        QuantizedMouseDelta quantized = this.sensorEmulator.quantize(rawDeltaYaw, rawDeltaPitch, false);

        this.currentYaw += (float) quantized.deltaYaw;
        this.currentPitch = Mth.clamp(this.currentPitch + (float) quantized.deltaPitch, -89.8F, 89.8F);

        this.lastAppliedDeltaYaw = quantized.deltaYaw;
        this.lastAppliedDeltaPitch = quantized.deltaPitch;

        // 9. Проверка пересечения луча с хитбоксом ПОСЛЕ применения углов и GCD
        updateHitboxTrackingState(isCrosshairOnTarget(target, 6.0));

        recordTickToAuditor(this.attackPerformedThisTick);
        this.attackPerformedThisTick = false;
        updateAuditDrainState();
    }

    private void updateHitboxTrackingState(boolean onHitboxAfterStep) {
        if (onHitboxAfterStep) {
            if (this.ticksOnTarget == 0) {
                double entrySpeed = Math.hypot(this.lastAppliedDeltaYaw, this.lastAppliedDeltaPitch);
                if (entrySpeed > 7.5 && this.random.nextFloat() < 0.65F) {
                    this.requiredConfirmTicks = 1 + this.random.nextInt(2);
                } else {
                    this.requiredConfirmTicks = 0;
                }
                this.pendingClickJitterTicks = -1;
            }
            this.ticksOnTarget++;
            this.ticksSinceLeftTarget = 0;
        } else {
            if (this.ticksOnTarget > 0) {
                this.ticksSinceLeftTarget = 1;
            } else if (this.ticksSinceLeftTarget < 99) {
                this.ticksSinceLeftTarget++;
            }
            this.ticksOnTarget = 0;
            this.requiredConfirmTicks = 0;
            this.pendingClickJitterTicks = -1;
        }
    }

    private void updateAuditDrainState() {
        double risk = this.selfAuditor.getRollingSuspicionRisk();
        if (risk > this.config.auditRiskDrainThreshold && this.bufferDrainTicksRemaining == 0) {
            this.deepSessionDrainMode = risk > 0.72;
            this.bufferDrainTicksRemaining = this.deepSessionDrainMode
                    ? (14 + this.random.nextInt(8))
                    : (8 + this.random.nextInt(6));
        }
    }

    public void notifyAttackPerformed() {
        this.ticksSinceAttack = 0;
        this.attackPerformedThisTick = true;
        this.pendingClickJitterTicks = -1;
        this.totalHitsInEngagement++;

        this.clickKinematics.onMouseClickDown(this.motorController.getYawVelocity());
        this.multipointSelector.onHitLanded();
        this.fixationController.onHitLanded();
        this.overshootController.onAttackEvent();
        this.motorController.onImpulseEvent();
        this.cognitiveState.onSuccessfulHit();

        this.selfAuditor.markAttackOnLastTick();

        if (this.totalHitsInEngagement > 0 && this.totalHitsInEngagement % (18 + this.random.nextInt(7)) == 0) {
            this.deepSessionDrainMode = true;
            this.bufferDrainTicksRemaining = 14 + this.random.nextInt(7);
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
        this.pendingClickJitterTicks = -1;
        this.clickKinematics.onMouseClickDown(this.motorController.getYawVelocity() * 1.1);
        this.multipointSelector.onSwingMissed();
        this.fixationController.onSwingMissed();
        this.overshootController.onAttackEvent();
        this.motorController.onImpulseEvent();
        this.selfAuditor.markAttackOnLastTick();
    }

    public boolean isReadyToClickOnTarget() {
        return this.ticksOnTarget > this.requiredConfirmTicks;
    }

    public boolean shouldSimulateStrafeMiss(Entity target, double reach) {
        if (this.ticksSinceLeftTarget >= 1 && this.ticksSinceLeftTarget <= 2) {
            return isCrosshairNearTarget(target, reach, 0.34);
        }
        return false;
    }

    public boolean shouldJitterAttackTick() {
        if (this.cognitiveState.isInMicroAttentionLapse()) {
            return true;
        }

        // Вариативная задержка клика 0..1 тик (в ~75% бьём сразу, в ~25% — через 1 тик)
        if (this.pendingClickJitterTicks < 0) {
            float jitterProb = 0.25F;
            if (this.deepSessionDrainMode) {
                jitterProb = 0.42F;
            } else if (isBufferDrainActive()) {
                jitterProb = 0.32F;
            } else if (this.selfAuditor.getRollingSuspicionRisk() > 0.52) {
                jitterProb = 0.30F;
            }
            this.pendingClickJitterTicks = this.random.nextFloat() < jitterProb ? 1 : 0;
        }

        if (this.pendingClickJitterTicks > 0) {
            this.pendingClickJitterTicks--;
            return true;
        }

        return false;
    }

    public boolean isCrosshairOnTarget(Entity target, double reach) {
        LocalPlayer player = MinecraftAccess.MINECRAFT.player;
        if (player == null || target == null || !target.isAlive()) {
            return false;
        }
        Vec3 eyePos = player.getEyePosition();
        Vec3 lookDir = getLookVector(this.currentYaw, this.currentPitch);
        Vec3 endPos = eyePos.add(lookDir.scale(reach));

        AABB targetBox = target.getBoundingBox();
        double inset = this.config.hitboxSafeInsetBlocks;
        AABB safeBox = (inset > 0.0
                && targetBox.getXsize() > inset * 4.0
                && targetBox.getYsize() > inset * 4.0
                && targetBox.getZsize() > inset * 4.0)
                ? targetBox.inflate(-inset)
                : targetBox;

        if (safeBox.contains(eyePos)) {
            return true;
        }
        Optional<Vec3> hit = safeBox.clip(eyePos, endPos);
        return hit.isPresent();
    }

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
    // 4. БЕСШОВНЫЙ ВЫХОД ИЗ БОЯ
    // =========================================================================

    private void startSeamlessDisengage() {
        this.disengageTotalTicks = 7 + this.random.nextInt(5);
        this.disengageTicksRemaining = this.disengageTotalTicks;
        this.disengageStartYaw = this.currentYaw;
        this.disengageStartPitch = this.currentPitch;
        this.overshootController.reset();
        this.fixationController.reset();
    }

    private void stepSeamlessDisengage(LocalPlayer player) {
        this.tremorGenerator.step(0.15, this.cognitiveState.getFatigueLevel(), 0.0);

        if (this.disengageTicksRemaining > 0) {
            float clientYaw = player.getYRot();
            float clientPitch = player.getXRot();

            double yawDiff = Mth.wrapDegrees(clientYaw - this.disengageStartYaw);
            float targetYaw = this.disengageStartYaw + (float) yawDiff;

            double progress = 1.0 - ((double) (this.disengageTicksRemaining - 1) / this.disengageTotalTicks);
            double smooth = progress * progress * (3.0 - 2.0 * progress);

            float desiredYaw = Mth.lerp((float) smooth, this.disengageStartYaw, targetYaw);
            float desiredPitch = Mth.lerp((float) smooth, this.disengageStartPitch, clientPitch);

            double rawDy = Mth.wrapDegrees(desiredYaw - this.currentYaw) + this.tremorGenerator.getYawTremor() * 0.35;
            double rawDp = (desiredPitch - this.currentPitch) + this.tremorGenerator.getPitchTremor() * 0.25;

            QuantizedMouseDelta quantized = this.sensorEmulator.quantize(rawDy, rawDp, false);
            this.currentYaw += (float) quantized.deltaYaw;
            this.currentPitch = Mth.clamp(this.currentPitch + (float) quantized.deltaPitch, -89.8F, 89.8F);
            this.lastAppliedDeltaYaw = quantized.deltaYaw;
            this.lastAppliedDeltaPitch = quantized.deltaPitch;

            this.disengageTicksRemaining--;
        } else {
            this.motorController.decayDuringCoast();
            this.sensorEmulator.decayRemainders();
            this.currentYaw = player.getYRot();
            this.currentPitch = player.getXRot();
            this.lastAppliedDeltaYaw = 0.0;
            this.lastAppliedDeltaPitch = 0.0;
        }
    }

    private boolean isAttackImminent(LocalPlayer player, Entity target, double errorYaw, double errorPitch) {
        double angularError = Math.hypot(errorYaw, errorPitch);
        if (angularError > 12.0) {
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
    // 5. КОНТРОЛЛЕР ИМПУЛЬСОВ И ПАУЗ ФИКСАЦИИ (STROKE-AND-COAST + PITCH DEADBAND)
    // =========================================================================

    private static final class CoastDecision {
        final boolean isCoasting;
        final boolean suppressPitch;

        CoastDecision(boolean isCoasting, boolean suppressPitch) {
            this.isCoasting = isCoasting;
            this.suppressPitch = suppressPitch;
        }
    }

    private static final class FixationCoastController {
        private final Random random;
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;

        private int coastTicksRemaining = 0;
        private int strokeTicksElapsed = 0;
        private boolean pitchLockedInDeadband = true;

        FixationCoastController(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.random = random;
            this.config = config;
            this.persona = persona;
        }

        void reset() {
            this.coastTicksRemaining = 0;
            this.strokeTicksElapsed = 0;
            this.pitchLockedInDeadband = true;
        }

        void onHitLanded() {
            if (this.coastTicksRemaining == 0 && this.random.nextFloat() < 0.42F) {
                this.coastTicksRemaining = 2 + this.random.nextInt(3);
                this.strokeTicksElapsed = 0;
            }
        }

        void onSwingMissed() {
            this.coastTicksRemaining = 0;
        }

        CoastDecision evaluate(double baseErrorYaw, double baseErrorPitch,
                               boolean onRealHitbox, boolean recentStrafeReversal,
                               boolean drainActive, CognitiveFatigueAndArousal cognitive) {
            double absYaw = Math.abs(baseErrorYaw);
            double absPitch = Math.abs(baseErrorPitch);

            double yawReacquire = this.config.gripProfile.yawReacquireThresholdDeg
                    * this.persona.personalCoastScale
                    * (1.0 + 0.25 * cognitive.getFatigueLevel())
                    * (drainActive ? 1.22 : 1.0);

            double pitchEnterDeadband = this.config.gripProfile.pitchDeadbandDeg
                    * this.persona.personalPitchDeadbandScale
                    * (drainActive ? 1.20 : 1.0);
            double pitchExitDeadband = pitchEnterDeadband * 1.45;

            if (this.pitchLockedInDeadband) {
                if (absPitch > pitchExitDeadband) {
                    this.pitchLockedInDeadband = false;
                }
            } else {
                if (absPitch < pitchEnterDeadband * 0.42) {
                    this.pitchLockedInDeadband = true;
                }
            }

            if (this.coastTicksRemaining > 0) {
                if (absYaw > yawReacquire * 1.65 || !this.pitchLockedInDeadband) {
                    this.coastTicksRemaining = 0;
                } else {
                    this.coastTicksRemaining--;
                    return new CoastDecision(true, this.pitchLockedInDeadband);
                }
            }

            this.strokeTicksElapsed++;

            boolean withinComfortZone = onRealHitbox
                    && absYaw < yawReacquire * 0.58
                    && this.pitchLockedInDeadband;

            if (withinComfortZone && this.strokeTicksElapsed >= 2) {
                float enterChance = recentStrafeReversal ? 0.30F : 0.62F;
                if (this.random.nextFloat() < enterChance) {
                    this.coastTicksRemaining = 2 + this.random.nextInt(4);
                    this.strokeTicksElapsed = 0;
                    return new CoastDecision(true, this.pitchLockedInDeadband);
                }
            }

            return new CoastDecision(false, this.pitchLockedInDeadband);
        }
    }

    // =========================================================================
    // 6. КОНТРОЛЛЕР ЕСТЕСТВЕННЫХ ПЕРЕЛЁТОВ (OVERSHOOT / UNDERSHOOT)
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
            this.activeBiasYaw *= 0.55;
            this.activeBiasPitch *= 0.55;
        }

        OvershootOffset updateAndGetBias(double baseErrorYaw, double baseErrorPitch,
                                         boolean drainActive, int ticksSinceAttack) {
            if (this.cooldownTicks > 0) {
                this.cooldownTicks--;
            }

            double absErr = Math.hypot(baseErrorYaw, baseErrorPitch);

            if (this.holdTicks <= 0 && Math.abs(this.activeBiasYaw) < 0.15 && Math.abs(this.activeBiasPitch) < 0.15) {
                if (this.cooldownTicks == 0 && absErr > 16.5 && ticksSinceAttack >= 3) {
                    double roll = this.random.nextDouble();
                    double boost = drainActive ? 1.30 : 1.0;

                    if (roll < this.config.overshootProbability * boost) {
                        double dirSign = Math.signum(baseErrorYaw == 0.0 ? 1.0 : baseErrorYaw);
                        double handFactor = (dirSign * this.persona.dominantHandSign < 0) ? 1.15 : 0.90;
                        double overshootMag = (2.0 + this.random.nextDouble() * 3.2) * handFactor;

                        this.activeBiasYaw = dirSign * overshootMag;
                        this.activeBiasPitch = (this.random.nextGaussian() * 0.65)
                                + Math.signum(baseErrorPitch) * (0.25 + this.random.nextDouble() * 0.55);
                        this.holdTicks = 1 + this.random.nextInt(2);
                        this.isOvershootState = true;
                        this.cooldownTicks = 20 + this.random.nextInt(16);
                    } else if (roll < (this.config.overshootProbability + this.config.undershootProbability) * boost) {
                        double dirSign = Math.signum(baseErrorYaw == 0.0 ? 1.0 : baseErrorYaw);
                        double undershootMag = 1.6 + this.random.nextDouble() * 2.1;

                        this.activeBiasYaw = -dirSign * undershootMag;
                        this.activeBiasPitch = -Math.signum(baseErrorPitch) * (0.3 + this.random.nextDouble() * 0.7);
                        this.holdTicks = 1 + this.random.nextInt(2);
                        this.isOvershootState = false;
                        this.cooldownTicks = 18 + this.random.nextInt(14);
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
                double decay = this.isOvershootState ? 0.62 : 0.52;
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
    // 7. БУФЕР ЗРИТЕЛЬНО-МОТОРНОЙ ЗАДЕРЖКИ И ДЕТЕКТОР СТРЕЙФОВ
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
        private double observedHorizontalSpeed = 0.0;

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
            this.observedHorizontalSpeed = 0.0;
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
                this.observedHorizontalSpeed = 0.0;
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

                double instSpeed = Math.hypot(instantVel.x, instantVel.z);
                this.observedHorizontalSpeed += (instSpeed - this.observedHorizontalSpeed) * 0.35;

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

            double forwardPredictionGain = (this.ticksSinceStrafeReversal <= effectiveDelay) ? 0.65 : 0.42;
            Vec3 perceived = delayedPos.add(delayedVel.scale(effectiveDelay * forwardPredictionGain));

            if (this.ticksSinceStrafeReversal <= effectiveDelay && this.preReversalVelocity.lengthSqr() > 1.0E-4) {
                double inertiaWeight = 1.0 - ((double) this.ticksSinceStrafeReversal / (effectiveDelay + 1));
                perceived = perceived.add(this.preReversalVelocity.scale(inertiaWeight * 0.46));
            }

            return perceived;
        }

        AABB getPerceivedBoundingBox(Entity target, Vec3 perceivedOrigin) {
            Vec3 actualOrigin = target.position();
            Vec3 shift = perceivedOrigin.subtract(actualOrigin);
            return target.getBoundingBox().move(shift);
        }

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

        double getObservedHorizontalSpeed() {
            return this.observedHorizontalSpeed;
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
    // 8. АНАТОМИЧЕСКИЙ МУЛЬТИПОИНТ КОРПУСА С ДРЕЙФОМ ОТ СКОРОСТИ ЦЕЛИ
    // =========================================================================

    private static final class TorsoMultipointSelector {
        private static final double[][] TORSO_NODES = {
                {0.00, 0.24, 0.42, 1.35},  // 0: Верхняя грудина
                {-0.42, 0.26, 0.54, 1.15}, // 1: Левая ключица
                {0.42, 0.26, 0.54, 1.15},  // 2: Правая ключица
                {0.00, 0.48, 0.38, 1.05},  // 3: Основание шеи
                {0.00, -0.10, 0.45, 1.05}, // 4: Центр груди
                {-0.75, 0.16, 0.62, 0.92}, // 5: Левое плечо
                {0.75, 0.16, 0.62, 0.92},  // 6: Правое плечо
                {0.00, -0.40, 0.48, 0.84}, // 7: Корпус (high-ground)
                {0.00, 0.66, 0.34, 0.80}   // 8: Шея/голова (low-ground)
        };

        private final Random random;
        private final SessionBioPersona persona;
        private final DampedAR2Process driftX;
        private final DampedAR2Process driftY;
        private final DampedAR2Process driftZ;

        private int activeNodeIndex = 0;
        private int holdTicksRemaining = 0;
        private Vec3 currentNorm = new Vec3(0.0, 0.24, 0.25);
        private Vec3 targetNorm = new Vec3(0.0, 0.24, 0.25);
        private double smoothedBoxBaseY = Double.NaN;
        private int trackedTargetId = -1;

        TorsoMultipointSelector(Random random, SessionBioPersona persona) {
            this.random = random;
            this.persona = persona;
            this.driftX = new DampedAR2Process(random, 0.68, -0.22, 0.024);
            this.driftY = new DampedAR2Process(random, 0.70, -0.24, 0.018);
            this.driftZ = new DampedAR2Process(random, 0.68, -0.22, 0.024);
        }

        void reset() {
            this.driftX.reset();
            this.driftY.reset();
            this.driftZ.reset();
            this.activeNodeIndex = 0;
            this.holdTicksRemaining = 0;
            this.currentNorm = new Vec3(0.0, 0.24, 0.25);
            this.targetNorm = new Vec3(0.0, 0.24, 0.25);
            this.smoothedBoxBaseY = Double.NaN;
            this.trackedTargetId = -1;
        }

        Vec3 computeAimPoint(LocalPlayer player, Entity target, AABB perceivedBox,
                             double facingYawRad, double targetHorizSpeed,
                             float currentYaw, float currentPitch,
                             boolean drainActive, CognitiveFatigueAndArousal cognitive) {
            Vec3 eyePos = player.getEyePosition();

            if (target.getId() != this.trackedTargetId || Double.isNaN(this.smoothedBoxBaseY)) {
                this.trackedTargetId = target.getId();
                this.smoothedBoxBaseY = perceivedBox.minY;
                this.holdTicksRemaining = 0;
            } else {
                double yDiff = perceivedBox.minY - this.smoothedBoxBaseY;
                double alphaY = Math.abs(yDiff) > 1.35 ? 0.28 : 0.07;
                this.smoothedBoxBaseY += yDiff * alphaY;
            }

            double boxHeight = perceivedBox.maxY - perceivedBox.minY;
            Vec3 boxCenter = new Vec3(
                    (perceivedBox.minX + perceivedBox.maxX) * 0.5,
                    this.smoothedBoxBaseY + boxHeight * 0.54,
                    (perceivedBox.minZ + perceivedBox.maxZ) * 0.5
            );

            if (this.holdTicksRemaining <= 0) {
                this.activeNodeIndex = selectTorsoNode(eyePos, perceivedBox, boxCenter, facingYawRad, currentYaw, currentPitch, drainActive);
                this.holdTicksRemaining = drainActive
                        ? (5 + this.random.nextInt(6))
                        : (8 + this.random.nextInt(12));
            } else {
                this.holdTicksRemaining--;
            }

            Vec3 desiredNorm = nodeToLocalNormalized(this.activeNodeIndex, facingYawRad, drainActive);
            this.targetNorm = this.targetNorm.lerp(desiredNorm, 0.20);
            this.currentNorm = this.currentNorm.lerp(this.targetNorm, 0.28);

            // Масштаб дрейфа точки зависит от скорости цели и утомления, без привязки к таймеру удара
            double speedBoost = 1.0 + Math.min(0.65, targetHorizSpeed * 1.45);
            double scale = speedBoost * (1.0 + 0.35 * cognitive.getFatigueLevel()) * (drainActive ? 1.2 : 1.0);
            double dx = this.driftX.next(scale);
            double dy = this.driftY.next(scale * 0.85);
            double dz = this.driftZ.next(scale);

            double halfX = (perceivedBox.maxX - perceivedBox.minX) * 0.5;
            double halfY = boxHeight * 0.5;
            double halfZ = (perceivedBox.maxZ - perceivedBox.minZ) * 0.5;

            double nx = Mth.clamp(this.currentNorm.x + dx, -0.76, 0.76);
            double ny = Mth.clamp(this.currentNorm.y + dy, -0.52, 0.74);
            double nz = Mth.clamp(this.currentNorm.z + dz, -0.76, 0.76);

            return new Vec3(
                    boxCenter.x + nx * halfX,
                    boxCenter.y + ny * halfY,
                    boxCenter.z + nz * halfZ
            );
        }

        void onHitLanded() {
            if (this.random.nextFloat() < 0.38F) {
                this.holdTicksRemaining = 0;
            }
        }

        void onSwingMissed() {
            this.holdTicksRemaining = 0;
            this.activeNodeIndex = 0;
        }

        private int selectTorsoNode(Vec3 eyePos, AABB box, Vec3 center, double facingYawRad,
                                    float currentYaw, float currentPitch, boolean drainActive) {
            double halfX = (box.maxX - box.minX) * 0.5;
            double halfY = (box.maxY - box.minY) * 0.5;
            double halfZ = (box.maxZ - box.minZ) * 0.5;
            double eyeDeltaY = eyePos.y - center.y;

            int bestIndex = 0;
            double bestScore = -1.0E9;

            for (int i = 0; i < TORSO_NODES.length; i++) {
                Vec3 norm = nodeToLocalNormalized(i, facingYawRad, drainActive);
                Vec3 worldPt = new Vec3(
                        center.x + norm.x * halfX,
                        center.y + norm.y * halfY,
                        center.z + norm.z * halfZ
                );

                Vec3 toPt = worldPt.subtract(eyePos);
                double horiz = Math.hypot(toPt.x, toPt.z);
                float ptYaw = (float) (Math.toDegrees(Math.atan2(toPt.z, toPt.x)) - 90.0);
                float ptPitch = (float) (-Math.toDegrees(Math.atan2(toPt.y, horiz)));

                double angularDist = Math.hypot(
                        Mth.wrapDegrees(ptYaw - currentYaw),
                        ptPitch - currentPitch
                );

                double weight = TORSO_NODES[i][3];
                if (drainActive && (i == 5 || i == 6)) {
                    weight += 0.35;
                }
                if (eyeDeltaY > 0.75 && i == 7) {
                    weight += 0.28;
                } else if (eyeDeltaY < -0.75 && i == 8) {
                    weight += 0.28;
                }

                double score = weight - angularDist * 0.032 + (i == this.activeNodeIndex ? 0.18 : 0.0)
                        + this.random.nextGaussian() * 0.16;
                if (score > bestScore) {
                    bestScore = score;
                    bestIndex = i;
                }
            }
            return bestIndex;
        }

        private Vec3 nodeToLocalNormalized(int nodeIndex, double facingYawRad, boolean drainActive) {
            double[] node = TORSO_NODES[Mth.clamp(nodeIndex, 0, TORSO_NODES.length - 1)];
            double azimuth = node[0] + this.persona.preferredAzimuthBias * 0.45;
            double elevation = Mth.clamp(node[1] + this.persona.preferredElevationBias * 0.50, -0.52, 0.74);
            double radial = node[2] * (drainActive ? 1.10 : 0.92);

            double worldAngle = facingYawRad + azimuth;
            double nx = Math.cos(worldAngle) * radial * Math.cos(elevation * 0.6);
            double nz = Math.sin(worldAngle) * radial * Math.cos(elevation * 0.6);
            return new Vec3(nx, elevation, nz);
        }
    }

    // =========================================================================
    // 9. МОТОРИКА 3-ГО ПОРЯДКА (MINIMUM-JERK + СЛАБОДЕМПФИРОВАННЫЙ FOLLOW-THROUGH)
    // =========================================================================

    private static final class MotorStepOutput {
        final double deltaYaw;
        final double deltaPitch;

        MotorStepOutput(double deltaYaw, double deltaPitch) {
            this.deltaYaw = deltaYaw;
            this.deltaPitch = deltaPitch;
        }
    }

    private static final class MinimumJerkMotorController {
        private final Random random;
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;

        private double velYaw = 0.0;
        private double velPitch = 0.0;
        private double accYaw = 0.0;
        private double accPitch = 0.0;
        private double smoothedGain = 0.55;
        private double arcCurvature;

        MinimumJerkMotorController(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.random = random;
            this.config = config;
            this.persona = persona;
            this.arcCurvature = persona.personalArcCurvature;
        }

        void reset() {
            this.velYaw = 0.0;
            this.velPitch = 0.0;
            this.accYaw = 0.0;
            this.accPitch = 0.0;
            this.smoothedGain = 0.52;
            this.arcCurvature = this.persona.personalArcCurvature;
        }

        void decayDuringCoast() {
            this.velYaw *= 0.25;
            this.velPitch *= 0.20;
            this.accYaw *= 0.20;
            this.accPitch *= 0.15;
            if (Math.abs(this.velYaw) < 0.02) this.velYaw = 0.0;
            if (Math.abs(this.velPitch) < 0.02) this.velPitch = 0.0;
            if (Math.abs(this.accYaw) < 0.02) this.accYaw = 0.0;
            if (Math.abs(this.accPitch) < 0.02) this.accPitch = 0.0;
        }

        void onImpulseEvent() {
            if (this.random.nextFloat() < 0.35F) {
                this.arcCurvature = -this.arcCurvature * (0.75 + 0.45 * this.random.nextDouble());
            }
        }

        MotorStepOutput step(double rawErrorYaw, double rawErrorPitch, float currentPitchDeg,
                             boolean isOverHitbox, int ticksSinceAttack,
                             int engagementTicks, boolean drainActive, boolean deepDrain,
                             boolean inCorrectionPause, boolean suppressPitch,
                             double gripTension, CognitiveFatigueAndArousal cognitive,
                             BroadbandARTremorGenerator tremor) {
            double totalError = Math.hypot(rawErrorYaw, rawErrorPitch);

            // Плавная параболическая дуга кисти (без синусоидальных гармоник)
            double effYaw = rawErrorYaw;
            double effPitch = rawErrorPitch;
            if (totalError > 2.0) {
                double u = Mth.clamp(totalError / 42.0, 0.05, 0.95);
                double parabolicArch = 4.0 * u * (1.0 - u);
                double invLen = 1.0 / totalError;
                double normYaw = -rawErrorPitch * invLen;
                double normPitch = rawErrorYaw * invLen;
                double bow = this.arcCurvature * totalError * parabolicArch;

                effYaw += normYaw * bow;
                if (!suppressPitch) {
                    effPitch += normPitch * bow * 0.55;
                }
            }

            double directionalGain = (rawErrorYaw < 0.0) ? this.persona.leftTurnGain : this.persona.rightTurnGain;

            // Мягкая модуляция жёсткости: на хитбоксе доводка спокойнее, при промахе/довороте — быстрее;
            // сразу после удара сохраняется инерция сопровождения (follow-through)
            double targetGain = isOverHitbox ? 0.86 : 1.08;
            if (ticksSinceAttack >= 0 && ticksSinceAttack <= 3) {
                targetGain *= 0.88;
            }
            if (engagementTicks <= 2) {
                targetGain *= (0.52 + 0.24 * engagementTicks);
            }
            if (deepDrain) {
                targetGain *= 0.62;
            } else if (drainActive) {
                targetGain *= 0.76;
            }
            if (inCorrectionPause) {
                targetGain *= 0.42;
            }
            targetGain *= (1.0 - 0.15 * cognitive.getFatigueLevel());
            targetGain *= (1.0 + 0.06 * gripTension);
            targetGain += (this.random.nextDouble() - 0.5) * 0.04;

            this.smoothedGain += (targetGain - this.smoothedGain) * 0.34;

            double pitchRad = Math.toRadians(currentPitchDeg);
            double cosPitch = Math.max(0.45, Math.cos(pitchRad));
            double sphericalYawScale = 1.0 + 0.45 * ((1.0 / cosPitch) - 1.0);

            double wristWeight = Mth.clamp(1.0 - (totalError / 26.0), 0.25, 0.90);
            double actuatorGainYaw = (wristWeight * this.config.gripProfile.wristGain * this.persona.wristGainBias
                    + (1.0 - wristWeight) * this.config.gripProfile.forearmGain * this.persona.forearmGainBias)
                    * directionalGain * this.smoothedGain * sphericalYawScale;

            double actuatorGainPitch = (wristWeight * this.config.gripProfile.wristGain * this.persona.wristGainBias
                    + (1.0 - wristWeight) * this.config.gripProfile.forearmGain * this.persona.forearmGainBias)
                    * this.smoothedGain * 0.78;

            double omegaYaw = Mth.clamp(0.44 * actuatorGainYaw, 0.22, 0.64);
            double omegaPitch = Mth.clamp(0.36 * actuatorGainPitch, 0.18, 0.52);

            // Слабодемпфированный (1.76 вместо 2.0) 3rd-order закон для естественного микро-перелёта
            double dampingRatio = isOverHitbox ? 1.84 : 1.74;
            double desiredAccYaw = (omegaYaw * omegaYaw * effYaw) - (dampingRatio * omegaYaw * this.velYaw);
            double desiredAccPitch = suppressPitch
                    ? (-1.85 * omegaPitch * this.velPitch)
                    : ((omegaPitch * omegaPitch * effPitch) - (dampingRatio * omegaPitch * this.velPitch));

            double jerkYaw = Mth.clamp(
                    desiredAccYaw - this.accYaw,
                    -this.config.maxYawJerkDegPerTick3,
                    this.config.maxYawJerkDegPerTick3
            );
            double jerkPitch = Mth.clamp(
                    desiredAccPitch - this.accPitch,
                    -this.config.maxPitchJerkDegPerTick3,
                    this.config.maxPitchJerkDegPerTick3
            );

            this.accYaw += jerkYaw;
            this.accPitch += jerkPitch;

            double noiseYaw = this.random.nextGaussian() * (this.config.signalNoiseCoefficient * Math.abs(this.accYaw) + 0.012);
            double noisePitch = suppressPitch
                    ? 0.0
                    : (this.random.nextGaussian() * (this.config.signalNoiseCoefficient * Math.abs(this.accPitch) + 0.008));

            this.velYaw += this.accYaw + noiseYaw;
            this.velPitch += this.accPitch + noisePitch;

            double outYaw = this.velYaw + tremor.getYawTremor();
            double outPitch = suppressPitch ? 0.0 : (this.velPitch + tremor.getPitchTremor());

            if (!suppressPitch && Math.abs(outYaw) > 2.2) {
                outPitch += -outYaw * this.persona.dominantHandSign * this.config.gripProfile.wristCrossCoupling * 0.35;
            }

            outYaw = Mth.clamp(outYaw, -this.config.maxYawSpeedDegPerTick, this.config.maxYawSpeedDegPerTick);
            outPitch = Mth.clamp(outPitch, -this.config.maxPitchSpeedDegPerTick, this.config.maxPitchSpeedDegPerTick);

            return new MotorStepOutput(outYaw, outPitch);
        }

        double getYawVelocity() {
            return this.velYaw;
        }
    }

    // =========================================================================
    // 10. ШИРОКОПОЛОСНЫЙ AR(2)-ТРЕМОР (НЕПРЕРЫВНЫЙ НА ХИТБОКСЕ И В ТИК УДАРА)
    // =========================================================================

    private static final class BroadbandARTremorGenerator {
        private final BiomechanicalConfig config;
        private final SessionBioPersona persona;
        private final DampedAR2Process arYaw;
        private final DampedAR2Process arPitch;

        private double currentYaw = 0.0;
        private double currentPitch = 0.0;

        BroadbandARTremorGenerator(Random random, BiomechanicalConfig config, SessionBioPersona persona) {
            this.config = config;
            this.persona = persona;
            this.arYaw = new DampedAR2Process(random, persona.arPhi1, persona.arPhi2, config.arTremorSigmaDeg);
            this.arPitch = new DampedAR2Process(random, persona.arPhi1 * 0.94, persona.arPhi2 * 0.90, config.arTremorSigmaDeg * 0.65);
        }

        void reset() {
            this.arYaw.configure(this.persona.arPhi1, this.persona.arPhi2, this.config.arTremorSigmaDeg);
            this.arPitch.configure(this.persona.arPhi1 * 0.94, this.persona.arPhi2 * 0.90, this.config.arTremorSigmaDeg * 0.65);
            this.arYaw.reset();
            this.arPitch.reset();
            this.currentYaw = 0.0;
            this.currentPitch = 0.0;
        }

        void decayDuringCoast() {
            this.currentYaw *= 0.25;
            this.currentPitch *= 0.20;
        }

        void step(double gripTension, double fatigueLevel, double angularErrorDeg) {
            double proximityScale = (angularErrorDeg < 2.5)
                    ? (0.55 + 0.18 * (angularErrorDeg / 2.5))
                    : 1.0;
            double scale = (0.76 + 0.42 * gripTension + 0.35 * fatigueLevel) * proximityScale;
            this.currentYaw = this.arYaw.next(scale);
            this.currentPitch = this.arPitch.next(scale);
        }

        double getYawTremor() {
            return this.currentYaw;
        }

        double getPitchTremor() {
            return this.currentPitch;
        }
    }

    // =========================================================================
    // 11. КИНЕМАТИКА КЛИКА И ФЛИНЧ ОТ УРОНА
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
            double targetTension = this.preClickTension ? 0.72 : 0.25;
            if (ticksSinceAttack <= 2) {
                targetTension = 0.88;
            } else if (ticksSinceAttack <= 5) {
                targetTension = 0.42;
            }
            this.gripTension += (targetTension - this.gripTension) * 0.35;

            int currentHurtTime = player.hurtTime;
            if (currentHurtTime > this.lastObservedHurtTime && currentHurtTime >= 8) {
                double flinchYaw = this.random.nextGaussian() * 0.48;
                double flinchPitch = -0.28 - Math.abs(this.random.nextGaussian()) * 0.38;
                this.pendingImpulseYaw += flinchYaw;
                this.pendingImpulsePitch += flinchPitch;
                this.recoilReturnYaw -= flinchYaw * 0.42;
                this.recoilReturnPitch -= flinchPitch * 0.42;
            }
            this.lastObservedHurtTime = currentHurtTime;

            if (Math.abs(this.recoilReturnYaw) > 1.0E-4 || Math.abs(this.recoilReturnPitch) > 1.0E-4) {
                double stepY = this.recoilReturnYaw * 0.36;
                double stepP = this.recoilReturnPitch * 0.36;
                this.pendingImpulseYaw += stepY;
                this.pendingImpulsePitch += stepP;
                this.recoilReturnYaw -= stepY;
                this.recoilReturnPitch -= stepP;
            }
        }

        void onMouseClickDown(double currentYawVelocity) {
            double scale = this.persona.personalClickKickScale;
            double yawKick = (this.config.clickImpulseYawDeg * scale * (0.45 + 0.85 * this.random.nextDouble()))
                    + Math.signum(currentYawVelocity) * 0.10;
            double pitchKick = this.config.clickImpulsePitchDeg * scale * (0.35 + 0.85 * this.random.nextDouble());

            this.pendingImpulseYaw += yawKick;
            this.pendingImpulsePitch += pitchKick;

            this.recoilReturnYaw -= yawKick * 0.48;
            this.recoilReturnPitch -= pitchKick * 0.45;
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
    // 12. КОГНИТИВНОЕ СОСТОЯНИЕ: АДРЕНАЛИН И УТОМЛЕНИЕ
    // =========================================================================

    private static final class CognitiveFatigueAndArousal {
        private final Random random;

        private int continuousCombatTicks = 0;
        private double fatigueLevel = 0.0;
        private int microAttentionLapseTicks = 0;

        CognitiveFatigueAndArousal(Random random) {
            this.random = random;
        }

        void reset() {
            this.continuousCombatTicks = 0;
            this.fatigueLevel = 0.0;
            this.microAttentionLapseTicks = 0;
        }

        void tick(boolean inCombat, int ticksSinceAttack) {
            if (this.microAttentionLapseTicks > 0) {
                this.microAttentionLapseTicks--;
            }

            if (inCombat) {
                this.continuousCombatTicks++;
                if (this.continuousCombatTicks > 240) {
                    this.fatigueLevel = Math.min(1.0, this.fatigueLevel + 0.00085);
                }
                if (this.continuousCombatTicks > 200 && this.microAttentionLapseTicks == 0
                        && ticksSinceAttack >= 6 && this.random.nextFloat() < 0.006F) {
                    this.microAttentionLapseTicks = 1 + this.random.nextInt(2);
                }
            } else {
                this.continuousCombatTicks = Math.max(0, this.continuousCombatTicks - 3);
                this.fatigueLevel = Math.max(0.0, this.fatigueLevel - 0.0025);
            }
        }

        void onSuccessfulHit() {
        }

        double getFatigueLevel() {
            return this.fatigueLevel;
        }

        boolean isInMicroAttentionLapse() {
            return this.microAttentionLapseTicks > 0;
        }
    }

    // =========================================================================
    // 13. ЭМУЛЯТОР СЕНСОРА МЫШИ (КВАНТОВАНИЕ GCD БЕЗ ПИЛЫ +-1 GCD)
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
        private double remainderYaw = 0.0;
        private double remainderPitch = 0.0;

        MouseSensorEmulator(Random random) {
            this.random = random;
        }

        void reset() {
            this.remainderYaw = 0.0;
            this.remainderPitch = 0.0;
        }

        void decayRemainders() {
            this.remainderYaw *= 0.35;
            this.remainderPitch *= 0.35;
            if (Math.abs(this.remainderYaw) < 1.0E-4) this.remainderYaw = 0.0;
            if (Math.abs(this.remainderPitch) < 1.0E-4) this.remainderPitch = 0.0;
        }

        QuantizedMouseDelta quantize(double rawDeltaYaw, double rawDeltaPitch, boolean isClickImpulse) {
            double gcd = computeMinecraftGcdStep();

            if (!isClickImpulse && Math.abs(rawDeltaYaw) < gcd * 0.38) {
                this.remainderYaw *= 0.45;
                rawDeltaYaw = 0.0;
            }
            if (!isClickImpulse && Math.abs(rawDeltaPitch) < gcd * 0.42) {
                this.remainderPitch *= 0.40;
                rawDeltaPitch = 0.0;
            }

            double jitterCarry = (Math.abs(rawDeltaYaw) > gcd * 1.5) ? (0.01 + this.random.nextDouble() * 0.02) : 0.0;
            double totalYaw = rawDeltaYaw * (1.0 - jitterCarry) + this.remainderYaw;
            double totalPitch = rawDeltaPitch * (1.0 - jitterCarry) + this.remainderPitch;

            long countsYaw = Math.round(totalYaw / gcd);
            long countsPitch = Math.round(totalPitch / gcd);

            double quantizedYaw = countsYaw * gcd;
            double quantizedPitch = countsPitch * gcd;

            this.remainderYaw = Mth.clamp(totalYaw - quantizedYaw, -gcd * 0.48, gcd * 0.48);
            this.remainderPitch = Mth.clamp(totalPitch - quantizedPitch, -gcd * 0.48, gcd * 0.48);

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
    // 14. ОНЛАЙН-АУДИТОР 32-ТИКОВОГО ОКНА SHARD
    // =========================================================================

    private static final class ShardWindowSelfAuditor {
        private static final int WINDOW_SIZE = 32;

        private final double[] deltaYawWin = new double[WINDOW_SIZE];
        private final double[] deltaPitchWin = new double[WINDOW_SIZE];
        private final boolean[] attackWin = new boolean[WINDOW_SIZE];
        private final int[] ticksSinceAttackWin = new int[WINDOW_SIZE];
        private final double[] accelYawWin = new double[WINDOW_SIZE];
        private final boolean[] strafeReversalWin = new boolean[WINDOW_SIZE];

        private int writeIdx = 0;
        private int filled = 0;
        private double prevDeltaYaw = 0.0;
        private double rollingSuspicionRisk = 0.0;

        void reset() {
            Arrays.fill(this.deltaYawWin, 0.0);
            Arrays.fill(this.deltaPitchWin, 0.0);
            Arrays.fill(this.attackWin, false);
            Arrays.fill(this.ticksSinceAttackWin, 255);
            Arrays.fill(this.accelYawWin, 0.0);
            Arrays.fill(this.strafeReversalWin, false);
            this.writeIdx = 0;
            this.filled = 0;
            this.prevDeltaYaw = 0.0;
            this.rollingSuspicionRisk = 0.0;
        }

        void pushTick(double deltaYaw, double deltaPitch, boolean attackThisTick,
                      int ticksSinceAttack, boolean strafeReversal) {
            double accelYaw = deltaYaw - this.prevDeltaYaw;
            this.prevDeltaYaw = deltaYaw;

            this.deltaYawWin[this.writeIdx] = deltaYaw;
            this.deltaPitchWin[this.writeIdx] = deltaPitch;
            this.attackWin[this.writeIdx] = attackThisTick;
            this.ticksSinceAttackWin[this.writeIdx] = ticksSinceAttack;
            this.accelYawWin[this.writeIdx] = accelYaw;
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
            int nonZeroYawTicks = 0;
            int instantReversalsOnStrafe = 0;
            int highFreqOscillations = 0;

            for (int i = 0; i < WINDOW_SIZE; i++) {
                int idx = (this.writeIdx + i) % WINDOW_SIZE;
                double dy = this.deltaYawWin[idx];
                if (Math.abs(dy) > 1.0E-5) {
                    nonZeroYawTicks++;
                }
                if (this.attackWin[idx]) {
                    attackCount++;
                }
                if (i > 0) {
                    int prevIdx = (this.writeIdx + i - 1) % WINDOW_SIZE;
                    double prevDy = this.deltaYawWin[prevIdx];
                    if (this.strafeReversalWin[idx] && dy * prevDy < -1.5) {
                        instantReversalsOnStrafe++;
                    }
                    if (dy * prevDy < 0.0 && Math.abs(dy) < 0.45 && Math.abs(prevDy) < 0.45) {
                        highFreqOscillations++;
                    }
                }
            }

            if (nonZeroYawTicks >= 31) {
                risk += 0.30;
            }
            if (highFreqOscillations >= 7) {
                risk += 0.34;
            }
            if (instantReversalsOnStrafe >= 2) {
                risk += 0.28;
            }
            if (attackCount >= 4) {
                risk += 0.20;
            }

            double clampedRisk = Mth.clamp(risk, 0.0, 1.0);
            this.rollingSuspicionRisk = this.rollingSuspicionRisk * 0.72 + clampedRisk * 0.28;
        }
    }
}
