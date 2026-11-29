package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.world.phys.Vec3;

/** Base for wing models. Subclasses draw their parts with the rotations their animator reports. */
public abstract class WingModel {
   public abstract void render(
      WingAnimator animator, float delta, PoseStack matrices, VertexConsumer vertices, int light, int overlay, float red, float green, float blue, float alpha
   );

   /** Sets the rotation of a part in degrees and mirrors it onto its counterpart on the other side of the body. */
   static void applyMirroredRotation(TexturedModelPart part, TexturedModelPart mirroredPart, Vec3 rotationDegrees) {
      mirroredPart.rotationX = part.rotationX = WingAnimationMath.degreesToRadians((float) rotationDegrees.x);
      part.rotationY = WingAnimationMath.degreesToRadians((float) rotationDegrees.y);
      mirroredPart.rotationY = -part.rotationY;
      part.rotationZ = WingAnimationMath.degreesToRadians((float) rotationDegrees.z);
      mirroredPart.rotationZ = -part.rotationZ;
   }

   static TexturedModelPart createPart(int textureU, int textureV) {
      return new TexturedModelPart(64, 64, textureU, textureV);
   }
}
