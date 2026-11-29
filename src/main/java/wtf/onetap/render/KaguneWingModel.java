package wtf.onetap.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.PoseStack.Pose;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Kagune-style wings: four tubes built from spine points. Two spines are drawn on the right and their X-mirrored copies
 * on the left. Each tube ring is 18 segments around the spine, and a sine wave travels along it over time.
 */
public final class KaguneWingModel extends WingModel {
   private static final int RING_SEGMENTS = 18;
   private static final float RING_STEP = 0.34906587F;
   private static final float TIME_SCALE = 1.0E9F;

   private static final float[][] INNER_SPINE = {
      {0.08438F, 0.1F, 0.0125F},
      {0.14911F, 0.07842F, 0.06928F},
      {0.22179F, 0.04038F, 0.11723F},
      {0.30059F, -0.01158F, 0.15561F},
      {0.38368F, -0.07488F, 0.18368F},
      {0.46925F, -0.14701F, 0.20068F},
      {0.55547F, -0.22539F, 0.20586F},
      {0.64052F, -0.30749F, 0.19848F},
      {0.72257F, -0.39074F, 0.17778F},
      {0.79981F, -0.47261F, 0.14302F},
      {0.8704F, -0.55054F, 0.09344F},
      {0.93253F, -0.62198F, 0.02831F}
   };
   private static final float[][] MIRRORED_INNER_SPINE = mirrorX(INNER_SPINE);
   private static final float[][] OUTER_SPINE = {
      {0.07813F, 0.31563F, 0.0125F},
      {0.14968F, 0.32694F, 0.07296F},
      {0.22736F, 0.35176F, 0.12276F},
      {0.30962F, 0.38809F, 0.16138F},
      {0.39491F, 0.43391F, 0.18831F},
      {0.48167F, 0.48724F, 0.20305F},
      {0.56836F, 0.54609F, 0.20508F},
      {0.65342F, 0.60846F, 0.19389F},
      {0.7353F, 0.67234F, 0.16898F},
      {0.81245F, 0.73574F, 0.12983F},
      {0.88332F, 0.79668F, 0.07594F},
      {0.94635F, 0.85313F, 0.00679F}
   };
   private static final float[][] MIRRORED_OUTER_SPINE = mirrorX(OUTER_SPINE);

   /** Copy of the spine points with the X coordinate negated, so the other wing is the mirror image. */
   private static float[][] mirrorX(float[][] points) {
      float[][] mirrored = new float[points.length][3];
      for (int i = 0; i < points.length; i++) {
         mirrored[i][0] = -points[i][0];
         mirrored[i][1] = points[i][1];
         mirrored[i][2] = points[i][2];
      }

      return mirrored;
   }

   /** Tube width at a position along the spine, from 0 at the root to 1 at the tip. */
   private static float tubeWidth(float t) {
      float falloff = 1.0F - t * t;
      return 0.018F + 0.092F * falloff;
   }

   @Override
   public void render(
      WingAnimator animator, float delta, PoseStack matrices, VertexConsumer vertices, int light, int overlay, float red, float green, float blue, float alpha
   ) {
      float time = (float) System.nanoTime() / TIME_SCALE;
      Pose pose = matrices.last();
      this.drawSpine(pose, vertices, INNER_SPINE, time, 0.0F, light, overlay, red, green, blue, alpha);
      this.drawSpine(pose, vertices, MIRRORED_INNER_SPINE, time, 1.6F, light, overlay, red, green, blue, alpha);
      this.drawSpine(pose, vertices, OUTER_SPINE, time, 3.2F, light, overlay, red, green, blue, alpha);
      this.drawSpine(pose, vertices, MIRRORED_OUTER_SPINE, time, 4.8F, light, overlay, red, green, blue, alpha);
   }

