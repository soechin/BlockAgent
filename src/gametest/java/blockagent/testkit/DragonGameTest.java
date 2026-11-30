package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.PowerParticleOption;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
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
 * 站進龍息雲時 breath_avoid 走出雲外；龍懸停在半空(HOVERING，不是停著的階段，箭打得痛)時拿弓射；
 * 清籠子的前提：帶 y 的 goto 會墊方塊往上。
 * 只跑這個：{@code ./gradlew runClientGameTest -PtestOnly=DragonGameTest}(-PtestCase=perch,breath,bow,pillar 只跑其中幾個)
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
			if (TestKit.runCase("bow")) bow(k, c);
			if (TestKit.runCase("pillar")) pillar(k, c);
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

	/** 站進龍息雲：breath_avoid 觸發，走到雲外。 */
	private void breath(TestKit k, BlockPos c) throws Exception {
		reset(k, c);
		int mark = mark(k);
		k.onServer(s -> {
			ServerLevel level = s.getLevel(Level.END);
			AreaEffectCloud cloud = new AreaEffectCloud(level, c.getX() + 0.5, c.getY(), c.getZ() + 0.5);
			cloud.setCustomParticle(PowerParticleOption.create(ParticleTypes.DRAGON_BREATH, 1.0f));
			cloud.setRadius(3);
			cloud.setDuration(400);
			cloud.setWaitTime(0);
			level.addFreshEntity(cloud);
		});
		boolean out = k.waitUntil(200, mc -> Math.hypot(mc.player.getX() - c.getX() - 0.5, mc.player.getZ() - c.getZ() - 0.5) > 3.3);
		String log = since(k, mark);
		check(log.contains("breath_avoid_start"), "T22 站進龍息應觸發 breath_avoid：" + log);
		check(out, "T22 應走出龍息雲：" + log);
		System.out.println("[ok] T22 breath_avoid 走出龍息");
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
