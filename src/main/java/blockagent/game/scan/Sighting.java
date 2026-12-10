package blockagent.game.scan;

import blockagent.core.combat.CombatPolicy.ThreatKind;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;

/**
 * 某一份世界快照裡對一隻實體的判斷：算不算威脅、哪一類、離自己多遠、看不看得到。用到才算，同一份快照只算一次。
 * 判斷的規則在 {@link Threats}；這裡只是把「對自己、對這個 tick 的攻擊者」的結果記住。只在客戶端執行緒使用。
 */
public final class Sighting {
	private final WorldSnapshot snapshot;
	private final LocalPlayer player;
	private final Entity entity;
	private Boolean threat;
	private ThreatKind kind;
	private ThreatKind kindWithBow;
	private double distance = Double.NaN;
	private Boolean visible;

	Sighting(WorldSnapshot snapshot, LocalPlayer player, Entity entity) {
		this.snapshot = snapshot;
		this.player = player;
		this.entity = entity;
	}

	public Entity entity() {
		return entity;
	}

	/** 算不算威脅({@link Threats#isThreat})。 */
	public boolean threat() {
		if (threat == null) threat = Threats.isThreat(entity, player, snapshot.attacker());
		return threat;
	}

	/** 手上沒有弓時的分類。 */
	public ThreatKind kind() {
		if (kind == null) kind = Threats.kind(entity, false, player, snapshot.attacker());
		return kind;
	}

	/** 分類；有弓時，平常要避開但能對射的怪改當遠程。 */
	public ThreatKind kind(boolean haveBow) {
		if (!haveBow) return kind();
		if (kindWithBow == null) kindWithBow = Threats.kind(entity, true, player, snapshot.attacker());
		return kindWithBow;
	}

	/** 最近打過自己的就是牠。 */
	public boolean hurtMe() {
		return entity == snapshot.attacker();
	}

	/** 離自己多遠({@code entity.distanceTo(player)})。 */
	public double distance() {
		if (Double.isNaN(distance)) distance = entity.distanceTo(player);
		return distance;
	}

	/** 自己看不看得到牠({@code player.hasLineOfSight(entity)})。 */
	public boolean visible() {
		if (visible == null) visible = player.hasLineOfSight(entity);
		return visible;
	}
}
