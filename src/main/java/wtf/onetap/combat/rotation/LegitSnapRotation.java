
package wtf.onetap.combat.rotation;

import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import wtf.onetap.Onetap;
import wtf.onetap.annotation.RotationInfo;
import wtf.onetap.combat.AimUtil;
import wtf.onetap.util.MinecraftAccess;
import wtf.onetap.util.Rotations;

@RotationInfo(name = "LegitSnap", fps = 240)
public class LegitSnapRotation implements MinecraftAccess, RotationMode {
   private int state;
   private boolean active;
   private float currentYaw;
   private float currentPitch;
   private float startCameraYaw;
   private float startCameraPitch;
   private float snapStartYaw;
   private float snapStartPitch;
   private float overshootMult;
   private float elapsed;
   private float duration;
   private float aimX;
   private float aimY;
   private float aimZ;
   private float delayTimer;
   private float holdTimer;
   private float readinessThreshold;
   private long lastAbortTimeMs;
   private long nextAllowedSnapMs;

   public LegitSnapRotation() {
      this.aimX = 0.5F;
      this.aimY = 0.6F;
      this.aimZ = 0.5F;
      this.readinessThreshold = rollReadinessThreshold(false);
   }

   @Override
   public Rotations m_5(float lastYaw, float lastPitch, Rotations rotations, AABB aABB, boolean flag2, float attackReadiness, float dtSeconds) {
      if (MinecraftAccess.MINECRAFT.player == null) {
         return new Rotations(lastYaw, lastPitch);
      }

      float dt = dtSeconds <= 0.0F ? 0.05F : Mth.clamp(dtSeconds, 0.001F, 0.1F);
      boolean returnToOrigin = Onetap.ROTATION_MODES.isFlag4();
      float baseYaw = returnToOrigin ? MinecraftAccess.MINECRAFT.player.getYRot() : Onetap.ROTATION_MODES.getRenderYaw();
      float basePitch = returnToOrigin ? MinecraftAccess.MINECRAFT.player.getXRot() : Onetap.ROTATION_MODES.getRenderPitch();

      if (!this.active || (this.state != 0 && Math.abs(Mth.wrapDegrees(this.currentYaw - lastYaw)) > 4.0F)) {
         this.active = true;
         this.state = 0;
      }

      if (this.state == 0) {
         this.currentYaw = baseYaw;
         this.currentPitch = basePitch;
      }

      if (aABB == null) {
         return new Rotations(this.currentYaw, this.currentPitch);
      }

      switch (this.state) {
         case 0 -> {
            long now = System.currentTimeMillis();
            long minGapMs = ThreadLocalRandom.current().nextLong(55L, 105L);
            boolean canSnap = attackReadiness >= this.readinessThreshold
                  && (now - this.lastAbortTimeMs) >= minGapMs
                  && now >= this.nextAllowedSnapMs;

            if (canSnap && !isAimingInside(baseYaw, basePitch, aABB, 0.07, 0.11)) {
               this.startCameraYaw = baseYaw;
               this.startCameraPitch = basePitch;
               this.readinessThreshold = rollReadinessThreshold(false);
               this.pickHitboxPoint(1.0F);
               this.startSnap(aABB, true);
            }
         }
         case 1 -> this.stepSnap(dt, aABB);
         case 2 -> {
            this.delayTimer -= dt;
            if (this.delayTimer <= 0.0F) {
               this.startSnap(aABB, false);
            }
         }
         case 3 -> this.stepHold(dt, aABB, returnToOrigin, baseYaw, basePitch);
         case 4 -> {
            this.delayTimer -= dt;
            if (this.delayTimer <= 0.0F) {
               this.startReturn(returnToOrigin ? this.startCameraYaw : baseYaw, returnToOrigin ? this.startCameraPitch : basePitch);
            }
         }
         case 5 -> this.stepReturn(dt, returnToOrigin ? this.startCameraYaw : baseYaw, returnToOrigin ? this.startCameraPitch : basePitch);
         default -> this.state = 0;
      }

      return new Rotations(this.currentYaw, this.currentPitch);
   }

