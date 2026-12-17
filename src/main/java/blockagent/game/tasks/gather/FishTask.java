package blockagent.game.tasks.gather;


import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import java.util.function.Predicate;
import java.util.Comparator;
import net.minecraft.world.item.ItemStack;
import net.minecraft.client.player.LocalPlayer;
import blockagent.game.step.WalkTo;
import blockagent.game.step.Wait;
import blockagent.game.step.Steps;
import blockagent.game.step.Step;
import blockagent.game.act.UseItem;
import blockagent.game.act.Confirm;
import blockagent.core.result.Outcome;
import blockagent.game.nav.Goals;
import blockagent.core.nav.PathRules;
import blockagent.game.scan.BlockScan;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import blockagent.game.Fmt;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.mixin.FishingHookAccessor;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 釣魚(fish)：走到水邊拋竿，浮標被咬住就收竿，釣到指定數量或時間到為止。
 * 流程寫成步驟({@link #flow})；岸位、已釣到幾尾、收竿後還沒進背包的那一尾記在欄位上，被打斷後回來照當下的狀態接著做。
 */
public final class FishTask extends Task {
	/** 釣魚要帶的釣竿；工具的事前檢查讀同一個。 */
	public static final Item ROD = Items.FISHING_ROD;
	private record CastSite(BlockPos water, boolean open) {}

	/** Vanilla FishingHook.catchingFish: 100–600 tick 等候，加 20–80 tick 接近。 */
	public static final int MIN_SECONDS = 10;
	/**
	 * 走到岸位最多花這麼久(30 秒)，走不到就換一個。岸位都在 16 格內，直線走只要 70 多 tick({@code Survival.WALK_SPEED} 每 tick 約 0.22 格)；
	 * 設計取捨：留約 8 倍給繞路與下坡。量測(fish_reachable_shore 20 次，10 倍速)：岸位就在旁邊，最久 37 tick，沒有量到要繞路的情況。
	 */
	private static final int WALK_TICKS = 30 * 20;
	private static final int MAX_MISSES = 3;
	/** 拋竿後浮標這麼久還沒落在水上，就當這一竿落空(3 秒)。量測(fish_reachable_shore 20 次，10 倍速)：67 竿都在 4 tick 落水，期限是它的 15 倍；拋得更遠時沒有量。 */
	private static final int LANDING_TICKS = 60;
	/**
	 * 收竿後等漁獲飛進背包或走去撿，合計給一個走路卡住期限(10 秒)；時間到了就不等這一尾。
	 * 量測(fish_reachable_shore 20 次，10 倍速)：48 尾都自己飛進背包，沒有一次要走去撿；要走去撿時夠不夠沒有量到。
	 */
	private static final int CATCH_TICKS = 200;
	/**
	 * 收竿後這麼久漁獲還沒進背包，就走過去撿(1.5 秒)。漁獲從浮標飛向人：每 tick 的水平初速是兩者距離的 0.1 倍
	 * (javap 26.3 {@code FishingHook.retrieve})，不計阻力 10 tick 飛到，而且沒有撿拾延遲(直接 {@code new ItemEntity}，{@code DEFAULT_PICKUP_DELAY} = 0)。
	 * 取三倍：阻力讓它落在人前面一點、被地形擋住時不會太早走過去，也不會等太久。量測(fish_reachable_shore 20 次，10 倍速)：48 尾都在收竿後 9 tick 進背包，與推導相符。
	 */
	private static final int FETCH_AFTER_TICKS = 30;
	private static final Predicate<ItemStack> IS_ROD = s -> s.is(ROD);

	private final int count;
	private final int maxSec;
	private BlockPos water;
	private final Map<BlockPos, CastSite> shores = new LinkedHashMap<>();
	/** 還沒挑過岸位：第一次有開闊水面的岸位就只認那些。 */
	private boolean firstPick = true;
	private int caught;
	private int misses;
	private int beforeReel;
	/** 已經收竿、漁獲還沒進背包。 */
	private boolean pendingReel;
	private Vec3 hookAt;
	/** 收竿的那個 tick；拿來認哪些掉落物是這一竿釣上來的。 */
	private long reeledAt;
	private String stopped;
	private Map<String, Integer> before;
	/** 最近一次按釣竿的 tick(還沒按過是 -1)，與那一下之後浮標該不該在外面；伺服器處理完之前 {@code player.fishing} 還是舊的。 */
	private long pressedAt = -1;
	private boolean outAfterPress;
	/** 已經看到最近那一下生效過({@code player.fishing} 變成那一下之後該有的樣子)；之後浮標再出現或消失都不是那一下造成的。 */
	private boolean pressTookEffect;

	public FishTask(Kit kit, int count, int maxSec) {
		super(kit, "fish");
		this.count = count;
		this.maxSec = maxSec;
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().path(PathRules.FREE.walkOnly());
	}

	@Override
	public String describe() {
		return "釣魚";
	}

	@Override
	public Progress hudProgress() {
		return new Progress(caught, count);
	}

	@Override
	public String progress() {
		return "caught=" + caught + "/" + count + (water == null ? "" : " water=" + Fmt.pos(water));
	}

	@Override
	protected void start(Minecraft mc) {
		before = Inv.summary(mc.player);
	}

	@Override
	protected Step flow(Minecraft mc) {
		Step fishing = Steps.seq(Steps.defer(() -> shores.isEmpty() ? this::findShores : null), Steps.loop(this::nextCast));
		return Steps.seq(
			Steps.until(this::enough, fishing),
			Steps.defer(() -> caught > 0 ? null
				: Steps.result(Outcome.timeout(ErrorCode.TIMEOUT, (stopped == null ? "" : stopped + ": ") + "caught nothing"))));
	}

	@Override
	protected String result(Minecraft mc) {
		String change = Inv.diff(before, Inv.summary(mc.player));
		return (stopped == null ? "" : "stopped=" + stopped) + (change.isEmpty() ? "" : " inv_change=" + change);
	}

	/** 收尾時浮標還在外面就收回來。 */
	@Override
	protected void tidy(Minecraft mc) {
		reelIn(mc);
		super.tidy(mc);
	}

	/** 浮標在外面(或即將出現)就按一下收回來。斷線時沒有玩家，什麼都不做。 */
	private void reelIn(Minecraft mc) {
		if (mc.player == null || !bobberWillBeOut(mc) || !IS_ROD.test(mc.player.getMainHandItem())) return;
		UseItem.press(mc);
		pressed(false);
	}

	private void pressed(boolean bobberOut) {
		pressedAt = kit.tick();
		outAfterPress = bobberOut;
		pressTookEffect = false;
	}

	/** 每 tick 記下最近那一下有沒有生效過。 */
	private void watchPress(Minecraft mc) {
		if (pressedAt >= 0 && (mc.player.fishing != null) == outAfterPress) pressTookEffect = true;
	}

	/**
	 * 伺服器處理完已經送出的那幾下之後，浮標在不在外面。剛按的那一下還沒生效時({@code player.fishing} 與預期不符)照預期算：
	 * 拋竿還沒生效就再按一下，伺服器依序處理，浮標一出現就被收回；收竿還沒生效就不能再按，否則第二下會變成拋竿。
	 * 那一下已經生效過、之後浮標又消失(或又出現)時照現在的樣子算；等了 {@link Confirm#BOBBER_CAST} 的期限還沒生效就當它沒送到
	 * (和 {@code UseItem} 一樣：送出後第這麼多個 tick 就算到期)。
	 */
	private boolean bobberWillBeOut(Minecraft mc) {
		watchPress(mc);
		boolean out = mc.player.fishing != null;
		boolean pending = pressedAt >= 0 && !pressTookEffect && out != outAfterPress && kit.tick() - pressedAt < Confirm.BOBBER_CAST.ticks();
		return pending ? outAfterPress : out;
	}

	/**
	 * 每 tick 先結算剛收竿的那一尾(釣到的東西可能要一兩秒才飛進背包，也可能在被打斷期間才進來)；
	 * 釣夠了，或時間到而且不在等漁獲進背包，就停。
	 */
	private boolean enough(Minecraft mc) {
		watchPress(mc);
		if (pendingReel && catchTotal(mc.player) > beforeReel) {
			caught++;
			misses = 0;
			pendingReel = false;
			markProgress();
		}
		if (caught >= count) return true;
		if (elapsed() < maxSec * 20L || pendingReel) return false;
		stopped = "time_up";
		return true;
	}

	/** 一竿一輪。被打斷前已經收竿的，先等那一尾。 */
	private Step nextCast() {
		if (pendingReel) return awaitCatch();
		// 時間到了不再拋竿：這個 tick 的結算已經過了，等下一個 tick 收工
		if (elapsed() >= maxSec * 20L) return Wait.until(_ -> true).atLeast(1);
		return Steps.seq(Steps.defer(this::toShore), Steps.defer(this::castAndReel));
	}

	/** 不在拋得了竿的岸位上就走過去；有開闊水面的岸位就只走去那些。 */
	private Step toShore() {
		Minecraft mc = Minecraft.getInstance();
		List<BlockPos> openShores = shores.entrySet().stream().filter(e -> e.getValue().open()).map(Map.Entry::getKey).toList();
		boolean openOnly = !openShores.isEmpty();
		boolean here = selectCastSite(mc, firstPick && openOnly);
		firstPick = false;
		if (here) return null;
		List<BlockPos> targets = openOnly ? openShores : List.copyOf(shores.keySet());
		BlockPos feet = mc.player.blockPosition();
		BlockPos nearest = targets.stream().min(Comparator.comparingDouble(t -> t.distSqr(feet))).orElseThrow();
		Outcome blocked = Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot reach a shore from which to cast");
		Step walk = Steps.within(WALK_TICKS,
			WalkTo.toward(this, Goals.atAnyOf(targets), nearest, m -> selectCastSite(m, openOnly), _ -> blocked), _ -> blocked);
		return Steps.seq(Steps.mapFailure(walk, failure -> dropShores(openOnly, failure)), Steps.defer(this::toShore));
	}

	/** 走不到：站著的這個岸位拋不了竿就劃掉它；本來只挑開闊水面的就改挑其他岸位；都沒有了才算失敗。 */
	private Outcome dropShores(boolean openOnly, Outcome failure) {
		BlockPos arrived = Minecraft.getInstance().player.blockPosition();
		if (shores.remove(arrived) != null && !shores.isEmpty()) return Outcome.OK;
		if (openOnly && shores.values().removeIf(CastSite::open) && !shores.isEmpty()) return Outcome.OK;
		return failure;
	}

	/** 拋竿、等咬鉤、收竿、等漁獲進背包。浮標沒落在水上算落空，連續落空 {@link #MAX_MISSES} 次就放棄；釣竿沒了照實回報。 */
	private Step castAndReel() {
		BlockPos spot = water;
		UseItem retract = new UseItem(kit.hands, IS_ROD, Confirm.BOBBER_REELED, m -> m.player.fishing == null)
			.whenSent(() -> pressed(false))
			.failing(ErrorCode.MISSING_TOOL, "fishing rod is gone", "bobber was not reeled in");
		UseItem cast = new UseItem(kit.hands, IS_ROD, Confirm.BOBBER_CAST, m -> m.player.fishing != null)
			.aiming(p -> aimAt(p, spot))
			.whenSent(() -> pressed(true))
			.failing(ErrorCode.MISSING_TOOL, "fishing rod is gone", "bobber was not cast");
		UseItem reel = new UseItem(kit.hands, IS_ROD, Confirm.BOBBER_REELED, m -> m.player.fishing == null)
			.whenSent(() -> pressed(false))
			.failing(ErrorCode.MISSING_TOOL, "fishing rod is gone", "bobber was not reeled in");
		Step attempt = Steps.seq(
			// 上一竿還在外面：先收回來
			Steps.perform(retract),
			Steps.perform(cast),
			Steps.guard(this::bobberOut, Steps.seq(
				Wait.until(FishTask::bobberOnWater).atMost(LANDING_TICKS).orFail(m -> Outcome.rejected(ErrorCode.PATH_BLOCKED, landedOn(m, spot))),
				Wait.until(m -> ((FishingHookAccessor) m.player.fishing).blockagent$isBiting()))),
			Steps.run(m -> {
				beforeReel = catchTotal(m.player);
				pendingReel = true;
				hookAt = m.player.fishing.position();
				reeledAt = kit.tick();
			}),
			// 最後一竿把釣竿用壞、或浮標慢一點才消失，都不影響這一尾算不算數
			Steps.mapFailure(Steps.perform(reel), _ -> Outcome.OK),
			awaitCatch());
		return Steps.mapFailure(attempt, failure -> failure.kind() == Outcome.Kind.UNMET ? failure : miss(failure));
	}

	/** 朝水面的方向，俯仰角用浮標的飛行模擬算出落點正好在目標格。 */
	private static void aimAt(LocalPlayer p, BlockPos spot) {
		Vec3 target = Vec3.atBottomCenterOf(spot).add(0, 0.9, 0);
		float pitch = castPitch(Math.hypot(target.x - p.getX(), target.z - p.getZ()), target.y - p.getEyeY());
		Moves.lookAtWithPitch(p, target, pitch);
	}

	/** 等魚上鉤期間浮標要一直在；站著等也算有進展。 */
	private Outcome bobberOut(Minecraft mc) {
		if (mc.player.fishing == null) return Outcome.rejected(ErrorCode.PATH_BLOCKED, "bobber disappeared before a bite");
		markProgress();
		return Outcome.OK;
	}

	/** 客戶端的 FishingHook.isInWater() 不可靠(浮在水面上也回 false)，直接看浮標所在格和下面一格是不是水。 */
	private static boolean bobberOnWater(Minecraft mc) {
		BlockPos at = mc.player.fishing.blockPosition();
		return mc.level.getFluidState(at).is(net.minecraft.tags.FluidTags.WATER)
			|| mc.level.getFluidState(at.below()).is(net.minecraft.tags.FluidTags.WATER);
	}

	private static String landedOn(Minecraft mc, BlockPos spot) {
		BlockPos at = mc.player.fishing.blockPosition();
		return "bobber landed on " + blockagent.game.world.RuleGuard.shortId(mc.level.getBlockState(at.below())) + " at "
			+ Fmt.pos(at) + " instead of the water at " + Fmt.pos(spot);
	}

	/** 這一竿落空：把浮標收回來，下一輪重拋。 */
	private Outcome miss(Outcome failure) {
		reelIn(Minecraft.getInstance());
		if (++misses < MAX_MISSES) return Outcome.OK;
		return Outcome.rejected(ErrorCode.PATH_BLOCKED, failure.reason() + " (" + misses + " times in a row); try a more open water surface");
	}

	/**
	 * 收竿後等漁獲進背包({@link #enough} 結算)。釣到的東西通常會飛過來；被岸邊擋住、停在水裡時，自己過去撿。
	 * 等滿 {@link #CATCH_TICKS} 還沒進來就不等這一尾。
	 */
	private Step awaitCatch() {
		Step fetch = Steps.loop(() -> {
			if (!pendingReel) return null;
			BlockPos at = strandedCatch(Minecraft.getInstance());
			if (at == null) return Wait.until(_ -> true).atLeast(1);
			return WalkTo.toward(this, Goals.near(at, 0), at, _ -> !pendingReel, _ -> Outcome.OK);
		});
		return Steps.seq(
			Wait.until(_ -> !pendingReel).atMost(FETCH_AFTER_TICKS),
			Steps.within(CATCH_TICKS - FETCH_AFTER_TICKS, fetch, _ -> Outcome.OK),
			Steps.run(_ -> pendingReel = false));
	}

	/** 剛釣上來、停在浮標附近的掉落物在哪一格；沒有回 null。 */
	private BlockPos strandedCatch(Minecraft mc) {
		long sinceReel = kit.tick() - reeledAt;
		var items = Sense.now(mc).in(mc.player, net.minecraft.world.phys.AABB.ofSize(hookAt, 6, 4, 6),
			e -> e instanceof net.minecraft.world.entity.item.ItemEntity && e.tickCount <= sinceReel + 5);
		return items.isEmpty() ? null : items.getFirst().blockPosition();
	}

	private static boolean surface(Minecraft mc, BlockPos b) {
		return mc.level.getFluidState(b).isSource() && mc.level.getBlockState(b).is(Blocks.WATER) && mc.level.getBlockState(b.above()).isAir();
	}

	private static boolean open(Minecraft mc, BlockPos b) {
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) if (!surface(mc, b.offset(dx, 0, dz))) return false;
		return true;
	}

	/** 掃 16 格內的水面，列出站得住、拋得到水面的岸位。 */
	private Outcome findShores(Minecraft mc) {
		List<BlockPos> waters = BlockScan.scan(mc, List.of(Blocks.WATER), 16, BlockScan.MAX_SCAN, b -> surface(mc, b));
		if (waters.isEmpty()) return Outcome.unmet(ErrorCode.NOT_FOUND, "no water surface within 16 blocks");
		Map<BlockPos, Boolean> standable = new HashMap<>();
		shores.clear();
		for (BlockPos source : waters) {
			boolean openWater = open(mc, source);
			for (BlockPos shore : BlockPos.betweenClosed(source.offset(-5, 0, -5), source.offset(5, 2, 5))) {
				int dx = shore.getX() - source.getX(), dz = shore.getZ() - source.getZ();
				int radiusSq = dx * dx + dz * dz;
				if (radiusSq < 4 || radiusSq > 25) continue;
				CastSite old = shores.get(shore);
				if (old != null && (old.open() || !openWater)) continue;
				if (!standable.computeIfAbsent(shore.immutable(), at -> HazardScan.standable(mc.level, at)
					&& !HazardScan.burnTouches(mc.level, at))) continue;
				Vec3 eyes = Vec3.atBottomCenterOf(shore).add(0, mc.player.getEyeHeight(), 0);
				if (clearCast(mc, eyes, source)) shores.put(shore.immutable(), new CastSite(source, openWater));
			}
		}
		return shores.isEmpty() ? Outcome.unmet(ErrorCode.PATH_BLOCKED, "no shore with a clear cast to nearby water") : Outcome.OK;
	}

	/** 走到任何一組岸位，再用角色實際視點確認能拋竿。 */
	private boolean selectCastSite(Minecraft mc, boolean openOnly) {
		var p = mc.player;
		if (!p.onGround() || p.isInWater()) return false;
		var site = shores.get(p.blockPosition());
		if (site == null || (openOnly && !site.open()) || !surface(mc, site.water()) || !clearCast(mc, p.getEyePosition(), site.water())) return false;
		water = site.water();
		return true;
	}

	private static boolean clearCast(Minecraft mc, Vec3 eyes, BlockPos source) {
		Vec3 target = Vec3.atBottomCenterOf(source).add(0, 1, 0);
		var hit = mc.level.clip(new net.minecraft.world.level.ClipContext(eyes, target,
			net.minecraft.world.level.ClipContext.Block.COLLIDER, net.minecraft.world.level.ClipContext.Fluid.NONE, mc.player));
		return hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS;
	}

	/**
	 * 浮標的拋射：原版 FishingHook 的初速是水平 0.6·cos(仰角)+0.5、垂直 −(0.6·sin+0.5·tan)，
	 * 每 tick 先受重力 0.03 再移動、速度乘 0.92。回傳落點離 h 最近的俯仰角(正值往下看)。
	 */
	static float castPitch(double h, double dy) {
		float best = 20f;
		double bestErr = Double.MAX_VALUE;
		for (float pitch = -30f; pitch <= 70f; pitch += 1f) {
			double r = Math.toRadians(pitch);
			double vx = 0.6 * Math.cos(r) + 0.5, vy = -(0.6 * Math.sin(r) + 0.5 * Math.tan(r)), x = 0, y = 0;
			for (int t = 0; t < 200 && y > dy; t++) {
				vy -= 0.03;
				x += vx;
				y += vy;
				vx *= 0.92;
				vy *= 0.92;
			}
			double err = Math.abs(x - h);
			if (err < bestErr) {
				bestErr = err;
				best = pitch;
			}
		}
		return best;
	}

	/** 背包裡釣竿以外的物品總數。釣竿在最後一竿斷掉時總數不變，只看釣竿以外的才算得到那一尾。 */
	private static int catchTotal(net.minecraft.world.entity.player.Player p) {
		return Inv.total(p) - Inv.count(p, ROD);
	}
}
