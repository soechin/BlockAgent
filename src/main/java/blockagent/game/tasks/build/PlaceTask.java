package blockagent.game.tasks.build;

import blockagent.game.step.Kit;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.Body;
import blockagent.game.act.Moves;
import blockagent.game.act.PlaceBlock;
import blockagent.game.act.Facing;
import blockagent.game.scan.Reach;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.tasks.Task;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 指定朝向、上下半或蹲下貼放一格(place_block 的 facing/half/sneak)。
 * 伺服器用上一次同步的視角與蹲下狀態決定放置，而點擊封包不帶視角與按鍵，
 * 所以先轉向/按住蹲下鍵等 3 tick 讓狀態送出去，再點；伺服器確認後讀方塊狀態驗證。
 */
public final class PlaceTask extends Task {
	/**
	 * 轉向、蹲下後等 3 tick 再點：視角與蹲下狀態在玩家每 tick 的更新裡才送出
	 * (javap 26.3 {@code LocalPlayer.tick} 送 {@code ServerboundPlayerInputPacket} 並呼叫 {@code sendPosition})，同一個 tick 就點的話點擊封包會排在它們前面。
	 * 封包照順序到，等 1 tick 就夠；多留 2 tick 是設計取捨，沒有量過少等會不會出錯。
	 */
	private static final int TURN_TICKS = 3;

	private final ClientLevel level;
	private final BlockPos pos;
	private final Item item;
	private final Direction facing;
	private final String half;
	private final boolean sneak;
	private final Facing.Plan plan;
	/** 已經點下去了，在等伺服器確認(只給進度顯示用)。 */
	private boolean clicked;
	private BlockState placed;

	public PlaceTask(Kit kit, ClientLevel level, BlockPos pos, Item item, Direction facing, String half, boolean sneak, Facing.Plan plan) {
		super(kit, "place_block");
		this.level = level;
		this.pos = pos.immutable();
		this.item = item;
		this.facing = facing;
		this.half = half;
		this.sneak = sneak;
		this.plan = plan;
	}

	@Override
	public String describe() {
		return "放置 " + name(item);
	}

	@Override
	public String progress() {
		Kv kv = Kv.of();
		if (running()) kv.put("pos", Fmt.pos(pos));
		kv.put("item", Inv.id(item));
		if (facing != null) kv.put("facing", facing.getSerializedName());
		if (half != null) kv.put("half", half);
		if (sneak) kv.put("sneak", true);
		if (running()) kv.put("phase", clicked ? "confirming" : "turning");
		return kv.toString();
	}

	/**
	 * 拿好物品 → 轉向、蹲下等伺服器收到 → 點下去等確認 → 核對朝向與上下半。
	 * 反射接手時可能換了手上的物品或移動了位置：還沒確認就從頭轉向、重選物品；已經放好的不重放。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		Step place = Steps.defer(() -> {
			// 點下去之後被打斷：回來時那一格已經是要放的方塊，就只剩核對
			if (clicked && at(pos).is(plan.predicted().getBlock())) return _ -> verify(null);
			clicked = false;
			PlaceBlock click = new PlaceBlock(kit.guard, kit.tracker, kit.hands, pos, s -> s.is(item)).hitting(plan.hit())
				.failing(ErrorCode.INVALID_ARGUMENT, "no " + Inv.id(item) + " in hand", "could not place (that face does not accept it)");
			return Steps.seq(
				this::takeInHand,
				Wait.until(_ -> true).atLeast(TURN_TICKS),
				this::stillPlaceable,
				Steps.run(_ -> clicked = true),
				Steps.mapFailure(Steps.perform(click), o -> explain(o, click)),
				_ -> verify(click));
		});
		// 轉向與蹲下要一直維持到點下去的那個 tick
		Step posture = m -> {
			Moves.lookAngles(m.player, plan.yaw(), plan.pitch());
			if (sneak) kit.body.press(Body.Key.SNEAK);
			return Outcome.PENDING;
		};
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"),
			Steps.during(place, posture));
	}

	@Override
	protected String result(Minecraft mc) {
		String s = BlockStateParser.serialize(placed);
		return "state=" + (s.startsWith("minecraft:") ? s.substring(10) : s);
	}

	private BlockState at(BlockPos where) {
		return level.getBlockState(where);
	}

	private Outcome takeInHand(Minecraft mc) {
		if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
		if (kit.hands.holdOrFromOffhand(mc, s -> s.is(item))) return Outcome.OK;
		return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no " + Inv.id(item) + " in inventory");
	}

	private Outcome stillPlaceable(Minecraft mc) {
		BlockState cur = at(pos);
		if (!cur.isAir() && !cur.canBeReplaced()) {
			return Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "position became occupied by " + RuleGuard.shortId(cur));
		}
		if (!Reach.canReach(mc.player, pos)) return Outcome.unmet(ErrorCode.PATH_BLOCKED, "out of reach").hint("goto closer first");
		if (!mc.player.getMainHandItem().is(item)) return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no " + Inv.id(item) + " in hand");
		return Outcome.OK;
	}

	/** 把放不成的原因講清楚：打開了別的方塊、被自己或別的生物擋住、伺服器沒回報、伺服器放成別的。 */
	private Outcome explain(Outcome o, PlaceBlock click) {
		Minecraft mc = Minecraft.getInstance();
		if (click.reply() != null) setLogDetail(click.reply().logNote(o.kind() == Outcome.Kind.REJECTED ? "mismatch" : null, plan.predicted()));
		if (o.kind() == Outcome.Kind.TIMEOUT) return Outcome.timeout(ErrorCode.TIMEOUT, "no server confirmation for the placement");
		if (o.kind() != Outcome.Kind.REJECTED) return o;
		if (click.openedMenu()) {
			return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "right-click opened " + RuleGuard.shortId(at(plan.hit().getBlockPos())) + " instead of placing").hint(sneak ? "check that the target face accepts this block" : "use sneak=true, or pick a non-interactive neighbor");
		}
		if (click.reply() != null) return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "block was not placed; now " + RuleGuard.shortId(click.reply().state()));
		if (item instanceof BlockItem bi && PlaceBlock.entityBlocksPlacement(mc, pos, bi.getBlock().defaultBlockState())) {
			return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "position is blocked by your body or another entity").hint("step back one block and retry");
		}
		return o;
	}

	/** 伺服器放下的方塊朝向與上下半要跟要求的一樣(伺服器的放置規則可能跟客戶端預測的不同)。 */
	private Outcome verify(PlaceBlock click) {
		boolean replied = click != null && click.reply() != null;
		BlockState st = replied ? click.reply().state() : at(pos);
		if (facing != null && !Facing.matches(st, facing)) {
			if (replied) setLogDetail(click.reply().logNote("facing_mismatch", plan.predicted()));
			return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "placed with facing=" + Facing.of(st) + " instead of " + facing.getSerializedName()
				+ " (the server may use different placement rules)").hint("break_block it, then place again from another side");
		}
		if (half != null && !Facing.matchesHalf(st, half)) {
			if (replied) setLogDetail(click.reply().logNote("half_mismatch", plan.predicted()));
			return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "placed with half=" + Facing.halfOf(st) + " instead of " + half
				+ " (the server may use different placement rules)").hint("break_block it, then place again from another side");
		}
		placed = st;
		markProgress();
		return Outcome.OK;
	}
}
