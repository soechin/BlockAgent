package blockagent.testkit;

import blockagent.game.combat.Combat;
import blockagent.game.combat.Deflect;
import blockagent.game.combat.ShieldGuard;
import blockagent.game.combat.Threats;
import blockagent.game.reflex.Reflexes;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.CreakingHeartBlockEntity;

import java.util.List;
import java.util.regex.Pattern;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.alive;
import static blockagent.testkit.TestKit.anyReflex;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.disableNaturalRegen;
import static blockagent.testkit.TestKit.fightReset;
import static blockagent.testkit.TestKit.fmtD;
import static blockagent.testkit.TestKit.gearUp;
import static blockagent.testkit.TestKit.giveArmor;
import static blockagent.testkit.TestKit.giveIronArmor;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.mobCount;
import static blockagent.testkit.TestKit.nearestGroupMob;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.spawnStationaryArcher;
import static blockagent.testkit.TestKit.summaries;
import static blockagent.testkit.TestKit.summaryOf;
import static blockagent.testkit.TestKit.waitFor;
import static blockagent.testkit.TestKit.waitLog;

/**
 * 近戰：自衛與 hunt 依怪的打法、打不過時脫身。夜裡在平地放真的怪，讓反射自己處理，從遊戲狀態和 ActionLog 驗證。
 * 全部是耗時的情境，-PtestOnly 列了這個類別、給了 -PtestCase 或 -PcombatTest=true 才跑。
 */
