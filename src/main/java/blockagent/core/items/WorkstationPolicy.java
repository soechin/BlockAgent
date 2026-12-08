package blockagent.core.items;

import java.util.ArrayList;
import java.util.List;

/**
 * 工作站任務(附魔台、鐵砧、砂輪、熔爐燃料與釀造台)的純邏輯判斷(docs/SPEC.md S4.2e–S4.2h、S4.2l)，
 * 不依賴 Minecraft 客戶端類別，便於單元測試。
 */
public final class WorkstationPolicy {
	/** 原版鐵砧經驗等級花費上限(>=40 在生存模式為 Too Expensive)。 */
	public static final int ANVIL_MAX_COST = 39;

	private WorkstationPolicy() {
	}

	/** 附魔台單格預覽項目。 */
	public record EnchantOffer(int option, int level, int lapis, String clue, int clueLevel) {
		public String format() {
			StringBuilder sb = new StringBuilder();
			sb.append(option).append(":lv").append(level).append("(lapis=").append(lapis);
			if (clue != null && !clue.isEmpty()) {
				sb.append(",clue=").append(clue);
				if (clueLevel > 0) sb.append(':').append(clueLevel);
			}
			return sb.append(')').toString();
		}
	}

	/** 附魔台預覽結果摘要。 */
	public record EnchantPreview(List<EnchantOffer> offers, int maxLevel, String summary) {
		public boolean hasAny() {
			return !offers.isEmpty();
		}
	}

	/** 依附魔台同步的三格資料組出預覽摘要與最高可用等級(便於驗證 15 書架達 30 級)。 */
	public static EnchantPreview buildEnchantPreview(int[] costs, String[] clues, int[] clueLevels) {
		List<EnchantOffer> offers = new ArrayList<>(3);
		int maxLevel = 0;
		for (int i = 0; i < 3; i++) {
			int lv = costs != null && i < costs.length ? costs[i] : 0;
			if (lv <= 0) continue;
			if (lv > maxLevel) maxLevel = lv;
			String clue = clues != null && i < clues.length ? clues[i] : null;
			int clueLv = clueLevels != null && i < clueLevels.length ? clueLevels[i] : 0;
			offers.add(new EnchantOffer(i + 1, lv, i + 1, clue, clueLv));
		}
		List<String> parts = new ArrayList<>(offers.size());
		for (EnchantOffer o : offers) parts.add(o.format());
		return new EnchantPreview(List.copyOf(offers), maxLevel, String.join(";", parts));
	}

	/** 附魔台 3 格資料是否已同步就緒(至少 1 格有等級需求，且對應 clue 已非預設 -1)。 */
	public static boolean enchantOffersReady(int[] costs, int[] clueIds) {
		if (costs == null || costs.length < 3) return false;
		boolean any = false;
		for (int i = 0; i < 3; i++) {
			if (costs[i] > 0) {
				any = true;
				if (clueIds != null && i < clueIds.length && clueIds[i] < 0) return false;
			}
		}
		return any;
	}

	/** 原版鐵砧在非創造模式下 cost >= 40 不可執行(Too Expensive)。 */
	public static boolean anvilTooExpensive(int cost, boolean creative) {
		return !creative && cost > ANVIL_MAX_COST;
	}

	/** 檢查兩格輸入(鐵砧、砂輪)是否有兩個獨立可取用的物品(避免兩項都匹配到同一格單件物品)。 */
	public static boolean hasDistinctInputs(int firstCount, int secondCount, int unionCount) {
		return firstCount >= 1 && secondCount >= 1 && unionCount >= 2;
	}

	/**
	 * 熔爐自動選燃料(S4.2e)：優先選與原料不同種的燃料；若沒有其他燃料，
	 * 原料本身可燃且扣除要燒的 {@code smeltCount} 後剩餘量足以支撐 {@code fuelNeeded} 時，允許以剩餘原料當燃料。
	 */
	public static boolean canUseInputAsFallbackFuel(boolean inputIsFuel, int haveInput, int smeltCount, int fuelNeeded) {
		return inputIsFuel && fuelNeeded > 0 && haveInput - smeltCount >= fuelNeeded;
	}

	/** 普通熔爐每件烹煮 tick(原版 smelting 配方 {@code cookingtime=200}，即 {@code AbstractFurnaceBlockEntity.BURN_TIME_STANDARD})。 */
	public static final int FURNACE_COOK_TICKS = 200;
	/** 高爐與煙燻爐每件烹煮 tick(S4.2e：加速爐速度兩倍、燃料燃燒時間折半，一個燃料燒的件數相同)。 */
	public static final int FAST_COOK_TICKS = FURNACE_COOK_TICKS / 2;

	public static int cookTicks(boolean fastFurnace) {
		return fastFurnace ? FAST_COOK_TICKS : FURNACE_COOK_TICKS;
	}

	/** {@code fuels} 個燃料(每個燒 {@code burnTicks})在普通熔爐速度下夠燒幾件(加速爐相同)。 */
	public static int itemsForFuel(int fuels, int burnTicks) {
		if (fuels <= 0 || burnTicks <= 0) return 0;
		return (int) Math.min(Integer.MAX_VALUE, (long) fuels * burnTicks / FURNACE_COOK_TICKS);
	}

