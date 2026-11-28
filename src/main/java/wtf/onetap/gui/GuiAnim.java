package wtf.onetap.gui;

/** Animation math for the PlusClient GUI: exponential approach and an ease-out curve. */
final class GuiAnim {
   private GuiAnim() {
   }

   static float clamp(float v) {
      return v < 0.0F ? 0.0F : Math.min(v, 1.0F);
   }

   static float approach(float cur, float target, float speed, float dt) {
      float n = cur + (target - cur) * (1.0F - (float) Math.exp(-speed * dt));
      return Math.abs(target - n) < 0.002F ? target : n;
   }

   static float easeOut(float t) {
      float u = 1.0F - clamp(t);
      return 1.0F - u * u * u;
   }
}
