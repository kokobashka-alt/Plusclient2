package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.client.model.geom.builders.CubeDeformation;
import net.minecraft.client.model.geom.builders.CubeListBuilder;
import net.minecraft.client.model.geom.builders.LayerDefinition;
import net.minecraft.client.model.geom.builders.MeshDefinition;
import net.minecraft.client.model.geom.builders.PartDefinition;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.RenderLayerParent;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import com.mojang.math.Axis;
import wtf.onetap.Onetap;
import wtf.onetap.module.Cosmetics;

/**
 * Santa hat drawn above the head of the local player and, when enabled, of friends. The brim, lower and upper parts
 * are bent by a spring-damper motion state that reacts to the player's movement and to jumping.
 */
public final class CosmeticSantaHatLayer extends RenderLayer<AvatarRenderState, PlayerModel> {
   private static final Identifier TEXTURE = Identifier.fromNamespaceAndPath("onetap", "textures/cosmetics/hats/santa_hat.png");
   private static final ModelPart HAT = bakeHat();
   private static final Map<Player, HatMotionState> STATES = new WeakHashMap<>();

   public CosmeticSantaHatLayer(RenderLayerParent<AvatarRenderState, PlayerModel> parent) {
      super(parent);
   }

   private static ModelPart bakeHat() {
      MeshDefinition mesh = new MeshDefinition();
      PartDefinition root = mesh.getRoot().addOrReplaceChild("santa_hat", CubeListBuilder.create(), PartPose.offsetAndRotation(0.0F, 0.0F, 0.0F, 0.0F, radians(90.0F), 0.0F));
      root.addOrReplaceChild(
         "tip",
         CubeListBuilder.create().texOffs(0, 0).addBox(-2.5F, -5.0F, -1.5F, 3.0F, 3.0F, 3.0F),
         PartPose.offsetAndRotation(-0.53024F, -10.61642F, 0.0F, 0.0F, 0.0F, radians(-60.0F))
      );
      root.addOrReplaceChild(
         "upper",
         CubeListBuilder.create().texOffs(0, 0).addBox(-3.0F, -3.0F, -3.0F, 6.0F, 4.0F, 6.0F),
         PartPose.offsetAndRotation(-1.03024F, -9.75039F, 0.0F, 0.0F, 0.0F, radians(-50.0F))
      );
      root.addOrReplaceChild(
         "lower",
         CubeListBuilder.create().texOffs(0, 0).addBox(-5.0F, -2.0F, -4.0F, 9.0F, 3.0F, 8.0F),
         PartPose.offsetAndRotation(-0.2892F, -8.72718F, 0.0F, 0.0F, 0.0F, radians(-20.0F))
      );
      root.addOrReplaceChild(
         "pom",
         CubeListBuilder.create().texOffs(0, 16).addBox(-3.09808F, -2.16987F, -2.0F, 4.0F, 4.0F, 4.0F),
         PartPose.offsetAndRotation(-5.78024F, -12.11642F, 0.0F, 0.0F, 0.0F, radians(15.0F))
      );
      root.addOrReplaceChild(
         "brim",
         CubeListBuilder.create().texOffs(0, 16).addBox(-5.5F, -1.0F, -4.5F, 10.0F, 4.0F, 9.0F, new CubeDeformation(0.1F)),
         PartPose.offsetAndRotation(-0.2892F, -8.72718F, 0.0F, 0.0F, 0.0F, radians(-15.0F))
      );
      return LayerDefinition.create(mesh, 64, 32).bakeRoot().getChild("santa_hat");
   }

   @Override
   public void submit(PoseStack poseStack, SubmitNodeCollector collector, int packedLight, AvatarRenderState state, float limbSwing, float limbSwingAmount) {
      Minecraft minecraft = Minecraft.getInstance();
      Cosmetics cosmetics = Onetap.MODULE_MANAGER.get(Cosmetics.class);
      if (cosmetics == null || !cosmetics.isEnabled() || !cosmetics.isSantaHatOn()) {
         return;
      }

      if (minecraft.player == null || minecraft.level == null || state.isInvisible || state.isSpectator) {
         return;
      }

      if (!(minecraft.level.getEntity(state.id) instanceof Player player) || !shouldWear(player, minecraft.player, cosmetics)) {
         return;
      }

      HatMotionState motion = STATES.computeIfAbsent(player, p -> new HatMotionState());
      motion.update(player, state.bodyRot + state.yRot, minecraft.isPaused());

      poseStack.pushPose();
      try {
         PlayerModel model = (PlayerModel) this.getParentModel();
         model.head.translateAndRotate(poseStack);
         poseStack.translate(0.0F, -Mth.clamp(motion.lift.angle, 0.0F, 1.0F) / 16.0F, 0.0F);
         HAT.translateAndRotate(poseStack);
         RenderType renderType = RenderTypes.entityCutout(TEXTURE);
         submitPart("brim", poseStack, collector, renderType, packedLight);
         submitPart("lower", poseStack, collector, renderType, packedLight);
         bend(poseStack, -0.2892F, -8.72718F, motion.pitch.angle, motion.roll.angle);
         submitPart("upper", poseStack, collector, renderType, packedLight);
         bend(poseStack, -1.03024F, -9.75039F, motion.pitch.angle * 0.65F, motion.roll.angle * 0.5F);
         submitPart("tip", poseStack, collector, renderType, packedLight);
         submitPart("pom", poseStack, collector, renderType, packedLight);
      } finally {
         poseStack.popPose();
      }
   }

