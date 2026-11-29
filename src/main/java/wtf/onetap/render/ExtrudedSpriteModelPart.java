package wtf.onetap.render;

import org.joml.Vector3f;

/**
 * A flat sprite turned into a thin 3D part: the front and back faces show the sprite, and the side faces repeat its
 * edge pixels. Used for feathers and for the Allay wings.
 */
public final class ExtrudedSpriteModelPart extends TexturedModelPart {
   private ExtrudedSpriteModelPart(
      float x, float y, float z, int width, int height, float u0, float v0, float u1, float v1, int textureWidth, int textureHeight
   ) {
      super(textureWidth, textureHeight, 0, 0);
      float x1 = x + (float) width;
      float y1 = y + (float) height;
      float z1 = z + 1.0F;

      this.addFace(x, y, z, x1, y1, z, u0, v0, u1, v1, new Vector3f(0.0F, 0.0F, -1.0F), false);
      this.addFace(x, y1, z1, x1, y, z1, u0, v1, u1, v0, new Vector3f(0.0F, 0.0F, 1.0F), false);

      float uStep = 0.5F * (u0 - u1) / (float) width;
      float vStep = 0.5F * (v0 - v1) / (float) height;
      for (int column = 0; column < width; column++) {
         float px = x + (float) column;
         float u = u0 + (u1 - u0) * ((float) column / (float) width) - uStep;
         this.addFace(px, y, z, px, y1, z1, u, v0, u, v1, new Vector3f(-1.0F, 0.0F, 0.0F), false);
      }

      for (int column = 0; column < width; column++) {
         float u = u0 + (u1 - u0) * ((float) column / (float) width) - uStep;
         float px = x + (float) (column + 1);
         this.addFace(px, y1, z, px, y, z1, u, v1, u, v0, new Vector3f(1.0F, 0.0F, 0.0F), false);
      }

      for (int row = 0; row < height; row++) {
         float v = v0 + (v1 - v0) * ((float) row / (float) height) - vStep;
         float py = y + (float) (row + 1);
         this.addFace(x, py, z, x1, py, z1, u0, v, u1, v, new Vector3f(0.0F, 1.0F, 0.0F), true);
      }

      for (int row = 0; row < height; row++) {
         float py = y + (float) row;
         float v = v0 + (v1 - v0) * ((float) row / (float) height) - vStep;
         this.addFace(x1, py, z, x, py, z1, u1, v, u0, v, new Vector3f(0.0F, -1.0F, 0.0F), true);
      }
   }

   /** Creates a sprite part. The texture size is given separately from the sprite's own position in the texture. */
   public static ExtrudedSpriteModelPart create(
      float x, float y, float z, int width, int height, int textureU, int textureV, int textureWidth, int textureHeight
   ) {
      return new ExtrudedSpriteModelPart(
         x, y, z, width, height, (float) textureU, (float) textureV, (float) (textureU + width), (float) (textureV + height), textureWidth, textureHeight
      );
   }

   private void addFace(
      float x0, float y0, float z0, float x1, float y1, float z1, float u0, float v0, float u1, float v1, Vector3f normal, boolean horizontal
   ) {
      float[][] positions = new float[][] {{x1, y0, z0}, {x0, y0, horizontal ? z0 : z1}, {x0, y1, z1}, {x1, y1, horizontal ? z1 : z0}};
      this.addQuad(positions, u0, v0, u1, v1, normal);
   }
}
