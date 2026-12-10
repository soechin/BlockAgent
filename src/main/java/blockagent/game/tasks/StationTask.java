package blockagent.game.tasks;

import blockagent.game.scan.Reach;
import blockagent.core.result.Outcome;
import blockagent.game.act.Action;
import blockagent.game.act.Confirm;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.WalkTo;
import net.minecraft.world.phys.Vec3;
import blockagent.game.act.Moves;
import blockagent.game.act.MenuOps;
import blockagent.core.items.ItemMatcher;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 走到某個方塊並使用它：睡覺(sleep)、箱子看內容/放/拿東西(chest action=list|put|take)。
 * 箱子操作支援 {@link ItemMatcher} 屬性篩選與副手換回(S4.2d、S4.2e)。
 */
public final class StationTask extends Task {
	/** 離床多近就不必再走(格，量到床腳底面中心)：躺上床的距離限制是 2 格多一點，留一點餘裕。 */
	private static final double BED_NEAR = 2.0;
	/** 走到床邊最多花多久；超過就當到不了(1 分鐘)。 */
	private static final int BED_WALK_MAX_TICKS = 20 * 60;
	/** 按下床以後過幾個 tick 才採信「不能睡」的系統訊息：更早的訊息可能是按之前留下的。 */
	private static final int SLEEP_MESSAGE_MIN_TICKS = 2;

	public enum Mode {SLEEP, CHEST_LIST, CHEST_PUT, CHEST_TAKE}

	public record ChestEntry(String key, Item item, ItemMatcher matcher, int count) {
	}

	private final Mode mode;
	private final BlockPos pos;
	private final List<ChestEntry> entries;
	private final Predicate<ItemStack> pullOffhandKeep;
	private final Map<String, Integer> moved = new LinkedHashMap<>();
	/** 已經對床按了右鍵、在等躺下：這段期間伺服器回的系統訊息就是不能睡的原因。 */
	private boolean awaitingSleep;
	private boolean asleep;
	private String failMessage;
	private String contents;

	public StationTask(Agent agent, Mode mode, BlockPos pos, List<ChestEntry> entries, Predicate<ItemStack> pullOffhandKeep) {
		super(agent, mode == Mode.SLEEP ? "sleep" : "chest");
		events.whenSystemMessage(this::onSystemMessage);
		this.mode = mode;
		this.pos = pos.immutable();
		this.entries = entries == null ? List.of() : List.copyOf(entries);
		this.pullOffhandKeep = pullOffhandKeep;
	}

