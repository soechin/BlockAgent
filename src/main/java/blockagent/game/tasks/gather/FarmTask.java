package blockagent.game.tasks.gather;


import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import blockagent.game.tasks.build.BreakTask;
import blockagent.game.tasks.build.BuildTask;
import blockagent.game.tasks.entity.FenceRoute;
import blockagent.game.tasks.entity.PenDoor;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.world.FarmWater;
import blockagent.core.world.FarmWater.XZ;
import blockagent.core.OwnershipLedger;
import blockagent.core.world.PlantLayout;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.world.BucketUse;
import blockagent.game.Inv;
import blockagent.game.world.OwnershipTracker;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * till_and_plant：整地、灌溉，再鋤地播種耕地作物(收成見 {@link HarvestTask})。
 * 先在缺水的地方挖一格倒水源，再逐格打掉擋住鋤頭的天然植物、鋤地、播種，最後撿回這段時間掉在田邊的東西。
 * 回報的座標都是地面那一格。田被柵欄圍起來時從柵欄門進出、隨手關門({@link FenceRoute})。
 */
public final class FarmTask extends Task {
	// 略過原因(回報給 AI 的鍵名)
	static final String NOT_SOIL = "not_soil";
	static final String OTHERS = "others";
	static final String BLOCKED = "blocked";
	static final String UNREACHABLE = "unreachable";
	static final String UNTILLABLE = "untillable";
	static final String NOT_PLANTED = "not_planted";
	static final String WATER_FAILED = "water_failed";
	static final String WATER_HOLE = "water_hole";
	/** 要放水的格子沒水可倒，種子也不夠改種。 */
	static final String NO_WATER = "no_water";

	/** 開工時預估田會缺水的原因。 */
	public static final String DRY_EVAPORATES = "evaporates";
	public static final String DRY_NO_BUCKET = "no_bucket";
	public static final String DRY_NO_SOURCE = "no_water_source";
	public static final String DRY_NO_BUCKET_SPACE = "no_bucket_space";
	public static final String DRY_NO_SPOT = "no_spot";

	/** 走不到的格子在 Baritone 停下後再等 2 秒就略過(同 plant，經驗值)。 */
	private static final int WALK_GIVE_UP_TICKS = 40;
	/** 鋤下去後等耕地出現：伺服器一來一回加客戶端預測，0.5 秒還沒變就是鋤不動(經驗值)。 */
	private static final int TILL_TICKS = 10;
	/** 播種後等作物出現，1 秒(經驗值)。 */
	private static final int PLANT_TICKS = 20;
	/** 倒水、裝水後等伺服器回送：同 {@link OwnershipLedger#CONFIRM_TICKS} 的確認時限。 */
	private static final int CONFIRM_TICKS = OwnershipLedger.CONFIRM_TICKS;
	/** 不為了裝一桶水走太遠：身邊 16 格(約一個區塊)找不到水源，剩下的田就缺水(經驗值)。 */
	public static final int REFILL_RADIUS = 16;
	/** 連續 3 個水源裝不到水(視線被擋或走不到)就不再找(經驗值)。 */
	private static final int REFILL_TRIES = 3;
	/** 每次最多沿幾格流動水回溯水源(約一個區塊截面體積)。超出上限就放棄補水，避免掃描佔住 client thread。 */
	private static final int MAX_FLOW_TRACE = 4096;
	/** 原版 FlowingFluid.getNewLiquid 從上方或四個水平鄰格取水。 */
	private static final List<Direction> UPSTREAM = List.of(Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST);
	/** 站在旁邊倒水：水平距離 1.5 格內(含斜角)從眼睛看得進一格深的洞(幾何推導：眼高 1.62，斜角 √2 格時視線在洞口離中心約 0.54 格，仍在對角半寬 0.71 內)。 */
	private static final double POUR_DISTANCE = 1.5;
	/** 看洞壁時瞄面中央往上 0.3 格：越靠洞口越不會被站的那格擋住，又離上緣留 0.2 格容差(幾何推導)。 */
	private static final double WALL_AIM_RAISE = 0.3;
	/** 瞄水源水面的高度：原版水源的流體高度 8/9≈0.89 格，往下留一點才不會擦過水面邊緣(幾何推導)。 */
	private static final double SOURCE_SURFACE_AIM = 0.85;
	/** 收尾撿掉落物的範圍：田外再 2 格(打掉的草、挖起的土會彈出一點距離，經驗值)。 */
	private static final int SWEEP_MARGIN = 2;
	/** 撿一個掉落物最多 3 秒，撿不到就留著(同 harvest 站旁邊撿的時限)。 */
	private static final int SWEEP_ITEM_TICKS = HarvestTask.SIDE_PICKUP_MAX_TICKS;
	/** 收尾撿東西合計最多 20 秒(經驗值：一片 9x9 的草打掉約掉十來顆種子)。 */
	private static final int SWEEP_TICKS = 400;

