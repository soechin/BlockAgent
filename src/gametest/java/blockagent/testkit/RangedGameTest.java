package blockagent.testkit;

import blockagent.core.combat.Tactics;
import blockagent.game.world.RuleGuard;
import blockagent.game.Inv;

import blockagent.game.scan.Threats;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.regex.Pattern;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.alive;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.giveArmor;
import static blockagent.testkit.TestKit.giveIronArmor;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.mobCount;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.spawnStationaryArcher;
import static blockagent.testkit.TestKit.summaryOf;
import static blockagent.testkit.TestKit.waitFor;
import static blockagent.testkit.TestKit.waitLog;

/**
 * 射擊與投擲：弓射按鈕、射死目標就停、珍珠傳送與落點是岩漿時不丟、朋友在線上時不丟、
 * 有害藥水附近有村民時不丟而治療藥水可以丟給朋友、use_item 不直接丟雪球而指向 shoot、終界水晶太近不射，退遠再射；
 * 戰鬥場地裡 hunt 和自衛用弓、弩：對射舉盾、射苦力怕、邊拉邊退、收弓的原因、箭的結果、射不到時改近戰。
 * <p>
 * hunt 用弓與弩沒有離線案例。離線的 {@code RangedHuntFlowTest} 只驗拿劍打拿弓的骷髏(閃箭與舉盾)，它的箭、舉盾延遲與
 * 使用物品時的走速和原版不同，不能頂替這裡；這裡守真的箭、拉弓與收弓、原版的怪。
 */
