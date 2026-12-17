package blockagent.game.tasks;


import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.AABB;

/**
 * 圍欄柵欄門的狀態與開關(herd、{@link PenDoor} 共用)。進出圍欄時由任務自己點門：Baritone 1.20.0 把關著的柵欄門當成走得過，
 * 只有直走會開門、斜走不會，貼著門板走到門那一格時又以為已經過門(gametest 實測)，開過的門也不會關。
 */
public final class PenGate {
	/**
	 * 點開門之後最多再看一秒門有沒有開，沒開就由呼叫端照當下的狀況再點。量測(8 個穿門情境各 15 次，10 倍速)：329 次開門都在點完的下一個 tick 就開了，
	 * 這一秒沒有用到過；留著當兩次點擊之間的間隔。
	 */
	public static final int CONFIRM_TICKS = 20;

	private PenGate() {
	}

	public static boolean isOpen(Level level, BlockPos g) {
		return matches(at(level, g), true);
	}

	/** 門板的範圍(世界座標)：取門關著時的碰撞箱，門開著也照關著算，門朝哪個方向都對；不是柵欄門時是 {@code null}。 */
	public static AABB closedPlank(Level level, BlockPos g) {
		BlockState st = at(level, g);
		if (!st.is(BlockTags.FENCE_GATES)) return null;
		VoxelShape shape = st.setValue(FenceGateBlock.OPEN, false).getCollisionShape(level, g);
		return shape.isEmpty() ? null : shape.bounds().move(g);
	}

	private static BlockState at(Level level, BlockPos g) {
		return level.getBlockState(g);
	}

	public static boolean matches(BlockState st, boolean open) {
		return st.is(BlockTags.FENCE_GATES) && st.getValue(FenceGateBlock.OPEN) == open;
	}

	/** 身體還碰到門那一格：在這裡關門會把自己卡在門裡，Baritone 也不會開自己腳下的門。 */
	public static boolean standingIn(LocalPlayer p, BlockPos g) {
		return p.getBoundingBox().intersects(new AABB(g));
	}
}
