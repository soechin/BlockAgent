package blockagent.testkit.combat;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.combat.Combat;
import blockagent.game.combat.Deflect;
import blockagent.game.scan.Threats;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.CreakingHeartBlockEntity;

import java.util.List;
import java.util.regex.Pattern;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.alive;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.review;
import static blockagent.testkit.TestKit.disableNaturalRegen;
import static blockagent.testkit.TestKit.fightCleanUp;
import static blockagent.testkit.TestKit.gearUp;
import static blockagent.testkit.TestKit.giveArmor;
import static blockagent.testkit.TestKit.logTail;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.mobCount;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.summaries;
import static blockagent.testkit.TestKit.summaryOf;
import static blockagent.testkit.TestKit.waitFor;
import static blockagent.testkit.TestKit.waitLog;

/**
 * 特定怪物機制與投射物反彈：苦力怕、豬布林、烈焰使者、地獄幽靈、旋風人、界伏蚌、衛道士、劫毀獸、嘎枝、鐵傀儡、蜘蛛、岩漿怪、深海守衛、喚魔者與反彈安全。
 * 全部是耗時的情境，-PtestOnly 列了這個類別、給了 -PtestCase 或 -PcombatTest=true 才跑。
 * <p>
 * 這裡經 hunt 的情境(烈焰使者、劫毀獸、嘎枝、鐵傀儡)驗特定怪物的原版機制，沒有離線案例；hunt 的一般流程見 {@code HuntTaskFlowTest}。
 */
