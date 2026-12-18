package blockagent.testkit.combat;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.combat.Posture;
import blockagent.game.combat.Combat;
import blockagent.game.combat.ShieldGuard;
import blockagent.game.reflex.Reflexes;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.alive;
import static blockagent.testkit.TestKit.anyReflex;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.review;
import static blockagent.testkit.TestKit.disableNaturalRegen;
import static blockagent.testkit.TestKit.fightCleanUp;
import static blockagent.testkit.TestKit.fmtD;
import static blockagent.testkit.TestKit.gearUp;
import static blockagent.testkit.TestKit.giveIronArmor;
import static blockagent.testkit.TestKit.logTail;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.mobCount;
import static blockagent.testkit.TestKit.nearestGroupMob;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.spawnStationaryArcher;
import static blockagent.testkit.TestKit.summaries;
import static blockagent.testkit.TestKit.summaryOf;
import static blockagent.testkit.TestKit.waitFor;
import static blockagent.testkit.TestKit.waitLog;
import static blockagent.testkit.TestKit.watchFire;

/**
 * 通用近戰、舉盾、群戰、脫戰與地形避讓：自衛與 hunt 的一般接敵流程。夜裡在平地放真的怪，從遊戲狀態和 ActionLog 驗證。
 * 特定怪物的專項機制與投射物反彈見 {@link MobCombatGameTest}。
 * 全部是耗時的情境，-PtestOnly 列了這個類別、給了 -PtestCase 或 -PcombatTest=true 才跑。
 * <p>
 * hunt 的走近、出劍節奏、撿掉落物、被追時先出手、困難難度撤退、游去打水面上的目標，另由離線的 {@code HuntTaskFlowTest} 驗；
 * 它的怪沒有原版 AI，不能頂替這裡。這裡守原版的怪、跳劈暴擊、岩漿與深水旁的地形、只打指定的目標。
 */
