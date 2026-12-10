package blockagent.game.tasks.move;


import net.minecraft.world.InteractionHand;
import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.tasks.Task;
import blockagent.core.items.ItemMatcher;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.item.component.Consumable;

import java.util.LinkedHashMap;
import java.util.Map;

/** 進食或飲用消耗品(docs/SPEC.md S4.2c)：拿到手上、按住使用鍵直到消耗完成並回報狀態效果變化。 */
public final class EatTask extends Task {
	/** 消耗後多等 2 tick 讓伺服器同步狀態效果封包(ClientboundUpdateMobEffect / RemoveMobEffect)。 */
	private static final int EFFECT_SYNC_TICKS = 2;
	/** 按下使用鍵後這麼多 tick 內要開始吃(客戶端當下就會開始)；還沒開始就是吃不下(已經飽了、不是消耗品)。 */
	private static final int START_TICKS = 5;

	private final Item item;
	private final ItemMatcher matcher;
	private final boolean drink;
	private int startCount;
	private int startFood;
	private Map<String, int[]> startEffects = Map.of();

	public EatTask(Agent agent, Item item) {
		this(agent, item, ItemMatcher.ANY, item.getDefaultInstance().get(DataComponents.CONSUMABLE));
	}

	public EatTask(Agent agent, Item item, ItemMatcher matcher, Consumable consumable) {
		super(agent, "eat");
		this.item = item;
		this.matcher = matcher == null ? ItemMatcher.ANY : matcher;
		this.drink = consumable != null && consumable.animation() == ItemUseAnimation.DRINK;
		int consumeTicks = consumable != null ? consumable.consumeTicks() : 32;
		this.timeoutTicks = Math.max(20 * 5, consumeTicks + 60);
	}

	@Override
	public String describe() {
		return (drink ? "喝 " : "吃 ") + name(item);
	}

	@Override
	public String progress() {
		return "item=" + Inv.id(item);
	}

	@Override
	protected void start(Minecraft mc) {
		startCount = Inv.countWithOffhand(mc.player, item, matcher);
		startFood = mc.player.getFoodData().getFoodLevel();
		startEffects = snapshotEffects(mc.player.getActiveEffects());
	}

	private boolean consumed(Minecraft mc) {
		return Inv.countWithOffhand(mc.player, item, matcher) < startCount;
	}

	/**
	 * 拿到手上 → 按住使用鍵直到少了一個 → 等狀態效果同步。被打斷時使用鍵會鬆開：回來時已經少了一個就只等同步，
	 * 否則重新拿起來從頭吃。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		Outcome cannot = Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "could not consume (already full, or not consumable)");
		Step chew = Steps.seq(
			m -> agent.hands.holdBest(m, item, matcher) ? Outcome.OK : Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no " + Inv.id(item) + " in inventory"),
			Steps.run(m -> agent.hands.startUsing(m, InteractionHand.MAIN_HAND)),
			Wait.until(m -> consumed(m) || m.player.isUsingItem()).atMost(START_TICKS).orFail(_ -> cannot),
			Steps.guard(m -> consumed(m) || m.player.isUsingItem() ? Outcome.OK : cannot, Wait.until(this::consumed)));
		Step holding = Steps.during(chew, m -> {
			agent.hands.keepUsing(m);
			return Outcome.PENDING;
		});
		return Steps.seq(
			Steps.defer(() -> consumed(Minecraft.getInstance()) ? null : Steps.onRelease(holding, agent.hands::stopUsing)),
			Steps.run(agent.hands::stopUsing),
			Wait.until(_ -> true).atLeast(EFFECT_SYNC_TICKS));
	}

	@Override
	protected String result(Minecraft mc) {
		Map<String, int[]> afterEffects = snapshotEffects(mc.player.getActiveEffects());
		Kv kv = Kv.of().put(drink ? "drank" : "ate", Inv.id(item)).put("food_before", startFood);
		if (effectsChanged(startEffects, afterEffects)) {
			kv.put("effects", Fmt.effects(mc.player.getActiveEffects()));
		}
		return kv.toString();
	}

	static Map<String, int[]> snapshotEffects(java.util.Collection<MobEffectInstance> effects) {
		Map<String, int[]> map = new LinkedHashMap<>();
		for (MobEffectInstance e : effects) {
			String name = e.getEffect().getRegisteredName();
			int dur = e.isInfiniteDuration() ? Integer.MAX_VALUE : e.getDuration();
			map.put(name, new int[]{e.getAmplifier(), dur});
		}
		return map;
	}

	/** 狀態效果有沒有實際改變(新增、移除、等級變化或持續時間延長，排除自然倒數)。 */
	public static boolean effectsChanged(Map<String, int[]> before, Map<String, int[]> after) {
		if (!before.keySet().equals(after.keySet())) return true;
		for (var en : after.entrySet()) {
			int[] b = before.get(en.getKey());
			int[] a = en.getValue();
			if (b == null || a[0] != b[0] || a[1] > b[1]) return true;
		}
		return false;
	}
}
