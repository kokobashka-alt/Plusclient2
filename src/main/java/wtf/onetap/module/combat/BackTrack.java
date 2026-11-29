package wtf.onetap.module.combat;

import java.util.ArrayDeque;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.PacketProcessor.ListenerAndPacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundDisguisedChatPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import wtf.onetap.annotation.EventTarget;
import wtf.onetap.annotation.ModuleInformation;
import wtf.onetap.event.AttackEntityEvent;
import wtf.onetap.event.Render3DEvent;
import wtf.onetap.event.TickEvent;
import wtf.onetap.module.Category;
import wtf.onetap.module.Module;
import wtf.onetap.render.Box3DRenderer;
import wtf.onetap.render.ColorUtil;
import wtf.onetap.render.Line3DRenderer;
import wtf.onetap.setting.BooleanSetting;
import wtf.onetap.setting.FloatSetting;
import wtf.onetap.setting.ModeSetting;
import wtf.onetap.util.MinecraftAccess;

/**
 * Port of the leg1tka BackTrack. Inbound packets are held through PacketProcessor's ListenerAndPacket
 * (see {@link #m_6}); held packets are replayed with {@link ListenerAndPacket#handle()} on the game thread.
 * Gaps against the original: bundles, metadata (health/absorption) rewriting, and the sound/particle/
 * keep-alive/animation exemptions are not implemented, so those packets are held like any other.
 */
@ModuleInformation(name = "BackTrack", description = "Задерживает входящие пакеты, модель цели отстаёт от реальной позиции", category = Category.COMBAT)
public class BackTrack extends Module {
   /** Squared distance from a point to the closest point of the box (0 if inside). */
   private static double squaredDistanceToBox(AABB box, Vec3 point) {
      double dx = Math.max(Math.max(box.minX - point.x, 0.0), point.x - box.maxX);
      double dy = Math.max(Math.max(box.minY - point.y, 0.0), point.y - box.maxY);
      double dz = Math.max(Math.max(box.minZ - point.z, 0.0), point.z - box.maxZ);
      return dx * dx + dy * dy + dz * dz;
   }

   private static final double MAX_REAL_JUMP = 4.0;
   private static final int HISTORY_SIZE = 5;

   private final ModeSetting mode = new ModeSetting("Режим", "Smooth", "Smooth", "Stand").build();
   private final FloatSetting modelDistance = new FloatSetting("Дистанция модели", 2.7F, 2.0F, 2.7F, 0.05F).visibleWhen(this::isSmooth).build();
   private final FloatSetting maxReal = new FloatSetting("Макс. реальная", 5.5F, 4.0F, 5.9F, 0.05F).visibleWhen(this::isSmooth).build();
   private final FloatSetting catchUpSpeed = new FloatSetting("Скорость догонки", 2.5F, 1.5F, 4.0F, 0.1F).visibleWhen(this::isSmooth).build();
   private final BooleanSetting pingCompensation = new BooleanSetting("Компенсация пинга", true).visibleWhen(this::isSmooth).build();
   private final FloatSetting standRelease = new FloatSetting("Дистанция отпуска", 5.5F, 3.5F, 5.9F, 0.1F).visibleWhen(() -> !this.isSmooth()).build();
   private final FloatSetting standStart = new FloatSetting("Дистанция старта", 2.7F, 2.0F, 2.7F, 0.05F).visibleWhen(() -> !this.isSmooth()).build();
   private final FloatSetting maxHoldSeconds = new FloatSetting("Макс. удержание (сек)", 1.5F, 0.5F, 20.0F, 0.1F).build();
   private final BooleanSetting releaseOnHit = new BooleanSetting("Отпуск при отдаче", true).build();
   private final BooleanSetting releaseOnLowHp = new BooleanSetting("Отпуск при HP ниже", false).build();
   private final FloatSetting lowHp = new FloatSetting("Порог HP", 8.0F, 1.0F, 20.0F, 0.5F).visibleWhen(() -> this.releaseOnLowHp.getValue()).build();
   private final BooleanSetting showReal = new BooleanSetting("Реальная позиция", true).build();

   private final ArrayDeque<Held> held = new ArrayDeque<>();
   private final Vec3[] history = new Vec3[HISTORY_SIZE];
   private int historyNext;
   private int historyCount;
   private final VecDeltaCodec deltaCodec = new VecDeltaCodec();
   private final float[] color = new float[]{60.0F, 224.0F, 90.0F};

