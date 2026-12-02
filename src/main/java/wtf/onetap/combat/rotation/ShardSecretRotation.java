package wtf.onetap.combat.rotation;

import net.minecraft.util.Mth;

public final class ShardSecretRotation implements RotationStrategy {
    private static final float YAW_AMPLITUDE = 40f;
    private static final float PITCH_AMPLITUDE = 35f;
    private static final int BRAKE_TICKS = 4;
    private static boolean initialized;
    private static float shakeBlend = 1f;
    private static boolean positive = true;

    @Override
    public String getName() {
        return "ShardSecret";
    }

    @Override
    public Rotation calculate(Rotation current, Rotation target, float speed) {
        return calculateRotation(current, target, Integer.MAX_VALUE, false);
    }

    public static Rotation calculateRotation(Rotation current, Rotation target, int ticksToAttack,
                                             boolean inAttackRange) {
        if (current == null || target == null) {
            reset();
            return current == null ? target : current;
        }
        initialized = true;
        int remaining = Math.max(0, ticksToAttack);
        boolean prepareAttack = inAttackRange && remaining <= BRAKE_TICKS;
        shakeBlend = Mth.clamp(shakeBlend + (prepareAttack ? -1f : 1f) / BRAKE_TICKS, 0f, 1f);
        if (prepareAttack) shakeBlend = Math.min(shakeBlend, remaining / (float) BRAKE_TICKS);
        float amplitude = shakeBlend * shakeBlend * (3f - 2f * shakeBlend);
        float direction = positive ? 1f : -1f;
        positive = !positive;
        Rotation shaken = new Rotation(target.yaw() + direction * YAW_AMPLITUDE * amplitude,
                Mth.clamp(target.pitch() + direction * PITCH_AMPLITUDE * amplitude, -89.5f, 89.5f));
        Rotation result = GcdUtils.applyGcd(shaken, current);
        return new Rotation(result.yaw(), Mth.clamp(result.pitch(), -89.5f, 89.5f));
    }

    public static boolean isReadyToAttack() {
        return initialized && shakeBlend == 0f;
    }

    public static void reset() {
        initialized = false;
        shakeBlend = 1f;
        positive = true;
    }
}
