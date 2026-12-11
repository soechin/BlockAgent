package blockagent.game.reflex;

import blockagent.game.act.Bite;
import java.util.function.BooleanSupplier;
import blockagent.game.act.Hands;
import blockagent.game.scan.SurvivalScan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.Item;

/** 進食：附近沒有威脅，餓了、血到停手線或中毒，而且有適合的食物；那種食物少一個就結束。 */
final class EatReflex implements Reflex {
	private final Hands hands;
	private final BooleanSupplier taskEatsByItself;
	private final Bite bite;
	/** 接手時挑不出食物：沒得吃，馬上結束。 */
	private boolean nothingToEat;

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
		Item food = SurvivalScan.pickFood(mc);
		nothingToEat = food == null;
		if (food != null) bite.start(mc, food);
	}

	@Override
	public String finished(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		return nothingToEat || bite.swallowed(mc) || (!p.isUsingItem() && activeTicks > 5) || activeTicks > 60 ? "done" : null;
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
		return Ending.resume("eat").keepNav();
	}

	@Override
	public void stop(Minecraft mc) {
		bite.forget();
	}
}
