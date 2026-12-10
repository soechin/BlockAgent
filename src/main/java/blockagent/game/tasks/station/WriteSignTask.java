package blockagent.game.tasks.station;


import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalBlock;
import blockagent.core.items.WritingLayout;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.build.BuildCommands;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.ToolResult;
import blockagent.mixin.SignEditScreenAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SignApplicator;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * 寫告示牌的一面：走到那一面伸手可及的地方，右鍵打開原版編輯畫面，填好 4 行再關畫面送出，等伺服器同步回來確認。
 * 原版(javap 26.3)：{@code SignBlock.useWithoutItem} 只在沒上蠟、沒有別人正在編輯、文字沒有點擊指令時打開編輯畫面，
 * 開哪一面看玩家站在哪一面({@code SignBlockEntity.getSlotPlayerIsFacing})；伺服器只接受被允許編輯的那個玩家送的更新
 * ({@code SignBlockEntity.updateSignText})。手上拿染料、墨囊或蜂巢時原版會改用它們塗告示牌，所以先換掉。
 */
public final class WriteSignTask extends Task {
	private enum Phase {WALK, OPEN, EDIT, CONFIRM}

	/** 找站位時，水平往外找幾格(伸手距離 4.5 格，3 格內一定碰得到告示牌)。 */
	private static final int STAND_RADIUS = 3;
	/** 站位離告示牌那一面的最短距離(格)：站在側面時稍微移動就會跑到另一面，所以要明顯站在那一面(經驗值)。 */
	private static final double SIDE_MARGIN = 0.5;
	/** 站位要離伸手距離留這麼多：Baritone 停下來的位置跟格子中心可能差半格(經驗值)。 */
	private static final double REACH_MARGIN = 0.5;
	/** 走到站位的等待上限：Baritone 停下來超過 2 秒還沒到就放棄(同容器任務走路)。 */
	private static final int WALK_IDLE_TICKS = 40;
	/** 右鍵後等編輯畫面打開：伺服器收到右鍵、送回開啟畫面要來回一趟，1 秒內沒開就當打不開(經驗值，同容器開啟)。 */
	private static final int OPEN_TICKS = 20;
	/** 送出文字後等伺服器同步回方塊實體的上限(來回一趟；多人伺服器延遲 2 秒內都等得到，經驗值)。 */
	private static final int CONFIRM_TICKS = 40;

	private final BlockPos pos;
	private final SignTextSlot side;
	private final List<String> lines;
	private final boolean wrapped;
	private Phase phase;
	private int wait;
	/** 打開的是另一面、重新找站位的次數。 */
	private int wrongSide;

	private WriteSignTask(Agent agent, BlockPos pos, SignTextSlot side, WritingLayout.SignLines layout) {
		super(agent, "write_sign");
		this.pos = pos.immutable();
		this.side = side;
		this.lines = layout.lines();
		this.wrapped = layout.wrapped();
		this.timeoutTicks = 20L * 60;
	}

