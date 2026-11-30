package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * T21：瞄準射擊與投擲(docs/SPEC.md S4.2n、S7.7)。平地上：弓射木按鈕、弓射殭屍打死就停、
 * 珍珠丟到遠處的地板(扣 5 血)與丟向岩漿被拒、朋友擋在玻璃屋頂下的線上時不丟、
 * 有害藥水附近有村民時不丟而治療藥水可以丟給朋友、use_item 不再直接丟雪球、終界水晶太近不射退遠再射。
 * 只跑這個：{@code ./gradlew runClientGameTest -PtestOnly=ShootGameTest}(-PtestCase=button,zombie… 只跑其中幾個)
 */
@SuppressWarnings("UnstableApiUsage")
public class ShootGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		if (TestKit.skip("ShootGameTest")) return;
		try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
			TestKit k = new TestKit(ctx, sp);
			BlockPos c = k.myPos();
			k.cmd("difficulty easy");
			k.cmd("time set day");
			k.cmd("gamerule mob_griefing false");
			k.flatArena(c, 20);
			k.start();
			if (TestKit.runCase("button")) bowPressesButton(k, c);
			if (TestKit.runCase("zombie")) bowStopsWhenTargetDies(k, c);
			if (TestKit.runCase("pearl")) pearlTeleportsAndRefusesLava(k, c);
			if (TestKit.runCase("protected")) friendInLineBlocksTheThrow(k, c);
			if (TestKit.runCase("potion")) harmfulPotionNearVillagerRefused(k, c);
			if (TestKit.runCase("use_item")) useItemPointsToShoot(k, c);
			if (TestKit.runCase("crystal")) crystalTooCloseThenShot(k, c);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	private static void reset(TestKit k, BlockPos c) {
		k.ai.call(k.ctx, "stop");
		k.cmd("kill @e[type=!minecraft:player]");
		k.clearInventory();
		k.onServer(s -> k.me(s).setHealth(k.me(s).getMaxHealth()));
		k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
		k.ctx.waitTicks(5);
	}

	private static String finish(TestKit k, McpTestClient.Result r) {
		check(r.ok(), "shoot 開始失敗：" + r.text());
		if (!r.text().contains("WAIT task_running")) return r.text();
		return r.text() + "\n" + k.eventsUntil("task_", 30);
	}

	private static McpTestClient.Result shootAt(TestKit k, String item, BlockPos b, Object... more) {
		Object[] a = new Object[8 + more.length];
		Object[] base = {"item", item, "x", b.getX(), "y", b.getY(), "z", b.getZ()};
		System.arraycopy(base, 0, a, 0, 8);
		System.arraycopy(more, 0, a, 8, more.length);
		return k.ai.call(k.ctx, "shoot", args(a));
	}

	private static int count(TestKit k, net.minecraft.world.item.Item item) {
		return k.server.computeOnServer(s -> k.me(s).getInventory().countItem(item));
	}

	/** 弓射 12 格外牆上的木按鈕(沒有碰撞箱，箭穿過去撞牆時按下)。 */
	private void bowPressesButton(TestKit k, BlockPos c) {
		reset(k, c);
		k.give("bow", 1);
		k.give("arrow", 8);
		BlockPos wall = c.offset(12, 1, 0), button = c.offset(11, 1, 0);
		k.setBlock(wall, Blocks.STONE.defaultBlockState());
		k.cmd("setblock " + TestKit.pos(button) + " minecraft:oak_button[face=wall,facing=west]");
		k.ctx.waitTicks(4);
		String out = finish(k, shootAt(k, "bow", button));
		check(out.contains("task_done") && out.contains("shots=1"), "T21 弓射按鈕應完成一發：" + out);
		boolean pressed = k.server.computeOnServer(s -> s.overworld().getBlockState(button).getValue(BlockStateProperties.POWERED));
		check(pressed, "T21 按鈕應被箭按下：" + out);
		System.out.println("[ok] T21 弓射木按鈕");
	}

	/** 殭屍只有 4 血：count=3 射中一發就死，提早結束。 */
	private void bowStopsWhenTargetDies(TestKit k, BlockPos c) {
		reset(k, c);
		k.give("bow", 1);
		k.give("arrow", 8);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(0, 0, 15)) + " {NoAI:1b,Health:4f,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		String out = finish(k, k.ai.call(k.ctx, "shoot", args("item", "bow", "target", "zombie", "count", 3)));
		check(out.contains("hits=1") && out.contains("target_alive=false") && !out.contains("shots=3"),
			"T21 殭屍死了應提早結束：" + out);
		System.out.println("[ok] T21 弓射殭屍、打死就停");
	}

	/** 珍珠丟到 10 格外的地板：傳送過去、扣 5 血；落點是岩漿時不丟、珍珠不少。 */
	private void pearlTeleportsAndRefusesLava(TestKit k, BlockPos c) {
		reset(k, c);
		k.give("ender_pearl", 2);
		BlockPos lava = c.offset(-8, -1, 0);
		k.setBlock(lava, Blocks.LAVA.defaultBlockState());
		k.ctx.waitTicks(4);
		k.expectError(shootAt(k, "ender_pearl", lava), "INVALID_ARGUMENT", "T21 珍珠丟向岩漿");
		check(count(k, Items.ENDER_PEARL) == 2, "T21 被拒時珍珠不該少");
		k.setBlock(lava, Blocks.STONE.defaultBlockState());
		BlockPos floor = c.offset(0, -1, 10);
		String out = finish(k, shootAt(k, "ender_pearl", floor));
		check(out.contains("teleported="), "T21 珍珠應回報傳送：" + out);
		BlockPos at = k.server.computeOnServer(s -> k.me(s).blockPosition());
		check(Math.abs(at.getZ() - (c.getZ() + 10)) <= 1 && Math.abs(at.getX() - c.getX()) <= 1, "T21 應傳送到地板附近，實際 " + at);
		float hp = k.server.computeOnServer(s -> k.me(s).getHealth());
		check(hp <= 15.5f, "T21 珍珠落地應扣 5 血，實際 " + hp);
		System.out.println("[ok] T21 珍珠傳送與岩漿落點");
	}

	/** 玻璃屋頂下，朋友站在丟向殭屍的線上：高弧線被屋頂擋，低弧線先碰到朋友，不丟。 */
	private void friendInLineBlocksTheThrow(TestKit k, BlockPos c) {
		reset(k, c);
		k.give("snowball", 4);
		k.cmd("fill " + TestKit.pos(c.offset(1, 3, -2)) + " " + TestKit.pos(c.offset(14, 3, 2)) + " minecraft:glass");
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(12, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		var friend = k.spawnFriend("ShootFriend", c.offset(6, 0, 0));
		try {
			var r = k.ai.call(k.ctx, "shoot", args("item", "snowball", "target", "zombie"));
			k.expectError(r, "RULE_PROTECTED_ENTITY", "T21 朋友擋在線上");
			k.ctx.waitTicks(10);
			int flying = k.server.computeOnServer(s -> s.overworld().getEntitiesOfClass(Projectile.class, new AABB(c).inflate(20)).size());
			check(flying == 0 && count(k, Items.SNOWBALL) == 4, "T21 被擋下時不該丟出雪球");
			System.out.println("[ok] T21 朋友在線上時不丟");
		} finally {
			friend.moveTo(c.getX() - 15, c.getY(), c.getZ() - 15);
			k.cmd("fill " + TestKit.pos(c.offset(1, 3, -2)) + " " + TestKit.pos(c.offset(14, 3, 2)) + " minecraft:air");
		}
	}

	/** 虛弱噴濺藥水：目標旁邊有村民時不丟；治療藥水丟到朋友腳下可以。 */
	private void harmfulPotionNearVillagerRefused(TestKit k, BlockPos c) {
		reset(k, c);
		k.give("splash_potion[potion_contents={potion:\"minecraft:weakness\"}]", 1);
		k.give("splash_potion[potion_contents={potion:\"minecraft:healing\"}]", 1);
		// 藥水初速只有 0.5，平地丟不到 5 格：瞄殭屍腳下的地板(自己在 4 格範圍外)
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(5, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("summon minecraft:villager " + TestKit.pos(c.offset(6, 0, 1)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var r = shootAt(k, "splash_potion", c.offset(5, -1, 0), "match", "weakness");
		k.expectError(r, "RULE_PROTECTED_ENTITY", "T21 有害藥水旁邊有村民");
		var friend = k.spawnFriend("PotionFriend", c.offset(0, 0, 3));
		try {
			String out = finish(k, shootAt(k, "splash_potion", c.offset(0, -1, 3), "match", "healing"));
			check(out.contains("shots=1") && out.contains("affected=") && out.contains("player"), "T21 治療藥水應丟到朋友身邊：" + out);
			System.out.println("[ok] T21 有害藥水避開村民、治療藥水可丟給朋友");
		} finally {
			friend.moveTo(c.getX() - 15, c.getY(), c.getZ() + 15);
		}
	}

	private void useItemPointsToShoot(TestKit k, BlockPos c) {
		reset(k, c);
		k.give("snowball", 1);
		var r = k.ai.call(k.ctx, "use_item", args("item", "snowball"));
		k.expectError(r, "INVALID_ARGUMENT", "T21 use_item 不給座標丟雪球");
		check(r.text().contains("shoot"), "T21 應提示改用 shoot：" + r.text());
		check(count(k, Items.SNOWBALL) == 1, "T21 雪球不該被丟出去");
	}

	/** 終界水晶 8 格內不射；退到 14 格外射爆。換一塊空地，免得爆炸影響其他情境。 */
	private void crystalTooCloseThenShot(TestKit k, BlockPos c) {
		BlockPos c2 = c.offset(60, 0, 0);
		k.flatArena(c2, 18);
		reset(k, c2);
		k.give("bow", 1);
		k.give("arrow", 8);
		k.cmd("summon minecraft:end_crystal " + TestKit.pos(c2.offset(8, 0, 0)) + " {ShowBottom:0b}");
		k.ctx.waitTicks(5);
		var near = k.ai.call(k.ctx, "shoot", args("item", "bow", "target", "end_crystal"));
		k.expectError(near, "INVALID_ARGUMENT", "T21 水晶太近");
		k.cmd("tp @p " + TestKit.pos(c2.offset(-6, 0, 0)) + " -90 0");
		k.ctx.waitTicks(5);
		String out = finish(k, k.ai.call(k.ctx, "shoot", args("item", "bow", "target", "end_crystal")));
		check(out.contains("hits=1"), "T21 退遠後應射中水晶：" + out);
		int left = k.server.computeOnServer(s -> s.overworld().getEntitiesOfClass(EndCrystal.class, new AABB(c2).inflate(20)).size());
		check(left == 0, "T21 水晶應被射爆");
		System.out.println("[ok] T21 終界水晶太近不射、退遠射爆");
	}
}
