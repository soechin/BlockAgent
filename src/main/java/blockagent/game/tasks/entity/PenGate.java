package blockagent.game.tasks.entity;


import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * 圍欄柵欄門的狀態與開關(herd、{@link PenDoor} 共用)。進出圍欄時由任務自己點門：Baritone 1.20.0 把關著的柵欄門當成走得過，
 * 只有直走會開門、斜走不會，貼著門板走到門那一格時又以為已經過門(gametest 實測)，開過的門也不會關。
 */
public final class PenGate {
	/** 按下柵欄門後等方塊更新多久(1 秒；經驗值)。 */
	public static final int CONFIRM_TICKS = 20;
	/**
	 * 關門前等擋在門口的動物讓開最多多久(2 秒；經驗值)，之後照關。關上時身體已碰到門板的動物擋不住：原版碰撞只檢查
	 * 身體外側的格子，已經重疊的門板會被略過(javap 26.3 {@code VoxelShape.collideX})，牠往哪邊走都過得去。
	 */
	public static final int CLEAR_MAX_TICKS = 40;

	private PenGate() {
	}

	public static boolean isOpen(Level level, BlockPos g) {
		BlockState st = level.getBlockState(g);
		return st.is(BlockTags.FENCE_GATES) && st.getValue(FenceGateBlock.OPEN);
	}

	/** 柵欄門關上後的碰撞範圍(門板那一條)，不是整格：只有擋在這條上的動物會被門夾到。 */
	public static AABB closedPanel(Level level, BlockPos g) {
		BlockState st = level.getBlockState(g);
		if (!st.is(BlockTags.FENCE_GATES)) return new AABB(g);
		var shape = st.setValue(FenceGateBlock.OPEN, false).getCollisionShape(level, g);
		return shape.isEmpty() ? new AABB(g) : shape.bounds().move(g);
	}

	/** 有活著的動物擋在關上後的門板上。 */
	public static boolean panelBlocked(Minecraft mc, BlockPos g) {
		return !Sense.now(mc).in(mc.player, closedPanel(mc.level, g), e -> e instanceof Animal && e.isAlive()).isEmpty();
	}

	/** 身體還碰到門那一格：在這裡關門會把自己卡在門裡，Baritone 也不會開自己腳下的門。 */
	public static boolean standingIn(LocalPlayer p, BlockPos g) {
		return p.getBoundingBox().intersects(new AABB(g));
	}

	/** 對著門按右鍵(開或關；規矩由 MultiPlayerGameModeMixin 檢查)。 */
	public static void click(Minecraft mc, BlockPos g) {
		Moves.useOn(mc, g, Reach.faceToward(mc.player, g));
	}
}
