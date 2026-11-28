package wtf.onetap.gui;

/** ARGB helpers for the PlusClient GUI. */
final class GuiColor {
   private GuiColor() {
   }

   static int mulAlpha(int argb, float k) {
      int a = Math.round(((argb >>> 24) / 255.0F) * k * 255.0F);
      return (Math.max(0, Math.min(255, a)) << 24) | (argb & 0xFFFFFF);
   }

   static int mix(int a, int b, float t) {
      t = GuiAnim.clamp(t);
      int out = 0;
      for (int s = 24; s >= 0; s -= 8) {
         out |= Math.round(((a >>> s) & 255) * (1.0F - t) + ((b >>> s) & 255) * t) << s;
      }
      return out;
   }
}