   private LivingEntity target;
   private int targetId = -1;
   private Vec3 targetPos;
   private Vec3 lastPos;
   private double lastDelta;
   private boolean movedNow;
   private boolean bigJump;
   private int selfId = -1;
   private int heldCount;
   private long queueStartNanos;
   private boolean hold;
   private boolean smoothActive;
   private boolean draining;
   private boolean flushFlag;
   private boolean releasing;
   private boolean recovering;
   private double speedMul = 1.0;
   private long clock;
   private long lastNanos;
   private long smoothDelayNanos = 100000000L;
   private long clockStampNanos;
   private double threshold = Double.POSITIVE_INFINITY;
   private double catchSpeed = 2.5;
   private Vec3 anchor;
   private double anchorHalf;
   private double anchorHeight;
   private long holdStartMs;
   private long holdUntilMs;
   private boolean canHold = true;
   private int stalls;
   private double standLast = -1.0;
   private long lastHitMs;
   private LivingEntity attacked;
   private long attackedMs;
   private boolean modeSmooth;

   @Override
   public void onEnable() {
      this.resetState();
      this.modeSmooth = this.isSmooth();
      super.onEnable();
   }

   @Override
   public void onDisable() {
      this.flush();
      this.resetState();
      super.onDisable();
   }

   /** Called from ListenerAndPacketMixin for every inbound packet. Returns true to hold the packet. */
   public boolean m_6(ListenerAndPacket<?> listenerAndPacket) {
      if (this.releasing || !this.isEnabled() || MinecraftAccess.MINECRAFT.player == null || MinecraftAccess.MINECRAFT.level == null) {
         return false;
      }
      if (listenerAndPacket.listener() != MinecraftAccess.MINECRAFT.getConnection()) {
         return false;
      }
      Packet<?> packet = listenerAndPacket.packet();
      this.movedNow = false;
      this.bigJump = false;
      this.trackTargetMovement(packet);

      long now = System.nanoTime();
      long due = this.movedNow ? this.syncClock(now) : now;
      Vec3 at = this.targetId >= 0 ? this.targetPos : null;
      boolean holding = this.hold || this.smoothActive || this.draining;

      if (!holding && this.held.isEmpty()) {
         this.lastPos = at;
         return false;
      }
      if (this.passesThrough(packet)) {
         return false;
      }
      if (this.smoothActive && this.held.isEmpty() && this.inBound(at, this.outOfReachLimit() + 0.05)) {
         this.lastPos = at;
         return false;
      }

      if (this.held.isEmpty()) {
         this.queueStartNanos = now;
      }
      this.held.addLast(new Held(listenerAndPacket, now, due, at, this.movedNow));
      this.heldCount = this.held.size();

      if (this.isCritical(packet) || this.bigJump && (this.smoothActive || this.draining)) {
         this.hold = false;
         this.smoothActive = false;
         this.draining = false;
         this.flushFlag = true;
      }
      if (!this.hold && !this.smoothActive && !this.draining) {
         this.releaseAll();
      } else {
         this.releaseSmooth();
      }
      return true;
   }

   @EventTarget
   private void onTick(TickEvent event) {
      if (!this.isEnabled() || MinecraftAccess.MINECRAFT.player == null || MinecraftAccess.MINECRAFT.level == null) {
         return;
      }
      this.selfId = MinecraftAccess.MINECRAFT.player.getId();

      boolean smooth = this.isSmooth();
      if (smooth != this.modeSmooth) {
         this.flush();
         this.modeSmooth = smooth;
         return;
      }
      if (this.takeFlushFlag()) {
         this.stalls = 0;
      }

      LivingEntity current = this.currentTarget();
      if (current == null) {
         if (this.target != null) {
            this.flush();
         }
         this.target = null;
         this.setTarget(-1, null);
         this.standLast = -1.0;
         return;
      }

      if (current != this.target) {
         if (!this.isHolding()) {
            this.target = current;
            this.setTarget(current.getId(), current.getPositionCodec().getBase());
            this.standLast = -1.0;
            this.stalls = 0;
            this.canHold = true;
         } else {
            this.flush();
         }
         return;
      }

      if (!this.isHolding()) {
         this.updateTarget(current.getId(), current.getPositionCodec().getBase());
      }
      Vec3 real = this.targetPos;
      if (real == null) {
         return;
      }
      Vec3 eye = MinecraftAccess.MINECRAFT.player.getEyePosition();
      double width = width(current);
      double height = height(current);
      double dist = Math.sqrt(squaredDistanceToBox(boxAt(real, width, height), eye));
      if (smooth) {
         this.smoothTick(current, eye, real, width, height, dist);
      } else {
         this.standTick(current, eye, dist);
      }
   }

