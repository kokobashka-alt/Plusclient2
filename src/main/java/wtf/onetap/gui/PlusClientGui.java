package wtf.onetap.gui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import wtf.onetap.Onetap;
import wtf.onetap.annotation.EventTarget;
import wtf.onetap.event.CharTypedEvent;
import wtf.onetap.event.KeyPressEvent;
import wtf.onetap.event.MouseClickEvent;
import wtf.onetap.event.MouseScrollEvent;
import wtf.onetap.event.Render2DEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.util.KeyNames;

/**
 * PlusClient GUI in the layout of the yuzu-vis ClickGui: one column per module category, module rows
 * with an animated on/off state, a settings drawer per module, a search box and bind-on-middle-click.
 * It is event-driven like the client's own ClickGuiScreen: it stays registered on the event bus and
 * only consumes input while it is open. Modules and settings are the client's real ones.
 */
public final class PlusClientGui {
   private static final float OPEN_TIME = 0.26F;
   private static final float CLOSE_TIME = 0.18F;
   private static final int MAX_QUERY = 24;
   private static final int KEY_ESCAPE = 256;
   private static final int KEY_ENTER = 257;
   private static final int KEY_BACKSPACE = 259;
   private static final int KEY_DELETE = 261;
   private static final int BUTTON_LEFT = 0;
   private static final int BUTTON_RIGHT = 1;
   private static final int BUTTON_MIDDLE = 2;
   private static final int ACTION_RELEASE = 0;
   private static final int ACTION_PRESS = 1;
   private static final int ACTION_REPEAT = 2;

   private static final Category[] COLUMNS = Category.values();

   private static PlusClientGui instance;

   private final GuiSettingsPanel settingsPanel = new GuiSettingsPanel();
   private final Map<Module, float[]> moduleAnim = new HashMap<>();
   private final Map<Module, float[]> drawerAnim = new HashMap<>();
   private final float[] scrollTarget = new float[COLUMNS.length];
   private final float[] scrollCurrent = new float[COLUMNS.length];

   private String query = "";
   private Module bindingModule;
   private boolean searchFocused;
   private float searchFocus;
   private long lastFrame = System.nanoTime();

   private boolean wanted;
   private boolean closing;
   private float openT;
   private float closeT;

   private float layoutX;
   private float layoutY;
   private float panelW;
   private float panelH;
   private float gap;
   private float unit = 1.0F;

   private PlusClientGui() {
   }

   /** Opens the GUI, creating and registering it on first use. */
   public static void open() {
      if (instance == null) {
         instance = new PlusClientGui();
         Onetap.EVENT_BUS.register(instance);
      }
      instance.wanted = true;
      instance.closing = false;
      instance.openT = 0.0F;
      Minecraft.getInstance().mouseHandler.releaseMouse();
   }

   /** Starts the close animation. Safe to call when the GUI is not open. */
   public static void close() {
      if (instance == null || !instance.wanted) {
         return;
      }
      instance.wanted = false;
      instance.closing = true;
      instance.closeT = 0.0F;
      instance.searchFocused = false;
      instance.bindingModule = null;
      Minecraft.getInstance().mouseHandler.grabMouse();
   }

   public static boolean isOpen() {
      return instance != null && instance.wanted;
   }

   // ---------------------------------------------------------------- events

   @EventTarget
   public void onRender2D(Render2DEvent event) {
      if (!this.wanted && !this.closing) {
         GuiInput.endFrame();
         return;
      }
      this.render();
   }

   @EventTarget
   public void onMouseClick(MouseClickEvent event) {
      if (!this.wanted) {
         return;
      }
      event.cancel();
      GuiInput.frame(event.getX(), event.getY());
      int button = event.getButton();
      int action = event.getAction();
      if (action == ACTION_PRESS) {
         if (button == BUTTON_RIGHT) {
            GuiInput.rightDown();
         } else if (button == BUTTON_MIDDLE) {
            GuiInput.middleDown();
         } else {
            GuiInput.mouseDown();
         }
      } else if (action == ACTION_RELEASE && button != BUTTON_RIGHT) {
         GuiInput.mouseUp();
      }
   }

   @EventTarget
   public void onMouseScroll(MouseScrollEvent event) {
      if (!this.wanted) {
         return;
      }
      double x = event.getDoubleValue();
      double y = event.getDoubleValue2();
      double amount = event.getDoubleValue3();
      for (int i = 0; i < COLUMNS.length; i++) {
         float px = this.layoutX + i * (this.panelW + this.gap);
         if (x >= px && x < px + this.panelW && y >= this.layoutY && y < this.layoutY + this.panelH) {
            this.scrollTarget[i] -= (float) amount * 30.0F * this.unit;
            break;
         }
      }
   }

