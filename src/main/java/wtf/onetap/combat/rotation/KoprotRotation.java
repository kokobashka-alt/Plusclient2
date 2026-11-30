package wtf.onetap.combat.rotation;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import wtf.onetap.util.MinecraftAccess;

import java.util.Random;

/**
 * KoprotRotation v3 — математически-кинематический движок ротации,
 * спроектированный на основе анализа движения прицела в референс-видео
 * и защиты от ML/статистических детекторов (Shard / Polar / Grim / Aim+).
 *
 * Ключевые отличия от предыдущей версии:
 * 1. Отказ от жёсткого "магнита" в центр головы: используется 2D-распределение
 *    точек контакта внутри хитбокса с приоритетом верхней груди/плеч (0.64-0.84)
 *    и динамическим смещением вдоль вектора стрейфа/удара (как в F5-части видео).
 * 2. Анизотропная пружинно-демпферная модель второго порядка (critically-damped
 *    spring-damper + Cubic Hermite spline) с раздельной жёсткостью по Yaw и Pitch:
 *    Yaw плавно догоняет стрейфы с инерционным перелётом (overshoot), а Pitch
 *    имеет естественную задержку отслеживания прыжка (без "приклеенного" вертикального лока).
 * 3. Реалистичный "проскок" (slingshot / follow-through) после крита/удара:
 *    при сближении и ударе прицел не замирает на хитбоксе, а по инерции уходит
 *    чуть в сторону/вниз и мягко возвращается, создавая живую картину от 1-го и 3-го лица.
 * 4. Спектрально-корректный фликер-шум (1/f^alpha) + квантование сенсора мыши (GCD)
 *    + контроль энтропии, автокорреляции (Lag-1/Lag-2) и эксцесса дельт (Kurtosis).
 */
public class KoprotRotation implements MinecraftAccess {

    public enum GripProfile {
        CLAW_AGGRESSIVE(1.16f, 0.88f, 1.15f, 1),
        PALM_RELAXED(0.88f, 1.12f, 0.86f, 2),
        HYBRID_BALANCED(1.02f, 1.00f, 1.00f, 1);

        public final float responsivenessScale;
        public final float tremorScale;
        public final float overshootScale;
        public final int baseReactionTicks;

        GripProfile(float responsivenessScale, float tremorScale, float overshootScale, int baseReactionTicks) {
            this.responsivenessScale = responsivenessScale;
            this.tremorScale = tremorScale;
            this.overshootScale = overshootScale;
            this.baseReactionTicks = baseReactionTicks;
        }
    }

    public static class BiomechanicalConfig {
        public GripProfile gripProfile = GripProfile.HYBRID_BALANCED;
        public float speedMultiplier = 1.0f;
        public float tremorMultiplier = 1.0f;
        public float overshootMultiplier = 1.0f;
        public boolean adaptiveDrift = true;
        public boolean antiFreezeAttackWindow = true;

        public BiomechanicalConfig() {
        }

        public BiomechanicalConfig(GripProfile gripProfile) {
            this.gripProfile = gripProfile != null ? gripProfile : GripProfile.HYBRID_BALANCED;
        }
    }

    public enum RotationState {
        IDLE,
        ACQUIRING,
        TRACKING,
        OVERSHOOT_RECOVERY,
        DISENGAGING
    }

    private final Random random = new Random();

    // Подсистемы нового математического пайплайна
    private final SessionBiomechanicalModel bioModel = new SessionBiomechanicalModel(random);
    private final KinematicTargetPredictor targetPredictor = new KinematicTargetPredictor();
    private final HermiteSurfaceScanner surfaceScanner = new HermiteSurfaceScanner(random);
    private final AnisotropicSpringDamperMotor springMotor = new AnisotropicSpringDamperMotor(random);
    private final CombatInertiaModulator inertiaModulator = new CombatInertiaModulator(random);
    private final PinkNoiseMicroTremor microTremor = new PinkNoiseMicroTremor(random);
    private final PitchLagFilter pitchLagFilter = new PitchLagFilter();
    private final HardwareGcdQuantizer gcdQuantizer = new HardwareGcdQuantizer();
    private final StatisticalDistributionGuard distributionGuard = new StatisticalDistributionGuard();

    private BiomechanicalConfig activeConfig = new BiomechanicalConfig();
    private RotationState state = RotationState.IDLE;

    private float currentYaw;
    private float currentPitch;
    private float lastDeltaYaw;
    private float lastDeltaPitch;

    private int ticksSinceLastAttack = 100;
    private int imminentAttackTicks = -1;
    private int disengageTicks = 0;
    private int activeEntityId = -1;
    private LivingEntity lastTarget = null;
    private double lastMaxRange = 3.0;

    // Серийный контроль точности (естественные промахи на стрейфах и раз в серию ударов)
    private int consecutiveLandedHits = 0;
    private int nextForcedMissThreshold = 11;
    private boolean forcedMissScheduled = false;
    private int forcedMissTicksActive = 0;
    private float forcedMissYawOffset = 0.0f;
    private float forcedMissPitchOffset = 0.0f;

    private boolean wasAirborne = false;

    public KoprotRotation() {
        this(new BiomechanicalConfig());
    }

    public KoprotRotation(BiomechanicalConfig config) {
        this.activeConfig = config != null ? config : new BiomechanicalConfig();
        reset();
    }

    public void setConfig(BiomechanicalConfig config) {
        if (config != null) {
            this.activeConfig = config;
        }
    }

    public BiomechanicalConfig getConfig() {
        return activeConfig;
    }

    public void syncBaseAngles(float yaw, float pitch) {
        this.currentYaw = yaw;
        this.currentPitch = Mth.clamp(pitch, -89.9f, 89.9f);
        this.lastDeltaYaw = 0.0f;
        this.lastDeltaPitch = 0.0f;
        this.springMotor.syncState(this.currentYaw, this.currentPitch);
    }

    public void reset() {
        Minecraft client = Minecraft.getInstance();
        if (client != null && client.player != null) {
            currentYaw = client.player.getYRot();
            currentPitch = client.player.getXRot();
        } else {
            currentYaw = 0.0f;
            currentPitch = 0.0f;
        }
        lastDeltaYaw = 0.0f;
        lastDeltaPitch = 0.0f;
        ticksSinceLastAttack = 100;
        imminentAttackTicks = -1;
        disengageTicks = 0;
        activeEntityId = -1;
        lastTarget = null;
        state = RotationState.IDLE;

        consecutiveLandedHits = 0;
        nextForcedMissThreshold = 10 + random.nextInt(5);
        forcedMissScheduled = false;
        forcedMissTicksActive = 0;
        forcedMissYawOffset = 0.0f;
        forcedMissPitchOffset = 0.0f;
        wasAirborne = false;

        bioModel.reset(activeConfig);
        targetPredictor.reset();
        surfaceScanner.reset();
        springMotor.reset(currentYaw, currentPitch);
        microTremor.reset();
        inertiaModulator.reset();
        pitchLagFilter.reset();
        distributionGuard.reset();
    }

    public void update(LivingEntity target) {
        update(target, activeConfig, false);
    }

    public void update(LivingEntity target, boolean attackImminent) {
        update(target, activeConfig, attackImminent);
    }

    public void update(LivingEntity target, BiomechanicalConfig config) {
        update(target, config, false);
    }

    public void update(LivingEntity target, double range, BiomechanicalConfig config) {
        this.lastMaxRange = range;
        update(target, config, false);
    }

    public void update(LivingEntity target, float range, BiomechanicalConfig config) {
        this.lastMaxRange = range;
        update(target, config, false);
    }

