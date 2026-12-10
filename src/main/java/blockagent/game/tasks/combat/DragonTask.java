package blockagent.game.tasks.combat;


import blockagent.game.step.Steps;
import blockagent.game.step.Step;
import blockagent.core.result.Outcome;
import blockagent.game.world.TaskPolicy;
import blockagent.core.nav.Goal;
import blockagent.game.scan.BlockScan;
import blockagent.game.tasks.Task;
import blockagent.core.combat.DragonPolicy;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.combat.Combat;
import blockagent.game.combat.DragonFight;
import blockagent.core.result.ErrorCode;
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

	/** 龍飛出視野後最多等多久(盤旋一圈飛遠，客戶端可能暫時看不到牠)。 */
	private static final int OUT_OF_VIEW_TICKS = 20 * 60;

	private EnderDragon dragon;
	private long missingSince = -1;
	private final DragonFight fight;
	private long killedTick = -1;
	private float lastHp;
	private int lastPhase = -1;
	private Vec3 lastPos;
	/** 打倒並等到出口門之後給 AI 的結果。 */
	private String outcome = "";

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
				agent.nav.stop();
			}
		});
		this.lastHp = dragon.getHealth();
	}

	/** 交戰期間自己依停手線進食、自己處理龍身的走位；打倒後等出口門期間交回反射。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().eatsByItself().dodgesDragon(() -> killedTick < 0);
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

	/** 打到龍倒下，再等出口門亮起來。 */
	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(new Fight(), this::waitForPortal);
	}

	@Override
	protected String result(Minecraft mc) {
		return outcome;
	}

	/** 打到龍倒下；怎麼打交給 {@link DragonFight}。 */
	private final class Fight implements Step {
		@Override
		public Outcome tick(Minecraft mc) {
			if (killedTick >= 0) return Outcome.OK;
			// 龍飛遠會暫時離開客戶端的追蹤範圍，回來時是新的物件(同一個 id)：跟著換；不見了就站著等牠飛回來
			EnderDragon seen = mc.level.getEntity(dragon.getId()) instanceof EnderDragon d ? d : DragonFight.findDragon(mc.level);
			int lastSeenPhase = DragonFight.phase(dragon);
			if (seen == null) {
				if (dragon.isDeadOrDying() || lastSeenPhase == DragonPolicy.DYING) return killed(mc);
				if (missingSince < 0) missingSince = agent.tick();
				fight.waitOutOfView(mc);
				markProgress();
				if (agent.tick() - missingSince > OUT_OF_VIEW_TICKS) {
					return Outcome.lost(ErrorCode.NOT_FOUND, "the dragon has been out of view for 60s")
						.hint("get_surroundings in the End to find it; stand near the main island so it comes back");
				}
				return Outcome.PENDING;
			}
			missingSince = -1;
			if (seen != dragon) {
				dragon = seen;
				fight.retarget(seen);
			}
			int phase = DragonFight.phase(dragon);
			if (dragon.isDeadOrDying() || phase == DragonPolicy.DYING) return killed(mc);
			if (dragon.getHealth() != lastHp || phase != lastPhase || lastPos == null || mc.player.position().distanceTo(lastPos) > 1) {
				lastHp = dragon.getHealth();
				lastPhase = phase;
				lastPos = mc.player.position();
				markProgress();
			}
			DragonFight.Outcome step = fight.tick(mc);
			// 站著等龍飛近、拉弓、吃東西是刻意的，不要讓脫困反射當成卡住(實測：盤旋時等 10 秒就觸發 unstuck)
			if (fight.holding()) markProgress();
			return switch (step) {
				case NO_FOOD -> Outcome.unmet(ErrorCode.INTERRUPTED, "low health and nothing to eat (dragon_hp=" + Math.round(dragon.getHealth()) + ")")
					.hint("get away from the dragon and recover, bring food or golden apples, then hunt ender_dragon again");
				case BLOCKED -> Outcome.refused(fight.blocked().code(), fight.blocked().reason()).hint(fight.blocked().hint());
				case CONTINUE -> Outcome.PENDING;
			};
		}

		@Override
		public void release(Minecraft mc) {
			fight.release(mc);
		}

		@Override
		public boolean moving() {
			return true;
		}
	}

	private Outcome killed(Minecraft mc) {
		killedTick = agent.tick();
		fight.release(mc);
		markProgress();
		return Outcome.OK;
	}

	/** 等出口門亮起來(最多 {@link #PORTAL_WAIT_TICKS})，回報出口門與看得到的折躍門。 */
	private Outcome waitForPortal(Minecraft mc) {
		// 站著等出口門亮起來是刻意的，不算卡住
		markProgress();
		BlockPos center = fight.center(mc);
		List<BlockPos> portal = BlockScan.scan(mc, List.of(Blocks.END_PORTAL), 48, 1, null);
		if (portal.isEmpty() && agent.tick() - killedTick < PORTAL_WAIT_TICKS) return Outcome.PENDING;
		BlockPos exit = portal.isEmpty() ? center : portal.getFirst();
		BlockPos gateway = gateway(mc, center);
		outcome = "killed=true exit_portal=" + Fmt.pos(exit) + (gateway == null ? "" : " gateway=" + Fmt.pos(gateway)) + " " + fight.summary()
			+ " hint=\"portal action=enter at the exit portal to return to the overworld (your spawn point)\"";
		return Outcome.OK;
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
}
