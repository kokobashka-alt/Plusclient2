package wtf.onetap.render;

import net.minecraft.world.phys.Vec3;

/** Flapping animation for insect-like wings: a sine over a phase that speeds up towards the target speed. */
public final class InsectoidWingAnimator implements WingAnimator {
   private static final float REST_SPEED = 0.05F;
   private static final float FLAP_SPEED = 1.2F;
   private static final float SPEED_SMOOTHING = 0.4F;
   private static final double SWING_AMPLITUDE_DEGREES = 35.0;
   private static final double SWING_OFFSET_DEGREES = 42.0;

   private float targetSpeed = REST_SPEED;
   private float speed;
   private float previousPhase;
   private float phase;

   @Override
   public void tick() {
      this.previousPhase = this.phase;
      this.phase = this.phase + this.speed;
      this.speed = this.speed + (this.targetSpeed - this.speed) * SPEED_SMOOTHING;
   }

   @Override
   public void flap() {
      this.targetSpeed = FLAP_SPEED;
   }

   @Override
   public void fall() {
      this.rest();
   }

   @Override
   public void fastFlap() {
      this.flap();
   }

   @Override
   public void rest() {
      this.targetSpeed = REST_SPEED;
   }

   @Override
   public void dive() {
      this.flap();
   }

   /** Wing rotation in degrees for the given partial tick. Only the X axis is used. */
   public Vec3 getRotation(float delta) {
      double angle = Math.sin(WingAnimationMath.lerpClamped(this.previousPhase, this.phase, delta));
      return new Vec3(0.0, angle * SWING_AMPLITUDE_DEGREES - SWING_OFFSET_DEGREES, 0.0);
   }
}
