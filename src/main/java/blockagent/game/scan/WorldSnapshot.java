package blockagent.game.scan;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 某一刻的世界快照：玩家周圍 {@link #RANGE} 格內的實體只掃一次，之後的查詢都從這份清單過濾。
 * 查詢結果(內容與順序)和直接問原版相同(26.3 javap {@code Level.getEntities}、{@code EntitySection.getEntities}、
 * {@code EntitySectionStorage.forEachAccessibleNonEmptySection})；
 * 查的範圍超出快照時改成直接問原版。只在客戶端執行緒使用，清單裡是活的實體物件。
 * 對每隻實體的判斷(算不算威脅、哪一類、距離、視線)記在 {@link Sighting}，同一份快照只算一次。
 * 不在每 tick 決策期間建立的是「直通」的：不先掃，每次查詢都直接問原版。
 */
public final class WorldSnapshot {
	/** 快照涵蓋玩家包圍盒往外這麼多格：射程最遠的怪({@link Threats#MAX_RANGE})。 */
	public static final double RANGE = Threats.MAX_RANGE;

	/** 可以記在快照上的衍生值：同一份快照只算一次。 */
	public static final class Key<T> {
	}

	private final ClientLevel level;
	private final LocalPlayer player;
	private final AABB covered;
	/** 涵蓋範圍內的實體(不含龍的部位，部位不在區段裡)，順序同原版的區段列舉；直通的快照是 null。 */
	private final List<Entity> entities;
	private final Map<Key<?>, Object> derived = new IdentityHashMap<>();
	private final Map<Entity, Sighting> sightings = new IdentityHashMap<>();
	private final Supplier<Entity> attackerSource;
	private boolean attackerKnown;
	private Entity attacker;

	private WorldSnapshot(ClientLevel level, LocalPlayer player, Supplier<Entity> attackerSource, boolean scan) {
		this.level = level;
		this.player = player;
		this.attackerSource = attackerSource;
		this.covered = player.getBoundingBox().inflate(RANGE);
		this.entities = scan ? List.copyOf(level.getEntities((Entity) null, covered, e -> !(e instanceof EnderDragonPart))) : null;
	}

	/** 掃一次，之後的查詢都從清單過濾。 */
	static WorldSnapshot capture(ClientLevel level, LocalPlayer player, Supplier<Entity> attackerSource) {
		return new WorldSnapshot(level, player, attackerSource, true);
	}

	/** 直通：每次查詢都直接問原版。 */
	static WorldSnapshot passThrough(ClientLevel level, LocalPlayer player, Supplier<Entity> attackerSource) {
		return new WorldSnapshot(level, player, attackerSource, false);
	}

	boolean isFor(ClientLevel currentLevel, LocalPlayer currentPlayer) {
		return level == currentLevel && player == currentPlayer;
	}

	/** 算威脅用的攻擊者：最近打過自己的生物(規則在 {@code Observation.attacker})，沒有就是 null。同一份快照只問一次。 */
	public Entity attacker() {
		if (!attackerKnown) {
			attacker = attackerSource.get();
			attackerKnown = true;
		}
		return attacker;
	}

	/** 對這隻實體的判斷；同一份快照對同一隻回傳同一個。 */
	public Sighting sighting(Entity e) {
		return sightings.computeIfAbsent(e, x -> new Sighting(this, player, x));
	}

	/** 玩家包圍盒往外 {@code range} 格內的威脅({@link Threats#isThreat})，順序同 {@link #around}。 */
	public List<Sighting> threats(double range) {
		List<Sighting> out = new ArrayList<>();
		for (Entity e : around(range, x -> sighting(x).threat())) out.add(sighting(e));
		return out;
	}

	/** 玩家包圍盒往外 {@code range} 格內、玩家以外的實體；同 {@code level.getEntities(player, box.inflate(range), filter)}。 */
	public List<Entity> around(double range, Predicate<? super Entity> filter) {
		return in(player, player.getBoundingBox().inflate(range), filter);
	}

	/** 玩家包圍盒往外 {@code range} 格內這個類別的實體；同 {@code level.getEntitiesOfClass(type, box.inflate(range), filter)}。 */
	public <T extends Entity> List<T> around(Class<T> type, double range, Predicate<? super T> filter) {
		return in(type, player.getBoundingBox().inflate(range), filter);
	}

	/** 包圍盒碰到 {@code box} 的實體({@code except} 除外)；同 {@code level.getEntities(except, box, filter)}。 */
	public List<Entity> in(Entity except, AABB box, Predicate<? super Entity> filter) {
		if (!covers(box)) return level.getEntities(except, box, filter);
		List<Entity> out = new ArrayList<>();
		Sections sections = Sections.searchedFor(box);
		for (Entity e : entities) {
			if (e != except && sections.holds(e) && e.getBoundingBox().intersects(box) && filter.test(e)) out.add(e);
		}
		// 龍的部位不在區段裡，原版另外從 dragonParts 補，排在最後
		for (EnderDragonPart part : level.dragonParts()) {
			if (part != except && part.parentMob != except && filter.test(part) && part.getBoundingBox().intersects(box)) out.add(part);
		}
		return out;
	}

	/** 包圍盒碰到 {@code box}、屬於這個類別的實體；同 {@code level.getEntitiesOfClass(type, box, filter)}。 */
	public <T extends Entity> List<T> in(Class<T> type, AABB box, Predicate<? super T> filter) {
		if (!covers(box)) return level.getEntitiesOfClass(type, box, filter);
		List<T> out = new ArrayList<>();
		Sections sections = Sections.searchedFor(box);
		for (Entity e : entities) {
			if (!type.isInstance(e) || !sections.holds(e) || !e.getBoundingBox().intersects(box)) continue;
			T typed = type.cast(e);
			if (filter.test(typed)) out.add(typed);
			// 原版在龍之後接著列牠的部位，部位自己的包圍盒不檢查
			if (e instanceof EnderDragon dragon) {
				for (EnderDragonPart part : dragon.getSubEntities()) {
					if (type.isInstance(part) && filter.test(type.cast(part))) out.add(type.cast(part));
				}
			}
		}
		return out;
	}

	/**
	 * 原版查詢會去找的區段範圍(26.3 javap {@code EntitySectionStorage.forEachAccessibleNonEmptySection})：
	 * 查詢範圍水平外擴 2 格、往下 4 格所碰到的區段。實體照腳下方塊記在某個區段裡，
	 * 所以包圍盒很大的實體(終界龍、龍息雲)即使碰到查詢範圍，所在區段不在這裡面時原版也查不到。
	 */
	private record Sections(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		static Sections searchedFor(AABB box) {
			return new Sections(SectionPos.posToSectionCoord(box.minX - 2.0), SectionPos.posToSectionCoord(box.minY - 4.0),
				SectionPos.posToSectionCoord(box.minZ - 2.0), SectionPos.posToSectionCoord(box.maxX + 2.0),
				SectionPos.posToSectionCoord(box.maxY), SectionPos.posToSectionCoord(box.maxZ + 2.0));
		}

		boolean holds(Entity e) {
			BlockPos at = e.blockPosition();
			int x = SectionPos.blockToSectionCoord(at.getX());
			int y = SectionPos.blockToSectionCoord(at.getY());
			int z = SectionPos.blockToSectionCoord(at.getZ());
			return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
		}
	}

	/** 記在這份快照上的衍生值：第一次問時算，之後回傳同一個。 */
	@SuppressWarnings("unchecked")
	public <T> T derive(Key<T> key, Supplier<T> compute) {
		if (!derived.containsKey(key)) derived.put(key, compute.get());
		return (T) derived.get(key);
	}

	private boolean covers(AABB box) {
		return entities != null && box.minX >= covered.minX && box.minY >= covered.minY && box.minZ >= covered.minZ
			&& box.maxX <= covered.maxX && box.maxY <= covered.maxY && box.maxZ <= covered.maxZ;
	}
}