   @EventTarget
   public void onKeyPress(KeyPressEvent event) {
      if (!this.wanted || event.getAction() != ACTION_PRESS && event.getAction() != ACTION_REPEAT) {
         return;
      }
      event.cancel();
      int key = event.getKey();
      if (this.bindingModule != null) {
         if (key != KEY_ESCAPE) {
            this.bindingModule.setKey(key == KEY_BACKSPACE || key == KEY_DELETE ? -1 : key);
         }
         this.bindingModule = null;
         return;
      }
      if (this.searchFocused) {
         if (key == KEY_BACKSPACE && !this.query.isEmpty()) {
            this.query = this.query.substring(0, this.query.length() - 1);
            Arrays.fill(this.scrollTarget, 0.0F);
         } else if (key == KEY_ESCAPE || key == KEY_ENTER) {
            this.searchFocused = false;
         }
         return;
      }
      if (key == KEY_ESCAPE) {
         close();
      }
   }

   @EventTarget
   public void onCharTyped(CharTypedEvent event) {
      if (!this.wanted || !this.searchFocused) {
         return;
      }
      event.cancel();
      if (this.query.length() < MAX_QUERY) {
         this.query += new String(Character.toChars(event.getCodePoint()));
         Arrays.fill(this.scrollTarget, 0.0F);
      }
   }

   // ---------------------------------------------------------------- drawing

   private void render() {
      long now = System.nanoTime();
      float dt = Math.min(0.05F, (now - this.lastFrame) / 1.0E9F);
      this.lastFrame = now;

      Minecraft mc = Minecraft.getInstance();
      float sw = mc.getWindow().getGuiScaledWidth();
      float sh = mc.getWindow().getGuiScaledHeight();
      float baseUnit = Math.min(sw / 858.0F, sh / 458.0F);
      double guiScale = mc.getWindow().getGuiScale();
      double mouseX = mc.mouseHandler.xpos() / guiScale;
      double mouseY = mc.mouseHandler.ypos() / guiScale;

      float scale;
      if (this.closing) {
         this.closeT += dt;
         float t = GuiAnim.clamp(this.closeT / CLOSE_TIME);
         scale = 1.0F - t * t * t;
         if (this.closeT >= CLOSE_TIME) {
            this.closing = false;
         }
      } else {
         this.openT += dt;
         scale = GuiAnim.easeOut(this.openT / OPEN_TIME);
      }
      if (scale <= 0.02F) {
         GuiInput.endFrame();
         return;
      }

      float anchorY = sh - 16.0F * baseUnit;
      float u = baseUnit * scale;
      this.unit = u;
      this.panelW = 106.5F * u;
      this.gap = 6.0F * u;
      this.panelH = 245.0F * u;
      float totalW = COLUMNS.length * this.panelW + (COLUMNS.length - 1) * this.gap;
      this.layoutX = (sw - totalW) / 2.0F;
      float fullBottom = sh / 2.0F + 158.5F * baseUnit;
      this.layoutY = anchorY + (fullBottom - anchorY) * scale - (this.panelH + 30.0F * u);
      boolean live = this.wanted && !this.closing && scale > 0.995F;

      GuiInput.frame(mouseX, mouseY);
      if (GuiInput.pressed && live) {
         this.searchFocused = false;
      }

      for (int c = 0; c < COLUMNS.length; c++) {
         this.drawColumn(c, mouseX, mouseY, dt, u, live);
      }
      this.drawSearch(totalW, dt, u, live, now);
      GuiInput.endFrame();
   }

   private List<Module> visibleModules(Category category) {
      List<Module> out = new ArrayList<>();
      String q = this.query.toLowerCase();
      for (Module module : Onetap.MODULE_MANAGER.getByCategory(category)) {
         if (!q.isEmpty() && !module.getName().toLowerCase().contains(q)) {
            continue;
         }
         out.add(module);
      }
      return out;
   }

   private static boolean hasDots(Module module) {
      return !module.getSettings().isEmpty();
   }

   private void toggleDrawer(Module module) {
      float[] d = this.drawerAnim.computeIfAbsent(module, k -> new float[]{0.0F, 0.0F});
      d[1] = d[1] > 0.5F ? 0.0F : 1.0F;
   }

