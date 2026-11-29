package wtf.onetap.render;

/**
 * Helper functions for wing animation: interpolation, easing, angle conversion and wrapping. Nothing here depends on
 * the game, so every function can be checked on its own.
 */
public final class WingAnimationMath {
   private static final double FULL_TURN_DEGREES = 360.0;

   private WingAnimationMath() {
   }

   /** Linear interpolation that stops exactly at start for delta at or below 0 and at end for delta at or above 1. */
   public static float lerpClamped(float start, float end, float delta) {
      return delta <= 0.0F ? start : (delta >= 1.0F ? end : start + (end - start) * delta);
   }

   /** Sine ease-in-out over progress in 0 to 1: 0 at the start, 1 at the end, 0.5 in the middle. */
   public static float easeInOutSine(float progress) {
      return -((float) Math.cos(Math.PI * progress) - 1.0F) / 2.0F;
   }

   public static float degreesToRadians(float degrees) {
      return degrees * (float) (Math.PI / 180.0);
   }

   public static float radiansToDegrees(float radians) {
      return radians * (float) (180.0 / Math.PI);
   }

   /** Interpolates between two angles in degrees along the shorter arc, so 350 to 10 goes through 0. */
   public static double lerpAngle(double start, double end, double delta) {
      return start + delta * shortestDelta(start, end, FULL_TURN_DEGREES);
   }

   /** Modulo that always returns a value in [0, period), also for negative inputs. */
   public static double wrapModulo(double value, double period) {
      return (value % period + period) % period;
   }

   private static double shortestDelta(double start, double end, double period) {
      return wrapModulo(end - start + period / 2.0, period) - period / 2.0;
   }
}
