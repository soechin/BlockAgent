package blockagent.game.act;

import blockagent.core.items.ItemMatcher;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Inv;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import blockagent.game.scan.Reach;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * 挖掉搆得到的一格：拿好工具、對著它按住左鍵，直到那一格換成別的方塊。守門員在 {@code MultiPlayerGameMode} 層擋下不能挖的方塊。
 * 失敗分四種：搆不到、看不到或沒有指定的工具({@code UNMET})、被規矩擋下({@code REFUSED})、挖太久({@code TIMEOUT})、
 * 挖到一半視線被擋住({@code CHANGED}，要先 {@link #inSight})。
 * 挖太久的期限照當下的挖掘速度計時({@link #stancePace})：泡在水裡或離地時原版挖得慢，期限跟著放寬。
 */
public final class BreakBlock extends Action {
	/** {@link #stancePace} 的下限：預設屬性下最慢的情況(頭在水裡又離地，0.2 ÷ 5)。屬性被改成 0 時挖不動，期限仍會在 25 倍內到。 */
	private static final double SLOWEST_PACE = 0.2 / 5;

	private final Hands hands;
	private final BlockPos pos;
	private ItemMatcher tool = ItemMatcher.ANY;
	private boolean forDrops;
	private boolean inSight;
	private Block original;
	private Direction face;

	public BreakBlock(Hands hands, BlockPos pos) {
		this.hands = hands;
		this.pos = pos.immutable();
	}

	/** 指定要用哪一種工具(例如帶絲綢之觸的鎬)；沒有就不挖。 */
	public BreakBlock tool(ItemMatcher matcher) {
		this.tool = matcher == null ? ItemMatcher.ANY : matcher;
		return this;
	}

	/** 要拿得到掉落物：換好的工具採不下這種方塊就不挖(例如鎬壞了，剩空手挖礦石)。指定了工具時本來就只用採得下的。 */
	public BreakBlock forDrops() {
		this.forDrops = true;
		return this;
	}

	/** 只挖看得到的：瞄準視線打得到的那一點；視線被別的方塊擋住就不挖、挖到一半被擋住就停手(擋住的由呼叫端先清掉)。 */
	public BreakBlock inSight() {
		this.inSight = true;
		return this;
	}

	/** 這一下要打在哪裡；要求看得到而視線被擋住時回 null。{@code side} 是已經在挖的那一面，還沒開始挖時是 null。 */
	private BlockHitResult aim(Minecraft mc, Direction side) {
		if (inSight) return Reach.sightLine(mc.level, mc.player, mc.player.getEyePosition(), pos);
		return Reach.hit(pos, side != null ? side : Reach.faceToward(mc.player, pos));
	}

	/**
	 * 這一 tick 的挖掘速度是站在地上、頭在水面上時的幾倍，用來把挖一格的期限換算成站穩時的 tick。原版 26.3 {@code Player.getDestroySpeed}：
	 * 眼睛在水裡乘 {@code SUBMERGED_MINING_SPEED} 屬性(預設 0.2，水下速掘提高它)、不在地上除以 5；兩者都和工具、方塊無關。
	 * 水下挖掘屬性高於 1 時仍算 1：期限不比站穩時短。
	 */
	public static double stancePace(Minecraft mc) {
		Player p = mc.player;
		double pace = p.isEyeInFluid(FluidTags.WATER) ? Math.min(1, p.getAttributeValue(Attributes.SUBMERGED_MINING_SPEED)) : 1;
		if (!p.onGround()) pace /= 5;
		return Math.max(SLOWEST_PACE, pace);
	}

	/** 換上挖這個方塊的預設最佳工具(優先無附魔普通工具，保留鑽石/附魔/低耐久珍貴工具)。 */
	public static void equipBestTool(Hands hands, Minecraft mc, BlockState state) {
		// 以徒手為基準：只有比徒手快、或掉落需要正確工具時才拿工具；速度一樣就不拿會耗損耐久的東西，
		// 劍只在真的比較快時(蜘蛛網、竹子)才用，不拿劍砍樹、挖石頭。
		if (!hands.holdTool(mc, state) && !Inv.worthDigging(mc.player.getMainHandItem(), state)) {
			// 沒有更好的工具：換成空手或不會耗損的東西，不要用手上的劍或工具硬挖
			if (!hands.hold(mc, ItemStack::isEmpty)) hands.hold(mc, s -> !s.isDamageableItem());
		}
	}

	@Override
	protected Confirm confirmation() {
		return Confirm.BLOCK_BROKEN;
	}

	@Override
	protected double pace(Minecraft mc) {
		return stancePace(mc);
	}

	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return mc.level.getBlockState(pos).isAir();
	}

	@Override
	protected Outcome check(Minecraft mc) {
		if (!Reach.canReach(mc.player, pos)) return Outcome.unmet(ErrorCode.PATH_BLOCKED, "out of reach; goto closer first");
		if (aim(mc, null) == null) return Outcome.unmet(ErrorCode.PATH_BLOCKED, "no clear line of sight to the block");
		BlockState state = mc.level.getBlockState(pos);
		original = state.getBlock();
		if (Creative.isCreative(mc)) {
			equipBestTool(hands, mc, state);
			return Outcome.OK;
		}
		if (tool.isAny()) {
			equipBestTool(hands, mc, state);
			if (forDrops && state.requiresCorrectToolForDrops() && !mc.player.getMainHandItem().isCorrectToolForDrops(state)) {
				return Outcome.unmet(ErrorCode.MISSING_TOOL, "no suitable tool left for " + RuleGuard.shortId(state)).hint("craft or equip a suitable tool");
			}
			return Outcome.OK;
		}
		int slot = Inv.findBestMiningTool(mc.player, state, tool, true);
		if (slot < 0 || !hands.holdSlot(mc, slot)) {
			return Outcome.unmet(ErrorCode.MISSING_TOOL, "no suitable tool matching " + tool.raw()).hint("equip or craft a matching tool");
		}
		return Outcome.OK;
	}

	@Override
	protected Outcome send(Minecraft mc) {
		BlockHitResult hit = aim(mc, null);
		face = hit.getDirection();
		Moves.lookAt(mc.player, hit.getLocation());
		hands.syncHeld(mc);
		if (!mc.gameMode.startDestroyBlock(pos, face)) {
			return Outcome.refused(ErrorCode.RULE_PROTECTED_BLOCK, "this block may not be broken (likely someone else's; see the rule_blocked event)");
		}
		return Outcome.OK;
	}

	/** 一碰就碎的方塊(創造模式、花草這種硬度 0 的)送出那一下就換掉了；其他的每 tick 接著挖。 */
	@Override
	protected Outcome confirm(Minecraft mc) {
		if (mc.level.getBlockState(pos).getBlock() != original) return Outcome.OK;
		BlockHitResult hit = aim(mc, face);
		if (hit == null) return Outcome.changed(ErrorCode.INTERRUPTED, "lost sight of the block");
		face = hit.getDirection();
		Moves.lookAt(mc.player, hit.getLocation());
		if (!mc.gameMode.continueDestroyBlock(pos, face)) {
			return Outcome.refused(ErrorCode.RULE_PROTECTED_BLOCK, "breaking was aborted (likely someone else's block)");
		}
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return Outcome.PENDING;
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		return Outcome.timeout(ErrorCode.TIMEOUT, "the block did not break within " + Confirm.BLOCK_BROKEN.ticks() / 20 + " s of full-speed digging");
	}

	/** 挖到一半不挖了：放開左鍵。斷線時沒有 {@code gameMode}。 */
	@Override
	protected void abandoned() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
	}
}
