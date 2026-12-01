package wtf.onetap.module.combat;

import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.ClipContext.Block;
import net.minecraft.world.level.ClipContext.Fluid;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult.Type;
import net.minecraft.world.phys.Vec3;
import wtf.onetap.annotation.EventTarget;
import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.combat.AimUtil;
import wtf.onetap.combat.CombatTargetHolder;
import wtf.onetap.event.AttackEntityEvent;
import wtf.onetap.event.Render3DEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.FloatSetting;
import wtf.onetap.setting.ModeSetting;
import wtf.onetap.setting.MultiModeSetting;
import wtf.onetap.util.MinecraftAccess;
import wtf.onetap.util.Rotations;

@ModuleInformation(
   name = "AimAssist",
   description = "Легитная FPS-доводка прицела (Lerp / Slerp / SmoothDamp / SmoothStep) по реальному deltaTime",
   category = Category.COMBAT
)
public class AimAssist extends Module {
   private final MultiModeSetting targets = new MultiModeSetting("Цели", "Игроки", "Игроки", "Мобы").build();
   private final ModeSetting smoothingMode = new ModeSetting(
      "Плавность", "Slerp", "Slerp", "SmoothDamp", "Lerp", "SmoothStep"
   ).build();
   private final FloatSetting reach = new FloatSetting("Дистанция", 4.2F, 2.0F, 6.0F, 0.1F).build();
   private final FloatSetting fov = new FloatSetting("Угол FOV", 75.0F, 10.0F, 180.0F, 1.0F).build();
   private final FloatSetting strength = new FloatSetting("Сила доводки", 0.45F, 0.05F, 1.0F, 0.05F).build();
   private final FloatSetting speed = new FloatSetting("Скорость (град/с)", 75.0F, 5.0F, 300.0F, 5.0F).build();
   private final FloatSetting smoothTime = new FloatSetting("Сглаживание (мс)", 95.0F, 15.0F, 300.0F, 5.0F).build();
   private final FloatSetting verticalScale = new FloatSetting("Вертикаль", 0.55F, 0.0F, 1.0F, 0.05F).build();
   private final FloatSetting reactionMs = new FloatSetting("Реакция (мс)", 45.0F, 0.0F, 200.0F, 5.0F).build();
   private final FloatSetting insideHitboxScale = new FloatSetting("Замедление в хитбоксе", 0.35F, 0.0F, 1.0F, 0.05F).build();
   private final FloatSetting humanTremor = new FloatSetting("Микродрейф кисти", 0.25F, 0.0F, 1.0F, 0.05F).build();

   private final BooleanSetting onlyWeapon = new BooleanSetting("Только с оружием", true).build();
   private final BooleanSetting onlyArmored = new BooleanSetting("Только в броне", true).build();
   private final BooleanSetting ignoreNaked = new BooleanSetting("Игнорировать голых", true)
      .visibleWhen(() -> !(Boolean) this.onlyArmored.getValue()).build();
   private final BooleanSetting wallCheck = new BooleanSetting("Проверка стен", true).build();
   private final BooleanSetting multipoint = new BooleanSetting("Мультиточка", true).build();
   private final BooleanSetting lastHit = new BooleanSetting("По последнему удару", false).build();
   private final BooleanSetting onlyWhileAttackKey = new BooleanSetting("Только при зажатой ЛКМ", false).build();
   private final BooleanSetting onlyWhenMovingMouse = new BooleanSetting("Только при движении мыши", false).build();
   private final BooleanSetting gcdSnap = new BooleanSetting("Учёт сенсы (GCD)", true).build();

   private final BooleanSetting mace = new BooleanSetting("Булава", false).build();
   private final FloatSetting maceDistance = new FloatSetting("Дистанция (булава)", 10.0F, 1.0F, 15.0F, 0.5F)
      .visibleWhen(this.mace::getValue).build();

   private final BooleanSetting triggerBot = new BooleanSetting("Триггербот", false).build();
   private final FloatSetting delayMin = new FloatSetting("Задержка мин (мс)", 75.0F, 0.0F, 400.0F, 10.0F)
      .visibleWhen(this.triggerBot::getValue).build();
   private final FloatSetting delayMax = new FloatSetting("Задержка макс (мс)", 135.0F, 0.0F, 600.0F, 10.0F)
      .visibleWhen(this.triggerBot::getValue).build();

