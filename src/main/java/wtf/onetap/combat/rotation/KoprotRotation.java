package wtf.onetap.combat.rotation;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Биомеханическая ротация Koprot:
 * - Работает СТРОГО в прыжке (!player.isOnGround()); на земле полностью отпускает прицел.
 * - Наводится исключительно в область головы (81%–96% высоты хитбокса), не уходя в тело при падении.
 * - Использует медленный дрейф мультипоинта по голове, плавную доводку и GCD-квантование.
 */
public class KoprotRotation {

    private final MinecraftClient mc = MinecraftClient.getInstance();

    private Vec3d currentHeadOffset = Vec3d.ZERO;
    private Vec3d targetHeadOffset = Vec3d.ZERO;
    private Vec3d microDrift = Vec3d.ZERO;

    private int retargetCooldown = 0;
    private int airTicks = 0;

    private float currentYaw;
    private float currentPitch;
    private float lastYawDelta;
    private float lastPitchDelta;
    private boolean active;

    public void reset() {
        reset(mc.player);
    }

    public void reset(ClientPlayerEntity player) {
        this.active = false;
        this.retargetCooldown = 0;
        this.airTicks = 0;
        this.lastYawDelta = 0.0f;
        this.lastPitchDelta = 0.0f;
        this.microDrift = Vec3d.ZERO;
        if (player != null) {
            this.currentYaw = player.getYaw();
            this.currentPitch = player.getPitch();
        }
    }

    /**
     * Основной метод обновления ротации (вызывать каждый тик из KillAura).
     *
     * @param target текущая цель KillAura
     * @return true, если игрок в прыжке и ротация активна; false, если игрок на земле
     */
    public boolean update(LivingEntity target) {
        ClientPlayerEntity player = mc.player;
        if (player == null || target == null || !target.isAlive()) {
            reset(player);
            return false;
        }

        // ТОЛЬКО ПРИ ПРЫЖКЕ: на земле полностью снимаем захват и возвращаем углы игрока
        if (player.isOnGround()) {
            this.active = false;
            this.retargetCooldown = 0;
            this.airTicks = 0;
            this.lastYawDelta = 0.0f;
            this.lastPitchDelta = 0.0f;
            this.currentYaw = player.getYaw();
            this.currentPitch = player.getPitch();
            return false;
        }

        if (!this.active) {
            this.active = true;
            this.airTicks = 0;
            this.currentYaw = player.getYaw();
            this.currentPitch = player.getPitch();
            this.retargetCooldown = ThreadLocalRandom.current().nextInt(20, 35);
            this.targetHeadOffset = sampleHeadMultipoint(target);
            this.currentHeadOffset = this.targetHeadOffset.multiply(0.35);
        }

        this.airTicks++;

        // 1. Медленно выбираем новую точку мультипоинта внутри головы (раз в ~1.1–1.9 сек)
        if (--this.retargetCooldown <= 0) {
            this.retargetCooldown = ThreadLocalRandom.current().nextInt(22, 39);
            this.targetHeadOffset = sampleHeadMultipoint(target);
        }

        // 2. Очень плавное перетекание мультипоинта по голове без резких дёрганий
        this.currentHeadOffset = new Vec3d(
                MathHelper.lerp(0.042, this.currentHeadOffset.x, this.targetHeadOffset.x),
                MathHelper.lerp(0.036, this.currentHeadOffset.y, this.targetHeadOffset.y),
                MathHelper.lerp(0.042, this.currentHeadOffset.z, this.targetHeadOffset.z)
        );

        // 3. Лёгкий естественный микродрейф (Ornstein-Uhlenbeck), чтобы прицел не замирал в 1 пикселе
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        this.microDrift = new Vec3d(
                MathHelper.clamp(this.microDrift.x * 0.88 + rng.nextDouble(-0.0025, 0.0025), -0.015, 0.015),
                MathHelper.clamp(this.microDrift.y * 0.88 + rng.nextDouble(-0.0020, 0.0020), -0.012, 0.012),
                MathHelper.clamp(this.microDrift.z * 0.88 + rng.nextDouble(-0.0025, 0.0025), -0.015, 0.015)
        );

        // 4. Расчёт точки строго в пределах головы цели
        Vec3d aimPoint = getClampedHeadPoint(target);

        // 5. Плавная биомеханическая доводка с ограничением ускорения
        float[] desired = calculateAngles(player.getEyePos(), aimPoint);
        float yawDiff = MathHelper.wrapDegrees(desired[0] - this.currentYaw);
        float pitchDiff = desired[1] - this.currentPitch;

        // В первые тики прыжка чуть мягче входим в траекторию (Minimum-Jerk старт)
        float engageScale = MathHelper.clamp(this.airTicks / 3.0f, 0.45f, 1.0f);
        float targetYawStep = MathHelper.clamp(yawDiff * 0.30f * engageScale, -16.5f, 16.5f);
        float targetPitchStep = MathHelper.clamp(pitchDiff * 0.26f * engageScale, -13.0f, 13.0f);

        float smoothYawStep = MathHelper.lerp(0.65f, this.lastYawDelta, targetYawStep);
        float smoothPitchStep = MathHelper.lerp(0.65f, this.lastPitchDelta, targetPitchStep);

        float rawNextYaw = this.currentYaw + smoothYawStep;
        float rawNextPitch = this.currentPitch + smoothPitchStep;

        // 6. GCD-квантование под чувствительность мыши клиента
        float[] gcdAngles = applyGcd(this.currentYaw, this.currentPitch, rawNextYaw, rawNextPitch);
        this.lastYawDelta = MathHelper.wrapDegrees(gcdAngles[0] - this.currentYaw);
        this.lastPitchDelta = gcdAngles[1] - this.currentPitch;

        this.currentYaw = gcdAngles[0];
        this.currentPitch = MathHelper.clamp(gcdAngles[1], -89.9f, 89.9f);

        return true;
    }

