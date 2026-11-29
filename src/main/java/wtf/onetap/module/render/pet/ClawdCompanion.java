package wtf.onetap.module.render.pet;

import wtf.onetap.Onetap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.PotionItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public final class ClawdCompanion {

    public enum Skin { CLAWD, VERITY }

    public enum State {
        IDLE, WALK, RUN, JUMP, FALL, GREETING, THINKING, BUILDING,
        DONE, ASLEEP, NOTIFY, WAITING, TYPING, DANCE, COFFEE, ROBOT, ATTACK, VICTORY
    }

    private static final ClawdCompanion INSTANCE = new ClawdCompanion();
    private static final double WIDTH = 0.60d;
    private static final double HEIGHT = 0.72d;
    private static final double GRAVITY = 0.08d;
    private static final double JUMP_VELOCITY = 0.56d;
    private static final double JUMP_VELOCITY_HIGH = 0.64d;
    private static final double STAND_DISTANCE = 1.35d;
    private static final double SIDE_DISTANCE = 0.45d;

    private static final State[] REACTION_POOL = {
        State.GREETING, State.THINKING, State.BUILDING, State.TYPING,
        State.DONE, State.NOTIFY, State.WAITING, State.DANCE, State.ASLEEP,
        State.COFFEE, State.ROBOT
    };

    private Claude module;
    private Skin skin = Skin.CLAWD;
    private boolean initialized;
    private Level trackedLevel;
    private LocalPlayer trackedPlayer;

    double x, y, z;
    double prevX, prevY, prevZ;
    float yaw;
    State state = State.IDLE;
    int stateTicks;
    float animTime;
    float speed;
    float walkPhase;
    float walkPhaseSpeed;
    boolean onGround;

    private double vx, vy, vz;
    private boolean chase;
    private int jumpCooldown;
    private int idleTicks;
    private int doneTicks;
    private int notifyTicks;
    private int greetingTicks;
    private int danceTicks;
    private int danceCooldown;
    private int lastHurtTime;
    private State reaction;
    private int reactionTicks;
    private int reactionCooldown;
    private int playerIdleTicks;
    private boolean sleeping;
    private boolean wasUsingItem;
    private final Random random = new Random();

    private ClawdCompanion() {
    }

    public static ClawdCompanion get() {
        return INSTANCE;
    }

    Claude module() {
        return module;
    }

    public Skin skin() {
        return skin;
    }

    private static boolean wanted(Claude module) {
        return module != null && module.isEnabled();
    }

    private static Skin wantedSkin() {
        Claude m = Onetap.MODULE_MANAGER.get(Claude.class);
        return m != null && "Verity".equals(m.skin.getValue()) ? Skin.VERITY : Skin.CLAWD;
    }

    public Vec3 position() {
        return new Vec3(this.x, this.y, this.z);
    }

    public State state() {
        return state;
    }

    private static boolean isConsumable(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return stack.get(DataComponents.FOOD) != null || stack.getItem() instanceof PotionItem;
    }

    public void tick() {
        Claude module = Onetap.MODULE_MANAGER.get(Claude.class);
        this.module = module;
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (!wanted(module) || player == null || mc.level == null || player.isSpectator() || player.isDeadOrDying()) {
            reset();
            return;
        }
        if (mc.level != this.trackedLevel || player != this.trackedPlayer) {
            this.initialized = false;
        }
        Skin next = wantedSkin();
        if (next != this.skin) {
            reset();
            this.module = module;
            this.skin = next;
        }
        if (!this.initialized) {
            spawn(mc.level, player);
        }

        this.prevX = this.x;
        this.prevY = this.y;
        this.prevZ = this.z;
        this.animTime += 1.0f;

        tickTimers(player);
        Entity before = this.fightTarget;
        this.fightTarget = fightTarget(player);
        if (before instanceof net.minecraft.world.entity.LivingEntity fought && this.fightTarget != before
            && (!fought.isAlive() || fought.isRemoved() || fought.getHealth() <= 0)) {
            this.victoryTicks = 40;
        }
        if (this.victoryTicks > 0) this.victoryTicks--;
        follow(mc.level, player);
        updateSleep(player);
        updateState(mc, player);
    }

    private void updateSleep(LocalPlayer player) {
        double playerSpeed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
        double distance = Math.hypot(player.getX() - this.x, player.getZ() - this.z);
        boolean active = playerSpeed > 0.035d || distance > 3.0d || player.isSwinging() || player.isUsingItem()
            || Minecraft.getInstance().gui.screen() != null;

        if (active || !module.sleep.getValue()) {
            this.playerIdleTicks = 0;
            if (this.sleeping) wake();
            return;
        }
        if (this.playerIdleTicks < 72000) this.playerIdleTicks++;
        int delay = (int) (module.sleepDelay.getFloat() * 20);
        if (!this.sleeping && this.playerIdleTicks > delay && this.onGround
            && this.reactionTicks <= 0 && this.greetingTicks <= 0 && this.notifyTicks <= 0) {
            this.sleeping = true;
            setState(State.ASLEEP);
        }
    }

    private void wake() {
        this.sleeping = false;
        this.playerIdleTicks = 0;
        this.greetingTicks = 30;
        setState(State.GREETING);
    }

    private void setState(State next) {
        this.state = next;
        this.stateTicks = 0;
    }

    private void tickTimers(LocalPlayer player) {
        if (this.doneTicks > 0) this.doneTicks--;
        if (this.notifyTicks > 0) this.notifyTicks--;
        if (this.greetingTicks > 0) this.greetingTicks--;
        if (this.danceTicks > 0) this.danceTicks--;
        if (this.danceCooldown > 0) this.danceCooldown--;
        if (this.reactionTicks > 0) this.reactionTicks--;
        if (this.reactionCooldown > 0) this.reactionCooldown--;
        if (player.hurtTime > this.lastHurtTime && module.alerts.getValue()) {
            if (this.sleeping) {
                this.sleeping = false;
                this.playerIdleTicks = 0;
            }
            this.notifyTicks = Math.max(this.notifyTicks, 60);
        }
        this.lastHurtTime = player.hurtTime;

        boolean using = player.isUsingItem();
        if (using && !this.wasUsingItem && isConsumable(player.getUseItem())) {
            react(State.COFFEE, 90);
        }
        this.wasUsingItem = using;

        boolean still = this.onGround && Math.hypot(this.vx, this.vz) < 0.025d
            && !player.isSwinging() && !player.isUsingItem();
        this.idleTicks = still ? this.idleTicks + 1 : 0;
        if (this.idleTicks > 300 && this.danceCooldown == 0 && this.random.nextFloat() < 0.003f) {
            this.danceTicks = 90;
            this.danceCooldown = 700;
        }
    }

    private Entity fightTarget;
    private int victoryTicks;

    private static Entity fightTarget(LocalPlayer player) {
        net.minecraft.world.entity.LivingEntity target = null;
        if (target == null || !target.isAlive() || target.distanceToSqr(player) > 16 * 16) return null;
        return target;
    }

    private double heading = Double.NaN;

    private void follow(Level level, LocalPlayer player) {
        Vec3 walk = player.getDeltaMovement();
        if (Math.hypot(walk.x, walk.z) > 0.04d) this.heading = Math.atan2(-walk.x, walk.z);
        else if (Double.isNaN(this.heading)) this.heading = Math.toRadians(player.getYRot());
        double forwardX = -Math.sin(this.heading), forwardZ = Math.cos(this.heading);
        double rightX = -Math.cos(this.heading), rightZ = -Math.sin(this.heading);
        double sideX = player.getX() + rightX * 1.15d - forwardX * 0.35d;
        double sideZ = player.getZ() + rightZ * 1.15d - forwardZ * 0.35d;
        if (this.fightTarget != null) {
            double tx = this.fightTarget.getX() - this.x, tz = this.fightTarget.getZ() - this.z;
            double length = Math.max(0.001d, Math.hypot(tx, tz));
            sideX = this.fightTarget.getX() - tx / length * 0.9d;
            sideZ = this.fightTarget.getZ() - tz / length * 0.9d;
        }
        double dx = sideX - this.x;
        double dz = sideZ - this.z;
        double distance = Math.hypot(dx, dz);
        Vec3 velocity = player.getDeltaMovement();
        double playerSpeed = Math.hypot(velocity.x, velocity.z);

        double desiredX = 0.0d;
        double desiredZ = 0.0d;
        if (!this.chase && distance > SIDE_DISTANCE + 0.25d) this.chase = true;
        else if (this.chase && distance < SIDE_DISTANCE - 0.15d) this.chase = false;
        if (this.chase && distance > 0.4d) {
            double maxSpeed = distance > 6.0d ? 0.42d : distance > 3.0d ? 0.34d : 0.26d;
            maxSpeed = Math.max(maxSpeed, Math.min(0.45d, playerSpeed * 1.15d + 0.05d));
            double step = Math.min(maxSpeed, Math.max(0.0d, distance - SIDE_DISTANCE) * 0.55d);
            desiredX = dx / distance * step;
            desiredZ = dz / distance * step;
        }
        if (isFrozenReaction()) {
            desiredX = 0.0d;
            desiredZ = 0.0d;
        }
        if (this.onGround && (desiredX != 0.0d || desiredZ != 0.0d) && player.getY() > this.y - 1.2d
            && !hasSupport(level, this.x + desiredX * 1.4d, this.z + desiredZ * 1.4d)) {
            desiredX = 0.0d;
            desiredZ = 0.0d;
        }
        if (player.getY() - this.y > 6.0d) {
            desiredX = 0.0d;
            desiredZ = 0.0d;
        }
        if (distance > 28.0d || this.y < player.getY() - 14.0d || this.y < level.getMinY() + 1.0d
            || player.getY() - this.y > 10.0d) {
            teleport(level, player);
            return;
        }

        move(level, player, desiredX, desiredZ);

        double movedX = this.x - this.prevX;
        double movedZ = this.z - this.prevZ;
        float actual = (float) Math.hypot(movedX, movedZ);
        this.speed += (actual - this.speed) * 0.35f;
        this.walkPhaseSpeed = this.onGround ? Math.min(actual * 10.0f, 2.0f) : 0.0f;
        this.walkPhase += this.walkPhaseSpeed;
    }

    private boolean isFrozenReaction() {
        if (this.sleeping) return true;
        if (this.reactionTicks <= 0) return false;
        return this.reaction == State.ASLEEP || this.reaction == State.DANCE || this.reaction == State.COFFEE
            || this.reaction == State.TYPING;
    }

    private void move(Level level, LocalPlayer player, double desiredX, double desiredZ) {
        double acceleration = this.onGround ? 0.30d : 0.10d;
        this.vx += (desiredX - this.vx) * acceleration;
        this.vz += (desiredZ - this.vz) * acceleration;
        if (!this.onGround) {
            this.vx *= 0.99d;
            this.vz *= 0.99d;
        }

        boolean inWater = !level.getFluidState(BlockPos.containing(this.x, this.y + 0.15d, this.z)).isEmpty();
        if (inWater) {
            this.vy = Math.min(0.14d, this.vy + 0.055d);
            this.vx *= 0.92d;
            this.vz *= 0.92d;
        } else {
            this.vy = Math.max(-1.2d, (this.vy - GRAVITY) * 0.98d);
        }

        Vec3 movement = new Vec3(this.vx, this.vy, this.vz);
        List<VoxelShape> shapes = new ArrayList<>();
        Vec3 allowed = Entity.collideBoundingBox(player, movement, box(), level, shapes);
        boolean blockedX = Math.abs(allowed.x - this.vx) > 1.0e-5d;
        boolean blockedZ = Math.abs(allowed.z - this.vz) > 1.0e-5d;
        boolean hitVertical = Math.abs(allowed.y - this.vy) > 1.0e-5d;

        this.x += allowed.x;
        this.y += allowed.y;
        this.z += allowed.z;

        if (hitVertical) {
            if (this.vy < 0.0d) this.onGround = true;
            this.vy = 0.0d;
        } else if (this.vy < 0.0d) {
            this.onGround = false;
        }
        if (!this.onGround && this.vy <= 0.0d) {
            this.onGround = groundBelow(level, player);
        }
        if ((blockedX || blockedZ) && this.onGround && this.jumpCooldown == 0
            && (desiredX != 0.0d || desiredZ != 0.0d)) {
            jump(obstacleHeight(level, desiredX, desiredZ));
        }
        if (this.jumpCooldown > 0) this.jumpCooldown--;
    }

    private double obstacleHeight(Level level, double dx, double dz) {
        double len = Math.hypot(dx, dz);
        if (len < 1.0e-5d) return 1.0d;
        double px = this.x + dx / len * (WIDTH * 0.5d + 0.30d);
        double pz = this.z + dz / len * (WIDTH * 0.5d + 0.30d);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy <= 3; dy++) {
            pos.set(Mth.floor(px), Mth.floor(this.y + dy), Mth.floor(pz));
            VoxelShape shape = level.getBlockState(pos).getCollisionShape(level, pos);
            if (shape.isEmpty()) continue;
            double top = pos.getY() + shape.bounds().maxY;
            if (top > this.y + 0.05d) return top - this.y;
        }
        return 1.0d;
    }

    private void jump(double height) {
        if (height <= 0.6d) {
            this.y += height + 0.002d;
            this.onGround = true;
            this.jumpCooldown = 4;
            return;
        }
        this.vy = height > 1.05d ? JUMP_VELOCITY_HIGH : JUMP_VELOCITY;
        this.onGround = false;
        this.jumpCooldown = 6;
    }

    private AABB box() {
        return new AABB(this.x - WIDTH * 0.5d, this.y, this.z - WIDTH * 0.5d,
            this.x + WIDTH * 0.5d, this.y + HEIGHT, this.z + WIDTH * 0.5d);
    }

    private boolean groundBelow(Level level, LocalPlayer player) {
        List<VoxelShape> shapes = new ArrayList<>();
        Vec3 probe = Entity.collideBoundingBox(player, new Vec3(0.0d, -0.06d, 0.0d), box(), level, shapes);
        return probe.y > -0.059d;
    }

    private boolean hasSupport(Level level, double px, double pz) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy <= 3; dy++) {
            pos.set(Mth.floor(px), Mth.floor(this.y - 0.05d - dy), Mth.floor(pz));
            if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) return true;
        }
        return false;
    }

    private void spawn(Level level, LocalPlayer player) {
        this.initialized = true;
        this.trackedLevel = level;
        this.trackedPlayer = player;
        this.animTime = 0.0f;
        this.idleTicks = 0;
        this.doneTicks = 0;
        this.notifyTicks = 0;
        this.danceTicks = 0;
        this.lastHurtTime = player.hurtTime;
        teleport(level, player);
        this.greetingTicks = 50;
        setState(State.GREETING);
    }

    private void teleport(Level level, LocalPlayer player) {
        double yawRad = Math.toRadians(player.getYRot());
        double forwardX = -Math.sin(yawRad);
        double forwardZ = Math.cos(yawRad);
        double targetX = player.getX() - forwardX * 1.20d;
        double targetZ = player.getZ() - forwardZ * 1.20d;
        this.x = targetX;
        this.z = targetZ;
        this.y = findGround(level, targetX, player.getY() + 1.5d, targetZ);
        this.prevX = this.x;
        this.prevY = this.y;
        this.prevZ = this.z;
        this.vx = 0.0d;
        this.vy = 0.0d;
        this.vz = 0.0d;
        this.onGround = false;
        this.jumpCooldown = 0;
        this.sleeping = false;
        this.playerIdleTicks = 0;
        this.yaw = player.getYRot();
    }

    private double findGround(Level level, double px, double startY, double pz) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < 48; i++) {
            double sampleY = startY - i;
            pos.set(Mth.floor(px), Mth.floor(sampleY), Mth.floor(pz));
            VoxelShape shape = level.getBlockState(pos).getCollisionShape(level, pos);
            if (shape.isEmpty()) continue;
            double top = pos.getY() + shape.bounds().maxY;
            if (top <= startY + 0.01d) return top + 0.001d;
        }
        return startY;
    }

    private void updateState(Minecraft mc, LocalPlayer player) {
        boolean moving = this.speed > 0.025f;
        boolean screen = mc.gui.screen() != null;
        boolean mining = mc.gameMode != null && mc.gameMode.isDestroying();
        State next;
        if (this.reactionTicks > 0 && this.reaction != null) {
            next = this.reaction;
        } else if (this.sleeping) {
            next = State.ASLEEP;
        } else if (this.notifyTicks > 0) {
            next = State.NOTIFY;
        } else if (this.greetingTicks > 0) {
            next = State.GREETING;
        } else if (this.doneTicks > 0) {
            next = State.DONE;
        } else if (!this.onGround) {
            next = this.vy > 0.03d ? State.JUMP : State.FALL;
        } else if (screen && module.typing.getValue() && this.speed < 0.05f) {
            next = State.TYPING;
        } else if (module.building.getValue() && (mining || (player.isSwinging() && !screen))) {
            next = State.BUILDING;
        } else if (this.victoryTicks > 0 && this.onGround) {
            next = State.VICTORY;
        } else if (this.fightTarget != null && Math.hypot(this.fightTarget.getX() - this.x, this.fightTarget.getZ() - this.z) < 1.6d) {
            next = State.ATTACK;
        } else if (this.speed > 0.16f) {
            next = State.RUN;
        } else if (moving) {
            next = State.WALK;
        } else if (screen) {
            next = State.WAITING;
        } else if (this.danceTicks > 0) {
            next = State.DANCE;
        } else if (hasAuraTarget(player)) {
            next = State.THINKING;
        } else {
            next = State.IDLE;
        }
        if (next != this.state) {
            setState(next);
        } else {
            this.stateTicks++;
        }
    }

    private boolean hasAuraTarget(LocalPlayer player) {
        return false;
    }

    public boolean active() {
        Minecraft mc = Minecraft.getInstance();
        return this.initialized && wanted(this.module) && mc.level != null && mc.player != null;
    }

    public void onHit() {
        if (!active()) return;
        this.doneTicks = 40;
        this.greetingTicks = 0;
    }

    public void react(State state, int ticks) {
        if (!active()) return;
        this.sleeping = false;
        this.playerIdleTicks = 0;
        if (this.reactionTicks > 0 && this.reaction == state) {
            this.reactionTicks = Math.max(this.reactionTicks, ticks);
            return;
        }
        this.reaction = state;
        this.reactionTicks = ticks;
        this.greetingTicks = 0;
        this.doneTicks = 0;
        this.notifyTicks = 0;
        setState(state);
    }

    public void hop() {
        if (!active() || this.sleeping || !this.onGround) return;
        this.vy = JUMP_VELOCITY;
        this.onGround = false;
        this.jumpCooldown = 4;
    }

    public boolean onRightClick() {
        if (!active() || this.reactionCooldown > 0 || !this.onGround) return false;
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return false;
        Vec3 eye = player.getEyePosition();
        Vec3 dir = player.getLookAngle();
        double s = this.module.scale.getFloat();
        AABB hit = new AABB(this.x - WIDTH * 0.5d * s, this.y, this.z - WIDTH * 0.5d * s,
            this.x + WIDTH * 0.5d * s, this.y + HEIGHT * s, this.z + WIDTH * 0.5d * s).inflate(0.15d);
        if (hit.clip(eye, eye.add(dir.scale(4.5d))).isEmpty()) return false;
        playReaction();
        return true;
    }

    private void playReaction() {
        this.sleeping = false;
        this.playerIdleTicks = 0;
        State pick = REACTION_POOL[this.random.nextInt(REACTION_POOL.length)];
        if (pick == this.reaction) pick = REACTION_POOL[this.random.nextInt(REACTION_POOL.length)];
        this.reaction = pick;
        this.reactionTicks = reactionDuration(pick);
        this.reactionCooldown = 6;
        this.greetingTicks = 0;
        this.doneTicks = 0;
        this.notifyTicks = 0;
        setState(pick);
    }

    private int reactionDuration(State state) {
        int base = switch (state) {
            case ASLEEP -> 160;
            case DANCE -> 110;
            case COFFEE, ROBOT, THINKING, BUILDING, TYPING, WAITING -> 90;
            case NOTIFY -> 70;
            case GREETING -> 55;
            default -> 70;
        };
        return base + this.random.nextInt(25) - 12;
    }

    public void render(PetWorld world, float partial) {
        if (!active()) return;
        double rx = this.prevX + (this.x - this.prevX) * partial;
        double ry = this.prevY + (this.y - this.prevY) * partial;
        double rz = this.prevZ + (this.z - this.prevZ) * partial;
        ClawdRenderer.render(world, this, rx, ry, rz, facing(rx, rz, partial), partial);
    }

    private float facing(double rx, double rz, float partial) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return this.yaw;
        Vec3 target = this.fightTarget != null ? this.fightTarget.getPosition(partial) : player.getPosition(partial);
        double fx = target.x - rx;
        double fz = target.z - rz;
        if (Math.hypot(fx, fz) > 0.30d) {
            this.yaw = (float) Math.toDegrees(Math.atan2(-fx, fz));
        }
        return this.yaw;
    }

    public void reset() {
        this.initialized = false;
        this.trackedLevel = null;
        this.trackedPlayer = null;
        this.state = State.IDLE;
        this.stateTicks = 0;
        this.greetingTicks = 0;
        this.doneTicks = 0;
        this.notifyTicks = 0;
        this.danceTicks = 0;
        this.reaction = null;
        this.reactionTicks = 0;
        this.reactionCooldown = 0;
        this.playerIdleTicks = 0;
        this.sleeping = false;
        this.idleTicks = 0;
        this.animTime = 0.0f;
        this.speed = 0.0f;
        this.walkPhase = 0.0f;
        this.walkPhaseSpeed = 0.0f;
        this.vx = 0.0d;
        this.vy = 0.0d;
        this.vz = 0.0d;
        this.onGround = false;
        this.jumpCooldown = 0;
        this.lastHurtTime = 0;
    }
}
