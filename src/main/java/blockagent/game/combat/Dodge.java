package blockagent.game.combat;

import blockagent.game.act.Body;
import blockagent.game.Agent;
import blockagent.game.act.Moves;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;


/**
 * 閃箭的做法：面向站位({@link Footwork})挑的方向往前衝({@link #step}，戰鬥與撤退共用)。
 * 撤退回血時沒有戰鬥的站位計畫，{@link #tryDodge} 自己算一份：箭閃得開就衝，不停下來舉盾。
 */
public final class Dodge {
	/** 撤退時不出手：站位要的「自己一刀的冷卻」給一秒(只影響往目標補位，撤退不補位)。 */
	private static final int NO_SWING_TICKS = 20;

	private final Footwork footwork = new Footwork();
	private boolean dodging;

	/** 有箭要擋而且閃得開(也不會被近戰怪打到)：衝刺閃開並回傳 true；閃不開回傳 false，交給呼叫的人舉盾。 */
	public boolean tryDodge(Minecraft mc, Agent agent) {
		LocalPlayer p = mc.player;
		if (p.isInWater() || p.isInLava()) return false;
		Footwork.Plan plan = footwork.plan(mc, CombatSensing.foes(mc, agent, null), null, 0, NO_SWING_TICKS, false);
		if (!plan.shotClear() || plan.cornered()) return false;
		ShieldGuard.lower(agent.hands, mc);
		Vec3 dir = plan.step();
		if (dir == null) return false;
		step(mc, agent, dir);
		dodging = true;
		return true;
	}

	/** 閃箭的一步(戰鬥與撤退共用)：面向站位挑的方向往前衝(側移比倒退快)。 */
	public static void step(Minecraft mc, Agent agent, Vec3 dir) {
		LocalPlayer p = mc.player;
		Moves.lookAt(p, p.getEyePosition().add(dir.scale(4)));
		sprintForward(agent, p);
	}

	/** 這一 tick 按住前進；還能衝刺(夠飽、手上沒在用東西)就衝刺。 */
	static void sprintForward(Agent agent, LocalPlayer p) {
		agent.body.press(Body.Key.FORWARD);
		if (p.getFoodData().hasEnoughFood() && !p.isUsingItem()) p.setSprinting(true);
	}

	/** 這一 tick 不閃了：忘掉上一次閃箭選的方向(前進鍵沒人再按就自己放開)。 */
	public void release() {
		if (!dodging) return;
		dodging = false;
		footwork.clear();
	}
}
