package wtf.onetap.gui;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import wtf.onetap.module.Module;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.FloatSetting;
import wtf.onetap.setting.ModeSetting;
import wtf.onetap.setting.MultiModeSetting;
import wtf.onetap.setting.Setting;

/**
 * The settings drawer under a module row. Draws the module's real settings:
 * BooleanSetting as a checkbox, FloatSetting as a slider, ModeSetting and MultiModeSetting as chips.
 * Changes are written straight into the setting, so they take effect on the module immediately.
 */
final class GuiSettingsPanel {
   private FloatSetting activeSlider;
   private float alpha = 1.0F;

   static List<Setting<?>> visibleSettings(Module module) {
      return module.getSettings().stream().filter(Setting::isVisible).toList();
   }

   float height(Module module, float panelW, float margin, float u) {
      return layout(visibleSettings(module), 0.0F, 5.3F * u, panelW - 2 * margin - 9.6F * u, u, false, false);
   }

   void draw(Module module, GuiRect row, float height, float open, boolean live, float u) {
      alpha = open * open;
      GuiCanvas.pushClip(new GuiRect(row.x(), row.bottom(), row.w(), height));
      layout(visibleSettings(module), row.x() + 4.8F * u, row.bottom() + 5.3F * u, row.w() - 9.6F * u, u, true, live && open > 0.6F);
      GuiCanvas.popClip();
      alpha = 1.0F;
   }

   private int a(int c) {
      return GuiColor.mulAlpha(c, alpha);
   }

   private int a(int c, float extra) {
      return GuiColor.mulAlpha(c, alpha * extra);
   }

   private float layout(List<Setting<?>> list, float ix, float y, float iw, float u, boolean draw, boolean live) {
      for (Setting<?> s : list) {
         if (s instanceof BooleanSetting b) {
            y = check(b, ix, y, iw, u, draw, live);
         } else if (s instanceof FloatSetting f) {
            y = slider(f, ix, y, iw, u, draw, live);
         } else if (s instanceof MultiModeSetting m) {
            y = chips(m.getName(), m.getOptions(), m::isSelected, option -> toggleMulti(m, option), true, ix, y, iw, u, draw, live);
         } else if (s instanceof ModeSetting m) {
            y = chips(m.getName(), m.getModes(), option -> option.equals(m.getValue()), m::setValue, false, ix, y, iw, u, draw, live);
         }
      }
      return y - 7.7F * u;
   }

   private static void toggleMulti(MultiModeSetting setting, String option) {
      Set<String> next = new HashSet<>(setting.getValue());
      if (!next.remove(option)) {
         next.add(option);
      }
      setting.setValue(next);
   }

   private float chips(String title, Set<String> options, Predicate<String> selected, Consumer<String> onPick, boolean multi,
                       float ix, float y, float iw, float u, boolean draw, boolean live) {
      if (draw) {
         GuiCanvas.text(title, ix, y, 6.3F * u, a(GuiPalette.TEXT), GuiCanvas.Align.LEFT, GuiCanvas.Weight.REGULAR);
         if (multi) {
            long n = options.stream().filter(selected).count();
            GuiCanvas.text(n + " из " + options.size(), ix + iw, y, 5.4F * u, a(GuiPalette.TEXT), GuiCanvas.Align.RIGHT, GuiCanvas.Weight.REGULAR);
         }
      }
      float cy = y + 10.1F * u;
      float x = ix;
      for (String option : options) {
         float w = GuiCanvas.width(option, 5.4F * u, GuiCanvas.Weight.REGULAR) + 4.0F * u;
         if (x > ix && x + w > ix + iw) {
            x = ix;
            cy += 9.0F * u;
         }
         if (draw) {
            GuiRect r = new GuiRect(x, cy - 3.85F * u, w, 7.7F * u);
            boolean hover = live && GuiInput.hover(r);
            boolean sel = selected.test(option);
            GuiCanvas.rect(r, 2.4F * u, a(sel ? GuiPalette.CHIP_SELECTED : (hover ? GuiPalette.CHIP_HOVER : GuiPalette.CHIP_IDLE)));
            GuiCanvas.text(option, x + 2.0F * u, cy, 5.4F * u,
               a(sel || hover ? GuiPalette.TEXT : GuiPalette.DIM, sel || hover ? 1.0F : 0.8F), GuiCanvas.Align.LEFT, GuiCanvas.Weight.REGULAR);
            if (hover && GuiInput.pressed) {
               onPick.accept(option);
            }
         }
         x += w + 1.3F * u;
      }
      return cy + 13.2F * u;
   }