@SuppressWarnings("UnstableApiUsage")
public class RangedGameTest implements FabricClientGameTest {
	/**
	 * 原版弓射出時每個軸向加上的最大偏差(javap 26.3 {@code BowItem} 傳不準度 1.0F，
	 * {@code Projectile.getMovementToShoot} 用 {@code triangle(0, 0.0172275 * inaccuracy)} 加到單位方向上)：乘上距離就是落點最多偏幾格。
	 */
	private static final double BOW_SPREAD = 0.0172275;
	/**
	 * 落點容許的額外誤差(設計取捨：偏差加在沒重新正規化的方向上，箭速最多差 1.7%，射 11 格約 4 tick 的下墜因此差約 0.01 格；
	 * 再留一些給轉頭角度的浮點誤差)。
	 */
	private static final double LANDING_SLACK = 0.05;
	/** 射按鈕的發數(設計取捨：一次跑多幾筆落點資料，又不拖長太多)。 */
	private static final int BUTTON_SHOTS = 3;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		TestKit.Suite suite = new TestKit.Suite(ctx, "RangedGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.cmd("difficulty easy");
			k.cmd("time set day");
			k.cmd("gamerule mob_griefing false");
			k.flatArena(c, 20);
			k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
			k.ctx.waitTicks(5);
			k.start();
			return c;
		}).afterEach((k, c) -> {
			k.cleanUp(c, 20);
			k.onServer(s -> k.me(s).setHealth(k.me(s).getMaxHealth()));
			k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
			k.ctx.waitTicks(5);
		})) {
			arena.test("bow_button", this::bowPressesButton);
			arena.test("bow_stops_on_kill", this::bowStopsWhenTargetDies);
			arena.test("pearl", this::pearlTeleportsAndRefusesLava);
			arena.test("throw_blocked_by_friend", this::friendInLineBlocksTheThrow);
			arena.test("potion_near_villager", this::harmfulPotionNearVillagerRefused);
			arena.test("potion_rechecks_friend", this::harmfulPotionRechecksFriend);
			arena.test("use_item_potion_splash", this::useItemPotionSplash);
			arena.test("use_item_points_to_shoot", (k, _) -> useItemPointsToShoot(k));
			arena.test("crystal_too_close", this::crystalTooCloseThenShot);
		}
		// 戰鬥場地(耗時，-PtestOnly 列了這個類別、給了 -PtestCase 或 -PcombatTest=true 才跑)
		try (var arena = suite.optInFightArena()) {
			arena.test("bow_duel", (k, _) -> bowAndShieldDuel(k));
			arena.test("bow_creeper", (k, _) -> shootCreeperBeforeItSwells(k));
			arena.test("bow_distance", (k, c) -> finishDrawAcrossDistanceThreshold(k, c));
			arena.test("bow_kite", (k, c) -> kiteZombieWithBow(k, c, false));
			arena.test("bow_kite_lava", (k, c) -> kiteZombieWithBow(k, c, true));
			arena.test("bow_cancel_close", (k, c) -> logDrawCancelWhenTargetCloses(k, c));
			arena.test("bow_cancel_blocked", (k, c) -> logDrawCancelWhenTrajectoryCloses(k, c));
			arena.test("bow_cancel_shield", (k, c) -> logDrawCancelForShield(k, c));
			arena.test("bow_cancel_client_state", (k, c) -> cancelDrawAfterClientStateClears(k, c));
			arena.test("bow_cancel_retarget", (k, c) -> logDrawCancelForRetarget(k, c));
			arena.test("bow_embedded", (k, c) -> logArrowAfterLaunch(k, c, false));
			arena.test("bow_unconfirmed", (k, c) -> logArrowAfterLaunch(k, c, true));
			arena.test("bow_roof", (k, c) -> turnToMeleeWhenShotIsBlocked(k, c));
			arena.test("ranged_enderman", (k, c) -> doNotShootEnderman(k, c));
			arena.test("crossbow", (k, c) -> useLoadedCrossbow(k, c));
			arena.test("ghast_far", (k, _) -> shootGhastFromAfar(k));
		}
		suite.finish();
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

	/**
	 * 弓射 11 格外牆上的木按鈕(沒有碰撞箱，箭穿過去插在後面的牆上)，射 {@link #BUTTON_SHOTS} 發：每發量插在牆上那支箭離瞄準點
	 * (按鈕外形中心)多遠，要在原版散布的上限內。按沒按到受散布影響(原版看箭 0.5 格的碰撞箱跟按鈕重不重疊，碰撞箱從箭的位置往上長，偏上比偏下容易碰不到)，只印出來。
	 * 量完移除那支箭、等按鈕彈起再射下一發，每發的按沒按到才是它自己的。
	 * 簡化：平地、按鈕不動、直線上沒有東西擋；沒有怪。
	 */
	private void bowPressesButton(TestKit k, BlockPos c) {
		k.give("bow", 1);
		k.give("arrow", 8);
		BlockPos wall = c.offset(12, 1, 0), button = c.offset(11, 1, 0);
		k.setBlock(wall, Blocks.STONE.defaultBlockState());
		k.cmd("setblock " + TestKit.pos(button) + " minecraft:oak_button[face=wall,facing=west]");
		k.ctx.waitTicks(4);
		int pressedCount = 0;
		for (int shot = 1; shot <= BUTTON_SHOTS; shot++) {
			String out = finish(k, shootAt(k, "bow", button));
			check(out.contains("task_done") && out.contains("shots=1"), "弓射按鈕第 " + shot + " 發應完成：" + out);
			// {dy, dz, 距離, 按下了沒}；找不到插在牆上的箭是 null。量完移除那支箭
			double[] landed = k.server.computeOnServer(s -> {
				var level = s.overworld();
				Vec3 aim = level.getBlockState(button).getShape(level, button).bounds().getCenter().add(Vec3.atLowerCornerOf(button));
				var arrows = level.getEntitiesOfClass(AbstractArrow.class, new AABB(wall).inflate(1));
				if (arrows.isEmpty()) return null;
				AbstractArrow arrow = arrows.getFirst();
				boolean pressed = level.getBlockState(button).getValue(BlockStateProperties.POWERED);
				double[] r = {arrow.getY() - aim.y, arrow.getZ() - aim.z, k.me(s).getEyePosition().distanceTo(aim), pressed ? 1 : 0};
				arrows.forEach(Entity::discard);
				return r;
			});
			check(landed != null, "第 " + shot + " 發應找得到插在牆上的箭：" + out);
			double bound = BOW_SPREAD * landed[2] + LANDING_SLACK;
			String at = String.format(java.util.Locale.ROOT, "shot=%d dy=%.3f dz=%.3f bound=%.3f pressed=%s", shot, landed[0], landed[1], bound,
				landed[3] > 0);
			System.out.println("[data] bow_button " + at);
			check(Math.abs(landed[0]) <= bound && Math.abs(landed[1]) <= bound, "箭的落點應在原版散布內(" + at + ")：" + out);
			if (landed[3] > 0) {
				pressedCount++;
				check(k.waitUntil(TestKit.ticks(5), mc -> !mc.level.getBlockState(button).getValue(BlockStateProperties.POWERED)),
					"移除箭後按鈕應彈起(第 " + shot + " 發)");
			}
		}
		System.out.println("[ok] 弓射木按鈕 " + BUTTON_SHOTS + " 發，按下 " + pressedCount + " 次");
	}

	/**
	 * 殭屍只有 4 血：count=3 射中一發就死，提早結束。
	 * 簡化：殭屍沒有 AI(站著不動)、只有 4 血，在 15 格外的平地上。
	 */
	private void bowStopsWhenTargetDies(TestKit k, BlockPos c) {
		k.give("bow", 1);
		k.give("arrow", 8);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(0, 0, 15)) + " {NoAI:1b,Health:4f,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		String out = finish(k, k.ai.call(k.ctx, "shoot", args("item", "bow", "target", "zombie", "count", 3)));
		check(out.contains("hits=1") && out.contains("target_alive=false") && !out.contains("shots=3"),
			"殭屍死了應提早結束：" + out);
		System.out.println("[ok] 弓射殭屍、打死就停");
	}

	/**
	 * 珍珠丟到 10 格外的地板：傳送過去、扣 5 血；落點是岩漿時不丟、珍珠不少。
	 * 簡化：落點是 10 格外的平地；岩漿只有一格；沒有怪。
	 */
	private void pearlTeleportsAndRefusesLava(TestKit k, BlockPos c) {
		// MCP 等到結案才回來，量傷害期間避免自然回血蓋掉落地時的扣血。
		int food = k.server.computeOnServer(s -> k.me(s).getFoodData().getFoodLevel());
		float saturation = k.server.computeOnServer(s -> k.me(s).getFoodData().getSaturationLevel());
		TestKit.disableNaturalRegen(k);
		try {
			checkPearl(k, c);
		} finally {
			k.onServer(s -> {
				k.me(s).getFoodData().setFoodLevel(food);
				k.me(s).getFoodData().setSaturation(saturation);
			});
		}
	}

	private void checkPearl(TestKit k, BlockPos c) {
		k.give("ender_pearl", 2);
		BlockPos lava = c.offset(-8, -1, 0);
		k.setBlock(lava, Blocks.LAVA.defaultBlockState());
		k.ctx.waitTicks(4);
		k.expectError(shootAt(k, "ender_pearl", lava), "INVALID_ARGUMENT", "珍珠丟向岩漿");
		check(count(k, Items.ENDER_PEARL) == 2, "被拒時珍珠不該少");
		k.setBlock(lava, Blocks.STONE.defaultBlockState());
		BlockPos floor = c.offset(0, -1, 10);
		String out = finish(k, shootAt(k, "ender_pearl", floor));
		check(out.contains("teleported="), "珍珠應回報傳送：" + out);
		BlockPos at = k.server.computeOnServer(s -> k.me(s).blockPosition());
		check(Math.abs(at.getZ() - (c.getZ() + 10)) <= 1 && Math.abs(at.getX() - c.getX()) <= 1, "應傳送到地板附近，實際 " + at);
		float hp = k.server.computeOnServer(s -> k.me(s).getHealth());
		check(hp <= 15.5f, "珍珠落地應扣 5 血，實際 " + hp);
		System.out.println("[ok] 珍珠傳送與岩漿落點");
	}

	/**
	 * 玻璃屋頂下，朋友站在丟向殭屍的線上：高弧線被屋頂擋，低弧線先碰到朋友，不丟。
	 * 簡化：殭屍沒有 AI、朋友是站著不動的假玩家；屋頂是一整片玻璃。
	 */
	private void friendInLineBlocksTheThrow(TestKit k, BlockPos c) {
		k.give("snowball", 4);
		k.cmd("fill " + TestKit.pos(c.offset(1, 3, -2)) + " " + TestKit.pos(c.offset(14, 3, 2)) + " minecraft:glass");
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(12, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		var friend = k.spawnFriend("ShootFriend", c.offset(6, 0, 0));
		try {
			var r = k.ai.call(k.ctx, "shoot", args("item", "snowball", "target", "zombie"));
			k.expectError(r, "RULE_PROTECTED_ENTITY", "朋友擋在線上");
			k.ctx.waitTicks(10);
			int flying = k.server.computeOnServer(s -> s.overworld().getEntitiesOfClass(Projectile.class, new AABB(c).inflate(20)).size());
			check(flying == 0 && count(k, Items.SNOWBALL) == 4, "被擋下時不該丟出雪球");
			System.out.println("[ok] 朋友在線上時不丟");
		} finally {
			friend.remove();
		}
	}

	/**
	 * 虛弱噴濺藥水：目標旁邊有村民時不丟；治療藥水丟到朋友腳下可以。
	 * 簡化：殭屍和村民都沒有 AI(不動)；朋友是站著不動的假玩家。
	 */
	private void harmfulPotionNearVillagerRefused(TestKit k, BlockPos c) {
		k.give("splash_potion[potion_contents={potion:\"minecraft:weakness\"}]", 1);
		k.give("splash_potion[potion_contents={potion:\"minecraft:healing\"}]", 1);
		// 藥水初速只有 0.5，平地丟不到 5 格：瞄殭屍腳下的地板(自己在 RuleGuard.POTION_AREA_RADIUS=4 格範圍外，村民在範圍內)
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(5, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("summon minecraft:villager " + TestKit.pos(c.offset(6, 0, 1)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		var r = shootAt(k, "splash_potion", c.offset(5, -1, 0), "match", "weakness");
		k.expectError(r, "RULE_PROTECTED_ENTITY", "有害藥水旁邊有村民");
		var friend = k.spawnFriend("PotionFriend", c.offset(0, 0, 3));
		try {
			String out = finish(k, shootAt(k, "splash_potion", c.offset(0, -1, 3), "match", "healing"));
			check(out.contains("shots=1") && out.contains("affected=") && out.contains("player"), "治療藥水應丟到朋友身邊：" + out);
			System.out.println("[ok] 有害藥水避開村民、治療藥水可丟給朋友");
		} finally {
			friend.remove();
		}
	}

	/** 第一發出手後，讓朋友走進落點旁邊，第二發不得出手。 */
	private void harmfulPotionRechecksFriend(TestKit k, BlockPos c) {
		k.give("splash_potion[potion_contents={potion:\"minecraft:weakness\"}]", 2);
		var friend = k.spawnFriend("LatePotionFriend", c.offset(6, 0, 8));
		try {
			var started = shootAt(k, "splash_potion", c.offset(5, -1, 0), "match", "weakness", "count", 2, "wait_sec", 0);
			check(started.ok(), "應開始連投藥水：" + started.text());
			check(k.waitUntil(40, mc -> Inv.count(mc.player, Items.SPLASH_POTION) == 1), "應先出手一顆藥水");
			friend.moveTo(c.getX() + 6.5, c.getY(), c.getZ() + 2.5);
			String end = k.eventsUntil("task_", 20);
			check(end.contains("RULE_PROTECTED_ENTITY") && end.contains("harmful potion's area") && end.contains("after 1 shot"),
				"應因朋友走進濺射範圍而取消第二發：" + end);
			check(count(k, Items.SPLASH_POTION) == 1, "第二顆藥水仍應留在背包");
		} finally {
			friend.remove();
		}
	}

	private void useItemPotionSplash(TestKit k, BlockPos c) {
		k.give("splash_potion[potion_contents={potion:\"minecraft:weakness\"}]", 1);
		BlockPos floor = c.offset(2, -1, 0);
		var result = k.ai.call(k.ctx, "use_item",
			args("item", "splash_potion", "x", floor.getX(), "y", floor.getY(), "z", floor.getZ()));
		k.expectError(result, "INVALID_ARGUMENT", "帶座標用藥水也應檢查濺射");
		check(result.reason().contains("harmful potion's area") && count(k, Items.SPLASH_POTION) == 1,
			"有害藥水不應丟在自己腳邊：" + result.text());
	}

	/** 簡化：只看工具的回應，場上沒有目標。 */
	private void useItemPointsToShoot(TestKit k) {
		k.give("snowball", 1);
		var r = k.ai.call(k.ctx, "use_item", args("item", "snowball"));
		k.expectError(r, "INVALID_ARGUMENT", "use_item 不給座標丟雪球");
		check(r.text().contains("shoot"), "應提示改用 shoot：" + r.text());
		check(count(k, Items.SNOWBALL) == 1, "雪球不該被丟出去");
	}

	/**
	 * 終界水晶在傷害半徑({@link RuleGuard#CRYSTAL_HURT_RADIUS} = 12 格)內不射；退到範圍外射爆。換一塊空地，免得爆炸影響其他情境。
	 * 簡化：水晶放在平地上(不在黑曜石柱頂、沒有籠子、沒有龍)；用 tp 退到範圍外，不是自己走開。
	 */
	private void crystalTooCloseThenShot(TestKit k, BlockPos c) {
		BlockPos c2 = c.offset(60, 0, 0);
		k.flatArena(c2, 18);
		k.cmd("tp @p " + TestKit.pos(c2) + " 0 0");
		k.ctx.waitTicks(5);
		try {
			k.give("bow", 1);
			k.give("arrow", 8);
			int tooClose = (int) RuleGuard.CRYSTAL_HURT_RADIUS - 4; // 8 格 < 12 格爆炸傷害半徑
			int safeBack = 6; // 退 6 格後總距離 14 格 > 12 格
			k.cmd("summon minecraft:end_crystal " + TestKit.pos(c2.offset(tooClose, 0, 0)) + " {ShowBottom:0b}");
			k.ctx.waitTicks(5);
			var near = k.ai.call(k.ctx, "shoot", args("item", "bow", "target", "end_crystal"));
			k.expectError(near, "INVALID_ARGUMENT", "水晶太近");
			k.cmd("tp @p " + TestKit.pos(c2.offset(-safeBack, 0, 0)) + " -90 0");
			k.ctx.waitTicks(5);
			String out = finish(k, k.ai.call(k.ctx, "shoot", args("item", "bow", "target", "end_crystal")));
			check(out.contains("hits=1"), "退遠後應射中水晶：" + out);
			int left = k.server.computeOnServer(s -> s.overworld().getEntitiesOfClass(EndCrystal.class, new AABB(c2).inflate(20)).size());
			check(left == 0, "水晶應被射爆");
			System.out.println("[ok] 終界水晶太近不射、退遠射爆");
		} finally {
			k.cmd("kill @e[type=minecraft:end_crystal]");
		}
	}

	// ---- 戰鬥場地的情境 ----

	/**
	 * 同一場對射要能在箭到前舉盾，也要能還擊。
	 * 簡化：一隻骷髏生在 12 格外的平地。
	 */
	private void bowAndShieldDuel(TestKit k) throws Exception {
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
		check(waitFor(k, 20 * 45, () -> mobCount(k, EntityTypes.SKELETON) == 0), "弓盾對射應能擊殺骷髏：" + since(k, mark));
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
		System.out.println("[ok] 弓盾對射 " + summary);
	}

	/**
	 * 苦力怕在遠處時用弓射倒，不近戰；每支命中都有伺服器的傷害紀錄。
	 * 簡化：苦力怕沒有 AI、站在 10 格外。
	 */
	private void shootCreeperBeforeItSwells(TestKit k) throws Exception {
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		int mark = mark(k);
		k.cmd("execute as @p at @s run summon minecraft:creeper ~10 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.ai.call(k.ctx, "hunt", args("target", "creeper", "wait_sec", 25));
		String log = since(k, mark);
		String summary = summaryOf(log, "creeper");
		check(mobCount(k, EntityTypes.CREEPER) == 0 && summary.contains("result=killed"), "應射倒苦力怕：" + log);
		check(summary.contains("bow_creeper") && summary.contains("swings=0") && summary.matches(".*shots=[1-9][0-9]*.*"),
			"苦力怕在遠處時應用弓擊倒：" + summary);
		int fired = TestKit.sumFightMetric(log, "shots=");
		check(fired > 0 && TestKit.sumFightMetric(log, "arrow_hits=") == fired, "每支命中苦力怕的箭都應有伺服器傷害證據：" + log);
		var hitIds = Pattern.compile("hunt_shot_result[^\n]*result=hit shot=([0-9]+)").matcher(log).results()
			.map(m -> m.group(1)).toList();
		check(hitIds.size() == fired && hitIds.stream().distinct().count() == fired, "每支箭應只計一次命中：" + log);
		System.out.println("[ok] 遠射苦力怕 " + summary);
	}

	/**
	 * 拉弓到一半目標跨進起拉門檻({@link Tactics#MELEE_BOW_MIN_DIST} = 6 格)但仍在續拉下限({@link Tactics#BOW_CONTINUE_MIN_DIST} = 3.5 格)外，
	 * 照樣射完這一箭、真的用掉一支箭。
	 * 簡化：殭屍沒有 AI，用 tp 直接從 10 格移到 5 格。
	 */
	private void finishDrawAcrossDistanceThreshold(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		int mark = mark(k);
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(10, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0));
		check(k.waitUntil(100, mc -> mc.player.getUseItem().is(Items.BOW) && mc.player.getTicksUsingItem() >= 8),
			"應在殭屍進入門檻前先蓄力：" + since(k, mark));
		int insideStartOutsideContinue = (int) Math.ceil(Tactics.BOW_CONTINUE_MIN_DIST) + 1; // 5 格：介於 3.5 與 6 之間
		check(insideStartOutsideContinue < Tactics.MELEE_BOW_MIN_DIST, "測試距離應小於起拉門檻");
		k.cmd("tp @e[type=minecraft:zombie] " + TestKit.pos(c.offset(insideStartOutsideContinue, 0, 0)));
		check(waitLog(k, mark, "hunt_shoot", 30), "移進起拉門檻後仍應放完這箭：" + since(k, mark));
		check(waitFor(k, 20, () -> k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.ARROW)) == 15),
			"蓄力越過門檻後應真正耗用一支箭");
		check(!since(k, mark).contains("hunt_attack"), "射擊前不應換成近戰：" + since(k, mark));
		System.out.println("[ok] 目標跨進六格仍射完當前這箭");
	}

	/**
	 * 邊拉弓邊走(kite_draw、kite_reposition)：會走的 80 血殭屍從 7 格外走來，hunt 拿弓時拉弓期間往後退、
	 * 兩箭之間衝刺拉開距離，而且射得中。後方 3 格是 4 格深的溝(lava=false)或一排岩漿(lava=true)：都不能踩進去，
	 * 也不能著火。
	 * 簡化：80 血殭屍(用指令加血)；溝和岩漿是指令放的一排。
	 */
	private void kiteZombieWithBow(TestKit k, BlockPos c, boolean lava) throws Exception {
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
				return mobCount(k, EntityTypes.ZOMBIE) == 0;
			});
			String state = k.ctx.computeOnClient(mc -> "me=" + mc.player.position() + " task="
				+ (k.agent().tasks.current() == null ? "none" : k.agent().tasks.current().progress()));
			String log = since(k, mark);
			check(log.contains("kite_"), "被殭屍追時應邊拉弓邊退或兩箭之間換位：" + state + "\n" + log);
			check(!hurt[0], (lava ? "後退不應踩進岩漿或著火" : "後退不應掉進溝裡") + "：" + state + "\n" + log);
			check(log.contains("hunt_shot_result") && log.contains("shooter_speed="), "應射出箭並記錄 shooter_speed：" + log);
			check(dead, "應該用弓打死殭屍：" + log);
			check(alive(k), "打殭屍時不應該死掉");
			System.out.println("[ok] 拿弓被殭屍追時邊拉邊退、換位後再射，後方" + (lava ? "岩漿" : "深溝") + "沒踩進去");
		} finally {
			k.cmd("fill " + TestKit.pos(c.offset(-3, -4, -6)) + " " + TestKit.pos(c.offset(-3, -2, 6)) + " minecraft:stone");
			k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(c.offset(-3, -1, 6)) + " minecraft:stone");
		}
	}

	/**
	 * 拉弓時目標貼進續拉下限({@link Tactics#BOW_CONTINUE_MIN_DIST} = 3.5 格)內：收弓並記下原因，不算一次射擊。
	 * 簡化：殭屍沒有 AI，用 tp 直接貼過來。
	 */
	private void logDrawCancelWhenTargetCloses(TestKit k, BlockPos c) throws Exception {
		int mark = startDrawingAtZombie(k, c, false);
		int tooClose = (int) Math.floor(Tactics.BOW_CONTINUE_MIN_DIST) - 1; // 2 格 < 3.5 格
		k.cmd("tp @e[type=minecraft:zombie] " + TestKit.pos(c.offset(tooClose, 0, 0)));
		check(waitLog(k, mark, "reason=target_too_close", 40), "目標貼近應留下收弓原因：" + since(k, mark));
		check(!since(k, mark).contains("hunt_shoot"), "貼近而收弓時不應計一次射擊：" + since(k, mark));
		k.ai.call(k.ctx, "stop");
		System.out.println("[ok] 目標貼近時記錄 target_too_close");
	}

	/**
	 * 拉弓時頭上多一塊半磚擋住彈道：收弓並記下原因。
	 * 簡化：殭屍沒有 AI；半磚是指令放的。
	 */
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

	/**
	 * 拉弓時有箭飛過來：收弓改舉盾，記下原因。
	 * 簡化：殭屍沒有 AI；箭是指令生的、直線飛過來。
	 */
	private void logDrawCancelForShield(TestKit k, BlockPos c) throws Exception {
		int mark = startDrawingAtZombie(k, c, true);
		k.cmd("execute at @p run summon minecraft:arrow ~5 ~1 ~ {Motion:[-1.5d,0.0d,0.0d]}");
		check(waitLog(k, mark, "reason=shield", 40), "來箭時應記錄為舉盾而收弓：" + since(k, mark));
		k.ai.call(k.ctx, "stop");
		System.out.println("[ok] 擋來箭時記錄 shield");
	}

	/**
	 * 客戶端的拉弓狀態先被清掉時，收弓也要清掉伺服器那邊的拉弓、不耗箭。
	 * 簡化：殭屍沒有 AI；直接在客戶端清掉使用狀態再取消任務。
	 */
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

	/**
	 * 對遠處骷髏拉弓時，更近的射手出現：收弓換目標，記下原因。
	 * 簡化：兩隻骷髏都沒有 AI，用程式生。
	 */
	private void logDrawCancelForRetarget(TestKit k, BlockPos c) throws Exception {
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

	/**
	 * 箭射出去之後才插在牆上(或消失)：照樣記下這支箭的結果。
	 * 簡化：殭屍沒有 AI、29 格外；牆是箭飛到一半時伺服器放的，「消失」是程式直接刪掉箭。
	 */
	private void logArrowAfterLaunch(TestKit k, BlockPos c, boolean discard) throws Exception {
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

	/**
	 * 頭上有低簷擋住彈道時，hunt 先改近戰走過去打死。
	 * 簡化：殭屍沒有 AI；低簷是指令放的一塊半磚。
	 */
	private void turnToMeleeWhenShotIsBlocked(TestKit k, BlockPos c) throws Exception {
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
			check(mobCount(k, EntityTypes.ZOMBIE) == 0 && firstTactic >= 0
				&& log.substring(firstTactic, log.indexOf('\n', firstTactic)).contains("：melee"),
				"低簷卡住彈道時應先改近戰；繞出低簷後有射線可再用弓：" + log);
			System.out.println("[ok] 低簷擋住射線時改用近戰移動 " + summaryOf(log, "zombie"));
		} finally {
			k.setBlock(roof, Blocks.AIR.defaultBlockState());
		}
	}

	/**
	 * hunt 終界使者直接近戰，不射箭(箭射不到牠)。
	 * 簡化：終界使者沒有 AI，不會瞬移。
	 */
	private void doNotShootEnderman(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:bow", 1);
		k.give("minecraft:arrow", 16);
		k.give("minecraft:iron_sword", 1);
		int mark = mark(k);
		k.cmd("summon minecraft:enderman " + TestKit.pos(c.offset(9, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ai.call(k.ctx, "hunt", args("target", "enderman", "wait_sec", 25));
		String log = since(k, mark);
		check(log.contains("hunt_attack") && !log.contains("bow_first") && !log.contains("hunt_shoot"),
			"對終界使者應直接用近戰：" + log);
		System.out.println("[ok] 終界使者使用近戰 " + summaryOf(log, "enderman"));
	}

	/**
	 * 只有一把已裝箭的弩：hunt 先射這一箭，弩變空，命中連到這支箭、只記一次。
	 * 簡化：殭屍沒有 AI；弩用指令直接給已裝箭的。
	 */
	private void useLoadedCrossbow(TestKit k, BlockPos c) throws Exception {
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
		System.out.println("[ok] 可射擊已裝單支箭的弩");
	}

	/**
	 * 有弓時，16 格外射火球的地獄幽靈也要回射。
	 * 簡化：地獄幽靈生在主世界平地上空 30 格外。
	 */
	private void shootGhastFromAfar(TestKit k) throws Exception {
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
		check(start.find() && Double.parseDouble(start.group(1)) > Threats.DEFAULT_RANGE,
			"應在一般射程(" + Threats.DEFAULT_RANGE + " 格)外就對地獄幽靈出手：" + log);
		check(alive(k) && summary.matches(".* shots=[1-9][0-9]* .*"), "應用弓回射地獄幽靈：" + summary);
		k.cmd("kill @e[type=minecraft:ghast]");
		k.difficulty("easy");
		System.out.println("[ok] 有弓時回射遠處的地獄幽靈 " + summary);
	}

	private int startDrawingAtZombie(TestKit k, BlockPos c, boolean shield) throws Exception {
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
}
