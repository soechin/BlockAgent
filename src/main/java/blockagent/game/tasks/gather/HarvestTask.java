package blockagent.game.tasks.gather;


import blockagent.core.nav.Goal;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.CropFacts;
import blockagent.core.world.PlantLayout;
import blockagent.game.Agent;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.PlaceBlock;
import blockagent.game.act.UseBlock;
import blockagent.game.nav.Goals;
import blockagent.game.scan.Crops;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Reach;
import blockagent.game.scan.Sense;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.tasks.Task;
import blockagent.game.tasks.entity.FenceRoute;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * harvest：收自己種的作物。耕地作物與地獄疙瘩成熟才挖、收完補種；西瓜/南瓜只採果實留藤蔓；
 * 甘蔗、竹子、仙人掌只挖底格上面那格(上面整段跟著斷)，留底格再長；甜莓叢右鍵採收，植株留著。
 * 所有權照帳本(docs/SPEC.md §2.2)：直立作物看自己種的底格，果實看相連的藤蔓，其他看那一格本身。
 * 田被柵欄圍起來時從柵欄門進出、隨手關門({@link FenceRoute})。
 */
public final class HarvestTask extends Task {
	/** 收法。 */
	public enum Way {
		/** 整株挖掉：耕地作物、地獄疙瘩、西瓜/南瓜果實。 */
		BREAK,
		/** 挖底格上面那格，上面整段跟著斷，底格留著再長。 */
		COLUMN,
		/** 右鍵採收，植株留著。 */
		PICK
	}

	/** 開工前每格的分類。 */
	public enum Status {RIPE, UNRIPE, OTHERS, NONE}

	public record Target(BlockPos pos, Way way, String crop) {}

	/** 開工前的規劃：要收的格子、各作物株數、還沒熟與別人的株數。 */
	public record Survey(List<Target> targets, Map<String, Integer> crops, int unripe, int others) {}

	// 略過原因(回報給 AI 的鍵名)
	static final String UNREACHABLE = "unreachable";
	static final String PROTECTED = "protected";
	static final String CHANGED = "changed";
	static final String NOT_BROKEN = "not_broken";
	static final String NOT_PICKED = "not_picked";
	static final String NO_SEED = "no_seed";
	static final String CANNOT_REPLANT = "cannot_replant";

	/**
	 * 挖一格最多等 5 秒：竹子硬度 1.0 不需工具，空手要 hardness×30 = 30 tick(原版挖掘公式)，
	 * 留 3 倍以上給跳著或泡在水裡挖的減速(經驗值)。
	 */
	static final int BREAK_GIVE_UP_TICKS = 100;
	/** 整株挖掉後走到那一格撿掉落物最多 1 秒(作物沒有碰撞箱，站上去就撿得到；撿拾延遲 10 tick 加走一兩格，經驗值)。 */
	static final int BREAK_PICKUP_TICKS = 20;
	/**
	 * 掉落物生成後 10 tick 才撿得起來(javap 26.3 {@code Block.popResource} → {@code ItemEntity.setDefaultPickUpDelay}=10)；
	 * 在那之前附近看不到掉落物也可能只是伺服器還沒送到，不算撿完。
	 */
	static final int ITEM_PICKUP_DELAY_TICKS = 10;
	/**
	 * 站在旁邊撿直立作物與甜莓最多 3 秒：過了撿拾延遲還在附近的掉落物是彈出撿拾範圍的，走到撿得到的位置去撿；
	 * 3 秒夠走一兩格(經驗值)，再撿不到就留著。
	 */
	static final int SIDE_PICKUP_MAX_TICKS = 60;

	/** 直立作物底格上面那格：所有權看底下那格。 */
	static boolean onColumn(BlockState state, BlockState below) {
		return Crops.column(state) && below.is(state.getBlock());
	}

