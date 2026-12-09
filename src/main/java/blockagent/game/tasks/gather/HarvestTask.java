package blockagent.game.tasks.gather;


import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import blockagent.game.tasks.entity.FenceRoute;
import blockagent.game.tasks.entity.PenDoor;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.world.PlantLayout;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import blockagent.mcp.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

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

	/**
	 * 從底格往上長、挖掉一格上面整段跟著斷的作物：javap 26.3 {@code SugarCaneBlock}/{@code BambooStalkBlock}/{@code CactusBlock}
	 * 的 {@code updateShape} 在底下撐不住時排 1 tick 後的 scheduleTick 斷掉。
	 */
	static final List<Block> COLUMN_CROPS = List.of(Blocks.SUGAR_CANE, Blocks.BAMBOO, Blocks.CACTUS);
	/**
	 * 甜莓叢採過後回到的年齡，大於它才採得到：javap 26.3 {@code SweetBerryBushBlock.useWithoutItem} 在 age > 1 時
	 * 掉落 {@code HARVEST_SWEET_BERRY_BUSH} 戰利品並設回 age=1。
	 */
	public static final int BERRY_PICKED_AGE = 1;

	// 略過原因(回報給 AI 的鍵名)
	static final String UNREACHABLE = "unreachable";
	static final String PROTECTED = "protected";
	static final String CHANGED = "changed";
	static final String NOT_BROKEN = "not_broken";
	static final String NOT_PICKED = "not_picked";
	static final String NO_SEED = "no_seed";
	static final String CANNOT_REPLANT = "cannot_replant";

	/** 走不到的格子在 Baritone 停下後再等 2 秒就略過(同 plant，經驗值)。 */
	private static final int WALK_GIVE_UP_TICKS = 40;
	/**
	 * 挖一格最多等 5 秒：竹子硬度 1.0 不需工具，空手要 hardness×30 = 30 tick(原版挖掘公式)，
	 * 留 3 倍以上給跳著或泡在水裡挖的減速(經驗值)。
	 */
	static final int BREAK_GIVE_UP_TICKS = 100;
	/** 右鍵採收後等伺服器回送年齡變化；同 {@code OwnershipLedger.CONFIRM_TICKS} 的確認時限。 */
	private static final int PICK_CONFIRM_TICKS = blockagent.core.OwnershipLedger.CONFIRM_TICKS;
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

	/** 藤蔓掛果/採果在兩種方塊間互換。 */
	private static boolean stemIdPair(String from, String to, String crop) {
		String stem = "minecraft:" + crop + "_stem", attached = "minecraft:attached_" + crop + "_stem";
		return stem.equals(from) && attached.equals(to) || attached.equals(from) && stem.equals(to);
	}

	/**
	 * 帳本記的方塊長成現在這格仍是同一株：藤蔓掛果/採果互換；竹筍上面長出竹子就換成竹子
	 * (javap 26.3 {@code BambooSaplingBlock.updateShape}：往上一格是 bamboo 時回傳 bamboo)。
	 */
	public static boolean samePlant(String owned, String current) {
		return stemIdPair(owned, current, "melon") || stemIdPair(owned, current, "pumpkin")
			|| "minecraft:bamboo_sapling".equals(owned) && "minecraft:bamboo".equals(current);
	}

	/** 會收或會回報的植物(不含西瓜/南瓜果實，果實另看藤蔓)。 */
	static boolean plant(BlockState state) {
		return state.getBlock() instanceof CropBlock || COLUMN_CROPS.contains(state.getBlock())
			|| state.is(Blocks.NETHER_WART) || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.BAMBOO_SAPLING);
	}

	/** 直立作物底格上面那格：所有權看底下那格。 */
	static boolean onColumn(BlockState state, BlockState below) {
		return COLUMN_CROPS.contains(state.getBlock()) && below.is(state.getBlock());
	}

	/**
	 * 一格植物的分類(不含果實)。{@code owned} 是所有權格({@link #onColumn} 時是底下那格，否則是這格)是不是自己的。
	 * 直立作物的底格上面那格是自己的底格就收；別人的整株在底格算一次；自己長高了的底格由上面那格算，沒長高的回報還沒熟。
	 */
	static Status classify(BlockState state, BlockState below, BlockState above, boolean owned) {
		Block b = state.getBlock();
		if (COLUMN_CROPS.contains(b)) {
			if (below.is(b)) return owned ? Status.RIPE : Status.NONE; // 別人的直立作物已在底格算過
			if (!owned) return Status.OTHERS;
			return above.is(b) ? Status.NONE : Status.UNRIPE;
		}
		if (!plant(state)) return Status.NONE;
		if (!owned) return Status.OTHERS;
		return ripe(state) ? Status.RIPE : Status.UNRIPE;
	}

	/** 耕地作物與地獄疙瘩長到最大年齡、甜莓叢結了果。 */
	static boolean ripe(BlockState state) {
		if (state.getBlock() instanceof CropBlock crop) return crop.isMaxAge(state);
		if (state.is(Blocks.NETHER_WART)) return state.getValue(NetherWartBlock.AGE) == NetherWartBlock.MAX_AGE;
		if (state.is(Blocks.SWEET_BERRY_BUSH)) return state.getValue(SweetBerryBushBlock.AGE) > BERRY_PICKED_AGE;
		return false;
	}

	static Way way(BlockState state) {
		if (COLUMN_CROPS.contains(state.getBlock())) return Way.COLUMN;
		return state.is(Blocks.SWEET_BERRY_BUSH) ? Way.PICK : Way.BREAK;
	}

	/** 收完補種用的物品；不補種的作物回 null。 */
	static Item seedOf(Block crop) {
		if (crop == Blocks.NETHER_WART) return Items.NETHER_WART;
		return FarmTask.SEED_OF.get(crop);
	}

	/** 這格現在的分類：熟了而且是自己種的才是 RIPE。 */
	public static Status status(Agent agent, Level level, BlockPos pos, BlockState state) {
		if (state.is(Blocks.MELON) || state.is(Blocks.PUMPKIN)) return fruitOfOwnStem(agent, level, pos, state) ? Status.RIPE : Status.OTHERS;
		if (!plant(state)) return Status.NONE;
		BlockState below = level.getBlockState(pos.below());
		boolean owned = agent.guard.isOwned(level, onColumn(state, below) ? pos.below() : pos);
		return classify(state, below, level.getBlockState(pos.above()), owned);
	}

	public static boolean harvestable(Agent agent, Level level, BlockPos pos, BlockState state) {
		return status(agent, level, pos, state) == Status.RIPE;
	}

	private static boolean fruitOfOwnStem(Agent agent, Level level, BlockPos pos, BlockState state) {
		Block attachedStem = state.is(Blocks.MELON) ? Blocks.ATTACHED_MELON_STEM : Blocks.ATTACHED_PUMPKIN_STEM;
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

	/**
	 * 撿掉落物撿完了沒：上面整段斷完、等過撿拾延遲而附近沒有掉落物就算撿完，最多等 {@code maxTicks}。
	 */
	static boolean pickupDone(int waitTicks, int maxTicks, boolean columnGone, boolean itemsNear) {
		if (waitTicks >= maxTicks) return true;
		return columnGone && waitTicks > ITEM_PICKUP_DELAY_TICKS && !itemsNear;
	}

	private enum Phase {NEXT, WALK, ACT, BREAKING, PICKING, COLLECT, REPLANT, CONFIRM_REPLANT, DONE}

	private final ClientLevel level;
	private final List<Target> targets;
	private final boolean replant;
	private final FenceRoute route;
	private final Map<String, Integer> harvested = new TreeMap<>();
	private final List<PlantLayout.Cell> skipped = new ArrayList<>();
	private final List<PlantLayout.Cell> unplanted = new ArrayList<>();
	private Phase phase = Phase.NEXT;
	private Phase afterWalk = Phase.ACT;
	private int idx = -1;
	private int doneCount;
	private int replanted;
	private int waitTicks;
	/** 直立作物這次要斷掉的高度(含挖的那格)；撿東西時用來判斷整段斷完沒。 */
	private int columnHeight;
	/** 正在走過去撿的掉落物所在格；掉落物換格才重新尋路。 */
	private BlockPos chasing;
	private Block harvestedCrop;
	private CompletableFuture<OwnershipTracker.Confirmation> replantConfirmation;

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

	/** 田被柵欄圍起來：不挖不放(挖穿柵欄底下或墊方塊翻過柵欄)，只從柵欄門進出。 */
	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		if (route.fenced()) {
			s.allowBreak.value = false;
			s.allowPlace.value = false;
		}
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

	@Override
	public boolean moves() {
		return true;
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

	private void skip(String reason) {
		BlockPos c = cur();
		skipped.add(new PlantLayout.Cell(c.getX(), c.getY(), c.getZ(), reason));
		phase = Phase.NEXT;
	}

	private void walkTo(Minecraft mc, Phase then) {
		resetApproach();
		route.go(mc, new GoalNear(cur(), 2), cur());
		afterWalk = then;
		phase = Phase.WALK;
		waitTicks = 0;
	}

	@Override
	protected void tick(Minecraft mc) {
		if (mc.level != level) {
			fail(blockagent.mcp.ErrorCode.INTERRUPTED, "dimension changed");
			return;
		}
		if (route.busy()) {
			if (route.tick(mc) == PenDoor.Status.BLOCKED) fail(blockagent.mcp.ErrorCode.PATH_BLOCKED, route.failure() + "; " + summary(), route.hint());
			return;
		}
		switch (phase) {
			case NEXT -> {
				if (++idx >= targets.size()) {
					phase = Phase.DONE;
					return;
				}
				waitTicks = 0;
				if (Moves.canReach(mc.player, cur())) phase = Phase.ACT;
				else walkTo(mc, Phase.ACT);
			}
			case WALK -> {
				trackApproach(mc, cur());
				if (Moves.canReach(mc.player, cur())) {
					Bari.stopAll();
					waitTicks = 0;
					if (afterWalk == Phase.COLLECT) startCollect(mc);
					else phase = afterWalk;
				} else if (!Bari.busy() && waitTicks++ > WALK_GIVE_UP_TICKS) {
					skip(UNREACHABLE);
				}
			}
			case ACT -> act(mc);
			case BREAKING -> {
				waitTicks++;
				if (!level.getBlockState(cur()).isAir()) {
					mc.gameMode.continueDestroyBlock(cur(), Moves.faceToward(mc.player, cur()));
					if (waitTicks > BREAK_GIVE_UP_TICKS) {
						mc.gameMode.stopDestroyBlock();
						skip(NOT_BROKEN);
					}
					return;
				}
				startCollect(mc);
			}
			case PICKING -> {
				BlockState st = level.getBlockState(cur());
				if (st.is(Blocks.SWEET_BERRY_BUSH) && st.getValue(SweetBerryBushBlock.AGE) <= BERRY_PICKED_AGE) startCollect(mc);
				else if (++waitTicks > PICK_CONFIRM_TICKS) skip(NOT_PICKED);
			}
			case COLLECT -> {
				waitTicks++;
				if (collected(mc)) finishOne();
				else chaseDrop(mc);
			}
			case REPLANT -> replant(mc);
			case CONFIRM_REPLANT -> {
				if (!replantConfirmation.isDone()) return;
				BlockState confirmed = replantConfirmation.join().state();
				replantConfirmation = null;
				if (confirmed != null && confirmed.is(harvestedCrop)) replanted++;
				else recordUnplanted(CANNOT_REPLANT);
				phase = Phase.NEXT;
			}
			case DONE -> {
				switch (route.leave(mc)) {
					case RUNNING -> {
					}
					case DONE -> done(summary());
					case BLOCKED -> fail(blockagent.mcp.ErrorCode.PATH_BLOCKED, route.failure() + "; " + summary(), route.hint());
				}
			}
		}
	}

	private String summary() {
		Kv kv = Kv.of().put("crops", Kv.counts(harvested)).putIf(replanted > 0, "replanted", replanted)
			.putIf(!skipped.isEmpty(), "skipped", skipped.size());
		PlantLayout.reasons(skipped).forEach(kv::put);
		PlantLayout.reasons(unplanted).forEach(kv::put);
		return kv.add(route.report()).toString();
	}

	private void act(Minecraft mc) {
		BlockPos cur = cur();
		BlockState st = level.getBlockState(cur);
		// 走路或收別格的時候世界可能變了：真的要收之前再問一次
		if (!harvestable(agent, level, cur, st)) {
			skip(CHANGED);
			return;
		}
		harvestedCrop = st.getBlock();
		columnHeight = 1;
		waitTicks = 0;
		if (target().way() == Way.PICK) {
			// 甜莓叢還沒長滿時拿骨粉右鍵會施肥而不是採收(javap 26.3 SweetBerryBushBlock.useItemOn)；
			// 優先拿空手或不是方塊的東西，免得守門員把它當成放置來檢查
			if (!Inv.selectInHand(mc, s -> s.isEmpty() || !s.is(Items.BONE_MEAL) && !(s.getItem() instanceof BlockItem))
				&& !Inv.selectInHand(mc, s -> !s.is(Items.BONE_MEAL))) {
				skip(NOT_PICKED);
				return;
			}
			long mark = agent.guard.blockMark();
			if (!Moves.useOn(mc, cur, Moves.faceToward(mc.player, cur)).consumesAction()) {
				skip(agent.guard.blockedAfter(mark) != null ? PROTECTED : NOT_PICKED);
				return;
			}
			phase = Phase.PICKING;
			return;
		}
		if (target().way() == Way.COLUMN) {
			while (level.getBlockState(cur.above(columnHeight)).is(harvestedCrop)) columnHeight++;
		}
		int tool = Inv.ensureHotbarTool(mc, st);
		if (tool >= 0) mc.player.getInventory().setSelectedSlot(tool);
		if (!mc.gameMode.startDestroyBlock(cur, Moves.faceToward(mc.player, cur))) {
			skip(PROTECTED);
			return;
		}
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		phase = Phase.BREAKING;
	}

	/** 開始撿掉落物：整株挖掉的走到那一格上；直立作物和甜莓叢站到植株旁邊(仙人掌、甜莓叢碰到會受傷)。 */
	private void startCollect(Minecraft mc) {
		waitTicks = 0;
		chasing = null;
		phase = Phase.COLLECT;
		if (target().way() == Way.BREAK) {
			route.go(mc, new GoalNear(cur(), 0), cur());
			return;
		}
		List<Goal> sides = new ArrayList<>();
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockPos side = base().relative(d);
			if (mc.player.blockPosition().equals(side)) return;
			sides.add(new GoalBlock(side));
		}
		route.go(mc, new GoalComposite(sides.toArray(Goal[]::new)), base());
	}

	private boolean collected(Minecraft mc) {
		boolean columnGone = true;
		if (target().way() == Way.COLUMN) {
			for (int i = 0; i < columnHeight && columnGone; i++) columnGone = !level.getBlockState(cur().above(i)).is(harvestedCrop);
		}
		boolean itemsNear = !Sense.now(mc).in(ItemEntity.class, dropArea(), _ -> true).isEmpty();
		return pickupDone(waitTicks, target().way() == Way.BREAK ? BREAK_PICKUP_TICKS : SIDE_PICKUP_MAX_TICKS, columnGone, itemsNear);
	}

	/** 這一株的掉落物會落在哪：植株與四周一格，從底格到斷掉那段的上面一格。 */
	private AABB dropArea() {
		BlockPos b = base();
		return new AABB(b.getX() - 1, b.getY(), b.getZ() - 1, b.getX() + 2, cur().getY() + columnHeight + 1, b.getZ() + 2);
	}

	/**
	 * 過了撿拾延遲還留在附近的掉落物，站在原地撿不到(例如往旁邊彈了一格多)：走到撿得到它的位置。
	 * 不站碰到會受傷的格子(仙人掌旁、甜莓叢裡)，沒有這種位置就留著。一次追最近的一個，它換格才重新尋路；
	 * 落地後還會在同一格裡滑，走到了(或尋路放棄)還沒撿到就照它現在的位置再找一次。彈到柵欄另一邊的從柵欄門繞過去({@link FenceRoute})。
	 */
	private void chaseDrop(Minecraft mc) {
		if (waitTicks <= ITEM_PICKUP_DELAY_TICKS) return;
		ItemEntity nearest = null;
		for (ItemEntity e : Sense.now(mc).in(ItemEntity.class, dropArea(), _ -> true)) {
			if (nearest == null || e.distanceToSqr(mc.player) < nearest.distanceToSqr(mc.player)) nearest = e;
		}
		if (nearest == null || Bari.busy() && nearest.blockPosition().equals(chasing)) return;
		chasing = nearest.blockPosition();
		Goal goal = Moves.pickupGoal(level, nearest, q -> !HazardScan.contactTouches(level, q));
		if (goal != null && !goal.isInGoal(mc.player.blockPosition())) route.go(mc, goal, chasing);
	}

	private void finishOne() {
		Bari.stopAll();
		doneCount++;
		markProgress();
		harvested.merge(target().crop(), 1, Integer::sum);
		phase = replant && seedOf(harvestedCrop) != null ? Phase.REPLANT : Phase.NEXT;
		waitTicks = 0;
	}

	/** 補種：原版放置也要 {@code canSurvive}(耕地作物要耕地與亮度，地獄疙瘩要靈魂沙/靈魂土)。 */
	private void replant(Minecraft mc) {
		BlockPos c = cur();
		Item seed = seedOf(harvestedCrop);
		String why = null;
		if (!harvestedCrop.defaultBlockState().canSurvive(level, c)) why = CANNOT_REPLANT;
		else if (!Inv.selectInHand(mc, s -> s.is(seed))) why = NO_SEED;
		else if (!Moves.useOn(mc, c.below(), Direction.UP).consumesAction()) why = CANNOT_REPLANT;
		if (why != null) {
			recordUnplanted(why);
			phase = Phase.NEXT;
			return;
		}
		replantConfirmation = agent.tracker.confirmPlacement(level, c, harvestedCrop);
		phase = Phase.CONFIRM_REPLANT;
	}

	private void recordUnplanted(String reason) {
		BlockPos c = cur();
		unplanted.add(new PlantLayout.Cell(c.getX(), c.getY(), c.getZ(), reason));
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
		route.stop(mc);
		if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		route.shiftTimers(pausedTicks);
	}

	/**
	 * 反射接手時停下了挖掘和走路，人也可能被帶走(H7)。已經收下去的這格先走回來再撿和補種，
	 * 免得撿東西的時限在遠處就用完(P3-M13)；還沒收下去的從頭來。
	 */
	@Override
	protected void onResume(Minecraft mc) {
		waitTicks = 0;
		if (route.busy()) {
			// 穿過門後會接著走原本要去的地方
			route.resume();
			return;
		}
		if (idx < 0 || idx >= targets.size()) return;
		switch (phase) {
			case ACT, WALK, BREAKING, PICKING, COLLECT -> {
				boolean taken = phase == Phase.COLLECT || phase == Phase.WALK && afterWalk == Phase.COLLECT
					|| phase == Phase.BREAKING && level.getBlockState(cur()).isAir()
					|| phase == Phase.PICKING && !harvestable(agent, level, cur(), level.getBlockState(cur()));
				if (Moves.canReach(mc.player, cur())) {
					if (taken) startCollect(mc);
					else phase = Phase.ACT;
				} else walkTo(mc, taken ? Phase.COLLECT : Phase.ACT);
			}
			case REPLANT -> {
				if (!Moves.canReach(mc.player, cur())) walkTo(mc, Phase.REPLANT);
			}
			default -> {
			}
		}
	}
}