	@Override
	public String describe() {
		return switch (mode) {
			case SLEEP -> "去睡覺";
			case CHEST_LIST -> "查看箱子";
			case CHEST_PUT -> "放東西進箱子";
			case CHEST_TAKE -> "從箱子拿東西";
		};
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("pos", Fmt.pos(pos));
		if (mode == Mode.SLEEP) return kv.put("state", asleep ? "asleep" : "walking").toString();
		if (mode == Mode.CHEST_LIST) return kv.toString();
		return kv.put("moved", Kv.counts(moved)).toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (mode == Mode.SLEEP) return;
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!agent.hands.emptyOffhand(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then chest again");
			}
		}
	}

	@Override
	protected Step flow(Minecraft mc) {
		if (mode == Mode.SLEEP) {
			return Steps.seq(Steps.defer(this::walkToBed), Steps.perform(new LieDown()), Steps.run(_ -> asleep = true));
		}
		OpenMenu chest = new OpenMenu(this, agent.guard, pos, menu -> menu instanceof ChestMenu || menu instanceof ShulkerBoxMenu)
			.emptyHanded(agent.hands).failing("chest screen did not open at " + Fmt.pos(pos));
		return Steps.seq(chest.walkAndOpen(), chest.whileOpen(this::moveItems));
	}

	@Override
	protected String result(Minecraft mc) {
		return mode == Mode.SLEEP ? "asleep=true" : contents;
	}

	private void onSystemMessage(String text) {
		if (awaitingSleep) failMessage = text;
	}

	private Step walkToBed() {
		Minecraft mc = Minecraft.getInstance();
		Outcome unreachable = Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot reach " + Fmt.pos(pos));
		BlockPos spot = standSpotNear(mc, pos);
		java.util.function.Predicate<Minecraft> near = m -> m.player.position().distanceTo(Vec3.atBottomCenterOf(pos)) <= BED_NEAR;
		WalkTo walk = spot != null ? WalkTo.onto(this, spot, near, _ -> unreachable) : new WalkTo(this, pos, near, _ -> unreachable);
		return Steps.within(BED_WALK_MAX_TICKS, walk, _ -> unreachable);
	}

	/** 空手對床按右鍵，等自己躺下；伺服器不讓睡時會回一句系統訊息。 */
	private final class LieDown extends Action {
		@Override
		protected Confirm confirmation() {
			return Confirm.SLEEP_STARTED;
		}

		@Override
		protected boolean alreadyDone(Minecraft mc) {
			return mc.player.isSleeping();
		}

		@Override
		protected Outcome check(Minecraft mc) {
			awaitingSleep = false;
			failMessage = null;
			var state = mc.level.getBlockState(pos);
			if (!state.is(net.minecraft.tags.BlockTags.BEDS) || !blockagent.game.scan.Observation.bedUsable(mc.level, pos, state)) {
				return Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "bed cannot be used safely here");
			}
			return Outcome.OK;
		}

		@Override
		protected Outcome send(Minecraft mc) {
			agent.hands.hold(mc, ItemStack::isEmpty);
			Moves.useOn(mc, pos, Reach.faceToward(mc.player, pos));
			mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
			awaitingSleep = true;
			return Outcome.OK;
		}

		@Override
		protected Outcome confirm(Minecraft mc) {
			if (mc.player.isSleeping()) return Outcome.OK;
			if (failMessage != null && waitedTicks() > SLEEP_MESSAGE_MIN_TICKS) {
				return Outcome.refused(ErrorCode.NO_STATION, "cannot sleep: " + failMessage);
			}
			return Outcome.PENDING;
		}

		@Override
		protected Outcome expired(Minecraft mc) {
			return Outcome.timeout(ErrorCode.NO_STATION, "cannot sleep (not night, monsters nearby, or bed occupied)");
		}
	}

	/** 床旁邊一格可以站的位置(空氣、下面是實心方塊)。 */
	static BlockPos standSpotNear(Minecraft mc, BlockPos bed) {
		BlockPos best = null;
		double bd = Double.MAX_VALUE;
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
			BlockPos p = bed.relative(d);
			if (mc.level.getBlockState(p).isAir() && mc.level.getBlockState(p.above()).isAir()
				&& mc.level.getBlockState(p.below()).isFaceSturdy(mc.level, p.below(), net.minecraft.core.Direction.UP)) {
				double dd = p.distSqr(mc.player.blockPosition());
				if (dd < bd) {
					bd = dd;
					best = p;
				}
			}
		}
		return best;
	}

	/** 照清單放或拿；被打斷前已經搬的不重搬。沒搬齊算失敗，但照實回報箱子現在的內容。 */
	private Outcome moveItems(Minecraft mc) {
		AbstractContainerMenu m = mc.player.containerMenu;
		for (ChestEntry e : entries) {
			int want = e.count() - moved.getOrDefault(e.key(), 0);
			if (want <= 0) continue;
			int got = mode == Mode.CHEST_PUT ? put(mc, m, e, want) : take(mc, m, e, want);
			moved.merge(e.key(), got, Integer::sum);
		}
		contents = contents(m);
		boolean all = entries.stream().allMatch(e -> moved.getOrDefault(e.key(), 0) >= e.count());
		if (mode == Mode.CHEST_LIST || all) return Outcome.OK;
		return Outcome.unmet(ErrorCode.MISSING_MATERIALS,
			"moved only part of the items (not enough, chest full, or blocked by a rule); " + contents);
	}

	/** 箱子目前的內容(同種合併)和空格數，例如 {@code contents=oak_log:12,torch:5 free=20}；附魔等特殊物品另外列出。 */
	private static String contents(AbstractContainerMenu m) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		List<String> special = new ArrayList<>();
		int free = 0;
		for (int i : MenuOps.containerSlots(m)) {
			ItemStack s = m.getSlot(i).getItem();
			if (s.isEmpty()) {
				free++;
				continue;
			}
			counts.merge(Inv.id(s), s.getCount(), Integer::sum);
			boolean notable = Fmt.props(s).stream().anyMatch(prop -> !prop.startsWith("dur="));
			if (notable && special.size() < 8) special.add(Fmt.item(s));
		}
		Kv kv = Kv.of().put("contents", Kv.counts(counts)).put("free", free);
		if (!special.isEmpty()) kv.put("special", String.join(",", special));
		return kv.toString();
	}

	private int put(Minecraft mc, AbstractContainerMenu m, ChestEntry e, int want) {
		Comparator<ItemStack> order = e.matcher().durPref() == ItemMatcher.DurPref.NONE
			? null : (a, b) -> e.matcher().comparePreference(Inv.infoOf(a), Inv.infoOf(b));
		int movedNow = 0;
		for (int target : MenuOps.containerSlots(m)) {
			if (movedNow >= want) break;
			ItemStack t = m.getSlot(target).getItem();
			if (!t.isEmpty() && (!t.is(e.item()) || t.getCount() >= t.getMaxStackSize())) continue;
			int room = t.isEmpty() ? e.item().getDefaultMaxStackSize() : t.getMaxStackSize() - t.getCount();
			movedNow += MenuOps.placeInto(mc, m, target, s -> Inv.matches(s, e.item(), e.matcher()), order, Math.min(room, want - movedNow));
		}
		return movedNow;
	}

	private int take(Minecraft mc, AbstractContainerMenu m, ChestEntry e, int want) {
		Predicate<ItemStack> pred = s -> Inv.matches(s, e.item(), e.matcher());
		int before = MenuOps.countInPlayer(m, pred);
		List<Integer> srcs = new ArrayList<>();
		for (int src : MenuOps.containerSlots(m)) {
			if (pred.test(m.getSlot(src).getItem())) srcs.add(src);
		}
		if (e.matcher().durPref() != ItemMatcher.DurPref.NONE && srcs.size() > 1) {
			srcs.sort((a, b) -> e.matcher().comparePreference(Inv.infoOf(m.getSlot(a).getItem()), Inv.infoOf(m.getSlot(b).getItem())));
		}
		for (int src : srcs) {
			int now = MenuOps.countInPlayer(m, pred) - before;
			if (now >= want) break;
			ItemStack s = m.getSlot(src).getItem();
			if (!pred.test(s)) continue;
			if (s.getCount() <= want - now) {
				MenuOps.quickMove(mc, m, src);
			} else {
				Inv.click(mc, m, src, 0, ContainerInput.PICKUP);
				int left = want - now;
				for (int i : MenuOps.playerSlots(m)) {
					if (left <= 0 || m.getCarried().isEmpty()) break;
					ItemStack d = m.getSlot(i).getItem();
					if (d.isEmpty() || !ItemStack.isSameItemSameComponents(d, m.getCarried())) continue;
					int k = Math.min(left, d.getMaxStackSize() - d.getCount());
					for (int j = 0; j < k; j++) Inv.click(mc, m, i, 1, ContainerInput.PICKUP);
					left -= k;
				}
				if (left > 0 && !m.getCarried().isEmpty()) {
					for (int i : MenuOps.playerSlots(m)) {
						if (m.getSlot(i).hasItem()) continue;
						for (int k = 0; k < left; k++) Inv.click(mc, m, i, 1, ContainerInput.PICKUP);
						break;
					}
				}
				Inv.click(mc, m, src, 0, ContainerInput.PICKUP);
			}
		}
		return MenuOps.countInPlayer(m, pred) - before;
	}
}