   @EventTarget
   private void onRender3D(Render3DEvent event) {
      if (!this.isEnabled() || MinecraftAccess.MINECRAFT.player == null || this.target == null || this.targetPos == null) {
         return;
      }
      Vec3 camera = event.getVec3();
      Matrix4f matrix = new Matrix4f(event.getMatrix4f()).mul(event.getMatrix4f2());
      AABB box = this.target.getBoundingBox();
      Vec3 current = this.target.position();
      double dist = Math.sqrt(squaredDistanceToBox(box, MinecraftAccess.MINECRAFT.player.getEyePosition()));
      updateColor(this.color, dist, event.getFloatValue());
      drawBoxAt(matrix, camera, box, packColor(this.color));
      if (this.showReal.getValue() && this.isHolding()) {
         drawBoxAt(matrix, camera, box.move(this.targetPos.subtract(current)), ColorUtil.rgba(70, 255, 120, 255));
      }
   }

   @EventTarget
   private void onAttackEntity(AttackEntityEvent event) {
      if (event.getEntity() instanceof LivingEntity living) {
         this.attacked = living;
         this.attackedMs = System.currentTimeMillis();
         this.lastHitMs = this.attackedMs;
      }
   }

   private void smoothTick(LivingEntity living, Vec3 eye, Vec3 real, double width, double height, double dist) {
      this.pushHistory(real);
      double lead = dist + (this.pingCompensation.getValue() ? this.predictLead(eye, real) : 0.0);
      float model = this.modelDistance.getFloat();
      double livingDist = Math.sqrt(squaredDistanceToBox(living.getBoundingBox(), eye));
      long now = System.currentTimeMillis();

      if (this.releaseOnLowHp.getValue() && MinecraftAccess.MINECRAFT.player.getHealth() < this.lowHp.getFloat()) {
         this.flush();
         return;
      }
      if (!this.canHold && (dist <= model || now >= this.holdUntilMs)) {
         this.canHold = true;
      }
      this.stalls = this.heldCount > 0 && dist <= Math.max(model, livingDist) - 0.3 ? this.stalls + 1 : 0;

      boolean release = lead > this.maxReal.getFloat() || !this.canHold || this.stalls >= 2;
      if (!release && this.heldMs() >= this.maxHoldSeconds.getFloat() * 1000.0F) {
         this.canHold = false;
         this.holdUntilMs = now + 2000L;
         release = true;
      }
      if (release) {
         this.startDrain();
      } else {
         this.startSmooth(real, width, height, model, this.catchUpSpeed.getFloat());
      }
   }

   private void standTick(LivingEntity living, Vec3 eye, double dist) {
      double direct = Math.sqrt(squaredDistanceToBox(living.getBoundingBox(), eye));
      double predicted = dist + this.lastDelta * (this.latencyMs() / 100.0 + 1.0);
      boolean approaching = this.standLast >= 0.0 && dist > this.standLast + 0.02;
      this.standLast = dist;

      if (!this.hold) {
         if (!this.isHolding() && approaching && direct <= this.standStart.getFloat() && predicted < this.standRelease.getFloat()) {
            this.holdStartMs = System.currentTimeMillis();
            this.startHold();
         }
      } else {
         long elapsed = System.currentTimeMillis() - this.holdStartMs;
         if (predicted >= this.standRelease.getFloat()
            || dist + 0.2 < direct
            || elapsed >= this.maxHoldSeconds.getFloat() * 1000.0F) {
            this.flush();
         }
      }
   }

