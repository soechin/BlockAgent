package blockagent.game.tasks.entity;


import blockagent.game.tasks.EntityTask;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.entity.BarterPolicy;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Inv;
import blockagent.game.scan.Threats;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.piglin.PiglinArmPose;
import net.minecraft.world.item.Items;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 跟豬布林以物易物：沒穿金甲就先從背包穿一件，走近後拿金錠對牠按右鍵一次給一個
 * (javap 26.3 {@code PiglinAi.mobInteract}：成年、沒在看別的金錠、不在被玩家打過的 20 秒冷卻內才收，收下放副手)，
 * 等牠看完 {@link BarterPolicy#ADMIRE_TICKS} 把回禮朝最近的玩家丟出來({@code PiglinAi.stopHoldingOffHandItem}
 * → {@code throwItemsTowardPlayer})，撿回來再給下一個。全程不對豬布林出手；附近的威脅照常由反射處理。
 */
public final class BarterTask extends EntityTask {
	/** 找豬布林與跟著牠的範圍：跟一般怪物的威脅範圍一樣({@link Threats#DEFAULT_RANGE})，再遠就不算在附近，遠路交給 goto。 */
	public static final double RANGE = Threats.DEFAULT_RANGE;

	private enum Phase {APPROACH, GIVE, CONFIRM, ADMIRE, COLLECT}

	/**
	 * 剛穿上金甲後這段時間不把豬布林的敵意當真：牠的感應器每 20 tick 才重新看一次玩家穿什麼
	 * (javap 26.3 {@code Sensor.DEFAULT_SCAN_RATE})，看到金甲後才放棄攻擊目標，再加同步留 1 秒。
	 */
	private static final int CALM_TICKS = 40;
	/** 右鍵後 1 秒內副手沒出現金錠、背包的金錠也沒少，就當牠不收(同交易等產物的 1 秒)。 */
	private static final int CONFIRM_MAX_TICKS = 20;
	/** 看金錠的時間再多等 2 秒才放棄等回禮：裝備同步與伺服器 tick 延遲(經驗值)。 */
	private static final int ADMIRE_MAX_TICKS = BarterPolicy.ADMIRE_TICKS + 40;
	/** 牠手上正在看別的金錠時，最多等一整輪看金錠的時間再給。 */
	private static final int BUSY_MAX_TICKS = ADMIRE_MAX_TICKS;
	/**
	 * 回禮從豬布林眼睛下方 0.3 格丟出(javap 26.3 {@code BehaviorUtils.throwItem}，成年豬布林眼高約 1.79 格)，
	 * 生成點在牠腳下 2 格內就算回禮。
	 */
	private static final double LOOT_SPAWN_RADIUS = 2.0;
	/** 副手放下金錠後至少等 1 秒才判斷回禮撿完：撿取延遲 10 tick({@code ItemEntity.setDefaultPickUpDelay})加生成封包。 */
	private static final int LOOT_SETTLE_TICKS = 20;
	/** 撿回禮最多 8 秒(同 HuntTask 撿掉落物)。 */
	private static final int COLLECT_MAX_TICKS = 160;
	private static final int REPATH_INTERVAL = 5;

	private final int wanted;
	private Phase phase = Phase.APPROACH;
	private long phaseStart;
	private long calmAt = -1;
	private int given;
	private int goldBefore;
	private String wore;
	private int leftOnGround;
	private final Set<Integer> loot = new HashSet<>();
	private final Map<String, Integer> got = new LinkedHashMap<>();
	private BlockPos collectKey;
	private long lastPathTick = Long.MIN_VALUE / 2;

	public BarterTask(Agent agent, Piglin piglin, int wanted) {
		super(agent, "barter", piglin);
		this.wanted = wanted;
		this.timeoutTicks = BarterPolicy.timeoutTicks(timeoutTicks, wanted);
	}

	/** 豬布林副手拿著喜歡的金色東西正在看(客戶端從副手同步算出，javap 26.3 {@code Piglin.getArmPose})。 */
	public static boolean admiring(Piglin p) {
		return p.getArmPose() == PiglinArmPose.ADMIRING_ITEM;
	}

	/**
	 * 剛穿上金甲、豬布林還沒看到的那段時間({@link #CALM_TICKS})：沒打過自己的豬布林不算威脅(給自衛反射)，
	 * 牠們的敵意是因為剛才沒穿金甲，等一下就會消。
	 */
	@Override
	public boolean ignoresDefenseThreat(Entity e, Entity attacker) {
		return e instanceof Piglin && e != attacker && agent.tick() < calmAt;
	}

	@Override
	public String describe() {
		return "跟 " + hudName() + " 以物易物";
	}

