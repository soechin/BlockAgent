package blockagent.game.reflex;

import blockagent.core.combat.Posture;
import blockagent.core.reflex.DefenseLoot;
import blockagent.core.reflex.DefenseCooldown;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.game.scan.Sense;
import blockagent.game.scan.HazardScan;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.combat.Combat;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 自衛反擊與戰後短時撿物({@code SELF_DEFENSE})：
 * 負責目標優先序切換、交戰冷卻、擊殺後順手撿取戰利品與收尾冷卻記帳。
 */
final class DefenseReflex implements Reflex {
	private record Kill(Vec3 pos, long tick) {
	}

	/** 掉落物離目標或擊殺點 3 格內才算這場自衛的戰利品(掉落物就落在怪死的位置附近)。 */
	private static final double DROP_RADIUS_SQ = 3.0 * 3.0;
	/** 撿戰利品的路最快每 5 tick 重排一次(掉落物會滑動，但不必每 tick 重算)。 */
	private static final int LOOT_REPATH_TICKS = 5;
	/** 自衛反射收手後，同一隻怪物這段時間內不再觸發(除非冷卻開始後牠又打了自己)，免得隔牆反覆打斷任務(H8、P3-M2)。 */
	private static final int COOLDOWN_TICKS = 200;
	/** 掉落物在怪死後這麼久內出現才算牠掉的(掉落物生成與同步的延遲)。 */
	private static final int LOOT_SPAWN_SLACK = 10;
	/** 脫身後記下冷卻的範圍：脫身要甩到 {@link Posture#CLEAR_RANGE} 外才收手，範圍要比觸發範圍大，取它的兩倍。 */
	private static final double COOLDOWN_RANGE = 32;
	/** 撿戰利品的範圍外再多算這麼多格(掉落物會彈開一點)。 */
	private static final double LOOT_RANGE_SLACK = 2.0;

	private final Agent agent;
	private final DefenseCooldown cooldown = new DefenseCooldown();
	private final List<Kill> kills = new ArrayList<>();
	private final Map<Integer, Vec3> drops = new HashMap<>();
	private final LinkedHashMap<String, Integer> picked = new LinkedHashMap<>();

	private Combat combat;
	private Combat.Threat pendingThreat;
	private boolean dropsSeen;
	private boolean collectingLoot;
	private long lootStartTick;
	private long lootLastPathTick;
	private BlockPos lootDest;
	private String tacticsSummary;

	DefenseReflex(Agent agent) {
		this.agent = agent;
	}

	@Override
	public void reset() {
		cooldown.clear();
		resetLoot();
	}

	/** 有沒有該處理的對象；有就記下來，接手時從牠打起(何時接手見 {@link ThreatResponse})。 */
	boolean hasThreat(Minecraft mc) {
		Combat.Threat t = nextThreat(mc);
		if (t == null) return false;
		pendingThreat = t;
		return true;
	}

	/** 接手的原因：{@link #hasThreat} 記下的那一隻。 */
	String why() {
		return pendingThreat.why();
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		resetLoot();
		startCombat(pendingThreat);
	}

	void onItemSpawn(ItemEntity item) {
		long now = agent.tick();
		boolean nearTarget = combat != null && combat.engaged() && combat.target() != null
			&& item.distanceToSqr(combat.target()) <= DROP_RADIUS_SQ;
		boolean nearKill = false;
		if (!nearTarget) {
			for (Kill kill : kills) {
				if (now - kill.tick() <= DefenseLoot.SPAWN_TICKS + LOOT_SPAWN_SLACK
					&& item.position().distanceToSqr(kill.pos()) <= DROP_RADIUS_SQ) {
					nearKill = true;
					break;
				}
			}
		}
		if (!nearTarget && !nearKill) return;
		drops.put(item.getId(), item.position());
		if (collectingLoot) dropsSeen = true;
	}

	void onItemPickedUp(ItemEntity item, int amount) {
		if (drops.remove(item.getId()) != null) {
			picked.merge(Inv.id(item.getItem()), amount, Integer::sum);
		}
	}

	@Override
	public String finished(Minecraft mc, int ticks) {
		return done(mc) ? "done" : null;
	}

