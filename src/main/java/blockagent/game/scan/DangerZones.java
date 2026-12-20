package blockagent.game.scan;

import blockagent.core.combat.ThreatKind;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 尋路要繞開的怪物範圍：看得到(載入中)的威脅，加上脫身或撤退時記下、之後看不到的怪物位置。
 * 遠程怪繞開到射程外({@link DangerZones#AVOID_RANGED_RADIUS})，近戰怪和苦力怕 {@link DangerZones#AVOID_MELEE_RADIUS}。
 * 活著的威脅來自世界快照({@link WorldSnapshot#threats})。Baritone 在算路線的執行緒讀這份清單(AvoidanceMixin)，
 * 讀到的是主執行緒發布的不可變清單，記憶用 synchronized。
 */
public final class DangerZones {
	public record Zone(int entityId, BlockPos center, int radius, String what, String dim, long until) {
	}

	/** 尋路時要繞開遠程怪多遠(射程外)、近戰怪多遠。 */
	public static final int AVOID_RANGED_RADIUS = 16;
	public static final int AVOID_MELEE_RADIUS = 8;
	/** 尋路經過怪物附近的成本倍數：繞半圈(約 1.6 倍路程)也比穿過去便宜。 */
	public static final double AVOID_COEFFICIENT = 4.0;
	/** 脫身時記住的怪物位置要避開多久(tick)。 */
	public static final int DANGER_MEMORY_TICKS = 60 * 20;
	/** 看當下威脅的範圍(離自己的格數)；goto 的說明引用它。 */
	public static final int LIVE_RANGE = 64;
	private static final int MAX_REMEMBERED = 24;
	private final List<Zone> remembered = new ArrayList<>();
	/** 主執行緒每 10 tick 更新的快照：Baritone 在背景執行緒算路線，不能在那裡讀遊戲世界的生物。 */
	private volatile List<Zone> snapshot = List.of();
	/** 主動交戰中的目標 entity id(-1 表示沒有)：避免接近目標打怪時被目標自己的避怪圈拖慢尋路。 */
	private volatile int ignoredEntityId = -1;

	/** 這隻怪要繞開多遠。 */
	private static int radius(Sighting sighting) {
		return sighting.kind() == ThreatKind.RANGED ? AVOID_RANGED_RADIUS : AVOID_MELEE_RADIUS;
	}

	private static Zone zoneOf(Sighting sighting, String dim, long until) {
		Entity e = sighting.entity();
		return new Zone(e.getId(), e.blockPosition().immutable(), radius(sighting), BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(), dim,
			until);
	}

	public void setIgnoredEntity(int entityId) {
		ignoredEntityId = entityId;
	}

	public int ignoredEntityId() {
		return ignoredEntityId;
	}

	/** 記下 range 格內所有威脅的位置({@link DangerZones#DANGER_MEMORY_TICKS} 內，看不到了也繞開)。 */
	public synchronized void remember(Minecraft mc, double range, long now) {
		if (mc.player == null || mc.level == null) return;
		String dim = Sense.dimension(mc.level);
		for (Sighting sighting : Sense.now(mc).threats(range)) {
			mergeRemembered(remembered, zoneOf(sighting, dim, now + DANGER_MEMORY_TICKS), MAX_REMEMBERED);
		}
	}

	/** 寫入記憶並去重：只覆蓋同一隻怪或同種類且 3 格內的舊紀錄，不讓近戰怪(半徑 8)覆蓋旁邊遠程怪(半徑 16)。 */
	static void mergeRemembered(List<Zone> remembered, Zone incoming, int maxRemembered) {
		remembered.removeIf(z -> (incoming.entityId() >= 0 && z.entityId() == incoming.entityId())
			|| (z.dim().equals(incoming.dim()) && z.what().equals(incoming.what()) && z.center().distManhattan(incoming.center()) <= 3));
		remembered.add(incoming);
		while (remembered.size() > maxRemembered) remembered.removeFirst();
	}

	/** 合併活體與記憶：只留同維度且未過期的記憶；已在活體清單裡的同一隻怪不重複加入。 */
	static List<Zone> combineZones(List<Zone> live, List<Zone> remembered, String dim, long now) {
		Set<Integer> liveIds = new HashSet<>(live.size() * 2);
		for (Zone z : live) {
			if (z.entityId() >= 0) liveIds.add(z.entityId());
		}
		List<Zone> out = new ArrayList<>(live);
		remembered.removeIf(z -> z.until() < now);
		for (Zone z : remembered) {
			if (!dim.equals(z.dim())) continue;
			if (z.entityId() >= 0 && liveIds.contains(z.entityId())) continue;
			out.add(z);
		}
		return out;
	}

	public synchronized void clear() {
		remembered.clear();
		snapshot = List.of();
		ignoredEntityId = -1;
	}

	/** 在主執行緒更新快照(Reflexes 每 10 tick 呼叫)。 */
	public void refresh(Minecraft mc, long now) {
		snapshot = List.copyOf(zones(mc, now));
	}

	/** 給 Baritone 背景執行緒用：最近一次的快照。 */
	public List<Zone> snapshot() {
		return snapshot;
	}

	/** 現在要繞開的範圍：載入中的威脅(64 格內)，加上還沒過期、同維度且未重複的記憶。只能在主執行緒呼叫。 */
	public List<Zone> zones(Minecraft mc, long now) {
		List<Zone> live = new ArrayList<>();
		String dim = Sense.dimension(mc.level);
		if (mc.player != null && mc.level != null) {
			for (Sighting sighting : Sense.now(mc).threats(LIVE_RANGE)) live.add(zoneOf(sighting, dim, now));
		}
		synchronized (this) {
			return combineZones(live, remembered, dim, now);
		}
	}

	/**
	 * 目的地在哪些怪物的範圍裡(goto 回報用)：例如 {@code skeleton:2,zombie:3}；沒有回傳空字串。
	 *
	 * @param y 省略 y 時是 null，只比水平距離
	 */
	public String nearDestination(Minecraft mc, int x, Integer y, int z, long now) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (Zone zone : zones(mc, now)) {
			double dx = zone.center().getX() - x, dz = zone.center().getZ() - z;
			double dy = y == null ? 0 : zone.center().getY() - y;
			if (dx * dx + dy * dy + dz * dz <= (double) zone.radius() * zone.radius()) counts.merge(zone.what(), 1, Integer::sum);
		}
		StringBuilder sb = new StringBuilder();
		for (var e : counts.entrySet()) sb.append(sb.isEmpty() ? "" : ",").append(e.getKey()).append(':').append(e.getValue());
		return sb.toString();
	}
}
