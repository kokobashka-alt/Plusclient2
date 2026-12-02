package wtf.onetap.module.render;

import com.mojang.blaze3d.systems.RenderSystem;
import java.awt.Color;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gl.ShaderProgramKeys;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.PotionContentsComponent;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffect;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffectUtil;
import net.minecraft.entity.player.ItemCooldownManager;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.potion.Potions;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.MathHelper;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFW;
import wtf.onetap.event.EventTarget;
import wtf.onetap.event.Render2DEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.ColorSetting;

/**
 * DebudaHud — ported from Debuda Client (1.21.4) for Moonward / wtf.onetap.
 * Includes Watermark, TargetHud (with absorption & damage physics particles),
 * TargetCooldowns, Potions, HotKeys, Cooldowns, Armor, Coords, BPS,
 * stacked Notifications, and interactive ChatScreen drag-and-drop with snapping.
 */
public class DebudaHud extends Module {

    private static final MinecraftClient MC = MinecraftClient.getInstance();

    // Debuda tactical palette constants (from O0000OO00OO0O0O & O000000OOOOOO0)
    private static final int DEFAULT_ACCENT = 0xFFB061F5; // -5217803
    private static final int HUD_BG = 0xF00B0B12;         // -267711982
    private static final int HUD_RIM = 0x1BFFFFFF;        // 452984831
    private static final int HUD_TRACK = 0x18FFFFFF;      // 419430399
    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int ABSORPTION_GOLD = 0xFFFFD24A; // -11702
    private static final int WARNING_RED = 0xFFFF4C4C;     // -46004

    // Settings
    public final BooleanSetting watermark = new BooleanSetting("Watermark", true);
    public final BooleanSetting targetHud = new BooleanSetting("TargetHud", true);
    public final BooleanSetting targetCooldowns = new BooleanSetting("TargetCooldowns", true);
    public final BooleanSetting potions = new BooleanSetting("Potions", true);
    public final BooleanSetting hotKeys = new BooleanSetting("HotKeys", true);
    public final BooleanSetting cooldowns = new BooleanSetting("Cooldowns", true);
    public final BooleanSetting armor = new BooleanSetting("Armor", true);
    public final BooleanSetting coords = new BooleanSetting("Coords", true);
    public final BooleanSetting bps = new BooleanSetting("BPS", true);
    public final BooleanSetting notifications = new BooleanSetting("Notifications", true);
    public final BooleanSetting moduleToggleNotify = new BooleanSetting("ModuleNotify", true);
    public final BooleanSetting glow = new BooleanSetting("Glow", true);
    public final BooleanSetting rainbow = new BooleanSetting("Rainbow", false);
    public final ColorSetting accentColor = new ColorSetting("AccentColor", new Color(176, 97, 245));

    // Draggable HUD widgets
    private final List<HudWidget> widgets = new ArrayList<>();
    private final WatermarkWidget watermarkWidget = new WatermarkWidget();
    private final TargetHudWidget targetHudWidget = new TargetHudWidget();
    private final PotionsWidget potionsWidget = new PotionsWidget();
    private final HotKeysWidget hotKeysWidget = new HotKeysWidget();
    private final CooldownsWidget cooldownsWidget = new CooldownsWidget();
    private final ArmorWidget armorWidget = new ArmorWidget();
    private final CoordsWidget coordsWidget = new CoordsWidget();
    private final BpsWidget bpsWidget = new BpsWidget();
    private final NotificationsWidget notificationsWidget = new NotificationsWidget();

    private HudWidget draggingWidget = null;
    private int dragOffsetX = 0;
    private int dragOffsetY = 0;
    private boolean wasMouseDown = false;

    // Notifications queue
    private static final List<ToastNotification> ACTIVE_NOTIFICATIONS = new CopyOnWriteArrayList<>();
    private final Map<String, Boolean> lastModuleStates = new HashMap<>();

    // Target consumable cooldown tracker (for TargetCooldowns)
    private static final Map<UUID, Map<TrackedConsumable, Long>> TARGET_COOLDOWNS = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> lastUsingTicks = new HashMap<>();
    private final Map<UUID, Item> lastUsingItem = new HashMap<>();
    private final Map<UUID, Integer> lastOffhandTotems = new HashMap<>();
    private final Map<UUID, Integer> lastMainhandTotems = new HashMap<>();

    // Cached reflection handles for module manager & KillAura target
    private boolean reflectionInitialized = false;
    private Object moduleManagerInstance = null;
    private Method getModulesMethod = null;
    private Method isEnabledMethod = null;
    private Field enabledField = null;
    private Method getNameMethod = null;
    private Field nameField = null;
    private Method getKeyMethod = null;
    private Field keyField = null;
    private Object killAuraModule = null;
    private Method killAuraGetTargetMethod = null;
    private Field killAuraTargetField = null;

    public DebudaHud() {
        super("DebudaHud", Category.RENDER);
        registerSettingsSafe(
                watermark, targetHud, targetCooldowns, potions, hotKeys,
                cooldowns, armor, coords, bps, notifications,
                moduleToggleNotify, glow, rainbow, accentColor
        );

        widgets.add(watermarkWidget);
        widgets.add(targetHudWidget);
        widgets.add(armorWidget);
        widgets.add(coordsWidget);
        widgets.add(bpsWidget);
        widgets.add(hotKeysWidget);
        widgets.add(potionsWidget);
        widgets.add(cooldownsWidget);
        widgets.add(notificationsWidget);
    }