    /**
     * Алиас для совместимости, если KillAura вызывает tick(target).
     */
    public boolean tick(LivingEntity target) {
        return update(target);
    }

    private Vec3d getClampedHeadPoint(LivingEntity target) {
        Box box = target.getBoundingBox();
        double height = target.getHeight();

        // Базовая точка — центр головы / уровень глаз (~88% от высоты хитбокса)
        double baseHeadY = box.minY + height * 0.88;
        Vec3d headCenter = new Vec3d(
                (box.minX + box.maxX) * 0.5,
                baseHeadY,
                (box.minZ + box.maxZ) * 0.5
        );

        Vec3d point = headCenter.add(this.currentHeadOffset).add(this.microDrift);

        // Жёсткий зажим строго по границам головы: не опускается в грудь/ноги при падении
        double minHeadY = box.minY + height * 0.81; // линия подбородка
        double maxHeadY = box.maxY - 0.04;          // макушка
        double padX = Math.min(0.08, target.getWidth() * 0.15);
        double padZ = Math.min(0.08, target.getWidth() * 0.15);

        return new Vec3d(
                MathHelper.clamp(point.x, box.minX + padX, box.maxX - padX),
                MathHelper.clamp(point.y, minHeadY, maxHeadY),
                MathHelper.clamp(point.z, box.minZ + padZ, box.maxZ - padZ)
        );
    }

    private Vec3d sampleHeadMultipoint(LivingEntity target) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        double maxHoriz = Math.min(0.13, target.getWidth() * 0.21);
        double maxVert = target.getHeight() * 0.05; // плавный ход от подбородка до лба

        return new Vec3d(
                rng.nextDouble(-maxHoriz, maxHoriz),
                rng.nextDouble(-maxVert, maxVert),
                rng.nextDouble(-maxHoriz, maxHoriz)
        );
    }

    private float[] calculateAngles(Vec3d from, Vec3d to) {
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90.0f;
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, distXZ));
        return new float[]{MathHelper.wrapDegrees(yaw), pitch};
    }

    private float[] applyGcd(float prevYaw, float prevPitch, float targetYaw, float targetPitch) {
        double sens = mc.options.getMouseSensitivity().getValue() * 0.6 + 0.2;
        double gcd = sens * sens * sens * 1.2;
        if (gcd <= 1.0E-7) {
            return new float[]{targetYaw, targetPitch};
        }

        float deltaYaw = MathHelper.wrapDegrees(targetYaw - prevYaw);
        float deltaPitch = targetPitch - prevPitch;

        float fixedYaw = prevYaw + (float) (Math.round(deltaYaw / gcd) * gcd);
        float fixedPitch = prevPitch + (float) (Math.round(deltaPitch / gcd) * gcd);
        return new float[]{fixedYaw, fixedPitch};
    }

    public float getYaw() {
        return this.currentYaw;
    }

    public float getPitch() {
        return this.currentPitch;
    }

    public boolean isActive() {
        return this.active;
    }

    public boolean shouldRotate() {
        return this.active;
    }
}