   private volatile LivingEntity target;
   private LivingEntity lastHitTarget;

   // Тайминг рендера и межтиковая интерполяция (без зависимости от TickEvent)
   private long lastFrameNanos;
   private long lastTickNanos;
   private int lastPlayerTickCount = -1;
   private long targetAcquiredAtNanos;
   private long activeReactionDelayNanos;
   private long attackAtNanos;

   // Состояние скоростей для SmoothDamp и инерции дуг
   private float dampVelocityYaw;
   private float dampVelocityPitch;

   // Аккумулятор субпиксельных остатков для точного GCD при высоком FPS (144-360+ Гц)
   private float gcdRemainderYaw;
   private float gcdRemainderPitch;

   // Отслеживание ручного движения мыши игрока
   private float lastObservedPlayerYaw;
   private float lastObservedPlayerPitch;
   private boolean hasObservedAngles;
   private long lastMouseMoveNanos;

   // Плавная мультиточка и живой микродрейф кисти
   private double multipointX;
   private double multipointY = 0.78;
   private double multipointZ;
   private double targetPointX;
   private double targetPointY = 0.78;
   private double targetPointZ;
   private double pointDriftRate = 4.2;
   private long nextMultipointSwitchNanos;
   private double tremorPhaseA;
   private double tremorPhaseB;

   public AimAssist() {
   }

   @Override
   public void onEnable() {
      this.resetRuntimeState();
   }

   @Override
   public void onDisable() {
      this.resetRuntimeState();
      this.lastHitTarget = null;
      CombatTargetHolder.setAimAssistTarget(null);
   }

   private void resetRuntimeState() {
      this.target = null;
      this.lastFrameNanos = 0L;
      this.lastTickNanos = 0L;
      this.lastPlayerTickCount = -1;
      this.targetAcquiredAtNanos = 0L;
      this.activeReactionDelayNanos = 0L;
      this.attackAtNanos = 0L;
      this.dampVelocityYaw = 0.0F;
      this.dampVelocityPitch = 0.0F;
      this.gcdRemainderYaw = 0.0F;
      this.gcdRemainderPitch = 0.0F;
      this.hasObservedAngles = false;
      this.lastMouseMoveNanos = 0L;
      this.tremorPhaseA = ThreadLocalRandom.current().nextDouble(0.0, Math.PI * 2.0);
      this.tremorPhaseB = ThreadLocalRandom.current().nextDouble(0.0, Math.PI * 2.0);
   }

   /** Запоминает последнюю атакованную цель (от реального клика или триггербота). */
   @EventTarget
   private void onAttackEntity(AttackEntityEvent event) {
      if (this.isEnabled() && event.getEntity() instanceof LivingEntity living) {
         this.lastHitTarget = living;
         // Небольшое естественное смещение точки прицеливания после удара
         if ((Boolean) this.multipoint.getValue()) {
            this.randomizeMultipointOffset(true);
         }
      }
   }

