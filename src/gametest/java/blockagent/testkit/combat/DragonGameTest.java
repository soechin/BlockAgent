package blockagent.testkit.combat;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.portal.EndPortalPlanner;
import blockagent.core.portal.GatewayShot;
import blockagent.game.tasks.combat.GatewayTask;
import blockagent.core.world.Hazards;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.projectile.hurtingprojectile.DragonFireball;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.EndPodiumFeature;
import net.minecraft.world.level.levelgen.feature.EndSpikeFeature;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.review;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;

/**
 * 終界龍戰(docs/SPEC.md S4.2o)。主世界 hunt ender_dragon 回 INVALID_ARGUMENT；之後在終界 1000,1000
 * (離主島 0,0 夠遠，原版的龍戰不會開始)鋪一片終界石，自己生成龍、把 fightOrigin 設在場地中心：
 * 停在場地上(SITTING_SCANNING)時拿劍走過去砍頭、沒被翅膀甩出場地，而且龍在旁邊時不觸發自衛；
 * 真的龍火球打在腳邊、雲會變大時，breath_avoid 不停在雲邊被反覆罩住；全套鑽石甲、普通難度被終界使者追時不撤退，
 * 原地打、邊打邊吃；龍懸停在半空(HOVERING，不是停著的階段，箭打得痛)時拿弓射；
 * 清籠子的前提：帶 y 的 goto 會墊方塊往上。
 * full(只在 -PtestCase=full 時跑)：到主島跟原版的龍打一整場(水晶先用指令清掉)，打到龍死、回報出口門；
 * full_iron 一樣，但穿鐵裝、只帶牛排不帶金蘋果；full_diamond 穿鑽石裝、只帶牛排。
 * 只跑這個：{@code ./gradlew runClientGameTest -PtestOnly=DragonGameTest}(-PtestCase=perch,breath,enderman,bow,pillar 只跑其中幾個)
 */
