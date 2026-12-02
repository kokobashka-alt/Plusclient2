package wtf.onetap.module.render;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import org.lwjgl.glfw.GLFW;
import wtf.onetap.Onetap;
import wtf.onetap.annotation.EventTarget;
import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.combat.AimUtil;
import wtf.onetap.combat.CombatTargetHolder;
import wtf.onetap.event.Render2DEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.module.combat.AimAssist;
import wtf.onetap.module.combat.KillAura;
import wtf.onetap.module.misc.ScoreboardHealth;
import wtf.onetap.render.ColorUtil;
import wtf.onetap.render.Draw2D;
import wtf.onetap.render.Fonts;
import wtf.onetap.render.PlayerFaceTexture;
import wtf.onetap.render.Render2D;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.ColorSetting;
import wtf.onetap.setting.FloatSetting;
import wtf.onetap.util.MinecraftAccess;

@ModuleInformation(
    name = "WexsideHud",
    description = "Watermark, Target HUD, Keybinds, Potions, Cooldowns, Staff List, Coordinates, TPS и Armor в стиле Wexside",
    category = Category.RENDER
)
public class WexsideHud extends Module {

    // Палитра Wexside HUD
    private static final int WEX_BG = ColorUtil.rgba(14, 15, 19, 225);
    private static final int WEX_SUB_BG = ColorUtil.rgba(22, 24, 30, 235);
    private static final int WEX_BORDER = ColorUtil.rgba(255, 255, 255, 28);
    private static final int WEX_SEPARATOR = ColorUtil.rgba(255, 255, 255, 36);
    private static final int WEX_LOGO = ColorUtil.rgba(198, 202, 208, 255);
    private static final int WEX_TEXT = ColorUtil.rgba(242, 244, 248, 255);
    private static final int WEX_MUTED = ColorUtil.rgba(162, 168, 180, 255);
    private static final int WEX_TRACK = ColorUtil.rgba(28, 30, 38, 255);
    private static final int WEX_RED = ColorUtil.rgba(255, 82, 82, 255);
    private static final int WEX_GREEN = ColorUtil.rgba(86, 245, 134, 255);
    private static final int WEX_YELLOW = ColorUtil.rgba(255, 214, 78, 255);

    private static final float RADIUS = 6.0F;
    private static final float PANEL_W = 126.0F;
    private static final float HEADER_H = 17.5F;
    private static final float ROW_H = 13.5F;
    private static final float ARR_H = 11.5F;
    private static final float ARR_SIZE = 8.0F;

    // Основные настройки HUD
    private final BooleanSetting wmOn = new BooleanSetting("Watermark", true).build();
    private final BooleanSetting wmShowUser = new BooleanSetting("Watermark: никнейм", true)
        .visibleWhen(() -> Boolean.TRUE.equals(this.wmOn.getValue()))
        .build();
    private final BooleanSetting wmShowFps = new BooleanSetting("Watermark: FPS", true)
        .visibleWhen(() -> Boolean.TRUE.equals(this.wmOn.getValue()))
        .build();
    private final BooleanSetting wmShowPing = new BooleanSetting("Watermark: Ping", true)
        .visibleWhen(() -> Boolean.TRUE.equals(this.wmOn.getValue()))
        .build();

    private final BooleanSetting thOn = new BooleanSetting("Target HUD", true).build();
    private final BooleanSetting thTest = new BooleanSetting("Target HUD: тест", false)
        .visibleWhen(() -> Boolean.TRUE.equals(this.thOn.getValue()))
        .build();

    private final BooleanSetting kbOn = new BooleanSetting("Keybinds", true).build();
    private final BooleanSetting poOn = new BooleanSetting("Potions", true).build();
    private final BooleanSetting cdOn = new BooleanSetting("Cooldowns", true).build();
    private final BooleanSetting svOn = new BooleanSetting("Staff List", true).build();
    private final BooleanSetting coordsOn = new BooleanSetting("Coordinates", true).build();
    private final BooleanSetting tpsOn = new BooleanSetting("TPS", true).build();
    private final BooleanSetting armorOn = new BooleanSetting("Armor HUD", true).build();
    private final BooleanSetting arrOn = new BooleanSetting("ArrayList", false).build();

    // Визуальные параметры стиля Wexside
    private final FloatSetting bgAlpha = new FloatSetting("Прозрачность фона", 0.88F, 0.25F, 1.0F, 0.05F).build();
    private final BooleanSetting outlineOn = new BooleanSetting("Обводка", true).build();
    private final BooleanSetting glowOn = new BooleanSetting("Свечение", true).build();

    private float alpha = 1.0F;
    private float dt;
    private float time;
    private float sw;
    private float sh;
    private long lastNs;
    private float curScale = 1.0F;
    private float curCx;
    private float curCy;
    private float curDy;

    // Оценка TPS по изменению игровых тиков
    private long lastWorldTick = -1L;
    private long lastTpsSampleNs = 0L;
    private float currentTps = 20.0F;

    private static boolean reflectionInit = false;
    private static Field aimAssistTriggerBotField;
    private static Field aimAssistTargetField;
    private static Field aimAssistReachField;
    private static Field aimAssistMaceField;
    private static Field aimAssistMaceDistField;
    private static Method combatHolderAimAssistGetter;
    private static Field moduleCollectionField;
    private static Method moduleKeyGetter;
    private static Field moduleKeyField;

    private final double[] cursorX = new double[1];
    private final double[] cursorY = new double[1];

    private static float clamp01(float v) {
        return v < 0.0F ? 0.0F : Math.min(v, 1.0F);
    }

    private static float easeOutBack(float t, float s) {
        t = clamp01(t);
        float u = t - 1.0F;
        return 1.0F + (s + 1.0F) * u * u * u + s * u * u;
    }

    private static float easeOutCubic(float t) {
        float u = 1.0F - clamp01(t);
        return 1.0F - u * u * u;
    }

    private float ap(float cur, float target, float speed) {
        float v = cur + (target - cur) * (1.0F - (float) Math.exp(-speed * this.dt));
        return Math.abs(target - v) < 0.0005F ? target : v;
    }

    private float lin(float cur, float target, float dur) {
        float st = this.dt / dur;
        return cur < target ? Math.min(target, cur + st) : Math.max(target, cur - st);
    }

    private float sx(float localX) {
        return this.curCx + (localX - this.curCx) * this.curScale;
    }

    private float sy(float localY) {
        return this.curCy + (localY - this.curCy) * this.curScale + this.curDy;
    }

    private float sLen(float v) {
        return v * this.curScale;
    }

    private static float ty(float center, float size) {
        return center - size * 0.52F;
    }

