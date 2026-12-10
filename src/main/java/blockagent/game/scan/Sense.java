package blockagent.game.scan;

import blockagent.core.OwnershipLedger;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 查周圍實體的唯一入口。
 * <ul>
 *   <li>{@link #now}：每 tick 的決策(反射、任務、戰鬥)用。{@code Agent.onEndTick} 用 {@link #beginTick}/{@link #endTick} 包起來的期間，
 *       同一 tick 只掃一次；期間以外(工具呼叫、Mixin 進來的呼叫)每次查詢都直接問原版，看到的是當下。</li>
 *   <li>{@link #live}：一定要看當下的地方用，例如守門員與 Mixin(在 tick 中途執行)、不在客戶端執行緒的呼叫、不以玩家為中心的查詢。</li>
 * </ul>
 */
public final class Sense {
	private Sense() {
	}

	/** 只在客戶端執行緒讀寫。 */
	private static boolean inTick;
	private static WorldSnapshot tickSnapshot;
	/** 誰最近打過自己(由持有受傷記錄的 {@code Observation} 提供)；還沒設定時當作沒有。 */
	private static Function<Minecraft, Entity> attackerSource = _ -> null;

	/** 開機時設定一次：快照要問「最近打過自己的是誰」時用。 */
	public static void attackerSource(Function<Minecraft, Entity> source) {
		attackerSource = source;
	}

	/** 每 tick 的決策開始前呼叫：這個 tick 之後的 {@link #now} 共用同一份快照。 */
	public static void beginTick() {
		inTick = true;
		tickSnapshot = null;
	}

	public static void endTick() {
		inTick = false;
		tickSnapshot = null;
	}

	/** 目前的世界快照；{@code mc.level} 與 {@code mc.player} 必須存在。 */
	public static WorldSnapshot now(Minecraft mc) {
		Function<Minecraft, Entity> source = attackerSource;
		if (!inTick || !mc.isSameThread()) return WorldSnapshot.passThrough(mc.level, mc.player, () -> source.apply(mc));
		if (tickSnapshot == null || !tickSnapshot.isFor(mc.level, mc.player)) {
			tickSnapshot = WorldSnapshot.capture(mc.level, mc.player, () -> source.apply(mc));
		}
		return tickSnapshot;
	}

	/** 這個世界的維度 id(例如 {@code minecraft:overworld})；還沒進世界時當作主世界。 */
	public static String dimension(Level level) {
		return level == null ? OwnershipLedger.OVERWORLD : level.dimension().identifier().toString();
	}

	/** 直接問原版：包圍盒碰到 {@code box} 的實體({@code except} 除外)。 */
	public static List<Entity> live(Level level, Entity except, AABB box, Predicate<? super Entity> filter) {
		return level.getEntities(except, box, filter);
	}

	/** 這個世界裡客戶端知道的所有實體(不限距離)。 */
	public static Iterable<Entity> all(net.minecraft.client.multiplayer.ClientLevel level) {
		return level.entitiesForRendering();
	}

	/** 直接問原版：包圍盒碰到 {@code box}、屬於這個類別的實體。 */
	public static <T extends Entity> List<T> live(Level level, Class<T> type, AABB box, Predicate<? super T> filter) {
		return level.getEntitiesOfClass(type, box, filter);
	}
}
