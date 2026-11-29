package wtf.onetap.render;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import net.minecraft.world.phys.Vec3;

/**
 * Animator for bird-like wings. Each pose gives a rotation for every wing segment (bones) and for the feathers. A pose
 * change blends from the previous pose over a number of ticks, so the wings never snap from one pose to another.
 */
public final class AvianWingAnimator implements WingAnimator {
   private static final long NOISE_SEED = 1234L;

   private final Pose basePose = new BasePose();
   private Pose pose = new RestPose();
   private float previousPhase;
   private float phase;

   private float getPhase(float delta) {
      return WingAnimationMath.lerpClamped(this.previousPhase, this.phase, delta);
   }

   float getSegmentWeight(int segment) {
      return (float) Math.min(Math.abs(segment - 1), 2) / 2.0F;
   }

   private void advancePhase(float phaseStep) {
      this.phase += phaseStep;
   }

   private void setPose(Pose newPose) {
      this.pose.onReplaced();
      this.pose = newPose;
   }

   private void blendTo(Pose target, int durationTicks) {
      this.setPose(new BlendPose(this.pose, target, durationTicks));
   }

   public Vec3 getFeatherRotation(int segment, float delta) {
      return this.pose.getFeatherRotation(segment, delta);
   }

   public Vec3 getBoneRotation(int segment, float delta) {
      return this.pose.getBoneRotation(segment, delta);
   }

   @Override
   public void tick() {
      this.previousPhase = this.phase;
      this.advancePhase(this.pose.tickAndGetPhaseStep());
   }

   @Override
   public void rest() {
      this.blendTo(new RestPose(), 18);
   }

   @Override
   public void fall() {
      this.blendTo(new FallingPose(), 8);
   }

   @Override
   public void flap() {
      this.blendTo(new FlappingPose(), 20);
   }

   @Override
   public void dive() {
      this.blendTo(new DivingPose(), 60);
   }

   @Override
   public void fastFlap() {
      this.blendTo(new FastFlappingPose(), 2);
   }

   private interface Pose {
      Vec3 getFeatherRotation(int segment, float delta);

      float tickAndGetPhaseStep();

      Vec3 getBoneRotation(int segment, float delta);

      default void onReplaced() {
      }
   }

   /** Neutral pose that the other poses are measured against. */
   private static final class BasePose implements Pose {
      private final SegmentRotations boneRotations = SegmentRotations.builder()
         .put(0, 0.0, -23.5, -16.0)
         .put(1, 0.0, 13.0, 29.0)
         .put(2, 0.0, 12.0, -28.0)
         .put(3, 0.0, 4.0, 18.3)
         .build();
      private final SegmentRotations featherRotations = SegmentRotations.builder().put(0, 0.0, 0.0, 23.48).build();

      @Override
      public Vec3 getFeatherRotation(int segment, float delta) {
         return this.featherRotations.get(segment);
      }

      @Override
      public Vec3 getBoneRotation(int segment, float delta) {
         return this.boneRotations.get(segment);
      }

      @Override
      public float tickAndGetPhaseStep() {
         return 0.0F;
      }
   }

   /** Blends from one pose to another over durationTicks. Once finished, the target pose becomes the current one. */
   private final class BlendPose implements Pose {
      private final Pose source;
      private final Pose target;
      private final int durationTicks;
      private int previousTicks;
      private int ticks;
      private boolean active = true;

      private BlendPose(Pose source, Pose target, int durationTicks) {
         this.source = source;
         this.target = target;
         this.durationTicks = durationTicks;
      }

      @Override
      public Vec3 getFeatherRotation(int segment, float delta) {
         return this.blendRotation(segment, delta, false);
      }

      @Override
      public Vec3 getBoneRotation(int segment, float delta) {
         return this.blendRotation(segment, delta, true);
      }

      @Override
      public float tickAndGetPhaseStep() {
         this.previousTicks = this.ticks;
         float sourceStep = this.source.tickAndGetPhaseStep();
         float targetStep = this.target.tickAndGetPhaseStep();
         float step = WingAnimationMath.lerpClamped(sourceStep, targetStep, (float) this.ticks / (float) this.durationTicks);
         if (this.ticks < this.durationTicks) {
            this.ticks++;
         } else if (this.active) {
            AvianWingAnimator.this.setPose(this.target);
         }

         return step;
      }

