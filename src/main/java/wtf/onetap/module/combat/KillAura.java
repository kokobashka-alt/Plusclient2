package wtf.onetap.combat;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket.Action;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ambient.Bat;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.phys.Vec3;
import wtf.onetap.Onetap;
import wtf.onetap.combat.rotation.KoprotRotation;
import wtf.onetap.event.EventListener;
import wtf.onetap.event.events.client.TickEvent;
import wtf.onetap.event.events.input.MoveInputEvent;
import wtf.onetap.event.events.network.PacketSendEvent;
import wtf.onetap.event.events.player.JumpEvent;
import wtf.onetap.event.events.player.RotationEvent;
import wtf.onetap.event.events.player.UpdateEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.module.settings.BooleanSetting;
import wtf.onetap.module.settings.ModeSetting;
import wtf.onetap.module.settings.MultiSelectSetting;
import wtf.onetap.module.settings.NumberSetting;
import wtf.onetap.utils.MathUtil;
import wtf.onetap.utils.RayTraceUtil;
import wtf.onetap.utils.math.rotation.Rotation;
import wtf.onetap.utils.math.rotation.RotationMode;

public class KillAura extends Module {
   private final ModeSetting rotationMode = new ModeSetting("Режим ротации", "Лоу", "Лоу", "Дефолт", "Хай", "koprot");
   private final ModeSetting koprotProfile = new ModeSetting("Профиль koprot", "1 Баланс", "1 Баланс", "2 Коготь", "3 Ладонь")
         .visible(() -> this.rotationMode.is("koprot"));
   private final NumberSetting attackDistance = new NumberSetting("Дистанция атаки", 3.0, 2.5, 6.0, 0.1);
   private final NumberSetting rotationDistance = new NumberSetting("Дистанция ротации", 4.5, 3.0, 10.0, 0.1);
   private final MultiSelectSetting targets = new MultiSelectSetting("Цели", "Игроки", "Игроки", "Мобы", "Животные", "Жители", "Невидимые");
   private final ModeSetting sprintReset = new ModeSetting("Сброс спринта", "Легитный", "Легитный", "Обычный", "Нету");
   private final BooleanSetting onlyCrits = new BooleanSetting("Только криты", true);
   private final BooleanSetting smartCrits = new BooleanSetting("Умные криты", false);
   private final BooleanSetting shieldBreak = new BooleanSetting("Ломать щит", true);
   private final BooleanSetting unpressShield = new BooleanSetting("Отжимать щит", true);
   private final BooleanSetting rayTrace = new BooleanSetting("Проверка наведения", true);
   private final BooleanSetting missSimulation = new BooleanSetting("Имитация промахов", true);
   private final BooleanSetting attackEating = new BooleanSetting("Бить при еде", false);
   private final BooleanSetting moveFix = new BooleanSetting("Коррекция движения", true);
   private final ModeSetting moveFixMode = new ModeSetting("Режим коррекции", "Сфокусированный", "Сфокусированный", "Свободный").visible(this.moveFix::getValue);

   private final KoprotRotation koprotRotation = new KoprotRotation();
   private final KoprotRotation.BiomechanicalConfig koprotConfig = new KoprotRotation.BiomechanicalConfig();
   private KoprotRotation.GripProfile lastAppliedKoprotProfile = null;

   public LivingEntity target;
   private Rotation currentRotation;
   private boolean wasAttacking;
   private boolean isReturning;
   private int sprintTicks;
   private long lastAttackTime;
   private int postAttackJitterTicks;

   public KillAura() {
      super("KillAura", "Автоматически атакует выбранные цели", Category.COMBAT);
      this.addSettings(
         this.rotationMode,
         this.koprotProfile,
         this.attackDistance,
         this.rotationDistance,
         this.targets,
         this.sprintReset,
         this.onlyCrits,
         this.smartCrits,
         this.shieldBreak,
         this.unpressShield,
         this.rayTrace,
         this.missSimulation,
         this.attackEating,
         this.moveFix,
         this.moveFixMode
      );
   }

   @Override
   public void onEnable() {
      super.onEnable();
      this.target = null;
      this.wasAttacking = false;
      this.isReturning = false;
      this.sprintTicks = 0;
      this.postAttackJitterTicks = 0;
      this.lastAppliedKoprotProfile = null;
      this.koprotRotation.reset();
      if (mc.player != null) {
         this.currentRotation = new Rotation(mc.player.getYRot(), mc.player.getXRot());
      }
   }

