package blockagent.testkit;

import blockagent.core.CombatPolicy;
import blockagent.game.Bari;
import blockagent.game.combat.Combat;
import blockagent.game.combat.CoverRoute;
import blockagent.game.combat.Deflect;
import blockagent.game.combat.ShieldGuard;
import blockagent.game.reflex.Reflexes;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.CreakingHeartBlockEntity;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.util.List;
import java.util.regex.Pattern;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * 戰鬥(docs/SPEC.md S9.1、S9.1b、S9.1c；docs/REVIEW.md R1、R2、R3、R7)：夜裡在平地放真的怪，讓反射自己處理，
 * 從遊戲狀態和 ActionLog 驗證。每個情境都有上限時間，結束時清掉怪物、補滿血。
 * <p>
 * 預設在一般建置／{@code runClientGameTest} 時跳過(耗時較久)；需要時顯式執行：
 * {@code ./gradlew runClientGameTest -PtestOnly=CombatGameTest} 或 {@code -PcombatTest=true}；
 * 只跑其中幾個情境：再加 {@code -PtestCase=route,group_geared}(名稱見 runTest)。
 */
@SuppressWarnings("UnstableApiUsage")
public class CombatGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		if (TestKit.skipOptIn("CombatGameTest")) return;
		try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
			TestKit k = new TestKit(ctx, sp);
			BlockPos c = k.myPos();
			k.flatArena(c, 30);
			// 苦力怕炸了也不破壞場地
			k.cmd("gamerule mob_griefing false");
			k.start();
			// 情境名稱給 -PtestCase= 用，例如 -PtestCase=route,group_geared 只跑這兩個
			if (TestKit.runCase("danger")) darknessIsAdvisory(k, c);
			k.cmd("time set 18000");
			if (TestKit.runCase("safety_regressions")) safetyRegressions(k, c);
			if (TestKit.runCase("difficulty_safety")) difficultyRetreat(k, c);
			if (TestKit.runCase("hard_hunt") && k.difficulty() == Difficulty.HARD) hardHuntWithdraws(k, c);
			if (TestKit.runCase("unarmed_skeleton")) unarmedDoesNotChargeSkeleton(k, c);
			if (TestKit.runCase("unarmed_two_zombies")) unarmedDisengagesFromTwoZombies(k, c);
			if (TestKit.runCase("unarmed_one_zombie")) unarmedBeatsOneZombie(k, c);
			if (TestKit.runCase("crit")) huntUsesJumpCrits(k, c);
			if (TestKit.runCase("shield")) shieldBlocksSkeletonAndAutoEquips(k, c);
			if (TestKit.runCase("creeper")) creeperHitAndBack(k, c);
			if (TestKit.runCase("mixed")) zombieAndSkeletonTogether(k, c);
			if (TestKit.runCase("chase")) outmatchedChase(k, c);
			if (TestKit.runCase("group_geared")) gearedVsGroup(k, c);
			if (TestKit.runCase("group_cover")) unarmedEscapesGroupWithCover(k, c);
			if (TestKit.runCase("route")) routeHomeAvoidsGroup(k, c);
			if (TestKit.runCase("resume_home")) resumeHomeAfterEscaping(k, c, ShooterBehavior.STILL);
			if (TestKit.runCase("resume_home_pursuit")) resumeHomeAfterEscaping(k, c, ShooterBehavior.PURSUE);
			if (TestKit.runCase("resume_home_moved")) resumeHomeAfterEscaping(k, c, ShooterBehavior.MOVE_INTO_ROUTE);
			if (TestKit.runCase("surrounded")) surroundedDestinationIsReported(k, c);
			if (TestKit.runCase("ring_unarmed")) surroundedOnAllSides(k, c, false);
			if (TestKit.runCase("ring_geared")) surroundedOnAllSides(k, c, true);
			if (TestKit.runCase("retreat")) retreatRecoversThenCancelsOnSecondRetreat(k, c);
			if (TestKit.runCase("retreat_wall")) retreatBehindWallDoesNotOscillate(k, c);
			if (TestKit.runCase("terrain_high")) elevatedArcherAndUnreachableCover(k, c);
			if (TestKit.runCase("cover_route")) retreatPrefersLessExposedRoute(k, c);
			if (TestKit.runCase("bow_duel")) bowAndShieldDuel(k, c);
			if (TestKit.runCase("bow_creeper")) shootCreeperBeforeItSwells(k, c);
			if (TestKit.runCase("bow_distance")) finishDrawAcrossDistanceThreshold(k, c);
			if (TestKit.runCase("bow_kite")) kiteZombieWithBow(k, c, false);
			if (TestKit.runCase("bow_kite_lava")) kiteZombieWithBow(k, c, true);
			if (TestKit.runCase("melee_lava")) meleeNextToLava(k, c, false);
			if (TestKit.runCase("melee_lava_spots")) meleeNextToLava(k, c, true);
			if (TestKit.runCase("bow_cancel_close")) logDrawCancelWhenTargetCloses(k, c);
			if (TestKit.runCase("bow_cancel_blocked")) logDrawCancelWhenTrajectoryCloses(k, c);
			if (TestKit.runCase("bow_cancel_shield")) logDrawCancelForShield(k, c);
			if (TestKit.runCase("bow_cancel_client_state")) cancelDrawAfterClientStateClears(k, c);
			if (TestKit.runCase("bow_cancel_retarget")) logDrawCancelForRetarget(k, c);
			if (TestKit.runCase("bow_embedded")) logArrowAfterLaunch(k, c, false);
			if (TestKit.runCase("bow_unconfirmed")) logArrowAfterLaunch(k, c, true);
			if (TestKit.runCase("bow_roof")) turnToMeleeWhenShotIsBlocked(k, c);
			if (TestKit.runCase("enderman")) doNotShootEnderman(k, c);
			if (TestKit.runCase("crossbow")) useLoadedCrossbow(k, c);
			if (TestKit.runCase("piglin")) respondToPiglinCrossbow(k, c);
			if (TestKit.runCase("blaze_melee")) huntBlazeWithoutBow(k, c);
			if (TestKit.runCase("deep_water")) avoidDeepWaterPursuit(k, c);
			if (TestKit.runCase("shallow_water")) canHuntInShallowWater(k, c);
			if (TestKit.runCase("blast_priority")) avoidCreeperWhileDisengaging(k, c);
			if (TestKit.runCase("retarget")) continueDefenseAfterKill(k, c);
			if (TestKit.runCase("ghast_far")) shootGhastFromAfar(k, c);
			if (TestKit.runCase("ghast_no_bow")) shieldFromGhastWithoutBow(k, c);
			if (TestKit.runCase("blaze_far")) meleeDistantBlazeWithoutBow(k, c);
			if (TestKit.runCase("blaze_burst")) blazeNeverBurns(k, c);
			if (TestKit.runCase("ghast_deflect")) deflectGhastFireball(k, c);
			if (TestKit.runCase("breeze")) fightBreeze(k, c);
			if (TestKit.runCase("shulker")) shulkerNoLevitation(k, c);
			if (TestKit.runCase("axe")) vindicatorKeepsShield(k, c);
			if (TestKit.runCase("ravager")) hitStunnedRavager(k, c);
			if (TestKit.runCase("creaking")) avoidHeartBoundCreaking(k, c);
			if (TestKit.runCase("iron_golem")) ironGolemDefense(k, c);
			if (TestKit.runCase("iron_golem_hunt")) ironGolemHunt(k, c);
			if (TestKit.runCase("spider")) spiderFirstBite(k, c);
			if (TestKit.runCase("magma_cube")) magmaCubeWithoutShield(k, c);
			if (TestKit.runCase("guardian")) breakGuardianLaser(k, c);
			if (TestKit.runCase("evoker")) dodgeEvokerFangs(k, c);
			if (TestKit.runCase("evoker_pursuit")) evokerPursuit(k, c);
			if (TestKit.runCase("ranged_pursuit")) rangedPursuit(k, c);
			if (TestKit.runCase("retreat_corner")) retreatAroundCorner(k, c);
			if (TestKit.runCase("mixed_nether")) mixedNetherGroup(k, c);
			if (TestKit.runCase("ground_fire")) fightAcrossGroundFire(k, c);
			if (TestKit.runCase("flank_melee")) burningZombieFromBehind(k, c);
			if (TestKit.runCase("lit_tnt")) runFromLitTnt(k, c);
			if (TestKit.runCase("contact_path")) pathAroundContactBlocks(k, c);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	// ---- 情境 ----

	/** S9.1c：短暫進出暗處、持續昏暗、補光，以及黑暗中遇到威脅的事件。 */
	private void darknessIsAdvisory(TestKit k, BlockPos c) {
		k.clearInventory();
		BlockPos dark = c.east(12);
		String bounds = TestKit.pos(dark.offset(-1, 0, -1)) + " " + TestKit.pos(dark.offset(1, 2, 1));
		k.cmd("fill " + bounds + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(dark) + " " + TestKit.pos(dark.above()) + " minecraft:air");
		k.ctx.waitTicks(20);
		k.agent().events.drainAll();

		k.cmd("tp @p " + TestKit.pos(dark));
		k.ctx.waitTicks(25);
		String brief = k.ai.call(k.ctx, "get_self").text();
		check(brief.contains("danger=medium reasons=dark,gear_weak")
			&& brief.contains("block_light=0 sky_light=0 sky_visible=false"), "白天的暗處應是中度風險：" + brief);
		check(!brief.contains("low_light:") && !brief.contains("danger_rising:"), "短暫昏暗不應發出告警：" + brief);

		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(10);
		k.cmd("tp @p " + TestKit.pos(dark));
		k.ctx.waitTicks(40);
		String early = k.ai.call(k.ctx, "get_self").text();
		check(!early.contains("low_light:"), "回到亮處後應重新計算昏暗時間：" + early);
		k.ctx.waitTicks(25);
		String sustained = k.ai.call(k.ctx, "get_self").text();
		check(sustained.lines().anyMatch(line -> line.contains("low_light: danger=medium")
				&& line.contains("pos=" + TestKit.pos(dark).replace(' ', ','))
				&& line.contains("block_light=0 sky_light=0 sky_visible=false"))
			&& !sustained.contains("danger_rising:"),
			"持續昏暗應送出附光照與座標的提醒：" + sustained);
		k.ctx.waitTicks(25);
		String repeated = k.ai.call(k.ctx, "get_self").text();
		check(!repeated.contains("low_light:"), "同一段昏暗只提醒一次：" + repeated);
		k.setBlock(dark, Blocks.TORCH.defaultBlockState());
		k.ctx.waitTicks(15);
		String lit = k.ai.call(k.ctx, "get_self").text();
		check(lit.contains("danger=low"), "補光後應回到低度風險：" + lit);

		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + bounds + " minecraft:air");
		k.cmd("time set 18000");
		k.setBlock(c.east(), Blocks.TORCH.defaultBlockState());
		k.ctx.waitTicks(15);
		String outdoorLit = k.ai.call(k.ctx, "get_self").text();
		check(outdoorLit.contains("danger=low reasons=outdoors,gear_weak"), "夜間露天的火把應照亮腳下：" + outdoorLit);

		k.setBlock(c.east(), Blocks.AIR.defaultBlockState());
		for (int z = 0; z < 3; z++) {
			k.cmd("execute at @p run summon minecraft:zombie ~20 ~ ~" + z + " {NoAI:1b,PersistenceRequired:1b}");
		}
		k.ctx.waitTicks(22);
		String high = k.ai.call(k.ctx, "get_self").text();
		check(high.contains("danger_rising: danger=high") && high.contains("hostiles:3")
			&& !high.contains("low_light:"), "遇到怪群應直接告警：" + high);
		k.cmd("kill @e[type=minecraft:zombie]");
		System.out.println("[ok] S9.1c 短暫昏暗、持續提醒、補光與怪群告警");
	}

	private void difficultyRetreat(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		Difficulty difficulty = k.difficulty();
		boolean hard = difficulty == Difficulty.HARD;
		String self = k.ai.call(k.ctx, "get_self").text();
		check(self.contains("difficulty=" + difficulty.getSerializedName()), "應回報伺服器的難度：" + self);
		k.give("minecraft:bread", 8);
		int mark = mark(k);
		k.cmd("summon minecraft:skeleton " + TestKit.pos(c.east(10)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.onServer(s -> {
			var player = k.me(s);
			player.setHealth(10);
			player.getFoodData().setFoodLevel(12);
			player.getFoodData().setSaturation(0);
		});
		k.ctx.waitTicks(24);
		String started = since(k, mark);
		// 停手線不分難度(ARCHITECTURE §5.1)：沒穿甲、看得到自己的骷髏一箭 → 簡單 6 + 3 = 9、普通 6 + 4 = 10、困難 6 + 6 = 12
		double stop = blockagent.core.Survival.stopHp(k.ctx.computeOnClient(mc -> blockagent.game.SurvivalScan.difficulty(mc.player)), 0, 0,
			java.util.List.of(blockagent.core.Survival.Foe.shooter("skeleton", 10)), false, java.util.List.of());
		boolean expectRetreat = 10 <= stop;
		check(started.contains("retreat_start") == expectRetreat, "10 HP 遇到射手：停手線 " + stop + "，" + (expectRetreat ? "應" : "不應") + "撤退：" + started);
		k.cmd("kill @e[type=minecraft:skeleton]");
		if (expectRetreat) {
			if (hard) {
				k.ctx.waitTicks(20);
				check(!since(k, mark).contains("\"action\":\"retreat_recover\""), "射手消失後仍應留出兩秒安全時間：" + since(k, mark));
			}
			check(waitLog(k, mark, "\"action\":\"retreat_recover\"", 50), "安全後應進入回血：" + since(k, mark));
			check(waitFor(k, 20 * 15, () -> !anyReflex(k)), "吃東西回到回來線後應結束撤退：" + since(k, mark));
		}
		k.difficulty("easy");
		System.out.println("[ok] 難度 " + difficulty.getSerializedName() + " 的撤退門檻與回血");
	}

	private void hardHuntWithdraws(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		int mark = mark(k);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.east(3)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var result = k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 30));
		String log = since(k, mark);
		check(result.text().contains("withdrew from an unsafe fight") && log.contains("hunt_odds")
			&& !log.contains("hunt_attack") && alive(k) && count(k, EntityTypes.ZOMBIE) == 1,
			"困難模式空手狩獵應先安全脫身：" + result.text() + "\n" + log);
		System.out.println("[ok] 困難模式的 hunt 會從勝算不足的戰鬥脫身");
	}

	/** R7：空手沒盾遇到骷髏，不衝過去(不出現 charge、也沒有出手)，改成躲或拉開距離。 */
	private void unarmedDoesNotChargeSkeleton(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~10 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		check(waitLog(k, mark, "self_defense_start", 20 * 10), "骷髏 10 格外瞄準時應該觸發自衛：" + since(k, mark));
		k.ctx.waitTicks(20 * 4);
		String log = since(k, mark);
		check(log.contains("hide_from_skeleton") || log.contains("back_off"), "空手對骷髏應該躲起來或拉開距離：" + log);
		check(!log.contains("skeleton：charge"), "空手沒盾不應該衝過去打骷髏：" + log);
		System.out.println("[ok] R7 空手遇到骷髏：躲或拉開距離，不衝");
	}

	/** R7：空手沒甲對 2 隻殭屍打不贏，拉開距離(disengage_outmatched)，不出手。 */
	private void unarmedDisengagesFromTwoZombies(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:zombie ~5 ~ ~1 {PersistenceRequired:1b}");
		check(waitLog(k, mark, "disengage_outmatched", 20 * 15), "空手對 2 隻殭屍應該拉開距離：" + since(k, mark));
		String log = since(k, mark);
		check(!log.contains("self_defense_attack"), "打不贏的時候不應該出手：" + log);
		System.out.println("[ok] R7 空手對 2 隻殭屍：disengage_outmatched");
	}

	/** R7：空手、滿血、沒甲對 1 隻殭屍打得贏(預估掉 7.5 血)：照打而且打死。 */
	private void unarmedBeatsOneZombie(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
		boolean dead = waitFor(k, 20 * 40, () -> count(k, EntityTypes.ZOMBIE) == 0);
		String log = since(k, mark);
		check(dead, "空手滿血對 1 隻殭屍應該打得死：" + log);
		check(log.contains("self_defense_attack") && !log.contains("disengage_outmatched"), "應該照打，不是拉開距離：" + log);
		check(alive(k), "打殭屍時不應該死掉");
		System.out.println("[ok] R7 空手滿血打死 1 隻殭屍");
	}

	/** 跳劈：拿石劍 hunt 一隻不會動的殭屍，至少有一下是暴擊，而且有 fight_summary。 */
	private void huntUsesJumpCrits(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:stone_sword", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~3 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var r = k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 30));
		String log = since(k, mark);
		// 只驗證戰鬥本身；撿不撿得到掉落物是 hunt 另外的事
		check(count(k, EntityTypes.ZOMBIE) == 0, "hunt 應該打死殭屍：" + r.text() + "\n" + log);
		check(log.contains("hunt_attack") && log.contains(" crit"), "拿劍應該跳劈(紀錄有 crit)：" + log);
		check(log.contains("fight_summary") && log.matches("(?s).*crits=[1-9].*"), "fight_summary 應該記到暴擊：" + log);
		System.out.println("[ok] 跳劈：hunt 拿石劍有暴擊");
	}

	/**
	 * R1、R2、自動備戰：背包裡有鐵甲、盾牌和石劍(都沒穿)，骷髏出現時自動穿上；牠射箭時盾牌擋下(盾牌耐久減少)，
	 * 而且最後打死牠、自己沒死。
	 */
	private void shieldBlocksSkeletonAndAutoEquips(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
		boolean dead = waitFor(k, 20 * 60, () -> count(k, EntityTypes.SKELETON) == 0);
		String log = since(k, mark);
		int shieldDamage = k.ctx.computeOnClient(mc -> mc.player.getOffhandItem().getDamageValue());
		check(dead, "全副武裝應該打死骷髏：" + log);
		check(alive(k), "全副武裝打骷髏不應該死");
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		// 箭瞄準放箭當下的位置：閃得開就側移，閃不開才舉盾(S9.1b)
		boolean blocked = shieldDamage > 0 || log.matches("(?s).*shield_blocks=[1-9].*");
		check(blocked || log.contains("dodge_arrow"), "骷髏拉弓時應該閃開或舉盾擋下：" + log);
		check(hp >= 14, "全副武裝打一隻骷髏不應該掉太多血(剩 " + hp + ")：" + log);
		k.difficulty("easy");
		System.out.println("[ok] R1 閃箭或擋箭(盾耐久 -" + shieldDamage + "、閃箭 " + log.contains("dodge_arrow") + ")、自動備戰、打死骷髏，血量 " + hp
			+ " | " + summaryOf(log, "skeleton"));
	}

	/** 苦力怕：拿石劍打了就退(出手前衝刺擊退)，在牠炸之前打死，自己沒被炸到。 */
	private void creeperHitAndBack(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:stone_sword", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:creeper ~5 ~ ~ {PersistenceRequired:1b}");
		boolean gone = waitFor(k, 20 * 30, () -> count(k, EntityTypes.CREEPER) == 0);
		check(waitLog(k, mark, "fight_summary", 40), "苦力怕交戰結束應留下統計：" + since(k, mark));
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		check(gone, "30 秒內應該解決苦力怕：" + log);
		check(log.contains("hit_and_back"), "打苦力怕應該打了就退：" + log);
		check(summaryOf(log, "creeper").contains("result=killed"), "苦力怕應該是被打死的，不是自己炸掉：" + log);
		check(hp >= 14, "不應該被苦力怕炸到(血量剩 " + hp + ")：" + log);
		System.out.println("[ok] 苦力怕：打了就退、在爆炸前打死，血量 " + hp + " | " + summaryOf(log, "creeper"));
	}

	/** 混戰：殭屍貼身、骷髏在遠處射箭；全副武裝要兩隻都打死，血量不能掉太多。 */
	private void zombieAndSkeletonTogether(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
		check(alive(k) && hp >= 8, "混戰後血量應該 ≥ 8(剩 " + hp + ")：" + log);
		if (hard) {
			System.out.println("[ok] 困難混戰：剩怪=" + groupCount(k) + " hp=" + hp + " | " + summaries(log));
			return;
		}
		// 殭屍被擊退後重新貼上時冷卻總是滿的：滿了也要跳劈，不然實戰打不出暴擊(修正前 0/5)
		check(summaryOf(log, "zombie").matches(".*crits=[1-9].*"), "自衛打殭屍應該有跳劈暴擊：" + summaries(log));
		System.out.println("[ok] 混戰：殭屍 + 骷髏都打死，血量 " + hp + " | " + summaries(log));
	}

	/**
	 * 空手被 2 隻殭屍追：打不贏要甩掉牠們，不能一直被追著打、反覆觸發自衛。先記下數據(觸發次數、挨打、血量)。
	 */
	private void outmatchedChase(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
		// 甩掉牠們，不要被追著反覆觸發(修正前 30 秒觸發 8 次)
		check(starts <= 3, "被追 30 秒觸發自衛 " + starts + " 次，應該甩掉牠們(≤ 3 次)：" + summaries(log));
		// 站著沒任務，冷卻過了牠們追上來打一兩下是正常的；修正前被追著打到 14.8
		check(hp >= 16, "甩掉牠們就不該一直挨打(血量剩 " + hp + ")：" + summaries(log));
		System.out.println("[ok] 空手被 2 隻殭屍追：甩掉牠們(自衛 " + starts + " 次)、沒出手，血量 " + hp);
	}

	// ---- 一群怪(晚上通常是一群一起來) ----

	/** A1：全副武裝遇到一群(2 隻骷髏分在兩個方向 + 2 隻殭屍)：打得贏就打完、打不贏就脫身；不能死、血量不能掉太多。 */
	private void gearedVsGroup(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
		System.out.println("[data] A1 全副武裝對一群：剩 " + groupCount(k) + " 隻 hp=" + hp + " | " + odds(log) + summaries(log));
		check(alive(k), "全副武裝對一群不應該死：" + summaries(log));
		check(settled, "60 秒內應該打完或甩掉整群：" + summaries(log));
		check(hp >= 6, "對一群打完血量應該 ≥ 6(剩 " + hp + ")：" + summaries(log));
		if (hard) {
			System.out.println("[ok] 困難模式鐵裝對怪群：剩怪=" + groupCount(k) + " hp=" + hp);
			return;
		}
		// 鐵甲 + 盾 + 石劍：勝算夠(兩隻骷髏差 90 度，盾牌對著目標那隻)，應該打而不是跑。
		// 自衛只處理衝著自己來的；沒靠近的(16 格外、沒打過自己)不追，所以不要求全部打死
		int kills = TestKit.sumFightMetric(log, "kills=");
		String left = "skeleton=" + count(k, EntityTypes.SKELETON) + " zombie=" + count(k, EntityTypes.ZOMBIE);
		check(odds(log).isEmpty(), "全副武裝不應該決定脫身：" + odds(log) + " | " + summaries(log));
		check(kills >= 2, "全副武裝應該打死衝過來的(打死 " + kills + " 隻，剩 " + left + ")：" + summaries(log));
		check(groupCount(k) == 0 || nearestGroupMob(k) > 8, "結束時不應該還有怪貼在身邊(剩 " + left + ")");
		System.out.println("[ok] A1 全副武裝對一群：打死 " + kills + " 隻、剩 " + left + "，血量 " + hp);
	}

	/** A2：空手遇到同樣一群，場上有柱子：借掩護脫身、甩掉整群，沒死、沒有反覆觸發。 */
	private void unarmedEscapesGroupWithCover(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
		System.out.println("[data] A2 空手對一群(有柱子)：self_defense_start=" + starts + " nearest=" + Math.round(nearest) + " hp=" + hp
			+ " | " + odds(log) + summaries(log));
		check(alive(k), "空手對一群不應該死：" + summaries(log));
		check(log.contains("hide_from_skeleton") || log.contains("back_off") || log.contains("disengage_outmatched"), "應該脫身：" + log);
		check(!log.contains("skeleton：charge"), "空手不應該衝骷髏：" + summaries(log));
		check(starts <= 4, "40 秒觸發自衛 " + starts + " 次，應該甩掉整群(≤ 4 次)：" + summaries(log));
		check(hp >= 6, "脫身後血量應該 ≥ 6(剩 " + hp + ")：" + summaries(log));
		System.out.println("[ok] A2 空手借掩護脫身：自衛 " + starts + " 次，血量 " + hp + "，最近的怪 " + Math.round(nearest) + " 格");
	}

	/**
	 * B：回家的直線旁邊有怪(不動的骷髏和殭屍)：繞開遠程怪到射程外、近戰怪 8 格外。
	 * 回程時骷髏已經不在了(移走)，但脫身時記下了牠的位置：照樣繞開。
	 */
	private void routeHomeAvoidsGroup(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		BlockPos home = c.offset(0, 0, 40);
		BlockPos skel = c.offset(5, 0, 20), zomb = c.offset(4, 0, 6);
		k.cmd("summon minecraft:skeleton " + TestKit.pos(skel) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("summon minecraft:zombie " + TestKit.pos(zomb) + " {NoAI:1b,PersistenceRequired:1b}");
		// 帶 NBT 叫出來的骷髏不會自動拿弓；沒弓的骷髏是近戰怪(只繞 8 格)
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.ctx.waitTicks(10);
		double[] min = walk(k, home, List.of(skel, zomb));
		System.out.println("[data] B 去程：離骷髏最近 " + Math.round(min[0]) + " 格、離殭屍最近 " + Math.round(min[1]) + " 格、到家=" + (min[2] > 0));
		check(min[2] > 0, "應該走到家");
		check(min[0] >= 13, "回家應該繞開骷髏到射程外(最近 " + Math.round(min[0]) + " 格)");
		check(min[1] >= 6, "回家應該繞開殭屍(最近 " + Math.round(min[1]) + " 格)");

		// 記住剛才那群怪的位置，再把骷髏移走(看不到了)、殭屍清掉：回程照樣繞開骷髏原本的位置
		k.ctx.runOnClient(mc -> k.agent().danger.remember(mc, null, 64, k.agent().tick()));
		k.cmd("tp @e[type=minecraft:skeleton] " + c.getX() + " " + c.getY() + " " + (c.getZ() - 300));
		k.cmd("kill @e[type=minecraft:zombie]");
		k.ctx.waitTicks(20);
		double[] back = walk(k, c, List.of(skel));
		System.out.println("[data] B 回程(骷髏已移走、靠記憶)：離原位置最近 " + Math.round(back[0]) + " 格、到達=" + (back[2] > 0));
		check(back[2] > 0, "回程應該走到");
		check(back[0] >= 13, "回程應該照記憶繞開骷髏原本的位置(最近 " + Math.round(back[0]) + " 格)");
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		System.out.println("[ok] B 回家繞開怪：骷髏 " + Math.round(min[0]) + " 格、殭屍 " + Math.round(min[1]) + " 格、靠記憶 " + Math.round(back[0]) + " 格");
	}

	private enum ShooterBehavior { STILL, PURSUE, MOVE_INTO_ROUTE }

	/** 在回家途中遇到射手，實測脫身後接回同一個 goto，量測回程與重啟自衛。 */
	private void resumeHomeAfterEscaping(TestKit k, BlockPos c, ShooterBehavior behavior) throws Exception {
		reset(k, c);
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		k.difficulty("normal");
		k.give("minecraft:bread", 8);
		BlockPos home = c.offset(0, 0, 42);
		BlockPos west = c.offset(-9, 0, 13);
		BlockPos east = c.offset(8, 0, 14);
		int mark = mark(k);
		var go = k.ai.call(k.ctx, "goto", args("x", home.getX(), "y", home.getY(), "z", home.getZ(), "wait_sec", 0));
		check(go.ok(), "回家 goto 失敗：" + go.text());
		var originalTask = k.agent().tasks.current();
		check(k.waitUntil(80, mc -> mc.player.blockPosition().getZ() >= c.getZ() + 3), "應先開始走回家");
		for (BlockPos archer : List.of(west, east)) {
			k.cmd("summon minecraft:skeleton " + TestKit.pos(archer) + " {NoAI:1b,PersistenceRequired:1b}");
		}
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.onServer(server -> server.overworld().getEntities(EntityTypes.SKELETON, mob -> mob.isAlive()).forEach(mob -> {
			mob.setAggressive(true);
			mob.setNoAi(behavior != ShooterBehavior.PURSUE);
		}));
		check(waitLog(k, mark, "self_defense_start", 100), "應在回家途中進入自衛：" + since(k, mark));
		check(waitFor(k, 20 * 20, () -> since(k, mark).contains("self_defense_end")),
			"應有脫身結算：" + since(k, mark));
		BlockPos escapedAt = k.myPos();
		check(k.agent().tasks.current() == originalTask, "應接回原本的 goto：" + since(k, mark));
		if (behavior == ShooterBehavior.MOVE_INTO_ROUTE) {
			check(k.waitUntil(100, mc -> {
				var executor = Bari.b().getPathingBehavior().getCurrent();
				return executor != null && executor.getPath().length() - executor.getPosition() > 18;
			}), "應先算出恢復後的路徑");
			BlockPos acrossRoute = k.ctx.computeOnClient(mc -> {
				var executor = Bari.b().getPathingBehavior().getCurrent();
				return executor.getPath().positions().get(executor.getPosition() + 16);
			});
			k.cmd("tp @e[type=minecraft:skeleton,limit=1,sort=nearest] " + TestKit.pos(acrossRoute));
		}
		double closestToEncounter = Double.MAX_VALUE;
		double closestToLiveShooter = Double.MAX_VALUE;
		for (int t = 0; t < 20 * 30 && k.agent().tasks.hasActiveTask(); t++) {
			BlockPos at = k.myPos();
			closestToEncounter = Math.min(closestToEncounter, Math.sqrt(Math.min(at.distSqr(west), at.distSqr(east))));
			closestToLiveShooter = Math.min(closestToLiveShooter, nearestGroupMob(k));
			k.ctx.waitTick();
		}
		String log = since(k, mark);
		int starts = log.split("\"action\":\"self_defense_start\"", -1).length - 1;
		boolean arrived = k.myPos().distManhattan(home) <= 3;
		int replans = log.split("\"action\":\"goto_replan\"", -1).length - 1;
		System.out.println("[data] 脫身後回家 behavior=" + behavior + " escaped=" + escapedAt.toShortString() + " end="
			+ k.myPos().toShortString() + " arrived=" + arrived + " starts=" + starts + " replans=" + replans
			+ " closestToEncounter=" + closestToEncounter + " closestToLiveShooter=" + closestToLiveShooter
			+ " | " + summaries(log));
		check(alive(k) && arrived, "應保有原目標並成功回家：" + log);
		if (behavior == ShooterBehavior.STILL) {
			check(starts == 1 && replans == 0, "固定射手情境應只自衛一次並沿原定避讓路徑回家：" + log);
		} else if (behavior == ShooterBehavior.MOVE_INTO_ROUTE) {
			check(starts == 1 && replans > 0 && replans <= 2, "射手移到原路時應有限重算並避免再觸發自衛：" + log);
			check(closestToLiveShooter >= 8, "重算後應遠離切入路線的射手，最近 " + closestToLiveShooter + " 格");
		}
		k.ai.call(k.ctx, "stop");
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		k.difficulty("easy");
	}

	/** B2：目的地被怪圍住：goto 不卡住，回報 destination_hostile 給 AI。 */
	private void surroundedDestinationIsReported(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		BlockPos home = c.offset(0, 0, -25);
		for (int[] o : new int[][]{{3, 0}, {-3, 0}, {0, 3}}) {
			k.cmd("summon minecraft:zombie " + TestKit.pos(home.offset(o[0], 0, o[1])) + " {NoAI:1b,PersistenceRequired:1b}");
		}
		k.cmd("summon minecraft:skeleton " + TestKit.pos(home.offset(0, 0, -5)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.ctx.waitTicks(10);
		var r = k.ai.call(k.ctx, "goto", args("x", home.getX(), "y", home.getY(), "z", home.getZ(), "wait_sec", 0));
		k.ai.call(k.ctx, "stop");
		check(r.ok(), "goto 不應該失敗：" + r.text());
		check(r.text().contains("destination_hostile") && r.text().contains("zombie:3") && r.text().contains("skeleton:1"),
			"目的地被怪圍住應該回報 destination_hostile：" + r.text());
		System.out.println("[ok] B2 目的地被怪圍住：回報 destination_hostile");
	}

	/**
	 * C：被遠程怪包圍(3 隻骷髏在 12 格外、每隔 120 度一隻，再加 2 隻殭屍從 5 格外過來)，空地沒有掩體，
	 * normal 難度、背包有麵包、滿血。盾牌只擋得了一個方向，也找不到三隻都看不到的位置。
	 * 空手：要跑出射程、甩掉整群；全副武裝：打得贏就打，打不贏也要脫身。兩種都不能死(死了又重生也算死)。
	 */
	private void surroundedOnAllSides(TestKit k, BlockPos c, boolean geared) throws Exception {
		reset(k, c);
		String label = geared ? "C2 全副武裝被遠程包圍" : "C1 空手被遠程包圍";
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
		String left = "skeleton=" + count(k, EntityTypes.SKELETON) + " zombie=" + count(k, EntityTypes.ZOMBIE);
		System.out.println("[data] " + label + "：" + secs + " 秒、打死 " + kills + " 隻、剩 " + left + "、最低血量 " + lowest[0] + "、結束血量 " + hp
			+ "、自衛 " + starts + " 次、撤退 " + retreats + " 次、最近的怪 " + Math.round(nearestGroupMob(k)) + " 格 | " + odds(log) + summaries(log));
		check(alive(k), label + "不應該死：" + summaries(log));
		check(settled, label + "：60 秒內應該打完或甩掉整群(剩 " + left + ")：" + summaries(log));
		check(groupCount(k) == 0 || nearestGroupMob(k) > 8, label + "：結束時不應該還有怪貼在身邊(剩 " + left + ")");
		if (!geared) {
			check(!log.contains("skeleton：charge"), "空手不應該衝骷髏：" + summaries(log));
			check(starts <= 3, "空手被圍觸發自衛 " + starts + " 次，應該一次甩掉(≤ 3 次)：" + summaries(log));
		}
		System.out.println("[ok] " + label + "：最低血量 " + lowest[0] + "、結束 " + hp + "、打死 " + kills + " 隻");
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
		return count(k, EntityTypes.SKELETON) + count(k, EntityTypes.ZOMBIE);
	}

	/** 離自己最近的骷髏或殭屍有幾格(沒有了回傳很大的數)。 */
	private static double nearestGroupMob(TestKit k) {
		var me = k.ctx.computeOnClient(mc -> mc.player.position());
		return k.server.computeOnServer(s -> {
			double best = 1e9;
			for (var e : s.overworld().getEntities(EntityTypes.SKELETON, x -> x.isAlive())) best = Math.min(best, e.position().distanceTo(me));
			for (var e : s.overworld().getEntities(EntityTypes.ZOMBIE, x -> x.isAlive())) best = Math.min(best, e.position().distanceTo(me));
			return best;
		});
	}

	private static boolean anyReflex(TestKit k) {
		return k.agent().reflexes.active() != null;
	}

	/** goto 到 to，每 tick 記下離各點的最近水平距離；回傳 [離第 1 點, 離第 2 點, 到了沒(1/0)]。 */
	private static double[] walk(TestKit k, BlockPos to, List<BlockPos> points) {
		var r = k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
		check(r.ok(), "goto 失敗：" + r.text());
		double[] min = {1e9, 1e9, 0};
		for (int t = 0; t < 20 * 45; t++) {
			var pos = k.ctx.computeOnClient(mc -> mc.player.position());
			for (int i = 0; i < points.size() && i < 2; i++) {
				var pt = points.get(i);
				double dx = pos.x - (pt.getX() + 0.5), dz = pos.z - (pt.getZ() + 0.5);
				min[i] = Math.min(min[i], Math.sqrt(dx * dx + dz * dz));
			}
			if (!k.agent().tasks.hasActiveTask()) break;
			k.ctx.waitTick();
		}
		var end = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
		min[2] = end.distManhattan(to) <= 3 ? 1 : 0;
		k.ai.call(k.ctx, "stop");
		return min;
	}

	/**
	 * R3：低血量時撤退會暫停任務、跑開、停下吃東西，血量 > 10 才結束並接著做；同一個任務第二次撤退則取消任務。
	 * 殭屍用 NoAI 固定在原地，結果才穩定。
	 */
	private void retreatRecoversThenCancelsOnSecondRetreat(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:bread", 8);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~7 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		// 往跟殭屍垂直的方向走一段，撤退時要暫停這個任務
		var go = k.ai.call(k.ctx, "goto", args("x", c.getX(), "y", c.getY(), "z", c.getZ() + 26, "wait_sec", 0));
		check(go.ok(), "goto 失敗：" + go.text());
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		lowHealth(k);
		String ev = k.eventsUntil("reflex=retreat", 40);
		check(ev.contains("result=recovered") && ev.contains("task_resumed="), "第一次撤退應該回血後接著做任務：" + ev);
		check(k.ctx.computeOnClient(mc -> mc.player.getHealth()) > 10, "撤退結束時血量應該 > 10");
		check(k.agent().tasks.hasActiveTask(), "第一次撤退後 goto 應該還在進行");

		// 同一個任務第二次撤退：把殭屍拉到身邊再壓低血量
		k.cmd("execute as @p at @s run tp @e[type=minecraft:zombie,limit=1] ~5 ~ ~");
		lowHealth(k);
		ev = k.eventsUntil("reflex=retreat", 40);
		check(ev.contains("outcome=retreated_twice") && ev.contains("task_cancelled="), "同一個任務第二次撤退應該取消任務：" + ev);
		check(!k.agent().tasks.hasActiveTask(), "第二次撤退後任務應該被取消");
		System.out.println("[ok] R3 撤退：回血後接著做；同一任務第二次撤退就取消");
	}

	/**
	 * 局部地形 1：4 格內有怪但隔一道牆看不到視線，低血撤退必須先拉開距離再進 RECOVER，不可每 2 tick 在 RUN/RECOVER 之間震盪。
	 */
	private void retreatBehindWallDoesNotOscillate(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:bread", 8);
		// 在玩家東側 2 格蓋一道 3×3 石牆，牆後 1 格放不動的殭屍(距離 3 格、視線被牆完全擋住)
		k.cmd("fill " + (c.getX() + 2) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 2) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:stone");
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(3, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		int mark = mark(k);
		k.agent().events.drainAll();
		lowHealth(k);
		String ev = k.eventsUntil("reflex=retreat", 40);
		String log = since(k, mark);
		k.cmd("fill " + (c.getX() + 2) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 2) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:air");
		int recoverLogs = log.split("retreat_recover", -1).length - 1;
		check(ev.contains("result=recovered"), "隔牆低血撤退應該拉開後回血結束：" + ev + "\n" + log);
		check(recoverLogs <= 2, "不該在 RUN/RECOVER 間震盪(retreat_recover=" + recoverLogs + ")：" + log);
		check(k.ctx.computeOnClient(mc -> mc.player.getHealth()) > 10, "撤退結束時血量應該 > 10");
		System.out.println("[ok] 地形撤退：隔牆 3 格低血撤退無震盪(retreat_recover=" + recoverLogs + ")");
	}

	/**
	 * 局部地形 2：高台上的骷髏往下射、旁邊放一個看得到但四周封死走不進去的假掩體格；空手脫身不能卡在假掩體前挨射，必須退回逃跑脫身。
	 */
	private void elevatedArcherAndUnreachableCover(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		k.give("minecraft:bread", 8);
		// 東側 10 格蓋 3 格高台放骷髏
		k.cmd("fill " + (c.getX() + 9) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 11) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:stone");
		// 西側 4 格蓋一個四周 3 格高封閉的 1×1 空心石框(內部符合 findCover 的隱藏條件但完全走不進去)
		k.cmd("fill " + (c.getX() - 5) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() - 3) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:stone");
		k.cmd("fill " + (c.getX() - 4) + " " + c.getY() + " " + c.getZ() + " "
			+ (c.getX() - 4) + " " + (c.getY() + 1) + " " + c.getZ() + " minecraft:air");
		int mark = mark(k);
		k.cmd("summon minecraft:skeleton " + TestKit.pos(c.offset(10, 3, 0)) + " {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		boolean escaped = waitFor(k, 20 * 35, () -> nearestGroupMob(k) > 16 && !anyReflex(k));
		String log = since(k, mark);
		double nearest = nearestGroupMob(k);
		k.difficulty("easy");
		k.cmd("fill " + (c.getX() - 6) + " " + c.getY() + " " + (c.getZ() - 2) + " "
			+ (c.getX() + 12) + " " + (c.getY() + 4) + " " + (c.getZ() + 2) + " minecraft:air");
		check(alive(k), "高台骷髏＋不可達掩體脫身不該死亡：" + summaries(log));
		check(escaped, "應略過不可達掩體並跑出高台骷髏射程(目前最近 " + Math.round(nearest) + " 格)：" + summaries(log));
		System.out.println("[ok] 地形高台＋不可達掩體：成功脫身(距離 " + Math.round(nearest) + " 格)");
	}


	/** 直線較近的西側掩體需要承受更多兩側火力；較遠的南側掩體沿路較早避開一位射手。 */
	private void retreatPrefersLessExposedRoute(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:bread", 8);
		int[][] walls = {{0, -4, 2, -4}, {-3, -1, -3, 0}, {1, 4, 1, 6}};
		for (int[] wall : walls) {
			k.cmd("fill " + TestKit.pos(c.offset(wall[0], 0, wall[1])) + " "
				+ TestKit.pos(c.offset(wall[2], 2, wall[3])) + " minecraft:stone");
		}
		try {
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.offset(9, 0, -4)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.offset(9, 0, 5)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
			check(k.waitUntil(60, mc -> mc.level.getEntitiesOfClass(Skeleton.class,
				mc.player.getBoundingBox().inflate(16), mc.player::hasLineOfSight).size() == 2), "起點應同時暴露於兩位射手");
			BlockPos cover = k.ctx.computeOnClient(mc -> new CoverRoute().choose(mc,
				mc.level.getEntitiesOfClass(Skeleton.class,
					mc.player.getBoundingBox().inflate(16)), k.agent().tick()));
			check(c.offset(-2, 0, 6).equals(cover), "應優先選沿路曝露較少的南側掩體，選到 " + cover);
			long started = k.agent().tick();
			lowHealth(k);
			check(k.waitUntil(20 * 8, mc -> mc.player.blockPosition().getZ() - c.getZ() >= 4
				&& mc.level.getEntitiesOfClass(Skeleton.class,
					mc.player.getBoundingBox().inflate(16), mc.player::hasLineOfSight).isEmpty()),
				"低血撤退應沿南側切斷兩位射手的視線");
			System.out.println("[ok] 兩側射手：撤往沿路曝露較少的掩體，切斷視線耗時 " + (k.agent().tick() - started) + " tick");
		} finally {
			for (int[] wall : walls) {
				k.cmd("fill " + TestKit.pos(c.offset(wall[0], 0, wall[1])) + " "
					+ TestKit.pos(c.offset(wall[2], 2, wall[3])) + " minecraft:air");
			}
		}
	}

	/** R17、R19：同一場對射要能在箭到前舉盾，也要能還擊。 */
	private void bowAndShieldDuel(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		giveArmor(k, k.difficulty() == Difficulty.HARD ? "diamond" : "iron");
		k.give("minecraft:shield", 1);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 24);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~12 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		check(k.waitUntil(100, mc -> mc.player.getOffhandItem().is(Items.SHIELD) && mc.player.getUseItem().is(Items.BOW)),
			"對射開始時應備妥弓盾：" + since(k, mark));
		// 骷髏自然射擊可能全數偏離，額外送一支飛向角色且足以扣盾耐久的箭。
		k.onServer(server -> {
			ServerPlayer player = k.me(server);
			var level = player.level();
			var archer = level.getEntities(EntityTypes.SKELETON, mob -> mob.isAlive()).getFirst();
			var arrow = EntityTypes.ARROW.create(level, EntitySpawnReason.COMMAND);
			check(arrow != null, "應能生成朝玩家飛來的箭");
			arrow.setOwner(archer);
			arrow.setBaseDamage(6);
			arrow.setPos(player.getX() + 10, player.getY() + 1.4, player.getZ());
			arrow.setDeltaMovement(-1.25, 0.15, 0);
			level.addFreshEntity(arrow);
		});
		check(waitFor(k, 20 * 45, () -> count(k, EntityTypes.SKELETON) == 0), "弓盾對射應能擊殺骷髏：" + since(k, mark));
		check(waitLog(k, mark, "fight_summary", 40), "對射應留下統計：" + since(k, mark));
		String log = since(k, mark);
		String summary = summaryOf(log, "skeleton");
		int shots = log.split("\"action\":\"self_defense_shoot\"", -1).length - 1;
		int arrows = k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.ARROW));
		check(alive(k) && (log.contains("shield_vs_bow") || log.contains("dodge_arrow")) && log.contains("bow_duel"), "應交替射擊與閃箭或舉盾：" + log);
		check(shots > 0 && shots == 24 - arrows && summary.contains(" shots=" + shots + " "),
			"射擊紀錄、伺服器箭數和統計應一致：剩箭=" + arrows + " " + summary);
		check(summary.matches(".*shield_blocks=[1-9][0-9]*.*") || summary.contains("dodge_arrow"), "對射時應閃開或用盾擋到至少一箭：" + summary);
		k.difficulty("easy");
		System.out.println("[ok] R17 R19 弓盾對射 " + summary);
	}

	/** 有弓時，16 格外射火球的地獄幽靈也要回射(2026-11-29 試玩：從來不打地獄幽靈)。 */
	private void shootGhastFromAfar(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 32);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:ghast ~30 ~3 ~ {PersistenceRequired:1b}");
		// 地獄幽靈會到處飄，不一定射得死：只看 16 格外有沒有觸發、有沒有用弓回射
		check(waitLog(k, mark, "fight_summary", 20 * 45), "遠處的地獄幽靈應觸發自衛：" + since(k, mark));
		String log = since(k, mark);
		String summary = summaryOf(log, "ghast");
		var start = java.util.regex.Pattern.compile("ghast targeting_you dist=([0-9.]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > 16, "應在 16 格外就對地獄幽靈出手：" + log);
		check(alive(k) && summary.matches(".* shots=[1-9][0-9]* .*"), "應用弓回射地獄幽靈：" + summary);
		k.cmd("kill @e[type=minecraft:ghast]");
		k.difficulty("easy");
		System.out.println("[ok] 有弓時回射遠處的地獄幽靈 " + summary);
	}

	/** 沒弓時被地獄幽靈攻擊：往遠處跑沒用，空地上沒掩體就停下舉盾(2026-11-29)。 */
	private void shieldFromGhastWithoutBow(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:ghast ~30 ~3 ~ {PersistenceRequired:1b}");
		check(waitLog(k, mark, "shield_vs_ghast", 20 * 30), "沒弓被地獄幽靈攻擊時應舉盾：" + since(k, mark));
		String log = since(k, mark);
		var start = java.util.regex.Pattern.compile("ghast targeting_you dist=([0-9.]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > 16, "應在 16 格外就處理地獄幽靈：" + log);
		check(!log.contains("flee_ghast"), "沒弓時不應往遠處跑：" + log);
		k.cmd("kill @e[type=minecraft:ghast]");
		k.difficulty("easy");
		System.out.println("[ok] 沒弓時被地獄幽靈攻擊會舉盾，不亂跑");
	}

	/** 沒弓時遠處射火球的烈焰使者：走過去近戰(2026-11-29)。 */
	private void meleeDistantBlazeWithoutBow(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:diamond_sword", 1);
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~24 ~1 ~ {PersistenceRequired:1b}");
		check(waitFor(k, 20 * 45, () -> count(k, EntityTypes.BLAZE) == 0), "應走過去打死遠處的烈焰使者：" + since(k, mark));
		check(waitLog(k, mark, "fight_summary", 40), "應留下統計：" + since(k, mark));
		String log = since(k, mark);
		var start = java.util.regex.Pattern.compile("blaze targeting_you dist=([0-9.]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > 16, "應在 16 格外就處理烈焰使者：" + log);
		String summary = summaryOf(log, "blaze");
		check(alive(k) && summary.matches(".* swings=[1-9][0-9]* .*"), "應近戰打死烈焰使者：" + summary);
		k.difficulty("easy");
		System.out.println("[ok] 沒弓時走過去打遠處的烈焰使者 " + summary);
	}

	/** 舉劍盾、穿鑽石套打附近的怪；回傳開戰前的紀錄位置。 */
	private int gearUp(TestKit k, BlockPos c, boolean shield) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:diamond_sword", 1);
		if (shield) k.give("minecraft:shield", 1);
		return mark(k);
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

	/** 烈焰使者：照蓄力時間舉盾，其他時間砍，整場不著火(2026-11-29 試玩：每次都著火)。 */
	private void blazeNeverBurns(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~5 ~1 ~ {PersistenceRequired:1b}");
		boolean[] r = watchFire(k, 20 * 45, () -> count(k, EntityTypes.BLAZE) == 0);
		String log = since(k, mark);
		check(r[0] && alive(k), "應打死烈焰使者：" + log);
		check(!r[1], "打烈焰使者整場不應著火：" + summaryOf(log, "blaze"));
		System.out.println("[ok] 打烈焰使者不著火 " + summaryOf(log, "blaze"));
	}

	/** 沒弓時把地獄幽靈的火球打回去打死牠。 */
	private void deflectGhastFireball(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:ghast ~20 ~1 ~ {PersistenceRequired:1b}");
		check(waitFor(k, 20 * 60, () -> count(k, EntityTypes.GHAST) == 0), "應把火球打回去打死地獄幽靈：" + since(k, mark));
		String log = since(k, mark);
		check(alive(k) && log.contains("deflect_"), "應有打回火球的紀錄：" + log);
		System.out.println("[ok] 把火球打回去打死地獄幽靈");
	}

	/** 旋風人：風彈打回去或擋掉，近戰打死。 */
	private void fightBreeze(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:breeze ~8 ~ ~ {PersistenceRequired:1b}");
		check(waitFor(k, 20 * 60, () -> count(k, EntityTypes.BREEZE) == 0), "應打死旋風人：" + since(k, mark));
		String log = since(k, mark);
		check(alive(k), "打旋風人不應陣亡：" + log);
		System.out.println("[ok] 打死旋風人 deflect=" + log.contains("deflect_") + " " + summaryOf(log, "breeze"));
	}

	/** 界伏蚌：子彈打掉或用盾擋，不會飄起來；開殼時砍死。 */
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
			return count(k, EntityTypes.SHULKER) == 0;
		});
		if (lev[0]) System.out.println("[shulker-levitated] log so far:\n" + at[0]);
		String log = since(k, mark);
		k.cmd("kill @e[type=minecraft:shulker]");
		check(dead && alive(k), "應打死界伏蚌：" + log);
		check(!lev[0], "界伏蚌子彈應打掉或擋下，不應飄起來：" + log);
		System.out.println("[ok] 打界伏蚌不飄起來 " + summaryOf(log, "shulker"));
	}

	/** 衛道士拿斧頭：先用盾擋下一斧(盾會停用 5 秒)，趁牠冷卻砍死，掉血要少。 */
	private void vindicatorKeepsShield(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:vindicator ~6 ~ ~ {PersistenceRequired:1b}");
		// /summon 出來的衛道士手上是空的：補一把斧頭(林地府邸、突襲的衛道士都拿鐵斧)
		k.cmd("item replace entity @e[type=minecraft:vindicator] weapon.mainhand with minecraft:iron_axe");
		boolean[] disabled = {false};
		boolean dead = waitFor(k, 20 * 45, () -> {
			if (k.ctx.computeOnClient(mc -> mc.player.getCooldowns().isOnCooldown(mc.player.getOffhandItem()))) disabled[0] = true;
			return count(k, EntityTypes.VINDICATOR) == 0;
		});
		waitLog(k, mark, "fight_summary", 40);
		String log = since(k, mark);
		check(dead && alive(k), "應打死衛道士：" + log);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		System.out.println("[axe-result] disabled=" + disabled[0] + " hp=" + hp + " " + summaryOf(log, "vindicator"));
		check(hp >= 14, "打拿斧頭的衛道士掉血應該 ≤ 6(剩 " + hp + ")：" + log);
		System.out.println("[ok] 先擋再砍打衛道士 hp=" + hp + " " + summaryOf(log, "vindicator"));
	}

	/** 劫毀獸：盾擋下讓牠暈眩，暈眩時猛砍。困難模式打不贏，要安全撤退。 */
	private void hitStunnedRavager(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:ravager ~6 ~ ~ {PersistenceRequired:1b}");
		// 劫毀獸 100 血，自衛會判斷打不贏而脫身；這裡用 hunt 測打法。站位讓牠碰不到自己最好(2026-11-30)；
		// 真的被逼近時擋下牠有一半機率暈眩，暈眩時猛砍(hit_stunned)
		var r = k.ai.call(k.ctx, "hunt", args("target", "ravager", "wait_sec", 0));
		check(r.ok(), "hunt 應能開始：" + r.text());
		if (k.difficulty() == Difficulty.HARD) {
			// 困難模式傷害 1.5 倍，勝算不夠：hunt 應該撤退。劫毀獸地面速度約 0.2 格/tick，比自己衝刺 0.28 慢，逃得掉
			boolean withdrew = waitLog(k, mark, "ravager：disengage_outmatched", 20 * 5);
			float[] lowest = {20};
			waitFor(k, 20 * 15, () -> {
				lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
				return false;
			});
			String log = since(k, mark);
			k.ai.call(k.ctx, "stop", args());
			k.cmd("kill @e[type=minecraft:ravager]");
			check(withdrew, "困難模式打不贏劫毀獸，hunt 應該撤退：" + log);
			check(alive(k) && lowest[0] >= 14, "撤退時不應該被劫毀獸追上(最低血量 " + lowest[0] + ")：" + summaries(log));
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
		check(hp >= 14, "打劫毀獸掉血應該 ≤ 6(剩 " + hp + ")：" + summaries(log));
		System.out.println("[ok] 劫毀獸 hp=" + hp + " stunned=" + log.contains("hit_stunned") + " | " + summaries(log));
	}

	/** 綁著嘎枝之心的嘎枝打不死(原版只有破壞心臟才死)：自衛只跑開、不砍；沒綁心臟的只有 1 血，hunt 照砍(2026-11-30)。 */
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
		waitFor(k, 20 * 15, () -> {
			lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			return false;
		});
		String log = since(k, mark);
		List<String> fought = log.lines().filter(l -> l.contains("creaking：") && !l.contains("flee_creaking")).toList();
		boolean survived = count(k, EntityTypes.CREAKING) == 1;
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:creaking]");
		for (BlockPos b : new BlockPos[]{heart.above(), heart, heart.below()}) k.cmd("setblock " + TestKit.pos(b) + " minecraft:air");
		check(bound, "客戶端應看得到嘎枝綁著心臟");
		check(fled && fought.isEmpty(), "綁著心臟的嘎枝應該只跑開、不打：" + fought + " | " + summaries(log));
		check(survived && alive(k) && lowest[0] >= 14, "跑開時不應該被嘎枝追上(最低血量 " + lowest[0] + ")：" + summaries(log));
		System.out.println("[ok] 綁心臟的嘎枝：跑開，最低血量 " + lowest[0] + " | " + summaries(log));

		mark = gearUp(k, c, true);
		k.cmd("summon minecraft:creaking " + TestKit.pos(c.offset(5, 0, 0)) + " {PersistenceRequired:1b}");
		var r = k.ai.call(k.ctx, "hunt", args("target", "creaking", "wait_sec", 0));
		check(r.ok(), "hunt 應能開始：" + r.text());
		boolean dead = waitFor(k, 20 * 15, () -> count(k, EntityTypes.CREAKING) == 0);
		log = since(k, mark);
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:creaking]");
		check(dead && alive(k), "沒綁心臟的嘎枝只有 1 血，hunt 應該打死：" + summaries(log));
		System.out.println("[ok] 沒綁心臟的嘎枝：hunt 打死 | " + summaries(log));
	}

	/**
	 * 被惹毛的鐵傀儡(2026-11-30)：貼身時跑不掉(打中會擊飛)，自衛不脫身、用盾正面打，不當避開類 flee；
	 * hunt 滿血照打。
	 */
	private void ironGolemDefense(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		wearDiamond(k);
		k.cmd("summon minecraft:iron_golem " + TestKit.pos(c.offset(4, 0, 0)) + " {PersistenceRequired:1b}");
		angerGolems(k);
		float[] lowest = {20};
		boolean dead = waitFor(k, 20 * 45, () -> {
			lowest[0] = Math.min(lowest[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			return count(k, EntityTypes.IRON_GOLEM) == 0;
		});
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:iron_golem]");
		check(!log.contains("iron_golem：disengage_outmatched") && !log.contains("flee_iron_golem"), "貼身的鐵傀儡不應該脫身：" + summaries(log));
		// 鐵傀儡不是敵對生物，打到第一下才算威脅(鑽石甲一下約 5–9)，之後用盾擋
		check(dead && alive(k) && lowest[0] >= 8, "應用盾正面打死鐵傀儡(最低血量 " + lowest[0] + ")：" + summaries(log));
		System.out.println("[ok] 鐵傀儡自衛：正面打死，最低血量 " + lowest[0] + " | " + summaries(log));
	}

	private void ironGolemHunt(TestKit k, BlockPos c) throws Exception {
		int huntMark = gearUp(k, c, true);
		wearDiamond(k);
		k.cmd("summon minecraft:iron_golem " + TestKit.pos(c.offset(5, 0, 0)) + " {PersistenceRequired:1b}");
		var r = k.ai.call(k.ctx, "hunt", args("target", "iron_golem", "wait_sec", 0));
		check(r.ok(), "hunt 應能開始：" + r.text());
		float[] low = {20};
		boolean ended = waitFor(k, 20 * 60, () -> {
			low[0] = Math.min(low[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			return count(k, EntityTypes.IRON_GOLEM) == 0 || since(k, huntMark).contains("iron_golem：disengage_outmatched");
		});
		String log = since(k, huntMark);
		boolean killed = count(k, EntityTypes.IRON_GOLEM) == 0;
		k.ai.call(k.ctx, "stop", args());
		k.cmd("kill @e[type=minecraft:iron_golem]");
		check(ended && alive(k), "hunt 鐵傀儡 60 秒內應打死或在打不贏時脫身：" + summaries(log));
		// hunt 只在血沒回到回來線(停手線 + 6，ARCHITECTURE §5.1)時才會因為打不贏脫身；全鑽、鐵傀儡貼身時的回來線
		double recover = k.ctx.computeOnClient(mc -> blockagent.core.Survival.recoverHp(blockagent.core.Survival.stopHp(
			blockagent.game.SurvivalScan.difficulty(mc.player), 20, 8, java.util.List.of(blockagent.core.Survival.Foe.melee("iron_golem", 2)),
			false, java.util.List.of())));
		check(killed || low[0] < recover + 0.5, "滿血 hunt 不應該一開始就脫身(最低血量 " + low[0] + "，回來線 " + recover + ")：" + summaries(log));
		System.out.println("[ok] 鐵傀儡 hunt：" + (killed ? "打死" : "打不贏脫身") + "，最低血量 " + low[0] + " | " + summaries(log));
	}

	/** 蜘蛛會在 2–4 格內撲過來：穿甲有盾、晚上從遠處走過來的蜘蛛，第一口也應該擋下或閃掉(2026-11-30 試玩常先被咬)。 */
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
				return count(k, EntityTypes.SPIDER) == 0;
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
	 * 照站位退開、冷卻好了就砍，連分裂出來的小隻一起打死(2026-11-30 試玩：一場擋 14 下、只砍 5 刀，盾快壞了)。
	 * 鑽石甲下大岩漿怪一下約 1.6 血，剩不到 12 血表示被撞了 5 下以上，站位沒有在退開。
	 */
	private void magmaCubeWithoutShield(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:magma_cube ~5 ~ ~ {Size:3,PersistenceRequired:1b}");
		boolean dead = waitFor(k, 20 * 60, () -> count(k, EntityTypes.MAGMA_CUBE) == 0);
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
		check(hp >= 12, "打岩漿怪掉血應該 ≤ 8(剩 " + hp + ")：" + summaries(log));
		System.out.println("[ok] 岩漿怪不舉盾 hp=" + hp + " | " + summaries(log));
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

	/** 深海守衛瞄準自己時，躲到牆後切斷雷射。 */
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

	/** 固定在交戰時生成尖牙，驗證有閃開且沒有被咬。 */
	private void dodgeEvokerFangs(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		k.cmd("execute as @p at @s run summon minecraft:evoker ~8 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.onServer(s -> {
			k.me(s).getFoodData().setFoodLevel(17);
			k.me(s).getFoodData().setSaturation(0);
		});
		k.cmd("damage @p 1 minecraft:mob_attack by @e[type=minecraft:evoker,limit=1]");
		check(waitLog(k, mark, "self_defense_start", 50), "應先進入自衛");
		float hp = k.server.computeOnServer(s -> k.me(s).getHealth());
		k.onServer(s -> {
			var player = k.me(s);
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
				if (count(k, EntityTypes.EVOKER) == 0) {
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
		check(hitsOnCaster == 3 && kills >= 2 && survived == 3,
			"喚魔者交手應打到本體、至少擊殺兩場並全部存活：hits=" + hitsOnCaster + " kills=" + kills + " survived=" + survived);
	}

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
				zombie.setPos(p.getX() - (fast ? 2 : 5.5), p.getY(), p.getZ());
				zombie.setTarget(p);
				zombie.setHealth(6f);
				zombie.setPersistenceRequired();
				p.level().addFreshEntity(zombie);
			});
			boolean finished = waitFor(k, 360, () -> count(k, EntityTypes.SKELETON) == 0);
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

	private void retreatAroundCorner(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, c, true);
		BlockPos wall = c.west(2);
		k.cmd("fill " + TestKit.pos(wall.north(1)) + " " + TestKit.pos(wall.south(1).above(2)) + " minecraft:stone");
		try {
			// 大殭屍(地面 0.117 格/tick)跑得掉才會撤退；小殭屍 0.262 ≥ 0.2525 算跑不掉(ARCHITECTURE §5.2)，改由自衛原地打
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.east(3)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.ctx.waitTicks(5);
			lowHealth(k);
			boolean coverGoal = k.waitUntil(40, mc -> k.agent().reflexes.active() == Reflexes.Kind.RETREAT
				&& Bari.b().getPathingBehavior().getGoal() instanceof baritone.api.pathing.goals.GoalBlock);
			boolean escaped = k.waitUntil(140, mc -> mc.level.getEntitiesOfClass(net.minecraft.world.entity.monster.zombie.Zombie.class,
				mc.player.getBoundingBox().inflate(16), mc.player::hasLineOfSight).isEmpty());
			System.out.println("[pursuit] retreat_corner cover_goal=" + coverGoal + " escaped=" + escaped + " " + summaries(since(k, mark)));
			check(coverGoal && escaped && alive(k), "近戰追兵附近應選能拉遠距離並切斷視線的轉角");
		} finally {
			k.cmd("fill " + TestKit.pos(wall.north(1)) + " " + TestKit.pos(wall.south(1).above(2)) + " minecraft:air");
		}
	}

	/** 混戰：烈焰使者、骷髏、殭屍一起來，要活下來而且都打死；火球會在地上點火(跟實際遊戲一樣開 mob_griefing)。 */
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
			return count(k, EntityTypes.BLAZE) + count(k, EntityTypes.SKELETON) + count(k, EntityTypes.ZOMBIE) == 0;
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

	/** 地上已經有火(地獄岩上的火不會熄)：打怪時不能踩進火裡(2026-11-29 試玩：地上小火都不躲)。 */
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
			return count(k, EntityTypes.ZOMBIE) == 0;
		});
		String log = since(k, mark);
		k.cmd("kill @e[type=minecraft:zombie]");
		k.cmd("execute as @p at @s run fill ~-12 ~0 ~-12 ~12 ~2 ~12 minecraft:air replace minecraft:fire");
		for (String f : fires) System.out.println("[ground-fire] " + f);
		check(dead && alive(k), "應打死殭屍：" + log);
		check(fires.isEmpty(), "打怪時不應踩進地上的火：" + fires);
		System.out.println("[ok] 打怪時不踩地上的火 " + summaryOf(log, "zombie"));
	}

	/** 舉盾對著骷髏時，身上著火的殭屍從背後貼上來：先轉身對付牠，整場不著火(2026-11-29 混戰)。 */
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
			if (first[0] != null && first[0].endsWith("]")) return true;
			return count(k, EntityTypes.ZOMBIE) == 0 && count(k, EntityTypes.SKELETON) == 0;
		});
		String log = since(k, mark);
		if (first[0] != null) System.out.println("[flank-fire] " + first[0] + " | " + tail(log, 6));
		k.cmd("kill @e[type=!minecraft:player]");
		check(r[0] && alive(k), "應打死骷髏和殭屍：" + log);
		check(!r[1], "背後著火的殭屍不應打到自己讓自己著火：" + summaries(log));
		System.out.println("[ok] 先對付背後貼上來的殭屍、不著火 flank=" + log.contains("flank") + " | " + summaries(log));
	}

	private void shootCreeperBeforeItSwells(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:creeper ~10 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.ai.call(k.ctx, "hunt", args("target", "creeper", "wait_sec", 25));
		String log = since(k, mark);
		String summary = summaryOf(log, "creeper");
		check(count(k, EntityTypes.CREEPER) == 0 && summary.contains("result=killed"), "應射倒苦力怕：" + log);
		check(summary.contains("bow_creeper") && summary.contains("swings=0") && summary.matches(".*shots=[1-9][0-9]*.*"),
			"苦力怕在遠處時應用弓擊倒：" + summary);
		int fired = TestKit.sumFightMetric(log, "shots=");
		check(fired > 0 && TestKit.sumFightMetric(log, "arrow_hits=") == fired, "每支命中苦力怕的箭都應有伺服器傷害證據：" + log);
		var hitIds = Pattern.compile("hunt_shot_result[^\n]*result=hit shot=([0-9]+)").matcher(log).results()
			.map(m -> m.group(1)).toList();
		check(hitIds.size() == fired && hitIds.stream().distinct().count() == fired, "每支箭應只計一次命中：" + log);
		System.out.println("[ok] R19 遠射苦力怕 " + summary);
	}

	private void finishDrawAcrossDistanceThreshold(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		int mark = mark(k);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(10, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0));
		check(k.waitUntil(100, mc -> mc.player.getUseItem().is(Items.BOW) && mc.player.getTicksUsingItem() >= 8),
			"應在殭屍進入門檻前先蓄力：" + since(k, mark));
		k.cmd("tp @e[type=minecraft:zombie] " + TestKit.pos(c.offset(5, 0, 0)));
		check(waitLog(k, mark, "hunt_shoot", 30), "移進六格門檻後仍應放完這箭：" + since(k, mark));
		check(waitFor(k, 20, () -> k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.ARROW)) == 15),
			"蓄力越過門檻後應真正耗用一支箭");
		check(!since(k, mark).contains("hunt_attack"), "射擊前不應換成近戰：" + since(k, mark));
		System.out.println("[ok] R16 目標跨進六格仍射完當前這箭");
	}

	/**
	 * 邊拉弓邊走(S9.1b kite_draw、kite_reposition)：會走的 80 血殭屍從 7 格外走來，hunt 拿弓時拉弓期間往後退、
	 * 兩箭之間衝刺拉開距離，而且射得中。後方 3 格是 4 格深的溝(lava=false)或一排岩漿(lava=true)：都不能踩進去，
	 * 也不能著火。
	 */
	private void kiteZombieWithBow(TestKit k, BlockPos c, boolean lava) throws Exception {
		reset(k, c);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 32);
		BlockPos from = c.offset(-3, -1, -6), to = c.offset(-3, lava ? -1 : -4, 6);
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + (lava ? " minecraft:lava" : " minecraft:air"));
		try {
			int mark = mark(k);
			// 80 血、7 格外：幾箭打不死，會追到 6 格內，才輪得到邊退邊射
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(7, 0, 0))
				+ " {PersistenceRequired:1b,Health:80f,attributes:[{id:\"minecraft:max_health\",base:80d}]}");
			k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0));
			boolean[] hurt = {false};
			boolean dead = waitFor(k, 20 * 60, () -> {
				hurt[0] |= k.server.computeOnServer(s -> k.me(s).getY() < c.getY() - 0.5 || k.me(s).isInLava() || k.me(s).isOnFire());
				return count(k, EntityTypes.ZOMBIE) == 0;
			});
			String state = k.ctx.computeOnClient(mc -> "me=" + mc.player.position() + " task="
				+ (k.agent().tasks.current() == null ? "none" : k.agent().tasks.current().progress()));
			String log = since(k, mark);
			check(log.contains("kite_"), "被殭屍追時應邊拉弓邊退或兩箭之間換位：" + state + "\n" + log);
			check(!hurt[0], (lava ? "後退不應踩進岩漿或著火" : "後退不應掉進溝裡") + "：" + state + "\n" + log);
			check(log.contains("hunt_shot_result") && log.contains("shooter_speed="), "應射出箭並記錄 shooter_speed：" + log);
			check(dead, "應該用弓打死殭屍：" + log);
			check(alive(k), "打殭屍時不應該死掉");
			System.out.println("[ok] S9.1b 拿弓被殭屍追時邊拉邊退、換位後再射，後方" + (lava ? "岩漿" : "深溝") + "沒踩進去");
		} finally {
			k.cmd("fill " + TestKit.pos(c.offset(-3, -4, -6)) + " " + TestKit.pos(c.offset(-3, -2, 6)) + " minecraft:stone");
			k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(c.offset(-3, -1, 6)) + " minecraft:stone");
		}
	}

	/**
	 * 近戰走位(S9.1b)：拿石劍打 80 血殭屍，身後有岩漿：spots=false 是後方 2 格一排岩漿；spots=true 是身後斜角上零星的 3 格單格岩漿
	 * (前後左右四格看不到斜角的岩漿)。退開、側移都不能踩進岩漿或著火。
	 */
	private void meleeNextToLava(TestKit k, BlockPos c, boolean spots) throws Exception {
		reset(k, c);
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
				return count(k, EntityTypes.ZOMBIE) == 0;
			});
			String log = since(k, mark);
			check(!hurt[0], "近戰走位不應踩進岩漿或著火：" + log);
			check(dead && alive(k), "應該打死殭屍而且沒死：" + log);
			System.out.println("[ok] S9.1b 近戰走位避開" + (spots ? "斜角的零星岩漿 " : "身後的岩漿 ") + summaries(log));
		} finally {
			for (BlockPos b : lava) k.setBlock(b, Blocks.STONE.defaultBlockState());
		}
	}

	private void logDrawCancelWhenTargetCloses(TestKit k, BlockPos c) throws Exception {
		int mark = startDrawingAtZombie(k, c, false);
		k.cmd("tp @e[type=minecraft:zombie] " + TestKit.pos(c.offset(2, 0, 0)));
		check(waitLog(k, mark, "reason=target_too_close", 40), "目標貼近應留下收弓原因：" + since(k, mark));
		check(!since(k, mark).contains("hunt_shoot"), "貼近而收弓時不應計一次射擊：" + since(k, mark));
		k.ai.call(k.ctx, "stop");
		System.out.println("[ok] 目標貼近時記錄 target_too_close");
	}

	private void logDrawCancelWhenTrajectoryCloses(TestKit k, BlockPos c) throws Exception {
		int mark = startDrawingAtZombie(k, c, false);
		BlockPos roof = c.offset(1, 1, 0);
		try {
			k.cmd("setblock " + TestKit.pos(roof) + " minecraft:stone_slab[type=bottom]");
			check(waitLog(k, mark, "reason=trajectory_blocked", 40), "彈道受阻應留下收弓原因：" + since(k, mark));
			k.ai.call(k.ctx, "stop");
			System.out.println("[ok] 拉弓途中彈道受阻時記錄 trajectory_blocked");
		} finally {
			k.setBlock(roof, Blocks.AIR.defaultBlockState());
		}
	}

	private void logDrawCancelForShield(TestKit k, BlockPos c) throws Exception {
		int mark = startDrawingAtZombie(k, c, true);
		k.cmd("execute at @p run summon minecraft:arrow ~5 ~1 ~ {Motion:[-1.5d,0.0d,0.0d]}");
		check(waitLog(k, mark, "reason=shield", 40), "來箭時應記錄為舉盾而收弓：" + since(k, mark));
		k.ai.call(k.ctx, "stop");
		System.out.println("[ok] 擋來箭時記錄 shield");
	}

	private void cancelDrawAfterClientStateClears(TestKit k, BlockPos c) throws Exception {
		int mark = startDrawingAtZombie(k, c, false);
		check(k.server.computeOnServer(s -> k.me(s).getUseItem().is(Items.BOW)), "伺服器應已收到拉弓");
		k.ctx.runOnClient(mc -> {
			// 模擬客戶端先被上一筆使用狀態清掉，伺服器仍在拉弓。
			mc.player.stopUsingItem();
			k.agent().tasks.cancel("test stopped hunt");
		});
		k.ctx.waitTicks(10);
		check(k.server.computeOnServer(s -> !k.me(s).isUsingItem() && k.me(s).getInventory().countItem(Items.ARROW) == 16),
			"收弓應清掉伺服器的拉弓，且維持箭數：" + since(k, mark));
		check(since(k, mark).contains("hunt_draw_cancel"), "客戶端狀態消失後仍應記錄收弓");
		System.out.println("[ok] 客戶端使用狀態消失時仍能取消伺服器拉弓");
	}

	private void logDrawCancelForRetarget(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		giveIronArmor(k);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		int mark = mark(k);
		k.onServer(server -> {
			spawnStationaryArcher(k.me(server), c.offset(12, 0, 0));
		});
		check(k.waitUntil(100, mc -> mc.player.getUseItem().is(Items.BOW) && mc.player.getTicksUsingItem() >= 5),
			"應先對遠處的骷髏拉弓：" + since(k, mark));
		k.onServer(server -> {
			spawnStationaryArcher(k.me(server), c.offset(0, 0, 2));
		});
		check(waitLog(k, mark, "reason=target_changed", 30), "更危險的射手貼近時應留下換目標收弓紀錄：" + since(k, mark));
		System.out.println("[ok] 更換敵人時記錄 target_changed");
	}

	private static void spawnStationaryArcher(ServerPlayer player, BlockPos pos) {
		var level = player.level();
		Skeleton archer = EntityTypes.SKELETON.create(level, EntitySpawnReason.COMMAND);
		check(archer != null, "應能生成骷髏射手");
		archer.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
		archer.setNoAi(true);
		archer.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
		archer.setAggressive(true);
		level.addFreshEntity(archer);
	}

	private int startDrawingAtZombie(TestKit k, BlockPos c, boolean shield) throws Exception {
		reset(k, c);
		if (shield) k.give("minecraft:shield", 1);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		int mark = mark(k);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(10, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		check(k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0)).ok(), "應開始狩獵");
		check(k.waitUntil(100, mc -> mc.player.getUseItem().is(Items.BOW) && mc.player.getTicksUsingItem() >= 5),
			"應先拉弓：" + since(k, mark));
		return mark;
	}

	private void logArrowAfterLaunch(TestKit k, BlockPos c, boolean discard) throws Exception {
		reset(k, c);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 1);
		int mark = mark(k);
		BlockPos wall = c.offset(23, 0, 0);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(29, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		check(k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0)).ok(), "應開始狩獵");
		try {
			boolean placed = false;
			for (int i = 0; i < 100 && !placed; i++) {
				placed = k.server.computeOnServer(server -> {
					var level = server.overworld();
					var arrows = level.getEntities(EntityTypes.ARROW, a -> a.getOwner() == k.me(server) && a.getX() < wall.getX());
					if (arrows.isEmpty()) return false;
					if (discard) {
						arrows.forEach(Entity::discard);
					} else {
						level.setBlockAndUpdate(wall, Blocks.STONE.defaultBlockState());
						level.setBlockAndUpdate(wall.above(), Blocks.STONE.defaultBlockState());
					}
					return true;
				});
				if (!placed) k.ctx.waitTick();
			}
			check(placed, "應在箭命中前介入測試：" + since(k, mark));
			String result = discard ? "unconfirmed" : "embedded";
			check(waitLog(k, mark, "result=" + result, 80), "應關聯相符的射擊結果：" + since(k, mark));
			check(!since(k, mark).contains("result=hit"), "沒有伺服器傷害證據時不能計作命中：" + since(k, mark));
			k.ai.call(k.ctx, "stop");
			System.out.println("[ok] 箭飛出後的結果 " + result);
		} finally {
			k.setBlock(wall, Blocks.AIR.defaultBlockState());
			k.setBlock(wall.above(), Blocks.AIR.defaultBlockState());
		}
	}

	private void turnToMeleeWhenShotIsBlocked(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		k.give("minecraft:stone_sword", 1);
		int mark = mark(k);
		BlockPos roof = c.offset(1, 1, 0);
		k.cmd("setblock " + TestKit.pos(roof) + " minecraft:stone_slab[type=bottom]");
		try {
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(10, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 25));
			String log = since(k, mark);
			int firstTactic = log.indexOf("hunt_tactic");
			check(count(k, EntityTypes.ZOMBIE) == 0 && firstTactic >= 0
				&& log.substring(firstTactic, log.indexOf('\n', firstTactic)).contains("：melee"),
				"低簷卡住彈道時應先改近戰；繞出低簷後有射線可再用弓：" + log);
			System.out.println("[ok] R19 低簷擋住射線時改用近戰移動 " + summaryOf(log, "zombie"));
		} finally {
			k.setBlock(roof, Blocks.AIR.defaultBlockState());
		}
	}

	private void doNotShootEnderman(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		k.give("minecraft:iron_sword", 1);
		int mark = mark(k);
		k.cmd("summon minecraft:enderman " + TestKit.pos(c.offset(9, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ai.call(k.ctx, "hunt", args("target", "enderman", "wait_sec", 25));
		String log = since(k, mark);
		check(log.contains("hunt_attack") && !log.contains("bow_first") && !log.contains("hunt_shoot"),
			"對終界使者應直接用近戰：" + log);
		System.out.println("[ok] R18 終界使者使用近戰 " + summaryOf(log, "enderman"));
	}

	private void useLoadedCrossbow(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
		k.ctx.waitTicks(4);
		k.give("minecraft:crossbow[minecraft:charged_projectiles=[{id:\"minecraft:arrow\",count:1}]]", 1);
		int mark = mark(k);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(10, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0));
		check(waitLog(k, mark, "hunt_shoot", 100), "只有一把已裝箭的弩時也應能先射擊：" + since(k, mark));
		check(waitFor(k, 20, () -> k.server.computeOnServer(s ->
			k.me(s).getMainHandItem().is(Items.CROSSBOW)
				&& k.me(s).getMainHandItem().get(DataComponents.CHARGED_PROJECTILES).isEmpty())),
			"伺服器收到射擊後弩應變成空弩");
		check(waitLog(k, mark, "result=hit", 40) && since(k, mark).contains("weapon=crossbow"),
			"弩的命中也應連到實際射出的箭：" + since(k, mark));
		check(since(k, mark).split("weapon=crossbow", -1).length == 2, "單支箭的弩只能記一次發射：" + since(k, mark));
		System.out.println("[ok] R18 可射擊已裝單支箭的弩");
	}

	/**
	 * T18(f)：沒弓用劍 hunt 浮在空中的烈焰使者——走到牠底下等牠靠近再砍(不往空中座標走)，
	 * 被火球點燃時附近沒水也不觸發著火反射中斷打獵(S9.1、S9.1b)。
	 */
	private void huntBlazeWithoutBow(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		k.give("minecraft:diamond_sword", 1);
		k.give("minecraft:iron_chestplate", 1);
		k.give("minecraft:iron_helmet", 1);
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~6 ~3 ~ {PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var r = k.ai.call(k.ctx, "hunt", args("target", "blaze", "wait_sec", 60));
		boolean dead = waitFor(k, 20 * 30, () -> count(k, EntityTypes.BLAZE) == 0);
		String log = since(k, mark);
		check(dead && alive(k), "沒弓也應打死烈焰使者並活著：" + r.text() + "\n" + log);
		// 烈焰使者一冒火就算衝著自己來，自衛可能比 hunt 先接手(2026-11-29)：兩者近戰命中都算
		check((log.contains("hunt_attack") || log.contains("self_defense_attack")) && !log.contains("on_fire"), "應近戰命中，且著火不觸發反射：" + log);
		k.difficulty("easy");
		System.out.println("[ok] T18(f) 沒弓近戰打死烈焰使者");
	}

	private void respondToPiglinCrossbow(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		k.cmd("item replace entity @p armor.head with minecraft:golden_helmet");
		k.cmd("item replace entity @p weapon.offhand with minecraft:shield");
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:piglin ~9 ~ ~ {IsImmuneToZombification:1b,PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:piglin] weapon.mainhand with minecraft:crossbow");
		k.ctx.waitTicks(40);
		check(count(k, EntityTypes.PIGLIN) == 1 && !since(k, mark).contains("self_defense_start"),
			"穿金甲遇中立豬布林弩手應不先動手：" + since(k, mark));
		k.cmd("item replace entity @p armor.head with minecraft:iron_helmet");
		check(waitLog(k, mark, "self_defense_start", 20 * 12), "無金甲應能識別豬布林弩手：" + since(k, mark));
		check(waitLog(k, mark, "shield_vs_bow", 20 * 8), "應對豬布林的弩舉盾：" + since(k, mark));
		String log = since(k, mark);
		var start = Pattern.compile("self_defense_start[^\n]*piglin[^\n]*dist=([0-9]+\\.[0-9]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > 6, "應在舊有六格範圍外觸發自衛：" + log);
		k.difficulty("easy");
		System.out.println("[ok] R33 金甲中立、無金甲時在六格外對弩手舉盾");
	}

	private void avoidDeepWaterPursuit(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
			System.out.println("[ok] R20 無弓時不下深水追擊，有弓時從岸上射擊");
		} finally {
			k.cmd("fill " + TestKit.pos(start) + " " + TestKit.pos(end) + " minecraft:stone");
		}
	}

	private void avoidCreeperWhileDisengaging(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("normal");
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:skeleton ~12 ~ ~ {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		check(waitLog(k, mark, "back_off", 20 * 8), "空手遇射手應先脫身：" + since(k, mark));
		k.cmd("execute as @p at @s run summon minecraft:creeper ~1 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.onServer(server -> server.overworld().getEntities(EntityTypes.CREEPER, mob -> mob.isAlive()).forEach(mob -> mob.ignite()));
		check(waitLog(k, mark, "creeper_run", 30), "正在脫身也要優先躲即將引爆的苦力怕：" + since(k, mark));
		check(waitFor(k, 80, () -> count(k, EntityTypes.CREEPER) == 0) && alive(k), "應躲過苦力怕爆炸：" + since(k, mark));
		k.difficulty("easy");
		System.out.println("[ok] 脫身時仍優先避開引爆中的苦力怕");
	}

	private void canHuntInShallowWater(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("minecraft:stone_sword", 1);
		BlockPos start = c.offset(4, -1, -2);
		BlockPos end = c.offset(11, -1, 2);
		k.cmd("fill " + TestKit.pos(start) + " " + TestKit.pos(end) + " minecraft:water");
		try {
			k.cmd("summon minecraft:spider " + TestKit.pos(c.offset(8, -1, 0)) + " {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
			int mark = mark(k);
			var result = k.ai.call(k.ctx, "hunt", args("target", "spider", "wait_sec", 20));
			check(count(k, EntityTypes.SPIDER) == 0, "應能對一格深水上的蜘蛛完成近戰：" + result.text() + since(k, mark));
			System.out.println("[ok] R20 一格淺水仍可近戰");
		} finally {
			k.cmd("fill " + TestKit.pos(start) + " " + TestKit.pos(end) + " minecraft:stone");
		}
	}

	private void continueDefenseAfterKill(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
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
		check(waitFor(k, 20 * 20, () -> count(k, EntityTypes.ZOMBIE) == 0 && count(k, EntityTypes.SKELETON) == 0),
			"應處理已在交戰範圍內的骷髏：" + since(k, mark));
		check(waitLog(k, mark, "fight_summary", 40), "混戰應留下交戰統計：" + since(k, mark));
		String log = since(k, mark);
		check(TestKit.sumFightMetric(log, "kills=") == 2 && summaries(log).contains("targets=zombie,skeleton")
			&& log.contains("self_defense_retarget") && log.split("\"action\":\"self_defense_start\"", -1).length == 2,
			"擊殺後應在同一次自衛內換目標：" + log);
		System.out.println("[ok] R32 混戰換目標維持同一次自衛 " + summaries(log));
	}

	@FunctionalInterface
	private interface SafetyCase {
		void run(TestKit k, BlockPos c) throws Exception;
	}

	private void safetyRegressions(TestKit k, BlockPos c) throws Exception {
		AssertionError failures = new AssertionError("戰鬥與避火回歸測試失敗");
		List<SafetyCase> cases = List.of(this::retreatFromFarGhast, this::deflectBesideVillager,
			this::huntKeepsRequestedTarget, this::dodgeWhileExposedOnBothSides,
			(kit, center) -> walkPastNewBurnEdge(kit, center, false),
			(kit, center) -> walkPastNewBurnEdge(kit, center, true));
		for (SafetyCase test : cases) {
			try {
				test.run(k, c);
			} catch (AssertionError failure) {
				System.out.println("[regression-failed] " + failure.getMessage());
				failures.addSuppressed(failure);
			}
		}
		if (failures.getSuppressed().length > 0) throw failures;
	}

	private void retreatFromFarGhast(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.difficulty("hard");
		BlockPos wall = c.offset(-4, 0, 0);
		k.cmd("fill " + TestKit.pos(wall.north(2)) + " " + TestKit.pos(wall.south(2).above(2)) + " minecraft:stone");
		try {
			k.give("minecraft:bread", 4);
			int mark = mark(k);
			k.cmd("summon minecraft:ghast " + TestKit.pos(c.east(30).above(2)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.onServer(s -> {
				var p = k.me(s);
				p.setHealth(6);
				p.getFoodData().setFoodLevel(12);
				p.getFoodData().setSaturation(0);
			});
			k.cmd("damage @p 1 minecraft:mob_attack by @e[type=minecraft:ghast,limit=1]");
			check(waitLog(k, mark, "retreat_start", 40), "遠距撤退未觸發");
			Vec3 start = k.ctx.computeOnClient(mc -> mc.player.position());
			boolean recovered = waitLog(k, mark, "retreat_recover", 180);
			double moved = k.ctx.computeOnClient(mc -> mc.player.position().distanceTo(start));
			boolean exposed = k.ctx.computeOnClient(mc -> mc.level.getEntitiesOfClass(net.minecraft.world.entity.monster.Ghast.class,
				mc.player.getBoundingBox().inflate(64), mc.player::hasLineOfSight).size() != 0);
			String result = "遠距撤退移動 " + fmtD(moved) + " 格，進入回血=" + recovered + "，仍在射線上=" + exposed;
			System.out.println("[comparison] " + result);
			check(moved >= 3 && recovered && !exposed, result);
		} finally {
			k.cmd("fill " + TestKit.pos(wall.north(2)) + " " + TestKit.pos(wall.south(2).above(2)) + " minecraft:air");
			k.difficulty("easy");
		}
	}

	private void deflectBesideVillager(TestKit k, BlockPos c) {
		reset(k, c);
		k.cmd("item replace entity @p weapon.mainhand with minecraft:iron_sword");
		k.give("minecraft:iron_axe", 1);
		k.ctx.waitTicks(25);
		k.onServer(s -> {
			var p = k.me(s);
			var villager = EntityTypes.VILLAGER.create(s.overworld(), EntitySpawnReason.COMMAND);
			villager.setNoAi(true);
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
		boolean destroyed = waitFor(k, 30, () -> count(k, EntityTypes.SHULKER_BULLET) == 0);
		float hp = k.server.computeOnServer(s -> s.overworld().getEntities(EntityTypes.VILLAGER, Entity::isAlive)
			.stream().findFirst().orElseThrow().getHealth());
		String result = "擊落界伏蚌子彈=" + destroyed + "，出手=" + hit + "，村民血量=" + hp;
		System.out.println("[comparison] " + result);
		check("shulker_bullet".equals(hit) && destroyed && hp == 20, result);
	}

	private void huntKeepsRequestedTarget(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, false));
		try {
			k.give("minecraft:diamond_sword", 1);
			k.cmd("summon minecraft:cow " + TestKit.pos(c.east(2)) + " {NoAI:1b,Health:2.0f}");
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.west(1)) + " {NoAI:1b,Health:2.0f,PersistenceRequired:1b}");
			k.ctx.waitTicks(10);
			check(k.ai.call(k.ctx, "hunt", args("target", "cow", "wait_sec", 0)).ok(), "hunt 未啟動");
			boolean finished = k.waitUntil(160, mc -> !k.agent().tasks.hasActiveTask());
			int cows = count(k, EntityTypes.COW);
			int zombies = count(k, EntityTypes.ZOMBIE);
			String result = "hunt 結束=" + finished + "，指定牛剩餘=" + cows + "，旁邊殭屍剩餘=" + zombies;
			System.out.println("[comparison] " + result);
			check(finished && cows == 0 && zombies == 1, result);
		} finally {
			k.ai.call(k.ctx, "stop");
			k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, true));
		}
	}

	private void dodgeWhileExposedOnBothSides(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.onServer(s -> {
			k.me(s).getFoodData().setFoodLevel(17);
			k.me(s).getFoodData().setSaturation(0);
		});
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
				check(stepped && dodged && sidestep > 0.6 && hp == startHp, result);
			} finally {
				k.ctx.runOnClient(combat::release);
			}
		} finally {
			k.ctx.computeOnClient(mc -> k.agent().reflexes.set(Reflexes.Kind.SELF_DEFENSE, true));
		}
	}

	private void walkPastNewBurnEdge(TestKit k, BlockPos c, boolean outsideScan) throws Exception {
		reset(k, c);
		BlockPos edge = c.east(outsideScan ? 26 : 16);
		BlockPos source = edge.south();
		BlockPos to = c.east(29);
		int mark = mark(k);
		k.cmd("tick freeze");
		try {
			if (outsideScan) {
				k.setBlock(source, Blocks.LAVA.defaultBlockState());
				k.ctx.waitTicks(12);
			}
			check(k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "range", 0, "wait_sec", 0)).ok(),
				"避火 goto 未啟動");
			check(k.waitUntil(50, mc -> {
				var path = Bari.b().getPathingBehavior().getCurrent();
				return path != null && path.getPath().positions().contains(edge);
			}), "原始路線未經過待測落腳點");
			if (!outsideScan) {
				k.setBlock(source.below(), Blocks.NETHERRACK.defaultBlockState());
				k.setBlock(source, Blocks.FIRE.defaultBlockState());
			}
			boolean[] touched = {false};
			boolean[] burned = {false};
			boolean arrived = k.waitUntil(220, mc -> {
				BlockPos at = mc.player.blockPosition();
				touched[0] |= at.equals(edge);
				burned[0] |= mc.player.isOnFire();
				return at.equals(to);
			});
			long replans = since(k, mark).lines().filter(line -> line.contains("burn edge")).count();
			String result = (outsideScan ? "遠距岩漿" : "途中起火") + " 到達=" + arrived + "，經過危險落腳點=" + touched[0]
				+ "，著火=" + burned[0] + "，重算次數=" + replans;
			System.out.println("[comparison] " + result);
			check(arrived && !touched[0] && !burned[0] && replans <= 1, result);
		} finally {
			k.ai.call(k.ctx, "stop");
			k.setBlock(source, Blocks.AIR.defaultBlockState());
			k.setBlock(source.below(), Blocks.STONE.defaultBlockState());
			k.cmd("tick unfreeze");
		}
	}

	private static void giveIronArmor(TestKit k) {
		giveArmor(k, "iron");
	}

	private static void giveArmor(TestKit k, String material) {
		for (String part : List.of("helmet", "chestplate", "leggings", "boots")) {
			k.give("minecraft:" + material + "_" + part, 1);
		}
	}

	// ---- 工具 ----

	/** 血量 5、飢餓度 12、沒有飽和：撤退要吃兩個麵包才回得到 > 10。 */
	private static void lowHealth(TestKit k) {
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(5);
			p.getFoodData().setFoodLevel(12);
			p.getFoodData().setSaturation(0);
		});
		k.ctx.waitTicks(2);
	}

	/** 上次 reset 時 ActionLog 的行數，{@link #alive} 從這裡找有沒有死過。 */
	private static int resetMark;

	/** 清掉怪物、等反射結束、補滿血和飢餓、清空背包、回到場地中央。 */
	/**
	 * 點燃的 TNT(ARCHITECTURE §4.2：爆炸範圍 = 威力 4 × 2 = 8 格)：goto 走到一半，旁邊 2 格用紅石方塊點燃 TNT(原版 TntBlock.onPlace，引信 80 tick)。
	 * blast_avoid 反射跑到範圍外，爆炸時離 TNT 超過 8 格、完全沒受傷，之後接著做 goto 走到。普通難度、沒有護甲(站在旁邊炸到會死)。
	 * 簡化：場地是平的石頭(沙漠神殿的陷阱是踩壓力板，TNT 在腳下)。
	 */
	private void runFromLitTnt(TestKit k, BlockPos c) throws Exception {
		reset(k, c.offset(-12, 0, 0));
		k.difficulty("normal");
		int mark = mark(k);
		BlockPos to = c.offset(12, 0, 0);
		var go = k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
		check(go.ok(), "goto 應能開始：" + go.text());
		k.ctx.waitTicks(20);
		BlockPos me = k.server.computeOnServer(s -> k.me(s).blockPosition());
		BlockPos tnt = me.offset(0, 0, 2);
		k.setBlock(tnt.offset(0, 0, 1), Blocks.REDSTONE_BLOCK.defaultBlockState());
		k.setBlock(tnt, Blocks.TNT.defaultBlockState());
		double[] lastD = {Double.NaN};
		boolean exploded = false;
		for (int i = 0; i < 20 * 8 && !exploded; i++) {
			k.ctx.waitTick();
			var d = k.server.computeOnServer(s -> {
				var list = s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.PrimedTnt.class, new net.minecraft.world.phys.AABB(tnt).inflate(4));
				return list.isEmpty() ? null : list.getFirst().position().distanceTo(k.me(s).position());
			});
			if (d != null) lastD[0] = d;
			else exploded = i > 5;
		}
		boolean arrived = k.waitUntil(20 * 20, mc -> mc.player.blockPosition().distManhattan(to) <= 1 && !k.agent().tasks.hasActiveTask());
		k.ctx.waitTicks(20 * 5);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");
		k.flatArena(c, 30);
		System.out.println("[lit_tnt] 爆炸前離 TNT " + String.format("%.2f", lastD[0]) + " 格，血量 " + hp + "：" + log.lines()
			.filter(l -> l.contains("_start") || l.contains("_end") || l.contains("task_")).toList());
		check(log.contains("blast_avoid_start"), "點燃的 TNT 在 8 格內應觸發躲爆炸：" + log);
		check(exploded && lastD[0] > 8, "爆炸時應在 8 格外(實際 " + lastD[0] + ")：" + log);
		check(hp >= 20, "不該被炸到(血量 " + hp + ")：" + log);
		check(arrived, "躲完應接著做 goto 走到：" + log);
		System.out.println("[ok] 點燃的 TNT：跑到 " + String.format("%.2f", lastD[0]) + " 格外、沒受傷，接著走到目的地");
	}

	/**
	 * 尋路避開 Baritone 沒擋的碰到才傷人方塊(Hazards.PATH_UNGUARDED)：直線上橫著一排 5 格，凋零玫瑰和點著的營火交錯，
	 * 兩端繞過去只多走幾格。goto 走過去，腳不踩進那排、沒被凋零、沒被燒、走到。照常生怪(晚上)。
	 */
	private void pathAroundContactBlocks(TestKit k, BlockPos c) throws Exception {
		reset(k, c.offset(-8, 0, 0));
		k.difficulty("normal");
		List<BlockPos> row = new java.util.ArrayList<>();
		for (int dz = -2; dz <= 2; dz++) {
			BlockPos b = c.offset(0, 0, dz);
			row.add(b);
			if (dz % 2 == 0) {
				k.setBlock(b.below(), Blocks.DIRT.defaultBlockState());
				k.setBlock(b, Blocks.WITHER_ROSE.defaultBlockState());
			} else {
				k.setBlock(b, Blocks.CAMPFIRE.defaultBlockState());
			}
		}
		k.ctx.waitTicks(5);
		check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(c).is(Blocks.WITHER_ROSE)), "凋零玫瑰應放得上去");
		int mark = mark(k);
		BlockPos to = c.offset(8, 0, 0);
		var go = k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
		check(go.ok(), "goto 應能開始：" + go.text());
		boolean[] stepped = {false}, hurt = {false};
		StringBuilder why = new StringBuilder();
		boolean arrived = k.waitUntil(20 * 20, mc -> {
			BlockPos f = mc.player.blockPosition();
			stepped[0] |= row.contains(f);
			boolean w = mc.player.hasEffect(net.minecraft.world.effect.MobEffects.WITHER), fire = mc.player.isOnFire(), low = mc.player.getHealth() < 20;
			if ((w || fire || low) && !hurt[0]) why.append("wither=").append(w).append(" fire=").append(fire).append(" hp=").append(mc.player.getHealth())
				.append(" at=").append(String.format("%.2f,%.2f", mc.player.getX(), mc.player.getZ())).append(' ');
			hurt[0] |= w || fire || low;
			return f.distManhattan(to) <= 1 && !k.agent().tasks.hasActiveTask();
		});
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");
		for (BlockPos b : row) {
			k.setBlock(b, Blocks.AIR.defaultBlockState());
			k.setBlock(b.below(), Blocks.STONE.defaultBlockState());
		}
		check(arrived, "應走到目的地：" + log);
		System.out.println("[contact_path] " + why);
		check(!stepped[0], "不該踩進凋零玫瑰或營火那排：" + log);
		check(!hurt[0], "不該被凋零或燒到(" + why + ")：" + log);
		System.out.println("[ok] 尋路繞開凋零玫瑰和點著的營火");
	}

	private static void reset(TestKit k, BlockPos c) {
		k.cmd("kill @e[type=!minecraft:player]");
		k.ai.call(k.ctx, "stop");
		k.waitUntil(20 * 10, mc -> k.agent().reflexes.active() != Reflexes.Kind.RETREAT
			&& k.agent().reflexes.active() != Reflexes.Kind.SELF_DEFENSE);
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(p.getMaxHealth());
			p.getFoodData().setFoodLevel(20);
			p.getFoodData().setSaturation(5);
		});
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		try {
			resetMark = mark(k);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	/** 在測試執行緒上每 10 tick 檢查一次(條件可以查伺服器)。 */
	private static boolean waitFor(TestKit k, int maxTicks, java.util.function.BooleanSupplier cond) {
		for (int i = 0; i < maxTicks; i += 10) {
			if (cond.getAsBoolean()) return true;
			k.ctx.waitTicks(10);
		}
		return cond.getAsBoolean();
	}

	private static String summaries(String log) {
		return String.join(" ; ", TestKit.fightSummaries(log));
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

	/** 打這種怪的 fight_summary(沒有回傳空字串)。 */
	private static String summaryOf(String log, String target) {
		for (String part : summaries(log).split(" ; ")) if (part.contains("targets=" + target) || part.contains("," + target)) return part;
		return "";
	}

	/** 從上次 reset 到現在都沒死過：只看當下血量會漏掉「死了又自動重生」(重生後是滿血)。 */
	private static boolean alive(TestKit k) {
		return k.ctx.computeOnClient(mc -> mc.player.isAlive() && mc.player.getHealth() > 0) && !since(k, resetMark).contains("死在 ");
	}

	private static String fmtD(double d) {
		return String.format(java.util.Locale.ROOT, "%.2f", d);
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

	private static int count(TestKit k, EntityType<?> type) {
		return k.server.computeOnServer(s -> s.overworld().getEntities(type, e -> e.isAlive()).size());
	}

	private static int mark(TestKit k) throws Exception {
		return Files.readAllLines(k.agent().log.file()).size();
	}

	private static String since(TestKit k, int mark) {
		try {
			List<String> lines = Files.readAllLines(k.agent().log.file());
			// ActionLog 是 Gson 寫的 JSON：= < > & ' 會被跳脫
			return String.join("\n", lines.subList(Math.min(mark, lines.size()), lines.size()))
				.replace("\\u003d", "=").replace("\\u003c", "<").replace("\\u003e", ">").replace("\\u0026", "&").replace("\\u0027", "'");
		} catch (Exception e) {
			return "(log unreadable: " + e + ")";
		}
	}

	private static boolean waitLog(TestKit k, int mark, String needle, int maxTicks) {
		for (int i = 0; i < maxTicks; i += 10) {
			if (since(k, mark).contains(needle)) return true;
			k.ctx.waitTicks(10);
		}
		return since(k, mark).contains(needle);
	}
}
