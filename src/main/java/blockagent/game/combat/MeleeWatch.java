package blockagent.game.combat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;

import java.util.HashMap;
import java.util.Map;

/**
 * 記住每隻近戰怪上一次揮手的時間(docs/SPEC.md S9.1b)。原版 26.3 的近戰攻擊(MeleeAttackGoal)是
 * 揮手、打、把冷卻設成 20 tick，所以牠揮完之後 20 tick 內不會再出手：這段時間放盾去砍最安全。
 * 客戶端看得到揮手(isSwinging 從 false 變 true)。只在 client thread 使用。
 */
public final class MeleeWatch {
	static final int COOLDOWN = 20;
	static final double RANGE = 16;
	private final Map<Integer, Long> lastSwing = new HashMap<>();
	private final Map<Integer, Boolean> swinging = new HashMap<>();

	public void tick(Minecraft mc, long now) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) {
			clear();
			return;
		}
		Map<Integer, Boolean> seen = new HashMap<>();
		for (Mob m : mc.level.getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(RANGE), m -> m.isAlive() && m instanceof Enemy)) {
			boolean s = m.isSwinging();
			if (s && !swinging.getOrDefault(m.getId(), false)) lastSwing.put(m.getId(), now);
			seen.put(m.getId(), s);
		}
		swinging.clear();
		swinging.putAll(seen);
		lastSwing.keySet().retainAll(seen.keySet());
	}

	public void clear() {
		lastSwing.clear();
		swinging.clear();
	}

	/** 這隻怪還要幾 tick 才能再出手；還沒看過牠揮手回傳 -1。 */
	public int readyIn(Entity e, long now) {
		Long t = lastSwing.get(e.getId());
		if (t == null) return -1;
		return (int) Math.max(0, COOLDOWN - (now - t));
	}
}
