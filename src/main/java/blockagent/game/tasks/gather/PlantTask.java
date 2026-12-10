package blockagent.game.tasks.gather;


import blockagent.core.world.CropFacts;
import blockagent.game.scan.Crops;
import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import blockagent.core.world.PlantLayout;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Inv;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.tools.Tools;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * plant：在範圍內批次種不需要耕地的植物(樹苗、甘蔗、竹子、地獄疙瘩、甜莓、仙人掌)。
 * 開工前逐欄找地面、用原版 {@code canSurvive} 判斷種不種得活，種的時候對地面頂面按右鍵，等伺服器確認才算數。
 * 放置一樣經過 {@code useItemOn} 的守門員檢查(docs/SPEC.md §2.3)，種下的植物記成自己的。
 */
public final class PlantTask extends Task {
	/** 間距上限：樹場常見間距 2–5 格，16 格已是一個區塊寬，更稀疏的種法分次呼叫比較好排(經驗值)。 */
	public static final int MAX_SPACING = 16;
	/** 走不到的格子等這麼久就略過：Baritone 停下後 2 秒，同 till_and_plant(經驗值)。 */
	private static final int WALK_GIVE_UP_TICKS = 40;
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

	private enum Phase {NEXT, WALK, ACT, STEP_ASIDE, CONFIRM, DONE}

	private final ClientLevel level;
	private final Item item;
	private final Block block;
	private final List<BlockPos> cells;
	private final List<PlantLayout.Cell> skipped = new ArrayList<>();
	private Phase phase = Phase.NEXT;
	private int idx = -1;
	private int planted;
	private int waitTicks;
	private boolean steppedAside;
	private CompletableFuture<OwnershipTracker.Confirmation> confirm;

	public PlantTask(Agent agent, ClientLevel level, Item item, List<BlockPos> cells) {
		super(agent, "plant");
		this.level = level;
		this.item = item;
		this.block = Crops.sprout(Crops.ofPlantItem(item));
		this.cells = List.copyOf(cells);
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
	public boolean moves() {
		return true;
	}

	private BlockPos cell() {
		return cells.get(idx);
	}

	private void skip(String reason) {
		BlockPos c = cell();
		skipped.add(new PlantLayout.Cell(c.getX(), c.getY(), c.getZ(), reason));
		phase = Phase.NEXT;
	}

	private void approach() {
		resetApproach();
		path(new GoalNear(cell().below(), 2));
		phase = Phase.WALK;
		waitTicks = 0;
	}

	@Override
	protected void tick(Minecraft mc) {
		if (mc.level != level) {
			fail(ErrorCode.INTERRUPTED, "dimension changed");
			return;
		}
		switch (phase) {
			case NEXT -> {
				if (++idx >= cells.size()) {
					phase = Phase.DONE;
					return;
				}
				steppedAside = false;
				waitTicks = 0;
				if (Moves.canReach(mc.player, cell().below())) phase = Phase.ACT;
				else approach();
			}
			case WALK -> {
				trackApproach(mc, cell().below());
				if (Moves.canReach(mc.player, cell().below())) {
					Bari.stopAll();
					phase = Phase.ACT;
				} else if (!Bari.busy() && waitTicks++ > WALK_GIVE_UP_TICKS) {
					skip(UNREACHABLE);
				}
			}
			case ACT -> act(mc);
			case STEP_ASIDE -> {
				// Baritone 下一 tick 才開始走：至少等 2 tick 再看它停了沒
				if (!Bari.busy() && waitTicks > 1 || ++waitTicks > STEP_ASIDE_MAX_TICKS) {
					Bari.stopAll();
					if (Moves.canReach(mc.player, cell().below())) phase = Phase.ACT;
					else skip(UNREACHABLE);
				}
			}
			case CONFIRM -> {
				if (!confirm.isDone()) return;
				BlockState st = confirm.join().state();
				if (st != null && st.is(block)) {
					planted++;
					markProgress();
					phase = Phase.NEXT;
				} else skip(NOT_PLANTED);
			}
			case DONE -> {
				Kv kv = Kv.of().putIf(!skipped.isEmpty(), "skipped", skipped.size());
				PlantLayout.reasons(skipped).forEach(kv::put);
				done(kv.toString());
			}
		}
	}

	private void act(Minecraft mc) {
		BlockPos cell = cell();
		// 等走路或其他格子的時候世界可能變了：真的要種之前再問一次
		String why = check(agent, level, item, cell);
		if (why != null) {
			skip(why);
			return;
		}
		BlockState plant = block.defaultBlockState();
		if (!plant.getCollisionShape(level, cell).isEmpty() && Tools.entityBlocksPlacement(mc, cell, plant)) {
			if (steppedAside) {
				skip(BLOCKED_BY_ENTITY);
				return;
			}
			steppedAside = true;
			path(new GoalRunAway(STEP_ASIDE_DISTANCE, cell));
			phase = Phase.STEP_ASIDE;
			waitTicks = 0;
			return;
		}
		if (!Inv.selectInHand(mc, s -> s.is(item))) {
			fail(ErrorCode.MISSING_MATERIALS, "ran out of " + Inv.id(item));
			return;
		}
		long mark = agent.guard.blockMark();
		if (!Moves.useOn(mc, cell.below(), Direction.UP).consumesAction()) {
			skip(agent.guard.blockedAfter(mark) != null ? PROTECTED : NOT_PLANTED);
			return;
		}
		confirm = agent.tracker.confirmPlacement(level, cell, block);
		phase = Phase.CONFIRM;
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
	}

	/** 反射接手時可能被帶走或換了手上的東西：還沒點下去的這一格從頭來(同 till_and_plant)。 */
	@Override
	protected void onResume(Minecraft mc) {
		waitTicks = 0;
		if (idx < 0 || idx >= cells.size()) return;
		if (phase == Phase.ACT || phase == Phase.WALK || phase == Phase.STEP_ASIDE) {
			if (Moves.canReach(mc.player, cell().below())) phase = Phase.ACT;
			else approach();
		}
	}
}
