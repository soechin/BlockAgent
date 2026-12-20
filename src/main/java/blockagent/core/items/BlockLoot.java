package blockagent.core.items;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 原版方塊掉落表({@code data/<ns>/loot_table/blocks/<方塊>.json})：玩家用某把工具挖掉一格時，可能掉什麼、一定掉什麼、至少幾個。
 * 不擲骰子，條件分成一定成立、一定不成立、看運氣三種：
 * <ul>
 * <li>玩家挖的不是爆炸，{@code survives_explosion} 一定成立、{@code explosion_decay} 不減量；挖的人在，空條件的 {@code entity_properties} 一定成立。</li>
 * <li>{@code match_tool} 照給的工具判斷：物品(含物品 tag)與附魔；不知道拿什麼工具({@link Tool#item} 是 null)時物品條件看運氣。
 *     條件也可以寫成預設判斷的名字({@code minecraft:tool/can_silk_touch}，檔案在 {@code predicate/})。</li>
 * <li>{@code match_block} 照給的方塊狀態判斷；沒給狀態時看運氣。</li>
 * <li>{@code random_chance}、{@code table_bonus}(依工具的時運等級挑機率)機率滿 1 才一定成立，0 一定不成立，其餘看運氣；
 *     {@code location_check} 與其他認不得的條件都看運氣。</li>
 * <li>{@code alternatives} 依序取第一個成立的子項：前面的子項都一定不成立、這一項一定成立時才算一定掉。
 *     一個池子裡有幾個可能成立的項目時照權重抽一個，都不算一定掉。{@code dynamic}(依方塊實體內容掉落)不列。</li>
 * <li>數量取最少：{@code set_count} 的定值或 {@code uniform} 的下限(二項分布是 0，{@code add} 加上去)，條件看運氣時取有改與沒改中較少的；
 *     時運加成({@code apply_bonus})只會加，不改下限；{@code limit_count} 夾住下限；池子的 {@code rolls} 取下限。</li>
 * </ul>
 * 依據：26.3 客戶端 jar 的 1,201 個方塊掉落表裡出現的條件、項目與修改種類全部在上面(見 {@code BlockLootTest})。
 */
public final class BlockLoot {
	private static final String TABLE_DIR = "loot_table/blocks/";
	private static final String PREDICATE_DIR = "predicate/";
	private static final String SILK_TOUCH = "minecraft:silk_touch";

	/** 挖的那把工具：物品 id(空手是 {@code minecraft:air}，不知道是 null)與附魔等級。 */
	public record Tool(String item, Map<String, Integer> enchantments) {
		public static final Tool BARE_HAND = new Tool("minecraft:air", Map.of());

		/** 只知道有沒有絲綢之觸，不知道是哪一把。 */
		public static Tool unknown(boolean silkTouch) {
			return new Tool(null, silkTouch ? Map.of(SILK_TOUCH, 1) : Map.of());
		}

		int level(String enchantment) {
			return enchantments.getOrDefault(enchantment, 0);
		}
	}

	/** 挖一格的結果：可能掉的物品 id，與一定掉的物品 id 和至少幾個。 */
	public record Drops(Set<String> possible, Map<String, Integer> guaranteed) {
	}

	private enum Truth {
		YES, NO, MAYBE;

		static Truth of(boolean b) {
			return b ? YES : NO;
		}

		Truth not() {
			return this == YES ? NO : this == NO ? YES : MAYBE;
		}
	}

	/** 一個項目展開的結果：成不成立、可能掉什麼、一定成立時一定掉什麼。 */
	private record Expansion(Truth runs, Set<String> possible, Map<String, Integer> guaranteed) {
		static final Expansion NONE = new Expansion(Truth.NO, Set.of(), Map.of());
	}

	/** 這一格的處境：方塊 id、狀態(沒給是 null)、工具。 */
	private record Context(String block, Map<String, String> state, Tool tool) {
	}

	private final Function<String, String> files;
	private final Function<String, Collection<String>> itemTag;
	private final Map<String, Optional<JsonObject>> parsed = new ConcurrentHashMap<>();

	/**
	 * @param files   jar 裡資料檔的內容，鍵是完整路徑(例如 {@code data/minecraft/loot_table/blocks/stone.json})；沒有這個檔回 null
	 * @param itemTag 物品 tag(例如 {@code minecraft:pickaxes})展開成物品 id
	 */
	public BlockLoot(Function<String, String> files, Function<String, Collection<String>> itemTag) {
		this.files = files;
		this.itemTag = itemTag;
	}

	/** 用 {@code tool} 挖掉 {@code block}(例如 {@code minecraft:grass_block})；{@code state} 是方塊狀態的屬性，不知道就給 null。沒有掉落表時是 empty。 */
	public Optional<Drops> drops(String block, Map<String, String> state, Tool tool) {
		Optional<JsonObject> table = json(TABLE_DIR, block);
		if (table.isEmpty()) return Optional.empty();
		Context ctx = new Context(block, state, tool);
		Set<String> possible = new LinkedHashSet<>();
		Map<String, Integer> guaranteed = new LinkedHashMap<>();
		JsonArray pools = table.get().getAsJsonArray("pools");
		if (pools != null) {
			for (JsonElement p : pools) pool(p.getAsJsonObject(), ctx, possible, guaranteed);
		}
		return Optional.of(new Drops(Set.copyOf(possible), Map.copyOf(guaranteed)));
	}

	private void pool(JsonObject pool, Context ctx, Set<String> possible, Map<String, Integer> guaranteed) {
		Truth runs = condition(pool.get("condition"), ctx);
		if (runs == Truth.NO) return;
		int rolls = minNumber(pool.get("rolls"));
		Truth anyRuns = Truth.NO;
		Expansion only = null;
		int candidates = 0;
		for (JsonElement e : pool.getAsJsonArray("entries")) {
			Expansion x = entry(e.getAsJsonObject(), ctx);
			if (x.runs() == Truth.NO) continue;
			possible.addAll(x.possible());
			candidates++;
			only = x;
			if (x.runs() == Truth.YES) anyRuns = Truth.YES;
			else if (anyRuns == Truth.NO) anyRuns = Truth.MAYBE;
		}
		// 一定掉：池子一定跑、只有一個項目可能成立而它一定成立，每一輪都抽到它
		if (runs == Truth.YES && candidates == 1 && only.runs() == Truth.YES && rolls > 0) {
			only.guaranteed().forEach((item, n) -> guaranteed.merge(item, n * rolls, Integer::sum));
		}
	}

	private Expansion entry(JsonObject e, Context ctx) {
		Truth runs = condition(e.get("condition"), ctx);
		if (runs == Truth.NO) return Expansion.NONE;
		String type = e.get("type").getAsString();
		switch (type) {
			case "minecraft:item" -> {
				String item = e.get("name").getAsString();
				int min = minCount(e.get("modifier"), ctx);
				Map<String, Integer> sure = runs == Truth.YES && min > 0 ? Map.of(item, min) : Map.of();
				return new Expansion(runs, Set.of(item), sure);
			}
			case "minecraft:alternatives" -> {
				Set<String> possible = new LinkedHashSet<>();
				Truth before = Truth.NO;
				for (JsonElement c : e.getAsJsonArray("children")) {
					Expansion x = entry(c.getAsJsonObject(), ctx);
					if (x.runs() == Truth.NO) continue;
					possible.addAll(x.possible());
					if (x.runs() == Truth.YES) {
						// 前面的子項都一定不成立才一定輪到這一項
						boolean sure = before == Truth.NO && runs == Truth.YES;
						return new Expansion(before == Truth.NO ? runs : Truth.MAYBE, possible, sure ? x.guaranteed() : Map.of());
					}
					before = Truth.MAYBE;
				}
				return new Expansion(before == Truth.NO ? Truth.NO : Truth.MAYBE, possible, Map.of());
			}
			default -> {
				// dynamic(方塊實體的內容)與其他：可能有東西，但不知道是什麼
				return new Expansion(Truth.MAYBE, Set.of(), Map.of());
			}
		}
	}

	/** 修改後的最少數量(從 1 開始)。 */
	private int minCount(JsonElement modifiers, Context ctx) {
		int min = 1;
		for (JsonElement m : list(modifiers)) {
			JsonObject f = m.getAsJsonObject();
			Truth applies = condition(f.get("condition"), ctx);
			if (applies == Truth.NO) continue;
			int changed = switch (f.get("type").getAsString()) {
				case "minecraft:set_count" -> {
					int n = minNumber(f.get("count"));
					yield f.has("add") && f.get("add").getAsBoolean() ? min + n : n;
				}
				case "minecraft:limit_count" -> {
					JsonObject limit = f.getAsJsonObject("limit");
					int lo = limit != null && limit.has("min") ? minNumber(limit.get("min")) : Integer.MIN_VALUE;
					int hi = limit != null && limit.has("max") ? minNumber(limit.get("max")) : Integer.MAX_VALUE;
					yield Math.max(lo, Math.min(hi, min));
				}
				// apply_bonus 只加不減；explosion_decay 只在爆炸時減；copy_* 不改數量
				default -> min;
			};
			min = applies == Truth.YES ? changed : Math.min(min, changed);
		}
		return Math.max(0, min);
	}

	private Truth condition(JsonElement c, Context ctx) {
		if (c == null) return Truth.YES;
		if (c.isJsonPrimitive()) {
			Optional<JsonObject> named = json(PREDICATE_DIR, c.getAsString());
			return named.map(o -> condition(o, ctx)).orElse(Truth.MAYBE);
		}
		if (c.isJsonArray()) return allOf(c.getAsJsonArray(), ctx);
		JsonObject o = c.getAsJsonObject();
		return switch (o.get("type").getAsString()) {
			case "minecraft:survives_explosion" -> Truth.YES;
			case "minecraft:inverted" -> condition(o.get("term"), ctx).not();
			case "minecraft:all_of" -> allOf(o.getAsJsonArray("terms"), ctx);
			case "minecraft:any_of" -> anyOf(o.getAsJsonArray("terms"), ctx);
			case "minecraft:match_tool" -> matchTool(o.getAsJsonObject("predicate"), ctx.tool());
			case "minecraft:match_block" -> matchBlock(o, ctx);
			case "minecraft:random_chance" -> chance(o.get("chance").getAsDouble());
			case "minecraft:table_bonus" -> {
				JsonArray chances = o.getAsJsonArray("chances");
				int level = ctx.tool().level(o.get("enchantment").getAsString());
				yield chance(chances.get(Math.min(level, chances.size() - 1)).getAsDouble());
			}
			case "minecraft:entity_properties" -> {
				JsonObject predicate = o.getAsJsonObject("predicate");
				yield predicate == null || predicate.isEmpty() ? Truth.YES : Truth.MAYBE;
			}
			default -> Truth.MAYBE;
		};
	}

	private Truth allOf(JsonArray terms, Context ctx) {
		Truth out = Truth.YES;
		for (JsonElement t : terms) {
			Truth v = condition(t, ctx);
			if (v == Truth.NO) return Truth.NO;
			if (v == Truth.MAYBE) out = Truth.MAYBE;
		}
		return out;
	}

	private Truth anyOf(JsonArray terms, Context ctx) {
		Truth out = Truth.NO;
		for (JsonElement t : terms) {
			Truth v = condition(t, ctx);
			if (v == Truth.YES) return Truth.YES;
			if (v == Truth.MAYBE) out = Truth.MAYBE;
		}
		return out;
	}

	private static Truth chance(double p) {
		return p >= 1 ? Truth.YES : p <= 0 ? Truth.NO : Truth.MAYBE;
	}

	private Truth matchTool(JsonObject predicate, Tool tool) {
		if (predicate == null) return Truth.YES;
		Truth out = Truth.YES;
		for (Map.Entry<String, JsonElement> e : predicate.entrySet()) {
			Truth v = switch (e.getKey()) {
				case "items" -> tool.item() == null ? Truth.MAYBE : Truth.of(ids(e.getValue(), itemTag).contains(tool.item()));
				case "predicates" -> enchantments(e.getValue().getAsJsonObject(), tool);
				default -> Truth.MAYBE;
			};
			if (v == Truth.NO) return Truth.NO;
			if (v == Truth.MAYBE) out = Truth.MAYBE;
		}
		return out;
	}

	/** 工具上的附魔條件({@code minecraft:enchantments})；別的物品元件條件看運氣。 */
	private static Truth enchantments(JsonObject predicates, Tool tool) {
		Truth out = Truth.YES;
		for (Map.Entry<String, JsonElement> e : predicates.entrySet()) {
			if (!"minecraft:enchantments".equals(e.getKey())) {
				out = Truth.MAYBE;
				continue;
			}
			for (JsonElement need : e.getValue().getAsJsonArray()) {
				JsonObject n = need.getAsJsonObject();
				JsonElement which = n.get("enchantments");
				if (which == null || !which.isJsonPrimitive() || which.getAsString().startsWith("#")) {
					out = Truth.MAYBE;
					continue;
				}
				int min = n.has("levels") && n.getAsJsonObject("levels").has("min") ? n.getAsJsonObject("levels").get("min").getAsInt() : 1;
				if (tool.level(which.getAsString()) < min) return Truth.NO;
			}
		}
		return out;
	}

	private static Truth matchBlock(JsonObject o, Context ctx) {
		if (o.has("blocks") && !ids(o.get("blocks"), _ -> List.of()).contains(ctx.block())) return Truth.NO;
		JsonObject want = o.getAsJsonObject("state");
		if (want == null || want.isEmpty()) return Truth.YES;
		if (ctx.state() == null) return Truth.MAYBE;
		for (Map.Entry<String, JsonElement> e : want.entrySet()) {
			if (!e.getValue().isJsonPrimitive()) return Truth.MAYBE;
			if (!e.getValue().getAsString().equals(ctx.state().get(e.getKey()))) return Truth.NO;
		}
		return Truth.YES;
	}

	/** 物品或方塊的列舉：一個 id、一串 id、或 {@code #tag}。 */
	private static Set<String> ids(JsonElement v, Function<String, Collection<String>> tag) {
		Set<String> out = new LinkedHashSet<>();
		for (JsonElement e : list(v)) {
			String s = e.getAsString();
			if (s.startsWith("#")) out.addAll(tag.apply(Recipes.norm(s.substring(1))));
			else out.add(Recipes.norm(s));
		}
		return out;
	}

	private static List<JsonElement> list(JsonElement v) {
		if (v == null) return List.of();
		if (v.isJsonArray()) return v.getAsJsonArray().asList();
		return List.of(v);
	}

	/** 數值的下限：定值、{@code uniform} 的 min；二項分布與認不得的是 0。 */
	private static int minNumber(JsonElement n) {
		if (n == null) return 1;
		if (n.isJsonPrimitive()) return (int) Math.floor(n.getAsDouble());
		JsonObject o = n.getAsJsonObject();
		String type = o.has("type") ? o.get("type").getAsString() : "minecraft:uniform";
		return switch (type) {
			case "minecraft:constant" -> (int) Math.floor(o.get("value").getAsDouble());
			case "minecraft:uniform" -> o.has("min") ? minNumber(o.get("min")) : 0;
			default -> 0;
		};
	}

	private Optional<JsonObject> json(String dir, String id) {
		String norm = Recipes.norm(id);
		int colon = norm.indexOf(':');
		String path = "data/" + norm.substring(0, colon) + "/" + dir + norm.substring(colon + 1) + ".json";
		return parsed.computeIfAbsent(path, p -> {
			String text = files.apply(p);
			return text == null ? Optional.empty() : Optional.of(JsonParser.parseString(text).getAsJsonObject());
		});
	}
}
