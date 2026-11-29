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
 * koprot (v2.2 Curved Multipoint & Spherical Trigonometric Biomechanical Engine)
 *
 * Комплексная биомеханическая модель управления камерой для обхода трансформерных
 * античитов семейства Shard 2.1 (32-tick window + Dual-Model Cross-Check).
 *
 * Архитектурные контуры:
 * 1. VisuomotorPerceptionBuffer      — 16-тиковый буфер сенсорной задержки (140-240 мс) и детектор стрейфов.
 * 2. CurvedMultipointHitboxScanner   — человечный криволинейный мультипоинт на суперэллипсоиде тела
 *                                      с квадратичными кривыми Безье между точками и фовеальным дрейфом.
 * 3. DualActuatorMotorModel          — связанная динамика «Предплечье + Кисть» с фазово-модулированной
 *                                      асимметричной кривой скорости sin(pi*u + beta*sin(pi*u)),
 *                                      ортогональной C/S-кривизной траектории, сферической компенсацией
 *                                      cos(pitch) и сигнал-зависимым шумом Харриса-Волперта.
 * 4. NeuromuscularTremorSynthesizer    — двухполосный процесс Орнштейна-Уленбека (дрейф + 9 Гц тремор).
 * 5. ClickKinematicsAndRecoil        — напряжение хвата перед кликом, импульс ЛКМ, follow-through
 *                                      на тиках +1..+5 и флинч при получении урона.
 * 6. CognitiveFatigueAndArousal      — динамика адреналина и утомления в затяжных боях (20-40+ секунд).
 * 7. MouseSensorEmulator             — статическое трение коврика, джиттер USB-поллинга и перенос GCD.
 * 8. ShardWindowSelfAuditor          — онлайн-аудитор 32-тикового тензора из 6 признаков с авто-дренажем VL.
 */
public class KoprotRotation {

    // =========================================================================
    // 1. КОНФИГУРАЦИЯ ФИЗИОЛОГИЧЕСКОГО ПРОФИЛЯ
    // =========================================================================

    public enum GripProfile {
        /** Сбалансированный гибридный хват (Claw/Palm) — оптимален для длительных дуэлей */
        HYBRID_BALANCED(1.00, 1.00, 0.032, 0.14, 3, 4),
        /** Агрессивный когтевой хват (Claw) — быстрее кисть, выраженная дуга флика */
        CLAW_AGGRESSIVE(1.14, 1.18, 0.038, 0.17, 3, 4),
        /** Расслабленный ладонный хват (Palm) — мягче доводка, плавная широкая дуга */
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
        public double maxYawSpeedDegPerTick = 27.5;
        public double maxPitchSpeedDegPerTick = 19.0;
        public double signalNoiseCoefficient = 0.042;
        public double clickImpulseYawDeg = 0.24;
        public double clickImpulsePitchDeg = 0.31;
        public double staticFrictionGcdRatio = 0.32;
        public double auditRiskDrainThreshold = 0.62;
        public int minDrainIntervalHits = 6;
        public int maxDrainIntervalHits = 10;
        /** Коэффициент асимметрии синусоидального профиля скорости (пик разгона в начале, длинный хвост) */
        public double velocitySkewBeta = 0.34;
        /** Максимальный радиус кривизны ортогональной дуги траектории */
        public double maxOrthogonalCurvature = 0.22;
        /** Интенсивность криволинейного переката мультипоинта по поверхности тела */
        public double multipointCurveArcFactor = 0.36;
    }

    // =========================================================================
    // 2. СОСТОЯНИЕ И ПОДСИСТЕМЫ ROTATION ENGINE
    // =========================================================================

    private final Random random;
    private final BiomechanicalConfig config;

    private final VisuomotorPerceptionBuffer perceptionBuffer;
    private final CurvedMultipointHitboxScanner multipointScanner;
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
        this.multipointScanner = new CurvedMultipointHitboxScanner(this.random, this.config);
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
        this.multipointScanner.reset();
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

        boolean hasValidTarget = target != null && target.isAlive();
        this.cognitiveState.tick(hasValidTarget, this.ticksSinceAttack);
        this.clickKinematics.tick(player, this.ticksSinceAttack);

        if (!hasValidTarget) {
            handleIdleDeceleration();
            recordTickToAuditor(false);
            this.attackPerformedThisTick = false;
            return;
        }