   /** Весь цикл аим-ассиста работает исключительно на FPS в Render3DEvent по реальному deltaTime. */
   @EventTarget
   private void onRender3D(Render3DEvent event) {
      Player player = MinecraftAccess.MINECRAFT.player;
      long now = System.nanoTime();

      if (!this.isEnabled() || player == null || MinecraftAccess.MINECRAFT.level == null || MinecraftAccess.MINECRAFT.gameMode == null) {
         this.target = null;
         this.attackAtNanos = 0L;
         this.lastFrameNanos = now;
         CombatTargetHolder.setAimAssistTarget(null);
         return;
      }

      // Реальный deltaTime между кадрами (защита от скачков при фризах)
      float dt = this.lastFrameNanos == 0L
         ? (1.0F / 120.0F)
         : Mth.clamp((float) ((now - this.lastFrameNanos) / 1.0E9), 0.00025F, 0.05F);
      this.lastFrameNanos = now;

      // Суб-тиковая интерполяция (0..1) для плавного слежения между 20 TPS тиками
      if (player.tickCount != this.lastPlayerTickCount) {
         this.lastPlayerTickCount = player.tickCount;
         this.lastTickNanos = now;
      }
      float tickAlpha = this.lastTickNanos == 0L
         ? 1.0F
         : Mth.clamp((float) ((now - this.lastTickNanos) / 50_000_000.0), 0.0F, 1.0F);

      float currentYaw = player.getYRot();
      float currentPitch = player.getXRot();
      this.trackManualMouseActivity(currentYaw, currentPitch, now);

      boolean keyCondition = !(Boolean) this.onlyWhileAttackKey.getValue()
         || MinecraftAccess.MINECRAFT.options.keyAttack.isDown();

      Vec3 interpolatedEye = this.getInterpolatedEyePos(player, tickAlpha);
      LivingEntity previousTarget = this.target;
      this.target = keyCondition ? this.findTarget(player, interpolatedEye, tickAlpha) : null;
      CombatTargetHolder.setAimAssistTarget(this.target);

      LivingEntity current = this.target;
      if (current == null || !current.isAlive()) {
         // Плавно затухаем скорость пружины при потере цели
         float decay = FrameMath.expSmoothingFactor(14.0F, dt);
         this.dampVelocityYaw = FrameMath.lerp(this.dampVelocityYaw, 0.0F, decay);
         this.dampVelocityPitch = FrameMath.lerp(this.dampVelocityPitch, 0.0F, decay);
         this.gcdRemainderYaw *= 0.5F;
         this.gcdRemainderPitch *= 0.5F;
         this.attackAtNanos = 0L;
         return;
      }

      if (current != previousTarget) {
         this.targetAcquiredAtNanos = now;
         long baseReaction = Math.round(this.reactionMs.getFloat());
         long jitterReaction = baseReaction > 0L
            ? ThreadLocalRandom.current().nextLong(-Math.min(12L, baseReaction / 3L), Math.max(15L, baseReaction / 3L) + 1L)
            : 0L;
         this.activeReactionDelayNanos = Math.max(0L, baseReaction + jitterReaction) * 1_000_000L;
         this.randomizeMultipointOffset(false);
         // Сохраняем часть инерции при переключении цели вместо обнуления
         this.dampVelocityYaw *= 0.35F;
         this.dampVelocityPitch *= 0.35F;
      }

      // Проверяем опцию "Только при движении мыши" (окно активности кисти 140 мс)
      if ((Boolean) this.onlyWhenMovingMouse.getValue() && (now - this.lastMouseMoveNanos) > 140_000_000L) {
         return;
      }

      // Выдерживаем легитную задержку реакции человека при захвате новой цели
      long elapsedSinceAcquire = now - this.targetAcquiredAtNanos;
      if (elapsedSinceAcquire < this.activeReactionDelayNanos) {
         return;
      }

      // Плавный разогрев после окончания времени реакции (первые 80 мс через smoothstep)
      float reactionRamp = FrameMath.smoothstep(
         0.0F,
         1.0F,
         Mth.clamp((float) ((elapsedSinceAcquire - this.activeReactionDelayNanos) / 80_000_000.0), 0.0F, 1.0F)
      );

      this.updateMultipointDrift(dt, now);
      AABB interpolatedBox = this.getInterpolatedBox(current, tickAlpha);
      Vec3 aimPoint = this.getMultipointAimPoint(interpolatedBox);

      Rotations toTarget = new Rotations(interpolatedEye, aimPoint);
      float targetYaw = toTarget.getFloatValue();
      float targetPitch = toTarget.getFloatValue2();

      float angularDist = FrameMath.fovDistance(currentYaw, currentPitch, targetYaw, targetPitch);
      float halfFov = this.fov.getFloat() * 0.5F;
      if (angularDist > halfFov) {
         return;
      }

      // Если прицел уже внутри хитбокса, легитно снижаем силу доводки (sticky slowdown),
      // чтобы не "приклеиваться" в один пиксель
      boolean insideBox = AimUtil.isLookingAtEntity(current, null, this.currentReach(player));
      float zoneScale = insideBox ? this.insideHitboxScale.getFloat() : 1.0F;

      // Плавное ослабление доводки на самой границе FOV, чтобы захват начинался мягко
      float fovEdgeFactor = FrameMath.smoothstep(halfFov, halfFov * 0.65F, angularDist);
      float effectiveStrength = Mth.clamp(
         this.strength.getFloat() * zoneScale * reactionRamp * Math.max(0.25F, fovEdgeFactor),
         0.0F,
         1.0F
      );

      if (effectiveStrength > 0.001F) {
         float[] delta = this.computeFrameStep(
            currentYaw,
            currentPitch,
            targetYaw,
            targetPitch,
            effectiveStrength,
            dt
         );

         float stepYaw = delta[0];
         float stepPitch = delta[1];

         if ((Boolean) this.gcdSnap.getValue()) {
            float[] quantized = this.quantizeWithGcdAccumulator(stepYaw, stepPitch);
            stepYaw = quantized[0];
            stepPitch = quantized[1];
         }

         if (Math.abs(stepYaw) > 1.0E-5F || Math.abs(stepPitch) > 1.0E-5F) {
            float newYaw = currentYaw + stepYaw;
            float newPitch = Mth.clamp(currentPitch + stepPitch, -89.9F, 89.9F);
            player.setYRot(newYaw);
            player.setXRot(newPitch);
            this.lastObservedPlayerYaw = newYaw;
            this.lastObservedPlayerPitch = newPitch;
         }
      }

      if ((Boolean) this.triggerBot.getValue()) {
         this.handleTriggerBot(player, current, now);
      }
   }

