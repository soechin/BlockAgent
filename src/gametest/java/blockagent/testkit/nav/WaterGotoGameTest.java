package blockagent.testkit.nav;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.StuckPolicy;
import blockagent.game.tasks.Task;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;


import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.gotoArgs;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.untilDone;
import static blockagent.testkit.Fixtures.teleport;

/**
 * 水邊與水裡的移動：從水裡上岸、困在水坑裡、順著水流靠近、在深水上漂著起步、unstuck，以及上下船。
 */
@SuppressWarnings("UnstableApiUsage")
public class WaterGotoGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "WaterGotoGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("mount_and_dismount_boat", this::mountAndDismountBoat);
			arena.test("goto_from_floating_on_deep_water", this::gotoFromFloatingOnDeepWater);
			arena.test("goto_out_of_water", this::outdoorWaterGoto);
			arena.test("goto_trapped_in_water", this::gotoTrappedInWater);
			arena.test("goto_water_flow_approach", this::gotoWaterFlowApproach);
			arena.test("unstuck_trapped_in_water", this::unstuckTrappedInWater);
		}
		suite.finish();
	}

	/**
	 * 坐上幾格外的船再下來。
	 * 簡化：船放在平地上，沒有水、沒有別的乘客。
	 */
	private void mountAndDismountBoat(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		int id = k.server.computeOnServer(s ->
			net.minecraft.world.entity.EntityTypes.OAK_BOAT.spawn(s.overworld(), c.offset(4, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId());
		k.ctx.waitTicks(10);
		try {
			String off = untilDone(k, k.ai.call(k.ctx, "dismount", args()), 10);
			check(off.contains("not_riding"), "沒在騎時 dismount 應該照實說：" + off);
			String on = TestKit.untilDone(k, k.ai.call(k.ctx, "mount", args("target", id)), 30);
			boolean riding = k.server.computeOnServer(s -> s.getPlayerList().getPlayers().get(0).getVehicle() != null
				&& s.getPlayerList().getPlayers().get(0).getVehicle().getId() == id);
			check(on.contains("task_done: task=mount") && riding, "應該走過去坐上船：riding=" + riding + " " + on);
			var again = k.ai.call(k.ctx, "mount", args("target", id));
			check(again.text().contains("already_riding"), "已經坐在上面再 mount 應該直接回報：" + again.text());
			off = TestKit.untilDone(k, k.ai.call(k.ctx, "dismount", args()), 10);
			boolean still = k.server.computeOnServer(s -> s.getPlayerList().getPlayers().get(0).getVehicle() != null);
			check(off.contains("dismounted=true") && !still, "dismount 應該下船：riding=" + still + " " + off);
			System.out.println("[ok] mount 走過去坐上船，dismount 下船");
		} finally {
			k.cmd("kill @e[type=oak_boat,distance=..16]");
		}
	}
	/** 浮在水面上出發試幾趟(設計取捨：五座村莊的觀察裡約 10 趟水面出發有 1 趟出錯，12 趟大致碰得到一次)。 */
	private static final int FLOAT_STARTS = 12;

	/**
	 * 浮在深水水面上出發：人在水面上下浮動，有時腳位會算到水面上方那格空氣，算路的起點要落在水裡，不能因此算不出路。
	 * 浮動的時機不固定，所以從池心到池邊來回 {@link #FLOAT_STARTS} 趟，每一趟都要上得了岸。
	 * 簡化：池子是石台裡挖出來的 9×9、深 3 格的水槽，池邊是 3 格寬的石台；先用只給水平座標的 goto 游到池心。
	 */
	private void gotoFromFloatingOnDeepWater(TestKit k, BlockPos c) {
		BlockPos pool = c.offset(-10, 0, -10);
		String block = TestKit.pos(pool.offset(-7, 0, -7)) + " " + TestKit.pos(pool.offset(7, 2, 7));
		k.cmd("fill " + block + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(pool.offset(-4, 0, -4)) + " " + TestKit.pos(pool.offset(4, 2, 4)) + " minecraft:water");
		BlockPos rim = pool.offset(6, 3, 0);
		k.cmd("tp @p " + TestKit.pos(rim));
		check(k.waitUntil(40, mc -> mc.player.onGround()), "要先站上池邊");
		String failure = null;
		for (int i = 1; i <= FLOAT_STARTS && failure == null; i++) {
			var in = k.ai.call(k.ctx, "goto", args("x", pool.getX(), "z", pool.getZ(), "range", 1, "wait_sec", 30));
			if (!in.ok() || !in.text().contains("task_done: task=goto")) failure = "第 " + i + " 趟游不到池心：" + in.text();
			// 每趟多等幾個 tick，讓出發時浮動的相位不同
			k.ctx.waitTicks(i);
			if (failure != null) break;
			var out = k.ai.call(k.ctx, "goto", args("x", rim.getX(), "y", rim.getY(), "z", rim.getZ(), "range", 1, "wait_sec", 30));
			if (!out.ok() || !out.text().contains("task_done: task=goto")) failure = "第 " + i + " 趟從池心上不了岸：" + out.text();
		}
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + block + " minecraft:air");
		check(failure == null, "浮在深水水面上出發應該都上得了岸：" + failure);
		System.out.println("[ok] 浮在深水水面上出發 " + FLOAT_STARTS + " 趟都上得了岸");
	}

	/**
	 * 戶外淺水裡 goto 上岸：從水源中央、水流中、低窪水窪都上得了岸，中途可停；有屋頂的起點照舊尋路。
	 * 簡化：水是平地上一格水源流出來的淺水；水窪是挖出來的 5×5 凹槽；「屋頂」只是頭上 3 格的一塊石頭；用 tp 放進水裡。
	 */
	private void outdoorWaterGoto(TestKit k, BlockPos c) {
		k.flatArena(c, 24);
		k.cmd("time set 1000");
		BlockPos source = c.south(14);
		k.setBlock(source, Blocks.WATER.defaultBlockState());
		check(k.waitUntil(180, mc -> mc.level.getFluidState(source.east(7)).is(FluidTags.WATER)),
			"測試場地的水還未流到岸邊");

		BlockPos destination = source.east(10);
		teleport(k, source);
		var started = k.ai.call(k.ctx, "goto", gotoArgs(destination, 0));
		check(started.ok() && k.waitUntil(100, mc -> mc.options.keyUp.isDown()),
			"站在水源中央應啟動上岸流程：" + started.text());
		check(k.ai.call(k.ctx, "stop").ok(), "應可中斷上岸");
		check(k.ctx.computeOnClient(mc -> !mc.options.keyUp.isDown() && !mc.options.keyJump.isDown()),
			"停止後要放開移動鍵");

		assertGotoFrom(k, source, destination);
		assertGotoFrom(k, source.east(2), destination);
		assertGotoFrom(k, source.east(7), destination);

		// 低一格的淺水窪，水流格四周有高一格的岸。
		BlockPos dip = c.north(12);
		k.cmd("fill " + TestKit.pos(dip.offset(-6, 0, -6)) + " " + TestKit.pos(dip.offset(6, 0, 6)) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(dip.offset(-2, 0, -2)) + " " + TestKit.pos(dip.offset(2, 0, 2)) + " minecraft:air");
		k.setBlock(dip, Blocks.WATER.defaultBlockState());
		check(k.waitUntil(100, mc -> mc.level.getFluidState(dip.east(2)).is(FluidTags.WATER)), "水窪尚未形成");
		assertGotoFrom(k, dip, dip.east(5).above());

		// 屋內積水也能原生從水流游出抵達
		k.setBlock(source.above(3), Blocks.STONE.defaultBlockState());
		teleport(k, source);
		check(k.waitUntil(20, mc -> !mc.level.canSeeSky(source.above())), "測試起點應被遮蔽");
		var covered = k.ai.call(k.ctx, "goto", gotoArgs(destination, 15));
		check(covered.ok() && covered.text().contains("task_done: task=goto") && k.myPos().equals(destination),
			"有屋頂的起點應原生游出抵達：" + covered.text());
		System.out.println("[ok] 室外淺水可從水源中央、水流中與較高的岸上岸，停止後放開按鍵");
	}

	/** 原版水槽有換氣空間、無可走上岸路線。基岩隔離地形，讓案例只檢查尋路失敗後的回報。 */
	private void gotoTrappedInWater(TestKit k, BlockPos c) {
		var destination = c.east(4);
		enterClosedWaterPit(k, c);

		var result = k.ai.call(k.ctx, "goto", gotoArgs(destination, 8));
		checkWaterExitFailure(result.text());
	}

	/**
	 * 水流裡的安全靠近(第 5.5 期)：原路能退、須繞回、無法確認回程三種佈置。
	 * 簡化：東側封閉基岩水池大到搜尋額度內查不完，觸發先安全靠近；西側為 1 格深真實水流渠道與下層半磚高台。
	 */
	private void gotoWaterFlowApproach(TestKit k, BlockPos c) {
		k.flatArena(c, 24);
		k.clearInventory();
		k.cmd("time set 1000");

		// 東側封閉基岩水池(內 18×17×15 = 4,590 格水)：目標在池內，水道東端 (c+8, y, 0) 離目標最近(8 格)
		BlockPos target = c.offset(16, 2, 0);
		BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
		BlockState water = Blocks.WATER.defaultBlockState();
		BlockState stone = Blocks.STONE.defaultBlockState();
		BlockState air = Blocks.AIR.defaultBlockState();
		BlockState bottomSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
		k.onServer(s -> {
			var lvl = s.overworld();
			for (int dx = 9; dx <= 28; dx++) {
				for (int dy = 0; dy <= 16; dy++) {
					for (int dz = -9; dz <= 9; dz++) {
						boolean shell = dx == 9 || dx == 28 || dy == 0 || dy == 16 || dz == -9 || dz == 9;
						lvl.setBlock(c.offset(dx, dy, dz), shell ? bedrock : water, 2);
					}
				}
			}
		});
		try {
			// 1) 原路能退：水道下沉 1 格(y-1)、兩側 3 格高石壁(y..y+2)，乾燥起點 c 不被水溢流沖離；順流靠近後以 PATH_BLOCKED 結案，再逆流游回起點
			k.onServer(s -> {
				var lvl = s.overworld();
				for (int dx = 1; dx <= 8; dx++) {
					lvl.setBlockAndUpdate(c.offset(dx, -2, 0), stone);
					lvl.setBlockAndUpdate(c.offset(dx, -1, 0), air);
					for (int dy = 0; dy <= 2; dy++) {
						lvl.setBlockAndUpdate(c.offset(dx, dy, -1), stone);
						lvl.setBlockAndUpdate(c.offset(dx, dy, 1), stone);
					}
				}
				lvl.setBlockAndUpdate(c.offset(1, -1, 0), water);
			});
			check(k.waitUntil(180, mc -> mc.level.getFluidState(c.offset(8, -1, 0)).is(FluidTags.WATER)),
				"下沉水道的水流尚未流到盡頭");
			teleport(k, c);
			int m1 = mark(k);
			String r1 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(target, 25)), 25);
			check(!r1.contains("task_done:") && r1.contains("code=PATH_BLOCKED"),
				"水流原路能退不應誤報抵達且應回報 PATH_BLOCKED：" + r1);
			String log1 = since(k, m1);
			check(log1.contains("source=approach"), "原路能退應進入先安全靠近：" + log1);
			check(k.myPos().getX() >= c.getX() + 5,
				"原路能退應順水流靠近目標：停在 " + k.myPos() + "，紀錄：" + log1);
			String back1 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(c, 20)), 20);
			check(back1.contains("task_done: task=goto") && k.myPos().distManhattan(c) <= 1,
				"停在水道後應能原路游回起點：" + back1 + "，位置：" + k.myPos());

			// 2) 須繞回：站在半磚高台(頂高 y+1.5)往東下到水道(y)，高台底座擋住西端不溢水；直接游不回高台，南側留 1 格高石岸與步道繞回
			k.onServer(s -> {
				var lvl = s.overworld();
				for (int dx = 1; dx <= 8; dx++) {
					lvl.setBlockAndUpdate(c.offset(dx, -1, 0), stone);
					lvl.setBlockAndUpdate(c.offset(dx, 0, 0), air);
				}
				for (int dx = -1; dx <= 0; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						lvl.setBlockAndUpdate(c.offset(dx, 0, dz), stone);
						lvl.setBlockAndUpdate(c.offset(dx, 1, dz), bottomSlab);
					}
				}
				lvl.setBlockAndUpdate(c.offset(1, 0, 0), water);
				lvl.setBlockAndUpdate(c.offset(2, 1, 1), air);
				lvl.setBlockAndUpdate(c.offset(2, 2, 1), air);
				lvl.setBlockAndUpdate(c.offset(2, 0, 2), stone);
				lvl.setBlockAndUpdate(c.offset(1, 0, 2), stone);
				lvl.setBlockAndUpdate(c.offset(0, 0, 2), stone);
			});
			check(k.waitUntil(180, mc -> mc.level.getFluidState(c.offset(8, 0, 0)).is(FluidTags.WATER)),
				"高台前水道的水流尚未流到盡頭");
			BlockPos ledgeStart = c.offset(-1, 1, 0);
			k.cmd("tp @p " + (c.getX() - 0.5) + " " + (c.getY() + 1.5) + " " + (c.getZ() + 0.5));
			check(k.waitUntil(40, mc -> mc.player.onGround() && mc.player.blockPosition().equals(ledgeStart)), "應先站上半磚高台");
			int m2 = mark(k);
			String r2 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(target, 25)), 25);
			check(!r2.contains("task_done:") && r2.contains("code=PATH_BLOCKED"),
				"水流須繞回不應誤報抵達且應回報 PATH_BLOCKED：" + r2);
			String log2 = since(k, m2);
			check(log2.contains("return_nodes="), "須繞回應經回程搜尋確認：" + log2);
			check(k.myPos().getX() >= c.getX() + 5 && k.myPos().getY() == c.getY(),
				"確認有路繞回後應下水靠近目標：停在 " + k.myPos() + "，紀錄：" + log2);
			String back2 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(ledgeStart, 25)), 25);
			check(back2.contains("task_done: task=goto") && k.myPos().getY() == ledgeStart.getY()
				&& k.myPos().distManhattan(ledgeStart) <= 1,
				"停在水道後應能從南側步道繞回半磚高台：" + back2 + "，位置：" + k.myPos());

			// 3) 無法確認回程：封掉南側繞回通道，下到水流或平地後完全上不回半磚高台，必須留在高台上不落水
			k.onServer(s -> {
				var lvl = s.overworld();
				lvl.setBlockAndUpdate(c.offset(2, 1, 1), stone);
				lvl.setBlockAndUpdate(c.offset(2, 2, 1), stone);
				lvl.setBlockAndUpdate(c.offset(2, 0, 2), air);
				lvl.setBlockAndUpdate(c.offset(1, 0, 2), air);
				lvl.setBlockAndUpdate(c.offset(0, 0, 2), air);
			});
			k.cmd("tp @p " + (c.getX() - 0.5) + " " + (c.getY() + 1.5) + " " + (c.getZ() + 0.5));
			check(k.waitUntil(40, mc -> mc.player.onGround() && mc.player.blockPosition().equals(ledgeStart)), "應先回到半磚高台");
			int m3 = mark(k);
			String r3 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(target, 25)), 25);
			check(!r3.contains("task_done:") && r3.contains("code=PATH_BLOCKED"),
				"無法確認回程不應誤報抵達且應回報 PATH_BLOCKED：" + r3);
			String log3 = since(k, m3);
			check(log3.contains("return_nodes="), "無法確認回程應嘗試找過回程：" + log3);
			check(k.myPos().getY() >= c.getY() + 1 && k.myPos().getX() <= c.getX(),
				"無法確認回程時必須留在高台上、不可下進水流：停在 " + k.myPos() + "，紀錄：" + log3);
			System.out.println("[ok] 水流安全靠近(原路能退、須繞回、無法確認回程)");
		} finally {
			k.onServer(s -> {
				var lvl = s.overworld();
				for (int dx = 1; dx <= 8; dx++) {
					lvl.setBlock(c.offset(dx, -1, 0), stone, 2);
				}
				for (int dx = -2; dx <= 29; dx++) {
					for (int dy = 0; dy <= 16; dy++) {
						for (int dz = -10; dz <= 10; dz++) {
							lvl.setBlock(c.offset(dx, dy, dz), air, 2);
						}
					}
				}
			});
			teleport(k, c);
		}
	}

	/** 用原版水和無進展的移動任務觸發反射，避免全域尋路先結案而跳過脫困分支。 */
	private void unstuckTrappedInWater(TestKit k, BlockPos c) {
		enterClosedWaterPit(k, c);
		int logMark = mark(k);
		Task stalled = new Task(k.agent().kit, "stationary_move") {
			@Override
			public String describe() {
				return "測試移動";
			}

			@Override
			public String progress() {
				return "";
			}

			@Override
			protected blockagent.game.world.TaskPolicy.Builder declare() {
				return super.declare().onFoot();
			}

			/** 一直在「走」卻沒有進展的一步。 */
			@Override
			protected blockagent.game.step.Step flow(Minecraft mc) {
				return new blockagent.game.step.Step() {
					@Override
					public blockagent.core.result.Outcome tick(Minecraft client) {
						return blockagent.core.result.Outcome.PENDING;
					}

					@Override
					public boolean moving() {
						return true;
					}
				};
			}
		};
		check(k.ctx.computeOnClient(_ -> k.agent().tasks.start(stalled, false, null).isOk()), "移動任務應開始");
		check(k.waitUntil(StuckPolicy.Category.WALK.ticks() + TestKit.ticks(2), _ -> !k.agent().tasks.hasActiveTask()),
			"第一次水中脫困就應結案：" + since(k, logMark));
		var result = k.ai.call(k.ctx, "get_task", args("task_id", stalled.id()));
		checkWaterExitFailure(result.text());
		check(since(k, logMark).contains("unstuck_start"), "應由脫困反射結案：" + since(k, logMark));
	}

	private static void enterClosedWaterPit(TestKit k, BlockPos feet) {
		// 落水由上方水源自然流成，頂部有換氣空間但沒有可走的出口。
		k.cmd("fill " + TestKit.pos(feet.offset(-1, -1, -1)) + " " + TestKit.pos(feet.offset(1, 5, 1)) + " bedrock");
		k.cmd("fill " + TestKit.pos(feet) + " " + TestKit.pos(feet.above(4)) + " air");
		k.setBlock(feet.above(2), Blocks.WATER.defaultBlockState());
		check(k.waitUntil(TestKit.ticks(2), mc -> {
			var fluid = mc.level.getFluidState(feet);
			return fluid.is(FluidTags.WATER) && !fluid.isSource();
		}), "水源應自然流到坑底");
		k.cmd("effect give @p minecraft:water_breathing 60");
		teleport(k, feet);
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.player.isInWater()), "玩家應已進入水槽");
	}

	private static void checkWaterExitFailure(String result) {
		check(result.contains("code=PATH_BLOCKED") && result.contains("stuck in water") && result.contains("route to shore"),
			"應回報水中無可走的上岸路線：" + result);
		check(result.contains("hint=") && result.contains("dig_tunnel(mode=stairs_up)") && result.contains("place_block"),
			"應提供挖階梯或墊腳的提示：" + result);
	}

	private static void assertGotoFrom(TestKit k, BlockPos start, BlockPos end) {
		teleport(k, start);
		var arrived = k.ai.call(k.ctx, "goto", gotoArgs(end, 15));
		check(arrived.ok() && arrived.text().contains("task_done: task=goto") && k.myPos().equals(end),
			"goto 應抵達乾地(" + TestKit.pos(start) + " → " + TestKit.pos(end) + ")：" + arrived.text());
	}
}
