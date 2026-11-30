package blockagent.testkit;

import blockagent.core.EndPortalPlanner;
import blockagent.core.EyeTrack;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * T20：生存進程的終界階段(docs/SPEC.md S4.2k、S4.2m)。原版地形世界(要有要塞，超平坦沒有)：
 * 丟終界之眼回報方向 → 走到 side 再丟一次交叉出 est → 地獄裡丟不出去也不扣眼睛 →
 * 門框旁 portal build 拒絕 → 眼睛不夠 fill 回缺料 → fill 嵌滿亮門 → portal enter 進終界。
 * 只跑這個：{@code ./gradlew runClientGameTest -PtestOnly=EndGameTest}
 */
@SuppressWarnings("UnstableApiUsage")
public class EndGameTest implements FabricClientGameTest {
	private static final String SEED = "blockagent-end-1";
	/** T20(b) 丟眼起點離要塞的距離，比照實際遊玩。 */
	private static final int EYE_TEST_DIST = 1800;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		if (TestKit.skip("EndGameTest")) return;
		try (TestSingleplayerContext sp = ctx.worldBuilder()
			.adjustSettings(creator -> {
				Holder<WorldPreset> normal = creator.getSettings().worldgenLoadContext()
					.lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(WorldPresets.NORMAL);
				creator.setWorldType(new WorldCreationUiState.WorldTypeEntry(normal));
				creator.setSeed(SEED);
				// Fabric 的測試世界預設關掉結構生成(TestWorldBuilderImpl 呼叫 setGenerateStructures(false))，沒有要塞眼睛丟不出去
				creator.setGenerateStructures(true);
			})
			.create()) {
			TestKit k = new TestKit(ctx, sp);
			k.cmd("difficulty peaceful");
			BlockPos c = surface(k, k.myPos().getX(), k.myPos().getZ());
			k.flatArena(c, 14);
			k.start();
			if (TestKit.runCase("eye")) throwEyes(k, c);
			if (TestKit.runCase("nether_eye")) netherEye(k, c);
			if (TestKit.runCase("portal")) fillAndEnter(k, c);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private static BlockPos surface(TestKit k, int x, int z) {
		// 還沒生成的區塊 getHeight 會回最低高度，先把區塊生成出來
		return k.server.computeOnServer(s -> {
			s.overworld().getChunk(x >> 4, z >> 4);
			return new BlockPos(x, s.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
		});
	}

	/** 背景任務的工具：一直讀事件到結束。 */
	private static String finish(TestKit k, McpTestClient.Result r, int maxSec) {
		check(r.ok(), "任務啟動失敗：" + r.text());
		StringBuilder all = new StringBuilder(r.text());
		if (!r.text().contains("WAIT task_running")) return all.toString();
		long deadline = System.currentTimeMillis() + maxSec * 1000L;
		while (System.currentTimeMillis() < deadline && all.indexOf("task_done:") < 0 && all.indexOf("task_failed:") < 0) {
			all.append('\n').append(k.ai.call(k.ctx, "wait_events", args("max_wait_sec", 2)).text());
		}
		return all.toString();
	}

	private static String field(String text, String key) {
		Matcher m = Pattern.compile("\\b" + key + "=([^ \\n]+)").matcher(text);
		return m.find() ? m.group(1) : null;
	}

	private static int eyes(TestKit k) {
		return k.ctx.computeOnClient(mc -> mc.player.getInventory().countItem(Items.ENDER_EYE));
	}

	/** T20(a)(b)：方向和伺服器的要塞定位一致；第二次在 side 丟，交叉出的 est 落在要塞附近。 */
	private void throwEyes(TestKit k, BlockPos spawn) {
		BlockPos far = k.server.computeOnServer(s -> s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, spawn, 100, false));
		check(far != null, "T20 測試世界應有要塞");
		// 實際遊玩時要塞常在 1500–2500 格外(2026-11-30 試玩約 1850 格，舊的 5° 門檻交叉不出來)，從約 1800 格外開始丟。
		// 起點和 side 都要指向同一座要塞，不然測的是換要塞；沿著要塞四周找一個這樣的起點
		BlockPos c = null;
		for (int i = 0; i < 16 && c == null; i++) {
			double ang = Math.toRadians(i * 22.5);
			int cx = (int) Math.round(far.getX() + Math.sin(ang) * EYE_TEST_DIST), cz = (int) Math.round(far.getZ() - Math.cos(ang) * EYE_TEST_DIST);
			int[] sd = EyeTrack.side(new EyeTrack.Throw(cx, cz, EyeTrack.bearing(cx, cz, far.getX(), far.getZ())), EyeTrack.SIDE_DIST);
			boolean same = k.server.computeOnServer(s -> far.equals(s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, new BlockPos(cx, 64, cz), 100, false))
				&& far.equals(s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, new BlockPos(sd[0], 64, sd[1]), 100, false)));
			if (same) c = surface(k, cx, cz);
		}
		check(c != null, "T20 找不到起點和 side 都指向同一座要塞的地方：要塞=" + far.toShortString());
		BlockPos start = c;
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(40);
		k.flatArena(c, 14);
		BlockPos stronghold = k.server.computeOnServer(s -> s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, start, 100, false));
		double dist = Math.hypot(stronghold.getX() - c.getX(), stronghold.getZ() - c.getZ());
		k.clearInventory();
		k.give("minecraft:ender_eye", 4);
		String r = finish(k, k.ai.call(k.ctx, "use_item", args("item", "ender_eye")), 30);
		check(r.contains("task_done:") && r.contains("outcome="), "T20(a) 丟出去應回報結果：" + r);
		String bearing = field(r, "bearing");
		String side = field(r, "side");
		check(bearing != null && side != null && r.contains("dove=false"), "T20(a) 應有方向與 side：" + r);
		double expected = EyeTrack.bearing(c.getX(), c.getZ(), stronghold.getX(), stronghold.getZ());
		double diff = Math.abs(((Integer.parseInt(bearing) - expected) % 360 + 540) % 360 - 180);
		check(diff <= 3, "T20(a) 方向應指向要塞：bearing=" + bearing + " 應約 " + Math.round(expected) + " " + r);
		System.out.println("[ok] T20(a) 丟眼回報方向 " + bearing + "°，outcome=" + field(r, "outcome"));

		String[] xz = side.split(",");
		BlockPos s2 = surface(k, Integer.parseInt(xz[0]), Integer.parseInt(xz[1]));
		k.cmd("tp @p " + TestKit.pos(s2));
		k.ctx.waitTicks(40);
		k.flatArena(s2, 14);
		k.ctx.waitTicks(20);
		String r2 = finish(k, k.ai.call(k.ctx, "use_item", args("item", "ender_eye")), 30);
		String est = field(r2, "est");
		check(est != null && field(r2, "est_nether") != null && r2.contains("memory_write"), "T20(b) 第二次應交叉出 est：" + r2);
		String[] e = est.split(",");
		double off = Math.hypot(Integer.parseInt(e[0]) - stronghold.getX(), Integer.parseInt(e[1]) - stronghold.getZ());
		System.out.println("[data] T20(b) 距離 " + Math.round(dist) + " 格，est=" + est + " 要塞=" + stronghold.toShortString() + " 差 " + Math.round(off) + " 格");
		check(off <= dist * 0.05, "T20(b) est 應落在要塞附近(距離的 5% 內)：est=" + est + " 要塞=" + stronghold.toShortString() + " 差 " + Math.round(off));
		System.out.println("[ok] T20(b) 兩次交叉估出要塞，距離 " + Math.round(dist) + " 格，誤差 " + Math.round(off) + " 格");
		k.cmd("tp @p " + TestKit.pos(spawn));
		k.ctx.waitTicks(40);
	}

	/** T20(c)：地獄沒有要塞，原版不丟也不扣眼睛，回 NOT_FOUND。 */
	private void netherEye(TestKit k, BlockPos c) {
		k.clearInventory();
		k.give("minecraft:ender_eye", 1);
		k.onServer(s -> {
			var nether = s.getLevel(Level.NETHER);
			for (BlockPos p : BlockPos.betweenClosed(-3, 86, -3, 3, 91, 3)) {
				boolean shell = Math.abs(p.getX()) == 3 || Math.abs(p.getZ()) == 3 || p.getY() == 86 || p.getY() == 91;
				nether.setBlock(p, (shell ? Blocks.NETHERRACK : Blocks.AIR).defaultBlockState(), 3, 512);
			}
		});
		k.cmd("execute in minecraft:the_nether run tp @p 0.5 87 0.5");
		check(k.waitUntil(100, mc -> mc.level.dimension().equals(Level.NETHER)), "T20(c) 應到地獄");
		k.ctx.waitTicks(10);
		String r = finish(k, k.ai.call(k.ctx, "use_item", args("item", "ender_eye")), 15);
		check(r.contains("task_failed:") && r.contains("NOT_FOUND"), "T20(c) 地獄丟眼睛應 NOT_FOUND：" + r);
		k.ctx.waitTicks(10);
		check(eyes(k) == 1, "T20(c) 眼睛不該被扣");
		System.out.println("[ok] T20(c) 地獄丟不出去、不扣眼睛");
		k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(c));
		check(k.waitUntil(100, mc -> mc.level.dimension().equals(Level.OVERWORLD)), "T20(c) 應回主世界");
	}

	/** T20(d)–(g)：門框旁 build 拒絕；缺眼睛回缺料；fill 嵌滿亮門；enter 進終界。 */
	private void fillAndEnter(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(20);
		BlockPos center = c.offset(5, 0, 0);
		// 原版門框朝內：北排朝南、南排朝北、西排朝東、東排朝西；先放 3 顆眼睛
		int i = 0;
		for (var cell : EndPortalPlanner.ring(center.getX(), center.getY(), center.getZ())) {
			BlockPos p = new BlockPos(cell.x(), cell.y(), cell.z());
			Direction f = cell.z() == center.getZ() - 2 ? Direction.SOUTH : cell.z() == center.getZ() + 2 ? Direction.NORTH
				: cell.x() == center.getX() - 2 ? Direction.EAST : Direction.WEST;
			k.setBlock(p, Blocks.END_PORTAL_FRAME.defaultBlockState().setValue(EndPortalFrameBlock.FACING, f)
				.setValue(EndPortalFrameBlock.HAS_EYE, i++ < 3));
		}
		k.ctx.waitTicks(5);
		k.clearInventory();
		k.give("minecraft:obsidian", 10);
		k.give("minecraft:cobblestone", 4);
		k.give("minecraft:flint_and_steel", 1);
		k.expectError(k.ai.call(k.ctx, "portal", args("action", "build")), "INVALID_ARGUMENT", "T20(d) 門框旁 build 不該蓋地獄門");
		k.give("minecraft:ender_eye", 8);
		k.expectError(k.ai.call(k.ctx, "portal", args("action", "fill")), "MISSING_MATERIALS", "T20(e) 9 個空門框只有 8 顆眼睛");
		k.give("minecraft:ender_eye", 1);
		String r = finish(k, k.ai.call(k.ctx, "portal", args("action", "fill", "wait_sec", 60)), 90);
		check(r.contains("lit=true") && r.contains("eyes=12/12"), "T20(f) 應嵌滿並亮門：" + r);
		check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(center).is(Blocks.END_PORTAL)), "T20(f) 門心應是終界門");
		check(eyes(k) == 0, "T20(f) 9 顆眼睛都用掉");
		String s = k.ai.call(k.ctx, "get_surroundings", args()).text();
		check(s.contains("end_portal_frame") && s.contains("eyes=12/12"), "T20(f) 周圍環境應列出門框與眼睛數：" + s);
		System.out.println("[ok] T20(d)(e)(f) build 防呆、缺眼缺料、fill 亮門");

		String e = finish(k, k.ai.call(k.ctx, "portal", args("action", "enter", "wait_sec", 40)), 60);
		check(e.contains("dim=the_end") && e.contains("from=overworld"), "T20(g) 應進入終界：" + e);
		check(k.waitUntil(100, mc -> mc.level.dimension().equals(Level.END)), "T20(g) 客戶端應在終界");
		System.out.println("[ok] T20(g) 走進終界門到終界");
	}
}