	public static final Map<Block, Item> SEED_OF = Map.of(
		Blocks.WHEAT, Items.WHEAT_SEEDS, Blocks.CARROTS, Items.CARROT, Blocks.POTATOES, Items.POTATO, Blocks.BEETROOTS, Items.BEETROOT_SEEDS);
	public static final Map<Item, Block> CROP_OF = Map.of(
		Items.WHEAT_SEEDS, Blocks.WHEAT, Items.CARROT, Blocks.CARROTS, Items.POTATO, Blocks.POTATOES, Items.BEETROOT_SEEDS, Blocks.BEETROOTS,
		Items.MELON_SEEDS, Blocks.MELON_STEM, Items.PUMPKIN_SEEDS, Blocks.PUMPKIN_STEM);

	/** 開工前的整地檢查：能種的格子(含要放水的)、其中上面有植物要先打掉的、略過的格子與原因。 */
	public record Survey(BlockPos min, BlockPos max, List<BlockPos> cells, List<BlockPos> clear, List<PlantLayout.Cell> skipped) {}

	/** 灌溉規劃：要挖洞倒水的格子、放完仍缺水的格數與原因、身上的水桶不夠時要去裝水的水源。 */
	public record Irrigation(List<BlockPos> water, int dry, String dryWhy, BlockPos refill) {}

	/** 擋住鋤頭、可以先打掉的天然植物(草、蕨、花、枯灌木、一層雪…)；作物與甜莓叢不動。 */
	static boolean clearable(Agent a, Level level, BlockPos p, BlockState st) {
		return BuildTask.clearablePlant(a, level, p, st) && !HarvestTask.plant(st);
	}