   private void drawColumn(int c, double mx, double my, float dt, float u, boolean liveAll) {
      final float top = 23.0F * u;
      final float rowH = 15.0F * u;
      final float step = 17.6F * u;
      final float radius = 7.0F * u;
      final float margin = 7.9F * u;
      float px = this.layoutX + c * (this.panelW + this.gap);
      float py = this.layoutY;

      GuiCanvas.rect(GuiRect.of(px, py, this.panelW, this.panelH), radius, GuiPalette.PANEL);
      GuiCanvas.text(COLUMNS[c].getDisplayName(), px + this.panelW / 2.0F, py + 10.9F * u, 10.2F * u,
         GuiPalette.TEXT, GuiCanvas.Align.CENTER, GuiCanvas.Weight.BOLD);

      List<Module> modules = this.visibleModules(COLUMNS[c]);
      GuiRect body = GuiRect.of(px, py + top, this.panelW, this.panelH - top);
      boolean live = liveAll && body.contains(mx, my);

      float[] drawerH = new float[modules.size()];
      float content = 2.5F * u + 6.0F * u;
      for (int i = 0; i < modules.size(); i++) {
         Module module = modules.get(i);
         content += step;
         if (!hasDots(module)) {
            continue;
         }
         float[] d = this.drawerAnim.computeIfAbsent(module, k -> new float[]{0.0F, 0.0F});
         d[0] = GuiAnim.approach(d[0], d[1], 14.0F, dt);
         drawerH[i] = this.settingsPanel.height(module, this.panelW, margin, u) * d[0];
         content += drawerH[i];
      }
      float max = Math.max(0.0F, content - body.h());
      this.scrollTarget[c] = Math.max(0.0F, Math.min(max, this.scrollTarget[c]));
      this.scrollCurrent[c] = GuiAnim.approach(this.scrollCurrent[c], this.scrollTarget[c], 18.0F, dt);

      GuiCanvas.pushClip(body);
      float ry = py + 24.6F * u - this.scrollCurrent[c];
      for (int i = 0; i < modules.size(); i++) {
         Module module = modules.get(i);
         GuiRect row = GuiRect.of(px + margin, ry, this.panelW - 2 * margin, rowH);
         float open = this.drawerAnim.containsKey(module) ? GuiAnim.clamp(this.drawerAnim.get(module)[0]) : 0.0F;

         if (open > 0.01F && row.y() < body.bottom() && row.bottom() + drawerH[i] > body.y()) {
            GuiRect card = GuiRect.of(row.x(), row.y(), row.w(), rowH + drawerH[i]);
            GuiCanvas.rect(card, 3.5F * u, GuiColor.mulAlpha(GuiPalette.CARD_OPEN, open));
            GuiCanvas.outline(card, 3.5F * u, 0.63F * u, GuiColor.mulAlpha(GuiPalette.ROW_EDGE, open));
         }
         if (row.bottom() > body.y() && row.y() < body.bottom()) {
            this.drawRow(module, row, open, live, dt, u);
         }
         if (drawerH[i] > 0.5F) {
            this.settingsPanel.draw(module, row, drawerH[i], this.drawerAnim.get(module)[0], live, u);
         }
         ry += step + drawerH[i];
      }
      GuiCanvas.popClip();

      if (max > 1.0F) {
         float trackY = py + top + 2.0F * u;
         float trackH = this.panelH - top - 8.0F * u;
         float th = Math.max(14.0F * u, trackH * body.h() / content);
         float ty = trackY + (trackH - th) * (this.scrollCurrent[c] / max);
         GuiCanvas.rect(GuiRect.of(px + this.panelW - 4.5F * u, ty, 1.4F * u, th), 0.7F * u, GuiPalette.SCROLL_THUMB);
      }
   }