   private float slider(FloatSetting s, float ix, float y, float iw, float u, boolean draw, boolean live) {
      float ty = y + 9.4F * u;
      float kr = 2.8F * u;
      if (draw) {
         float min = s.getMin();
         float max = s.getMax();
         float step = s.getStep();
         int decimals = step >= 1.0F ? 0 : step >= 0.1F ? 1 : 2;
         GuiCanvas.text(s.getName(), ix, y, 6.3F * u, a(GuiPalette.TEXT), GuiCanvas.Align.LEFT, GuiCanvas.Weight.REGULAR);
         GuiRect badge = new GuiRect(ix + iw - 11.0F * u, y - 3.0F * u, 11.0F * u, 6.0F * u);
         GuiCanvas.rect(badge, 2.0F * u, a(GuiPalette.VALUE_BADGE));
         GuiCanvas.text(String.format(Locale.ROOT, "%." + decimals + "f", s.getFloat()), badge.cx(), badge.cy(), 5.4F * u,
            a(GuiPalette.TEXT), GuiCanvas.Align.CENTER, GuiCanvas.Weight.REGULAR);

         GuiRect hit = new GuiRect(ix - 3.0F * u, ty - 4.0F * u, iw + 6.0F * u, 8.0F * u);
         if (live && GuiInput.pressed && GuiInput.hover(hit)) {
            activeSlider = s;
         }
         if (!GuiInput.down) {
            activeSlider = null;
         }
         if (activeSlider == s && max > min) {
            float f = GuiAnim.clamp((float) ((GuiInput.x - ix - kr) / (iw - 2 * kr)));
            float raw = min + f * (max - min);
            float snapped = step > 0.0F ? Math.round(raw / step) * step : raw;
            s.setValue(Math.max(min, Math.min(max, snapped)));
         }

         float ratio = max > min ? (s.getFloat() - min) / (max - min) : 0.0F;
         float kx = ix + kr + ratio * (iw - 2 * kr);
         GuiCanvas.rect(new GuiRect(ix, ty - 0.8F * u, iw, 1.6F * u), 0.8F * u, a(GuiPalette.TRACK));
         GuiCanvas.rect(new GuiRect(ix, ty - 0.8F * u, kx - ix, 1.6F * u), 0.8F * u, a(GuiPalette.TRACK_FILL));
         GuiCanvas.circle(kx, ty, kr, a(GuiPalette.KNOB));
      }
      return ty + 12.1F * u;
   }

   private float check(BooleanSetting s, float ix, float y, float iw, float u, boolean draw, boolean live) {
      if (draw) {
         float bs = 8.4F * u;
         GuiRect box = new GuiRect(ix + iw - bs, y - bs / 2.0F, bs, bs);
         GuiCanvas.pushClip(new GuiRect(ix, y - 6.0F * u, iw - bs - 2.2F * u, 12.0F * u));
         GuiCanvas.text(s.getName(), ix, y, 6.3F * u, a(GuiPalette.TEXT), GuiCanvas.Align.LEFT, GuiCanvas.Weight.REGULAR);
         GuiCanvas.popClip();
         GuiCanvas.rect(box, 2.5F * u, a(GuiPalette.FIELD_FILL));
         GuiCanvas.outline(box, 2.5F * u, 0.6F, a(GuiPalette.ROW_EDGE));
         boolean on = Boolean.TRUE.equals(s.getValue());
         if (on) {
            float inset = 2.2F * u;
            GuiCanvas.rect(new GuiRect(box.x() + inset, box.y() + inset, box.w() - 2 * inset, box.h() - 2 * inset), 1.2F * u, a(GuiPalette.CHECK_MARK));
         }
         if (live && GuiInput.pressed && GuiInput.hover(new GuiRect(ix - 2.0F * u, y - 6.0F * u, iw + 4.0F * u, 12.0F * u))) {
            s.setValue(!on);
         }
      }
      return y + 13.3F * u;
   }
}