	private boolean done(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (collectingLoot) {
			Combat.Threat next = nextThreat(mc);
			if (next != null) {
				stopLootMoving();
				startCombat(next);
				agent.log.log(ActionLog.Source.reflex, "self_defense_retarget", next.why());
				return false;
			}
			long now = agent.tick();
			long lastKill = latestNearbyKillTick(mc);
			boolean hasNearbyKill = lastKill >= 0;
			long ticksSinceKill = hasNearbyKill ? now - lastKill : Long.MAX_VALUE;
			boolean hasEligibleDrop = eligibleDrop(mc) != null;
			return DefenseLoot.action(now - lootStartTick, ticksSinceKill, hasEligibleDrop,
				hasNearbyKill, dropsSeen) == DefenseLoot.Action.DONE;
		}
		if (combat == null) return true;
		if (!combat.finished(mc)) return false;
		if (combat.targetDied()) {
			if (combat.engaged() && combat.target() != null) {
				kills.add(new Kill(combat.target().position(), agent.tick()));
				dropsSeen = false;
			}
			if (combat.resumeRangedPursuit(mc)) return false;
			Combat.Threat next = nextThreat(mc);
			if (next != null) {
				retarget(next);
				return false;
			}
			long lastKill = latestNearbyKillTick(mc);
			boolean hasNearbyRecentKill = lastKill >= 0 && agent.tick() - lastKill < DefenseLoot.SPAWN_TICKS;
			boolean hasEligibleDrop = eligibleDrop(mc) != null;
			if (DefenseLoot.shouldStart(hasEligibleDrop, hasNearbyRecentKill, Inv.freeSlots(p))) {
				startLoot(mc);
				return false;
			}
		} else if (combat.resumeRangedPursuit(mc)) return false;
		return true;
	}

	@Override
	public String act(Minecraft mc, int activeTicks) {
		fight(mc);
		return null;
	}

	private void fight(Minecraft mc) {
		if (collectingLoot) {
			actLoot(mc);
			return;
		}
		if (combat == null) return;
		combat.tick(mc);
	}

	/** 打不贏而拉開距離收手的，回報成逃開(記住那群怪的位置)。 */
	@Override
	public Ending end(Minecraft mc, String how) {
		boolean fled = combat != null && combat.outmatched();
		return Ending.resume(finishAndReset(mc, how, "fight_by_mob_type")).fled(fled).keepNav();
	}

	private String finishAndReset(Minecraft mc, String how, String baseAction) {
		if (combat != null && combat.target() != null && combat.target().isAlive()) {
			cooldown.put(combat.target().getId(), agent.tick(), COOLDOWN_TICKS, how.startsWith("preempted_by_"));
			// 打不贏而拉開距離：一起追來的也冷卻，不然換另一隻馬上又觸發(遊戲測試：2 隻殭屍輪流觸發)。
			if (combat.outmatched() && mc.player != null) {
				for (Entity e : Reflexes.hostiles(mc, COOLDOWN_RANGE)) {
					cooldown.put(e.getId(), agent.tick(), COOLDOWN_TICKS, how.startsWith("preempted_by_"));
				}
			}
		}
		String action = baseAction;
		if (combat != null) {
			tacticsSummary = combat.summary();
			combat.release(mc, how);
		}
		stopLootMoving();
		if (tacticsSummary != null) action += " tactics=" + tacticsSummary;
		if (!picked.isEmpty()) action += " picked=" + Kv.counts(picked);
		resetLoot();
		combat = null;
		pendingThreat = null;
		return action;
	}

	@Override
	public void stop(Minecraft mc) {
		if (combat != null) combat.release(mc, "paused");
		stopLootMoving();
		resetLoot();
		combat = null;
		pendingThreat = null;
		cooldown.clear();
	}

	/** 剛收手、還在冷卻的怪物；只有在冷卻開始之後又打了自己的才提早解除(H8、P3-M2)。 */
	private Predicate<Entity> coolingDown() {
		long now = agent.tick();
		cooldown.prune(now);
		if (cooldown.isEmpty()) return e -> false;
		int attackerId = agent.observation.lastAttackerId();
		long attackedAt = agent.observation.lastAttackedTick();
		return e -> cooldown.isCoolingDown(e.getId(), now, attackerId, attackedAt);
	}

