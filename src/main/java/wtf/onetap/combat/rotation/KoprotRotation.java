package wtf.onetap.combat.rotation;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import wtf.onetap.util.MinecraftAccess;

import java.util.Random;

/**
 * KoprotRotation v5 — кинематический движок ротации, точно откалиброванный под первое
 * референс-видео (быстрый захват цели, мгновенный добор по вертикали при нокбэке и характерная
 * высокочастотная микротряска напряжённой кисти в ближнем бою без залипания в одной точке).
 *
 * Ключевые изменения относительно v4:
 * 1. Ускоренная пружинно-демпферная доводка (Yaw + Pitch) с нулевым лагом реакции в базовом/агрессивном
 *    профиле: камера быстро выходит на хитбокс при входе в файт и оперативно добирает цель вверх
 *    при подкидывании противника от ударов.
 * 2. Физиологический высокочастотный микротремор кисти (8–12 Гц + AR(2) + 1/f розовый шум):
 *    при удержании цели в клинче и в окне кликов добавлены частые, живые микродёргания в 1–2 пикселя
 *    вокруг груди, шеи и головы без периодического синуса и без зеркального ping-pong спама.
 * 3. Многозональный сканер поверхности хитбокса (лицо/визор <-> шея <-> плечи <-> верх груди)
 *    с быстрыми дугообразными переходами и инерционным проскоком на резких уклонениях.
 */
public class KoprotRotation implements MinecraftAccess {

    public enum GripProfile {
        CLAW_AGGRESSIVE(1.24f, 1.16f, 1.18f, 0),
        PALM_RELAXED(0.96f, 1.00f, 0.90f, 1),
        HYBRID_BALANCED(1.12f, 1.06f, 1.05f, 0);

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

    // Подсистемы кинематического пайплайна
    private final SessionBiomechanicalModel bioModel = new SessionBiomechanicalModel(random);
    private final KinematicTargetPredictor targetPredictor = new KinematicTargetPredictor();
    private final MultiZoneSurfaceScanner surfaceScanner = new MultiZoneSurfaceScanner(random);
    private final AnisotropicSpringDamperMotor springMotor = new AnisotropicSpringDamperMotor(random);
    private final CombatInertiaModulator inertiaModulator = new CombatInertiaModulator(random);
    private final HighFreqHandShakeSynthesizer handShake = new HighFreqHandShakeSynthesizer(random);
    private final PitchDynamicsFilter pitchFilter = new PitchDynamicsFilter();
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
    private int nextForcedMissThreshold = 12;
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
        float clampedPitch = Mth.clamp(pitch, -89.9f, 89.9f);
        float yawDiff = Math.abs(Mth.wrapDegrees(yaw - this.currentYaw));
        float pitchDiff = Math.abs(clampedPitch - this.currentPitch);

        this.currentYaw = yaw;
        this.currentPitch = clampedPitch;

        // Гасим скорость мотора только при реальном внешнем рассогласовании углов (> 5.0°),
        // сохраняя быстрый импульс доводки и инерцию дуг
        if (yawDiff > 5.0f || pitchDiff > 5.0f) {
            this.lastDeltaYaw = 0.0f;
            this.lastDeltaPitch = 0.0f;
            this.springMotor.syncState(this.currentYaw, this.currentPitch);
        }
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
        nextForcedMissThreshold = 11 + random.nextInt(5);
        forcedMissScheduled = false;
        forcedMissTicksActive = 0;
        forcedMissYawOffset = 0.0f;
        forcedMissPitchOffset = 0.0f;
        wasAirborne = false;

        bioModel.reset(activeConfig);
        targetPredictor.reset();
        surfaceScanner.reset();
        springMotor.reset(currentYaw, currentPitch);
        handShake.reset();
        inertiaModulator.reset();
        pitchFilter.reset();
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
            surfaceScanner.onTargetAcquired(random);
            inertiaModulator.reset();
            springMotor.onImpulse(random, 0.22f);
            state = RotationState.ACQUIRING;
        }

        ticksSinceLastAttack = Math.min(ticksSinceLastAttack + 1, 200);
        if (attackImminent && imminentAttackTicks < 0) {
            imminentAttackTicks = 3;
        } else if (imminentAttackTicks >= 0) {
            imminentAttackTicks--;
        }

        if (isAirborne != wasAirborne) {
            wasAirborne = isAirborne;
        }

        // 1. Эволюция сессионного профиля кисти (Ornstein-Uhlenbeck + утомление)
        bioModel.step(activeConfig);

        // 2. Буфер зрительного восприятия + быстрое упреждение стрейфов и нокбэка по Y
        Vec3 perceivedPos = targetPredictor.observeAndPredict(
                target,
                bioModel.reactionLagTicks,
                isAirborne
        );
        AABB perceivedBox = target.getBoundingBox().move(perceivedPos.subtract(target.position()));

