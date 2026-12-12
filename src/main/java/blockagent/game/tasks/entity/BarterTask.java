package blockagent.game.tasks.entity;


import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.act.UseEntity;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.step.WalkToEntity;
import blockagent.game.nav.Goals;
import blockagent.game.tasks.EntityTask;
import blockagent.core.entity.BarterPolicy;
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
import net.minecraft.world.item.Item;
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
	/** 跟豬布林交易付的東西；工具的事前檢查讀同一個。 */
	public static final Item CURRENCY = Items.GOLD_INGOT;
	/** 找豬布林與跟著牠的範圍：跟一般怪物的威脅範圍一樣({@link Threats#DEFAULT_RANGE})，再遠就不算在附近，遠路交給 goto。 */
	public static final double RANGE = Threats.DEFAULT_RANGE;

	/**
	 * 剛穿上金甲後這段時間不把豬布林的敵意當真：牠的感應器每 20 tick 才重新看一次玩家穿什麼
	 * (javap 26.3 {@code Sensor.DEFAULT_SCAN_RATE})，看到金甲後才放棄攻擊目標，再加同步留 1 秒。
	 */
	private static final int CALM_TICKS = 40;
	/** 看金錠的時間再多等 2 秒才放棄等回禮。量測(barter_piglin 19 個金錠，10 倍速)：每次都是 121 tick 副手清空，比 {@code ADMIRE_TICKS} 多 2 tick；多留的 40 tick 還剩 38。 */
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
	/** 這一輪做不下去、也不是要停(牠剛好走開)：下一輪重新走近。 */
	private static final Outcome RETRY = Outcome.changed(ErrorCode.INTERRUPTED, "retry");

	private final int wanted;
	/** 做到哪一段(給進度顯示)。 */
	private String state = "approach";
	/** 穿上金甲後，到這個遊戲 tick 之前不把豬布林的敵意當真。 */
	private long calmAt = -1;
	private int given;
	/** 送出金錠時背包裡有幾個；被打斷後回來，數量少了就是牠收下了。沒有送出去還沒確認的是 -1。 */
	private int goldBefore = -1;
	private String wore;
	private int leftOnGround;
	/** 牠收下金錠了，回禮還沒撿完：這段時間在牠身邊生成的物品算回禮。 */
	private boolean lootOwed;
	private final Set<Integer> loot = new HashSet<>();
	private final Map<String, Integer> got = new LinkedHashMap<>();
	/** 為什麼不再給了；還在進行是 null。 */
	private BarterPolicy.Stop stop;
	private String resultText = "";

	public BarterTask(Kit kit, Piglin piglin, int wanted) {
		super(kit, "barter", piglin);
		events.whenItemSpawned(this::onItemSpawn);
		events.whenItemPickedUp(this::onItemPickedUp);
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
	private boolean ignoresDefenseThreat(Entity e, Entity attacker) {
		return e instanceof Piglin && e != attacker && kit.tick() < calmAt;
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().ignoresThreat(this::ignoresDefenseThreat);
	}

	@Override
	public String describe() {
		return "跟 " + hudName() + " 以物易物";
	}

	@Override
	public String progress() {
		// 結束時 task_done 會接上結果(got、stopped)，這裡只留目標與給了幾個
		return Kv.of().put("target", targetName).put("given", given + "/" + wanted)
			.putIf(running(), "state", state).putIf(running() && !got.isEmpty(), "got", Kv.counts(got))
			.toString();
	}

	@Override
	public Progress hudProgress() {
		return new Progress(given, wanted);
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
		calmAt = kit.tick() + CALM_TICKS;
	}

	/** 一個金錠一輪，直到該停為止；停下的原因由 {@link #conclude} 轉成結果。 */
	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(Steps.loop(this::nextGold), Steps.defer(() -> Steps.result(conclude())));
	}

	@Override
	protected String result(Minecraft mc) {
		return resultText;
	}

	private static Outcome stopping(BarterPolicy.Stop why) {
		return Outcome.changed(ErrorCode.INTERRUPTED, why.name());
	}

	private Step label(String name) {
		return Steps.run(_ -> state = name);
	}

	/** 給下一個之前檢查要不要停。 */
	private Outcome keepGoing(Minecraft mc) {
		var p = mc.player;
		boolean here = present(mc) && target.distanceTo(p) <= RANGE;
		boolean angry = kit.tick() >= calmAt && Threats.angry(target);
		BarterPolicy.Stop s = BarterPolicy.beforeGive(given, wanted, Inv.count(p, CURRENCY), here, angry, Inv.freeSlots(p));
		return s == BarterPolicy.Stop.NONE ? Outcome.OK : stopping(s);
	}

	/**
	 * 一輪：走近 → 等牠手上空了 → 拿金錠按右鍵、等牠收下 → 等牠看完把回禮丟出來 → 撿回禮。
	 * 被打斷後回來：金錠已經被收下(背包少了一個)或回禮還沒撿完，就從等回禮接著做，不多給一個。
	 */
	private Step nextGold() {
		Minecraft mc = Minecraft.getInstance();
		if (stop != null) return null;
		Piglin piglin = (Piglin) target;
		if (goldBefore >= 0 && Inv.count(mc.player, CURRENCY) < goldBefore) taken();
		goldBefore = -1;
		Step give = Steps.seq(
			Steps.guard(this::keepGoing, Steps.seq(
				label("approach"),
				new WalkToEntity(this, target, m -> UseEntity.inReach(m.player, target), _ -> stopping(BarterPolicy.Stop.GONE)),
				label("give"),
				// 牠手上正在看別的金錠：等牠看完
				Wait.until(_ -> !admiring(piglin)).atMost(BUSY_MAX_TICKS).orFail(_ -> stopping(BarterPolicy.Stop.REFUSED)))),
			Steps.run(m -> goldBefore = Inv.count(m.player, CURRENCY)),
			label("confirm"),
			Steps.mapFailure(Steps.perform(use().holding(s -> s.is(CURRENCY), ErrorCode.MISSING_MATERIALS, "no gold_ingot left")
				.until(Confirm.GOLD_TAKEN, m -> piglin.getOffhandItem().is(CURRENCY) || Inv.count(m.player, CURRENCY) < goldBefore)),
				this::notTaken),
			Steps.run(_ -> taken()));
		Step loot = Steps.seq(
			label("admire"),
			// 等牠看完金錠；副手空了就是回禮丟出來了(被打斷時金錠會不見，沒有回禮)
			Wait.until(m -> !present(m) || !piglin.getOffhandItem().is(CURRENCY)).atMost(ADMIRE_MAX_TICKS)
				.orFail(_ -> stopping(BarterPolicy.Stop.NO_LOOT)),
			m -> present(m) ? Outcome.OK : stopping(BarterPolicy.Stop.GONE),
			label("collect"),
			collectLoot(),
			this::settleLoot);
		Step round = Steps.seq(Steps.defer(() -> lootOwed ? null : give), loot);
		return Steps.mapFailure(round, o -> {
			if (o.kind() != Outcome.Kind.CHANGED) return o;
			if (!o.equals(RETRY)) stop = BarterPolicy.Stop.valueOf(o.reason());
			return Outcome.OK;
		});
	}

	private void taken() {
		given++;
		goldBefore = -1;
		lootOwed = true;
		markProgress();
	}

	/** 這一下沒給成：金錠用完、牠走開了(下一輪重新走近)、牠不見了，或牠不收。被規矩擋下照實失敗。 */
	private Outcome notTaken(Outcome o) {
		goldBefore = -1;
		if (o.kind() == Outcome.Kind.REFUSED) return o;
		if (o.kind() == Outcome.Kind.UNMET) return o.code() == ErrorCode.MISSING_MATERIALS ? stopping(BarterPolicy.Stop.OUT_OF_GOLD) : RETRY;
		return stopping(present(Minecraft.getInstance()) ? BarterPolicy.Stop.REFUSED : BarterPolicy.Stop.GONE);
	}

	/** 背包放得下、還在地上的回禮裡最近的那個。 */
	private ItemEntity closestLoot(Minecraft mc) {
		var p = mc.player;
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
		return closest;
	}

	/** 撿回這一輪的回禮才給下一個，最多 {@link #COLLECT_MAX_TICKS}。 */
	private Step collectLoot() {
		Step pick = Steps.loop(() -> {
			ItemEntity drop = closestLoot(Minecraft.getInstance());
			if (drop == null) return null;
			// 掉落物換了位置就重新挑、重新規劃
			BlockPos at = drop.blockPosition();
			return Steps.until(m -> !drop.isAlive() || !drop.blockPosition().equals(at) || !Inv.canFit(m.player, drop.getItem()),
				WalkTo.toward(this, Goals.near(at, 0), at, _ -> false, _ -> Outcome.OK));
		});
		return Steps.within(COLLECT_MAX_TICKS, Steps.seq(Wait.until(m -> closestLoot(m) != null).atMost(LOOT_SETTLE_TICKS), pick), _ -> Outcome.OK);
	}

	/** 這一輪的回禮結算：還留在地上的(放不下、撿不到)記下來，有留下就不再給。 */
	private Outcome settleLoot(Minecraft mc) {
		for (int id : loot) {
			if (mc.level.getEntity(id) instanceof ItemEntity it && it.isAlive()) leftOnGround += it.getItem().getCount();
		}
		loot.clear();
		lootOwed = false;
		markProgress();
		return leftOnGround > 0 ? stopping(BarterPolicy.Stop.LOOT_LEFT_BEHIND) : Outcome.OK;
	}

	/** 回禮在豬布林身邊生成(OwnershipTracker 轉來)。 */
	private void onItemSpawn(ItemEntity item) {
		if (lootOwed && item.distanceToSqr(target) <= LOOT_SPAWN_RADIUS * LOOT_SPAWN_RADIUS) loot.add(item.getId());
	}

	/** 自己撿起了回禮(OwnershipTracker 轉來，實體還沒移除)。 */
	private void onItemPickedUp(ItemEntity item, int amount) {
		if (!loot.contains(item.getId())) return;
		got.merge(Inv.id(item.getItem()), amount, Integer::sum);
		if (amount >= item.getItem().getCount()) loot.remove(item.getId());
		markProgress();
	}

	/** 一個都沒給成就是失敗；給過了就回報換到什麼、為什麼停。 */
	private Outcome conclude() {
		if (given == 0 && stop != BarterPolicy.Stop.DONE) {
			return switch (stop) {
				case GONE -> Outcome.unmet(ErrorCode.NOT_FOUND, "the piglin left or is out of range").hint("pick another piglin nearby");
				case ANGRY -> Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "the piglin is angry")
					.hint("pick a calm piglin; one hurt by a player stays angry for about 30 s");
				case OUT_OF_GOLD -> Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no gold_ingot left");
				case INVENTORY_FULL -> Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no free inventory slot for the loot").hint("drop or store items first");
				default -> Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "the piglin did not take the gold")
					.hint("piglins ignore gold for 20 s after a player hurts them; pick another piglin or wait");
			};
		}
		resultText = Kv.of().put("got", Kv.counts(got)).putIf(stop.key != null, "stopped", stop.key)
			.putIf(wore != null, "wore", wore).putIf(leftOnGround > 0, "left_on_ground", leftOnGround).toString();
		return Outcome.OK;
	}
}