        // 1. Записываем состояние цели в 16-тиковый буфер зрительно-моторной задержки
        this.perceptionBuffer.observeTarget(target, this.cognitiveState);

        // 2. Получаем воспринимаемую позицию цели с учётом латентности (140-240 мс) и инерции стрейфа
        Vec3 perceivedOrigin = this.perceptionBuffer.getPerceivedTargetOrigin(target);
        AABB perceivedBox = this.perceptionBuffer.getPerceivedBoundingBox(target, perceivedOrigin);

        // 3. Вычисляем человечную криволинейную мультипоинт-точку на эллипсоиде тела (кривая Безье + фовеальный дрейф)
        boolean drainActive = isBufferDrainActive();
        Vec3 aimPoint = this.multipointScanner.computeCurvedMultipointAim(
                player,
                target,
                perceivedBox,
                this.currentYaw,
                this.currentPitch,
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

        // 7. Интегрируем двухконтурную тригонометрическую модель «Предплечье + Кисть»
        //    (асимметричный фазовый синус + C/S-кривизна траектории + cos(pitch) компенсация)
        MotorStepOutput motorOut = this.motorModel.step(
                errorYaw,
                errorPitch,
                this.currentPitch,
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
     */
    public void notifyAttackPerformed() {
        this.ticksSinceAttack = 0;
        this.attackPerformedThisTick = true;
        this.totalHitsInEngagement++;

        this.clickKinematics.onMouseClickDown(this.motorModel.getCombinedYawVelocity());
        this.multipointScanner.onHitLanded();
        this.motorModel.onImpulseEvent();
        this.cognitiveState.onSuccessfulHit();

        this.selfAuditor.markAttackOnLastTick();

        if (this.totalHitsInEngagement >= this.nextPlannedDrainHit) {
            this.bufferDrainTicksRemaining = 5 + this.random.nextInt(5);
            int step = this.config.minDrainIntervalHits
                    + this.random.nextInt(Math.max(1, this.config.maxDrainIntervalHits - this.config.minDrainIntervalHits + 1));
            this.nextPlannedDrainHit = this.totalHitsInEngagement + step;
        }
    }

    /**
     * Вызывать при промахе (свинг без попадания).
     */
    public void notifyAttackSwingMiss() {
        this.ticksSinceAttack = 0;
        this.attackPerformedThisTick = true;
        this.clickKinematics.onMouseClickDown(this.motorModel.getCombinedYawVelocity() * 1.15);
        this.multipointScanner.onSwingMissed();
        this.motorModel.onImpulseEvent();
        this.selfAuditor.markAttackOnLastTick();
    }

    /**
     * Возвращает true, если в текущем тике рекомендуется задержать клик на 1-2 тика
     * для разрушения метрономной периодичности ударов.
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
     */
    public boolean isCrosshairOnTarget(Entity target, double reach) {
        LocalPlayer player = MinecraftAccess.MINECRAFT.player;
        if (player == null || target == null || !target.isAlive()) {
            return false;
        }
        Vec3 eyePos = player.getEyePosition();
        Vec3 lookDir = getLookVector(this.currentYaw, this.currentPitch);
        Vec3 endPos = eyePos.add(lookDir.scale(reach));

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
    // 4. ЧЕЛОВЕЧНЫЙ КРИВОЛИНЕЙНЫЙ МУЛЬТИПОИНТ (СУПЕРЭЛЛИПСОИД + КРИВЫЕ БЕЗЬЕ)
    // =========================================================================

    /**
     * В отличие от обычного мультипоинта, который прыгает по углам прямоугольного AABB
     * и выдаёт себя резкими изломами траектории, данный модуль:
     * 1) Строит 13 анатомических узлов на гладкой эллипсоидальной оболочке торса/плеч
     *    в сферических координатах (азимут + элевация) с отступом от острых углов AABB;
     * 2) Оценивает каждый узел по угловой близости к текущему взгляду (принцип наименьшего
     *    усилия), глубине проникновения луча в хитбокс и биомеханическому весу зоны;
     * 3) Переводит прицел между старым и новым мультипоинтом не по прямой, а по
     *    3D квадратичной кривой Безье B(s) = (1-s)^2*P0 + 2(1-s)s*P_ctrl + s^2*P1,
     *    огибающей анатомическую поверхность корпуса.
     */
    private static final class CurvedMultipointHitboxScanner {

        // Узлы заданы в параметрических координатах эллипсоида:
        // (azimuthRad, elevationNorm [-1..1], radialScale [0..1], baseWeight)
        private static final double[][] ELLIPSOID_NODES = {
                {0.00, 0.22, 0.55, 1.35},  // 0: Центр верхней грудины (основной фовеальный якорь)
                {-0.52, 0.28, 0.72, 1.15}, // 1: Левая ключица
                {0.52, 0.28, 0.72, 1.15},  // 2: Правая ключица
                {0.00, 0.54, 0.48, 1.05},  // 3: Нижняя часть шеи / подбородок
                {0.00, -0.18, 0.58, 1.02}, // 4: Солнечное сплетение
                {-0.95, 0.14, 0.82, 0.96}, // 5: Левый дельтоид (передне-боковое плечо)
                {0.95, 0.14, 0.82, 0.96},  // 6: Правый дельтоид (передне-боковое плечо)
                {-0.62, -0.24, 0.76, 0.92},// 7: Левые верхние рёбра
                {0.62, -0.24, 0.76, 0.92}, // 8: Правые верхние рёбра
                {-1.38, 0.08, 0.88, 0.85}, // 9: Левый фланг (для боковых стрейфов и дренажа VL)
                {1.38, 0.08, 0.88, 0.85},  // 10: Правый фланг (для боковых стрейфов и дренажа VL)
                {0.00, -0.52, 0.62, 0.80}, // 11: Центр корпуса (при игре с возвышенности / прыжках)
                {0.00, 0.72, 0.42, 0.78}   // 12: Верхняя область головы/шеи (при игре снизу вверх)
        };

        private final Random random;
        private final BiomechanicalConfig config;

        private int activeNodeIndex = 0;
        private int holdTicksRemaining = 0;

        // Параметры 3D квадратичной кривой Безье в нормализованном пространстве хитбокса [-1..1]
        private Vec3 bezierStartNorm = new Vec3(0.0, 0.22, 0.30);
        private Vec3 bezierControlNorm = new Vec3(0.05, 0.26, 0.38);
        private Vec3 bezierEndNorm = new Vec3(0.0, 0.22, 0.30);
        private double bezierProgress = 1.0;
        private double bezierStepPerTick = 0.18;
        private double curveBowDirection = 1.0;

        // Медленный фовеальный дрейф внутри выбранного мультипоинта (процесс Орнштейна-Уленбека)
        private double fovealDriftX = 0.0;
        private double fovealDriftY = 0.0;
        private double fovealDriftZ = 0.0;

        private int trackedTargetId = -1;

        CurvedMultipointHitboxScanner(Random random, BiomechanicalConfig config) {
            this.random = random;
            this.config = config;
        }

        void reset() {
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
                                        float currentYaw, float currentPitch,
                                        int ticksSinceAttack, boolean drainActive,
                                        CognitiveFatigueAndArousal cognitive) {
            Vec3 eyePos = player.getEyePosition();
            Vec3 boxCenter = new Vec3(
                    (perceivedBox.minX + perceivedBox.maxX) * 0.5,
                    perceivedBox.minY + (perceivedBox.maxY - perceivedBox.minY) * 0.52,
                    (perceivedBox.minZ + perceivedBox.maxZ) * 0.5
            );

            // Направление от цели к игроку в горизонтальной плоскости, чтобы мультипоинты
            // всегда располагались на обращённой к игроку полусфере тела
            Vec3 toPlayerHoriz = new Vec3(eyePos.x - boxCenter.x, 0.0, eyePos.z - boxCenter.z);
            double facingYawRad = toPlayerHoriz.lengthSqr() > 1.0E-6
                    ? Math.atan2(toPlayerHoriz.z, toPlayerHoriz.x)
                    : 0.0;

            if (target.getId() != this.trackedTargetId) {
                this.trackedTargetId = target.getId();
                this.holdTicksRemaining = 0;
                this.bezierProgress = 1.0;
            }

            // Переоценка мультипоинта: при истечении окна фиксации или при сильном уходе точки с линии взгляда
            if (this.holdTicksRemaining <= 0 || drainActive && this.holdTicksRemaining == 3) {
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
                        : (7 + this.random.nextInt(9));
            } else {
                this.holdTicksRemaining--;
            }

            // Обновляем конечный узел в локальной системе координат, ориентированной на игрока
            Vec3 liveEndNorm = nodeToLocalNormalized(this.activeNodeIndex, facingYawRad, drainActive);
            this.bezierEndNorm = this.bezierEndNorm.lerp(liveEndNorm, 0.35);

            // Продвигаем параметр кривой Безье с плавным синусоидальным замедлением на концах
            if (this.bezierProgress < 1.0) {
                double speedScale = (ticksSinceAttack <= 2) ? 0.45 : 1.0;
                this.bezierProgress = Math.min(1.0, this.bezierProgress + this.bezierStepPerTick * speedScale);
            }

            // Косинусный smoothstep s(t) = 0.5 * (1 - cos(pi * t)) устраняет угловые изломы при старте и финише дуги
            double s = 0.5 * (1.0 - Math.cos(Math.PI * this.bezierProgress));
            double oneMinusS = 1.0 - s;

            // Квадратичная кривая Безье B(s) = (1-s)^2 * P0 + 2(1-s)s * P_ctrl + s^2 * P1
            Vec3 curvedNorm = this.bezierStartNorm.scale(oneMinusS * oneMinusS)
                    .add(this.bezierControlNorm.scale(2.0 * oneMinusS * s))
                    .add(this.bezierEndNorm.scale(s * s));

            // Накладываем мягкий фовеальный микродрейф Орнштейна-Уленбека
            double driftSigma = 0.026 * (1.0 + 0.42 * cognitive.getFatigueLevel());
            this.fovealDriftX = stepOU(this.fovealDriftX, 0.15, driftSigma);
            this.fovealDriftY = stepOU(this.fovealDriftY, 0.13, driftSigma * 0.85);
            this.fovealDriftZ = stepOU(this.fovealDriftZ, 0.15, driftSigma);

            double halfX = (perceivedBox.maxX - perceivedBox.minX) * 0.5;
            double halfY = (perceivedBox.maxY - perceivedBox.minY) * 0.5;
            double halfZ = (perceivedBox.maxZ - perceivedBox.minZ) * 0.5;

            // Ограничиваем итоговую точку гладкой эллипсоидальной оболочкой внутри AABB (без острых углов!)
            double nx = Mth.clamp(curvedNorm.x + this.fovealDriftX, -0.84, 0.84);
            double ny = Mth.clamp(curvedNorm.y + this.fovealDriftY, -0.62, 0.82);
            double nz = Mth.clamp(curvedNorm.z + this.fovealDriftZ, -0.84, 0.84);

            // Радиальное сжатие на углах (проекция куба на суперэллипсоид степени 2.4)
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
            // После попадания взгляд с вероятностью 42% перекатывается по кривой на соседний узел
            if (this.random.nextFloat() < 0.42F) {
                this.holdTicksRemaining = 0;
            }
        }

        void onSwingMissed() {
            // После промаха мягко возвращаем фокус на центральный узел грудины по кривой Безье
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

                // В режиме дренажа VL-буфера повышаем приоритет фланговых и плечевых мультипоинтов
                if (drainActive && (i == 5 || i == 6 || i == 9 || i == 10)) {
                    baseWeight += 0.42;
                }

                // Учёт перепада высот (high-ground / low-ground)
                if (eyeDeltaY > 0.7 && (i == 4 || i == 11)) {
                    baseWeight += 0.25;
                } else if (eyeDeltaY < -0.7 && (i == 3 || i == 12)) {
                    baseWeight += 0.25;
                }

                // Человеческий принцип наименьшего движения: ближе к текущему прицелу -> выше оценка
                double angularPenalty = angularDist * 0.035;
                // Лёгкое предпочтение точек, находящихся ближе по дистанции (удобно на краю reach)
                double reachBonus = -dist * 0.14;
                // Гистерезис текущего активного узла, чтобы прицел не метался между равноценными точками
                double hysteresisBonus = (i == this.activeNodeIndex && !drainActive) ? 0.18 : 0.0;
                // Стохастическая вариативность выбора человека
                double humanJitter = this.random.nextGaussian() * 0.16;

                double score = baseWeight - angularPenalty + reachBonus + hysteresisBonus + humanJitter;
                if (score > bestScore) {
                    bestScore = score;
                    bestIndex = i;
                }
            }

            return bestIndex;
        }

        private void launchCurvedBezierTransition(int nextNodeIndex, double facingYawRad, boolean drainActive) {
            // Текущая точка на кривой становится новым стартом
            double s = 0.5 * (1.0 - Math.cos(Math.PI * this.bezierProgress));
            double oneMinusS = 1.0 - s;
            Vec3 currentPosNorm = this.bezierStartNorm.scale(oneMinusS * oneMinusS)
                    .add(this.bezierControlNorm.scale(2.0 * oneMinusS * s))
                    .add(this.bezierEndNorm.scale(s * s));

            Vec3 nextEndNorm = nodeToLocalNormalized(nextNodeIndex, facingYawRad, drainActive);
            Vec3 mid = currentPosNorm.add(nextEndNorm).scale(0.5);
            Vec3 chord = nextEndNorm.subtract(currentPosNorm);
            double chordLen = chord.length();

            // Чередуем направление выпуклости дуги, имитируя естественный мах кисти
            if (this.random.nextFloat() < 0.65F) {
                this.curveBowDirection = -this.curveBowDirection;
            }

            // Перпендикуляр в горизонтальной плоскости + лёгкий вертикальный прогиб дуги
            Vec3 radialOut = new Vec3(Math.cos(facingYawRad), 0.0, Math.sin(facingYawRad));
            Vec3 tangentSide = new Vec3(-Math.sin(facingYawRad), 0.0, Math.cos(facingYawRad));

            double arcMagnitude = this.config.multipointCurveArcFactor * (0.14 + chordLen * 0.45);
            Vec3 controlOffset = radialOut.scale(arcMagnitude * 0.65)
                    .add(tangentSide.scale(this.curveBowDirection * arcMagnitude * 0.55))
                    .add(0.0, (this.random.nextBoolean() ? 1.0 : -0.7) * arcMagnitude * 0.35, 0.0);

            this.bezierStartNorm = currentPosNorm;
            this.bezierEndNorm = nextEndNorm;
            this.bezierControlNorm = mid.add(controlOffset);
            this.bezierProgress = 0.0;
            this.bezierStepPerTick = 0.14 + this.random.nextDouble() * 0.11; // 5-7 тиков на плавный перекат
        }

        private Vec3 nodeToLocalNormalized(int nodeIndex, double facingYawRad, boolean drainActive) {
            double[] node = ELLIPSOID_NODES[Mth.clamp(nodeIndex, 0, ELLIPSOID_NODES.length - 1)];
            double azimuth = node[0];
            double elevation = node[1];
            double radial = node[2] * (drainActive ? 1.12 : 0.94);

            // Угол в мировой горизонтальной плоскости на поверхности эллипсоида, обращённой к игроку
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
    // 5. ДВУХКОНТУРНАЯ ТРИГОНОМЕТРИЧЕСКАЯ МОДЕЛЬ «ПРЕДПЛЕЧЬЕ + КИСТЬ»
    // =========================================================================

    private static final class MotorStepOutput {
        final double deltaYaw;
        final double deltaPitch;

        MotorStepOutput(double deltaYaw, double deltaPitch) {
            this.deltaYaw = deltaYaw;
            this.deltaPitch = deltaPitch;
        }
    }

    /**
     * Использует тригонометрическое профилирование траектории:
     * 1) Фазово-модулированный синус phi(u) = pi*u + beta*sin(pi*u): смещает пик скорости
     *    в первую треть флика и растягивает фазу мягкого торможения у цели;
     * 2) Ортогональная тригонометрическая дуга delta_perp = kappa * E * sin(pi*u) * [cos(alpha) + sin(alpha)*sin(2*pi*u)]:
     *    искривляет прямолинейный вектор ошибки в C-образную или S-образную кривую с дрейфующей
     *    кривизной kappa_t (OU-процесс, исключающий спектральную периодичность);
     * 3) Сферическая компенсация cos(pitch): корректирует горизонтальную угловую скорость при
     *    прыжках и боях на перепадах высот.
     */
    private static final class DualActuatorMotorModel {
        private final Random random;
        private final BiomechanicalConfig config;

        // Контур 1: Предплечье / плечо (макро-движения, высокая инерция)
        private double forearmVelYaw = 0.0;
        private double forearmVelPitch = 0.0;

        // Контур 2: Кисть / пальцы (микродвижения, быстрый отклик)
        private double wristVelYaw = 0.0;
        private double wristVelPitch = 0.0;

        // Плавная модуляция жёсткости
        private double smoothedStiffnessScale = 1.0;

        // Непериодические OU-параметры тригонометрической дуги траектории
        private double ouCurvatureKappa = 0.12;
        private double ouCurveShapeAlpha = 0.45;
        private double ouSkewBeta = 0.34;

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
            this.ouCurvatureKappa = (this.random.nextBoolean() ? 1.0 : -1.0) * this.config.gripProfile.orthogonalArcBase;
            this.ouCurveShapeAlpha = this.random.nextDouble() * Math.PI * 0.5;
            this.ouSkewBeta = this.config.velocitySkewBeta;
        }

        void onImpulseEvent() {
            // После удара/свинга допускаем мягкую смену кривизны для следующего флика
            if (this.random.nextFloat() < 0.45F) {
                this.ouCurvatureKappa = -this.ouCurvatureKappa * (0.75 + 0.5 * this.random.nextDouble());
            }
        }

        MotorStepOutput step(double rawErrorYaw, double rawErrorPitch, float currentPitchDeg,
                             int ticksSinceAttack, boolean drainActive, double gripTension,
                             CognitiveFatigueAndArousal cognitive,
                             NeuromuscularTremorSynthesizer tremor) {
            double rawTotalError = Math.hypot(rawErrorYaw, rawErrorPitch);

            // Обновляем OU-параметры кривизны траектории (без фиксированной частоты!)
            double targetKappa = Math.signum(this.ouCurvatureKappa == 0.0 ? 1.0 : this.ouCurvatureKappa)
                    * this.config.gripProfile.orthogonalArcBase;
            this.ouCurvatureKappa = stepOU(this.ouCurvatureKappa - targetKappa, 0.14, 0.045) + targetKappa;
            this.ouCurvatureKappa = Mth.clamp(
                    this.ouCurvatureKappa,
                    -this.config.maxOrthogonalCurvature,
                    this.config.maxOrthogonalCurvature
            );
            this.ouCurveShapeAlpha = stepOU(this.ouCurveShapeAlpha, 0.12, 0.18);
            this.ouSkewBeta = Mth.clamp(
                    stepOU(this.ouSkewBeta - this.config.velocitySkewBeta, 0.18, 0.04) + this.config.velocitySkewBeta,
                    0.18,
                    0.46
            );

            // Нормированный прогресс пути u in [0.06, 0.94]
            double u = Mth.clamp(rawTotalError / this.config.baseReferenceErrorDeg, 0.06, 0.94);

            // 1. Ортогональное тригонометрическое искривление траектории (C-дуга + S-волна)
            // В начале (u -> 1) и в точке попадания (u -> 0) sin(pi * u) -> 0,
            // поэтому кривая всегда точно сходится в цель, но в полёте идёт по естественной дуге.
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

            // Разделение нагрузки между предплечьем (макро > 16°) и кистью (микро < 14°)
            double forearmShare = Mth.clamp((totalError - 6.0) / 28.0, 0.18, 0.85);
            double wristShare = 1.0 - forearmShare;

            // 2. Асимметричная фазово-модулированная синусоидальная огибающая скорости:
            // phi(u) = pi * u + beta * sin(pi * u)
            double modulatedPhase = Math.PI * u + this.ouSkewBeta * Math.sin(Math.PI * u);
            double asymmetricBell = Math.max(0.08, Math.sin(modulatedPhase));

            // Целевой коэффициент жёсткости (follow-through на тиках +1..+4 и дренаж VL)
            double targetStiffness = 1.0;
            if (ticksSinceAttack >= 1 && ticksSinceAttack <= 4) {
                targetStiffness *= (0.42 + 0.12 * ticksSinceAttack);
            }
            if (drainActive) {
                targetStiffness *= 0.64;
            }
            targetStiffness *= (1.0 - 0.18 * cognitive.getFatigueLevel());
            targetStiffness *= (1.0 + 0.10 * gripTension);

            this.smoothedStiffnessScale += (targetStiffness - this.smoothedStiffnessScale) * 0.42;

            // 3. Сферическая компенсация угла тангажа cos(pitch):
            // На высоте/в прыжке параллели сферы сужаются пропорционально cos(pitch).
            double pitchRad = Math.toRadians(currentPitchDeg);
            double cosPitch = Math.max(0.45, Math.cos(pitchRad));
            double sphericalYawScale = 1.0 + 0.55 * ((1.0 / cosPitch) - 1.0);

            // Параметры контура предплечья
            double omegaForearmYaw = (0.24 + 0.34 * asymmetricBell)
                    * this.config.gripProfile.forearmGain * this.smoothedStiffnessScale * sphericalYawScale;
            double omegaForearmPitch = (0.20 + 0.28 * asymmetricBell)
                    * this.config.gripProfile.forearmGain * this.smoothedStiffnessScale;
            double zetaForearm = 0.96;

            // Параметры контура кисти
            double omegaWristYaw = (0.42 + 0.38 * asymmetricBell)
                    * this.config.gripProfile.wristGain * this.smoothedStiffnessScale * sphericalYawScale;
            double omegaWristPitch = (0.36 + 0.32 * asymmetricBell)
                    * this.config.gripProfile.wristGain * this.smoothedStiffnessScale;
            double zetaWrist = 0.91;

            // Ускорения контура предплечья
            double errForearmYaw = effectiveErrorYaw * forearmShare;
            double errForearmPitch = effectiveErrorPitch * forearmShare;
            double accForearmYaw = (omegaForearmYaw * omegaForearmYaw * errForearmYaw)
                    - (2.0 * zetaForearm * omegaForearmYaw * this.forearmVelYaw);
            double accForearmPitch = (omegaForearmPitch * omegaForearmPitch * errForearmPitch)
                    - (2.0 * zetaForearm * omegaForearmPitch * this.forearmVelPitch);

            // Ускорения контура кисти
            double errWristYaw = effectiveErrorYaw * wristShare;
            double errWristPitch = effectiveErrorPitch * wristShare;
            double accWristYaw = (omegaWristYaw * omegaWristYaw * errWristYaw)
                    - (2.0 * zetaWrist * omegaWristYaw * this.wristVelYaw);
            double accWristPitch = (omegaWristPitch * omegaWristPitch * errWristPitch)
                    - (2.0 * zetaWrist * omegaWristPitch * this.wristVelPitch);

            // Сигнал-зависимый моторный шум (Закон Харриса-Волперта)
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
            double wristArcPitch = -combinedYaw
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
    // 6. МНОГОПОЛОСНЫЙ НЕЙРОМЫШЕЧНЫЙ ТРЕМОР (ОРНШТЕЙН-УЛЕНБЕК + ГАРМОНИКА 9 ГЦ)
    // =========================================================================

    private static final class NeuromuscularTremorSynthesizer {
        private final Random random;

        private double slowDriftYaw = 0.0;
        private double slowDriftPitch = 0.0;
        private double fastTremorYaw = 0.0;
        private double fastTremorPitch = 0.0;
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
            this.tremorFreqHz = Mth.clamp(
                    this.tremorFreqHz + this.random.nextGaussian() * 0.18,
                    8.2,
                    11.2
            );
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
                targetTension = 0.95;
            } else if (ticksSinceAttack <= 6) {
                targetTension = 0.45;
            }
            this.gripTension += (targetTension - this.gripTension) * 0.35;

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
            double yawKick = (this.config.clickImpulseYawDeg * (0.6 + 0.8 * this.random.nextDouble()))
                    + Math.signum(currentYawVelocity) * 0.14;
            double pitchKick = this.config.clickImpulsePitchDeg * (0.5 + 0.9 * this.random.nextDouble());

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
                if (this.continuousCombatTicks > 300) {
                    this.fatigueLevel = Math.min(1.0, this.fatigueLevel + 0.00085);
                }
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

            double boundaryLeak = 0.015 + this.random.nextDouble() * 0.025;
            double effectiveYaw = rawDeltaYaw * (1.0 - boundaryLeak) + this.usbBoundaryCarryYaw;
            double effectivePitch = rawDeltaPitch * (1.0 - boundaryLeak) + this.usbBoundaryCarryPitch;
            this.usbBoundaryCarryYaw = rawDeltaYaw * boundaryLeak;
            this.usbBoundaryCarryPitch = rawDeltaPitch * boundaryLeak;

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

            // 1. Проверка обрыва скорости после удара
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

            // 4. Проверка искусственного пинг-понг джиттера второй производной
            if (accelSignFlips >= 22) {
                risk += 0.26;
            }

            // 5. Плотность ударов в 1.6-секундном окне
            if (attackCount >= 4) {
                risk += 0.22;
            }

            double clampedRisk = Mth.clamp(risk, 0.0, 1.0);
            this.rollingSuspicionRisk = this.rollingSuspicionRisk * 0.72 + clampedRisk * 0.28;
        }
    }
}