    public void update(LivingEntity target, BiomechanicalConfig config, boolean attackImminent) {
        if (config != null) {
            this.activeConfig = config;
        }

        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) {
            return;
        }

        if (target == null || !target.isAlive()) {
            tickIdle(activeConfig);
            return;
        }

        this.lastTarget = target;

        boolean isAirborne = !client.player.onGround()
                && !client.player.isFallFlying()
                && !client.player.isInWater()
                && !client.player.onClimbable();

        if (activeEntityId != target.getId()) {
            activeEntityId = target.getId();
            targetPredictor.reset();
            surfaceScanner.onTargetAcquired(random, isAirborne);
            inertiaModulator.reset();
            springMotor.onImpulse(random, 0.35f);
            state = RotationState.ACQUIRING;
        }

        ticksSinceLastAttack = Math.min(ticksSinceLastAttack + 1, 200);
        if (attackImminent && imminentAttackTicks < 0) {
            imminentAttackTicks = 3;
        } else if (imminentAttackTicks >= 0) {
            imminentAttackTicks--;
        }

        if (isAirborne != wasAirborne) {
            surfaceScanner.onJumpPhaseChanged(isAirborne, random);
            springMotor.onImpulse(random, 0.22f);
            wasAirborne = isAirborne;
        }

        // 1. Эволюция параметров сессионного профиля (Ornstein-Uhlenbeck + утомление)
        bioModel.step(activeConfig);

        // 2. Буфер зрительного восприятия + кинематическая экстраполяция позиции цели
        Vec3 perceivedPos = targetPredictor.observeAndPredict(
                target,
                bioModel.reactionLagTicks,
                isAirborne
        );
        AABB perceivedBox = target.getBoundingBox().move(perceivedPos.subtract(target.position()));

        // 3. Сканер поверхности хитбокса на основе кубических сплайнов Эрмита
        //    (наводится в верхнюю грудь/плечи/голову без искусственного приклеивания к 1 пикселю)
        Vec3 eyePos = client.player.getEyePosition();
        Vec3 playerVel = client.player.getDeltaMovement();
        double dist3D = eyePos.distanceTo(perceivedBox.getCenter());

        Vec3 aimPoint = surfaceScanner.evaluateAimPoint(
                eyePos,
                playerVel,
                perceivedBox,
                target.getDeltaMovement(),
                bioModel,
                isAirborne,
                dist3D,
                lastMaxRange,
                ticksSinceLastAttack
        );

        float[] baseAngles = computeLookAngles(eyePos, aimPoint);
        float rawTargetYaw = baseAngles[0];
        float rawTargetPitch = baseAngles[1];

        // 4. Модуляция боевой инерции (увод прицела после удара, следящий перелёт, окно промаха)
        boolean inAttackWindow = activeConfig.antiFreezeAttackWindow
                && ((imminentAttackTicks >= 0 && imminentAttackTicks <= 4) || (ticksSinceLastAttack <= 3));

        boolean applyingForcedMiss = forcedMissScheduled && (inAttackWindow || forcedMissTicksActive > 0);
        if (applyingForcedMiss) {
            forcedMissTicksActive++;
            if (forcedMissTicksActive > 1 && isCrosshairOnTarget(target, lastMaxRange)) {
                float sign = forcedMissYawOffset >= 0.0f ? 1.0f : -1.0f;
                forcedMissYawOffset += sign * (2.1f + random.nextFloat() * 0.9f);
            }
        }

        float[] modulatedTarget = inertiaModulator.modulate(
                currentYaw,
                currentPitch,
                rawTargetYaw,
                rawTargetPitch,
                inAttackWindow,
                ticksSinceLastAttack,
                bioModel,
                distributionGuard.getSuspicionRisk(),
                applyingForcedMiss ? forcedMissYawOffset : 0.0f,
                applyingForcedMiss ? forcedMissPitchOffset : 0.0f
        );

        float yawGap = Math.abs(Mth.wrapDegrees(modulatedTarget[0] - currentYaw));
        if (inertiaModulator.isRecoveringFollowThrough()) {
            state = RotationState.OVERSHOOT_RECOVERY;
        } else if (yawGap > 14.0f) {
            state = RotationState.ACQUIRING;
        } else {
            state = RotationState.TRACKING;
        }

        // 5. Анизотропный пружинно-демпферный мотор второго порядка (раздельная динамика Yaw и Pitch)
        float angularWidth = (float) Math.toDegrees(2.0 * Math.atan2(
                Math.max(0.32, target.getBbWidth() * 0.5),
                Math.max(0.45, dist3D)
        ));

        float[] motorDelta = springMotor.integrateStep(
                currentYaw,
                currentPitch,
                modulatedTarget[0],
                modulatedTarget[1],
                angularWidth,
                bioModel,
                inertiaModulator.getComplianceFactor(inAttackWindow, applyingForcedMiss),
                isAirborne,
                dist3D,
                random
        );

        // 6. Спектрально-корректный фликер-шум кисти (1/f розовый шум + высокочастотный микротремор)
        float[] tremorDelta = microTremor.sample(
                bioModel,
                inAttackWindow,
                isAirborne,
                Math.hypot(motorDelta[0], motorDelta[1])
        );

        float candidateDy = motorDelta[0] + tremorDelta[0];
        float candidateDp = motorDelta[1] + tremorDelta[1];

        // 7. Фильтр вертикальной динамики (естественная инерция по Pitch при прыжках, без "приклеенности")
        candidateDp = pitchLagFilter.process(
                candidateDy,
                candidateDp,
                isAirborne,
                playerVel.y,
                target.getDeltaMovement().y
        );

        // 8. Статистический корректор распределения дельт (против детектов энтропии и автокорреляции)
        float[] guardedDelta = distributionGuard.conditionDelta(
                candidateDy,
                candidateDp,
                inAttackWindow,
                random
        );

        // 9. Аппаратное GCD-квантование сенсора мыши
        double sensitivity = getMouseSensitivity(client);
        float[] quantized = gcdQuantizer.quantize(
                currentYaw,
                currentPitch,
                guardedDelta[0],
                guardedDelta[1],
                sensitivity
        );

        lastDeltaYaw = quantized[0];
        lastDeltaPitch = quantized[1];
        currentYaw += lastDeltaYaw;
        currentPitch = Mth.clamp(currentPitch + lastDeltaPitch, -89.9f, 89.9f);
        disengageTicks = 0;

