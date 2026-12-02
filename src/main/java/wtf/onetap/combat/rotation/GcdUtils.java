package wtf.onetap.combat.rotation;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import wtf.onetap.util.MinecraftAccess;

public final class GcdUtils {
    private GcdUtils() {
    }

    public static Rotation applyGcd(Rotation target, Rotation current) {
        if (target == null || current == null) {
            return target;
        }
        Minecraft mc = MinecraftAccess.MINECRAFT;
        double sensitivity = mc.options != null ? mc.options.sensitivity().get() : 0.5;
        float f = (float) (sensitivity * 0.6 + 0.2);
        float gcd = f * f * f * 1.2f;
        if (gcd <= 1.0e-6f) {
            return target;
        }
        float deltaYaw = Mth.wrapDegrees(target.yaw() - current.yaw());
        float deltaPitch = target.pitch() - current.pitch();
        float yaw = current.yaw() + Math.round(deltaYaw / gcd) * gcd;
        float pitch = Mth.clamp(current.pitch() + Math.round(deltaPitch / gcd) * gcd, -89.5f, 89.5f);
        return new Rotation(yaw, pitch);
    }
}
