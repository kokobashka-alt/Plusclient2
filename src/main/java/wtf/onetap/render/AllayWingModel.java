package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

/** Allay wings: two sprite parts, one on each side, driven by the first bone of the avian animator. */
public final class AllayWingModel extends WingModel {
   private final TexturedModelPart root = createPart(0, 0);
   private final TexturedModelPart wing = ExtrudedSpriteModelPart.create(0.0F, -8.0F, 0.0F, 16, 16, 0, 0, 64, 64);
   private final TexturedModelPart mirroredWing;

   public AllayWingModel() {
      this.wing.setPivot(0.5F, 1.0F, 2.0F);
      this.mirroredWing = ExtrudedSpriteModelPart.create(-16.0F, -8.0F, 0.0F, 16, 16, 16, 0, 64, 64);
      this.mirroredWing.setPivot(-0.5F, 1.0F, 2.0F);
      this.root.addChild(this.wing);
      this.root.addChild(this.mirroredWing);
   }

   @Override
   public void render(
      WingAnimator animator, float delta, PoseStack matrices, VertexConsumer vertices, int light, int overlay, float red, float green, float blue, float alpha
   ) {
      AvianWingAnimator avian = (AvianWingAnimator) animator;
      applyMirroredRotation(this.wing, this.mirroredWing, avian.getBoneRotation(0, delta));
      this.root.render(matrices, vertices, light, overlay, red, green, blue, alpha);
   }
}