   @Override
   public boolean m_2_boolean() {
      return this.state == 0 && Onetap.ROTATION_MODES.isFlag4();
   }

   @Override
   public void m_8_void() {
      if (this.state == 0 || this.state == 4 || this.state == 5) {
         return;
      }
      this.lastAbortTimeMs = System.currentTimeMillis();
      if (Onetap.ROTATION_MODES.isFlag4()) {
         this.state = 4;
         this.delayTimer = ThreadLocalRandom.current().nextFloat(0.018F, 0.048F);
      } else {
         this.state = 0;
      }
   }

   @Override
   public void m_1_void() {
      this.active = false;
      this.state = 0;
      this.nextAllowedSnapMs = 0L;
      this.lastAbortTimeMs = 0L;
      this.readinessThreshold = rollReadinessThreshold(true);
   }

   private static float rollReadinessThreshold(boolean afterReset) {
      ThreadLocalRandom rng = ThreadLocalRandom.current();
      return afterReset ? rng.nextFloat(0.62F, 0.78F) : rng.nextFloat(0.55F, 0.72F);
   }

   private static boolean isAimingInside(float yaw, float pitch, AABB aABB, double shrinkXZ, double shrinkY) {
      AABB inner = aABB.inflate(-shrinkXZ, -shrinkY, -shrinkXZ);
      return AimUtil.isLookingAt(new Rotations(yaw, pitch), 12.0, inner);
   }

   private void pickHitboxPoint(float spread) {
      ThreadLocalRandom rng = ThreadLocalRandom.current();
      float roll = rng.nextFloat();
      float targetY;
      if (roll < 0.55F) {
         targetY = rng.nextFloat(0.46F, 0.78F);
      } else if (roll < 0.82F) {
         targetY = rng.nextFloat(0.78F, 0.93F);
      } else {
         targetY = rng.nextFloat(0.24F, 0.46F);
      }

      float targetX = rng.nextFloat(0.15F, 0.85F);
      float targetZ = rng.nextFloat(0.15F, 0.85F);
      this.aimX = 0.5F + (targetX - 0.5F) * spread;
      this.aimY = 0.6F + (targetY - 0.6F) * spread;
      this.aimZ = 0.5F + (targetZ - 0.5F) * spread;
   }

   private Rotations getTargetAngles(AABB aABB) {
      Vec3 targetVec = new Vec3(
            aABB.minX + aABB.getXsize() * this.aimX,
            aABB.minY + aABB.getYsize() * this.aimY,
            aABB.minZ + aABB.getZsize() * this.aimZ
      );
      return new Rotations(MinecraftAccess.MINECRAFT.player.getEyePosition(), targetVec);
   }

   private void startSnap(AABB aABB, boolean primarySnap) {
      ThreadLocalRandom rng = ThreadLocalRandom.current();
      Rotations target = this.getTargetAngles(aABB);
      float angularDist = (float) Math.hypot(
            Mth.wrapDegrees(target.getFloatValue() - this.currentYaw),
            target.getFloatValue2() - this.currentPitch
      );

      this.snapStartYaw = this.currentYaw;
      this.snapStartPitch = this.currentPitch;
      this.elapsed = 0.0F;
      this.holdTimer = 0.0F;

      if (primarySnap) {
         this.overshootMult = angularDist > 22.0F ? rng.nextFloat(0.95F, 1.045F) : 1.0F;
         this.duration = randomSnapDuration(angularDist);
      } else {
         this.overshootMult = 1.0F;
         float jitter = rng.nextFloat(0.84F, 1.18F);
         this.duration = Math.max(0.014F, (0.013F + 5.5E-4F * angularDist) * jitter);
      }

      this.state = 1;
   }