	/**
	 * 一格植物的分類(不含果實)。{@code owned} 是所有權格({@link #onColumn} 時是底下那格，否則是這格)是不是自己的。
	 * 直立作物的底格上面那格是自己的底格就收；別人的整株在底格算一次；自己長高了的底格由上面那格算，沒長高的回報還沒熟。
	 */
	static Status classify(BlockState state, BlockState below, BlockState above, boolean owned) {
		Block b = state.getBlock();
		if (Crops.column(state)) {
			if (below.is(b)) return owned ? Status.RIPE : Status.NONE; // 別人的直立作物已在底格算過
			if (!owned) return Status.OTHERS;
			return above.is(b) ? Status.NONE : Status.UNRIPE;
		}
		if (Crops.plant(state) == null) return Status.NONE;
		if (!owned) return Status.OTHERS;
		return Crops.ripe(state) ? Status.RIPE : Status.UNRIPE;
	}

	static Way way(BlockState state) {
		if (Crops.column(state)) return Way.COLUMN;
		CropFacts facts = Crops.plant(state);
		return facts != null && facts.harvest() == CropFacts.Harvest.PICK ? Way.PICK : Way.BREAK;
	}

	/** 收完補種用的物品；不補種的作物回 null。 */
	static Item seedOf(Block crop) {
		CropFacts facts = Crops.plant(crop.defaultBlockState());
		return facts != null && facts.replant() ? Crops.plantItem(facts) : null;
	}

	/** 這格現在的分類：熟了而且是自己種的才是 RIPE。 */
	public static Status status(Agent agent, Level level, BlockPos pos, BlockState state) {
		if (Crops.ofFruit(state) != null) return fruitOfOwnStem(agent, level, pos, state) ? Status.RIPE : Status.OTHERS;
		if (Crops.plant(state) == null) return Status.NONE;
		BlockState below = level.getBlockState(pos.below());
		boolean owned = agent.guard.isOwned(level, onColumn(state, below) ? pos.below() : pos);
		return classify(state, below, level.getBlockState(pos.above()), owned);
	}

	public static boolean harvestable(Agent agent, Level level, BlockPos pos, BlockState state) {
		return status(agent, level, pos, state) == Status.RIPE;
	}