      @Override
      public void onReplaced() {
         this.active = false;
      }

      private Vec3 blendRotation(int segment, float delta, boolean bone) {
         Vec3 from = bone ? this.source.getBoneRotation(segment, delta) : this.source.getFeatherRotation(segment, delta);
         Vec3 to = bone ? this.target.getBoneRotation(segment, delta) : this.target.getFeatherRotation(segment, delta);
         float weight = WingAnimationMath.easeInOutSine(
            WingAnimationMath.lerpClamped((float) this.previousTicks, (float) this.ticks, delta) / (float) this.durationTicks
         );
         return new Vec3(
            WingAnimationMath.lerpAngle(from.x, to.x, weight),
            WingAnimationMath.lerpAngle(from.y, to.y, weight),
            WingAnimationMath.lerpAngle(from.z, to.z, weight)
         );
      }
   }

   /** Wings folded back while diving. The feathers ripple with slow noise. */
   private final class DivingPose implements Pose {
      private final SimplexNoise noise = new SimplexNoise(RandomSource.create(NOISE_SEED));
      private int ticks;

      @Override
      public Vec3 getBoneRotation(int segment, float delta) {
         float weight = AvianWingAnimator.this.getSegmentWeight(segment);
         float currentPhase = AvianWingAnimator.this.getPhase(delta);
         double offset = (Math.sin(currentPhase) * 5.0 - 14.0) * weight;
         return AvianWingAnimator.this.basePose.getBoneRotation(segment, delta).add(0.0, offset, 0.0);
      }

      @Override
      public Vec3 getFeatherRotation(int segment, float delta) {
         double ripple = this.noise.getValue((this.ticks + delta) * 0.17, segment * 0.13) * 1.25;
         return AvianWingAnimator.this.basePose.getFeatherRotation(segment, delta).add(ripple, 0.0, 0.0);
      }

      @Override
      public float tickAndGetPhaseStep() {
         this.ticks++;
         return 0.045F;
      }
   }

   /** Wings thrown up and out while falling. */
   private static final class FallingPose implements Pose {
      private final SimplexNoise noise = new SimplexNoise(RandomSource.create(NOISE_SEED));
      private final SegmentRotations boneRotations = SegmentRotations.builder()
         .put(0, 30.0, -23.0, -50.0)
         .put(1, -10.0, 5.0, -10.0)
         .put(2, -30.0, -20.0, -20.0)
         .put(3, -20.0, 0.0, 20.0)
         .build();
      private int ticks;

      @Override
      public Vec3 getFeatherRotation(int segment, float delta) {
         double ripple = this.noise.getValue((this.ticks + delta) * 0.2, segment * 0.13) * 1.75;
         return new Vec3(-ripple, ripple * 4.0, 0.0);
      }

      @Override
      public Vec3 getBoneRotation(int segment, float delta) {
         double ripple = this.noise.getValue((this.ticks + delta) * 0.18, segment * 0.13) * 0.92 * (segment + 1);
         return this.boneRotations.get(segment).add(ripple, 0.0, ripple);
      }

      @Override
      public float tickAndGetPhaseStep() {
         this.ticks++;
         return 0.0F;
      }
   }

   /** Quick, short flaps. The bones move with a sine that is offset per segment. */
   private final class FastFlappingPose implements Pose {
      @Override
      public Vec3 getFeatherRotation(int segment, float delta) {
         return AvianWingAnimator.this.basePose.getFeatherRotation(segment, delta);
      }

      @Override
      public float tickAndGetPhaseStep() {
         return 0.67F;
      }

      @Override
      public Vec3 getBoneRotation(int segment, float delta) {
         float weight = AvianWingAnimator.this.getSegmentWeight(segment + 1);
         float currentPhase = AvianWingAnimator.this.getPhase(delta);
         float shifted = currentPhase - weight * 1.2F;
         double lift = (Math.sin((double) shifted + (float) (Math.PI / 2)) - 1.0) / 2.0 * 20.0 + (1.0 - (double) weight) * 50.0;
         double sweep = (Math.sin((double) shifted) * 20.0 + (1.0 - (double) weight) * 14.0)
            * (1.0 - (double) weight * (Math.min(Math.sin((double) (shifted + (float) Math.PI)), 0.0) / 2.0 + 1.0) * Math.sin((double) currentPhase));
         return AvianWingAnimator.this.basePose.getBoneRotation(segment, delta).add(lift, sweep, 4.0);
      }
   }