	@Override
	public String progress() {
		// 結束時 task_done 會接上結果(got、stopped)，這裡只留目標與給了幾個
		return Kv.of().put("target", targetName).put("given", given + "/" + wanted)
			.putIf(running(), "state", phase.name().toLowerCase(java.util.Locale.ROOT)).putIf(running() && !got.isEmpty(), "got", Kv.counts(got))
			.toString();
	}

	@Override
	public Progress hudProgress() {
		return new Progress(given, wanted);
	}

	@Override
	public boolean moves() {
		return phase == Phase.APPROACH || phase == Phase.COLLECT;
	}

	/** 沒穿金甲就先從背包穿一件(Tools 已確認背包有)。 */
	@Override
	protected void start(Minecraft mc) {
		var p = mc.player;
		if (Threats.hasPiglinSafeArmor(p)) return;
		int idx = Inv.pickPiglinSafeArmor(p);
		if (idx < 0) {
			fail(ErrorCode.MISSING_MATERIALS, "need a piece of gold armor to barter (piglins attack players without one)",
				"craft golden_boots (4 gold_ingot) or a golden_helmet (5)");
			return;
		}
		String name = Inv.id(p.getInventory().getItem(idx));
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		Inv.wear(mc, idx);
		if (!Threats.hasPiglinSafeArmor(p)) {
			fail(ErrorCode.INVALID_ARGUMENT, "could not put on " + name, "equip it with equip slot=armor, then retry");
			return;
		}
		wore = name;
		calmAt = agent.tick() + CALM_TICKS;
	}

	@Override
	protected void tick(Minecraft mc) {
		switch (phase) {
			case APPROACH -> {
				if (stopped(mc)) return;
				if (!approach(mc)) return;
				enter(Phase.GIVE);
			}
			case GIVE -> give(mc);
			case CONFIRM -> confirm(mc);
			case ADMIRE -> admire(mc);
			case COLLECT -> collect(mc);
		}
	}

	/** 給下一個之前檢查要不要停；要停就收尾並回 true。 */
	private boolean stopped(Minecraft mc) {
		var p = mc.player;
		boolean here = present(mc) && target.distanceTo(p) <= RANGE;
		boolean angry = agent.tick() >= calmAt && Threats.angry(target);
		BarterPolicy.Stop s = BarterPolicy.beforeGive(given, wanted, Inv.count(p, Items.GOLD_INGOT), here, angry, Inv.freeSlots(p));
		if (s == BarterPolicy.Stop.NONE) return false;
		finish(s);
		return true;
	}

	private void give(Minecraft mc) {
		if (stopped(mc)) return;
		var p = mc.player;
		if (!p.hasLineOfSight(target) || !p.isWithinEntityInteractionRange(target, 0)) {
			enter(Phase.APPROACH);
			return;
		}
		if (admiring((Piglin) target)) {
			if (agent.tick() - phaseStart >= BUSY_MAX_TICKS) finish(BarterPolicy.Stop.REFUSED);
			return;
		}
		if (!agent.hands.hold(mc, s -> s.is(Items.GOLD_INGOT))) {
			finish(BarterPolicy.Stop.OUT_OF_GOLD);
			return;
		}
		goldBefore = Inv.count(p, Items.GOLD_INGOT);
		long mark = agent.guard.blockMark();
		if (!interact(mc).consumesAction()) {
			var v = agent.guard.blockedAfter(mark);
			if (v != null) {
				fail(v.code(), v.reason(), v.hint());
				return;
			}
			finish(BarterPolicy.Stop.REFUSED);
			return;
		}
		enter(Phase.CONFIRM);
	}

	/** 牠收下了嗎：副手出現金錠，或背包的金錠少了一個(反射接手期間牠可能已經看完)。 */
	private void confirm(Minecraft mc) {
		boolean took = ((Piglin) target).getOffhandItem().is(Items.GOLD_INGOT) || Inv.count(mc.player, Items.GOLD_INGOT) < goldBefore;
		if (took) {
			given++;
			markProgress();
			enter(Phase.ADMIRE);
			return;
		}
		if (!present(mc)) {
			finish(BarterPolicy.Stop.GONE);
			return;
		}
		if (agent.tick() - phaseStart >= CONFIRM_MAX_TICKS) finish(BarterPolicy.Stop.REFUSED);
	}

	/** 等牠看完金錠；副手空了就是回禮丟出來了(被打斷時金錠會不見，沒有回禮)。 */
	private void admire(Minecraft mc) {
		if (!present(mc)) {
			finish(BarterPolicy.Stop.GONE);
			return;
		}
		if (!((Piglin) target).getOffhandItem().is(Items.GOLD_INGOT)) {
			enter(Phase.COLLECT);
			return;
		}
		if (agent.tick() - phaseStart >= ADMIRE_MAX_TICKS) finish(BarterPolicy.Stop.NO_LOOT);
	}