	private static boolean fruitOfOwnStem(Agent agent, Level level, BlockPos pos, BlockState state) {
		Block attachedStem = Crops.attachedStem(Crops.ofFruit(state));
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos stem = pos.relative(side);
			BlockState adjacent = level.getBlockState(stem);
			if (adjacent.is(attachedStem) && adjacent.getValue(BlockStateProperties.HORIZONTAL_FACING) == side.getOpposite()
				&& agent.guard.isOwned(level, stem)) return true;
		}
		return false;
	}

	/** 開工前掃一遍區域：要收的格子(掃描順序)、各作物株數、還沒熟與別人的株數。 */
	public static Survey survey(Agent agent, Level level, Iterable<BlockPos> area) {
		List<Target> targets = new ArrayList<>();
		Map<String, Integer> crops = new TreeMap<>();
		int unripe = 0, others = 0;
		for (BlockPos p : area) {
			BlockState st = level.getBlockState(p);
			switch (status(agent, level, p, st)) {
				case RIPE -> {
					String crop = RuleGuard.shortId(st);
					targets.add(new Target(p.immutable(), way(st), crop));
					crops.merge(crop, 1, Integer::sum);
				}
				case UNRIPE -> unripe++;
				case OTHERS -> others++;
				case NONE -> {
				}
			}
		}
		return new Survey(targets, crops, unripe, others);
	}

	private final ClientLevel level;
	private final List<Target> targets;
	private final boolean replant;
	private final FenceRoute route;
	private final Map<String, Integer> harvested = new TreeMap<>();
	private final List<PlantLayout.Cell> skipped = new ArrayList<>();
	private final List<PlantLayout.Cell> unplanted = new ArrayList<>();
	/** 輪到第幾株。 */
	private int idx;
	private int doneCount;
	private int replanted;
	// 這一株做到哪了；被反射打斷後回來，從這裡接著做
	/** 已經動手收了，還沒等到結果；回來時那一格已經是收過的樣子，就是那一下收成了。 */
	private boolean sent;
	/** 收下來了，掉落物還沒撿完。 */
	private boolean taken;
	/** 撿完也記過帳了，只剩補種。 */
	private boolean counted;
	/** 直立作物這次要斷掉的高度(含挖的那格)；撿東西時用來判斷整段斷完沒。 */
	private int columnHeight;
	private Block harvestedCrop;

	public HarvestTask(Agent agent, ClientLevel level, List<Target> targets, boolean replant, FenceRoute.Fences fences) {
		super(agent, "harvest");
		this.level = level;
		this.targets = List.copyOf(targets);
		this.replant = replant;
		this.route = new FenceRoute(this, level, fences);
	}

	/** 要找的圍欄：每株作物所在的那格(腳的高度)。 */
	public static FenceRoute.Fences fences(ClientLevel level, List<Target> targets, BlockPos player) {
		return FenceRoute.find(level, targets.stream().map(Target::pos).toList(), player);
	}

	@Override
	protected void start(Minecraft mc) {
		route.start(mc);
	}

	@Override
	public boolean requiresFoot() {
		return true;
	}

	/** 田被柵欄圍起來：不挖不放(挖穿柵欄底下或墊方塊翻過柵欄)，只從柵欄門進出。 */
	@Override
	public PathRules pathRules() {
		return route.fenced() ? PathRules.FREE.walkOnly() : PathRules.FREE;
	}

	@Override
	public boolean expectsBlockBreak(BlockState before) {
		return true;
	}

	@Override
	public String describe() {
		return "收成";
	}

	@Override
	public Progress hudProgress() {
		return new Progress(doneCount, targets.size());
	}

	@Override
	public String progress() {
		return "harvested=" + doneCount + "/" + targets.size();
	}

	private Target target() {
		return targets.get(idx);
	}

	private BlockPos cur() {
		return target().pos();
	}

	/** 撿東西時要站的那株植物本身(直立作物是底格)。 */
	private BlockPos base() {
		return target().way() == Way.COLUMN ? cur().below() : cur();
	}

	private PlantLayout.Cell cell(String reason) {
		BlockPos c = cur();
		return new PlantLayout.Cell(c.getX(), c.getY(), c.getZ(), reason);
	}

	@Override
	protected Step flow(Minecraft mc) {
		Step all = Steps.mapFailure(Steps.seq(Steps.loop(this::nextPlant), route.exit()),
			o -> new Outcome(o.kind(), o.code(), o.reason() + "; " + summary(), o.hint()));
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"), all);
	}

	@Override
	protected String result(Minecraft mc) {
		return summary();
	}

	private String summary() {
		Kv kv = Kv.of().put("crops", Kv.counts(harvested)).putIf(replanted > 0, "replanted", replanted)
			.putIf(!skipped.isEmpty(), "skipped", skipped.size());
		PlantLayout.reasons(skipped).forEach(kv::put);
		PlantLayout.reasons(unplanted).forEach(kv::put);
		return kv.add(route.report()).toString();
	}

	/** 一株：走到搆得到 → 收 → 撿掉落物 → 補種。收不了的略過並記下原因；柵欄門過不去才整個失敗。 */
	private Step nextPlant() {
		if (idx >= targets.size()) return null;
		if (sent && tookEffect(level.getBlockState(cur()))) taken = true;
		sent = false;
		Step plant = Steps.seq(
			Steps.defer(() -> route.walk(Goals.near(cur(), 2), cur(), m -> Reach.canReach(m.player, cur()), _ -> skip(UNREACHABLE))),
			Steps.defer(this::take), Steps.defer(this::pickUp), Steps.defer(this::plantBack), Steps.run(_ -> next()));
		return Steps.mapFailure(plant, o -> {
			if (o.kind() != Outcome.Kind.CHANGED) return o;
			skipped.add(cell(o.reason()));
			next();
			return Outcome.OK;
		});
	}

	/** 動手收的那一下成了沒：挖的那一格空了、右鍵採的年齡退回去了。伺服器沒收而把作物退回來的不算。 */
	private boolean tookEffect(BlockState now) {
		return target().way() == Way.PICK ? Crops.justPicked(now) : now.isAir();
	}

	/** 這一株不收了：{@code reason} 是回報給 AI 的略過原因。 */
	private static Outcome skip(String reason) {
		return Outcome.changed(ErrorCode.INVALID_ARGUMENT, reason);
	}

	private void next() {
		idx++;
		sent = false;
		taken = false;
		counted = false;
	}

	/** 收這一株：右鍵採的等年齡退回去，其他的挖掉。走路或收別格的時候世界可能變了，動手前再問一次能不能收。 */
	private Step take() {
		if (taken) return null;
		BlockPos cur = cur();
		BlockState st = level.getBlockState(cur);
		if (!harvestable(agent, level, cur, st)) return Steps.result(skip(CHANGED));
		harvestedCrop = st.getBlock();
		columnHeight = 1;
		Step act;
		if (target().way() == Way.PICK) {
			// 甜莓叢還沒長滿時拿骨粉右鍵會施肥而不是採收(javap 26.3 SweetBerryBushBlock.useItemOn)；
			// 優先拿空手或不是方塊的東西，免得守門員把它當成放置來檢查
			UseBlock pick = new UseBlock(agent.guard, agent.hands, cur, Crops::justPicked)
				.holding(s -> s.isEmpty() || !s.is(Items.BONE_MEAL) && !(s.getItem() instanceof BlockItem), s -> !s.is(Items.BONE_MEAL));
			act = Steps.mapFailure(Steps.perform(pick), o -> skip(o.kind() == Outcome.Kind.REFUSED ? PROTECTED : NOT_PICKED));
		} else {
			if (target().way() == Way.COLUMN) {
				while (level.getBlockState(cur.above(columnHeight)).is(harvestedCrop)) columnHeight++;
			}
			Step dig = Steps.within(BREAK_GIVE_UP_TICKS, Steps.perform(new BreakBlock(agent.hands, cur)), _ -> skip(NOT_BROKEN));
			act = Steps.mapFailure(dig, o -> skip(o.kind() == Outcome.Kind.REFUSED ? PROTECTED : NOT_BROKEN));
		}
		return Steps.seq(Steps.run(_ -> sent = true), act, Steps.run(_ -> {
			sent = false;
			taken = true;
		}));
	}

	/**
	 * 撿掉落物：上面整段斷完、過了撿拾延遲而附近沒有掉落物就算撿完，最多等 {@link #BREAK_PICKUP_TICKS} 或
	 * {@link #SIDE_PICKUP_MAX_TICKS}(穿柵欄門的時間不算)；等的同時走去撿({@link #fetch})。
	 */
	private Step pickUp() {
		if (counted) return null;
		int most = target().way() == Way.BREAK ? BREAK_PICKUP_TICKS : SIDE_PICKUP_MAX_TICKS;
		Step gone = Wait.until(this::dropsGone).atLeast(ITEM_PICKUP_DELAY_TICKS).atMost(most).pausedWhile(_ -> route.crossing());
		return Steps.seq(Steps.during(gone, Steps.loop(this::fetch)), Steps.run(_ -> {
			counted = true;
			doneCount++;
			markProgress();
			harvested.merge(target().crop(), 1, Integer::sum);
		}));
	}

	private boolean dropsGone(Minecraft mc) {
		if (target().way() == Way.COLUMN) {
			for (int i = 0; i < columnHeight; i++) {
				if (level.getBlockState(cur().above(i)).is(harvestedCrop)) return false;
			}
		}
		return Sense.now(mc).in(ItemEntity.class, dropArea(), _ -> true).isEmpty();
	}

	/** 這一株的掉落物會落在哪：植株與四周一格，從底格到斷掉那段的上面一格。 */
	private AABB dropArea() {
		BlockPos b = base();
		return new AABB(b.getX() - 1, b.getY(), b.getZ() - 1, b.getX() + 2, cur().getY() + columnHeight + 1, b.getZ() + 2);
	}

	/** 最近的一個過了撿拾延遲還留在附近的掉落物：站在原地撿不到的(例如往旁邊彈了一格多)。 */
	private ItemEntity looseDrop(Minecraft mc) {
		ItemEntity nearest = null;
		for (ItemEntity e : Sense.now(mc).in(ItemEntity.class, dropArea(), e -> e.getAge() > ITEM_PICKUP_DELAY_TICKS)) {
			if (nearest == null || e.distanceToSqr(mc.player) < nearest.distanceToSqr(mc.player)) nearest = e;
		}
		return nearest;
	}

	/**
	 * 走去撿的每一輪：沒有撿不到的掉落物時站到撿的位置({@link #stand})；有就走到撿得到最近那一個的位置。
	 * 不站碰到會受傷的格子(仙人掌旁、甜莓叢裡)，沒有這種位置就留著。它換格、被撿走或換成別的更近才重新找；
	 * 彈到柵欄另一邊的從柵欄門繞過去({@link FenceRoute})。
	 */
	private Step fetch() {
		Minecraft mc = Minecraft.getInstance();
		ItemEntity drop = looseDrop(mc);
		if (drop == null) return Steps.until(m -> looseDrop(m) != null, Steps.seq(stand(), Wait.until(_ -> false)));
		BlockPos at = drop.blockPosition();
		Predicate<Minecraft> stale = m -> looseDrop(m) != drop || !drop.blockPosition().equals(at);
		Goal goal = Goals.pickup(level, drop, q -> !HazardScan.contactTouches(level, q));
		if (goal == null || Goals.reached(goal, mc.player.blockPosition())) return Wait.until(stale);
		return route.walk(goal, at, m -> stale.test(m) || Goals.reached(goal, m.player.blockPosition()), _ -> Outcome.OK);
	}

	/** 撿的位置：整株挖掉的走到那一格上；直立作物和甜莓叢站到植株旁邊(仙人掌、甜莓叢碰到會受傷)。走不到就站在原地等。 */
	private Step stand() {
		Goal goal;
		if (target().way() == Way.BREAK) {
			goal = Goals.near(cur(), 0);
		} else {
			List<Goal> sides = new ArrayList<>();
			for (Direction d : Direction.Plane.HORIZONTAL) sides.add(Goals.at(base().relative(d)));
			goal = Goals.anyOf(sides);
		}
		return route.walk(goal, base(), m -> Goals.reached(goal, m.player.blockPosition()), _ -> Outcome.OK);
	}

	/** 補種：原版放置也要 {@code canSurvive}(耕地作物要耕地與亮度，地獄疙瘩要靈魂沙/靈魂土)。種不成只記下原因，不影響收割的結果。 */
	private Step plantBack() {
		Item seed = replant ? seedOf(harvestedCrop) : null;
		if (seed == null) return null;
		BlockPos c = cur();
		if (!harvestedCrop.defaultBlockState().canSurvive(level, c)) {
			unplanted.add(cell(CANNOT_REPLANT));
			return null;
		}
		Step place = Steps.perform(new PlaceBlock(agent.guard, agent.tracker, agent.hands, c, s -> s.is(seed)));
		return Steps.mapFailure(Steps.seq(place, Steps.run(_ -> replanted++)), o -> {
			unplanted.add(cell(o.kind() == Outcome.Kind.UNMET ? NO_SEED : CANNOT_REPLANT));
			return Outcome.OK;
		});
	}
}