    private void registerSettingsSafe(Object... settings) {
        try {
            Method addSettings = this.getClass().getMethod("addSettings", wtf.onetap.setting.Setting[].class);
            wtf.onetap.setting.Setting[] arr = new wtf.onetap.setting.Setting[settings.length];
            for (int i = 0; i < settings.length; i++) {
                arr[i] = (wtf.onetap.setting.Setting) settings[i];
            }
            addSettings.invoke(this, (Object) arr);
            return;
        } catch (Throwable ignored) {
        }
        try {
            for (Method m : this.getClass().getMethods()) {
                if ((m.getName().equals("addSetting") || m.getName().equals("register") || m.getName().equals("add"))
                        && m.getParameterCount() == 1) {
                    for (Object s : settings) {
                        m.invoke(this, s);
                    }
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void pushNotification(String message) {
        pushNotification(message, DEFAULT_ACCENT, 2600L);
    }

    public static void pushNotification(String message, int iconColor) {
        pushNotification(message, iconColor, 2600L);
    }

    public static void pushNotification(String message, int iconColor, long durationMs) {
        if (message == null || message.isEmpty()) return;
        ACTIVE_NOTIFICATIONS.add(new ToastNotification(message, iconColor, System.currentTimeMillis(), durationMs));
        while (ACTIVE_NOTIFICATIONS.size() > 6) {
            ACTIVE_NOTIFICATIONS.remove(0);
        }
    }

    @EventTarget
    public void onRender2D(Render2DEvent event) {
        if (event == null) return;
        DrawContext context = extractDrawContext(event);
        float tickDelta = extractTickDelta(event);
        if (context != null) {
            render(context, tickDelta);
        }
    }

    public void render(DrawContext context, float tickDelta) {
        if (MC.player == null || MC.world == null || context == null) return;
        if (MC.getDebugHud().shouldShowDebugHud()) return;

        initReflectionIfNeeded();
        updateModuleToggleNotifications();
        updateTargetConsumableTracker();
        cleanupExpiredNotifications();

        boolean inChat = MC.currentScreen instanceof ChatScreen;
        handleDragging(inChat);

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();

        for (HudWidget widget : widgets) {
            widget.update(tickDelta);
            if (widget.isVisible(inChat)) {
                widget.render(context, tickDelta, inChat);
                if (inChat && draggingWidget == widget) {
                    drawRoundedOutline(
                            context.getMatrices().peek().getPositionMatrix(),
                            widget.x - 1.0f, widget.y - 1.0f,
                            widget.width + 2.0f, widget.height + 2.0f,
                            3.0f, 0.75f, getAccentColor()
                    );
                }
            }
        }

        RenderSystem.disableBlend();
    }

    private void handleDragging(boolean inChat) {
        if (!inChat) {
            draggingWidget = null;
            wasMouseDown = false;
            return;
        }

        long window = MC.getWindow().getHandle();
        boolean mouseDown = GLFW.glfwGetMouseButton(window, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;
        double scale = MC.getWindow().getScaleFactor();
        double mouseX = MC.mouse.getX() / scale;
        double mouseY = MC.mouse.getY() / scale;

        if (mouseDown && !wasMouseDown) {
            for (int i = widgets.size() - 1; i >= 0; i--) {
                HudWidget w = widgets.get(i);
                if (w.isVisible(true) && w.isHovered(mouseX, mouseY)) {
                    draggingWidget = w;
                    dragOffsetX = w.x - (int) Math.round(mouseX);
                    dragOffsetY = w.y - (int) Math.round(mouseY);
                    break;
                }
            }
        } else if (mouseDown && draggingWidget != null) {
            draggingWidget.x = snapX((int) Math.round(mouseX) + dragOffsetX, draggingWidget.width);
            draggingWidget.y = snapY((int) Math.round(mouseY) + dragOffsetY, draggingWidget.height);
        } else if (!mouseDown) {
            draggingWidget = null;
        }

        wasMouseDown = mouseDown;
    }

    private int snapX(int rawX, int width) {
        int screenW = MC.getWindow().getScaledWidth();
        int clamped = Math.max(0, Math.min(rawX, Math.max(0, screenW - width)));
        if (clamped <= 2) return 0;
        if (clamped >= screenW - width - 2) return Math.max(0, screenW - width);
        if (Math.abs((clamped + width / 2.0f) - (screenW / 2.0f)) <= 10.0f) {
            return Math.max(0, (screenW - width) / 2);
        }
        return clamped;
    }

    private int snapY(int rawY, int height) {
        int screenH = MC.getWindow().getScaledHeight();
        int clamped = Math.max(0, Math.min(rawY, Math.max(0, screenH - height)));
        if (clamped <= 2) return 0;
        if (clamped >= screenH - height - 2) return Math.max(0, screenH - height);
        if (Math.abs((clamped + height / 2.0f) - (screenH / 2.0f)) <= 10.0f) {
            return Math.max(0, (screenH - height) / 2);
        }
        return clamped;
    }

    // =========================================================================
    // Color & Palette Helpers (faithful to Debuda O0000OO00OO0O0O)
    // =========================================================================

    private int getAccentColor() {
        int base = DEFAULT_ACCENT;
        try {
            if (accentColor != null) {
                Object val = accentColor.getValue();
                if (val instanceof Color c) {
                    base = c.getRGB();
                } else if (val instanceof Integer i) {
                    base = i;
                }
            }
        } catch (Throwable ignored) {
        }

        if (rainbow != null && rainbow.getValue()) {
            float hue = (System.currentTimeMillis() % 4500L) / 4500.0f;
            float[] hsb = Color.RGBtoHSB((base >> 16) & 0xFF, (base >> 8) & 0xFF, base & 0xFF, null);
            float sat = hsb[1] < 0.15f ? 0.85f : hsb[1];
            return 0xFF000000 | (Color.HSBtoRGB(hue, sat, Math.max(0.75f, hsb[2])) & 0x00FFFFFF);
        }
        return 0xFF000000 | (base & 0x00FFFFFF);
    }

    private int getBgLightColor() {
        return 0xFF000000 | (lerpColor(HUD_BG, 0xFFFFFFFF, 0.06f) & 0x00FFFFFF);
    }

    private int getSecondaryTextColor() {
        return 0xFF000000 | (lerpColor(0xFFFFFFFF, HUD_BG, 0.45f) & 0x00FFFFFF);
    }

    private int getAccentGlowColor() {
        return withAlpha(getAccentColor(), 102);
    }

    private int getAccentDarkColor() {
        return scaleBrightness(getAccentColor(), 0.72f);
    }

    private static int withAlpha(int argb, int alpha) {
        return (MathHelper.clamp(alpha, 0, 255) << 24) | (argb & 0x00FFFFFF);
    }

    private static int multiplyAlpha(int argb, float factor) {
        int a = (argb >>> 24) & 0xFF;
        int na = Math.round(a * MathHelper.clamp(factor, 0.0f, 1.0f));
        return (na << 24) | (argb & 0x00FFFFFF);
    }

    private static int lerpColor(int c1, int c2, float t) {
        t = MathHelper.clamp(t, 0.0f, 1.0f);
        int a1 = (c1 >>> 24) & 0xFF, r1 = (c1 >> 16) & 0xFF, g1 = (c1 >> 8) & 0xFF, b1 = c1 & 0xFF;
        int a2 = (c2 >>> 24) & 0xFF, r2 = (c2 >> 16) & 0xFF, g2 = (c2 >> 8) & 0xFF, b2 = c2 & 0xFF;
        int a = Math.round(a1 + (a2 - a1) * t);
        int r = Math.round(r1 + (r2 - r1) * t);
        int g = Math.round(g1 + (g2 - g1) * t);
        int b = Math.round(b1 + (b2 - b1) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int scaleBrightness(int argb, float factor) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.min(255, Math.round(((argb >> 16) & 0xFF) * factor));
        int g = Math.min(255, Math.round(((argb >> 8) & 0xFF) * factor));
        int b = Math.min(255, Math.round((argb & 0xFF) * factor));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    // =========================================================================
    // Debuda Tactical Panel Renderer (O0000O0000OO)
    // =========================================================================

    private void drawTacticalPanel(Matrix4f matrix, float x, float y, float w, float h,
                                   float radius, float borderWidth, int rimColor, int bgColor,
                                   float glowRadius, int glowColor, float alphaScale) {
        if (alphaScale <= 0.01f) return;

        // Soft outer glow
        if (glow != null && glow.getValue() && glowRadius > 0.5f && ((glowColor >>> 24) & 0xFF) > 0) {
            int steps = 4;
            for (int i = steps; i >= 1; i--) {
                float frac = (float) i / (float) steps;
                float expand = glowRadius * 0.45f * frac;
                float stepAlpha = (1.0f - frac * 0.72f) * 0.24f * alphaScale;
                int gCol = multiplyAlpha(glowColor, stepAlpha);
                drawRoundedRect(matrix, x - expand, y - expand, w + expand * 2.0f, h + expand * 2.0f,
                        radius + expand * 0.6f, gCol);
            }
        }

        // Main dark obsidian fill
        drawRoundedRect(matrix, x, y, w, h, radius, multiplyAlpha(bgColor, alphaScale));

        // Subtle inner top highlight for Debuda tactical glass feel
        drawRoundedRect(matrix, x + 0.5f, y + 0.5f, w - 1.0f, Math.min(h - 1.0f, 1.0f),
                Math.max(0.5f, radius - 0.5f), multiplyAlpha(0x10FFFFFF, alphaScale));

        // 0.5px Rim border
        if (borderWidth > 0.0f && ((rimColor >>> 24) & 0xFF) > 0) {
            drawRoundedOutline(matrix, x, y, w, h, radius, borderWidth, multiplyAlpha(rimColor, alphaScale));
        }
    }

    // =========================================================================
    // Base Draggable HUD Widget (O00000000O0OO0)
    // =========================================================================

    private abstract static class HudWidget {
        final String name;
        int x;
        int y;
        int width;
        int height;

        HudWidget(String name, int x, int y, int width, int height) {
            this.name = name;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }

        abstract boolean isVisible(boolean inChat);

        void update(float tickDelta) {
        }

        abstract void render(DrawContext context, float tickDelta, boolean inChat);

        boolean isHovered(double mouseX, double mouseY) {
            return mouseX >= x && mouseX <= x + width && mouseY >= y && mouseY <= y + height;
        }
    }

    // =========================================================================
    // 1. Watermark Widget (O0000O0000OOO)
    // =========================================================================

    private class WatermarkWidget extends HudWidget {
        private int currentFps = 0;
        private int previousFps = 0;
        private long fpsAnimStart = 0L;

        private int displayedPing = 0;
        private long lastPingUpdate = 0L;

        WatermarkWidget() {
            super("Watermark", 12, 12, 112, 16);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return watermark.getValue();
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            MatrixStack matrices = context.getMatrices();
            Matrix4f matrix = matrices.peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;
            float textScale = 0.78f;

            // Smooth FPS transition (O00000O0O0O0O0)
            int rawFps = MC.getCurrentFps();
            if (rawFps != currentFps) {
                previousFps = currentFps == 0 ? rawFps : currentFps;
                currentFps = rawFps;
                fpsAnimStart = System.currentTimeMillis();
            }
            float fpsProgress = fpsAnimStart == 0L ? 1.0f
                    : MathHelper.clamp((System.currentTimeMillis() - fpsAnimStart) / 180.0f, 0.0f, 1.0f);

            // Ping calculation (O00000O0OO0)
            long now = System.currentTimeMillis();
            if (now - lastPingUpdate > 500L) {
                displayedPing = resolvePing();
                lastPingUpdate = now;
            }

            String prevFpsStr = String.valueOf(previousFps);
            String currFpsStr = String.valueOf(currentFps);
            String pingStr = String.valueOf(displayedPing);

            float brandDeW = tr.getWidth("De") * 0.86f;
            float brandBudaW = tr.getWidth("buda") * 0.86f;
            float brandW = brandDeW + brandBudaW;

            float fpsNumW = Math.max(tr.getWidth(prevFpsStr), tr.getWidth(currFpsStr)) * textScale;
            float fpsUnitW = tr.getWidth(" fps") * textScale;
            float fpsTotalW = fpsNumW + fpsUnitW;

            float pingNumW = tr.getWidth(pingStr) * textScale;
            float pingUnitW = tr.getWidth(" ms") * textScale;
            float pingTotalW = pingNumW + pingUnitW;

            int leftPad = 17;
            int gapBeforeDiv = 6;
            int gapAfterDiv = 6;
            int gapFpsPing = 6;
            int rightPad = 7;

            this.height = 16;
            this.width = (int) Math.ceil(leftPad + brandW + gapBeforeDiv + 1.0f + gapAfterDiv + fpsTotalW + gapFpsPing + pingTotalW + rightPad);

            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 8.0f, getAccentGlowColor(), 1.0f);

            // Debuda diamond logo on left
            drawDebudaLogoIcon(matrix, x + 8.5f, y + height / 2.0f, 4.2f, getAccentColor());

            // "De" (white) + "buda" (accent)
            float textY = y + (height - tr.fontHeight * 0.86f) / 2.0f + 0.5f;
            float brandX = x + leftPad;
            drawScaledText(context, "De", brandX, textY, 0.86f, TEXT_PRIMARY);
            drawScaledText(context, "buda", brandX + brandDeW, textY, 0.86f, getAccentColor());

            // Vertical 1px divider
            float divX = brandX + brandW + gapBeforeDiv;
            drawRect(matrix, divX, y + (height - 8.0f) / 2.0f, 1.0f, 8.0f, HUD_RIM);

            // Animated FPS counter
            float infoY = y + (height - tr.fontHeight * textScale) / 2.0f + 0.5f;
            float fpsX = divX + 1.0f + gapAfterDiv;
            int secColor = getSecondaryTextColor();
            if (fpsProgress < 1.0f) {
                int oldCol = multiplyAlpha(secColor, 1.0f - fpsProgress);
                drawScaledText(context, prevFpsStr, fpsX, infoY - fpsProgress * 2.5f, textScale, oldCol);
            }
            int newCol = multiplyAlpha(secColor, fpsProgress);
            drawScaledText(context, currFpsStr, fpsX, infoY + (1.0f - fpsProgress) * 2.5f, textScale, newCol);
            drawScaledText(context, " fps", fpsX + fpsNumW, infoY, textScale, secColor);

            // Ping counter with latency color
            float pingX = fpsX + fpsTotalW + gapFpsPing;
            int pingColor = displayedPing < 80 ? 0xFF69F0AE : (displayedPing < 160 ? 0xFFFFD54F : 0xFFFF5252);
            drawScaledText(context, pingStr, pingX, infoY, textScale, pingColor);
            drawScaledText(context, " ms", pingX + pingNumW, infoY, textScale, secColor);
        }

        private int resolvePing() {
            if (MC.getNetworkHandler() != null && MC.player != null) {
                PlayerListEntry entry = MC.getNetworkHandler().getPlayerListEntry(MC.player.getUuid());
                if (entry != null) {
                    return Math.max(0, entry.getLatency());
                }
            }
            return 0;
        }
    }

    // =========================================================================
    // 2. TargetHud + TargetCooldowns Widget (O0000O0000OO0O)
    // =========================================================================

    private class TargetHudWidget extends HudWidget {
        private static final int CARD_W = 148;
        private static final int CARD_H = 44;
        private static final long HOLD_DURATION_MS = 2000L;
        private static final int MAX_PARTICLES = 72;

        private LivingEntity currentTarget;
        private LivingEntity lastRenderedTarget;
        private long clearAtMs = 0L;

        private float smoothHpWidth = 0.0f;
        private float openAnim = 0.0f;
        private long lastFrameMs = 0L;

        // Damage burst particle pool
        private LivingEntity lastParticleTarget = null;
        private float prevHpWidth = 0.0f;
        private float prevTotalWidth = 0.0f;
        private float particleSpawnAccum = 0.0f;
        private final float[] pX = new float[MAX_PARTICLES];
        private final float[] pY = new float[MAX_PARTICLES];
        private final float[] pVx = new float[MAX_PARTICLES];
        private final float[] pVy = new float[MAX_PARTICLES];
        private final float[] pLife = new float[MAX_PARTICLES];
        private final float[] pMaxLife = new float[MAX_PARTICLES];
        private final float[] pSize = new float[MAX_PARTICLES];
        private final byte[] pType = new byte[MAX_PARTICLES];
        private int particleCount = 0;
        private long lastParticleNano = 0L;
        private final Random random = new Random();

        TargetHudWidget() {
            super("TargetHud", 12, 56, CARD_W, CARD_H);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return targetHud.getValue() && (currentTarget != null || openAnim > 0.02f || inChat);
        }

        @Override
        void update(float tickDelta) {
            if (currentTarget != null && (MC.world == null || currentTarget.getWorld() != MC.world || currentTarget.isRemoved())) {
                currentTarget = null;
                clearAtMs = 0L;
            }

            long now = System.currentTimeMillis();
            LivingEntity found = resolveCombatTarget();
            if (found != null) {
                currentTarget = found;
                clearAtMs = 0L;
            } else if (currentTarget != null) {
                if (clearAtMs == 0L) {
                    clearAtMs = now + HOLD_DURATION_MS;
                } else if (now >= clearAtMs) {
                    currentTarget = null;
                    clearAtMs = 0L;
                }
            }
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            long now = System.currentTimeMillis();
            float dtMs = lastFrameMs == 0L ? 16.0f : Math.min(100.0f, now - lastFrameMs);
            lastFrameMs = now;

            boolean shouldBeOpen = (currentTarget != null && currentTarget.isAlive()) || inChat;
            float animStep = 1.0f - (float) Math.exp(-dtMs / 55.0f);
            openAnim += ((shouldBeOpen ? 1.0f : 0.0f) - openAnim) * animStep;
            if (openAnim < 0.01f && !shouldBeOpen) {
                openAnim = 0.0f;
                lastRenderedTarget = null;
                return;
            }

            LivingEntity displayEntity;
            if (currentTarget != null && currentTarget.isAlive()) {
                displayEntity = currentTarget;
                lastRenderedTarget = currentTarget;
            } else if (inChat) {
                displayEntity = MC.player;
                lastRenderedTarget = null;
            } else {
                displayEntity = lastRenderedTarget;
            }

            if (displayEntity == null) return;

            this.width = CARD_W;
            this.height = CARD_H;

            MatrixStack matrices = context.getMatrices();
            float scale = 0.88f + 0.12f * openAnim;
            float cx = x + width / 2.0f;
            float cy = y + height / 2.0f;

            matrices.push();
            matrices.translate(cx, cy, 0.0f);
            matrices.scale(scale, scale, 1.0f);
            matrices.translate(-cx, -cy, 0.0f);

            Matrix4f matrix = matrices.peek().getPositionMatrix();

            // Background card
            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 5.5f, getAccentGlowColor(), openAnim);

            int pad = 6;
            int avatarSize = 24;
            int avatarX = x + pad;
            int avatarY = y + 5;
            int contentX = avatarX + avatarSize + 6;
            float barFullW = width - pad * 2.0f;
            int barX = x + pad;
            int barY = avatarY + avatarSize + 3;
            float barH = 4.6f;

            // Player face avatar (with hat layer & red hurtTime tint)
            drawTargetAvatar(matrix, displayEntity, avatarX, avatarY, avatarSize, openAnim);

            // Equipped items strip on top-right
            List<ItemStack> equipped = getEquippedItems(displayEntity);
            int rightEdge = x + width - pad;
            int equipStartX = rightEdge;
            float nameClipRight = rightEdge;
            if (!equipped.isEmpty()) {
                int stripW = (equipped.size() - 1) * 10 + 9;
                equipStartX = rightEdge - stripW;
                nameClipRight = equipStartX - 3.0f;
            }

            // Target name (scissored so it never overlaps equipment)
            String targetName = getEntityName(displayEntity);
            TextRenderer tr = MC.textRenderer;
            int clipW = Math.max(0, Math.round(nameClipRight - (contentX - 1)));
            context.enableScissor(contentX - 1, y, contentX - 1 + clipW, y + height);
            drawScaledText(context, targetName, contentX, y + 6.0f, 0.82f, multiplyAlpha(TEXT_PRIMARY, openAnim));
            context.disableScissor();

            // HP text + pulse heart + WIN / LOSE badge
            float hp = displayEntity.getHealth() + displayEntity.getAbsorptionAmount();
            float maxHp = Math.max(displayEntity.getMaxHealth(), 1.0f);
            String hpText = formatHp(hp);
            float hpTextY = y + 17.5f;
            int accent = getAccentColor();

            drawScaledText(context, hpText, contentX, hpTextY, 0.76f, multiplyAlpha(accent, openAnim));
            float hpTextW = tr.getWidth(hpText) * 0.76f;

            float pulseX = contentX + hpTextW + 3.0f;
            drawPulseHeartIcon(matrix, pulseX + 3.0f, hpTextY + 3.2f, 3.0f, multiplyAlpha(accent, openAnim));

            if (MC.player != null && currentTarget != null && displayEntity == currentTarget
                    && displayEntity instanceof PlayerEntity && displayEntity != MC.player) {
                float selfTotal = MC.player.getHealth() + MC.player.getAbsorptionAmount();
                boolean winning = selfTotal >= hp;
                String statusStr = winning ? "WIN" : "LOSE";
                int statusCol = winning ? 0xFF00E676 : 0xFFFF5252;
                drawScaledText(context, statusStr, pulseX + 9.0f, hpTextY, 0.74f, multiplyAlpha(statusCol, openAnim));
            }

            // Render equipped items strip
            if (!equipped.isEmpty()) {
                RenderSystem.setShaderGlintAlpha(0.0f);
                int itemX = equipStartX;
                int itemY = y + 6;
                for (ItemStack stack : equipped) {
                    matrices.push();
                    matrices.translate(itemX, itemY, 200.0f);
                    matrices.scale(0.55f, 0.55f, 1.0f);
                    context.drawItem(stack, 0, 0);
                    context.drawStackOverlay(tr, stack, 0, 0);
                    matrices.pop();
                    itemX += 10;
                }
                RenderSystem.setShaderGlintAlpha(1.0f);
            }

            // Health & Absorption bar
            float targetHpW = MathHelper.clamp((displayEntity.getHealth() / maxHp) * barFullW, 0.0f, barFullW);
            smoothHpWidth = MathHelper.clamp(MathHelper.lerp(0.12f, smoothHpWidth, targetHpW), 0.0f, barFullW);
            float absAmount = displayEntity.getAbsorptionAmount();
            float absW = absAmount > 0.0f ? (absAmount / maxHp) * barFullW : 0.0f;
            float totalW = MathHelper.clamp(smoothHpWidth + absW, 0.0f, barFullW);

            // Track
            drawRoundedRect(matrix, barX, barY, barFullW, barH, 2.0f, multiplyAlpha(HUD_TRACK, openAnim));

            // Golden absorption layer
            if (totalW > smoothHpWidth + 0.5f) {
                drawRoundedRect(matrix, barX, barY, totalW, barH, 2.0f, multiplyAlpha(ABSORPTION_GOLD, openAnim));
            }

            // Accent gradient HP bar
            if (smoothHpWidth > 0.5f) {
                drawRoundedGradientRect(matrix, barX, barY, smoothHpWidth, barH, 2.0f,
                        multiplyAlpha(accent, openAnim), multiplyAlpha(getAccentDarkColor(), openAnim));
            }

            // Spawn physics particles on HP/absorption drop
            if (lastParticleTarget == displayEntity) {
                float relBarX = barX - x;
                float relBarY = barY - y;
                if (prevHpWidth - smoothHpWidth > 0.05f) {
                    spawnBarParticles(relBarX + smoothHpWidth, relBarX + prevHpWidth, relBarY, barH, 0);
                }
                float maxNow = Math.max(totalW, Math.max(smoothHpWidth, prevHpWidth));
                if (prevTotalWidth - maxNow > 0.05f) {
                    spawnBarParticles(relBarX + maxNow, relBarX + prevTotalWidth, relBarY, barH, 1);
                }
            }
            lastParticleTarget = displayEntity;
            prevHpWidth = smoothHpWidth;
            prevTotalWidth = totalW;

            updateAndRenderParticles(matrix, openAnim);

            matrices.pop();

            // TargetCooldowns below TargetHud (O0000O0000OO0O -> O00000O00O0O)
            if (targetCooldowns.getValue() && displayEntity instanceof PlayerEntity targetPlayer
                    && (targetPlayer != MC.player || inChat)) {
                renderTargetCooldowns(context, targetPlayer, openAnim);
            }
        }

        private void renderTargetCooldowns(DrawContext context, PlayerEntity player, float alphaScale) {
            Map<TrackedConsumable, Long> cdMap = TARGET_COOLDOWNS.get(player.getUuid());
            List<Map.Entry<TrackedConsumable, Integer>> active = new ArrayList<>();
            long now = System.currentTimeMillis();

            if (cdMap != null) {
                Iterator<Map.Entry<TrackedConsumable, Long>> it = cdMap.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<TrackedConsumable, Long> entry = it.next();
                    int remSec = (int) ((entry.getValue() - now) / 1000L);
                    if (remSec <= 0) {
                        it.remove();
                    } else {
                        active.add(Map.entry(entry.getKey(), remSec));
                    }
                }
            }

            if (active.isEmpty()) return;

            MatrixStack matrices = context.getMatrices();
            TextRenderer tr = MC.textRenderer;
            int iconBox = 14;
            int stepX = iconBox + 4;
            int startX = x + 6;
            int startY = y + height + 3;
            int labelY = startY + iconBox + 1;

            for (Map.Entry<TrackedConsumable, Integer> entry : active) {
                TrackedConsumable itemType = entry.getKey();
                int rem = entry.getValue();

                matrices.push();
                float cx = startX + iconBox / 2.0f;
                float cy = startY + iconBox / 2.0f;
                matrices.translate(cx, cy, 0.0f);
                matrices.scale(alphaScale, alphaScale, 1.0f);
                matrices.translate(-iconBox / 2.0f, -iconBox / 2.0f, 0.0f);
                matrices.scale(0.85f, 0.85f, 1.0f);
                RenderSystem.setShaderGlintAlpha(0.0f);
                context.drawItem(itemType.createStack(), 0, 0);
                RenderSystem.setShaderGlintAlpha(1.0f);
                matrices.pop();

                String secText = String.valueOf(rem);
                float ratio = (float) rem / (float) itemType.cooldownSeconds;
                int col = ratio <= 0.15f ? WARNING_RED : TEXT_PRIMARY;
                float textW = tr.getWidth(secText) * 0.68f;
                drawScaledText(context, secText, startX + iconBox / 2.0f - textW / 2.0f, labelY, 0.68f, multiplyAlpha(col, alphaScale));

                startX += stepX;
            }
        }

        private void spawnBarParticles(float x1, float x2, float barY, float barH, int type) {
            particleSpawnAccum += (x2 - x1) * 0.7f;
            int count = Math.min((int) particleSpawnAccum, 6);
            particleSpawnAccum -= (int) particleSpawnAccum;

            for (int i = 0; i < count && particleCount < MAX_PARTICLES; i++) {
                int idx = particleCount++;
                pX[idx] = x1 + random.nextFloat() * Math.max(0.5f, x2 - x1);
                pY[idx] = barY + random.nextFloat() * barH;
                float speed = 1.5f + random.nextFloat() * 3.5f;
                double angle = (-Math.PI / 2.0) + (random.nextFloat() - 0.5f) * 2.0f;
                pVx[idx] = (float) Math.cos(angle) * speed;
                pVy[idx] = (float) Math.sin(angle) * speed;
                pMaxLife[idx] = pLife[idx] = 0.35f + random.nextFloat() * 0.35f;
                pSize[idx] = 0.7f + random.nextFloat() * 0.7f;
                pType[idx] = (byte) type;
            }
        }

        private void updateAndRenderParticles(Matrix4f matrix, float alphaScale) {
            long now = System.nanoTime();
            float dt = lastParticleNano == 0L ? 0.0f : Math.min((now - lastParticleNano) / 1.0E9f, 0.05f);
            lastParticleNano = now;

            int i = 0;
            while (i < particleCount) {
                pLife[i] -= dt;
                if (pLife[i] <= 0.0f) {
                    int last = --particleCount;
                    pX[i] = pX[last];
                    pY[i] = pY[last];
                    pVx[i] = pVx[last];
                    pVy[i] = pVy[last];
                    pLife[i] = pLife[last];
                    pMaxLife[i] = pMaxLife[last];
                    pSize[i] = pSize[last];
                    pType[i] = pType[last];
                } else {
                    float drag = (float) Math.pow(0.2, dt);
                    pVx[i] *= drag;
                    pVy[i] = pVy[i] * drag + 2.0f * dt;
                    pX[i] += pVx[i] * dt;
                    pY[i] += pVy[i] * dt;

                    float ratio = pLife[i] / pMaxLife[i];
                    float smooth = ratio * ratio * (3.0f - 2.0f * ratio);
                    float radius = pSize[i] * (0.55f + 0.45f * ratio);
                    int alpha = Math.round(255.0f * smooth * alphaScale);

                    if (alpha >= 3) {
                        int baseRgb = (pType[i] == 0 ? getAccentColor() : ABSORPTION_GOLD) & 0x00FFFFFF;
                        int coreCol = (alpha << 24) | baseRgb;
                        int haloCol = (Math.round(alpha * 0.45f) << 24) | baseRgb;
                        float px = x + pX[i] - radius;
                        float py = y + pY[i] - radius;
                        drawRoundedRect(matrix, px - 0.6f, py - 0.6f, radius * 2.0f + 1.2f, radius * 2.0f + 1.2f, radius + 0.6f, haloCol);
                        drawRoundedRect(matrix, px, py, radius * 2.0f, radius * 2.0f, radius, coreCol);
                    }
                    i++;
                }
            }
        }

        private void drawTargetAvatar(Matrix4f matrix, LivingEntity entity, int ax, int ay, int size, float alphaScale) {
            int tint = 0xFFFFFFFF;
            if (entity.hurtTime > 0) {
                float td = MC.getRenderTickCounter().getTickDelta(false);
                float hurtFrac = MathHelper.clamp((entity.hurtTime - td) / 10.0f, 0.0f, 1.0f);
                int gb = Math.round(255.0f * (1.0f - 0.6f * hurtFrac));
                tint = 0xFFFF0000 | (gb << 8) | gb;
            }
            tint = multiplyAlpha(tint, alphaScale);

            if (entity instanceof AbstractClientPlayerEntity player) {
                Identifier skin = player.getSkinTextures().texture();
                // Base face UV (8..16 / 64 = 0.125..0.25)
                drawTexturedQuad(matrix, skin, ax, ay, size, size, 0.125f, 0.125f, 0.25f, 0.25f, tint);
                // Hat overlay UV (40..48 / 64 = 0.625..0.75)
                drawTexturedQuad(matrix, skin, ax, ay, size, size, 0.625f, 0.125f, 0.75f, 0.25f, tint);
                drawRoundedOutline(matrix, ax, ay, size, size, 2.0f, 0.5f, multiplyAlpha(HUD_RIM, alphaScale));
            } else {
                drawRoundedRect(matrix, ax, ay, size, size, 3.0f, multiplyAlpha(getBgLightColor(), alphaScale));
                drawRoundedOutline(matrix, ax, ay, size, size, 3.0f, 0.5f, multiplyAlpha(HUD_RIM, alphaScale));
            }
        }

        private List<ItemStack> getEquippedItems(LivingEntity entity) {
            EquipmentSlot[] slots = {
                    EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS,
                    EquipmentSlot.FEET, EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND
            };
            List<ItemStack> result = new ArrayList<>(slots.length);
            for (EquipmentSlot slot : slots) {
                ItemStack stack = entity.getEquippedStack(slot);
                if (!stack.isEmpty()) {
                    result.add(stack);
                }
            }
            return result;
        }

        private String getEntityName(LivingEntity entity) {
            if (entity instanceof PlayerEntity p) {
                return p.getGameProfile().getName();
            }
            return entity.getName().getString().replaceAll("§.", "");
        }

        private String formatHp(float hp) {
            float rounded = Math.round(hp * 10.0f) / 10.0f;
            String str = String.valueOf(rounded);
            return str.endsWith(".0") ? str.substring(0, str.length() - 2) : str;
        }
    }

    // =========================================================================
    // 3. Potions Widget (O0000O0000OO00)
    // =========================================================================

    private class PotionsWidget extends HudWidget {
        private List<StatusEffectInstance> activeEffects = List.of();
        private final Map<String, PotionEntry> entries = new LinkedHashMap<>();
        private final SmoothRowAnimator animator = new SmoothRowAnimator(220L);
        private float smoothHeight = -1.0f;
        private long lastMs = 0L;

        PotionsWidget() {
            super("Potions", 520, 12, 132, 16);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return potions.getValue() && (!activeEffects.isEmpty() || !entries.isEmpty() || inChat);
        }

        @Override
        void update(float tickDelta) {
            if (MC.player != null) {
                activeEffects = MC.player.getStatusEffects().stream()
                        .filter(e -> e.getDuration() > 0)
                        .toList();
            } else {
                activeEffects = List.of();
            }
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            MatrixStack matrices = context.getMatrices();
            Matrix4f matrix = matrices.peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;
            float textScale = 0.76f;

            Set<String> present = new HashSet<>();
            for (StatusEffectInstance inst : activeEffects) {
                String baseName = inst.getEffectType().value().getName().getString();
                int amp = inst.getAmplifier();
                String displayName = amp > 0 ? baseName + " " + (amp + 1) : baseName;
                String duration = StatusEffectUtil.getDurationText(inst, 1.0f, 20.0f).getString();
                entries.put(baseName, new PotionEntry(inst.getEffectType(), displayName, duration));
                present.add(baseName);
            }

            int rowCount = Math.max(1, entries.size());
            float targetH = Math.max(16.0f, rowCount * 13.0f + 4.0f);
            long now = System.currentTimeMillis();
            float dt = lastMs == 0L ? 16.0f : Math.min(100.0f, now - lastMs);
            lastMs = now;

            if (smoothHeight < 0.0f) smoothHeight = targetH;
            smoothHeight += (targetH - smoothHeight) * (1.0f - (float) Math.exp(-dt / 90.0f));
            if (Math.abs(targetH - smoothHeight) < 0.3f) smoothHeight = targetH;
            this.height = Math.round(smoothHeight);

            float maxW = 132.0f;
            for (PotionEntry entry : entries.values()) {
                float w = 28.0f + tr.getWidth(entry.displayName) * textScale + 10.0f + tr.getWidth(entry.duration) * textScale + 7.0f;
                maxW = Math.max(maxW, w);
            }
            this.width = Math.round(maxW);

            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), 1.0f);

            float headerY = y + 2.0f;
            drawPotionBottleIcon(matrix, x + 7.5f, headerY + 6.0f, 4.0f, getSecondaryTextColor());
            drawRect(matrix, x + 14.0f, headerY + 3.5f, 1.0f, 5.0f, HUD_RIM);

            if (entries.isEmpty() && inChat) {
                float rowTextY = headerY + (12.0f - tr.fontHeight * textScale) / 2.0f + 0.5f;
                drawScaledText(context, "Potions", x + 19.0f, rowTextY, textScale, getSecondaryTextColor());
                return;
            }

            int idx = 0;
            for (Map.Entry<String, PotionEntry> e : entries.entrySet()) {
                String key = e.getKey();
                PotionEntry entry = e.getValue();
                float anim = present.contains(key) ? animator.enter(key) : animator.exit(key);
                float slideX = (1.0f - anim) * 6.0f;
                float rowY = y + 2.0f + idx * 13.0f;
                float spriteY = rowY + (13.0f - 8.0f) / 2.0f;
                float textY = rowY + (13.0f - tr.fontHeight * textScale) / 2.0f + 0.5f;

                try {
                    Sprite sprite = MC.getStatusEffectSpriteManager().getSprite(entry.type);
                    matrices.push();
                    matrices.translate(x + 18.0f + slideX, spriteY, 0.0f);
                    context.drawSpriteStretched(RenderLayer::getGuiTextured, sprite, 0, 0, 8, 8, multiplyAlpha(0xFFFFFFFF, anim));
                    matrices.pop();
                } catch (Throwable ignored) {
                }

                drawScaledText(context, entry.displayName, x + 28.0f + slideX, textY, textScale, multiplyAlpha(TEXT_PRIMARY, anim));
                float durW = tr.getWidth(entry.duration) * textScale;
                drawScaledText(context, entry.duration, x + width - 6.0f - durW + slideX, textY, textScale, multiplyAlpha(getSecondaryTextColor(), anim));
                idx++;
            }

            entries.keySet().removeIf(k -> !present.contains(k) && !animator.isAnimating(k));
        }

        private record PotionEntry(RegistryEntry<StatusEffect> type, String displayName, String duration) {
        }
    }

    // =========================================================================
    // 4. HotKeys / Keybinds Widget (O0000O0000O0OO)
    // =========================================================================

    private class HotKeysWidget extends HudWidget {
        private List<ModuleBindInfo> boundModules = List.of();
        private final Map<String, ModuleBindInfo> entries = new LinkedHashMap<>();
        private final SmoothRowAnimator animator = new SmoothRowAnimator(220L);
        private float smoothHeight = -1.0f;
        private long lastMs = 0L;

        HotKeysWidget() {
            super("HotKeys", 400, 12, 108, 16);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return hotKeys.getValue() && (!boundModules.isEmpty() || !entries.isEmpty() || inChat);
        }

        @Override
        void update(float tickDelta) {
            boundModules = collectActiveBoundModules();
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            MatrixStack matrices = context.getMatrices();
            Matrix4f matrix = matrices.peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;
            float textScale = 0.76f;

            Set<String> present = new HashSet<>();
            for (ModuleBindInfo info : boundModules) {
                entries.put(info.name, info);
                present.add(info.name);
            }

            int rowCount = Math.max(1, entries.size());
            float targetH = Math.max(16.0f, rowCount * 13.0f + 4.0f);
            long now = System.currentTimeMillis();
            float dt = lastMs == 0L ? 16.0f : Math.min(100.0f, now - lastMs);
            lastMs = now;

            if (smoothHeight < 0.0f) smoothHeight = targetH;
            smoothHeight += (targetH - smoothHeight) * (1.0f - (float) Math.exp(-dt / 90.0f));
            if (Math.abs(targetH - smoothHeight) < 0.3f) smoothHeight = targetH;
            this.height = Math.round(smoothHeight);

            float maxNameW = 0.0f;
            float maxBindW = 0.0f;
            for (ModuleBindInfo info : entries.values()) {
                maxNameW = Math.max(maxNameW, tr.getWidth(info.name) * textScale);
                maxBindW = Math.max(maxBindW, tr.getWidth(info.bind) * textScale);
            }
            int calcW = (int) Math.ceil(18.0f + maxNameW + 12.0f + maxBindW + 7.0f);
            this.width = Math.max(76, calcW);

            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), 1.0f);

            float headerY = y + 2.0f;
            drawKeyboardIcon(matrix, x + 7.5f, headerY + 6.0f, 4.2f, getSecondaryTextColor());
            drawRect(matrix, x + 14.0f, headerY + 3.5f, 1.0f, 5.0f, HUD_RIM);

            if (entries.isEmpty() && inChat) {
                float textY = headerY + (12.0f - tr.fontHeight * textScale) / 2.0f + 0.5f;
                drawScaledText(context, "HotKeys", x + 18.0f, textY, textScale, getSecondaryTextColor());
                return;
            }

            int idx = 0;
            for (Map.Entry<String, ModuleBindInfo> e : entries.entrySet()) {
                String key = e.getKey();
                ModuleBindInfo info = e.getValue();
                float anim = present.contains(key) ? animator.enter(key) : animator.exit(key);
                float slideX = (1.0f - anim) * 6.0f;
                float rowY = y + 2.0f + idx * 13.0f;
                float textY = rowY + (13.0f - tr.fontHeight * textScale) / 2.0f + 0.5f;

                int nameCol = info.enabled ? getAccentColor() : getSecondaryTextColor();
                drawScaledText(context, info.name, x + 18.0f + slideX, textY, textScale, multiplyAlpha(nameCol, anim));

                float bindW = tr.getWidth(info.bind) * textScale;
                drawScaledText(context, info.bind, x + width - 6.0f - bindW + slideX, textY, textScale, multiplyAlpha(getSecondaryTextColor(), anim));
                idx++;
            }

            entries.keySet().removeIf(k -> !present.contains(k) && !animator.isAnimating(k));
        }

        private record ModuleBindInfo(String name, String bind, boolean enabled) {
        }
    }