   private void trackTargetMovement(Packet<?> packet) {
      if (this.targetId < 0 || this.targetPos == null) {
         return;
      }
      if (packet instanceof ClientboundMoveEntityPacket move) {
         if (move.hasPosition() && move.getEntity(MinecraftAccess.MINECRAFT.level) == this.target) {
            this.deltaCodec.setBase(this.targetPos);
            this.applyTargetPos(this.deltaCodec.decode(move.getXa(), move.getYa(), move.getZa()));
         }
      } else if (packet instanceof ClientboundEntityPositionSyncPacket sync) {
         if (sync.id() == this.targetId) {
            this.applyTargetPos(sync.values().position());
         }
      } else if (packet instanceof ClientboundTeleportEntityPacket teleport && teleport.id() == this.targetId) {
         Vec3 base = this.targetPos;
         Vec3 p = teleport.change().position();
         boolean rx = teleport.relatives().contains(Relative.X);
         boolean ry = teleport.relatives().contains(Relative.Y);
         boolean rz = teleport.relatives().contains(Relative.Z);
         this.applyTargetPos(new Vec3(rx ? base.x + p.x : p.x, ry ? base.y + p.y : p.y, rz ? base.z + p.z : p.z));
      }
   }

   private void applyTargetPos(Vec3 newPos) {
      double moved = this.targetPos == null ? 0.0 : this.targetPos.distanceTo(newPos);
      this.movedNow = true;
      this.lastDelta = moved;
      if (moved > MAX_REAL_JUMP) {
         this.bigJump = true;
      }
      this.targetPos = newPos;
   }

   private void setTarget(int id, Vec3 pos) {
      this.targetId = id;
      if (id < 0) {
         this.targetPos = null;
         this.lastDelta = 0.0;
      } else {
         this.targetPos = pos;
         this.lastPos = pos;
         this.lastDelta = 0.0;
      }
   }

   private void updateTarget(int id, Vec3 pos) {
      if (this.targetId == id && !this.hold && this.heldCount <= 0) {
         this.targetPos = pos;
         this.lastPos = pos;
      }
   }

   private void startHold() {
      this.flushFlag = false;
      this.smoothActive = false;
      this.draining = false;
      this.hold = true;
   }

   private void startSmooth(Vec3 anchorPos, double width, double height, float thresholdValue, float catchValue) {
      this.anchor = anchorPos;
      this.anchorHalf = width * 0.5;
      this.anchorHeight = height;
      this.threshold = thresholdValue;
      this.catchSpeed = catchValue;
      this.draining = false;
      this.smoothActive = true;
      this.releaseSmooth();
   }

   private void startDrain() {
      this.hold = false;
      this.smoothActive = false;
      this.draining = this.heldCount != 0;
      this.releaseSmooth();
   }

   private void flush() {
      this.hold = false;
      this.smoothActive = false;
      this.draining = false;
      this.releaseAll();
   }

   private void releaseAll() {
      this.releasing = true;
      try {
         Held next;
         while ((next = this.held.pollFirst()) != null) {
            this.heldCount = this.held.size();
            if (next.at() != null) {
               this.lastPos = next.at();
            }
            next.listener().handle();
         }
      } finally {
         this.releasing = false;
         this.heldCount = this.held.size();
      }
   }

   private void releaseSmooth() {
      if (this.releasing || !(this.smoothActive || this.draining)) {
         return;
      }
      Held first = this.held.peekFirst();
      if (first == null) {
         this.draining = false;
         return;
      }
      boolean drain = this.draining;
      double limit = drain ? Double.POSITIVE_INFINITY : this.currentThreshold();
      double bound = this.recovering ? limit - 0.15 : limit;
      long dueMax = Long.MIN_VALUE;
      for (Held h : this.held) {
         if (h.moved() && !this.inBound(h.at(), bound)) {
            break;
         }
         dueMax = h.due();
      }
      long backlog = dueMax == Long.MIN_VALUE ? 0L : dueMax - this.clock;
      double targetSpeed = drain
         ? 4.0
         : 1.0 + (this.catchSpeed - 1.0) * Math.max(0.0, Math.min(1.0, (double)(backlog - 100000000L) / 3.0E8));
      this.speedMul = this.speedMul + (targetSpeed - this.speedMul) * 0.3;
      long step = (long)(5.0E7 * Math.max(1.0, this.speedMul));
      if (this.clock < first.due() - step) {
         this.clock = first.due() - step;
      }
      this.clock += step;

      this.releasing = true;
      try {
         while ((first = this.held.peekFirst()) != null && first.due() <= this.clock) {
            if (first.moved() && !this.inBound(first.at(), bound)) {
               this.recovering = true;
               this.clock = Math.min(this.clock, first.due());
               break;
            }
            if (first.moved()) {
               this.recovering = false;
               bound = drain ? Double.POSITIVE_INFINITY : limit;
            }
            this.held.pollFirst();
            this.heldCount = this.held.size();
            if (first.at() != null) {
               this.lastPos = first.at();
            }
            first.listener().handle();
         }
      } finally {
         this.releasing = false;
         this.heldCount = this.held.size();
         Held next = this.held.peekFirst();
         if (next != null) {
            this.queueStartNanos = next.time();
         } else {
            this.draining = false;
         }
      }
   }