        // 3. Многозональный сканер поверхности хитбокса (грудь <-> плечи <-> шея <-> лицо/шлем)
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

        // 4. Модуляция боевой инерции (увод после удара, короткий перелёт на разворотах)
        boolean inAttackWindow = activeConfig.antiFreezeAttackWindow
                && ((imminentAttackTicks >= 0 && imminentAttackTicks <= 4) || (ticksSinceLastAttack <= 4));

        boolean applyingForcedMiss = forcedMissScheduled && (inAttackWindow || forcedMissTicksActive > 0);
        if (applyingForcedMiss) {
            forcedMissTicksActive++;
            if (forcedMissTicksActive > 1 && isCrosshairOnTarget(target, lastMaxRange)) {
                float sign = forcedMissYawOffset >= 0.0f ? 1.0f : -1.0f;
                forcedMissYawOffset += sign * (2.3f + random.nextFloat() * 0.9f);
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
        boolean isAcquiring = yawGap > 11.0f;
        if (inertiaModulator.isRecoveringFollowThrough()) {
            state = RotationState.OVERSHOOT_RECOVERY;
        } else if (isAcquiring) {
            state = RotationState.ACQUIRING;
        } else {
            state = RotationState.TRACKING;
        }

        // 5. Быстрый анизотропный пружинно-демпферный мотор второго порядка (Yaw + Pitch)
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
                isAcquiring,
                isAirborne,
                dist3D,
                random
        );

        // 6. Высокочастотная микротряска напряжённой кисти (8–12 Гц + AR(2) + 1/f шум)
        float[] shakeDelta = handShake.sample(
                bioModel,
                inAttackWindow,
                ticksSinceLastAttack,
                dist3D,
                Math.hypot(motorDelta[0], motorDelta[1])
        );

        float candidateDy = motorDelta[0] + shakeDelta[0];
        float candidateDp = motorDelta[1] + shakeDelta[1];

        // 7. Фильтр вертикальной динамики (сохраняет быстрый добор после нокбэка и тряску по Y)
        candidateDp = pitchFilter.process(
                candidateDy,
                candidateDp,
                isAirborne,
                playerVel.y,
                target.getDeltaMovement().y
        );

        // 8. Статистический корректор распределения дельт (против ML/Shard/Polar детекторов)
        float[] guardedDelta = distributionGuard.conditionDelta(
                candidateDy,
                candidateDp,
                inAttackWindow,
                random
        );

        // 9. Аппаратное GCD-квантование сенсора мыши Minecraft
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

        // 10. Аудит статистического окна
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

        if (Math.hypot(yawDiff, pitchDiff) < 0.35 || disengageTicks > 12) {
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

        float progress = Mth.clamp(disengageTicks / 10.0f, 0.0f, 1.0f);
        float smoothWeight = Mth.clamp(0.24f + progress * progress * (3.0f - 2.0f * progress) * 0.52f, 0.24f, 0.76f);

        float[] tremor = handShake.sample(bioModel, false, 50, 3.5, Math.hypot(yawDiff, pitchDiff));
        float rawDy = yawDiff * smoothWeight + tremor[0] * 0.35f;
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
        surfaceScanner.onHitImpacted(random, lastDeltaYaw);
        handShake.onClickPulse(random);
        springMotor.onImpulse(random, 0.20f);
        distributionGuard.markLastStepAsAttack();

        consecutiveLandedHits++;
        if (consecutiveLandedHits >= nextForcedMissThreshold) {
            forcedMissScheduled = true;
            forcedMissTicksActive = 0;
            float sideSign = Math.abs(lastDeltaYaw) > 0.14f
                    ? Math.signum(lastDeltaYaw)
                    : (random.nextBoolean() ? 1.0f : -1.0f);
            forcedMissYawOffset = sideSign * (3.6f + random.nextFloat() * 2.1f);
            forcedMissPitchOffset = (float) random.nextGaussian() * 0.55f;
        }
    }

    public void notifyAttackSwingMiss() {
        ticksSinceLastAttack = 0;
        imminentAttackTicks = -1;
        inertiaModulator.onSwingMissed(bioModel);
        handShake.onClickPulse(random);
        springMotor.onImpulse(random, 0.18f);
    }

    public boolean isForcedMissScheduled() {
        return forcedMissScheduled;
    }

    public void notifyForcedMissExecuted() {
        consecutiveLandedHits = 0;
        nextForcedMissThreshold = 11 + random.nextInt(5);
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
        return distributionGuard.getSuspicionRisk() > 0.42f;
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
                && random.nextFloat() < (0.045f + bioModel.fatigue * 0.032f);
    }

    public boolean shouldSimulateStrafeMiss(LivingEntity target, float maxRange) {
        return shouldSimulateStrafeMiss((double) maxRange);
    }

    public boolean shouldSimulateStrafeMiss(double maxRange) {
        this.lastMaxRange = maxRange;
        return shouldSimulateStrafeMiss();
    }

    public boolean shouldJitterAttackTick() {
        return distributionGuard.getSuspicionRisk() < 0.46f && random.nextFloat() < 0.09f;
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
    // 1. Сессионная биомеханическая модель (быстрый отклик + напряжение кисти)
    // =========================================================================
    private static final class SessionBiomechanicalModel {
        private final Random random;
        private int elapsedTicks;
        private int nextRegimeShiftTick;
        private GripProfile currentProfile = GripProfile.HYBRID_BALANCED;

        float yawSpringOmega;      // Высокая собственная частота пружины по Yaw для быстрого захвата
        float pitchSpringOmega;    // Быстрая вертикальная пружина для добора цели при нокбэке
        float yawDampingRatio;     // Слабонедодемпфированное затухание для живого проскока
        float pitchDampingRatio;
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
            this.fatigue = 0.14f + random.nextFloat() * 0.16f;
            this.reactionLagTicks = profile.baseReactionTicks;

            // Быстрая доводка как в 1-м видео: Yaw 1.16..1.34, Pitch 0.96..1.14
            this.yawSpringOmega = this.targetYawOmega = Mth.clamp(
                    (1.18f + random.nextFloat() * 0.15f) * profile.responsivenessScale * speedMul,
                    0.78f,
                    1.65f
            );
            this.pitchSpringOmega = this.targetPitchOmega = Mth.clamp(
                    (0.98f + random.nextFloat() * 0.15f) * profile.responsivenessScale * speedMul,
                    0.68f,
                    1.45f
            );

            this.yawDampingRatio = 0.69f + random.nextFloat() * 0.11f;
            this.pitchDampingRatio = 0.77f + random.nextFloat() * 0.11f;

            this.motorNoiseGain = 0.062f + random.nextFloat() * 0.026f;

            // Выраженная высокочастотная микротряска кисти при кликах (1-2 пикселя в клинче)
            this.tremorYawAmp = this.targetTremorYaw = (0.27f + random.nextFloat() * 0.08f) * profile.tremorScale * tremorMul;
            this.tremorPitchAmp = this.tremorYawAmp * 0.78f;

            this.overshootChance = this.targetOvershootChance = Mth.clamp(
                    (0.36f + random.nextFloat() * 0.15f) * profile.overshootScale * overMul,
                    0.16f,
                    0.72f
            );

            this.nextRegimeShiftTick = 240 + random.nextInt(280);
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
                fatigue = Mth.clamp(fatigue + (float) random.nextGaussian() * 0.07f, 0.06f, 0.80f);
                targetYawOmega = Mth.clamp(
                        (1.20f - fatigue * 0.07f + (float) random.nextGaussian() * 0.05f) * profile.responsivenessScale * speedMul,
                        0.78f,
                        1.65f
                );
                targetPitchOmega = Mth.clamp(
                        (1.00f - fatigue * 0.06f + (float) random.nextGaussian() * 0.05f) * profile.responsivenessScale * speedMul,
                        0.68f,
                        1.45f
                );
                targetTremorYaw = Mth.clamp(
                        (0.28f + fatigue * 0.07f + (float) random.nextGaussian() * 0.035f) * profile.tremorScale * tremorMul,
                        0.14f,
                        0.48f
                );
                targetOvershootChance = Mth.clamp(
                        (0.38f + fatigue * 0.12f + (float) random.nextGaussian() * 0.05f) * profile.overshootScale * overMul,
                        0.16f,
                        0.72f
                );

                if (random.nextFloat() < 0.25f) {
                    reactionLagTicks = profile.baseReactionTicks + (fatigue > 0.64f ? 1 : 0);
                }
                nextRegimeShiftTick = elapsedTicks + 240 + random.nextInt(280);
            }

            float theta = 0.025f;
            yawSpringOmega = ouStep(yawSpringOmega, targetYawOmega, theta, 0.0038f, 0.78f, 1.65f);
            pitchSpringOmega = ouStep(pitchSpringOmega, targetPitchOmega, theta, 0.0034f, 0.68f, 1.45f);
            tremorYawAmp = ouStep(tremorYawAmp, targetTremorYaw, theta, 0.0026f, 0.14f, 0.48f);
            tremorPitchAmp = tremorYawAmp * 0.78f;
            overshootChance = ouStep(overshootChance, targetOvershootChance, theta, 0.0032f, 0.16f, 0.72f);
        }

        private float ouStep(float cur, float mean, float theta, float sigma, float min, float max) {
            return Mth.clamp(cur + theta * (mean - cur) + (float) random.nextGaussian() * sigma, min, max);
        }
    }

