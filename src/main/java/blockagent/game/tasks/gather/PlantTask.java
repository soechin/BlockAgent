package blockagent.game.tasks.gather;


import blockagent.game.world.TaskPolicy;
import blockagent.game.step.WalkTo;
import blockagent.game.step.Steps;
import blockagent.game.step.Step;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.game.scan.Reach;
import blockagent.core.result.Outcome;
import blockagent.game.act.PlaceBlock;
import blockagent.game.Fmt;
import blockagent.core.world.CropFacts;
import blockagent.game.scan.Crops;
import blockagent.game.tasks.Task;
import blockagent.core.world.PlantLayout;
import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.tools.Tools;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

/**
 * plant：在範圍內批次種不需要耕地的植物(樹苗、甘蔗、竹子、地獄疙瘩、甜莓、仙人掌)。
 * 開工前逐欄找地面、用原版 {@code canSurvive} 判斷種不種得活，種的時候對地面頂面按右鍵，等伺服器確認才算數。
 * 放置一樣經過 {@code useItemOn} 的守門員檢查(docs/SPEC.md §2.3)，種下的植物記成自己的。
 * 走不到的格子在尋路停下 2 秒後略過({@code WalkTo})。
 */
public final class PlantTask extends Task {
	/** 間距上限：樹場常見間距 2–5 格，16 格已是一個區塊寬，更稀疏的種法分次呼叫比較好排(經驗值)。 */
	public static final int MAX_SPACING = 16;
	/** 自己站在要種仙人掌的格子上時往外讓開的距離：離開那一格又仍在 4.5 格觸及範圍內(幾何推導)。 */
	private static final double STEP_ASIDE_DISTANCE = 2;
	/** 讓開最多等這麼久(同走不到的放棄時間)。 */
	private static final int STEP_ASIDE_MAX_TICKS = 40;

	// 略過原因(回報給 AI 的鍵名)
	static final String NO_GROUND = "no_ground";
	static final String UNLOADED = "unloaded";
	static final String OCCUPIED = "occupied";
	static final String PROTECTED = "protected";
	static final String WRONG_GROUND = "wrong_ground";
	static final String NO_WATER = "no_water";
	static final String BLOCKED_SIDES = "blocked_sides";
	static final String UNREACHABLE = "unreachable";
	static final String BLOCKED_BY_ENTITY = "blocked_by_entity";
	static final String NOT_PLANTED = "not_planted";

	/** plant 能種的物品 ID，照 {@code CropTable} 的順序。 */
	public static List<String> itemIds() {
		return Crops.groundPlantItems().stream().map(i -> BuiltInRegistries.ITEM.getKey(i).getPath()).toList();
	}

	/** {@code canSurvive} 不過時的原因：地面種類對了但缺水或四面被擋，否則是地面不對。 */
	static String unsurvivableReason(CropFacts crop, BlockState ground) {
		if (!Crops.groundSupports(crop, ground)) return WRONG_GROUND;
		return crop.needs() == CropFacts.Needs.WATER_BESIDE ? NO_WATER : BLOCKED_SIDES;
	}

	/** 植物那格要是空氣，或是可以蓋掉、沒有液體的方塊(短草、枯灌木)。 */
	static boolean roomFor(BlockState cell) {
		return cell.isAir() || cell.canBeReplaced() && cell.getFluidState().isEmpty();
	}

	/** 開工前的規劃：區域裡每個格點檢查種不種得下去。y 範圍是地面方塊的高度，每欄取範圍內最高的地面。 */
	public static PlantLayout.Result survey(Agent agent, ClientLevel level, Item item, BlockPos c1, BlockPos c2, int spacing, boolean group) {
		int minY = Math.min(c1.getY(), c2.getY()), maxY = Math.max(c1.getY(), c2.getY());
		return PlantLayout.layout(Math.min(c1.getX(), c2.getX()), Math.min(c1.getZ(), c2.getZ()),
			Math.max(c1.getX(), c2.getX()), Math.max(c1.getZ(), c2.getZ()), spacing, group,
			(x, z) -> probe(agent, level, item, x, z, minY, maxY));
	}

	private static PlantLayout.Cell probe(Agent agent, ClientLevel level, Item item, int x, int z, int minY, int maxY) {
		if (!level.isLoaded(new BlockPos(x, maxY, z))) return new PlantLayout.Cell(x, maxY + 1, z, UNLOADED);
		for (int y = maxY; y >= minY; y--) {
			BlockPos ground = new BlockPos(x, y, z);
			BlockState st = level.getBlockState(ground);
			if (roomFor(st)) continue;
			if (Crops.alreadyPlanted(Crops.ofPlantItem(item), st)) return new PlantLayout.Cell(x, y, z, PlantLayout.ALREADY_PLANTED);
			// 花、樹苗、火把這類沒有碰撞又不能蓋掉的東西佔著位置，不是地面
			if (st.getCollisionShape(level, ground).isEmpty() && st.getFluidState().isEmpty()) return new PlantLayout.Cell(x, y, z, OCCUPIED);
			return new PlantLayout.Cell(x, y + 1, z, check(agent, level, item, ground.above()));
		}
		return new PlantLayout.Cell(x, minY + 1, z, NO_GROUND);
	}