   private double currentThreshold() {
      double value = this.threshold;
      Vec3 last = this.lastPos;
      return last != null && value != Double.POSITIVE_INFINITY ? Math.max(value, this.distanceToAnchor(last)) : value;
   }

   private double outOfReachLimit() {
      return this.currentThreshold();
   }

   private boolean inBound(Vec3 pos, double limit) {
      return pos != null && this.anchor != null && limit != Double.POSITIVE_INFINITY ? this.distanceToAnchor(pos) <= limit : true;
   }

   private double distanceToAnchor(Vec3 pos) {
      if (this.anchor == null) {
         return 0.0;
      }
      AABB box = new AABB(pos.x - this.anchorHalf, pos.y, pos.z - this.anchorHalf, pos.x + this.anchorHalf, pos.y + this.anchorHeight, pos.z + this.anchorHalf);
      return Math.sqrt(squaredDistanceToBox(box, this.anchor));
   }

   private long syncClock(long now) {
      long delta = now - this.lastNanos;
      this.lastNanos = now;
      if (delta > 0L && delta < 400000000L) {
         this.smoothDelayNanos = this.smoothDelayNanos + (delta - this.smoothDelayNanos) / 5L;
      }
      long value = this.clockStampNanos == 0L ? now : this.clockStampNanos + this.smoothDelayNanos;
      value = Math.max(now - 60000000L, Math.min(now + 60000000L, value));
      this.clockStampNanos = value;
      return value;
   }

   private double predictLead(Vec3 eye, Vec3 real) {
      double base = System.currentTimeMillis() - this.lastHitMs < 300L ? 0.5 : 0.0;
      if (this.historyCount < 2) {
         return base;
      }
      Vec3 oldest = this.history[(this.historyNext - this.historyCount + HISTORY_SIZE) % HISTORY_SIZE];
      Vec3 velocity = real.subtract(oldest).scale(1.0 / (this.historyCount - 1));
      Vec3 horizontal = new Vec3(real.x - eye.x, 0.0, real.z - eye.z);
      double length = horizontal.length();
      double toward = length < 1.0E-4 ? 0.0 : Math.max(0.0, (velocity.x * horizontal.x + velocity.z * horizontal.z) / length);
      return toward * (this.latencyMs() / 50.0 + 1.0) + base;
   }

   private void pushHistory(Vec3 pos) {
      this.history[this.historyNext] = pos;
      this.historyNext = (this.historyNext + 1) % HISTORY_SIZE;
      if (this.historyCount < HISTORY_SIZE) {
         this.historyCount++;
      }
   }

   private boolean takeFlushFlag() {
      boolean value = this.flushFlag;
      this.flushFlag = false;
      return value;
   }

   private boolean isHolding() {
      return this.hold || this.heldCount > 0;
   }

   private long heldMs() {
      return this.heldCount == 0 ? 0L : (System.nanoTime() - this.queueStartNanos) / 1000000L;
   }

   private boolean passesThrough(Packet<?> packet) {
      if (packet instanceof ClientboundDamageEventPacket damage) {
         return damage.entityId() != this.selfId;
      }
      if (packet instanceof ClientboundHurtAnimationPacket hurt) {
         return hurt.id() != this.selfId;
      }
      return packet instanceof ClientboundSystemChatPacket
         || packet instanceof ClientboundPlayerChatPacket
         || packet instanceof ClientboundDisguisedChatPacket
         || packet instanceof ClientboundCustomPayloadPacket;
   }

   private boolean isCritical(Packet<?> packet) {
      if (this.releaseOnHit.getValue()) {
         if (packet instanceof ClientboundSetEntityMotionPacket motion && motion.id() == this.selfId) {
            return true;
         }
         if (packet instanceof ClientboundExplodePacket) {
            return true;
         }
      }
      return packet instanceof ClientboundSetHealthPacket
         || packet instanceof ClientboundPlayerPositionPacket
         || packet instanceof ClientboundStartConfigurationPacket
         || packet instanceof ClientboundDisconnectPacket
         || packet instanceof ClientboundRespawnPacket
         || packet instanceof ClientboundLoginPacket;
   }