    // =========================================================================
    // 2. Буфер зрительного восприятия + упреждение стрейфов и подброса при нокбэке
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

            // Более быстрое упреждение горизонтальных стрейфов и вертикального нокбэка
            double leadFactor = ticksSinceDirectionFlip <= 1 ? 0.22 : 0.54;
            double verticalLead = (delayedVel.y > 0.08 || isAirborne) ? 0.36 : 0.24;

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
    // 3. Многозональный сканер поверхности хитбокса (лицо / шея / плечи / грудь)
    // =========================================================================
    private static final class MultiZoneSurfaceScanner {
        private final Random random;
        private final VossPinkNoise noiseX;
        private final VossPinkNoise noiseY;
        private final VossPinkNoise noiseZ;

        private Vec3 p0 = new Vec3(0.50, 0.72, 0.50);
        private Vec3 v0 = Vec3.ZERO;
        private Vec3 p1 = new Vec3(0.42, 0.85, 0.45);
        private Vec3 v1 = Vec3.ZERO;

        private int currentZone = 1;
        private float splineT = 1.0f;
        private float splineRate = 0.115f;

        private double phaseA;
        private double phaseB;
        private double phaseC;

        private float postHitFollowBiasX = 0.0f;
        private float postHitFollowBiasY = 0.0f;

