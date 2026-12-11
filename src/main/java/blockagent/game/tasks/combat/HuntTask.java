package blockagent.game.tasks.combat;


import blockagent.core.combat.Posture;
import blockagent.game.step.Steps;
import blockagent.game.step.Step;
import blockagent.core.result.Outcome;
import blockagent.core.entity.Loot;
import blockagent.game.world.TaskPolicy;
import blockagent.game.nav.Goals;
import blockagent.core.nav.Goal;
import blockagent.game.act.Body;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.world.WaterFloat;
import blockagent.game.combat.Combat;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

public final class HuntTask extends Task {
	private static final int REPATH_INTERVAL = 5;
	private static final int PICKUP_TIMEOUT_TICKS = 160;

	private final LivingEntity target;
	private final String targetName;
	private record Drop(long spawnTick, Vec3 spawnPosition) {
	}

	private final Map<Integer, Drop> drops = new HashMap<>();
	/** 打倒之後有沒有看到掉落物(沒有的話不算失敗)。 */
	private boolean dropsSeen;
	private final LinkedHashMap<String, Integer> pickedUp = new LinkedHashMap<>();
	private BlockPos destination;
	private long lastPathTick;
	private long deathTick = -1;
	private boolean attacked;
	private Combat combat;
	private boolean moving;

	public HuntTask(Agent agent, LivingEntity target) {
		super(agent, "hunt");
		events.whenItemSpawned(this::onItemSpawn);
		events.whenItemPickedUp(this::onItemPickedUp);
		this.target = target;
		this.targetName = target.getName().getString();
	}

