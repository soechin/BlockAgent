package blockagent.game.tasks.entity;

import blockagent.game.step.Kit;
import blockagent.core.entity.Loot;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.Body;
import blockagent.game.act.Moves;
import blockagent.game.act.UseEntity;
import blockagent.game.nav.Goals;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.tasks.EntityTask;
import blockagent.game.world.WaterFloat;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Shearable;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** 對生物用手上的物品(use_on_entity)：剪羊毛、餵食繁殖、拴繩、擠奶…，用完撿起掉在旁邊的東西。 */
public final class UseEntityTask extends EntityTask {
	/**
	 * 連續這麼久沒撿到新的掉落物就不撿了(5 秒)，撿到一個就重算。下限是撿拾延遲 10 tick
	 * (javap 26.3 {@code Entity.spawnAtLocation} → {@code ItemEntity.setDefaultPickUpDelay})加上走 {@link Loot#RADIUS_SQUARED} 那 2.5 格的十幾 tick。
	 * 量測(shear_collects_wool，10 倍速)：羊毛掉在推不動的羊另一側時要繞過去，80 次裡 5 次整個情境多花約 45 tick；
	 * 期限 60 tick 時 38/40 通過(失敗都是這種情況)，放寬後 80/80。取 100 tick，比量到最慢的多留約一半。
	 */
	private static final int COLLECT_TICKS = 100;

	private final Item item; // null=空手
	private Map<String, Integer> before;
	/** 已經對目標用過了(被打斷後回來不再用第二次，只接著撿)。 */
	private boolean used;
	/** 互動後 {@link Loot#SPAWN_TICKS} 內在目標旁邊生成的物品算這一下掉的；這段時間內是 true。 */
	private boolean dropsExpected;
	/** 互動後在目標旁邊新生成、還沒撿到的物品(OwnershipTracker 通知)。 */
	private final Set<Integer> drops = new HashSet<>();
	private int picked;

	public UseEntityTask(Kit kit, Entity target, Item item) {
		super(kit, "use_on_entity", target);
		events.whenItemSpawned(this::onItemSpawn);
		events.whenItemPickedUp((drop, _) -> onItemPickedUp(drop));
		this.item = item;
	}

	private String what() {
		return item == null ? "空手" : name(item);
	}

	private String whatId() {
		return item == null ? "empty hand" : Inv.id(item);
	}

	@Override
	public String describe() {
		return "對 " + hudName() + " 用" + what();
	}

	@Override
	public String progress() {
		return "target=" + targetName + (used ? " state=collecting" : " state=walking");
	}

	@Override
	protected void start(Minecraft mc) {
		before = Inv.summary(mc.player);
	}

	/** 走近 → 拿好東西按右鍵 → 撿起這一下掉出來的東西。 */
	@Override
	protected Step flow(Minecraft mc) {
		UseEntity click = use().failing("using " + whatId() + " on " + targetName + " had no effect (already sheared, wrong food, cooldown, or a baby)",
			"using " + whatId() + " on " + targetName + " had no effect");
		if (item == null) click.holding(ItemStack::isEmpty, ErrorCode.INVALID_ARGUMENT, "need an empty hand but the inventory has no free slot");
		else click.holding(s -> s.is(item), ErrorCode.MISSING_MATERIALS, "no " + Inv.id(item) + " in inventory");
		Step use = Steps.defer(() -> used ? null : Steps.seq(
			approach(),
			Steps.defer(() -> nothingToShear() ? Steps.result(Outcome.rejected(ErrorCode.INVALID_ARGUMENT,
				"using " + whatId() + " on " + targetName + " had no effect (already sheared, or a baby)")) : null),
			// 掉落物可能跟這一下的結果同一個 tick 到：先開始記
			Steps.run(_ -> dropsExpected = true),
			Steps.perform(click),
			Steps.run(_ -> {
				used = true;
				markProgress();
			})));
		return Steps.seq(use, Steps.defer(this::collect));
	}

	@Override
	protected String result(Minecraft mc) {
		String change = Inv.diff(before, Inv.summary(mc.player));
		return change.isEmpty() ? "" : "inv_change=" + change;
	}