        MultiZoneSurfaceScanner(Random random) {
            this.random = random;
            this.noiseX = new VossPinkNoise(random);
            this.noiseY = new VossPinkNoise(random);
            this.noiseZ = new VossPinkNoise(random);
            this.phaseA = random.nextDouble() * Math.PI * 2.0;
            this.phaseB = random.nextDouble() * Math.PI * 2.0;
            this.phaseC = random.nextDouble() * Math.PI * 2.0;
        }

        void reset() {
            p0 = new Vec3(0.50, 0.72, 0.50);
            v0 = Vec3.ZERO;
            p1 = new Vec3(0.42, 0.85, 0.45);
            v1 = Vec3.ZERO;
            currentZone = 1;
            splineT = 1.0f;
            splineRate = 0.115f;
            postHitFollowBiasX = 0.0f;
            postHitFollowBiasY = 0.0f;
        }

        void onTargetAcquired(Random rnd) {
            currentZone = rnd.nextBoolean() ? 1 : 3;
            p0 = new Vec3(0.50, currentZone == 1 ? 0.75 : 0.58, 0.50);
            v0 = Vec3.ZERO;
            scheduleNextZoneSpline(rnd, true);
        }

        void onHitImpacted(Random rnd, float lastDeltaYaw) {
            float dir = Math.abs(lastDeltaYaw) > 0.12f ? Math.signum(lastDeltaYaw) : (rnd.nextBoolean() ? 1.0f : -1.0f);
            postHitFollowBiasX = Mth.clamp(dir * (0.08f + rnd.nextFloat() * 0.09f), -0.20f, 0.20f);
            postHitFollowBiasY = (rnd.nextFloat() < 0.60f ? -1.0f : 1.0f) * (0.04f + rnd.nextFloat() * 0.06f);

            if (splineT > 0.35f) {
                scheduleNextZoneSpline(rnd, true);
            }
        }

        private void scheduleNextZoneSpline(Random rnd, boolean fastTransition) {
            Vec3 currentPos = evalHermitePos(p0, v0, p1, v1, splineT);
            Vec3 currentVel = evalHermiteVel(p0, v0, p1, v1, splineT).scale(0.48);

            p0 = currentPos;
            v0 = currentVel;

            int nextZone = currentZone;
            for (int attempt = 0; attempt < 4 && nextZone == currentZone; attempt++) {
                float r = rnd.nextFloat();
                if (r < 0.35f) {
                    nextZone = 0; // Лицо / визор / шлем
                } else if (r < 0.62f) {
                    nextZone = 1; // Шея / ключицы
                } else if (r < 0.81f) {
                    nextZone = 2; // Левое / правое плечо
                } else {
                    nextZone = 3; // Центр / верх груди
                }
            }
            currentZone = nextZone;

            double nx;
            double ny;
            double nz;

            switch (nextZone) {
                case 0 -> { // Лицо / визор / лоб
                    nx = Mth.clamp(0.50 + rnd.nextGaussian() * 0.14, 0.30, 0.70);
                    nz = Mth.clamp(0.50 + rnd.nextGaussian() * 0.14, 0.30, 0.70);
                    ny = Mth.clamp(0.865 + rnd.nextGaussian() * 0.025, 0.82, 0.91);
                }
                case 2 -> { // Плечи и верх рук
                    double side = rnd.nextBoolean() ? 1.0 : -1.0;
                    nx = Mth.clamp(0.50 + side * (0.18 + rnd.nextDouble() * 0.12), 0.18, 0.82);
                    nz = Mth.clamp(0.50 + (rnd.nextBoolean() ? 1.0 : -1.0) * (0.14 + rnd.nextDouble() * 0.14), 0.18, 0.82);
                    ny = Mth.clamp(0.66 + rnd.nextGaussian() * 0.045, 0.57, 0.75);
                }
                case 3 -> { // Центр / верх груди
                    nx = Mth.clamp(0.50 + rnd.nextGaussian() * 0.18, 0.24, 0.76);
                    nz = Mth.clamp(0.50 + rnd.nextGaussian() * 0.18, 0.24, 0.76);
                    ny = Mth.clamp(0.545 + rnd.nextGaussian() * 0.040, 0.47, 0.62);
                }
                default -> { // Шея / ключицы
                    nx = Mth.clamp(0.50 + rnd.nextGaussian() * 0.16, 0.25, 0.75);
                    nz = Mth.clamp(0.50 + rnd.nextGaussian() * 0.16, 0.25, 0.75);
                    ny = Mth.clamp(0.765 + rnd.nextGaussian() * 0.032, 0.71, 0.82);
                }
            }

            if (currentPos.distanceTo(new Vec3(nx, ny, nz)) < 0.14) {
                ny = ny > 0.70 ? 0.54 : 0.86;
            }

            p1 = new Vec3(nx, ny, nz);
            v1 = new Vec3(
                    rnd.nextGaussian() * 0.16,
                    rnd.nextGaussian() * 0.12,
                    rnd.nextGaussian() * 0.16
            );

            splineT = 0.0f;
            // Быстрые переходы между зонами (6–11 тиков) как в первом видео
            splineRate = fastTransition
                    ? (0.115f + rnd.nextFloat() * 0.055f)
                    : (0.092f + rnd.nextFloat() * 0.050f);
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
                scheduleNextZoneSpline(random, false);
            } else {
                splineT = Math.min(1.0f, splineT + splineRate);
            }