	/** 撿回這一輪的回禮才給下一個；放不下或逾時且仍有掉落物時就結束。 */
	private void collect(Minecraft mc) {
		var p = mc.player;
		long since = agent.tick() - phaseStart;
		ItemEntity closest = null;
		double best = Double.MAX_VALUE;
		for (int id : loot) {
			if (!(mc.level.getEntity(id) instanceof ItemEntity it) || !it.isAlive() || !Inv.canFit(p, it.getItem())) continue;
			double d = it.distanceToSqr(p);
			if (d < best) {
				best = d;
				closest = it;
			}
		}
		if (closest != null && since < COLLECT_MAX_TICKS) {
			BlockPos at = closest.blockPosition();
			if (!at.equals(collectKey) || !Bari.busy() && agent.tick() - lastPathTick >= REPATH_INTERVAL) {
				collectKey = at;
				lastPathTick = agent.tick();
				path(new GoalNear(at, 0));
			}
			return;
		}
		if (closest == null && since < LOOT_SETTLE_TICKS) return;
		stopCollecting();
		for (int id : loot) {
			if (mc.level.getEntity(id) instanceof ItemEntity it && it.isAlive()) leftOnGround += it.getItem().getCount();
		}
		loot.clear();
		markProgress();
		if (leftOnGround > 0) finish(BarterPolicy.Stop.LOOT_LEFT_BEHIND);
		else enter(Phase.APPROACH);
	}

	/** 回禮在豬布林身邊生成(OwnershipTracker 轉來)。 */
	@Override
	public void onItemSpawn(ItemEntity item) {
		if ((phase == Phase.ADMIRE || phase == Phase.COLLECT) && item.distanceToSqr(target) <= LOOT_SPAWN_RADIUS * LOOT_SPAWN_RADIUS) {
			loot.add(item.getId());
		}
	}

	/** 自己撿起了回禮(OwnershipTracker 轉來，實體還沒移除)。 */
	@Override
	public void onItemPickedUp(ItemEntity item, int amount) {
		if (!loot.contains(item.getId())) return;
		got.merge(Inv.id(item.getItem()), amount, Integer::sum);
		if (amount >= item.getItem().getCount()) loot.remove(item.getId());
		markProgress();
	}

	private void enter(Phase next) {
		phase = next;
		phaseStart = agent.tick();
		if (next == Phase.APPROACH) resetApproach();
	}

	private void finish(BarterPolicy.Stop s) {
		stopCollecting();
		if (given == 0 && s != BarterPolicy.Stop.DONE) {
			switch (s) {
				case GONE -> fail(ErrorCode.NOT_FOUND, "the piglin left or is out of range", "pick another piglin nearby");
				case ANGRY -> fail(ErrorCode.INVALID_ARGUMENT, "the piglin is angry",
					"pick a calm piglin; one hurt by a player stays angry for about 30 s");
				case OUT_OF_GOLD -> fail(ErrorCode.MISSING_MATERIALS, "no gold_ingot left", null);
				case INVENTORY_FULL -> fail(ErrorCode.MISSING_MATERIALS, "no free inventory slot for the loot",
					"drop or store items first");
				default -> fail(ErrorCode.INVALID_ARGUMENT, "the piglin did not take the gold",
					"piglins ignore gold for 20 s after a player hurts them; pick another piglin or wait");
			}
			return;
		}
		done(Kv.of().put("got", Kv.counts(got)).putIf(s.key != null, "stopped", s.key)
			.putIf(wore != null, "wore", wore).putIf(leftOnGround > 0, "left_on_ground", leftOnGround).toString());
	}

	private void stopCollecting() {
		if (collectKey != null) Bari.stopAll();
		collectKey = null;
	}

	@Override
	protected void onStop(Minecraft mc) {
		super.onStop(mc);
		stopCollecting();
	}

	/** 反射接手後：給到一半的回頭重新走近；確認、看金錠用遊戲時間判斷，撿回禮重新規劃路線。 */
	@Override
	protected void onResume(Minecraft mc) {
		super.onResume(mc);
		collectKey = null;
		if (phase == Phase.GIVE) enter(Phase.APPROACH);
	}

	/** 豬布林看金錠照遊戲時間走，不平移；其他階段扣掉反射接手的時間。 */
	@Override
	protected void onShiftTimers(long pausedTicks) {
		if (phase != Phase.ADMIRE) phaseStart += pausedTicks;
		if (calmAt >= 0) calmAt += pausedTicks;
	}
}
