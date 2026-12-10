package blockagent.game.reflex;

import java.util.function.LongSupplier;
import blockagent.game.act.Hands;
import blockagent.game.ActionLog;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;

/** 怪物來了自動備戰：16 格內出現新的威脅時，穿上背包裡的護甲、把盾牌換到副手。同一隻只做一次，每秒看一次。 */
final class CombatPrep implements Watch {
	private final Hands hands;
	private final ActionLog log;
	private final LongSupplier clock;
	/** 已經為哪些怪物備戰過。 */
	private final Set<Integer> preparedFor = new HashSet<>();

	CombatPrep(Hands hands, ActionLog log, LongSupplier clock) {
		this.hands = hands;
		this.log = log;
		this.clock = clock;
	}

	@Override
	public void tick(Minecraft mc, Reflexes.Kind active) {
		if (clock.getAsLong() % 20 != 0 || Reflexes.invulnerable(mc.player)) return;
		List<Entity> near = Reflexes.hostiles(mc, 16);
		preparedFor.retainAll(near.stream().map(Entity::getId).toList());
		boolean fresh = false;
		for (Entity e : near) fresh |= preparedFor.add(e.getId());
		if (!fresh) return;
		String done = hands.equipForCombat(mc);
		if (!done.isEmpty()) log.log(ActionLog.Source.reflex, "combat_prep", done);
	}

	@Override
	public void stop() {
		preparedFor.clear();
	}
}