            Vec3 splinePos = evalHermitePos(p0, v0, p1, v1, splineT);

            double speedXZ = Math.hypot(targetVel.x, targetVel.z);
            phaseA += 0.21 + random.nextDouble() * 0.07 + speedXZ * 0.24;
            phaseB += 0.17 + random.nextDouble() * 0.06;
            phaseC += 0.22 + random.nextDouble() * 0.07 + speedXZ * 0.24;

            double waveX = Math.sin(phaseA) * 0.095 + Math.cos(phaseC * 0.57) * 0.045;
            double waveY = Math.sin(phaseB) * 0.055 + Math.sin(phaseA * 0.63) * 0.028;
            double waveZ = Math.cos(phaseC) * 0.095 + Math.sin(phaseB * 0.53) * 0.045;

            postHitFollowBiasX *= 0.76f;
            postHitFollowBiasY *= 0.74f;

            double driftAmp = 0.048 + bio.fatigue * 0.022;
            double ox = noiseX.next() * driftAmp + waveX;
            double oy = noiseY.next() * (driftAmp * 0.85) + waveY;
            double oz = noiseZ.next() * driftAmp + waveZ;

            Vec3 relVel = targetVel.subtract(playerVel);
            double relLeadX = Mth.clamp(relVel.x * 0.18, -0.14, 0.14);
            double relLeadZ = Mth.clamp(relVel.z * 0.18, -0.14, 0.14);

            double normX = Mth.clamp(splinePos.x + ox + relLeadX + postHitFollowBiasX, 0.16, 0.84);
            double normY = Mth.clamp(splinePos.y + oy + postHitFollowBiasY, 0.45, 0.92);
            double normZ = Mth.clamp(splinePos.z + oz + relLeadZ, 0.16, 0.84);

            double wx = Mth.lerp(normX, box.minX, box.maxX);
            double wy = Mth.lerp(normY, box.minY, box.maxY);
            double wz = Mth.lerp(normZ, box.minZ, box.maxZ);

            if (dist3D > maxRange * 0.78) {
                Vec3 center = box.getCenter();
                Vec3 toEye = eyePos.subtract(center);
                double horizLen = Math.hypot(toEye.x, toEye.z);
                if (horizLen > 1.0e-4) {
                    double halfW = (box.maxX - box.minX) * 0.28;
                    double halfD = (box.maxZ - box.minZ) * 0.28;
                    wx = Mth.lerp(0.28, wx, center.x + (toEye.x / horizLen) * halfW);
                    wz = Mth.lerp(0.28, wz, center.z + (toEye.z / horizLen) * halfD);
                }
            }

            double heightDelta = box.minY - eyePos.y;
            if (heightDelta > 0.35) {
                double midCapY = Mth.lerp(0.56, box.minY, box.maxY);
                wy = Math.min(wy, midCapY);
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
    // 4. Модулятор боевой инерции (резкий проскок на уклонении + быстрый возврат)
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
            if (random.nextFloat() < bio.overshootChance * 1.15f) {
                float dirYaw = Math.abs(lastDy) > 0.14f ? Math.signum(lastDy) : (random.nextBoolean() ? 1.0f : -1.0f);
                followThroughYaw = dirYaw * (1.05f + random.nextFloat() * 1.65f);
                followThroughPitch = (0.40f + random.nextFloat() * 0.75f) * (random.nextFloat() < 0.65f ? 1.0f : -1.0f);
                recoveryTicks = 2 + random.nextInt(2);
            }
            wanderYaw += (float) random.nextGaussian() * 0.60f;
            wanderPitch += (float) random.nextGaussian() * 0.45f;
        }

