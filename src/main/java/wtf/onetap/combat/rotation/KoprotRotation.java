package wtf.onetap.combat.rotation;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import wtf.onetap.util.MinecraftAccess;

import java.util.Random;

public class KoprotRotation implements MinecraftAccess {

    public enum GripProfile {
        CLAW_AGGRESSIVE(1.18f, 0.86f, 1.12f, 1),
        PALM_RELAXED(0.88f, 1.10f, 0.84f, 1),
        HYBRID_BALANCED(1.04f, 1.00f, 1.00f, 1);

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

    // Подсистемы биомеханического пайплайна
    private final BiomechanicalDriftEngine driftEngine = new BiomechanicalDriftEngine(random);
    private final VisuomotorPerceptionBuffer perceptionBuffer = new VisuomotorPerceptionBuffer();
    private final CurvedMultipointHitboxScanner hitboxScanner = new CurvedMultipointHitboxScanner(random);
    private final MinimumJerkMotorController motorController = new MinimumJerkMotorController(random);
    private final BroadbandTremorSynthesizer tremorSynthesizer = new BroadbandTremorSynthesizer(random);
    private final AttackWindowModulator attackModulator = new AttackWindowModulator(random);
    private final PitchDynamicsGuard pitchGuard = new PitchDynamicsGuard();
    private final MouseSensorEmulator sensorEmulator = new MouseSensorEmulator();
    private final ShardWindowSelfAuditor selfAuditor = new ShardWindowSelfAuditor();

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

    // Счётчик серии ударов для специального промаха каждые 14 ударов
    private int consecutiveLandedHits = 0;
    private boolean forcedMissScheduled = false;
    private int forcedMissTicksActive = 0;
    private float forcedMissYawOffset = 0.0f;
    private float forcedMissPitchOffset = 0.0f;

    // Состояние прыжка для стабильной фиксации на голове/шее без вертикальной болтанки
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
        this.motorController.syncPosition(this.currentYaw, this.currentPitch);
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
        forcedMissScheduled = false;
        forcedMissTicksActive = 0;
        forcedMissYawOffset = 0.0f;
        forcedMissPitchOffset = 0.0f;
        wasAirborne = false;

        driftEngine.reset(activeConfig);
        perceptionBuffer.reset();
        hitboxScanner.reset();
        motorController.reset(currentYaw, currentPitch);
        tremorSynthesizer.reset();
        attackModulator.reset();
        pitchGuard.reset();
        selfAuditor.reset();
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

        if (activeEntityId != target.getId()) {
            activeEntityId = target.getId();
            perceptionBuffer.reset();
            hitboxScanner.onTargetSwitch(random);
            attackModulator.onTargetSwitch();
            motorController.onNewSubmovement(random);
            state = RotationState.ACQUIRING;
        }

        ticksSinceLastAttack = Math.min(ticksSinceLastAttack + 1, 200);
        if (attackImminent && imminentAttackTicks < 0) {
            imminentAttackTicks = 3;
        } else if (imminentAttackTicks >= 0) {
            imminentAttackTicks--;
        }

        // Определяем фазу прыжка / нахождения в воздухе
        boolean isAirborne = !client.player.onGround()
                && !client.player.isFallFlying()
                && !client.player.isInWater()
                && !client.player.onClimbable();

        if (isAirborne != wasAirborne) {
            // Резкий биомеханический переход при отрыве от земли и приземлении
            hitboxScanner.onAirborneStateChanged(isAirborne, random);
            motorController.onNewSubmovement(random);
            wasAirborne = isAirborne;
        }

        // 1. Медленный дрейф биомеханического профиля (усталость / смена хвата)
        driftEngine.step(activeConfig);

        // 2. Буфер зрительно-моторной задержки (без вертикального лага в прыжке)
        Vec3 perceivedPos = perceptionBuffer.pushAndSample(target, driftEngine.reactionDelayTicks, isAirborne);
        AABB perceivedBox = target.getBoundingBox().move(perceivedPos.subtract(target.position()));

        // 3. Мультипоинт-сканер хитбокса: в прыжке — голова/шея с резким переходом в 3-5 ударов
        Vec3 eyePos = client.player.getEyePosition();
        double dist3D = eyePos.distanceTo(perceivedBox.getCenter());
        Vec3 aimPoint = hitboxScanner.computeAimPoint(
                eyePos,
                perceivedBox,
                target.getDeltaMovement(),
                driftEngine,
                isAirborne,
                dist3D,
                lastMaxRange
        );

        float[] desiredAngles = computeLookAngles(eyePos, aimPoint);
        float targetYaw = desiredAngles[0];
        float targetPitch = desiredAngles[1];

        // 4. Модуляция окна атаки + специальный промах каждые 14 ударов
        boolean inAttackWindow = activeConfig.antiFreezeAttackWindow
                && ((imminentAttackTicks >= 0 && imminentAttackTicks <= 4) || (ticksSinceLastAttack <= 2));

        boolean applyingForcedMiss = forcedMissScheduled && (inAttackWindow || forcedMissTicksActive > 0);
        if (applyingForcedMiss) {
            forcedMissTicksActive++;
            // Если цель слишком близко и всё ещё в прицеле, плавно усиливаем отвод за край хитбокса
            if (forcedMissTicksActive > 1 && isCrosshairOnTarget(target, lastMaxRange)) {
                float sign = forcedMissYawOffset >= 0.0f ? 1.0f : -1.0f;
                forcedMissYawOffset += sign * 2.4f;
            }
        }

        float[] modulatedTarget = attackModulator.modulateTarget(
                currentYaw,
                currentPitch,
                targetYaw,
                targetPitch,
                inAttackWindow,
                driftEngine,
                selfAuditor.getRisk(),
                applyingForcedMiss ? forcedMissYawOffset : 0.0f,
                applyingForcedMiss ? forcedMissPitchOffset : 0.0f
        );

        if (attackModulator.isRecoveringOvershoot()) {
            state = RotationState.OVERSHOOT_RECOVERY;
        } else if (Math.abs(Mth.wrapDegrees(modulatedTarget[0] - currentYaw)) > 12.0f) {
            state = RotationState.ACQUIRING;
        } else {
            state = RotationState.TRACKING;
        }