   private float[] computeFrameStep(
      float currentYaw,
      float currentPitch,
      float targetYaw,
      float targetPitch,
      float effectiveStrength,
      float dt
   ) {
      float rawDy = Mth.wrapDegrees(targetYaw - currentYaw);
      float rawDp = targetPitch - currentPitch;
      float maxStepDeg = this.speed.getFloat() * effectiveStrength * dt;
      float vertScale = this.verticalScale.getFloat();
      float smoothSec = Math.max(0.012F, this.smoothTime.getFloat() / 1000.0F);
      String mode = (String) this.smoothingMode.getValue();

      float stepYaw;
      float stepPitch;

      switch (mode) {
         case "Slerp" -> {
            // Настоящая сферическая интерполяция по единичным 3D-векторам взгляда
            float[] slerped = FrameMath.slerpAngles(
               currentYaw,
               currentPitch,
               targetYaw,
               targetPitch,
               FrameMath.expSmoothingFactor((1.0F / smoothSec) * effectiveStrength, dt)
            );
            stepYaw = Mth.wrapDegrees(slerped[0] - currentYaw);
            stepPitch = (slerped[1] - currentPitch) * vertScale;
         }
         case "SmoothDamp" -> {
            // Критически затухающая пружина (SmoothDamp) с сохранением скорости между кадрами
            float[] resYaw = FrameMath.smoothDampAngle(
               currentYaw,
               targetYaw,
               this.dampVelocityYaw,
               smoothSec / Math.max(0.15F, effectiveStrength),
               this.speed.getFloat(),
               dt
            );
            float[] resPitch = FrameMath.smoothDampAngle(
               currentPitch,
               targetPitch,
               this.dampVelocityPitch,
               (smoothSec / Math.max(0.15F, effectiveStrength)) / Math.max(0.25F, vertScale),
               this.speed.getFloat() * vertScale,
               dt
            );
            this.dampVelocityYaw = resYaw[1];
            this.dampVelocityPitch = resPitch[1];
            stepYaw = Mth.wrapDegrees(resYaw[0] - currentYaw);
            stepPitch = resPitch[0] - currentPitch;
         }
         case "SmoothStep" -> {
            // Нелинейная кубическая S-кривая: плавный старт и торможение у цели
            float baseAlpha = FrameMath.expSmoothingFactor((1.15F / smoothSec) * effectiveStrength, dt);
            float curvedAlpha = FrameMath.smoothstep(0.0F, 1.0F, Mth.clamp(baseAlpha * 1.35F, 0.0F, 1.0F));
            stepYaw = FrameMath.lerp(0.0F, rawDy, curvedAlpha);
            stepPitch = FrameMath.lerp(0.0F, rawDp, curvedAlpha) * vertScale;
         }
         default -> {
            // "Lerp": независимое от FPS экспоненциальное сглаживание
            float alpha = FrameMath.expSmoothingFactor((1.0F / smoothSec) * effectiveStrength, dt);
            stepYaw = FrameMath.lerp(0.0F, rawDy, alpha);
            stepPitch = FrameMath.lerp(0.0F, rawDp, alpha) * vertScale;
         }
      }

      // Ограничение максимальной угловой скорости за кадр (град/сек * dt)
      float stepMag = (float) Math.hypot(stepYaw, stepPitch);
      if (maxStepDeg > 0.0F && stepMag > maxStepDeg) {
         float clampRatio = maxStepDeg / stepMag;
         stepYaw *= clampRatio;
         stepPitch *= clampRatio;
      }

      // Лёгкий физиологический микродрейф кисти, масштабируемый по dt (не зависит от FPS)
      float tremorAmt = this.humanTremor.getFloat();
      if (tremorAmt > 0.001F && Math.hypot(rawDy, rawDp) < 18.0) {
         this.tremorPhaseA += dt * (42.0 + ThreadLocalRandom.current().nextDouble(-6.0, 6.0));
         this.tremorPhaseB += dt * (37.0 + ThreadLocalRandom.current().nextDouble(-5.0, 5.0));
         float microScale = tremorAmt * 2.2F * dt * Math.max(0.25F, effectiveStrength);
         stepYaw += (float) (Math.sin(this.tremorPhaseA) + 0.45 * Math.cos(this.tremorPhaseB * 0.7)) * microScale;
         stepPitch += (float) (Math.cos(this.tremorPhaseB) + 0.45 * Math.sin(this.tremorPhaseA * 0.6)) * microScale * vertScale;
      }

      return new float[]{stepYaw, stepPitch};
   }