@SuppressWarnings("UnstableApiUsage")
public class MeleeGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		TestKit.Suite suite = new TestKit.Suite(ctx, "MeleeGameTest");
		try (var arena = suite.optInArena(TestKit::fightArena)) {
			arena.test("hard_hunt", (k, c) -> {
				if (k.difficulty() == Difficulty.HARD) hardHuntWithdraws(k, c);
				else System.out.println("[skip] hard_hunt 只在困難難度跑");
			});
			arena.test("unarmed_skeleton", (k, c) -> unarmedDoesNotChargeSkeleton(k, c));
			arena.test("unarmed_two_zombies", (k, c) -> unarmedDisengagesFromTwoZombies(k, c));
			arena.test("unarmed_one_zombie", (k, c) -> unarmedBeatsOneZombie(k, c));
			arena.test("crit", (k, c) -> huntUsesJumpCrits(k, c));
			arena.test("shield", (k, c) -> shieldBlocksSkeletonAndAutoEquips(k, c));
			arena.test("creeper", (k, c) -> creeperHitAndBack(k, c));
			arena.test("mixed", (k, c) -> zombieAndSkeletonTogether(k, c));
			arena.test("chase", (k, c) -> outmatchedChase(k, c));
			arena.test("group_geared", (k, c) -> gearedVsGroup(k, c));
			arena.test("group_cover", (k, c) -> unarmedEscapesGroupWithCover(k, c));
			arena.test("ring_unarmed", (k, c) -> surroundedOnAllSides(k, c, false));
			arena.test("ring_geared", (k, c) -> surroundedOnAllSides(k, c, true));
			arena.test("melee_lava", (k, c) -> meleeNextToLava(k, c, false));
			arena.test("melee_lava_spots", (k, c) -> meleeNextToLava(k, c, true));
			arena.test("piglin", (k, c) -> respondToPiglinCrossbow(k, c));
			arena.test("blaze_melee", (k, c) -> huntBlazeWithoutBow(k, c));
			arena.test("deep_water", (k, c) -> avoidDeepWaterPursuit(k, c));
			arena.test("shallow_water", (k, c) -> canHuntInShallowWater(k, c));
			arena.test("blast_priority", (k, c) -> avoidCreeperWhileDisengaging(k, c));
			arena.test("retarget", (k, c) -> continueDefenseAfterKill(k, c));
			arena.test("ghast_no_bow", (k, c) -> shieldFromGhastWithoutBow(k, c));
			arena.test("blaze_far", (k, c) -> meleeDistantBlazeWithoutBow(k, c));
			arena.test("blaze_burst", (k, c) -> blazeNeverBurns(k, c));
			arena.test("ghast_deflect", (k, c) -> deflectGhastFireball(k, c));
			arena.test("breeze", (k, c) -> fightBreeze(k, c));
			arena.test("shulker", (k, c) -> shulkerNoLevitation(k, c));
			arena.test("axe", (k, c) -> vindicatorKeepsShield(k, c));
			arena.test("ravager", (k, c) -> hitStunnedRavager(k, c));
			arena.test("creaking", (k, c) -> avoidHeartBoundCreaking(k, c));
			arena.test("iron_golem", (k, c) -> ironGolemDefense(k, c));
			arena.test("iron_golem_hunt", (k, c) -> ironGolemHunt(k, c));
			arena.test("spider", (k, c) -> spiderFirstBite(k, c));
			arena.test("magma_cube", (k, c) -> magmaCubeWithoutShield(k, c));
			arena.test("guardian", (k, c) -> breakGuardianLaser(k, c));
			arena.test("evoker", (k, c) -> dodgeEvokerFangs(k, c));
			arena.test("evoker_pursuit", (k, c) -> evokerPursuit(k, c));
			arena.test("ranged_pursuit", (k, c) -> rangedPursuit(k, c));
			arena.test("mixed_nether", (k, c) -> mixedNetherGroup(k, c));
			arena.test("ground_fire", (k, c) -> fightAcrossGroundFire(k, c));
			arena.test("flank_melee", (k, c) -> burningZombieFromBehind(k, c));
			arena.test("deflect_near_villager", (k, c) -> deflectBesideVillager(k, c));
			arena.test("hunt_keeps_target", (k, c) -> huntKeepsRequestedTarget(k, c));
			arena.test("dodge_crossfire", (k, c) -> dodgeWhileExposedOnBothSides(k, c));
		}
		suite.finish();
	}

	/**
	 * 困難模式空手 hunt 殭屍：評估打不贏就不出手、安全收手，自己沒死、殭屍還在。
	 * 簡化：殭屍沒有 AI、站在 3 格外；只在 -PtestDifficulty=hard 時跑。
	 */
	private void hardHuntWithdraws(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	private void unarmedDoesNotChargeSkeleton(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	private void unarmedDisengagesFromTwoZombies(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	private void unarmedBeatsOneZombie(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	private void huntUsesJumpCrits(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	private void shieldBlocksSkeletonAndAutoEquips(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	 * 苦力怕：拿石劍打了就退(出手前衝刺擊退)，在牠炸之前打死，自己沒被炸到。
	 * 簡化：只有一隻苦力怕，5 格外。
	 */
	private void creeperHitAndBack(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
		k.give("minecraft:stone_sword", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:creeper ~5 ~ ~ {PersistenceRequired:1b}");
		boolean gone = waitFor(k, 20 * 30, () -> mobCount(k, EntityTypes.CREEPER) == 0);
		check(waitLog(k, mark, "fight_summary", 40), "苦力怕交戰結束應留下統計：" + since(k, mark));
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		check(gone, "30 秒內應該解決苦力怕：" + log);
		check(log.contains("hit_and_back"), "打苦力怕應該打了就退：" + log);
		// 苦力怕炸開就沒了，不會算成被打死；被打死就表示牠沒炸，自己也就沒被炸到
		check(summaryOf(log, "creeper").contains("result=killed"), "苦力怕應該是被打死的，不是自己炸掉：" + log);
		System.out.println("[ok] 苦力怕：打了就退、在爆炸前打死，血量 " + hp + " | " + summaryOf(log, "creeper"));
	}

	/**
	 * 混戰：殭屍貼身、骷髏在遠處射箭；全副武裝要兩隻都打死、自己沒死。
	 * 簡化：一隻殭屍 4 格外、一隻骷髏 12 格外，同時生出來。
	 */
	private void zombieAndSkeletonTogether(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
		// 殭屍被擊退後重新貼上時冷卻總是滿的：滿了也要跳劈，不然實戰打不出暴擊
		check(summaryOf(log, "zombie").matches(".*crits=[1-9].*"), "自衛打殭屍應該有跳劈暴擊：" + summaries(log));
		System.out.println("[ok] 混戰：殭屍 + 骷髏都打死，血量 " + hp + " | " + summaries(log));
	}

	/**
	 * 空手被 2 隻殭屍追 30 秒：打不贏不出手、沒死。觸發自衛幾次、血量只印出來。
	 * 簡化：兩隻殭屍一起生在 5 格外；沒有任務，站著等牠們來。
	 */
	private void outmatchedChase(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	private void gearedVsGroup(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
		fightReset(k, c);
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
	private void surroundedOnAllSides(TestKit k, BlockPos c, boolean geared) throws Exception {
		fightReset(k, c);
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
		check(settled, label + "：60 秒內應該打完或甩掉整群(剩 " + left + ")：" + summaries(log));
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
		fightReset(k, c);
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
	 * 豬布林弩手：穿金甲時是中立的，不先動手；換成鐵頭盔後認得牠是遠程威脅，在近戰範圍({@link Combat#MELEE_RANGE})外就開始自衛並對弩舉盾。
	 * 簡化：豬布林用指令給弩、不會殭屍化；裝備直接放進格子。
	 */
	private void respondToPiglinCrossbow(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
		k.difficulty("normal");
		k.cmd("item replace entity @p armor.head with minecraft:golden_helmet");
		k.cmd("item replace entity @p weapon.offhand with minecraft:shield");
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:piglin ~11 ~ ~ {IsImmuneToZombification:1b,PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:piglin] weapon.mainhand with minecraft:crossbow");
		k.ctx.waitTicks(40);
		check(mobCount(k, EntityTypes.PIGLIN) == 1 && !since(k, mark).contains("self_defense_start"),
			"穿金甲遇中立豬布林弩手應不先動手：" + since(k, mark));
		k.cmd("item replace entity @p armor.head with minecraft:iron_helmet");
		check(waitLog(k, mark, "self_defense_start", 20 * 12), "無金甲應能識別豬布林弩手：" + since(k, mark));
		check(waitLog(k, mark, "shield_vs_bow", 20 * 8), "應對豬布林的弩舉盾：" + since(k, mark));
		String log = since(k, mark);
		var start = Pattern.compile("self_defense_start[^\n]*piglin[^\n]*dist=([0-9]+\\.[0-9]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > Combat.MELEE_RANGE,
			"遠程豬布林弩手應在近戰範圍(" + Combat.MELEE_RANGE + " 格)外即觸發自衛：" + log);
		k.difficulty("easy");
		System.out.println("[ok] 金甲中立、無金甲時在近戰範圍外即對弩手舉盾");
	}

	/**
	 * 沒弓用劍 hunt 浮在空中的烈焰使者——走到牠底下等牠靠近再砍(不往空中座標走)，
	 * 被火球點燃時附近沒水也不觸發著火反射中斷打獵。
	 * 簡化：烈焰使者生在 3 格高的空中，平地沒有水。
	 */
	private void huntBlazeWithoutBow(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
		k.difficulty("normal");
		k.give("minecraft:diamond_sword", 1);
		k.give("minecraft:iron_chestplate", 1);
		k.give("minecraft:iron_helmet", 1);
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~6 ~3 ~ {PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var r = k.ai.call(k.ctx, "hunt", args("target", "blaze", "wait_sec", 60));
		boolean dead = waitFor(k, 20 * 30, () -> mobCount(k, EntityTypes.BLAZE) == 0);
		String log = since(k, mark);
		check(dead && alive(k), "沒弓也應打死烈焰使者並活著：" + r.text() + "\n" + log);
		// 烈焰使者一冒火就算衝著自己來，自衛可能比 hunt 先接手：兩者近戰命中都算
		check((log.contains("hunt_attack") || log.contains("self_defense_attack")) && !log.contains("on_fire"), "應近戰命中，且著火不觸發反射：" + log);
		k.difficulty("easy");
		System.out.println("[ok] 沒弓近戰打死烈焰使者");
	}

	/**
	 * 沒弓時不下深水追殭屍(回報原因、留在岸上)；有弓後從岸上射。
	 * 簡化：水池是指令灌的 4 格深方塊；殭屍沒有 AI、不受重力，固定在水裡。
	 */
	private void avoidDeepWaterPursuit(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
		fightReset(k, c);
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
	 * 空手對骷髏正在脫身時，旁邊的苦力怕被點燃：先躲苦力怕，沒被炸到。
	 * 簡化：苦力怕沒有 AI、生在 1 格外，用指令直接點燃。
	 */
	private void avoidCreeperWhileDisengaging(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
		k.difficulty("normal");
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~12 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		check(waitLog(k, mark, "back_off", 20 * 8), "空手遇射手應先脫身：" + since(k, mark));
		k.cmd("execute as @p at @s run summon minecraft:creeper ~1 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.onServer(server -> server.overworld().getEntities(EntityTypes.CREEPER, mob -> mob.isAlive()).forEach(mob -> mob.ignite()));
		check(waitLog(k, mark, "creeper_run", 30), "正在脫身也要優先躲即將引爆的苦力怕：" + since(k, mark));
		check(waitFor(k, 80, () -> mobCount(k, EntityTypes.CREEPER) == 0) && alive(k), "應躲過苦力怕爆炸：" + since(k, mark));
		k.difficulty("easy");
		System.out.println("[ok] 脫身時仍優先避開引爆中的苦力怕");
	}

	/**
	 * 自衛打死殭屍後，交戰範圍內還有骷髏：同一次自衛換目標接著打，兩隻都打死。
	 * 簡化：兩隻都沒有 AI；殭屍只有 6 血，用 /damage 讓牠先打到自己來觸發自衛；骷髏晚一點才生。
	 */
	private void continueDefenseAfterKill(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	 * 沒弓時被地獄幽靈攻擊：往遠處跑沒用，空地上沒掩體就停下舉盾。
	 * 簡化：地獄幽靈生在主世界平地上空 30 格外。
	 */
	private void shieldFromGhastWithoutBow(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:ghast ~30 ~3 ~ {PersistenceRequired:1b}");
		check(waitLog(k, mark, "shield_vs_ghast", 20 * 30), "沒弓被地獄幽靈攻擊時應舉盾：" + since(k, mark));
		String log = since(k, mark);
		var start = java.util.regex.Pattern.compile("ghast targeting_you dist=([0-9.]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > Threats.DEFAULT_RANGE,
			"應在一般射程(" + Threats.DEFAULT_RANGE + " 格)外就處理地獄幽靈：" + log);
		check(!log.contains("flee_ghast"), "沒弓時不應往遠處跑：" + log);
		k.cmd("kill @e[type=minecraft:ghast]");
		k.difficulty("easy");
		System.out.println("[ok] 沒弓時被地獄幽靈攻擊會舉盾，不亂跑");
	}

	/**
	 * 沒弓時遠處射火球的烈焰使者：走過去近戰。
	 * 簡化：烈焰使者生在 24 格外、1 格高。
	 */
	private void meleeDistantBlazeWithoutBow(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:diamond_sword", 1);
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~24 ~1 ~ {PersistenceRequired:1b}");
		check(waitFor(k, 20 * 45, () -> mobCount(k, EntityTypes.BLAZE) == 0), "應走過去打死遠處的烈焰使者：" + since(k, mark));
		check(waitLog(k, mark, "fight_summary", 40), "應留下統計：" + since(k, mark));
		String log = since(k, mark);
		var start = java.util.regex.Pattern.compile("blaze targeting_you dist=([0-9.]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > Threats.DEFAULT_RANGE,
			"應在一般射程(" + Threats.DEFAULT_RANGE + " 格)外就處理烈焰使者：" + log);
		String summary = summaryOf(log, "blaze");
		check(alive(k) && summary.matches(".* swings=[1-9][0-9]* .*"), "應近戰打死烈焰使者：" + summary);
		k.difficulty("easy");
		System.out.println("[ok] 沒弓時走過去打遠處的烈焰使者 " + summary);
	}

	/**
	 * 烈焰使者：照蓄力時間舉盾，其他時間砍，整場不著火。
	 * 簡化：烈焰使者生在 5 格外。
	 */
	private void blazeNeverBurns(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~5 ~1 ~ {PersistenceRequired:1b}");
		boolean[] r = watchFire(k, 20 * 45, () -> mobCount(k, EntityTypes.BLAZE) == 0);
		String log = since(k, mark);
		check(r[0] && alive(k), "應打死烈焰使者：" + log);
		check(!r[1], "打烈焰使者整場不應著火：" + summaryOf(log, "blaze"));
		System.out.println("[ok] 打烈焰使者不著火 " + summaryOf(log, "blaze"));
	}

	/**
	 * 沒弓時把地獄幽靈的火球打回去打死牠。
	 * 簡化：地獄幽靈生在主世界平地 20 格外。
	 */
	private void deflectGhastFireball(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:ghast ~20 ~1 ~ {PersistenceRequired:1b}");
		check(waitFor(k, 20 * 60, () -> mobCount(k, EntityTypes.GHAST) == 0), "應把火球打回去打死地獄幽靈：" + since(k, mark));
		String log = since(k, mark);
		check(alive(k) && log.contains("deflect_"), "應有打回火球的紀錄：" + log);
		System.out.println("[ok] 把火球打回去打死地獄幽靈");
	}

	/**
	 * 旋風人：風彈打回去或擋掉，近戰打死。
	 * 簡化：旋風人生在平地 8 格外(不是試煉密室)。
	 */
	private void fightBreeze(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:breeze ~8 ~ ~ {PersistenceRequired:1b}");
		check(waitFor(k, 20 * 60, () -> mobCount(k, EntityTypes.BREEZE) == 0), "應打死旋風人：" + since(k, mark));
		String log = since(k, mark);
		check(alive(k), "打旋風人不應陣亡：" + log);
		System.out.println("[ok] 打死旋風人 deflect=" + log.contains("deflect_") + " " + summaryOf(log, "breeze"));
	}

	/**
	 * 界伏蚌：子彈打掉或用盾擋，不會飄起來；開殼時砍死。
	 * 簡化：界伏蚌生在平地 5 格外(不是終界城)。
	 */
	private void shulkerNoLevitation(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:shulker ~5 ~ ~ {PersistenceRequired:1b}");
		boolean[] lev = {false};
		String[] at = {""};
		boolean dead = waitFor(k, 20 * 60, () -> {
			if (!lev[0] && k.ctx.computeOnClient(mc -> mc.player.hasEffect(net.minecraft.world.effect.MobEffects.LEVITATION))) {
				lev[0] = true;
				at[0] = since(k, mark);
			}
			return mobCount(k, EntityTypes.SHULKER) == 0;
		});
		if (lev[0]) System.out.println("[shulker-levitated] log so far:\n" + at[0]);
		String log = since(k, mark);
		k.cmd("kill @e[type=minecraft:shulker]");
		check(dead && alive(k), "應打死界伏蚌：" + log);
		check(!lev[0], "界伏蚌子彈應打掉或擋下，不應飄起來：" + log);
		System.out.println("[ok] 打界伏蚌不飄起來 " + summaryOf(log, "shulker"));
	}

	/**
	 * 衛道士拿斧頭(會停用盾牌 5 秒)：存活並打死衛道士；盾停用狀態與剩餘血量印出供觀察。
	 * 簡化：衛道士用指令生、手上補一把鐵斧。
	 */
	private void vindicatorKeepsShield(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:vindicator ~6 ~ ~ {PersistenceRequired:1b}");
		// /summon 出來的衛道士手上是空的：補一把斧頭(林地府邸、突襲的衛道士都拿鐵斧)
		k.cmd("item replace entity @e[type=minecraft:vindicator] weapon.mainhand with minecraft:iron_axe");
		boolean[] disabled = {false};
		boolean dead = waitFor(k, 20 * 45, () -> {
			if (k.ctx.computeOnClient(mc -> mc.player.getCooldowns().isOnCooldown(mc.player.getOffhandItem()))) disabled[0] = true;
			return mobCount(k, EntityTypes.VINDICATOR) == 0;
		});
		waitLog(k, mark, "fight_summary", 40);
		String log = since(k, mark);
		check(dead && alive(k), "應打死衛道士：" + log);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		System.out.println("[axe-result] disabled=" + disabled[0] + " hp=" + hp + " " + summaryOf(log, "vindicator"));
		System.out.println("[ok] 先擋再砍打衛道士 hp=" + hp + " " + summaryOf(log, "vindicator"));
	}

	/**
	 * 劫毀獸：盾擋下讓牠暈眩，暈眩時猛砍。困難模式打不贏，要安全撤退。
	 * 簡化：劫毀獸單獨生在 6 格外(不是突襲)；用 hunt，不是自衛。
	 */
	private void hitStunnedRavager(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:ravager ~6 ~ ~ {PersistenceRequired:1b}");
		// 劫毀獸 100 血，自衛會判斷打不贏而脫身；這裡用 hunt 測打法。站位讓牠碰不到自己最好；
		// 真的被逼近時擋下牠有一半機率暈眩，暈眩時猛砍(hit_stunned)
		var r = k.ai.call(k.ctx, "hunt", args("target", "ravager", "wait_sec", 0));
		check(r.ok(), "hunt 應能開始：" + r.text());
		if (k.difficulty() == Difficulty.HARD) {
			// 困難模式傷害 1.5 倍，勝算不夠：hunt 應該撤退。劫毀獸地面速度約 0.2 格/tick，比自己衝刺 0.28 慢，逃得掉
			boolean withdrew = waitLog(k, mark, "ravager：disengage_outmatched", 20 * 5);
			float[] lowest = {20};
			boolean[] hit = {false};
			waitFor(k, 20 * 15, () -> {
				lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
				hit[0] |= hurtBy(k, EntityTypes.RAVAGER);
				return false;
			});
			String log = since(k, mark);
			k.ai.call(k.ctx, "stop", args());
			k.cmd("kill @e[type=minecraft:ravager]");
			check(withdrew, "困難模式打不贏劫毀獸，hunt 應該撤退：" + log);
			check(alive(k) && !hit[0], "撤退時不應該被劫毀獸打到(最低血量 " + lowest[0] + ")：" + summaries(log));
			System.out.println("[ok] 困難模式劫毀獸：撤退，最低血量 " + lowest[0] + " | " + summaries(log));
			return;
		}
		boolean dead = waitFor(k, 20 * 40, () -> k.ctx.computeOnClient(mc -> mc.level.getEntitiesOfClass(
			net.minecraft.world.entity.monster.Ravager.class, mc.player.getBoundingBox().inflate(32)).isEmpty()));
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:ravager]");
		check(dead && alive(k), "40 秒內應打死劫毀獸：" + log);
		System.out.println("[ok] 劫毀獸 hp=" + hp + " stunned=" + log.contains("hit_stunned") + " | " + summaries(log));
	}

	/**
	 * 綁著嘎枝之心的嘎枝打不死(原版只有破壞心臟才死)：自衛只跑開、不砍；沒綁心臟的只有 1 血，hunt 照砍。
	 * 簡化：嘎枝之心是指令放的三格(不是蒼白橡木林)，嘎枝用程式綁上心臟。
	 */
	private void avoidHeartBoundCreaking(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		BlockPos heart = c.offset(12, 1, 0);
		k.cmd("setblock " + TestKit.pos(heart.below()) + " minecraft:pale_oak_log[axis=y]");
		k.cmd("setblock " + TestKit.pos(heart) + " minecraft:creaking_heart[axis=y,creaking_heart_state=awake]");
		k.cmd("setblock " + TestKit.pos(heart.above()) + " minecraft:pale_oak_log[axis=y]");
		k.cmd("summon minecraft:creaking " + TestKit.pos(c.offset(6, 0, 0)));
		// 跟心臟自己生出來的一樣綁起來(原版 CreakingHeartBlockEntity.spawnProtector)
		k.onServer(s -> s.overworld().getEntities(EntityTypes.CREAKING, Entity::isAlive).forEach(cr -> {
			cr.setTransient(heart);
			if (s.overworld().getBlockEntity(heart) instanceof CreakingHeartBlockEntity be) be.setCreakingInfo(cr);
		}));
		boolean bound = waitFor(k, 40, () -> k.ctx.computeOnClient(mc -> mc.level.getEntitiesOfClass(Creaking.class,
			mc.player.getBoundingBox().inflate(32)).stream().anyMatch(Creaking::isHeartBound)));
		boolean fled = waitLog(k, mark, "creaking：flee_creaking", 20 * 10);
		float[] lowest = {20};
		boolean[] hit = {false};
		waitFor(k, 20 * 15, () -> {
			lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			hit[0] |= hurtBy(k, EntityTypes.CREAKING);
			return false;
		});
		String log = since(k, mark);
		List<String> fought = log.lines().filter(l -> l.contains("creaking：") && !l.contains("flee_creaking")).toList();
		boolean survived = mobCount(k, EntityTypes.CREAKING) == 1;
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:creaking]");
		for (BlockPos b : new BlockPos[]{heart.above(), heart, heart.below()}) k.cmd("setblock " + TestKit.pos(b) + " minecraft:air");
		check(bound, "客戶端應看得到嘎枝綁著心臟");
		check(fled && fought.isEmpty(), "綁著心臟的嘎枝應該只跑開、不打：" + fought + " | " + summaries(log));
		check(survived && alive(k) && !hit[0], "跑開時不應該被嘎枝打到(最低血量 " + lowest[0] + ")：" + summaries(log));
		System.out.println("[ok] 綁心臟的嘎枝：跑開，最低血量 " + lowest[0] + " | " + summaries(log));

		mark = gearUp(k, c, true);
		k.cmd("summon minecraft:creaking " + TestKit.pos(c.offset(5, 0, 0)) + " {PersistenceRequired:1b}");
		var r = k.ai.call(k.ctx, "hunt", args("target", "creaking", "wait_sec", 0));
		check(r.ok(), "hunt 應能開始：" + r.text());
		boolean dead = waitFor(k, 20 * 15, () -> mobCount(k, EntityTypes.CREAKING) == 0);
		log = since(k, mark);
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:creaking]");
		check(dead && alive(k), "沒綁心臟的嘎枝只有 1 血，hunt 應該打死：" + summaries(log));
		System.out.println("[ok] 沒綁心臟的嘎枝：hunt 打死 | " + summaries(log));
	}

	/**
	 * 被惹毛的鐵傀儡：貼身時跑不掉(打中會擊飛)，自衛不脫身、用盾正面打，不當避開類 flee；
	 * hunt 滿血照打。
	 * 簡化：鐵傀儡用程式直接惹毛、鎖定自己。
	 */
	private void ironGolemDefense(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		wearDiamond(k);
		k.cmd("summon minecraft:iron_golem " + TestKit.pos(c.offset(4, 0, 0)) + " {PersistenceRequired:1b}");
		angerGolems(k);
		float[] lowest = {20};
		boolean dead = waitFor(k, 20 * 45, () -> {
			lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			return mobCount(k, EntityTypes.IRON_GOLEM) == 0;
		});
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:iron_golem]");
		check(!log.contains("iron_golem：disengage_outmatched") && !log.contains("flee_iron_golem"), "貼身的鐵傀儡不應該脫身：" + summaries(log));
		check(dead && alive(k), "應用盾正面打死鐵傀儡(最低血量 " + lowest[0] + ")：" + summaries(log));
		System.out.println("[ok] 鐵傀儡自衛：正面打死，最低血量 " + lowest[0] + " | " + summaries(log));
	}

	/**
	 * 全鑽 hunt 鐵傀儡：打死，或血掉到回來線以下才因為打不贏脫身，自己沒死。
	 * 簡化：鐵傀儡生在 5 格外，滿血開打。
	 */
	private void ironGolemHunt(TestKit k, BlockPos c) throws Exception {
		int huntMark = gearUp(k, c, true);
		wearDiamond(k);
		k.cmd("summon minecraft:iron_golem " + TestKit.pos(c.offset(5, 0, 0)) + " {PersistenceRequired:1b}");
		var r = k.ai.call(k.ctx, "hunt", args("target", "iron_golem", "wait_sec", 0));
		check(r.ok(), "hunt 應能開始：" + r.text());
		float[] low = {20};
		boolean ended = waitFor(k, 20 * 60, () -> {
			low[0] = Math.min(low[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			return mobCount(k, EntityTypes.IRON_GOLEM) == 0 || since(k, huntMark).contains("iron_golem：disengage_outmatched");
		});
		String log = since(k, huntMark);
		boolean killed = mobCount(k, EntityTypes.IRON_GOLEM) == 0;
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:iron_golem]");
		check(ended && alive(k), "hunt 鐵傀儡 60 秒內應打死或在打不贏時脫身：" + summaries(log));
		// hunt 只在血沒回到回來線(停手線 + 6，ARCHITECTURE §5.1)時才會因為打不贏脫身；全鑽、鐵傀儡貼身時的回來線
		double recover = k.ctx.computeOnClient(mc -> blockagent.core.Survival.recoverHp(blockagent.core.Survival.stopHp(
			blockagent.game.SurvivalScan.difficulty(mc.player), 20, 8, java.util.List.of(blockagent.core.Survival.Foe.melee("iron_golem", 2)),
			false, java.util.List.of())));
		// +0.5 容差：waitFor 每 10 tick 取樣一次，最低血量可能略高於實際瞬時低點
		check(killed || low[0] < recover + 0.5, "滿血 hunt 不應該一開始就脫身(最低血量 " + low[0] + "，回來線 " + recover + ")：" + summaries(log));
		System.out.println("[ok] 鐵傀儡 hunt：" + (killed ? "打死" : "打不贏脫身") + "，最低血量 " + low[0] + " | " + summaries(log));
	}

	/**
	 * 蜘蛛會在 2–4 格內撲過來：穿甲有盾、晚上從遠處走過來的蜘蛛，第一口也應該擋下或閃掉。
	 * 簡化：一次一隻蜘蛛，生在 10 格外，連打 5 隻。
	 */
	private void spiderFirstBite(TestKit k, BlockPos c) throws Exception {
		// 撲不撲是隨機的(在範圍內每 tick 1/5)，連打幾隻
		int bitten = 0;
		StringBuilder all = new StringBuilder();
		for (int round = 0; round < 5; round++) {
			int mark = gearUp(k, c, true);
			wearDiamond(k);
			k.cmd("summon minecraft:spider " + TestKit.pos(c.offset(10, 0, round % 2 == 0 ? 0 : 3)) + " {PersistenceRequired:1b}");
			float[] lowest = {20};
			boolean dead = waitFor(k, 20 * 30, () -> {
				lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
				return mobCount(k, EntityTypes.SPIDER) == 0;
			});
			waitLog(k, mark, "fight_summary", 40);
			String log = since(k, mark);
			k.ai.call(k.ctx, "stop", args());
			k.cmd("kill @e[type=minecraft:spider]");
			System.out.println("[spider-result] round=" + round + " dead=" + dead + " lowest=" + lowest[0] + " | " + summaries(log));
			check(dead && alive(k), "應打死蜘蛛：" + summaries(log));
			if (lowest[0] < 20) bitten++;
			all.append(" | ").append(summaries(log));
		}
		check(bitten == 0, "有盾時蜘蛛不應該咬到(5 隻裡被咬 " + bitten + " 次)：" + all);
		System.out.println("[ok] 蜘蛛：5 隻都沒被咬到");
	}

	/**
	 * 岩漿怪用身體撞人、沒有出手冷卻，盾擋一下扣 7 耐久也換不到砍的空檔(Threats.bodySlams)：整場不舉盾擋牠，
	 * 照站位退開、冷卻好了就砍，連分裂出來的小隻一起打死。
	 * 簡化：岩漿怪(大小 3)生在主世界平地 5 格外。
	 */
	private void magmaCubeWithoutShield(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:magma_cube ~5 ~ ~ {Size:3,PersistenceRequired:1b}");
		boolean dead = waitFor(k, 20 * 60, () -> mobCount(k, EntityTypes.MAGMA_CUBE) == 0);
		waitLog(k, mark, "fight_summary", 40);
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		int worn = k.ctx.computeOnClient(mc -> {
			if (mc.player.getOffhandItem().is(Items.SHIELD)) return mc.player.getOffhandItem().getDamageValue();
			var inv = mc.player.getInventory();
			for (int i = 0; i < inv.getContainerSize(); i++) {
				if (inv.getItem(i).is(Items.SHIELD)) return inv.getItem(i).getDamageValue();
			}
			return -1;
		});
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:magma_cube]");
		System.out.println("[magma-result] dead=" + dead + " hp=" + hp + " shield_damage=" + worn + " | " + summaries(log));
		check(dead && alive(k), "60 秒內應打死岩漿怪(含分裂的)：" + summaries(log));
		check(worn == 0, "打岩漿怪不應該用盾擋(盾扣了 " + worn + " 耐久)：" + summaries(log));
		check(!log.contains("magma_cube：block_then_hit") && !log.contains("magma_cube：cornered_shield"),
			"打岩漿怪不應該舉盾等牠：" + summaries(log));
		System.out.println("[ok] 岩漿怪不舉盾 hp=" + hp + " | " + summaries(log));
	}

	/**
	 * 深海守衛瞄準自己時，躲到牆後切斷雷射。
	 * 簡化：水池和牆是指令放的小方塊，深海守衛單獨一隻(不是海底神殿)。
	 */
	private void breakGuardianLaser(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run fill ~5 ~-3 ~-2 ~9 ~-1 ~2 minecraft:water");
		k.cmd("execute as @p at @s run fill ~2 ~0 ~1 ~2 ~1 ~4 minecraft:stone");
		k.cmd("execute as @p at @s run summon minecraft:guardian ~7 ~-2 ~ {PersistenceRequired:1b}");
		boolean hid = waitLog(k, mark, "break_laser_los", 20 * 20);
		String log = since(k, mark);
		k.cmd("kill @e[type=minecraft:guardian]");
		k.cmd("execute as @p at @s run fill ~-8 ~-3 ~-8 ~12 ~-1 ~8 minecraft:stone replace minecraft:water");
		k.cmd("execute as @p at @s run fill ~-8 ~0 ~-8 ~12 ~2 ~8 minecraft:air replace minecraft:stone");
		check(hid && alive(k), "深海守衛瞄準時應躲到牆後：" + log);
		System.out.println("[ok] 躲開深海守衛雷射");
	}

	/**
	 * 固定在交戰時生成尖牙，驗證有閃開且沒有被咬。
	 * 簡化：喚魔者沒有 AI；尖牙用程式直接生在腳下，用 /damage 讓牠先打到自己來觸發自衛。
	 */
	private void dodgeEvokerFangs(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:evoker ~8 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		disableNaturalRegen(k);
		k.cmd("damage @p 1 minecraft:mob_attack by @e[type=minecraft:evoker,limit=1]");
		check(waitLog(k, mark, "self_defense_start", 50), "應先進入自衛");
		float hp = k.server.computeOnServer(s -> k.me(s).getHealth());
		k.onServer(s -> {
			var player = k.me(s);
			// warmupDelayTicks=3：讓尖牙很快冒出來，測即時閃避
			player.level().addFreshEntity(new EvokerFangs(player.level(), player.getX(), player.getY(),
				player.getZ(), 0, 3, null));
		});
		boolean dodged = waitLog(k, mark, "dodge_fangs", 30);
		k.ctx.waitTicks(20);
		float after = k.server.computeOnServer(s -> k.me(s).getHealth());
		k.cmd("kill @e[type=minecraft:evoker]");
		check(dodged && after == hp && alive(k), "尖牙生成後應閃開且不掉血(" + hp + "→" + after + ")：" + since(k, mark));
		System.out.println("[ok] 閃開尖牙，維持 " + after + " HP");
	}

	/**
	 * 喚魔者會邊召喚邊跑：連打 3 場，每場都打到本體、自己沒死；打死幾隻只印出來。
	 * 簡化：喚魔者單獨生在 8 格外(不是林地府邸)。
	 */
	private void evokerPursuit(TestKit k, BlockPos c) throws Exception {
		int kills = 0;
		int survived = 0;
		int hitsOnCaster = 0;
		for (int run = 0; run < 3; run++) {
			int mark = gearUp(k, c, true);
			k.cmd("execute as @p at @s run summon minecraft:evoker ~8 ~ ~ {PersistenceRequired:1b}");
			float lowest = 20;
			int firstHit = -1;
			boolean dead = false;
			for (int elapsed = 0; elapsed <= 800; elapsed += 10) {
				lowest = Math.min(lowest, k.ctx.computeOnClient(mc -> mc.player.getHealth()));
				if (firstHit < 0 && since(k, mark).contains("self_defense_attack\",\"result\":\"evoker")) firstHit = elapsed;
				if (mobCount(k, EntityTypes.EVOKER) == 0) {
					dead = true;
					break;
				}
				if (!alive(k)) break;
				k.ctx.waitTicks(10);
			}
			boolean alive = alive(k);
			if (firstHit >= 0) hitsOnCaster++;
			if (dead) kills++;
			if (alive) survived++;
			System.out.println("[pursuit] evoker run=" + (run + 1) + " killed=" + dead + " alive=" + alive
				+ " first_hit_tick=" + firstHit + " lowest_hp=" + lowest + " " + summaries(since(k, mark)));
		}
		System.out.println("[pursuit] evoker kills=" + kills + "/3");
		check(hitsOnCaster == 3 && survived == 3,
			"喚魔者交手應每場都打到本體、全部存活：hits=" + hitsOnCaster + " survived=" + survived);
	}

	/**
	 * 追不會動的骷髏時，殭屍(一般或小殭屍)從後面追上來：先回頭打殭屍，再打死骷髏。
	 * 簡化：骷髏沒有 AI；殭屍只有 6 血、用程式鎖定自己。
	 */
	private void rangedPursuit(TestKit k, BlockPos c) throws Exception {
		for (boolean fast : new boolean[]{false, true}) {
			int mark = gearUp(k, c, true);
			k.onServer(server -> spawnStationaryArcher(k.me(server), c.east(10)));
			check(waitLog(k, mark, "self_defense_start", 50), "應先追骷髏");
			k.onServer(server -> {
				var p = k.me(server);
				var zombie = EntityTypes.ZOMBIE.create(p.level(), EntitySpawnReason.COMMAND);
				check(zombie != null, "應能生成殭屍");
				zombie.setBaby(fast);
				// 小殭屍速度快、貼身(2 格)會先打斷追擊；一般殭屍速度慢、5.5 格外追不上，應先解決射手(規則見 CombatPolicy.shouldFightPursuer)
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
		}
	}

	/**
	 * 混戰：烈焰使者、骷髏、殭屍一起來，要活下來而且都打死；火球會在地上點火(跟實際遊戲一樣開 mob_griefing)。
	 * 簡化：主世界平地鋪一層地獄岩；三隻怪同時生在固定位置。
	 */
	private void mixedNetherGroup(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("gamerule mob_griefing true");
		k.cmd("execute as @p at @s run fill ~-8 ~-1 ~-8 ~12 ~-1 ~8 minecraft:netherrack");
		k.cmd("execute as @p at @s run summon minecraft:blaze ~5 ~1 ~4 {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~10 ~ ~-3 {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~-1 {PersistenceRequired:1b}");
		java.util.List<String> fires = new java.util.ArrayList<>();
		boolean[] wasBurning = {false};
		boolean done = waitFor(k, 20 * 90, () -> {
			String why = k.ctx.computeOnClient(mc -> {
				var p = mc.player;
				if (!p.isOnFire()) return null;
				var feet = p.blockPosition();
				boolean fireAtFeet = mc.level.getBlockState(feet).is(net.minecraft.world.level.block.Blocks.FIRE);
				var src = p.getLastDamageSource();
				String blaze = mc.level.getEntitiesOfClass(net.minecraft.world.entity.monster.Blaze.class, p.getBoundingBox().inflate(48)).stream()
					.map(b -> "blaze(charged=" + b.isOnFire() + ",guard=" + blockagent.game.Agent.get().blazeWatch.shouldGuard(b, blockagent.game.Agent.get().tick())
						+ ",d=" + Math.round(b.distanceTo(p)) + ")").reduce("", String::concat);
				return "fire_at_feet=" + fireAtFeet + " last_damage=" + (src == null ? "?" : src.getMsgId()) + " using=" + p.isUsingItem() + " " + blaze;
			});
			if (why != null && !wasBurning[0]) fires.add(why + " | tactic_log_tail=" + tail(since(k, mark), 3));
			wasBurning[0] = why != null;
			return mobCount(k, EntityTypes.BLAZE) + mobCount(k, EntityTypes.SKELETON) + mobCount(k, EntityTypes.ZOMBIE) == 0;
		});
		String log = since(k, mark);
		k.cmd("kill @e[type=!minecraft:player]");
		k.cmd("gamerule mob_griefing false");
		k.cmd("execute as @p at @s run fill ~-12 ~0 ~-12 ~12 ~2 ~12 minecraft:air replace minecraft:fire");
		for (String f : fires) System.out.println("[mixed-fire] " + f);
		check(done && alive(k), "混戰應活下來並打死全部：" + log);
		check(fires.isEmpty(), "混戰不應著火：" + fires);
		System.out.println("[ok] 混戰全部打死、沒著火");
	}

	/**
	 * 地上已經有火(地獄岩上的火不會熄)：打怪時不能踩進火裡。
	 * 簡化：火是指令放在地獄岩上的一排，殭屍單獨一隻。
	 */
	private void fightAcrossGroundFire(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run fill ~-8 ~-1 ~-8 ~12 ~-1 ~8 minecraft:netherrack");
		k.cmd("execute as @p at @s run fill ~2 ~0 ~-3 ~3 ~0 ~3 minecraft:fire");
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
			if (why != null && !was[0]) fires.add(why + " | " + tail(since(k, mark), 4));
			was[0] = why != null;
			return mobCount(k, EntityTypes.ZOMBIE) == 0;
		});
		String log = since(k, mark);
		k.cmd("kill @e[type=minecraft:zombie]");
		k.cmd("execute as @p at @s run fill ~-12 ~0 ~-12 ~12 ~2 ~12 minecraft:air replace minecraft:fire");
		for (String f : fires) System.out.println("[ground-fire] " + f);
		check(dead && alive(k), "應打死殭屍：" + log);
		check(fires.isEmpty(), "打怪時不應踩進地上的火：" + fires);
		System.out.println("[ok] 打怪時不踩地上的火 " + summaryOf(log, "zombie"));
	}

	/**
	 * 舉盾對著骷髏時，身上著火的殭屍從背後貼上來：先轉身對付牠，整場不著火。
	 * 簡化：殭屍用指令點著(Fire:2000)，骷髏 10 格外。
	 */
	private void burningZombieFromBehind(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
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
		if (first[0] != null) System.out.println("[flank-fire] " + first[0] + " | " + tail(log, 6));
		k.cmd("kill @e[type=!minecraft:player]");
		check(r[0] && alive(k), "應打死骷髏和殭屍：" + log);
		check(!r[1], "背後著火的殭屍不應打到自己讓自己著火：" + summaries(log));
		System.out.println("[ok] 先對付背後貼上來的殭屍、不著火 flank=" + log.contains("flank") + " | " + summaries(log));
	}

	/**
	 * 界伏蚌子彈飛過來、旁邊站著村民(落在原版劍橫掃範圍 inflate(1, 0.25, 1) 內)：自動改用背包裡的斧頭打掉子彈，不傷到村民。
	 * 簡化：子彈和村民用程式直接生在身邊(沒有界伏蚌)；村民沒有 AI；直接呼叫打擊的判斷，不是自衛接手。
	 */
	private void deflectBesideVillager(TestKit k, BlockPos c) {
		fightReset(k, c);
		k.cmd("item replace entity @p weapon.mainhand with minecraft:iron_sword");
		// 背包放鐵斧：原版劍橫掃會波及子彈旁 1 格內的村民，Deflect 須改換斧頭才安全
		k.give("minecraft:iron_axe", 1);
		k.ctx.waitTicks(25); // 等攻擊冷卻回滿(劍滿蓄才觸發橫掃)
		k.onServer(s -> {
			var p = k.me(s);
			var villager = EntityTypes.VILLAGER.create(s.overworld(), EntitySpawnReason.COMMAND);
			villager.setNoAi(true);
			// 偏 z+1.15：不在瞄準線(z=0)上，但落在子彈碰撞箱往外擴 1 格的劍橫掃區內
			villager.setPos(p.getX() + 2, p.getY(), p.getZ() + 1.15);
			s.overworld().addFreshEntity(villager);
			var bullet = EntityTypes.SHULKER_BULLET.create(s.overworld(), EntitySpawnReason.COMMAND);
			bullet.setNoGravity(true);
			bullet.setPos(p.getX() + 2, p.getY() + 0.8, p.getZ());
			s.overworld().addFreshEntity(bullet);
		});
		check(k.waitUntil(40, mc -> mc.level.getEntitiesOfClass(net.minecraft.world.entity.projectile.ShulkerBullet.class,
			mc.player.getBoundingBox().inflate(4)).size() == 1), "界伏蚌子彈未同步");
		String hit = k.ctx.computeOnClient(Deflect::tryHit);
		boolean destroyed = waitFor(k, 30, () -> mobCount(k, EntityTypes.SHULKER_BULLET) == 0);
		float hp = k.server.computeOnServer(s -> s.overworld().getEntities(EntityTypes.VILLAGER, Entity::isAlive)
			.stream().findFirst().orElseThrow().getHealth());
		String result = "擊落界伏蚌子彈=" + destroyed + "，出手=" + hit + "，村民血量=" + hp;
		System.out.println("[comparison] " + result);
		check("shulker_bullet".equals(hit) && destroyed && hp == 20, result);
	}

	/**
	 * hunt 牛時旁邊有殭屍：只打指定的牛，不換成殭屍。
	 * 簡化：牛和殭屍都沒有 AI、只有 2 血；關掉自衛，只看 hunt。
	 */
	private void huntKeepsRequestedTarget(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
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
	 * 兩側都有骷髏、正在脫身時箭飛過來：閃開，沒被射中。
	 * 簡化：骷髏沒有 AI；箭是指令生的、直線飛過來；關掉自衛，直接建一個脫身中的戰鬥狀態來測閃箭。
	 */
	private void dodgeWhileExposedOnBothSides(TestKit k, BlockPos c) throws Exception {
		fightReset(k, c);
		disableNaturalRegen(k);
		k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, false));
		try {
			k.cmd("item replace entity @p weapon.offhand with minecraft:shield");
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.east(12)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.west(12)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
			k.ctx.waitTicks(10);
			Combat combat = k.ctx.computeOnClient(mc -> {
				var testFight = new Combat(k.agent(), blockagent.game.ActionLog.Source.reflex, "test_escape", new Combat.Mover() {
					@Override
					public void path(baritone.api.pathing.goals.Goal goal) {}
					@Override
					public void stop() {}
				}, false);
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

	private static String tail(String log, int n) {
		String[] lines = log.split("\n");
		StringBuilder b = new StringBuilder();
		for (int i = Math.max(0, lines.length - n); i < lines.length; i++) {
			String l = lines[i];
			int at = l.indexOf("\"result\":");
			b.append(at >= 0 ? l.substring(at + 9, Math.min(l.length(), at + 90)) : l).append(" / ");
		}
		return b.toString();
	}

	/** 盯著自己身上有沒有著火，直到條件成立或逾時；回傳 {是否成立, 是否著過火}。 */
	private static boolean[] watchFire(TestKit k, int maxTicks, java.util.function.BooleanSupplier done) {
		boolean[] burned = {false};
		boolean ok = waitFor(k, maxTicks, () -> {
			if (k.ctx.computeOnClient(mc -> mc.player.isOnFire())) burned[0] = true;
			return done.getAsBoolean();
		});
		return new boolean[]{ok, burned[0]};
	}

	/** 平常就穿著鑽石甲(鐵傀儡沒穿甲一下最多 21.5，等戰前換裝來不及)。 */
	private static void wearDiamond(TestKit k) {
		for (String[] slot : new String[][]{{"head", "helmet"}, {"chest", "chestplate"}, {"legs", "leggings"}, {"feet", "boots"}}) {
			k.cmd("item replace entity @p armor." + slot[0] + " with minecraft:diamond_" + slot[1]);
		}
		k.ctx.waitTicks(4);
	}

	/** 讓鐵傀儡對自己生氣(原版 NeutralMob 的憤怒目標)，牠就會來打自己。 */
	private static void angerGolems(TestKit k) {
		k.onServer(s -> s.overworld().getEntities(EntityTypes.IRON_GOLEM, Entity::isAlive).forEach(g -> {
			g.setPersistentAngerTarget(net.minecraft.world.entity.EntityReference.of(k.me(s)));
			g.startPersistentAngerTimer();
			g.setTarget(k.me(s));
		}));
	}

	/** 最後打到自己的是不是這種怪(原版 100 tick 後才清掉，26.3 javap LivingEntity.baseTick；每 10 tick 查一次不會漏)。 */
	private static boolean hurtBy(TestKit k, net.minecraft.world.entity.EntityType<?> type) {
		return k.server.computeOnServer(s -> {
			var by = k.me(s).getLastHurtByMob();
			return by != null && by.getType() == type;
		});
	}
}
