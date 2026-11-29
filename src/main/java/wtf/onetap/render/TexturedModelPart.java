package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.PoseStack.Pose;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import java.util.ArrayList;
import java.util.List;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * One part of a textured model: a set of quads with UV coordinates in a texture of the given size, a pivot point in
 * model pixels (1/16 of a block), rotations in radians, and child parts that move with it.
 */
public class TexturedModelPart {
   public float pivotX;
   public float pivotY;
   public float pivotZ;
   public float rotationX;
   public float rotationY;
   public float rotationZ;
   public boolean visible = true;
   protected final List<TexturedModelPart> children = new ArrayList<>();
   protected final List<Quad> quads = new ArrayList<>();
   protected final int textureWidth;
   protected final int textureHeight;
   protected final int textureU;
   protected final int textureV;

   public TexturedModelPart(int textureWidth, int textureHeight, int textureU, int textureV) {
      this.textureWidth = textureWidth;
      this.textureHeight = textureHeight;
      this.textureU = textureU;
      this.textureV = textureV;
   }

   protected void addQuad(float[][] positions, float u0, float v0, float u1, float v1, Vector3f normal) {
      Vertex[] vertices = new Vertex[] {
         new Vertex(positions[0][0], positions[0][1], positions[0][2], u1 / (float) this.textureWidth, v0 / (float) this.textureHeight),
         new Vertex(positions[1][0], positions[1][1], positions[1][2], u0 / (float) this.textureWidth, v0 / (float) this.textureHeight),
         new Vertex(positions[2][0], positions[2][1], positions[2][2], u0 / (float) this.textureWidth, v1 / (float) this.textureHeight),
         new Vertex(positions[3][0], positions[3][1], positions[3][2], u1 / (float) this.textureWidth, v1 / (float) this.textureHeight)
      };
      this.quads.add(new Quad(vertices, normal));
   }

   /** Adds an axis-aligned box in model pixels with its UV layout starting at this part's texture offset. */
   public void addBox(float x, float y, float z, int width, int height, int depth) {
      float x2 = x + (float) width;
      float y2 = y + (float) height;
      float z2 = z + (float) depth;
      float[] p000 = new float[] {x, y, z};
      float[] p100 = new float[] {x2, y, z};
      float[] p110 = new float[] {x2, y2, z};
      float[] p010 = new float[] {x, y2, z};
      float[] p001 = new float[] {x, y, z2};
      float[] p101 = new float[] {x2, y, z2};
      float[] p111 = new float[] {x2, y2, z2};
      float[] p011 = new float[] {x, y2, z2};

      float u = (float) this.textureU;
      float v = (float) this.textureV;
      float uDepth = u + (float) depth;
      float uWidthEnd = u + (float) depth + (float) width;
      float uWidthEnd2 = u + (float) depth + (float) width + (float) width;
      float uBackEnd = u + (float) depth + (float) width + (float) depth;
      float uRightEnd = u + (float) depth + (float) width + (float) depth + (float) width;
      float vDepth = v + (float) depth;
      float vHeightEnd = v + (float) depth + (float) height;

      this.addQuad(new float[][] {p101, p001, p000, p100}, uDepth, v, uWidthEnd, vDepth, new Vector3f(0.0F, -1.0F, 0.0F));
      this.addQuad(new float[][] {p110, p010, p011, p111}, uWidthEnd, vDepth, uWidthEnd2, v, new Vector3f(0.0F, 1.0F, 0.0F));
      this.addQuad(new float[][] {p000, p001, p011, p010}, u, vDepth, uDepth, vHeightEnd, new Vector3f(-1.0F, 0.0F, 0.0F));
      this.addQuad(new float[][] {p100, p000, p010, p110}, uDepth, vDepth, uWidthEnd, vHeightEnd, new Vector3f(0.0F, 0.0F, -1.0F));
      this.addQuad(new float[][] {p101, p100, p110, p111}, uWidthEnd, vDepth, uBackEnd, vHeightEnd, new Vector3f(1.0F, 0.0F, 0.0F));
      this.addQuad(new float[][] {p001, p101, p111, p011}, uBackEnd, vDepth, uRightEnd, vHeightEnd, new Vector3f(0.0F, 0.0F, 1.0F));
   }

   public void setPivot(float x, float y, float z) {
      this.pivotX = x;
      this.pivotY = y;
      this.pivotZ = z;
   }

   public void addChild(TexturedModelPart child) {
      this.children.add(child);
   }

   /** Applies the pivot translation and the rotations in the order Z, Y, X, as the original model does. */
   public void applyTransform(PoseStack matrices) {
      matrices.translate(this.pivotX / 16.0F, this.pivotY / 16.0F, this.pivotZ / 16.0F);
      if (this.rotationZ != 0.0F) {
         matrices.mulPose(Axis.ZP.rotation(this.rotationZ));
      }

      if (this.rotationY != 0.0F) {
         matrices.mulPose(Axis.YP.rotation(this.rotationY));
      }

      if (this.rotationX != 0.0F) {
         matrices.mulPose(Axis.XP.rotation(this.rotationX));
      }
   }

   public void render(PoseStack matrices, VertexConsumer vertices, int light, int overlay, float red, float green, float blue, float alpha) {
      if (!this.visible) {
         return;
      }

      matrices.pushPose();
      this.applyTransform(matrices);
      Pose pose = matrices.last();
      for (Quad quad : this.quads) {
         quad.render(pose, vertices, light, overlay, red, green, blue, alpha);
      }

      for (TexturedModelPart child : this.children) {
         child.render(matrices, vertices, light, overlay, red, green, blue, alpha);
      }

      matrices.popPose();
   }

   protected static final class Quad {
      final Vertex[] vertices;
      final Vector3f normal;

      Quad(Vertex[] vertices, Vector3f normal) {
         this.vertices = vertices;
         this.normal = normal;
      }

      void render(Pose pose, VertexConsumer consumer, int light, int overlay, float red, float green, float blue, float alpha) {
         Matrix4f matrix = pose.pose();
         Matrix3f normalMatrix = pose.normal();
         Vector3f transformedNormal = normalMatrix.transform(new Vector3f(this.normal.x, this.normal.y, this.normal.z));

         for (Vertex vertex : this.vertices) {
            Vector3f position = matrix.transformPosition(new Vector3f(vertex.x() / 16.0F, vertex.y() / 16.0F, vertex.z() / 16.0F));
            consumer.addVertex(position.x, position.y, position.z)
               .setColor(red, green, blue, alpha)
               .setUv(vertex.u(), vertex.v())
               .setOverlay(overlay)
               .setLight(light)
               .setNormal(transformedNormal.x, transformedNormal.y, transformedNormal.z);
         }
      }
   }

   protected static record Vertex(float x, float y, float z, float u, float v) {
   }
}
