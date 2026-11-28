package wtf.onetap.gui;

import java.util.function.Supplier;
import wtf.onetap.render.Draw2D;
import wtf.onetap.render.FontAtlas;
import wtf.onetap.render.Fonts;
import wtf.onetap.render.Render2D;

/**
 * Thin drawing layer for the PlusClient GUI on top of the client's own Draw2D / Render2D.
 * Only the primitives that exist there are used: filled (rounded) rects, text, and a scissor stack.
 * Outlines are drawn as four thin rects and circles as fully rounded squares.
 */
final class GuiCanvas {
   enum Align { LEFT, CENTER, RIGHT }

   enum Weight {
      REGULAR(Fonts.SUPPLIER14),
      BOLD(Fonts.SUPPLIER16);

      final Supplier<FontAtlas> font;

      Weight(Supplier<FontAtlas> font) {
         this.font = font;
      }
   }

   private GuiCanvas() {
   }

   static void rect(GuiRect r, float radius, int color) {
      if (radius <= 0.0F) {
         Draw2D.rect(r.x(), r.y(), r.w(), r.h(), color);
      } else {
         Draw2D.roundedRect(r.x(), r.y(), r.w(), r.h(), radius, color);
      }
   }

   static void outline(GuiRect r, float radius, float width, int color) {
      rect(new GuiRect(r.x(), r.y(), r.w(), width), 0.0F, color);
      rect(new GuiRect(r.x(), r.bottom() - width, r.w(), width), 0.0F, color);
      rect(new GuiRect(r.x(), r.y(), width, r.h()), 0.0F, color);
      rect(new GuiRect(r.right() - width, r.y(), width, r.h()), 0.0F, color);
   }

   static void circle(float cx, float cy, float radius, int color) {
      Draw2D.roundedRect(cx - radius, cy - radius, radius * 2.0F, radius * 2.0F, radius, color);
   }

   static float width(String text, float size, Weight weight) {
      return Draw2D.getTextWidth(text, weight.font, size);
   }

   /** Trims the string with an ellipsis so it fits into maxWidth. */
   static String fit(String text, float size, float maxWidth, Weight weight) {
      if (width(text, size, weight) <= maxWidth) {
         return text;
      }
      String cut = text;
      while (cut.length() > 1 && width(cut + "…", size, weight) > maxWidth) {
         cut = cut.substring(0, cut.length() - 1);
      }
      return cut + "…";
   }

   /** Draws text vertically centered on cy, horizontally aligned at x. */
   static void text(String text, float x, float cy, float size, int color, Align align, Weight weight) {
      float tw = width(text, size, weight);
      float px = align == Align.LEFT ? x : align == Align.CENTER ? x - tw / 2.0F : x - tw;
      float py = Draw2D.getCenteredY(text, weight.font, size, cy - size, size * 2.0F);
      Draw2D.drawStyledText(text, weight.font, px, py, color, size);
   }

   static void pushClip(GuiRect r) {
      Render2D.pushScissor(r.x(), r.y(), r.w(), r.h());
   }

   static void popClip() {
      Render2D.popScissor();
   }
}