   private LivingEntity currentTarget() {
      LivingEntity living = KillAura.livingEntity;
      if (living == null && this.attacked != null && System.currentTimeMillis() - this.attackedMs < 2000L) {
         living = this.attacked;
      }
      return living != null && living != MinecraftAccess.MINECRAFT.player && living.isAlive() && !living.isRemoved() ? living : null;
   }

   private int latencyMs() {
      if (MinecraftAccess.MINECRAFT.getConnection() == null || MinecraftAccess.MINECRAFT.player == null) {
         return 0;
      }
      PlayerInfo info = MinecraftAccess.MINECRAFT.getConnection().getPlayerInfo(MinecraftAccess.MINECRAFT.player.getUUID());
      return info == null ? 0 : Math.max(0, info.getLatency());
   }

   private boolean isSmooth() {
      return "Smooth".equals(this.mode.getValue());
   }

   private void resetState() {
      this.held.clear();
      this.heldCount = 0;
      this.hold = false;
      this.smoothActive = false;
      this.draining = false;
      this.flushFlag = false;
      this.releasing = false;
      this.recovering = false;
      this.speedMul = 1.0;
      this.clock = 0L;
      this.lastNanos = 0L;
      this.clockStampNanos = 0L;
      this.smoothDelayNanos = 100000000L;
      this.threshold = Double.POSITIVE_INFINITY;
      this.catchSpeed = 2.5;
      this.anchor = null;
      this.target = null;
      this.attacked = null;
      this.setTarget(-1, null);
      this.lastPos = null;
      this.lastDelta = 0.0;
      this.movedNow = false;
      this.bigJump = false;
      this.standLast = -1.0;
      this.stalls = 0;
      this.canHold = true;
      this.holdUntilMs = 0L;
      this.holdStartMs = 0L;
      this.historyCount = 0;
      this.historyNext = 0;
   }

   private static double width(LivingEntity living) {
      AABB box = living.getBoundingBox();
      return box.maxX - box.minX;
   }

   private static double height(LivingEntity living) {
      AABB box = living.getBoundingBox();
      return box.maxY - box.minY;
   }

   private static AABB boxAt(Vec3 pos, double width, double height) {
      double half = width * 0.5;
      return new AABB(pos.x - half, pos.y, pos.z - half, pos.x + half, pos.y + height, pos.z + half);
   }

   private static void drawBoxAt(Matrix4f matrix, Vec3 camera, AABB box, int value) {
      Box3DRenderer.drawBox(
         matrix,
         (float)(box.minX - camera.x),
         (float)(box.minY - camera.y),
         (float)(box.minZ - camera.z),
         (float)(box.maxX - camera.x),
         (float)(box.maxY - camera.y),
         (float)(box.maxZ - camera.z),
         ColorUtil.withAlpha(value, 40)
      );
      Line3DRenderer.drawLines(matrix, ElytraTarget.boxToLines(box), camera, 1.5F, ColorUtil.withAlpha(value, 220));
   }

   private static void updateColor(float[] values, double distance, float partial) {
      float t = (float)Mth.clamp(distance - 1.0, 0.0, 2.0);
      int from = t < 1.0F ? 3989594 : 16765500;
      int to = t < 1.0F ? 16765500 : 16728128;
      float local = t < 1.0F ? t : t - 1.0F;
      float ease = 1.0F - (float)Math.exp((double)(-partial * 18.0F));
      values[0] += ((float)Mth.lerp((double)local, from >> 16 & 0xFF, to >> 16 & 0xFF) - values[0]) * ease;
      values[1] += ((float)Mth.lerp((double)local, from >> 8 & 0xFF, to >> 8 & 0xFF) - values[1]) * ease;
      values[2] += ((float)Mth.lerp((double)local, from & 0xFF, to & 0xFF) - values[2]) * ease;
   }

   private static int packColor(float[] values) {
      return 0xFF000000 | Math.round(values[0]) << 16 | Math.round(values[1]) << 8 | Math.round(values[2]);
   }

   private record Held(ListenerAndPacket<?> listener, long time, long due, Vec3 at, boolean moved) {
   }
}
