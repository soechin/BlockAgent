package blockagent.core.reflex;

import java.util.HashMap;
import java.util.Map;

/**
 * 自衛反射收手後的單隻生物冷卻表：
 * <ul>
 *   <li>被更高優先級反射搶佔({@code preempted == true})時不加冷卻，免得保命完忽略身邊的苦力怕。</li>
 *   <li>只有在「冷卻開始<strong>之後</strong>」該生物再次攻擊自己({@code lastAttackedTick > startTick})才提早解除冷卻，
 *       避免收手前 20 tick 內的舊傷在下一 tick 立刻繞過冷卻。</li>
 * </ul>
 */
public final class DefenseCooldown {
	private record Entry(long startTick, long untilTick) {
	}

	private final Map<Integer, Entry> entries = new HashMap<>();

	public void put(int entityId, long startTick, long durationTicks, boolean preempted) {
		if (preempted || durationTicks <= 0) return;
		entries.put(entityId, new Entry(startTick, startTick + durationTicks));
	}

	public void prune(long nowTick) {
		entries.values().removeIf(e -> e.untilTick() <= nowTick);
	}

	public boolean isEmpty() {
		return entries.isEmpty();
	}

	public void clear() {
		entries.clear();
	}

	/**
	 * @param entityId         候選目標 entity id
	 * @param nowTick          目前遊戲 tick
	 * @param recentAttackerId 最近打自己的生物 id(無則 -1)
	 * @param lastAttackedTick 最近一次被打的 tick
	 */
	public boolean isCoolingDown(int entityId, long nowTick, int recentAttackerId, long lastAttackedTick) {
		Entry e = entries.get(entityId);
		if (e == null) return false;
		if (e.untilTick() <= nowTick) {
			entries.remove(entityId);
			return false;
		}
		// 只有冷卻開始之後的新攻擊才解除冷卻
		if (entityId == recentAttackerId && lastAttackedTick > e.startTick()) return false;
		return true;
	}
}
