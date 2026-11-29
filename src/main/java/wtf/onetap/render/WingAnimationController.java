package wtf.onetap.render;

import net.minecraft.world.entity.player.Player;

/**
 * Owns the animator and the motion state of one player's wings. Runs the motion state once per player tick and
 * sends the resulting command to the animator.
 */
public final class WingAnimationController {
   private final WingType type;
   private final WingAnimator animator;
   private WingMotionState motionState = new WingMotionState.Resting();
   private int lastPlayerTick = Integer.MIN_VALUE;

   public WingAnimationController(WingType type) {
      this.type = type;
      this.animator = type.createAnimator();
   }

   public void tick(Player player) {
      if (player.tickCount == this.lastPlayerTick) {
         return;
      }

      this.lastPlayerTick = player.tickCount;
      this.animator.tick();
      double dx = player.getX() - player.xo;
      double dy = player.getY() - player.yo;
      double dz = player.getZ() - player.zo;
      WingMotionState next = this.motionState.update(!player.onGround(), dx, dy, dz, player);
      if (next != this.motionState) {
         next.apply(this.animator);
         this.motionState = next;
      }
   }

   public WingAnimator getAnimator() {
      return this.animator;
   }

   public WingType getType() {
      return this.type;
   }
}