        void onSwingMissed(SessionBiomechanicalModel bio) {
            float dirYaw = random.nextBoolean() ? 1.0f : -1.0f;
            followThroughYaw = dirYaw * (1.45f + bio.fatigue * 1.00f);
            followThroughPitch = (float) random.nextGaussian() * 0.55f;
            recoveryTicks = 2 + random.nextInt(2);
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

            // Короткий инерционный перелёт при резком уходе противника в сторону (как на 0:06 1-го видео)
            if (forcedMissYaw == 0.0f
                    && recoveryTicks == 0
                    && Math.abs(yawErr) > 8.5f
                    && Math.abs(yawErr) < 34.0f
                    && random.nextFloat() < bio.overshootChance * 0.45f) {
                followThroughYaw = Math.signum(yawErr) * (1.15f + random.nextFloat() * 1.35f);
                followThroughPitch = (float) random.nextGaussian() * 0.40f;
                recoveryTicks = 2;
            }

            if (recoveryTicks > 0) {
                recoveryTicks--;
                followThroughYaw *= 0.55f;
                followThroughPitch *= 0.55f;
            } else {
                followThroughYaw *= 0.35f;
                followThroughPitch *= 0.35f;
            }

            wanderYaw = Mth.clamp(wanderYaw * 0.85f + (float) random.nextGaussian() * 0.18f, -2.3f, 2.3f);
            wanderPitch = Mth.clamp(wanderPitch * 0.85f + (float) random.nextGaussian() * 0.16f, -1.9f, 1.9f);

            float riskBoost = suspicionRisk > 0.38f ? 1.22f : 1.0f;
            float outYaw = targetYaw + (followThroughYaw + wanderYaw) * riskBoost + forcedMissYaw;
            float outPitch = Mth.clamp(
                    targetPitch + (followThroughPitch + wanderPitch) * riskBoost + forcedMissPitch,
                    -89.9f,
                    89.9f
            );
            return new float[]{outYaw, outPitch};
        }

        float getComplianceFactor(boolean inAttackWindow, boolean applyingForcedMiss) {
            if (applyingForcedMiss) {
                return 0.78f;
            }
            if (recoveryTicks > 0) {
                return 0.86f;
            }
            if (inAttackWindow) {
                return 0.94f;
            }
            return 1.0f;
        }

        boolean isRecoveringFollowThrough() {
            return recoveryTicks > 0;
        }
    }

    // =========================================================================
    // 5. Быстрый анизотропный пружинно-демпферный мотор второго порядка
    // =========================================================================
    private static final class AnisotropicSpringDamperMotor {
        private final Random random;
        private float velYaw = 0.0f;
        private float velPitch = 0.0f;
        private float prevStepYaw = 0.0f;
        private float prevStepPitch = 0.0f;

        private float submovementScale = 1.0f;
        private float crossAxisCoupling = 0.03f;
        private float lastAngularDist = 0.0f;

        AnisotropicSpringDamperMotor(Random random) {
            this.random = random;
            onImpulse(random, 0.0f);
        }

        void syncState(float yaw, float pitch) {
            velYaw *= 0.45f;
            velPitch *= 0.45f;
            prevStepYaw *= 0.45f;
            prevStepPitch *= 0.45f;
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
            submovementScale = Mth.clamp(1.0f + (float) rnd.nextGaussian() * 0.09f, 0.86f, 1.24f);
            crossAxisCoupling = (float) rnd.nextGaussian() * 0.045f;
            velYaw *= (1.0f - strength * 0.18f);
            velPitch *= (1.0f - strength * 0.16f);
        }

