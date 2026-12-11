package blockagent.core.combat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/**
 * 來襲時間表：接下來會從誰那裡、在幾 tick 後受到哪一種攻擊。每 tick 由觀測(怪走過來要多久、牠的揮擊冷卻、飛來的箭與火球、
 * 拉弓的進度)算一次，「還有多久會挨打」都問這裡，不各自再算。
 * <p>
 * 准入規則是 {@link #clearFor}：一個動作要佔用幾 tick(舉盾預熱、起跳到落下、放一箭)，這段時間內沒有它應付不了的攻擊會到，才可以開始。
 */
public final class Incoming {
	/** 沒有這種攻擊。 */
	public static final int NEVER = Integer.MAX_VALUE;

	public static final Incoming NONE = new Incoming(List.of());

	public enum Kind {
		/** 走過來打的。 */
		MELEE,
		/** 飛過來打的(惱鬼、幻翼)：追不到也躲不掉。 */
		DIVE,
		/** 苦力怕走到會膨脹的距離。 */
		BLAST,
		/** 箭(已射出或還在拉弓)。 */
		ARROW,
		/** 帶效果的投射物(三叉戟、藥水、風彈這類)。 */
		HAZARD,
		/** 火球、小火球：打中會點火。 */
		FIREBALL;

		public boolean ranged() {
			return this == ARROW || this == HAZARD || this == FIREBALL;
		}

		/** 用走的過來(站位退得開)。 */
		public boolean walks() {
			return this == MELEE || this == BLAST;
		}
	}

	/**
	 * 一次會到的攻擊。
	 *
	 * @param source    攻擊者的實體編號；不知道是誰是 -1
	 * @param eta       幾 tick 後到；連發中、看不出下一發何時來是 {@link #NEVER}
	 * @param volley    連發中(烈焰使者)：這一發之後緊接著還有，中間沒有空檔可以做別的事
	 * @param dx        來向(從自己指向攻擊來的地方)的水平單位向量；不知道是 0
	 * @param dz        同上
	 * @param blockable 盾擋得住，而且看得出何時該舉(會揮手的近戰怪、投射物)；用身體撞的、飛撲的、爆炸不算
	 * @param dodgeable 側移閃得開(直線飛的箭、走過來的怪)；連發、追蹤、飛撲的閃不開
	 * @param ignites   沒擋下會著火(火球，或著火的怪貼上來)
	 */
	public record Hit(int source, Kind kind, int eta, boolean volley, double dx, double dz, boolean blockable, boolean dodgeable,
		boolean ignites) {
		/** 只知道誰、哪一種、多久到：來向不明，擋不擋得住、閃不閃得開照種類的通例。 */
		public Hit(int source, Kind kind, int eta, boolean volley) {
			this(source, kind, eta, volley, 0, 0, kind != Kind.DIVE && kind != Kind.BLAST, kind == Kind.ARROW || kind.walks(),
				kind == Kind.FIREBALL);
		}

		/** 補上來向(不必先正規化)；水平分量太小看不出方向就維持不明。 */
		public Hit from(double x, double z) {
			double len = Math.hypot(x, z);
			if (len * len <= 1e-4) return this;
			return new Hit(source, kind, eta, volley, x / len, z / len, blockable, dodgeable, ignites);
		}

		public Hit blockable(boolean value) {
			return new Hit(source, kind, eta, volley, dx, dz, value, dodgeable, ignites);
		}

		public Hit dodgeable(boolean value) {
			return new Hit(source, kind, eta, volley, dx, dz, blockable, value, ignites);
		}

		public Hit ignites(boolean value) {
			return new Hit(source, kind, eta, volley, dx, dz, blockable, dodgeable, value);
		}

		public boolean ranged() {
			return kind.ranged();
		}

		public boolean hasDirection() {
			return dx != 0 || dz != 0;
		}

		/**
		 * 沒擋下有多痛(挑舉盾朝向用)：火球帶 5 秒點火與地面著火最痛(4)，其次是帶效果的投射物(3)、箭(2)、一般近戰(1)。
		 * 著火的怪在放盾砍一下的時間內就會貼上來，當成帶效果的投射物。
		 */
		public int severity() {
			return switch (kind) {
				case FIREBALL -> 4;
				case HAZARD -> 3;
				case ARROW -> 2;
				default -> ignites && eta <= Busy.STRIKE_THEN_GUARD_VS_SWING ? 3 : 1;
			};
		}
	}

	private final List<Hit> hits;

	private Incoming(List<Hit> hits) {
		this.hits = hits;
	}

	public static Incoming of(List<Hit> hits) {
		if (hits.isEmpty()) return NONE;
		List<Hit> sorted = new ArrayList<>(hits);
		sorted.sort(Comparator.comparingInt(Hit::eta));
		return new Incoming(List.copyOf(sorted));
	}

	public List<Hit> hits() {
		return hits;
	}

	/** 符合條件的攻擊最快幾 tick 後到；沒有回傳 {@link #NEVER}。 */
	public int next(Predicate<Hit> which) {
		for (Hit h : hits) if (which.test(h)) return h.eta();
		return NEVER;
	}

	/** 這個攻擊者最快幾 tick 後打到；牠不在表上回傳 {@link #NEVER}。 */
	/** 符合條件、最快到的那一次攻擊；沒有回傳 null(同時到取先登記的)。 */
	public Hit soonest(Predicate<Hit> which) {
		Hit first = null;
		for (Hit h : hits()) if (which.test(h) && (first == null || h.eta() < first.eta())) first = h;
		return first;
	}

	public int from(int source) {
		return next(h -> h.source() == source);
	}

	/** 遠程攻擊(箭、火球、拉弓推算、烈焰使者下一發)最快幾 tick 後到。 */
	public int nextRanged() {
		return next(Hit::ranged);
	}

	/** 走過來的近戰怪(含苦力怕)最快幾 tick 後打得到站在原地的自己。 */
	public int nextMelee() {
		return next(h -> h.kind().walks());
	}

	/**
	 * 准入規則：接下來 {@code busyTicks} 個 tick 內(第 0 到 {@code busyTicks - 1} tick)沒有符合條件的攻擊會到。
	 * 連發中的攻擊者隨時會再打一發，一律算會到。
	 */
	public boolean clearFor(int busyTicks, Predicate<Hit> which) {
		for (Hit h : hits) {
			if (which.test(h) && (h.volley() || h.eta() < busyTicks)) return false;
		}
		return true;
	}

	/** {@link #clearFor} 只看走過來的近戰怪。 */
	public boolean meleeClearFor(int busyTicks) {
		return clearFor(busyTicks, h -> h.kind().walks());
	}

	/** {@link #clearFor} 只看遠程攻擊。 */
	public boolean rangedClearFor(int busyTicks) {
		return clearFor(busyTicks, Hit::ranged);
	}
}
