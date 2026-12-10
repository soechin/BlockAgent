package blockagent.core.combat;

/**
 * 一種會射出或丟出東西的物品，種類固定的特性({@link RangedTable} 的一列)。
 *
 * @param item    物品 id(不含命名空間)
 * @param kind    怎麼出手
 * @param model   出手的彈道；弓是拉滿的
 * @param landing 落地時除了打中以外還會發生什麼
 */
public record RangedFacts(String item, Kind kind, Ballistics.Model model, Landing landing) {
	/** 出手的方式。 */
	public enum Kind {
		/** 按住拉弓，放開射出，力道看拉多久。 */
		BOW,
		/** 先上箭，之後按一下就射。 */
		CROSSBOW,
		/** 按住舉起，夠久之後放開丟出。 */
		TRIDENT,
		/** 按一下就丟出去。 */
		THROW;

		/** 拿在手上對人射的武器(弓、弩、三叉戟)，不是丟一次就沒了的消耗品。 */
		public boolean weapon() {
			return this != THROW;
		}
	}

	/** 落地的後果。 */
	public enum Landing {
		/** 只有打中。 */
		HIT,
		/** 把丟的人傳送過去(終界珍珠)。 */
		TELEPORT,
		/** 在落點周圍潑出藥水效果(噴濺、滯留藥水)。 */
		SPLASH
	}
}
