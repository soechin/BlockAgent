package blockagent.game.tasks.gather;


import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.FarmWater;
import blockagent.core.world.FarmWater.XZ;
import blockagent.core.world.PlantLayout;
import blockagent.game.Inv;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Confirm;
import blockagent.game.act.Moves;
import blockagent.game.act.PlaceBlock;
import blockagent.game.act.UseBlock;
import blockagent.game.act.UseItem;
import blockagent.game.act.UseItemAt;
import blockagent.game.nav.Goals;
import blockagent.game.scan.BlockScan;
import blockagent.game.scan.Crops;
import blockagent.game.scan.Reach;
import blockagent.game.scan.Sense;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.tasks.Task;
import blockagent.game.tasks.FenceRoute;
import blockagent.game.world.BucketUse;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * till_and_plant：整地、灌溉，再鋤地播種耕地作物(收成見 {@link HarvestTask})。
 * 先在缺水的地方挖一格倒水源，再逐格打掉擋住鋤頭的天然植物、鋤地、播種，最後撿回這段時間掉在田邊的東西。
 * 回報的座標都是地面那一格。田被柵欄圍起來時從柵欄門進出、隨手關門({@link FenceRoute})。
 * <p>
 * 只算自己種下而且伺服器確認的作物：鋤地被伺服器拒絕(重鋤一次仍是泥土，見 {@link #retillOnce})的格子回報 {@code untillable}，格子上已經有別人種的作物回報 {@code others}。
 * 連續 {@link #UNTILLABLE_IN_ROW} 格鋤不了、中間沒有一格鋤成或種下(本來就是耕地的格子種下也算)，就當成這裡不准鋤地，整個結案。乾掉退回泥土的耕地照常補鋤再播({@link #seedFarmland})。
 * <p>
 * 收拾只在流程走完時做(撿掉落物、出柵欄)。被取消或逾時就停在當下：不撿掉落物、不出柵欄、不補挖好的洞，留下的東西由 AI 看回報與周遭處理；
 * 開著的洞列在進度的 {@code water_hole}(結案回報都帶進度)，人在不在柵欄裡看回報的 {@code pos}。
 * 倒水被伺服器拒絕時，身上有原本的土或泥土就把洞填回去照常鋤地播種；沒有就留著洞回報 {@code water_hole}
 * (挖出來的土掉在洞底，站在洞旁撿不到)。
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

	/**
	 * 走到水邊停下後最多再試 2 秒找裝得到水的視角(人還在滑、水面被岸邊擋住)，找不到就換下一個水源。
	 * 量測(3 個種田情境共 5 次裝水，10 倍速)：都在第 1 個 tick 就瞄到；水面被岸邊擋住的情況沒有量到。
	 */
	private static final int AIM_SOURCE_TICKS = 40;
	/** 找水源的半徑(16 格，約一個區塊)。設計取捨：不為了裝一桶水走太遠；代價是水源在更遠處時剩下的田缺水，要 AI 自己先把水帶來。 */
	public static final int REFILL_RADIUS = 16;
	/** 連續幾個水源裝不到水(視線被擋或走不到)就不再找。設計取捨：3 個都不行多半是整片水域都搆不到，不逐一試完；代價是第 4 個才行的地形會回報缺水。 */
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
	/**
	 * 收尾撿掉落物的範圍：田外再 2 格。掉落物生成時水平初速每 tick 最多 0.1 格(javap 26.3 {@code ItemEntity} 建構式)，
	 * 落地前飄不到 1 格；取 2 格是設計取捨，再遠的不撿。
	 */
	private static final int SWEEP_MARGIN = 2;
	/** 撿一個掉落物最多 3 秒，撿不到就留著(同 harvest 站旁邊撿的時限)。 */
	private static final int SWEEP_ITEM_TICKS = HarvestTask.SIDE_PICKUP_MAX_TICKS;
	/**
	 * 連續幾格鋤不了(中間沒有一格鋤成或種下)就整個結案。伺服器拒絕鋤地多半是整片都不准動(出生點保護、領地外掛)，不必每一格都走過去試。
	 * 設計取捨，沒有量過：3 格大致排除單格的偶然(那格被別人動過、一下封包遺失)；代價是田裡剛好連著 3 格不准鋤、後面的卻可以時會提早結案，
	 * 要 AI 換範圍重下。伺服器完全不回應時每格要等滿確認期限({@code OwnershipLedger.CONFIRM_TICKS})，3 格約 15 秒。
	 */
	public static final int UNTILLABLE_IN_ROW = 3;
	/** 收尾撿東西合計最多 20 秒。量測(4 個種田情境共 20 次收尾，10 倍速)：最久 155 tick，沒有一次到期；期限約是最久的 2.5 倍。 */
	private static final int SWEEP_TICKS = 400;

	/** 開工前的整地檢查：能種的格子(含要放水的)、其中上面有植物要先打掉的、略過的格子與原因。 */
	public record Survey(BlockPos min, BlockPos max, List<BlockPos> cells, List<BlockPos> clear, List<PlantLayout.Cell> skipped) {}

	/** 灌溉規劃：要挖洞倒水的格子、放完仍缺水的格數與原因、身上的水桶不夠時要去裝水的水源。 */
	public record Irrigation(List<BlockPos> water, int dry, String dryWhy, BlockPos refill) {}

	/** 擋住鋤頭、可以先打掉的天然植物(草、蕨、花、枯灌木、一層雪…)；作物與甜莓叢不動。 */
	static boolean clearable(Kit a, Level level, BlockPos p, BlockState st) {
		return a.guard.clearablePlant(level, p, st) && Crops.plant(st) == null;
	}

	/**
	 * 逐格檢查田那一層。鋤頭要地面在 {@code #turns_into_farmland} 而且上面是空氣
	 * (javap 26.3 {@code BlockTransformers}：{@code TURNS_INTO_FARMLAND} 加上 {@code UP} 是 {@code #air} 才變 {@code FARMLAND})，
	 * 所以上面有可打掉的植物也算能種；自己的耕地重種；不是天然也不是自己的土不動。
	 */
	public static Survey survey(Kit a, Level level, BlockPos c1, BlockPos c2) {
		int y = Math.min(c1.getY(), c2.getY());
		BlockPos min = new BlockPos(Math.min(c1.getX(), c2.getX()), y, Math.min(c1.getZ(), c2.getZ()));
		BlockPos max = new BlockPos(Math.max(c1.getX(), c2.getX()), y, Math.max(c1.getZ(), c2.getZ()));
		List<BlockPos> cells = new ArrayList<>(), clear = new ArrayList<>();
		List<PlantLayout.Cell> skipped = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(min, max)) {
			var plot = Crops.plot(level, p);
			BlockState st = plot.ground();
			BlockPos up = p.above();
			BlockState above = plot.above();
			boolean farmland = Crops.farmland(st), owned = a.guard.isOwned(level, p);
			String why = null;
			if (!Crops.tillable(st)) why = NOT_SOIL;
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
	public static Irrigation irrigation(Kit a, Minecraft mc, Survey s) {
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
	static boolean holdsWater(Kit a, Level level, BlockPos p) {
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
		var found = BlockScan.scan(mc, List.of(Blocks.WATER), REFILL_RADIUS, 1,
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

	private final ClientLevel level;
	private final BlockPos min, max;
	private final List<BlockPos> water;
	private final Set<BlockPos> field;
	private final List<BlockPos> targets; // 要鋤的地面
	private final Item seed;
	private final Block crop;
	private final FenceRoute route;
	/** 輪到第幾個水格、第幾格田。 */
	private int widx;
	private int idx;
	private int doneCount;
	private int cleared;
	/** 從上一次鋤成或種下一格以來，連續幾格鋤不了。 */
	private int untillableInRow;
	private int waterPlaced;
	private int waterMissed;
	// 這個水格做到哪了；被反射打斷後回來，從這裡接著做
	/** 這個水格的洞是自己挖的：原本的土。放棄時拿它(或泥土)填回去。 */
	private Block wellSoil;
	/** 這個水格倒水的那一下；送出後被打斷，回來時憑它的回報({@link UseItemAt#report})判斷倒成了沒有。 */
	private UseItemAt pouring;
	/** 這個水格放不成的原因；有值就進收拾。 */
	private String wellFailure;
	private final List<BlockPos> planted = new ArrayList<>();
	private final List<PlantLayout.Cell> skipped = new ArrayList<>();
	/** 倒水前打不掉的植物：不再試，留給鋤地那一輪回報。 */
	private final Set<BlockPos> stuckPlants = new HashSet<>();
	private final Set<BlockPos> triedSources = new HashSet<>();
	/** 連續幾個水源裝不到水。 */
	private int refillFails;
	private int bucketsBefore;
	/** 開工時田邊就有的掉落物(不是這次掉的，不撿)。 */
	private final Set<Integer> oldItems = new HashSet<>();
	private final Set<Integer> leftItems = new HashSet<>();

	public FarmTask(Kit kit, ClientLevel level, Survey survey, Irrigation irrigation, Item seed, FenceRoute.Fences fences) {
		super(kit, "till_and_plant");
		this.level = level;
		this.min = survey.min();
		this.max = survey.max();
		this.water = List.copyOf(irrigation.water());
		this.field = Set.copyOf(survey.cells());
		this.targets = new ArrayList<>(survey.cells());
		this.targets.removeAll(irrigation.water());
		this.seed = seed;
		this.crop = Crops.block(Crops.ofPlantItem(seed));
		this.route = new FenceRoute(this, level, fences);
	}

	/** 要找的圍欄：每格田上面那格(腳的高度)。 */
	public static FenceRoute.Fences fences(ClientLevel level, Survey survey, BlockPos player) {
		return FenceRoute.find(level, survey.cells().stream().map(BlockPos::above).toList(), player);
	}

	/**
	 * 田被柵欄圍起來：不讓 Baritone 挖或放(挖穿柵欄底下或墊方塊翻過柵欄)，只從柵欄門進出；挖洞放水由任務自己來。
	 * 由 {@link blockagent.game.tasks.PenDoor} 穿門關門時導航不自己關門。
	 */
	private PathRules pathRules() {
		PathRules rules = route.fenced() ? PathRules.FREE.walkOnly() : PathRules.FREE;
		return rules.closesDoors(!route.crossing());
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().path(this::pathRules);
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
		String holes = PlantLayout.reasons(openHoles()).get(WATER_HOLE);
		return "planted=" + doneCount + "/" + targets.size() + (water.isEmpty() ? "" : " water=" + waterPlaced + "/" + water.size())
			+ (holes == null ? "" : " " + WATER_HOLE + "=" + holes);
	}

	/**
	 * 現在開著、沒有水的洞：放棄時填不回去的，加上正在做的水格已經挖好、還沒等到水的那一個(倒水還沒確認也算，被拒絕時洞就開著)。
	 * 放在進度裡，被取消、逾時或半路失敗的回報也看得到。
	 */
	private List<PlantLayout.Cell> openHoles() {
		List<PlantLayout.Cell> holes = new ArrayList<>(skipped.stream().filter(c -> WATER_HOLE.equals(c.reason())).toList());
		if (wellSoil != null && widx < water.size()) {
			BlockPos w = water.get(widx);
			holes.add(new PlantLayout.Cell(w.getX(), w.getY(), w.getZ(), WATER_HOLE));
		}
		return holes;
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

	private void skip(BlockPos p, String reason) {
		skipped.add(new PlantLayout.Cell(p.getX(), p.getY(), p.getZ(), reason));
	}

	/** 這一格(田或水格)做不了：{@code reason} 是回報給 AI 的略過原因。 */
	private static Outcome cannot(String reason) {
		return Outcome.changed(ErrorCode.INVALID_ARGUMENT, reason);
	}

	@Override
	protected Step flow(Minecraft mc) {
		Step sweep = Steps.within(SWEEP_TICKS, Steps.loop(this::nextDrop), _ -> Outcome.OK);
		Step all = Steps.mapFailure(Steps.seq(Steps.loop(this::nextWell), Steps.loop(this::nextCell), sweep, route.exit()),
			o -> o.code() != ErrorCode.PATH_BLOCKED ? o : new Outcome(o.kind(), o.code(), o.reason() + "; " + summary(), o.hint()));
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"), all);
	}

	@Override
	protected String result(Minecraft mc) {
		return summary();
	}

	// ---- 灌溉 ----

	/**
	 * 一個水格：手上要有一桶水(沒有就去裝)→ 走到洞旁邊 → 打掉擋視線的植物、挖洞 → 倒水。
	 * 放不成就把自己挖的洞填回去，這格改成照常鋤地或記下原因；柵欄門過不去才整個失敗。
	 */
	private Step nextWell() {
		if (widx >= water.size()) return null;
		BlockPos w = water.get(widx);
		if (pouring != null && pouring.report() != null) return pourSettled(w, pouring.report());
		if (level.getFluidState(w).is(FluidTags.WATER)) return Steps.run(_ -> wellDone()); // 本來就有水，不是這次倒的
		pouring = null;
		wellFailure = null;
		Step fill = Steps.seq(
			Steps.loop(() -> bucketOrRefill(Minecraft.getInstance())),
			route.walk(Goals.near(w, 2), w.above(), m -> beside(m, w),
				// 走不到旁邊，搆得到就試著從這裡挖和倒
				m -> Reach.canReach(m.player, w) ? Outcome.OK : cannot(UNREACHABLE)),
			Steps.loop(() -> prepareWell(Minecraft.getInstance(), w)),
			Steps.defer(() -> pour(w)),
			Steps.run(_ -> wellFilled()));
		Step tried = Steps.mapFailure(fill, o -> {
			if (o.kind() != Outcome.Kind.CHANGED) return o;
			wellFailure = o.reason();
			return Outcome.OK;
		});
		return Steps.seq(tried, Steps.defer(() -> wellFailure == null ? null : giveUpWell(w, wellFailure)), Steps.run(_ -> wellDone()));
	}

	/**
	 * 倒水那一下送出後被打斷(反射接管)，回來時接著等伺服器對那一格的回報：客戶端看到的水可能只是預測，被拒絕時晚一點才消失。
	 * 回報是水源才算放好；不是，或一直沒回報，就照倒水失敗處理(補洞或回報空洞)。
	 */
	private Step pourSettled(BlockPos w, CompletableFuture<OwnershipTracker.Confirmation> report) {
		return Steps.seq(_ -> {
			if (!report.isDone()) return Outcome.PENDING;
			BlockState state = report.join().state();
			if (state != null && isWaterSource(state)) wellFilled();
			else wellFailure = WATER_FAILED;
			return Outcome.OK;
		}, Steps.defer(() -> wellFailure == null ? null : giveUpWell(w, wellFailure)), Steps.run(_ -> wellDone()));
	}

	private void wellFilled() {
		wellSoil = null;
		waterPlaced++;
		markProgress();
	}

	private void wellDone() {
		widx++;
		wellSoil = null;
		pouring = null;
		wellFailure = null;
	}

	/** 手上有水桶就往下做；沒有就拿空桶到附近的水源裝一桶，沒得裝就放棄這個水格。 */
	private Step bucketOrRefill(Minecraft mc) {
		if (Inv.count(mc.player, Items.WATER_BUCKET) > 0) return null;
		if (refillFails < REFILL_TRIES && Inv.count(mc.player, Items.BUCKET) > 0 && canKeepRefilledBucket(mc.player)) {
			BlockPos source = refillSource(mc, min, max, triedSources);
			if (source != null) return refillAt(source);
		}
		return Steps.result(cannot(NO_WATER));
	}

	/** 到 {@code source} 裝一桶水。裝不到(走不到、瞄不到、被規矩擋下、它其實在供應田地)就記下這個水源不再試。 */
	private Step refillAt(BlockPos source) {
		var goal = Goals.near(source, 2);
		Step scoop = Steps.seq(
			// 走到岸邊停下才瞄：邊走邊轉頭會打亂導航的走向
			m -> canRefillAt(m, source) ? Outcome.OK : cannot(WATER_FAILED),
			Wait.until(m -> aimBucketAt(m, source)).atMost(AIM_SOURCE_TICKS).orFail(_ -> cannot(WATER_FAILED)),
			Steps.perform(new UseItem(kit.hands, FarmTask::emptyBucket, Confirm.BUCKET_FILLED,
				m -> Inv.count(m.player, Items.WATER_BUCKET) > bucketsBefore).guardedBy(kit.guard)),
			Steps.run(_ -> {
				refillFails = 0;
				markProgress();
			}));
		return Steps.seq(
			route.walk(goal, source, m -> Goals.reached(goal, m.player.blockPosition()), _ -> Outcome.OK),
			Steps.mapFailure(scoop, _ -> {
				triedSources.add(source);
				refillFails++;
				return Outcome.OK;
			}));
	}

	/** 這個水源還能裝：還是水源、裝滿的桶有地方放、不是正在供應田地的水。 */
	private boolean canRefillAt(Minecraft mc, BlockPos source) {
		if (!isWaterSource(level.getBlockState(source)) || !canKeepRefilledBucket(mc.player)) return false;
		Set<BlockPos> supply = supplyingSources(level, min, max);
		return supply != null && !supply.contains(source);
	}

	/** 拿好空桶(優先單個的，裝滿後留在原格)並瞄準水源；搆不到或瞄不到回 false。 */
	private boolean aimBucketAt(Minecraft mc, BlockPos source) {
		if (!Reach.canReach(mc.player, source)) return false;
		if (!kit.hands.hold(mc, FarmTask::singleBucket) && !kit.hands.hold(mc, FarmTask::emptyBucket)) return false;
		if (aimAtSource(mc, source) == null) return false;
		bucketsBefore = Inv.count(mc.player, Items.WATER_BUCKET);
		return true;
	}

	/** 站在洞旁邊(含斜角，見 {@link #POUR_DISTANCE})，倒得進去。 */
	private static boolean beside(Minecraft mc, BlockPos w) {
		Vec3 me = mc.player.position(), c = Vec3.atBottomCenterOf(w);
		return Math.abs(me.x - c.x) <= POUR_DISTANCE && Math.abs(me.z - c.z) <= POUR_DISTANCE
			&& Reach.canReach(mc.player, w);
	}

	/**
	 * 倒水前的每一輪：先打掉洞上面與周圍田上的植物(站在草裡時視線會被草的外框擋住，倒不進洞)，再挖掉那格土；洞空了就結束。
	 * 周圍的田本來就要鋤，提早打掉不多費工。
	 */
	private Step prepareWell(Minecraft mc, BlockPos w) {
		if (!canIrrigate(w)) return Steps.result(cannot(BLOCKED));
		BlockPos up = w.above();
		BlockState above = level.getBlockState(up);
		if (!above.isAir()) {
			if (!clearable(kit, level, up, above)) return Steps.result(cannot(BLOCKED));
			return Steps.mapFailure(clearPlant(up), _ -> cannot(BLOCKED));
		}
		for (Direction d : Direction.Plane.HORIZONTAL) {
			for (BlockPos n : List.of(w.relative(d), w.relative(d).relative(d.getClockWise()))) {
				BlockPos nu = n.above();
				BlockState st = level.getBlockState(nu);
				if (!field.contains(n) || st.isAir() || stuckPlants.contains(nu) || !Reach.canReach(mc.player, nu)) continue;
				if (!clearable(kit, level, nu, st)) continue;
				return Steps.mapFailure(clearPlant(nu), _ -> {
					stuckPlants.add(nu);
					return Outcome.OK;
				});
			}
		}
		BlockState st = level.getBlockState(w);
		if (st.isAir()) return null;
		if (!Crops.tillable(st)) return Steps.result(cannot(BLOCKED));
		return Steps.seq(Steps.mapFailure(dig(w), _ -> cannot(BLOCKED)), Steps.run(_ -> {
			wellSoil = st.getBlock();
			markProgress();
		}));
	}

	private boolean canIrrigate(BlockPos pos) {
		return holdsWater(kit, level, pos) && !level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, pos);
	}

	/** 把水倒進挖好的洞，等伺服器回報那一格是水源(客戶端會先預測出水，不能憑它計數)。 */
	private Step pour(BlockPos w) {
		if (!level.getBlockState(w).isAir() || !canIrrigate(w)) return Steps.result(cannot(BLOCKED));
		UseItemAt bucket = new UseItemAt(kit.guard, kit.tracker, kit.hands, s -> s.is(Items.WATER_BUCKET), w, FarmTask::isWaterSource)
			.aiming(m -> aimInto(m, w) != null);
		return Steps.seq(Steps.run(_ -> pouring = bucket),
			Steps.mapFailure(Steps.perform(bucket), o -> cannot(o.kind() == Outcome.Kind.REFUSED ? BLOCKED : WATER_FAILED)));
	}

	/** 這個水格放不成：自己挖的洞還空著就用原土或泥土填回去(填不回去回報空洞)，再照 {@link #missWater} 處理。 */
	private Step giveUpWell(BlockPos w, String reason) {
		Minecraft mc = Minecraft.getInstance();
		if (wellSoil == null || !level.getBlockState(w).isAir()) {
			// 沒水可倒又沒有洞要補：後面的水格也一起放棄
			return Steps.run(m -> missWater(m, NO_WATER.equals(reason) ? null : reason));
		}
		Block soil = wellSoil;
		if (!Reach.canReach(mc.player, w.below()) || level.getBlockState(w.below()).canBeReplaced()) return Steps.run(m -> missWater(m, WATER_HOLE));
		// 優先拿原本那種土(先換到手上，放的時候就會用它)，沒有才用泥土
		Item same = soil.asItem();
		kit.hands.hold(mc, s -> !s.isEmpty() && s.getItem() == same);
		PlaceBlock refill = new PlaceBlock(kit.guard, kit.tracker, kit.hands, w, s -> !s.isEmpty() && s.getItem() == same || s.is(Items.DIRT));
		return Steps.mapFailure(Steps.seq(Steps.perform(refill), Steps.run(m -> missWater(m, reason))), _ -> {
			missWater(Minecraft.getInstance(), WATER_HOLE);
			return Outcome.OK;
		});
	}

	/**
	 * 找一個倒下去水會進洞裡的視角：洞底或洞壁上緣(原版 BucketItem 把水倒在視線命中面的旁邊那格)。
	 * 洞底被自己站的那格擋住時，看對面洞壁通常還看得到。
	 */
	private static BlockHitResult aimInto(Minecraft mc, BlockPos hole) {
		BucketItem bucket = (BucketItem) Items.WATER_BUCKET;
		List<Vec3> points = new ArrayList<>();
		points.add(Reach.hit(hole.below(), Direction.UP).getLocation());
		for (Direction d : Direction.Plane.HORIZONTAL) {
			points.add(Reach.hit(hole.relative(d), d.getOpposite()).getLocation().add(0, WALL_AIM_RAISE, 0));
		}
		for (Vec3 at : points) {
			Moves.lookAt(mc.player, at);
			BlockHitResult hit = BucketUse.hit(mc.level, mc.player, bucket);
			if (hit.getType() == HitResult.Type.BLOCK && BucketUse.fluidTarget(mc.level, mc.player, bucket, hit).equals(hole)) return hit;
		}
		return null;
	}

	/**
	 * 這格放不了水：還是土而且種子夠就改成照常鋤地(鋤不了由鋤地那一輪回報)，否則記下原因；它保濕的田就缺水。
	 * {@code reason} 為 null 表示沒水可倒，後面的水格一起放棄。
	 */
	private void missWater(Minecraft mc, String reason) {
		wellSoil = null; // 洞填回去了，或已記成略過的 water_hole
		int last = reason == null ? water.size() : widx + 1;
		for (int i = widx; i < last; i++) {
			BlockPos w = water.get(i);
			waterMissed++;
			boolean soil = Crops.tillable(level.getBlockState(w));
			if (soil && Inv.count(mc.player, seed) > targets.size()) targets.add(w);
			else skip(w, reason == null ? NO_WATER : reason);
		}
		widx = last - 1;
	}

	/** ItemUtils.createFilledResult：單個空桶會在原槽換成水桶，空桶成疊時水桶需要另一格。 */
	private static boolean canKeepRefilledBucket(Player player) {
		return Inv.freeSlots(player) > 0 || Inv.find(player, FarmTask::singleBucket) >= 0;
	}

	private static boolean emptyBucket(net.minecraft.world.item.ItemStack stack) {
		return stack.is(Items.BUCKET);
	}

	private static boolean singleBucket(net.minecraft.world.item.ItemStack stack) {
		return emptyBucket(stack) && stack.getCount() == 1;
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

	// ---- 鋤地播種 ----

	/** 一格田：走到搆得到 → 打掉上面的植物 → 鋤地 → 播種。做不了的略過並記下原因；鋤頭或種子沒了、柵欄門過不去才整個失敗。 */
	private Step nextCell() {
		if (idx >= targets.size()) return null;
		BlockPos cell = cur();
		Step round = Steps.seq(
			route.walk(Goals.near(cell, 2), cell.above(), m -> Reach.canReach(m.player, cell), _ -> cannot(UNREACHABLE)),
			Steps.loop(() -> clearAbove(cell)), Steps.defer(() -> {
				Step hoe = till(kit, level, cell);
				// 伺服器接受了這一下鋤地，這裡准鋤
				return hoe == null ? null : Steps.seq(hoe, Steps.run(_ -> untillableInRow = 0));
			}), Steps.defer(() -> sow(cell)),
			// 作物已經在那裡、不是自己種的(被接管或等回送時別人種下)：不算種下，記成別人的
			_ -> kit.guard.isOwned(level, cell.above()) ? Outcome.OK : cannot(OTHERS),
			Steps.run(_ -> {
				// 本來就是耕地的格子沒有鋤，種下了也是這裡准動的證據
				untillableInRow = 0;
				doneCount++;
				planted.add(cell);
				markProgress();
			}));
		return Steps.seq(Steps.mapFailure(round, o -> {
			if (o.kind() != Outcome.Kind.CHANGED) return o;
			skip(cell, o.reason());
			if (!UNTILLABLE.equals(o.reason()) || ++untillableInRow < UNTILLABLE_IN_ROW) return Outcome.OK;
			return Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "tilling was refused or unanswered on " + untillableInRow + " cells in a row; "
				+ summary()).hint("tilling is likely not allowed here (spawn protection or a land claim): pick another area or check build permission");
		}), Steps.run(_ -> idx++));
	}

	/** 上面還有東西就打掉一個；空了或已經有這種作物就結束(作物是不是自己種的，播種後再看)。 */
	private Step clearAbove(BlockPos cell) {
		BlockPos up = cell.above();
		BlockState above = level.getBlockState(up);
		if (above.isAir() || above.is(crop)) return null;
		if (!clearable(kit, level, up, above)) return Steps.result(cannot(BLOCKED));
		return Steps.mapFailure(clearPlant(up), _ -> cannot(BLOCKED));
	}

	/** 鋤成耕地；已經是耕地(自己的田重種、被打斷前鋤好了)就不必鋤。伺服器回泥土時重鋤一次({@link #retillOnce})。 */
	private static Step till(Kit kit, ClientLevel level, BlockPos cell) {
		if (Crops.farmlandAt(level, cell)) return null;
		int[] attempt = {0};
		boolean[] answeredDirt = {false};
		return retillOnce(() -> answeredDirt[0] && Crops.plot(level, cell).bareDirt(), () -> {
			int n = ++attempt[0];
			UseBlock hoe = new UseBlock(kit.guard, kit.tracker, kit.hands, cell, Crops::farmland).holding(s -> s.is(ItemTags.HOES)).face(Direction.UP).pastShield()
				.serverConfirmed();
			return Steps.defer(() -> {
				answeredDirt[0] = false;
				CompletableFuture<OwnershipTracker.Confirmation> above = kit.tracker.confirmBlockUpdate(level, cell.above());
				// 伺服器回了點擊格的狀態而且不是耕地；逾時、被規矩擋下、缺材料不算
				Step use = Steps.mapFailure(Steps.perform(hoe), o -> {
					answeredDirt[0] = o.kind() == Outcome.Kind.REJECTED;
					return o;
				});
				return Steps.mapFailure(tillConfirmed(use, above), o -> {
					if (UNTILLABLE.equals(o.reason())) logRejectedTill(kit, level, cell, above, n);
					return o;
				});
			});
		});
	}

	/**
	 * 鋤完伺服器回的是泥土、上方還空著就重鋤一次：剛鋤出的耕地濕度 0，沒水、沒下雨、上面沒作物時被隨機刻選中就退回泥土
	 * ({@code FarmlandBlock.randomTick}，javap 26.3)，在鋤下去的同一個伺服器 tick 被選中，客戶端收到的就是泥土，跟被拒絕分不出來。
	 * 真的不准鋤的地方(出生點保護、領地)會再被拒絕，照舊回報 {@code untillable}；只重鋤一次，同一格連兩次碰上的機率可以不計。
	 */
	static Step retillOnce(java.util.function.BooleanSupplier answeredDirt, java.util.function.Supplier<Step> hoe) {
		boolean[] again = {false};
		Step first = Steps.mapFailure(hoe.get(), o -> {
			if (!UNTILLABLE.equals(o.reason()) || !answeredDirt.getAsBoolean()) return o;
			again[0] = true;
			return Outcome.OK;
		});
		return Steps.seq(first, Steps.defer(() -> again[0] ? hoe.get() : null));
	}

	/**
	 * 鋤地被伺服器拒絕時記下兩端的差別：原版鋤地要泥土、上方是空氣、不點底面({@code block_transformer/hoe.json}，26.3)，
	 * 客戶端照同一套規則預測成功卻被拒絕，表示兩端看法不同。{@code above_server} 是伺服器回送的上方那格(處理點擊時一定回送，見 {@link #tillConfirmed})，
	 * 拿在手上的東西與位置是客戶端的；伺服器拿的若不是鋤頭、或判定搆不到，上方會是空氣而點擊格照舊是泥土。
	 */
	private static void logRejectedTill(Kit kit, ClientLevel level, BlockPos cell, CompletableFuture<OwnershipTracker.Confirmation> above, int attempt) {
		Player p = Minecraft.getInstance().player;
		if (p == null) return;
		OwnershipTracker.Confirmation echo = above.getNow(null);
		var held = p.getInventory().getSelectedItem();
		Crops.Plot plot = Crops.plot(level, cell);
		kit.log.log(blockagent.game.ActionLog.Source.ai, "till_rejected", "cell=" + blockagent.game.Fmt.pos(cell) + " attempt=" + attempt
			+ " ground=" + blockagent.game.world.RuleGuard.shortId(plot.ground())
			+ " above_client=" + blockagent.game.world.RuleGuard.shortId(plot.above())
			+ " above_server=" + (echo == null ? "none" : echo.state() == null ? echo.outcome() : blockagent.game.world.RuleGuard.shortId(echo.state()))
			+ " held=" + (held.isEmpty() ? "empty" : Inv.id(held.getItem())) + " slot=" + p.getInventory().getSelectedSlot()
			+ " player=" + blockagent.game.Fmt.exact(p.position()) + String.format(java.util.Locale.ROOT, " dist=%.2f", p.getEyePosition().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(cell))));
	}

	/**
	 * 鋤地要等客戶端的預測結算、上方那格也收到回送，才看地面、播種(javap 26.3)：
	 * <ul>
	 * <li>客戶端照樣預測出耕地({@code BlockTransformer.transformBlock} 不分兩端都 {@code setBlock})，預測期間點擊格的回送只記下、不套用。</li>
	 * <li>伺服器 {@code ServerGamePacketListenerImpl.handleUseItemOn} 處理完點擊立刻回送點擊格與 {@code clickedPos.relative(face)} 兩格，
	 *     ack 則在同一個伺服器 tick 的 {@code ServerGamePacketListenerImpl.tick} 才送，所以兩格的回送一定先到。</li>
	 * <li>上方那格沒有預測，回送到了就套用；點擊格要等 ack 由 {@code BlockStatePredictionHandler.endPredictionsUpTo} 呼叫
	 *     {@code syncBlockState} 才換成伺服器的狀態。ack 可能比回送晚一個以上的客戶端 tick 才處理，不能只看上方那格。</li>
	 * </ul>
	 * 所以鋤頭那一下用 {@link UseBlock#serverConfirmed} 等點擊格結算出來的狀態：伺服器回泥土時重鋤一次({@link #retillOnce})，
	 * 仍是泥土就以 {@code untillable} 略過、不播種。上方那格的回送也等：照客戶端的預測搶先播種，鋤地那次回送的舊空氣會在種子確認前抵達，讓帳本把種子的待確認放置作廢。
	 */
	static Step tillConfirmed(Step use, CompletableFuture<OwnershipTracker.Confirmation> echo) {
		Step swing = Steps.mapFailure(use, o -> {
			if (o.code() == ErrorCode.MISSING_MATERIALS) return Outcome.unmet(ErrorCode.MISSING_TOOL, "hoe is gone");
			return cannot(o.code() == ErrorCode.PATH_BLOCKED ? UNREACHABLE : UNTILLABLE);
		});
		// 伺服器沒回時由 OwnershipTracker 在 CONFIRM_TICKS 後以 timeout 結束，不會卡住
		return Steps.seq(swing, _ -> {
			var reply = echo.getNow(null);
			if (reply == null) return Outcome.PENDING;
			return "updated".equals(reply.outcome()) ? Outcome.OK : cannot(UNTILLABLE);
		});
	}

	/**
	 * 播種，種子被伺服器拒絕且那格還能種時再試一次(最多一次)，兩種情況都在原版 26.3 看得到(javap)：
	 * <ul>
	 * <li>乾田在鋤完或收割到種下之間退回泥土({@code FarmlandBlock.randomTick})：先補鋤再播。開始時就是泥土也一樣先鋤。</li>
	 * <li>耕地退回泥土時把站在上面的玩家往上推({@code Block.pushEntitiesUp} 走 {@code teleportRelative})，伺服器在客戶端確認傳送前
	 *     不處理右鍵方塊({@code handleUseItemOn})，種子被跳過而那格仍是空耕地：照樣再播一次。</li>
	 * </ul>
	 * 逾時、被規矩拒絕或缺材料不重送。
	 */
	static Step seedFarmland(Kit kit, ClientLevel level, BlockPos cell, java.util.function.Supplier<Step> plant) {
		return seedFarmland(() -> Crops.plot(level, cell).bareDirt(), () -> Crops.plot(level, cell).emptyFarmland(),
			() -> till(kit, level, cell), plant, o -> logRejectedSeed(kit, level, cell, o));
	}

	/** 種子被伺服器拒絕時，記下那一刻客戶端看到的耕地與上方(查是不是乾田退回泥土、或上方被什麼佔了)。 */
	private static void logRejectedSeed(Kit kit, ClientLevel level, BlockPos cell, Outcome o) {
		Crops.Plot plot = Crops.plot(level, cell);
		kit.log.log(blockagent.game.ActionLog.Source.ai, "seed_rejected", "cell=" + blockagent.game.Fmt.pos(cell)
			+ " ground=" + blockagent.game.world.RuleGuard.shortId(plot.ground()) + " above=" + blockagent.game.world.RuleGuard.shortId(plot.above()) + " reason=" + o.reason());
	}

	static Step seedFarmland(java.util.function.BooleanSupplier bareDirt, java.util.function.BooleanSupplier emptyFarmland,
		java.util.function.Supplier<Step> hoe, java.util.function.Supplier<Step> plant, java.util.function.Consumer<Outcome> rejected) {
		java.util.function.Supplier<Step> attempt = () -> Steps.mapFailure(
			bareDirt.getAsBoolean() ? Steps.seq(hoe.get(), Steps.defer(plant)) : plant.get(), o -> {
				if (o.kind() == Outcome.Kind.REJECTED) rejected.accept(o);
				return o;
			});
		boolean[] again = {false};
		Step first = Steps.mapFailure(attempt.get(), o -> {
			if (o.kind() != Outcome.Kind.REJECTED || !(bareDirt.getAsBoolean() || emptyFarmland.getAsBoolean())) return o;
			again[0] = true;
			return Outcome.OK;
		});
		return Steps.seq(first, Steps.defer(() -> again[0] ? attempt.get() : null));
	}

	/** 播種並等伺服器回報作物；被打斷前種下的不重種。 */
	private Step sow(BlockPos cell) {
		Step plant = seedFarmland(kit, level, cell, () -> Steps.perform(new PlaceBlock(kit.guard, kit.tracker, kit.hands, cell.above(), s -> s.getItem() == seed)
			.unlessAlready(st -> st.is(crop))));
		return Steps.mapFailure(plant, o -> {
			if (o.code() == ErrorCode.MISSING_TOOL) return o;
			if (o.kind() == Outcome.Kind.UNMET) return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "ran out of " + Inv.id(seed));
			return cannot(NOT_PLANTED);
		});
	}

	// ---- 挖 ----

	/** 挖掉一格；被規矩擋下、搆不到或挖太久({@link HarvestTask#BREAK_GIVE_UP_TICKS})都算失敗，原因由呼叫端決定。 */
	private Step dig(BlockPos p) {
		return Steps.within(HarvestTask.BREAK_GIVE_UP_TICKS, BreakBlock::stancePace, Steps.perform(new BreakBlock(kit.hands, p)),
			_ -> Outcome.timeout(ErrorCode.TIMEOUT, "took too long to break"));
	}

	private Step clearPlant(BlockPos p) {
		return Steps.seq(dig(p), Steps.run(_ -> {
			cleared++;
			markProgress();
		}));
	}

	// ---- 收尾 ----

	/**
	 * 撿回這次打掉植物、挖洞掉在田邊的東西(開工前就在的不撿)：一次走去撿一個，最多等 {@link #SWEEP_ITEM_TICKS}(穿柵欄門的時間不算)，
	 * 撿不到就留著。先撿柵欄同一側的，撿完再穿門去另一側，不在門口來回。
	 */
	private Step nextDrop() {
		Minecraft mc = Minecraft.getInstance();
		ItemEntity next = null;
		boolean nextSameSide = false;
		for (ItemEntity e : Sense.now(mc).in(ItemEntity.class, sweepArea(), _ -> true)) {
			if (oldItems.contains(e.getId()) || leftItems.contains(e.getId())) continue;
			boolean same = route.sameSide(mc, e);
			if (next == null || same && !nextSameSide
				|| same == nextSameSide && e.distanceToSqr(mc.player) < next.distanceToSqr(mc.player)) {
				next = e;
				nextSameSide = same;
			}
		}
		if (next == null) return null;
		ItemEntity drop = next;
		BlockPos at = drop.blockPosition();
		Step gone = Wait.until(_ -> !drop.isAlive()).atMost(SWEEP_ITEM_TICKS).pausedWhile(_ -> route.crossing());
		Step walk = route.walk(Goals.near(at, 1), drop, _ -> !drop.isAlive(), _ -> Outcome.OK);
		return Steps.seq(Steps.during(gone, walk), Steps.run(_ -> {
			if (drop.isAlive()) leftItems.add(drop.getId());
			else markProgress();
		}));
	}

	private String summary() {
		List<XZ> cells = planted.stream().map(FarmTask::xz).toList();
		int dry = cells.size() - FarmWater.wet(cells, waterColumns(level, min, max)).size();
		Kv kv = Kv.of().putIf(cleared > 0, "cleared", cleared).putIf(waterPlaced > 0, "water_placed", waterPlaced)
			.putIf(waterMissed > 0, "water_missed", waterMissed).putIf(dry > 0, "dry", dry)
			.putIf(!skipped.isEmpty(), "skipped", skipped.size());
		// 開著的洞已經在進度裡(water_hole)，這裡不重複
		PlantLayout.reasons(skipped.stream().filter(c -> !WATER_HOLE.equals(c.reason())).toList()).forEach(kv::put);
		return kv.add(route.report()).toString();
	}
}
