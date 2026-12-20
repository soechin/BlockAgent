package blockagent.game.tasks.combat;

import blockagent.game.tasks.Pickup;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;

import blockagent.game.step.Kit;
import blockagent.core.combat.Posture;
import blockagent.game.step.Steps;
import blockagent.game.step.Step;
import blockagent.game.step.Since;
import blockagent.core.result.Outcome;
import blockagent.core.entity.Loot;
import blockagent.game.world.TaskPolicy;
import blockagent.game.nav.Goals;
import blockagent.game.act.Body;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.WaterFloat;
import blockagent.game.combat.Combat;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class HuntTask extends Task {
	private static final int PICKUP_TIMEOUT_TICKS = 160;
	/**
	 * 走向目標的一趟導航沒到就停下時，這一趟裡離目標最近的距離要比之前各趟最近的再近這麼多格才算有進展。
	 * 設計取捨：原地晃動、被推擠、目標自己走近一點都不到 2 格；代價是每趟只走近一兩格的慢速接近也算沒進展。
	 */
	static final double MIN_TRIP_GAIN = 2.0;
	/** 連續這麼多趟沒有進展({@link #MIN_TRIP_GAIN})就結案回報走不到(設計取捨：一趟可能只是目標剛好走開；未驗證)。 */
	static final int MAX_STALLED_TRIPS = 2;

	private final LivingEntity target;
	private final String targetName;
	private record Drop(long spawnTick, Vec3 spawnPosition) {
	}

	private final Map<Integer, Drop> drops = new HashMap<>();
	/** 打倒之後有沒有看到掉落物(沒有的話不算失敗)。 */
	private boolean dropsSeen;
	private final LinkedHashMap<String, Integer> pickedUp = new LinkedHashMap<>();
	/** 目標是什麼時候倒下的；還沒倒下就沒記。 */
	private final Since died = new Since(kit::tick);
	private boolean attacked;
	private Combat combat;

	public HuntTask(Kit kit, LivingEntity target) {
		super(kit, "hunt");
		events.whenItemSpawned(this::onItemSpawn);
		events.whenItemPickedUp(this::onItemPickedUp);
		this.target = target;
		this.targetName = target.getName().getString();
	}

	/**
	 * 自己依停手線進食；正在狩獵的目標不交給自衛反射(免得把 AI 主動要打的目標搶去脫身)。
	 * 走向目標時搜尋算不完，先安全靠近一段({@link PathRules#approach})；拉開、找站位時不用，要嘛到、要嘛換別的打法。
	 * 有沒有越走越近由 {@link Fight} 照每一趟沒到就停下時離目標多近來判斷，見 {@link #MIN_TRIP_GAIN}。
	 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().eatsByItself().ignoresThreat((entity, _) -> entity == target)
			.path(() -> PathRules.FREE.approach(combat != null && combat.approachingTarget()));
	}

	@Override
	public String describe() {
		return !died.marked() ? "狩獵 " + targetName : "撿取 " + targetName + " 的掉落物";
	}

	@Override
	public String progress() {
		return !died.marked() ? "target=" + targetName + " id=" + target.getId() + " at=" + blockagent.game.Fmt.pos(target.blockPosition())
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

	/**
	 * 打到目標倒下。怎麼打交給 {@link Combat}：苦力怕打了就退、遠程怪舉盾衝過去、有弓就射。
	 * <p>
	 * 走向目標的導航每一趟沒到就停下(搜尋預算用完、先靠近的分段繞回原地、沒有路)，就看這一趟裡離目標最近到多近：
	 * 比之前各趟最近的再近 {@link #MIN_TRIP_GAIN} 格以上才算有進展，連續 {@link #MAX_STALLED_TRIPS} 趟沒有進展就結案，
	 * 回報導航交代的原因，不再每隔一下從原地重算。只算走向目標的那幾趟(拉開、找站位的不算)，比的是離目標的距離
	 * 而不是有沒有移動，在原地來回、繞圈走不算進展(docs/KNOWN_ISSUES.md R93「先安全靠近」)；打中一下就從頭算。
	 * 一趟裡導航自己接著走好幾段部分路徑時，由導航的分段追蹤({@code SegmentTracker})判斷有沒有繞回原地，這裡只看整趟。
	 */
	private final class Fight implements Step {
		/** 之前各趟離目標最近的距離；還沒開打是無限大。 */
		private double closest = Double.POSITIVE_INFINITY;
		/** 這一趟到現在離目標最近的距離。 */
		private double tripClosest = Double.POSITIVE_INFINITY;
		/** 連續幾趟沒有進展。 */
		private int stalled;
		/** 已經算過的那一趟(導航目標版本)。 */
		private long countedTrip;

		@Override
		public Outcome tick(Minecraft mc) {
			if (died.marked()) return Outcome.OK;
			if (target.isDeadOrDying() && attacked) {
				died.mark();
				drops.values().removeIf(drop -> died.at() - drop.spawnTick() > Loot.SPAWN_TICKS
					|| drop.spawnPosition().distanceToSqr(target.position()) > Loot.RADIUS_SQUARED);
				dropsSeen = !drops.isEmpty();
				markProgress();
				if (combat != null) combat.release(mc);
				return Outcome.OK;
			}
			if (mc.level.getEntity(target.getId()) != target || !target.isAlive()) {
				return Outcome.lost(ErrorCode.NOT_FOUND, "target left view or died without a confirmed kill");
			}
			if (combat == null) {
				combat = new Combat(kit, ActionLog.Source.ai, "hunt", Posture.Terms.HUNT);
				combat.engage(target);
			}
			// 先看上一趟怎麼停的：combat.tick 會馬上下新的一趟，就問不到了
			Outcome stuck = afterTrip(mc);
			if (stuck != null) return stuck;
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
				closest = mc.player.position().distanceTo(target.position());
				tripClosest = closest;
				stalled = 0;
			} else {
				trackApproach(mc, target.position());
			}
			return Outcome.PENDING;
		}

		/** 記下離目標多近；走向目標的一趟剛停下而且沒到時算它有沒有進展，連續沒進展到上限回結案的結果，否則回 null。 */
		private Outcome afterTrip(Minecraft mc) {
			double d = mc.player.position().distanceTo(target.position());
			if (closest == Double.POSITIVE_INFINITY) closest = d;
			tripClosest = Math.min(tripClosest, d);
			NavOutcome trip = combat.approachFailure();
			if (trip == null || trip.goalVersion() == countedTrip) return null;
			countedTrip = trip.goalVersion();
			boolean closer = tripClosest <= closest - MIN_TRIP_GAIN;
			closest = Math.min(closest, tripClosest);
			tripClosest = d;
			stalled = closer ? 0 : stalled + 1;
			if (stalled < MAX_STALLED_TRIPS) return null;
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot get closer to " + targetName + " at " + Fmt.pos(target.blockPosition())
				+ ": " + stalled + " walks in a row ended without getting " + (int) MIN_TRIP_GAIN + " blocks closer (closest "
				+ String.format(Locale.ROOT, "%.1f", closest) + "); last one " + trip.reason().name().toLowerCase(Locale.ROOT)
				+ ": " + trip.detail())
				.hint("the target may be under cover or behind terrain the path search cannot solve; goto near it or clear the way, then hunt again");
		}

		@Override
		public void release(Minecraft mc) {
			// 被反射暫停時只放手、之後接著打；任務結束時由 tidy 收掉並寫摘要
			if (combat != null && running()) combat.suspend(mc);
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
			walk().halt();
		}

		@Override
		public boolean moving() {
			return true;
		}
	}

	/** 保留交戰後在目標身旁新出現的物品。拾取時仍以守衛的判定為準。 */
	private void onItemSpawn(ItemEntity item) {
		if (!attacked || died.past(Loot.SPAWN_TICKS)) return;
		if (item.distanceToSqr(target) <= Loot.RADIUS_SQUARED) {
			drops.values().removeIf(drop -> !died.marked() && kit.tick() - drop.spawnTick() > Loot.SPAWN_TICKS);
			drops.put(item.getId(), new Drop(kit.tick(), item.position()));
			if (died.marked()) dropsSeen = true;
		}
	}

	private void onItemPickedUp(ItemEntity item, int amount) {
		Drop drop = drops.get(item.getId());
		if (drop == null || !target.isDeadOrDying()) return;
		if (!died.marked() && (kit.tick() - drop.spawnTick() > Loot.SPAWN_TICKS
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
		long sinceDeath = died.ticks();
		if (closest == null) {
			walk().halt();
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
			walk().halt();
			if (kit.userLooking()) {
				holdSwimKeys(false);
			} else {
				Moves.lookAt(mc.player, closest.position());
				holdSwimKeys(true);
			}
			return Outcome.PENDING;
		}
		// 站到撿的格子了就對正中央(見 Pickup)；掉落物會滑動：換了格子才重算，還在往同一格走就不動
		Goal goal = Goals.pickup(mc.level, closest);
		if (Goals.reached(goal, mc.player.blockPosition()) && Pickup.center(this, mc)) return Outcome.PENDING;
		walk().toward(goal, closest.blockPosition());
		return Outcome.PENDING;
	}

	/** 這一 tick 踩水浮在水面；{@code forward} 時同時往前游。 */
	private void holdSwimKeys(boolean forward) {
		kit.body.press(Body.Key.JUMP);
		kit.body.press(Body.Key.FORWARD, forward);
	}
}
