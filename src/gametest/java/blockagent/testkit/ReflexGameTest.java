package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

import java.nio.file.Files;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.gotoArgs;

/**
 * 反射：進食、墜落、自衛、避岩漿。在超平坦平地上製造狀況，從遊戲狀態、事件和 ActionLog 驗證。
 */
@SuppressWarnings("UnstableApiUsage")
public class ReflexGameTest implements FabricClientGameTest {
	/** 這個世界的朋友(要用到才生出來；換世界時清掉)。 */
	private TestKit.Friend friend;

	private TestKit.Friend friend(TestKit k, BlockPos c) {
		if (friend == null) friend = k.spawnFriend("Ming", c.east(2));
		return friend;
	}

	@Override
	public void runTest(ClientGameTestContext ctx) {
		TestKit.Suite suite = new TestKit.Suite(ctx, "ReflexGameTest");
		try (var arena = suite.arena(k -> {
			friend = null;
			BlockPos c = k.myPos();
			k.flatArena(c, 16);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 16))) {
			arena.test("eat_picks_food", (k, c) -> eatReflex(k));
			arena.test("fall_keeps_task", this::fallKeepsTask);
			arena.test("self_defense_picks_drops", this::selfDefenseCollectsNearbyDrops);
			arena.test("lava_avoid_gives_up", this::lavaAvoidGivesUp);
			arena.test("lava_avoid_no_path", this::lavaAvoidNoPath);
		}
		suite.finish();
	}

