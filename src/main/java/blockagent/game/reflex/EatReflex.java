package blockagent.game.reflex;

import java.util.function.Function;
import blockagent.core.combat.Posture;
import net.minecraft.world.InteractionHand;
import java.util.function.BooleanSupplier;
import blockagent.game.act.Hands;
import blockagent.game.Inv;
import blockagent.game.scan.SurvivalScan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.Item;

/** 進食：附近沒有威脅，餓了、血到停手線或中毒，而且有適合的食物；那種食物少一個就結束。 */
final class EatReflex implements Reflex {
	private final Hands hands;
	private final Function<Minecraft, Posture.Stance> stance;
	private final BooleanSupplier taskEatsByItself;
	/** 實際在吃的食物和開始時的數量：只看這一種(看「最好的食物」會換成別種，數量一比就誤判吃完了)。 */
	private Item eatingFood;
	private int eatStartCount;

	EatReflex(Hands hands, Function<Minecraft, Posture.Stance> stance, BooleanSupplier taskEatsByItself) {
		this.hands = hands;
		this.stance = stance;
		this.taskEatsByItself = taskEatsByItself;
	}

	/** 態勢是恢復時吃(附近沒有怪，餓了、血到停手線或中毒，而且有得吃)；吃什麼照 {@code Survival.pickFood}。 */
	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		if (stance.apply(mc) != Posture.Stance.RECOVER) return null;
		LocalPlayer p = mc.player;
		boolean low = SurvivalScan.hp(p) <= SurvivalScan.stopHp(mc) && !taskEatsByItself.getAsBoolean();
		return (low ? "hp=" + Math.round(SurvivalScan.hp(p)) + " " : "") + "food=" + p.getFoodData().getFoodLevel();
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		eatingFood = SurvivalScan.pickFood(mc);
		eatStartCount = eatingFood == null ? 0 : Inv.count(mc.player, eatingFood);
		if (eatingFood != null && hands.hold(mc, s -> s.getItem() == eatingFood)) hands.startUsing(mc, InteractionHand.MAIN_HAND);
	}

	@Override
	public String finished(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		boolean ate = eatingFood == null || Inv.count(p, eatingFood) < eatStartCount;
		return ate || (!p.isUsingItem() && activeTicks > 5) || activeTicks > 60 ? "done" : null;
	}

	@Override
	public String act(Minecraft mc, int ticks) {
		hands.keepUsing(mc);
		return null;
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		hands.stopUsing(mc);
		eatingFood = null;
		return Ending.resume("eat").keepNav();
	}

	@Override
	public void stop(Minecraft mc) {
		eatingFood = null;
	}
}