   private void stepSnap(float dt, AABB aABB) {
      this.elapsed += dt;
      Rotations target = this.getTargetAngles(aABB);

      float progressYaw = Mth.clamp(this.elapsed / this.duration, 0.0F, 1.0F);
      float pitchLag = Math.min(0.003F, this.duration * 0.12F);
      float progressPitch = progressYaw >= 1.0F
            ? 1.0F
            : Mth.clamp((this.elapsed - pitchLag) / Math.max(0.004F, this.duration - pitchLag), 0.0F, 1.0F);

      float deltaYaw = Mth.wrapDegrees(target.getFloatValue() - this.snapStartYaw) * this.overshootMult;
      float deltaPitch = (target.getFloatValue2() - this.snapStartPitch) * this.overshootMult;

      this.currentYaw = this.snapStartYaw + deltaYaw * smootherStep(progressYaw);
      this.currentPitch = Mth.clamp(this.snapStartPitch + deltaPitch * smootherStep(progressPitch), -90.0F, 90.0F);

      if (progressYaw >= 1.0F) {
         if (Math.abs(this.overshootMult - 1.0F) > 1.0E-4F) {
            this.state = 2;
            this.delayTimer = ThreadLocalRandom.current().nextFloat(0.014F, 0.032F);
         } else {
            this.state = 3;
            this.holdTimer = 0.0F;
         }
      }
   }

   private void stepHold(float dt, AABB aABB, boolean returnToOrigin, float baseYaw, float basePitch) {
      this.holdTimer += dt;
      float maxHold = ThreadLocalRandom.current().nextFloat(0.26F, 0.38F);
      if (this.holdTimer > maxHold) {
         this.nextAllowedSnapMs = System.currentTimeMillis() + ThreadLocalRandom.current().nextLong(220L, 380L);
         if (returnToOrigin) {
            this.state = 4;
            this.delayTimer = ThreadLocalRandom.current().nextFloat(0.015F, 0.04F);
         } else {
            this.state = 0;
         }
         return;
      }

      if (!isAimingInside(this.currentYaw, this.currentPitch, aABB, 0.04, 0.06)) {
         this.pickHitboxPoint(0.45F);
         this.startSnap(aABB, false);
      }
   }

   private void startReturn(float targetYaw, float targetPitch) {
      float angularDist = (float) Math.hypot(
            Mth.wrapDegrees(targetYaw - this.currentYaw),
            targetPitch - this.currentPitch
      );
      this.snapStartYaw = this.currentYaw;
      this.snapStartPitch = this.currentPitch;
      this.elapsed = 0.0F;
      this.duration = randomSnapDuration(angularDist) * ThreadLocalRandom.current().nextFloat(0.88F, 1.14F);
      this.state = 5;
   }

   private void stepReturn(float dt, float targetYaw, float targetPitch) {
      this.elapsed += dt;
      float progressYaw = Mth.clamp(this.elapsed / this.duration, 0.0F, 1.0F);
      float pitchLag = Math.min(0.003F, this.duration * 0.12F);
      float progressPitch = progressYaw >= 1.0F
            ? 1.0F
            : Mth.clamp((this.elapsed - pitchLag) / Math.max(0.004F, this.duration - pitchLag), 0.0F, 1.0F);

      this.currentYaw = this.snapStartYaw + Mth.wrapDegrees(targetYaw - this.snapStartYaw) * smootherStep(progressYaw);
      this.currentPitch = Mth.clamp(this.snapStartPitch + (targetPitch - this.snapStartPitch) * smootherStep(progressPitch), -90.0F, 90.0F);

      if (progressYaw >= 1.0F) {
         this.state = 0;
      }
   }

   private static float randomSnapDuration(float angularDist) {
      float base = 0.016F + 5.8E-4F * angularDist;
      return Mth.clamp(base * ThreadLocalRandom.current().nextFloat(0.82F, 1.18F), 0.018F, 0.075F);
   }

   private static float smootherStep(float t) {
      return t * t * t * (10.0F + t * (-15.0F + t * 6.0F));
   }
}