   @Override
   public void onDisable() {
      super.onDisable();
      if (this.currentRotation != null && mc.player != null && !this.rotationMode.is("koprot")) {
         Onetap.ROTATION_MODES.startReturn(this.currentRotation);
      }
      this.target = null;
      this.wasAttacking = false;
      this.isReturning = false;
      this.lastAppliedKoprotProfile = null;
      this.koprotRotation.reset();
   }

   @EventListener
   public void onTick(TickEvent event) {
      if (mc.player != null && mc.level != null) {
         if (this.sprintTicks > 0) {
            --this.sprintTicks;
         }

         if (this.postAttackJitterTicks > 0) {
            --this.postAttackJitterTicks;
         }

         LivingEntity foundTarget = this.findTarget();
         if (foundTarget == null) {
            this.target = null;
            if (this.rotationMode.is("koprot")) {
               // Бесшовный выход из боя внутри koprot без резкого переключения на startReturn
               this.koprotRotation.update(null);
               if (this.koprotRotation.isEngagedOrDisengaging()) {
                  this.currentRotation = new Rotation(this.koprotRotation.getYaw(), this.koprotRotation.getPitch());
                  this.isReturning = true;
               } else {
                  this.currentRotation = null;
                  this.isReturning = false;
                  this.wasAttacking = false;
               }
               return;
            }

            if (this.wasAttacking && !this.isReturning && this.currentRotation != null) {
               Onetap.ROTATION_MODES.startReturn(this.currentRotation);
               this.isReturning = true;
            }

            if (this.isReturning) {
               if (!Onetap.ROTATION_MODES.isReturning()) {
                  this.isReturning = false;
                  this.wasAttacking = false;
                  this.currentRotation = null;
               } else {
                  this.currentRotation = Onetap.ROTATION_MODES.updateReturn();
               }
            }
         } else {
            this.isReturning = false;
            this.wasAttacking = true;
            this.target = foundTarget;
            this.updateRotation(foundTarget);
         }
      }
   }

   @EventListener
   public void onUpdate(UpdateEvent event) {
      if (mc.player != null && mc.level != null && this.target != null) {
         if (this.canAttack(this.target)) {
            this.attack(this.target);
         }
      }
   }

   @EventListener
   public void onRotation(RotationEvent event) {
      if (this.currentRotation != null) {
         event.setYaw(this.currentRotation.getYaw());
         event.setPitch(this.currentRotation.getPitch());
      }
   }

   @EventListener
   public void onPacketSend(PacketSendEvent event) {
      if (mc.player != null) {
         if (event.getPacket() instanceof ServerboundMovePlayerPacket.PosRot
               || event.getPacket() instanceof ServerboundMovePlayerPacket.Rot) {
            if (this.currentRotation != null) {
               // Синхронизация углов пакета движения выполняется в миксине RotationEvent
            }
         }
      }
   }

   @EventListener
   public void onMoveInput(MoveInputEvent event) {
      if (this.moveFix.getValue() && this.currentRotation != null && mc.player != null) {
         if (this.moveFixMode.is("Свободный")) {
            float forward = event.getForward();
            float strafe = event.getStrafe();
            if (forward != 0.0F || strafe != 0.0F) {
               float yawDiff = (float) Math.toRadians(mc.player.getYRot() - this.currentRotation.getYaw());
               float cos = (float) Math.cos(yawDiff);
               float sin = (float) Math.sin(yawDiff);
               float newForward = forward * cos + strafe * sin;
               float newStrafe = strafe * cos - forward * sin;
               if (Math.abs(newForward) > 0.2F) {
                  event.setForward(newForward > 0.0F ? 1.0F : -1.0F);
               } else {
                  event.setForward(0.0F);
               }

               if (Math.abs(newStrafe) > 0.2F) {
                  event.setStrafe(newStrafe > 0.0F ? 1.0F : -1.0F);
               } else {
                  event.setStrafe(0.0F);
               }
            }
         }
      }
   }

