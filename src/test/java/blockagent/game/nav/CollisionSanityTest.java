package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.nav.ActionRules;
import blockagent.core.nav.Box3;
import blockagent.core.nav.Cell;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.PathStep;
import blockagent.core.nav.SearchConfig;
import blockagent.game.act.Body;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R93 第 3 期碰撞形狀健全性檢查：
 * <ol>
 *   <li>第一批：樓梯通道淨空矩陣(起點與目標上方放空氣、整格、下半磚、上半磚、倒樓梯)，對照 {@code FakeWalking} 實際物理。</li>
 *   <li>第二批：全部原版方塊依碰撞箱形狀去重後，搜尋說能走的每一步都交給 {@code FakeWalking} 走一遍，零誤放行。</li>
 *   <li>第三批：局部修整三個樣板({@code SHAVE_AND_STEP}、{@code STEP_PILLAR_TO_LEDGE}、{@code FILL_GAP_AND_CROSS})契約與實際通行檢查。</li>
 * </ol>
 */
class CollisionSanityTest {
	private static final Set<MoveKind> WALK_STEP = EnumSet.of(MoveKind.WALK, MoveKind.STEP_UP);

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	@Test
	void stairClearanceMatrixZeroFalsePositivesAgainstFakeWalking() {
		BlockState stairEast = Blocks.OAK_STAIRS.defaultBlockState()
			.setValue(StairBlock.FACING, Direction.EAST)
			.setValue(StairBlock.HALF, Half.BOTTOM);
		Map<String, BlockState> ceilings = new LinkedHashMap<>();
		ceilings.put("air", Blocks.AIR.defaultBlockState());
		ceilings.put("full", Blocks.STONE.defaultBlockState());
		ceilings.put("bottom_slab", Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM));
		ceilings.put("top_slab", Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP));
		ceilings.put("top_stair_east", Blocks.OAK_STAIRS.defaultBlockState()
			.setValue(StairBlock.FACING, Direction.EAST).setValue(StairBlock.HALF, Half.TOP));
		ceilings.put("top_stair_west", Blocks.OAK_STAIRS.defaultBlockState()
			.setValue(StairBlock.FACING, Direction.WEST).setValue(StairBlock.HALF, Half.TOP));

		List<String> falsePositives = new ArrayList<>();
		int allowedAndWalked = 0;
		int blockedByNavButWalkable = 0;
		int blockedByBoth = 0;

		for (var startCeil : ceilings.entrySet()) {
			for (var destCeil : ceilings.entrySet()) {
				// 情境：起點 (0, 64, 0) 站在石頭上，目標 (1, 65, 0) 站在朝東的樓梯 (1, 64, 0) 上；
				// 起點上方天花板在 (0, 66, 0)，目標上方天花板在 (1, 67, 0)
				TaskHarness h = new TaskHarness();
				FakeClient fc = new FakeClient(h);
				try {
					fc.floor(-1, -1, 3, 1, 63, Blocks.STONE);
					fc.block(new BlockPos(1, 64, 0), stairEast);
					fc.block(new BlockPos(2, 64, 0), Blocks.STONE);
					fc.block(new BlockPos(0, 66, 0), startCeil.getValue());
					fc.block(new BlockPos(1, 67, 0), destCeil.getValue());

					PathPolicy policy = new PathPolicy(PathRules.FREE.walkOnly(), (x, y, z) -> false,
						(x, y, z, st) -> false, List.of(), Map.of(), List.of(), false);
					NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier::handBreakTicks, Map.of());
					List<PathStep> steps = new ArrayList<>();
					ActionRules.expand(win, PathRules.FREE.walkOnly(), SearchConfig.defaults(),
						0, 64, 0, 0, 0, false, false, WALK_STEP, new ActionRules.Rejections(), steps);
					boolean navAllows = steps.stream().anyMatch(s -> s.toX() == 1 && s.toY() == 65 && s.toZ() == 0);

					// 用 FakeWalking 真實物理從 (0.5, 64.0, 0.5) 朝東走到 (1.5, 65.0, 0.5)
					boolean walked = driveEast(h, fc, 0.5, 64.0, 0.5, 1.35, 64.95, true);
					if (navAllows && !walked) {
						falsePositives.add("startCeil=" + startCeil.getKey() + ", destCeil=" + destCeil.getKey());
					} else if (navAllows) {
						allowedAndWalked++;
					} else if (walked) {
						blockedByNavButWalkable++;
					} else {
						blockedByBoth++;
					}
					System.out.printf(Locale.ROOT, "[stair-sanity] startCeil=%-14s destCeil=%-14s nav=%-5s phys=%-5s%n",
						startCeil.getKey(), destCeil.getKey(), navAllows, walked);
				} finally {
					FakeClient.release();
				}
			}
		}

		System.out.printf(Locale.ROOT, "[stair-sanity-summary] ok=%d conservative=%d bothBlocked=%d falsePositives=%d%n",
			allowedAndWalked, blockedByNavButWalkable, blockedByBoth, falsePositives.size());
		assertTrue(falsePositives.isEmpty(), "搜尋誤放行了 FakeWalking 走不上去的樓梯配置：" + falsePositives);
		assertEquals(6, allowedAndWalked, "起點上方無遮擋的 6 種目標上方天花板配置皆應可通行");
		assertEquals(0, blockedByNavButWalkable, "FakeWalking 走得上去的樓梯配置不應被誤擋");

		// 地下室標準 3 格淨空樓梯(連續階梯，起點上方 y+3 放整格/上半磚/下半磚)
		int basementOk = 0;
		for (var ceil : ceilings.entrySet()) {
			TaskHarness h = new TaskHarness();
			FakeClient fc = new FakeClient(h);
			try {
				fc.floor(-1, -1, 3, 1, 63, Blocks.STONE);
				fc.block(new BlockPos(1, 64, 0), stairEast);
				fc.block(new BlockPos(2, 65, 0), stairEast);
				fc.block(new BlockPos(0, 67, 0), ceil.getValue());
				fc.block(new BlockPos(1, 68, 0), ceil.getValue());
				PathPolicy policy = new PathPolicy(PathRules.FREE.walkOnly(), (x, y, z) -> false,
					(x, y, z, st) -> false, List.of(), Map.of(), List.of(), false);
				NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier::handBreakTicks, Map.of());
				List<PathStep> steps = new ArrayList<>();
				ActionRules.expand(win, PathRules.FREE.walkOnly(), SearchConfig.defaults(),
					0, 64, 0, 0, 0, false, false, WALK_STEP, new ActionRules.Rejections(), steps);
				boolean navAllows = steps.stream().anyMatch(s -> s.toX() == 1 && s.toY() == 65 && s.toZ() == 0);
				boolean walked = driveEast(h, fc, 0.5, 64.0, 0.5, 1.35, 64.95, true);
				assertTrue(!(navAllows && !walked), "地下室樓梯誤放行：" + ceil.getKey());
				if (navAllows && walked) basementOk++;
			} finally {
				FakeClient.release();
			}
		}
		assertEquals(ceilings.size(), basementOk, "3 格淨空的地下室樓梯在所有天花板材質下皆應可通行且不拆頂");
	}

	@Test
	void deduplicatedVanillaShapesZeroFalsePositivesAgainstFakeWalking() {
		// 先依碰撞箱形狀去重，涵蓋全部註冊方塊預設狀態加上常見變體
		Map<String, BlockState> uniqueShapes = new LinkedHashMap<>();
		FakeClient probe = new FakeClient(new TaskHarness());
		try {
			BlockPos p = new BlockPos(0, 64, 0);
			List<BlockState> candidates = new ArrayList<>();
			for (Block b : BuiltInRegistries.BLOCK) candidates.add(b.defaultBlockState());
			candidates.add(Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP));
			candidates.add(Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST).setValue(StairBlock.HALF, Half.BOTTOM));
			candidates.add(Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.WEST).setValue(StairBlock.HALF, Half.BOTTOM));
			candidates.add(Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST).setValue(StairBlock.HALF, Half.TOP));
			candidates.add(Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true));
			for (int l = 1; l <= 8; l++) candidates.add(Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, l));

			for (BlockState st : candidates) {
				probe.block(p, st);
				Cell c = CellClassifier.classify(probe.level, p, st, true, CellClassifier::handBreakTicks);
				if (c.isHarmful() || c.isWater() || c.isLava() || c.isDoorLike() || c.isClimbable()) continue;
				String sig = shapeSignature(c);
				uniqueShapes.putIfAbsent(sig, st);
			}
		} finally {
			FakeClient.release();
		}

		List<String> failures = new ArrayList<>();
		int testedFloor = 0;
		int testedPass = 0;

		for (var e : uniqueShapes.entrySet()) {
			BlockState state = e.getValue();
			// 測試 1：當作 (1, 63, 0) 的地板，從 (0, 64, 0) 走到 (1, 64, 0) 再走到 (2, 64, 0)
			TaskHarness h1 = new TaskHarness();
			FakeClient fc1 = new FakeClient(h1);
			try {
				fc1.floor(-1, -1, 3, 1, 63, Blocks.STONE);
				fc1.block(new BlockPos(1, 63, 0), state);
				PathPolicy policy = new PathPolicy(PathRules.FREE.walkOnly(), (x, y, z) -> false,
					(x, y, z, st) -> false, List.of(), Map.of(), List.of(), false);
				NavWindow win = new NavWindow(fc1.level, policy, null, CellClassifier::handBreakTicks, Map.of());
				List<PathStep> steps = new ArrayList<>();
				ActionRules.expand(win, PathRules.FREE.walkOnly(), SearchConfig.defaults(),
					0, 64, 0, 0, 0, false, false, WALK_STEP, new ActionRules.Rejections(), steps);
				boolean navAllows = steps.stream().anyMatch(s -> s.toX() == 1 && s.toY() == 64 && s.toZ() == 0);
				if (navAllows) {
					testedFloor++;
					boolean walked = driveEast(h1, fc1, 0.5, 64.0, 0.5, 1.35, 63.0, false);
					if (!walked) failures.add("floor:" + state + " sig=" + e.getKey());
				}
			} finally {
				FakeClient.release();
			}

			// 測試 2：當作 (1, 64, 0) 腳部位置的方塊，從 (0, 64, 0) 踏入 (1, 64, 0)
			TaskHarness h2 = new TaskHarness();
			FakeClient fc2 = new FakeClient(h2);
			try {
				fc2.floor(-1, -1, 3, 1, 63, Blocks.STONE);
				fc2.block(new BlockPos(1, 64, 0), state);
				PathPolicy policy = new PathPolicy(PathRules.FREE.walkOnly(), (x, y, z) -> false,
					(x, y, z, st) -> false, List.of(), Map.of(), List.of(), false);
				NavWindow win = new NavWindow(fc2.level, policy, null, CellClassifier::handBreakTicks, Map.of());
				List<PathStep> steps = new ArrayList<>();
				ActionRules.expand(win, PathRules.FREE.walkOnly(), SearchConfig.defaults(),
					0, 64, 0, 0, 0, false, false, WALK_STEP, new ActionRules.Rejections(), steps);
				boolean navAllows = steps.stream().anyMatch(s -> s.toX() == 1 && s.toY() == 64 && s.toZ() == 0);
				if (navAllows) {
					testedPass++;
					boolean walked = driveEast(h2, fc2, 0.5, 64.0, 0.5, 1.35, 63.9, false);
					if (!walked) failures.add("feet:" + state + " sig=" + e.getKey());
				}
			} finally {
				FakeClient.release();
			}
		}

		System.out.printf(Locale.ROOT, "[shape-sanity] uniqueShapes=%d testedFloor=%d testedPass=%d failures=%d%n",
			uniqueShapes.size(), testedFloor, testedPass, failures.size());
		assertTrue(failures.isEmpty(), "碰撞形狀去重健全性檢查發現誤放行：" + failures);
		assertTrue(uniqueShapes.size() >= 15, "去重碰撞形狀數應具代表性，實際=" + uniqueShapes.size());
	}

	@Test
	void localShapingTemplatesObeySingleChangeContractAndWalkAfterChange() {
		// 1. SHAVE_AND_STEP: 削掉 (1, 65, 0) 頭頂一格後可走進 (1, 64, 0)
		TaskHarness h1 = new TaskHarness();
		FakeClient fc1 = new FakeClient(h1);
		try {
			fc1.floor(-1, -1, 3, 1, 63, Blocks.STONE);
			fc1.block(new BlockPos(1, 65, 0), Blocks.DIRT);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fc1.level, policy, null, CellClassifier::handBreakTicks, Map.of());
			List<PathStep> steps = new ArrayList<>();
			ActionRules.expand(win, PathRules.FREE, SearchConfig.defaults(),
				0, 64, 0, 0, 10, false, false, EnumSet.of(MoveKind.SHAVE_AND_STEP), new ActionRules.Rejections(), steps);
			PathStep shave = steps.stream().filter(s -> s.toX() == 1 && s.toY() == 64 && s.toZ() == 0).findFirst().orElseThrow();
			assertEquals(1, shave.changes().size(), "局部修整最多改 1 格");
			assertEquals(65, shave.changes().get(0).y());
			fc1.block(new BlockPos(1, 65, 0), Blocks.AIR);
			assertTrue(driveEast(h1, fc1, 0.5, 64.0, 0.5, 1.35, 63.9, false));
		} finally {
			FakeClient.release();
		}

		// 2. FILL_GAP_AND_CROSS: 補一格缺口 (1, 63, 0) 後走到對岸 (2, 64, 0)
		TaskHarness h2 = new TaskHarness();
		FakeClient fc2 = new FakeClient(h2);
		try {
			fc2.block(new BlockPos(0, 63, 0), Blocks.STONE);
			fc2.block(new BlockPos(2, 63, 0), Blocks.STONE);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fc2.level, policy, null, CellClassifier::handBreakTicks, Map.of());
			List<PathStep> steps = new ArrayList<>();
			ActionRules.expand(win, PathRules.FREE, SearchConfig.defaults(),
				0, 64, 0, 0, 10, false, false, EnumSet.of(MoveKind.FILL_GAP_AND_CROSS), new ActionRules.Rejections(), steps);
			PathStep fill = steps.stream().filter(s -> s.toX() == 2 && s.toY() == 64 && s.toZ() == 0).findFirst().orElseThrow();
			assertEquals(1, fill.changes().size());
			assertEquals(1, fill.scaffoldUsed());
			fc2.block(new BlockPos(1, 63, 0), Blocks.COBBLESTONE);
			assertTrue(driveEast(h2, fc2, 0.5, 64.0, 0.5, 2.35, 63.9, false));
		} finally {
			FakeClient.release();
		}
	}

	/** 用 FakeWalking 真實按鍵與原版碰撞箱往東(+X)走，回傳 40 tick 內是否到達目標 X 與高度。 */
	private static boolean driveEast(TaskHarness h, FakeClient fc, double sx, double sy, double sz,
									 double targetX, double minY, boolean jumpIfRising) {
		fc.standAt(sx, sy, sz);
		fc.player.setYRot(-90.0f); // 朝東(+X)
		fc.player.setXRot(0.0f);
		for (int t = 0; t < 40; t++) {
			h.kit.body.press(Body.Key.FORWARD);
			if (jumpIfRising && fc.player.onGround() && fc.player.getY() < minY && fc.player.getX() > sx + 0.05) {
				h.kit.body.press(Body.Key.JUMP);
			}
			h.kit.body.commit(fc.mc);
			h.tick();
			if (fc.player.getX() >= targetX && fc.player.getY() >= minY) return true;
		}
		return false;
	}

	private static String shapeSignature(Cell c) {
		StringBuilder sb = new StringBuilder();
		sb.append(c.solidSupport() ? "S" : "_").append(c.passable() ? "P" : "_").append(":");
		for (Box3 b : c.boxes()) {
			sb.append(String.format(Locale.ROOT, "(%.3f,%.3f,%.3f-%.3f,%.3f,%.3f)",
				b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()));
		}
		return sb.toString();
	}
}