	/** write_sign 的事前檢查：要是自己的(或天然的)、沒上蠟、牆上告示牌只有正面、文字排得進 4 行；通過就開工。 */
	public static ToolResult start(Agent a, Minecraft mc, BlockPos pos, SignTextSlot side, String text, boolean replace) {
		Kv at = Kv.of().put("pos", Fmt.pos(pos)).put("side", sideName(side));
		if (!BuildCommands.validTarget(mc.level, pos) || !mc.level.isLoaded(pos)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "that block is not loaded", "move closer");
		}
		BlockState st = mc.level.getBlockState(pos);
		if (!(st.getBlock() instanceof SignBlock) || !(mc.level.getBlockEntity(pos) instanceof SignBlockEntity sign)) {
			return ToolResult.error(ErrorCode.NOT_FOUND, at.put("block", RuleGuard.shortId(st)), "not a sign",
				"place_block item=oak_sign (or another sign) first, then write_sign");
		}
		at.put("block", RuleGuard.shortId(st));
		if (!a.guard.isOwned(mc.level, pos) && !a.guard.isNatural(st)) {
			return ToolResult.error(ErrorCode.RULE_PROTECTED_BLOCK, at.put("owner", "other"), "this sign was placed by someone else; cannot edit it",
				"place your own sign to leave a message");
		}
		if (sign.isWaxed()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "this sign is waxed and can no longer be edited", "place a new sign");
		}
		if (side == SignTextSlot.BACK && st.getBlock() instanceof WallSignBlock) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "a wall sign only shows its front", "use side=front");
		}
		if (!sign.getText(side).hasEditableText(mc.player.isTextFilteringEnabled())) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "this side has command text and cannot be edited");
		}
		WritingLayout.SignLines layout;
		try {
			layout = WritingLayout.layoutSign(text, mc.font::width, sign.getMaxTextLineWidth());
		} catch (IllegalArgumentException e) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("max_width_px", sign.getMaxTextLineWidth()), e.getMessage(),
				"shorten the text; long lines wrap to the next line automatically");
		}
		return a.tasks.start(new WriteSignTask(a, pos, side, layout), replace, null);
	}

	private static String sideName(SignTextSlot side) {
		return side == SignTextSlot.FRONT ? "front" : "back";
	}

	@Override
	public String describe() {
		return "寫告示牌";
	}

	@Override
	public String progress() {
		return Kv.of().put("pos", Fmt.pos(pos)).put("side", sideName(side)).put("phase", phase == null ? "start" : phase.name().toLowerCase())
			.toString();
	}

	@Override
	public boolean moves() {
		return phase == Phase.WALK;
	}

	@Override
	protected void start(Minecraft mc) {
		if (editorFor(mc) != null) {
			phase = Phase.EDIT;
			return;
		}
		closeSignEditor(mc);
		beginApproach(mc);
	}

	private void beginApproach(Minecraft mc) {
		wait = 0;
		if (canWriteFromHere(mc)) {
			phase = Phase.OPEN;
			return;
		}
		BlockPos stand = findStand(mc);
		if (stand == null) {
			fail(ErrorCode.PATH_BLOCKED, "no spot to stand on the " + sideName(side) + " side of the sign",
				"clear a standing spot in front of that side");
			return;
		}
		phase = Phase.WALK;
		resetApproach();
		path(new GoalBlock(stand));
	}

	@Override
	protected void tick(Minecraft mc) {
		SignBlockEntity sign = mc.level.getBlockEntity(pos) instanceof SignBlockEntity s ? s : null;
		if (sign == null && phase != Phase.CONFIRM) {
			fail(ErrorCode.NOT_FOUND, "the sign is gone");
			return;
		}
		switch (phase) {
			case WALK -> {
				if (canWriteFromHere(mc)) {
					Bari.stopAll();
					phase = Phase.OPEN;
					wait = 0;
					return;
				}
				trackApproach(mc, pos);
				if (!Bari.busy() && wait++ > WALK_IDLE_TICKS) {
					fail(ErrorCode.PATH_BLOCKED, "could not reach the " + sideName(side) + " side of the sign");
				}
			}
			case OPEN -> {
				if (editorFor(mc) != null) {
					phase = Phase.EDIT;
					return;
				}
				if (mc.gui.screen() instanceof AbstractSignEditScreen other) {
					// 打開的是另一面(站位剛好在邊界上，伺服器看到的位置跟自己差一點)：關掉重新找一次站位
					other.onClose();
					if (wrongSide++ > 0) {
						fail(ErrorCode.PATH_BLOCKED, "the sign keeps opening its other side from here",
							"stand clearly on the " + sideName(side) + " side and retry");
						return;
					}
					Bari.stopAll();
					BlockPos stand = findStand(mc);
					if (stand == null) {
						fail(ErrorCode.PATH_BLOCKED, "no spot to stand on the " + sideName(side) + " side of the sign");
						return;
					}
					phase = Phase.WALK;
					wait = 0;
					resetApproach();
					path(new GoalBlock(stand));
					return;
				}
				if (wait == 0) {
					if (!emptyHand(mc)) {
						fail(ErrorCode.INVALID_ARGUMENT, "could not free the main hand (dye, ink sac or honeycomb would be applied instead)",
							"put those items away from the hotbar and retry");
						return;
					}
					long mark = agent.guard.blockMark();
					Moves.useOn(mc, pos, Moves.faceToward(mc.player, pos));
					var blocked = agent.guard.blockedAfter(mark);
					if (blocked != null) {
						fail(blocked.code(), blocked.reason(), blocked.hint());
						return;
					}
				}
				if (++wait > OPEN_TICKS) {
					fail(ErrorCode.INVALID_ARGUMENT, "the sign did not open for editing",
						"it may be waxed, or someone else is editing it");
				}
			}
			case EDIT -> {
				AbstractSignEditScreen editor = editorFor(mc);
				if (editor == null) {
					beginApproach(mc);
					return;
				}
				String[] messages = ((SignEditScreenAccessor) editor).blockagent$messages();
				for (int i = 0; i < messages.length && i < lines.size(); i++) messages[i] = lines.get(i);
				// 跟按「完成」一樣：關畫面時原版把 messages 送成 ServerboundSignUpdatePacket
				editor.onClose();
				markProgress();
				phase = Phase.CONFIRM;
				wait = 0;
			}
			case CONFIRM -> {
				if (sign != null && written(sign)) {
					done(Kv.of().put("pos", Fmt.pos(pos)).put("side", sideName(side)).put("lines", new WritingLayout.SignLines(lines, wrapped).used())
						.putIf(wrapped, "wrapped", true).toString());
					return;
				}
				if (++wait > CONFIRM_TICKS) {
					fail(ErrorCode.TIMEOUT, "the server did not confirm the new text", "inspect_area at the sign to check");
				}
			}
		}
	}

	/** 伺服器同步回來的那一面跟要寫的一樣(伺服器會去掉格式碼，排版前已經先去掉)。 */
	private boolean written(SignBlockEntity sign) {
		var msgs = sign.getText(side).getMessages(false);
		for (int i = 0; i < lines.size() && i < msgs.size(); i++) {
			if (!msgs.get(i).getString().equals(lines.get(i))) return false;
		}
		return true;
	}

	/** 目前開著的編輯畫面剛好是這塊告示牌的這一面就回傳它。 */
	private AbstractSignEditScreen editorFor(Minecraft mc) {
		if (!(mc.gui.screen() instanceof AbstractSignEditScreen editor)) return null;
		var acc = (SignEditScreenAccessor) editor;
		return acc.blockagent$sign().getBlockPos().equals(pos) && acc.blockagent$slot() == side ? editor : null;
	}

	/** 伸手碰得到，而且站在要寫的那一面(照原版判斷面向的公式)；開錯過一次之後要明顯站在那一面。 */
	private boolean canWriteFromHere(Minecraft mc) {
		if (!Moves.canReach(mc.player, pos)) return false;
		return sideOf(mc, mc.player.getX(), mc.player.getZ()) >= (wrongSide > 0 ? SIDE_MARGIN : 0);
	}

	/** 正數表示 (x,z) 在要寫的那一面，數值是離告示牌那一面的距離。 */
	private double sideOf(Minecraft mc, double x, double z) {
		BlockState st = mc.level.getBlockState(pos);
		if (!(st.getBlock() instanceof SignBlock sb)) return -1;
		Vec3 c = sb.getSignHitboxCenterPosition(st);
		double front = WritingLayout.frontDistance(sb.getYRotationDegrees(st), x - (pos.getX() + c.x), z - (pos.getZ() + c.z));
		return side == SignTextSlot.FRONT ? front : -front;
	}

	/** 找一格站得住、明顯在那一面、伸手碰得到告示牌的站位，挑離自己最近的。 */
	private BlockPos findStand(Minecraft mc) {
		double reach = mc.player.blockInteractionRange() - REACH_MARGIN;
		AABB box = new AABB(pos);
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		for (int dx = -STAND_RADIUS; dx <= STAND_RADIUS; dx++) {
			for (int dz = -STAND_RADIUS; dz <= STAND_RADIUS; dz++) {
				for (int dy = -2; dy <= 1; dy++) {
					BlockPos feet = pos.offset(dx, dy, dz);
					if (sideOf(mc, feet.getX() + 0.5, feet.getZ() + 0.5) < SIDE_MARGIN) continue;
					if (!standable(mc, feet)) continue;
					Vec3 eye = new Vec3(feet.getX() + 0.5, feet.getY() + mc.player.getEyeHeight(), feet.getZ() + 0.5);
					if (box.distanceToSqr(eye) > reach * reach) continue;
					double d = mc.player.position().distanceToSqr(Vec3.atBottomCenterOf(feet));
					if (d < bestD) {
						bestD = d;
						best = feet;
					}
				}
			}
		}
		return best;
	}

	private static boolean standable(Minecraft mc, BlockPos feet) {
		var level = mc.level;
		return level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()
			&& level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty()
			&& level.getFluidState(feet).isEmpty()
			&& level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP);
	}

	/**
	 * 主手換成不會作用在告示牌上的東西：先找空格，再找不是染料/墨囊/蜂巢也不是方塊的物品
	 * (拿方塊時規矩檢查會把右鍵當成放方塊)。都沒有時只要不是會塗告示牌的東西就行。
	 */
	private static boolean emptyHand(Minecraft mc) {
		if (Inv.selectInHand(mc, ItemStack::isEmpty)) return true;
		if (Inv.selectInHand(mc, s -> !(s.getItem() instanceof SignApplicator) && !(s.getItem() instanceof BlockItem))) return true;
		return Inv.selectInHand(mc, s -> !(s.getItem() instanceof SignApplicator));
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
		if (editorFor(mc) != null) mc.gui.screen().onClose();
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (phase == Phase.CONFIRM) return;
		beginApproach(mc);
	}

	@Override
	public boolean expectsSignEditor() {
		return true;
	}

	/**
	 * AI 在玩時，沒有寫告示牌任務在等的編輯畫面直接關掉：放下告示牌時原版會自動打開正面的編輯畫面
	 * ({@code SignBlock.setPlacedBy})，不關的話會一直開著擋住遊戲畫面。關掉等於按完成、原文不變。
	 */
	public static void closeStrayEditor(Minecraft mc, Task current) {
		if (current != null && current.expectsSignEditor()) return;
		closeSignEditor(mc);
	}

	private static void closeSignEditor(Minecraft mc) {
		if (mc.gui.screen() instanceof AbstractSignEditScreen editor) editor.onClose();
	}
}