   private float[] quantizeWithGcdAccumulator(float deltaYaw, float deltaPitch) {
      double sens = 0.5;
      if (MinecraftAccess.MINECRAFT.options != null && MinecraftAccess.MINECRAFT.options.sensitivity() != null) {
         Double val = MinecraftAccess.MINECRAFT.options.sensitivity().get();
         if (val != null) {
            sens = val;
         }
      }

      float f = (float) (sens * 0.6 + 0.2);
      float gcd = f * f * f * 1.2F;
      if (gcd < 1.0E-5F) {
         return new float[]{deltaYaw, deltaPitch};
      }

      this.gcdRemainderYaw += deltaYaw;
      this.gcdRemainderPitch += deltaPitch;

      float qYaw = Math.round(this.gcdRemainderYaw / gcd) * gcd;
      float qPitch = Math.round(this.gcdRemainderPitch / gcd) * gcd;

      this.gcdRemainderYaw -= qYaw;
      this.gcdRemainderPitch -= qPitch;

      return new float[]{qYaw, qPitch};
   }

   private void trackManualMouseActivity(float yaw, float pitch, long nowNanos) {
      if (!this.hasObservedAngles) {
         this.lastObservedPlayerYaw = yaw;
         this.lastObservedPlayerPitch = pitch;
         this.hasObservedAngles = true;
         return;
      }
      float dy = Math.abs(Mth.wrapDegrees(yaw - this.lastObservedPlayerYaw));
      float dp = Math.abs(pitch - this.lastObservedPlayerPitch);
      if (dy > 0.04F || dp > 0.04F) {
         this.lastMouseMoveNanos = nowNanos;
      }
      this.lastObservedPlayerYaw = yaw;
      this.lastObservedPlayerPitch = pitch;
   }

   private void handleTriggerBot(Player player, LivingEntity current, long nowNanos) {
      boolean inCrosshair = AimUtil.isLookingAtEntity(current, null, this.currentReach(player));
      boolean ready = player.getAttackStrengthScale(0.0F) >= 1.0F;
      if (!inCrosshair || !ready) {
         this.attackAtNanos = 0L;
         return;
      }

      if (this.attackAtNanos == 0L) {
         long delay = FrameMath.humanDelayMs(
            ThreadLocalRandom.current().nextDouble(),
            Math.round(this.delayMin.getFloat()),
            Math.round(this.delayMax.getFloat())
         );
         this.attackAtNanos = nowNanos + delay * 1_000_000L;
         return;
      }

      if (nowNanos >= this.attackAtNanos) {
         MinecraftAccess.MINECRAFT.gameMode.attack(player, current);
         player.swing(InteractionHand.MAIN_HAND);
         this.attackAtNanos = 0L;
      }
   }

