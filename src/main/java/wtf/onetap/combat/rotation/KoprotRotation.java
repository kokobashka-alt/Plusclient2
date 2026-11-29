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
 * koprot (v2.1 Extended Biomechanical & Anti-ML Engine)
 *
 * Комплексная биомеханическая модель управления камерой для обхода трансформерных
 * античитов семейства Shard 2.1 (32-tick window + Dual-Model Cross-Check).
 *
 * Архитектурные контуры:
 * 1. VisuomotorPerceptionBuffer   — 16-тиковый буфер сенсорной задержки (140-240 мс) и детектор стрейфов.
 * 2. AnatomicalHitboxScanner      — фовеальная фиксация взгляда на 7 зонах хитбокса + саккадические перебросы.
 * 3. DualActuatorMotorModel       — связанная динамика «Предплечье (макро) + Кисть (микро)» с дугой кисти
 *                                   и сигнал-зависимым шумом Харриса-Волперта.
 * 4. NeuromuscularTremorSynthesizer — двухполосный процесс Орнштейна-Уленбека (постуральный дрейф + 9 Гц тремор).
 * 5. ClickKinematicsAndRecoil     — напряжение хвата перед кликом, механический импульс ЛКМ, follow-through
 *                                   на тиках +1..+5 и флинч при получении урона.
 * 6. CognitiveFatigueAndArousal   — динамика адреналина и утомления в затяжных боях (20-40+ секунд).
 * 7. MouseSensorEmulator          — статическое трение коврика, джиттер USB-поллинга и перенос остатка GCD.
 * 8. ShardWindowSelfAuditor       — онлайн-аудитор 32-тикового тензора из 6 признаков с авто-дренажем VL.
 */
public class KoprotRotation {

    // =========================================================================
    // 1. КОНФИГУРАЦИЯ ФИЗИОЛОГИЧЕСКОГО ПРОФИЛЯ
    // =========================================================================

    public enum GripProfile {
        /** Сбалансированный гибридный хват (Claw/Palm) — оптимален для длительных дуэлей */
        HYBRID_BALANCED(1.00, 1.00, 0.032, 3, 4),
        /** Агрессивный когтевой хват (Claw) — быстрее кисть, чуть выше тремор при клике */
        CLAW_AGGRESSIVE(1.14, 1.18, 0.038, 3, 4),
        /** Расслабленный ладонный хват (Palm) — мягче доводка, больше инерция предплечья */
        PALM_RELAXED(0.86, 0.82, 0.024, 3, 5);

        final double forearmGain;
        final double wristGain;
        final double wristArcCurvature;
        final int minReactionTicks;
        final int maxReactionTicks;

        GripProfile(double forearmGain, double wristGain, double wristArcCurvature,
                    int minReactionTicks, int maxReactionTicks) {
            this.forearmGain = forearmGain;
            this.wristGain = wristGain;
            this.wristArcCurvature = wristArcCurvature;
            this.minReactionTicks = minReactionTicks;
            this.maxReactionTicks = maxReactionTicks;
        }
    }

    public static final class BiomechanicalConfig {
        public GripProfile gripProfile = GripProfile.HYBRID_BALANCED;
        public double baseReferenceErrorDeg = 44.0;
        public double maxYawSpeedDegPerTick = 27.5;
        public double maxPitchSpeedDegPerTick = 19.0;
        public double signalNoiseCoefficient = 0.042;
        public double clickImpulseYawDeg = 0.24;
        public double clickImpulsePitchDeg = 0.31;
        public double staticFrictionGcdRatio = 0.32;
        public double auditRiskDrainThreshold = 0.62;
        public int minDrainIntervalHits = 6;
        public int maxDrainIntervalHits = 10;
    }

    // =========================================================================
    // 2. СОСТОЯНИЕ И ПОДСИСТЕМЫ ROTATION ENGINE
    // =========================================================================

    private final Random random;
    private final BiomechanicalConfig config;

    private final VisuomotorPerceptionBuffer perceptionBuffer;
    private final AnatomicalHitboxScanner hitboxScanner;
    private final DualActuatorMotorModel motorModel;
    private final NeuromuscularTremorSynthesizer tremorSynthesizer;
    private final ClickKinematicsAndRecoil clickKinematics;
    private final CognitiveFatigueAndArousal cognitiveState;
    private final MouseSensorEmulator sensorEmulator;
    private final ShardWindowSelfAuditor selfAuditor;

    // Непрерывные углы камеры (Shard 2.1 читает ненормализованный yaw без wrap в [-180, 180))
    private float currentYaw;
    private float currentPitch;
    private boolean initialized = false;

    // Предыдущие дельты для вычисления углового ускорения (accel_yaw, accel_pitch)
    private double lastAppliedDeltaYaw = 0.0;
    private double lastAppliedDeltaPitch = 0.0;

    // Счётчики атак и режима дренажа VL-буфера
    private int ticksSinceAttack = 255;
    private int totalHitsInEngagement = 0;
    private int nextPlannedDrainHit = 7;
    private int bufferDrainTicksRemaining = 0;
    private boolean attackPerformedThisTick = false;

    public KoprotRotation() {
        this(new BiomechanicalConfig(), System.nanoTime() ^ 0x5DEECE66DL);
    }

    public KoprotRotation(BiomechanicalConfig config) {
        this(config, System.nanoTime() ^ 0x5DEECE66DL);
    }