    private int applyAlpha(int c) {
        int a = Math.round(((c >>> 24) & 0xFF) * this.alpha);
        return (a << 24) | (c & 0xFFFFFF);
    }

    private static int accentColor1() {
        ColorSetting s = Onetap.THEME_MANAGER.getColorSetting();
        return s == null ? ColorUtil.rgba(130, 170, 255, 255) : s.getValue();
    }

    private static int accentColor2() {
        ColorSetting s = Onetap.THEME_MANAGER.getColorSetting2();
        return s == null ? ColorUtil.rgba(185, 145, 255, 255) : s.getValue();
    }

    private int accentFlow(float offset) {
        float wave = 0.5F + 0.5F * (float) Math.sin(this.time * 1.35F + offset);
        return ColorUtil.lerpColor(accentColor1(), accentColor2(), wave);
    }

    private int panelBgColor() {
        int baseAlpha = Math.round(255.0F * this.bgAlpha.getFloat());
        return ColorUtil.withAlpha(WEX_BG, baseAlpha);
    }

    private void fill(float x, float y, float w, float h, float r, int c) {
        if (w <= 0.0F || h <= 0.0F) return;
        Draw2D.roundedRect(this.sx(x), this.sy(y), this.sLen(w), this.sLen(h), this.sLen(r), this.applyAlpha(c));
    }

    private void drawWexBox(float x, float y, float w, float h, float r, float phaseOffset) {
        if (w <= 0.0F || h <= 0.0F) return;
        int accent = this.accentFlow(phaseOffset);

        if (Boolean.TRUE.equals(this.glowOn.getValue())) {
            int steps = 3;
            for (int i = steps; i >= 1; i--) {
                float frac = i / (float) steps;
                float sp = 8.5F * frac;
                float falloff = 1.0F - frac * 0.8F;
                int ga = Math.round(42.0F * falloff * falloff * this.alpha);
                if (ga > 2) {
                    Draw2D.roundedRect(
                        this.sx(x - sp),
                        this.sy(y - sp),
                        this.sLen(w + sp * 2.0F),
                        this.sLen(h + sp * 2.0F),
                        this.sLen(r + sp),
                        ColorUtil.withAlpha(accent, ga)
                    );
                }
            }
        }

        if (Boolean.TRUE.equals(this.outlineOn.getValue())) {
            float t = 0.75F;
            int borderCol = ColorUtil.lerpColor(WEX_BORDER, ColorUtil.withAlpha(accent, 95), 0.45F);
            Draw2D.roundedRect(
                this.sx(x - t),
                this.sy(y - t),
                this.sLen(w + t * 2.0F),
                this.sLen(h + t * 2.0F),
                this.sLen(r + t),
                this.applyAlpha(borderCol)
            );
        }

        this.fill(x, y, w, h, r, this.panelBgColor());
    }

    private float drawText(String s, float x, float y, float size, int c) {
        float scaledSize = this.sLen(size);
        if (scaledSize <= 0.5F) return 0.0F;
        Draw2D.drawStyledText(s, Fonts.SUPPLIER14, this.sx(x), this.sy(y), this.applyAlpha(c), scaledSize);
        return Draw2D.getTextWidth(s, Fonts.SUPPLIER14, size);
    }

    private static float textWidth(String s, float size) {
        return Draw2D.getTextWidth(s, Fonts.SUPPLIER14, size);
    }

    private record Row(String id, String label, String tag, int tagC, String value, int valC) {}

    private abstract class El {
        final float dfx, dfy;
        float fx, fy, x, y, w, h, vis;

        El(float dfx, float dfy) {
            this.dfx = this.fx = dfx;
            this.dfy = this.fy = dfy;
        }

        abstract boolean enabled();
        abstract boolean want(boolean chat);
        abstract void layout();
        abstract void draw();
        void hidden() {}
        float slideY(float k) { return 0.0F; }
    }

    // 1. Wexside Watermark (wexside | user | fps | ping)
    private final El watermark = new El(0.006F, 0.014F) {
        final List<String> segments = new ArrayList<>();

        @Override
        boolean enabled() {
            return Boolean.TRUE.equals(wmOn.getValue());
        }

        @Override
        boolean want(boolean chat) {
            return true;
        }

        @Override
        void layout() {
            Minecraft mc = MinecraftAccess.MINECRAFT;
            this.segments.clear();

            if (Boolean.TRUE.equals(wmShowUser.getValue()) && mc.getUser() != null) {
                String user = mc.getUser().getName();
                NameProtect np = Onetap.MODULE_MANAGER.get(NameProtect.class);
                if (np != null && np.isEnabled()) {
                    user = np.replaceInText(user);
                }
                this.segments.add(user);
            }
            if (Boolean.TRUE.equals(wmShowFps.getValue())) {
                this.segments.add(mc.getFps() + " fps");
            }
            if (Boolean.TRUE.equals(wmShowPing.getValue())) {
                this.segments.add(getPlayerPing(mc) + " ms");
            }

            float width = 6.0F + textWidth("wexside", 8.0F);
            for (String seg : this.segments) {
                width += 10.5F + textWidth(seg, 7.5F);
            }
            width += 6.0F;

            this.w = width;
            this.h = 16.0F;
        }

        @Override
        void draw() {
            drawWexBox(this.x, this.y, this.w, this.h, RADIUS, 0.0F);

            // Тонкая акцентная полоска слева (фирменный штрих Wexside)
            int accent = accentFlow(0.0F);
            fill(this.x + 2.0F, this.y + 3.5F, 1.5F, this.h - 7.0F, 0.75F, accent);

            float cx = this.x + 6.5F;
            float cy = this.y + this.h / 2.0F;
            cx += drawText("wexside", cx, ty(cy, 8.0F), 8.0F, WEX_LOGO);

            for (String seg : this.segments) {
                cx += 5.0F;
                fill(cx, this.y + 4.5F, 0.6F, this.h - 9.0F, 0.0F, WEX_SEPARATOR);
                cx += 5.5F;
                cx += drawText(seg, cx, ty(cy, 7.5F), 7.5F, WEX_TEXT);
            }
        }

        @Override
        float slideY(float k) {
            return -(1.0F - k) * 10.0F;
        }
    };

    private static int getPlayerPing(Minecraft mc) {
        if (mc.getConnection() != null && mc.player != null) {
            PlayerInfo info = mc.getConnection().getPlayerInfo(mc.player.getUUID());
            if (info != null) {
                return Math.max(0, info.getLatency());
            }
        }
        return 0;
    }