   private LivingEntity findTarget(Player player, Vec3 eye, float tickAlpha) {
      if ((Boolean) this.onlyWeapon.getValue() && !this.hasWeaponInMainHand(player)) {
         return null;
      }

      double range = this.currentReach(player);
      double rangeSq = range * range;

      if ((Boolean) this.lastHit.getValue()) {
         LivingEntity last = this.lastHitTarget;
         return last != null && this.isValidTarget(last, player, eye, rangeSq, tickAlpha) ? last : null;
      }

      AABB searchBox = player.getBoundingBox().inflate(range + 2.0);
      LivingEntity best = null;
      float bestFov = Float.MAX_VALUE;

      for (Entity entity : MinecraftAccess.MINECRAFT.level.getEntities(player, searchBox, e -> e.isPickable() && !e.isSpectator())) {
         if (!(entity instanceof LivingEntity living) || !this.isValidTarget(living, player, eye, rangeSq, tickAlpha)) {
            continue;
         }
         AABB interpBox = this.getInterpolatedBox(living, tickAlpha);
         Rotations toEntity = new Rotations(eye, interpBox.getCenter());
         float fovValue = FrameMath.fovDistance(
            player.getYRot(),
            player.getXRot(),
            toEntity.getFloatValue(),
            toEntity.getFloatValue2()
         );
         if (fovValue < bestFov) {
            bestFov = fovValue;
            best = living;
         }
      }
      return best;
   }

   private boolean isValidTarget(LivingEntity living, Player player, Vec3 eye, double rangeSq, float tickAlpha) {
      if (!living.isAlive() || living.isRemoved() || living.getId() == player.getId()) {
         return false;
      }
      boolean isPlayer = living instanceof Player;
      if (isPlayer && !this.targets.isSelected("Игроки") || !isPlayer && !this.targets.isSelected("Мобы")) {
         return false;
      }
      AABB interpBox = this.getInterpolatedBox(living, tickAlpha);
      if (interpBox.distanceToSqr(eye) > rangeSq) {
         return false;
      }
      if (isPlayer && this.requiresArmorFilter() && !this.hasAnyArmor(living)) {
         return false;
      }
      if ((Boolean) this.wallCheck.getValue() && !this.hasLineOfSight(eye, interpBox.getCenter())) {
         return false;
      }
      return true;
   }

   private Vec3 getInterpolatedEyePos(Player player, float alpha) {
      double x = Mth.lerp(alpha, player.xo, player.getX());
      double y = Mth.lerp(alpha, player.yo, player.getY()) + player.getEyeHeight();
      double z = Mth.lerp(alpha, player.zo, player.getZ());
      return new Vec3(x, y, z);
   }

   private AABB getInterpolatedBox(LivingEntity entity, float alpha) {
      double dx = Mth.lerp(alpha, entity.xo, entity.getX()) - entity.getX();
      double dy = Mth.lerp(alpha, entity.yo, entity.getY()) - entity.getY();
      double dz = Mth.lerp(alpha, entity.zo, entity.getZ()) - entity.getZ();
      return entity.getBoundingBox().move(dx, dy, dz);
   }

   private boolean requiresArmorFilter() {
      return (Boolean) this.onlyArmored.getValue() || (Boolean) this.ignoreNaked.getValue();
   }

