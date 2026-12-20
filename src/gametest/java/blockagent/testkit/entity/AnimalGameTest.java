package blockagent.testkit.entity;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.fmtD;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.untilDone;
import static blockagent.testkit.Fixtures.fivePen;
import static blockagent.testkit.Fixtures.held;
import static blockagent.testkit.Fixtures.inFivePen;
import static blockagent.testkit.Fixtures.insideFivePen;

/**
 * 牲畜類工作：趕進畜欄(herd)、畜欄作業(livestock：剪毛、繁殖、汰除)與剪羊毛。
 */
@SuppressWarnings("UnstableApiUsage")
public class AnimalGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "AnimalGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("herd_sheep_through_gate", this::herdSheepThroughGate);
			arena.test("herd_waits_for_stragglers", this::herdWaitsForStragglers);
			arena.test("herd_lead_into_pen", this::herdLeadIntoPen);
			arena.test("herd_lead_tie_skips_pet", this::herdLeadTieSkipsPet);
			arena.test("livestock_shear_5x5", this::livestockShearFiveByFive);
			arena.test("livestock_escape_partial", this::livestockEscapePartial);
			arena.test("livestock_cull_keeps_breeders", this::livestockCullKeepsBreeders);
			arena.test("livestock_breed_5x5", this::livestockBreedFiveByFive);
			arena.test("livestock_enter_cow_in_lane", this::livestockEnterCowInLane);
			arena.test("livestock_breed_precheck", this::livestockBreedPrecheck);
			arena.test("livestock_no_gate", this::livestockNoGate);
			arena.test("livestock_l_shaped_pen", this::livestockLShapedPen);
			arena.test("redirect_penned_to_livestock", this::redirectPennedToLivestock);
			arena.test("shear_collects_wool", this::shearCollectsWool);
			arena.test("herd_resumes_after_takeover", this::herdResumesAfterTakeover);
			arena.test("livestock_resumes_after_takeover", this::livestockResumesAfterTakeover);
		}
		suite.finish();
	}

	/**
	 * herd 用拴繩把 1 隻牛牽進有柵欄門的圍欄(不綁柱子)：進去後解開拴繩、撿回拴繩，走出門並關上。
	 * 簡化：平地上用指令圍的 4x5 圍欄，柵欄與門不是自己放的；附近沒有其他動物；只牽 1 隻。
	 */
	private void herdLeadIntoPen(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos from = c.offset(5, 0, -2), to = c.offset(8, 0, 2), gate = c.offset(4, 0, 0);
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:air");
		k.cmd("setblock " + TestKit.pos(gate) + " minecraft:oak_fence_gate[facing=west]");
		int id = k.server.computeOnServer(s ->
			net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(-5, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId());
		k.give("minecraft:lead", 1);
		k.ctx.waitTicks(10);
		try {
			String text = TestKit.untilDone(k, k.ai.call(k.ctx, "herd", args("target", "cow", "count", 1, "method", "lead",
				"from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to))), 120);
			boolean inside = k.server.computeOnServer(s -> {
				var e = s.overworld().getEntity(id);
				if (e == null) return false;
				BlockPos b = e.blockPosition();
				return b.getX() >= from.getX() && b.getX() <= to.getX() && b.getZ() >= from.getZ() && b.getZ() <= to.getZ();
			});
			boolean leashed = k.server.computeOnServer(s -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.Leashable l && l.isLeashed());
			int leads = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.LEAD));
			check(text.contains("task_done: task=herd") && text.contains("brought=1") && inside, "應把牛牽進圍欄：inside=" + inside + " " + text);
			check(!leashed && leads == 1, "應解開拴繩並撿回：leashed=" + leashed + " leads=" + leads + " " + text);
			check(k.server.computeOnServer(s -> !s.overworld().getBlockState(gate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
				"柵欄門應關上：" + text);
			check(k.ctx.computeOnClient(mc -> mc.player.getX() < gate.getX() + 1), "自己應在圍欄外：" + text);
			System.out.println("[ok] herd 用拴繩把牛牽進圍欄，解開並撿回拴繩後關門");
		} finally {
			k.server.runOnServer(s -> {
				var e = s.overworld().getEntity(id);
				if (e != null) e.discard();
			});
			k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:air");
			k.cmd("kill @e[type=item,distance=..24]");
		}
	}

	/**
	 * herd 手持小麥把 2 隻羊從 10 格外帶進有柵欄門的圍欄：走出門並關上後，羊都在圍欄裡、自己在門外，過一會兒也沒跑出來。
	 * 簡化：平地上用指令圍的 4x5 圍欄，柵欄與門不是自己放的(柵欄門照一般門使用)；附近沒有其他動物。
	 */
	private void herdSheepThroughGate(TestKit k, BlockPos c) {
		herdSheepIntoPen(k, c, 0, -6, false);
	}

	/**
	 * herd 用小麥帶的羊翻過土丘時落後，人停下來等，等到牠們跟上再走，最後照樣帶進圍欄、關門、人在欄外。停下等過從行動記錄的 {@code herd_wait} 看。
	 * 簡化：場地與 {@code herd_sheep_through_gate} 相同，人與圍欄之間多一道 1、2、3、2、1 格高的土丘，羊從丘的另一邊 10 格外出發。
	 * 原版的羊一格一格跳上坡比人慢，在丘上落到 7 格外；同樣的距離拿掉土丘就不會停下等(原速 2 次都沒有)。
	 */
	private void herdWaitsForStragglers(TestKit k, BlockPos c) {
		int[] heights = {1, 2, 3, 2, 1};
		for (int i = 0; i < heights.length; i++) {
			k.cmd("fill " + TestKit.pos(c.offset(-6 + i, 0, -5)) + " " + TestKit.pos(c.offset(-6 + i, heights[i] - 1, 5)) + " minecraft:dirt");
		}
		try {
			herdSheepIntoPen(k, c, 0, -10, true);
		} finally {
			k.cmd("fill " + TestKit.pos(c.offset(-6, 0, -5)) + " " + TestKit.pos(c.offset(-2, 2, 5)) + " minecraft:air");
		}
	}

	/** 把 2 隻羊從 {@code sheepDx} 帶進 c 東邊的圍欄，人從 {@code playerDx} 出發；{@code mustWait} 時還要在行動記錄看到停下等過。 */
	private void herdSheepIntoPen(TestKit k, BlockPos c, int playerDx, int sheepDx, boolean mustWait) {
		k.cmd("tp @p " + TestKit.pos(c.offset(playerDx, 0, 0)));
		BlockPos from = c.offset(5, 0, -2), to = c.offset(8, 0, 2), gate = c.offset(4, 0, 0);
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() - 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() + 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 4) + " " + y + " " + (c.getZ() + 2) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 9) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 2) + " minecraft:oak_fence");
		k.cmd("setblock " + TestKit.pos(gate) + " minecraft:oak_fence_gate[facing=west]");
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(sheepDx, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(sheepDx, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.cmd("item replace entity @p weapon.offhand with minecraft:wheat 2");
		k.ctx.waitTicks(10);
		int mark = mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "herd", args("target", "sheep", "count", 2,
			"from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to))), 150);
		java.util.function.Predicate<net.minecraft.server.MinecraftServer> sheepInside = s -> {
			for (int id : ids) {
				var e = s.overworld().getEntity(id);
				if (e == null) return false;
				BlockPos b = e.blockPosition();
				if (b.getX() < from.getX() || b.getX() > to.getX() || b.getZ() < from.getZ() || b.getZ() > to.getZ()) return false;
			}
			return true;
		};
		boolean inside = k.server.computeOnServer(sheepInside::test);
		List<String> waits = since(k, mark).lines().filter(l -> l.contains("\"herd_wait\"")).toList();
		// 失敗時印出當次行動記錄
		if (!text.contains("brought=2") || !inside || mustWait && waits.isEmpty()) System.out.println(since(k, mark));
		check(text.contains("brought=2"), "應帶進 2 隻羊：" + text);
		check(inside, "兩隻羊都應在圍欄裡：" + text);
		check(!mustWait || !waits.isEmpty(), "羊落後時應該停下來等過：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(gate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> mc.player.getX() < gate.getX() + 1), "自己應在圍欄外：" + text);
		k.ctx.waitTicks(TestKit.ticks(5));
		check(k.server.computeOnServer(sheepInside::test), "關門後羊不該跑出來");
		System.out.println("[ok] herd 用小麥把羊帶進圍欄並關門" + (mustWait ? "，途中停下等落後的羊 " + waits.size() + " 次" : ""));
	}

	/**
	 * herd(method=lead, tie=true)：附近有一匹馴服的馬和一匹野馬，只牽野馬、綁到柵欄柱上，馴服的馬碰都不碰。
	 * 簡化：沒有圍欄，只有一根柵欄柱當拴馬樁；馬沒有鞍，也沒有其他動物。
	 */
	private void herdLeadTieSkipsPet(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos post = c.offset(6, 0, 0);
		k.setBlock(post, Blocks.OAK_FENCE.defaultBlockState());
		int[] ids = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			var pet = net.minecraft.world.entity.EntityTypes.HORSE.spawn(lvl, c.offset(-2, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			pet.setTamed(true);
			var wild = net.minecraft.world.entity.EntityTypes.HORSE.spawn(lvl, c.offset(-7, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			return new int[]{pet.getId(), wild.getId()};
		});
		k.ctx.waitTicks(10);
		k.cmd("item replace entity @p weapon.offhand with minecraft:lead");
		String text = untilDone(k, k.ai.call(k.ctx, "herd", args("target", "horse", "count", 1, "method", "lead", "tie", true,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -1)), "to", blockagent.game.Fmt.pos(c.offset(7, 0, 1)))), 120);
		check(text.contains("brought=1") && text.contains("tied=1"), "應確認野馬綁上柱子：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[1]) instanceof net.minecraft.world.entity.Leashable l
			&& l.getLeashHolder() instanceof net.minecraft.world.entity.decoration.LeashFenceKnotEntity knot && knot.getPos().equals(post)),
			"野馬應綁在柵欄柱上：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[0]) instanceof net.minecraft.world.entity.Leashable l && !l.isLeashed()),
			"馴服的馬不該被牽：" + text);
		System.out.println("[ok] herd 用拴繩把野馬綁上柵欄柱，不碰馴服的馬");
	}

	/** 有牲畜跑出去或漏撿時，印出這一趟穿門、擠門口、門開關與動物離欄的行動紀錄。 */
	private static void printPenLog(TestKit k, int mark, String text) {
		if (!text.contains("escaped=") && !text.contains("drops_left=")) return;
		for (String line : TestKit.since(k, mark).split("\n")) {
			if (line.matches(".*\"action\":\"(pen_door|pen_gate_opened|pen_shove|livestock_drop_left|pen_gate_changed|animal_left_pen|gate_blocked)\".*")) {
				System.out.println("[pen-log] " + line);
			}
		}
	}

	/**
	 * 牲畜跑出去時的回報：門開著的那幾 tick 動物自己走出去，底層擋不住，結案要回報 {@code escaped} 的數量、
	 * {@code escaped_animals} 與用 herd 帶回的提示；沒有跑出去就不該回報。回傳有沒有跑出去：有的話欄裡的動物變了，
	 * 呼叫端只再檢查門與自己的位置，不檢查跟動物有關的結果。
	 */
	private static boolean checkEscapes(TestKit k, String text, int[] ids, java.util.function.Predicate<net.minecraft.world.entity.Entity> inside) {
		long out = k.server.computeOnServer(s -> java.util.Arrays.stream(ids).filter(id -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.Entity e
			&& e.isAlive() && !inside.test(e)).count());
		if (out == 0) {
			check(!text.contains("escaped="), "沒有動物跑出去就不該回報 escaped：" + text);
			return false;
		}
		check(text.contains(" escaped=" + out + " ") && text.contains(" escaped_animals=") && text.contains("herd can bring them back"),
			out + " 隻跑出去，應回報 escaped、escaped_animals 與 herd 的提示：" + text);
		System.out.println("[escaped] " + out + " 隻跑出去，已回報：" + text);
		return true;
	}

	/** 任務盤點完後將一隻羊移出欄，固定驗外逃分支及其餘兩隻的產出。不拿來估算自然逃逸率。 */
	private void livestockEscapePartial(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -4)));
		k.clearInventory();
		k.give("shears", 1);
		int[] ids = k.server.computeOnServer(s -> {
			int[] sheep = new int[3];
			for (int i = 0; i < sheep.length; i++) {
				var animal = net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(7, 0, i - 1),
					net.minecraft.world.entity.EntitySpawnReason.COMMAND);
				animal.setNoAi(true);
				sheep[i] = animal.getId();
			}
			return sheep;
		});
		check(k.waitUntil(40, mc -> java.util.Arrays.stream(ids).allMatch(id -> mc.level.getEntity(id) != null)), "羊未全部載入");
		var start = k.ai.call(k.ctx, "livestock", args("action", "shear", "from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)),
			"to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)), "wait_sec", 0));
		check(start.ok() && k.ctx.computeOnClient(mc -> k.agent().tasks.hasActiveTask()), "剪毛必須先開工 " + start.text());
		BlockPos outside = c.east(13);
		k.onServer(s -> s.overworld().getEntity(ids[2]).snapTo(outside.getX() + 0.5, outside.getY(), outside.getZ() + 0.5));
		String end = TestKit.untilEnds(k, start.text(), 120);
		check(checkEscapes(k, end, ids, e -> inFivePen(e, c)), "應觸發外逃回報");
		check(end.contains("task_done: task=livestock") && end.contains("sheared=2") && end.contains("requested=3")
			&& end.contains("escaped_animals=sheep@" + blockagent.game.Fmt.pos(outside)), "應回報兩隻已剪及外逃位置 " + end);
		k.onServer(s -> {
			for (int i = 0; i < ids.length; i++) {
				check(s.overworld().getEntity(ids[i]) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh
					&& sh.isAlive() && sh.isSheared() == (i != 2) && inFivePen(sh, c) == (i != 2), "個體位置或剪毛狀態不符 " + ids[i]);
			}
			check(Inv.count(k.me(s), st -> st.is(net.minecraft.tags.ItemTags.WOOL)) >= 2, "兩隻已剪的羊應有羊毛入庫");
			check(!s.overworld().getBlockState(c.east(4)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)
				&& !inFivePen(k.me(s), c), "結案應出欄關門");
		});
	}

	/**
	 * livestock(action=shear)：5x5 圍欄中央的 3 隻羊，從門外斜對角開工：繞到門正前方開門進去、關門，剪完並撿起羊毛，
	 * 出來後門關上，羊都還在裡面。簡化：柵欄與門不是自己放的(柵欄門照一般門使用)；附近沒有其他動物。
	 */
	private void livestockShearFiveByFive(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -4)));
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(7, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(8, 0, -1), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(7, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.give("minecraft:shears", 1);
		k.ctx.waitTicks(10);
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "shear",
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		if (text.contains("task_failed")) System.out.println(TestKit.since(k, mark));
		printPenLog(k, mark, text);
		BlockPos shearGate = c.offset(4, 0, 0);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(shearGate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		if (checkEscapes(k, text, ids, e -> inFivePen(e, c))) return;
		check(text.contains("sheared=3"), "應剪完 3 隻羊：" + text);
		int wool = k.ctx.computeOnClient(mc -> Inv.count(mc.player, st -> st.is(net.minecraft.tags.ItemTags.WOOL)));
		// 彈到柵欄中線外的羊毛照設計不追、回報 drops_left；中線內的從欄裡都撿得到，留下就是漏撿
		int[] woolLeft = k.server.computeOnServer(s -> {
			int[] n = new int[2];
			for (net.minecraft.world.entity.item.ItemEntity it : s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
				new net.minecraft.world.phys.AABB(c).inflate(16), it -> it.getItem().is(net.minecraft.tags.ItemTags.WOOL))) {
				n[insideFivePen(it.position(), c) ? 0 : 1] += it.getItem().getCount();
			}
			return n;
		});
		check(woolLeft[0] == 0, "圍欄裡的羊毛都應撿到(留下 " + woolLeft[0] + " 塊)：" + text);
		check(wool + woolLeft[1] >= 3, "每隻羊至少掉 1 塊羊毛，欄裡的應都撿到(撿到 " + wool + "、彈出欄外 " + woolLeft[1] + ")：" + text);
		k.ctx.waitTicks(TestKit.ticks(5));
		check(k.server.computeOnServer(s -> java.util.Arrays.stream(ids).allMatch(id -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh
			&& sh.isSheared() && inFivePen(sh, c))), "3 隻羊都應剪過毛、還在圍欄裡");
		System.out.println("[ok] livestock 進 5x5 圍欄剪羊毛並關門");
	}

	/**
	 * livestock(action=cull count=2 keep=2)：圍欄裡擠著 4 頭成年牛和 1 頭小牛，只帶鐵劍：殺 2 頭並撿起牛肉，
	 * 留下的 2 頭成年牛與小牛都沒被橫掃打傷、沒跑出去。簡化：柵欄與門不是自己放的；附近沒有其他動物。
	 */
	private void livestockCullKeepsBreeders(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		int[] ids = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			int[] out = new int[5];
			for (int i = 0; i < 4; i++) {
				out[i] = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(6 + i % 2, 0, i / 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId();
			}
			var calf = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(7, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			calf.setAge(net.minecraft.world.entity.AgeableMob.BABY_START_AGE);
			out[4] = calf.getId();
			return out;
		});
		k.give("minecraft:iron_sword", 1);
		k.ctx.waitTicks(10);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "cull", "target", "cow", "count", 2, "keep", 2,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		check(text.contains("killed=2") && text.contains("adults_left=2") && text.contains("babies_left=1"), "應殺 2 頭、留 2 頭成年牛與小牛：" + text);
		int beef = held(k, Items.BEEF);
		check(beef >= 2, "每頭牛至少掉 1 塊生牛肉，應都撿到(現有 " + beef + ")：" + text);
		// 每頭活著的牛：位置與血量，看得出是被打傷還是跑出去
		String left = k.server.computeOnServer(s -> {
			StringBuilder out = new StringBuilder();
			for (int id : ids) {
				if (!(s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.cow.Cow cow) || !cow.isAlive()) continue;
				out.append(cow.getHealth() < cow.getMaxHealth() || !inFivePen(cow, c) ? "BAD " : "").append(id).append(cow.isBaby() ? " calf " : " cow ")
					.append(blockagent.game.Fmt.exact(cow.position())).append(" hp=").append(cow.getHealth()).append('/').append(cow.getMaxHealth()).append("; ");
			}
			return out.toString();
		});
		check(left.split("; ").length == 3 && !left.contains("BAD "), "留下的 2 頭成年牛與小牛都應滿血、在圍欄裡(" + left + ")：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		System.out.println("[ok] livestock 只殺 2 頭牛、不橫掃誤傷種畜與小牛");
	}

	/**
	 * livestock(action=breed)：5x5 圍欄裡有 4 頭成年牛(2 頭在 5 分鐘繁殖冷卻、2 頭可繁殖)，開工時手上拿著小麥：
	 * 進門前先收起小麥，開門進去關門、略過冷卻中的牛並成功餵到可繁殖的那對、收起小麥出來關門，之後圍欄裡生出小牛且沒逃脫。
	 * 簡化：柵欄與門不是自己放的；附近沒有其他動物。
	 */
	private void livestockBreedFiveByFive(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -3)));
		int[] adults = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			var c0 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(6, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			c0.setAge(6000);
			var c1 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(7, 0, -1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			var c2 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(7, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			c2.setAge(6000);
			var c3 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(8, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			return new int[]{c0.getId(), c1.getId(), c2.getId(), c3.getId()};
		});
		k.give("minecraft:wheat", 8);
		k.give("minecraft:stone_pickaxe", 1);
		k.ctx.runOnClient(mc -> k.agent().hands.hold(mc, st -> st.is(Items.WHEAT)));
		k.ctx.waitTicks(10);
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow",
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		printPenLog(k, mark, text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		if (checkEscapes(k, text, adults, e -> inFivePen(e, c))) return;
		check(text.contains("pairs=1"), "應成功繁殖 1 對：" + text);
		check(text.contains("not_ready:"), "應略過冷卻中的牛：" + text);
		// 等剛配對的兩頭牛走近生出小牛
		boolean born = false;
		for (int i = 0; i < 16 && !born; i++) {
			k.ctx.waitTicks(10);
			born = k.server.computeOnServer(s -> !s.overworld().getEntitiesOfClass(net.minecraft.world.entity.animal.cow.Cow.class,
				new net.minecraft.world.phys.AABB(c.getX() + 5, c.getY() - 1, c.getZ() - 2, c.getX() + 10, c.getY() + 3, c.getZ() + 3),
				cow -> cow.isAlive() && cow.isBaby() && inFivePen(cow, c)).isEmpty());
		}
		check(born, "配對後圍欄裡應生出小牛：" + text);
		check(k.server.computeOnServer(s -> java.util.Arrays.stream(adults).allMatch(id ->
			s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.cow.Cow cow && cow.isAlive() && inFivePen(cow, c))),
			"4 頭成年牛都應還在圍欄裡");
		System.out.println("[ok] livestock 進 5x5 圍欄略過冷卻牛、成功繁殖生出小牛並關門");
	}

	/**
	 * 一頭牛賴在門內那格、貼著門板不走時開工繁殖：人開門走進來不會把牠推出門。原版推擠的方向照兩邊中心的連線
	 * (javap 26.3 Entity.push)，人在牠後面時牠被往欄內推。
	 * 簡化：柵欄與門不是自己放的；那頭牛有緩慢 255(自己走不動，推擠照原版)，做完才解除；不要求配對成功。
	 */
	private void livestockEnterCowInLane(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -2)));
		String stayer = k.server.computeOnServer(s -> {
			for (BlockPos at : List.of(c.offset(8, 0, -1), c.offset(8, 0, 1), c.offset(9, 0, 0))) {
				net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), at, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			}
			return net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(5, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND)
				.getStringUUID();
		});
		k.cmd("effect give " + stayer + " minecraft:slowness infinite 255 true");
		// 門板內側 4.625，牛半寬 0.45：中心 5.08 是貼著門板
		k.cmd("tp " + stayer + " " + fmtD(c.getX() + 5.08) + " " + c.getY() + " " + fmtD(c.getZ() + 0.52));
		k.give("minecraft:wheat", 8);
		k.ctx.waitTicks(10);
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow",
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		k.cmd("effect clear " + stayer);
		printPenLog(k, mark, text);
		check(text.contains("task_done: task=livestock"), "繁殖應做完：" + text);
		check(!text.contains("escaped="), "牛賴在門內那格時進欄不該把牠推出去：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(
			net.minecraft.world.level.block.FenceGateBlock.OPEN)), "柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		System.out.println("[ok] 牛賴在門內那格時進欄沒有把牠推出去");
	}

	/**
	 * livestock(action=breed) 事前檢查：不支援的動物、成年不足 2 隻、食物不足 2 個都直接拒絕不開門。
	 * 這些是工具層的開工前檢查，離線流程測試直接建任務、不經工具層。
	 */
	private void livestockBreedPrecheck(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		String from = blockagent.game.Fmt.pos(c.offset(5, 0, -2)), to = blockagent.game.Fmt.pos(c.offset(9, 0, 2));
		var badType = k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "horse", "from", from, "to", to));
		check(badType.text().contains("ERR INVALID_ARGUMENT"), "不支援的種類應回 INVALID_ARGUMENT：" + badType.text());
		k.server.runOnServer(s -> net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(7, 0, 0),
			net.minecraft.world.entity.EntitySpawnReason.COMMAND));
		k.ctx.waitTicks(10);
		var oneAdult = k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow", "from", from, "to", to));
		check(oneAdult.text().contains("ERR NOT_FOUND"), "只有 1 頭成年牛應回 NOT_FOUND：" + oneAdult.text());
		k.server.runOnServer(s -> net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(8, 0, 0),
			net.minecraft.world.entity.EntitySpawnReason.COMMAND));
		k.give("minecraft:wheat", 1);
		k.ctx.waitTicks(10);
		var oneFood = k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow", "from", from, "to", to));
		check(oneFood.text().contains("ERR MISSING_MATERIALS") && oneFood.text().contains("wheat"), "只有 1 個小麥應回 MISSING_MATERIALS：" + oneFood.text());
		System.out.println("[ok] livestock breed 事前檢查正確擋下不支援種類、缺牛與缺糧");
	}

	/**
	 * livestock：圍欄沒有柵欄門而自己在外面，直接回 PATH_BLOCKED，不墊方塊翻進去。
	 * 這是工具層的開工前檢查，離線流程測試直接建任務、不經工具層。
	 */
	private void livestockNoGate(TestKit k, BlockPos c) {
		fivePen(k, c, false);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		k.server.runOnServer(s -> net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(7, 0, 0),
			net.minecraft.world.entity.EntitySpawnReason.COMMAND));
		k.give("minecraft:iron_axe", 1);
		k.ctx.waitTicks(10);
		var r = k.ai.call(k.ctx, "livestock", args("action", "cull", "target", "cow", "keep", 0,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2))));
		check(r.text().contains("ERR PATH_BLOCKED") && r.text().contains("no fence gate"), "沒有柵欄門應回 PATH_BLOCKED：" + r.text());
		System.out.println("[ok] livestock 沒有柵欄門時不翻進圍欄");
	}

	/**
	 * livestock 認得 L 形畜欄：內部是 x=5..10、z=-2..-1 加上 x=5..7、z=0..2(相對 c)，西邊 (4,-1) 是對外的柵欄門；
	 * 右下那塊 x=9..11、z=1..3 是另一個畜欄，跟 L 之間有一扇隔間門 (8,2)。從東邊(離隔間門近)開工、from/to 只給一格：
	 * 要繞到西邊的門進去，剪完兩隻分在 L 兩臂的羊，出來關門。簡化：柵欄與門不是自己放的；附近沒有其他動物。
	 */
	private void livestockLShapedPen(TestKit k, BlockPos c) {
		int y = c.getY();
		java.util.function.BiFunction<Integer, Integer, String> at = (dx, dz) -> (c.getX() + dx) + " " + y + " " + (c.getZ() + dz);
		k.cmd("fill " + at.apply(4, -3) + " " + at.apply(12, 4) + " minecraft:oak_fence");
		k.cmd("fill " + at.apply(5, -2) + " " + at.apply(10, -1) + " minecraft:air");
		k.cmd("fill " + at.apply(5, 0) + " " + at.apply(7, 2) + " minecraft:air");
		k.cmd("fill " + at.apply(9, 1) + " " + at.apply(11, 3) + " minecraft:air");
		k.cmd("setblock " + TestKit.pos(c.offset(4, 0, -1)) + " minecraft:oak_fence_gate[facing=west]");
		k.cmd("setblock " + TestKit.pos(c.offset(8, 0, 2)) + " minecraft:oak_fence_gate[facing=east]");
		k.cmd("tp @p " + TestKit.pos(c.offset(14, 0, 2)));
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(6, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(10, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.give("minecraft:shears", 1);
		k.ctx.waitTicks(10);
		String cell = blockagent.game.Fmt.pos(c.offset(6, 0, 1));
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "shear", "from", cell, "to", cell)), 150);
		printPenLog(k, mark, text);
		java.util.function.Predicate<net.minecraft.world.entity.Entity> inL = e -> {
			BlockPos b = e.blockPosition();
			int dx = b.getX() - c.getX(), dz = b.getZ() - c.getZ();
			return dx >= 5 && dx <= 10 && dz >= -2 && dz <= -1 || dx >= 5 && dx <= 7 && dz >= 0 && dz <= 2;
		};
		for (BlockPos g : List.of(c.offset(4, 0, -1), c.offset(8, 0, 2))) {
			check(k.server.computeOnServer(s -> !s.overworld().getBlockState(g).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
				"柵欄門 " + g + " 應關著：" + text);
		}
		check(k.ctx.computeOnClient(mc -> !inL.test(mc.player)), "自己應在畜欄外：" + text);
		if (checkEscapes(k, text, ids, inL)) return;
		check(text.contains("sheared=2"), "應剪完 L 兩臂的 2 隻羊：" + text);
		check(k.server.computeOnServer(s -> java.util.Arrays.stream(ids).allMatch(id -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh
			&& sh.isSheared() && inL.test(sh))), "2 隻羊都應剪過毛、還在 L 形畜欄裡");
		System.out.println("[ok] livestock 認得 L 形畜欄，避開隔間門從對外的門進出");
	}

	/**
	 * 人在畜欄外時，對欄內動物用 hunt、拿剪刀剪羊、拿小麥餵成年牛都改指向 livestock；人進到畜欄裡就照常執行。
	 * 簡化：5x5 圍欄的柵欄與門不是自己放的；動物沒有 AI，站著不動。
	 */
	private void redirectPennedToLivestock(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		int[] ids = k.server.computeOnServer(s -> {
			var cow = net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(6, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			cow.setNoAi(true);
			var sheep = net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(7, 0, -1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			sheep.setNoAi(true);
			return new int[]{cow.getId(), sheep.getId()};
		});
		k.give("minecraft:shears", 1);
		k.give("minecraft:wheat", 2);
		k.give("minecraft:iron_axe", 1);
		k.ctx.waitTicks(10);
		var hunt = k.ai.call(k.ctx, "hunt", args("target", ids[0]));
		check(hunt.text().contains("ERR PATH_BLOCKED") && hunt.text().contains("livestock action=cull target=cow"), "hunt 欄內的牛應改指向 livestock：" + hunt.text());
		var shear = k.ai.call(k.ctx, "use_on_entity", args("target", ids[1], "item", "shears"));
		check(shear.text().contains("livestock action=shear target=sheep"), "欄外剪羊應改指向 livestock：" + shear.text());
		var feed = k.ai.call(k.ctx, "use_on_entity", args("target", ids[0], "item", "wheat"));
		check(feed.text().contains("livestock action=breed target=cow"), "欄外餵成年牛應改指向 livestock：" + feed.text());
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"改指向時不該去開門");

		k.cmd("tp @p " + TestKit.pos(c.offset(8, 0, 1)));
		k.ctx.waitTicks(10);
		String inside = untilDone(k, k.ai.call(k.ctx, "use_on_entity", args("target", ids[1], "item", "shears")), 30);
		check(!inside.contains("livestock action="), "人在畜欄裡應照常剪：" + inside);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[1]) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh && sh.isSheared()),
			"羊應剪過毛：" + inside);
		System.out.println("[ok] 欄外對欄內動物的 hunt、剪毛、餵食改指向 livestock，欄內照常");
	}

	/**
	 * 對幾格外的羊用剪刀：走過去剪，把掉在旁邊的羊毛撿起來才算完成。
	 * 簡化：羊沒有 AI，站著不動；平地、沒有圍欄。
	 * 走近、只按一下、撿回掉落物另由離線的 {@code UseEntityTaskFlowTest} 驗(那裡的羊毛落在羊那一格)；這裡守原版的剪毛與噴出去的羊毛。
	 */
	private void shearCollectsWool(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:shears", 1);
		int id = k.server.computeOnServer(s -> {
			var sheep = net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(5, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			sheep.setNoAi(true);
			return sheep.getId();
		});
		k.ctx.waitTicks(10);
		try {
			String out = TestKit.untilDone(k, k.ai.call(k.ctx, "use_on_entity", args("target", id, "item", "shears")), 30);
			int wool = k.ctx.computeOnClient(mc -> Inv.count(mc.player, st -> st.is(net.minecraft.tags.ItemTags.WOOL)));
			boolean sheared = k.server.computeOnServer(s -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh && sh.isSheared());
			check(out.contains("task_done: task=use_on_entity") && sheared, "應該走過去把羊剪了：" + out);
			check(wool >= 1 && out.contains("inv_change=") && out.contains("_wool"), "剪下的羊毛應該撿起來並回報：wool=" + wool + " " + out);
			System.out.println("[ok] use_on_entity 走過去剪羊並撿起羊毛");
		} finally {
			k.server.runOnServer(s -> {
				var e = s.overworld().getEntity(id);
				if (e != null) e.discard();
			});
			k.cmd("kill @e[type=item,distance=..16]");
		}
	}

	/**
	 * herd 帶到一半被反射接手：交還後接著把羊帶進圍欄、關門，自己在欄外。
	 * 簡化：反射接手用 suspend/resume 代替；場地與 herd_sheep_through_gate 相同。
	 */
	private void herdResumesAfterTakeover(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(5, 0, -2), to = c.offset(8, 0, 2), gate = c.offset(4, 0, 0);
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 5) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 8) + " " + y + " " + (c.getZ() + 2) + " minecraft:air");
		k.cmd("setblock " + TestKit.pos(gate) + " minecraft:oak_fence_gate[facing=west]");
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(-6, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(-6, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.cmd("item replace entity @p weapon.offhand with minecraft:wheat 2");
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		int mark = TestKit.mark(k);
		var herd = k.ai.call(k.ctx, "herd", args("target", "sheep", "count", 2,
			"from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "wait_sec", 0));
		check(herd.ok(), "herd 沒能開始：" + herd.text());
		// 等走到羊旁邊(羊開始跟)才接手
		boolean near = k.waitUntil(400, mc -> {
			for (int id : ids) {
				var e = mc.level.getEntity(id);
				if (e != null && e.distanceToSqr(mc.player) < 16) return true;
			}
			return false;
		});
		boolean taken = k.ctx.computeOnClient(mc -> k.agent().tasks.suspend());
		check(near && taken, "應該在走到羊旁邊時被接手：near=" + near + " suspended=" + taken);
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String text = TestKit.untilEnds(k, herd.text(), 180);
		boolean inside = k.server.computeOnServer(s -> {
			for (int id : ids) {
				var e = s.overworld().getEntity(id);
				if (e == null) return false;
				BlockPos b = e.blockPosition();
				if (b.getX() < from.getX() || b.getX() > to.getX() || b.getZ() < from.getZ() || b.getZ() > to.getZ()) return false;
			}
			return true;
		});
		// 失敗時印出當次行動記錄：過不了門時有 gate_blocked(卡在哪一段、人的位置、門格裡的動物數)
		if (!text.contains("task_done: task=herd") || !inside) System.out.println(TestKit.since(k, mark));
		check(text.contains("task_done: task=herd") && text.contains("brought=2") && inside, "交還後應該把 2 隻羊都帶進圍欄：inside=" + inside + " " + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(gate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> mc.player.getX() < gate.getX() + 1), "自己應在圍欄外：" + text);
		System.out.println("[ok] herd 帶到一半被接手，交還後接著把羊帶進圍欄並關門");
	}

	/**
	 * livestock 宰殺到一半被反射接手：交還後已殺的不重算、不多殺，做完出欄關門。
	 * 簡化：反射接手用 suspend/resume 代替；5 頭成年牛、殺 2 留 2，多殺會剩不到 3 頭。牛有沒有從門邊溜出去由其他畜欄情境看。
	 */
	private void livestockResumesAfterTakeover(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		int[] ids = k.server.computeOnServer(s -> {
			int[] out = new int[5];
			for (int i = 0; i < 5; i++) {
				out[i] = net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(6 + i % 3, 0, i / 3), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId();
			}
			return out;
		});
		java.util.function.Supplier<Integer> alive = () -> k.server.computeOnServer(s -> {
			int n = 0;
			for (int id : ids) {
				if (s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.cow.Cow cow && cow.isAlive()) n++;
			}
			return n;
		});
		k.give("minecraft:iron_sword", 1);
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		var cull = k.ai.call(k.ctx, "livestock", args("action", "cull", "target", "cow", "count", 2, "keep", 2,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)), "wait_sec", 0));
		check(cull.ok(), "livestock 沒能開始：" + cull.text());
		int left = 5;
		for (int i = 0; i < 600 && left == 5; i++) {
			left = alive.get();
			if (left == 5) k.ctx.waitTick();
		}
		boolean taken = k.ctx.computeOnClient(mc -> k.agent().tasks.suspend());
		check(left == 4 && taken, "應該在殺了第一頭之後被接手：alive=" + left + " suspended=" + taken);
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String text = TestKit.untilEnds(k, cull.text(), 120);
		int remaining = alive.get();
		check(text.contains("task_done: task=livestock") && remaining == 3, "交還後應該只再殺 1 頭(共 2 頭、剩 3 頭)：alive=" + remaining + " " + text);
		check(text.contains("killed=2"), "已殺的數量應該保留：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		System.out.println("[ok] livestock 宰殺到一半被接手，交還後不多殺，做完出欄關門");
	}
}