	/**
	 * 進食反射：飢餓度 10、身上有 1 塊腐肉和 10 根胡蘿蔔時吃胡蘿蔔，
	 * 不會因為結束條件改看腐肉的數量而每 2 tick 開始又中止。
	 * 簡化：飢餓度用指令直接設成 10；沒有怪、沒有任務在跑，只有進食反射自己。
	 */
	private void eatReflex(TestKit k) throws Exception {
		k.clearInventory();
		k.give("minecraft:rotten_flesh", 1);
		k.give("minecraft:carrot", 10);
		k.ctx.waitTicks(5);
		var logFile = k.agent().log.file();
		long before = Files.readAllLines(logFile).stream().filter(l -> l.contains("eat_start")).count();
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(10));
		// 先等客戶端看到飢餓度掉下來，不然一開始就以為吃飽了
		check(k.waitUntil(40, mc -> mc.player.getFoodData().getFoodLevel() <= 10), "客戶端沒收到飢餓度變化");
		check(k.waitUntil(300, mc -> mc.player.getFoodData().getFoodLevel() >= 15), "進食反射沒有把飢餓度吃回來");
		k.ctx.waitTicks(10);
		long starts = Files.readAllLines(logFile).stream().filter(l -> l.contains("eat_start")).count() - before;
		int carrots = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.CARROT));
		int flesh = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.ROTTEN_FLESH));
		check(flesh == 1, "飢餓度還高時不應該吃腐肉");
		check(carrots < 10, "應該吃了胡蘿蔔");
		check(starts <= (10 - carrots) + 1, "進食反射反覆開始又中止：開始 " + starts + " 次，只吃了 " + (10 - carrots) + " 根胡蘿蔔");
		k.clearInventory();
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		System.out.println("[ok] 進食反射吃了 " + (10 - carrots) + " 根胡蘿蔔，開始 " + starts + " 次");
	}

	/**
	 * 跟隨中從高處掉下：水桶反射接住，落地後原本的跟隨任務還在。
	 * 簡化：朋友是不動、沒有重力的假玩家；用 tp 把玩家放到 11 格高，不是走著掉下去；落點是平的石頭地。
	 */
	private void fallKeepsTask(TestKit k, BlockPos c) {
		TestKit.Friend friend = friend(k, c);
		k.onServer(s -> {
			friend.player.clearSleepingPos();
			friend.player.setPose(Pose.STANDING);
			friend.player.setNoGravity(true);
			friend.player.snapTo(c.getX() + 0.5, c.getY(), c.getZ() + 0.5);
		});
		k.ctx.waitTicks(5);
		k.give("minecraft:water_bucket", 1);
		var follow = k.ai.call(k.ctx, "follow", args("player", friend.name, "distance", 2, "max_sec", 15, "wait_sec", 0));
		check(follow.ok(), "跟隨任務無法啟動：" + follow.text());
		var task = k.agent().tasks.current();
		k.cmd("tp @p " + TestKit.pos(c.above(11)));
		check(k.waitUntil(100, mc -> k.agent().reflexes.active() == blockagent.game.reflex.Reflexes.Kind.FALL),
			"主世界墜落應觸發水桶反射");
		check(k.waitUntil(100, mc -> mc.player.onGround() && k.agent().reflexes.active() == null)
				&& k.agent().tasks.current() == task,
			"確認落地後應保留原本的任務");
		k.ai.call(k.ctx, "stop");
		k.setBlock(c, Blocks.AIR.defaultBlockState());
		k.agent().events.drainAll();
		System.out.println("[ok] 落地後保留原本的跟隨任務");
	}

	/**
	 * 自衛打死近處的骷髏後，順手撿起牠掉的骨頭才結束反射。
	 * 簡化：骷髏沒有 AI(不走、不射箭)、只有 6 血，挨打是用 /damage 指令假造的；穿全套鐵甲拿鐵劍；骨頭一定會掉。
	 */
	private void selfDefenseCollectsNearbyDrops(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("time set 1000");
		k.clearInventory();
		for (String part : new String[]{"helmet", "chestplate", "leggings", "boots"}) {
			k.give("minecraft:iron_" + part, 1);
		}
		k.give("minecraft:iron_sword", 1);
		k.ctx.waitTicks(5);
		// 先啟動往西走的 goto；若自衛未順手撿取，結束後立刻往西走開就會漏掉東側骷髏掉落的骨頭
		BlockPos westGoal = c.west(12);
		var go = k.ai.call(k.ctx, "goto", gotoArgs(westGoal, 0));
		check(go.ok(), "測試 goto 無法啟動：" + go.text());
		k.cmd("summon minecraft:skeleton " + TestKit.pos(c.east(3)) + " {NoAI:1b,Health:6.0f,PersistenceRequired:1b}");
		k.onServer(s -> s.overworld().getEntities(EntityTypes.SKELETON, mob -> mob.isAlive()).forEach(mob -> {
			mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
			mob.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.LEATHER_HELMET));
			mob.setDropChance(EquipmentSlot.HEAD, 0.0f);
			mob.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.BONE));
			mob.setGuaranteedDrop(EquipmentSlot.OFFHAND);
			mob.setAggressive(true);
		}));
		k.cmd("damage @p 1 minecraft:mob_attack by @e[type=minecraft:skeleton,limit=1]");
		check(k.waitUntil(20 * 12, mc -> mc.player.getInventory().countItem(Items.BONE) >= 1
			&& k.agent().reflexes.active() == null),
			"自衛擊殺近處骷髏後應順手撿起骨頭再結束反射");
		k.ai.call(k.ctx, "stop");
		k.cmd("kill @e[type=minecraft:skeleton]");
		k.cmd("kill @e[type=minecraft:item]");
		System.out.println("[ok] 自衛擊殺後安全順手撿取戰利品");
	}

	/**
	 * 窄廊兩端地板凹槽都是岩漿、拉不開 3 格：避岩漿要很快收手，不原地等 30 秒。
	 * 簡化：窄廊是基岩蓋的、岩漿只有兩格，用 tp 直接放進去，不是走進去；沒有任務在跑。
	 */
	private void lavaAvoidGivesUp(TestKit k, BlockPos c) {
		BlockPos base = c.offset(-6, 0, -6);
		// 情境 1：1×4 窄廊兩端地板凹槽各有岩漿(dx=-4 與 dx=+1，dy=-1)，玩家從 dx=0 退到 dx=-2 後雖距岩漿仍 ≤ 3 格，但已非相鄰且無法再遠離，應迅速結束
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				k.setBlock(base.offset(dx, -2, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, -1, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, 2, dz), Blocks.BEDROCK.defaultBlockState());
				if (dz != 0 || dx == -5 || dx == 2) {
					k.setBlock(base.offset(dx, 0, dz), Blocks.BEDROCK.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.BEDROCK.defaultBlockState());
				} else {
					k.setBlock(base.offset(dx, 0, dz), Blocks.AIR.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.AIR.defaultBlockState());
				}
			}
		}
		k.setBlock(base.offset(1, -1, 0), Blocks.LAVA.defaultBlockState());
		k.setBlock(base.offset(-4, -1, 0), Blocks.LAVA.defaultBlockState());
		k.agent().events.drainAll();
		k.cmd("tp @p " + TestKit.pos(base));
		String ev1 = k.eventsUntil("reflex=lava_avoid", 10);
		check(ev1.contains("reflex=lava_avoid") && !ev1.contains("gave_up_after_30s"),
			"避岩漿在無法拉開 3 格外的窄廊不應發呆到 30 秒：" + ev1);

		// 清理場地並把玩家移回安全處
		k.cmd("tp @p " + TestKit.pos(c));
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dy = 0; dy <= 2; dy++) {
					k.setBlock(base.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
				}
				k.setBlock(base.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
			}
		}
		System.out.println("[ok] 避岩漿反射在窄廊迅速結束，不會原地發呆 30 秒");
	}

	/**
	 * 被基岩圍在 1×1 格、旁邊凹槽是岩漿：避岩漿回 result=no_path 收手，之後不立刻再觸發。
	 * 簡化：同 lava_avoid_gives_up 的窄廊，再用基岩封成 1×1；用 tp 直接放進去。
	 */
	private void lavaAvoidNoPath(TestKit k, BlockPos c) {
		BlockPos base = c.offset(-6, 0, -6);
		// 先蓋跟 lava_avoid_gives_up 一樣的窄廊
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				k.setBlock(base.offset(dx, -2, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, -1, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, 2, dz), Blocks.BEDROCK.defaultBlockState());
				if (dz != 0 || dx == -5 || dx == 2) {
					k.setBlock(base.offset(dx, 0, dz), Blocks.BEDROCK.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.BEDROCK.defaultBlockState());
				} else {
					k.setBlock(base.offset(dx, 0, dz), Blocks.AIR.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.AIR.defaultBlockState());
				}
			}
		}
		k.setBlock(base.offset(1, -1, 0), Blocks.LAVA.defaultBlockState());
		k.setBlock(base.offset(-4, -1, 0), Blocks.LAVA.defaultBlockState());
		// 再封成 1×1 格，旁邊凹槽是岩漿：應迅速回 result=no_path 並進入靜默，不把 AI 卡在 BUSY
		k.setBlock(base.offset(-1, 0, 0), Blocks.BEDROCK.defaultBlockState());
		k.setBlock(base.offset(-1, 1, 0), Blocks.BEDROCK.defaultBlockState());
		k.ctx.waitTicks(2);
		k.agent().events.drainAll();
		k.cmd("tp @p " + TestKit.pos(base));
		String ev2 = k.eventsUntil("reflex=lava_avoid", 10);
		check(ev2.contains("result=no_path"), "無路可退時避岩漿應以 result=no_path 迅速結束：" + ev2);
		String self = k.ai.call(k.ctx, "get_self", args()).text();
		check(!self.contains("active=lava_avoid"), "no_path 收手後靜默期內不應立刻重觸發把 AI 卡住：" + self);

		// 清理場地並把玩家移回安全處
		k.cmd("tp @p " + TestKit.pos(c));
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dy = 0; dy <= 2; dy++) {
					k.setBlock(base.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
				}
				k.setBlock(base.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
			}
		}
		System.out.println("[ok] 避岩漿反射在受困時迅速結束");
	}
}
