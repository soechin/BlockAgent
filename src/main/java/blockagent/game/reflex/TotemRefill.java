package blockagent.game.reflex;

import java.util.function.LongSupplier;
import java.util.function.BooleanSupplier;
import blockagent.core.EventQueue;
import blockagent.game.act.Hands;
import blockagent.core.Event;
import blockagent.core.reflex.TotemWatch;
import blockagent.game.ActionLog;
import blockagent.game.Inv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * 副手的不死圖騰用掉了：背包還有就馬上換一顆到副手(不管有沒有任務或反射在跑，下一次致命傷隨時會來)，
 * 並立刻通知 AI 剛剛差點死掉、還剩幾顆。
 */
final class TotemRefill implements Watch {
	private final Hands hands;
	private final ActionLog log;
	private final EventQueue events;
	private final BooleanSupplier sessionRunning;
	private final LongSupplier clock;
	private final TotemWatch totemWatch = new TotemWatch();

	TotemRefill(Hands hands, ActionLog log, EventQueue events, BooleanSupplier sessionRunning, LongSupplier clock) {
		this.hands = hands;
		this.log = log;
		this.events = events;
		this.sessionRunning = sessionRunning;
		this.clock = clock;
	}

	/** 本地玩家的圖騰發動了(原版封包)。 */
	void activated(LocalPlayer player) {
		if (!sessionRunning.getAsBoolean() || player.getMainHandItem().is(Items.TOTEM_OF_UNDYING)) return;
		totemWatch.activated(clock.getAsLong());
	}

	@Override
	public void tick(Minecraft mc, Reflexes.Kind active) {
		LocalPlayer p = mc.player;
		ItemStack off = p.getOffhandItem();
		var step = totemWatch.tick(clock.getAsLong(), off.is(Items.TOTEM_OF_UNDYING), off.isEmpty(),
			Inv.find(p, s -> s.is(Items.TOTEM_OF_UNDYING)) >= 0);
		boolean refilled = step.refill() && hands.fillOffhand(mc, s -> s.is(Items.TOTEM_OF_UNDYING));
		if (refilled) log.log(ActionLog.Source.reflex, "totem_refill", "offhand");
		if (!step.justUsed()) return;
		int left = Inv.countWithOffhand(p, Items.TOTEM_OF_UNDYING);
		String offhand = refilled ? "refilled" : step.refill() ? "refilling" : "empty";
		events.add("totem_used", Event.Level.URGENT, "a totem of undying saved you from death | totems_left=" + left
			+ " offhand=" + offhand + " hp=" + Math.round(p.getHealth()) + " | hint=get away from the danger and heal before going on");
	}
}
