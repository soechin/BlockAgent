package blockagent.game.reflex;

import blockagent.game.act.Bite;
import java.util.function.BooleanSupplier;
import blockagent.game.act.Hands;
import blockagent.game.scan.SurvivalScan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.Item;

/**
 * 進食：附近沒有威脅，餓了、血到停手線或中毒，而且有適合的食物；那種食物少一個就結束。
 * 結果照實說：吞下去是 {@code done}，沒得吃是 {@code no_food}，拿不到手上是 {@code not_held}，
 * 這一口停了(被打斷、放開)或吃太久都沒少一個是 {@code not_swallowed}。
 */
final class EatReflex implements Reflex {
	/** 這麼多 tick 之後還沒在吃才算這一口停了：使用鍵按下後下一個 tick 才開始吃(沿用原本的門檻)。 */
	private static final int START_TICKS = 5;
	/** 吃了這麼久還沒吞下去就放棄：一般食物一口 32 tick(原版 {@code Consumable} 預設 1.6 秒)，留將近一倍。 */
	private static final int GIVE_UP_TICKS = 60;
	/**
	 * 這一口停了之後再等這麼久看食物有沒有少一個：伺服器吃完時停止使用與背包變化是兩個封包，
	 * 客戶端照到達順序處理，可能差一兩個 tick。設計取捨：給 5 tick(0.25 秒)，沒有量測；太短會把吞下去的說成沒吞下去。
	 */
	private static final int SWALLOW_SYNC_TICKS = 5;

	private final Hands hands;
	private final BooleanSupplier taskEatsByItself;
	private final Bite bite;
	/** 接手時就吃不了的原因(沒得吃、拿不到手上)，馬上結束；吃得了是 null。 */
	private String cannotEat;
	/** 看到這一口停了的那一刻(activeTicks)；還在吃是 -1。 */
	private int stoppedAt = -1;

	EatReflex(Hands hands, BooleanSupplier taskEatsByItself) {
		this.hands = hands;
		this.bite = new Bite(hands);
		this.taskEatsByItself = taskEatsByItself;
	}

	/** 接手的原因。態勢是恢復時吃(何時接手見 {@link ThreatResponse})；吃什麼照 {@code Survival.pickFood}。 */
	String why(Minecraft mc) {
		LocalPlayer p = mc.player;
		boolean low = SurvivalScan.hp(p) <= SurvivalScan.stopHp(mc) && !taskEatsByItself.getAsBoolean();
		return (low ? "hp=" + Math.round(SurvivalScan.hp(p)) + " " : "") + "food=" + p.getFoodData().getFoodLevel();
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		bite.forget();
		stoppedAt = -1;
		Item food = SurvivalScan.pickFood(mc);
		cannotEat = food == null ? "no_food" : bite.start(mc, food) ? null : "not_held";
	}

	@Override
	public String finished(Minecraft mc, int activeTicks) {
		if (cannotEat != null) return cannotEat;
		if (bite.swallowed(mc)) return "done";
		if (activeTicks > GIVE_UP_TICKS) return "not_swallowed";
		LocalPlayer p = mc.player;
		if (p.isUsingItem() || activeTicks <= START_TICKS) return null;
		if (stoppedAt < 0) stoppedAt = activeTicks;
		return activeTicks - stoppedAt >= SWALLOW_SYNC_TICKS ? "not_swallowed" : null;
	}

	@Override
	public String act(Minecraft mc, int ticks) {
		bite.chew(mc);
		return null;
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		hands.stopUsing(mc);
		bite.forget();
		return Ending.resume("eat");
	}

	@Override
	public void stop(Minecraft mc) {
		bite.forget();
	}
}
