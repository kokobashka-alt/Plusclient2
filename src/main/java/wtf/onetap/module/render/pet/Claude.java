package wtf.onetap.module.render.pet;

import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFW;
import wtf.onetap.annotation.EventTarget;
import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.event.AttackEntityEvent;
import wtf.onetap.event.BlockBreakEvent;
import wtf.onetap.event.BlockPlacedEvent;
import wtf.onetap.event.MouseClickEvent;
import wtf.onetap.event.Render3DEvent;
import wtf.onetap.event.ReceivePacketEvent;
import wtf.onetap.event.TickEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.FloatSetting;
import wtf.onetap.setting.ModeSetting;

/**
 * Clawd / Verity: a 3D companion that walks next to the player in the world.
 * Replaces the ruhtles Claude module and its ClawdEvents listener in one class.
 */
@ModuleInformation(name = "Claude", description = "3D-компаньон Clawd / Verity: ходит за игроком, спит, строит и реагирует", category = Category.RENDER)
public final class Claude extends Module {
    public final ModeSetting skin = new ModeSetting("Скин", "Какой питомец ходит за тобой", "Clawd", "Verity").build();
    public final FloatSetting scale = new FloatSetting("Размер", 1.0F, 0.5F, 2.0F, 0.05F).build();
    public final BooleanSetting sleep = new BooleanSetting("Сон", true).build();
    public final FloatSetting sleepDelay = new FloatSetting("Задержка сна (сек)", 6.0F, 2.0F, 60.0F, 1.0F)
        .visibleWhen(() -> sleep.getValue()).build();
    public final BooleanSetting building = new BooleanSetting("Стройка", true).build();
    public final BooleanSetting typing = new BooleanSetting("Печать", true).build();
    public final BooleanSetting alerts = new BooleanSetting("Тревога", true).build();
    public final BooleanSetting mentions = new BooleanSetting("Упоминания", true).build();
    public final BooleanSetting reactions = new BooleanSetting("Реакции на клик", true).build();
    public final BooleanSetting lighting = new BooleanSetting("Освещение", true).build();
    public final BooleanSetting shadow = new BooleanSetting("Тень", true).build();

    private boolean wasOnGround = true;

    private static ClawdCompanion pet() {
        return ClawdCompanion.get();
    }

    @EventTarget
    private void onTick(TickEvent event) {
        Minecraft mc = MINECRAFT;
        if (mc.player == null) return;
        pet().tick();
        // Jump detection: leaving the ground while moving up counts as a jump.
        boolean ground = mc.player.isOnGround();
        if (wasOnGround && !ground && mc.player.getDeltaMovement().y > 0.2) pet().hop();
        wasOnGround = ground;
    }

    @EventTarget
    private void onRender(Render3DEvent event) {
        if (!pet().active()) return;
        Matrix4f matrix = new Matrix4f(event.getMatrix4f()).mul(event.getMatrix4f2());
        pet().render(new PetWorld(matrix, event.getVec3()), event.getFloatValue());
    }

    @EventTarget
    private void onMouse(MouseClickEvent event) {
        if (event.getButton() != GLFW.GLFW_MOUSE_BUTTON_RIGHT || event.getAction() != GLFW.GLFW_PRESS) return;
        Minecraft mc = MINECRAFT;
        if (!pet().active() || mc.player == null || mc.gui.screen() != null) return;
        if (reactions.getValue() && pet().onRightClick()) {
            event.cancel();
        }
    }

    @EventTarget
    private void onPlace(BlockPlacedEvent event) {
        if (pet().active() && building.getValue()) pet().react(ClawdCompanion.State.BUILDING, 50);
    }

    @EventTarget
    private void onBreak(BlockBreakEvent event) {
        if (pet().active() && building.getValue()) pet().react(ClawdCompanion.State.BUILDING, 40);
    }

    @EventTarget
    private void onAttack(AttackEntityEvent event) {
        if (event.getEntity() != null) pet().onHit();
    }

    @EventTarget
    private void onPacket(ReceivePacketEvent event) {
        if (!pet().active() || !mentions.getValue() || MINECRAFT.player == null) return;
        String text;
        if (event.getPacket() instanceof ClientboundSystemChatPacket system) {
            text = system.content().getString();
        } else if (event.getPacket() instanceof ClientboundPlayerChatPacket chat) {
            text = chat.body().content();
        } else {
            return;
        }
        String name = MINECRAFT.player.getGameProfile().name();
        if (name == null || name.isEmpty() || text == null) return;
        String lower = text.toLowerCase(Locale.ROOT);
        String own = name.toLowerCase(Locale.ROOT);
        if (lower.contains(own) && !lower.startsWith("<" + own + ">") && !lower.startsWith(own + ":")) {
            pet().react(ClawdCompanion.State.NOTIFY, 70);
        }
    }

    @Override
    public void onDisable() {
        wasOnGround = true;
    }
}