   private void drawRow(Module module, GuiRect row, float open, boolean live, float dt, float u) {
      boolean on = module.isEnabled();
      boolean hover = live && GuiInput.hover(row);
      float[] s = this.moduleAnim.computeIfAbsent(module, k -> new float[]{on ? 1.0F : 0.0F, 0.0F});
      s[0] = GuiAnim.approach(s[0], on ? 1.0F : 0.0F, 16.0F, dt);
      s[1] = GuiAnim.approach(s[1], hover ? 1.0F : 0.0F, 20.0F, dt);

      int fill = GuiColor.mix(GuiColor.mix(GuiPalette.ROW, GuiPalette.ROW_ON, s[0]),
         GuiColor.mix(GuiPalette.ROW_HOVER, GuiPalette.ROW_ON_HOVER, s[0]), s[1]);
      GuiCanvas.rect(row, 3.5F * u, GuiColor.mulAlpha(fill, 1.0F - open));
      GuiCanvas.outline(row, 3.5F * u, 0.63F * u, GuiColor.mulAlpha(GuiPalette.ROW_EDGE, (1.0F - 0.3F * s[0]) * (1.0F - open)));
      GuiCanvas.text(GuiCanvas.fit(module.getName(), 8.0F * u, row.w() - 30.0F * u, GuiCanvas.Weight.REGULAR),
         row.x() + 4.8F * u, row.cy(), 8.0F * u, GuiPalette.TEXT, GuiCanvas.Align.LEFT, GuiCanvas.Weight.REGULAR);

      boolean dotsOn = hasDots(module);
      GuiRect dots = GuiRect.of(row.right() - 15.0F * u, row.y(), 14.0F * u, row.h());
      if (dotsOn) {
         float drawerOpen = this.drawerAnim.containsKey(module) ? this.drawerAnim.get(module)[0] : 0.0F;
         boolean dotHover = live && GuiInput.hover(dots);
         int color = GuiColor.mulAlpha(GuiColor.mix(GuiColor.mix(GuiPalette.DIM, GuiPalette.TEXT, dotHover ? 0.6F : 0.0F),
            GuiPalette.TEXT, drawerOpen), 0.9F);
         for (int j = -1; j <= 1; j++) {
            GuiCanvas.circle(row.right() - 8.3F * u + j * 2.1F * u, row.cy(), 0.6F * u, color);
         }
      }

      float tagX = row.right() - (dotsOn ? 14.5F : 4.5F) * u;
      String bind = module == this.bindingModule ? "..." : module.getKey() > 0 ? KeyNames.getKeyName(module.getKey()) : null;
      if (bind != null) {
         GuiCanvas.text("[" + bind + "]", tagX, row.cy(), 5.4F * u,
            GuiColor.mulAlpha(GuiPalette.DIM, 0.9F), GuiCanvas.Align.RIGHT, GuiCanvas.Weight.REGULAR);
      }

      if (hover && GuiInput.middlePressed) {
         this.bindingModule = module;
      }
      if (hover && GuiInput.pressed) {
         if (dotsOn && GuiInput.hover(dots)) {
            this.toggleDrawer(module);
         } else {
            module.setEnabled(!on);
         }
      }
      if (hover && GuiInput.rightPressed && dotsOn) {
         this.toggleDrawer(module);
      }
   }

   private void drawSearch(float totalW, float dt, float u, boolean live, long now) {
      GuiRect box = GuiRect.of(this.layoutX + totalW / 2.0F - this.panelW / 2.0F, this.layoutY + this.panelH + 9.0F * u,
         this.panelW, 21.0F * u);
      if (live && GuiInput.clicked(box)) {
         this.searchFocused = true;
      }
      boolean hover = live && GuiInput.hover(box);
      this.searchFocus = GuiAnim.approach(this.searchFocus, this.searchFocused ? 1.0F : 0.0F, 18.0F, dt);

      GuiCanvas.rect(box, 4.5F * u, GuiPalette.PANEL);
      if (this.searchFocus > 0.01F) {
         GuiCanvas.rect(box, 4.5F * u, GuiColor.mulAlpha(GuiPalette.SEARCH_FOCUS, this.searchFocus));
      }
      GuiCanvas.outline(box, 4.5F * u, 1.0F, GuiColor.mulAlpha(GuiPalette.ROW_EDGE,
         0.18F + (hover ? 0.34F : 0.0F) + 1.2F * this.searchFocus));

      float tx = box.x() + 4.5F * u;
      if (this.query.isEmpty()) {
         GuiCanvas.text("Поиск", tx, box.cy(), 8.0F * u, GuiPalette.DIM, GuiCanvas.Align.LEFT, GuiCanvas.Weight.REGULAR);
      } else {
         String shown = GuiCanvas.fit(this.query, 8.0F * u, box.w() - 9.0F * u, GuiCanvas.Weight.REGULAR);
         GuiCanvas.text(shown, tx, box.cy(), 8.0F * u, GuiPalette.TEXT, GuiCanvas.Align.LEFT, GuiCanvas.Weight.REGULAR);
         if (this.searchFocused && live && (now / 500_000_000L) % 2 == 0) {
            float cx = tx + GuiCanvas.width(shown, 8.0F * u, GuiCanvas.Weight.REGULAR) + 1.0F;
            GuiCanvas.rect(GuiRect.of(cx, box.cy() - 4.0F * u, 1.0F, 8.0F * u), 0.0F, GuiPalette.TEXT);
         }
      }

      GuiCanvas.text("СКМ по модулю - назначить бинд", box.x() + box.w() / 2.0F, box.bottom() + 16.0F * u, 6.4F * u,
         GuiColor.mulAlpha(GuiPalette.HINT, 0.7F), GuiCanvas.Align.CENTER, GuiCanvas.Weight.REGULAR);
   }
}