        // 5. Быстрый легитный контроллер по закону Фиттса + асимметричный Minimum-Jerk + SDN шум
        float angularTargetWidth = (float) Math.toDegrees(2.0 * Math.atan2(
                Math.max(0.35, target.getBbWidth() * 0.5),
                Math.max(0.45, dist3D)
        ));
        float[] motorStep = motorController.step(
                currentYaw,
                currentPitch,
                modulatedTarget[0],
                modulatedTarget[1],
                angularTargetWidth,
                driftEngine,
                attackModulator.getFixationMultiplier(inAttackWindow, applyingForcedMiss),
                isAirborne,
                hitboxScanner.isSharpTransitionActive(),
                random
        );

        // 6. Широкополосный AR(2) тремор (в прыжке вертикальный тремор ослаблен, чтобы не дёргать pitch)
        float[] tremor = tremorSynthesizer.sample(driftEngine, inAttackWindow, isAirborne);

        float rawDeltaYaw = motorStep[0] + tremor[0];
        float rawDeltaPitch = motorStep[1] + tremor[1];

        // 7. Защита вертикальной динамики (в прыжке не душит pitch, но убирает качели вверх-вниз)
        rawDeltaPitch = pitchGuard.filterPitchDelta(rawDeltaYaw, rawDeltaPitch, isAirborne, hitboxScanner.isSharpTransitionActive());

        // 8. Точное GCD-квантование под чувствительность мыши клиента
        double sens = getMouseSensitivity(client);
        float[] quantized = sensorEmulator.quantize(
                currentYaw,
                currentPitch,
                rawDeltaYaw,
                rawDeltaPitch,
                sens
        );

        lastDeltaYaw = quantized[0];
        lastDeltaPitch = quantized[1];
        currentYaw += lastDeltaYaw;
        currentPitch = Mth.clamp(currentPitch + lastDeltaPitch, -89.9f, 89.9f);
        disengageTicks = 0;

        // 9. Самоаудит 32-тикового окна
        selfAuditor.recordTick(lastDeltaYaw, lastDeltaPitch, ticksSinceLastAttack == 0);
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

        if (Math.hypot(yawDiff, pitchDiff) < 0.35 || disengageTicks > 14) {
            currentYaw = playerYaw;
            currentPitch = playerPitch;
            lastDeltaYaw = 0.0f;
            lastDeltaPitch = 0.0f;
            state = RotationState.IDLE;
            return;
        }

        state = RotationState.DISENGAGING;
        disengageTicks++;
        driftEngine.step(activeConfig);

        float blend = Mth.clamp(0.24f + disengageTicks * 0.035f, 0.24f, 0.65f);
        float[] tremor = tremorSynthesizer.sample(driftEngine, false, false);
        float rawDy = yawDiff * blend + tremor[0] * 0.45f;
        float rawDp = pitchDiff * blend + tremor[1] * 0.35f;

        double sens = getMouseSensitivity(client);
        float[] quantized = sensorEmulator.quantize(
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
        attackModulator.onAttackExecuted(lastDeltaYaw, lastDeltaPitch, driftEngine);
        hitboxScanner.onAttackImpulse(random);
        motorController.onNewSubmovement(random);
        selfAuditor.markLastTickAttack();

        consecutiveLandedHits++;
        if (consecutiveLandedHits >= 13) {
            // 13 попаданий выполнено -> 14-й удар будет специальным легитным промахом
            forcedMissScheduled = true;
            forcedMissTicksActive = 0;
            float sideSign = Math.abs(lastDeltaYaw) > 0.12f
                    ? Math.signum(lastDeltaYaw)
                    : (random.nextBoolean() ? 1.0f : -1.0f);
            forcedMissYawOffset = sideSign * (3.5f + random.nextFloat() * 1.7f);
            forcedMissPitchOffset = (float) random.nextGaussian() * 0.35f;
        }
    }

    public void notifyAttackSwingMiss() {
        ticksSinceLastAttack = 0;
        imminentAttackTicks = -1;
        attackModulator.onSwingMiss(driftEngine);
        motorController.onNewSubmovement(random);
    }

    public boolean isForcedMissScheduled() {
        return forcedMissScheduled;
    }

    public void notifyForcedMissExecuted() {
        consecutiveLandedHits = 0;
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
        return selfAuditor.getRisk() > 0.38f;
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
        return perceptionBuffer.isRecentStrafeReversal()
                && random.nextFloat() < (0.040f + driftEngine.fatigueLevel * 0.030f);
    }

    public boolean shouldSimulateStrafeMiss(LivingEntity target, float maxRange) {
        return shouldSimulateStrafeMiss((double) maxRange);
    }

    public boolean shouldSimulateStrafeMiss(double maxRange) {
        this.lastMaxRange = maxRange;
        return shouldSimulateStrafeMiss();
    }

    public boolean shouldJitterAttackTick() {
        return selfAuditor.getRisk() < 0.42f && random.nextFloat() < 0.10f;
    }

    public float getYaw() {
        return currentYaw;
    }

    public float getPitch() {
        return currentPitch;
    }