    // Базовый класс для списковых панелей Wexside (Keybinds, Potions, Cooldowns, Staff List)
    private static final class RowS {
        String label, tag, value;
        int tagC, valC;
        float t;
        boolean present;
    }

    private abstract class WexListPanel extends El {
        final String title;
        final Map<String, RowS> rows = new LinkedHashMap<>();
        List<Row> cur = List.of();

        WexListPanel(String title, float fx, float fy) {
            super(fx, fy);
            this.title = title;
        }

        abstract boolean on();
        abstract List<Row> collect();
        abstract Row preview();

        @Override
        boolean enabled() {
            return this.on();
        }

        @Override
        boolean want(boolean chat) {
            this.cur = this.collect();
            if (this.cur.isEmpty() && chat) {
                this.cur = List.of(this.preview());
            }
            if (this.cur.isEmpty()) {
                return false;
            }
            for (RowS r : this.rows.values()) {
                r.present = false;
            }
            for (Row r : this.cur) {
                RowS s = this.rows.computeIfAbsent(r.id, k -> new RowS());
                s.label = r.label;
                s.tag = r.tag;
                s.tagC = r.tagC;
                s.value = r.value;
                s.valC = r.valC;
                s.present = true;
            }
            return true;
        }

        @Override
        void hidden() {
            this.rows.clear();
        }

        @Override
        void layout() {
            float need = Math.max(PANEL_W, textWidth(this.title, 8.5F) + 24.0F);
            float sum = 0.0F;
            for (Iterator<RowS> it = this.rows.values().iterator(); it.hasNext(); ) {
                RowS r = it.next();
                r.t = lin(r.t, r.present ? 1.0F : 0.0F, 0.24F);
                if (!r.present && r.t <= 0.0F) {
                    it.remove();
                    continue;
                }
                float rowNeed = 7.0F + textWidth(r.label, 7.5F)
                    + (r.tag != null ? 4.0F + textWidth(r.tag, 7.5F) : 0.0F)
                    + 12.0F + textWidth(r.value, 7.5F) + 7.0F;
                need = Math.max(need, rowNeed);
                sum += ROW_H * easeOutCubic(r.t);
            }
            this.w = need;
            this.h = HEADER_H + sum + 3.5F;
        }

        @Override
        void draw() {
            drawWexBox(this.x, this.y, this.w, this.h, RADIUS, this.x * 0.008F);

            int accent = accentFlow(this.x * 0.008F);
            // Акцентная точка/индикатор слева от заголовка и тонкий разделитель под шапкой
            fill(this.x + 6.5F, this.y + (HEADER_H - 5.0F) / 2.0F, 2.0F, 5.0F, 1.0F, accent);
            drawText(this.title, this.x + 11.5F, ty(this.y + HEADER_H / 2.0F, 8.2F), 8.2F, WEX_TEXT);

            String countStr = String.valueOf(this.rows.size());
            drawText(
                countStr,
                this.x + this.w - 7.0F - textWidth(countStr, 7.2F),
                ty(this.y + HEADER_H / 2.0F, 7.2F),
                7.2F,
                WEX_MUTED
            );

            fill(this.x + 5.0F, this.y + HEADER_H - 0.5F, this.w - 10.0F, 0.6F, 0.0F, WEX_SEPARATOR);

            float ry = this.y + HEADER_H + 1.0F;
            float baseAlpha = alpha;
            for (RowS r : this.rows.values()) {
                float e = easeOutCubic(r.t);
                float rh = ROW_H * e;
                float c = ry + rh / 2.0F;
                if (e > 0.02F) {
                    alpha = baseAlpha * e;
                    float sl = (1.0F - e) * -6.0F;
                    float lx = this.x + 7.0F + sl;
                    float lw = drawText(r.label, lx, ty(c, 7.5F), 7.5F, WEX_TEXT);
                    if (r.tag != null) {
                        drawText(r.tag, lx + lw + 3.5F, ty(c, 7.5F), 7.5F, r.tagC);
                    }
                    drawText(
                        r.value,
                        this.x + this.w - 7.0F - textWidth(r.value, 7.5F) + sl,
                        ty(c, 7.5F),
                        7.5F,
                        r.valC
                    );
                    alpha = baseAlpha;
                }
                ry += rh;
            }
        }
    }

    // 2. Keybinds
    private final WexListPanel keybinds = new WexListPanel("Keybinds", 0.006F, 0.38F) {
        @Override
        boolean on() {
            return Boolean.TRUE.equals(kbOn.getValue());
        }

        @Override
        Row preview() {
            return new Row("p", "KillAura", null, 0, "[R]", WEX_MUTED);
        }

        @Override
        List<Row> collect() {
            List<Row> out = new ArrayList<>();
            for (Module mod : getAllModules()) {
                if (mod == WexsideHud.this) continue;
                int key = getModuleKey(mod);
                if (mod.isEnabled() && key > 0) {
                    out.add(new Row(mod.getName(), mod.getName(), null, 0, "[" + keyName(key) + "]", WEX_MUTED));
                }
            }
            return out;
        }
    };

    // 3. Potions (Effects)
    private final WexListPanel potions = new WexListPanel("Effects", 0.875F, 0.22F) {
        @Override
        boolean on() {
            return Boolean.TRUE.equals(poOn.getValue());
        }

        @Override
        Row preview() {
            return new Row("p", "Strength", "II", WEX_RED, "02:45", WEX_TEXT);
        }

        @Override
        List<Row> collect() {
            List<Row> out = new ArrayList<>();
            Minecraft mc = MinecraftAccess.MINECRAFT;
            if (mc.player == null) return out;
            for (MobEffectInstance e : mc.player.getActiveEffects()) {
                String name = e.getEffect().value().getDisplayName().getString();
                String tag = e.getAmplifier() > 0 ? String.valueOf(e.getAmplifier() + 1) : null;
                String val;
                if (e.isInfiniteDuration()) {
                    val = "**:**";
                } else {
                    int s = e.getDuration() / 20;
                    val = String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
                }
                int valCol = (!e.isInfiniteDuration() && e.getDuration() < 200) ? WEX_RED : WEX_TEXT;
                out.add(new Row(e.getDescriptionId(), name, tag, accentFlow(0.2F), val, valCol));
            }
            return out;
        }
    };