   /** Normal flapping. The phase step slows down over the first 100 ticks of the pose. */
   private final class FlappingPose implements Pose {
      private int ticks;

      @Override
      public Vec3 getBoneRotation(int segment, float delta) {
         float weight = AvianWingAnimator.this.getSegmentWeight(segment);
         float currentPhase = AvianWingAnimator.this.getPhase(delta);
         float shifted = currentPhase - weight * 1.2F;
         double lift = (Math.sin((double) shifted + (float) (Math.PI / 2)) - 1.0) / 2.0 * 16.0 + 8.0;
         double sweep = (Math.sin((double) shifted) * 26.0 + 12.0)
            * (1.0 - (double) weight * (Math.min(Math.sin((double) (shifted + (float) Math.PI)), 0.0) / 2.0 + 1.0) * Math.sin((double) currentPhase));
         return AvianWingAnimator.this.basePose.getBoneRotation(segment, delta).add(lift, sweep, 0.0);
      }

      @Override
      public float tickAndGetPhaseStep() {
         float step = WingAnimationMath.lerpClamped(0.375F, 0.225F, (float) this.ticks / 100.0F);
         if (this.ticks < 100) {
            this.ticks++;
         }

         return step;
      }

      @Override
      public Vec3 getFeatherRotation(int segment, float delta) {
         return AvianWingAnimator.this.basePose.getFeatherRotation(segment, delta);
      }
   }

   /** Idle pose with a slow breathing motion. */
   private final class RestPose implements Pose {
      private final SegmentRotations boneRotations;
      private final SegmentRotations featherRotations;

      private RestPose() {
         this.boneRotations = SegmentRotations.builder()
            .put(0, 40.0, -60.0, -50.0)
            .put(1, 72.0, 10.0, 100.0)
            .put(2, 0.0, -10.0, -120.0)
            .put(3, 10.0, 0.0, 100.0)
            .build();
         this.featherRotations = SegmentRotations.builder()
            .put(0, 10.0, 20.0, 23.48)
            .put(1, 0.0, 20.0, -70.0)
            .put(2, 0.0, 10.0, 40.0)
            .put(3, -20.0, 0.0, 20.0)
            .build();
      }

      @Override
      public Vec3 getFeatherRotation(int segment, float delta) {
         float weight = AvianWingAnimator.this.getSegmentWeight(segment);
         float currentPhase = AvianWingAnimator.this.getPhase(delta);
         double wave = Math.sin((double) currentPhase - (double) weight * 0.6);
         return this.featherRotations.get(segment).add(wave * 4.0 * (double) weight, -wave * 11.0 * (double) weight, 0.0);
      }

      @Override
      public float tickAndGetPhaseStep() {
         return 0.06F;
      }

      @Override
      public Vec3 getBoneRotation(int segment, float delta) {
         float weight = AvianWingAnimator.this.getSegmentWeight(segment);
         float currentPhase = AvianWingAnimator.this.getPhase(delta);
         double wave = Math.sin((double) currentPhase - (double) weight * 0.6);
         return this.boneRotations.get(segment).add(wave * 5.0 * (double) weight, wave * 16.0 * (double) weight, 0.0);
      }
   }

   private static final class RotationBuilder {
      private final Map<Integer, Vec3> entries = new HashMap<>();

      private RotationBuilder put(int segment, double x, double y, double z) {
         this.entries.put(segment, new Vec3(x, y, z));
         return this;
      }

      private SegmentRotations build() {
         return new SegmentRotations(this.entries);
      }
   }

   private static final class SegmentRotations {
      private final Map<Integer, Vec3> rotations;

      private SegmentRotations(Map<Integer, Vec3> rotations) {
         this.rotations = Objects.requireNonNull(rotations);
      }

      private static RotationBuilder builder() {
         return new RotationBuilder();
      }

      private Vec3 get(int segment) {
         return this.rotations.getOrDefault(segment, Vec3.ZERO);
      }
   }
}