	/**
	 * 多爐分批的最小單位：剛好燒完整數個燃料的最少件數({@code n * 200} 是燃燒時間的倍數，例如煤 8、木板 3、木棍 1)，
	 * 每批都是這個倍數時分到幾座爐都不多耗燃料；不超過 {@code cap}(一格原料的上限)。
	 */
	public static int smeltUnit(int burnTicks, int cap) {
		if (burnTicks <= 0) return 1;
		int unit = burnTicks / gcd(burnTicks, FURNACE_COOK_TICKS);
		return Math.max(1, Math.min(unit, cap));
	}

	private static int gcd(int a, int b) {
		while (b != 0) {
			int t = a % b;
			a = b;
			b = t;
		}
		return a;
	}

	/**
	 * {@code smelt} 開爐後判斷這座能不能放料，回傳略過原因(能用回 null)：原料格一定要空(不併入、不混料)；
	 * 產物格有東西時只有自己的爐子({@code mine}：自有或放著自己的批次)且背包收得下才先收走再用；
	 * 別人的爐子正在燒視為有人在用；燃料格要空、同種，或是能取回的自家殘留燃料。
	 */
	public static String furnaceBusyReason(boolean mine, boolean lit, boolean inputEmpty, boolean outputEmpty,
										   boolean outputTakable, boolean fuelUsable) {
		if (!inputEmpty) return "input";
		if (!outputEmpty && !(mine && outputTakable)) return "output";
		if (!mine && lit) return "lit";
		if (!fuelUsable) return "fuel";
		return null;
	}

	/** 一座熔爐的分批條件：每件烹煮 tick 與這次最多能放幾件。 */
	public record SmeltLane(int cookTicks, int capacity) {
	}

	/**
	 * 把 {@code remaining} 件依 {@code unit} 一批批分給放進去後最早燒完的熔爐(同時燒完給排在前面的)，
	 * 每座不超過容量；最後不足一批的零頭照樣分。回傳與 {@code lanes} 對應的件數，容量都滿時剩下的不分。
	 */
	public static int[] splitSmelt(int remaining, int unit, List<SmeltLane> lanes) {
		int[] out = new int[lanes.size()];
		int left = Math.max(0, remaining);
		int step = Math.max(1, unit);
		while (left > 0) {
			int best = -1;
			long bestFinish = Long.MAX_VALUE;
			for (int i = 0; i < lanes.size(); i++) {
				SmeltLane lane = lanes.get(i);
				int chunk = Math.min(Math.min(step, left), lane.capacity() - out[i]);
				if (chunk <= 0) continue;
				long finish = (long) (out[i] + chunk) * lane.cookTicks();
				if (finish < bestFinish) {
					best = i;
					bestFinish = finish;
				}
			}
			if (best < 0) break;
			int chunk = Math.min(Math.min(step, left), lanes.get(best).capacity() - out[best]);
			out[best] += chunk;
			left -= chunk;
		}
		return out;
	}

	/** 候選釀造台(S4.2l)：{@code hasBottles} 取自方塊狀態的三個瓶子格。 */
	public record StandCandidate<T>(T target, boolean hasBottles, boolean owned, double distSq) {
	}

	/** {@code brew} 自動找台：只挑瓶子格全空的台，自有優先，同層取最近；全都放著瓶子時回 null。 */
	public static <T> T selectBrewingStand(List<StandCandidate<T>> candidates) {
		StandCandidate<T> best = null;
		for (StandCandidate<T> c : candidates) {
			if (c.hasBottles()) continue;
			if (best == null || (c.owned() && !best.owned())
				|| (c.owned() == best.owned() && c.distSq() < best.distSq())) {
				best = c;
			}
		}
		return best == null ? null : best.target();
	}

	/** 釀造等待中的判斷結果。 */
	public enum BrewState {WAITING, DONE, NOT_STARTED, INTERRUPTED}

	/** 放完瓶子和藥材後最多等多少 tick 讓釀造台開始釀(伺服器下一 tick 就會開始，留同步餘裕)。 */
	public static final int BREW_START_TICKS = 40;

	/**
	 * 判斷釀造進度(S4.2l)。
	 *
	 * @param brewTicks      釀造台剩餘的釀造 tick(0 表示沒在釀)
	 * @param seenBrewing    放好之後是否看過 {@code brewTicks > 0}
	 * @param bottlesPresent 放進去的瓶子格都還有東西
	 * @param bottlesChanged 放進去的瓶子都已變成別的藥水
	 * @param waited         放好之後等了幾 tick
	 */
	public static BrewState brewState(int brewTicks, boolean seenBrewing, boolean bottlesPresent, boolean bottlesChanged, int waited) {
		if (!bottlesPresent) return BrewState.INTERRUPTED;
		if (bottlesChanged) return BrewState.DONE;
		if (brewTicks > 0) return BrewState.WAITING;
		if (seenBrewing) return BrewState.INTERRUPTED;
		return waited > BREW_START_TICKS ? BrewState.NOT_STARTED : BrewState.WAITING;
	}

	/** 釀造進度百分比；沒在釀時為 0。 */
	public static int brewProgressPercent(int brewTicks, int totalTicks) {
		if (brewTicks <= 0 || totalTicks <= 0) return 0;
		return Math.max(0, Math.min(100, Math.round((totalTicks - brewTicks) * 100f / totalTicks)));
	}
}