@SuppressWarnings("UnstableApiUsage")
public class MobCombatGameTest implements FabricClientGameTest {
	/**
	 * 打完最大型岩漿怪連同分裂的時限：每次分裂 2–4 隻(javap AbstractCubeMob.remove)，大小 4→2→1 最多 1 + 4 + 16 = 21 隻；
	 * 自衛要等牠跳進 3.5 格才出手，實測約 3.7 秒打死一隻，21 隻約 78 秒，留一半餘裕。
	 */
	private static final int MAGMA_FIGHT_SEC = 120;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "MobCombatGameTest");
		try (var arena = suite.optInFightArena()) {
			arena.test("creeper", (k, _) -> creeperHitAndBack(k));
			arena.test("blast_priority", (k, _) -> avoidCreeperWhileDisengaging(k));
			arena.test("piglin", (k, _) -> respondToPiglinCrossbow(k));
			arena.test("blaze_melee", (k, _) -> huntBlazeWithoutBow(k));
			arena.test("blaze_far", (k, _) -> meleeDistantBlazeWithoutBow(k));
			arena.test("blaze_burst", (k, _) -> blazeNeverBurns(k));
			arena.test("blaze_overhead", (k, c) -> surviveOverheadBlazes(k, c));
			arena.test("blaze_combat_fire", (k, c) -> extinguishFireDuringBlazeCombat(k, c));
			arena.test("ghast_no_bow", (k, _) -> shieldFromGhastWithoutBow(k));
			arena.test("ghast_deflect", (k, _) -> deflectGhastFireball(k));
			arena.test("deflect_near_villager", (k, _) -> deflectBesideVillager(k));
			arena.test("mixed_nether", (k, c) -> mixedNetherGroup(k, c));
			arena.test("breeze", (k, _) -> fightBreeze(k));
			arena.test("shulker", (k, _) -> shulkerNoLevitation(k));
			arena.test("axe", (k, _) -> vindicatorKeepsShield(k));
			arena.test("ravager", (k, _) -> hitStunnedRavager(k));
			arena.test("creaking", (k, c) -> avoidHeartBoundCreaking(k, c));
			arena.test("iron_golem", (k, c) -> ironGolemDefense(k, c));
			arena.test("iron_golem_hunt", (k, c) -> ironGolemHunt(k, c));
			arena.test("spider", (k, c) -> spiderFirstBite(k, c));
			arena.test("magma_cube", (k, _) -> magmaCubeWithoutShield(k));
			arena.test("guardian", (k, c) -> breakGuardianLaser(k, c));
			arena.test("evoker", (k, _) -> dodgeEvokerFangs(k));
			arena.test("evoker_pursuit", (k, c) -> evokerPursuit(k, c));
		}
		suite.finish();
	}

	/**
	 * 苦力怕：拿石劍打了就退(出手前衝刺擊退)，在牠炸之前打死，自己沒被炸到。
	 * 簡化：只有一隻苦力怕，5 格外。
	 */
	private void creeperHitAndBack(TestKit k) throws Exception {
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
	 * 空手對骷髏正在脫身時，旁邊的苦力怕被點燃：先躲苦力怕，沒被炸到。
	 * 簡化：苦力怕沒有 AI、生在 1 格外，用指令直接點燃。
	 */
	private void avoidCreeperWhileDisengaging(TestKit k) throws Exception {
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
	 * 豬布林弩手：穿金甲時是中立的，不先動手；換成鐵頭盔後認得牠是遠程威脅，在近戰範圍({@link Combat#MELEE_RANGE})外就開始自衛並對弩舉盾。
	 * 簡化：豬布林用指令給弩、不會殭屍化；裝備直接放進格子。
	 */
	private void respondToPiglinCrossbow(TestKit k) throws Exception {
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
	private void huntBlazeWithoutBow(TestKit k) throws Exception {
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
	 * 沒弓時遠處射火球的烈焰使者：走過去近戰。
	 * 簡化：烈焰使者生在 24 格外、1 格高。
	 */
	private void meleeDistantBlazeWithoutBow(TestKit k) throws Exception {
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:diamond_sword", 1);
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~24 ~1 ~ {PersistenceRequired:1b}");
		check(waitFor(k, 20 * 45, () -> mobCount(k, EntityTypes.BLAZE) == 0), "應走過去打死遠處的烈焰使者：" + since(k, mark));
		check(waitLog(k, mark, "fight_summary", 40), "應留下統計：" + since(k, mark));
		String log = since(k, mark);
		var start = Pattern.compile("blaze targeting_you dist=([0-9.]+)").matcher(log);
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
	private void blazeNeverBurns(TestKit k) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~5 ~1 ~ {PersistenceRequired:1b}");
		String[] firstFire = {null};
		boolean killed = waitFor(k, 20 * 45, () -> {
			if (firstFire[0] == null && k.ctx.computeOnClient(mc -> mc.player.isOnFire())) firstFire[0] = fireCause(k);
			return mobCount(k, EntityTypes.BLAZE) == 0;
		});
		String log = since(k, mark);
		check(killed && alive(k), "應打死烈焰使者：" + log);
		// 必審：小火球打不打得中看烈焰使者的位置與出手時機(偶發失敗表 blaze_burst)；打死牠、自己活著是必過
		if (review(firstFire[0] == null, "打烈焰使者整場不應著火", summaryOf(log, "blaze") + " 第一次著火時 " + firstFire[0])) {
			System.out.println("[ok] 打烈焰使者不著火 " + summaryOf(log, "blaze"));
		}
	}

	/**
	 * 第一次看到自己著火時兩邊的狀態，查火從哪來：伺服器的著火刻數與最近一次傷害的來源(火球打中)、
	 * 身邊的火方塊(火球落地點的火)、客戶端的著火刻數(只有客戶端自己判定著火)、有沒有舉盾、和烈焰使者多遠。
	 */
	private static String fireCause(TestKit k) {
		String client = k.ctx.computeOnClient(mc -> "client_fire_ticks=" + mc.player.getRemainingFireTicks() + " blocking=" + mc.player.isBlocking());
		String server = k.server.computeOnServer(s -> {
			var p = k.me(s);
			var lvl = s.overworld();
			var src = p.getLastDamageSource();
			List<String> fires = new java.util.ArrayList<>();
			for (BlockPos b : BlockPos.betweenClosed(p.blockPosition().offset(-2, -1, -2), p.blockPosition().offset(2, 2, 2))) {
				if (lvl.getBlockState(b).is(net.minecraft.tags.BlockTags.FIRE)) fires.add(b.toShortString());
			}
			double blaze = lvl.getEntities(EntityTypes.BLAZE, p.getBoundingBox().inflate(32), Entity::isAlive).stream()
				.mapToDouble(p::distanceTo).min().orElse(-1);
			return "server_fire_ticks=" + p.getRemainingFireTicks() + " last_damage=" + (src == null ? "none"
				: src.getMsgId() + "/" + (src.getDirectEntity() == null ? "-" : src.getDirectEntity().getType().toShortString()))
				+ " fire_blocks=" + fires + " blaze_dist=" + String.format(java.util.Locale.ROOT, "%.1f", blaze);
		});
		return client + " " + server;
	}

	/**
	 * 多隻烈焰使者高懸上方 8–9 格(R77)：不站正下方硬扛垂直火球，應水平拉開距離(或找掩體)穩定舉盾存活，
	 * 且火球留下的單格火不得以 lava_avoid 搶占中斷自衛。
	 * 簡化：兩隻烈焰使者生於頭頂 8–9 格，無弓僅帶近戰與盾牌，觀察 15 秒存活與站位。
	 */
	private void surviveOverheadBlazes(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("execute as @p at @s run summon minecraft:blaze ~1 ~8 ~ {PersistenceRequired:1b}");
		k.cmd("execute as @p at @s run summon minecraft:blaze ~-1 ~9 ~1 {PersistenceRequired:1b}");
		waitFor(k, 20 * 15, () -> mobCount(k, EntityTypes.BLAZE) == 0 || !alive(k));
		String log = since(k, mark);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.cmd("fill " + TestKit.pos(c.offset(-14, 0, -14)) + " " + TestKit.pos(c.offset(14, 2, 14)) + " minecraft:air replace minecraft:fire");
		check(alive(k) && hp >= 12f, "高處兩隻烈焰使者攻擊下應拉開站位穩定舉盾存活(hp=" + hp + ")：" + log);
		check(!log.contains("wait_under_blaze"), "高處烈焰使者不應走進正下方 wait_under_blaze：" + log);
		check(!log.contains("preempted_by_lava_avoid"), "火球留下的單格火不應以 lava_avoid 搶占自衛：" + log);
		System.out.println("[ok] 高處兩隻烈焰使者穩定拉開舉盾存活 hp=" + hp);
	}

	/**
	 * 自衛與烈焰使者交戰時腳邊出現單格火(R79)：不應觸發 lava_avoid 搶占，應在安全空檔打滅後繼續舉盾打完。
	 * 簡化：在玩家東側 1 格地獄石上放單格火，同時於 6 格外生一隻烈焰使者。
	 */
	private void extinguishFireDuringBlazeCombat(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, true);
		BlockPos firePos = c.east(1);
		k.setBlock(firePos.below(), net.minecraft.world.level.block.Blocks.NETHERRACK.defaultBlockState());
		k.cmd("execute as @p at @s run summon minecraft:blaze ~6 ~1 ~ {PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		k.setBlock(firePos, net.minecraft.world.level.block.Blocks.FIRE.defaultBlockState());
		boolean dead = waitFor(k, 20 * 45, () -> mobCount(k, EntityTypes.BLAZE) == 0);
		boolean fireGone = k.ctx.computeOnClient(mc -> mc.level.getBlockState(firePos).isAir());
		String log = since(k, mark);
		k.setBlock(firePos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
		k.setBlock(firePos.below(), net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
		k.cmd("fill " + TestKit.pos(c.offset(-12, 0, -12)) + " " + TestKit.pos(c.offset(12, 2, 12)) + " minecraft:air replace minecraft:fire");
		check(dead && alive(k), "自衛中腳邊起火仍應存活並打死烈焰使者：" + log);
		check(fireGone && log.contains("extinguish_fire"), "自衛中應直接打滅腳邊單格火：" + log);
		check(!log.contains("preempted_by_lava_avoid"), "腳邊單格火不應觸發 lava_avoid 搶占自衛：" + log);
		System.out.println("[ok] 自衛中打滅腳邊單格火並繼續擊殺烈焰使者 " + summaryOf(log, "blaze"));
	}

	/**
	 * 沒弓時被地獄幽靈攻擊：往遠處跑沒用，空地上沒掩體就停下舉盾。
	 * 簡化：地獄幽靈生在主世界平地上空 30 格外，生出來就鎖定玩家({@link TestKit#summonGhastTargetingMe})。
	 */
	private void shieldFromGhastWithoutBow(TestKit k) throws Exception {
		k.difficulty("normal");
		giveArmor(k, "diamond");
		k.give("minecraft:shield", 1);
		int mark = mark(k);
		TestKit.summonGhastTargetingMe(k, 30, 3);
		check(waitLog(k, mark, "shield_vs_ghast", 20 * 30), "沒弓被地獄幽靈攻擊時應舉盾：" + since(k, mark));
		String log = since(k, mark);
		var start = Pattern.compile("ghast targeting_you dist=([0-9.]+)").matcher(log);
		check(start.find() && Double.parseDouble(start.group(1)) > Threats.DEFAULT_RANGE,
			"應在一般射程(" + Threats.DEFAULT_RANGE + " 格)外就處理地獄幽靈：" + log);
		check(!log.contains("flee_ghast"), "沒弓時不應往遠處跑：" + log);
		k.cmd("kill @e[type=minecraft:ghast]");
		k.difficulty("easy");
		System.out.println("[ok] 沒弓時被地獄幽靈攻擊會舉盾，不亂跑");
	}

	/** 自衛因為地獄幽靈飄出射程而收手的紀錄(DefenseReflex 的 self_defense_cooldown)。 */
	private static final Pattern GHAST_OUT_OF_RANGE = Pattern.compile("target=ghast [^\"]*ended_by=out_of_range");

	/**
	 * 沒弓時把地獄幽靈的火球打回去打死牠；牠飄出射程、自衛因此收手也算過(實玩時飄遠了就不再是威脅，沒弓也打不到)。
	 * 簡化：地獄幽靈生在主世界平地 20 格外，生出來就鎖定玩家({@link TestKit#summonGhastTargetingMe})。
	 */
	private void deflectGhastFireball(TestKit k) throws Exception {
		int mark = gearUp(k, true);
		TestKit.summonGhastTargetingMe(k, 20, 1);
		check(waitFor(k, 20 * 60, () -> mobCount(k, EntityTypes.GHAST) == 0 || GHAST_OUT_OF_RANGE.matcher(since(k, mark)).find()),
			"應把火球打回去打死地獄幽靈，或等牠飄出射程才收手：" + since(k, mark));
		boolean drifted = mobCount(k, EntityTypes.GHAST) > 0;
		String log = since(k, mark);
		check(alive(k), "應活著：" + log);
		if (drifted) {
			k.cmd("kill @e[type=minecraft:ghast]");
			System.out.println("[ok] 地獄幽靈飄出射程，自衛收手");
			return;
		}
		check(log.contains("deflect_"), "應有打回火球的紀錄：" + log);
		System.out.println("[ok] 把火球打回去打死地獄幽靈");
	}

	/**
	 * 界伏蚌子彈飛過來、旁邊站著村民(落在原版劍橫掃範圍 inflate(1, 0.25, 1) 內)：自動改用背包裡的斧頭打掉子彈，不傷到村民。
	 * 簡化：子彈和村民用程式直接生在身邊(沒有界伏蚌)；村民沒有 AI；直接呼叫打擊的判斷，不是自衛接手。
	 */
	private void deflectBesideVillager(TestKit k) {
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
		String hit = k.ctx.computeOnClient(mc -> Deflect.tryHit(k.agent().kit, mc, blockagent.game.ActionLog.Source.ai));
		boolean destroyed = waitFor(k, 30, () -> mobCount(k, EntityTypes.SHULKER_BULLET) == 0);
		float hp = k.server.computeOnServer(s -> s.overworld().getEntities(EntityTypes.VILLAGER, Entity::isAlive)
			.stream().findFirst().orElseThrow().getHealth());
		String result = "擊落界伏蚌子彈=" + destroyed + "，出手=" + hit + "，村民血量=" + hp;
		System.out.println("[comparison] " + result);
		check("shulker_bullet".equals(hit) && destroyed && hp == 20, result);
	}

	/**
	 * 混戰：烈焰使者、骷髏、殭屍一起來，要活下來而且都打死；火球會在地上點火(跟實際遊戲一樣開 mob_griefing)。
	 * 簡化：主世界平地鋪一層地獄岩；三隻怪同時生在固定位置。
	 */
	private void mixedNetherGroup(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("gamerule mob_griefing true");
		k.cmd("fill " + TestKit.pos(c.offset(-8, -1, -8)) + " " + TestKit.pos(c.offset(12, -1, 8)) + " minecraft:netherrack");
		try {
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
				if (why != null && !wasBurning[0]) fires.add(why + " | tactic_log_tail=" + logTail(since(k, mark), 3));
				wasBurning[0] = why != null;
				return mobCount(k, EntityTypes.BLAZE) + mobCount(k, EntityTypes.SKELETON) + mobCount(k, EntityTypes.ZOMBIE) == 0;
			});
			String log = since(k, mark);
			for (String f : fires) System.out.println("[mixed-fire] " + f);
			check(alive(k), "混戰應活下來：" + log);
			// 必審：三種怪混在一起，90 秒內清不清得完、會不會被小火球點著看牠們怎麼走位(偶發失敗表 mixed_nether)；活下來是必過
			boolean cleared = review(done, "混戰 90 秒內應打死全部", log);
			boolean unburnt = review(fires.isEmpty(), "混戰不應著火", String.valueOf(fires));
			if (cleared && unburnt) System.out.println("[ok] 混戰全部打死、沒著火");
		} finally {
			k.cmd("gamerule mob_griefing false");
			k.cmd("fill " + TestKit.pos(c.offset(-12, 0, -12)) + " " + TestKit.pos(c.offset(12, 2, 12)) + " minecraft:air replace minecraft:fire");
			k.cmd("fill " + TestKit.pos(c.offset(-8, -1, -8)) + " " + TestKit.pos(c.offset(12, -1, 8)) + " minecraft:stone");
		}
	}

	/**
	 * 旋風人：風彈打回去或擋掉，近戰打死。
	 * 簡化：旋風人生在平地 8 格外(不是試煉密室)。
	 */
	private void fightBreeze(TestKit k) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("execute as @p at @s run summon minecraft:breeze ~8 ~ ~ {PersistenceRequired:1b}");
		boolean killed = waitFor(k, 20 * 60, () -> mobCount(k, EntityTypes.BREEZE) == 0);
		String log = since(k, mark);
		check(alive(k), "打旋風人不應陣亡：" + log);
		// 必審：旋風人一直跳開，60 秒內追不追得到看牠往哪跳(偶發失敗表 breeze)；不陣亡是必過
		if (review(killed, "60 秒內應打死旋風人", log)) {
			System.out.println("[ok] 打死旋風人 deflect=" + log.contains("deflect_") + " " + summaryOf(log, "breeze"));
		}
	}

	/**
	 * 界伏蚌：子彈打掉或用盾擋，不會飄起來；開殼時砍死。
	 * 簡化：界伏蚌生在平地 5 格外(不是終界城)。
	 */
	private void shulkerNoLevitation(TestKit k) throws Exception {
		int mark = gearUp(k, true);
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
	private void vindicatorKeepsShield(TestKit k) throws Exception {
		int mark = gearUp(k, true);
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
	private void hitStunnedRavager(TestKit k) throws Exception {
		int mark = gearUp(k, true);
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
		int mark = gearUp(k, true);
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
		fightCleanUp(k, c);

		mark = gearUp(k, true);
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
		int mark = gearUp(k, true);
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
		int huntMark = gearUp(k, true);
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
		// hunt 只在血沒回到回來線(停手線 + 6，SPEC §7.2)時才會因為打不贏脫身；全鑽、鐵傀儡貼身時的回來線
		double recover = k.ctx.computeOnClient(mc -> blockagent.core.Survival.recoverHp(blockagent.core.Survival.stopHp(
			blockagent.game.scan.SurvivalScan.difficulty(mc.player), 20, 8, java.util.List.of(blockagent.core.Survival.Foe.melee("iron_golem", 2)),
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
			int mark = gearUp(k, true);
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
			if (round < 4) fightCleanUp(k, c);
		}
		check(bitten == 0, "有盾時蜘蛛不應該咬到(5 隻裡被咬 " + bitten + " 次)：" + all);
		System.out.println("[ok] 蜘蛛：5 隻都沒被咬到");
	}

	/**
	 * 岩漿怪用身體撞人、沒有出手冷卻，盾擋一下扣 7 耐久也換不到砍的空檔(Threats.bodySlams)：整場不舉盾擋牠，
	 * 照站位退開、冷卻好了就砍，連分裂出來的小隻一起打死。
	 * 簡化：最大型的岩漿怪(NBT Size:3 = 大小 4)生在主世界平地 5 格外。
	 */
	private void magmaCubeWithoutShield(TestKit k) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("execute as @p at @s run summon minecraft:magma_cube ~5 ~ ~ {Size:3,PersistenceRequired:1b}");
		// 連倒下還沒消失的也算：岩漿怪倒下 20 tick 後才消失並分裂(javap LivingEntity.tickDeath、AbstractCubeMob.remove)，
		// 只數活著的會在這段空檔誤以為打完，分裂出來的小隻就留到下一個情境
		boolean dead = waitFor(k, 20 * MAGMA_FIGHT_SEC,
			() -> k.server.computeOnServer(s -> s.overworld().getEntities(EntityTypes.MAGMA_CUBE, _ -> true).isEmpty()));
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
		check(dead && alive(k), MAGMA_FIGHT_SEC + " 秒內應打死岩漿怪(含分裂的)：" + summaries(log));
		check(worn == 0, "打岩漿怪不應該用盾擋(盾扣了 " + worn + " 耐久)：" + summaries(log));
		check(!log.contains("magma_cube：block_then_hit") && !log.contains("magma_cube：cornered_shield"),
			"打岩漿怪不應該舉盾等牠：" + summaries(log));
		System.out.println("[ok] 岩漿怪不舉盾 hp=" + hp + " | " + summaries(log));
	}

	/**
	 * 深海守衛瞄準自己時，躲到牆後切斷雷射。
	 * 簡化：水池和牆是指令放的小方塊，深海守衛單獨一隻(不是海底神殿)。水池只有 1 格深、水面和地面齊平：
	 * 深海守衛要看得到人才會鎖定(javap Guardian$GuardianAttackGoal 的 hasLineOfSight)，池子深了牠沉在底下會被池緣擋住視線。
	 */
	private void breakGuardianLaser(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, true);
		k.cmd("fill " + TestKit.pos(c.offset(5, -1, -2)) + " " + TestKit.pos(c.offset(9, -1, 2)) + " minecraft:water");
		k.cmd("fill " + TestKit.pos(c.offset(2, 0, 1)) + " " + TestKit.pos(c.offset(2, 1, 4)) + " minecraft:stone");
		try {
			k.cmd("summon minecraft:guardian " + TestKit.pos(c.offset(7, -1, 0)) + " {PersistenceRequired:1b}");
			boolean hid = waitLog(k, mark, "break_laser_los", 20 * 20);
			String log = since(k, mark);
			check(hid && alive(k), "深海守衛瞄準時應躲到牆後：" + log);
			System.out.println("[ok] 躲開深海守衛雷射");
		} finally {
			k.cmd("fill " + TestKit.pos(c.offset(5, -1, -2)) + " " + TestKit.pos(c.offset(9, -1, 2)) + " minecraft:stone");
			k.cmd("fill " + TestKit.pos(c.offset(2, 0, 1)) + " " + TestKit.pos(c.offset(2, 1, 4)) + " minecraft:air");
		}
	}

	/**
	 * 固定在交戰時生成尖牙，驗證有閃開且沒有被咬。
	 * 簡化：喚魔者沒有 AI；尖牙用程式直接生在腳下，用 /damage 讓牠先打到自己來觸發自衛。
	 */
	private void dodgeEvokerFangs(TestKit k) throws Exception {
		int mark = gearUp(k, true);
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
			int mark = gearUp(k, true);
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
			if (firstHit < 0) {
				// 沒打到本體時把喚魔者的狀態和這一場的紀錄印出來，才分得出是牠沒來打、還是自己沒有應對
				System.out.println("[pursuit] no_hit " + k.server.computeOnServer(s -> {
					var me = k.me(s);
					StringBuilder b = new StringBuilder();
					for (var evoker : s.overworld().getEntities(EntityTypes.EVOKER, _ -> true)) {
						b.append("evoker at=").append(evoker.blockPosition().toShortString()).append(" dist=").append(Math.round(evoker.distanceTo(me)))
							.append(" target=").append(evoker.getTarget() == null ? "none" : evoker.getTarget().getName().getString())
							.append(" sees_me=").append(evoker.hasLineOfSight(me)).append(' ');
					}
					return b + "me=" + me.blockPosition().toShortString() + " mode=" + me.gameMode.getGameModeForPlayer().getName();
				}) + "\n" + since(k, mark));
			}
			if (run < 2) fightCleanUp(k, c);
		}
		System.out.println("[pursuit] evoker kills=" + kills + "/3");
		check(survived == 3, "喚魔者交手應全部存活：survived=" + survived + " hits=" + hitsOnCaster);
		// 必審：惱鬼牽制時打不打得到本體看惱鬼與喚魔者的走位(偶發失敗表 evoker_pursuit)；三場都活著是必過
		review(hitsOnCaster == 3, "喚魔者交手應每場都打到本體", "hits=" + hitsOnCaster + " survived=" + survived);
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