        // 10. Обновление окна аудита распределения
        distributionGuard.recordCommittedStep(lastDeltaYaw, lastDeltaPitch, ticksSinceLastAttack == 0);
    }

    public void tickIdle() {
        tickIdle(activeConfig);
    }

    public void tickIdle(BiomechanicalConfig config) {
        if (config != null) {
            this.activeConfig = config;
        }

        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) {
            state = RotationState.IDLE;
            return;
        }

        activeEntityId = -1;
        lastTarget = null;
        ticksSinceLastAttack = Math.min(ticksSinceLastAttack + 1, 200);
        imminentAttackTicks = -1;
        wasAirborne = false;

        float playerYaw = client.player.getYRot();
        float playerPitch = client.player.getXRot();
        float yawDiff = Mth.wrapDegrees(playerYaw - currentYaw);
        float pitchDiff = playerPitch - currentPitch;

        if (Math.hypot(yawDiff, pitchDiff) < 0.35 || disengageTicks > 16) {
            currentYaw = playerYaw;
            currentPitch = playerPitch;
            lastDeltaYaw = 0.0f;
            lastDeltaPitch = 0.0f;
            springMotor.syncState(currentYaw, currentPitch);
            state = RotationState.IDLE;
            return;
        }

        state = RotationState.DISENGAGING;
        disengageTicks++;
        bioModel.step(activeConfig);

        // Плавная S-кривая возврата камеры игроку (Smoothstep)
        float progress = Mth.clamp(disengageTicks / 14.0f, 0.0f, 1.0f);
        float smoothWeight = Mth.clamp(0.18f + progress * progress * (3.0f - 2.0f * progress) * 0.48f, 0.18f, 0.66f);

        float[] tremor = microTremor.sample(bioModel, false, false, Math.hypot(yawDiff, pitchDiff));
        float rawDy = yawDiff * smoothWeight + tremor[0] * 0.40f;
        float rawDp = pitchDiff * smoothWeight + tremor[1] * 0.30f;

        double sens = getMouseSensitivity(client);
        float[] quantized = gcdQuantizer.quantize(
                currentYaw,
                currentPitch,
                rawDy,
                rawDp,
                sens
        );

        lastDeltaYaw = quantized[0];
        lastDeltaPitch = quantized[1];
        currentYaw += lastDeltaYaw;
        currentPitch = Mth.clamp(currentPitch + lastDeltaPitch, -89.9f, 89.9f);
    }

    public void notifyPreAttackWindow(int ticksUntilSwing) {
        this.imminentAttackTicks = Mth.clamp(ticksUntilSwing, 0, 5);
    }

    public void notifyAttackPerformed() {
        ticksSinceLastAttack = 0;
        imminentAttackTicks = -1;
        inertiaModulator.onHitLanded(lastDeltaYaw, lastDeltaPitch, bioModel);
        surfaceScanner.onHitImpacted(random, wasAirborne, lastDeltaYaw);
        springMotor.onImpulse(random, 0.45f);
        distributionGuard.markLastStepAsAttack();

        consecutiveLandedHits++;
        if (consecutiveLandedHits >= nextForcedMissThreshold) {
            forcedMissScheduled = true;
            forcedMissTicksActive = 0;
            float sideSign = Math.abs(lastDeltaYaw) > 0.14f
                    ? Math.signum(lastDeltaYaw)
                    : (random.nextBoolean() ? 1.0f : -1.0f);
            forcedMissYawOffset = sideSign * (3.6f + random.nextFloat() * 2.1f);
            forcedMissPitchOffset = (float) random.nextGaussian() * 0.45f;
        }
    }

    public void notifyAttackSwingMiss() {
        ticksSinceLastAttack = 0;
        imminentAttackTicks = -1;
        inertiaModulator.onSwingMissed(bioModel);
        springMotor.onImpulse(random, 0.30f);
    }

    public boolean isForcedMissScheduled() {
        return forcedMissScheduled;
    }

    public void notifyForcedMissExecuted() {
        consecutiveLandedHits = 0;
        nextForcedMissThreshold = 10 + random.nextInt(5);
        forcedMissScheduled = false;
        forcedMissTicksActive = 0;
        forcedMissYawOffset = 0.0f;
        forcedMissPitchOffset = 0.0f;
        notifyAttackSwingMiss();
    }

    public boolean isEngagedOrDisengaging() {
        return state != RotationState.IDLE;
    }

    public boolean isDisengaging() {
        return state == RotationState.DISENGAGING;
    }

    public boolean isBufferDrainActive() {
        return distributionGuard.getSuspicionRisk() > 0.38f;
    }

    public boolean isReadyToClickOnTarget() {
        return isReadyToClickOnTarget(lastTarget, lastMaxRange);
    }

    public boolean isReadyToClickOnTarget(LivingEntity target) {
        return isReadyToClickOnTarget(target, lastMaxRange);
    }

    public boolean isReadyToClickOnTarget(LivingEntity target, double maxRange) {
        if (target == null || !target.isAlive() || state == RotationState.IDLE || state == RotationState.DISENGAGING) {
            return false;
        }
        return isCrosshairOnTarget(target, maxRange);
    }

    public boolean isCrosshairOnTarget(LivingEntity target, float maxRange) {
        return isCrosshairNearTarget(target, (double) maxRange, 0.04);
    }

    public boolean isCrosshairOnTarget(LivingEntity target, double maxRange) {
        return isCrosshairNearTarget(target, maxRange, 0.04);
    }

    public boolean isCrosshairNearTarget(LivingEntity target, float maxRange, double expandMargin) {
        return isCrosshairNearTarget(target, (double) maxRange, expandMargin);
    }

    public boolean isCrosshairNearTarget(LivingEntity target, double maxRange, double expandMargin) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null || target == null) {
            return false;
        }
        Vec3 eyePos = client.player.getEyePosition();
        Vec3 lookVec = getRotationVector(currentYaw, currentPitch);
        Vec3 endVec = eyePos.add(lookVec.scale(maxRange));
        AABB expanded = target.getBoundingBox().inflate(expandMargin);
        return expanded.clip(eyePos, endVec).isPresent();
    }

    public boolean shouldSimulateStrafeMiss() {
        return targetPredictor.isRecentDirectionChange()
                && random.nextFloat() < (0.048f + bioModel.fatigue * 0.035f);
    }

    public boolean shouldSimulateStrafeMiss(LivingEntity target, float maxRange) {
        return shouldSimulateStrafeMiss((double) maxRange);
    }

    public boolean shouldSimulateStrafeMiss(double maxRange) {
        this.lastMaxRange = maxRange;
        return shouldSimulateStrafeMiss();
    }

    public boolean shouldJitterAttackTick() {
        return distributionGuard.getSuspicionRisk() < 0.44f && random.nextFloat() < 0.11f;
    }

    public float getYaw() {
        return currentYaw;
    }

    public float getPitch() {
        return currentPitch;
    }

    public float getSuspicionRisk() {
        return distributionGuard.getSuspicionRisk();
    }

    public RotationState getState() {
        return state;
    }

    private static double getMouseSensitivity(Minecraft client) {
        if (client != null && client.options != null && client.options.sensitivity() != null) {
            Double val = client.options.sensitivity().get();
            if (val != null) {
                return val;
            }
        }
        return 0.5;
    }

    private static float[] computeLookAngles(Vec3 from, Vec3 to) {
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
        return new float[]{yaw, Mth.clamp(pitch, -89.9f, 89.9f)};
    }

    private static Vec3 getRotationVector(float yaw, float pitch) {
        float f = pitch * 0.017453292F;
        float g = -yaw * 0.017453292F;
        float h = Mth.cos(g);
        float i = Mth.sin(g);
        float j = Mth.cos(f);
        float k = Mth.sin(f);
        return new Vec3(i * j, -k, h * j);
    }

    // =========================================================================
    // 1. Сессионная биомеханическая модель (Ornstein-Uhlenbeck + утомление)
    // =========================================================================
    private static final class SessionBiomechanicalModel {
        private final Random random;
        private int elapsedTicks;
        private int nextRegimeShiftTick;
        private GripProfile currentProfile = GripProfile.HYBRID_BALANCED;

        float yawSpringOmega;      // Собственная частота пружины по Yaw (рад/тик)
        float pitchSpringOmega;    // Собственная частота пружины по Pitch (ниже Yaw для естественной задержки)
        float yawDampingRatio;     // Коэффициент демпфирования zeta (< 1.0 допускает живой микроперелёт)
        float pitchDampingRatio;
        float fittsBaseTime;
        float fittsSlope;
        float motorNoiseGain;
        float tremorYawAmp;
        float tremorPitchAmp;
        float overshootChance;
        float fatigue;
        int reactionLagTicks;

        private float targetYawOmega;
        private float targetPitchOmega;
        private float targetTremorYaw;
        private float targetOvershootChance;

        SessionBiomechanicalModel(Random random) {
            this.random = random;
            reset(new BiomechanicalConfig());
        }

        void reset(BiomechanicalConfig config) {
            GripProfile profile = (config != null && config.gripProfile != null)
                    ? config.gripProfile
                    : GripProfile.HYBRID_BALANCED;
            float speedMul = config != null ? config.speedMultiplier : 1.0f;
            float tremorMul = config != null ? config.tremorMultiplier : 1.0f;
            float overMul = config != null ? config.overshootMultiplier : 1.0f;

            this.currentProfile = profile;
            this.elapsedTicks = 0;
            this.fatigue = 0.10f + random.nextFloat() * 0.16f;
            this.reactionLagTicks = profile.baseReactionTicks;

            // Анизотропные частоты: по горизонтали кисть быстрее (0.82..1.05), по вертикали мягче (0.58..0.76)
            this.yawSpringOmega = this.targetYawOmega = Mth.clamp(
                    (0.86f + random.nextFloat() * 0.14f) * profile.responsivenessScale * speedMul,
                    0.55f,
                    1.35f
            );
            this.pitchSpringOmega = this.targetPitchOmega = Mth.clamp(
                    (0.62f + random.nextFloat() * 0.12f) * profile.responsivenessScale * speedMul,
                    0.42f,
                    1.05f
            );

            // Слабонедодемпфированная система по Yaw (0.76..0.90) и критически демпфированная по Pitch (0.90..1.04)
            this.yawDampingRatio = 0.78f + random.nextFloat() * 0.12f;
            this.pitchDampingRatio = 0.90f + random.nextFloat() * 0.14f;

            this.fittsBaseTime = (0.85f + random.nextFloat() * 0.25f) / Math.max(0.6f, profile.responsivenessScale * speedMul);
            this.fittsSlope = (0.52f + random.nextFloat() * 0.16f) / Math.max(0.6f, profile.responsivenessScale * speedMul);
            this.motorNoiseGain = 0.048f + random.nextFloat() * 0.025f;

            this.tremorYawAmp = this.targetTremorYaw = (0.14f + random.nextFloat() * 0.06f) * profile.tremorScale * tremorMul;
            this.tremorPitchAmp = this.tremorYawAmp * 0.55f;

            this.overshootChance = this.targetOvershootChance = Mth.clamp(
                    (0.28f + random.nextFloat() * 0.14f) * profile.overshootScale * overMul,
                    0.12f,
                    0.65f
            );

            this.nextRegimeShiftTick = 300 + random.nextInt(320);
        }

        void step(BiomechanicalConfig config) {
            GripProfile profile = (config != null && config.gripProfile != null)
                    ? config.gripProfile
                    : GripProfile.HYBRID_BALANCED;
            if (profile != currentProfile) {
                reset(config);
                return;
            }
            if (config != null && !config.adaptiveDrift) {
                return;
            }

            float speedMul = config != null ? config.speedMultiplier : 1.0f;
            float tremorMul = config != null ? config.tremorMultiplier : 1.0f;
            float overMul = config != null ? config.overshootMultiplier : 1.0f;

            elapsedTicks++;
            if (elapsedTicks >= nextRegimeShiftTick) {
                fatigue = Mth.clamp(fatigue + (float) random.nextGaussian() * 0.07f, 0.05f, 0.82f);
                targetYawOmega = Mth.clamp(
                        (0.88f - fatigue * 0.08f + (float) random.nextGaussian() * 0.05f) * profile.responsivenessScale * speedMul,
                        0.55f,
                        1.35f
                );
                targetPitchOmega = Mth.clamp(
                        (0.64f - fatigue * 0.06f + (float) random.nextGaussian() * 0.04f) * profile.responsivenessScale * speedMul,
                        0.42f,
                        1.05f
                );
                targetTremorYaw = Mth.clamp(
                        (0.15f + fatigue * 0.06f + (float) random.nextGaussian() * 0.025f) * profile.tremorScale * tremorMul,
                        0.06f,
                        0.34f
                );
                targetOvershootChance = Mth.clamp(
                        (0.30f + fatigue * 0.12f + (float) random.nextGaussian() * 0.05f) * profile.overshootScale * overMul,
                        0.12f,
                        0.65f
                );

                if (random.nextFloat() < 0.30f) {
                    reactionLagTicks = profile.baseReactionTicks + (fatigue > 0.58f ? 1 : 0);
                }
                nextRegimeShiftTick = elapsedTicks + 300 + random.nextInt(320);
            }

            float theta = 0.020f;
            yawSpringOmega = ouStep(yawSpringOmega, targetYawOmega, theta, 0.0030f, 0.55f, 1.35f);
            pitchSpringOmega = ouStep(pitchSpringOmega, targetPitchOmega, theta, 0.0025f, 0.42f, 1.05f);
            tremorYawAmp = ouStep(tremorYawAmp, targetTremorYaw, theta, 0.0018f, 0.06f, 0.34f);
            tremorPitchAmp = tremorYawAmp * 0.55f;
            overshootChance = ouStep(overshootChance, targetOvershootChance, theta, 0.0030f, 0.12f, 0.65f);
        }

        private float ouStep(float cur, float mean, float theta, float sigma, float min, float max) {
            return Mth.clamp(cur + theta * (mean - cur) + (float) random.nextGaussian() * sigma, min, max);
        }
    }

    // =========================================================================
    // 2. Буфер зрительного восприятия + предсказание кинематики стрейфа
    // =========================================================================
    private static final class KinematicTargetPredictor {
        private static final int BUFFER_SIZE = 10;
        private final Vec3[] posHistory = new Vec3[BUFFER_SIZE];
        private final Vec3[] velHistory = new Vec3[BUFFER_SIZE];
        private int head = 0;
        private int size = 0;
        private int ticksSinceDirectionFlip = 50;

        void reset() {
            head = 0;
            size = 0;
            ticksSinceDirectionFlip = 50;
        }

        Vec3 observeAndPredict(LivingEntity target, int lagTicks, boolean isAirborne) {
            Vec3 pos = target.position();
            Vec3 vel = target.getDeltaMovement();

            if (size > 0) {
                int prevIdx = (head - 1 + BUFFER_SIZE) % BUFFER_SIZE;
                Vec3 prevVel = velHistory[prevIdx];
                double dotXZ = prevVel.x * vel.x + prevVel.z * vel.z;
                double lenProductSq = (prevVel.x * prevVel.x + prevVel.z * prevVel.z)
                        * (vel.x * vel.x + vel.z * vel.z);
                if (lenProductSq > 1.0e-5 && dotXZ < 0.0) {
                    ticksSinceDirectionFlip = 0;
                } else {
                    ticksSinceDirectionFlip++;
                }
            }

            posHistory[head] = pos;
            velHistory[head] = vel;
            head = (head + 1) % BUFFER_SIZE;
            size = Math.min(size + 1, BUFFER_SIZE);

            int clampedLag = Mth.clamp(lagTicks, 0, size - 1);
            int readIdx = (head - 1 - clampedLag + BUFFER_SIZE) % BUFFER_SIZE;
            Vec3 delayedPos = posHistory[readIdx];
            Vec3 delayedVel = velHistory[readIdx];

            // После резкой смены направления стрейфа человек первые 2 тика опаздывает с упреждением
            double leadFactor = ticksSinceDirectionFlip <= 2 ? 0.14 : 0.42;
            double verticalLead = isAirborne ? 0.25 : 0.18;

            return new Vec3(
                    delayedPos.x + delayedVel.x * leadFactor,
                    delayedPos.y + delayedVel.y * verticalLead,
                    delayedPos.z + delayedVel.z * leadFactor
            );
        }

        boolean isRecentDirectionChange() {
            return ticksSinceDirectionFlip <= 2;
        }
    }

    // =========================================================================
    // 3. Сканер поверхности хитбокса на базе кубических сплайнов Эрмита:
    //    - Одна стабильная точка в верхней части торса на цель (почти без мультипоинта, как на видео)
    //    - Редкая медленная подстройка якоря, микродрейф <1% хитбокса
    //    - Небольшое упреждение по относительной скорости цели
    // =========================================================================
    private static final class HermiteSurfaceScanner {
        private final Random random;
        private final VossPinkNoise noiseX;
        private final VossPinkNoise noiseY;
        private final VossPinkNoise noiseZ;

        // Якорная модель: одна точка наводки на цель, без блуждания по хитбоксу.
        // Значения относительные (0..1 внутри AABB). Некалиброваны по игре, взяты из оценки видео.
        private static final double ANCHOR_SPREAD_XZ = 0.045;
        private static final double ANCHOR_SPREAD_Y = 0.030;
        private static final double ANCHOR_Y_GROUND = 0.72;
        // В прыжке цель — голова (центр головы игрока ~0,90 высоты AABB)
        private static final double HEAD_Y = 0.90;
        private static final double HEAD_SPREAD_Y = 0.025;
        private static final int JUMP_BLEND_MIN_TICKS = 6;
        private static final int JUMP_BLEND_SPAN_TICKS = 5;
        private static final double DRIFT_AMP_XZ = 0.006;
        private static final double DRIFT_AMP_Y = 0.004;
        private static final int RETARGET_MIN_TICKS = 60;
        private static final int RETARGET_SPAN_TICKS = 60;

        private Vec3 p0 = new Vec3(0.50, 0.74, 0.50);
        private Vec3 v0 = Vec3.ZERO;
        private Vec3 p1 = new Vec3(0.50, 0.76, 0.50);
        private Vec3 v1 = Vec3.ZERO;

        private float splineT = 1.0f;
        private float splineRate = 0.065f;
        private float postHitFollowBiasX = 0.0f;
        private float postHitFollowBiasY = 0.0f;
        // 1.0 на земле (кэп по нижней части цели выше игрока активен), 0.0 в воздухе; меняется плавно
        private double lowerCapWeight = 1.0;

        HermiteSurfaceScanner(Random random) {
            this.random = random;
            this.noiseX = new VossPinkNoise(random);
            this.noiseY = new VossPinkNoise(random);
            this.noiseZ = new VossPinkNoise(random);
        }

        void reset() {
            p0 = new Vec3(0.50, 0.74, 0.50);
            v0 = Vec3.ZERO;
            p1 = new Vec3(0.50, 0.76, 0.50);
            v1 = Vec3.ZERO;
            splineT = 1.0f;
            splineRate = 0.065f;
            lowerCapWeight = 1.0;
            postHitFollowBiasX = 0.0f;
            postHitFollowBiasY = 0.0f;
        }

        void onTargetAcquired(Random rnd, boolean isAirborne) {
            p0 = new Vec3(0.50, isAirborne ? HEAD_Y : ANCHOR_Y_GROUND, 0.50);
            v0 = Vec3.ZERO;
            scheduleNextSpline(rnd, isAirborne, ANCHOR_SPREAD_XZ);
        }

        void onJumpPhaseChanged(boolean isAirborne, Random rnd) {
            // Отрыв/приземление: быстрый, но плавный переход якоря между грудью (земля) и головой (воздух)
            scheduleNextSpline(rnd, isAirborne, ANCHOR_SPREAD_XZ);
            splineRate = 1.0f / (JUMP_BLEND_MIN_TICKS + rnd.nextInt(JUMP_BLEND_SPAN_TICKS));

        }

        void onHitImpacted(Random rnd, boolean isAirborne, float lastDeltaYaw) {
            // После удара прицел чуть проскальзывает в сторону движения кисти и слегка вниз
            // Удар не сдвигает точку наводки: инерционный увод прицела делает CombatInertiaModulator по углам
            postHitFollowBiasX = 0.0f;
            postHitFollowBiasY = 0.0f;
        }

        private void scheduleNextSpline(Random rnd, boolean isAirborne, double spreadXZ) {
            Vec3 currentPos = evalHermitePos(p0, v0, p1, v1, splineT);
            Vec3 currentVel = evalHermiteVel(p0, v0, p1, v1, splineT).scale(0.35);

            p0 = currentPos;
            v0 = currentVel;

            double nx = Mth.clamp(0.50 + rnd.nextGaussian() * spreadXZ, 0.40, 0.60);
            double nz = Mth.clamp(0.50 + rnd.nextGaussian() * spreadXZ, 0.40, 0.60);

            // В воздухе якорь только на голове (0.84..0.96), на земле — верхняя часть торса (0.62..0.80)
            double baseHeight = isAirborne ? HEAD_Y : ANCHOR_Y_GROUND;
            double heightSpread = isAirborne ? HEAD_SPREAD_Y : ANCHOR_SPREAD_Y;
            double ny = Mth.clamp(
                    baseHeight + rnd.nextGaussian() * heightSpread,
                    isAirborne ? 0.84 : 0.62,
                    isAirborne ? 0.96 : 0.80
            );

            p1 = new Vec3(nx, ny, nz);
            v1 = Vec3.ZERO;

            splineT = 0.0f;
            // Редкая плавная подстройка якоря раз в 60-120 тиков
            splineRate = 1.0f / (RETARGET_MIN_TICKS + rnd.nextInt(RETARGET_SPAN_TICKS));
        }

        Vec3 evaluateAimPoint(
                Vec3 eyePos,
                Vec3 playerVel,
                AABB box,
                Vec3 targetVel,
                SessionBiomechanicalModel bio,
                boolean isAirborne,
                double dist3D,
                double maxRange,
                int ticksSinceAttack
        ) {
            if (splineT >= 1.0f) {
                scheduleNextSpline(random, isAirborne, ANCHOR_SPREAD_XZ);
            } else {
                splineT = Math.min(1.0f, splineT + splineRate);
            }

            Vec3 splinePos = evalHermitePos(p0, v0, p1, v1, splineT);

            // Затухание пост-ударного смещения
            postHitFollowBiasX *= 0.84f;
            postHitFollowBiasY *= 0.82f;

            // Непрерывный 1/f дрейф точки прицеливания по поверхности хитбокса
            double driftAmp = DRIFT_AMP_XZ + bio.fatigue * 0.003;
            double ox = noiseX.next() * driftAmp;
            double oy = noiseY.next() * DRIFT_AMP_Y;
            double oz = noiseZ.next() * driftAmp;

            // Учёт относительного движения при стрейфах (создаёт естественное отставание по краю хитбокса)
            Vec3 relVel = targetVel.subtract(playerVel);
            double relLeadX = Mth.clamp(relVel.x * 0.10, -0.06, 0.06);
            double relLeadZ = Mth.clamp(relVel.z * 0.10, -0.06, 0.06);

            double minY = isAirborne ? 0.82 : 0.50;
            double maxY = isAirborne ? 0.97 : 0.88;

            double normX = Mth.clamp(splinePos.x + ox + relLeadX + postHitFollowBiasX, 0.20, 0.80);
            double normY = Mth.clamp(splinePos.y + oy + postHitFollowBiasY, minY, maxY);
            double normZ = Mth.clamp(splinePos.z + oz + relLeadZ, 0.20, 0.80);

            double wx = Mth.lerp(normX, box.minX, box.maxX);
            double wy = Mth.lerp(normY, box.minY, box.maxY);
            double wz = Mth.lerp(normZ, box.minZ, box.maxZ);

            // На дальней дистанции удара смещаем точку ближе к обращённой к игроку грани хитбокса
            if (dist3D > maxRange * 0.78) {
                Vec3 center = box.getCenter();
                Vec3 toEye = eyePos.subtract(center);
                double horizLen = Math.hypot(toEye.x, toEye.z);
                if (horizLen > 1.0e-4) {
                    double halfW = (box.maxX - box.minX) * 0.30;
                    double halfD = (box.maxZ - box.minZ) * 0.30;
                    wx = Mth.lerp(0.32, wx, center.x + (toEye.x / horizLen) * halfW);
                    wz = Mth.lerp(0.32, wz, center.z + (toEye.z / horizLen) * halfD);
                }
            }

            // Если противник выше игрока (например, подпрыгнул или стоит на блоке) —
            // естественно целимся в нижнюю/среднюю часть хитбокса, как на видео при выходе из ямы
            lowerCapWeight = isAirborne ? Math.max(0.0, lowerCapWeight - 0.15) : Math.min(1.0, lowerCapWeight + 0.15);
            double heightDelta = box.minY - eyePos.y;
            if (heightDelta > 0.35 && lowerCapWeight > 0.0) {
                double lowerCapY = Mth.lerp(0.42, box.minY, box.maxY);
                wy = Mth.lerp(lowerCapWeight, wy, Math.min(wy, lowerCapY));
            }

            return new Vec3(wx, wy, wz);
        }

        private static Vec3 evalHermitePos(Vec3 p0, Vec3 m0, Vec3 p1, Vec3 m1, float t) {
            float t2 = t * t;
            float t3 = t2 * t;
            float h00 = 2.0f * t3 - 3.0f * t2 + 1.0f;
            float h10 = t3 - 2.0f * t2 + t;
            float h01 = -2.0f * t3 + 3.0f * t2;
            float h11 = t3 - t2;
            return p0.scale(h00).add(m0.scale(h10)).add(p1.scale(h01)).add(m1.scale(h11));
        }

        private static Vec3 evalHermiteVel(Vec3 p0, Vec3 m0, Vec3 p1, Vec3 m1, float t) {
            float t2 = t * t;
            float dh00 = 6.0f * t2 - 6.0f * t;
            float dh10 = 3.0f * t2 - 4.0f * t + 1.0f;
            float dh01 = -6.0f * t2 + 6.0f * t;
            float dh11 = 3.0f * t2 - 2.0f * t;
            return p0.scale(dh00).add(m0.scale(dh10)).add(p1.scale(dh01)).add(m1.scale(dh11));
        }
    }

    // =========================================================================
    // 4. Модулятор боевой инерции (перелёты на разворотах, увод после удара)
    // =========================================================================
    private static final class CombatInertiaModulator {
        private final Random random;
        private float followThroughYaw = 0.0f;
        private float followThroughPitch = 0.0f;
        private int recoveryTicks = 0;
        private float wanderYaw = 0.0f;
        private float wanderPitch = 0.0f;

        CombatInertiaModulator(Random random) {
            this.random = random;
        }

        void reset() {
            followThroughYaw = 0.0f;
            followThroughPitch = 0.0f;
            recoveryTicks = 0;
            wanderYaw = 0.0f;
            wanderPitch = 0.0f;
        }

        void onHitLanded(float lastDy, float lastDp, SessionBiomechanicalModel bio) {
            // Инерционный проскок после удара (особенно при активном движении мыши)
            if (random.nextFloat() < bio.overshootChance * 1.15f) {
                float dirYaw = Math.abs(lastDy) > 0.15f ? Math.signum(lastDy) : (random.nextBoolean() ? 1.0f : -1.0f);
                followThroughYaw = dirYaw * (0.95f + random.nextFloat() * 1.45f);
                followThroughPitch = (0.25f + random.nextFloat() * 0.55f) * (random.nextFloat() < 0.70f ? 1.0f : -1.0f);
                recoveryTicks = 2 + random.nextInt(3);
            }
            wanderYaw += (float) random.nextGaussian() * 0.45f;
            wanderPitch += (float) random.nextGaussian() * 0.22f;
        }

        void onSwingMissed(SessionBiomechanicalModel bio) {
            float dirYaw = random.nextBoolean() ? 1.0f : -1.0f;
            followThroughYaw = dirYaw * (1.25f + bio.fatigue * 0.95f);
            followThroughPitch = (float) random.nextGaussian() * 0.35f;
            recoveryTicks = 3 + random.nextInt(2);
        }

        float[] modulate(
                float currentYaw,
                float currentPitch,
                float targetYaw,
                float targetPitch,
                boolean inAttackWindow,
                int ticksSinceAttack,
                SessionBiomechanicalModel bio,
                float suspicionRisk,
                float forcedMissYaw,
                float forcedMissPitch
        ) {
            float yawErr = Mth.wrapDegrees(targetYaw - currentYaw);

            // Перелёт при резком развороте за стрейфом противника
            if (forcedMissYaw == 0.0f
                    && recoveryTicks == 0
                    && Math.abs(yawErr) > 7.5f
                    && Math.abs(yawErr) < 28.0f
                    && random.nextFloat() < bio.overshootChance * 0.35f) {
                followThroughYaw = Math.signum(yawErr) * (0.85f + random.nextFloat() * 1.10f);
                followThroughPitch = (float) random.nextGaussian() * 0.25f;
                recoveryTicks = 2 + random.nextInt(2);
            }

            if (recoveryTicks > 0) {
                recoveryTicks--;
                followThroughYaw *= 0.62f;
                followThroughPitch *= 0.60f;
            } else {
                followThroughYaw *= 0.40f;
                followThroughPitch *= 0.40f;
            }

            // Непрерывное блуждание точки прицеливания (убирает "мёртвую" фиксацию)
            wanderYaw = Mth.clamp(wanderYaw * 0.86f + (float) random.nextGaussian() * 0.08f, -1.6f, 1.6f);
            wanderPitch = Mth.clamp(wanderPitch * 0.85f + (float) random.nextGaussian() * 0.05f, -1.1f, 1.1f);

            float riskBoost = suspicionRisk > 0.35f ? 1.25f : 1.0f;
            float outYaw = targetYaw + (followThroughYaw + wanderYaw) * riskBoost + forcedMissYaw;
            float outPitch = Mth.clamp(
                    targetPitch + (followThroughPitch + wanderPitch) * riskBoost + forcedMissPitch,
                    -89.9f,
                    89.9f
            );
            return new float[]{outYaw, outPitch};
        }

        float getComplianceFactor(boolean inAttackWindow, boolean applyingForcedMiss) {
            if (applyingForcedMiss || recoveryTicks > 0) {
                return 0.72f;
            }
            if (inAttackWindow) {
                return 0.82f;
            }
            return 1.0f;
        }

        boolean isRecoveringFollowThrough() {
            return recoveryTicks > 0;
        }
    }

    // =========================================================================
    // 5. Анизотропный пружинно-демпферный мотор второго порядка (Yaw / Pitch)
    //    Уравнение: d^2(theta)/dt^2 + 2 * zeta * omega * d(theta)/dt + omega^2 * err = 0
    // =========================================================================
    private static final class AnisotropicSpringDamperMotor {
        private final Random random;
        private float velYaw = 0.0f;
        private float velPitch = 0.0f;
        private float prevStepYaw = 0.0f;
        private float prevStepPitch = 0.0f;

        private float submovementScale = 1.0f;
        private float crossAxisCoupling = 0.02f;
        private float lastAngularDist = 0.0f;

        AnisotropicSpringDamperMotor(Random random) {
            this.random = random;
            onImpulse(random, 0.0f);
        }

        void syncState(float yaw, float pitch) {
            velYaw *= 0.25f;
            velPitch *= 0.25f;
            prevStepYaw *= 0.25f;
            prevStepPitch *= 0.25f;
        }

        void reset(float yaw, float pitch) {
            velYaw = 0.0f;
            velPitch = 0.0f;
            prevStepYaw = 0.0f;
            prevStepPitch = 0.0f;
            lastAngularDist = 0.0f;
            onImpulse(random, 0.0f);
        }

        void onImpulse(Random rnd, float strength) {
            submovementScale = Mth.clamp(1.0f + (float) rnd.nextGaussian() * 0.09f, 0.82f, 1.22f);
            crossAxisCoupling = (float) rnd.nextGaussian() * 0.036f;
            velYaw *= (1.0f - strength * 0.25f);
            velPitch *= (1.0f - strength * 0.20f);
        }

        float[] integrateStep(
                float currentYaw,
                float currentPitch,
                float targetYaw,
                float targetPitch,
                float angularTargetWidth,
                SessionBiomechanicalModel bio,
                float complianceFactor,
                boolean isAirborne,
                double dist3D,
                Random rnd
        ) {
            float errYaw = Mth.wrapDegrees(targetYaw - currentYaw);
            float errPitch = targetPitch - currentPitch;
            float angularDist = (float) Math.hypot(errYaw, errPitch);

            if (angularDist < 0.03f && Math.hypot(velYaw, velPitch) < 0.04f) {
                velYaw = 0.0f;
                velPitch = 0.0f;
                prevStepYaw = 0.0f;
                prevStepPitch = 0.0f;
                return new float[]{0.0f, 0.0f};
            }

            if (angularDist > lastAngularDist + 5.0f) {
                onImpulse(rnd, 0.15f);
            }
            lastAngularDist = angularDist;

            // Закон Фиттса масштабирует жёсткость пружины в зависимости от индекса сложности (ID)
            float id = (float) (Math.log((angularDist / Math.max(2.0f, angularTargetWidth)) + 1.0) / Math.log(2.0));
            float fittsFactor = Mth.clamp(1.18f / (1.0f + 0.14f * id), 0.72f, 1.25f) * submovementScale * complianceFactor;

            // В ближнем клинче (< 1.6 блока) угловая скорость цели выше — чуть повышаем отклик Yaw
            float closeCombatBoost = dist3D < 1.75 ? 1.14f : 1.0f;

            float omegaY = bio.yawSpringOmega * fittsFactor * closeCombatBoost;
            float zetaY = bio.yawDampingRatio;

            // По Pitch делаем более мягкую частоту, чтобы в прыжке камера не была "приварена" к голове
            float omegaP = bio.pitchSpringOmega * fittsFactor * (isAirborne ? 0.88f : 0.96f);
            float zetaP = bio.pitchDampingRatio;

            // Полунеявное интегрирование Эйлера (Semi-implicit Euler) для пружины 2-го порядка
            float accelYaw = (omegaY * omegaY) * errYaw - (2.0f * zetaY * omegaY) * velYaw;
            float accelPitch = (omegaP * omegaP) * errPitch - (2.0f * zetaP * omegaP) * velPitch;

            velYaw += accelYaw;
            velPitch += accelPitch;

            // Ограничение максимальной угловой скорости кисти за 1 тик (50 мс)
            float maxVelYaw = 26.0f + angularDist * 0.42f;
            float maxVelPitch = 16.5f + angularDist * 0.30f;
            velYaw = Mth.clamp(velYaw, -maxVelYaw, maxVelYaw);
            velPitch = Mth.clamp(velPitch, -maxVelPitch, maxVelPitch);

            float stepYaw = velYaw;
            float stepPitch = velPitch;

            // Естественная анатомическая дуга кисти (при горизонтальном взмахе кисть чуть ведёт по вертикали)
            if (Math.abs(stepYaw) > 2.2f) {
                stepPitch += Math.abs(stepYaw) * crossAxisCoupling;
            }

            // Сигнал-зависимый моторный шум (Harris & Wolpert: дисперсия пропорциональна скорости)
            float speed = (float) Math.hypot(stepYaw, stepPitch);
            if (speed > 0.9f) {
                float sdnSigma = bio.motorNoiseGain * speed;
                stepYaw += Mth.clamp((float) rnd.nextGaussian() * sdnSigma, -sdnSigma * 2.1f, sdnSigma * 2.1f);
                stepPitch += Mth.clamp((float) rnd.nextGaussian() * (sdnSigma * 0.65f), -sdnSigma * 1.4f, sdnSigma * 1.4f);
            }

            // Ограничение рывка (Jerk limit) для плавности ускорения
            float maxJerkYaw = 15.0f + angularDist * 0.45f;
            float maxJerkPitch = 10.5f + angularDist * 0.32f;
            stepYaw = prevStepYaw + Mth.clamp(stepYaw - prevStepYaw, -maxJerkYaw, maxJerkYaw);
            stepPitch = prevStepPitch + Mth.clamp(stepPitch - prevStepPitch, -maxJerkPitch, maxJerkPitch);

            prevStepYaw = stepYaw;
            prevStepPitch = stepPitch;
            return new float[]{stepYaw, stepPitch};
        }
    }

    // =========================================================================
    // 6. Спектрально-корректный фликер-шум (1/f розовый шум + AR(2) тремор)
    // =========================================================================
    private static final class PinkNoiseMicroTremor {
        private final Random random;
        private final VossPinkNoise pinkYaw;
        private final VossPinkNoise pinkPitch;
        private float arY1, arY2;
        private float arP1, arP2;

        PinkNoiseMicroTremor(Random random) {
            this.random = random;
            this.pinkYaw = new VossPinkNoise(random);
            this.pinkPitch = new VossPinkNoise(random);
        }

        void reset() {
            arY1 = arY2 = 0.0f;
            arP1 = arP2 = 0.0f;
        }

        float[] sample(SessionBiomechanicalModel bio, boolean inAttackWindow, boolean isAirborne, double motorSpeed) {
            // При медленном сопровождении амплитуда микродвижений чуть выше, чтобы не было "замирания"
            float idleBoost = motorSpeed < 1.2 ? 1.22f : 0.90f;
            float windowGain = (inAttackWindow ? 1.15f : 0.92f) * idleBoost;

            float epsY = (float) random.nextGaussian() * bio.tremorYawAmp * windowGain;
            float epsP = (float) random.nextGaussian() * bio.tremorPitchAmp * windowGain * (isAirborne ? 0.65f : 1.0f);

            arY1 = Mth.clamp(0.68f * arY1 - 0.19f * arY2 + epsY, -0.95f, 0.95f);
            arY2 = arY1;

            arP1 = Mth.clamp(0.65f * arP1 - 0.18f * arP2 + epsP, -0.55f, 0.55f);
            arP2 = arP1;

            float flickerY = pinkYaw.next() * bio.tremorYawAmp * 0.75f;
            float flickerP = pinkPitch.next() * bio.tremorPitchAmp * 0.75f;

            return new float[]{arY1 + flickerY, arP1 + flickerP};
        }
    }

    // =========================================================================
    // 7. Фильтр вертикальной динамики (убирает резкие скачки Pitch при прыжках)
    // =========================================================================
    private static final class PitchLagFilter {
        private float smoothedPitchDelta = 0.0f;
        private int ticksInAir = 0;

        void reset() {
            smoothedPitchDelta = 0.0f;
            ticksInAir = 0;
        }

        float process(float deltaYaw, float deltaPitch, boolean isAirborne, double selfVelY, double targetVelY) {
            if (isAirborne) {
                ticksInAir++;
            } else {
                ticksInAir = 0;
            }

            // В первые 2 тика отрыва от земли человек не компенсирует прыжок мгновенно;
            // при вертикальном движении цели в яме/на ступеньках (как во втором видео) добавляем мягкую инерцию
            float takeoffLag = (isAirborne && ticksInAir <= 2) ? 0.58f : 1.0f;
            float targetVerticalMotionWeight = Math.abs(targetVelY) > 0.08 ? 0.88f : 1.0f;
            float adjusted = deltaPitch * takeoffLag * targetVerticalMotionWeight;

            // Ограничиваем вертикальный рывок относительно горизонтального движения,
            // оставляя живой ход при прыжках и перепадах высот
            float maxPitchBound = isAirborne ? 11.5f : Math.max(1.2f, Math.abs(deltaYaw) * 1.05f + 1.85f);
            adjusted = Mth.clamp(adjusted, -maxPitchBound, maxPitchBound);

            // Чуть более плавный фильтр вертикальной скорости (меньше дёрганий по Pitch)
            smoothedPitchDelta = Mth.lerp(0.68f, smoothedPitchDelta, adjusted);
            return smoothedPitchDelta;
        }
    }

    // =========================================================================
    // 8. Статистический корректор распределения дельт (против детектов ML/Shard)
    //    Контролирует:
    //    - Отсутствие нулевых/замороженных дельт в момент удара
    //    - Отсутствие периодических пилообразных паттернов (автокорреляция)
    //    - Естественную форму распределения угловых скоростей
    // =========================================================================
    private static final class StatisticalDistributionGuard {
        private static final int WINDOW = 32;
        private final float[] dyRing = new float[WINDOW];
        private final float[] dpRing = new float[WINDOW];
        private final boolean[] hitRing = new boolean[WINDOW];
        private int ptr = 0;
        private int count = 0;
        private float suspicionRisk = 0.08f;

        void reset() {
            ptr = 0;
            count = 0;
            suspicionRisk = 0.08f;
        }

        float[] conditionDelta(float dy, float dp, boolean inAttackWindow, Random rnd) {
            float outDy = dy;
            float outDp = dp;

            // Защита от "заморозки" прицела прямо перед кликом (главный триггер античитов)
            if (inAttackWindow && Math.hypot(outDy, outDp) < 0.08f) {
                float microNudge = (0.14f + rnd.nextFloat() * 0.18f) * (rnd.nextBoolean() ? 1.0f : -1.0f);
                outDy += microNudge;
                outDp += (float) rnd.nextGaussian() * 0.06f;
            }

            // Защита от идеального зеркального повторения предыдущего тика (ping-pong осцилляция)
            if (count >= 2) {
                int prev1 = (ptr - 1 + WINDOW) % WINDOW;
                float lastDy = dyRing[prev1];
                if (Math.abs(outDy + lastDy) < 0.04f && Math.abs(outDy) > 0.35f) {
                    outDy *= 0.65f;
                }
            }

            return new float[]{outDy, outDp};
        }

        void recordCommittedStep(float dy, float dp, boolean attacked) {
            dyRing[ptr] = dy;
            dpRing[ptr] = dp;
            hitRing[ptr] = attacked;
            ptr = (ptr + 1) % WINDOW;
            count = Math.min(count + 1, WINDOW);

            if (count == WINDOW) {
                auditWindow();
            }
        }

        void markLastStepAsAttack() {
            int prev = (ptr - 1 + WINDOW) % WINDOW;
            hitRing[prev] = true;
        }

        private void auditWindow() {
            int frozenHits = 0;
            int signFlipsYaw = 0;
            float prevDy = dyRing[ptr];

            for (int i = 0; i < WINDOW; i++) {
                int idx = (ptr + i) % WINDOW;
                float curDy = dyRing[idx];
                float curDp = dpRing[idx];

                if (i > 0 && Math.abs(curDy) > 0.15f && Math.abs(prevDy) > 0.15f
                        && Math.signum(curDy) != Math.signum(prevDy)) {
                    signFlipsYaw++;
                }
                prevDy = curDy;

                if (hitRing[idx] && i >= 2) {
                    int p1 = (ptr + i - 1) % WINDOW;
                    int p2 = (ptr + i - 2) % WINDOW;
                    if (Math.hypot(dyRing[p1], dpRing[p1]) < 0.03f
                            && Math.hypot(dyRing[p2], dpRing[p2]) < 0.03f) {
                        frozenHits++;
                    }
                }
            }

            float oscillationPenalty = signFlipsYaw > 18 ? (signFlipsYaw - 18) * 0.04f : 0.0f;
            float freezePenalty = frozenHits * 0.14f;
            float instant = Mth.clamp(0.06f + freezePenalty + oscillationPenalty, 0.02f, 0.95f);
            suspicionRisk = suspicionRisk * 0.84f + instant * 0.16f;
        }

        float getSuspicionRisk() {
            return suspicionRisk;
        }
    }

    // =========================================================================
    // 9. Аппаратный квантователь GCD сенсора мыши Minecraft
    // =========================================================================
    private static final class HardwareGcdQuantizer {
        float[] quantize(float currentYaw, float currentPitch, float deltaYaw, float deltaPitch, double sensitivity) {
            float f = (float) (sensitivity * 0.6 + 0.2);
            float gcd = f * f * f * 1.2f;
            if (gcd < 1.0e-5f) {
                return new float[]{deltaYaw, deltaPitch};
            }

            float qYaw = Math.round(deltaYaw / gcd) * gcd;
            float qPitch = Math.round(deltaPitch / gcd) * gcd;

            if (currentPitch + qPitch > 89.9f) {
                qPitch = (float) (Math.floor((89.9f - currentPitch) / gcd) * gcd);
            } else if (currentPitch + qPitch < -89.9f) {
                qPitch = (float) (Math.ceil((-89.9f - currentPitch) / gcd) * gcd);
            }

            return new float[]{qYaw, qPitch};
        }
    }

    // =========================================================================
    // 10. Генератор 1/f розового шума (алгоритм Восса — Маккартни, 6 октав)
    // =========================================================================
    private static final class VossPinkNoise {
        private static final int OCTAVES = 6;
        private final Random random;
        private final float[] state = new float[OCTAVES];
        private int stepCounter = 0;
        private float sum = 0.0f;

        VossPinkNoise(Random random) {
            this.random = random;
            for (int i = 0; i < OCTAVES; i++) {
                state[i] = (float) random.nextGaussian();
                sum += state[i];
            }
        }

        float next() {
            stepCounter++;
            int lowestSetBit = stepCounter & -stepCounter;
            int octave = Integer.numberOfTrailingZeros(lowestSetBit);
            if (octave < OCTAVES) {
                sum -= state[octave];
                state[octave] = (float) random.nextGaussian();
                sum += state[octave];
            }
            float white = (float) random.nextGaussian();
            return (sum + white) / (OCTAVES + 1.0f);
        }
    }
}