   private static boolean shouldWear(Player player, Player local, Cosmetics cosmetics) {
      if (player.getUUID().equals(local.getUUID())) {
         return true;
      }

      return cosmetics.isSantaHatForFriends()
         && Onetap.FRIEND_MANAGER.isFriend(player.getGameProfile().name());
   }

   private static void submitPart(String name, PoseStack poseStack, SubmitNodeCollector collector, RenderType renderType, int light) {
      collector.submitModelPart(HAT.getChild(name), poseStack, renderType, light, OverlayTexture.NO_OVERLAY, null);
   }

   /** Rotates around a pivot in model pixels, the way the hat's bent parts are posed. Angles are in degrees. */
   private static void bend(PoseStack poseStack, float pivotX, float pivotY, float pitchDegrees, float rollDegrees) {
      poseStack.translate(pivotX / 16.0F, pivotY / 16.0F, 0.0F);
      poseStack.mulPose(Axis.XP.rotationDegrees(pitchDegrees));
      poseStack.mulPose(Axis.ZP.rotationDegrees(rollDegrees));
      poseStack.translate(-pivotX / 16.0F, -pivotY / 16.0F, 0.0F);
   }

   private static float radians(float degrees) {
      return (float) Math.toRadians(degrees);
   }

   /** One damped spring: the current angle and its speed, pulled towards a target. */
   private static final class Spring {
      private float angle;
      private float velocity;

      private void pullTowards(float target, float dt) {
         float offset = this.angle - target;
         float accel = this.velocity + 16.0F * offset;
         float decay = (float) Math.exp((double) (-16.0F * dt));
         this.angle = target + (offset + accel * dt) * decay;
         this.velocity = (this.velocity - 16.0F * accel * dt) * decay;
      }

      private void reset() {
         this.angle = 0.0F;
         this.velocity = 0.0F;
      }
   }

   /** Per-player hat motion: pitch follows forward movement, roll follows sideways movement, lift follows jumping. */
   private static final class HatMotionState {
      private final Spring pitch = new Spring();
      private final Spring roll = new Spring();
      private final Spring lift = new Spring();
      private long lastNanos;

      private void update(Player player, float bodyYawDegrees, boolean paused) {
         long now = System.nanoTime();
         float dt = this.lastNanos == 0L ? 0.0F : (float) (now - this.lastNanos) * 1.0E-9F;
         this.lastNanos = now;
         if (paused || dt <= 0.0F) {
            return;
         }

         double dx = player.getX() - player.xo;
         double dy = player.getY() - player.yo;
         double dz = player.getZ() - player.zo;
         if (dt > 0.3F || dx * dx + dy * dy + dz * dz > 16.0) {
            this.pitch.reset();
            this.roll.reset();
            this.lift.reset();
            return;
         }

         float yaw = radians(bodyYawDegrees);
         float sin = (float) Math.sin(yaw);
         float cos = (float) Math.cos(yaw);
         float forward = (float) (dx * cos + dz * sin);
         float side = (float) (dz * cos - dx * sin);
         float air = player.onGround() ? 0.0F : Math.max(0.0F, (float) (-dy) - 0.04F);
         float tilt = Math.min(air * 65.0F, 48.0F);

         this.pitch.pullTowards(Mth.clamp(forward * 100.0F, -28.0F, 28.0F), dt);
         this.roll.pullTowards(tilt - Mth.clamp(side * 52.0F, -14.0F, 14.0F), dt);
         this.lift.pullTowards(Math.min(air * 2.5F, 1.0F), dt);
      }
   }
}
