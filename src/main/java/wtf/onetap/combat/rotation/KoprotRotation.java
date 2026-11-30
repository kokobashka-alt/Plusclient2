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
        CLAW_AGGRESSIVE(1.16f, 0.86f, 1.12f, 1),
        PALM_RELAXED(0.84f, 1.10f, 0.82f, 2),
        HYBRID_BALANCED(1.00f, 1.00f, 1.00f, 1);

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
    private final MinimumJerkMotorController motorController = new MinimumJerkMotorController();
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
        this.motorController.reset(this.currentYaw, this.currentPitch);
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
            state = RotationState.ACQUIRING;
        }

        ticksSinceLastAttack = Math.min(ticksSinceLastAttack + 1, 200);
        if (attackImminent && imminentAttackTicks < 0) {
            imminentAttackTicks = 3;
        } else if (imminentAttackTicks >= 0) {
            imminentAttackTicks--;
        }

        // 1. Медленный дрейф биомеханического профиля (усталость / смена хвата)
        driftEngine.step(activeConfig);

        // 2. Буфер зрительно-моторной задержки (реакция 1-3 тика на смену стрейфа)
        Vec3 perceivedPos = perceptionBuffer.pushAndSample(target, driftEngine.reactionDelayTicks);
        AABB perceivedBox = target.getBoundingBox().move(perceivedPos.subtract(target.position()));

        // 3. Криволинейный анатомический сканер хитбокса (3D Безье + розовый шум)
        Vec3 eyePos = client.player.getEyePosition();
        Vec3 aimPoint = hitboxScanner.computeAimPoint(
                eyePos,
                perceivedBox,
                target.getDeltaMovement(),
                driftEngine
        );

        float[] desiredAngles = computeLookAngles(eyePos, aimPoint);
        float targetYaw = desiredAngles[0];
        float targetPitch = desiredAngles[1];

        // 4. Модуляция окна вокруг атаки (снятие фиксации + контролируемый перелёт)
        boolean inAttackWindow = activeConfig.antiFreezeAttackWindow
                && ((imminentAttackTicks >= 0 && imminentAttackTicks <= 4) || (ticksSinceLastAttack <= 2));

        float[] modulatedTarget = attackModulator.modulateTarget(
                currentYaw,
                currentPitch,
                targetYaw,
                targetPitch,
                inAttackWindow,
                driftEngine,
                selfAuditor.getRisk()
        );

        if (attackModulator.isRecoveringOvershoot()) {
            state = RotationState.OVERSHOOT_RECOVERY;
        } else if (Math.abs(Mth.wrapDegrees(modulatedTarget[0] - currentYaw)) > 14.0f) {
            state = RotationState.ACQUIRING;
        } else {
            state = RotationState.TRACKING;
        }

        // 5. Двухступенчатый Minimum-Jerk контроллер (forearm + wrist)
        float[] motorStep = motorController.step(
                currentYaw,
                currentPitch,
                modulatedTarget[0],
                modulatedTarget[1],
                driftEngine,
                attackModulator.getFixationMultiplier(inAttackWindow)
        );

        // 6. Широкополосный AR(2) + розовый тремор (без периодических синусоид)
        float[] tremor = tremorSynthesizer.sample(driftEngine, inAttackWindow);

        float rawDeltaYaw = motorStep[0] + tremor[0];
        float rawDeltaPitch = motorStep[1] + tremor[1];

        // 7. Защита вертикальной дисперсии и лаг-1 автокорреляции pitch
        rawDeltaPitch = pitchGuard.filterPitchDelta(rawDeltaYaw, rawDeltaPitch);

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

        float playerYaw = client.player.getYRot();
        float playerPitch = client.player.getXRot();
        float yawDiff = Mth.wrapDegrees(playerYaw - currentYaw);
        float pitchDiff = playerPitch - currentPitch;

        if (Math.hypot(yawDiff, pitchDiff) < 0.35 || disengageTicks > 18) {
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

        float blend = Mth.clamp(0.18f + disengageTicks * 0.025f, 0.18f, 0.55f);
        float[] tremor = tremorSynthesizer.sample(driftEngine, false);
        float rawDy = yawDiff * blend + tremor[0] * 0.5f;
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
        selfAuditor.markLastTickAttack();
    }

    public void notifyAttackSwingMiss() {
        ticksSinceLastAttack = 0;
        imminentAttackTicks = -1;
        attackModulator.onSwingMiss(driftEngine);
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
        return isCrosshairNearTarget(target, maxRange, 0.06);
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
                && random.nextFloat() < (0.045f + driftEngine.fatigueLevel * 0.035f);
    }

    public boolean shouldSimulateStrafeMiss(LivingEntity target, float maxRange) {
        return shouldSimulateStrafeMiss((double) maxRange);
    }

    public boolean shouldSimulateStrafeMiss(double maxRange) {
        this.lastMaxRange = maxRange;
        return shouldSimulateStrafeMiss();
    }

    public boolean shouldJitterAttackTick() {
        return selfAuditor.getRisk() < 0.42f && random.nextFloat() < 0.14f;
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
            fatigueLevel = 0.15f + random.nextFloat() * 0.20f;
            reactionDelayTicks = profile.baseReactionTicks + random.nextInt(2);

            forearmResponsiveness = targetForearm = (0.24f + random.nextFloat() * 0.07f) * profile.responsivenessScale * speedMul;
            wristResponsiveness = targetWrist = (0.44f + random.nextFloat() * 0.10f) * profile.responsivenessScale * speedMul;

            arPhi1 = targetPhi1 = 0.68f + random.nextFloat() * 0.14f;
            arPhi2 = targetPhi2 = -0.18f - random.nextFloat() * 0.10f;

            tremorAmplitudeYaw = targetTremorYaw = (0.14f + random.nextFloat() * 0.06f) * profile.tremorScale * tremorMul;
            tremorAmplitudePitch = tremorAmplitudeYaw * 0.42f;

            overshootProbability = targetOvershootProb = Mth.clamp(
                    (0.26f + random.nextFloat() * 0.14f) * profile.overshootScale * overMul,
                    0.10f,
                    0.65f
            );
            baseFixationStrength = 0.58f + random.nextFloat() * 0.16f;
            nextMacroShiftTick = 400 + random.nextInt(400);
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

            // Каждые 20-40 секунд имитируем смену хвата мыши или лёгкую усталость кисти
            if (ticks >= nextMacroShiftTick) {
                fatigueLevel = Mth.clamp(fatigueLevel + (float) random.nextGaussian() * 0.08f, 0.05f, 0.85f);
                targetForearm = Mth.clamp(
                        (0.26f - fatigueLevel * 0.04f + (float) random.nextGaussian() * 0.02f) * profile.responsivenessScale * speedMul,
                        0.15f,
                        0.45f
                );
                targetWrist = Mth.clamp(
                        (0.48f - fatigueLevel * 0.06f + (float) random.nextGaussian() * 0.03f) * profile.responsivenessScale * speedMul,
                        0.28f,
                        0.72f
                );
                targetPhi1 = Mth.clamp(0.74f + (float) random.nextGaussian() * 0.05f, 0.58f, 0.88f);
                targetPhi2 = Mth.clamp(-0.22f + (float) random.nextGaussian() * 0.04f, -0.34f, -0.10f);
                targetTremorYaw = Mth.clamp(
                        (0.15f + fatigueLevel * 0.06f + (float) random.nextGaussian() * 0.02f) * profile.tremorScale * tremorMul,
                        0.07f,
                        0.32f
                );
                targetOvershootProb = Mth.clamp(
                        (0.28f + fatigueLevel * 0.12f + (float) random.nextGaussian() * 0.05f) * profile.overshootScale * overMul,
                        0.12f,
                        0.60f
                );

                if (random.nextFloat() < 0.25f) {
                    reactionDelayTicks = profile.baseReactionTicks + (fatigueLevel > 0.55f ? 1 : random.nextInt(2));
                }
                nextMacroShiftTick = ticks + 400 + random.nextInt(400);
            }

            float theta = 0.015f;
            forearmResponsiveness = ouStep(forearmResponsiveness, targetForearm, theta, 0.0012f, 0.15f, 0.45f);
            wristResponsiveness = ouStep(wristResponsiveness, targetWrist, theta, 0.0018f, 0.28f, 0.72f);
            arPhi1 = ouStep(arPhi1, targetPhi1, theta, 0.0020f, 0.55f, 0.90f);
            arPhi2 = ouStep(arPhi2, targetPhi2, theta, 0.0018f, -0.36f, -0.08f);
            tremorAmplitudeYaw = ouStep(tremorAmplitudeYaw, targetTremorYaw, theta, 0.0015f, 0.07f, 0.32f);
            tremorAmplitudePitch = tremorAmplitudeYaw * 0.42f;
            overshootProbability = ouStep(overshootProbability, targetOvershootProb, theta, 0.0025f, 0.12f, 0.62f);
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

        Vec3 pushAndSample(LivingEntity target, int delayTicks) {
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

            double leadScale = ticksSinceReversal <= 3 ? 0.15 : 0.45;
            return delayedPos.add(delayedVel.x * leadScale, delayedVel.y * 0.25, delayedVel.z * leadScale);
        }

        boolean isRecentStrafeReversal() {
            return ticksSinceReversal <= 3;
        }
    }

    // =========================================================================
    // 3. Криволинейный анатомический сканер хитбокса (3D Безье + розовый шум)
    // =========================================================================
    private static final class CurvedMultipointHitboxScanner {
        private final Random random;
        private final PinkNoiseOctaves pinkX;
        private final PinkNoiseOctaves pinkY;
        private final PinkNoiseOctaves pinkZ;

        private Vec3 anchorNorm = new Vec3(0.5, 0.72, 0.5);
        private Vec3 controlNorm = new Vec3(0.45, 0.65, 0.55);
        private Vec3 targetNorm = new Vec3(0.5, 0.74, 0.5);
        private float curveProgress = 1.0f;
        private float curveSpeed = 0.08f;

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
        }

        void onTargetSwitch(Random rnd) {
            pickNewBezierArc(rnd, 0.14);
        }

        void onAttackImpulse(Random rnd) {
            pickNewBezierArc(rnd, 0.10);
        }

        private void pickNewBezierArc(Random rnd, double spread) {
            anchorNorm = evaluateQuadraticBezier(anchorNorm, controlNorm, targetNorm, curveProgress);
            double nx = Mth.clamp(0.5 + rnd.nextGaussian() * spread, 0.26, 0.74);
            double ny = Mth.clamp(0.73 + rnd.nextGaussian() * (spread * 0.65), 0.52, 0.86);
            double nz = Mth.clamp(0.5 + rnd.nextGaussian() * spread, 0.26, 0.74);
            targetNorm = new Vec3(nx, ny, nz);

            double cx = Mth.clamp((anchorNorm.x + nx) * 0.5 + rnd.nextGaussian() * 0.12, 0.20, 0.80);
            double cy = Mth.clamp((anchorNorm.y + ny) * 0.5 + rnd.nextGaussian() * 0.08, 0.48, 0.90);
            double cz = Mth.clamp((anchorNorm.z + nz) * 0.5 + rnd.nextGaussian() * 0.12, 0.20, 0.80);
            controlNorm = new Vec3(cx, cy, cz);

            curveProgress = 0.0f;
            curveSpeed = 0.055f + rnd.nextFloat() * 0.045f;
        }

        Vec3 computeAimPoint(Vec3 eyePos, AABB box, Vec3 velocity, BiomechanicalDriftEngine drift) {
            if (curveProgress >= 1.0f) {
                pickNewBezierArc(random, 0.075);
            } else {
                curveProgress = Math.min(1.0f, curveProgress + curveSpeed);
            }

            Vec3 bezier = evaluateQuadraticBezier(anchorNorm, controlNorm, targetNorm, curveProgress);

            double driftAmp = 0.028 + drift.fatigueLevel * 0.018;
            double ox = pinkX.next() * driftAmp;
            double oy = pinkY.next() * (driftAmp * 0.45);
            double oz = pinkZ.next() * driftAmp;

            double leadX = Mth.clamp(velocity.x * 0.18, -0.10, 0.10);
            double leadZ = Mth.clamp(velocity.z * 0.18, -0.10, 0.10);

            double wx = Mth.lerp(Mth.clamp(bezier.x + ox + leadX, 0.18, 0.82), box.minX, box.maxX);
            double wy = Mth.lerp(Mth.clamp(bezier.y + oy, 0.44, 0.88), box.minY, box.maxY);
            double wz = Mth.lerp(Mth.clamp(bezier.z + oz + leadZ, 0.18, 0.82), box.minZ, box.maxZ);

            if (eyePos.y < box.minY + 0.4) {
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
    // 4. Модуляция окна атаки (снятие фиксации + перелёт + остаточный дрейф)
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
                float mag = 0.85f + random.nextFloat() * 1.45f;
                overshootYawOffset = dirYaw * mag;
                overshootPitchOffset = (float) random.nextGaussian() * 0.35f;
                recoveryTicksRemaining = 3 + random.nextInt(3);
            }
            postAttackDriftYaw = (float) random.nextGaussian() * 0.45f;
            postAttackDriftPitch = (float) random.nextGaussian() * 0.18f;
        }

        void onSwingMiss(BiomechanicalDriftEngine drift) {
            float dirYaw = random.nextBoolean() ? 1.0f : -1.0f;
            overshootYawOffset = dirYaw * (1.2f + drift.fatigueLevel * 1.1f);
            overshootPitchOffset = (float) random.nextGaussian() * 0.40f;
            recoveryTicksRemaining = 4 + random.nextInt(2);
        }

        float[] modulateTarget(
                float currentYaw,
                float currentPitch,
                float targetYaw,
                float targetPitch,
                boolean inAttackWindow,
                BiomechanicalDriftEngine drift,
                float sessionRisk
        ) {
            float yawErr = Mth.wrapDegrees(targetYaw - currentYaw);

            if (inAttackWindow && recoveryTicksRemaining == 0 && Math.abs(yawErr) > 3.5f && Math.abs(yawErr) < 16.0f) {
                if (random.nextFloat() < drift.overshootProbability * 0.45f) {
                    overshootYawOffset = Math.signum(yawErr) * (0.75f + random.nextFloat() * 0.95f);
                    overshootPitchOffset = (float) random.nextGaussian() * 0.25f;
                    recoveryTicksRemaining = 2 + random.nextInt(2);
                }
            }

            if (recoveryTicksRemaining > 0) {
                recoveryTicksRemaining--;
                overshootYawOffset *= 0.62f;
                overshootPitchOffset *= 0.58f;
            } else {
                overshootYawOffset *= 0.40f;
                overshootPitchOffset *= 0.40f;
            }

            postAttackDriftYaw = postAttackDriftYaw * 0.86f + (float) random.nextGaussian() * 0.06f;
            postAttackDriftPitch = postAttackDriftPitch * 0.84f + (float) random.nextGaussian() * 0.025f;

            float riskBoost = sessionRisk > 0.35f ? 1.25f : 1.0f;
            float outYaw = targetYaw + (overshootYawOffset + postAttackDriftYaw) * riskBoost;
            float outPitch = Mth.clamp(
                    targetPitch + (overshootPitchOffset + postAttackDriftPitch) * riskBoost,
                    -89.9f,
                    89.9f
            );
            return new float[]{outYaw, outPitch};
        }

        float getFixationMultiplier(boolean inAttackWindow) {
            if (inAttackWindow || recoveryTicksRemaining > 0) {
                return 0.18f;
            }
            return 1.0f;
        }

        boolean isRecoveringOvershoot() {
            return recoveryTicksRemaining > 0;
        }
    }

    // =========================================================================
    // 5. Двухступенчатый Minimum-Jerk контроллер (forearm + wrist)
    // =========================================================================
    private static final class MinimumJerkMotorController {
        private float forearmVelYaw;
        private float forearmVelPitch;
        private float wristVelYaw;
        private float wristVelPitch;
        private float accYaw;
        private float accPitch;

        void reset(float yaw, float pitch) {
            forearmVelYaw = 0.0f;
            forearmVelPitch = 0.0f;
            wristVelYaw = 0.0f;
            wristVelPitch = 0.0f;
            accYaw = 0.0f;
            accPitch = 0.0f;
        }

        float[] step(
                float currentYaw,
                float currentPitch,
                float targetYaw,
                float targetPitch,
                BiomechanicalDriftEngine drift,
                float fixationMultiplier
        ) {
            float errYaw = Mth.wrapDegrees(targetYaw - currentYaw);
            float errPitch = targetPitch - currentPitch;
            float angularDist = (float) Math.hypot(errYaw, errPitch);

            float fixationDamping = 1.0f;
            if (angularDist < 1.35f) {
                float lockRatio = 1.0f - (angularDist / 1.35f);
                fixationDamping = 1.0f - (drift.baseFixationStrength * fixationMultiplier * lockRatio * 0.65f);
            }

            float forearmShare = Mth.clamp((angularDist - 4.0f) / 28.0f, 0.15f, 0.85f);
            float wristShare = 1.0f - forearmShare * 0.65f;

            float desiredForearmVy = errYaw * drift.forearmResponsiveness * forearmShare;
            float desiredForearmVp = errPitch * (drift.forearmResponsiveness * 0.82f) * forearmShare;
            forearmVelYaw = Mth.lerp(0.38f, forearmVelYaw, desiredForearmVy);
            forearmVelPitch = Mth.lerp(0.38f, forearmVelPitch, desiredForearmVp);

            float desiredWristVy = errYaw * drift.wristResponsiveness * wristShare;
            float desiredWristVp = errPitch * (drift.wristResponsiveness * 0.78f) * wristShare;
            wristVelYaw = Mth.lerp(0.52f, wristVelYaw, desiredWristVy);
            wristVelPitch = Mth.lerp(0.52f, wristVelPitch, desiredWristVp);

            float combinedVy = (forearmVelYaw + wristVelYaw) * fixationDamping;
            float combinedVp = (forearmVelPitch + wristVelPitch) * fixationDamping;

            float targetAccYaw = combinedVy - accYaw;
            float targetAccPitch = combinedVp - accPitch;
            float maxJerkYaw = 3.8f + angularDist * 0.18f;
            float maxJerkPitch = 2.6f + angularDist * 0.12f;

            accYaw += Mth.clamp(targetAccYaw, -maxJerkYaw, maxJerkYaw) * 0.72f;
            accPitch += Mth.clamp(targetAccPitch, -maxJerkPitch, maxJerkPitch) * 0.68f;

            return new float[]{accYaw, accPitch};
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

        float[] sample(BiomechanicalDriftEngine drift, boolean inAttackWindow) {
            float windowGain = inAttackWindow ? 1.22f : 0.90f;

            float epsYaw = (float) random.nextGaussian() * drift.tremorAmplitudeYaw * windowGain;
            float epsPitch = (float) random.nextGaussian() * drift.tremorAmplitudePitch * windowGain;

            float nextYaw = drift.arPhi1 * y1 + drift.arPhi2 * y2 + epsYaw;
            float nextPitch = drift.arPhi1 * p1 + drift.arPhi2 * p2 + epsPitch;

            nextYaw = Mth.clamp(nextYaw, -1.25f, 1.25f);
            nextPitch = Mth.clamp(nextPitch, -0.55f, 0.55f);

            y2 = y1;
            y1 = nextYaw;
            p2 = p1;
            p1 = nextPitch;

            return new float[]{nextYaw, nextPitch};
        }
    }

    // =========================================================================
    // 7. Защита вертикальной дисперсии и автокорреляции первого лага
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

        float filterPitchDelta(float deltaYaw, float deltaPitch) {
            float maxVerticalRatio = Math.abs(deltaYaw) < 0.8f ? 0.45f : 0.75f;
            float bound = Math.max(0.28f, Math.abs(deltaYaw) * maxVerticalRatio);
            float clamped = Mth.clamp(deltaPitch, -bound, bound);

            ring[index] = clamped;
            index = (index + 1) % WINDOW;
            count = Math.min(count + 1, WINDOW);

            if (count >= 12) {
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
                float std = (float) Math.sqrt(var / count);
                float lag1 = var > 1.0e-5f ? (cov1 / var) : 0.5f;

                if (std > 0.45f && Math.abs(clamped) < 1.1f) {
                    clamped *= (0.45f / std);
                }

                if (lag1 < 0.32f) {
                    clamped = Mth.lerp(0.35f, clamped, prevFilteredPitch);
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
        private float emaRisk = 0.12f;

        void reset() {
            idx = 0;
            count = 0;
            emaRisk = 0.12f;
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
            float sumAbsPitch = 0.0f;

            for (int i = 0; i < WINDOW; i++) {
                int pos = (idx + i) % WINDOW;
                sumAbsPitch += Math.abs(dpRing[pos]);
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
            float pitchPenalty = Math.max(0.0f, (sumAbsPitch / WINDOW) - 0.55f) * 0.35f;
            float instantRisk = Mth.clamp(0.08f + freezePenalty + pitchPenalty, 0.02f, 0.95f);
            emaRisk = emaRisk * 0.85f + instantRisk * 0.15f;
        }

        float getRisk() {
            return emaRisk;
        }
    }
}