   @EventListener
   public void onJump(JumpEvent event) {
      if (this.moveFix.getValue() && this.currentRotation != null && this.moveFixMode.is("Свободный")) {
         event.setYaw(this.currentRotation.getYaw());
      }
   }

   private void syncKoprotProfileConfig() {
      KoprotRotation.GripProfile selectedProfile;
      if (this.koprotProfile.is("2 Коготь")) {
         selectedProfile = KoprotRotation.GripProfile.CLAW_AGGRESSIVE;
      } else if (this.koprotProfile.is("3 Ладонь")) {
         selectedProfile = KoprotRotation.GripProfile.PALM_RELAXED;
      } else {
         selectedProfile = KoprotRotation.GripProfile.HYBRID_BALANCED;
      }

      if (this.lastAppliedKoprotProfile != selectedProfile) {
         this.koprotConfig.gripProfile = selectedProfile;
         this.lastAppliedKoprotProfile = selectedProfile;
      }
   }

   private void updateRotation(LivingEntity entity) {
      if (this.rotationMode.is("koprot")) {
         this.syncKoprotProfileConfig();
         this.koprotRotation.update(entity);
         this.currentRotation = new Rotation(this.koprotRotation.getYaw(), this.koprotRotation.getPitch());
         return;
      }

      Vec3 targetPos = this.getBestHitVec(entity);
      Rotation targetRot = MathUtil.getRotationTo(targetPos);
      if (this.currentRotation == null) {
         this.currentRotation = new Rotation(mc.player.getYRot(), mc.player.getXRot());
      }

      String modeName = this.rotationMode.getValue();
      RotationMode mode = Onetap.ROTATION_MODES.getMode(modeName);
      if (mode != null) {
         this.currentRotation = mode.update(this.currentRotation, targetRot);
      } else {
         this.currentRotation = targetRot;
      }
   }

   private Vec3 getBestHitVec(LivingEntity entity) {
      double yOffset = entity.getBbHeight() * 0.5;
      if (mc.player.getEyeY() > entity.getEyeY()) {
         yOffset = entity.getBbHeight() * 0.7;
      } else if (mc.player.getEyeY() < entity.getY()) {
         yOffset = entity.getBbHeight() * 0.3;
      }

      return entity.position().add(0.0, yOffset, 0.0);
   }

   private boolean canAttack(LivingEntity entity) {
      if (!this.attackEating.getValue() && mc.player.isUsingItem() && !(mc.player.getUseItem().getItem() instanceof ShieldItem)) {
         return false;
      } else {
         double distance = mc.player.getEyePosition().distanceTo(entity.getBoundingBox().getCenter());
         if (distance > this.attackDistance.getValue()) {
            return false;
         } else if (this.rayTrace.getValue() && !this.isLookingAtEntity(entity)) {
            return false;
         } else {
            float cooldown = mc.player.getAttackStrengthScale(0.5F);
            if (cooldown < 0.9F) {
               return false;
            } else if (this.rotationMode.is("koprot") && this.koprotRotation.shouldJitterAttackTick()) {
               return false;
            } else {
               if (this.onlyCrits.getValue()) {
                  boolean canCrit = !mc.player.onGround()
                     && !mc.player.isInWater()
                     && !mc.player.isInLava()
                     && !mc.player.onClimbable()
                     && !mc.player.hasEffect(MobEffects.BLINDNESS)
                     && !mc.player.isPassenger()
                     && mc.player.fallDistance > 0.0F;
                  if (this.smartCrits.getValue()) {
                     if (!mc.player.onGround() && !canCrit) {
                        return false;
                     }
                  } else if (!canCrit) {
                     return false;
                  }
               }

               return System.currentTimeMillis() - this.lastAttackTime >= (long) (50 + this.postAttackJitterTicks * 50);
            }
         }
      }
   }

   private boolean isLookingAtEntity(LivingEntity entity) {
      if (this.rotationMode.is("koprot")) {
         return this.koprotRotation.isCrosshairOnTarget(entity, this.attackDistance.getValue());
      }
      if (this.currentRotation == null) {
         return false;
      } else {
         Entity hit = RayTraceUtil.rayTraceEntity(this.attackDistance.getValue(), this.currentRotation.getYaw(), this.currentRotation.getPitch());
         return hit == entity;
      }
   }