	private Combat.Threat nextThreat(Minecraft mc) {
		return Combat.pickThreat(mc, agent, ignored());
	}

	/** 不算威脅的怪：剛收手還在冷卻的、任務說不必理的。挑對象與戰鬥中換目標都用這一份。 */
	private Predicate<Entity> ignored() {
		Entity attacker = Sense.now(Minecraft.getInstance()).attacker();
		var ignoredByTask = agent.tasks.policy().ignoredThreat();
		return coolingDown().or(e -> ignoredByTask.test(e, attacker));
	}

	private void retarget(Combat.Threat threat) {
		combat.engage(threat);
		agent.log.log(ActionLog.Source.reflex, "self_defense_retarget", threat.why());
	}

	private void startCombat(Combat.Threat threat) {
		combat = new Combat(agent, ActionLog.Source.reflex, "self_defense", new Combat.Mover() {
			@Override
			public void path(Goal goal) {
				agent.nav.go(goal);
			}

			@Override
			public void stop() {
				agent.nav.stop();
			}
		}, Posture.Terms.DEFENCE);
		combat.ignoring(this::ignored);
		if (threat != null) combat.engage(threat);
	}

	private long latestNearbyKillTick(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null) return -1;
		double maxSq = (DefenseLoot.MAX_RANGE + LOOT_RANGE_SLACK) * (DefenseLoot.MAX_RANGE + LOOT_RANGE_SLACK);
		long latest = -1;
		for (Kill kill : kills) {
			if (Math.abs(kill.pos().y - p.getY()) <= DefenseLoot.MAX_DY + 1.0
				&& kill.pos().distanceToSqr(p.position()) <= maxSq && kill.tick() > latest) {
				latest = kill.tick();
			}
		}
		return latest;
	}

	private void startLoot(Minecraft mc) {
		if (combat != null) {
			tacticsSummary = combat.summary();
			combat.release(mc, "done");
			combat = null;
		}
		collectingLoot = true;
		lootStartTick = agent.tick();
		lootLastPathTick = 0;
		lootDest = null;
	}

	private ItemEntity eligibleDrop(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) return null;
		ItemEntity closest = null;
		double bestSq = DefenseLoot.MAX_RANGE * DefenseLoot.MAX_RANGE;
		var it = drops.keySet().iterator();
		while (it.hasNext()) {
			int id = it.next();
			if (!(mc.level.getEntity(id) instanceof ItemEntity item) || !item.isAlive()) {
				it.remove();
				continue;
			}
			if (item.isInLava() || mc.level.getFluidState(item.blockPosition()).is(FluidTags.LAVA)
				|| HazardScan.isFire(mc.level, item.blockPosition())) continue;
			if (Math.abs(item.getY() - p.getY()) > DefenseLoot.MAX_DY) continue;
			if (!Inv.canFit(p, item.getItem())) continue;
			double sq = item.distanceToSqr(p);
			if (sq <= bestSq) {
				bestSq = sq;
				closest = item;
			}
		}
		return closest;
	}

	private void actLoot(Minecraft mc) {
		ItemEntity closest = eligibleDrop(mc);
		if (closest == null) {
			if (lootDest != null) {
				agent.nav.stop();
				lootDest = null;
			}
			return;
		}
		long now = agent.tick();
		BlockPos targetPos = closest.blockPosition();
		if (now - lootLastPathTick < LOOT_REPATH_TICKS) return;
		if (targetPos.equals(lootDest) && agent.nav.busy()) return;
		lootDest = targetPos;
		lootLastPathTick = now;
		agent.nav.go(Goals.near(targetPos, 0));
	}

	private void stopLootMoving() {
		if (lootDest != null || collectingLoot) {
			try {
				agent.nav.stop();
			} catch (RuntimeException ignored) {
				// 斷線或離開世界時 Baritone 可能不可用
			}
		}
		lootDest = null;
		collectingLoot = false;
	}

	private void resetLoot() {
		kills.clear();
		drops.clear();
		picked.clear();
		dropsSeen = false;
		collectingLoot = false;
		lootStartTick = 0;
		lootLastPathTick = 0;
		lootDest = null;
		tacticsSummary = null;
	}
}