    // =========================================================================
    // 5. Cooldowns Widget (O0000O0000O00O)
    // =========================================================================

    private class CooldownsWidget extends HudWidget {
        private final List<CooldownItemEntry> activeCooldowns = new ArrayList<>();
        private final Set<Item> seenItems = new HashSet<>();

        CooldownsWidget() {
            super("Cooldowns", 12, 114, 150, 16);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return cooldowns.getValue() && (!activeCooldowns.isEmpty() || inChat);
        }

        @Override
        void update(float tickDelta) {
            activeCooldowns.clear();
            seenItems.clear();
            if (MC.player == null) return;

            ItemCooldownManager cdm = MC.player.getItemCooldownManager();
            PlayerInventory inv = MC.player.getInventory();
            scanInventoryList(inv.main, cdm);
            scanInventoryList(inv.armor, cdm);
            scanInventoryList(inv.offHand, cdm);
        }

        private void scanInventoryList(DefaultedList<ItemStack> items, ItemCooldownManager cdm) {
            for (ItemStack stack : items) {
                if (stack.isEmpty()) continue;
                Item item = stack.getItem();
                if (!seenItems.add(item)) continue;

                float progress = cdm.getCooldownProgress(stack, 0.0f);
                if (progress > 0.0f) {
                    String label = item == Items.ENCHANTED_GOLDEN_APPLE
                            ? "Чарка"
                            : stack.getName().getString().replaceAll("§.", "");
                    activeCooldowns.add(new CooldownItemEntry(label, stack, progress));
                }
            }
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            MatrixStack matrices = context.getMatrices();
            Matrix4f matrix = matrices.peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;
            float textScale = 0.76f;

            int count = activeCooldowns.size();
            this.width = 150;
            this.height = Math.max(16, 14 + count * 14 + (count > 0 ? 3 : 0));

            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), 1.0f);

