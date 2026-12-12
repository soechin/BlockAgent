package blockagent.core.world;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 範圍種植的排法(plant 工具)：從區域的最小角起每隔 {@code spacing} 格取一個點，
 * 單株就種那一格，2x2 大樹則從那點往 +x/+z 種滿 4 格。和 Minecraft 無關，座標只用整數。
 */
public final class PlantLayout {
	public static final String ALREADY_PLANTED = "already_planted";

	/** 2x2 有格子不能種時，其餘能種的格子一起略過(深色橡木、蒼白橡木只長 2x2，雲杉、叢林木要 4 株齊才長大樹)。 */
	public static final String INCOMPLETE_2X2 = "incomplete_2x2";
	/** 2x2 的 4 格地面高度不同：原版找 2x2 樹苗只看同一層(javap 26.3 {@code TreeGrower.getSurroundingBlockStates} 用 {@code offset(x, 0, z)})。 */
	public static final String UNEVEN_2X2 = "uneven_2x2";
	/** 回報時每種原因最多列幾個座標，其餘只算數量：設計取捨，一行回應保持精簡；代價是同一種原因超過 4 格時 AI 只看得到數量，要再查才知道其餘在哪。 */
	public static final int SAMPLES_PER_REASON = 4;

	/** 一格的檢查結果：y 是種下去的那一格(地面上一格)；reason 為 null 表示能種。 */
	public record Cell(int x, int y, int z, String reason) {
		public boolean ok() {
			return reason == null;
		}
	}

	public record Result(List<List<Cell>> groups, List<Cell> skipped) {
		public List<Cell> plant() {
			return groups.stream().flatMap(List::stream).toList();
		}
	}

	private PlantLayout() {
	}

	/**
	 * 排出要種的格子。{@code probe} 依 (x, z) 回報那一欄能不能種、種在哪個高度。
	 * 2x2 的組會整組檢查；同種且同高度的既有樹苗算已完成的格，僅回傳缺的格。
	 */
	public static Result layout(int minX, int minZ, int maxX, int maxZ, int spacing, boolean twoByTwo,
								BiFunction<Integer, Integer, Cell> probe) {
		if (spacing < 1) throw new IllegalArgumentException("spacing must be at least 1");
		int size = twoByTwo ? 2 : 1;
		if (spacing < size) throw new IllegalArgumentException("2x2 groups need spacing of at least 2");
		List<List<Cell>> groups = new ArrayList<>();
		List<Cell> skipped = new ArrayList<>();
		for (int x = minX; x + size - 1 <= maxX; x += spacing) {
			for (int z = minZ; z + size - 1 <= maxZ; z += spacing) {
				if (!twoByTwo) {
					Cell c = probe.apply(x, z);
					if (c.ok()) groups.add(List.of(c));
					else skipped.add(c);
					continue;
				}
				List<Cell> group = List.of(probe.apply(x, z), probe.apply(x + 1, z), probe.apply(x, z + 1), probe.apply(x + 1, z + 1));
				boolean allOk = group.stream().allMatch(c -> c.ok() || ALREADY_PLANTED.equals(c.reason()));
				if (allOk && group.stream().mapToInt(Cell::y).distinct().count() == 1) {
					List<Cell> missing = group.stream().filter(Cell::ok).toList();
					if (!missing.isEmpty()) groups.add(missing);
					for (Cell c : group) {
						if (!c.ok()) skipped.add(c);
					}
					continue;
				}
				for (Cell c : group) {
					String why = !c.ok() ? c.reason() : allOk ? UNEVEN_2X2 : INCOMPLETE_2X2;
					skipped.add(new Cell(c.x(), c.y(), c.z(), why));
				}
			}
		}
		return new Result(groups, skipped);
	}

	/**
	 * 把略過的格子依原因分組成 KV 片段：{@code 原因=x,y,z;x,y,z;+3}，原因照第一次出現的順序。
	 * 座標本身帶逗號，所以座標之間用分號。
	 */
	public static Map<String, String> reasons(List<Cell> skipped) {
		Map<String, List<Cell>> byReason = new LinkedHashMap<>();
		for (Cell c : skipped) byReason.computeIfAbsent(c.reason(), _ -> new ArrayList<>()).add(c);
		Map<String, String> out = new LinkedHashMap<>();
		byReason.forEach((reason, cells) -> {
			StringBuilder sb = new StringBuilder();
			for (int i = 0; i < Math.min(SAMPLES_PER_REASON, cells.size()); i++) {
				Cell c = cells.get(i);
				if (i > 0) sb.append(';');
				sb.append(c.x()).append(',').append(c.y()).append(',').append(c.z());
			}
			if (cells.size() > SAMPLES_PER_REASON) sb.append(";+").append(cells.size() - SAMPLES_PER_REASON);
			out.put(reason, sb.toString());
		});
		return out;
	}
}