   private void attack(LivingEntity entity) {
      if (this.missSimulation.getValue() && ThreadLocalRandom.current().nextInt(100) < 6) {
         mc.player.swing(InteractionHand.MAIN_HAND);
         this.lastAttackTime = System.currentTimeMillis();
         if (this.rotationMode.is("koprot")) {
            this.koprotRotation.notifyAttackSwingMiss();
         }
         return;
      }

      boolean wasSprinting = mc.player.isSprinting();
      boolean wasBlocking = mc.player.isUsingItem() && mc.player.getUseItem().getItem() instanceof ShieldItem;
      if (wasBlocking && this.unpressShield.getValue()) {
         mc.gameMode.releaseUsingItem(mc.player);
      }

      if (wasSprinting) {
         if (this.sprintReset.is("Легитный")) {
            mc.player.setSprinting(false);
            this.sprintTicks = 2;
         } else if (this.sprintReset.is("Обычный")) {
            mc.player.connection.send(new ServerboundPlayerCommandPacket(mc.player, Action.STOP_SPRINTING));
            mc.player.setSprinting(false);
         }
      }

      if (this.shieldBreak.getValue() && entity instanceof Player targetPlayer && targetPlayer.isBlocking()) {
         int axeSlot = this.findAxeSlot();
         if (axeSlot != -1 && axeSlot != mc.player.getInventory().selected) {
            int prevSlot = mc.player.getInventory().selected;
            mc.player.getInventory().selected = axeSlot;
            mc.gameMode.attack(mc.player, entity);
            mc.player.swing(InteractionHand.MAIN_HAND);
            mc.player.getInventory().selected = prevSlot;
            if (this.rotationMode.is("koprot")) {
               this.koprotRotation.notifyAttackPerformed();
            }
            this.lastAttackTime = System.currentTimeMillis();
            return;
         }
      }

      mc.gameMode.attack(mc.player, entity);
      mc.player.swing(InteractionHand.MAIN_HAND);
      if (this.rotationMode.is("koprot")) {
         this.koprotRotation.notifyAttackPerformed();
      }

      if (wasSprinting && this.sprintReset.is("Обычный")) {
         mc.player.connection.send(new ServerboundPlayerCommandPacket(mc.player, Action.START_SPRINTING));
         mc.player.setSprinting(true);
      }

      if (wasBlocking && this.unpressShield.getValue()) {
         mc.gameMode.useItem(mc.player, InteractionHand.OFF_HAND);
      }

      this.lastAttackTime = System.currentTimeMillis();
      this.postAttackJitterTicks = ThreadLocalRandom.current().nextInt(2);
   }

   private int findAxeSlot() {
      for (int i = 0; i < 9; ++i) {
         ItemStack stack = mc.player.getInventory().getItem(i);
         if (stack.getItem() instanceof AxeItem) {
            return i;
         }
      }

      return -1;
   }

   private LivingEntity findTarget() {
      List<LivingEntity> validTargets = mc.level
         .getEntitiesOfClass(LivingEntity.class, mc.player.getBoundingBox().inflate(this.rotationDistance.getValue()), this::isValidTarget);
      if (validTargets.isEmpty()) {
         return null;
      } else {
         validTargets.sort(Comparator.comparingDouble(e -> mc.player.distanceToSqr(e)));
         return validTargets.get(0);
      }
   }

   private boolean isValidTarget(LivingEntity entity) {
      if (entity == mc.player || !entity.isAlive() || entity.isDeadOrDying()) {
         return false;
      } else if (entity.isInvisible() && !this.targets.isSelected("Невидимые")) {
         return false;
      } else if (entity instanceof Player) {
         if (!this.targets.isSelected("Игроки")) {
            return false;
         } else {
            return !Onetap.FRIEND_MANAGER.isFriend(entity.getName().getString());
         }
      } else if (entity instanceof Monster) {
         return this.targets.isSelected("Мобы");
      } else if (entity instanceof Animal || entity instanceof Bat) {
         return this.targets.isSelected("Животные");
      } else {
         return entity instanceof Villager ? this.targets.isSelected("Жители") : false;
      }
   }

   public boolean shouldPreventSprint() {
      return this.sprintTicks > 0;
   }

   public boolean isReturning() {
      return this.isReturning;
   }
}