    public KoprotRotation(BiomechanicalConfig config, long seed) {
        this.config = config != null ? config : new BiomechanicalConfig();
        this.random = new Random(seed);

        this.perceptionBuffer = new VisuomotorPerceptionBuffer(this.random, this.config);
        this.hitboxScanner = new AnatomicalHitboxScanner(this.random);
        this.motorModel = new DualActuatorMotorModel(this.random, this.config);
        this.tremorSynthesizer = new NeuromuscularTremorSynthesizer(this.random);
        this.clickKinematics = new ClickKinematicsAndRecoil(this.random, this.config);
        this.cognitiveState = new CognitiveFatigueAndArousal(this.random);
        this.sensorEmulator = new MouseSensorEmulator(this.random, this.config);
        this.selfAuditor = new ShardWindowSelfAuditor();
    }

    /**
     * Полный сброс состояния при включении/выключении модуля или смене мира.
     */
    public void reset() {
        this.initialized = false;
        this.lastAppliedDeltaYaw = 0.0;
        this.lastAppliedDeltaPitch = 0.0;
        this.ticksSinceAttack = 255;
        this.totalHitsInEngagement = 0;
        this.nextPlannedDrainHit = this.config.minDrainIntervalHits
                + this.random.nextInt(Math.max(1, this.config.maxDrainIntervalHits - this.config.minDrainIntervalHits + 1));
        this.bufferDrainTicksRemaining = 0;
        this.attackPerformedThisTick = false;

        this.perceptionBuffer.reset();
        this.hitboxScanner.reset();
        this.motorModel.reset();
        this.tremorSynthesizer.reset();
        this.clickKinematics.reset();
        this.cognitiveState.reset();
        this.sensorEmulator.reset();
        this.selfAuditor.reset();
    }

