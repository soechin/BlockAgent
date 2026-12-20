package blockagent.game.tasks.gather;

import blockagent.game.tasks.Pickup;

import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.core.OwnershipLedger;
import blockagent.core.nav.Goal;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.CropFacts;
import blockagent.core.world.PlantLayout;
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
import blockagent.game.tasks.FenceRoute;
import blockagent.game.world.OwnershipTracker.Confirmation;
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
import net.minecraft.world.phys.AABB;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * harvest：收自己種的作物。耕地作物與地獄疙瘩成熟才挖、收完補種；西瓜/南瓜只採果實留藤蔓；
 * 甘蔗、竹子、仙人掌只挖底格上面那格(上面整段跟著斷)，留底格再長；甜莓叢右鍵採收，植株留著。
 * 所有權照帳本(docs/SPEC.md §2.2)：直立作物看自己種的底格，果實看相連的藤蔓，其他看那一格本身。
 * 挖的那一下只是客戶端的預測：等那一格的伺服器回送換掉了作物才算收到，伺服器放回或沒在期限內回送的略過並照實回報。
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

	public record Target(BlockPos pos, Way way, String crop) {}

	/** 開工前的規劃：要收的格子、各作物株數、還沒熟與別人的株數。 */
	public record Survey(List<Target> targets, Map<String, Integer> crops, int unripe, int others) {}

	// 略過原因(回報給 AI 的鍵名)
	static final String UNREACHABLE = "unreachable";
	static final String PROTECTED = "protected";
	static final String CHANGED = "changed";
	static final String NOT_BROKEN = "not_broken";
	static final String NOT_PICKED = "not_picked";
	static final String SERVER_REFUSED = "server_refused";
	static final String UNCONFIRMED = "unconfirmed";
	static final String NO_SEED = "no_seed";
	static final String CANNOT_REPLANT = "cannot_replant";

	/**
	 * 挖一格最多等 5 秒(站穩時的 tick)：竹子硬度 1.0 不需工具，空手要 hardness×30 = 30 tick
	 * (javap 26.3 {@code BlockBehaviour.getDestroyProgress}：掉落不需工具或工具對時除以 30，否則除以 100)。
	 * 設計取捨：留 3.3 倍。離地或頭在水裡各再慢 5 倍({@code Player.getDestroySpeed}：{@code !onGround} 除以 5，
	 * {@code SUBMERGED_MINING_SPEED} 預設 0.2)，期限照 {@link BreakBlock#stancePace} 換算，不會因此放棄。
	 */
	static final int BREAK_GIVE_UP_TICKS = 100;
	/**
	 * 整株挖掉後等掉落物進背包最多 2 秒，沒掉落物就提早結束。實測調校值(farm_fenced_field_through_gate 原速，每次 25 株小麥，
	 * 從開始等算起)：40 tick 時 19 次 475 株，384 株在撿拾延遲一過(10 tick)就撿完，最久撿完的 36 tick，26 株要超過 20 tick；
	 * 到期還有掉落物的 4 株都是最後收的幾株(掉落物落在哪沒有查)，19 次小麥都撿齊。
	 * 20 tick 時 20 次 500 株有 40 株到期，2 次失敗(一次小麥少撿、一次一格沒補種)。
	 */
	static final int BREAK_PICKUP_TICKS = 40;
	/**
	 * 掉落物生成後 10 tick 才撿得起來(javap 26.3 {@code Block.popResource} → {@code ItemEntity.setDefaultPickUpDelay}=10)；
	 * 在那之前附近看不到掉落物也可能只是伺服器還沒送到，不算撿完。
	 */
	static final int ITEM_PICKUP_DELAY_TICKS = 10;
	/**
	 * 站在旁邊撿直立作物與甜莓最多 3 秒：過了撿拾延遲還在附近的掉落物是彈出撿拾範圍的，走到撿得到的位置去撿；
	 * 走路每 tick 約 0.22 格({@code Survival.WALK_SPEED})，走一兩格只要十 tick 左右；3 秒是設計取捨，留給起步與繞過作物，再撿不到就留著。
	 */
	static final int SIDE_PICKUP_MAX_TICKS = 60;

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

	/** 開工前掃一遍區域：要收的格子(掃描順序)、各作物株數、還沒熟與別人的株數。 */
	public static Survey survey(Kit kit, Level level, Iterable<BlockPos> area) {
		List<Target> targets = new ArrayList<>();
		Map<String, Integer> crops = new TreeMap<>();
		int unripe = 0, others = 0;
		for (BlockPos p : area) {
			BlockState st = level.getBlockState(p);
			switch (Crops.status(kit.guard::isOwned, level, p, st)) {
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
	/** 已經右鍵採了，還沒等到結果；回來時甜莓叢已經是採過的樣子，就是那一下收成了(客戶端不預測採甜莓，看到的是伺服器的狀態)。 */
	private boolean sent;
	/** 自己挖掉這一株(客戶端預測)後那一格的伺服器回送；被打斷後回來接著等同一下。 */
	private CompletableFuture<Confirmation> reply;
	/** 收下來了，掉落物還沒撿完。 */
	private boolean taken;
	/** 撿完也記過帳了，只剩補種。 */
	private boolean counted;
	/** 直立作物這次要斷掉的高度(含挖的那格)；撿東西時用來判斷整段斷完沒。 */
	private int columnHeight;
	private Block harvestedCrop;
	private boolean wasFarmland;

	public HarvestTask(Kit kit, ClientLevel level, List<Target> targets, boolean replant, FenceRoute.Fences fences) {
		super(kit, "harvest");
		this.level = level;
		this.targets = List.copyOf(targets);
		this.replant = replant;
		this.route = new FenceRoute(this, level, fences);
		events().whenSelfBroke((at, _) -> onSelfBroke(at));
	}

	/** 自己挖掉正在收的那一格(客戶端預測)：等那一格的伺服器回送。 */
	private void onSelfBroke(BlockPos at) {
		if (idx >= targets.size() || target().way() == Way.PICK || !at.equals(cur())) return;
		reply = kit.tracker.confirmBlockUpdate(level, cur());
	}

	/** 要找的圍欄：每株作物所在的那格(腳的高度)。 */
	public static FenceRoute.Fences fences(ClientLevel level, List<Target> targets, BlockPos player) {
		return FenceRoute.find(level, targets.stream().map(Target::pos).toList(), player);
	}

	@Override
	protected void start(Minecraft mc) {
		route.start(mc);
	}

	/**
	 * 田被柵欄圍起來：不挖不放(挖穿柵欄底下或墊方塊翻過柵欄)，只從柵欄門進出。
	 * 由 {@link blockagent.game.tasks.PenDoor} 穿門關門時導航不自己關門。
	 */
	private PathRules pathRules() {
		PathRules rules = route.fenced() ? PathRules.FREE.walkOnly() : PathRules.FREE;
		return rules.closesDoors(!route.crossing());
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().path(this::pathRules).breaksAnything();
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
		if (sent && Crops.justPicked(level.getBlockState(cur()))) taken = true;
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

	/** 這一株不收了：{@code reason} 是回報給 AI 的略過原因。 */
	private static Outcome skip(String reason) {
		return Outcome.changed(ErrorCode.INVALID_ARGUMENT, reason);
	}

	private void next() {
		idx++;
		sent = false;
		reply = null;
		taken = false;
		counted = false;
	}

	/**
	 * 收這一株：右鍵採的等伺服器回送年齡退回去，其他的挖掉再等那一格的回送({@link #settle})。走路或收別格的時候世界可能變了，
	 * 動手前再問一次能不能收；挖過了還沒等到回送(被打斷後回來)就接著等那一下。
	 */
	private Step take() {
		if (taken) return null;
		if (reply != null) return settle();
		BlockPos cur = cur();
		BlockState st = level.getBlockState(cur);
		if (Crops.status(kit.guard::isOwned, level, cur, st) != Crops.Status.RIPE) return Steps.result(skip(CHANGED));
		harvestedCrop = st.getBlock();
		wasFarmland = Crops.farmlandAt(level, cur.below());
		columnHeight = 1;
		if (target().way() == Way.PICK) {
			// 甜莓叢還沒長滿時拿骨粉右鍵會施肥而不是採收(javap 26.3 SweetBerryBushBlock.useItemOn)；
			// 優先拿空手或不是方塊的東西，免得守門員把它當成放置來檢查
			UseBlock pick = new UseBlock(kit.guard, kit.tracker, kit.hands, cur, Crops::justPicked).serverConfirmed()
				.holding(s -> s.isEmpty() || !s.is(Items.BONE_MEAL) && !(s.getItem() instanceof BlockItem), s -> !s.is(Items.BONE_MEAL));
			Step act = Steps.mapFailure(Steps.perform(pick), o -> skip(o.kind() == Outcome.Kind.REFUSED ? PROTECTED : NOT_PICKED));
			return Steps.seq(Steps.run(_ -> sent = true), act, Steps.run(_ -> {
				sent = false;
				taken = true;
			}));
		}
		if (target().way() == Way.COLUMN) {
			while (level.getBlockState(cur.above(columnHeight)).is(harvestedCrop)) columnHeight++;
		}
		// 挖掉的那一下有了就不再交給 BreakBlock：伺服器很快放回時它看到作物還在會接著挖，回送才是結果
		Step dig = Steps.within(BREAK_GIVE_UP_TICKS, BreakBlock::stancePace,
			Steps.until(_ -> reply != null, Steps.perform(new BreakBlock(kit.hands, cur))), _ -> skip(NOT_BROKEN));
		return Steps.seq(Steps.mapFailure(dig, o -> skip(o.kind() == Outcome.Kind.REFUSED ? PROTECTED : NOT_BROKEN)), Steps.defer(this::settle));
	}

	/**
	 * 等自己挖的那一下的伺服器回送(所有權追蹤到期會以沒有狀態結算)：那一格換掉了作物才算收到；回送的還是那種作物是伺服器放回來了，
	 * 期限內沒有回送(或被之後在同一格的動作蓋掉)不知道結果，兩種都略過這一株。伺服器回了原本的作物、所有權追蹤還在等它延後挖掉時
	 * 不算時間(到期一定會結算，見 {@code OwnershipTracker.DELAYED_DESTROY_SLACK_TICKS})。
	 */
	private Step settle() {
		if (reply == null) return Steps.result(skip(CHANGED)); // 挖完了卻不是自己挖掉的：作物是別的原因沒了
		BlockPos cur = cur();
		Wait answered = Wait.until(_ -> reply.isDone()).atMost(OwnershipLedger.CONFIRM_TICKS + 1).pausedWhile(_ -> kit.tracker.breakDelayed(cur));
		return Steps.seq(answered, Steps.defer(() -> {
			Confirmation c = reply.getNow(null);
			reply = null;
			if (c == null || c.state() == null) return Steps.result(skip(UNCONFIRMED));
			if (c.state().is(harvestedCrop)) return Steps.result(skip(SERVER_REFUSED));
			taken = true;
			return null;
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
		return Steps.seq(Steps.during(gone, Steps.loop(this::fetch)), Steps.run(mc -> {
			if (!dropsGone(mc)) logLeftDrops(mc);
			counted = true;
			doneCount++;
			markProgress();
			harvested.merge(target().crop(), 1, Integer::sum);
		}));
	}

	/** 等到期還有掉落物：記下每一個落在哪、是什麼、落地多久(查是不是掉到柵欄上或外面)，結果照舊算撿完。 */
	private void logLeftDrops(Minecraft mc) {
		StringBuilder drops = new StringBuilder();
		for (ItemEntity e : Sense.now(mc).in(ItemEntity.class, dropArea(), _ -> true)) {
			if (!drops.isEmpty()) drops.append(';');
			drops.append(blockagent.game.Fmt.pos(e.position())).append(':').append(blockagent.game.Inv.id(e.getItem())).append(':').append(e.getAge());
		}
		kit.log.log(blockagent.game.ActionLog.Source.ai, "pickup_timeout", "cell=" + blockagent.game.Fmt.pos(base())
			+ " player=" + blockagent.game.Fmt.pos(mc.player.position()) + " drops=" + drops);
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
		if (goal == null) return Wait.until(stale);
		// 站到了：對正中央、等伺服器撿起，撿不起來就等它換格或有更近的
		if (Goals.reached(goal, mc.player.blockPosition())) return Steps.until(stale, Steps.seq(Pickup.settle(this, drop, _ -> Outcome.OK), Wait.until(_ -> false)));
		return route.walk(goal, drop, m -> stale.test(m) || Goals.reached(goal, m.player.blockPosition()), _ -> Outcome.OK);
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
		// 只復原自己剛收割的乾田。其他作物(地獄疙瘩)不鋤地。
		java.util.function.Supplier<Step> plant = () -> {
			if (!harvestedCrop.defaultBlockState().canSurvive(level, c)) return Steps.result(skip(CANNOT_REPLANT));
			return Steps.perform(new PlaceBlock(kit.guard, kit.tracker, kit.hands, c, s -> s.is(seed)));
		};
		Step place = wasFarmland ? FarmTask.seedFarmland(kit, level, c.below(), plant) : plant.get();
		return Steps.mapFailure(Steps.seq(place, Steps.run(_ -> replanted++)), o -> {
			unplanted.add(cell(o.kind() == Outcome.Kind.UNMET && o.code() != ErrorCode.MISSING_TOOL ? NO_SEED : CANNOT_REPLANT));
			kit.log.log(blockagent.game.ActionLog.Source.ai, "replant_failed", "cell=" + blockagent.game.Fmt.pos(c) + " was_farmland=" + wasFarmland
				+ " kind=" + o.kind().name().toLowerCase(java.util.Locale.ROOT) + " code=" + o.code() + " reason=" + o.reason());
			return Outcome.OK;
		});
	}
}
