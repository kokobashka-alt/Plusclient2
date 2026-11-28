package wtf.onetap.gui;

/** Mouse state for one GUI frame, fed from the client's mouse events. */
final class GuiInput {
   static double x;
   static double y;
   static boolean down;
   static boolean pressed;
   static boolean released;
   static boolean rightPressed;
   static boolean middlePressed;

   private GuiInput() {
   }

   static void frame(double mouseX, double mouseY) {
      x = mouseX;
      y = mouseY;
   }

   static void mouseDown() {
      down = true;
      pressed = true;
   }

   static void mouseUp() {
      down = false;
      released = true;
   }

   static void rightDown() {
      rightPressed = true;
   }

   static void middleDown() {
      middlePressed = true;
   }

   static void endFrame() {
      pressed = false;
      released = false;
      rightPressed = false;
      middlePressed = false;
   }

   static boolean hover(GuiRect r) {
      return r.contains(x, y);
   }

   static boolean clicked(GuiRect r) {
      return pressed && hover(r);
   }
}
