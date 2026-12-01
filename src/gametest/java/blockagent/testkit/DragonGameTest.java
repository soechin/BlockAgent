package blockagent.testkit;

import blockagent.core.Hazards;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.projectile.hurtingprojectile.DragonFireball;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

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
	private static final BlockPos CENTER = new BlockPos(1000, 64, 1000);
	/** 這個世界的終界場地鋪好了沒(換世界時重來)。 */
	private boolean endReady;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		TestKit.Suite suite = new TestKit.Suite(ctx, "DragonGameTest");
		try (var arena = suite.arena(k -> {
			endReady = false;
			k.cmd("difficulty easy");
			k.cmd("gamerule mob_griefing false");
			k.start();
			return CENTER;
		})) {
			// 主世界 hunt 龍被拒。簡化：只看工具的回應
			arena.test("hunt_outside_end", (k, c) -> {
				k.give("iron_sword", 1);
				k.expectError(k.ai.call(k.ctx, "hunt", args("target", "ender_dragon")), "INVALID_ARGUMENT", "不在終界不打龍");
			});
			arena.test("perch", (k, c) -> {
				inEnd(k, c);
				perched(k, c);
			});
			arena.test("breath", (k, c) -> {
				inEnd(k, c);
				breath(k, c);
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
		end(k, "fill " + (c.getX() - R) + " " + (c.getY() - 1) + " " + (c.getZ() - R) + " " + (c.getX() + R) + " " + (c.getY() - 1) + " "
			+ (c.getZ() + R) + " minecraft:end_stone");
		// fill 一次最多 32768 格：上面的空氣分兩層清
		for (int y = c.getY(); y <= c.getY() + 20; y += 10) {
			end(k, "fill " + (c.getX() - R) + " " + y + " " + (c.getZ() - R) + " " + (c.getX() + R) + " " + (y + 9) + " " + (c.getZ() + R)
				+ " minecraft:air");
		}
		end(k, "tp @p " + TestKit.pos(c));
		check(k.waitUntil(200, mc -> mc.level.dimension().equals(Level.END)), "客戶端應到終界");
		k.ctx.waitTicks(20);
	}

	private static void reset(TestKit k, BlockPos at) {
		k.ai.call(k.ctx, "stop");
		end(k, "kill @e[type=!minecraft:player]");
		k.clearInventory();
		k.onServer(s -> k.me(s).setHealth(k.me(s).getMaxHealth()));
		k.cmd("effect give @p minecraft:resistance 300 4 true");
		end(k, "tp @p " + at.getX() + ".5 " + at.getY() + " " + at.getZ() + ".5");
		k.ctx.waitTicks(10);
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
		reset(k, c.offset(-14, 0, 0));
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

	/** 照實際會帶的裝備：全套鑽石甲、鑽石劍、弓和 3 支箭、熟牛肉。普通難度，沒有抗性效果。 */
	private static void realGear(TestKit k, int beef) {
		k.cmd("effect clear @p");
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
		reset(k, c);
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
			var clouds = blockagent.game.HazardScan.breathClouds(mc.level, mc.player.getBoundingBox().inflate(24));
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

	/**
	 * 全套鑽石甲、普通難度，被終界使者追。終界使者會瞬移，跑不掉(ARCHITECTURE §5.2)：撤退不能觸發，
	 * 自衛原地打，血到停手線(終界使者一下 7，全鑽普通 6 + 1.89 = 7.9)時邊打邊吃熟牛肉。照常生怪。
	 * 簡化：從血 9、飢餓 16 開始，省掉先被打到這裡的時間；只有一隻終界使者，一開始就盯上玩家；場地是平的終界石。
	 */
	private void enderman(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		realGear(k, 5);
		k.cmd("gamerule spawn_monsters true");
		k.onServer(s -> {
			var me = k.me(s);
			me.setHealth(9);
			me.getFoodData().setFoodLevel(16);
			ServerLevel level = s.getLevel(Level.END);
			Enderman e = EntityTypes.ENDERMAN.create(level, EntitySpawnReason.COMMAND);
			e.snapTo(me.getX() + 4, me.getY(), me.getZ(), 90, 0);
			e.setPersistenceRequired();
			level.addFreshEntity(e);
			e.setTarget(me);
		});
		k.agent().events.drainAll();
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
		k.cmd("gamerule spawn_monsters false");
		end(k, "kill @e[type=minecraft:enderman]");
		System.out.println("[enderman] 最低血量 " + low[0] + "，結束血量 " + hp + "：" + log.lines().filter(l -> l.contains("_start") || l.contains("_eat")
			|| l.contains("_end")).toList());
		check(alive, "不該被終界使者打死(最低血量 " + low[0] + ")：" + log);
		check(ended, "60 秒內應打死惹毛的終界使者：" + log);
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
		reset(k, c);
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
		reset(k, c);
		k.give("cobblestone", 32);
		BlockPos top = c.offset(3, 6, 0);
		var r = k.ai.call(k.ctx, "goto", args("x", top.getX(), "y", top.getY(), "z", top.getZ(), "range", 0, "wait_sec", 60));
		String out = r.text().contains("WAIT task_running") ? r.text() + "\n" + k.eventsUntil("task_", 30) : r.text();
		BlockPos me = k.server.computeOnServer(s -> k.me(s).blockPosition());
		check(me.getY() >= top.getY() - 1, "帶 y 的 goto 應墊方塊上去，實際 " + me + "：" + out);
		System.out.println("[ok] goto 帶 y 會墊高(" + me + ")");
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
		StringBuilder events = new StringBuilder();
		long deadline = System.currentTimeMillis() + 22 * 60 * 1000L;
		long nextReport = 0;
		while (System.currentTimeMillis() < deadline) {
			events.append(k.ai.call(k.ctx, "wait_events", args("max_wait_sec", 5)).text()).append('\n');
			if (events.indexOf("task_done") >= 0 || events.indexOf("task_failed") >= 0 || events.indexOf("task_cancelled") >= 0) break;
			if (System.currentTimeMillis() >= nextReport) {
				nextReport = System.currentTimeMillis() + 30_000;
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

	private static int mark(TestKit k) throws Exception {
		return Files.readAllLines(k.agent().log.file()).size();
	}

	private static String since(TestKit k, int mark) {
		try {
			List<String> lines = Files.readAllLines(k.agent().log.file());
			return String.join("\n", lines.subList(Math.min(mark, lines.size()), lines.size())).replace("\\u003d", "=");
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}
}