	/**
	 * 拿剪刀點現在剪不了的生物。客戶端對剪刀一律回報這一下有效(javap 26.3 {@code Sheep.mobInteract}：手上是剪刀時，
	 * 不在伺服器端就回 {@code CONSUME})，所以要自己先看；剪過沒有由實體資料同步，客戶端看得到。
	 */
	private boolean nothingToShear() {
		return item == Items.SHEARS && target instanceof Shearable shearable && !shearable.readyForShearing();
	}

	private void onItemSpawn(ItemEntity item) {
		if (dropsExpected && item.distanceToSqr(target) <= Loot.RADIUS_SQUARED) drops.add(item.getId());
	}

	private void onItemPickedUp(ItemEntity item) {
		if (drops.remove(item.getId())) {
			picked++;
			markProgress();
		}
	}

	/** 撿起互動後掉在目標旁邊的新物品(剪下的羊毛等)；一直撿不到就失敗並附位置。 */
	private Step collect() {
		Step window = Steps.seq(Wait.until(_ -> true).atLeast(Loot.SPAWN_TICKS), Steps.run(_ -> dropsExpected = false));
		Step pick = Steps.progressing(COLLECT_TICKS, _ -> picked, 0, Steps.loop(this::nextDrop), this::leftBehind);
		return Steps.seq(Steps.run(_ -> dropsExpected = true), Steps.during(pick, window));
	}

	private ItemEntity closestDrop(Minecraft mc) {
		ItemEntity closest = null;
		for (int id : List.copyOf(drops)) {
			if (!(mc.level.getEntity(id) instanceof ItemEntity drop) || !drop.isAlive()) {
				drops.remove(id);
			} else if (closest == null || drop.distanceToSqr(mc.player) < closest.distanceToSqr(mc.player)) {
				closest = drop;
			}
		}
		return closest;
	}

	/** 自己浮在水面、掉落物也漂在看得到的水面上：導航在水面走不好，直接游過去。 */
	private static boolean afloat(Minecraft mc, ItemEntity drop) {
		return WaterFloat.needsSurfaceFloat(mc) && mc.player.hasLineOfSight(drop) && WaterFloat.isOnWaterSurface(mc.level, drop);
	}

	private Step nextDrop() {
		Minecraft mc = Minecraft.getInstance();
		ItemEntity drop = closestDrop(mc);
		if (drop == null) {
			if (!dropsExpected) return null;
			// 等掉落物生成；人在水裡就踩水
			return Steps.during(Wait.until(m -> !dropsExpected || closestDrop(m) != null), m -> {
				if (WaterFloat.needsSurfaceFloat(m)) tread(false);
				return Outcome.PENDING;
			});
		}
		if (afloat(mc, drop)) {
			return Steps.until(m -> !drop.isAlive() || !afloat(m, drop), m -> {
				if (kit.userLooking()) {
					tread(false);
				} else {
					Moves.lookAt(m.player, drop.position());
					tread(true);
				}
				return Outcome.PENDING;
			});
		}
		// 掉落物換了位置就重新挑、重新規劃
		BlockPos at = drop.blockPosition();
		return Steps.until(m -> !drop.isAlive() || !drop.blockPosition().equals(at) || afloat(m, drop),
			WalkTo.toward(this, Goals.pickup(mc.level, drop), at, _ -> false, _ -> Outcome.OK));
	}

	private Outcome leftBehind(Minecraft mc) {
		String change = Inv.diff(before, Inv.summary(mc.player));
		String left = String.join(";", drops.stream().map(mc.level::getEntity).filter(Objects::nonNull)
			.map(e -> Fmt.pos(e.blockPosition())).distinct().limit(5).toList());
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, "used " + whatId() + " on " + targetName + " but some drops could not be picked up; drops_left=" + left
			+ (change.isEmpty() ? "" : " inv_change=" + change)).hint("walk to drops_left to pick them up");
	}

	/** 這一 tick 踩水浮在水面；{@code forward} 時同時往前游。 */
	private void tread(boolean forward) {
		kit.body.press(Body.Key.JUMP);
		kit.body.press(Body.Key.FORWARD, forward);
	}
}