    public float getSuspicionRisk() {
        return selfAuditor.getRisk();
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
    // 1. Ornstein-Uhlenbeck медленный дрейф биомеханической персоны
    // =========================================================================
    private static final class BiomechanicalDriftEngine {
        private final Random random;
        private int ticks;
        private int nextMacroShiftTick;
        private GripProfile lastProfile = GripProfile.HYBRID_BALANCED;

        float forearmResponsiveness;
        float wristResponsiveness;
        float fittsIntercept;
        float fittsSlope;
        float sdnGain;
        float arPhi1;
        float arPhi2;
        float tremorAmplitudeYaw;
        float tremorAmplitudePitch;
        float overshootProbability;
        float baseFixationStrength;
        float fatigueLevel;
        int reactionDelayTicks;

        private float targetForearm;
        private float targetWrist;
        private float targetPhi1;
        private float targetPhi2;
        private float targetTremorYaw;
        private float targetOvershootProb;

        BiomechanicalDriftEngine(Random random) {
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

            this.lastProfile = profile;
            ticks = 0;
            fatigueLevel = 0.12f + random.nextFloat() * 0.18f;
            reactionDelayTicks = profile.baseReactionTicks;

            // Быстрая, но биомеханически вариативная отзывчивость предплечья и кисти
            forearmResponsiveness = targetForearm = (0.42f + random.nextFloat() * 0.09f) * profile.responsivenessScale * speedMul;
            wristResponsiveness = targetWrist = (0.68f + random.nextFloat() * 0.12f) * profile.responsivenessScale * speedMul;

            // Параметры закона Фиттса: MT = a + b * log2(D / W + 1)
            fittsIntercept = (0.78f + random.nextFloat() * 0.22f) / Math.max(0.6f, profile.responsivenessScale * speedMul);
            fittsSlope = (0.48f + random.nextFloat() * 0.14f) / Math.max(0.6f, profile.responsivenessScale * speedMul);

            // Коэффициент сигнал-зависимого шума (Harris & Wolpert)
            sdnGain = 0.042f + random.nextFloat() * 0.022f;

            arPhi1 = targetPhi1 = 0.66f + random.nextFloat() * 0.14f;
            arPhi2 = targetPhi2 = -0.18f - random.nextFloat() * 0.10f;

            tremorAmplitudeYaw = targetTremorYaw = (0.13f + random.nextFloat() * 0.05f) * profile.tremorScale * tremorMul;
            tremorAmplitudePitch = tremorAmplitudeYaw * 0.36f;

            overshootProbability = targetOvershootProb = Mth.clamp(
                    (0.24f + random.nextFloat() * 0.12f) * profile.overshootScale * overMul,
                    0.10f,
                    0.58f
            );
            baseFixationStrength = 0.42f + random.nextFloat() * 0.14f;
            nextMacroShiftTick = 360 + random.nextInt(360);
        }

        void step(BiomechanicalConfig config) {
            GripProfile profile = (config != null && config.gripProfile != null)
                    ? config.gripProfile
                    : GripProfile.HYBRID_BALANCED;
            if (profile != lastProfile) {
                reset(config);
                return;
            }

            if (config != null && !config.adaptiveDrift) {
                return;
            }

            float speedMul = config != null ? config.speedMultiplier : 1.0f;
            float tremorMul = config != null ? config.tremorMultiplier : 1.0f;
            float overMul = config != null ? config.overshootMultiplier : 1.0f;

            ticks++;

            if (ticks >= nextMacroShiftTick) {
                fatigueLevel = Mth.clamp(fatigueLevel + (float) random.nextGaussian() * 0.07f, 0.05f, 0.80f);
                targetForearm = Mth.clamp(
                        (0.44f - fatigueLevel * 0.05f + (float) random.nextGaussian() * 0.03f) * profile.responsivenessScale * speedMul,
                        0.28f,
                        0.68f
                );
                targetWrist = Mth.clamp(
                        (0.70f - fatigueLevel * 0.07f + (float) random.nextGaussian() * 0.04f) * profile.responsivenessScale * speedMul,
                        0.45f,
                        0.92f
                );
                targetPhi1 = Mth.clamp(0.72f + (float) random.nextGaussian() * 0.05f, 0.56f, 0.86f);
                targetPhi2 = Mth.clamp(-0.21f + (float) random.nextGaussian() * 0.04f, -0.34f, -0.10f);
                targetTremorYaw = Mth.clamp(
                        (0.14f + fatigueLevel * 0.05f + (float) random.nextGaussian() * 0.02f) * profile.tremorScale * tremorMul,
                        0.06f,
                        0.30f
                );
                targetOvershootProb = Mth.clamp(
                        (0.25f + fatigueLevel * 0.10f + (float) random.nextGaussian() * 0.04f) * profile.overshootScale * overMul,
                        0.12f,
                        0.56f
                );

                if (random.nextFloat() < 0.25f) {
                    reactionDelayTicks = profile.baseReactionTicks + (fatigueLevel > 0.60f ? 1 : 0);
                }
                nextMacroShiftTick = ticks + 360 + random.nextInt(360);
            }

            float theta = 0.018f;
            forearmResponsiveness = ouStep(forearmResponsiveness, targetForearm, theta, 0.0020f, 0.28f, 0.68f);
            wristResponsiveness = ouStep(wristResponsiveness, targetWrist, theta, 0.0025f, 0.45f, 0.92f);
            arPhi1 = ouStep(arPhi1, targetPhi1, theta, 0.0020f, 0.55f, 0.88f);
            arPhi2 = ouStep(arPhi2, targetPhi2, theta, 0.0018f, -0.35f, -0.08f);
            tremorAmplitudeYaw = ouStep(tremorAmplitudeYaw, targetTremorYaw, theta, 0.0015f, 0.06f, 0.30f);
            tremorAmplitudePitch = tremorAmplitudeYaw * 0.36f;
            overshootProbability = ouStep(overshootProbability, targetOvershootProb, theta, 0.0025f, 0.12f, 0.58f);
        }

        private float ouStep(float current, float mean, float theta, float sigma, float min, float max) {
            float next = current + theta * (mean - current) + (float) random.nextGaussian() * sigma;
            return Mth.clamp(next, min, max);
        }
    }

    // =========================================================================
    // 2. Буфер зрительно-моторной задержки (реакция на смену стрейфа)
    // =========================================================================
    private static final class VisuomotorPerceptionBuffer {
        private static final int CAPACITY = 8;
        private final Vec3[] posRing = new Vec3[CAPACITY];
        private final Vec3[] velRing = new Vec3[CAPACITY];
        private int writeIndex = 0;
        private int count = 0;
        private int ticksSinceReversal = 50;

        void reset() {
            writeIndex = 0;
            count = 0;
            ticksSinceReversal = 50;
        }

        Vec3 pushAndSample(LivingEntity target, int delayTicks, boolean isAirborne) {
            Vec3 pos = target.position();
            Vec3 vel = target.getDeltaMovement();

            if (count > 0) {
                int prevIdx = (writeIndex - 1 + CAPACITY) % CAPACITY;
                Vec3 prevVel = velRing[prevIdx];
                double dot = prevVel.x * vel.x + prevVel.z * vel.z;
                double magSq = (prevVel.x * prevVel.x + prevVel.z * prevVel.z) * (vel.x * vel.x + vel.z * vel.z);
                if (magSq > 1.0e-5 && dot < 0.0) {
                    ticksSinceReversal = 0;
                } else {
                    ticksSinceReversal++;
                }
            }

            posRing[writeIndex] = pos;
            velRing[writeIndex] = vel;
            writeIndex = (writeIndex + 1) % CAPACITY;
            count = Math.min(count + 1, CAPACITY);

            int effectiveDelay = Mth.clamp(delayTicks, 0, count - 1);
            int readIdx = (writeIndex - 1 - effectiveDelay + CAPACITY) % CAPACITY;
            Vec3 delayedPos = posRing[readIdx];
            Vec3 delayedVel = velRing[readIdx];

            double leadScale = ticksSinceReversal <= 2 ? 0.18 : 0.48;
            // В прыжке используем актуальную высоту Y цели без задержки, чтобы не было вертикальных качелей
            double sampledY = isAirborne ? pos.y : (delayedPos.y + delayedVel.y * 0.20);
            return new Vec3(
                    delayedPos.x + delayedVel.x * leadScale,
                    sampledY,
                    delayedPos.z + delayedVel.z * leadScale
            );
        }

        boolean isRecentStrafeReversal() {
            return ticksSinceReversal <= 2;
        }
    }

    // =========================================================================
    // 3. Мультипоинт-сканер хитбокса + фиксация на голове/шее в прыжке
    //    с резким переходом каждые 3-5 ударов
    // =========================================================================
    private static final class CurvedMultipointHitboxScanner {
        private final Random random;
        private final PinkNoiseOctaves pinkX;
        private final PinkNoiseOctaves pinkY;
        private final PinkNoiseOctaves pinkZ;

        private Vec3 anchorNorm = new Vec3(0.5, 0.72, 0.5);
        private Vec3 controlNorm = new Vec3(0.45, 0.68, 0.55);
        private Vec3 targetNorm = new Vec3(0.5, 0.74, 0.5);
        private float curveProgress = 1.0f;
        private float curveSpeed = 0.14f;

        // Счётчик 3-5 ударов для резкого перехода между головой / шеей / зонами мультипоинта
        private int hitsSinceZoneShift = 0;
        private int nextZoneShiftHitTarget = 4;
        private boolean preferHeadOverNeck = true;
        private int sharpTransitionTicks = 0;

        CurvedMultipointHitboxScanner(Random random) {
            this.random = random;
            this.pinkX = new PinkNoiseOctaves(random);
            this.pinkY = new PinkNoiseOctaves(random);
            this.pinkZ = new PinkNoiseOctaves(random);
        }

        void reset() {
            anchorNorm = new Vec3(0.5, 0.72, 0.5);
            controlNorm = new Vec3(0.48, 0.68, 0.52);
            targetNorm = new Vec3(0.5, 0.74, 0.5);
            curveProgress = 1.0f;
            curveSpeed = 0.14f;
            hitsSinceZoneShift = 0;
            nextZoneShiftHitTarget = 3 + random.nextInt(3);
            preferHeadOverNeck = true;
            sharpTransitionTicks = 0;
        }

        void onTargetSwitch(Random rnd) {
            hitsSinceZoneShift = 0;
            nextZoneShiftHitTarget = 3 + rnd.nextInt(3);
            sharpTransitionTicks = 3;
            pickNewMultipointArc(rnd, 0.18, false, true);
        }

        void onAirborneStateChanged(boolean isAirborne, Random rnd) {
            // При прыжке или приземлении выполняем резкий переход на голову/шею (или обратно на торс)
            sharpTransitionTicks = 3;
            pickNewMultipointArc(rnd, isAirborne ? 0.10 : 0.16, isAirborne, true);
        }

        void onAttackImpulse(Random rnd) {
            hitsSinceZoneShift++;
            if (hitsSinceZoneShift >= nextZoneShiftHitTarget) {
                // Каждые 3-5 ударов — резкий переход (между головой и шеей в прыжке или зонами на земле)
                hitsSinceZoneShift = 0;
                nextZoneShiftHitTarget = 3 + rnd.nextInt(3); // 3, 4 или 5 ударов
                preferHeadOverNeck = !preferHeadOverNeck;
                sharpTransitionTicks = 3;
                pickNewMultipointArc(rnd, 0.16, false, true);
            } else {
                // Плавное смещение мультипоинта внутри текущей зоны после удара
                pickNewMultipointArc(rnd, 0.12, false, false);
            }
        }

        boolean isSharpTransitionActive() {
            return sharpTransitionTicks > 0;
        }

        private void pickNewMultipointArc(Random rnd, double spread, boolean forceAirborneHeadNeck, boolean sharpSnap) {
            anchorNorm = evaluateQuadraticBezier(anchorNorm, controlNorm, targetNorm, curveProgress);

            double nx = Mth.clamp(0.5 + rnd.nextGaussian() * spread, 0.22, 0.78);
            double nz = Mth.clamp(0.5 + rnd.nextGaussian() * spread, 0.22, 0.78);

            double ny;
            if (forceAirborneHeadNeck) {
                // Голова (0.89..0.93) или шея (0.80..0.84)
                double baseZoneY = preferHeadOverNeck ? 0.905 : 0.818;
                ny = Mth.clamp(baseZoneY + rnd.nextGaussian() * 0.014, 0.79, 0.94);
            } else {
                // Активный мультипоинт по анатомическим зонам торса, плеч и шеи
                double[] zones = {0.56, 0.67, 0.76, 0.84};
                double chosenZone = zones[rnd.nextInt(zones.length)];
                ny = Mth.clamp(chosenZone + rnd.nextGaussian() * 0.045, 0.46, 0.90);
            }

            targetNorm = new Vec3(nx, ny, nz);

            double arcJitter = sharpSnap ? 0.06 : 0.13;
            double cx = Mth.clamp((anchorNorm.x + nx) * 0.5 + rnd.nextGaussian() * arcJitter, 0.18, 0.82);
            double cy = Mth.clamp((anchorNorm.y + ny) * 0.5 + rnd.nextGaussian() * (arcJitter * 0.5), 0.44, 0.94);
            double cz = Mth.clamp((anchorNorm.z + nz) * 0.5 + rnd.nextGaussian() * arcJitter, 0.18, 0.82);
            controlNorm = new Vec3(cx, cy, cz);

            curveProgress = 0.0f;
            curveSpeed = sharpSnap
                    ? (0.48f + rnd.nextFloat() * 0.22f) // Резкий переход за 1.5-2 тика
                    : (0.12f + rnd.nextFloat() * 0.08f);
        }

        Vec3 computeAimPoint(
                Vec3 eyePos,
                AABB box,
                Vec3 velocity,
                BiomechanicalDriftEngine drift,
                boolean isAirborne,
                double dist3D,
                double maxRange
        ) {
            if (sharpTransitionTicks > 0) {
                sharpTransitionTicks--;
            }

            // Если игрок в прыжке, гарантируем что целевая высота Y находится строго в зоне головы/шеи
            if (isAirborne) {
                double desiredHeadNeckY = preferHeadOverNeck ? 0.905 : 0.818;
                if (targetNorm.y < 0.785 || targetNorm.y > 0.945) {
                    anchorNorm = evaluateQuadraticBezier(anchorNorm, controlNorm, targetNorm, curveProgress);
                    targetNorm = new Vec3(targetNorm.x, desiredHeadNeckY, targetNorm.z);
                    controlNorm = new Vec3(
                            (anchorNorm.x + targetNorm.x) * 0.5,
                            desiredHeadNeckY,
                            (anchorNorm.z + targetNorm.z) * 0.5
                    );
                    curveProgress = 0.0f;
                    curveSpeed = 0.58f;
                    sharpTransitionTicks = 3;
                }
            }

            if (curveProgress >= 1.0f) {
                pickNewMultipointArc(random, isAirborne ? 0.09 : 0.13, isAirborne, false);
            } else {
                curveProgress = Math.min(1.0f, curveProgress + curveSpeed);
            }

            Vec3 bezier = evaluateQuadraticBezier(anchorNorm, controlNorm, targetNorm, curveProgress);

            double driftAmp = 0.032 + drift.fatigueLevel * 0.018;
            double ox = pinkX.next() * driftAmp;
            // В прыжке подавляем вертикальный шум, чтобы прицел не прыгал вверх-вниз
            double oy = pinkY.next() * (isAirborne ? 0.004 : (driftAmp * 0.42));
            double oz = pinkZ.next() * driftAmp;

            double leadX = Mth.clamp(velocity.x * 0.18, -0.10, 0.10);
            double leadZ = Mth.clamp(velocity.z * 0.18, -0.10, 0.10);

            double normX = Mth.clamp(bezier.x + ox + leadX, 0.18, 0.82);
            double normY = isAirborne
                    ? Mth.clamp(bezier.y + oy, 0.79, 0.94)
                    : Mth.clamp(bezier.y + oy, 0.44, 0.90);
            double normZ = Mth.clamp(bezier.z + oz + leadZ, 0.18, 0.82);

            double wx = Mth.lerp(normX, box.minX, box.maxX);
            double wy = Mth.lerp(normY, box.minY, box.maxY);
            double wz = Mth.lerp(normZ, box.minZ, box.maxZ);

            // На грани дистанции удара слегка смещаем мультипоинт к ближайшей поверхности хитбокса для стабильного хита
            if (dist3D > maxRange * 0.80) {
                Vec3 center = box.getCenter();
                Vec3 toEye = eyePos.subtract(center);
                double horizLen = Math.hypot(toEye.x, toEye.z);
                if (horizLen > 1.0e-4) {
                    double halfW = (box.maxX - box.minX) * 0.32;
                    double halfD = (box.maxZ - box.minZ) * 0.32;
                    wx = Mth.lerp(0.35, wx, center.x + (toEye.x / horizLen) * halfW);
                    wz = Mth.lerp(0.35, wz, center.z + (toEye.z / horizLen) * halfD);
                }
            }

            if (!isAirborne && eyePos.y < box.minY + 0.4) {
                wy = Math.min(wy, box.maxY - 0.12);
            }
            return new Vec3(wx, wy, wz);
        }

        private static Vec3 evaluateQuadraticBezier(Vec3 p0, Vec3 p1, Vec3 p2, float t) {
            float u = 1.0f - t;
            float tt = t * t;
            float uu = u * u;
            return p0.scale(uu).add(p1.scale(2.0f * u * t)).add(p2.scale(tt));
        }
    }

    // =========================================================================
    // 4. Модуляция окна атаки (снятие фиксации + перелёт + промах каждые 14 ударов)
    // =========================================================================
    private static final class AttackWindowModulator {
        private final Random random;
        private float overshootYawOffset = 0.0f;
        private float overshootPitchOffset = 0.0f;
        private int recoveryTicksRemaining = 0;
        private float postAttackDriftYaw = 0.0f;
        private float postAttackDriftPitch = 0.0f;

        AttackWindowModulator(Random random) {
            this.random = random;
        }

        void reset() {
            overshootYawOffset = 0.0f;
            overshootPitchOffset = 0.0f;
            recoveryTicksRemaining = 0;
            postAttackDriftYaw = 0.0f;
            postAttackDriftPitch = 0.0f;
        }

        void onTargetSwitch() {
            reset();
        }

        void onAttackExecuted(float lastDy, float lastDp, BiomechanicalDriftEngine drift) {
            if (random.nextFloat() < drift.overshootProbability) {
                float dirYaw = Math.abs(lastDy) > 0.15f ? Math.signum(lastDy) : (random.nextBoolean() ? 1.0f : -1.0f);
                float mag = 0.70f + random.nextFloat() * 1.15f;
                overshootYawOffset = dirYaw * mag;
                overshootPitchOffset = (float) random.nextGaussian() * 0.22f;
                recoveryTicksRemaining = 2 + random.nextInt(2);
            }
            postAttackDriftYaw = (float) random.nextGaussian() * 0.38f;
            postAttackDriftPitch = (float) random.nextGaussian() * 0.12f;
        }

        void onSwingMiss(BiomechanicalDriftEngine drift) {
            float dirYaw = random.nextBoolean() ? 1.0f : -1.0f;
            overshootYawOffset = dirYaw * (0.95f + drift.fatigueLevel * 0.85f);
            overshootPitchOffset = (float) random.nextGaussian() * 0.25f;
            recoveryTicksRemaining = 2 + random.nextInt(2);
        }

        float[] modulateTarget(
                float currentYaw,
                float currentPitch,
                float targetYaw,
                float targetPitch,
                boolean inAttackWindow,
                BiomechanicalDriftEngine drift,
                float sessionRisk,
                float forcedMissYaw,
                float forcedMissPitch
        ) {
            float yawErr = Mth.wrapDegrees(targetYaw - currentYaw);

            if (forcedMissYaw == 0.0f
                    && inAttackWindow
                    && recoveryTicksRemaining == 0
                    && Math.abs(yawErr) > 4.0f
                    && Math.abs(yawErr) < 18.0f) {
                if (random.nextFloat() < drift.overshootProbability * 0.40f) {
                    overshootYawOffset = Math.signum(yawErr) * (0.65f + random.nextFloat() * 0.80f);
                    overshootPitchOffset = (float) random.nextGaussian() * 0.18f;
                    recoveryTicksRemaining = 2;
                }
            }

            if (recoveryTicksRemaining > 0) {
                recoveryTicksRemaining--;
                overshootYawOffset *= 0.55f;
                overshootPitchOffset *= 0.52f;
            } else {
                overshootYawOffset *= 0.35f;
                overshootPitchOffset *= 0.35f;
            }

            postAttackDriftYaw = postAttackDriftYaw * 0.82f + (float) random.nextGaussian() * 0.05f;
            postAttackDriftPitch = postAttackDriftPitch * 0.80f + (float) random.nextGaussian() * 0.018f;

            float riskBoost = sessionRisk > 0.35f ? 1.20f : 1.0f;
            float outYaw = targetYaw + (overshootYawOffset + postAttackDriftYaw) * riskBoost + forcedMissYaw;
            float outPitch = Mth.clamp(
                    targetPitch + (overshootPitchOffset + postAttackDriftPitch) * riskBoost + forcedMissPitch,
                    -89.9f,
                    89.9f
            );
            return new float[]{outYaw, outPitch};
        }

        float getFixationMultiplier(boolean inAttackWindow, boolean applyingForcedMiss) {
            if (inAttackWindow || recoveryTicksRemaining > 0 || applyingForcedMiss) {
                return 0.12f;
            }
            return 1.0f;
        }

        boolean isRecoveringOvershoot() {
            return recoveryTicksRemaining > 0;
        }
    }

    // =========================================================================
    // 5. Быстрый легитный контроллер на базе:
    //    - Закона Фиттса: MT = a + b * log2(D / W + 1)
    //    - Асимметричного Minimum-Jerk профиля: s(tau') = 10*tau'^3 - 15*tau'^4 + 6*tau'^5
    //    - Сигнал-зависимого шума (Harris & Wolpert): sigma(w) = sigma0 + k * |w|
    //    - Вариативности параметров между поддвижениями ("небольшая разница")
    // =========================================================================
    private static final class MinimumJerkMotorController {
        private final Random random;
        private float forearmVelYaw;
        private float forearmVelPitch;
        private float wristVelYaw;
        private float wristVelPitch;
        private float prevStepYaw;
        private float prevStepPitch;

        // Индивидуальные параметры текущего поддвижения для естественной разницы кривых скорости
        private float submovementDurationScale = 1.0f;
        private float submovementSkewGamma = 0.88f;
        private float submovementArcCurvature = 0.03f;
        private float submovementPhase = 0.0f;
        private float lastCommandedDist = 0.0f;

        MinimumJerkMotorController(Random random) {
            this.random = random;
            onNewSubmovement(random);
        }

        void syncPosition(float yaw, float pitch) {
            // Сохраняем инерцию кисти, но обнуляем устаревшее ускорение при внешней синхронизации
            prevStepYaw *= 0.35f;
            prevStepPitch *= 0.35f;
        }

        void reset(float yaw, float pitch) {
            forearmVelYaw = 0.0f;
            forearmVelPitch = 0.0f;
            wristVelYaw = 0.0f;
            wristVelPitch = 0.0f;
            prevStepYaw = 0.0f;
            prevStepPitch = 0.0f;
            submovementPhase = 0.0f;
            lastCommandedDist = 0.0f;
            onNewSubmovement(random);
        }

        void onNewSubmovement(Random rnd) {
            // Небольшая разница в длительности (±12%), асимметрии пика скорости и дуге кисти
            submovementDurationScale = Mth.clamp(1.0f + (float) rnd.nextGaussian() * 0.085f, 0.84f, 1.18f);
            submovementSkewGamma = Mth.clamp(0.88f + (float) rnd.nextGaussian() * 0.045f, 0.78f, 0.98f);
            submovementArcCurvature = (float) rnd.nextGaussian() * 0.038f;
            submovementPhase = 0.0f;
        }

        float[] step(
                float currentYaw,
                float currentPitch,
                float targetYaw,
                float targetPitch,
                float angularTargetWidth,
                BiomechanicalDriftEngine drift,
                float fixationMultiplier,
                boolean isAirborne,
                boolean sharpTransition,
                Random rnd
        ) {
            float errYaw = Mth.wrapDegrees(targetYaw - currentYaw);
            float errPitch = targetPitch - currentPitch;
            float angularDist = (float) Math.hypot(errYaw, errPitch);

            if (angularDist < 0.04f) {
                forearmVelYaw *= 0.3f;
                forearmVelPitch *= 0.3f;
                wristVelYaw *= 0.3f;
                wristVelPitch *= 0.3f;
                prevStepYaw = 0.0f;
                prevStepPitch = 0.0f;
                return new float[]{0.0f, 0.0f};
            }

            // Если появился новый крупный сдвиг цели — запускаем новое поддвижение с новыми параметрами
            if (angularDist > lastCommandedDist + 4.5f) {
                onNewSubmovement(rnd);
            }
            lastCommandedDist = angularDist;

            // 1. Закон Фиттса: расчёт оптимального времени движения MT (в тиках)
            float indexOfDifficulty = (float) (Math.log((angularDist / Math.max(2.0f, angularTargetWidth)) + 1.0) / Math.log(2.0));
            float movementTimeTicks = (drift.fittsIntercept + drift.fittsSlope * indexOfDifficulty) * submovementDurationScale;
            if (sharpTransition) {
                movementTimeTicks *= 0.72f;
            }
            movementTimeTicks = Mth.clamp(movementTimeTicks, 1.05f, 5.2f);

            // 2. Асимметричный Minimum-Jerk профиль: s(tau') = 10*tau'^3 - 15*tau'^4 + 6*tau'^5
            submovementPhase = Mth.clamp(submovementPhase + (1.0f / movementTimeTicks), 0.18f, 1.0f);
            float warpedTau = (float) Math.pow(submovementPhase, submovementSkewGamma);
            float t2 = warpedTau * warpedTau;
            float t3 = t2 * warpedTau;
            float minJerkProgress = Mth.clamp(t3 * (10.0f + warpedTau * (-15.0f + 6.0f * warpedTau)), 0.38f, 1.0f);

            // Двухзвенная модель (предплечье для больших углов + кисть для точной доводки)
            float forearmShare = Mth.clamp((angularDist - 3.5f) / 26.0f, 0.18f, 0.88f);
            float wristShare = 1.0f - forearmShare * 0.62f;

            float pitchGainBoost = (isAirborne || sharpTransition) ? 1.32f : 0.95f;

            float desiredForearmVy = errYaw * drift.forearmResponsiveness * forearmShare;
            float desiredForearmVp = errPitch * (drift.forearmResponsiveness * pitchGainBoost) * forearmShare;
            forearmVelYaw = Mth.lerp(0.62f, forearmVelYaw, desiredForearmVy);
            forearmVelPitch = Mth.lerp(0.65f, forearmVelPitch, desiredForearmVp);

            float desiredWristVy = errYaw * drift.wristResponsiveness * wristShare;
            float desiredWristVp = errPitch * (drift.wristResponsiveness * pitchGainBoost) * wristShare;
            wristVelYaw = Mth.lerp(0.74f, wristVelYaw, desiredWristVy);
            wristVelPitch = Mth.lerp(0.76f, wristVelPitch, desiredWristVp);

            // Смешиваем биомеханическую инерцию звеньев с траекторией Minimum-Jerk
            float kinematicVy = (forearmVelYaw + wristVelYaw) * 0.45f + (errYaw * minJerkProgress) * 0.55f;
            float kinematicVp = (forearmVelPitch + wristVelPitch) * 0.45f + (errPitch * minJerkProgress) * 0.55f;

            // 3. Естественная кривизна дуги кисти (cross-axis coupling) при горизонтальных разворотах
            if (!isAirborne && angularDist > 5.0f) {
                float arcBell = (float) Math.sin(Math.PI * warpedTau);
                kinematicVp += Math.abs(kinematicVy) * submovementArcCurvature * arcBell;
            }

            // Мягкое демпфирование только при сверхточном совпадении (< 0.85 град)
            float fixationDamping = 1.0f;
            if (angularDist < 0.85f) {
                float lockRatio = 1.0f - (angularDist / 0.85f);
                fixationDamping = 1.0f - (drift.baseFixationStrength * fixationMultiplier * lockRatio * 0.45f);
            }
            kinematicVy *= fixationDamping;
            kinematicVp *= fixationDamping;

            // 4. Сигнал-зависимый шум (Harris & Wolpert): вариативность пропорциональна скорости движения
            float speedMag = (float) Math.hypot(kinematicVy, kinematicVp);
            if (speedMag > 1.2f) {
                float sdnStd = drift.sdnGain * speedMag;
                kinematicVy += Mth.clamp((float) rnd.nextGaussian() * sdnStd, -sdnStd * 2.0f, sdnStd * 2.0f);
                if (!isAirborne) {
                    kinematicVp += Mth.clamp((float) rnd.nextGaussian() * (sdnStd * 0.45f), -sdnStd, sdnStd);
                }
            }

            // Ограничение рывка (Jerk limit) — высокое для быстрой доводки, но сглаживает 1-тиковые скачки
            float maxJerkYaw = 14.0f + angularDist * 0.45f;
            float maxJerkPitch = (isAirborne || sharpTransition)
                    ? (12.0f + angularDist * 0.42f)
                    : (7.5f + angularDist * 0.28f);

            float outDy = prevStepYaw + Mth.clamp(kinematicVy - prevStepYaw, -maxJerkYaw, maxJerkYaw) * 0.88f;
            float outDp = prevStepPitch + Mth.clamp(kinematicVp - prevStepPitch, -maxJerkPitch, maxJerkPitch) * 0.88f;

            // Не перелетаем цель за один шаг, если не запланирован осознанный overshoot/miss
            if (Math.abs(outDy) > Math.abs(errYaw) && Math.signum(outDy) == Math.signum(errYaw) && Math.abs(errYaw) > 0.5f) {
                outDy = Mth.lerp(0.75f, outDy, errYaw);
            }
            if (Math.abs(outDp) > Math.abs(errPitch) && Math.signum(outDp) == Math.signum(errPitch) && Math.abs(errPitch) > 0.4f) {
                outDp = Mth.lerp(0.80f, outDp, errPitch);
            }

            prevStepYaw = outDy;
            prevStepPitch = outDp;
            return new float[]{outDy, outDp};
        }
    }

    // =========================================================================
    // 6. Широкополосный AR(2) синтезатор тремора
    // =========================================================================
    private static final class BroadbandTremorSynthesizer {
        private final Random random;
        private float y1, y2;
        private float p1, p2;

        BroadbandTremorSynthesizer(Random random) {
            this.random = random;
        }

        void reset() {
            y1 = y2 = 0.0f;
            p1 = p2 = 0.0f;
        }

        float[] sample(BiomechanicalDriftEngine drift, boolean inAttackWindow, boolean isAirborne) {
            float windowGain = inAttackWindow ? 1.15f : 0.85f;
            // В прыжке вертикальный микротремор минимален, чтобы прицел ровно держал голову/шею
            float pitchAirborneScale = isAirborne ? 0.15f : 1.0f;

            float epsYaw = (float) random.nextGaussian() * drift.tremorAmplitudeYaw * windowGain;
            float epsPitch = (float) random.nextGaussian() * drift.tremorAmplitudePitch * windowGain * pitchAirborneScale;

            float nextYaw = drift.arPhi1 * y1 + drift.arPhi2 * y2 + epsYaw;
            float nextPitch = (drift.arPhi1 * p1 + drift.arPhi2 * p2) * pitchAirborneScale + epsPitch;

            nextYaw = Mth.clamp(nextYaw, -1.15f, 1.15f);
            nextPitch = Mth.clamp(nextPitch, isAirborne ? -0.08f : -0.45f, isAirborne ? 0.08f : 0.45f);

            y2 = y1;
            y1 = nextYaw;
            p2 = p1;
            p1 = nextPitch;

            return new float[]{nextYaw, nextPitch};
        }
    }

    // =========================================================================
    // 7. Защита вертикальной динамики (в прыжке не душит pitch, убирает качели вверх-вниз)
    // =========================================================================
    private static final class PitchDynamicsGuard {
        private static final int WINDOW = 32;
        private final float[] ring = new float[WINDOW];
        private int index = 0;
        private int count = 0;
        private float prevFilteredPitch = 0.0f;

        void reset() {
            index = 0;
            count = 0;
            prevFilteredPitch = 0.0f;
        }

        float filterPitchDelta(float deltaYaw, float deltaPitch, boolean isAirborne, boolean sharpTransition) {
            float clamped;
            if (isAirborne || sharpTransition) {
                // В прыжке разрешаем полный ход pitch для компенсации дуги прыжка и фиксации на голове/шее,
                // но гасим паразитные знакопеременные микродёрганья (вверх-вниз)
                clamped = Mth.clamp(deltaPitch, -14.0f, 14.0f);
                if (isAirborne
                        && !sharpTransition
                        && Math.signum(clamped) != Math.signum(prevFilteredPitch)
                        && Math.abs(clamped) < 0.85f
                        && Math.abs(prevFilteredPitch) < 0.85f) {
                    clamped *= 0.20f;
                }
            } else {
                float maxVerticalRatio = Math.abs(deltaYaw) < 0.8f ? 0.65f : 0.92f;
                float bound = Math.max(0.65f, Math.abs(deltaYaw) * maxVerticalRatio);
                clamped = Mth.clamp(deltaPitch, -bound, bound);
            }

            ring[index] = clamped;
            index = (index + 1) % WINDOW;
            count = Math.min(count + 1, WINDOW);

            if (!isAirborne && !sharpTransition && count >= 12) {
                float mean = 0.0f;
                for (int i = 0; i < count; i++) {
                    mean += ring[i];
                }
                mean /= count;

                float var = 0.0f;
                float cov1 = 0.0f;
                for (int i = 0; i < count; i++) {
                    float d0 = ring[i] - mean;
                    var += d0 * d0;
                    if (i > 0) {
                        float d1 = ring[i - 1] - mean;
                        cov1 += d0 * d1;
                    }
                }
                float lag1 = var > 1.0e-5f ? (cov1 / var) : 0.5f;
                if (lag1 < 0.28f) {
                    clamped = Mth.lerp(0.28f, clamped, prevFilteredPitch);
                }
            }

            prevFilteredPitch = clamped;
            return clamped;
        }
    }

    // =========================================================================
    // 8. Эмулятор сенсора мыши и точного GCD-квантования
    // =========================================================================
    private static final class MouseSensorEmulator {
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
    // 9. Розовый шум (генератор Восса — Маккартни)
    // =========================================================================
    private static final class PinkNoiseOctaves {
        private static final int OCTAVES = 5;
        private final Random random;
        private final float[] rows = new float[OCTAVES];
        private int counter = 0;
        private float runningSum = 0.0f;

        PinkNoiseOctaves(Random random) {
            this.random = random;
            for (int i = 0; i < OCTAVES; i++) {
                rows[i] = (float) random.nextGaussian();
                runningSum += rows[i];
            }
        }

        float next() {
            counter++;
            int lastBit = counter & -counter;
            int octave = Integer.numberOfTrailingZeros(lastBit);
            if (octave < OCTAVES) {
                runningSum -= rows[octave];
                rows[octave] = (float) random.nextGaussian();
                runningSum += rows[octave];
            }
            float white = (float) random.nextGaussian();
            return (runningSum + white) / (OCTAVES + 1.0f);
        }
    }

    // =========================================================================
    // 10. Внутренний 32-тиковый самоаудитор сессионного риска
    // =========================================================================
    private static final class ShardWindowSelfAuditor {
        private static final int WINDOW = 32;
        private final float[] dyRing = new float[WINDOW];
        private final float[] dpRing = new float[WINDOW];
        private final boolean[] atkRing = new boolean[WINDOW];
        private int idx = 0;
        private int count = 0;
        private float emaRisk = 0.10f;

        void reset() {
            idx = 0;
            count = 0;
            emaRisk = 0.10f;
        }

        void recordTick(float dy, float dp, boolean attack) {
            dyRing[idx] = dy;
            dpRing[idx] = dp;
            atkRing[idx] = attack;
            idx = (idx + 1) % WINDOW;
            count = Math.min(count + 1, WINDOW);

            if (count == WINDOW) {
                evaluateWindow();
            }
        }

        void markLastTickAttack() {
            int prev = (idx - 1 + WINDOW) % WINDOW;
            atkRing[prev] = true;
        }

        private void evaluateWindow() {
            int frozenTicksBeforeAttack = 0;

            for (int i = 0; i < WINDOW; i++) {
                int pos = (idx + i) % WINDOW;
                if (atkRing[pos] && i >= 3) {
                    for (int k = 1; k <= 3; k++) {
                        int prev = (idx + i - k) % WINDOW;
                        if (Math.abs(dyRing[prev]) < 0.02f && Math.abs(dpRing[prev]) < 0.02f) {
                            frozenTicksBeforeAttack++;
                        }
                    }
                }
            }

            float freezePenalty = frozenTicksBeforeAttack * 0.12f;
            float instantRisk = Mth.clamp(0.08f + freezePenalty, 0.02f, 0.95f);
            emaRisk = emaRisk * 0.85f + instantRisk * 0.15f;
        }

        float getRisk() {
            return emaRisk;
        }
    }
}
