package blockagent.core.reflex;

import java.util.HashMap;
import java.util.Map;

/**
 * 自衛反射收手後的單隻生物冷卻表。冷卻只防「主動放棄的仗馬上又打」，威脅只是暫時消失的收手不冷卻(見 {@link #scope})。
 * 只有在「冷卻開始<strong>之後</strong>」該生物再次攻擊自己({@code lastAttackedTick > startTick})才提早解除冷卻，
 * 避免收手前 20 tick 內的舊傷在下一 tick 立刻繞過冷卻。
 */
public final class DefenseCooldown {
	/** 收手後冷卻誰：不冷卻、只冷卻這一隻、連一起追來的整群都冷卻。 */
	public enum Scope {
		NONE, TARGET, GROUP
	}

	private record Entry(long startTick, long untilTick) {
	}

	private final Map<Integer, Entry> entries = new HashMap<>();

	/**
	 * 收手原因決定冷卻範圍：
	 * <ul>
	 *   <li>判定打不贏而脫身：整群冷卻，不然回頭又打一場已經判定打不贏的仗(換另一隻馬上又觸發，遊戲測試：2 隻殭屍輪流觸發)。</li>
	 *   <li>打到時限放棄：這一隻冷卻，不然馬上重打同一場。</li>
	 *   <li>其他(飄出射程、看不到、走出近戰範圍、苦力怕退到安全距離、被更高優先的反射搶佔)：不冷卻。威脅只是暫時消失，
	 *       觸發與收手的門檻本來就隔開一段(例如近戰 6 格內才出手、超過 8 格才收手)，牠再符合出手條件就是又來攻擊了，要重新應付；
	 *       被搶佔時冷卻會讓保命完忽略身邊的苦力怕。</li>
	 * </ul>
	 * 打不贏優先於時限：脫身拖到時限時一起追來的也要冷卻。
	 */
	public static Scope scope(boolean preempted, boolean outmatched, boolean gaveUp) {
		if (preempted) return Scope.NONE;
		if (outmatched) return Scope.GROUP;
		return gaveUp ? Scope.TARGET : Scope.NONE;
	}

	public void put(int entityId, long startTick, long durationTicks) {
		if (durationTicks <= 0) return;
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
