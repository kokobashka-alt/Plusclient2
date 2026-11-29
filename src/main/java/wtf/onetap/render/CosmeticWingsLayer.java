package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.RenderLayerParent;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import wtf.onetap.Onetap;
import wtf.onetap.module.Cosmetics;

/**
 * Draws the wings chosen in the Cosmetics module on each visible player. Every player keeps their own animation
 * controller, so the wings of different players move independently.
 */
public final class CosmeticWingsLayer extends RenderLayer<AvatarRenderState, PlayerModel> {
   private static final double BODY_Y_OFFSET = -0.0625;
   private static final double CHEST_ARMOR_Z_OFFSET = 0.0625;

   private final Map<UUID, WingAnimationController> controllers = new HashMap<>();

   public CosmeticWingsLayer(RenderLayerParent<AvatarRenderState, PlayerModel> parent) {
      super(parent);
   }

   @Override
   public void submit(PoseStack poseStack, SubmitNodeCollector collector, int packedLight, AvatarRenderState state, float limbSwing, float limbSwingAmount) {
      Minecraft minecraft = Minecraft.getInstance();
      Cosmetics cosmetics = Onetap.MODULE_MANAGER.get(Cosmetics.class);
      if (cosmetics == null || !cosmetics.isEnabled() || !cosmetics.isWingsOn()) {
         return;
      }

      if (minecraft.level == null || !(minecraft.level.getEntity(state.id) instanceof Player player) || state.isInvisible) {
         return;
      }

      WingType type = cosmetics.getWingType();
      WingAnimationController controller = this.controllers.get(player.getUUID());
      if (controller == null || controller.getType() != type) {
         controller = new WingAnimationController(type);
         this.controllers.put(player.getUUID(), controller);
      }

      controller.tick(player);
      WingAnimationController active = controller;
      float partialTick = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
      int packed = packedLight;

      poseStack.pushPose();
      try {
         double chestOffset = player.getItemBySlot(EquipmentSlot.CHEST).isEmpty() ? 0.0 : CHEST_ARMOR_Z_OFFSET;
         poseStack.translate(0.0, BODY_Y_OFFSET, chestOffset);
         ((PlayerModel) this.getParentModel()).body.translateAndRotate(poseStack);
         collector.submitCustomGeometry(
            poseStack,
            RenderTypes.entityCutout(type.getTexture()),
            (pose, vertices) -> {
               PoseStack geometryPose = new PoseStack();
               geometryPose.mulPose(pose.pose());
               type.getModel().render(
                  active.getAnimator(), partialTick, geometryPose, vertices, packed, OverlayTexture.NO_OVERLAY, 1.0F, 1.0F, 1.0F, 1.0F
               );
            }
         );
      } finally {
         poseStack.popPose();
      }
   }
}
