package wtf.onetap.render;

import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

/**
 * State machine that turns the player's movement into wing commands. A state keeps its own age in ticks and switches
 * to another state only after its delay has passed, so short movements do not make the wings jitter.
 */
public abstract class WingMotionState {
   static final int DEFAULT_DELAY_TICKS = 2;
   private final int delayTicks;
   private final Consumer<WingAnimator> animationCommand;
   private int ageTicks;

   protected WingMotionState(int delayTicks, Consumer<WingAnimator> animationCommand) {
      this.delayTicks = delayTicks;
      this.animationCommand = animationCommand;
   }

   protected WingMotionState(Consumer<WingAnimator> animationCommand) {
      this(DEFAULT_DELAY_TICKS, animationCommand);
   }

   protected WingMotionState restingState() {
      return new Resting();
   }

   protected WingMotionState onGroundVerticalMotion(double movementY) {
      return this.restingState();
   }

   protected WingMotionState fallingState() {
      return new Falling();
   }

   protected WingMotionState onGroundDescent(Player player) {
      return this.fallingState();
   }

   protected WingMotionState divingState() {
      return new Diving();
   }

   protected WingMotionState fastFlappingState() {
      return new FastFlapping();
   }

   protected WingMotionState flappingState() {
      return new Flapping();
   }

   public final WingMotionState update(boolean airborne, double movementX, double movementY, double movementZ, Player player) {
      return this.ageTicks++ > this.delayTicks ? this.chooseNextState(airborne, movementX, movementY, movementZ, player) : this;
   }

   private WingMotionState chooseNextState(boolean airborne, double movementX, double movementY, double movementZ, Player player) {
      if (!airborne) {
         return movementY < 0.0 ? this.onGroundDescent(player) : this.onGroundVerticalMotion(movementY);
      }

      return movementY < 0.0 && player.getXRot() >= this.movementPitch(movementX, movementY, movementZ)
         ? this.divingState()
         : this.flappingState();
   }

   public final void apply(WingAnimator animator) {
      this.animationCommand.accept(animator);
   }

   /** Pitch in degrees that the player's head would have if it followed the movement vector. */
   private float movementPitch(double movementX, double movementY, double movementZ) {
      return WingAnimationMath.radiansToDegrees((float) (-Math.atan2(movementY, Math.sqrt(movementX * movementX + movementZ * movementZ))));
   }

   public static final class Diving extends WingMotionState {
      public Diving() {
         super(WingAnimator::dive);
      }

      @Override
      protected WingMotionState divingState() {
         return this;
      }

      @Override
      protected WingMotionState flappingState() {
         return new Flapping(6);
      }
   }

   public static final class Falling extends WingMotionState {
      public Falling() {
         super(WingAnimator::fall);
      }

      @Override
      protected WingMotionState fallingState() {
         return this;
      }
   }

   public static final class FastFlapping extends WingMotionState {
      public FastFlapping() {
         super(WingAnimator::fastFlap);
      }

      @Override
      protected WingMotionState fastFlappingState() {
         return this;
      }
   }

   public static final class Flapping extends WingMotionState {
      public Flapping() {
         this(2);
      }

      public Flapping(int delayTicks) {
         super(delayTicks, WingAnimator::flap);
      }

      @Override
      protected WingMotionState onGroundVerticalMotion(double movementY) {
         return movementY >= 0.0 ? this.divingState() : super.onGroundVerticalMotion(movementY);
      }

      @Override
      protected WingMotionState flappingState() {
         return this;
      }
   }

   public static final class Resting extends WingMotionState {
      private static final double GROUND_PROBE_DEPTH = 0.25;

      public Resting() {
         super(WingAnimator::rest);
      }

      @Override
      protected WingMotionState restingState() {
         return this;
      }

      @Override
      protected WingMotionState onGroundDescent(Player player) {
         BlockPos below = BlockPos.containing(player.getX(), player.getY() - GROUND_PROBE_DEPTH, player.getZ());
         boolean open = player.level().getBlockState(below).isAir() && player.level().getBlockState(below.below()).isAir();
         return open ? super.onGroundDescent(player) : this.restingState();
      }
   }
}
