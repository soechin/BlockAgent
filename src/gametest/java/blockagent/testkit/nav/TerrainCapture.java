package blockagent.testkit.nav;

import blockagent.core.nav.Cell;
import blockagent.core.nav.Goal;
import blockagent.core.nav.SearchConfig;
import blockagent.core.nav.SearchDump;
import blockagent.game.nav.CellClassifier;
import blockagent.game.nav.NavWindow;
import blockagent.game.nav.PathPolicy;
import blockagent.testkit.TestKit;
import com.google.gson.GsonBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static blockagent.testkit.TestKit.check;

/**
 * 把一塊長方體範圍裡、導航在某一套規則下看到的每一格存下來，離線可以在同一份地形上重跑搜尋(讀檔在 {@code src/test} 的
 * {@code CapturedTerrain})：{@code terrain.bin.gz} 是範圍與每格的編號，{@code palette.json} 是各編號的格子(借用 {@link SearchDump}
 * 的編碼，第 i 種放在座標 (i, 0, 0))與當時的走路規則，{@code palette-flags.json} 是各編號有沒有壓力板、准不准停。
 * 挖的時間照擷取當下身上的工具算。簡化：鐵門開關不存。
 */
public final class TerrainCapture {
	/** 擷取時一塊的邊長(設計取捨：人站在中央時，半個邊長 35 格要落在客戶端已載入的區塊內)。 */
	private static final int TILE = 70;

	private TerrainCapture() {
	}

	/** 擷取一塊時人要站哪裡(在伺服器上挑)。 */
	@FunctionalInterface
	public interface Stand {
		BlockPos at(ServerLevel level, int x, int z);
	}

	/** 一格在導航眼中的樣子：格子屬性加上守門員、危險與停留的規則。 */
	private record Seen(Cell cell, boolean canBreak, boolean canPlace, double danger, boolean plate, boolean stopAllowed) {
	}

	/**
	 * 擷取 {@code dim} 裡 (minX, minY, minZ) 起、大小 sizeX × sizeY × sizeZ 的範圍，寫到 {@code dir}。
	 * 客戶端只載入人附近的區塊：分成幾塊，人傳到每一塊中央的 {@code stand}、等四個角都載入了再讀。
	 */
	public static void capture(TestKit k, PathPolicy policy, ResourceKey<Level> dim, int minX, int minY, int minZ,
							   int sizeX, int sizeY, int sizeZ, Stand stand, Path dir) throws Exception {
		short[] ids = new short[sizeX * sizeY * sizeZ];
		Map<Seen, Integer> palette = new LinkedHashMap<>();
		int[] worldY = new int[2];
		for (int tileX = 0; tileX < sizeX; tileX += TILE) {
			for (int tileZ = 0; tileZ < sizeZ; tileZ += TILE) {
				int x0 = tileX, x1 = Math.min(sizeX, tileX + TILE), z0 = tileZ, z1 = Math.min(sizeZ, tileZ + TILE);
				int centerX = minX + (x0 + x1) / 2, centerZ = minZ + (z0 + z1) / 2;
				BlockPos at = k.server.computeOnServer(s -> stand.at(s.getLevel(dim), centerX, centerZ));
				k.cmd("execute in " + dim.identifier() + " run tp @p " + TestKit.pos(at));
				boolean loaded = k.waitUntil(400, mc -> {
					if (!mc.level.dimension().equals(dim)) return false;
					for (int cx : new int[] {minX + x0, minX + x1 - 1}) {
						for (int cz : new int[] {minZ + z0, minZ + z1 - 1}) {
							if (!mc.level.getChunkSource().hasChunk(cx >> 4, cz >> 4)) return false;
						}
					}
					return true;
				});
				check(loaded, "擷取地形時區塊沒有載入：" + at.toShortString());
				k.ctx.waitTicks(10);
				k.ctx.runOnClient(mc -> {
					worldY[0] = mc.level.getMinY();
					worldY[1] = mc.level.getMaxY();
					NavWindow window = new NavWindow(mc.level, policy, k.agent().tracker, CellClassifier.snapshotTools(mc.player), null);
					for (int dx = x0; dx < x1; dx++) {
						for (int dz = z0; dz < z1; dz++) {
							for (int dy = 0; dy < sizeY; dy++) {
								int x = minX + dx, y = minY + dy, z = minZ + dz;
								Seen seen = new Seen(window.cell(x, y, z), window.canBreak(x, y, z), window.canPlace(x, y, z),
									window.dangerMultiplier(x, y, z), window.hasPressurePlate(x, y, z), window.partialStopAllowed(x, y, z));
								Integer id = palette.get(seen);
								if (id == null) {
									id = palette.size();
									palette.put(seen, id);
								}
								ids[(dx * sizeZ + dz) * sizeY + dy] = id.shortValue();
							}
						}
					}
				});
			}
		}
		check(palette.size() <= Short.MAX_VALUE, "格子種類超過編號上限：" + palette.size());

		SearchDump.RecordedGrid grid = new SearchDump.RecordedGrid();
		grid.worldHeight(worldY[0], worldY[1]);
		List<List<Boolean>> flags = new ArrayList<>();
		int unloaded = 0;
		for (Map.Entry<Seen, Integer> e : palette.entrySet()) {
			Seen seen = e.getKey();
			grid.put(e.getValue(), 0, 0, seen.cell(), seen.canBreak(), seen.canPlace(), seen.danger(), 0.0);
			flags.add(List.of(seen.plate(), seen.stopAllowed()));
			if (seen.cell().isUnloaded()) unloaded++;
		}
		Files.createDirectories(dir);
		try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(dir.resolve("terrain.bin.gz"))))) {
			for (int v : new int[] {minX, minY, minZ, sizeX, sizeY, sizeZ, worldY[0], worldY[1]}) out.writeInt(v);
			for (short id : ids) out.writeShort(id);
		}
		Files.writeString(dir.resolve("palette.json"), SearchDump.toJson(new SearchDump.Snapshot(1L, 0, 0, 0, new Goal.Near(0, 0, 0, 0),
			policy.rules(), 0, SearchConfig.defaults(), grid, "", 0)), StandardCharsets.UTF_8);
		Files.writeString(dir.resolve("palette-flags.json"), new GsonBuilder().create().toJson(flags) + "\n", StandardCharsets.UTF_8);
		System.out.println("[terrain] " + dir + " " + sizeX + "x" + sizeY + "x" + sizeZ + " kinds=" + palette.size() + " unloaded_kinds=" + unloaded
			+ " rules=" + policy.rules());
	}
}