	/** 這一格現在種不種得下去；null 表示可以。開工前和真的要種之前都問這裡。 */
	static String check(Agent agent, ClientLevel level, Item item, BlockPos cell) {
		BlockState ground = level.getBlockState(cell.below());
		CropFacts crop = Crops.ofPlantItem(item);
		if (Crops.alreadyPlanted(crop, level.getBlockState(cell))) return PlantLayout.ALREADY_PLANTED;
		if (!roomFor(level.getBlockState(cell))) return OCCUPIED;
		if (!agent.guard.canPlaceInto(level, cell).allowed()) return PROTECTED;
		if (!Crops.sprout(crop).defaultBlockState().canSurvive(level, cell)) return unsurvivableReason(crop, ground);
		return null;
	}

	private final ClientLevel level;
	private final Item item;
	private final Block block;
	private final List<BlockPos> cells;
	private final List<PlantLayout.Cell> skipped = new ArrayList<>();
	/** 輪到第幾格；種好或略過才往下一格。 */
	private int idx;
	private int planted;
	/** 已經點下去的那一格的序號；被打斷後回來，那一格長出植物就算種好。 */
	private int sentIdx = -1;

	public PlantTask(Agent agent, ClientLevel level, Item item, List<BlockPos> cells) {
		super(agent, "plant");
		this.level = level;
		this.item = item;
		this.block = Crops.sprout(Crops.ofPlantItem(item));
		this.cells = List.copyOf(cells);
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot();
	}

	@Override
	public String describe() {
		return "種 " + name(item);
	}

	@Override
	public Progress hudProgress() {
		return new Progress(planted, cells.size());
	}

	@Override
	public String progress() {
		return Kv.of().put("item", Inv.id(item)).put("planted", planted + "/" + cells.size()).toString();
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"),
			Steps.loop(this::nextCell));
	}

	@Override
	protected String result(Minecraft mc) {
		Kv kv = Kv.of().putIf(!skipped.isEmpty(), "skipped", skipped.size());
		PlantLayout.reasons(skipped).forEach(kv::put);
		return kv.toString();
	}

	/** 一格一輪：走到搆得到、讓開、種下去。這一格種不成就記下原因換下一格；種子用完則整個任務失敗。 */
	private Step nextCell() {
		if (idx < cells.size() && sentIdx == idx && PlantLayout.ALREADY_PLANTED.equals(check(agent, level, item, cells.get(idx)))) plantedOne();
		if (idx >= cells.size()) return null;
		BlockPos cell = cells.get(idx);
		BlockPos ground = cell.below();
		Step round = Steps.seq(
			WalkTo.toward(this, Goals.near(ground, 2), ground, mc -> Reach.canReach(mc.player, ground), _ -> cannot(UNREACHABLE)),
			Steps.defer(() -> stepAside(cell)),
			Steps.defer(() -> put(cell)));
		return Steps.mapFailure(round, this::skipCell);
	}

	private void plantedOne() {
		planted++;
		idx++;
		markProgress();
	}

	private static Outcome cannot(String reason) {
		return Outcome.changed(ErrorCode.INVALID_ARGUMENT, reason);
	}

	private Outcome skipCell(Outcome failure) {
		if (failure.kind() == Outcome.Kind.UNMET) return failure;
		BlockPos c = cells.get(idx);
		skipped.add(new PlantLayout.Cell(c.getX(), c.getY(), c.getZ(), failure.reason()));
		idx++;
		return Outcome.OK;
	}

	/** 種下去的方塊有碰撞(仙人掌)而有生物站在那一格上。 */
	private boolean occupied(Minecraft mc, BlockPos cell) {
		BlockState plant = block.defaultBlockState();
		return !plant.getCollisionShape(level, cell).isEmpty() && Tools.entityBlocksPlacement(mc, cell, plant);
	}

	/** 自己站在要種的那一格上時先往外讓開；讓開以後還有東西擋著，由 {@link #put} 略過這一格。 */
	private Step stepAside(BlockPos cell) {
		Minecraft mc = Minecraft.getInstance();
		// 等走路或其他格子的時候世界可能變了：真的要種之前再問一次
		String why = check(agent, level, item, cell);
		if (why != null) return Steps.result(cannot(why));
		if (!occupied(mc, cell)) return null;
		Goal aside = Goals.away(STEP_ASIDE_DISTANCE, cell);
		Step walk = WalkTo.toward(this, aside, cell, m -> Goals.reached(aside, m.player.blockPosition()), _ -> Outcome.OK);
		return Steps.within(STEP_ASIDE_MAX_TICKS, walk, _ -> Outcome.OK);
	}

	private Step put(BlockPos cell) {
		Minecraft mc = Minecraft.getInstance();
		String why = check(agent, level, item, cell);
		if (why != null) return Steps.result(cannot(why));
		if (occupied(mc, cell)) return Steps.result(cannot(BLOCKED_BY_ENTITY));
		if (!Reach.canReach(mc.player, cell.below())) return Steps.result(cannot(UNREACHABLE));
		PlaceBlock place = new PlaceBlock(agent.guard, agent.tracker, agent.hands, cell, s -> s.is(item))
			.failing(ErrorCode.MISSING_MATERIALS, "ran out of " + Inv.id(item), "could not plant at " + Fmt.pos(cell));
		return Steps.seq(
			Steps.run(_ -> sentIdx = idx),
			// 種子用完照實回報；其他種不成的原因記下來換下一格
			Steps.mapFailure(Steps.perform(place), o -> o.kind() == Outcome.Kind.UNMET ? o
				: cannot(o.kind() == Outcome.Kind.REFUSED ? PROTECTED : NOT_PLANTED)),
			Steps.run(_ -> plantedOne()));
	}
}