            float headerY = y + 2.0f;
            drawStopwatchIcon(matrix, x + 8.0f, headerY + 6.0f, 4.2f, getSecondaryTextColor());
            drawRect(matrix, x + 14.0f, headerY + 3.5f, 1.0f, 5.0f, HUD_RIM);
            float titleY = headerY + (12.0f - tr.fontHeight * textScale) / 2.0f + 0.5f;
            drawScaledText(context, "Cooldowns", x + 18.0f, titleY, textScale, getSecondaryTextColor());

            int idx = 0;
            for (CooldownItemEntry entry : activeCooldowns) {
                float rowY = y + 15.0f + idx * 14.0f;
                float textY = rowY + (11.0f - tr.fontHeight * textScale) / 2.0f;

                matrices.push();
                matrices.translate(x + 17.0f, rowY + 1.0f, 200.0f);
                matrices.scale(0.50f, 0.50f, 1.0f);
                context.drawItem(entry.stack, 0, 0);
                matrices.pop();

                drawScaledText(context, entry.label, x + 27.0f, textY, textScale, TEXT_PRIMARY);

                String pctText = Math.round(entry.progress * 100.0f) + "%";
                float pctW = tr.getWidth(pctText) * textScale;
                drawScaledText(context, pctText, x + width - 6.0f - pctW, textY, textScale, getAccentColor());

                float barX = x + 27.0f;
                float barY = rowY + 11.5f;
                float barFullW = width - 33.0f;
                drawRoundedRect(matrix, barX, barY, barFullW, 1.6f, 0.6f, HUD_TRACK);
                float fillW = barFullW * MathHelper.clamp(entry.progress, 0.0f, 1.0f);
                if (fillW > 0.5f) {
                    drawRoundedRect(matrix, barX, barY, fillW, 1.6f, 0.6f, getAccentColor());
                }
                idx++;
            }
        }

        private record CooldownItemEntry(String label, ItemStack stack, float progress) {
        }
    }

    // =========================================================================
    // 6. Armor Widget (O0000O0000O00)
    // =========================================================================

    private class ArmorWidget extends HudWidget {
        private List<ItemStack> armorItems = List.of();

        ArmorWidget() {
            super("Armor", 210, 12, 34, 16);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return armor.getValue() && (!armorItems.isEmpty() || inChat);
        }

        @Override
        void update(float tickDelta) {
            if (MC.player == null) {
                armorItems = List.of();
                return;
            }
            List<ItemStack> list = new ArrayList<>(4);
            for (ItemStack s : MC.player.getInventory().armor) {
                if (!s.isEmpty()) list.add(s);
            }
            armorItems = list;
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            MatrixStack matrices = context.getMatrices();
            Matrix4f matrix = matrices.peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;

            int count = Math.max(1, armorItems.size());
            this.height = 16;
            this.width = 18 + count * 14 + 3;

            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), 1.0f);

            drawShieldIcon(matrix, x + 7.5f, y + height / 2.0f, 4.2f, getSecondaryTextColor());
            drawRect(matrix, x + 14.0f, y + (height - 6.0f) / 2.0f, 1.0f, 6.0f, HUD_RIM);

            if (armorItems.isEmpty()) return;

            int offsetX = 18;
            RenderSystem.setShaderGlintAlpha(0.0f);
            for (ItemStack stack : armorItems) {
                matrices.push();
                matrices.translate(x + offsetX, y + 2.5f, 200.0f);
                matrices.scale(0.70f, 0.70f, 1.0f);
                context.drawItem(stack, 0, 0);
                context.drawStackOverlay(tr, stack, 0, 0);
                matrices.pop();
                offsetX += 14;
            }
            RenderSystem.setShaderGlintAlpha(1.0f);
        }
    }

    // =========================================================================
    // 7. Coords Widget (O0000O0000O0O)
    // =========================================================================

    private class CoordsWidget extends HudWidget {
        CoordsWidget() {
            super("Coords", 295, 12, 100, 16);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return coords.getValue();
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            Matrix4f matrix = context.getMatrices().peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;
            float textScale = 0.76f;

            int px = (int) Math.floor(MC.player.getX());
            int py = (int) Math.floor(MC.player.getY());
            int pz = (int) Math.floor(MC.player.getZ());
            String text = "x:" + px + "  y:" + py + "  z:" + pz;

            this.height = 16;
            this.width = (int) Math.ceil(tr.getWidth(text) * textScale + 26.0f);

            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), 1.0f);

            drawGlobeIcon(matrix, x + 8.0f, y + height / 2.0f, 4.2f, getSecondaryTextColor());
            drawRect(matrix, x + 14.5f, y + (height - 6.0f) / 2.0f, 1.0f, 6.0f, HUD_RIM);

            float textY = y + (height - tr.fontHeight * textScale) / 2.0f + 0.5f;
            drawScaledText(context, text, x + 19.0f, textY, textScale, TEXT_PRIMARY);
        }
    }

    // =========================================================================
    // 8. BPS Widget (O0000O0000O000)
    // =========================================================================

    private class BpsWidget extends HudWidget {
        BpsWidget() {
            super("BPS", 295, 32, 68, 16);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return bps.getValue();
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            Matrix4f matrix = context.getMatrices().peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;
            float textScale = 0.76f;

            double dx = MC.player.getX() - MC.player.prevX;
            double dz = MC.player.getZ() - MC.player.prevZ;
            double speed = Math.sqrt(dx * dx + dz * dz) * 20.0;
            String text = String.format("%.1f bps", speed);

            this.height = 16;
            this.width = (int) Math.ceil(tr.getWidth(text) * textScale + 26.0f);

            drawTacticalPanel(matrix, x, y, width, height, 2.5f, 0.5f,
                    HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), 1.0f);

            drawRunnerIcon(matrix, x + 8.0f, y + height / 2.0f, 4.2f, getSecondaryTextColor());
            drawRect(matrix, x + 14.5f, y + (height - 6.0f) / 2.0f, 1.0f, 6.0f, HUD_RIM);

            float textY = y + (height - tr.fontHeight * textScale) / 2.0f + 0.5f;
            drawScaledText(context, text, x + 19.0f, textY, textScale, TEXT_PRIMARY);
        }
    }

    // =========================================================================
    // 9. Notifications Widget (O0000O0000OO0)
    // =========================================================================

    private class NotificationsWidget extends HudWidget {
        private static final int TOAST_W = 162;
        private static final int TOAST_H = 19;
        private static final long IN_MS = 320L;
        private static final long OUT_MS = 380L;

        private final Map<Integer, Float> smoothYMap = new HashMap<>();
        private long lastMs = 0L;

        NotificationsWidget() {
            super("Notifications", 12, 165, TOAST_W, TOAST_H);
        }

        @Override
        boolean isVisible(boolean inChat) {
            return notifications.getValue() && (!ACTIVE_NOTIFICATIONS.isEmpty() || inChat);
        }

        @Override
        void render(DrawContext context, float tickDelta, boolean inChat) {
            MatrixStack matrices = context.getMatrices();
            Matrix4f matrix = matrices.peek().getPositionMatrix();
            TextRenderer tr = MC.textRenderer;
            float textScale = 0.76f;

            int count = Math.max(1, ACTIVE_NOTIFICATIONS.size());
            this.width = TOAST_W;
            this.height = count * (TOAST_H + 4);

            long now = System.currentTimeMillis();
            float dt = lastMs == 0L ? 16.0f : Math.min(100.0f, now - lastMs);
            lastMs = now;
            float stackLerp = 1.0f - (float) Math.exp(-dt / 80.0f);

            if (ACTIVE_NOTIFICATIONS.isEmpty()) {
                smoothYMap.clear();
                drawTacticalPanel(matrix, x, y, TOAST_W, TOAST_H, 2.5f, 0.5f,
                        HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), 0.55f);
                drawBellIcon(matrix, x + 9.0f, y + TOAST_H / 2.0f, 4.2f, multiplyAlpha(getSecondaryTextColor(), 0.75f));
                float ty = y + (TOAST_H - tr.fontHeight * textScale) / 2.0f + 0.5f;
                drawScaledText(context, "Notifications", x + 18.0f, ty, textScale, multiplyAlpha(getSecondaryTextColor(), 0.75f));
                return;
            }

            Set<Integer> aliveIds = new HashSet<>();
            int index = 0;

            for (ToastNotification toast : ACTIVE_NOTIFICATIONS) {
                int id = System.identityHashCode(toast);
                aliveIds.add(id);

                long elapsed = now - toast.createdAt;
                long remaining = toast.durationMs - elapsed;
                float alpha = computeAlpha(elapsed, remaining);

                float targetY = y + index * (TOAST_H + 4);
                Float prevY = smoothYMap.get(id);
                float curY = prevY == null ? targetY : prevY + (targetY - prevY) * stackLerp;
                if (Math.abs(targetY - curY) < 0.3f) curY = targetY;
                smoothYMap.put(id, curY);
                index++;

                if (alpha <= 0.01f) continue;

                float offsetX = 0.0f;
                if (elapsed < IN_MS) {
                    float t = MathHelper.clamp((float) elapsed / IN_MS, 0.0f, 1.0f);
                    offsetX = (1.0f - easeOutBack(t)) * 24.0f;
                } else if (remaining < OUT_MS) {
                    float t = MathHelper.clamp(1.0f - (float) Math.max(0L, remaining) / OUT_MS, 0.0f, 1.0f);
                    offsetX = (t * t) * 36.0f;
                }

                float drawX = x + offsetX;
                drawTacticalPanel(matrix, drawX, curY, TOAST_W, TOAST_H, 2.5f, 0.5f,
                        HUD_RIM, HUD_BG, 9.0f, getAccentGlowColor(), alpha);

                int iconCol = toast.accentColor == DEFAULT_ACCENT ? getAccentColor() : toast.accentColor;
                drawBellIcon(matrix, drawX + 9.0f, curY + TOAST_H / 2.0f, 4.2f, multiplyAlpha(iconCol, alpha));

                float ty = curY + (TOAST_H - tr.fontHeight * textScale) / 2.0f + 0.5f;
                drawScaledText(context, toast.message, drawX + 18.0f, ty, textScale, multiplyAlpha(TEXT_PRIMARY, alpha));

                float lifeFrac = 1.0f - MathHelper.clamp((float) elapsed / (float) toast.durationMs, 0.0f, 1.0f);
                float barW = (TOAST_W - 6.0f) * lifeFrac;
                if (barW > 0.5f) {
                    drawRect(matrix, drawX + 3.0f, curY + TOAST_H - 2.0f, barW, 1.1f, multiplyAlpha(iconCol, alpha * 0.85f));
                }
            }

            smoothYMap.keySet().removeIf(id -> !aliveIds.contains(id));
        }

        private float computeAlpha(long elapsed, long remaining) {
            if (elapsed < IN_MS) {
                float t = MathHelper.clamp((float) elapsed / IN_MS, 0.0f, 1.0f);
                return 1.0f - (1.0f - t) * (1.0f - t);
            }
            if (remaining < OUT_MS) {
                float t = MathHelper.clamp((float) Math.max(0L, remaining) / OUT_MS, 0.0f, 1.0f);
                return 1.0f - (1.0f - t) * (1.0f - t);
            }
            return 1.0f;
        }

        private float easeOutBack(float t) {
            float c1 = 1.70158f;
            float c3 = c1 + 1.0f;
            float u = t - 1.0f;
            return 1.0f + c3 * u * u * u + c1 * u * u;
        }
    }

    // =========================================================================
    // Smooth Row Animator (O00000O0OO000O)
    // =========================================================================

    private static final class SmoothRowAnimator {
        private final long durationMs;
        private final Map<String, Float> progress = new HashMap<>();
        private final Map<String, Boolean> entering = new HashMap<>();
        private long lastTickMs = 0L;

        SmoothRowAnimator(long durationMs) {
            this.durationMs = durationMs;
        }

        private float step() {
            long now = System.currentTimeMillis();
            float dt = lastTickMs == 0L ? 16.0f : Math.min(100.0f, now - lastTickMs);
            lastTickMs = now;
            return dt / (float) Math.max(1L, durationMs);
        }

        float enter(String key) {
            float delta = step();
            entering.put(key, true);
            float val = Math.min(1.0f, progress.getOrDefault(key, 0.0f) + delta);
            progress.put(key, val);
            return val * val * (3.0f - 2.0f * val);
        }

        float exit(String key) {
            float delta = step();
            entering.put(key, false);
            float val = Math.max(0.0f, progress.getOrDefault(key, 1.0f) - delta);
            progress.put(key, val);
            return val * val * (3.0f - 2.0f * val);
        }

        boolean isAnimating(String key) {
            return progress.getOrDefault(key, 0.0f) > 0.01f;
        }
    }

    // =========================================================================
    // Target Consumables & Combat Target Resolution
    // =========================================================================

    private enum TrackedConsumable {
        ENCHANTED_GOLDEN_APPLE("Чарка", 150, Items.ENCHANTED_GOLDEN_APPLE),
        GOLDEN_APPLE("Гэпл", 30, Items.GOLDEN_APPLE),
        HEALING_POTION("Исцеление", 20, Items.POTION),
        ENDER_EYE("Дезка", 60, Items.ENDER_EYE),
        DRIED_KELP("Пласт", 20, Items.DRIED_KELP),
        NETHERITE_SCRAP("Трапка", 15, Items.NETHERITE_SCRAP),
        CHORUS_FRUIT("Хорус", 20, Items.CHORUS_FRUIT),
        TOTEM("Тотем", 15, Items.TOTEM_OF_UNDYING);

        final String label;
        final int cooldownSeconds;
        final Item item;

        TrackedConsumable(String label, int cooldownSeconds, Item item) {
            this.label = label;
            this.cooldownSeconds = cooldownSeconds;
            this.item = item;
        }

        ItemStack createStack() {
            ItemStack stack = new ItemStack(item);
            if (item == Items.POTION) {
                stack.set(DataComponentTypes.POTION_CONTENTS, new PotionContentsComponent(Potions.HEALING));
            }
            return stack;
        }

        static TrackedConsumable fromItem(Item item) {
            for (TrackedConsumable c : values()) {
                if (c.item == item) return c;
            }
            return null;
        }
    }

    private void updateTargetConsumableTracker() {
        if (MC.world == null || MC.player == null) return;
        long now = System.currentTimeMillis();

        for (PlayerEntity player : MC.world.getPlayers()) {
            if (player == MC.player) continue;
            UUID uuid = player.getUuid();

            // Detect completed eating/drinking (e.g. Golden Apple, Enchanted Apple, Potion, Chorus)
            int useLeft = player.getItemUseTimeLeft();
            int prevUseLeft = lastUsingTicks.getOrDefault(uuid, 0);
            Item activeItem = player.isUsingItem() ? player.getActiveItem().getItem() : Items.AIR;
            Item prevItem = lastUsingItem.getOrDefault(uuid, Items.AIR);

            if (prevUseLeft > 0 && prevUseLeft <= 3 && useLeft == 0 && prevItem != Items.AIR) {
                TrackedConsumable consumed = TrackedConsumable.fromItem(prevItem);
                if (consumed != null) {
                    recordTargetCooldown(uuid, consumed, now);
                }
            }
            lastUsingTicks.put(uuid, useLeft);
            lastUsingItem.put(uuid, activeItem);

            // Detect totem pop by tracking totem stack drop in offhand/mainhand
            int offTotems = player.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING) ? player.getOffHandStack().getCount() : 0;
            int mainTotems = player.getMainHandStack().isOf(Items.TOTEM_OF_UNDYING) ? player.getMainHandStack().getCount() : 0;
            int prevOff = lastOffhandTotems.getOrDefault(uuid, offTotems);
            int prevMain = lastMainhandTotems.getOrDefault(uuid, mainTotems);

            if ((prevOff > offTotems || prevMain > mainTotems) && player.hurtTime > 0) {
                recordTargetCooldown(uuid, TrackedConsumable.TOTEM, now);
            }
            lastOffhandTotems.put(uuid, offTotems);
            lastMainhandTotems.put(uuid, mainTotems);
        }
    }

    private void recordTargetCooldown(UUID uuid, TrackedConsumable consumable, long now) {
        TARGET_COOLDOWNS.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>())
                .put(consumable, now + consumable.cooldownSeconds * 1000L);
    }

    private void cleanupExpiredNotifications() {
        long now = System.currentTimeMillis();
        ACTIVE_NOTIFICATIONS.removeIf(n -> now - n.createdAt >= n.durationMs);
    }

    private LivingEntity resolveCombatTarget() {
        // 1. Check KillAura target via reflection
        if (killAuraModule != null) {
            try {
                if (killAuraGetTargetMethod != null) {
                    Object t = killAuraGetTargetMethod.invoke(killAuraModule);
                    if (t instanceof LivingEntity le && le.isAlive()) return le;
                }
                if (killAuraTargetField != null) {
                    Object t = killAuraTargetField.get(killAuraModule);
                    if (t instanceof LivingEntity le && le.isAlive()) return le;
                }
            } catch (Throwable ignored) {
            }
        }

        // 2. Fallback to recently attacked entity or crosshair living entity
        if (MC.player != null) {
            LivingEntity attacking = MC.player.getAttacking();
            if (attacking != null && attacking.isAlive() && (MC.player.age - MC.player.getLastAttackTime()) < 40) {
                return attacking;
            }
        }
        if (MC.targetedEntity instanceof LivingEntity le && le.isAlive()) {
            return le;
        }
        return null;
    }

    // =========================================================================
    // Reflection Integration with wtf.onetap ModuleManager
    // =========================================================================

    private void initReflectionIfNeeded() {
        if (reflectionInitialized) return;
        reflectionInitialized = true;

        String[] clientClasses = {"wtf.onetap.Moonward", "wtf.onetap.Main", "wtf.onetap.Client", "wtf.onetap.Onetap"};
        for (String clsName : clientClasses) {
            try {
                Class<?> cls = Class.forName(clsName);
                Object instance = null;
                for (Field f : cls.getDeclaredFields()) {
                    if (f.getType() == cls || f.getName().equalsIgnoreCase("instance") || f.getName().equals("INSTANCE")) {
                        f.setAccessible(true);
                        instance = f.get(null);
                        if (instance != null) break;
                    }
                }
                if (instance == null) {
                    for (Method m : cls.getDeclaredMethods()) {
                        if (m.getParameterCount() == 0 && (m.getName().equalsIgnoreCase("getInstance") || m.getName().equals("get"))) {
                            m.setAccessible(true);
                            instance = m.invoke(null);
                            if (instance != null) break;
                        }
                    }
                }
                if (instance != null) {
                    for (Method m : cls.getMethods()) {
                        if (m.getParameterCount() == 0 && m.getName().toLowerCase().contains("modulemanager")) {
                            moduleManagerInstance = m.invoke(instance);
                            break;
                        }
                    }
                    if (moduleManagerInstance == null) {
                        for (Field f : cls.getDeclaredFields()) {
                            if (f.getName().toLowerCase().contains("modulemanager")) {
                                f.setAccessible(true);
                                moduleManagerInstance = f.get(instance);
                                break;
                            }
                        }
                    }
                }
                if (moduleManagerInstance != null) break;
            } catch (Throwable ignored) {
            }
        }

        if (moduleManagerInstance != null) {
            for (Method m : moduleManagerInstance.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && Collection.class.isAssignableFrom(m.getReturnType())) {
                    getModulesMethod = m;
                    break;
                }
            }
        }

        try {
            isEnabledMethod = Module.class.getMethod("isEnabled");
        } catch (Throwable ignored) {
        }
        try {
            enabledField = Module.class.getDeclaredField("enabled");
            enabledField.setAccessible(true);
        } catch (Throwable ignored) {
        }
        try {
            getNameMethod = Module.class.getMethod("getName");
        } catch (Throwable ignored) {
        }
        try {
            nameField = Module.class.getDeclaredField("name");
            nameField.setAccessible(true);
        } catch (Throwable ignored) {
        }
        try {
            getKeyMethod = Module.class.getMethod("getKey");
        } catch (Throwable ignored) {
            try {
                getKeyMethod = Module.class.getMethod("getBind");
            } catch (Throwable ignored2) {
            }
        }
        try {
            keyField = Module.class.getDeclaredField("key");
            keyField.setAccessible(true);
        } catch (Throwable ignored) {
            try {
                keyField = Module.class.getDeclaredField("bind");
                keyField.setAccessible(true);
            } catch (Throwable ignored2) {
            }
        }

        // Locate KillAura module for TargetHud
        for (Object mod : getAllModules()) {
            String mName = readModuleName(mod);
            if (mName != null && mName.equalsIgnoreCase("KillAura")) {
                killAuraModule = mod;
                for (Method m : mod.getClass().getMethods()) {
                    if (m.getParameterCount() == 0 && LivingEntity.class.isAssignableFrom(m.getReturnType())) {
                        killAuraGetTargetMethod = m;
                        break;
                    }
                }
                for (Field f : mod.getClass().getDeclaredFields()) {
                    if (LivingEntity.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        killAuraTargetField = f;
                        break;
                    }
                }
                break;
            }
        }
    }

    private Collection<?> getAllModules() {
        if (moduleManagerInstance != null && getModulesMethod != null) {
            try {
                Object res = getModulesMethod.invoke(moduleManagerInstance);
                if (res instanceof Collection<?> col) return col;
            } catch (Throwable ignored) {
            }
        }
        return List.of();
    }

    private void updateModuleToggleNotifications() {
        if (!notifications.getValue() || !moduleToggleNotify.getValue()) return;
        for (Object mod : getAllModules()) {
            if (mod == this) continue;
            String name = readModuleName(mod);
            if (name == null) continue;
            boolean enabled = readModuleEnabled(mod);
            Boolean prev = lastModuleStates.put(name, enabled);
            if (prev != null && prev != enabled) {
                pushNotification(name + (enabled ? " включён" : " выключен"),
                        enabled ? getAccentColor() : 0xFFFF5252, 2200L);
            }
        }
    }

    private List<HotKeysWidget.ModuleBindInfo> collectActiveBoundModules() {
        List<HotKeysWidget.ModuleBindInfo> list = new ArrayList<>();
        for (Object mod : getAllModules()) {
            String name = readModuleName(mod);
            if (name == null) continue;
            int key = readModuleKey(mod);
            boolean enabled = readModuleEnabled(mod);
            if (key > 0 && enabled) {
                list.add(new HotKeysWidget.ModuleBindInfo(name, formatKeyName(key), true));
            }
        }
        list.sort(Comparator.comparing(a -> a.name));
        return list;
    }

    private String readModuleName(Object mod) {
        try {
            if (getNameMethod != null) return (String) getNameMethod.invoke(mod);
            if (nameField != null) return (String) nameField.get(mod);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private boolean readModuleEnabled(Object mod) {
        try {
            if (isEnabledMethod != null) return (Boolean) isEnabledMethod.invoke(mod);
            if (enabledField != null) return (Boolean) enabledField.get(mod);
        } catch (Throwable ignored) {
        }
        return false;
    }

    private int readModuleKey(Object mod) {
        try {
            if (getKeyMethod != null) return ((Number) getKeyMethod.invoke(mod)).intValue();
            if (keyField != null) return ((Number) keyField.get(mod)).intValue();
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private String formatKeyName(int keyCode) {
        if (keyCode <= 0) return "NONE";
        if (keyCode < 8) {
            return "M" + (keyCode + 1);
        }
        try {
            String raw = InputUtil.fromKeyCode(keyCode, 0).getTranslationKey();
            String cleaned = raw.replace("key.keyboard.", "").replace("key.mouse.", "M");
            return cleaned.toUpperCase();
        } catch (Throwable ignored) {
            return "KEY_" + keyCode;
        }
    }

    private DrawContext extractDrawContext(Object event) {
        for (String name : new String[]{"getContext", "getDrawContext", "context", "drawContext"}) {
            try {
                Method m = event.getClass().getMethod(name);
                Object v = m.invoke(event);
                if (v instanceof DrawContext dc) return dc;
            } catch (Throwable ignored) {
            }
            try {
                Field f = event.getClass().getDeclaredField(name);
                f.setAccessible(true);
                Object v = f.get(event);
                if (v instanceof DrawContext dc) return dc;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private float extractTickDelta(Object event) {
        for (String name : new String[]{"getTickDelta", "getPartialTicks", "tickDelta", "partialTicks"}) {
            try {
                Method m = event.getClass().getMethod(name);
                Object v = m.invoke(event);
                if (v instanceof Number n) return n.floatValue();
            } catch (Throwable ignored) {
            }
            try {
                Field f = event.getClass().getDeclaredField(name);
                f.setAccessible(true);
                Object v = f.get(event);
                if (v instanceof Number n) return n.floatValue();
            } catch (Throwable ignored) {
            }
        }
        return MC.getRenderTickCounter().getTickDelta(false);
    }

    // =========================================================================
    // Low-Level 2D Vector, Rounded Rect & Icon Primitives
    // =========================================================================

    private void drawScaledText(DrawContext context, String text, float x, float y, float scale, int color) {
        if (((color >>> 24) & 0xFF) < 3) return;
        MatrixStack matrices = context.getMatrices();
        matrices.push();
        matrices.translate(x, y, 0.0f);
        matrices.scale(scale, scale, 1.0f);
        context.drawText(MC.textRenderer, text, 0, 0, color, false);
        matrices.pop();
    }

    private static void drawRect(Matrix4f matrix, float x, float y, float w, float h, int color) {
        if (w <= 0.0f || h <= 0.0f || ((color >>> 24) & 0xFF) == 0) return;
        float a = ((color >>> 24) & 0xFF) / 255.0f;
        float r = ((color >> 16) & 0xFF) / 255.0f;
        float g = ((color >> 8) & 0xFF) / 255.0f;
        float b = (color & 0xFF) / 255.0f;

        RenderSystem.setShader(ShaderProgramKeys.POSITION_COLOR);
        BufferBuilder bb = Tessellator.getInstance().begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_COLOR);
        bb.vertex(matrix, x, y + h, 0.0f).color(r, g, b, a);
        bb.vertex(matrix, x + w, y + h, 0.0f).color(r, g, b, a);
        bb.vertex(matrix, x + w, y, 0.0f).color(r, g, b, a);
        bb.vertex(matrix, x, y, 0.0f).color(r, g, b, a);
        BufferRenderer.drawWithGlobalProgram(bb.end());
    }

    private static void drawRoundedRect(Matrix4f matrix, float x, float y, float w, float h, float radius, int color) {
        if (w <= 0.0f || h <= 0.0f || ((color >>> 24) & 0xFF) == 0) return;
        float r = Math.min(radius, Math.min(w, h) / 2.0f);
        if (r <= 0.25f) {
            drawRect(matrix, x, y, w, h, color);
            return;
        }

        float a = ((color >>> 24) & 0xFF) / 255.0f;
        float red = ((color >> 16) & 0xFF) / 255.0f;
        float green = ((color >> 8) & 0xFF) / 255.0f;
        float blue = (color & 0xFF) / 255.0f;

        RenderSystem.setShader(ShaderProgramKeys.POSITION_COLOR);
        BufferBuilder bb = Tessellator.getInstance().begin(VertexFormat.DrawMode.TRIANGLE_FAN, VertexFormats.POSITION_COLOR);

        float cx = x + w / 2.0f;
        float cy = y + h / 2.0f;
        bb.vertex(matrix, cx, cy, 0.0f).color(red, green, blue, a);

        int segs = 8;
        // Top-right corner
        addCornerArc(bb, matrix, x + w - r, y + r, r, -Math.PI / 2.0, 0.0, segs, red, green, blue, a);
        // Bottom-right corner
        addCornerArc(bb, matrix, x + w - r, y + h - r, r, 0.0, Math.PI / 2.0, segs, red, green, blue, a);
        // Bottom-left corner
        addCornerArc(bb, matrix, x + r, y + h - r, r, Math.PI / 2.0, Math.PI, segs, red, green, blue, a);
        // Top-left corner
        addCornerArc(bb, matrix, x + r, y + r, r, Math.PI, Math.PI * 1.5, segs, red, green, blue, a);
        // Close fan back to first point (x + w - r, y)
        bb.vertex(matrix, x + w - r, y, 0.0f).color(red, green, blue, a);

        BufferRenderer.drawWithGlobalProgram(bb.end());
    }

    private static void drawRoundedGradientRect(Matrix4f matrix, float x, float y, float w, float h, float radius, int leftColor, int rightColor) {
        if (w <= 0.0f || h <= 0.0f) return;
        float r = Math.min(radius, Math.min(w, h) / 2.0f);

        RenderSystem.setShader(ShaderProgramKeys.POSITION_COLOR);
        BufferBuilder bb = Tessellator.getInstance().begin(VertexFormat.DrawMode.TRIANGLE_FAN, VertexFormats.POSITION_COLOR);

        float cx = x + w / 2.0f;
        float cy = y + h / 2.0f;
        int midCol = lerpColor(leftColor, rightColor, 0.5f);
        emitGradientVertex(bb, matrix, cx, cy, x, w, leftColor, rightColor, midCol);

        int segs = 8;
        emitArcGradient(bb, matrix, x + w - r, y + r, r, -Math.PI / 2.0, 0.0, segs, x, w, leftColor, rightColor);
        emitArcGradient(bb, matrix, x + w - r, y + h - r, r, 0.0, Math.PI / 2.0, segs, x, w, leftColor, rightColor);
        emitArcGradient(bb, matrix, x + r, y + h - r, r, Math.PI / 2.0, Math.PI, segs, x, w, leftColor, rightColor);
        emitArcGradient(bb, matrix, x + r, y + r, r, Math.PI, Math.PI * 1.5, segs, x, w, leftColor, rightColor);
        emitGradientVertex(bb, matrix, x + w - r, y, x, w, leftColor, rightColor, null);

        BufferRenderer.drawWithGlobalProgram(bb.end());
    }

    private static void emitArcGradient(BufferBuilder bb, Matrix4f matrix, float cx, float cy, float r,
                                        double startAngle, double endAngle, int segs,
                                        float rectX, float rectW, int leftColor, int rightColor) {
        for (int i = 0; i <= segs; i++) {
            double ang = startAngle + (endAngle - startAngle) * ((double) i / segs);
            float vx = cx + (float) Math.cos(ang) * r;
            float vy = cy + (float) Math.sin(ang) * r;
            emitGradientVertex(bb, matrix, vx, vy, rectX, rectW, leftColor, rightColor, null);
        }
    }

    private static void emitGradientVertex(BufferBuilder bb, Matrix4f matrix, float vx, float vy,
                                           float rectX, float rectW, int leftColor, int rightColor, Integer overrideColor) {
        int col = overrideColor != null ? overrideColor : lerpColor(leftColor, rightColor, (vx - rectX) / Math.max(1.0f, rectW));
        float a = ((col >>> 24) & 0xFF) / 255.0f;
        float red = ((col >> 16) & 0xFF) / 255.0f;
        float green = ((col >> 8) & 0xFF) / 255.0f;
        float blue = (col & 0xFF) / 255.0f;
        bb.vertex(matrix, vx, vy, 0.0f).color(red, green, blue, a);
    }

    private static void drawRoundedOutline(Matrix4f matrix, float x, float y, float w, float h, float radius, float thickness, int color) {
        if (w <= 0.0f || h <= 0.0f || thickness <= 0.0f || ((color >>> 24) & 0xFF) == 0) return;
        float outerR = Math.min(radius, Math.min(w, h) / 2.0f);
        float innerR = Math.max(0.0f, outerR - thickness);

        float a = ((color >>> 24) & 0xFF) / 255.0f;
        float red = ((color >> 16) & 0xFF) / 255.0f;
        float green = ((color >> 8) & 0xFF) / 255.0f;
        float blue = (color & 0xFF) / 255.0f;

        RenderSystem.setShader(ShaderProgramKeys.POSITION_COLOR);
        BufferBuilder bb = Tessellator.getInstance().begin(VertexFormat.DrawMode.TRIANGLE_STRIP, VertexFormats.POSITION_COLOR);

        int segs = 8;
        emitRingCorner(bb, matrix, x + w - outerR, y + outerR, outerR, innerR, -Math.PI / 2.0, 0.0, segs, red, green, blue, a);
        emitRingCorner(bb, matrix, x + w - outerR, y + h - outerR, outerR, innerR, 0.0, Math.PI / 2.0, segs, red, green, blue, a);
        emitRingCorner(bb, matrix, x + outerR, y + h - outerR, outerR, innerR, Math.PI / 2.0, Math.PI, segs, red, green, blue, a);
        emitRingCorner(bb, matrix, x + outerR, y + outerR, outerR, innerR, Math.PI, Math.PI * 1.5, segs, red, green, blue, a);

        // Close loop
        bb.vertex(matrix, x + w - outerR, y, 0.0f).color(red, green, blue, a);
        bb.vertex(matrix, x + w - outerR, y + thickness, 0.0f).color(red, green, blue, a);

        BufferRenderer.drawWithGlobalProgram(bb.end());
    }

    private static void emitRingCorner(BufferBuilder bb, Matrix4f matrix, float cx, float cy, float rOut, float rIn,
                                       double startAngle, double endAngle, int segs,
                                       float r, float g, float b, float a) {
        for (int i = 0; i <= segs; i++) {
            double ang = startAngle + (endAngle - startAngle) * ((double) i / segs);
            float cos = (float) Math.cos(ang);
            float sin = (float) Math.sin(ang);
            bb.vertex(matrix, cx + cos * rOut, cy + sin * rOut, 0.0f).color(r, g, b, a);
            bb.vertex(matrix, cx + cos * rIn, cy + sin * rIn, 0.0f).color(r, g, b, a);
        }
    }

    private static void addCornerArc(BufferBuilder bb, Matrix4f matrix, float cx, float cy, float r,
                                     double startAngle, double endAngle, int segs,
                                     float red, float green, float blue, float a) {
        for (int i = 0; i <= segs; i++) {
            double ang = startAngle + (endAngle - startAngle) * ((double) i / segs);
            bb.vertex(matrix, cx + (float) Math.cos(ang) * r, cy + (float) Math.sin(ang) * r, 0.0f).color(red, green, blue, a);
        }
    }

    private static void drawTexturedQuad(Matrix4f matrix, Identifier texture, float x, float y, float w, float h,
                                         float u0, float v0, float u1, float v1, int color) {
        float a = ((color >>> 24) & 0xFF) / 255.0f;
        float r = ((color >> 16) & 0xFF) / 255.0f;
        float g = ((color >> 8) & 0xFF) / 255.0f;
        float b = (color & 0xFF) / 255.0f;

        RenderSystem.setShaderTexture(0, texture);
        RenderSystem.setShader(ShaderProgramKeys.POSITION_TEX_COLOR);
        BufferBuilder bb = Tessellator.getInstance().begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_TEX_COLOR);
        bb.vertex(matrix, x, y + h, 0.0f).texture(u0, v1).color(r, g, b, a);
        bb.vertex(matrix, x + w, y + h, 0.0f).texture(u1, v1).color(r, g, b, a);
        bb.vertex(matrix, x + w, y, 0.0f).texture(u1, v0).color(r, g, b, a);
        bb.vertex(matrix, x, y, 0.0f).texture(u0, v0).color(r, g, b, a);
        BufferRenderer.drawWithGlobalProgram(bb.end());
    }

    // Crisp vector icons matching Debuda's icon set (logo, shield, globe, running, stopwatch, keyboard, potion, notification, pulse)
    private static void drawDebudaLogoIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawDiamond(matrix, cx, cy, r, color);
        drawDiamond(matrix, cx, cy, r * 0.45f, HUD_BG);
    }

    private static void drawDiamond(Matrix4f matrix, float cx, float cy, float r, int color) {
        float a = ((color >>> 24) & 0xFF) / 255.0f;
        float red = ((color >> 16) & 0xFF) / 255.0f;
        float green = ((color >> 8) & 0xFF) / 255.0f;
        float blue = (color & 0xFF) / 255.0f;

        RenderSystem.setShader(ShaderProgramKeys.POSITION_COLOR);
        BufferBuilder bb = Tessellator.getInstance().begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_COLOR);
        bb.vertex(matrix, cx, cy - r, 0.0f).color(red, green, blue, a);
        bb.vertex(matrix, cx - r, cy, 0.0f).color(red, green, blue, a);
        bb.vertex(matrix, cx, cy + r, 0.0f).color(red, green, blue, a);
        bb.vertex(matrix, cx + r, cy, 0.0f).color(red, green, blue, a);
        BufferRenderer.drawWithGlobalProgram(bb.end());
    }

    private static void drawShieldIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawRoundedRect(matrix, cx - r * 0.75f, cy - r * 0.85f, r * 1.5f, r * 1.15f, 1.0f, color);
        drawDiamond(matrix, cx, cy + r * 0.35f, r * 0.65f, color);
    }

    private static void drawGlobeIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawRoundedOutline(matrix, cx - r, cy - r, r * 2.0f, r * 2.0f, r, 0.85f, color);
        drawRect(matrix, cx - r * 0.85f, cy - 0.35f, r * 1.7f, 0.7f, color);
        drawRect(matrix, cx - 0.35f, cy - r * 0.85f, 0.7f, r * 1.7f, color);
    }

    private static void drawRunnerIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawRoundedRect(matrix, cx - 0.5f, cy - r, 1.8f, 1.8f, 0.9f, color);
        drawRect(matrix, cx - 1.2f, cy - r * 0.35f, 2.2f, r * 0.85f, color);
        drawRect(matrix, cx - 2.2f, cy + r * 0.35f, 1.8f, 0.9f, color);
        drawRect(matrix, cx + 0.6f, cy + r * 0.45f, 1.8f, 0.9f, color);
    }

    private static void drawStopwatchIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawRect(matrix, cx - 1.0f, cy - r - 1.1f, 2.0f, 0.9f, color);
        drawRoundedOutline(matrix, cx - r, cy - r + 0.3f, r * 2.0f, r * 2.0f, r, 0.85f, color);
        drawRect(matrix, cx - 0.35f, cy - r * 0.45f, 0.7f, r * 0.65f, color);
        drawRect(matrix, cx - 0.35f, cy + 0.1f, r * 0.55f, 0.7f, color);
    }

    private static void drawKeyboardIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawRoundedOutline(matrix, cx - r, cy - r * 0.7f, r * 2.0f, r * 1.4f, 1.0f, 0.8f, color);
        drawRect(matrix, cx - r * 0.55f, cy - 0.8f, 0.9f, 0.8f, color);
        drawRect(matrix, cx - 0.45f, cy - 0.8f, 0.9f, 0.8f, color);
        drawRect(matrix, cx + r * 0.35f, cy - 0.8f, 0.9f, 0.8f, color);
        drawRect(matrix, cx - r * 0.45f, cy + 0.5f, r * 0.9f, 0.7f, color);
    }

    private static void drawPotionBottleIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawRect(matrix, cx - 1.0f, cy - r, 2.0f, 1.2f, color);
        drawRoundedRect(matrix, cx - r * 0.7f, cy - r * 0.45f, r * 1.4f, r * 1.45f, 1.8f, color);
    }

    private static void drawBellIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawRoundedRect(matrix, cx - r * 0.65f, cy - r * 0.75f, r * 1.3f, r * 1.2f, 1.6f, color);
        drawRect(matrix, cx - r * 0.85f, cy + r * 0.35f, r * 1.7f, 0.85f, color);
        drawRect(matrix, cx - 0.7f, cy + r * 0.65f, 1.4f, 0.8f, color);
    }

    private static void drawPulseHeartIcon(Matrix4f matrix, float cx, float cy, float r, int color) {
        drawDiamond(matrix, cx, cy, r, color);
    }

    private static final class ToastNotification {
        final String message;
        final int accentColor;
        final long createdAt;
        final long durationMs;

        ToastNotification(String message, int accentColor, long createdAt, long durationMs) {
            this.message = message;
            this.accentColor = accentColor;
            this.createdAt = createdAt;
            this.durationMs = durationMs;
        }
    }
}