        float[] integrateStep(
                float currentYaw,
                float currentPitch,
                float targetYaw,
                float targetPitch,
                float angularTargetWidth,
                SessionBiomechanicalModel bio,
                float complianceFactor,
                boolean isAcquiring,
                boolean isAirborne,
                double dist3D,
                Random rnd
        ) {
            float errYaw = Mth.wrapDegrees(targetYaw - currentYaw);
            float errPitch = targetPitch - currentPitch;
            float angularDist = (float) Math.hypot(errYaw, errPitch);

            if (angularDist > lastAngularDist + 5.0f) {
                onImpulse(rnd, 0.12f);
            }
            lastAngularDist = angularDist;

            float id = (float) (Math.log((angularDist / Math.max(2.0f, angularTargetWidth)) + 1.0) / Math.log(2.0));
            float fittsFactor = Mth.clamp(1.24f / (1.0f + 0.11f * id), 0.82f, 1.30f) * submovementScale * complianceFactor;

            float closeCombatBoost = dist3D < 2.2 ? 1.15f : 1.0f;
            float acquireBoost = isAcquiring ? 1.16f : 1.0f;

            float omegaY = bio.yawSpringOmega * fittsFactor * closeCombatBoost * acquireBoost;
            float zetaY = bio.yawDampingRatio;

            // Быстрый Pitch для мгновенного добора после нокбэка и в прыжках
            float omegaP = bio.pitchSpringOmega * fittsFactor * closeCombatBoost * (isAirborne ? 0.96f : 1.04f);
            float zetaP = bio.pitchDampingRatio;

            float accelYaw = (omegaY * omegaY) * errYaw - (2.0f * zetaY * omegaY) * velYaw;
            float accelPitch = (omegaP * omegaP) * errPitch - (2.0f * zetaP * omegaP) * velPitch;

            velYaw += accelYaw;
            velPitch += accelPitch;

            float maxVelYaw = 34.0f + angularDist * 0.56f;
            float maxVelPitch = 25.0f + angularDist * 0.46f;
            velYaw = Mth.clamp(velYaw, -maxVelYaw, maxVelYaw);
            velPitch = Mth.clamp(velPitch, -maxVelPitch, maxVelPitch);

            float stepYaw = velYaw;
            float stepPitch = velPitch;

            if (Math.abs(stepYaw) > 1.8f) {
                stepPitch += Math.abs(stepYaw) * crossAxisCoupling;
            }

            // Сигнал-зависимый моторный шум (Harris & Wolpert)
            float speed = (float) Math.hypot(stepYaw, stepPitch);
            if (speed > 0.65f) {
                float sdnSigma = bio.motorNoiseGain * speed;
                stepYaw += Mth.clamp((float) rnd.nextGaussian() * sdnSigma, -sdnSigma * 2.2f, sdnSigma * 2.2f);
                stepPitch += Mth.clamp((float) rnd.nextGaussian() * (sdnSigma * 0.80f), -sdnSigma * 1.8f, sdnSigma * 1.8f);
            }

            // Высокий предел рывка (Jerk limit) для резкого, отзывчивого выхода на хитбокс
            float maxJerkYaw = 21.0f + angularDist * 0.55f;
            float maxJerkPitch = 16.5f + angularDist * 0.45f;
            stepYaw = prevStepYaw + Mth.clamp(stepYaw - prevStepYaw, -maxJerkYaw, maxJerkYaw);
            stepPitch = prevStepPitch + Mth.clamp(stepPitch - prevStepPitch, -maxJerkPitch, maxJerkPitch);

            prevStepYaw = stepYaw;
            prevStepPitch = stepPitch;
            return new float[]{stepYaw, stepPitch};
        }
    }

    // =========================================================================
    // 6. Синтезатор высокочастотной микротряски напряжённой кисти (как в 1-м видео)
    //    - Физиологический тремор пальцев/запястья 8–12 Гц (~2.0–2.6 тика/цикл)
    //      с частотно-фазовым джиттером и огибающей по розовому шуму
    //    - Быстрый AR(2)-шум + 1/f фликер-шум, усиливающийся в клинче и при кликах
    // =========================================================================
    private static final class HighFreqHandShakeSynthesizer {
        private final Random random;
        private final VossPinkNoise pinkYaw;
        private final VossPinkNoise pinkPitch;
        private final VossPinkNoise envelopeNoise;

        private float arY1, arY2;
        private float arP1, arP2;
        private double tremorPhaseYaw;
        private double tremorPhasePitch;
        private float clickBurstGain = 0.0f;

        HighFreqHandShakeSynthesizer(Random random) {
            this.random = random;
            this.pinkYaw = new VossPinkNoise(random);
            this.pinkPitch = new VossPinkNoise(random);
            this.envelopeNoise = new VossPinkNoise(random);
            this.tremorPhaseYaw = random.nextDouble() * Math.PI * 2.0;
            this.tremorPhasePitch = random.nextDouble() * Math.PI * 2.0;
        }

        void reset() {
            arY1 = arY2 = 0.0f;
            arP1 = arP2 = 0.0f;
            clickBurstGain = 0.0f;
            tremorPhaseYaw = random.nextDouble() * Math.PI * 2.0;
            tremorPhasePitch = random.nextDouble() * Math.PI * 2.0;
        }

        void onClickPulse(Random rnd) {
            // Импульс напряжения кисти в момент клика мышью
            clickBurstGain = Mth.clamp(clickBurstGain + 0.35f + rnd.nextFloat() * 0.25f, 0.0f, 0.85f);
            tremorPhaseYaw += (rnd.nextBoolean() ? 1.0 : -1.0) * (0.45 + rnd.nextDouble() * 0.65);
            tremorPhasePitch += (rnd.nextBoolean() ? 1.0 : -1.0) * (0.40 + rnd.nextDouble() * 0.60);
        }