	/** 自己依停手線進食；正在狩獵的目標不交給自衛反射(免得把 AI 主動要打的目標搶去脫身)。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().eatsByItself().ignoresThreat((entity, _) -> entity == target);
	}

	@Override
	public String describe() {
		return deathTick < 0 ? "狩獵 " + targetName : "撿取 " + targetName + " 的掉落物";
	}

	@Override
	public String progress() {
		return deathTick < 0 ? "target=" + targetName + " id=" + target.getId() + " at=" + blockagent.game.Fmt.pos(target.blockPosition())
			: "target=" + targetName + " killed=true picked=" + blockagent.core.result.Kv.counts(pickedUp);
	}

	/** 先打倒目標，再把牠掉的東西撿起來。 */
	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(new Fight(), new Collect());
	}

	@Override
	protected String result(Minecraft mc) {
		// 小動物、沒有掉落物的生物：打倒了就算完成
		return pickedUp.isEmpty() && !dropsSeen ? "drops=none" : "";
	}

	/** 任務結束(不是被反射暫停)時收掉戰鬥、寫下這一場的摘要。 */
	@Override
	protected void tidy(Minecraft mc) {
		if (!running() && combat != null) combat.release(mc);
		super.tidy(mc);
	}

	/** 打到目標倒下。怎麼打交給 {@link Combat}：苦力怕打了就退、遠程怪舉盾衝過去、有弓就射。 */
	private final class Fight implements Step {
		@Override
		public Outcome tick(Minecraft mc) {
			if (deathTick >= 0) return Outcome.OK;
			if (target.isDeadOrDying() && attacked) {
				deathTick = agent.tick();
				drops.values().removeIf(drop -> deathTick - drop.spawnTick() > Loot.SPAWN_TICKS
					|| drop.spawnPosition().distanceToSqr(target.position()) > Loot.RADIUS_SQUARED);
				dropsSeen = !drops.isEmpty();
				markProgress();
				if (combat != null) combat.release(mc);
				stopMoving();
				return Outcome.OK;
			}
			if (mc.level.getEntity(target.getId()) != target || !target.isAlive()) {
				return Outcome.lost(ErrorCode.NOT_FOUND, "target left view or died without a confirmed kill");
			}
			if (combat == null) {
				combat = new Combat(agent, ActionLog.Source.ai, "hunt", new Combat.Mover() {
					@Override
					public void path(Goal goal) {
						HuntTask.this.path(goal);
						moving = true;
					}

					@Override
					public void stop() {
						stopMoving();
					}
				}, Posture.Terms.HUNT);
				combat.engage(target);
			}
			int before = combat.hits();
			Combat.Outcome outcome = combat.tick(mc);
			if (outcome == Combat.Outcome.SUBMERGED_TARGET) {
				return Outcome.unmet(ErrorCode.PATH_BLOCKED, "target is in deep water").hint("use a bow from shore or wait for the target to surface");
			}
			if (outcome == Combat.Outcome.OUTMATCHED) {
				return Outcome.changed(ErrorCode.INTERRUPTED, "withdrew from an unsafe fight").hint("recover or prepare better equipment before hunting again");
			}
			if (outcome == Combat.Outcome.BLOCKED) {
				return Outcome.refused(combat.blocked().code(), combat.blocked().reason()).hint(combat.blocked().hint());
			}
			if (combat.engaged()) attacked = true;
			if (combat.hits() != before) {
				resetApproach();
				markProgress();
			} else {
				trackApproach(mc, target.position());
			}
			return Outcome.PENDING;
		}

		@Override
		public void release(Minecraft mc) {
			// 被反射暫停時只放手、之後接著打；任務結束時由 tidy 收掉並寫摘要
			if (combat != null && running()) combat.suspend(mc);
			stopMoving();
		}

		@Override
		public boolean moving() {
			return true;
		}
	}

	/** 撿牠掉的東西：等掉落物出現，一個一個走過去撿，撿完或逾時為止。 */
	private final class Collect implements Step {
		@Override
		public Outcome tick(Minecraft mc) {
			return collect(mc);
		}

		@Override
		public void release(Minecraft mc) {
			stopMoving();
		}

		@Override
		public boolean moving() {
			return true;
		}
	}

	/** 保留交戰後在目標身旁新出現的物品。拾取時仍以守衛的判定為準。 */
	private void onItemSpawn(ItemEntity item) {
		if (!attacked || (deathTick >= 0 && agent.tick() - deathTick > Loot.SPAWN_TICKS)) return;
		if (item.distanceToSqr(target) <= Loot.RADIUS_SQUARED) {
			drops.values().removeIf(drop -> deathTick < 0 && agent.tick() - drop.spawnTick() > Loot.SPAWN_TICKS);
			drops.put(item.getId(), new Drop(agent.tick(), item.position()));
			if (deathTick >= 0) dropsSeen = true;
		}
	}

	private void onItemPickedUp(ItemEntity item, int amount) {
		Drop drop = drops.get(item.getId());
		if (drop == null || !target.isDeadOrDying()) return;
		if (deathTick < 0 && (agent.tick() - drop.spawnTick() > Loot.SPAWN_TICKS
			|| drop.spawnPosition().distanceToSqr(target.position()) > Loot.RADIUS_SQUARED)) return;
		pickedUp.merge(Inv.id(item.getItem().getItem()), amount, Integer::sum);
		markProgress();
	}

	private Outcome collect(Minecraft mc) {
		ItemEntity closest = null;
		double bestDistance = Double.POSITIVE_INFINITY;
		for (int id : drops.keySet()) {
			if (mc.level.getEntity(id) instanceof ItemEntity item) {
				double distance = item.distanceToSqr(mc.player);
				if (distance < bestDistance) {
					closest = item;
					bestDistance = distance;
				}
			}
		}
		long sinceDeath = agent.tick() - deathTick;
		if (closest == null) {
			stopMoving();
			if (sinceDeath < Loot.SPAWN_TICKS) {
				if (WaterFloat.needsSurfaceFloat(mc)) holdSwimKeys(false);
				return Outcome.PENDING;
			}
			if (pickedUp.isEmpty() && dropsSeen) return Outcome.lost(ErrorCode.NOT_FOUND, "killed the target but picked up no keepable drops");
			return Outcome.OK;
		}
		if (sinceDeath >= PICKUP_TIMEOUT_TICKS) {
			return Outcome.timeout(ErrorCode.PATH_BLOCKED, "killed the target but some drops could not be picked up");
		}
		if (WaterFloat.needsSurfaceFloat(mc) && mc.player.hasLineOfSight(closest)
			&& WaterFloat.isOnWaterSurface(mc.level, closest)) {
			stopMoving();
			if (agent.control.userLooking()) {
				holdSwimKeys(false);
			} else {
				Moves.lookAt(mc.player, closest.position());
				holdSwimKeys(true);
			}
			return Outcome.PENDING;
		}
		moveTo(closest.blockPosition(), Goals.pickup(mc.level, closest));
		return Outcome.PENDING;
	}

	/** 這一 tick 踩水浮在水面；{@code forward} 時同時往前游。 */
	private void holdSwimKeys(boolean forward) {
		agent.body.press(Body.Key.JUMP);
		agent.body.press(Body.Key.FORWARD, forward);
	}

	/** 走去撿 {@code pos} 那格的掉落物({@code goal} 是撿得到它的站位)。 */
	private void moveTo(BlockPos pos, Goal goal) {
		if (agent.tick() - lastPathTick < REPATH_INTERVAL) return;
		if (pos.equals(destination) && agent.nav.busy()) return;
		destination = pos;
		lastPathTick = agent.tick();
		path(goal);
	}

	private void stopMoving() {
		if (destination == null && !moving) return;
		agent.nav.stop();
		destination = null;
		moving = false;
	}
}
