package blockagent.core.combat;

import java.util.ArrayList;
import java.util.List;

/** 備戰程度和缺什麼(依序 sword、shield、armor、bow、food)。 */
public record Readiness(Readiness.Gear gear, List<String> missing) {
	public enum Gear {WEAK, OK, STRONG}

	/** 裝備門檻(對應常見的裝備階段)：木劍傷害 4、石劍 5；護甲值 5 約半套皮甲，15 是全套鐵甲。 */
	private static final double WEAK_WEAPON = 4, DECENT_WEAPON = 5;
	private static final int WEAK_ARMOR = 5, STRONG_ARMOR = 15;

	public String label() {
		return gear.name().toLowerCase(java.util.Locale.ROOT);
	}

	/** 沒有傷害 ≥ 4 的武器，或護甲 < 5 又沒盾：weak；石劍以上 + 盾 + 護甲 ≥ 15：strong；其他 ok。 */
	public static Readiness of(Fighter me) {
		Gear g;
		if (me.weaponDamage() < WEAK_WEAPON || (me.armor() < WEAK_ARMOR && !me.shield())) g = Gear.WEAK;
		else if (me.weaponDamage() >= DECENT_WEAPON && me.shield() && me.armor() >= STRONG_ARMOR) g = Gear.STRONG;
		else g = Gear.OK;
		List<String> missing = new ArrayList<>();
		if (me.weaponDamage() < DECENT_WEAPON) missing.add("sword");
		if (!me.shield()) missing.add("shield");
		if (me.armor() < STRONG_ARMOR) missing.add("armor");
		if (!me.bow()) missing.add("bow");
		if (!me.food()) missing.add("food");
		return new Readiness(g, List.copyOf(missing));
	}
}
