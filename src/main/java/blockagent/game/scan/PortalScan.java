package blockagent.game.scan;

import blockagent.core.portal.EndPortalPlanner;
import blockagent.core.result.Kv;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.block.state.BlockState;

/** 終界傳送門的唯讀查詢：門框、嵌了幾顆眼睛、門心在哪。 */
public final class PortalScan {
	private PortalScan() {
	}

	/** use_item 嵌一顆後附上的門框狀態：eyes=N/12(剛嵌的算進去；伺服器確認前客戶端還沒變)。 */
	public static String frameStatus(Level level, BlockPos frame, boolean justInserted) {
		EndPortalPlanner.Ring ring = EndPortalPlanner.find(frames(level, frame, 4));
		if (ring == null || !ring.complete()) return "";
		int eyes = ring.eyes() + (justInserted && !level.getBlockState(frame).getValue(EndPortalFrameBlock.HAS_EYE) ? 1 : 0);
		Kv kv = Kv.of().put("eyes", Math.min(eyes, EndPortalPlanner.FRAMES) + "/" + EndPortalPlanner.FRAMES);
		if (justInserted && eyes >= EndPortalPlanner.FRAMES) kv.quoted("hint", "all frames filled; the portal lights now (portal action=enter)");
		return kv.toString();
	}

	/** center 周圍 r 格內(同高 ±1)的終界門框。 */
	public static List<EndPortalPlanner.Frame> frames(Level level, BlockPos center, int r) {
		List<EndPortalPlanner.Frame> out = new ArrayList<>();
		for (BlockPos q : BlockPos.betweenClosed(center.offset(-r, -r, -r), center.offset(r, r, r))) {
			BlockState st = level.getBlockState(q);
			if (!st.is(Blocks.END_PORTAL_FRAME)) continue;
			Direction f = st.getValue(EndPortalFrameBlock.FACING);
			out.add(new EndPortalPlanner.Frame(q.getX(), q.getY(), q.getZ(), f.getStepX(), f.getStepZ(), st.getValue(EndPortalFrameBlock.HAS_EYE)));
		}
		return out;
	}

	/**
	 * 終界門 3×3 的中間那格：附近 2 格內門格的平均位置。
	 * 若平均位置不是 {@code END_PORTAL}(例如終界主島出口噴泉正中央是基岩柱)，改回傳原本實際的門格 {@code any}。
	 */
	public static BlockPos endPortalCenter(Level level, BlockPos any) {
		long sx = 0, sz = 0;
		int n = 0;
		for (BlockPos q : BlockPos.betweenClosed(any.offset(-2, 0, -2), any.offset(2, 0, 2))) {
			if (!level.getBlockState(q).is(Blocks.END_PORTAL)) continue;
			sx += q.getX();
			sz += q.getZ();
			n++;
		}
		if (n == 0) return any;
		BlockPos avg = new BlockPos(Math.round((float) sx / n), any.getY(), Math.round((float) sz / n));
		return level.getBlockState(avg).is(Blocks.END_PORTAL) ? avg : any;
	}
}
