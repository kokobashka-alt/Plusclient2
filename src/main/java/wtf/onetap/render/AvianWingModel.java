package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

/**
 * Bird wing: four bones on each side, each bone with a chain of child bones, and a feather sprite on each bone. The
 * left side is mirrored from the right side, so only one set is animated.
 */
public final class AvianWingModel extends WingModel {
   private final TexturedModelPart root = createPart(0, 0);
   private final TexturedModelPart[] bones;
   private final TexturedModelPart[] mirroredBones;
   private final TexturedModelPart[] feathers;
   private final TexturedModelPart[] mirroredFeathers;

   public AvianWingModel() {
      TexturedModelPart shoulder = boxPart(0, 28, 0.0F, -1.5F, -1.5F, 5, 3, 3, 1.5F, 5.5F, 2.5F);
      TexturedModelPart mirroredShoulder = boxPart(0, 34, -5.0F, -1.5F, -1.5F, 5, 3, 3, -1.5F, 5.5F, 2.5F);
      TexturedModelPart upperArm = boxPart(0, 0, -0.1F, -1.1F, -2.0F, 7, 3, 4, 4.7F, -0.6F, 0.1F);
      TexturedModelPart mirroredUpperArm = boxPart(0, 7, -6.9F, -1.1F, -2.0F, 7, 3, 4, -4.7F, -0.6F, 0.1F);
      TexturedModelPart forearm = boxPart(22, 0, 0.0F, -1.5F, -1.5F, 9, 3, 3, 6.5F, 0.2F, 0.1F);
      TexturedModelPart mirroredForearm = boxPart(22, 6, -9.0F, -1.5F, -1.5F, 9, 3, 3, -6.5F, 0.2F, 0.1F);
      TexturedModelPart hand = boxPart(46, 0, 0.0F, -1.0F, -1.0F, 5, 2, 2, 8.5F, 0.0F, 0.0F);
      TexturedModelPart mirroredHand = boxPart(46, 4, -5.0F, -1.0F, -1.0F, 5, 2, 2, -8.5F, 0.0F, 0.0F);

      shoulder.addChild(upperArm);
      mirroredShoulder.addChild(mirroredUpperArm);
      upperArm.addChild(forearm);
      mirroredUpperArm.addChild(mirroredForearm);
      forearm.addChild(hand);
      mirroredForearm.addChild(mirroredHand);

      TexturedModelPart shoulderFeather = extrudedPart(0.0F, 0.0F, -1.0F, 6, 8, 6, 40, 0.4F, 0.0F, 1.0F);
      TexturedModelPart mirroredShoulderFeather = extrudedPart(-6.0F, 0.0F, -1.0F, 6, 8, 0, 40, -0.4F, 0.0F, 1.0F);
      TexturedModelPart upperFeather = extrudedPart(0.0F, 0.0F, -0.5F, 10, 14, 10, 14, 0.0F, 1.5F, 1.0F);
      TexturedModelPart mirroredUpperFeather = extrudedPart(-10.0F, 0.0F, -0.5F, 10, 14, 0, 14, 0.0F, 1.5F, 1.0F);
      TexturedModelPart lowerFeather = extrudedPart(-2.0F, 0.0F, -0.5F, 11, 12, 31, 14, 0.0F, 1.0F, 0.0F);
      TexturedModelPart mirroredLowerFeather = extrudedPart(-9.0F, 0.0F, -0.5F, 11, 12, 20, 14, 0.0F, 1.0F, 0.0F);
      TexturedModelPart tipFeather = extrudedPart(0.0F, -2.1F, -0.5F, 11, 11, 53, 14, 0.0F, 0.0F, 0.0F);
      TexturedModelPart mirroredTipFeather = extrudedPart(-11.0F, -2.1F, -0.5F, 11, 11, 42, 14, 0.0F, 0.0F, 0.0F);

      shoulder.addChild(shoulderFeather);
      mirroredShoulder.addChild(mirroredShoulderFeather);
      upperArm.addChild(upperFeather);
      mirroredUpperArm.addChild(mirroredUpperFeather);
      forearm.addChild(lowerFeather);
      mirroredForearm.addChild(mirroredLowerFeather);
      hand.addChild(tipFeather);
      mirroredHand.addChild(mirroredTipFeather);

      this.root.addChild(shoulder);
      this.root.addChild(mirroredShoulder);

      this.bones = new TexturedModelPart[] {shoulder, upperArm, forearm, hand};
      this.mirroredBones = new TexturedModelPart[] {mirroredShoulder, mirroredUpperArm, mirroredForearm, mirroredHand};
      this.feathers = new TexturedModelPart[] {shoulderFeather, upperFeather, lowerFeather, tipFeather};
      this.mirroredFeathers = new TexturedModelPart[] {mirroredShoulderFeather, mirroredUpperFeather, mirroredLowerFeather, mirroredTipFeather};
   }

   /** A box part with its texture offset, size in model pixels and pivot. */
   private static TexturedModelPart boxPart(int textureU, int textureV, float x, float y, float z, int width, int height, int depth, float pivotX, float pivotY, float pivotZ) {
      TexturedModelPart part = createPart(textureU, textureV);
      part.addBox(x, y, z, width, height, depth);
      part.setPivot(pivotX, pivotY, pivotZ);
      return part;
   }

   /** A sprite part on a 64 by 64 texture with its pivot. */
   private static TexturedModelPart extrudedPart(float x, float y, float z, int width, int height, int textureU, int textureV, float pivotX, float pivotY, float pivotZ) {
      ExtrudedSpriteModelPart part = ExtrudedSpriteModelPart.create(x, y, z, width, height, textureU, textureV, 64, 64);
      part.setPivot(pivotX, pivotY, pivotZ);
      return part;
   }

   @Override
   public void render(
      WingAnimator animator, float delta, PoseStack matrices, VertexConsumer vertices, int light, int overlay, float red, float green, float blue, float alpha
   ) {
      AvianWingAnimator avian = (AvianWingAnimator) animator;
      for (int i = 0; i < this.bones.length; i++) {
         applyMirroredRotation(this.bones[i], this.mirroredBones[i], avian.getBoneRotation(i, delta));
      }

      for (int i = 0; i < this.feathers.length; i++) {
         applyMirroredRotation(this.feathers[i], this.mirroredFeathers[i], avian.getFeatherRotation(i, delta));
      }

      this.root.render(matrices, vertices, light, overlay, red, green, blue, alpha);
   }
}
