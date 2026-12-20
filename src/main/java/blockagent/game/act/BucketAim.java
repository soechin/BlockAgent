package blockagent.game.act;

import blockagent.game.world.BucketUse;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 拿空桶瞄一格液體源頭：{@code farm} 舀水與 {@code use_item} 拿空桶共用。
 * <p>
 * 原版(javap 26.3)空桶的射線 {@code Item.getPlayerPOVHitResult} 用 {@code ClipContext.Fluid.SOURCE_ONLY}：
 * {@code BlockGetter.clip} 沿射線一格一格走，每格取方塊外形與(源頭的)液體外形中較近的命中，第一個有命中的格子就停。
 * 源頭上面沒有同種液體時液體外形是高 8/9 格的方塊({@code FlowingFluid.getShape}/{@code getOwnHeight} = amount/9)，
 * 所以只要射線先碰到別的方塊就舀不到。瞄點依序：液面中央(嵌在地裡的池塘液面比岸低，瞄中央時視線會先擦到岸邊)、
 * 源頭中央(液面高出岸時瞄液面會擦過上緣)，都被擋住時再試格子裡靠邊的點(上方前一格被擋住時，只看得到源頭靠自己這側的下半部)。
 */
public final class BucketAim {
	/** 瞄液面的高度：源頭液體高 8/9≈0.89 格，往下留一點才不會擦過液面邊緣(幾何推導)。 */
	static final double SURFACE = 0.85;
	/**
	 * 靠邊的瞄點離方塊邊幾格。設計取捨：越靠邊越能從縫裡看到，但伺服器照它那邊的玩家位置重算射線，
	 * 太貼邊容易兩邊算得不一樣；0.1 格沒有量過。
	 */
	static final double INSET = 0.1;
	/** 依序試的瞄點(相對方塊的最小角)：液面中央、中央，再來是三層(液面、中間、底部)各 3×3 個點。 */
	private static final List<Vec3> POINTS = points();

	private BucketAim() {
	}

	private static List<Vec3> points() {
		List<Vec3> out = new ArrayList<>();
		out.add(new Vec3(0.5, SURFACE, 0.5));
		out.add(new Vec3(0.5, 0.5, 0.5));
		double[] across = {INSET, 0.5, 1 - INSET};
		for (double y : new double[]{SURFACE, 0.5, INSET}) {
			for (double x : across) {
				for (double z : across) {
					Vec3 v = new Vec3(x, y, z);
					if (!out.contains(v)) out.add(v);
				}
			}
		}
		return List.copyOf(out);
	}

	/**
	 * 轉頭依序瞄 {@link #POINTS}，停在第一個空桶射線打中 {@code source} 的瞄點，回傳那次命中；
	 * 都打不中時回傳第一個瞄點(液面中央)的命中(給錯誤回報說擋在哪)，視角停在最後一個瞄點。
	 */
	public static BlockHitResult source(Level level, LocalPlayer player, BlockPos source) {
		BucketItem bucket = (BucketItem) Items.BUCKET;
		BlockHitResult first = null;
		for (Vec3 at : POINTS) {
			Moves.lookAt(player, Vec3.atLowerCornerOf(source).add(at));
			BlockHitResult hit = BucketUse.hit(level, player, bucket);
			if (onSource(hit, source)) return hit;
			if (first == null) first = hit;
		}
		return first;
	}

	/** {@link #source} 的命中是不是打在源頭上。 */
	public static boolean onSource(BlockHitResult hit, BlockPos source) {
		return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(source);
	}
}
