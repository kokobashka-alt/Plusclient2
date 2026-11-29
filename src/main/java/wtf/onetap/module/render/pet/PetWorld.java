package wtf.onetap.module.render.pet;

import com.mojang.blaze3d.vertex.BufferBuilder;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import wtf.onetap.render.Box3DRenderer;

/**
 * Replacement for the ruhtles World3D: collects colored quads in world space and draws them in one batch
 * through {@link Box3DRenderer}. Vertices are stored relative to the camera, the same way as the other
 * 3D renderers of this client (the matrix is projection * modelView, see Render3DEvent).
 */
public final class PetWorld {
    public enum Layer { SURFACE }

    private final Matrix4f matrix;
    private final Vec3 camera;

    public PetWorld(Matrix4f matrix, Vec3 camera) {
        this.matrix = matrix;
        this.camera = camera;
    }

    public Vec3 camera() {
        return camera;
    }

    public Mesh mesh(Layer layer) {
        return new Mesh();
    }

    public final class Mesh {
        private float[] positions = new float[4 * 3 * 64];
        private int[] colors = new int[4 * 64];
        private int vertices;

        private void vertex(double x, double y, double z, int color) {
            if (vertices == colors.length) {
                positions = java.util.Arrays.copyOf(positions, colors.length * 2 * 3);
                colors = java.util.Arrays.copyOf(colors, colors.length * 2);
            }
            positions[vertices * 3] = (float) (x - camera.x);
            positions[vertices * 3 + 1] = (float) (y - camera.y);
            positions[vertices * 3 + 2] = (float) (z - camera.z);
            colors[vertices] = color;
            vertices++;
        }

        public Mesh quad(Vec3 a, int colorA, Vec3 b, int colorB, Vec3 c, int colorC, Vec3 d, int colorD) {
            vertex(a.x, a.y, a.z, colorA);
            vertex(b.x, b.y, b.z, colorB);
            vertex(c.x, c.y, c.z, colorC);
            vertex(d.x, d.y, d.z, colorD);
            return this;
        }

        public Mesh quad(double ax, double ay, double az, int colorA, double bx, double by, double bz, int colorB,
                         double cx, double cy, double cz, int colorC, double dx, double dy, double dz, int colorD) {
            vertex(ax, ay, az, colorA);
            vertex(bx, by, bz, colorB);
            vertex(cx, cy, cz, colorC);
            vertex(dx, dy, dz, colorD);
            return this;
        }

        public Mesh triangle(double ax, double ay, double az, int colorA, double bx, double by, double bz, int colorB,
                             double cx, double cy, double cz, int colorC) {
            vertex(ax, ay, az, colorA);
            vertex(bx, by, bz, colorB);
            vertex(cx, cy, cz, colorC);
            vertex(cx, cy, cz, colorC);
            return this;
        }

        public Mesh triangle(Vec3 a, int colorA, Vec3 b, int colorB, Vec3 c, int colorC) {
            return quad(a, colorA, b, colorB, c, colorC, c, colorC);
        }

        /** Kept for API compatibility: the pet is drawn in the normal 3D pass, so this changes nothing. */
        public Mesh afterTerrain() {
            return this;
        }

        public boolean isEmpty() {
            return vertices == 0;
        }

        public void submit() {
            if (vertices == 0) return;
            final int count = vertices;
            final float[] p = positions;
            final int[] c = colors;
            Box3DRenderer.m_8(matrix, count, (BufferBuilder buffer) -> {
                for (int i = 0; i < count; i++) {
                    int col = c[i];
                    buffer.addVertex(p[i * 3], p[i * 3 + 1], p[i * 3 + 2])
                        .setColor((col >> 16) & 0xFF, (col >> 8) & 0xFF, col & 0xFF, (col >>> 24) & 0xFF);
                }
            });
        }
    }
}
