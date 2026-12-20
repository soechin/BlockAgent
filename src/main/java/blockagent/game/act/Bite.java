package blockagent.game.act;

import blockagent.game.Inv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;

/**
 * 一口食物：拿到主手、按住使用鍵，吃到這一口結束。進食反射、撤退回血、戰鬥中找空檔吃、龍戰休息都用它，
 * 「正在吃哪一種、吃完了沒」只在這裡判斷。只認開始時的那一種：改看「現在最適合的食物」會換成別種，數量一比就誤判吃完了。
 */
public final class Bite {
	private final Hands hands;
	/** 正在吃的那一種；這一口結束或放棄後是 null。 */
	private Item food;
	/** 最近一次開始吃的那一種：這一口結束後還留著，伺服器晚一點才同步背包時照樣比得出吞下去了沒。 */
	private Item tried;
	private int startCount;

	public Bite(Hands hands) {
		this.hands = hands;
	}

	/** 拿出這種食物開始吃；拿不出來回傳 false，什麼都不記。 */
	public boolean start(Minecraft mc, Item item) {
		if (!hands.hold(mc, s -> s.getItem() == item)) return false;
		food = item;
		tried = item;
		startCount = Inv.count(mc.player, item);
		hands.startUsing(mc, InteractionHand.MAIN_HAND);
		return true;
	}

	/** 開始過一口，還沒結束也還沒放棄。 */
	public boolean started() {
		return food != null;
	}

	/** 這一口還在吃就續按使用鍵並回傳 true；吃完或被打斷回傳 false，這一口到此為止。 */
	public boolean chew(Minecraft mc) {
		if (food == null) return false;
		LocalPlayer p = mc.player;
		if (p.isUsingItem() && p.getUseItem().is(food)) {
			hands.keepUsing(mc);
			return true;
		}
		food = null;
		return false;
	}

	/** 最近開始的這一口吞下去了：開始時的那一種少了一個(這一口已經結束也算)。 */
	public boolean swallowed(Minecraft mc) {
		return tried != null && Inv.count(mc.player, tried) < startCount;
	}

	/** 不吃了：放開使用鍵。沒在吃就什麼都不做。 */
	public void stop(Minecraft mc) {
		tried = null;
		if (food == null) return;
		hands.stopUsing(mc);
		food = null;
	}

	/** 只丟掉狀態，不碰使用鍵(使用者暫停、換一次新的開始)。 */
	public void forget() {
		food = null;
		tried = null;
	}
}
