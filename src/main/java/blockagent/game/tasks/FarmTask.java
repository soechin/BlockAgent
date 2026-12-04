package blockagent.game.tasks;

import baritone.api.pathing.goals.GoalNear;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Inv;
import blockagent.game.OwnershipTracker;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * till_and_plant：鋤地再播種耕地作物(收成見 {@link HarvestTask})。
 */
public final class FarmTask extends Task {
	private enum Phase {NEXT, WALK, ACT, WAIT, VERIFY_PLANT, DONE}

	public static final Map<Block, Item> SEED_OF = Map.of(
		Blocks.WHEAT, Items.WHEAT_SEEDS, Blocks.CARROTS, Items.CARROT, Blocks.POTATOES, Items.POTATO, Blocks.BEETROOTS, Items.BEETROOT_SEEDS);
	public static final Map<Item, Block> CROP_OF = Map.of(
		Items.WHEAT_SEEDS, Blocks.WHEAT, Items.CARROT, Blocks.CARROTS, Items.POTATO, Blocks.POTATOES, Items.BEETROOT_SEEDS, Blocks.BEETROOTS,
		Items.MELON_SEEDS, Blocks.MELON_STEM, Items.PUMPKIN_SEEDS, Blocks.PUMPKIN_STEM);

	private final List<BlockPos> targets; // 要鋤的地面
	private final Item seed;
	private Phase phase = Phase.NEXT;
	private int idx = -1;
	private int doneCount;
	private int waitTicks;
	/**
	 * 鋤地後等伺服器回送耕地上方那格才播種。原版 ServerGamePacketListenerImpl.handleUseItemOn 處理完點擊，
	 * 會立刻回送點擊格與 clickedPos.relative(face) 兩格的方塊更新；若照客戶端預測的耕地搶先播種，
	 * 鋤地那次回送的舊空氣會在種子確認前抵達，讓帳本把種子的待確認放置作廢(S7.4)。
	 */
	private CompletableFuture<OwnershipTracker.Confirmation> tillEcho;
	private final java.util.List<String> skipped = new java.util.ArrayList<>();

	public FarmTask(Agent agent, List<BlockPos> targets, Item seed) {
		super(agent, "till_and_plant");
		this.targets = targets;
		this.seed = seed;
	}

	@Override
	public String describe() {
		return "種田";
	}

	@Override
	public Progress hudProgress() {
		return new Progress(doneCount, targets.size());
	}

	@Override
	public String progress() {
		return "planted=" + doneCount + "/" + targets.size();
	}

	@Override
	public boolean moves() {
		return true;
	}

	private BlockPos cur() {
		return targets.get(idx);
	}

	@Override
	protected void tick(Minecraft mc) {
		switch (phase) {
			case NEXT -> {
				idx++;
				if (idx >= targets.size()) {
					phase = Phase.DONE;
					return;
				}
				waitTicks = 0;
				if (Moves.canReach(mc.player, cur())) phase = Phase.ACT;
				else {
					resetApproach();
					path(new GoalNear(cur(), 2));
					phase = Phase.WALK;
				}
			}
			case WALK -> {
				trackApproach(mc, cur());
				if (Moves.canReach(mc.player, cur())) {
					Bari.stopAll();
					phase = Phase.ACT;
					waitTicks = 0;
				} else if (!Bari.busy() && waitTicks++ > 40) {
					skipped.add(blockagent.game.Fmt.pos(cur()) + ":unreachable");
					phase = Phase.NEXT;
				}
			}
			case ACT -> {
				BlockState st = mc.level.getBlockState(cur());
				tillEcho = null;
				if (!st.is(Blocks.FARMLAND)) {
					if (!Inv.selectInHand(mc, s -> s.is(ItemTags.HOES))) {
						fail(ErrorCode.MISSING_TOOL, "hoe is gone");
						return;
					}
					if (Moves.useOnWithShieldBypass(mc, cur(), Direction.UP).consumesAction()) {
						tillEcho = agent.tracker.confirmBlockUpdate(mc.level, cur().above());
					}
				}
				phase = Phase.WAIT;
				waitTicks = 0;
			}
			case WAIT -> {
				waitTicks++;
				if (mc.level.getBlockState(cur()).is(Blocks.FARMLAND)) {
					// 伺服器沒回時由 OwnershipTracker 在 CONFIRM_TICKS 後以 timeout 結束，不會卡住
					if (tillEcho != null && !tillEcho.isDone()) return;
					tillEcho = null;
					if (!Inv.selectInHand(mc, s -> s.getItem() == seed)) {
						fail(ErrorCode.MISSING_MATERIALS, "ran out of " + Inv.id(seed));
						return;
					}
					Moves.useOn(mc, cur(), Direction.UP);
					waitTicks = 0;
					phase = Phase.VERIFY_PLANT;
				} else if (waitTicks > 10) {
					skipped.add(blockagent.game.Fmt.pos(cur()) + ":untillable");
					phase = Phase.NEXT;
				}
			}
			case VERIFY_PLANT -> {
				if (mc.level.getBlockState(cur().above()).is(CROP_OF.get(seed))) {
					doneCount++;
					markProgress();
					phase = Phase.NEXT;
				} else if (++waitTicks > 20) {
					skipped.add(blockagent.game.Fmt.pos(cur()) + ":not_planted");
					phase = Phase.NEXT;
				}
			}
			case DONE -> done(skipped.isEmpty() ? "" : "skipped=" + String.join(",", skipped.subList(0, Math.min(8, skipped.size())))
				+ (skipped.size() > 8 ? ",+" + (skipped.size() - 8) : ""));
		}
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
	}

	/** 反射接手時停下了走路，人也可能被帶走：這一格從頭來(H7)。 */
	@Override
	protected void onResume(Minecraft mc) {
		waitTicks = 0;
		if (idx < 0 || idx >= targets.size()) return;
		if (phase == Phase.ACT || phase == Phase.WAIT || phase == Phase.WALK) {
			if (Moves.canReach(mc.player, cur())) phase = Phase.ACT;
			else {
				path(new GoalNear(cur(), 2));
				phase = Phase.WALK;
			}
		}
	}
}
