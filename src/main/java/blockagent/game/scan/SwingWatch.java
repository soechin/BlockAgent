package blockagent.game.scan;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;

import java.util.HashMap;
import java.util.Map;

/**
 * 記住每隻生物上一次揮手的時間(敵對生物，加上鐵傀儡、狼這類被惹毛會打人的)(docs/SPEC.md S9.1b)。原版 26.3 的近戰攻擊(MeleeAttackGoal)是
 * 揮手、打、把冷卻設成 20 tick，所以牠揮完之後 20 tick 內不會再出手：這段時間放盾去砍最安全。
 * 客戶端看得到揮手(isSwinging 從 false 變 true)。每 tick 在決策之前更新一次，只在 client thread 使用。
 */
public final class SwingWatch {
	/** 原版近戰怪({@code MeleeAttackGoal})打完把冷卻設成 20 tick，這段時間內不會再出手。 */
	static final int COOLDOWN = 20;
	/** 只記這麼多格內的生物(威脅觸發半徑)。 */
	static final double RANGE = 16;
	/** 怪貼在打得到自己的距離內這麼久都沒看過牠揮手，就當成不揮手的(用身體撞，或客戶端看不到牠的揮手)：不再等牠揮完才出手。 */
	static final int SILENT_AFTER = 25;
	/** 判斷「貼在打得到的距離內」多留的餘裕(格)。 */
	private static final double REACH_MARGIN = 0.5;

	private final Map<Integer, Long> lastSwing = new HashMap<>();
	private final Map<Integer, Boolean> swinging = new HashMap<>();
	/** 貼在打得到自己的距離內、還沒看過揮手，已經連續幾 tick。 */
	private final Map<Integer, Integer> waiting = new HashMap<>();

	public void tick(Minecraft mc, long now) {
		if (mc.player == null || mc.level == null) {
			clear();
			return;
		}
		Map<Integer, Boolean> seen = new HashMap<>();
		for (Mob m : Sense.now(mc).around(Mob.class, RANGE, Mob::isAlive)) {
			boolean s = m.isSwinging();
			if (s && !swinging.getOrDefault(m.getId(), false)) lastSwing.put(m.getId(), now);
			seen.put(m.getId(), s);
			if (!lastSwing.containsKey(m.getId()) && Threats.inMeleeReach(m, mc.player, REACH_MARGIN)) waiting.merge(m.getId(), 1, Integer::sum);
			else waiting.remove(m.getId());
		}
		waiting.keySet().retainAll(seen.keySet());
		swinging.clear();
		swinging.putAll(seen);
		lastSwing.keySet().retainAll(seen.keySet());
	}

	public void clear() {
		lastSwing.clear();
		swinging.clear();
		waiting.clear();
	}

	/** 這隻怪貼著自己很久({@link #SILENT_AFTER})都沒揮過手：牠的攻擊看不出時機，不必等牠揮完才出手。 */
	public boolean silent(Entity e) {
		return waiting.getOrDefault(e.getId(), 0) > SILENT_AFTER;
	}

	/** 這隻怪還要幾 tick 才能再出手；還沒看過牠揮手回傳 -1。 */
	public int readyIn(Entity e, long now) {
		Long t = lastSwing.get(e.getId());
		if (t == null) return -1;
		return (int) Math.max(0, COOLDOWN - (now - t));
	}
}
