package wtf.onetap.combat.rotation;

public interface RotationStrategy {
    String getName();

    Rotation calculate(Rotation current, Rotation target, float speed);
}