@SuppressWarnings("UnstableApiUsage")
public class MeleeGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "MeleeGameTest");
		try (var arena = suite.optInFightArena()) {
			arena.test("hard_hunt", (k, c) -> {
				if (k.difficulty() == Difficulty.HARD) hardHuntWithdraws(k, c);
				else System.out.println("[skip] hard_hunt 只在困難難度跑");
			});
			arena.test("unarmed_skeleton", (k, _) -> unarmedDoesNotChargeSkeleton(k));
			arena.test("unarmed_two_zombies", (k, _) -> unarmedDisengagesFromTwoZombies(k));
			arena.test("unarmed_one_zombie", (k, _) -> unarmedBeatsOneZombie(k));
			arena.test("crit", (k, _) -> huntUsesJumpCrits(k));
			arena.test("shield", (k, _) -> shieldBlocksSkeletonAndAutoEquips(k));
			arena.test("mixed", (k, _) -> zombieAndSkeletonTogether(k));
			arena.test("chase", (k, _) -> outmatchedChase(k));
			arena.test("group_geared", (k, _) -> gearedVsGroup(k));
			arena.test("group_cover", (k, c) -> unarmedEscapesGroupWithCover(k, c));
			arena.test("ring_unarmed", (k, _) -> surroundedOnAllSides(k, false));
			arena.test("ring_geared", (k, _) -> surroundedOnAllSides(k, true));
			arena.test("melee_lava", (k, c) -> meleeNextToLava(k, c, false));
			arena.test("melee_lava_spots", (k, c) -> meleeNextToLava(k, c, true));
			arena.test("deep_water", (k, c) -> avoidDeepWaterPursuit(k, c));
			arena.test("shallow_water", (k, c) -> canHuntInShallowWater(k, c));
			arena.test("retarget", (k, c) -> continueDefenseAfterKill(k, c));
			arena.test("ranged_pursuit", (k, c) -> rangedPursuit(k, c));
			arena.test("ground_fire", (k, c) -> fightAcrossGroundFire(k, c));
			arena.test("flank_melee", (k, _) -> burningZombieFromBehind(k));
			arena.test("hunt_keeps_target", (k, c) -> huntKeepsRequestedTarget(k, c));
			arena.test("dodge_crossfire", (k, c) -> dodgeWhileExposedOnBothSides(k, c));
			arena.test("defense_no_scaffold", (k, c) -> defenseWalksOnlyInsidePen(k, c));
		}
		suite.finish();
	}

	/**
	 * 困難模式空手 hunt 殭屍：評估打不贏就不出手、安全收手，自己沒死、殭屍還在。
	 * 簡化：殭屍沒有 AI、站在 3 格外；只在 -PtestDifficulty=hard 時跑。
	 */
	private void hardHuntWithdraws(TestKit k, BlockPos c) throws Exception {
		int mark = mark(k);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.east(3)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var result = k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 30));
		String log = since(k, mark);
		check(result.text().contains("withdrew from an unsafe fight") && log.contains("hunt_odds")
			&& !log.contains("hunt_attack") && alive(k) && mobCount(k, EntityTypes.ZOMBIE) == 1,
			"困難模式空手狩獵應先安全脫身：" + result.text() + "\n" + log);
		System.out.println("[ok] 困難模式的 hunt 會從勝算不足的戰鬥脫身");
	}

	/**
	 * 空手沒盾遇到骷髏，不衝過去(不出現 charge、也沒有出手)，改成躲或拉開距離。
	 * 簡化：只有一隻骷髏，平地沒有掩體。
	 */
	private void unarmedDoesNotChargeSkeleton(TestKit k) throws Exception {
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~10 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		check(waitLog(k, mark, "self_defense_start", 20 * 10), "骷髏 10 格外瞄準時應該觸發自衛：" + since(k, mark));
		k.ctx.waitTicks(20 * 4);
		String log = since(k, mark);
		check(log.contains("hide_from_skeleton") || log.contains("back_off"), "空手對骷髏應該躲起來或拉開距離：" + log);
		check(!log.contains("skeleton：charge"), "空手沒盾不應該衝過去打骷髏：" + log);
		System.out.println("[ok] 空手遇到骷髏：躲或拉開距離，不衝");
	}

	/**
	 * 空手沒甲對 2 隻殭屍打不贏，拉開距離(disengage_outmatched)，不出手。
	 * 簡化：兩隻殭屍一起生在 5 格外。
	 */
	private void unarmedDisengagesFromTwoZombies(TestKit k) throws Exception {
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~1 {PersistenceRequired:1b}");
		check(waitLog(k, mark, "disengage_outmatched", 20 * 15), "空手對 2 隻殭屍應該拉開距離：" + since(k, mark));
		String log = since(k, mark);
		check(!log.contains("self_defense_attack"), "打不贏的時候不應該出手：" + log);
		System.out.println("[ok] 空手對 2 隻殭屍：disengage_outmatched");
	}

	/**
	 * 空手、滿血、沒甲對 1 隻殭屍打得贏(預估掉 7.5 血)：照打而且打死。
	 * 簡化：一隻殭屍生在 4 格外。
	 */
	private void unarmedBeatsOneZombie(TestKit k) throws Exception {
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~4 ~ ~ {PersistenceRequired:1b}");
		if (k.difficulty() == Difficulty.HARD) {
			boolean escaped = waitFor(k, 20 * 25, () -> nearestGroupMob(k) > 16 && !anyReflex(k));
			String log = since(k, mark);
			check(escaped && alive(k) && log.contains("disengage_outmatched") && !log.contains("self_defense_attack"),
				"困難模式空手對殭屍應拉開距離：" + log);
			System.out.println("[ok] 困難模式空手甩掉單隻殭屍");
			return;
		}
		boolean dead = waitFor(k, 20 * 40, () -> mobCount(k, EntityTypes.ZOMBIE) == 0);
		String log = since(k, mark);
		check(dead, "空手滿血對 1 隻殭屍應該打得死：" + log);
		check(log.contains("self_defense_attack") && !log.contains("disengage_outmatched"), "應該照打，不是拉開距離：" + log);
		check(alive(k), "打殭屍時不應該死掉");
		System.out.println("[ok] 空手滿血打死 1 隻殭屍");
	}

	/**
	 * 跳劈：拿石劍 hunt 一隻不會動的殭屍，至少有一下是暴擊，而且有 fight_summary。
	 * 簡化：殭屍沒有 AI、站在 3 格外不動。
	 */
	private void huntUsesJumpCrits(TestKit k) throws Exception {
		k.give("minecraft:stone_sword", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~3 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var r = k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 30));
		String log = since(k, mark);
		// 只驗證戰鬥本身；撿不撿得到掉落物是 hunt 另外的事
		check(mobCount(k, EntityTypes.ZOMBIE) == 0, "hunt 應該打死殭屍：" + r.text() + "\n" + log);
		check(log.contains("hunt_attack") && log.contains(" crit"), "拿劍應該跳劈(紀錄有 crit)：" + log);
		check(log.contains("fight_summary") && log.matches("(?s).*crits=[1-9].*"), "fight_summary 應該記到暴擊：" + log);
		System.out.println("[ok] 跳劈：hunt 拿石劍有暴擊");
	}

	/**
	 * 自動備戰：背包裡有鐵甲、盾牌和石劍(都沒穿)，骷髏出現時自動穿上；牠射箭時盾牌擋下(盾牌耐久減少)，
	 * 而且最後打死牠、自己沒死。血量只印出來。
	 * 簡化：只有一隻骷髏，11 格外、平地。
	 */
	private void shieldBlocksSkeletonAndAutoEquips(TestKit k) throws Exception {
		// 一般難度：骷髏的箭傷害 ≥ 3，盾牌擋下才會扣耐久，看得出擋到了
		k.difficulty("normal");
		for (String item : List.of("iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots", "shield", "stone_sword")) {
			k.give("minecraft:" + item, 1);
		}
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~11 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		boolean geared = k.waitUntil(20 * 5, mc -> mc.player.getItemBySlot(EquipmentSlot.CHEST).is(Items.IRON_CHESTPLATE)
			&& mc.player.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS));
		check(geared, "骷髏出現時應該自動穿上鐵甲、把盾牌換到副手：" + since(k, mark));
		boolean dead = waitFor(k, 20 * 60, () -> mobCount(k, EntityTypes.SKELETON) == 0);
		String log = since(k, mark);
		int shieldDamage = k.ctx.computeOnClient(mc -> mc.player.getOffhandItem().getDamageValue());
		check(dead, "全副武裝應該打死骷髏：" + log);
		check(alive(k), "全副武裝打骷髏不應該死");
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		// 箭瞄準放箭當下的位置：閃得開就側移，閃不開才舉盾
		boolean blocked = shieldDamage > 0 || log.matches("(?s).*shield_blocks=[1-9].*");
		check(blocked || log.contains("dodge_arrow"), "骷髏拉弓時應該閃開或舉盾擋下：" + log);
		k.difficulty("easy");
		System.out.println("[ok] 閃箭或擋箭(盾耐久 -" + shieldDamage + "、閃箭 " + log.contains("dodge_arrow") + ")、自動備戰、打死骷髏，血量 " + hp
			+ " | " + summaryOf(log, "skeleton"));
	}

	/**
	 * 混戰：殭屍貼身、骷髏在遠處射箭；全副武裝要兩隻都打死、自己沒死。
	 * 簡化：一隻殭屍 4 格外、一隻骷髏 12 格外，同時生出來。
	 */
	private void zombieAndSkeletonTogether(TestKit k) throws Exception {
		k.difficulty("normal");
		boolean hard = k.difficulty() == Difficulty.HARD;
		for (String item : List.of("iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots", "shield", "stone_sword")) {
			k.give("minecraft:" + item, 1);
		}
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~4 ~ ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~-12 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		boolean settled = waitFor(k, 20 * 60, () -> (groupCount(k) == 0 || hard && nearestGroupMob(k) > 16) && !anyReflex(k));
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.difficulty("easy");
		check(settled, "全副武裝應該打完混戰或在困難模式安全脫身：" + log);
		check(alive(k), "混戰不應該死(血量剩 " + hp + ")：" + log);
		if (hard) {
			System.out.println("[ok] 困難混戰：剩怪=" + groupCount(k) + " hp=" + hp + " | " + summaries(log));
			return;
		}
		System.out.println("[ok] 混戰：殭屍 + 骷髏都打死，血量 " + hp + " | " + summaries(log));
	}

	/**
	 * 空手被 2 隻殭屍追 30 秒：打不贏不出手、沒死。觸發自衛幾次、血量只印出來。
	 * 簡化：兩隻殭屍一起生在 5 格外；沒有任務，站著等牠們來。
	 */
	private void outmatchedChase(TestKit k) throws Exception {
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~1 {PersistenceRequired:1b}");
		k.ctx.waitTicks(20 * 30);
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		int starts = log.split("self_defense_start", -1).length - 1;
		int retreats = log.split("retreat_start", -1).length - 1;
		System.out.println("[data] 空手被 2 隻殭屍追 30 秒：self_defense_start=" + starts + " retreat_start=" + retreats + " hp=" + hp
			+ " | " + summaries(log));
		check(alive(k), "被追 30 秒不應該死：" + log);
		check(!log.contains("self_defense_attack"), "打不贏不應該出手：" + log);
		System.out.println("[ok] 空手被 2 隻殭屍追 30 秒：沒死、沒出手(自衛 " + starts + " 次，血量 " + hp + ")");
	}

	/**
	 * 全副武裝遇到一群(2 隻骷髏分在兩個方向 + 2 隻殭屍)：打得贏就打完、打不贏就脫身；不能死。
	 * 簡化：2 隻骷髏和 2 隻殭屍同時生在固定位置。
	 */
	private void gearedVsGroup(TestKit k) throws Exception {
		k.difficulty("normal");
		boolean hard = k.difficulty() == Difficulty.HARD;
		for (String item : List.of("iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots", "shield", "stone_sword")) {
			k.give("minecraft:" + item, 1);
		}
		int mark = mark(k);
		summonGroup(k);
		boolean settled = waitFor(k, 20 * 60, () -> (groupCount(k) == 0 || nearestGroupMob(k) > 16) && !anyReflex(k));
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.difficulty("easy");
		System.out.println("[data] 全副武裝對一群：剩 " + groupCount(k) + " 隻 hp=" + hp + " | " + odds(log) + summaries(log));
		check(alive(k), "全副武裝對一群不應該死：" + summaries(log));
		check(settled, "60 秒內應該打完或甩掉整群：" + summaries(log));
		if (hard) {
			System.out.println("[ok] 困難模式鐵裝對怪群：剩怪=" + groupCount(k) + " hp=" + hp);
			return;
		}
		// 鐵甲 + 盾 + 石劍：勝算夠(兩隻骷髏差 90 度，盾牌對著目標那隻)，應該打而不是跑。
		// 自衛只處理衝著自己來的；沒靠近的(16 格外、沒打過自己)不追，所以不要求全部打死
		int kills = TestKit.sumFightMetric(log, "kills=");
		String left = "skeleton=" + mobCount(k, EntityTypes.SKELETON) + " zombie=" + mobCount(k, EntityTypes.ZOMBIE);
		check(odds(log).isEmpty(), "全副武裝不應該決定脫身：" + odds(log) + " | " + summaries(log));
		check(kills >= 2, "全副武裝應該打死衝過來的(打死 " + kills + " 隻，剩 " + left + ")：" + summaries(log));
		check(groupCount(k) == 0 || nearestGroupMob(k) > 8, "結束時不應該還有怪貼在身邊(剩 " + left + ")");
		System.out.println("[ok] 全副武裝對一群：打死 " + kills + " 隻、剩 " + left + "，血量 " + hp);
	}

	/**
	 * 空手遇到同樣一群，場上有柱子：借掩護脫身、不衝骷髏、沒死。觸發自衛幾次、血量只印出來。
	 * 簡化：「掩體」是 12 根 1×1×3 的石柱，排成固定的圈。
	 */
	private void unarmedEscapesGroupWithCover(TestKit k, BlockPos c) throws Exception {
		// 一圈 1×1×3 的石柱，當掩體
		for (int[] o : new int[][]{{3, 3}, {-3, 3}, {3, -3}, {-3, -3}, {6, 0}, {-6, 0}, {0, 6}, {0, -6}, {8, 8}, {-8, 8}, {8, -8}, {-8, -8}}) {
			k.cmd("fill " + (c.getX() + o[0]) + " " + c.getY() + " " + (c.getZ() + o[1]) + " " + (c.getX() + o[0]) + " " + (c.getY() + 2) + " "
				+ (c.getZ() + o[1]) + " minecraft:stone");
		}
		int mark = mark(k);
		summonGroup(k);
		k.ctx.waitTicks(20 * 40);
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		int starts = log.split("self_defense_start", -1).length - 1;
		double nearest = nearestGroupMob(k);
		k.cmd("fill " + (c.getX() - 8) + " " + c.getY() + " " + (c.getZ() - 8) + " " + (c.getX() + 8) + " " + (c.getY() + 2) + " " + (c.getZ() + 8)
			+ " minecraft:air");
		System.out.println("[data] 空手對一群(有柱子)：self_defense_start=" + starts + " nearest=" + Math.round(nearest) + " hp=" + hp
			+ " | " + odds(log) + summaries(log));
		check(alive(k), "空手對一群不應該死：" + summaries(log));
		check(log.contains("hide_from_skeleton") || log.contains("back_off") || log.contains("disengage_outmatched"), "應該脫身：" + log);
		check(!log.contains("skeleton：charge"), "空手不應該衝骷髏：" + summaries(log));
		System.out.println("[ok] 空手借掩護脫身：自衛 " + starts + " 次，血量 " + hp + "，最近的怪 " + Math.round(nearest) + " 格");
	}

	/**
	 * 被遠程怪包圍(3 隻骷髏在 12 格外、每隔 120 度一隻，再加 2 隻殭屍從 5 格外過來)，空地沒有掩體，
	 * normal 難度、背包有麵包、滿血。盾牌只擋得了一個方向，也找不到三隻都看不到的位置。
	 * 空手：要跑出射程、甩掉整群；全副武裝：打得贏就打，打不贏也要脫身。兩種都不能死(死了又重生也算死)。
	 * 簡化：3 隻骷髏和 2 隻殭屍同時生在固定位置，平地沒有掩體。
	 */
	private void surroundedOnAllSides(TestKit k, boolean geared) throws Exception {
		String label = geared ? "全副武裝被遠程包圍" : "空手被遠程包圍";
		k.difficulty("normal");
		k.give("minecraft:bread", 8);
		if (geared) {
			for (String item : List.of("iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots", "shield", "stone_sword")) {
				k.give("minecraft:" + item, 1);
			}
		}
		int mark = mark(k);
		for (String o : List.of("~ ~ ~-12", "~10 ~ ~6", "~-10 ~ ~6")) {
			k.cmd("execute as @p at @s run summon minecraft:skeleton " + o + " {PersistenceRequired:1b}");
		}
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~-5 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		long t0 = k.agent().tick();
		float[] lowest = {20};
		boolean settled = waitFor(k, 20 * 60, () -> {
			lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			return (groupCount(k) == 0 || nearestGroupMob(k) > 16) && !anyReflex(k);
		});
		long secs = (k.agent().tick() - t0) / 20;
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.difficulty("easy");
		int starts = log.split("self_defense_start", -1).length - 1;
		int retreats = log.split("retreat_start", -1).length - 1;
		int kills = TestKit.sumFightMetric(log, "kills=");
		String left = "skeleton=" + mobCount(k, EntityTypes.SKELETON) + " zombie=" + mobCount(k, EntityTypes.ZOMBIE);
		System.out.println("[data] " + label + "：" + secs + " 秒、打死 " + kills + " 隻、剩 " + left + "、最低血量 " + lowest[0] + "、結束血量 " + hp
			+ "、自衛 " + starts + " 次、撤退 " + retreats + " 次、最近的怪 " + Math.round(nearestGroupMob(k)) + " 格 | " + odds(log) + summaries(log));
		check(alive(k), label + "不應該死：" + summaries(log));
		// 必審：被五隻怪從四面圍住，60 秒內打不打得完或甩不甩得掉看骷髏怎麼走位(偶發失敗表 ring_geared)；
		// 不死、結束時沒有怪貼在身邊是必過
		review(settled, label + "：60 秒內應該打完或甩掉整群", "剩 " + left + "：" + summaries(log));
		check(groupCount(k) == 0 || nearestGroupMob(k) > 8, label + "：結束時不應該還有怪貼在身邊(剩 " + left + ")");
		if (!geared) {
			check(!log.contains("skeleton：charge"), "空手不應該衝骷髏：" + summaries(log));
		}
		System.out.println("[ok] " + label + "：最低血量 " + lowest[0] + "、結束 " + hp + "、打死 " + kills + " 隻");
	}

	/**
	 * 近戰走位：拿石劍打 80 血殭屍，身後有岩漿：spots=false 是後方 2 格一排岩漿；spots=true 是身後斜角上零星的 3 格單格岩漿
	 * (前後左右四格看不到斜角的岩漿)。退開、側移都不能踩進岩漿或著火。
	 * 簡化：80 血的殭屍(用指令加血)，岩漿是平地上的源頭、不會流。
	 */
	private void meleeNextToLava(TestKit k, BlockPos c, boolean spots) throws Exception {
		k.give("minecraft:stone_sword", 1);
		List<BlockPos> lava = new java.util.ArrayList<>();
		if (spots) {
			// 身後零星 3 格：往西退時會從斜角靠近它們，中間留出可以走的空地
			lava.add(c.offset(-2, -1, -2));
			lava.add(c.offset(-2, -1, 2));
			lava.add(c.offset(-5, -1, 0));
		} else {
			for (int z = -6; z <= 6; z++) lava.add(c.offset(-2, -1, z));
		}
		for (BlockPos b : lava) k.setBlock(b, Blocks.LAVA.defaultBlockState());
		try {
			int mark = mark(k);
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(4, 0, 0))
				+ " {PersistenceRequired:1b,Health:80f,attributes:[{id:\"minecraft:max_health\",base:80d}]}");
			k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0));
			boolean[] hurt = {false};
			boolean dead = waitFor(k, 20 * 60, () -> {
				hurt[0] |= k.server.computeOnServer(s -> k.me(s).isInLava() || k.me(s).isOnFire());
				return mobCount(k, EntityTypes.ZOMBIE) == 0;
			});
			String log = since(k, mark);
			check(!hurt[0], "近戰走位不應踩進岩漿或著火：" + log);
			check(dead && alive(k), "應該打死殭屍而且沒死：" + log);
			System.out.println("[ok] 近戰走位避開" + (spots ? "斜角的零星岩漿 " : "身後的岩漿 ") + summaries(log));
		} finally {
			for (BlockPos b : lava) k.setBlock(b, Blocks.STONE.defaultBlockState());
		}
	}

	/**
	 * 沒弓時不下深水追殭屍(回報原因、留在岸上)；有弓後從岸上射。
	 * 簡化：水池是指令灌的 4 格深方塊；殭屍沒有 AI、不受重力，固定在水裡。
	 */
	private void avoidDeepWaterPursuit(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:stone_sword", 1);
		BlockPos start = c.offset(4, -4, -2);
		BlockPos end = c.offset(11, -1, 2);
		k.cmd("fill " + TestKit.pos(start) + " " + TestKit.pos(end) + " minecraft:water");
		try {
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(7, -4, 0)) + " {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
			int mark = mark(k);
			var result = k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 8));
			check(result.text().contains("deep water"), "無弓的深水追擊應回報原因：" + result.text() + "\n" + since(k, mark));
			check(!since(k, mark).contains("drowning_start") && k.ctx.computeOnClient(mc -> !mc.player.isInWater()),
				"應保持在岸上：" + since(k, mark));

			k.give("minecraft:bow", 1);
			k.give("minecraft:arrow", 12);
			BlockPos exposed = c.offset(10, -3, 0);
			k.cmd("tp @e[type=minecraft:zombie] " + TestKit.pos(exposed));
			check(k.waitUntil(40, mc -> mc.level.getEntities(mc.player, mc.player.getBoundingBox().inflate(16),
				e -> e.getType() == EntityTypes.ZOMBIE && e.blockPosition().equals(exposed)).size() == 1),
				"應等到客戶端收到深水目標的新位置");
			k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0));
			check(waitLog(k, mark, "bow_from_shore", 80) && waitLog(k, mark, "hunt_shoot", 60),
				"有可用射線時應從岸上射擊：" + since(k, mark));
			check(!since(k, mark).contains("drowning_start") && k.ctx.computeOnClient(mc -> !mc.player.isInWater()),
				"射擊時應留在岸上：" + since(k, mark));
			k.ai.call(k.ctx, "stop");
			System.out.println("[ok] 無弓時不下深水追擊，有弓時從岸上射擊");
		} finally {
			k.cmd("fill " + TestKit.pos(start) + " " + TestKit.pos(end) + " minecraft:stone");
		}
	}

	/**
	 * 只有一格深的水上，照樣近戰打死蜘蛛。
	 * 簡化：水是指令灌的一格深；蜘蛛沒有 AI、不受重力。
	 */
	private void canHuntInShallowWater(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:stone_sword", 1);
		BlockPos start = c.offset(4, -1, -2);
		BlockPos end = c.offset(11, -1, 2);
		k.cmd("fill " + TestKit.pos(start) + " " + TestKit.pos(end) + " minecraft:water");
		try {
			k.cmd("summon minecraft:spider " + TestKit.pos(c.offset(8, -1, 0)) + " {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
			int mark = mark(k);
			var result = k.ai.call(k.ctx, "hunt", args("target", "spider", "wait_sec", 20));
			check(mobCount(k, EntityTypes.SPIDER) == 0, "應能對一格深水上的蜘蛛完成近戰：" + result.text() + since(k, mark));
			System.out.println("[ok] 一格淺水仍可近戰");
		} finally {
			k.cmd("fill " + TestKit.pos(start) + " " + TestKit.pos(end) + " minecraft:stone");
		}
	}

	/**
	 * 自衛打死殭屍後，交戰範圍內還有骷髏：同一次自衛換目標接著打，兩隻都打死。
	 * 簡化：兩隻都沒有 AI；殭屍只有 6 血，用 /damage 讓牠先打到自己來觸發自衛；骷髏晚一點才生。
	 */
	private void continueDefenseAfterKill(TestKit k, BlockPos c) throws Exception {
		giveIronArmor(k);
		k.give("minecraft:iron_sword", 1);
		int mark = mark(k);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(2, 0, 0)) + " {NoAI:1b,Health:6.0f,PersistenceRequired:1b}");
		k.cmd("damage @p 1 minecraft:mob_attack by @e[type=minecraft:zombie,limit=1]");
		check(waitLog(k, mark, "self_defense_start", 60), "應先對殭屍進入自衛：" + since(k, mark));
		k.cmd("summon minecraft:skeleton " + TestKit.pos(c.offset(8, 0, 1)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.onServer(server -> server.overworld().getEntities(EntityTypes.SKELETON, mob -> mob.isAlive())
			.forEach(mob -> mob.setAggressive(true)));
		check(waitFor(k, 20 * 20, () -> mobCount(k, EntityTypes.ZOMBIE) == 0 && mobCount(k, EntityTypes.SKELETON) == 0),
			"應處理已在交戰範圍內的骷髏：" + since(k, mark));
		check(waitLog(k, mark, "fight_summary", 40), "混戰應留下交戰統計：" + since(k, mark));
		String log = since(k, mark);
		check(TestKit.sumFightMetric(log, "kills=") == 2 && summaries(log).contains("targets=zombie,skeleton")
			&& log.contains("self_defense_retarget") && log.split("\"action\":\"self_defense_start\"", -1).length == 2,
			"擊殺後應在同一次自衛內換目標：" + log);
		System.out.println("[ok] 混戰換目標維持同一次自衛 " + summaries(log));
	}

	/**
	 * 追不會動的骷髏時，殭屍(一般或小殭屍)從後面追上來：先回頭打殭屍，再打死骷髏。
	 * 簡化：骷髏沒有 AI；殭屍只有 6 血、用程式鎖定自己。
	 */
	private void rangedPursuit(TestKit k, BlockPos c) throws Exception {
		for (boolean fast : new boolean[]{false, true}) {
			int mark = gearUp(k, true);
			k.onServer(server -> spawnStationaryArcher(k.me(server), c.east(10)));
			check(waitLog(k, mark, "self_defense_start", 50), "應先追骷髏");
			k.onServer(server -> {
				var p = k.me(server);
				var zombie = EntityTypes.ZOMBIE.create(p.level(), EntitySpawnReason.COMMAND);
				check(zombie != null, "應能生成殭屍");
				zombie.setBaby(fast);
				// 小殭屍速度快、貼身(2 格)會先打斷追擊；一般殭屍速度慢、5.5 格外追不上，應先解決射手(規則見 Targeting.shouldFightPursuer)
				double behind = fast ? 2.0 : 5.5;
				zombie.setPos(p.getX() - behind, p.getY(), p.getZ());
				zombie.setTarget(p);
				zombie.setHealth(6f);
				zombie.setPersistenceRequired();
				p.level().addFreshEntity(zombie);
			});
			boolean finished = waitFor(k, 360, () -> mobCount(k, EntityTypes.SKELETON) == 0);
			String log = since(k, mark);
			int hitZombie = log.indexOf("self_defense_attack\",\"result\":\"zombie");
			int hitArcher = log.indexOf("self_defense_attack\",\"result\":\"skeleton");
			boolean resumed = log.contains("skeleton resume_ranged");
			System.out.println("[pursuit] fast=" + fast + " archer_killed=" + finished + " resumed=" + resumed
				+ " melee_first=" + (hitZombie >= 0 && hitZombie < hitArcher) + " " + summaries(log));
			check(alive(k) && finished && hitArcher >= 0, "兩種追擊都應活著打倒射手：" + log);
			if (fast) check(hitZombie >= 0 && hitZombie < hitArcher && resumed, "快殭屍貼身時先處理，之後回到射手：" + log);
			else check(hitZombie < 0 || hitArcher < hitZombie, "慢殭屍來不及時先打射手：" + log);
			if (!fast) fightCleanUp(k, c);
		}
	}

	/**
	 * 地上已經有火(地獄岩上的火不會熄)：打怪時不能踩進火裡。
	 * 簡化：火是指令放在地獄岩上的一排，殭屍單獨一隻。
	 */
	private void fightAcrossGroundFire(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("fill " + TestKit.pos(c.offset(-8, -1, -8)) + " " + TestKit.pos(c.offset(12, -1, 8)) + " minecraft:netherrack");
		k.cmd("fill " + TestKit.pos(c.offset(2, 0, -3)) + " " + TestKit.pos(c.offset(3, 0, 3)) + " minecraft:fire");
		try {
			k.cmd("execute as @p at @s run summon minecraft:zombie ~7 ~ ~ {PersistenceRequired:1b}");
			java.util.List<String> fires = new java.util.ArrayList<>();
			boolean[] was = {false};
			boolean dead = waitFor(k, 20 * 40, () -> {
				String why = k.ctx.computeOnClient(mc -> {
					var p = mc.player;
					if (!p.isOnFire()) return null;
					var src = p.getLastDamageSource();
					return "at=" + p.blockPosition().toShortString() + " fire_at_feet=" + mc.level.getBlockState(p.blockPosition()).is(net.minecraft.world.level.block.Blocks.FIRE)
						+ " last_damage=" + (src == null ? "?" : src.getMsgId());
				});
				if (why != null && !was[0]) fires.add(why + " | " + logTail(since(k, mark), 4));
				was[0] = why != null;
				return mobCount(k, EntityTypes.ZOMBIE) == 0;
			});
			String log = since(k, mark);
			for (String f : fires) System.out.println("[ground-fire] " + f);
			check(dead && alive(k), "應打死殭屍：" + log);
			check(fires.isEmpty(), "打怪時不應踩進地上的火：" + fires);
			System.out.println("[ok] 打怪時不踩地上的火 " + summaryOf(log, "zombie"));
		} finally {
			k.cmd("fill " + TestKit.pos(c.offset(-12, 0, -12)) + " " + TestKit.pos(c.offset(12, 2, 12)) + " minecraft:air replace minecraft:fire");
			k.cmd("fill " + TestKit.pos(c.offset(-8, -1, -8)) + " " + TestKit.pos(c.offset(12, -1, 8)) + " minecraft:stone");
		}
	}

	/**
	 * 舉盾對著骷髏時，身上著火的殭屍從背後貼上來：先轉身對付牠，整場不著火。
	 * 簡化：殭屍用指令點著(Fire:2000)，骷髏 10 格外。
	 */
	private void burningZombieFromBehind(TestKit k) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~10 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~-4 ~ ~ {PersistenceRequired:1b,Fire:2000s}");
		String[] first = {null};
		boolean[] r = watchFire(k, 20 * 60, () -> {
			if (first[0] == null) first[0] = k.ctx.computeOnClient(mc -> {
				var p = mc.player;
				if (!p.isOnFire()) return null;
				var z = mc.level.getEntitiesOfClass(net.minecraft.world.entity.monster.zombie.Zombie.class, p.getBoundingBox().inflate(16)).stream().findFirst();
				var look = p.getLookAngle();
				return z.map(e -> {
					var d = e.position().subtract(p.position()).multiply(1, 0, 1).normalize();
					return "zombie d=" + fmtD(e.distanceTo(p)) + " dot_look=" + fmtD(d.dot(look.multiply(1, 0, 1).normalize())) + " zombie_burning=" + e.isOnFire();
				}).orElse("no zombie") + " using=" + p.isUsingItem() + " dmg=" + (p.getLastDamageSource() == null ? "?" : p.getLastDamageSource().getMsgId());
			});
			return mobCount(k, EntityTypes.ZOMBIE) == 0 && mobCount(k, EntityTypes.SKELETON) == 0;
		});
		String log = since(k, mark);
		if (first[0] != null) System.out.println("[flank-fire] " + first[0] + " | " + logTail(log, 6));
		k.cmd("kill @e[type=!minecraft:player]");
		check(r[0] && alive(k), "應打死骷髏和殭屍：" + log);
		// 必審：著火的殭屍從背後貼上來，擋不擋得住那一擊看牠貼上來的時機(偶發失敗表 flank_melee)；兩隻都打死、自己活著是必過
		if (review(!r[1], "背後著火的殭屍不應打到自己讓自己著火", summaries(log))) {
			System.out.println("[ok] 先對付背後貼上來的殭屍、不著火 flank=" + log.contains("flank") + " | " + summaries(log));
		}
	}

	/**
	 * hunt 牛時旁邊有殭屍：只打指定的牛，不換成殭屍。
	 * 簡化：牛和殭屍都沒有 AI、只有 2 血；關掉自衛，只看 hunt。
	 */
	private void huntKeepsRequestedTarget(TestKit k, BlockPos c) throws Exception {
		k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, false));
		try {
			k.give("minecraft:diamond_sword", 1);
			k.cmd("summon minecraft:cow " + TestKit.pos(c.east(2)) + " {NoAI:1b,Health:2.0f}");
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.west(1)) + " {NoAI:1b,Health:2.0f,PersistenceRequired:1b}");
			k.ctx.waitTicks(10);
			check(k.ai.call(k.ctx, "hunt", args("target", "cow", "wait_sec", 0)).ok(), "hunt 未啟動");
			boolean finished = k.waitUntil(160, mc -> !k.agent().tasks.hasActiveTask());
			int cows = mobCount(k, EntityTypes.COW);
			int zombies = mobCount(k, EntityTypes.ZOMBIE);
			String result = "hunt 結束=" + finished + "，指定牛剩餘=" + cows + "，旁邊殭屍剩餘=" + zombies;
			System.out.println("[comparison] " + result);
			check(finished && cows == 0 && zombies == 1, result);
		} finally {
			k.ai.call(k.ctx, "stop");
			k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, true));
		}
	}

	/**
	 * 空手站在沒有門的柵欄圍欄裡、背包有圓石，骷髏在欄外瞄準：自衛躲避與拉開距離只用走的，
	 * 不墊方塊翻出圍欄，也不挖方塊。
	 * 簡化：3×3 圍欄、一隻骷髏在 10 格外，平地沒有其他掩體。
	 */
	private void defenseWalksOnlyInsidePen(TestKit k, BlockPos c) throws Exception {
		int y = c.getY();
		String ring = (c.getX() - 2) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 2) + " " + y + " " + (c.getZ() + 2);
		k.cmd("fill " + ring + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() - 1) + " " + y + " " + (c.getZ() - 1) + " " + (c.getX() + 1) + " " + y + " " + (c.getZ() + 1) + " minecraft:air");
		k.give("minecraft:cobblestone", 32);
		k.ctx.waitTicks(5);
		try {
			int mark = mark(k);
			k.cmd("execute as @p at @s run summon minecraft:skeleton ~10 ~ ~ {PersistenceRequired:1b}");
			k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
			check(waitLog(k, mark, "self_defense_start", 20 * 10), "骷髏瞄準時應該觸發自衛：" + since(k, mark));
			k.ctx.waitTicks(20 * 10);
			String log = since(k, mark);
			int cobblestone = k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.COBBLESTONE));
			// 圍欄的碰撞箱只有 0.25 格厚：貼著圍欄內側站時身體中心離圍場中心 1.575 格，已經落在圍欄那一格裡。
			// 所以用圍欄中線(離中心 2 格)判斷，不用所在方塊
			double fenceLine = 2;
			boolean inside = k.ctx.computeOnClient(mc -> Math.abs(mc.player.getX() - c.getX() - 0.5) < fenceLine
				&& Math.abs(mc.player.getZ() - c.getZ() - 0.5) < fenceLine);
			check(cobblestone == 32 && !log.contains("path_place"), "自衛不應該墊方塊：cobblestone=" + cobblestone + " " + summaries(log));
			String offset = k.ctx.computeOnClient(mc -> fmtD(mc.player.getX() - c.getX() - 0.5) + "," + fmtD(mc.player.getZ() - c.getZ() - 0.5));
			check(inside && !log.contains("path_break"), "自衛不應該翻出或挖開圍欄：inside=" + inside + " offset=" + offset + " " + summaries(log)
				+ " " + TestKit.logTail(log, 12));
			System.out.println("[ok] 圍欄裡遇到骷髏：自衛只用走的，沒有墊方塊翻欄");
		} finally {
			k.cmd("fill " + (c.getX() - 2) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 2) + " " + (y + 3) + " " + (c.getZ() + 2) + " minecraft:air");
		}
	}

	/**
	 * 兩側都有骷髏、正在脫身時箭飛過來：閃開，沒被射中。
	 * 簡化：骷髏沒有 AI；箭是指令生的、直線飛過來；關掉自衛，直接建一個脫身中的戰鬥狀態來測閃箭。
	 */
	private void dodgeWhileExposedOnBothSides(TestKit k, BlockPos c) throws Exception {
		disableNaturalRegen(k);
		k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, false));
		try {
			k.cmd("item replace entity @p weapon.offhand with minecraft:shield");
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.east(12)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.west(12)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
			k.ctx.waitTicks(10);
			Combat combat = k.ctx.computeOnClient(mc -> {
				var testFight = new Combat(k.agent().kit, blockagent.game.ActionLog.Source.reflex, "test_escape", Posture.Terms.DEFENCE);
				testFight.engage(mc.level.getEntitiesOfClass(Skeleton.class, mc.player.getBoundingBox().inflate(16),
					e -> e.getX() > mc.player.getX()).getFirst());
				testFight.tick(mc);
				testFight.tick(mc);
				return testFight;
			});
			try {
				check(combat.outmatched(), "閃箭測試未進入脫身");
				int mark = mark(k);
				// 距離 8 格、水平速度 1 格/tick(8 tick 飛到，落在 Footwork 來箭前瞻 15 tick 內)，跑 12 tick 確保已飛過玩家
				k.cmd("execute at @p run summon minecraft:arrow ~8 ~1 ~ {Motion:[-1.0d,0.0d,0.0d],NoGravity:1b}");
				check(k.waitUntil(30, ShieldGuard::incomingProjectile), "閃箭測試的箭未朝玩家飛行");
				double startZ = k.ctx.computeOnClient(mc -> mc.player.getZ());
				float startHp = k.server.computeOnServer(s -> k.me(s).getHealth());
				boolean stepped = false;
				for (int tick = 0; tick < 12; tick++) {
					stepped |= k.ctx.computeOnClient(mc -> {
						combat.tick(mc);
						return mc.options.keyUp.isDown();
					});
					k.ctx.waitTick();
				}
				double sidestep = Math.abs(k.ctx.computeOnClient(mc -> mc.player.getZ()) - startZ);
				float hp = k.server.computeOnServer(s -> k.me(s).getHealth());
				boolean dodged = since(k, mark).contains("dodge_arrow");
				String result = "兩側射手脫身時閃箭=" + dodged + "，側移 " + fmtD(sidestep) + " 格，血量=" + hp;
				System.out.println("[comparison] " + result);
				check(stepped && dodged && hp == startHp, result);
			} finally {
				k.ctx.runOnClient(combat::release);
			}
		} finally {
			k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, true));
		}
	}

	/** 2 隻骷髏分在東、南兩個方向(12 格)，2 隻殭屍在 5 格外。 */
	private static void summonGroup(TestKit k) {
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~-12 ~ ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~ ~ ~12 {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~1 {PersistenceRequired:1b}");
	}

	private static int groupCount(TestKit k) {
		return mobCount(k, EntityTypes.SKELETON) + mobCount(k, EntityTypes.ZOMBIE);
	}

	/** 決定脫身時記下的勝算依據。 */
	private static String odds(String log) {
		StringBuilder sb = new StringBuilder();
		for (String line : log.split("\n")) {
			int i = line.indexOf("_odds\",\"result\":\"");
			if (i >= 0) sb.append(line, i + 17, line.lastIndexOf('"')).append(" ; ");
		}
		return sb.toString();
	}
}