   /** Builds the spine points with the travelling wave and draws the tube as quads between neighbouring rings. */
   private void drawSpine(
      Pose pose, VertexConsumer consumer, float[][] spine, float time, float phaseOffset, int light, int overlay, float red, float green, float blue, float alpha
   ) {
      WingPoint[] points = new WingPoint[spine.length + 1];
      points[0] = new WingPoint(0.0F, 0.215F, -0.025F);
      for (int i = 0; i < spine.length; i++) {
         float along = ((float) i + 1.0F) / (float) spine.length;
         float wave = (float) Math.sin((double) (time * 2.0F + phaseOffset + (float) i * 0.38F)) * along;
         points[i + 1] = new WingPoint(spine[i][0], spine[i][1] + wave * 0.018F, spine[i][2] + wave * 0.035F);
      }

      for (int i = 0; i < points.length - 1; i++) {
         WingPoint a = points[i];
         WingPoint b = points[i + 1];
         WingSection sectionA = sectionAt(points, i);
         WingSection sectionB = sectionAt(points, i + 1);
         float tA = (float) i / (float) (points.length - 1);
         float tB = ((float) i + 1.0F) / (float) (points.length - 1);
         float widthA = tubeWidth(tA);
         float widthB = tubeWidth(tB);
         for (int segment = 0; segment < RING_SEGMENTS; segment++) {
            float angleA = (float) segment * RING_STEP;
            float angleB = (float) (segment + 1) * RING_STEP;
            float uA = (float) segment / RING_SEGMENTS;
            float uB = ((float) segment + 1.0F) / RING_SEGMENTS;
            drawVertex(pose, consumer, a, sectionA, widthA, angleA, tA, uA, light, overlay, red, green, blue, alpha);
            drawVertex(pose, consumer, a, sectionA, widthA, angleB, tA, uB, light, overlay, red, green, blue, alpha);
            drawVertex(pose, consumer, b, sectionB, widthB, angleB, tB, uB, light, overlay, red, green, blue, alpha);
            drawVertex(pose, consumer, b, sectionB, widthB, angleA, tB, uA, light, overlay, red, green, blue, alpha);
         }
      }
   }

   /** One vertex on the ring around a spine point, placed by the section frame and the ring angle. */
   private static void drawVertex(
      Pose pose, VertexConsumer consumer, WingPoint point, WingSection section, float width, float angle, float along, float around,
      int light, int overlay, float red, float green, float blue, float alpha
   ) {
      float cos = (float) Math.cos((double) angle);
      float sin = (float) Math.sin((double) angle);
      Vector3f direction = new Vector3f(section.side()).mul(cos).add(new Vector3f(section.up()).mul(sin)).normalize();
      Vector3f position = new Vector3f(direction).mul(width).add(point.x(), point.y(), point.z());
      Matrix4f matrix = pose.pose();
      Matrix3f normalMatrix = pose.normal();
      Vector3f worldPosition = matrix.transformPosition(position);
      Vector3f worldNormal = normalMatrix.transform(direction).normalize();
      consumer.addVertex(worldPosition.x, worldPosition.y, worldPosition.z)
         .setColor(red, green, blue, alpha)
         .setUv(along * 2.0F, around)
         .setOverlay(overlay)
         .setLight(light)
         .setNormal(worldNormal.x, worldNormal.y, worldNormal.z);
   }

   /** Side and up vectors at a spine point, taken from the neighbouring points. */
   private static WingSection sectionAt(WingPoint[] points, int index) {
      WingPoint before = points[Math.max(0, index - 1)];
      WingPoint after = points[Math.min(points.length - 1, index + 1)];
      Vector3f tangent = new Vector3f(after.x() - before.x(), after.y() - before.y(), after.z() - before.z()).normalize();
      Vector3f reference = Math.abs(tangent.y) > 0.92F ? new Vector3f(1.0F, 0.0F, 0.0F) : new Vector3f(0.0F, 1.0F, 0.0F);
      Vector3f side = new Vector3f(tangent).cross(reference).normalize();
      Vector3f up = new Vector3f(side).cross(tangent).normalize();
      return new WingSection(side, up);
   }

   private static record WingPoint(float x, float y, float z) {
   }

   private static record WingSection(Vector3f side, Vector3f up) {
   }
}
