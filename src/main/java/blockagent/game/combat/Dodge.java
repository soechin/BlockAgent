package blockagent.game.combat;

import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.game.Agent;
import blockagent.game.tasks.Moves;
import blockagent.game.scan.Threats;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 戰鬥以外(撤退回血)的閃箭(docs/SPEC.md S9.1b)：跟戰鬥用同一套站位判斷({@link Footwork})，
 * 箭閃得開就面向那個方向衝刺，不停下來舉盾。方向鍵每 tick 先放開({@link #release})再決定要不要按。
 */
public final class Dodge {
	private final Footwork footwork = new Footwork();
	private boolean held;

	/** 有箭要擋而且閃得開(也不會被近戰怪打到)：衝刺閃開並回傳 true；閃不開回傳 false，交給呼叫的人舉盾。 */
	public boolean tryDodge(Minecraft mc, Agent agent) {
		LocalPlayer p = mc.player;
		if (p.isInWater() || p.isInLava()) return false;
		Footwork.Plan plan = footwork.plan(mc, foes(mc, agent), null, 0, 20, false);
		if (!plan.shotClear() || plan.cornered()) return false;
		ShieldGuard.lower(mc);
		Vec3 dir = plan.step();
		if (dir == null) return false;
		Moves.lookAt(p, p.getEyePosition().add(dir.scale(4)));
		mc.options.keyUp.setDown(true);
		held = true;
		if (p.getFoodData().getFoodLevel() > 6 && !p.isUsingItem()) p.setSprinting(true);
		return true;
	}

	/** 放開上一 tick 閃箭按的前進鍵(沒按過就不動，免得蓋掉別人的按鍵)。 */
	public void release(Minecraft mc) {
		if (!held || mc.options == null) return;
		mc.options.keyUp.setDown(false);
		held = false;
		footwork.clear();
	}

	private static List<Footwork.Foe> foes(Minecraft mc, Agent agent) {
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		List<Footwork.Foe> out = new ArrayList<>();
		for (Entity e : Sense.now(mc).around(Combat.TRIGGER_RANGE, x -> Threats.isThreat(x, p, attacker))) {
			if (!(e instanceof LivingEntity le) || !e.isAlive()) continue;
			ThreatKind k = Threats.kind(e, false, p, attacker);
			boolean melee = k != ThreatKind.RANGED && k != ThreatKind.AVOID;
			if (k == ThreatKind.AVOID || melee && Threats.flying(e)) continue;
			out.add(new Footwork.Foe(le, melee, Footwork.speedOf(le), melee ? agent.meleeWatch.readyIn(le, agent.tick()) : -1));
		}
		return out;
	}
}