    // 4. Cooldowns
    private final Map<String, float[]> cdMap = new HashMap<>();
    private final WexListPanel cooldowns = new WexListPanel("Cooldowns", 0.50F, 0.02F) {
        @Override
        boolean on() {
            return Boolean.TRUE.equals(cdOn.getValue());
        }

        @Override
        Row preview() {
            return new Row("p", "Ender Pearl", null, 0, "14.2s", WEX_TEXT);
        }

        @Override
        List<Row> collect() {
            List<Row> out = new ArrayList<>();
            Minecraft mc = MinecraftAccess.MINECRAFT;
            if (mc.player == null) return out;
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < 10; i++) {
                ItemStack st = i < 9 ? mc.player.getInventory().getItem(i) : mc.player.getOffhandItem();
                if (st.isEmpty()) continue;
                String id = st.getItem().getDescriptionId();
                if (!seen.add(id)) continue;
                float p = mc.player.getCooldowns().getCooldownPercent(st, 0.0F);
                if (p <= 0.0F) {
                    cdMap.remove(id);
                    continue;
                }
                float[] s = cdMap.computeIfAbsent(id, k -> new float[]{p, 0.0F, time});
                float el = time - s[2];
                if (el > 0.05F) {
                    float rate = (s[0] - p) / el;
                    s[1] = s[1] == 0.0F ? rate : s[1] + (rate - s[1]) * 0.2F;
                    s[0] = p;
                    s[2] = time;
                }
                String val = s[1] > 0.001F
                    ? String.format(Locale.ROOT, "%.1fs", p / s[1])
                    : Math.round(p * 100.0F) + "%";
                out.add(new Row(id, st.getHoverName().getString(), null, 0, val, WEX_TEXT));
            }
            return out;
        }
    };

    // 5. Staff List
    private static final String[] STAFF_WORDS = {
        "admin", "moder", "helper", "owner", "curator", "staff", "dev", "support",
        "админ", "модер", "хелпер", "куратор", "стаж", "владел", "разработ", "саппорт"
    };
    private final WexListPanel staffList = new WexListPanel("Staff List", 0.006F, 0.55F) {
        @Override
        boolean on() {
            return Boolean.TRUE.equals(svOn.getValue());
        }

        @Override
        Row preview() {
            return new Row("p", "Moderator", null, 0, "Near", WEX_GREEN);
        }

        @Override
        List<Row> collect() {
            List<Row> out = new ArrayList<>();
            Minecraft mc = MinecraftAccess.MINECRAFT;
            if (mc.getConnection() == null || mc.level == null) return out;
            for (PlayerInfo e : mc.getConnection().getOnlinePlayers()) {
                String name = e.getProfile().name();
                if (mc.player != null && name.equals(mc.player.getGameProfile().name())) continue;
                PlayerTeam t = mc.level.getScoreboard().getPlayersTeam(name);
                String tag = (t == null ? "" : t.getPlayerPrefix().getString())
                    + (e.getTabListDisplayName() == null ? "" : e.getTabListDisplayName().getString());
                tag = tag.toLowerCase(Locale.ROOT);
                boolean isStaff = false;
                for (String wd : STAFF_WORDS) {
                    if (tag.contains(wd)) {
                        isStaff = true;
                        break;
                    }
                }
                if (!isStaff) continue;
                boolean near = mc.level.getPlayerByUUID(e.getProfile().id()) != null;
                out.add(new Row(name, name, null, 0, near ? "Near" : "Online", near ? WEX_GREEN : WEX_YELLOW));
            }
            return out;
        }
    };

    // 6. Target HUD
    private final El targetHud = new El(0.50F, 0.62F) {
        LivingEntity target;
        float lastSeen = -100.0F;
        float hpShown = 1.0F;
        float hpTrail = 1.0F;
        String name = "Player";
        String hpText = "20.0 HP";
        String distText = "0.0m";
        float frac = 1.0F;
        Player skinPlayer;
        String headLetter;
        float hurtRatio;

        @Override
        boolean enabled() {
            return Boolean.TRUE.equals(thOn.getValue());
        }

        @Override
        boolean want(boolean chat) {
            Minecraft mc = MinecraftAccess.MINECRAFT;
            if (mc.player == null) return false;

            LivingEntity found = findCombatOrCrosshairTarget();
            if (found != null && found.isAlive()) {
                this.target = found;
                this.lastSeen = time;
            }
            if (this.target != null && this.target.isAlive() && time - this.lastSeen < 1.5F) {
                this.snapshot(this.target);
                return true;
            }
            if (chat || Boolean.TRUE.equals(thTest.getValue())) {
                this.snapshot(mc.player);
                return true;
            }
            return false;
        }

        void snapshot(LivingEntity le) {
            Minecraft mc = MinecraftAccess.MINECRAFT;
            String rawName = le.getName().getString();
            NameProtect np = Onetap.MODULE_MANAGER.get(NameProtect.class);
            this.name = (np != null && np.isEnabled()) ? np.replaceInText(rawName) : rawName;

            ScoreboardHealth sbh = Onetap.MODULE_MANAGER.get(ScoreboardHealth.class);
            boolean useSb = le instanceof Player && sbh != null && sbh.isEnabled();
            float baseHp = useSb ? sbh.m_0_float(le) : le.getHealth();
            float hp = Math.max(0.0F, baseHp) + le.getAbsorptionAmount();
            float maxHp = Math.max(1.0F, useSb ? Math.min(le.getMaxHealth(), 20.0F) : le.getMaxHealth());

            this.hpText = String.format(Locale.ROOT, "%.1f HP", hp);
            float dist = mc.player != null ? mc.player.distanceTo(le) : 0.0F;
            this.distText = String.format(Locale.ROOT, "%.1fm", dist);
            this.frac = clamp01(Math.max(0.0F, baseHp) / maxHp);
            this.hurtRatio = le.hurtTime / 10.0F;

            if (le instanceof Player pl) {
                this.skinPlayer = pl;
                this.headLetter = null;
            } else {
                this.skinPlayer = null;
                this.headLetter = this.name.isEmpty() ? "?" : this.name.substring(0, 1).toUpperCase(Locale.ROOT);
            }
        }

        @Override
        void layout() {
            float nameW = textWidth(this.name, 9.0F);
            float subW = textWidth(this.hpText + "  " + this.distText, 7.5F);
            this.w = Math.max(128.0F, 42.0F + Math.max(nameW, subW) + 10.0F);
            this.h = 42.0F;
            this.hpShown = ap(this.hpShown, this.frac, 11.0F);
            this.hpTrail = ap(this.hpTrail, this.frac, 3.2F);
        }

        @Override
        void draw() {
            drawWexBox(this.x, this.y, this.w, this.h, RADIUS, this.x * 0.01F);

            float hs = 30.0F;
            float hx = this.x + 6.0F;
            float hy = this.y + (this.h - hs) / 2.0F;

            fill(hx - 0.5F, hy - 0.5F, hs + 1.0F, hs + 1.0F, 6.0F, WEX_SUB_BG);
            if (this.headLetter != null) {
                float lw = textWidth(this.headLetter, 13.5F);
                drawText(this.headLetter, hx + (hs - lw) / 2.0F, ty(hy + hs / 2.0F, 13.5F), 13.5F, WEX_TEXT);
            } else if (this.skinPlayer != null) {
                GpuTextureView face = PlayerFaceTexture.getFace(this.skinPlayer);
                if (face != null) {
                    int tint = ColorUtil.rgba(
                        255,
                        (int) (255.0F * (1.0F - this.hurtRatio * 0.85F)),
                        (int) (255.0F * (1.0F - this.hurtRatio * 0.85F)),
                        Math.round(255.0F * alpha)
                    );
                    Draw2D.m_4(sx(hx), sy(hy), sLen(hs), sLen(hs), sLen(5.5F), tint, face);
                }
            }

            float tx = this.x + 41.0F;
            float contentW = this.w - 47.0F;

            Render2D.pushScissor(sx(tx), sy(this.y), sLen(contentW), sLen(this.h));
            drawText(this.name, tx, this.y + 6.0F, 9.0F, WEX_TEXT);
            Render2D.popScissor();

            drawText(this.hpText, tx, this.y + 18.0F, 7.5F, WEX_MUTED);
            float dw = textWidth(this.distText, 7.5F);
            drawText(this.distText, this.x + this.w - 6.0F - dw, this.y + 18.0F, 7.5F, WEX_MUTED);

            // Полоса HP в стиле Wexside
            float bx = tx;
            float by = this.y + 29.0F;
            float bw = contentW;
            float bh = 6.5F;
            fill(bx, by, bw, bh, 3.25F, WEX_TRACK);
            if (this.hpTrail > this.hpShown) {
                fill(bx, by, Math.max(bh, bw * this.hpTrail), bh, 3.25F, ColorUtil.rgba(255, 255, 255, 95));
            }
            int barCol = ColorUtil.lerpColor(accentColor1(), accentColor2(), 0.5F + 0.5F * (float) Math.sin(time * 1.6F));
            fill(bx, by, Math.max(bh, bw * this.hpShown), bh, 3.25F, barCol);
        }
    };


     // 7. Coordinates
    private final El coordinates = new El(0.006F, 0.055F) {
        String text = "XYZ: 0, 64, 0";

        @Override
        boolean enabled() {
            return Boolean.TRUE.equals(coordsOn.getValue());
        }

        @Override
        boolean want(boolean chat) {
            return MinecraftAccess.MINECRAFT.player != null;
        }

        @Override
        void layout() {
            Minecraft mc = MinecraftAccess.MINECRAFT;
            if (mc.player != null) {
                int px = (int) Math.floor(mc.player.getX());
                int py = (int) Math.floor(mc.player.getY());
                int pz = (int) Math.floor(mc.player.getZ());
                this.text = "XYZ: " + px + ", " + py + ", " + pz;
            }
            this.w = 13.0F + textWidth(this.text, 7.5F) + 6.5F;
            this.h = 15.0F;
        }

        @Override
        void draw() {
            drawWexBox(this.x, this.y, this.w, this.h, RADIUS, 0.4F);
            fill(this.x + 5.5F, this.y + (this.h - 4.5F) / 2.0F, 2.0F, 4.5F, 1.0F, accentFlow(0.4F));
            drawText(this.text, this.x + 11.0F, ty(this.y + this.h / 2.0F, 7.5F), 7.5F, WEX_TEXT);
        }
    };

    // 8. TPS
    private final El tpsWidget = new El(0.115F, 0.055F) {
        String text = "20.0 TPS";

        @Override
        boolean enabled() {
            return Boolean.TRUE.equals(tpsOn.getValue());
        }

        @Override
        boolean want(boolean chat) {
            return true;
        }

        @Override
        void layout() {
            this.text = String.format(Locale.ROOT, "%.1f TPS", currentTps);
            this.w = 13.0F + textWidth(this.text, 7.5F) + 6.5F;
            this.h = 15.0F;
        }

        @Override
        void draw() {
            drawWexBox(this.x, this.y, this.w, this.h, RADIUS, 0.8F);
            int col = currentTps >= 18.0F ? WEX_GREEN : (currentTps >= 13.0F ? WEX_YELLOW : WEX_RED);
            fill(this.x + 5.5F, this.y + (this.h - 4.5F) / 2.0F, 2.0F, 4.5F, 1.0F, col);
            drawText(this.text, this.x + 11.0F, ty(this.y + this.h / 2.0F, 7.5F), 7.5F, WEX_TEXT);
        }
    };

    // 9. Armor HUD (4 слота как в Wexside HudItemSlot)
    private final El armorHud = new El(0.50F, 0.84F) {
        final List<ItemStack> armorItems = new ArrayList<>(4);

        @Override
        boolean enabled() {
            return Boolean.TRUE.equals(armorOn.getValue());
        }

        @Override
        boolean want(boolean chat) {
            Minecraft mc = MinecraftAccess.MINECRAFT;
            if (mc.player == null) return false;
            this.armorItems.clear();
            boolean hasAny = false;
            for (int slot = 39; slot >= 36; slot--) {
                ItemStack st = mc.player.getInventory().getItem(slot);
                this.armorItems.add(st);
                if (!st.isEmpty()) hasAny = true;
            }
            return hasAny || chat;
        }

        @Override
        void layout() {
            this.w = 4 * 20.0F + 3 * 2.5F;
            this.h = 20.0F;
        }

        @Override
        void draw() {
            float slotW = 20.0F;
            float gap = 2.5F;
            for (int i = 0; i < 4; i++) {
                float sxPos = this.x + i * (slotW + gap);
                drawWexBox(sxPos, this.y, slotW, this.h, 5.5F, i * 0.25F);

                ItemStack st = i < this.armorItems.size() ? this.armorItems.get(i) : ItemStack.EMPTY;
                if (!st.isEmpty() && st.isDamageableItem()) {
                    int maxD = Math.max(1, st.getMaxDamage());
                    float frac = clamp01((maxD - st.getDamageValue()) / (float) maxD);
                    int pct = Math.round(frac * 100.0F);
                    int col = frac > 0.5F ? WEX_GREEN : (frac > 0.25F ? WEX_YELLOW : WEX_RED);

                    String label = pct + "%";
                    float lw = textWidth(label, 6.5F);
                    drawText(label, sxPos + (slotW - lw) / 2.0F, ty(this.y + 8.0F, 6.5F), 6.5F, WEX_TEXT);

                    float bw = slotW - 5.0F;
                    fill(sxPos + 2.5F, this.y + 14.5F, bw, 2.2F, 1.1F, WEX_TRACK);
                    fill(sxPos + 2.5F, this.y + 14.5F, Math.max(2.2F, bw * frac), 2.2F, 1.1F, col);
                } else {
                    String empty = "-";
                    float ew = textWidth(empty, 7.0F);
                    drawText(empty, sxPos + (slotW - ew) / 2.0F, ty(this.y + this.h / 2.0F, 7.0F), 7.0F, WEX_MUTED);
                }
            }
        }
    };

    private final El[] elements = {
        this.watermark,
        this.coordinates,
        this.tpsWidget,
        this.keybinds,
        this.potions,
        this.cooldowns,
        this.staffList,
        this.targetHud,
        this.armorHud
    };

    // 10. ArrayList в стиле Wexside
    private static final class AE {
        final Module mod;
        float t;
        boolean present;
        String name;
        float w;

        AE(Module m) {
            this.mod = m;
        }
    }

    private final List<AE> arr = new ArrayList<>();
    private float arrFx = 0.994F;
    private float arrFy = 0.014F;
    private float arrBx, arrBy, arrBw, arrBh, arrGx, arrGy;
    private boolean arrDrag, chatNow;

    private void drawArrayList() {
        for (AE a : this.arr) {
            a.present = false;
        }
        if (this.isEnabled() && Boolean.TRUE.equals(this.arrOn.getValue())) {
            for (Module mod : getAllModules()) {
                if (!mod.isEnabled() || mod == this) continue;
                AE found = null;
                for (AE a : this.arr) {
                    if (a.mod == mod) {
                        found = a;
                        break;
                    }
                }
                if (found == null) {
                    found = new AE(mod);
                    this.arr.add(found);
                }
                found.present = true;
                found.name = mod.getName();
            }
        }
        for (Iterator<AE> it = this.arr.iterator(); it.hasNext(); ) {
            AE a = it.next();
            a.t = this.lin(a.t, a.present ? 1.0F : 0.0F, 0.25F);
            if (!a.present && a.t <= 0.0F) {
                it.remove();
                continue;
            }
            a.w = textWidth(a.name, ARR_SIZE) + 10.0F;
        }
        if (this.arr.isEmpty()) return;
        this.arr.sort((p, q) -> Float.compare(q.w, p.w));

        int n = this.arr.size();
        float[] ys = new float[n];
        float[] hs = new float[n];
        float y = 0.0F;
        for (int i = 0; i < n; i++) {
            ys[i] = y;
            hs[i] = ARR_H * easeOutCubic(this.arr.get(i).t);
            y += hs[i];
        }
        float total = y;
        float maxW = 0.0F;
        for (AE a : this.arr) {
            maxW = Math.max(maxW, a.w);
        }
        float ax = Math.max(0.0F, Math.min(this.sw, this.arrFx * this.sw));
        boolean left = ax < this.sw / 2.0F;
        float top = Math.max(0.0F, Math.min(this.sh - total, this.arrFy * this.sh));
        this.arrBx = left ? ax : ax - maxW;
        this.arrBy = top;
        this.arrBw = maxW;
        this.arrBh = total;

        int c1 = accentColor1();
        int c2 = accentColor2();
        int bgCol = this.panelBgColor();

        for (int i = 0; i < n; i++) {
            AE a = this.arr.get(i);
            float e = easeOutCubic(a.t);
            if (hs[i] < 0.3F) continue;
            float rx = left ? ax : ax - a.w;
            float ry = top + ys[i];
            int col = ColorUtil.lerpColor(c1, c2, clamp01(ys[i] / Math.max(60.0F, total)));

            Draw2D.roundedRect(rx, ry, a.w, hs[i] + 0.5F, 2.0F, ColorUtil.withAlpha(bgCol, Math.round(((bgCol >>> 24) & 0xFF) * e)));
            float barX = left ? rx : rx + a.w - 1.5F;
            Draw2D.roundedRect(barX, ry + 1.5F, 1.5F, Math.max(0.0F, hs[i] - 3.0F), 0.75F, ColorUtil.withAlpha(col, Math.round(255.0F * e)));

            if (e >= 0.35F) {
                int ta = Math.round(255.0F * clamp01((e - 0.35F) / 0.65F));
                Draw2D.drawStyledText(
                    a.name,
                    Fonts.SUPPLIER14,
                    rx + (left ? 5.0F : 4.0F),
                    ty(ry + hs[i] / 2.0F, ARR_SIZE),
                    ColorUtil.withAlpha(WEX_TEXT, ta),
                    ARR_SIZE
                );
            }
        }
    }

    private void arrHighlight() {
        if (!this.chatNow || this.arrBw <= 0.0F || this.arr.isEmpty()) return;
        float mx = this.mouseX();
        float my = this.mouseY();
        if (!this.arrDrag && !(mx >= this.arrBx && mx < this.arrBx + this.arrBw && my >= this.arrBy && my < this.arrBy + this.arrBh)) {
            return;
        }
        int col = this.arrDrag ? ColorUtil.rgba(255, 255, 255, 204) : ColorUtil.rgba(255, 255, 255, 85);
        Draw2D.roundedRect(this.arrBx - 2.0F, this.arrBy - 2.0F, this.arrBw + 4.0F, this.arrBh + 4.0F, 4.0F, ColorUtil.withAlpha(col, 35));
    }

    private El dragEl;
    private float gx, gy;
    private boolean wasDown;

    private void handleDrag(boolean chat) {
        if (!chat) {
            this.dragEl = null;
            this.arrDrag = false;
            this.wasDown = false;
            return;
        }
        float mx = this.mouseX();
        float my = this.mouseY();
        long ctxHandle = GLFW.glfwGetCurrentContext();
        boolean down = ctxHandle != 0L && GLFW.glfwGetMouseButton(ctxHandle, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;

        if (down && !this.wasDown && !this.arr.isEmpty() && this.arrBw > 0.0F
            && mx >= this.arrBx && mx < this.arrBx + this.arrBw && my >= this.arrBy && my < this.arrBy + this.arrBh) {
            this.arrDrag = true;
            this.arrGx = mx - this.arrFx * this.sw;
            this.arrGy = my - this.arrBy;
        }
        if (this.arrDrag) {
            if (!down) {
                this.arrDrag = false;
            } else {
                this.arrFx = clamp01((mx - this.arrGx) / this.sw);
                this.arrFy = clamp01((my - this.arrGy) / this.sh);
            }
            this.wasDown = down;
            return;
        }
        if (down && !this.wasDown) {
            for (int i = this.elements.length - 1; i >= 0; i--) {
                El e = this.elements[i];
                if (e.vis > 0.5F && mx >= e.x && mx < e.x + e.w && my >= e.y && my < e.y + e.h) {
                    this.dragEl = e;
                    this.gx = mx - e.x;
                    this.gy = my - e.y;
                    break;
                }
            }
        }
        if (!down) {
            this.dragEl = null;
        }
        if (this.dragEl != null) {
            float nx = Math.max(0.0F, Math.min(this.sw - this.dragEl.w, mx - this.gx));
            float ny = Math.max(0.0F, Math.min(this.sh - this.dragEl.h, my - this.gy));
            this.dragEl.fx = nx / this.sw;
            this.dragEl.fy = ny / this.sh;
        }
        this.wasDown = down;
    }

    private void updateCursor() {
        long ctxHandle = GLFW.glfwGetCurrentContext();
        if (ctxHandle != 0L) {
            GLFW.glfwGetCursorPos(ctxHandle, this.cursorX, this.cursorY);
        }
    }

    private float mouseX() {
        int winW = Math.max(1, MinecraftAccess.MINECRAFT.getWindow().getWidth());
        return (float) (this.cursorX[0] * this.sw / winW);
    }

    private float mouseY() {
        int winH = Math.max(1, MinecraftAccess.MINECRAFT.getWindow().getHeight());
        return (float) (this.cursorY[0] * this.sh / winH);
    }

    private boolean hovered(El e) {
        float mx = this.mouseX();
        float my = this.mouseY();
        return mx >= e.x && mx < e.x + e.w && my >= e.y && my < e.y + e.h;
    }

    private void updateTpsEstimate(Minecraft mc, long nowNs) {
        if (mc.level == null) {
            this.lastWorldTick = -1L;
            this.lastTpsSampleNs = 0L;
            this.currentTps = 20.0F;
            return;
        }
        long tick = mc.level.getGameTime();
        if (this.lastWorldTick < 0L || tick < this.lastWorldTick) {
            this.lastWorldTick = tick;
            this.lastTpsSampleNs = nowNs;
            return;
        }
        long dtTicks = tick - this.lastWorldTick;
        long dtNs = nowNs - this.lastTpsSampleNs;
        if (dtTicks >= 10L && dtNs > 100_000_000L) {
            float measured = Math.min(20.0F, Math.max(0.0F, (dtTicks * 1.0E9F) / dtNs));
            this.currentTps += (measured - this.currentTps) * 0.35F;
            this.lastWorldTick = tick;
            this.lastTpsSampleNs = nowNs;
        }
    }

    private static String keyName(int key) {
        try {
            return InputConstants.Type.KEYSYM.getOrCreate(key).getDisplayName().getString().toUpperCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return "?";
        }
    }

    private static LivingEntity findCombatOrCrosshairTarget() {
        Minecraft mc = MinecraftAccess.MINECRAFT;
        if (mc.player == null || mc.level == null) return null;

        KillAura ka = Onetap.MODULE_MANAGER.get(KillAura.class);
        if (ka != null && ka.isEnabled() && ka.getLivingEntity2() != null && ka.getLivingEntity2().isAlive()) {
            return ka.getLivingEntity2();
        }

        initReflectionOnce();
        AimAssist aa = Onetap.MODULE_MANAGER.get(AimAssist.class);
        if (aa != null && aa.isEnabled() && isAimAssistTriggerBotEnabled(aa)) {
            LivingEntity locked = getAimAssistTarget(aa);
            if (isValidTarget(locked)) return locked;
            double reach = getAimAssistReach(aa);
            LivingEntity looked = findEntityUnderCrosshair(reach);
            if (isValidTarget(looked)) return looked;
        }

        if (mc.crosshairPickEntity instanceof LivingEntity le && le.isAlive()) {
            return le;
        }
        return null;
    }

    private static boolean isValidTarget(LivingEntity e) {
        Minecraft mc = MinecraftAccess.MINECRAFT;
        return e != null && e.isAlive() && !e.isRemoved() && mc.player != null && e.getId() != mc.player.getId();
    }

    private static LivingEntity findEntityUnderCrosshair(double maxReach) {
        Minecraft mc = MinecraftAccess.MINECRAFT;
        if (mc.player == null || mc.level == null || maxReach <= 0.0) return null;
        Vec3 eye = mc.player.getEyePosition();
        AABB box = mc.player.getBoundingBox().inflate(maxReach + 1.5);
        LivingEntity closest = null;
        double bestSq = maxReach * maxReach + 1.0;
        for (Entity entity : mc.level.getEntities(mc.player, box, e -> e.isPickable() && !e.isSpectator())) {
            if (!(entity instanceof LivingEntity living) || !living.isAlive()) continue;
            if (!AimUtil.isLookingAtEntity(living, null, maxReach)) continue;
            double dSq = living.getBoundingBox().distanceToSqr(eye);
            if (dSq < bestSq) {
                bestSq = dSq;
                closest = living;
            }
        }
        return closest;
    }

    private static void initReflectionOnce() {
        if (reflectionInit) return;
        reflectionInit = true;
        try { aimAssistTriggerBotField = AimAssist.class.getDeclaredField("triggerBot"); aimAssistTriggerBotField.setAccessible(true); } catch (Throwable ignored) {}
        try { aimAssistTargetField = AimAssist.class.getDeclaredField("target"); aimAssistTargetField.setAccessible(true); } catch (Throwable ignored) {}
        try { aimAssistReachField = AimAssist.class.getDeclaredField("reach"); aimAssistReachField.setAccessible(true); } catch (Throwable ignored) {}
        try { aimAssistMaceField = AimAssist.class.getDeclaredField("mace"); aimAssistMaceField.setAccessible(true); } catch (Throwable ignored) {}
        try { aimAssistMaceDistField = AimAssist.class.getDeclaredField("maceDistance"); aimAssistMaceDistField.setAccessible(true); } catch (Throwable ignored) {}
        for (Method m : CombatTargetHolder.class.getDeclaredMethods()) {
            if (m.getParameterCount() == 0 && LivingEntity.class.isAssignableFrom(m.getReturnType())
                && m.getName().toLowerCase(Locale.ROOT).contains("aimassist")) {
                m.setAccessible(true);
                combatHolderAimAssistGetter = m;
                break;
            }
        }
        for (Field f : Onetap.MODULE_MANAGER.getClass().getDeclaredFields()) {
            if (Collection.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                moduleCollectionField = f;
                break;
            }
        }
        for (Method m : Module.class.getDeclaredMethods()) {
            if (m.getParameterCount() == 0 && m.getReturnType() == int.class) {
                String n = m.getName().toLowerCase(Locale.ROOT);
                if (n.contains("key") || n.contains("bind")) {
                    m.setAccessible(true);
                    moduleKeyGetter = m;
                    break;
                }
            }
        }
        if (moduleKeyGetter == null) {
            for (Field f : Module.class.getDeclaredFields()) {
                if (f.getType() == int.class) {
                    f.setAccessible(true);
                    moduleKeyField = f;
                    break;
                }
            }
        }
    }

    private static boolean isAimAssistTriggerBotEnabled(AimAssist aa) {
        if (aimAssistTriggerBotField == null) return false;
        try {
            if (aimAssistTriggerBotField.get(aa) instanceof BooleanSetting bs) {
                return Boolean.TRUE.equals(bs.getValue());
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static LivingEntity getAimAssistTarget(AimAssist aa) {
        if (combatHolderAimAssistGetter != null) {
            try {
                if (combatHolderAimAssistGetter.invoke(null) instanceof LivingEntity le) return le;
            } catch (Throwable ignored) {}
        }
        if (aimAssistTargetField != null) {
            try {
                if (aimAssistTargetField.get(aa) instanceof LivingEntity le) return le;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static double getAimAssistReach(AimAssist aa) {
        double reach = 4.5;
        Minecraft mc = MinecraftAccess.MINECRAFT;
        try {
            if (aimAssistReachField != null && aimAssistReachField.get(aa) instanceof FloatSetting fs) {
                reach = fs.getFloat();
            }
            if (aimAssistMaceField != null && aimAssistMaceField.get(aa) instanceof BooleanSetting bs
                && Boolean.TRUE.equals(bs.getValue()) && mc.player != null
                && mc.player.getMainHandItem().getItem() instanceof MaceItem
                && aimAssistMaceDistField != null && aimAssistMaceDistField.get(aa) instanceof FloatSetting mfs) {
                return mfs.getFloat();
            }
        } catch (Throwable ignored) {}
        return reach;
    }

    private static List<Module> getAllModules() {
        initReflectionOnce();
        List<Module> list = new ArrayList<>();
        if (moduleCollectionField == null) return list;
        try {
            if (moduleCollectionField.get(Onetap.MODULE_MANAGER) instanceof Collection<?> col) {
                for (Object o : col) {
                    if (o instanceof Module m) list.add(m);
                }
            }
        } catch (Throwable ignored) {}
        return list;
    }

    private static int getModuleKey(Module mod) {
        initReflectionOnce();
        try {
            if (moduleKeyGetter != null) return (int) moduleKeyGetter.invoke(mod);
            if (moduleKeyField != null) return moduleKeyField.getInt(mod);
        } catch (Throwable ignored) {}
        return -1;
    }

    private static boolean hideGuiChecked = false;
    private static Field hideGuiField;
    private static Method hideGuiMethod;

    private static boolean isGuiHidden(Minecraft mc) {
        if (mc.options == null) return false;
        if (!hideGuiChecked) {
            hideGuiChecked = true;
            Class<?> cls = mc.options.getClass();
            for (String name : new String[]{"hideGui", "isHideGui"}) {
                try {
                    Method m = cls.getMethod(name);
                    if (m.getReturnType() == boolean.class) {
                        hideGuiMethod = m;
                        break;
                    }
                } catch (Throwable ignored) {}
            }
            if (hideGuiMethod == null) {
                for (Field f : cls.getDeclaredFields()) {
                    if (f.getType() == boolean.class && f.getName().toLowerCase(Locale.ROOT).contains("hidegui")) {
                        f.setAccessible(true);
                        hideGuiField = f;
                        break;
                    }
                }
            }
        }
        try {
            if (hideGuiMethod != null) return (boolean) hideGuiMethod.invoke(mc.options);
            if (hideGuiField != null) return hideGuiField.getBoolean(mc.options);
        } catch (Throwable ignored) {}
        return false;
    }

    @EventTarget
    private void onRender2D(Render2DEvent event) {
        Minecraft mc = MinecraftAccess.MINECRAFT;
        if (!this.isEnabled() || mc.player == null || mc.level == null || isGuiHidden(mc)) {
            return;
        }

        long now = System.nanoTime();
        this.dt = this.lastNs == 0L ? 0.016F : Math.min(0.05F, (now - this.lastNs) / 1.0E9F);
        this.lastNs = now;
        this.time += this.dt;
        this.updateTpsEstimate(mc, now);

        this.sw = mc.getWindow().getGuiScaledWidth();
        this.sh = mc.getWindow().getGuiScaledHeight();
        this.alpha = 1.0F;
        this.curScale = 1.0F;
        this.curDy = 0.0F;

        boolean chat = mc.gui != null && mc.gui.screen() instanceof ChatScreen;
        if (chat) {
            this.updateCursor();
        }
        this.handleDrag(chat);
        this.chatNow = chat;

        this.drawArrayList();
        this.arrHighlight();

        for (El e : this.elements) {
            boolean show = this.isEnabled() && e.enabled() && e.want(chat);
            e.vis = this.lin(e.vis, show ? 1.0F : 0.0F, show ? 0.45F : 0.22F);
            if (e.vis <= 0.0F) {
                e.hidden();
                continue;
            }
            e.layout();
            e.x = Math.max(0.0F, Math.min(this.sw - e.w, e.fx * this.sw));
            e.y = Math.max(0.0F, Math.min(this.sh - e.h, e.fy * this.sh));

            float k = show ? easeOutBack(e.vis, 1.5F) : e.vis * e.vis;
            this.curScale = 0.78F + 0.22F * k;
            this.curDy = e.slideY(k);
            this.curCx = e.x + e.w / 2.0F;
            this.curCy = e.y + e.h / 2.0F;
            this.alpha = clamp01(e.vis * 2.5F);

            e.draw();

            if (chat && (e == this.dragEl || this.hovered(e))) {
                float a0 = this.alpha;
                float t = 0.85F;
                int hl = e == this.dragEl ? ColorUtil.rgba(255, 255, 255, 204) : ColorUtil.rgba(255, 255, 255, 85);
                Draw2D.roundedRect(
                    this.sx(e.x - 2.0F - t),
                    this.sy(e.y - 2.0F - t),
                    this.sLen(e.w + 4.0F + t * 2.0F),
                    this.sLen(e.h + 4.0F + t * 2.0F),
                    this.sLen(RADIUS + 2.0F + t),
                    this.applyAlpha(hl)
                );
                this.alpha = a0;
            }
        }

        this.curScale = 1.0F;
        this.curDy = 0.0F;
        this.alpha = 1.0F;
    }
}
