package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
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
 * T22：終界龍戰(docs/SPEC.md S4.2o)。主世界 hunt ender_dragon 回 INVALID_ARGUMENT；之後在終界 1000,1000
 * (離主島 0,0 夠遠，原版的龍戰不會開始)鋪一片終界石，自己生成龍、把 fightOrigin 設在場地中心：
 * 停在場地上(SITTING_SCANNING)時拿劍走過去砍頭、沒被翅膀甩出場地，而且龍在旁邊時不觸發自衛；
 * 真的龍火球打在腳邊、雲會變大時，breath_avoid 不停在雲邊被反覆罩住(R44)；全套鑽石甲、普通難度被終界使者追時不撤退，
 * 原地打、邊打邊吃(R45)；龍懸停在半空(HOVERING，不是停著的階段，箭打得痛)時拿弓射；
 * 清籠子的前提：帶 y 的 goto 會墊方塊往上。
 * full(只在 -PtestCase=full 時跑)：到主島跟原版的龍打一整場(水晶先用指令清掉)，打到龍死、回報出口門；
 * full_iron 一樣，但穿鐵裝、只帶牛排不帶金蘋果；full_diamond 穿鑽石裝、只帶牛排。
 * 只跑這個：{@code ./gradlew runClientGameTest -PtestOnly=DragonGameTest}(-PtestCase=perch,breath,enderman,void_edge,bow,pillar 只跑其中幾個)
 */
@SuppressWarnings("UnstableApiUsage")
public class DragonGameTest implements FabricClientGameTest {
	private static final int R = 24;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		if (TestKit.skip("DragonGameTest")) return;
		try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
			TestKit k = new TestKit(ctx, sp);
			k.cmd("difficulty easy");
			k.cmd("gamerule mob_griefing false");
			k.start();
			k.give("iron_sword", 1);
			k.expectError(k.ai.call(k.ctx, "hunt", args("target", "ender_dragon")), "INVALID_ARGUMENT", "T22 不在終界不打龍");
			BlockPos c = new BlockPos(1000, 64, 1000);
			endArena(k, c);
			if (TestKit.runCase("perch")) perched(k, c);
			if (TestKit.runCase("breath")) breath(k, c);
			if (TestKit.runCase("enderman")) enderman(k, c);
			if (TestKit.runCase("void_edge")) voidEdge(k, c);
			if (TestKit.runCase("bow")) bow(k, c);
			if (TestKit.runCase("pillar")) pillar(k, c);
			// 完整龍戰要十幾分鐘：只在 -PtestCase 明講 full 時才跑
			if (explicitCase("full")) fullFight(k, "diamond", true);
			if (explicitCase("full_iron")) fullFight(k, "iron", false);
			if (explicitCase("full_diamond")) fullFight(k, "diamond", false);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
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
		check(k.waitUntil(200, mc -> mc.level.dimension().equals(Level.END)), "T22 客戶端應到終界");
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

	/** 龍停在場地上：旁邊站 2 秒不觸發自衛；hunt 拿劍砍頭，龍掉血、自己沒被甩出場地。 */
	private void perched(TestKit k, BlockPos c) throws Exception {
		reset(k, c.offset(-14, 0, 0));
		k.give("iron_sword", 1);
		k.give("cooked_beef", 8);
		spawnDragon(k, c, Vec3.atBottomCenterOf(c), 90f, EnderDragonPhase.SITTING_SCANNING);
		int mark = mark(k);
		k.ctx.waitTicks(40);
		check(!since(k, mark).contains("self_defense_start"), "T22 龍不該觸發自衛：" + since(k, mark));
		var r = k.ai.call(k.ctx, "hunt", args("target", "ender_dragon", "wait_sec", 0));
		check(r.ok() && r.text().contains("target=ender_dragon"), "T22 hunt ender_dragon 應開始：" + r.text());
		boolean hit = false;
		for (int i = 0; i < 40 && !hit; i++) {
			k.ctx.waitTicks(20);
			hit = since(k, mark).contains("hunt_attack") && dragonHp(k, c) < 200;
		}
		String log = since(k, mark);
		BlockPos me = k.server.computeOnServer(s -> k.me(s).blockPosition());
		k.ai.call(k.ctx, "stop");
		check(hit, "T22 應走過去砍到龍(hp=" + dragonHp(k, c) + ")：" + log);
		check(me.getY() >= c.getY() - 1 && Math.abs(me.getX() - c.getX()) <= R && Math.abs(me.getZ() - c.getZ()) <= R,
			"T22 不該被翅膀甩出場地，位置 " + me);
		System.out.println("[ok] T22 龍停著時近戰砍頭(hp=" + dragonHp(k, c) + ")");
	}