   private boolean hasAnyArmor(LivingEntity living) {
      for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
         if (!living.getItemBySlot(slot).isEmpty()) {
            return true;
         }
      }
      return false;
   }

   private boolean hasLineOfSight(Vec3 from, Vec3 to) {
      if (MinecraftAccess.MINECRAFT.level == null) {
         return true;
      }
      ClipContext context = new ClipContext(from, to, Block.OUTLINE, Fluid.NONE, MinecraftAccess.MINECRAFT.player);
      return MinecraftAccess.MINECRAFT.level.clip(context).getType() == Type.MISS;
   }

   private boolean hasWeaponInMainHand(Player player) {
      ItemStack stack = player.getMainHandItem();
      Item item = stack.getItem();
      return stack.is(ItemTags.SWORDS)
         || item instanceof AxeItem
         || item instanceof TridentItem
         || ((Boolean) this.mace.getValue() && item instanceof MaceItem);
   }

   private double currentReach(Player player) {
      boolean maceHand = (Boolean) this.mace.getValue() && player.getMainHandItem().getItem() instanceof MaceItem;
      return maceHand ? this.maceDistance.getFloat() : this.reach.getFloat();
   }

   private Vec3 getMultipointAimPoint(AABB box) {
      double fracX = (Boolean) this.multipoint.getValue() ? 0.5 + this.multipointX : 0.5;
      double fracY = (Boolean) this.multipoint.getValue() ? this.multipointY : 0.78;
      double fracZ = (Boolean) this.multipoint.getValue() ? 0.5 + this.multipointZ : 0.5;
      double x = box.minX + box.getXsize() * Mth.clamp(fracX, 0.12, 0.88);
      double y = box.minY + box.getYsize() * Mth.clamp(fracY, 0.25, 0.92);
      double z = box.minZ + box.getZsize() * Mth.clamp(fracZ, 0.12, 0.88);
      return new Vec3(x, y, z);
   }

   private void randomizeMultipointOffset(boolean postHit) {
      if (!(Boolean) this.multipoint.getValue()) {
         this.targetPointX = 0.0;
         this.targetPointY = 0.78;
         this.targetPointZ = 0.0;
         this.nextMultipointSwitchNanos = 0L;
         return;
      }
      ThreadLocalRandom rnd = ThreadLocalRandom.current();
      this.targetPointX = rnd.nextDouble(-0.28, 0.28);
      // Скольжение по верхней части груди, шее и голове без залипания в одну высоту
      this.targetPointY = Mth.clamp(0.76 + rnd.nextGaussian() * 0.09, 0.56, 0.90);
      this.targetPointZ = rnd.nextDouble(-0.28, 0.28);
      this.pointDriftRate = postHit ? rnd.nextDouble(5.5, 8.5) : rnd.nextDouble(3.2, 6.0);
      this.nextMultipointSwitchNanos = System.nanoTime() + rnd.nextLong(420_000_000L, 1_050_000_000L);
   }

   private void updateMultipointDrift(float dtSeconds, long nowNanos) {
      if (!(Boolean) this.multipoint.getValue()) {
         this.multipointX = 0.0;
         this.multipointY = 0.78;
         this.multipointZ = 0.0;
         return;
      }
      if (nowNanos >= this.nextMultipointSwitchNanos) {
         this.randomizeMultipointOffset(false);
      }
      float factor = FrameMath.expSmoothingFactor((float) this.pointDriftRate, dtSeconds);
      this.multipointX = FrameMath.lerp(this.multipointX, this.targetPointX, factor);
      this.multipointY = FrameMath.lerp(this.multipointY, this.targetPointY, factor);
      this.multipointZ = FrameMath.lerp(this.multipointZ, this.targetPointZ, factor);
   }

   // =========================================================================
   // Математика FPS-сглаживания (Lerp, Slerp, SmoothDamp, SmoothStep, DeltaTime)
   // =========================================================================
   private static final class FrameMath {
      private FrameMath() {
      }

      static float lerp(float a, float b, float t) {
         return a + (b - a) * Mth.clamp(t, 0.0F, 1.0F);
      }

      static double lerp(double a, double b, double t) {
         return a + (b - a) * Mth.clamp(t, 0.0, 1.0);
      }

      static float smoothstep(float edge0, float edge1, float x) {
         if (Math.abs(edge1 - edge0) < 1.0E-6F) {
            return x < edge0 ? 0.0F : 1.0F;
         }
         float t = Mth.clamp((x - edge0) / (edge1 - edge0), 0.0F, 1.0F);
         return t * t * (3.0F - 2.0F * t);
      }

      static float expSmoothingFactor(float sharpness, float dtSeconds) {
         if (sharpness <= 0.0F || dtSeconds <= 0.0F) {
            return 0.0F;
         }
         return 1.0F - (float) Math.exp(-sharpness * dtSeconds);
      }

      /**
       * Сферическая линейная интерполяция (Slerp) между двумя направлениями взгляда.
       */
      static float[] slerpAngles(float yawA, float pitchA, float yawB, float pitchB, float t) {
         float clampedT = Mth.clamp(t, 0.0F, 1.0F);
         double[] u = anglesToUnitVec(yawA, pitchA);
         double[] v = anglesToUnitVec(yawB, pitchB);

         double dot = Mth.clamp(u[0] * v[0] + u[1] * v[1] + u[2] * v[2], -1.0, 1.0);
         double omega = Math.acos(dot);

         double rx, ry, rz;
         if (omega < 1.0E-4) {
            rx = u[0] + (v[0] - u[0]) * clampedT;
            ry = u[1] + (v[1] - u[1]) * clampedT;
            rz = u[2] + (v[2] - u[2]) * clampedT;
            double len = Math.sqrt(rx * rx + ry * ry + rz * rz);
            if (len > 1.0E-8) {
               rx /= len;
               ry /= len;
               rz /= len;
            }
         } else {
            double sinOmega = Math.sin(omega);
            double w1 = Math.sin((1.0 - clampedT) * omega) / sinOmega;
            double w2 = Math.sin(clampedT * omega) / sinOmega;
            rx = u[0] * w1 + v[0] * w2;
            ry = u[1] * w1 + v[1] * w2;
            rz = u[2] * w1 + v[2] * w2;
         }

         return unitVecToAngles(rx, ry, rz);
      }

      /**
       * Критически затухающая пружина по углам (SmoothDampAngle) с сохранением скорости.
       */
      static float[] smoothDampAngle(
         float current,
         float target,
         float currentVelocity,
         float smoothTimeSec,
         float maxSpeed,
         float dt
      ) {
         float wrappedTarget = current + Mth.wrapDegrees(target - current);
         float safeSmoothTime = Math.max(0.0001F, smoothTimeSec);
         float omega = 2.0F / safeSmoothTime;

         float x = omega * dt;
         float exp = 1.0F / (1.0F + x + 0.48F * x * x + 0.235F * x * x * x);

         float change = current - wrappedTarget;
         float originalTo = wrappedTarget;

         float maxChange = maxSpeed * safeSmoothTime;
         change = Mth.clamp(change, -maxChange, maxChange);
         float adjustedTarget = current - change;

         float temp = (currentVelocity + omega * change) * dt;
         float newVelocity = (currentVelocity - omega * temp) * exp;
         float output = adjustedTarget + (change + temp) * exp;

         if ((originalTo - current > 0.0F) == (output > originalTo)) {
            output = originalTo;
            newVelocity = (output - originalTo) / Math.max(dt, 1.0E-5F);
         }

         return new float[]{output, newVelocity};
      }

      static float fovDistance(float yaw1, float pitch1, float yaw2, float pitch2) {
         float dy = Mth.wrapDegrees(yaw2 - yaw1);
         float dp = pitch2 - pitch1;
         return (float) Math.hypot(dy, dp);
      }

      static long humanDelayMs(double rand01, long minMs, long maxMs) {
         if (maxMs <= minMs) {
            return Math.max(0L, minMs);
         }
         // Треугольное распределение (чаще в середине интервала, без плоского рандома)
         double u = (rand01 + ThreadLocalRandom.current().nextDouble()) * 0.5;
         return minMs + Math.round((maxMs - minMs) * u);
      }

      private static double[] anglesToUnitVec(float yawDeg, float pitchDeg) {
         double yawRad = Math.toRadians(yawDeg);
         double pitchRad = Math.toRadians(pitchDeg);
         double cosPitch = Math.cos(pitchRad);
         double x = -Math.sin(yawRad) * cosPitch;
         double y = -Math.sin(pitchRad);
         double z = Math.cos(yawRad) * cosPitch;
         return new double[]{x, y, z};
      }

      private static float[] unitVecToAngles(double x, double y, double z) {
         double horiz = Math.sqrt(x * x + z * z);
         float yaw = (float) Math.toDegrees(Math.atan2(-x, z));
         float pitch = (float) Math.toDegrees(Math.atan2(-y, horiz));
         return new float[]{yaw, Mth.clamp(pitch, -89.9F, 89.9F)};
      }
   }
}
