package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

/** Two flat insect wings on a shared root part. The right wing is drawn and the left one is mirrored from it. */
public final class InsectoidWingModel extends WingModel {
   private final TexturedModelPart root = createPart(0, 0);
   private final TexturedModelPart rightWing = createPart(0, 0);
   private final TexturedModelPart leftWing;

   public InsectoidWingModel() {
      this.rightWing.addBox(0.0F, -8.0F, 0.0F, 19, 24, 0);
      this.rightWing.setPivot(0.0F, 2.0F, 2.5F);
      this.leftWing = createPart(0, 24);
      this.leftWing.addBox(-19.0F, -8.0F, 0.0F, 19, 24, 0);
      this.leftWing.setPivot(0.0F, 2.0F, 2.5F);
      this.root.addChild(this.rightWing);
      this.root.addChild(this.leftWing);
   }

   @Override
   public void render(
      WingAnimator animator, float delta, PoseStack matrices, VertexConsumer vertices, int light, int overlay, float red, float green, float blue, float alpha
   ) {
      InsectoidWingAnimator insectoid = (InsectoidWingAnimator) animator;
      applyMirroredRotation(this.rightWing, this.leftWing, insectoid.getRotation(delta));
      this.root.render(matrices, vertices, light, overlay, red, green, blue, alpha);
   }
}
