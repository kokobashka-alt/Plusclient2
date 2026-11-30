package wtf.onetap.combat.rotation;

import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.LivingEntity;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import wtf.onetap.util.MinecraftAccess;

import java.util.Random;

public class KoprotRotation implements MinecraftAccess {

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

    private RotationState state = RotationState.IDLE;
    private float currentYaw;
    private float currentPitch;
    private float lastDeltaYaw;
    private float lastDeltaPitch;

    private int ticksSinceLastAttack = 100;
    private int imminentAttackTicks = -1;
    private int disengageTicks = 0;
    private int activeEntityId = -1;

    public KoprotRotation() {
        reset();
    }

    public void reset() {
        MinecraftClient client = resolveClient();
        if (client.player != null) {
            currentYaw = client.player.getYaw();
            currentPitch = client.player.getPitch();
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
        state = RotationState.IDLE;

        driftEngine.reset();
        perceptionBuffer.reset();
        hitboxScanner.reset();
        motorController.reset(currentYaw, currentPitch);
        tremorSynthesizer.reset();
        attackModulator.reset();
        pitchGuard.reset();
        selfAuditor.reset();
    }

    public void update(LivingEntity target) {
        update(target, false);
    }

    public void update(LivingEntity target, boolean attackImminent) {
        MinecraftClient client = resolveClient();
        if (client.player == null) {
            return;
        }

        if (target == null || !target.isAlive()) {
            tickIdle();
            return;
        }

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
        driftEngine.step();

        // 2. Буфер зрительно-моторной задержки (реакция 1-3 тика на смену стрейфа)
        Vec3d perceivedPos = perceptionBuffer.pushAndSample(target, driftEngine.reactionDelayTicks);
        Box perceivedBox = target.getBoundingBox().offset(perceivedPos.subtract(target.getPos()));

        // 3. Криволинейный анатомический сканер хитбокса (3D Безье + розовый шум)
        Vec3d aimPoint = hitboxScanner.computeAimPoint(
                client.player.getEyePos(),
                perceivedBox,
                target.getVelocity(),
                driftEngine
        );

        float[] desiredAngles = computeLookAngles(client.player.getEyePos(), aimPoint);
        float targetYaw = desiredAngles[0];
        float targetPitch = desiredAngles[1];

        // 4. Модуляция окна вокруг атаки (снятие фиксации + контролируемый перелёт)
        boolean inAttackWindow = (imminentAttackTicks >= 0 && imminentAttackTicks <= 4)
                || (ticksSinceLastAttack <= 2);

        float[] modulatedTarget = attackModulator.modulateTarget(
                currentYaw,
                currentPitch,
                targetYaw,
                targetPitch,
                inAttackWindow,
                ticksSinceLastAttack,
                driftEngine,
                selfAuditor.getRisk()
        );

        if (attackModulator.isRecoveringOvershoot()) {
            state = RotationState.OVERSHOOT_RECOVERY;
        } else if (Math.abs(MathHelper.wrapDegrees(modulatedTarget[0] - currentYaw)) > 14.0f) {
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
        rawDeltaPitch = pitchGuard.filterPitchDelta(rawDeltaYaw, rawDeltaPitch, driftEngine);

        // 8. Точное GCD-квантование под чувствительность мыши клиента
        float[] quantized = sensorEmulator.quantize(
                currentYaw,
                currentPitch,
                rawDeltaYaw,
                rawDeltaPitch,
                client.options.getMouseSensitivity().getValue()
        );

        lastDeltaYaw = quantized[0];
        lastDeltaPitch = quantized[1];
        currentYaw += lastDeltaYaw;
        currentPitch = MathHelper.clamp(currentPitch + lastDeltaPitch, -89.9f, 89.9f);
        disengageTicks = 0;

        // 9. Самоаудит 32-тикового окна
        selfAuditor.recordTick(lastDeltaYaw, lastDeltaPitch, ticksSinceLastAttack == 0, ticksSinceLastAttack);
    }

    public void tickIdle() {
        MinecraftClient client = resolveClient();
        if (client.player == null) {
            state = RotationState.IDLE;
            return;
        }

        activeEntityId = -1;
        ticksSinceLastAttack = Math.min(ticksSinceLastAttack + 1, 200);
        imminentAttackTicks = -1;

        float playerYaw = client.player.getYaw();
        float playerPitch = client.player.getPitch();
        float yawDiff = MathHelper.wrapDegrees(playerYaw - currentYaw);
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
        driftEngine.step();

        float blend = MathHelper.clamp(0.18f + disengageTicks * 0.025f, 0.18f, 0.55f);
        float[] tremor = tremorSynthesizer.sample(driftEngine, false);
        float rawDy = yawDiff * blend + tremor[0] * 0.5f;
        float rawDp = pitchDiff * blend + tremor[1] * 0.35f;

        float[] quantized = sensorEmulator.quantize(
                currentYaw,
                currentPitch,
                rawDy,
                rawDp,
                client.options.getMouseSensitivity().getValue()
        );

        lastDeltaYaw = quantized[0];
        lastDeltaPitch = quantized[1];
        currentYaw += lastDeltaYaw;
        currentPitch = MathHelper.clamp(currentPitch + lastDeltaPitch, -89.9f, 89.9f);
    }

    public void notifyPreAttackWindow(int ticksUntilSwing) {
        this.imminentAttackTicks = MathHelper.clamp(ticksUntilSwing, 0, 5);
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

    public boolean isReadyToClickOnTarget(LivingEntity target) {
        return isReadyToClickOnTarget(target, 3.0);
    }

    public boolean isReadyToClickOnTarget(LivingEntity target, double maxRange) {
        if (target == null || !target.isAlive() || state == RotationState.IDLE || state == RotationState.DISENGAGING) {
            return false;
        }
        return isCrosshairOnTarget(target, maxRange);
    }

    public boolean isCrosshairOnTarget(LivingEntity target, double maxRange) {
        MinecraftClient client = resolveClient();
        if (client.player == null || target == null) {
            return false;
        }
        Vec3d eyePos = client.player.getEyePos();
        Vec3d lookVec = getRotationVector(currentYaw, currentPitch);
        Vec3d endVec = eyePos.add(lookVec.multiply(maxRange));
        Box expanded = target.getBoundingBox().expand(0.06);
        return expanded.raycast(eyePos, endVec).isPresent();
    }

    public boolean shouldSimulateStrafeMiss() {
        return perceptionBuffer.isRecentStrafeReversal()
                && random.nextFloat() < (0.045f + driftEngine.fatigueLevel * 0.035f);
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

    private MinecraftClient resolveClient() {
        return mc != null ? mc : MinecraftClient.getInstance();
    }

    private static float[] computeLookAngles(Vec3d from, Vec3d to) {
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
        return new float[]{yaw, MathHelper.clamp(pitch, -89.9f, 89.9f)};
    }

    private static Vec3d getRotationVector(float yaw, float pitch) {
        float f = pitch * 0.017453292F;
        float g = -yaw * 0.017453292F;
        float h = MathHelper.cos(g);
        float i = MathHelper.sin(g);
        float j = MathHelper.cos(f);
        float k = MathHelper.sin(f);
        return new Vec3d(i * j, -k, h * j);
    }

    // =========================================================================
    // 1. Ornstein-Uhlenbeck медленный дрейф биомеханической персоны
    // =========================================================================
    private static final class BiomechanicalDriftEngine {
        private final Random random;
        private int ticks;
        private int nextMacroShiftTick;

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
            reset();
        }

        void reset() {
            ticks = 0;
            fatigueLevel = 0.15f + random.nextFloat() * 0.20f;
            reactionDelayTicks = 1 + random.nextInt(2);

            forearmResponsiveness = targetForearm = 0.24f + random.nextFloat() * 0.07f;
            wristResponsiveness = targetWrist = 0.44f + random.nextFloat() * 0.10f;

            // Устойчивые полюса AR(2) внутри единичного круга
            arPhi1 = targetPhi1 = 0.68f + random.nextFloat() * 0.14f;
            arPhi2 = targetPhi2 = -0.18f - random.nextFloat() * 0.10f;

            tremorAmplitudeYaw = targetTremorYaw = 0.14f + random.nextFloat() * 0.06f;
            tremorAmplitudePitch = tremorAmplitudeYaw * 0.42f;

            overshootProbability = targetOvershootProb = 0.26f + random.nextFloat() * 0.14f;
            baseFixationStrength = 0.58f + random.nextFloat() * 0.16f;
            nextMacroShiftTick = 400 + random.nextInt(400);
        }

        void step() {
            ticks++;

            // Каждые 20-40 секунд имитируем смену хвата мыши или лёгкую усталость кисти
            if (ticks >= nextMacroShiftTick) {
                fatigueLevel = MathHelper.clamp(fatigueLevel + (float) random.nextGaussian() * 0.08f, 0.05f, 0.85f);
                targetForearm = MathHelper.clamp(0.26f - fatigueLevel * 0.04f + (float) random.nextGaussian() * 0.02f, 0.18f, 0.35f);
                targetWrist = MathHelper.clamp(0.48f - fatigueLevel * 0.06f + (float) random.nextGaussian() * 0.03f, 0.34f, 0.60f);
                targetPhi1 = MathHelper.clamp(0.74f + (float) random.nextGaussian() * 0.05f, 0.58f, 0.88f);
                targetPhi2 = MathHelper.clamp(-0.22f + (float) random.nextGaussian() * 0.04f, -0.34f, -0.10f);
                targetTremorYaw = MathHelper.clamp(0.15f + fatigueLevel * 0.06f + (float) random.nextGaussian() * 0.02f, 0.09f, 0.26f);
                targetOvershootProb = MathHelper.clamp(0.28f + fatigueLevel * 0.12f + (float) random.nextGaussian() * 0.05f, 0.16f, 0.48f);

                if (random.nextFloat() < 0.25f) {
                    reactionDelayTicks = fatigueLevel > 0.55f ? (2 + random.nextInt(2)) : (1 + random.nextInt(2));
                }
                nextMacroShiftTick = ticks + 400 + random.nextInt(400);
            }

            // Процесс Орнштейна — Уленбека (плавная релаксация к целевому состоянию + микро-флуктуации)
            float theta = 0.015f;
            forearmResponsiveness = ouStep(forearmResponsiveness, targetForearm, theta, 0.0012f, 0.18f, 0.36f);
            wristResponsiveness = ouStep(wristResponsiveness, targetWrist, theta, 0.0018f, 0.32f, 0.62f);
            arPhi1 = ouStep(arPhi1, targetPhi1, theta, 0.0020f, 0.55f, 0.90f);
            arPhi2 = ouStep(arPhi2, targetPhi2, theta, 0.0018f, -0.36f, -0.08f);
            tremorAmplitudeYaw = ouStep(tremorAmplitudeYaw, targetTremorYaw, theta, 0.0015f, 0.08f, 0.28f);
            tremorAmplitudePitch = tremorAmplitudeYaw * 0.42f;
            overshootProbability = ouStep(overshootProbability, targetOvershootProb, theta, 0.0025f, 0.14f, 0.52f);
        }

        private float ouStep(float current, float mean, float theta, float sigma, float min, float max) {
            float next = current + theta * (mean - current) + (float) random.nextGaussian() * sigma;
            return MathHelper.clamp(next, min, max);
        }
    }

    // =========================================================================
    // 2. Буфер зрительно-моторной задержки (реакция на смену стрейфа)
    // =========================================================================
    private static final class VisuomotorPerceptionBuffer {
        private static final int CAPACITY = 8;
        private final Vec3d[] posRing = new Vec3d[CAPACITY];
        private final Vec3d[] velRing = new Vec3d[CAPACITY];
        private int writeIndex = 0;
        private int count = 0;
        private int ticksSinceReversal = 50;

        void reset() {
            writeIndex = 0;
            count = 0;
            ticksSinceReversal = 50;
        }

        Vec3d pushAndSample(LivingEntity target, int delayTicks) {
            Vec3d pos = target.getPos();
            Vec3d vel = target.getVelocity();

            if (count > 0) {
                int prevIdx = (writeIndex - 1 + CAPACITY) % CAPACITY;
                Vec3d prevVel = velRing[prevIdx];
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

            int effectiveDelay = MathHelper.clamp(delayTicks, 0, count - 1);
            int readIdx = (writeIndex - 1 - effectiveDelay + CAPACITY) % CAPACITY;
            Vec3d delayedPos = posRing[readIdx];
            Vec3d delayedVel = velRing[readIdx];

            // Лёгкая инерционная экстраполяция, затухающая сразу после разворота стрейфа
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

        private Vec3d anchorNorm = new Vec3d(0.5, 0.72, 0.5);
        private Vec3d controlNorm = new Vec3d(0.45, 0.65, 0.55);
        private Vec3d targetNorm = new Vec3d(0.5, 0.74, 0.5);
        private float curveProgress = 1.0f;
        private float curveSpeed = 0.08f;

        CurvedMultipointHitboxScanner(Random random) {
            this.random = random;
            this.pinkX = new PinkNoiseOctaves(random);
            this.pinkY = new PinkNoiseOctaves(random);
            this.pinkZ = new PinkNoiseOctaves(random);
        }

        void reset() {
            anchorNorm = new Vec3d(0.5, 0.72, 0.5);
            controlNorm = new Vec3d(0.48, 0.68, 0.52);
            targetNorm = new Vec3d(0.5, 0.74, 0.5);
            curveProgress = 1.0f;
        }

        void onTargetSwitch(Random rnd) {
            pickNewBezierArc(rnd, 0.14);
        }

        void onAttackImpulse(Random rnd) {
            // После удара точка прицеливания плавно дрейфует по грудной/плечевой зоне
            pickNewBezierArc(rnd, 0.10);
        }

        private void pickNewBezierArc(Random rnd, double spread) {
            anchorNorm = evaluateQuadraticBezier(anchorNorm, controlNorm, targetNorm, curveProgress);
            double nx = MathHelper.clamp(0.5 + rnd.nextGaussian() * spread, 0.26, 0.74);
            double ny = MathHelper.clamp(0.73 + rnd.nextGaussian() * (spread * 0.65), 0.52, 0.86);
            double nz = MathHelper.clamp(0.5 + rnd.nextGaussian() * spread, 0.26, 0.74);
            targetNorm = new Vec3d(nx, ny, nz);

            double cx = MathHelper.clamp((anchorNorm.x + nx) * 0.5 + rnd.nextGaussian() * 0.12, 0.20, 0.80);
            double cy = MathHelper.clamp((anchorNorm.y + ny) * 0.5 + rnd.nextGaussian() * 0.08, 0.48, 0.90);
            double cz = MathHelper.clamp((anchorNorm.z + nz) * 0.5 + rnd.nextGaussian() * 0.12, 0.20, 0.80);
            controlNorm = new Vec3d(cx, cy, cz);

            curveProgress = 0.0f;
            curveSpeed = 0.055f + rnd.nextFloat() * 0.045f;
        }

        Vec3d computeAimPoint(Vec3d eyePos, Box box, Vec3d velocity, BiomechanicalDriftEngine drift) {
            if (curveProgress >= 1.0f) {
                pickNewBezierArc(random, 0.075);
            } else {
                curveProgress = Math.min(1.0f, curveProgress + curveSpeed);
            }

            Vec3d bezier = evaluateQuadraticBezier(anchorNorm, controlNorm, targetNorm, curveProgress);

            // Многооктавный розовый шум для живого микро-дрейфа внутри хитбокса
            double driftAmp = 0.028 + drift.fatigueLevel * 0.018;
            double ox = pinkX.next() * driftAmp;
            double oy = pinkY.next() * (driftAmp * 0.45);
            double oz = pinkZ.next() * driftAmp;

            // Лёгкое смещение в сторону движения цели
            double leadX = MathHelper.clamp(velocity.x * 0.18, -0.10, 0.10);
            double leadZ = MathHelper.clamp(velocity.z * 0.18, -0.10, 0.10);

            double wx = MathHelper.lerp(MathHelper.clamp(bezier.x + ox + leadX, 0.18, 0.82), box.minX, box.maxX);
            double wy = MathHelper.lerp(MathHelper.clamp(bezier.y + oy, 0.44, 0.88), box.minY, box.maxY);
            double wz = MathHelper.lerp(MathHelper.clamp(bezier.z + oz + leadZ, 0.18, 0.82), box.minZ, box.maxZ);

            // Если глаза ближе к верхнему краю хитбокса, плавно поджимаем высоту
            if (eyePos.y < box.minY + 0.4) {
                wy = Math.min(wy, box.maxY - 0.12);
            }
            return new Vec3d(wx, wy, wz);
        }

        private static Vec3d evaluateQuadraticBezier(Vec3d p0, Vec3d p1, Vec3d p2, float t) {
            float u = 1.0f - t;
            float tt = t * t;
            float uu = u * u;
            return p0.multiply(uu).add(p1.multiply(2.0f * u * t)).add(p2.multiply(tt));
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
            // Запускаем перелёт по инерции движения мыши после удара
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
                int ticksSinceLastAttack,
                BiomechanicalDriftEngine drift,
                float sessionRisk
        ) {
            float yawErr = MathHelper.wrapDegrees(targetYaw - currentYaw);

            // Предварительный лёгкий перелёт на подлёте к хитбоксу перед кликом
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

            // Остаточный дрейф после наведения (не даёт прицелу встать в «мёртвую» точку)
            postAttackDriftYaw = postAttackDriftYaw * 0.86f + (float) random.nextGaussian() * 0.06f;
            postAttackDriftPitch = postAttackDriftPitch * 0.84f + (float) random.nextGaussian() * 0.025f;

            float riskBoost = sessionRisk > 0.35f ? 1.25f : 1.0f;
            float outYaw = targetYaw + (overshootYawOffset + postAttackDriftYaw) * riskBoost;
            float outPitch = MathHelper.clamp(
                    targetPitch + (overshootPitchOffset + postAttackDriftPitch) * riskBoost,
                    -89.9f,
                    89.9f
            );
            return new float[]{outYaw, outPitch};
        }

        float getFixationMultiplier(boolean inAttackWindow) {
            // В окне [-4..+2] вокруг удара снимаем жёсткую анатомическую фиксацию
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
            float errYaw = MathHelper.wrapDegrees(targetYaw - currentYaw);
            float errPitch = targetPitch - currentPitch;
            float angularDist = (float) Math.hypot(errYaw, errPitch);

            // Анатомическая фиксация (включается только вне окна атаки на малых углах)
            float fixationDamping = 1.0f;
            if (angularDist < 1.35f) {
                float lockRatio = 1.0f - (angularDist / 1.35f);
                fixationDamping = 1.0f - (drift.baseFixationStrength * fixationMultiplier * lockRatio * 0.65f);
            }

            // Крупные довороты ведёт предплечье, тонкую доводку — кисть
            float forearmShare = MathHelper.clamp((angularDist - 4.0f) / 28.0f, 0.15f, 0.85f);
            float wristShare = 1.0f - forearmShare * 0.65f;

            float desiredForearmVy = errYaw * drift.forearmResponsiveness * forearmShare;
            float desiredForearmVp = errPitch * (drift.forearmResponsiveness * 0.82f) * forearmShare;
            forearmVelYaw = MathHelper.lerp(0.38f, forearmVelYaw, desiredForearmVy);
            forearmVelPitch = MathHelper.lerp(0.38f, forearmVelPitch, desiredForearmVp);

            float desiredWristVy = errYaw * drift.wristResponsiveness * wristShare;
            float desiredWristVp = errPitch * (drift.wristResponsiveness * 0.78f) * wristShare;
            wristVelYaw = MathHelper.lerp(0.52f, wristVelYaw, desiredWristVy);
            wristVelPitch = MathHelper.lerp(0.52f, wristVelPitch, desiredWristVp);

            float combinedVy = (forearmVelYaw + wristVelYaw) * fixationDamping;
            float combinedVp = (forearmVelPitch + wristVelPitch) * fixationDamping;

            // Ограничение рывка (Minimum-Jerk envelope) для плавного старта и торможения
            float targetAccYaw = combinedVy - accYaw;
            float targetAccPitch = combinedVp - accPitch;
            float maxJerkYaw = 3.8f + angularDist * 0.18f;
            float maxJerkPitch = 2.6f + angularDist * 0.12f;

            accYaw += MathHelper.clamp(targetAccYaw, -maxJerkYaw, maxJerkYaw) * 0.72f;
            accPitch += MathHelper.clamp(targetAccPitch, -maxJerkPitch, maxJerkPitch) * 0.68f;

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

            nextYaw = MathHelper.clamp(nextYaw, -1.25f, 1.25f);
            nextPitch = MathHelper.clamp(nextPitch, -0.55f, 0.55f);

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

        float filterPitchDelta(float deltaYaw, float deltaPitch, BiomechanicalDriftEngine drift) {
            // Вертикальный микродрейф не должен превышать долю от горизонтального движения при малых углах
            float maxVerticalRatio = Math.abs(deltaYaw) < 0.8f ? 0.45f : 0.75f;
            float clamped = MathHelper.clamp(deltaPitch, -Math.max(0.28f, Math.abs(deltaYaw) * maxVerticalRatio), Math.max(0.28f, Math.abs(deltaYaw) * maxVerticalRatio));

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

                // Не даём стандартному отклонению |Δpitch| раздуваться выше 0.45° на микро-движениях
                if (std > 0.45f && Math.abs(clamped) < 1.1f) {
                    clamped *= (0.45f / std);
                }

                // Если лаг-1 автокорреляция падает (слишком шумный вертикальный ряд), мягко сглаживаем
                if (lag1 < 0.32f) {
                    clamped = MathHelper.lerp(0.35f, clamped, prevFilteredPitch);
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

            // Защита от переполнения pitch при квантовании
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

        void recordTick(float dy, float dp, boolean attack, int ticksSinceAttack) {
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
            float instantRisk = MathHelper.clamp(0.08f + freezePenalty + pitchPenalty, 0.02f, 0.95f);
            emaRisk = emaRisk * 0.85f + instantRisk * 0.15f;
        }

        float getRisk() {
            return emaRisk;
        }
    }
}
