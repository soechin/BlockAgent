package blockagent.game.tasks;

import baritone.api.pathing.goals.Goal;
import blockagent.core.DragonPolicy;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.combat.Combat;
import blockagent.game.combat.DragonFight;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * 打終界龍(docs/SPEC.md S4.2o，{@code hunt(target=ender_dragon)})。怎麼打交給 {@link DragonFight}；
 * 這裡管進度、時間上限(20 分鐘)、打倒後等出口傳送門亮起來。
 */
public final class DragonTask extends Task {
	/** 打倒後最多等出口門亮起來多久。 */
	private static final int PORTAL_WAIT_TICKS = 20 * 15;
	/** 折躍門在主島中心外約 96 格；往外找幾個區塊。 */
	private static final int GATEWAY_CHUNKS = 7;

	private final EnderDragon dragon;
	private final DragonFight fight;
	private long killedTick = -1;
	private float lastHp;
	private int lastPhase = -1;
	private Vec3 lastPos;

	public DragonTask(Agent agent, EnderDragon dragon) {
		super(agent, "hunt");
		this.dragon = dragon;
		this.timeoutTicks = 20L * 60 * 20;
		this.fight = new DragonFight(agent, dragon, new Combat.Mover() {
			@Override
			public void path(Goal goal) {
				DragonTask.this.path(goal);
			}

			@Override
			public void stop() {
				blockagent.game.Bari.stopAll();
			}
		});
		this.lastHp = dragon.getHealth();
	}

	public EnderDragon dragon() {
		return dragon;
	}

	@Override
	public String describe() {
		return killedTick < 0 ? "打終界龍" : "等出口傳送門";
	}

	@Override
	public String progress() {
		Minecraft mc = Minecraft.getInstance();
		int crystals = mc.level == null ? 0 : DragonFight.crystals(mc).size();
		return "target=ender_dragon dragon_hp=" + Math.round(Math.max(0, dragon.getHealth())) + "/" + Math.round(dragon.getMaxHealth())
			+ " phase=" + DragonPolicy.phaseName(DragonFight.phase(dragon)) + " crystals_left=" + crystals + " " + fight.summary();
	}

	@Override
	public boolean moves() {
		return true;
	}

	@Override
	protected void tick(Minecraft mc) {
		if (killedTick >= 0) {
			// 站著等出口門亮起來是刻意的，不算卡住
			markProgress();
			waitForPortal(mc);
			return;
		}
		boolean gone = mc.level.getEntity(dragon.getId()) != dragon;
		int phase = DragonFight.phase(dragon);
		if (gone || dragon.isDeadOrDying() || phase == DragonPolicy.DYING) {
			if (gone && dragon.getHealth() > 0 && phase != DragonPolicy.DYING) {
				fail(ErrorCode.NOT_FOUND, "the dragon left view", "get_surroundings in the End to find it; it circles the pillars and comes back");
				return;
			}
			killedTick = agent.tick();
			fight.release(mc);
			markProgress();
			return;
		}
		if (dragon.getHealth() != lastHp || phase != lastPhase || lastPos == null || mc.player.position().distanceTo(lastPos) > 1) {
			lastHp = dragon.getHealth();
			lastPhase = phase;
			lastPos = mc.player.position();
			markProgress();
		}
		DragonFight.Outcome outcome = fight.tick(mc);
		// 站著等龍飛近、拉弓、吃東西是刻意的，不要讓脫困反射當成卡住(實測：盤旋時等 10 秒就觸發 unstuck)
		if (fight.holding()) markProgress();
		switch (outcome) {
			case NO_FOOD -> fail(ErrorCode.INTERRUPTED, "low health and nothing to eat (dragon_hp=" + Math.round(dragon.getHealth()) + ")",
				"get away from the dragon and recover, bring food or golden apples, then hunt ender_dragon again");
			case BLOCKED -> fail(fight.blocked().code(), fight.blocked().reason(), fight.blocked().hint());
			case CONTINUE -> {
			}
		}
	}

	private void waitForPortal(Minecraft mc) {
		BlockPos center = fight.center(mc);
		List<BlockPos> portal = Moves.scan(mc, List.of(Blocks.END_PORTAL), 48, 1, null);
		if (portal.isEmpty() && agent.tick() - killedTick < PORTAL_WAIT_TICKS) return;
		BlockPos exit = portal.isEmpty() ? center : portal.getFirst();
		BlockPos gateway = gateway(mc, center);
		done("killed=true exit_portal=" + Fmt.pos(exit) + (gateway == null ? "" : " gateway=" + Fmt.pos(gateway)) + " " + fight.summary()
			+ " hint=\"portal action=enter at the exit portal to return to the overworld (your spawn point)\"");
	}

	/** 看得到的折躍門(主島中心外的一圈)。 */
	private static BlockPos gateway(Minecraft mc, BlockPos center) {
		int cx = center.getX() >> 4, cz = center.getZ() >> 4;
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		for (int x = cx - GATEWAY_CHUNKS; x <= cx + GATEWAY_CHUNKS; x++) {
			for (int z = cz - GATEWAY_CHUNKS; z <= cz + GATEWAY_CHUNKS; z++) {
				LevelChunk chunk = mc.level.getChunkSource().getChunk(x, z, false);
				if (chunk == null) continue;
				for (BlockEntity be : chunk.getBlockEntities().values()) {
					if (!(be instanceof TheEndGatewayBlockEntity)) continue;
					double d = be.getBlockPos().distSqr(mc.player.blockPosition());
					if (d < bestD) {
						bestD = d;
						best = be.getBlockPos();
					}
				}
			}
		}
		return best;
	}

	@Override
	protected void onSuspend(Minecraft mc) {
		fight.release(mc);
	}

	@Override
	protected void onStop(Minecraft mc) {
		fight.release(mc);
	}
}