@SuppressWarnings("UnstableApiUsage")
public class DragonGameTest implements FabricClientGameTest {
	private static final int R = 24;
	/** 等 6 箭射完的秒數：每箭拉滿 1 秒、飛行不到 1 秒、再等命中確認，一箭約 3 秒，留一倍餘裕。 */
	private static final int SHOOT_CRYSTAL_SEC = 36;
	/** 墊高上柱最多試幾次：龍每輪俯衝或吐息最多把人打下來一次，3 次仍上不去就是墊高本身有問題。 */
	private static final int CLIMB_ATTEMPTS = 3;
	/** 墊高到籠柱頂的時限：實測從柱腳墊 15 格約 14 秒，留給重算路徑與被龍息打斷的餘裕。 */
	private static final int CLIMB_SEC = 90;
	private static final BlockPos CENTER = new BlockPos(1000, 64, 1000);
	/** 一次停棲最長的時間：4 輪 × 265 tick = 53 秒(26.3 javap，見 {@link #perchedOnPodium})，加 7 秒餘裕。 */
	private static final int PERCH_SEC = 60;
	/** 停著時累計受傷到這麼多就起飛：最大血量 200 的四分之一(26.3 javap EnderDragon.hurt)。 */
	private static final float PERCH_DAMAGE = 50;
	/** 停棲期間容許的受傷量：不到一次龍息(HARM 一級 6 點)。 */
	private static final float PERCH_HURT = 5;
	/**
	 * 終界使者測試的起始血量：全鑽石甲普通難度下終界使者停手線為 {@code Survival.BASE_STOP_HP}(6) + 單擊減傷後約 1.89 = 7.89，
	 * 設為 7 使開戰時已在停手線以下，不依賴是否挨到隨機一下也能穩定驗證不撤退、邊打邊吃與 {@code health_low}。
	 */
	private static final float ENDERMAN_START_HP = 7f;
	/** 這個世界的終界場地鋪好了沒(換世界時重來)。 */
	private boolean endReady;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "DragonGameTest");
		try (var arena = suite.arena(k -> {
			endReady = false;
			k.cmd("difficulty easy");
			k.cmd("gamerule mob_griefing false");
			k.start();
			return CENTER;
		}).afterEach(this::cleanUpEnd)) {
			// 主世界 hunt 龍被拒。簡化：只看工具的回應
			arena.test("hunt_outside_end", (k, c) -> {
				k.give("iron_sword", 1);
				k.expectError(k.ai.call(k.ctx, "hunt", args("target", "ender_dragon")), "INVALID_ARGUMENT", "不在終界不打龍");
			});
			arena.test("perch", (k, c) -> {
				inEnd(k, c);
				perched(k, c);
			});
			// 站位還會讓龍息擋在中間(docs/KNOWN_ISSUES.md R107)，過不過看運氣：只在 -PtestCase 明講時才跑
			if (explicitCase("perch_podium")) arena.test("perch_podium", (k, c) -> {
				inEnd(k, c);
				perchedOnPodium(k, c);
			});
			arena.test("breath", (k, c) -> {
				inEnd(k, c);
				breath(k, c);
			});
			arena.test("end_crystal_summary", (k, c) -> {
				inEnd(k, c);
				endCrystalSummary(k, c);
			});
			arena.test("idle_dragon_parts", (k, c) -> {
				inEnd(k, c);
				idleDragonParts(k, c);
			});
			arena.test("breath_narrow", (k, c) -> {
				inEnd(k, c);
				breathNarrow(k, c);
			});
			arena.test("enderman", (k, c) -> {
				inEnd(k, c);
				enderman(k, c);
			});
			arena.test("bow", (k, c) -> {
				inEnd(k, c);
				bow(k, c);
			});
			arena.test("pillar", (k, c) -> {
				inEnd(k, c);
				pillar(k, c);
			});
			arena.test("goto_over_void", (k, c) -> {
				inEnd(k, c);
				gotoOverVoid(k);
			});
			arena.test("end_city_clue", (k, c) -> {
				inEnd(k, c);
				endCityClue(k, c);
			});
			arena.test("gateway", (k, c) -> {
				inEnd(k, c);
				gateway(k, c);
			});
			// 完整龍戰要十幾分鐘：只在 -PtestCase 明講時才跑
			if (explicitCase("full")) arena.test("full", (k, c) -> {
				inEnd(k, c);
				fullFight(k, "diamond", true);
			});
			if (explicitCase("full_iron")) arena.test("full_iron", (k, c) -> {
				inEnd(k, c);
				fullFight(k, "iron", false);
			});
			if (explicitCase("full_diamond")) arena.test("full_diamond", (k, c) -> {
				inEnd(k, c);
				fullFight(k, "diamond", false);
			});
		}
		try (var arena = suite.optInVanillaArena(k -> {
			k.difficulty("normal");
			k.cmd("gamerule spawn_mobs true");
			k.cmd("gamerule spawn_monsters true");
			k.onServer(net.minecraft.server.MinecraftServer::updateMobSpawningFlags);
			BlockPos c = k.server.computeOnServer(s -> {
				int x = k.me(s).getBlockX(), z = k.me(s).getBlockZ();
				s.overworld().getChunk(x >> 4, z >> 4);
				return new BlockPos(x, s.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
			});
			k.flatArena(c, 10);
			k.start();
			return c;
		})) {
			arena.test("realistic_end_island", this::realisticEndIsland);
			arena.test("melee_crystal_on_pillar", this::meleeCrystalOnPillar);
			arena.test("gateway_trip", (k, c) -> gatewayTrip(k));
		}
		suite.finish();
	}

	/** 終界場地每個世界只鋪一次。 */
	private void inEnd(TestKit k, BlockPos c) {
		if (endReady) return;
		endArena(k, c);
		endReady = true;
	}

	private static void end(TestKit k, String command) {
		k.cmd("execute in minecraft:the_end run " + command);
	}

	/** 終界 c 周圍鋪一片終界石(上面清空)，人站在中心。 */
	private static void endArena(TestKit k, BlockPos c) {
		end(k, "forceload add " + (c.getX() - R) + " " + (c.getZ() - R) + " " + (c.getX() + R) + " " + (c.getZ() + R));
		restoreEndBlocks(k, c);
		end(k, "tp @p " + TestKit.pos(c));
		check(k.waitUntil(200, mc -> mc.level.dimension().equals(Level.END)), "客戶端應到終界");
		k.ctx.waitTicks(20);
	}

	/** 復原終界石場地地板與上方 21 格空間(fill 一次最多 32768 格，上方空氣分兩層清)。 */
	private static void restoreEndBlocks(TestKit k, BlockPos c) {
		end(k, "fill " + (c.getX() - R) + " " + (c.getY() - 1) + " " + (c.getZ() - R) + " " + (c.getX() + R) + " " + (c.getY() - 1) + " "
			+ (c.getZ() + R) + " minecraft:end_stone");
		for (int y = c.getY(); y <= c.getY() + 20; y += 10) {
			end(k, "fill " + (c.getX() - R) + " " + y + " " + (c.getZ() - R) + " " + (c.getX() + R) + " " + (y + 9) + " " + (c.getZ() + R)
				+ " minecraft:air");
		}
	}

	/** 每個情境結束後收拾現場：停任務、清實體/背包/效果、復原終界場地方塊並回到中心。 */
	private void cleanUpEnd(TestKit k, BlockPos c) {
		k.ai.call(k.ctx, "stop");
		k.clearInventory();
		if (!endReady) {
			k.agent().events.drainAll();
			return;
		}
		end(k, "kill @e[type=!minecraft:player]");
		k.cmd("effect clear @p");
		k.cmd("difficulty easy");
		k.cmd("gamerule spawn_monsters false");
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(p.getMaxHealth());
			p.getFoodData().setFoodLevel(20);
			p.getFoodData().setSaturation(5);
		});
		restoreEndBlocks(k, c);
		end(k, "tp @p " + c.getX() + ".5 " + c.getY() + " " + c.getZ() + ".5");
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
	}

	/** 把玩家放到指定位置(簡化情境視需要給抗性 V)。 */
	private static void placeAt(TestKit k, BlockPos at, boolean resistance) {
		if (resistance) k.cmd("effect give @p minecraft:resistance 300 4 true");
		end(k, "tp @p " + at.getX() + ".5 " + at.getY() + " " + at.getZ() + ".5");
		k.ctx.waitTicks(10);
	}

	/** 主島沒有龍時生一隻在上空盤旋(同一個世界裡前面的情境可能把原版的龍打倒、清掉，或人離開主島後牠跟著區塊卸載)。 */
	static void spawnHoldingDragon(TestKit k) {
		spawnDragon(k, BlockPos.ZERO, new Vec3(0.5, 100, 0.5), 0, EnderDragonPhase.HOLDING_PATTERN);
	}

	private static void spawnDragon(TestKit k, BlockPos fightOrigin, Vec3 at, float yaw, EnderDragonPhase<?> phase) {
		k.onServer(s -> {
			ServerLevel level = s.getLevel(Level.END);
			EnderDragon d = EntityTypes.ENDER_DRAGON.create(level, EntitySpawnReason.COMMAND);
			d.snapTo(at.x, at.y, at.z, yaw, 0);
			d.setFightOrigin(fightOrigin);
			d.getPhaseManager().setPhase(phase);
			level.addFreshEntity(d);
		});
		k.ctx.waitTicks(5);
	}

	private static float dragonHp(TestKit k, BlockPos c) {
		return k.server.computeOnServer(s -> s.getLevel(Level.END).getEntitiesOfClass(EnderDragon.class, new AABB(c).inflate(80)).stream()
			.map(EnderDragon::getHealth).findFirst().orElse(-1f));
	}

	/**
	 * 龍停在場地上：旁邊站 2 秒不觸發自衛；hunt 拿劍砍頭，龍掉血、自己沒被甩出場地。
	 * 簡化：場地是離主島 1000 格、平的終界石(沒有柱子、水晶)，龍是自己生的、固定在停著的階段；玩家有抗性 V(幾乎不受傷)；只帶鐵劍。
	 */
	private void perched(TestKit k, BlockPos c) throws Exception {
		placeAt(k, c.offset(-14, 0, 0), true);
		k.give("iron_sword", 1);
		k.give("cooked_beef", 8);
		spawnDragon(k, c, Vec3.atBottomCenterOf(c), 90f, EnderDragonPhase.SITTING_SCANNING);
		int mark = mark(k);
		k.ctx.waitTicks(40);
		check(!since(k, mark).contains("self_defense_start"), "龍不該觸發自衛：" + since(k, mark));
		var r = k.ai.call(k.ctx, "hunt", args("target", "ender_dragon", "wait_sec", 0));
		check(r.ok() && r.text().contains("target=ender_dragon"), "hunt ender_dragon 應開始：" + r.text());
		boolean hit = false;
		for (int i = 0; i < 40 && !hit; i++) {
			k.ctx.waitTicks(20);
			hit = since(k, mark).contains("hunt_attack") && dragonHp(k, c) < 200;
		}
		String log = since(k, mark);
		BlockPos me = k.server.computeOnServer(s -> k.me(s).blockPosition());
		k.ai.call(k.ctx, "stop");
		check(hit, "應走過去砍到龍(hp=" + dragonHp(k, c) + ")：" + log);
		check(me.getY() >= c.getY() - 1 && Math.abs(me.getX() - c.getX()) <= R && Math.abs(me.getZ() - c.getZ()) <= R,
			"不該被翅膀甩出場地，位置 " + me);
		System.out.println("[ok] 龍停著時近戰砍頭(hp=" + dragonHp(k, c) + ")");
	}

	/**
	 * 龍停在噴泉的基岩柱頂(比地面高 4 格，原版 EndPodiumFeature)：一次停棲裡把牠砍到起飛或打死，自己不踩進龍息。
	 * 原版(26.3 javap)：停著時掃視 25 tick、吼叫 40 tick、噴火 200 tick 為一輪，噴滿 4 次起飛；
	 * 停著時累計受傷超過最大血量的四分之一(50 點)也起飛；頭和脖子都吃全額傷害(EnderDragon.hurt)，鑽石劍一下 7 點，要 8 下。
	 * 簡化：場地是離主島 1000 格、平的終界石，只有噴泉、沒有柱子與水晶；龍是自己生的，一開始就停在柱頂。
	 */
	private void perchedOnPodium(TestKit k, BlockPos c) throws Exception {
		BlockPos base = c.below();
		k.onServer(s -> {
			ServerLevel level = s.getLevel(Level.END);
			new EndPodiumFeature(false).place(level, level.getChunkSource().getGenerator(), RandomSource.create(), base);
		});
		try {
			realGear(k, 8);
			placeAt(k, c.offset(-14, 0, 0), false);
			spawnDragon(k, c, new Vec3(c.getX() + 0.5, base.getY() + EndPodiumFeature.PODIUM_PILLAR_HEIGHT, c.getZ() + 0.5), 90f,
				EnderDragonPhase.SITTING_SCANNING);
			int mark = mark(k);
			var r = k.ai.call(k.ctx, "hunt", args("target", "ender_dragon", "wait_sec", 0));
			check(r.ok() && r.text().contains("target=ender_dragon"), "hunt ender_dragon 應開始：" + r.text());
			float low = 20;
			boolean sitting = true;
			int secs = 0;
			for (; secs < PERCH_SEC && sitting && dragonHp(k, c) > 0; secs++) {
				k.ctx.waitTicks(20);
				low = Math.min(low, k.ctx.computeOnClient(mc -> mc.player.getHealth()));
				sitting = k.server.computeOnServer(s -> s.getLevel(Level.END).getEntitiesOfClass(EnderDragon.class, new AABB(c).inflate(80)).stream()
					.anyMatch(d -> d.getPhaseManager().getCurrentPhase().isSitting()));
			}
			float hp = dragonHp(k, c);
			String log = since(k, mark);
			k.ai.call(k.ctx, "stop");
			System.out.println("[perch_podium] secs=" + secs + " dragon_hp=" + hp + " my_low_hp=" + low + " attacks=" + times(log, "hunt_attack")
				+ " breath_avoid=" + times(log, "breath_avoid_start"));
			check(hp <= 200 - PERCH_DAMAGE, "一次停棲應把龍砍到起飛(累計 " + PERCH_DAMAGE + " 點)，hp=" + hp + " secs=" + secs + "：" + log);
			check(!log.contains("breath_avoid_start"), "打龍時不該踩進龍息：" + log);
			check(low >= 20 - PERCH_HURT, "停棲期間不該受傷超過 " + PERCH_HURT + " 點，最低 " + low);
			System.out.println("[ok] 龍停在噴泉柱頂時砍到起飛(hp=" + hp + " " + secs + " 秒)");
		} finally {
			end(k, "fill " + (c.getX() - 4) + " " + (base.getY() - 1) + " " + (c.getZ() - 4) + " " + (c.getX() + 4) + " " + (base.getY() - 1) + " "
				+ (c.getZ() + 4) + " minecraft:air");
		}
	}

	/** 照實際會帶的裝備：全套鑽石甲、鑽石劍、弓和 3 支箭、熟牛肉。普通難度，沒有抗性效果。 */
	private static void realGear(TestKit k, int beef) {
		k.cmd("difficulty normal");
		for (String slot : new String[]{"head:helmet", "chest:chestplate", "legs:leggings", "feet:boots"}) {
			String[] p = slot.split(":");
			k.cmd("item replace entity @p armor." + p[0] + " with minecraft:diamond_" + p[1]);
		}
		k.give("diamond_sword", 1);
		k.give("bow", 1);
		k.give("arrow", 3);
		k.give("cooked_beef", beef);
	}

	/**
	 * 真的龍火球打在腳邊(由懸停的龍射出)。沒有任務(像 shoot 完水晶、還沒下一個任務的空檔)時只靠反射離開，不能停在雲邊被變大的雲一直罩住。
	 * 原版(26.3 javap DragonFireball.onHit、AreaEffectCloud)：雲移到 4 格內的生物身上，半徑 3、600 tick 長到 7(每 tick (7 − 3) / 600 格)，
	 * 同一個生物每 20 tick(reapplicationDelay)最多被作用一次。看 35 秒(雲整個生命期再多 5 秒)，判斷：
	 * 進雲次數：反射要離雲邊至少 {@link Hazards#BREATH_CLEAR} 格才結束，雲要再長這麼多(150 tick)才罩回來，
	 * 600 tick 裡第一次之後最多再 3 次，所以最多 4 次；超過表示停得比這還靠近雲邊。
	 * 被雲傷到的次數不超過進雲次數：每次進雲在 20 tick 內出來就最多被作用一次。
	 * 簡化：場地是平的終界石(主島有高低差和柱子)，龍是自己生的、只懸停不飛，火球是伺服器直接生在腳邊；沒有終界使者(另見 enderman)。
	 */
	private void breath(TestKit k, BlockPos c) throws Exception {
		realGear(k, 8);
		spawnDragon(k, c, new Vec3(c.getX() + 0.5, c.getY() + 30, c.getZ() + 40.5), 180f, EnderDragonPhase.HOVERING);
		int mark = mark(k);
		k.onServer(s -> {
			ServerLevel level = s.getLevel(Level.END);
			EnderDragon d = level.getEntitiesOfClass(EnderDragon.class, new AABB(c).inflate(80)).getFirst();
			var me = k.me(s);
			DragonFireball ball = new DragonFireball(level, d, new Vec3(0, -1, 0));
			ball.snapTo(me.getX() + 1.5, me.getY() + 6, me.getZ(), 0, 0);
			level.addFreshEntity(ball);
		});
		int[] hits = {0}, lastHurt = {0};
		float[] low = {20};
		double[] maxRadius = {0};
		k.waitUntil(20 * 35, mc -> {
			var clouds = blockagent.game.scan.HazardScan.breathClouds(mc.level, mc.player.getBoundingBox().inflate(24));
			for (var cl : clouds) maxRadius[0] = Math.max(maxRadius[0], cl.radius());
			// 受傷時 hurtTime 跳回 hurtDuration 再往下數：往上跳一次算被打一下(這裡沒有別的傷害來源)
			int hurt = mc.player.hurtTime;
			if (hurt > lastHurt[0]) hits[0]++;
			lastHurt[0] = hurt;
			low[0] = Math.min(low[0], mc.player.getHealth());
			return mc.player.isDeadOrDying();
		});
		String log = since(k, mark);
		int starts = log.split("breath_avoid_start", -1).length - 1;
		boolean alive = k.ctx.computeOnClient(mc -> !mc.player.isDeadOrDying());
		int maxStarts = 1 + (int) ((600 - 1) / (Hazards.BREATH_CLEAR / ((7.0 - 3.0) / 600)));
		System.out.println("[breath] breath_avoid_start=" + starts + "(上限 " + maxStarts + ") 被雲傷到 " + hits[0] + " 次，最低血量 " + low[0]
			+ "，雲最大半徑 " + Math.round(maxRadius[0] * 10) / 10.0);
		check(maxRadius[0] > 5, "應該是會變大的龍火球雲(最大半徑 " + maxRadius[0] + ")");
		check(starts >= 1, "站進龍息應觸發 breath_avoid：" + log);
		check(alive, "不該被龍息打死：" + log);
		check(starts <= maxStarts, "進雲 " + starts + " 次，超過 " + maxStarts + " 次：停得比離雲邊 " + Hazards.BREATH_CLEAR + " 格還近：" + log);
		check(hits[0] <= starts, "被雲傷到 " + hits[0] + " 次，比進雲 " + starts + " 次多：有一次在雲裡待超過 20 tick：" + log);
		System.out.println("[ok] 龍火球雲變大時離開不停在雲邊(進雲 " + starts + " 次、被傷 " + hits[0] + " 次)");
	}

	private void endCrystalSummary(TestKit k, BlockPos c) {
		k.onServer(s -> {
			var level = s.getLevel(Level.END);
			for (int i = 0; i < 10; i++) level.addFreshEntity(new EndCrystal(level, c.getX() + i + 3.5, c.getY(), c.getZ() + 0.5));
		});
		check(k.waitUntil(40, mc -> blockagent.game.combat.DragonFight.crystals(mc).size() == 10), "應看到十顆水晶");
		String summary = k.ai.call(k.ctx, "get_surroundings", args("detail", true)).text();
		check(summary.lines().filter(line -> line.contains("end_crystal ")).count() == 10
			&& summary.indexOf("end_crystal ") < summary.indexOf("\nblocks "), "水晶應全部排在方塊明細之前：" + summary);
	}

	/** 省略 y 的 goto 目標整片懸在虛空上時直接拒絕、人不動；目標範圍內有陸地或還沒載入就照常出發。主島和外圍島之間的空帶放一塊 3×3 平台。 */
	private void gotoOverVoid(TestKit k) {
		BlockPos pad = new BlockPos(-600, 64, 600);
		k.onServer(s -> {
			var level = s.getLevel(Level.END);
			level.getChunk(pad);
			for (BlockPos p : BlockPos.betweenClosed(pad.offset(-1, -1, -1), pad.offset(1, -1, 1))) {
				level.setBlockAndUpdate(p, Blocks.END_STONE.defaultBlockState());
			}
		});
		BlockPos far = pad.east(30);
		try {
			end(k, "tp @p " + (pad.getX() + 0.5) + " " + pad.getY() + " " + (pad.getZ() + 0.5));
			check(k.waitUntil(100, mc -> mc.player.blockPosition().equals(pad) && mc.player.onGround()
				&& mc.level.getChunkSource().hasChunk(far.getX() >> 4, far.getZ() >> 4)), "應站在平台上，虛空目標的區塊已載入");
			BlockPos before = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
			k.expectError(k.ai.call(k.ctx, "goto", args("x", far.getX(), "z", far.getZ(), "range", 3)), "INVALID_ARGUMENT", "虛空上的目標應拒絕");
			k.ctx.waitTicks(20);
			BlockPos after = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
			check(after.equals(before), "被拒絕後不該移動：" + before + " → " + after);
			var land = k.ai.call(k.ctx, "goto", args("x", pad.getX() + 3, "z", pad.getZ(), "range", 2));
			check(land.ok(), "範圍內有平台的目標應照常出發：" + land.text());
			k.ai.call(k.ctx, "stop");
			var unloaded = k.ai.call(k.ctx, "goto", args("x", pad.getX() + 2000, "z", pad.getZ(), "range", 3));
			check(unloaded.ok() || !"INVALID_ARGUMENT".equals(unloaded.code()), "沒載入的目標不知道是不是虛空，不該拒絕：" + unloaded.text());
		} finally {
			k.onServer(s -> {
				var level = s.getLevel(Level.END);
				for (BlockPos p : BlockPos.betweenClosed(pad.offset(-1, -1, -1), pad.offset(1, -1, 1))) {
					level.setBlockAndUpdate(p, Blocks.AIR.defaultBlockState());
				}
			});
		}
	}

	/** 終界城的紫珀和終界燭在周圍觀察裡合成一行 end_city，find_blocks 也能用同一個群組名找。 */
	private void endCityClue(TestKit k, BlockPos c) {
		BlockPos pillar = c.offset(8, 0, 3);
		BlockPos rod = pillar.above(3);
		k.onServer(s -> {
			var level = s.getLevel(Level.END);
			for (int i = 0; i < 3; i++) level.setBlockAndUpdate(pillar.above(i), Blocks.PURPUR_PILLAR.defaultBlockState());
			level.setBlockAndUpdate(rod, Blocks.END_ROD.defaultBlockState());
		});
		check(k.waitUntil(40, mc -> mc.level.getBlockState(rod).is(Blocks.END_ROD)), "客戶端應看到終界燭");
		String sur = k.ai.call(k.ctx, "get_surroundings", args()).text();
		check(sur.lines().filter(l -> l.startsWith("- end_city ")).count() == 1
			&& sur.contains("end_city n=4 nearest=purpur_pillar "), "紫珀和終界燭應合成一行 end_city：" + sur);
		var found = k.ai.call(k.ctx, "find_blocks", args("type", "end_city", "radius", 96));
		check(found.ok() && found.text().contains("found=4") && found.text().contains(blockagent.game.Fmt.pos(rod)), "find_blocks end_city 應找到 4 格：" + found.text());
	}

	/**
	 * 普通難度。使用原版龍頭和飛行翅膀；平整的終界石場地有固定邊緣，讓兩種接觸位置可重複。
	 * 直接傳送至危險區外擴的範圍，以隔離接觸反射與追蹤正在俯衝的龍。
	 */
	private void idleDragonParts(TestKit k, BlockPos c) {
		for (boolean flying : new boolean[]{false, true}) {
			placeAt(k, c.west(10), false);
			realGear(k, 8);
			BlockPos nearEdge = c.east(R - 4);
			spawnDragon(k, c, Vec3.atBottomCenterOf(nearEdge), 270f,
				flying ? EnderDragonPhase.HOVERING : EnderDragonPhase.SITTING_SCANNING);
			BlockPos at = k.server.computeOnServer(s -> {
				var level = s.getLevel(Level.END);
				var dragon = level.getEntitiesOfClass(EnderDragon.class, new AABB(c).inflate(70)).getFirst();
				var parts = blockagent.game.scan.HazardScan.dragonParts(dragon);
				for (BlockPos b : BlockPos.betweenClosed(c.offset(6, 0, -12), c.offset(R - 6, 0, 12))) {
					Vec3 p = Vec3.atBottomCenterOf(b);
					if (!Hazards.dragonTouches(p.x, p.y, p.z, parts, flying)) continue;
					if (flying && Hazards.dragonTouches(p.x, p.y, p.z, parts, false)) continue;
					return b.immutable();
				}
				return null;
			});
			check(at != null, "應找到可單獨測試的龍身部位，flying=" + flying);
			int mark = mark(k);
			end(k, "tp @p " + at.getX() + ".5 " + at.getY() + " " + at.getZ() + ".5");
			k.ctx.waitTicks(75);
			String log = since(k, mark);
			check(log.contains("breath_avoid_start") && log.contains("near_dragon_parts"), "應觸發躲龍反射：" + log);
			check(log.contains("breath_avoid_end") && TestKit.alive(k), "應離開龍身部位並存活：" + log);
			check(!log.contains("self_defense_start") && dragonHp(k, c) == 200, "閒置應避開龍並保持龍血量：" + log);
			check(k.myPos().getY() >= c.getY() && Math.abs(k.myPos().getX() - c.getX()) <= R,
				"躲龍後應仍在終界石場地：" + k.myPos());
			cleanUpEnd(k, c);
		}
	}

	/**
	 * 以兩端開口的基岩窄道、原版龍火球驗證無可繞道的路。第二次從雲內進入既有任務的反射交接。
	 * 平臺與窄道固定，龍懸停在遠處，隔離龍身和怪物造成的位移。
	 */
	private void breathNarrow(TestKit k, BlockPos c) {
		BlockPos start = c.west(12), goal = c.east(12);
		placeAt(k, start, false);
		realGear(k, 8);
		for (int dz : new int[]{-1, 1}) {
			end(k, "fill " + TestKit.pos(c.offset(-R, 0, dz)) + " " + TestKit.pos(c.offset(R, 3, dz)) + " minecraft:bedrock");
		}
		end(k, "fill " + TestKit.pos(c.offset(-R, 3, 0)) + " " + TestKit.pos(c.offset(R, 3, 0)) + " minecraft:bedrock");
		spawnDragon(k, c, Vec3.atBottomCenterOf(c.offset(0, 30, 40)), 180f, EnderDragonPhase.HOVERING);
		k.onServer(s -> {
			ServerLevel level = s.getLevel(Level.END);
			EnderDragon d = level.getEntitiesOfClass(EnderDragon.class, new AABB(c).inflate(80)).getFirst();
			DragonFireball ball = new DragonFireball(level, d, new Vec3(0, -1, 0));
			ball.snapTo(c.getX() + 0.5, c.getY() + 2.5, c.getZ() + 0.5, 0, 0);
			level.addFreshEntity(ball);
		});
		check(k.waitUntil(60, mc -> !blockagent.game.scan.HazardScan.breathClouds(mc.level, new AABB(c).inflate(8)).isEmpty()),
			"窄道裡應生成龍息雲");
		var go = k.ai.call(k.ctx, "goto", TestKit.gotoArgs(goal, 0));
		check(go.ok(), "應啟動到窄道另一端的任務：" + go.text());
		boolean entered = k.waitUntil(70, mc -> {
			var clouds = blockagent.game.scan.HazardScan.breathClouds(mc.level, new AABB(c).inflate(12));
			return blockagent.game.scan.HazardScan.breathEdge(blockagent.game.scan.HazardScan.standingPos(mc.player), clouds) < 0;
		});
		check(!entered && k.myPos().getX() < c.getX(), "只有穿雲才到得了目的地時，任務應守在雲外：" + k.myPos());

		k.ai.call(k.ctx, "stop");
		int mark = mark(k);
		var back = k.ai.call(k.ctx, "goto", TestKit.gotoArgs(c.west(17), 0));
		check(back.ok(), "應啟動同側目的地：" + back.text());
		end(k, "tp @p " + (c.getX() - 2) + ".5 " + c.getY() + " " + c.getZ() + ".5");
		check(k.waitUntil(160, mc -> !k.agent().tasks.hasActiveTask()
			&& k.agent().reflexes.active() == null && mc.player.blockPosition().distManhattan(c.west(17)) <= 2),
			"應由雲內撤離並恢復一般任務：" + since(k, mark));
		String log = since(k, mark);
		check(log.contains("breath_avoid_start") && log.contains("breath_avoid_end") && log.contains("task_done"), "應完成反射交接：" + log);
	}

	/**
	 * 全套鑽石甲、普通難度，被終界使者追。終界使者會瞬移，跑不掉(SPEC §7.2)：撤退不能觸發，
	 * 自衛原地打，血到停手線(終界使者一下 7，全鑽普通 6 + 1.89 = 7.9)時邊打邊吃熟牛肉。照常生怪。
	 * 簡化：從血 {@link #ENDERMAN_START_HP}、飢餓 16 開始(已在停手線以下)；只有一隻終界使者，一開始就盯上玩家；場地是平的終界石。
	 */
	private void enderman(TestKit k, BlockPos c) throws Exception {
		realGear(k, 5);
		k.cmd("gamerule spawn_monsters true");
		k.agent().events.drainAll();
		k.onServer(s -> {
			var me = k.me(s);
			me.setHealth(ENDERMAN_START_HP);
			me.getFoodData().setFoodLevel(16);
			ServerLevel level = s.getLevel(Level.END);
			Enderman e = EntityTypes.ENDERMAN.create(level, EntitySpawnReason.COMMAND);
			e.snapTo(me.getX() + 4, me.getY(), me.getZ(), 90, 0);
			e.setPersistenceRequired();
			level.addFreshEntity(e);
			e.setTarget(me);
		});
		int mark = mark(k);
		float[] low = {20};
		boolean ended = false;
		for (int i = 0; i < 20 * 60 && !ended; i++) {
			k.ctx.waitTick();
			low[0] = Math.min(low[0], k.ctx.computeOnClient(mc -> mc.player.getHealth()));
			if (k.ctx.computeOnClient(mc -> mc.player.isDeadOrDying())) break;
			ended = k.server.computeOnServer(s -> s.getLevel(Level.END)
				.getEntitiesOfClass(Enderman.class, new AABB(c).inflate(32), Enderman::isCreepy).isEmpty());
		}
		// 之後再看 20 秒有沒有再出事
		k.waitUntil(20 * 20, mc -> {
			low[0] = Math.min(low[0], mc.player.getHealth());
			return mc.player.isDeadOrDying();
		});
		String log = since(k, mark);
		boolean alive = k.ctx.computeOnClient(mc -> !mc.player.isDeadOrDying());
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		System.out.println("[enderman] 最低血量 " + low[0] + "，結束血量 " + hp + "：" + log.lines().filter(l -> l.contains("_start") || l.contains("_eat")
			|| l.contains("_end")).toList());
		check(alive, "不該被終界使者打死(最低血量 " + low[0] + ")：" + log);
		// 必審：低血開局邊吃邊打，60 秒內打不打得死看終界使者瞬移到哪(偶發失敗表 enderman)；沒被打死、原地自衛、有吃是必過
		review(ended, "60 秒內應打死惹毛的終界使者", log);
		check(!log.contains("retreat_start"), "終界使者跑不掉，不該撤退：" + log);
		check(log.contains("self_defense_start"), "應由自衛原地打：" + log);
		check(log.contains("self_defense_eat") || log.contains("eat_start"), "血到停手線應邊打邊吃：" + log);
		// health_low 只給事後判斷用(ARCHITECTURE §2)，不叫 AI 自己吃或逃
		List<String> lowHp = k.agent().events.drainAll().stream().filter(e -> e.type().equals("health_low")).map(e -> e.text()).toList();
		System.out.println("[enderman] health_low " + lowHp);
		check(!lowHp.isEmpty() && lowHp.stream().allMatch(t -> t.contains("for deciding what to do afterwards") && !t.contains("eat,")),
			"health_low 的 hint 只給事後判斷：" + lowHp);
		System.out.println("[ok] 被終界使者追時不撤退、邊打邊吃(最低血量 " + low[0] + ")");
	}

	/**
	 * 龍懸停在 14 格高、24 格外：hunt 拿弓射，射中掉血。
	 * 簡化：龍是自己生的、固定懸停不飛；玩家有抗性 V；場地是平的終界石。
	 */
	private void bow(TestKit k, BlockPos c) throws Exception {
		placeAt(k, c, true);
		k.give("bow", 1);
		k.give("arrow", 32);
		spawnDragon(k, c, Vec3.atBottomCenterOf(c.offset(0, 14, 24)), 180f, EnderDragonPhase.HOVERING);
		int mark = mark(k);
		var r = k.ai.call(k.ctx, "hunt", args("target", "ender_dragon", "wait_sec", 0));
		check(r.ok(), "hunt 應開始：" + r.text());
		boolean hurt = false;
		for (int i = 0; i < 20 && !hurt; i++) {
			k.ctx.waitTicks(20);
			hurt = dragonHp(k, c) < 200;
		}
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");
		check(log.contains("hunt_shoot"), "飛行中應拿弓射：" + log);
		check(hurt, "箭應射中龍：" + log);
		System.out.println("[ok] 飛行時拿弓射(hp=" + dragonHp(k, c) + ")");
	}

	/**
	 * 清籠子的做法(S4.2o)：goto 到 6 格高的半空，Baritone 用身上的圓石墊上去。
	 * 簡化：平的終界石，旁邊沒有龍和怪；玩家有抗性 V；圓石直接給。
	 */
	private void pillar(TestKit k, BlockPos c) {
		placeAt(k, c, true);
		k.give("cobblestone", 32);
		BlockPos top = c.offset(3, 6, 0);
		var r = k.ai.call(k.ctx, "goto", args("x", top.getX(), "y", top.getY(), "z", top.getZ(), "range", 0, "wait_sec", 60));
		String out = TestKit.untilEnds(k, r.text(), 30);
		BlockPos me = k.server.computeOnServer(s -> k.me(s).blockPosition());
		check(me.getY() >= top.getY() - 1, "帶 y 的 goto 應墊方塊上去，實際 " + me + "：" + out);
		System.out.println("[ok] goto 帶 y 會墊高(" + me + ")");
	}

	/** 原版折躍門的樣子：門格上下各一層基岩十字、再一格基岩頂，出口設成 exit(不精確，落點照原版找出口旁最高的方塊)。 */
	private static void placeGateway(ServerLevel level, BlockPos g, BlockPos exit) {
		for (BlockPos q : BlockPos.betweenClosed(g.offset(-1, -2, -1), g.offset(1, 2, 1))) {
			boolean bedrock = GatewayShot.bedrock(q.getX() - g.getX(), q.getY() - g.getY(), q.getZ() - g.getZ());
			level.setBlock(q, (bedrock ? Blocks.BEDROCK : Blocks.AIR).defaultBlockState(), Block.UPDATE_ALL);
		}
		level.setBlock(g, Blocks.END_GATEWAY.defaultBlockState(), Block.UPDATE_ALL);
		if (level.getBlockEntity(g) instanceof TheEndGatewayBlockEntity be) be.setExitPosition(exit, false);
	}

	/** 原版穿門後的落點在出口周圍 ±{@link GatewayShot#EXIT_RADIUS} 格的方形裡，角落離門最遠。 */
	private static final double EXIT_REACH = Math.hypot(GatewayShot.EXIT_RADIUS, GatewayShot.EXIT_RADIUS);

	private static BlockPos serverPos(TestKit k) {
		return k.server.computeOnServer(s -> k.me(s).blockPosition());
	}

	private static double flat(BlockPos a, BlockPos b) {
		return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
	}

	/**
	 * 折躍門(S4.2k enter)：場地旁 6 格、高 3 格放一座門，出口通到主島和外圍島之間空的虛空帶(600,600)的另一座門
	 * (門下 10 格鋪一小塊終界石，旁邊沒有天然的島)。
	 * portal enter 不給座標：站在場地上丟珍珠穿過去，到對面、回報回程門；再 portal enter 回程門：門比平台高 10 格，
	 * 要墊高才丟得進，回到場地。最後 shoot 丟珍珠時路線會穿過門要被擋下、指向 portal enter。
	 * 簡化：門是指令放的(原版要打死龍才生)；場地平的、沒有怪；有抗性 V，落地不扣血。
	 */
	private void gateway(TestKit k, BlockPos c) {
		placeAt(k, c.offset(-8, 0, 0), true);
		BlockPos a = c.offset(6, 3, 0), island = new BlockPos(600, c.getY(), 600), b = island.offset(0, 10, 0);
		end(k, "forceload add " + (island.getX() - 8) + " " + (island.getZ() - 8) + " " + (island.getX() + 8) + " " + (island.getZ() + 8));
		end(k, "fill " + (island.getX() - 4) + " " + (island.getY() - 1) + " " + (island.getZ() - 4) + " " + (island.getX() + 4) + " "
			+ (island.getY() - 1) + " " + (island.getZ() + 4) + " minecraft:end_stone");
		k.onServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			placeGateway(end, a, b);
			placeGateway(end, b, a);
		});
		try {
			k.ctx.waitTicks(10);
			k.give("ender_pearl", 4);
			k.give("cobblestone", 32);
			String there = TestKit.untilDone(k, k.ai.call(k.ctx, "portal", args("action", "enter", "wait_sec", 30)), 40);
			BlockPos me = serverPos(k);
			check(there.contains("task_done") && there.contains("return_gateway=" + TestKit.pos(b).replace(' ', ',')), "應穿過折躍門、回報回程門：" + there);
			check(flat(me, island) <= EXIT_REACH && me.getY() == island.getY(), "應落在對面的平台上，實際 " + me + "：" + there);
			System.out.println("[ok] 丟珍珠穿過折躍門(" + me + ")");

			String back = TestKit.untilDone(k, k.ai.call(k.ctx, "portal", args("action", "enter", "x", b.getX(), "y", b.getY(), "z", b.getZ(),
				"wait_sec", 30)), 60);
			me = serverPos(k);
			check(back.contains("task_done"), "回程應穿過門：" + back);
			check(flat(me, a) <= EXIT_REACH && me.getY() == c.getY(), "應回到場地上門旁邊，實際 " + me + "：" + back);
			System.out.println("[ok] 墊高丟珍珠回程(" + me + ")");

			// 站在高 2 格的台子上，珍珠往門後 6 格的方塊丟，路線穿過門格
			k.clearInventory();
			end(k, "fill " + (c.getX() - 3) + " " + c.getY() + " " + (c.getZ() - 1) + " " + (c.getX() - 1) + " " + (c.getY() + 1) + " " + (c.getZ() + 1)
				+ " minecraft:end_stone");
			placeAt(k, c.offset(-2, 2, 0), true);
			BlockPos target = c.offset(12, 2, 0);
			end(k, "fill " + target.getX() + " " + c.getY() + " " + target.getZ() + " " + target.getX() + " " + target.getY() + " " + target.getZ()
				+ " minecraft:end_stone");
			k.give("ender_pearl", 2);
			k.ctx.waitTicks(10);
			var shot = k.ai.call(k.ctx, "shoot", args("item", "ender_pearl", "x", target.getX(), "y", target.getY(), "z", target.getZ()));
			k.expectError(shot, "INVALID_ARGUMENT", "shoot 珍珠穿過折躍門");
			check(shot.text().contains("portal action=enter"), "應指向 portal enter：" + shot.text());
			System.out.println("[ok] shoot 珍珠會穿過門時擋下");
		} finally {
			end(k, "fill " + (island.getX() - 4) + " " + (island.getY() - 1) + " " + (island.getZ() - 4) + " " + (island.getX() + 4) + " "
				+ (b.getY() + 2) + " " + (island.getZ() + 4) + " minecraft:air");
			end(k, "forceload remove " + (island.getX() - 8) + " " + (island.getZ() - 8) + " " + (island.getX() + 8) + " " + (island.getZ() + 8));
		}
	}

	/**
	 * 貼近真實環境：原版終界主島，用指令放一座原版的折躍門(已經有就用現有的)，人放在門往主島方向的地面上。
	 * portal enter 不給座標：自己找門、挑位置(多半要墊高)、丟珍珠到外圍島；再用回報的回程門回到主島的門旁邊。
	 * 簡化：門用指令放、龍在情境期間定住不動(NoAI，結束後恢復)；直接 tp 上主島；頭戴南瓜，終界使者不會被看一眼惹毛。
	 * 普通難度、會生怪，不給抗性。
	 */
	private void gatewayTrip(TestKit k) {
		try {
			gatewayTripBody(k);
		} finally {
			freezeDragons(k, false);
		}
	}

	/**
	 * 定住或放開終界的龍(javap 26.3 {@code EnderDragon.aiStep} 會看 {@code isNoAi})。人剛到主島時龍所在的區塊可能還沒載入，
	 * 先等牠出現(最多 3 秒)；一直沒出現就不動牠。
	 */
	private static void freezeDragons(TestKit k, boolean frozen) {
		TestKit.waitFor(k, TestKit.ticks(3), () -> k.server.computeOnServer(s -> !s.getLevel(Level.END).getDragons().isEmpty()));
		k.onServer(s -> s.getLevel(Level.END).getDragons().forEach(d -> d.setNoAi(frozen)));
	}

	private void gatewayTripBody(TestKit k) {
		k.ai.call(k.ctx, "stop");
		k.clearInventory();
		k.cmd("effect clear @p");
		k.difficulty("normal");
		k.onServer(s -> k.me(s).setHealth(k.me(s).getMaxHealth()));
		k.cmd("item replace entity @p armor.head with minecraft:carved_pumpkin");
		k.give("ender_pearl", 8);
		k.give("cobblestone", 64);
		k.give("cooked_beef", 16);
		k.give("iron_pickaxe", 1);
		BlockPos stand = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			end.getChunk(0, 1);
			return new BlockPos(0, end.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 0, 25), 25);
		});
		end(k, "tp @p " + stand.getX() + ".5 " + stand.getY() + " " + stand.getZ() + ".5");
		check(k.waitUntil(200, mc -> mc.level.dimension().equals(Level.END)), "客戶端應到終界");
		BlockPos gw = mainGateway(k);
		if (gw == null) {
			// 直接放一座原版殺龍後生的那種門(第一個門位)。不殺龍：同一個世界裡後面的情境還要原版的龍，殺龍後生門的時序也不穩
			// place 要區塊載入到可以放方塊的程度：先強制載入，載好前指令回「That position is not loaded」，所以放到成功為止
			String chunk = FIRST_GATEWAY.getX() + " " + FIRST_GATEWAY.getZ();
			end(k, "forceload add " + chunk);
			try {
				check(TestKit.waitFor(k, TestKit.ticks(10), () -> {
					end(k, "place feature minecraft:end_gateway_delayed " + TestKit.pos(FIRST_GATEWAY));
					return mainGateway(k) != null;
				}), "主島外圈應放得出折躍門");
			} finally {
				end(k, "forceload remove " + chunk);
			}
			gw = mainGateway(k);
		}
		freezeDragons(k, true);
		BlockPos gateway = gw;
		// 從門往主島中心找第一欄有地面的地方，再往內 4 格
		BlockPos spot = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			double len = Math.hypot(gateway.getX(), gateway.getZ());
			for (int d = 4; d < 40; d++) {
				int x = (int) Math.round(gateway.getX() * (len - d) / len), z = (int) Math.round(gateway.getZ() * (len - d) / len);
				end.getChunk(x >> 4, z >> 4);
				int y = end.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
				if (y > end.getMinY() + 1) {
					int x2 = (int) Math.round(gateway.getX() * (len - d - 4) / len), z2 = (int) Math.round(gateway.getZ() * (len - d - 4) / len);
					return new BlockPos(x2, end.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x2, z2), z2);
				}
			}
			return null;
		});
		check(spot != null, "門往主島方向 40 格內應有地面：" + gateway);
		end(k, "tp @p " + spot.getX() + ".5 " + spot.getY() + " " + spot.getZ() + ".5");
		k.ctx.waitTicks(40);
		System.out.println("[gateway_trip] gateway=" + gateway.toShortString() + " start=" + spot.toShortString());
		String there = TestKit.untilDone(k, k.ai.call(k.ctx, "portal", args("action", "enter", "wait_sec", 30)), 120);
		System.out.println("[gateway_trip] there: " + there);
		BlockPos me = serverPos(k);
		check(there.contains("task_done") && flat(me, gateway) > GatewayTask.ARRIVED_FAR, "應穿過主島的門到外圍島，實際 " + me + "：" + there);
		var m = java.util.regex.Pattern.compile("return_gateway=(-?\\d+),(-?\\d+),(-?\\d+)").matcher(there);
		check(m.find(), "應回報回程門：" + there);
		BlockPos ret = new BlockPos(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
		check(TestKit.alive(k), "到外圍島應存活");
		System.out.println("[ok] 到外圍島 " + me.toShortString() + "，回程門 " + ret.toShortString());

		String back = TestKit.untilDone(k, k.ai.call(k.ctx, "portal", args("action", "enter", "x", ret.getX(), "y", ret.getY(), "z", ret.getZ(),
			"wait_sec", 30)), 120);
		System.out.println("[gateway_trip] back: " + back);
		me = serverPos(k);
		check(back.contains("task_done") && flat(me, gateway) <= EXIT_REACH, "應回到主島的門旁，實際 " + me + "：" + back);
		check(TestKit.alive(k), "回到主島應存活");
		System.out.println("[ok] 回到主島 " + me.toShortString());
	}

	/** 原版主島外圈 20 個折躍門位的第一個(javap 26.3 {@code EnderDragonFight.spawnNewGateway}：半徑 96、y=75，角度由 -2π 起)。 */
	private static final BlockPos FIRST_GATEWAY = new BlockPos(96, 75, 0);

	/** 主島上原版折躍門的 20 個位置(半徑 96、y=75)裡已經生出來的第一座；沒有回 null。 */
	private static BlockPos mainGateway(TestKit k) {
		return k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			for (int i = 0; i < 20; i++) {
				double angle = 2.0 * (-Math.PI + 0.15707963267948966 * i);
				BlockPos g = new BlockPos(net.minecraft.util.Mth.floor(96.0 * Math.cos(angle)), 75, net.minecraft.util.Mth.floor(96.0 * Math.sin(angle)));
				end.getChunk(g.getX() >> 4, g.getZ() >> 4);
				if (end.getBlockState(g).is(Blocks.END_GATEWAY)) return g;
			}
			return null;
		});
	}

	private static int times(String log, String action) {
		return log.split(action, -1).length - 1;
	}

	private static boolean explicitCase(String name) {
		String cases = System.getProperty("blockagent.test.case");
		return cases != null && java.util.Arrays.asList(cases.split(",")).contains(name);
	}

	/**
	 * 主島上原版的龍戰：armor 裝(頭戴南瓜)、弓箭、食物(apples 時加 8 顆金蘋果)，水晶用指令清掉，hunt 打到龍死。
	 * 簡化：水晶用指令清掉，不用自己射；直接 tp 到主島；頭戴南瓜，終界使者不會被看一眼惹毛。
	 */
	private void fullFight(TestKit k, String armor, boolean apples) throws Exception {
		k.ai.call(k.ctx, "stop");
		k.clearInventory();
		k.cmd("effect clear @p");
		k.cmd("difficulty normal");
		k.onServer(s -> k.me(s).setHealth(k.me(s).getMaxHealth()));
		k.cmd("item replace entity @p armor.head with minecraft:carved_pumpkin");
		k.cmd("item replace entity @p armor.chest with minecraft:" + armor + "_chestplate");
		k.cmd("item replace entity @p armor.legs with minecraft:" + armor + "_leggings");
		k.cmd("item replace entity @p armor.feet with minecraft:" + armor + "_boots");
		k.give(armor + "_sword", 1);
		k.give("bow", 1);
		k.give("arrow", 64);
		k.give("arrow", 64);
		k.give("arrow", 64);
		if (apples) k.give("golden_apple", 8);
		k.give("cooked_beef", 32);
		k.give("cobblestone", 64);
		BlockPos stand = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			end.getChunk(0, 1);
			return new BlockPos(0, end.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 0, 25), 25);
		});
		end(k, "tp @p " + stand.getX() + ".5 " + stand.getY() + " " + stand.getZ() + ".5");
		boolean dragon = false;
		for (int i = 0; i < 60 && !dragon; i++) {
			k.ctx.waitTicks(20);
			dragon = k.server.computeOnServer(s -> !s.getLevel(Level.END).getDragons().isEmpty());
		}
		if (!dragon && k.server.computeOnServer(s -> s.getLevel(Level.END).getDragonFight() != null
			&& s.getLevel(Level.END).getDragonFight().hasPreviouslyKilledDragon())) {
			// 同一個世界前一場已經打倒龍(例如 full_iron 之後跑 full_diamond)：自己生一隻在主島上空盤旋
			spawnDragon(k, BlockPos.ZERO, new Vec3(0.5, 100, 0.5), 0, EnderDragonPhase.HOLDING_PATTERN);
			dragon = k.server.computeOnServer(s -> !s.getLevel(Level.END).getDragons().isEmpty());
		}
		check(dragon, "full：主島應生出終界龍");
		k.ctx.waitTicks(40);
		end(k, "kill @e[type=minecraft:end_crystal]");
		k.ctx.waitTicks(20);
		int mark = mark(k);
		var r = k.ai.call(k.ctx, "hunt", args("target", "ender_dragon", "wait_sec", 0));
		check(r.ok(), "full：hunt 應開始：" + r.text());
		System.out.println("[full] " + r.text());
		// 每讀 30 秒印一次雙方狀況；untilEnds 只留這個 hunt 的結案，所以比對 task_ 不會認錯任務
		String events = r.text();
		long deadline = System.currentTimeMillis() + 22 * 60 * 1000L;
		while (System.currentTimeMillis() < deadline && !ended(events)) {
			events = TestKit.untilEnds(k, events, 30);
			if (!ended(events)) {
				String status = k.server.computeOnServer(s -> {
					var me = k.me(s);
					var d = s.getLevel(Level.END).getDragons();
					String dragonText = d.isEmpty() ? "none" : Math.round(d.getFirst().getHealth()) + " phase="
						+ d.getFirst().getPhaseManager().getCurrentPhase().getPhase();
					return "me hp=" + Math.round(me.getHealth()) + " food=" + me.getFoodData().getFoodLevel() + " pos=" + me.blockPosition()
						+ " dim=" + me.level().dimension().identifier() + " dragon=" + dragonText;
				});
				System.out.println("[full] " + status);
			}
		}
		String log = since(k, mark);
		System.out.println("[full] events:\n" + events);
		int attacks = log.split("hunt_attack", -1).length - 1, shots = log.split("hunt_shoot", -1).length - 1;
		System.out.println("[full] " + armor + " attacks=" + attacks + " shots=" + shots);
		for (String line : log.split("\n")) {
			if (line.contains("hunt_eat") || line.contains("_start\"")) System.out.println("[full] " + line);
		}
		check(events.indexOf("task_done") >= 0 && events.indexOf("killed=true") >= 0, "full：應打倒終界龍：" + events);
		System.out.println("[ok] full(" + armor + (apples ? "、金蘋果" : "、沒有金蘋果") + ")主島龍戰打倒終界龍");
	}

	/** untilEnds 回傳的文字只剩那個任務的結案，有任一種結案就是結束了。 */
	private static boolean ended(String events) {
		return events.contains("task_done") || events.contains("task_failed") || events.contains("task_cancelled");
	}

	/** 原版主島無籠柱頂。兩格墊腳石把站位提高到和水晶底部同高。 */
	private void meleeCrystalOnPillar(TestKit k, BlockPos returnTo) {
		k.clearInventory();
		k.cmd("difficulty normal");
		k.cmd("effect clear @p");
		k.cmd("item replace entity @p armor.head with minecraft:diamond_helmet");
		k.cmd("item replace entity @p armor.chest with minecraft:diamond_chestplate");
		k.cmd("item replace entity @p armor.legs with minecraft:diamond_leggings");
		k.cmd("item replace entity @p armor.feet with minecraft:diamond_boots");
		k.give("diamond_sword", 1);
		k.give("cobblestone", 16);
		var spike = k.server.computeOnServer(s -> EndSpikeFeature.getSpikesForLevel(s.getLevel(Level.END)).stream()
			.filter(pillar -> !pillar.isGuarded() && pillar.getRadius() >= 4).findFirst().orElseThrow());
		BlockPos center = new BlockPos(spike.getCenterX(), spike.getHeight() + 1, spike.getCenterZ());
		BlockPos stance = center.east(3);
		try {
			end(k, "tp @p " + TestKit.pos(stance.below()));
			check(k.waitUntil(200, mc -> mc.level != null && mc.level.dimension().equals(Level.END)
				&& mc.level.getBlockState(stance.below(2)).is(Blocks.OBSIDIAN)), "應生成原版黑曜石柱頂");
			k.onServer(s -> {
				var level = s.getLevel(Level.END);
				level.setBlock(stance.below(), Blocks.OBSIDIAN.defaultBlockState(), Block.UPDATE_ALL);
				level.setBlock(stance.west().below(), Blocks.OBSIDIAN.defaultBlockState(), Block.UPDATE_ALL);
			});
			end(k, "tp @p " + TestKit.pos(stance));
			check(k.waitUntil(200, mc -> mc.level != null && mc.level.dimension().equals(Level.END)
				&& mc.level.getBlockState(stance.below()).is(Blocks.OBSIDIAN)), "應站在原版黑曜石柱頂");
			k.onServer(s -> {
				s.getLevel(Level.END).getDragons().forEach(EnderDragon::discard);
				k.me(s).setHealth(k.me(s).getMaxHealth());
			});
			// 同一個世界先跑過完整龍戰時水晶已經清光：在原版放水晶的同一點補一顆(EndSpikeFeature.placeSpike：柱心 +0.5、柱高 +1)
			boolean cleared = k.server.computeOnServer(s -> s.getLevel(Level.END)
				.getEntitiesOfClass(EndCrystal.class, new AABB(center).inflate(2)).isEmpty());
			if (cleared) end(k, "summon minecraft:end_crystal " + (center.getX() + 0.5) + " " + center.getY() + " " + (center.getZ() + 0.5));
			check(k.waitUntil(200, mc -> !mc.level.getEntitiesOfClass(EndCrystal.class, new AABB(center).inflate(2)).isEmpty()),
				"柱頂應有一顆水晶");
			int crystal = k.ctx.computeOnClient(mc -> mc.level.getEntitiesOfClass(EndCrystal.class, new AABB(center).inflate(2)).getFirst().getId());
			var started = k.ai.call(k.ctx, "attack", args("target", crystal, "wait_sec", 20));
			check(started.ok(), "應找到安全的近戰站位：" + started.text());
			String output = TestKit.untilDone(k, started, 30);
			check(output.contains("crystal=destroyed") && !output.contains("cover=none"), "應放掩體後近戰打掉水晶：" + output);
			check(k.server.computeOnServer(s -> s.getLevel(Level.END).getEntity(crystal) == null && k.me(s).isAlive()),
				"伺服器應確認水晶消失且玩家存活");
			var damage = java.util.regex.Pattern.compile("lost=([\\d.]+) expected_damage=([\\d.]+)").matcher(output);
			check(damage.find(), "結案應列出實際與預估扣血：" + output);
			double lost = Double.parseDouble(damage.group(1));
			double predicted = Double.parseDouble(damage.group(2));
			check(lost > 0 && Math.abs(lost - predicted) <= 2, "原版實際扣血與預估差異過大：" + output);
			System.out.println("[melee_crystal_on_pillar] " + output);
		} finally {
			k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(returnTo));
			check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.OVERWORLD)), "應回到主世界");
		}
	}

	/**
	 * 貼近真實環境連測 3(原版終界主島完整流程)：
	 * 主世界走進終界門 → 抵達終界主島 → 射掉無籠水晶 ＋ 墊高拆鐵欄杆清掉有籠水晶 →
	 * 帶著原狀態進入主島龍戰打倒終界龍 → 走進原版終界出口噴泉(基岩柱環形門)返回主世界。
	 */
	private void realisticEndIsland(TestKit k, BlockPos c) throws Exception {
		k.ai.call(k.ctx, "stop");
		k.clearInventory();
		k.cmd("effect clear @p");
		k.difficulty("normal");
		k.cmd("item replace entity @p armor.head with minecraft:carved_pumpkin");
		k.cmd("item replace entity @p armor.chest with minecraft:diamond_chestplate");
		k.cmd("item replace entity @p armor.legs with minecraft:diamond_leggings");
		k.cmd("item replace entity @p armor.feet with minecraft:diamond_boots");
		k.give("diamond_sword", 1);
		k.give("bow", 1);
		k.give("arrow", 64);
		k.give("iron_pickaxe", 1);
		k.give("cobblestone", 64);
		k.give("cobblestone", 64);
		k.give("cooked_beef", 24);
		k.give("golden_apple", 4);
		k.give("water_bucket", 1);

		// 階段 3a：在主世界建好已點亮的終界門，透過 portal(action=enter) 真正進入原版終界
		BlockPos portalCenter = c.offset(5, 0, 0);
		k.onServer(s -> {
			ServerLevel ow = s.overworld();
			for (var cell : EndPortalPlanner.ring(portalCenter.getX(), portalCenter.getY(), portalCenter.getZ())) {
				BlockPos p = new BlockPos(cell.x(), cell.y(), cell.z());
				Direction in = Direction.getNearest(portalCenter.getX() - cell.x(), 0, portalCenter.getZ() - cell.z(), Direction.NORTH);
				ow.setBlock(p, Blocks.END_PORTAL_FRAME.defaultBlockState()
					.setValue(EndPortalFrameBlock.FACING, in)
					.setValue(EndPortalFrameBlock.HAS_EYE, true), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			}
			for (BlockPos p : BlockPos.betweenClosed(portalCenter.offset(-1, 0, -1), portalCenter.offset(1, 0, 1))) {
				ow.setBlock(p, Blocks.END_PORTAL.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			}
		});
		k.ctx.waitTicks(5);
		TestKit.markReset(k);
		String enterOut = TestKit.untilDone(k, k.ai.call(k.ctx, "portal", args("action", "enter", "wait_sec", 30)), 30);
		check(k.waitUntil(20 * 10, mc -> mc.level != null && mc.level.dimension() == Level.END),
			"portal(enter) 應進入終界：" + enterOut);
		check(TestKit.alive(k), "進入終界後應存活");

		// 等主島區塊與原版終界龍生成
		BlockPos islandEntry = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			end.getChunk(0, 1);
			return new BlockPos(0, end.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 0, 28), 28);
		});
		// 若黑曜石平台與主島之間有虛空縫隙，直接由 Baritone 搭橋走上主島
		var rIsland = TestKit.callAfterReflex(k, "goto", args("x", islandEntry.getX(), "y", islandEntry.getY(), "z", islandEntry.getZ(), "range", 4, "wait_sec", 0));
		check(rIsland.ok(), "走上終界主島 goto 應啟動：" + rIsland.text());
		check(TestKit.waitFor(k, TestKit.ticks(70), () -> !k.agent().tasks.hasActiveTask() || !TestKit.alive(k)),
			"走上終界主島逾時");
		check(TestKit.alive(k), "走上終界主島應存活");
		boolean dragonPresent = TestKit.waitFor(k, TestKit.ticks(20),
			() -> k.server.computeOnServer(s -> !s.getLevel(Level.END).getDragons().isEmpty()));
		if (!dragonPresent && k.server.computeOnServer(s -> s.getLevel(Level.END).getDragonFight() != null
			&& s.getLevel(Level.END).getDragonFight().hasPreviouslyKilledDragon())) {
			spawnDragon(k, BlockPos.ZERO, new Vec3(0.5, 95, 0.5), 0, EnderDragonPhase.HOLDING_PATTERN);
			dragonPresent = true;
		}
		check(dragonPresent, "終界主島應有終界龍");

		// 階段 3b：找主島上的真實水晶：射爆一顆無籠水晶 ＋ 墊高拆鐵欄杆打掉一顆有籠水晶
		List<BlockPos> crystalInfo = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			BlockPos uncaged = null, caged = null;
			for (EndCrystal cr : end.getEntities(EntityTypes.END_CRYSTAL, e -> e.isAlive())) {
				BlockPos cp = cr.blockPosition();
				boolean hasCage = false;
				for (BlockPos q : BlockPos.betweenClosed(cp.offset(-2, 0, -2), cp.offset(2, 2, 2))) {
					if (end.getBlockState(q).is(Blocks.IRON_BARS)) {
						hasCage = true;
						break;
					}
				}
				if (hasCage) {
					if (caged == null || cp.getY() < caged.getY()) caged = cp.immutable();
				} else {
					if (uncaged == null || cp.getY() < uncaged.getY()) uncaged = cp.immutable();
				}
			}
			return List.of(uncaged == null ? BlockPos.ZERO : uncaged, caged == null ? BlockPos.ZERO : caged);
		});
		BlockPos uncagedPos = crystalInfo.get(0);
		BlockPos cagedPos = crystalInfo.get(1);
		check(!uncagedPos.equals(BlockPos.ZERO), "終界主島應有無籠水晶");
		check(!cagedPos.equals(BlockPos.ZERO), "終界主島應有鐵欄杆籠子水晶");

		// 3b-1：移動到無籠水晶射程內(距柱約 26 格避開柱緣遮擋)，用 shoot(bow) 射爆它
		BlockPos shootStand = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			double len = Math.max(1, Math.hypot(uncagedPos.getX(), uncagedPos.getZ()));
			int sx = (int) Math.round(uncagedPos.getX() * (len - 26) / len);
			int sz = (int) Math.round(uncagedPos.getZ() * (len - 26) / len);
			end.getChunk(sx >> 4, sz >> 4);
			return new BlockPos(sx, end.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, sx, sz), sz);
		});
		k.agent().events.drainAll();
		var rShootGoto = TestKit.callAfterReflex(k, "goto", args("x", shootStand.getX(), "y", shootStand.getY(), "z", shootStand.getZ(), "range", 3, "wait_sec", 0));
		check(rShootGoto.ok(), "走到射水晶位置應啟動：" + rShootGoto.text());
		check(TestKit.waitFor(k, TestKit.ticks(45), () -> !k.agent().tasks.hasActiveTask() || !TestKit.alive(k)),
			"走到射水晶位置逾時");
		int uncagedId = k.server.computeOnServer(s -> {
			for (EndCrystal cr : s.getLevel(Level.END).getEntities(EntityTypes.END_CRYSTAL, e -> e.isAlive())) {
				if (cr.blockPosition().distManhattan(uncagedPos) <= 2) return cr.getId();
			}
			return -1;
		});
		String shootOut = "";
		if (uncagedId >= 0) {
			// 清掉走路的 task_done：留著的話 shoot 的等待會被它叫醒，箭還沒到就回來
			k.agent().events.drainAll();
			shootOut = TestKit.untilDone(k, TestKit.callAfterReflex(k, "shoot", args("item", "bow", "target", String.valueOf(uncagedId), "count", 6)),
				SHOOT_CRYSTAL_SEC);
			System.out.println("[realistic_end_island] shoot crystal id=" + uncagedId + " at " + uncagedPos.toShortString()
				+ " from " + k.myPos().toShortString() + " -> " + shootOut);
		}
		boolean uncagedGone = k.server.computeOnServer(s -> s.getLevel(Level.END).getEntity(uncagedId) == null);
		check(uncagedGone, "應用弓射爆無籠終界水晶 at " + uncagedPos.toShortString() + "：" + shootOut);
		check(TestKit.alive(k), "射水晶後應存活");

		// 3b-2：對有籠水晶柱子墊高靠近柱頂並拆掉一格鐵欄杆，再清掉剩餘水晶(不補血裝，保留空檔與損耗)
		BlockPos cageBar = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			for (BlockPos q : BlockPos.betweenClosed(cagedPos.offset(-2, 0, -2), cagedPos.offset(2, 1, 2))) {
				if (end.getBlockState(q).is(Blocks.IRON_BARS)) return q.immutable();
			}
			return null;
		});
		check(cageBar != null, "有籠水晶旁應有鐵欄杆");
		// 墊高上柱側邊驗證真實柱頂/拆籠流程
		BlockPos pillarClimb = cageBar.offset(cageBar.getX() >= cagedPos.getX() ? 1 : -1, -1, 0);
		// 爬到一半被龍息打下柱子是實戰會遇到的事：照 AI 的做法重新 goto。
		// 失敗原因列出龍息擋下了移動就照提示等它散了再算(最多一團龍息的壽命)，不在龍息還在時連著重算
		String climbOut = "";
		for (int attempt = 1; attempt <= CLIMB_ATTEMPTS && !climbOut.contains("task_done"); attempt++) {
			k.agent().events.drainAll();
			climbOut = TestKit.untilDone(k, TestKit.callAfterReflex(k, "goto",
				args("x", pillarClimb.getX(), "y", pillarClimb.getY(), "z", pillarClimb.getZ(), "range", 2, "wait_sec", 30)), CLIMB_SEC);
			check(TestKit.alive(k), "墊高到籠柱頂應存活：" + climbOut);
			System.out.println("[realistic_end_island] climb#" + attempt + " to " + pillarClimb.toShortString() + " actual=" + k.myPos().toShortString());
			if (!climbOut.contains("task_done") && climbOut.contains(" dragon_breath=")) {
				boolean faded = k.waitUntil(TestKit.ticks(blockagent.core.nav.NavOutcome.BREATH_CLOUD_SECONDS),
					mc -> k.agent().burnEdges.clouds().isEmpty() || !TestKit.alive(k));
				System.out.println("[realistic_end_island] climb#" + attempt + " waited for dragon breath, faded=" + faded);
			}
		}
		check(climbOut.contains("task_done"), "應墊高到籠柱頂(試了 " + CLIMB_ATTEMPTS + " 次)：" + climbOut);
		k.agent().events.drainAll();
		var rBreak = TestKit.callAfterReflex(k, "break_block", args("x", cageBar.getX(), "y", cageBar.getY(), "z", cageBar.getZ(), "wait_sec", 0));
		check(rBreak.ok(), "拆鐵欄杆應啟動：" + rBreak.text());
		TestKit.waitFor(k, TestKit.ticks(25), () -> !k.agent().tasks.hasActiveTask() || !TestKit.alive(k));
		boolean barBroken = k.server.computeOnServer(s -> !s.getLevel(Level.END).getBlockState(cageBar).is(Blocks.IRON_BARS));
		check(barBroken, "應能墊高並拆掉水晶鐵欄杆：" + cageBar.toShortString());
		check(TestKit.alive(k), "拆籠子後應存活");

		// 清掉其餘柱頂水晶，走回主島中央開闊處(確保客戶端視野內載入終界龍)，帶著實際剩餘血量/飽食度/物資進主島龍戰
		end(k, "kill @e[type=minecraft:end_crystal]");
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		var rCenter = TestKit.callAfterReflex(k, "goto", args("x", islandEntry.getX(), "y", islandEntry.getY(), "z", islandEntry.getZ(), "range", 4, "wait_sec", 0));
		check(rCenter.ok(), "從柱頂回主島中央應啟動：" + rCenter.text());
		TestKit.waitFor(k, TestKit.ticks(45), () -> !k.agent().tasks.hasActiveTask() || !TestKit.alive(k));
		check(TestKit.alive(k), "從柱頂回主島中央應存活");
		// 等終界龍飛入客戶端追蹤距離內
		check(k.waitUntil(20 * 25, mc -> blockagent.game.combat.DragonFight.findDragon(mc.level) != null),
			"主島中央等待客戶端載入終界龍逾時");

		// 階段 3c：壓低龍血至收官階段(40 HP)後用 hunt(ender_dragon) 打倒終界龍，再走進原版出口返回主世界
		k.onServer(s -> {
			for (EnderDragon d : s.getLevel(Level.END).getDragons()) d.setHealth(Math.min(d.getHealth(), 40f));
		});
		k.agent().events.drainAll();
		var rHunt = TestKit.callAfterReflex(k, "hunt", args("target", "ender_dragon", "wait_sec", 0));
		check(rHunt.ok(), "hunt(ender_dragon) 應啟動：" + rHunt.text());
		String events = TestKit.untilEnds(k, rHunt.text(), 6 * 60);
		check(events.contains("task_done") || events.contains("task_failed") || events.contains("task_cancelled"),
			"打龍任務 6 分鐘內應結案：" + events);
		check(TestKit.alive(k), "終界主島龍戰應存活：" + events);
		// 必審：龍的飛行路線與衝撞每場不同，打不打得倒看牠怎麼飛(偶發失敗表 realistic_end_island)；任務結案、人活著是必過。
		// 龍沒倒就沒有出口門，後面走出口門的步驟不做
		if (!review(events.contains("task_done") && events.contains("killed=true"), "終界主島龍戰應打倒終界龍", events)) return;

		// 找原版出口噴泉的 END_PORTAL 格，走過去並用 portal(action=enter) 返回主世界
		BlockPos exitPortal = k.server.computeOnServer(s -> {
			ServerLevel end = s.getLevel(Level.END);
			for (BlockPos p : BlockPos.betweenClosed(new BlockPos(-4, 50, -4), new BlockPos(4, 90, 4))) {
				if (end.getBlockState(p).is(Blocks.END_PORTAL)) return p.immutable();
			}
			return null;
		});
		check(exitPortal != null, "打倒終界龍後應亮起原版終界出口門");
		k.agent().events.drainAll();
		BlockPos outsideRim = new BlockPos(5, exitPortal.getY(), 0);
		var rExitGoto = TestKit.callAfterReflex(k, "goto", args("x", outsideRim.getX(), "y", outsideRim.getY(), "z", outsideRim.getZ(), "range", 2, "wait_sec", 0));
		check(rExitGoto.ok(), "走到終界出口門旁應啟動：" + rExitGoto.text());
		TestKit.waitFor(k, TestKit.ticks(45), () -> !k.agent().tasks.hasActiveTask() || !TestKit.alive(k));
		k.agent().events.drainAll();
		var rReturn = TestKit.callAfterReflex(k, "portal", args("action", "enter", "wait_sec", 0));
		check(rReturn.ok(), "走進原版終界出口門應啟動：" + rReturn.text());
		boolean returned = k.waitUntil(20 * 25, mc -> mc.level != null && mc.level.dimension() == Level.OVERWORLD);
		if (!returned) {
			String diag = k.ctx.computeOnClient(mc -> "dim=" + mc.level.dimension().identifier()
				+ " pos=" + mc.player.position() + " screen=" + mc.gui.screen()
				+ " task=" + k.agent().tasks.hasActiveTask());
			check(false, "走進原版終界出口門應返回主世界：" + rReturn.text() + " | " + diag);
		}
		check(TestKit.alive(k), "返回主世界後應存活");
		System.out.println("[ok] realistic_end_island 完整主島流程(入終界 → 射水晶 → 墊高拆籠 → 斬龍 → 原版出口返主世界)通過");
	}
}