	/** 照實際會帶的裝備：全套鑽石甲、鑽石劍、弓和 3 支箭、熟牛肉(R47：試玩時箭 0–3 支、只有熟牛肉)。普通難度，沒有抗性效果。 */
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
	 * R44：真的龍火球打在腳邊(由懸停的龍射出)，雲從半徑 3 變大到 7(600 tick)。沒有任務(像 shoot 完水晶、還沒下一個任務的空檔)時只靠反射：
	 * 離開時要走到離雲邊 1.5 格以外才停，不能停在雲邊被變大的雲一直罩住。看 35 秒(雲整個生命期)：
	 * 試玩時 5 秒內進出雲 10 次以上；照 ARCHITECTURE §4.2，離邊 1.5 格約 11 秒後才會被追上，所以整段最多重新碰到幾次。
	 * 簡化：場地是平的終界石(主島有高低差和柱子)，龍只懸停不飛；沒有終界使者(另見 enderman)。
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
		int[] inside = {0};
		float[] low = {20};
		double[] maxRadius = {0};
		k.waitUntil(20 * 35, mc -> {
			var clouds = blockagent.game.HazardScan.breathClouds(mc.level, mc.player.getBoundingBox().inflate(24));
			for (var cl : clouds) maxRadius[0] = Math.max(maxRadius[0], cl.radius());
			if (blockagent.game.HazardScan.breathEdge(blockagent.game.HazardScan.standingPos(mc.player), clouds) < 0) inside[0]++;
			low[0] = Math.min(low[0], mc.player.getHealth());
			return mc.player.isDeadOrDying();
		});
		String log = since(k, mark);
		int starts = log.split("breath_avoid_start", -1).length - 1;
		boolean alive = k.ctx.computeOnClient(mc -> !mc.player.isDeadOrDying());
		System.out.println("[R44] breath_avoid_start=" + starts + " 在雲裡 " + inside[0] + " tick，最低血量 " + low[0] + "，雲最大半徑 "
			+ Math.round(maxRadius[0] * 10) / 10.0);
		check(maxRadius[0] > 5, "R44 應該是會變大的龍火球雲(最大半徑 " + maxRadius[0] + ")");
		check(starts >= 1, "R44 站進龍息應觸發 breath_avoid：" + log);
		check(alive, "R44 不該被龍息打死：" + log);
		check(starts <= 4, "R44 35 秒內 breath_avoid 觸發 " + starts + " 次：停在雲邊被變大的雲反覆罩住：" + log);
		check(inside[0] <= 20 * starts, "R44 每次碰到雲應在 1 秒內離開(在雲裡共 " + inside[0] + " tick)：" + log);
		System.out.println("[ok] R44 真的龍火球雲變大時 breath_avoid 不停在雲邊(觸發 " + starts + " 次)");
	}

	/**
	 * R45：全套鑽石甲、普通難度，被終界使者追。終界使者會瞬移，跑不掉(ARCHITECTURE §5.2)：撤退不能觸發，
	 * 自衛原地打，血到停手線(終界使者一下 7，全鑽普通 6 + 1.89 = 7.9)時邊打邊吃熟牛肉。照常生怪。
	 * 簡化：從血 9、飢餓 16 開始(試玩時撤退開始時血 7)，省掉先被打到這裡的時間；場地是平的終界石。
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
		// 之後再看 20 秒有沒有再出事(R47)
		k.waitUntil(20 * 20, mc -> {
			low[0] = Math.min(low[0], mc.player.getHealth());
			return mc.player.isDeadOrDying();
		});
		String log = since(k, mark);
		boolean alive = k.ctx.computeOnClient(mc -> !mc.player.isDeadOrDying());
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.cmd("gamerule spawn_monsters false");
		end(k, "kill @e[type=minecraft:enderman]");
		System.out.println("[R45] 最低血量 " + low[0] + "，結束血量 " + hp + "：" + log.lines().filter(l -> l.contains("_start") || l.contains("_eat")
			|| l.contains("_end")).toList());
		check(alive, "R45 不該被終界使者打死(最低血量 " + low[0] + ")：" + log);
		check(ended, "R45 60 秒內應打死惹毛的終界使者：" + log);
		check(!log.contains("retreat_start"), "R45 終界使者跑不掉，不該撤退：" + log);
		check(log.contains("self_defense_start"), "R45 應由自衛原地打：" + log);
		check(log.contains("self_defense_eat") || log.contains("eat_start"), "R45 血到停手線應邊打邊吃：" + log);
		// health_low 只給事後判斷用(ARCHITECTURE §2)，不叫 AI 自己吃或逃
		List<String> lowHp = k.agent().events.drainAll().stream().filter(e -> e.type().equals("health_low")).map(e -> e.text()).toList();
		System.out.println("[R45] health_low " + lowHp);
		check(!lowHp.isEmpty() && lowHp.stream().allMatch(t -> t.contains("for deciding what to do afterwards") && !t.contains("eat,")),
			"R45 health_low 的 hint 只給事後判斷：" + lowHp);
		System.out.println("[ok] R45 被終界使者追時不撤退、邊打邊吃(最低血量 " + low[0] + ")");
	}

	/**
	 * 近戰走位的虛空扣分(ARCHITECTURE §4.2：所有按鍵走位離虛空邊緣 24 格內開始扣分)：場地外面就是虛空，人站在離邊 4 格，
	 * 3 隻殭屍從場地內側過來，hunt 拿劍打。走位拉開距離、被擊退都是往外，不該掉下去。照常生怪，打完再看 20 秒。
	 * 簡化：場地是平的終界石方塊(外圍島邊緣有高低差)。
	 */
	private void voidEdge(TestKit k, BlockPos c) throws Exception {
		BlockPos at = c.offset(R - 3, 0, 0);
		reset(k, at);
		realGear(k, 5);
		k.cmd("gamerule spawn_monsters true");
		for (int dz : new int[]{-2, 0, 2}) end(k, "summon minecraft:zombie " + TestKit.pos(c.offset(R - 9, 0, dz)));
		int mark = mark(k);
		var r = k.ai.call(k.ctx, "hunt", args("target", "zombie", "wait_sec", 0));
		check(r.ok(), "虛空邊緣 hunt 應開始：" + r.text());
		double[] nearest = {Double.MAX_VALUE};
		boolean fell = false, cleared = false;
		for (int i = 0; i < 20 * 80 && !fell; i++) {
			k.ctx.waitTick();
			Vec3 me = k.server.computeOnServer(s -> k.me(s).position());
			// 離虛空那一欄多遠：場地是 c ± R，再往外一格就是虛空
			double edge = Math.min(Math.min(c.getX() + R + 1 - me.x, me.x - (c.getX() - R)), Math.min(c.getZ() + R + 1 - me.z, me.z - (c.getZ() - R)));
			nearest[0] = Math.min(nearest[0], edge);
			fell = me.y < c.getY() - 1;
			if (i % 20 == 0 && !cleared) {
				cleared = k.server.computeOnServer(s -> s.getLevel(Level.END)
					.getEntitiesOfClass(net.minecraft.world.entity.monster.zombie.Zombie.class, new AABB(c).inflate(40)).isEmpty());
				if (cleared) i = 20 * 60; // 打完再看 20 秒
			}
		}
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");
		k.cmd("gamerule spawn_monsters false");
		end(k, "kill @e[type=!minecraft:player]");
		System.out.println("[void_edge] 離虛空最近 " + String.format("%.2f", nearest[0]) + " 格：" + log.lines()
			.filter(l -> l.contains("tactic") || l.contains("_start") || l.contains("_end")).limit(30).toList());
		check(!fell, "不該掉進虛空(離邊最近 " + nearest[0] + ")：" + log);
		check(cleared, "80 秒內應打完 3 隻殭屍：" + log);
		System.out.println("[ok] 虛空邊緣打殭屍沒掉下去(離邊最近 " + String.format("%.2f", nearest[0]) + " 格)");
	}

	/** 龍懸停在 14 格高、24 格外：hunt 拿弓射，射中掉血。 */
	private void bow(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		k.give("bow", 1);
		k.give("arrow", 32);
		spawnDragon(k, c, Vec3.atBottomCenterOf(c.offset(0, 14, 24)), 180f, EnderDragonPhase.HOVERING);
		int mark = mark(k);
		var r = k.ai.call(k.ctx, "hunt", args("target", "ender_dragon", "wait_sec", 0));
		check(r.ok(), "T22 hunt 應開始：" + r.text());
		boolean hurt = false;
		for (int i = 0; i < 20 && !hurt; i++) {
			k.ctx.waitTicks(20);
			hurt = dragonHp(k, c) < 200;
		}
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");
		check(log.contains("hunt_shoot"), "T22 飛行中應拿弓射：" + log);
		check(hurt, "T22 箭應射中龍：" + log);
		System.out.println("[ok] T22 飛行時拿弓射(hp=" + dragonHp(k, c) + ")");
	}

	/** 清籠子的做法(S4.2o)：goto 到 6 格高的半空，Baritone 用身上的圓石墊上去。 */
	private void pillar(TestKit k, BlockPos c) {
		reset(k, c);
		k.give("cobblestone", 32);
		BlockPos top = c.offset(3, 6, 0);
		var r = k.ai.call(k.ctx, "goto", args("x", top.getX(), "y", top.getY(), "z", top.getZ(), "range", 0, "wait_sec", 60));
		String out = r.text().contains("WAIT task_running") ? r.text() + "\n" + k.eventsUntil("task_", 30) : r.text();
		BlockPos me = k.server.computeOnServer(s -> k.me(s).blockPosition());
		check(me.getY() >= top.getY() - 1, "T22 帶 y 的 goto 應墊方塊上去，實際 " + me + "：" + out);
		System.out.println("[ok] T22 goto 帶 y 會墊高(" + me + ")");
	}

	private static boolean explicitCase(String name) {
		String cases = System.getProperty("blockagent.test.case");
		return cases != null && java.util.Arrays.asList(cases.split(",")).contains(name);
	}

	/** 主島上原版的龍戰：armor 裝(頭戴南瓜)、弓箭、食物(apples 時加 8 顆金蘋果)，水晶用指令清掉，hunt 打到龍死。 */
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
		check(dragon, "T22 full：主島應生出終界龍");
		k.ctx.waitTicks(40);
		end(k, "kill @e[type=minecraft:end_crystal]");
		k.ctx.waitTicks(20);
		int mark = mark(k);
		var r = k.ai.call(k.ctx, "hunt", args("target", "ender_dragon", "wait_sec", 0));
		check(r.ok(), "T22 full：hunt 應開始：" + r.text());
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
		check(events.indexOf("task_done") >= 0 && events.indexOf("killed=true") >= 0, "T22 full：應打倒終界龍：" + events);
		System.out.println("[ok] T22 full(" + armor + (apples ? "、金蘋果" : "、沒有金蘋果") + ")主島龍戰打倒終界龍");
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