        float[] sample(
                SessionBiomechanicalModel bio,
                boolean inAttackWindow,
                int ticksSinceAttack,
                double dist3D,
                double motorSpeed
        ) {
            clickBurstGain *= 0.72f;

            // В ближнем бою (<= 2.6 блока) и при активном удержании цели тряска наиболее заметна
            float clinchBoost = dist3D < 2.65 ? 1.32f : 1.0f;
            float holdBoost = motorSpeed < 2.4 ? 1.24f : 0.92f;
            float windowGain = (inAttackWindow || ticksSinceAttack <= 4 ? 1.22f : 0.98f)
                    * clinchBoost * holdBoost * (1.0f + clickBurstGain * 0.55f);

            // 1. Быстрый AR(2)-тремор кисти (низкая инерция -> частые короткие микросдвиги 1-2 px)
            float epsY = (float) random.nextGaussian() * bio.tremorYawAmp * windowGain;
            float epsP = (float) random.nextGaussian() * bio.tremorPitchAmp * windowGain;

            arY1 = Mth.clamp(0.52f * arY1 - 0.24f * arY2 + epsY, -1.35f, 1.35f);
            arY2 = arY1;

            arP1 = Mth.clamp(0.50f * arP1 - 0.22f * arP2 + epsP, -1.05f, 1.05f);
            arP2 = arP1;

            // 2. Высокочастотный физиологический тремор (8–12 Гц на 20 TPS -> ~2.35 рад/тик с джиттером)
            tremorPhaseYaw += 2.28 + random.nextGaussian() * 0.44;
            tremorPhasePitch += 2.08 + random.nextGaussian() * 0.42;

            float env = Mth.clamp(0.75f + envelopeNoise.next() * 0.55f, 0.20f, 1.55f);
            float hfYaw = (float) Math.sin(tremorPhaseYaw) * bio.tremorYawAmp * 0.62f * env * windowGain;
            float hfPitch = (float) Math.sin(tremorPhasePitch) * bio.tremorPitchAmp * 0.62f * env * windowGain;

            // 3. Широкополосный 1/f розовый шум
            float flickerY = pinkYaw.next() * bio.tremorYawAmp * 0.72f;
            float flickerP = pinkPitch.next() * bio.tremorPitchAmp * 0.72f;

            return new float[]{arY1 + hfYaw + flickerY, arP1 + hfPitch + flickerP};
        }
    }

    // =========================================================================
    // 7. Фильтр вертикальной динамики (быстрый добор после нокбэка + тряска по Y)
    // =========================================================================
    private static final class PitchDynamicsFilter {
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

            // Минимальная задержка только в самый первый тик отрыва от земли
            float takeoffLag = (isAirborne && ticksInAir == 1) ? 0.80f : 1.0f;
            float adjusted = deltaPitch * takeoffLag;

            // Широкий коридор по Pitch для мгновенного добора цели при нокбэке и прыжках
            float maxPitchBound = isAirborne ? 13.5f : Math.max(5.5f, Math.abs(deltaYaw) * 1.25f + 5.0f);
            adjusted = Mth.clamp(adjusted, -maxPitchBound, maxPitchBound);

            float blend = isAirborne ? 0.78f : 0.86f;
            smoothedPitchDelta = Mth.lerp(blend, smoothedPitchDelta, adjusted);
            return smoothedPitchDelta;
        }
    }

    // =========================================================================
    // 8. Статистический корректор распределения дельт (против детектов ML/Shard)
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

            // Гарантируем живое микродвижение даже при плотном удержании в упор
            if (Math.hypot(outDy, outDp) < (inAttackWindow ? 0.20f : 0.14f)) {
                float microNudge = (0.20f + rnd.nextFloat() * 0.26f) * (rnd.nextBoolean() ? 1.0f : -1.0f);
                outDy += microNudge;
                outDp += (0.14f + rnd.nextFloat() * 0.20f) * (rnd.nextBoolean() ? 1.0f : -1.0f);
            }

            // Подавляем только искусственные зеркальные ping-pong развороты большой амплитуды,
            // не затрагивая естественную микротряску 0.2°–0.6°
            if (count >= 2) {
                int prev1 = (ptr - 1 + WINDOW) % WINDOW;
                float lastDy = dyRing[prev1];
                if (Math.abs(outDy + lastDy) < 0.025f && Math.abs(outDy) > 0.72f) {
                    outDy *= 0.68f;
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

                if (i > 0 && Math.abs(curDy) > 0.22f && Math.abs(prevDy) > 0.22f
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

            float oscillationPenalty = signFlipsYaw > 21 ? (signFlipsYaw - 21) * 0.04f : 0.0f;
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
