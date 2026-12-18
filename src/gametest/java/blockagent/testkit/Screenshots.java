package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 換成旁觀者從幾個觀看點截圖，再把玩家放回原位(基準與地獄開路堡壘情境共用)。 */
public final class Screenshots {
	/** 等地形畫完最多幾 tick(設計取捨：一般 1、2 秒就畫完，加速跑時 tick 變快，留到正常速度的 2 分鐘)。 */
	private static final int RENDER_TIMEOUT_TICKS = 20 * 120;

	private Screenshots() {
	}

	/**
	 * 每個觀看點先執行一個指令把旁觀者帶過去(傳送或基準的函式)，等區塊下載並畫好、再等 {@code settleTicks} 才截圖，
	 * 存成 {@code out/stem-view-N.png}。回傳檔名。截圖期間給夜視，結束後換回生存模式、放回原位。
	 */
	public static List<String> take(TestKit k, Path out, String stem, List<String> viewCommands, int settleTicks) throws IOException {
		ClientGameTestContext ctx = k.ctx;
		Files.createDirectories(out);
		String back = ctx.computeOnClient(mc -> String.format(Locale.ROOT, "%.3f %.3f %.3f %.1f %.1f",
			mc.player.getX(), mc.player.getY(), mc.player.getZ(), mc.player.getYRot(), mc.player.getXRot()));
		// 指令從伺服器主控台下，座標算在主世界：每個指令都包在人現在所在的維度裡
		// (遊戲測試：地獄堡壘情境的旁觀者被傳到主世界，拍到一片天空，拍完照還在主世界摔死)
		String in = "execute in " + ctx.computeOnClient(mc -> mc.level.dimension().identifier().toString()) + " run ";
		k.cmd("gamemode spectator @p");
		k.cmd("effect give @p minecraft:night_vision infinite 0 true");
		List<String> files = new ArrayList<>();
		int i = 0;
		for (String view : viewCommands) {
			i++;
			k.cmd(in + view);
			// 測試可能加速跑(-PtestTickRate)，只等 tick 數時地形還沒畫出來：先等區塊下載並畫好
			try {
				k.sp.getConnection().waitForChunksRender(true, RENDER_TIMEOUT_TICKS);
			} catch (AssertionError e) {
				System.out.println("[screenshots] " + stem + "-" + i + " 等不到地形畫完，照樣截圖：" + e.getMessage());
			}
			ctx.waitTicks(settleTicks);
			String file = stem + "-view-" + i + ".png";
			Files.copy(ctx.takeScreenshot(stem + "-" + i), out.resolve(file), StandardCopyOption.REPLACE_EXISTING);
			files.add(file);
		}
		// 先放回原位、清掉旁觀時累積的摔落距離，再換回生存：不然一換回生存就照那段距離摔傷甚至摔死
		// (遊戲測試：地獄堡壘情境拍完照摔死、在主世界重生)
		k.cmd(in + "tp @p " + back);
		k.cmd("effect clear @p minecraft:night_vision");
		k.onServer(s -> k.me(s).resetFallDistance());
		k.cmd("gamemode survival @p");
		k.onServer(s -> k.me(s).resetFallDistance());
		ctx.waitTicks(settleTicks);
		return files;
	}

	/** 把旁觀者放在 (x, y, z)、看向 (tx, ty, tz) 的傳送指令(原版的朝向：南方 0 度、往西為正，往下看為正)。 */
	public static String lookFrom(double x, double y, double z, double tx, double ty, double tz) {
		double dx = tx - x, dy = ty - y, dz = tz - z;
		double yaw = Math.toDegrees(Math.atan2(-dx, dz));
		double pitch = Math.toDegrees(-Math.atan2(dy, Math.hypot(dx, dz)));
		return String.format(Locale.ROOT, "tp @p %.2f %.2f %.2f %.1f %.1f", x, y, z, yaw, pitch);
	}
}