	/**
	 * 逐格檢查田那一層。鋤頭要地面在 {@code #turns_into_farmland} 而且上面是空氣
	 * (javap 26.3 {@code BlockTransformers}：{@code TURNS_INTO_FARMLAND} 加上 {@code UP} 是 {@code #air} 才變 {@code FARMLAND})，
	 * 所以上面有可打掉的植物也算能種；自己的耕地重種；不是天然也不是自己的土不動。
	 */
	public static Survey survey(Agent a, Level level, BlockPos c1, BlockPos c2) {
		int y = Math.min(c1.getY(), c2.getY());
		BlockPos min = new BlockPos(Math.min(c1.getX(), c2.getX()), y, Math.min(c1.getZ(), c2.getZ()));
		BlockPos max = new BlockPos(Math.max(c1.getX(), c2.getX()), y, Math.max(c1.getZ(), c2.getZ()));
		List<BlockPos> cells = new ArrayList<>(), clear = new ArrayList<>();
		List<PlantLayout.Cell> skipped = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(min, max)) {
			BlockState st = level.getBlockState(p);
			BlockPos up = p.above();
			BlockState above = level.getBlockState(up);
			boolean farmland = st.is(Blocks.FARMLAND), owned = a.guard.isOwned(level, p);
			String why = null;
			if (!farmland && !st.is(BlockTags.TURNS_INTO_FARMLAND)) why = NOT_SOIL;
			else if (!owned && (farmland || !a.guard.isNatural(st))) why = OTHERS;
			else if (!above.isAir() && !clearable(a, level, up, above)) why = BLOCKED;
			if (why != null) {
				skipped.add(new PlantLayout.Cell(p.getX(), p.getY(), p.getZ(), why));
				continue;
			}
			cells.add(p.immutable());
			if (!above.isAir()) clear.add(up.immutable());
		}
		return new Survey(min, max, cells, clear, skipped);
	}

	/**
	 * 規劃灌溉：已被水保濕的格子不管，缺水的格子由 {@link FarmWater#plan} 挑放水的地方。
	 * 身上的水桶倒完後，附近有水源才繼續(空桶回去裝)，否則只放身上那幾桶。
	 */
	public static Irrigation irrigation(Agent a, Minecraft mc, Survey s) {
		Level level = mc.level;
		List<XZ> cells = s.cells().stream().map(FarmTask::xz).toList();
		Set<XZ> dry = new HashSet<>(cells);
		dry.removeAll(FarmWater.wet(cells, waterColumns(level, s.min(), s.max())));
		if (dry.isEmpty()) return new Irrigation(List.of(), 0, null, null);
		if (level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, s.min())) {
			return new Irrigation(List.of(), dry.size(), DRY_EVAPORATES, null);
		}
		int filled = Inv.count(mc.player, Items.WATER_BUCKET), empty = Inv.count(mc.player, Items.BUCKET);
		if (filled + empty == 0) return new Irrigation(List.of(), dry.size(), DRY_NO_BUCKET, null);
		boolean canRefill = filled > 0 || canKeepRefilledBucket(mc.player);
		if (!canRefill) return new Irrigation(List.of(), dry.size(), DRY_NO_BUCKET_SPACE, null);
		BlockPos refill = refillSource(mc, s.min(), s.max(), Set.of());
		int limit = refill != null ? Integer.MAX_VALUE : filled;
		Set<XZ> candidates = new HashSet<>();
		for (BlockPos p : s.cells()) {
			if (holdsWater(a, level, p)) candidates.add(xz(p));
		}
		var plan = FarmWater.plan(dry, candidates, limit);
		List<BlockPos> water = plan.water().stream().map(c -> new BlockPos(c.x(), s.min().getY(), c.z())).toList();
		String why = plan.dry().isEmpty() ? null : water.size() >= limit ? DRY_NO_SOURCE : DRY_NO_SPOT;
		return new Irrigation(water, plan.dry().size(), why, water.size() > filled ? refill : null);
	}

	private static XZ xz(BlockPos p) {
		return new XZ(p.getX(), p.getZ());
	}

	/** 田外擴保濕距離內、在田那層或上一層有水的欄(javap 26.3 {@code FarmlandBlock.isNearWater} 看 {@code FluidTags.WATER})。 */
	static Set<XZ> waterColumns(Level level, BlockPos min, BlockPos max) {
		Set<XZ> out = new HashSet<>();
		for (BlockPos p : hydrationArea(min, max)) {
			if (level.getFluidState(p).is(FluidTags.WATER)) out.add(xz(p));
		}
		return out;
	}

	/** 挖掉這格倒水後水會留在洞裡：自己挖得動，底下和四周都擋得住水。 */
	static boolean holdsWater(Agent a, Level level, BlockPos p) {
		if (!a.guard.canBreak(level, p).allowed() || !walls(level.getBlockState(p.below()))) return false;
		for (Direction d : Direction.Plane.HORIZONTAL) {
			if (!walls(level.getBlockState(p.relative(d)))) return false;
		}
		return true;
	}

	/**
	 * 水流不進這格：javap 26.3 {@code FlowingFluid.canHoldAnyFluid} 只讓水進可含水的方塊({@code LiquidBlockContainer})
	 * 與 {@code #washed_away_by_fluids}(含空氣、水、草、花、火把)。
	 */
	private static boolean walls(BlockState st) {
		return !(st.getBlock() instanceof LiquidBlockContainer) && !st.is(BlockTags.WASHED_AWAY_BY_FLUIDS);
	}

	private static Iterable<BlockPos> hydrationArea(BlockPos min, BlockPos max) {
		return BlockPos.betweenClosed(min.offset(-FarmWater.REACH, 0, -FarmWater.REACH),
			max.offset(FarmWater.REACH, FarmWater.ABOVE, FarmWater.REACH));
	}

	private static boolean isWaterSource(BlockState state) {
		var fluid = state.getFluidState();
		return fluid.is(FluidTags.WATER) && fluid.isSource();
	}

	/** 身邊可以裝水的水源，略過供應田地或試過裝不到的水源。 */
	static BlockPos refillSource(Minecraft mc, BlockPos min, BlockPos max, Set<BlockPos> tried) {
		Set<BlockPos> supply = supplyingSources(mc.level, min, max);
		if (supply == null) return null;
		var found = Moves.scan(mc, List.of(Blocks.WATER), REFILL_RADIUS, 1,
			p -> isWaterSource(mc.level.getBlockState(p)) && !supply.contains(p) && !tried.contains(p));
		return found.isEmpty() ? null : found.getFirst();
	}

	/** 保留直接保濕的水源，並沿流動水回溯可能供水的來源。無法在預算內判定時回 null。 */
	private static Set<BlockPos> supplyingSources(Level level, BlockPos min, BlockPos max) {
		Set<BlockPos> sources = new HashSet<>();
		Set<BlockPos> visited = new HashSet<>();
		var upstream = new ArrayDeque<BlockPos>();
		for (BlockPos pos : hydrationArea(min, max)) {
			BlockState state = level.getBlockState(pos);
			if (isWaterSource(state)) sources.add(pos.immutable());
			else if (state.getFluidState().is(FluidTags.WATER) && visited.add(pos.immutable())) upstream.add(pos.immutable());
		}
		while (!upstream.isEmpty()) {
			if (visited.size() > MAX_FLOW_TRACE) return null;
			BlockPos flowing = upstream.remove();
			for (Direction dir : UPSTREAM) {
				BlockPos neighbor = flowing.relative(dir);
				if (!visited.add(neighbor)) continue;
				BlockState state = level.getBlockState(neighbor);
				if (isWaterSource(state)) sources.add(neighbor);
				else if (state.getFluidState().is(FluidTags.WATER)) upstream.add(neighbor);
			}
		}
		return sources;
	}

	private enum Phase {
		WATER_NEXT, WATER_START, WATER_WALK, WATER_DIG, POUR, POUR_WAIT, RESTORE_WAIT, REFILL_WALK, REFILL_WAIT,
		NEXT, WALK, CLEAR, ACT, WAIT, VERIFY_PLANT, SWEEP, DONE
	}

	private enum Dig {DONE, WORKING, BLOCKED}

	private final ClientLevel level;
	private final BlockPos min, max;
	private final List<BlockPos> water;
	private final Set<BlockPos> field;
	private final List<BlockPos> targets; // 要鋤的地面
	private final Item seed;
	private final FenceRoute route;
	private Phase phase = Phase.WATER_NEXT;
	private int widx = -1;
	private int idx = -1;
	private int doneCount;
	private int waitTicks;
	private int cleared;
	private int waterPlaced;
	private int waterMissed;
	private Block wellSoil;
	private String waterFailure;
	private CompletableFuture<OwnershipTracker.Confirmation> waterEcho;
	private final List<BlockPos> planted = new ArrayList<>();
	private final List<PlantLayout.Cell> skipped = new ArrayList<>();
	/** 正在挖的方塊與挖了幾 tick。 */
	private BlockPos digging;
	private int digTicks;
	/** 倒水前打不掉的植物：不再試，留給鋤地那一輪回報。 */
	private final Set<BlockPos> stuckPlants = new HashSet<>();
	private BlockPos refill;
	private final Set<BlockPos> triedSources = new HashSet<>();
	private int refillFails;
	private int bucketsBefore;
	/** 開工時田邊就有的掉落物(不是這次掉的，不撿)。 */
	private final Set<Integer> oldItems = new HashSet<>();
	private final Set<Integer> leftItems = new HashSet<>();
	private ItemEntity sweepTarget;
	private int sweepTicks;
	private int itemTicks;
	/**
	 * 鋤地後等伺服器回送耕地上方那格才播種。原版 ServerGamePacketListenerImpl.handleUseItemOn 處理完點擊，
	 * 會立刻回送點擊格與 clickedPos.relative(face) 兩格的方塊更新；若照客戶端預測的耕地搶先播種，
	 * 鋤地那次回送的舊空氣會在種子確認前抵達，讓帳本把種子的待確認放置作廢(S7.4)。
	 */
	private CompletableFuture<OwnershipTracker.Confirmation> tillEcho;

	public FarmTask(Agent agent, ClientLevel level, Survey survey, Irrigation irrigation, Item seed, FenceRoute.Fences fences) {
		super(agent, "till_and_plant");
		this.level = level;
		this.min = survey.min();
		this.max = survey.max();
		this.water = List.copyOf(irrigation.water());
		this.field = Set.copyOf(survey.cells());
		this.targets = new ArrayList<>(survey.cells());
		this.targets.removeAll(irrigation.water());
		this.seed = seed;
		this.route = new FenceRoute(this, level, fences);
	}

	/** 要找的圍欄：每格田上面那格(腳的高度)。 */
	public static FenceRoute.Fences fences(ClientLevel level, Survey survey, BlockPos player) {
		return FenceRoute.find(level, survey.cells().stream().map(BlockPos::above).toList(), player);
	}

	/** 田被柵欄圍起來：不讓 Baritone 挖或放(挖穿柵欄底下或墊方塊翻過柵欄)，只從柵欄門進出；挖洞放水由任務自己來。 */
	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		if (route.fenced()) {
			s.allowBreak.value = false;
			s.allowPlace.value = false;
		}
	}

	@Override
	public String describe() {
		return "種田";
	}

	@Override
	public Progress hudProgress() {
		return new Progress(doneCount, targets.size());
	}

	@Override
	public String progress() {
		return "planted=" + doneCount + "/" + targets.size() + (water.isEmpty() ? "" : " water=" + waterPlaced + "/" + water.size());
	}

	@Override
	public boolean moves() {
		return true;
	}

	@Override
	protected void start(Minecraft mc) {
		route.start(mc);
		for (ItemEntity e : Sense.now(mc).in(ItemEntity.class, sweepArea(), _ -> true)) oldItems.add(e.getId());
	}

	private AABB sweepArea() {
		return new AABB(Vec3.atLowerCornerOf(min), Vec3.atLowerCornerOf(max).add(1, 1 + FarmWater.ABOVE, 1)).inflate(SWEEP_MARGIN);
	}

	private BlockPos cur() {
		return targets.get(idx);
	}

	private BlockPos well() {
		return water.get(widx);
	}

	private void skip(BlockPos p, String reason) {
		skipped.add(new PlantLayout.Cell(p.getX(), p.getY(), p.getZ(), reason));
	}

	@Override
	protected void tick(Minecraft mc) {
		if (mc.level != level) {
			fail(ErrorCode.INTERRUPTED, "dimension changed");
			return;
		}
		if (route.busy()) {
			if (route.tick(mc) == PenDoor.Status.BLOCKED) fail(ErrorCode.PATH_BLOCKED, route.failure() + "; " + summary(), route.hint());
			return;
		}
		switch (phase) {
			case WATER_NEXT -> {
				wellSoil = null;
				phase = ++widx < water.size() ? Phase.WATER_START : Phase.NEXT;
				waitTicks = 0;
			}
			case WATER_START -> startWater(mc);
			case WATER_WALK -> {
				trackApproach(mc, well());
				if (beside(mc, well())) {
					Bari.stopAll();
					phase = Phase.WATER_DIG;
				} else if (!Bari.busy() && waitTicks++ > WALK_GIVE_UP_TICKS) {
					if (Moves.canReach(mc.player, well())) phase = Phase.WATER_DIG; // 走不到旁邊，試著從這裡挖和倒
					else missWater(mc, UNREACHABLE);
				}
			}
			case WATER_DIG -> digWell(mc);
			case POUR -> pour(mc);
			case POUR_WAIT -> {
				if (!waterEcho.isDone()) return;
				BlockState state = waterEcho.join().state();
				if (state != null && isWaterSource(state)) {
					waterPlaced++;
					markProgress();
					phase = Phase.WATER_NEXT;
				} else {
					failPour(mc, WATER_FAILED);
				}
			}
			case RESTORE_WAIT -> {
				if (!waterEcho.isDone()) return;
				BlockState state = waterEcho.join().state();
				missWater(mc, state != null && !state.isAir() ? waterFailure : WATER_HOLE);
			}
			case REFILL_WALK -> walkRefill(mc);
			case REFILL_WAIT -> {
				if (Inv.count(mc.player, Items.WATER_BUCKET) > bucketsBefore) {
					refillFails = 0;
					markProgress();
					phase = Phase.WATER_START;
				} else if (++waitTicks > CONFIRM_TICKS) {
					refillFailed();
				}
			}
			case NEXT -> {
				idx++;
				if (idx >= targets.size()) {
					phase = Phase.SWEEP;
					return;
				}
				waitTicks = 0;
				if (Moves.canReach(mc.player, cur())) phase = Phase.CLEAR;
				else {
					resetApproach();
					route.go(mc, new GoalNear(cur(), 2), cur().above());
					phase = Phase.WALK;
				}
			}
			case WALK -> {
				trackApproach(mc, cur());
				if (Moves.canReach(mc.player, cur())) {
					Bari.stopAll();
					phase = Phase.CLEAR;
					waitTicks = 0;
				} else if (!Bari.busy() && waitTicks++ > WALK_GIVE_UP_TICKS) {
					skip(cur(), UNREACHABLE);
					phase = Phase.NEXT;
				}
			}
			case CLEAR -> {
				BlockPos up = cur().above();
				BlockState above = level.getBlockState(up);
				if (above.isAir()) {
					phase = Phase.ACT;
					return;
				}
				if (!clearable(agent, level, up, above)) {
					skip(cur(), BLOCKED);
					phase = Phase.NEXT;
					return;
				}
				switch (dig(mc, up)) {
					case DONE -> {
						cleared++;
						markProgress();
					}
					case BLOCKED -> {
						skip(cur(), BLOCKED);
						phase = Phase.NEXT;
					}
					case WORKING -> {
					}
				}
			}
			case ACT -> {
				BlockState st = level.getBlockState(cur());
				tillEcho = null;
				if (!st.is(Blocks.FARMLAND)) {
					if (!Inv.selectInHand(mc, s -> s.is(ItemTags.HOES))) {
						fail(ErrorCode.MISSING_TOOL, "hoe is gone");
						return;
					}
					if (Moves.useOnWithShieldBypass(mc, cur(), Direction.UP).consumesAction()) {
						tillEcho = agent.tracker.confirmBlockUpdate(mc.level, cur().above());
					}
				}
				phase = Phase.WAIT;
				waitTicks = 0;
			}
			case WAIT -> {
				waitTicks++;
				if (level.getBlockState(cur()).is(Blocks.FARMLAND)) {
					// 伺服器沒回時由 OwnershipTracker 在 CONFIRM_TICKS 後以 timeout 結束，不會卡住
					if (tillEcho != null && !tillEcho.isDone()) return;
					tillEcho = null;
					if (!Inv.selectInHand(mc, s -> s.getItem() == seed)) {
						fail(ErrorCode.MISSING_MATERIALS, "ran out of " + Inv.id(seed));
						return;
					}
					Moves.useOn(mc, cur(), Direction.UP);
					waitTicks = 0;
					phase = Phase.VERIFY_PLANT;
				} else if (waitTicks > TILL_TICKS) {
					skip(cur(), UNTILLABLE);
					phase = Phase.NEXT;
				}
			}
			case VERIFY_PLANT -> {
				if (level.getBlockState(cur().above()).is(CROP_OF.get(seed))) {
					doneCount++;
					planted.add(cur());
					markProgress();
					phase = Phase.NEXT;
				} else if (++waitTicks > PLANT_TICKS) {
					skip(cur(), NOT_PLANTED);
					phase = Phase.NEXT;
				}
			}
			case SWEEP -> sweep(mc);
			case DONE -> finish(mc);
		}
	}

	// ---- 灌溉 ----

	private void startWater(Minecraft mc) {
		BlockPos w = well();
		waitTicks = 0;
		if (level.getFluidState(w).is(FluidTags.WATER)) { // 已經有水了(被打斷後重來)
			phase = Phase.WATER_NEXT;
			return;
		}
		if (Inv.count(mc.player, Items.WATER_BUCKET) == 0) {
			if (refillFails < REFILL_TRIES && Inv.count(mc.player, Items.BUCKET) > 0 && canKeepRefilledBucket(mc.player)) {
				refill = refillSource(mc, min, max, triedSources);
				if (refill != null) {
					walkToRefill(mc);
					return;
				}
			}
			if (wellSoil != null && level.getBlockState(w).isAir()) failPour(mc, NO_WATER);
			else missWater(mc, null);
			return;
		}
		if (beside(mc, w)) {
			phase = Phase.WATER_DIG;
			return;
		}
		resetApproach();
		route.go(mc, new GoalNear(w, 2), w.above());
		phase = Phase.WATER_WALK;
	}

	/** 站在洞旁邊(含斜角，見 {@link #POUR_DISTANCE})，倒得進去。 */
	private static boolean beside(Minecraft mc, BlockPos w) {
		Vec3 me = mc.player.position(), c = Vec3.atBottomCenterOf(w);
		return Math.abs(me.x - c.x) <= POUR_DISTANCE && Math.abs(me.z - c.z) <= POUR_DISTANCE
			&& Moves.canReach(mc.player, w);
	}

	/**
	 * 先打掉洞上面與周圍田上的植物(站在草裡時視線會被草的外框擋住，倒不進洞)，再挖掉那格土。
	 * 周圍的田本來就要鋤，提早打掉不多費工。
	 */
	private void digWell(Minecraft mc) {
		BlockPos w = well(), up = w.above();
		if (!canIrrigate(w)) {
			failPour(mc, BLOCKED);
			return;
		}
		BlockState above = level.getBlockState(up);
		if (!above.isAir()) {
			if (!clearable(agent, level, up, above)) {
				missWater(mc, BLOCKED);
				return;
			}
			digPlant(mc, up, true);
			return;
		}
		for (Direction d : Direction.Plane.HORIZONTAL) {
			for (BlockPos n : List.of(w.relative(d), w.relative(d).relative(d.getClockWise()))) {
				BlockPos nu = n.above();
				BlockState st = level.getBlockState(nu);
				if (!field.contains(n) || st.isAir() || stuckPlants.contains(nu) || !Moves.canReach(mc.player, nu)) continue;
				if (!clearable(agent, level, nu, st)) continue;
				digPlant(mc, nu, false);
				return;
			}
		}
		BlockState st = level.getBlockState(w);
		if (st.isAir()) {
			phase = Phase.POUR;
			return;
		}
		if (!st.is(Blocks.FARMLAND) && !st.is(BlockTags.TURNS_INTO_FARMLAND)) {
			missWater(mc, BLOCKED);
			return;
		}
		switch (dig(mc, w)) {
			case DONE -> {
				wellSoil = st.getBlock();
				markProgress();
				phase = Phase.POUR;
			}
			case BLOCKED -> missWater(mc, BLOCKED);
			case WORKING -> {
			}
		}
	}

	private void digPlant(Minecraft mc, BlockPos p, boolean overWell) {
		switch (dig(mc, p)) {
			case DONE -> {
				cleared++;
				markProgress();
			}
			case BLOCKED -> {
				if (overWell) missWater(mc, BLOCKED);
				else stuckPlants.add(p);
			}
			case WORKING -> {
			}
		}
	}

	private boolean canIrrigate(BlockPos pos) {
		return holdsWater(agent, level, pos) && !level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, pos);
	}

	private void pour(Minecraft mc) {
		BlockPos w = well();
		if (!level.getBlockState(w).isAir() || !canIrrigate(w)) {
			failPour(mc, BLOCKED);
			return;
		}
		if (!Inv.selectInHand(mc, s -> s.is(Items.WATER_BUCKET)) || aimInto(mc, w) == null) {
			failPour(mc, WATER_FAILED);
			return;
		}
		long mark = agent.guard.blockMark();
		InteractionResult r = mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
		boolean blocked = agent.guard.blockedAfter(mark) != null;
		if (blocked || !r.consumesAction()) {
			failPour(mc, blocked ? BLOCKED : WATER_FAILED);
			return;
		}
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		// BucketItem.emptyContents 會先預測水源，等伺服器更新或預測結算才計數。
		waterEcho = agent.tracker.confirmBlockUpdate(level, w);
		phase = Phase.POUR_WAIT;
	}

	/** 用可取得的原土或泥土補回這次挖的空洞，再依確認結果選擇改種或回報空洞。 */
	private void failPour(Minecraft mc, String reason) {
		BlockPos w = well();
		if (wellSoil == null || !level.getBlockState(w).isAir()) {
			missWater(mc, reason);
			return;
		}
		if (!Moves.canReach(mc.player, w.below()) || level.getBlockState(w.below()).canBeReplaced()
			|| !Inv.selectInHand(mc, s -> s.getItem() instanceof BlockItem item && item.getBlock() == wellSoil)
				&& !Inv.selectInHand(mc, s -> s.is(Items.DIRT))) {
			missWater(mc, WATER_HOLE);
			return;
		}
		if (!Moves.useOn(mc, w.below(), Direction.UP).consumesAction()) {
			missWater(mc, WATER_HOLE);
			return;
		}
		waterFailure = reason;
		waterEcho = agent.tracker.confirmBlockUpdate(level, w);
		phase = Phase.RESTORE_WAIT;
	}

	/**
	 * 找一個倒下去水會進洞裡的視角：洞底或洞壁上緣(原版 BucketItem 把水倒在視線命中面的旁邊那格)。
	 * 洞底被自己站的那格擋住時，看對面洞壁通常還看得到。
	 */
	private static BlockHitResult aimInto(Minecraft mc, BlockPos hole) {
		BucketItem bucket = (BucketItem) Items.WATER_BUCKET;
		List<Vec3> points = new ArrayList<>();
		points.add(Moves.hit(hole.below(), Direction.UP).getLocation());
		for (Direction d : Direction.Plane.HORIZONTAL) {
			points.add(Moves.hit(hole.relative(d), d.getOpposite()).getLocation().add(0, WALL_AIM_RAISE, 0));
		}
		for (Vec3 at : points) {
			Moves.lookAt(mc.player, at);
			BlockHitResult hit = BucketUse.hit(mc.level, mc.player, bucket);
			if (hit.getType() == HitResult.Type.BLOCK && BucketUse.fluidTarget(mc.level, mc.player, bucket, hit).equals(hole)) return hit;
		}
		return null;
	}

	/**
	 * 這格放不了水：還沒挖的話種子夠就改成照常鋤地(鋤不了由鋤地那一輪回報)，否則記下原因；它保濕的田就缺水。
	 * {@code reason} 為 null 表示沒水可倒，後面的水格一起放棄。
	 */
	private void missWater(Minecraft mc, String reason) {
		Bari.stopAll();
		int last = reason == null ? water.size() : widx + 1;
		for (int i = widx; i < last; i++) {
			BlockPos w = water.get(i);
			waterMissed++;
			BlockState st = level.getBlockState(w);
			boolean soil = st.is(Blocks.FARMLAND) || st.is(BlockTags.TURNS_INTO_FARMLAND);
			if (soil && Inv.count(mc.player, seed) > targets.size()) targets.add(w);
			else skip(w, reason == null ? NO_WATER : reason);
		}
		widx = last - 1;
		phase = Phase.WATER_NEXT;
	}

	/** ItemUtils.createFilledResult：單個空桶會在原槽換成水桶，空桶成疊時水桶需要另一格。 */
	private static boolean canKeepRefilledBucket(Player player) {
		return Inv.freeSlots(player) > 0 || Inv.find(player, FarmTask::singleBucket) >= 0;
	}

	private static boolean singleBucket(net.minecraft.world.item.ItemStack stack) {
		return stack.is(Items.BUCKET) && stack.getCount() == 1;
	}

	private void walkToRefill(Minecraft mc) {
		resetApproach();
		route.go(mc, new GoalNear(refill, 2), refill);
		phase = Phase.REFILL_WALK;
		waitTicks = 0;
	}

	private void walkRefill(Minecraft mc) {
		trackApproach(mc, refill);
		if (!isWaterSource(level.getBlockState(refill))) {
			refillFailed();
			return;
		}
		// 走到岸邊停下才瞄：邊走邊轉頭會打亂 Baritone 的走向
		if (Bari.busy()) return;
		if (!canKeepRefilledBucket(mc.player)) {
			refillFailed();
			return;
		}
		if (Moves.canReach(mc.player, refill) && (Inv.selectInHand(mc, FarmTask::singleBucket)
			|| Inv.selectInHand(mc, s -> s.is(Items.BUCKET)))) {
			BlockHitResult hit = aimAtSource(mc, refill);
			if (hit != null) {
				Set<BlockPos> supply = supplyingSources(level, min, max);
				if (supply == null || supply.contains(refill)) {
					refillFailed();
					return;
				}
				bucketsBefore = Inv.count(mc.player, Items.WATER_BUCKET);
				long mark = agent.guard.blockMark();
				InteractionResult r = mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
				if (agent.guard.blockedAfter(mark) != null || !r.consumesAction()) {
					refillFailed();
					return;
				}
				mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
				waitTicks = 0;
				phase = Phase.REFILL_WAIT;
				return;
			}
		}
		if (waitTicks++ > WALK_GIVE_UP_TICKS) refillFailed();
	}

	/**
	 * 空桶的射線只停在水源上。先瞄水面(嵌在地裡的池塘水面比岸低，瞄中央時視線會先擦到岸邊)，
	 * 再瞄水源中央(水面高出岸時瞄水面會擦過上緣)。
	 */
	private static BlockHitResult aimAtSource(Minecraft mc, BlockPos source) {
		BucketItem bucket = (BucketItem) Items.BUCKET;
		for (Vec3 at : List.of(Vec3.atBottomCenterOf(source).add(0, SOURCE_SURFACE_AIM, 0), Vec3.atCenterOf(source))) {
			Moves.lookAt(mc.player, at);
			BlockHitResult hit = BucketUse.hit(mc.level, mc.player, bucket);
			if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(source)) return hit;
		}
		return null;
	}

	private void refillFailed() {
		Bari.stopAll();
		triedSources.add(refill);
		refillFails++;
		refill = null;
		phase = Phase.WATER_START;
	}

	// ---- 挖 ----

	/**
	 * 挖一格；挖掉的那一刻就回 DONE(植物一碰就碎，開挖當下客戶端就預測成空氣，下一 tick 才看會漏算)。
	 * 規矩擋下或挖太久回 BLOCKED。
	 */
	private Dig dig(Minecraft mc, BlockPos p) {
		BlockState st = level.getBlockState(p);
		if (st.isAir()) {
			digging = null;
			return Dig.DONE;
		}
		Direction face = Moves.faceToward(mc.player, p);
		Moves.lookAt(mc.player, Moves.hit(p, face).getLocation());
		if (!p.equals(digging)) {
			BreakTask.equipBestTool(mc, st);
			if (!mc.gameMode.startDestroyBlock(p, face)) return Dig.BLOCKED;
			mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
			digging = p;
			digTicks = 0;
		} else if (++digTicks > HarvestTask.BREAK_GIVE_UP_TICKS || !mc.gameMode.continueDestroyBlock(p, face)) {
			mc.gameMode.stopDestroyBlock();
			digging = null;
			return Dig.BLOCKED;
		}
		if (!level.getBlockState(p).isAir()) return Dig.WORKING;
		digging = null;
		return Dig.DONE;
	}

	// ---- 收尾 ----

	/** 撿回這次打掉植物、挖洞掉在田邊的東西(開工前就在的不撿)。 */
	private void sweep(Minecraft mc) {
		if (sweepTarget != null && !sweepTarget.isAlive()) {
			markProgress();
			sweepTarget = null;
		}
		if (++sweepTicks > SWEEP_TICKS) {
			phase = Phase.DONE;
			return;
		}
		if (sweepTarget != null) {
			if (++itemTicks > SWEEP_ITEM_TICKS) {
				leftItems.add(sweepTarget.getId());
				sweepTarget = null;
			}
			return;
		}
		// 先撿柵欄同一側的，撿完再穿門去另一側，不在門口來回
		ItemEntity next = null;
		boolean nextSameSide = false;
		for (ItemEntity e : Sense.now(mc).in(ItemEntity.class, sweepArea(), _ -> true)) {
			if (oldItems.contains(e.getId()) || leftItems.contains(e.getId())) continue;
			boolean same = route.sameSide(mc, e.blockPosition());
			if (next == null || same && !nextSameSide
				|| same == nextSameSide && e.distanceToSqr(mc.player) < next.distanceToSqr(mc.player)) {
				next = e;
				nextSameSide = same;
			}
		}
		if (next == null) {
			phase = Phase.DONE;
			return;
		}
		sweepTarget = next;
		itemTicks = 0;
		resetApproach();
		route.go(mc, new GoalNear(next.blockPosition(), 1), next.blockPosition());
	}

	/** 收工：開工時在圍欄外就先走出來關門。 */
	private void finish(Minecraft mc) {
		switch (route.leave(mc)) {
			case RUNNING -> {
			}
			case DONE -> {
				Bari.stopAll();
				done(summary());
			}
			case BLOCKED -> fail(ErrorCode.PATH_BLOCKED, route.failure() + "; " + summary(), route.hint());
		}
	}

	private String summary() {
		List<XZ> cells = planted.stream().map(FarmTask::xz).toList();
		int dry = cells.size() - FarmWater.wet(cells, waterColumns(level, min, max)).size();
		Kv kv = Kv.of().putIf(cleared > 0, "cleared", cleared).putIf(waterPlaced > 0, "water_placed", waterPlaced)
			.putIf(waterMissed > 0, "water_missed", waterMissed).putIf(dry > 0, "dry", dry)
			.putIf(!skipped.isEmpty(), "skipped", skipped.size());
		PlantLayout.reasons(skipped).forEach(kv::put);
		return kv.add(route.report()).toString();
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
		route.stop(mc);
		digging = null;
		if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
	}

	/** 反射接手時停下了挖掘和走路，人也可能被帶走：這一格從頭來(H7)。 */
	@Override
	protected void onResume(Minecraft mc) {
		waitTicks = 0;
		digging = null;
		if (route.busy()) {
			// 穿過門後會接著走原本要去的地方
			route.resume();
			return;
		}
		switch (phase) {
			case WATER_WALK, WATER_DIG, POUR -> phase = Phase.WATER_START;
			case REFILL_WALK -> walkToRefill(mc);
			case WALK, CLEAR, ACT, WAIT -> {
				if (Moves.canReach(mc.player, cur())) phase = Phase.CLEAR;
				else {
					route.go(mc, new GoalNear(cur(), 2), cur().above());
					phase = Phase.WALK;
				}
			}
			case SWEEP -> sweepTarget = null;
			default -> {
			}
		}
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		route.shiftTimers(pausedTicks);
	}
}
