package wtf.onetap.gui;

/** Axis-aligned rectangle in GUI-scaled coordinates. */
record GuiRect(float x, float y, float w, float h) {
   static GuiRect of(float x, float y, float w, float h) {
      return new GuiRect(x, y, w, h);
   }

   float right() {
      return x + w;
   }

   float bottom() {
      return y + h;
   }

   float cx() {
      return x + w * 0.5F;
   }

   float cy() {
      return y + h * 0.5F;
   }

   boolean contains(double px, double py) {
      return px >= x && px < x + w && py >= y && py < y + h;
   }

   GuiRect expand(float p) {
      return new GuiRect(x - p, y - p, w + 2 * p, h + 2 * p);
   }
}