    /**
     * Главный тиковый шаг расчёта биомеханической ротации.
     * Вызывать один раз за клиентский тик (20 TPS) до формирования пакета PlayerMove / Interact.
     */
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
        }

        // Обновляем когнитивное состояние (усталость/адреналин) и кинематику клика
        boolean hasValidTarget = target != null && target.isAlive();
        this.cognitiveState.tick(hasValidTarget, this.ticksSinceAttack);
        this.clickKinematics.tick(player, this.ticksSinceAttack);

        // Если цели нет — плавное инерционное затухание скорости кисти с остаточным тремором
        if (!hasValidTarget) {
            handleIdleDeceleration();
            recordTickToAuditor(false);
            this.attackPerformedThisTick = false;
            return;
        }

        // 1. Записываем состояние цели в буфер зрительно-моторной задержки
        this.perceptionBuffer.observeTarget(target, this.cognitiveState);

        // 2. Получаем воспринимаемую позицию цели с учётом латентности (140-240 мс) и инерции стрейфа
        Vec3 perceivedOrigin = this.perceptionBuffer.getPerceivedTargetOrigin(target);
        AABB perceivedBox = this.perceptionBuffer.getPerceivedBoundingBox(target, perceivedOrigin);

        // 3. Выбираем анатомическую точку фиксации взгляда (фовеальный замок + саккады)
        boolean drainActive = isBufferDrainActive();
        Vec3 aimPoint = this.hitboxScanner.computeAnatomicalAimPoint(
                player,
                target,
                perceivedBox,
                this.ticksSinceAttack,
                drainActive,
                this.cognitiveState
        );

        // 4. Вычисляем целевые углы и кратчайшую угловую ошибку относительно непрерывного currentYaw
        Vec3 eyePos = player.getEyePosition();
        Vec3 deltaVec = aimPoint.subtract(eyePos);

        double horizDist = Math.hypot(deltaVec.x, deltaVec.z);
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(deltaVec.z, deltaVec.x)) - 90.0);
        float desiredPitch = (float) (-Math.toDegrees(Math.atan2(deltaVec.y, horizDist)));
        desiredPitch = Mth.clamp(desiredPitch, -89.4F, 89.4F);

        double errorYaw = Mth.wrapDegrees(desiredYaw - this.currentYaw);
        double errorPitch = desiredPitch - this.currentPitch;

        // 5. Проверяем, готовится ли игрок нажать ЛКМ (предкликовое напряжение хвата)
        boolean imminentAttack = isAttackImminent(player, target, errorYaw, errorPitch);
        this.clickKinematics.setPreClickTension(imminentAttack);

        // 6. Генерируем двухполосный нейромышечный тремор (дрейф + 9 Гц физиологический тремор)
        double gripTension = this.clickKinematics.getCurrentGripTension();
        double fatigueFactor = this.cognitiveState.getFatigueLevel();
        this.tremorSynthesizer.step(gripTension, fatigueFactor);

        // 7. Интегрируем двухконтурную модель «Предплечье + Кисть» (Minimum-Jerk + дуга кисти)
        MotorStepOutput motorOut = this.motorModel.step(
                errorYaw,
                errorPitch,
                this.ticksSinceAttack,
                drainActive,
                gripTension,
                this.cognitiveState,
                this.tremorSynthesizer
        );

        // 8. Накладываем кинематические импульсы клика, follow-through и флинча от получения урона
        double rawDeltaYaw = motorOut.deltaYaw + this.clickKinematics.consumeImpulseYaw();
        double rawDeltaPitch = motorOut.deltaPitch + this.clickKinematics.consumeImpulsePitch();

        // 9. Прогоняем через эмулятор сенсора мыши (статика коврика, USB-джиттер, GCD-квантование)
        QuantizedMouseDelta quantized = this.sensorEmulator.quantize(
                rawDeltaYaw,
                rawDeltaPitch,
                Math.hypot(errorYaw, errorPitch)
        );

        this.currentYaw += (float) quantized.deltaYaw;
        this.currentPitch = Mth.clamp(this.currentPitch + (float) quantized.deltaPitch, -89.8F, 89.8F);

        this.lastAppliedDeltaYaw = quantized.deltaYaw;
        this.lastAppliedDeltaPitch = quantized.deltaPitch;

        // 10. Фиксируем тик в онлайн-аудиторе 32-тикового окна Shard 2.1
        recordTickToAuditor(this.attackPerformedThisTick);
        this.attackPerformedThisTick = false;

        // 11. Если самоаудит видит рост статистического риска — активируем дренаж VL-буфера
        if (this.selfAuditor.getRollingSuspicionRisk() > this.config.auditRiskDrainThreshold
                && this.bufferDrainTicksRemaining == 0) {
            this.bufferDrainTicksRemaining = 6 + this.random.nextInt(5);
        }
    }

    /**
     * Вызывать сразу после успешной отправки пакета атаки (attack_this_tick = 1).
     * Запускает импульс нажатия ЛКМ, фазу follow-through (тики +1..+5) и счётчик дренажа буфера.
     */
    public void notifyAttackPerformed() {
        this.ticksSinceAttack = 0;
        this.attackPerformedThisTick = true;
        this.totalHitsInEngagement++;

        this.clickKinematics.onMouseClickDown(this.motorModel.getCombinedYawVelocity());
        this.hitboxScanner.onHitLanded();
        this.cognitiveState.onSuccessfulHit();

        // Разметка ударного тика t = 0 в 32-тиковом окне самоаудитора
        this.selfAuditor.markAttackOnLastTick();

        if (this.totalHitsInEngagement >= this.nextPlannedDrainHit) {
            this.bufferDrainTicksRemaining = 5 + this.random.nextInt(5); // 5-9 тиков естественного ослабления
            int step = this.config.minDrainIntervalHits
                    + this.random.nextInt(Math.max(1, this.config.maxDrainIntervalHits - this.config.minDrainIntervalHits + 1));
            this.nextPlannedDrainHit = this.totalHitsInEngagement + step;
        }
    }

    /**
     * Вызывать при промахе (свинг без попадания). Промахи в PvP критически важны,
     * так как Shard 2.1 видит attack_this_tick = 1 даже при промахе.
     */
    public void notifyAttackSwingMiss() {
        this.ticksSinceAttack = 0;
        this.attackPerformedThisTick = true;
        this.clickKinematics.onMouseClickDown(this.motorModel.getCombinedYawVelocity() * 1.15);
        this.hitboxScanner.onSwingMissed();
        this.selfAuditor.markAttackOnLastTick();
    }

    /**
     * Возвращает true, если в текущем тике рекомендуется задержать клик на 1-2 тика
     * для разрушения метрономной периодичности ударов (важно против Dual-Model Cross-Check).
     */
    public boolean shouldJitterAttackTick() {
        if (this.cognitiveState.isInMicroAttentionLapse()) {
            return true;
        }
        if (isBufferDrainActive() && this.random.nextFloat() < 0.38F) {
            return true;
        }
        return this.selfAuditor.getRollingSuspicionRisk() > 0.55 && this.random.nextFloat() < 0.30F;
    }

    /**
     * Проверяет, пересекает ли текущий луч камеры хитбокс цели в пределах дистанции reach.
     * Позволяет KillAura бить только тогда, когда биомеханическая доводка реально навелась на цель,
     * исключая нелегитные удары «мимо хитбокса».
     */
    public boolean isCrosshairOnTarget(Entity target, double reach) {
        LocalPlayer player = MinecraftAccess.MINECRAFT.player;
        if (player == null || target == null || !target.isAlive()) {
            return false;
        }
        Vec3 eyePos = player.getEyePosition();
        Vec3 lookDir = getLookVector(this.currentYaw, this.currentPitch);
        Vec3 endPos = eyePos.add(lookDir.scale(reach));

        // Небольшой запас 0.04 блока учитывает сетевую интерполяцию хитбокса на сервере
        AABB targetBox = target.getBoundingBox().inflate(0.04);
        if (targetBox.contains(eyePos)) {
            return true;
        }
        Optional<Vec3> hit = targetBox.clip(eyePos, endPos);
        return hit.isPresent();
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

    private void handleIdleDeceleration() {
        this.tremorSynthesizer.step(0.15, this.cognitiveState.getFatigueLevel());
        MotorStepOutput idleOut = this.motorModel.stepIdle(this.tremorSynthesizer);
        QuantizedMouseDelta quantized = this.sensorEmulator.quantize(idleOut.deltaYaw, idleOut.deltaPitch, 0.0);

        this.currentYaw += (float) quantized.deltaYaw;
        this.currentPitch = Mth.clamp(this.currentPitch + (float) quantized.deltaPitch, -89.8F, 89.8F);
        this.lastAppliedDeltaYaw = quantized.deltaYaw;
        this.lastAppliedDeltaPitch = quantized.deltaPitch;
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
    // 3. БУФЕР ЗРИТЕЛЬНО-МОТОРНОЙ ЗАДЕРЖКИ И ДЕТЕКТОР СТРЕЙФОВ
    // =========================================================================

    private static final class VisuomotorPerceptionBuffer {
        private static final int CAPACITY = 16;

        private final Random random;
        private final BiomechanicalConfig config;

        private final Vec3[] posRing = new Vec3[CAPACITY];
        private final Vec3[] velRing = new Vec3[CAPACITY];
        private final AABB[] boxRing = new AABB[CAPACITY];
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
            Arrays.fill(this.boxRing, null);
        }

        void observeTarget(Entity target, CognitiveFatigueAndArousal cognitive) {
            Vec3 currentPos = target.position();
            AABB currentBox = target.getBoundingBox();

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

                // Детект резкой смены направления горизонтального движения (A-D стрейф)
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

                // Детект прыжка цели (вертикальный импульс)
                if (prevVel.y <= 0.05 && instantVel.y > 0.28) {
                    this.activeReactionDelayTicks = Math.max(this.activeReactionDelayTicks, sampleReactionTicks(cognitive));
                }
            }

            this.posRing[this.cursor] = currentPos;
            this.velRing[this.cursor] = instantVel;
            this.boxRing[this.cursor] = currentBox;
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

            // Предиктивная эфферентная копия: мозг экстраполирует движение по устаревшей скорости,
            // что создаёт естественный «пролёт» прицела на 3-4 тика при резком стрейфе врага
            double forwardPredictionGain = (this.ticksSinceStrafeReversal <= effectiveDelay) ? 0.72 : 0.48;
            Vec3 perceived = delayedPos.add(delayedVel.scale(effectiveDelay * forwardPredictionGain));

            if (this.ticksSinceStrafeReversal <= effectiveDelay && this.preReversalVelocity.lengthSqr() > 1.0E-4) {
                double inertiaWeight = 1.0 - ((double) this.ticksSinceStrafeReversal / (effectiveDelay + 1));
                perceived = perceived.add(this.preReversalVelocity.scale(inertiaWeight * 0.45));
            }

            return perceived;
        }

        AABB getPerceivedBoundingBox(Entity target, Vec3 perceivedOrigin) {
            Vec3 actualOrigin = target.position();
            Vec3 shift = perceivedOrigin.subtract(actualOrigin);
            return target.getBoundingBox().move(shift);
        }

        boolean wasRecentStrafeReversal() {
            return this.ticksSinceStrafeReversal <= 4;
        }

        private int sampleReactionTicks(CognitiveFatigueAndArousal cognitive) {
            int minT = this.config.gripProfile.minReactionTicks;
            int maxT = this.config.gripProfile.maxReactionTicks;
            int base = minT + this.random.nextInt(Math.max(1, maxT - minT + 1));
            if (cognitive.getFatigueLevel() > 0.65 && this.random.nextFloat() < 0.35F) {
                base += 1;
            }
            return Mth.clamp(base, 2, 6);
        }
    }

    // =========================================================================
    // 4. АНАТОМИЧЕСКИЙ СКАНЕР ХИТБОКСА (ФОВЕАЛЬНАЯ ФИКСАЦИЯ И САККАДЫ)
    // =========================================================================

    private static final class AnatomicalHitboxScanner {
        // 7 анатомических зон (normX, normY, normZ) в координатах хитбокса
        private static final double[][] ANATOMICAL_ZONES = {
                {0.00, 0.76, 0.00}, // 0: Верхняя грудина (основная точка)
                {-0.22, 0.78, 0.14}, // 1: Левая ключица
                {0.22, 0.78, -0.14}, // 2: Правая ключица
                {0.00, 0.86, 0.00}, // 3: Шея / подбородок
                {0.00, 0.63, 0.00}, // 4: Солнечное сплетение
                {-0.26, 0.71, -0.12}, // 5: Левое плечо
                {0.26, 0.71, 0.12}  // 6: Правое плечо
        };

        private final Random random;

        private int activeZoneIndex = 0;
        private int fixationTicksRemaining = 0;

        // Медленный фовеальный дрейф внутри выбранной зоны (процесс Орнштейна-Уленбека)
        private double fovealDriftX = 0.0;
        private double fovealDriftY = 0.0;
        private double fovealDriftZ = 0.0;

        // Плавная интерполяция при саккадическом перебросе взгляда между зонами
        private double currentNormX = 0.0;
        private double currentNormY = 0.76;
        private double currentNormZ = 0.0;

        AnatomicalHitboxScanner(Random random) {
            this.random = random;
        }

        void reset() {
            this.activeZoneIndex = 0;
            this.fixationTicksRemaining = 0;
            this.fovealDriftX = 0.0;
            this.fovealDriftY = 0.0;
            this.fovealDriftZ = 0.0;
            this.currentNormX = 0.0;
            this.currentNormY = 0.76;
            this.currentNormZ = 0.0;
        }

        Vec3 computeAnatomicalAimPoint(LocalPlayer player, Entity target, AABB perceivedBox,
                                       int ticksSinceAttack, boolean drainActive,
                                       CognitiveFatigueAndArousal cognitive) {
            if (this.fixationTicksRemaining <= 0) {
                selectNextAnatomicalZone(player, target, drainActive);
                this.fixationTicksRemaining = 7 + this.random.nextInt(10); // 350-800 мс фиксации взгляда
            } else {
                this.fixationTicksRemaining--;
            }

            double[] zone = ANATOMICAL_ZONES[this.activeZoneIndex];
            double targetNormX = zone[0];
            double targetNormY = zone[1];
            double targetNormZ = zone[2];

            // Коррекция высоты прицеливания по разнице высот (high-ground / low-ground)
            double eyeDiffY = player.getEyePosition().y - (perceivedBox.minY + (perceivedBox.maxY - perceivedBox.minY) * 0.75);
            if (eyeDiffY > 0.65) {
                targetNormY = Math.min(0.89, targetNormY + 0.07);
            } else if (eyeDiffY < -0.65) {
                targetNormY = Math.max(0.52, targetNormY - 0.11);
            }

            // В режиме дренажа VL-буфера смещаем якорь ближе к боковой границе хитбокса
            if (drainActive) {
                targetNormX *= 1.48;
                targetNormZ *= 1.48;
            }

            // Саккадическая скорость перехода к новому якорю
            double saccadeAlpha = (ticksSinceAttack <= 2) ? 0.14 : 0.34;
            this.currentNormX += (targetNormX - this.currentNormX) * saccadeAlpha;
            this.currentNormY += (targetNormY - this.currentNormY) * saccadeAlpha;
            this.currentNormZ += (targetNormZ - this.currentNormZ) * saccadeAlpha;

            // Микродрейф фовеального пятна (Ornstein-Uhlenbeck)
            double driftSigma = 0.028 * (1.0 + 0.45 * cognitive.getFatigueLevel());
            this.fovealDriftX = stepOU(this.fovealDriftX, 0.15, driftSigma);
            this.fovealDriftY = stepOU(this.fovealDriftY, 0.13, driftSigma * 0.85);
            this.fovealDriftZ = stepOU(this.fovealDriftZ, 0.15, driftSigma);

            double widthX = perceivedBox.maxX - perceivedBox.minX;
            double heightY = perceivedBox.maxY - perceivedBox.minY;
            double widthZ = perceivedBox.maxZ - perceivedBox.minZ;

            double centerX = (perceivedBox.minX + perceivedBox.maxX) * 0.5;
            double centerZ = (perceivedBox.minZ + perceivedBox.maxZ) * 0.5;

            double finalX = centerX + Mth.clamp(this.currentNormX + this.fovealDriftX, -0.44, 0.44) * widthX;
            double finalY = perceivedBox.minY + Mth.clamp(this.currentNormY + this.fovealDriftY, 0.35, 0.92) * heightY;
            double finalZ = centerZ + Mth.clamp(this.currentNormZ + this.fovealDriftZ, -0.44, 0.44) * widthZ;

            return new Vec3(finalX, finalY, finalZ);
        }

        void onHitLanded() {
            // После попадания взгляд часто перескакивает на соседнюю точку тела
            if (this.random.nextFloat() < 0.45F) {
                this.fixationTicksRemaining = 0;
            }
        }

        void onSwingMissed() {
            // После промаха игрок корректирует точку прицеливания ближе к центру груди
            this.activeZoneIndex = 0;
            this.fixationTicksRemaining = 5 + this.random.nextInt(5);
        }

        private void selectNextAnatomicalZone(LocalPlayer player, Entity target, boolean drainActive) {
            if (drainActive) {
                // В окне дренажа чаще выбираем периферийные зоны (ключицы/плечи)
                int[] edgeZones = {1, 2, 5, 6};
                this.activeZoneIndex = edgeZones[this.random.nextInt(edgeZones.length)];
                return;
            }

            double roll = this.random.nextDouble();
            if (roll < 0.36) {
                this.activeZoneIndex = 0; // Грудина
            } else if (roll < 0.52) {
                this.activeZoneIndex = 1; // Левая ключица
            } else if (roll < 0.68) {
                this.activeZoneIndex = 2; // Правая ключица
            } else if (roll < 0.80) {
                this.activeZoneIndex = 3; // Шея/подбородок
            } else if (roll < 0.90) {
                this.activeZoneIndex = 4; // Солнечное сплетение
            } else {
                this.activeZoneIndex = this.random.nextBoolean() ? 5 : 6; // Плечи
            }
        }

        private double stepOU(double val, double theta, double sigma) {
            double decay = Math.exp(-theta);
            double diff = sigma * Math.sqrt((1.0 - decay * decay) / (2.0 * theta));
            return val * decay + diff * this.random.nextGaussian();
        }
    }

 // =========================================================================
    // 5. ДВУХКОНТУРНАЯ МОДЕЛЬ «ПРЕДПЛЕЧЬЕ + КИСТЬ» (MINIMUM-JERK + ДУГА КИСТИ)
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

        // Контур 1: Предплечье / плечо (макро-движения, высокая инерция)
        private double forearmVelYaw = 0.0;
        private double forearmVelPitch = 0.0;

        // Контур 2: Кисть / пальцы (микродвижения, быстрый отклик)
        private double wristVelYaw = 0.0;
        private double wristVelPitch = 0.0;

        // Плавная модуляция жёсткости (предотвращает ступенчатые скачки accel_yaw)
        private double smoothedStiffnessScale = 1.0;

        DualActuatorMotorModel(Random random, BiomechanicalConfig config) {
            this.random = random;
            this.config = config;
        }

        void reset() {
            this.forearmVelYaw = 0.0;
            this.forearmVelPitch = 0.0;
            this.wristVelYaw = 0.0;
            this.wristVelPitch = 0.0;
            this.smoothedStiffnessScale = 1.0;
        }

        MotorStepOutput step(double errorYaw, double errorPitch, int ticksSinceAttack,
                             boolean drainActive, double gripTension,
                             CognitiveFatigueAndArousal cognitive,
                             NeuromuscularTremorSynthesizer tremor) {
            double totalError = Math.hypot(errorYaw, errorPitch);

            // Разделение ошибки между предплечьем (доминирует при > 16°) и кистью (доминирует при < 14°)
            double forearmShare = Mth.clamp((totalError - 6.0) / 28.0, 0.18, 0.85);
            double wristShare = 1.0 - forearmShare;

            // Колоколообразная огибающая скорости Minimum-Jerk: sin(pi * normError)
            double normError = Mth.clamp(totalError / this.config.baseReferenceErrorDeg, 0.07, 0.93);
            double minimumJerkBell = Math.sin(Math.PI * normError);

            // Целевой коэффициент жёсткости с учётом фазы после удара (follow-through) и дренажа VL
            double targetStiffness = 1.0;
            if (ticksSinceAttack >= 1 && ticksSinceAttack <= 4) {
                // Плавное ослабление возврата после удара (инерционный пронос кисти)
                targetStiffness *= (0.42 + 0.12 * ticksSinceAttack);
            }
            if (drainActive) {
                targetStiffness *= 0.64;
            }
            targetStiffness *= (1.0 - 0.18 * cognitive.getFatigueLevel());
            targetStiffness *= (1.0 + 0.10 * gripTension);

            // Экспоненциальное сглаживание самой жёсткости, чтобы 2-я производная accel_yaw была гладкой
            this.smoothedStiffnessScale += (targetStiffness - this.smoothedStiffnessScale) * 0.42;

            // Параметры контура предплечья
            double omegaForearmYaw = (0.24 + 0.34 * minimumJerkBell)
                    * this.config.gripProfile.forearmGain * this.smoothedStiffnessScale;
            double omegaForearmPitch = (0.20 + 0.28 * minimumJerkBell)
                    * this.config.gripProfile.forearmGain * this.smoothedStiffnessScale;
            double zetaForearm = 0.96;

            // Параметры контура кисти
            double omegaWristYaw = (0.42 + 0.38 * minimumJerkBell)
                    * this.config.gripProfile.wristGain * this.smoothedStiffnessScale;
            double omegaWristPitch = (0.36 + 0.32 * minimumJerkBell)
                    * this.config.gripProfile.wristGain * this.smoothedStiffnessScale;
            double zetaWrist = 0.91; // Лёгкий естественный перелёт кисти при быстрой доводке

            // Ускорения контура предплечья
            double errForearmYaw = errorYaw * forearmShare;
            double errForearmPitch = errorPitch * forearmShare;
            double accForearmYaw = (omegaForearmYaw * omegaForearmYaw * errForearmYaw)
                    - (2.0 * zetaForearm * omegaForearmYaw * this.forearmVelYaw);
            double accForearmPitch = (omegaForearmPitch * omegaForearmPitch * errForearmPitch)
                    - (2.0 * zetaForearm * omegaForearmPitch * this.forearmVelPitch);

            // Ускорения контура кисти
            double errWristYaw = errorYaw * wristShare;
            double errWristPitch = errorPitch * wristShare;
            double accWristYaw = (omegaWristYaw * omegaWristYaw * errWristYaw)
                    - (2.0 * zetaWrist * omegaWristYaw * this.wristVelYaw);
            double accWristPitch = (omegaWristPitch * omegaWristPitch * errWristPitch)
                    - (2.0 * zetaWrist * omegaWristPitch * this.wristVelPitch);

            // Сигнал-зависимый моторный шум (Закон Харриса-Волперта: дисперсия ~ величине усилия)
            double effortYaw = Math.abs(accForearmYaw + accWristYaw);
            double effortPitch = Math.abs(accForearmPitch + accWristPitch);
            double motorNoiseYaw = this.random.nextGaussian()
                    * (this.config.signalNoiseCoefficient * effortYaw + 0.015);
            double motorNoisePitch = this.random.nextGaussian()
                    * (this.config.signalNoiseCoefficient * effortPitch + 0.012);

            this.forearmVelYaw += accForearmYaw;
            this.forearmVelPitch += accForearmPitch;
            this.wristVelYaw += accWristYaw + motorNoiseYaw;
            this.wristVelPitch += accWristPitch + motorNoisePitch;

            double combinedYaw = this.forearmVelYaw + this.wristVelYaw + tremor.getYawTremor();
            double combinedPitch = this.forearmVelPitch + this.wristVelPitch + tremor.getPitchTremor();

            // Анатомическая дуга кисти: горизонтальный поворот yaw индуцирует лёгкий изгиб по pitch
            double wristArcPitch = -Math.abs(combinedYaw) * Math.signum(combinedYaw)
                    * this.config.gripProfile.wristArcCurvature * Math.sin(minimumJerkBell * Math.PI * 0.5);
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
    }
   // =========================================================================
    // 6. МНОГОПОЛОСНЫЙ НЕЙРОМЫШЕЧНЫЙ ТРЕМОР (ОРНШТЕЙН-УЛЕНБЕК + ГАРМОНИКА 9 ГЦ)
    // =========================================================================

    private static final class NeuromuscularTremorSynthesizer {
        private final Random random;

        // Полоса 1: медленный постуральный дрейф (1.5 - 3 Гц)
        private double slowDriftYaw = 0.0;
        private double slowDriftPitch = 0.0;

        // Полоса 2: быстрый физиологический тремор (8 - 11 Гц)
        private double fastTremorYaw = 0.0;
        private double fastTremorPitch = 0.0;

        // Фаза осциллятора альфа-ритма (8-12 Гц)
        private double tremorPhaseRad = 0.0;
        private double tremorFreqHz = 9.4;

        NeuromuscularTremorSynthesizer(Random random) {
            this.random = random;
        }

        void reset() {
            this.slowDriftYaw = 0.0;
            this.slowDriftPitch = 0.0;
            this.fastTremorYaw = 0.0;
            this.fastTremorPitch = 0.0;
            this.tremorPhaseRad = this.random.nextDouble() * Math.PI * 2.0;
            this.tremorFreqHz = 8.5 + this.random.nextDouble() * 2.5;
        }

        void step(double gripTension, double fatigueLevel) {
            // Дрейф частоты физиологического тремора в диапазоне 8.2 - 11.2 Гц
            this.tremorFreqHz = Mth.clamp(
                    this.tremorFreqHz + this.random.nextGaussian() * 0.18,
                    8.2,
                    11.2
            );
            // Шаг фазы за 1 тик (0.05 сек)
            this.tremorPhaseRad += 2.0 * Math.PI * this.tremorFreqHz * 0.05;
            if (this.tremorPhaseRad > Math.PI * 2.0) {
                this.tremorPhaseRad -= Math.PI * 2.0;
            }

            double amplitudeScale = 0.75 + 0.55 * gripTension + 0.40 * fatigueLevel;

            this.slowDriftYaw = stepOU(this.slowDriftYaw, 0.24, 0.09 * amplitudeScale);
            this.slowDriftPitch = stepOU(this.slowDriftPitch, 0.26, 0.08 * amplitudeScale);

            double sharedBurst = this.random.nextGaussian();
            this.fastTremorYaw = stepOU(this.fastTremorYaw, 0.78, 0.14 * amplitudeScale)
                    + Math.sin(this.tremorPhaseRad) * 0.035 * amplitudeScale;
            // Кросс-корреляция между yaw и pitch (~22%) за счёт общего мышечного пучка предплечья
            this.fastTremorPitch = stepOU(this.fastTremorPitch, 0.80, 0.11 * amplitudeScale)
                    + Math.cos(this.tremorPhaseRad * 0.97) * 0.028 * amplitudeScale
                    + sharedBurst * 0.022 * amplitudeScale;
        }

        double getYawTremor() {
            return this.slowDriftYaw + this.fastTremorYaw;
        }

        double getPitchTremor() {
            return this.slowDriftPitch + this.fastTremorPitch;
        }

        private double stepOU(double current, double theta, double sigma) {
            double decay = Math.exp(-theta);
            double diffusion = sigma * Math.sqrt((1.0 - decay * decay) / (2.0 * theta));
            return current * decay + diffusion * this.random.nextGaussian();
        }
    }

    // =========================================================================
    // 7. КИНЕМАТИКА КЛИКА, НАПРЯЖЕНИЕ ХВАТА И ФЛИНЧ ОТ УРОНА
    // =========================================================================

    private static final class ClickKinematicsAndRecoil {
        private final Random random;
        private final BiomechanicalConfig config;

        private double gripTension = 0.25;
        private boolean preClickTension = false;

        private double pendingImpulseYaw = 0.0;
        private double pendingImpulsePitch = 0.0;

        // Вторичная волна возврата кисти после клика (тики +1..+3)
        private double recoilReturnYaw = 0.0;
        private double recoilReturnPitch = 0.0;

        private int lastObservedHurtTime = 0;

        ClickKinematicsAndRecoil(Random random, BiomechanicalConfig config) {
            this.random = random;
            this.config = config;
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
                targetTension = 0.95; // Пик сжатия мыши в момент удара
            } else if (ticksSinceAttack <= 6) {
                targetTension = 0.45; // Постепенное расслабление пальца после отпускания ЛКМ
            }
            this.gripTension += (targetTension - this.gripTension) * 0.35;

            // Реакция вздрагивания при получении урона от противника (hurtTime spike)
            int currentHurtTime = player.hurtTime;
            if (currentHurtTime > this.lastObservedHurtTime && currentHurtTime >= 8) {
                double flinchYaw = this.random.nextGaussian() * 0.55;
                double flinchPitch = -0.35 - Math.abs(this.random.nextGaussian()) * 0.45;
                this.pendingImpulseYaw += flinchYaw;
                this.pendingImpulsePitch += flinchPitch;
                this.recoilReturnYaw -= flinchYaw * 0.45;
                this.recoilReturnPitch -= flinchPitch * 0.45;
            }
            this.lastObservedHurtTime = currentHurtTime;

            // Плавный возврат после микро-отдачи от нажатия ЛКМ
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
            // Нажатие ЛКМ указательным пальцем слегка толкает корпус мыши вправо и вниз
            double yawKick = (this.config.clickImpulseYawDeg * (0.6 + 0.8 * this.random.nextDouble()))
                    + Math.signum(currentYawVelocity) * 0.14;
            double pitchKick = this.config.clickImpulsePitchDeg * (0.5 + 0.9 * this.random.nextDouble());

            this.pendingImpulseYaw += yawKick;
            this.pendingImpulsePitch += pitchKick;

            // Через 1-2 тика кисть частично компенсирует сдвиг от клика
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
    // 8. КОГНИТИВНОЕ СОСТОЯНИЕ: АДРЕНАЛИН И УТОМЛЕНИЕ В ДЛИТЕЛЬНОМ БОЮ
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
                // После 15 секунд (300 тиков) непрерывного боя начинает медленно накапливаться утомление
                if (this.continuousCombatTicks > 300) {
                    this.fatigueLevel = Math.min(1.0, this.fatigueLevel + 0.00085);
                }
                // Периодическая 1-2 тиковая микропауза внимания в затяжных дуэлях
                if (this.continuousCombatTicks > 240 && this.microAttentionLapseTicks == 0
                        && ticksSinceAttack >= 6 && this.random.nextFloat() < 0.006F) {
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
    // 9. ЭМУЛЯТОР СЕНСОРА МЫШИ (СТАТИЧЕСКОЕ ТРЕНИЕ, USB-ДЖИТТЕР, GCD)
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

        // Буфер задержки части импульса между соседними USB-опросами на границе 50 мс тика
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

            // Джиттер границы тика (1-3% смещения переносится на следующий тик из-за асинхронности USB 1000Hz и 20 TPS)
            double boundaryLeak = 0.015 + this.random.nextDouble() * 0.025;
            double effectiveYaw = rawDeltaYaw * (1.0 - boundaryLeak) + this.usbBoundaryCarryYaw;
            double effectivePitch = rawDeltaPitch * (1.0 - boundaryLeak) + this.usbBoundaryCarryPitch;
            this.usbBoundaryCarryYaw = rawDeltaYaw * boundaryLeak;
            this.usbBoundaryCarryPitch = rawDeltaPitch * boundaryLeak;

            // Статическое трение мыши (stiction): микросдвиги меньше порога страгивания
            // накапливаются в остатке, а не дёргают камеру на 1 пиксель каждый тик
            double staticThreshold = gcd * this.config.staticFrictionGcdRatio;
            if (angularErrorDeg < 2.5 && Math.abs(effectiveYaw) < staticThreshold) {
                this.remainderYaw += effectiveYaw;
                effectiveYaw = 0.0;
            }
            if (angularErrorDeg < 2.5 && Math.abs(effectivePitch) < staticThreshold) {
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
    // 10. ОНЛАЙН-АУДИТОР 32-ТИКОВОГО ОКНА SHARD 2.1 (6 ПРИЗНАКОВ)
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

        /**
         * Оценивает инварианты, на которые реагирует Shard 2.1:
         * - сохранение инерции (follow-through) в тики +1..+4 после атаки
         * - наличие естественной вертикальной активности pitch при крупных поворотах yaw
         * - отсутствие мгновенных (0-тиковых) разворотов знака при стрейфах цели
         * - вариативность ускорений accel_yaw / accel_pitch
         */
        private void evaluateWindowInvariants() {
            double risk = 0.0;

            int attackCount = 0;
            double preHitSpeedSum = 0.0;
            double postHitSpeedSum = 0.0;
            int postHitSamples = 0;

            double yawAbsSum = 0.0;
            double pitchAbsSum = 0.0;
            int instantReversalsOnStrafe = 0;

            for (int i = 0; i < WINDOW_SIZE; i++) {
                int idx = (this.writeIdx + i) % WINDOW_SIZE;
                double dy = Math.abs(this.deltaYawWin[idx]);
                double dp = Math.abs(this.deltaPitchWin[idx]);
                yawAbsSum += dy;
                pitchAbsSum += dp;

                if (this.attackWin[idx]) {
                    attackCount++;
                    // Оцениваем скорость за 2 тика до удара
                    for (int k = 1; k <= 2 && (i - k) >= 0; k++) {
                        int preIdx = (this.writeIdx + i - k) % WINDOW_SIZE;
                        preHitSpeedSum += Math.abs(this.deltaYawWin[preIdx]);
                    }
                    // Оцениваем follow-through за 3 тика после удара
                    for (int k = 1; k <= 3 && (i + k) < WINDOW_SIZE; k++) {
                        int postIdx = (this.writeIdx + i + k) % WINDOW_SIZE;
                        postHitSpeedSum += Math.abs(this.deltaYawWin[postIdx]);
                        postHitSamples++;
                    }
                }

                if (i > 0 && this.strafeReversalWin[idx]) {
                    int prevIdx = (this.writeIdx + i - 1) % WINDOW_SIZE;
                    if (this.deltaYawWin[idx] * this.deltaYawWin[prevIdx] < -1.5) {
                        instantReversalsOnStrafe++;
                    }
                }
            }

            // 1. Проверка обрыва скорости после удара (характерно для аим-ботов)
            if (attackCount > 0 && preHitSpeedSum > 2.0 && postHitSamples > 0) {
                double retentionRatio = (postHitSpeedSum / postHitSamples) / (preHitSpeedSum / (attackCount * 2.0));
                if (retentionRatio < 0.28) {
                    risk += 0.34;
                }
            }

            // 2. Проверка «плоского» pitch при активном повороте yaw
            if (yawAbsSum > 24.0 && (pitchAbsSum / yawAbsSum) < 0.04) {
                risk += 0.28;
            }

            // 3. Проверка сверхчеловеческой реакции на стрейф
            if (instantReversalsOnStrafe >= 2) {
                risk += 0.30;
            }

            // 4. Плотность ударов в 1.6-секундном окне
            if (attackCount >= 4) {
                risk += 0.22;
            }

            double clampedRisk = Mth.clamp(risk, 0.0, 1.0);
            this.rollingSuspicionRisk = this.rollingSuspicionRisk * 0.72 + clampedRisk * 0.28;
        }
    }
}
