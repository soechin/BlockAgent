package blockagent.game.tools;


import blockagent.game.Agent;
import blockagent.game.ClientThread;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.scan.Observation;
import blockagent.game.scan.TaggedBlocks;
import blockagent.game.world.RuleGuard;
import blockagent.core.EventQueue;
import blockagent.core.items.ItemMatcher;
import blockagent.game.tasks.station.SmeltTask;
import blockagent.mcp.Args;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry;
import blockagent.mcp.ToolRegistry.Hints;
import blockagent.mcp.ToolResult;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * 所有 MCP 工具(docs/SPEC.md S4.2)。沒有自動幫忙、連線、切換世界、執行指令的工具(S4.2 最後一點)；
 * follow 只在 AI 自己呼叫時才跟(需求 M2.5)。
 * 說明、參數和回應都是給模型看的精簡英文(S3.0)；HUD 和聊天是給人看的，不在這裡。
 */
public final class Tools {
	private Tools() {
	}

	interface GameFn extends Function<Minecraft, ToolResult> {
	}

	/** 背景任務等多久(S4.3)：預設 30 秒，0 表示開始後立刻回傳。 */
	static final int DEFAULT_WAIT_SEC = 30;
	/** {@code smelt} 一次最多幾件：每座熔爐原料格一疊(原版 Item.DEFAULT_MAX_STACK_SIZE)，分到最多 {@link SmeltTask#MAX_FURNACES} 座。 */
	static final int SMELT_MAX_COUNT = SmeltTask.MAX_FURNACES * Item.DEFAULT_MAX_STACK_SIZE;
	/** 執行中且無背景任務與反射時，wait_events 最多只等這麼久(秒)，避免等回血或等熔爐時呆站 60 秒。 */
	static final int IDLE_MAX_WAIT_SEC = 10;

	static int effectiveWaitSec(int requestedSec, boolean running, boolean hasTask, boolean hasReflex) {
		if (running && !hasTask && !hasReflex) return Math.min(requestedSec, IDLE_MAX_WAIT_SEC);
		return requestedSec;
	}

	// ---- 共用 ----

	static ToolResult notInWorld() {
		return ToolResult.error(ErrorCode.SESSION_ENDED, "not in a world");
	}


	/** 觀察類：在世界裡就能用(包括暫停時)。 */
	static ToolResult observe(GameFn fn) throws Exception {
		return ClientThread.call(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (mc.player == null || mc.level == null) return notInWorld();
			return fn.apply(mc);
		});
	}

	/** 動作類：只有 RUNNING 才能用(S8.1)。 */
	static ToolResult act(Agent a, GameFn fn) throws Exception {
		return actConfirmed(a, mc -> CompletableFuture.completedFuture(fn.apply(mc)));
	}

	static ToolResult actExclusive(Agent a, String name, GameFn fn) throws Exception {
		return actExclusiveConfirmed(a, name, mc -> CompletableFuture.completedFuture(fn.apply(mc)));
	}

	static ToolResult actExclusiveConfirmed(Agent a, String name, Function<Minecraft, CompletableFuture<ToolResult>> fn) throws Exception {
		return actConfirmed(a, mc -> {
			ToolResult busy = a.tasks.claim(name, false);
			return busy == null ? fn.apply(mc) : CompletableFuture.completedFuture(busy);
		});
	}

	static ToolResult actConfirmed(Agent a, Function<Minecraft, CompletableFuture<ToolResult>> fn) throws Exception {
		a.idle.touch();
		var pending = ClientThread.call(() -> {
			Minecraft mc = Minecraft.getInstance();
			switch (a.session.state()) {
				case RUNNING -> {
				}
				case ENDED -> {
					return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.SESSION_ENDED, "session ended", "end your turn"));
				}
				case NO_WORLD -> {
					return CompletableFuture.completedFuture(notInWorld());
				}
				case READY -> {
					return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.PAUSED, "user has not started the AI yet",
						"call wait_events until session_started"));
				}
				default -> {
					return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.PAUSED, "paused by user"));
				}
			}
			if (mc.player == null || mc.level == null) return CompletableFuture.completedFuture(notInWorld());
			return fn.apply(mc);
		});
		return pending.join();
	}

	/**
	 * 註冊會開始背景任務的工具。每個都多兩個參數(說明寫在 instructions，不在每個工具重複)：
	 * replace(取代進行中的任務)和 wait_sec(任務開始後等到結束才回傳，預設 30 秒，0 立刻回傳；S4.3、S5.1)。
	 */
	static void taskTool(ToolRegistry t, Agent a, String name, String description, Hints hints, Schema schema,
								 ToolRegistry.Handler handler) {
		t.register(name, description, hints, schema
				.bool("replace", null, false).def(false)
				.integer("wait_sec", null, false).range(0, 120).def(DEFAULT_WAIT_SEC).build(),
			args -> {
				int sec = new Args(args).integer("wait_sec", DEFAULT_WAIT_SEC, 0, 120);
				ToolResult r = handler.call(args);
				if (sec == 0 || !r.isOk() || !"running".equals(statusOf(r))) return r;
				// awaitTask 已接手等待並決定要回哪些事件，不再讓 ToolRegistry 尾端把 task_progress 倒出來
				return r.withSuffixHandled(awaitTask(a, "task_wait", name, sec, true, startedTaskId(r)));
			});
	}

	static String statusOf(ToolResult r) {
		var s = r.structured().get("status");
		return s == null || s.isJsonNull() ? null : s.getAsString();
	}

	static long startedTaskId(ToolResult result) {
		return result.structured().get("task_id").getAsLong();
	}

	/** taskOnly：特定任務結束或目前無任務時回傳，進度事件留在佇列。 */
	static String awaitTask(Agent a, String via, String toolName, int sec, boolean taskOnly, long expectedId) throws InterruptedException {
		var task = a.tasks.pendingResult();
		long id = expectedId > 0 ? expectedId : task == null ? 0 : task.id();
		java.util.function.BooleanSupplier keepWaiting = () -> !taskOnly
			|| (task != null && task.id() == id && a.tasks.pendingResult() == task);
		EventQueue.Delivery delivery = taskOnly
			? a.events.awaitDelivery(sec * 1000L, keepWaiting, EventQueue::wakesTaskWait)
			: a.events.awaitDelivery(sec * 1000L, keepWaiting, _ -> true);
		String text = a.recordEventDelivery(via, toolName, delivery);
		// 任務可能在這幾行之間結束(client thread)：只讀一次，回「還在跑」或「結案」其中之一，不會兩個都漏掉
		boolean running = taskOnly && keepWaiting.getAsBoolean();
		if (taskOnly && !running && id > 0) {
			String taskGroup = Long.toString(id);
			boolean delivered = delivery.events().stream().anyMatch(e -> EventQueue.taskConclusion(e) && taskGroup.equals(e.group()));
			var result = delivered ? null : a.tasks.result(id);
			if (result != null) return text.isEmpty() ? "OK " + result.line() : "OK " + result.line() + "\n" + text;
		}
		if (running) {
			String wait = waitRunningLine(task.name(), id, a.tasks.progressSnapshot(), text.isEmpty() ? sec : -1, a.reflexes.unstuckAttempts());
			String hint = " | hint=wait_events task_only=true to keep waiting";
			return text.isEmpty() ? wait + hint : text + "\n" + wait + hint;
		}
		if (!text.isEmpty()) return text;
		return taskOnly ? "OK no_task" : Kv.of("OK no_events").put("waited", sec + "s").toString();
	}

	/** WAIT task_running 摘要與任務 ID 供輪詢及補查。 */
	static String waitRunningLine(String taskName, long taskId, String progress, int waitedSec, int unstuckAttempts) {
		Kv kv = Kv.of("WAIT task_running").put("task", taskName).put("task_id", taskId);
		if (progress != null && !progress.isBlank() && !"-".equals(progress)) kv.raw(progress);
		if (waitedSec >= 0) kv.put("waited", waitedSec + "s");
		if (unstuckAttempts > 0) kv.put("unstuck", unstuckAttempts);
		return kv.toString();
	}


	static String norm(String id) {
		String s = id.trim().toLowerCase(java.util.Locale.ROOT);
		return s.contains(":") ? s : "minecraft:" + s;
	}

	public static Item parseItem(String id) {
		Identifier rl = Identifier.tryParse(norm(id));
		if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) throw new Args.BadArgument("unknown item id: " + id);
		return BuiltInRegistries.ITEM.getValue(rl);
	}

	static Block parseBlock(String id) {
		Identifier rl = Identifier.tryParse(norm(id));
		if (rl == null || !BuiltInRegistries.BLOCK.containsKey(rl)) {
			boolean isItem = rl != null && BuiltInRegistries.ITEM.containsKey(rl);
			throw new Args.BadArgument("unknown block id: " + id + (isItem ? " (this is an item id, not a block id)" : ""));
		}
		return BuiltInRegistries.BLOCK.getValue(rl);
	}

	static List<Block> blocksInTag(TagKey<Block> tag) {
		return TaggedBlocks.of(tag);
	}

	/** 對應到標準方塊 tag 的群組名稱(純對照表，方便單元測試驗證)。 */
	static TagKey<Block> blockGroupTag(String s) {
		return switch (s) {
			case "leaves" -> BlockTags.LEAVES;
			case "bed", "beds" -> BlockTags.BEDS;
			case "door", "doors" -> BlockTags.DOORS;
			case "plank", "planks" -> BlockTags.PLANKS;
			case "wool" -> BlockTags.WOOL;
			case "stair", "stairs" -> BlockTags.STAIRS;
			case "slab", "slabs" -> BlockTags.SLABS;
			case "fence", "fences" -> BlockTags.FENCES;
			case "trapdoor", "trapdoors" -> BlockTags.TRAPDOORS;
			case "crop", "crops" -> BlockTags.CROPS;
			case "sapling", "saplings" -> BlockTags.SAPLINGS;
			default -> null;
		};
	}

	/** mine/find_blocks/goto_block 的方塊參數：方塊 id，或群組(log、bed、door、wool、iron_ore 含深板岩…)。 */
	static List<Block> parseBlockGroup(String raw) {
		String s = raw.trim().toLowerCase(java.util.Locale.ROOT).replace("minecraft:", "");
		TagKey<Block> directTag = blockGroupTag(s);
		if (directTag != null) return blocksInTag(directTag);
		switch (s) {
			case "log", "logs", "wood" -> {
				return TaggedBlocks.naturalLogs();
			}
			case "chests" -> {
				return List.of(Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.BARREL);
			}
			case "furnaces" -> {
				return List.of(Blocks.FURNACE, Blocks.BLAST_FURNACE, Blocks.SMOKER);
			}
			case "stone" -> {
				return List.of(Blocks.STONE);
			}
			case "end_city" -> {
				return Observation.endCityBlocks();
			}
			case "any_ore", "ores" -> {
				return TaggedBlocks.allOres();
			}
			default -> {
			}
		}
		if (s.endsWith("_ore") || s.endsWith("_ores")) {
			String base = s.endsWith("_ores") ? s : s + "s";
			TagKey<Block> tag = TagKey.create(Registries.BLOCK, Identifier.withDefaultNamespace(base));
			List<Block> list = blocksInTag(tag);
			if (!list.isEmpty()) return list;
		}
		return List.of(parseBlock(s));
	}

	/** 逗號(或頓號)分隔的方塊清單：去重，最多 8 種。find_blocks 和 clear_area 共用。 */
	static List<String> parseTypeList(String raw, String name) {
		List<String> types = new ArrayList<>();
		for (String s : raw.split("[,，、]")) if (!s.isBlank() && !types.contains(s.strip())) types.add(s.strip());
		if (types.isEmpty()) throw new Args.BadArgument(name + " must not be empty");
		if (types.size() > 8) throw new Args.BadArgument(name + ": at most 8 block types");
		return types;
	}

	/**
	 * 找生物或載具：數字是 entity id；否則是種類(例如 sheep、oak_boat)，找 range 格內最近、符合 filter 的那個。
	 * attack、hunt、use_on_entity、mount 共用(target 可以是字串或整數，Args.strOrInt)。
	 */
	static Entity resolveEntity(Minecraft mc, String target, double range, java.util.function.Predicate<Entity> filter) {
		LocalPlayer p = mc.player;
		try {
			// id 也要符合同樣的條件和距離，不然可以用 id 打到範圍外或不該選的實體(M10)
			Entity byId = mc.level.getEntity(Integer.parseInt(target.trim()));
			return byId != null && byId.isAlive() && byId.distanceTo(p) <= range && filter.test(byId) ? byId : null;
		} catch (NumberFormatException ignored) {
			// 不是 id，當成種類
		}
		String type = norm(target);
		Entity best = null;
		double bestD = Double.MAX_VALUE;
		for (Entity x : mc.level.getEntities(p, p.getBoundingBox().inflate(range), x -> x.isAlive() && filter.test(x))) {
			if (BuiltInRegistries.ENTITY_TYPE.getKey(x.getType()).toString().equals(type) && x.distanceTo(p) < bestD) {
				bestD = x.distanceTo(p);
				best = x;
			}
		}
		return best;
	}



	static ToolResult entityNotFound(String target, int range) {
		return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("target", target).put("range", range), "no such entity nearby",
			"get_surroundings for ids, or move closer");
	}

	static BlockPos pos(Args a, String prefix) {
		return new BlockPos(a.integer(prefix + "x"), a.integer(prefix + "y"), a.integer(prefix + "z"));
	}

	/** 區域端點等 "x,y,z" 參數(S3.0b)。 */
	public static BlockPos corner(Args a, String name) {
		String[] parts = a.str(name).split("[ ,]+");
		if (parts.length != 3) throw new Args.BadArgument(name + " must be \"x,y,z\"");
		try {
			return new BlockPos(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()), Integer.parseInt(parts[2].trim()));
		} catch (NumberFormatException e) {
			throw new Args.BadArgument(name + " must be \"x,y,z\" (integers)");
		}
	}

	static Schema xyz(Schema s) {
		return s.integer("x", null, true).integer("y", null, true).integer("z", null, true);
	}

	static Schema area(Schema s) {
		return s.string("from", "Corner \"x,y,z\"", true).string("to", "Opposite corner \"x,y,z\", inclusive", true);
	}


	static ToolResult tooFar(BlockPos p) {
		return ToolResult.error(ErrorCode.PATH_BLOCKED, Kv.of().put("pos", Fmt.pos(p)), "out of reach", "goto closer first");
	}

	static ToolResult invalidBlockTarget(BlockPos pos) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(pos)), "position is unloaded or outside the world");
	}

	/** 放置失敗時檢查目標格(含門/床等雙格方塊的配對格)是否被玩家自己或其他實體碰撞箱擋住。 */
	public static boolean entityBlocksPlacement(Minecraft mc, BlockPos pos, BlockState state) {
		var box = new net.minecraft.world.phys.AABB(pos);
		BlockPos companion = RuleGuard.companionCell(state, pos);
		if (companion != null) box = box.minmax(new net.minecraft.world.phys.AABB(companion));
		return !mc.level.getEntitiesOfClass(Entity.class, box, e -> e.isAlive() && e.blocksBuilding).isEmpty();
	}

	static ToolResult missingItem(Item item, int have, int need) {
		return missingItem(item, have, need, null);
	}

	static ToolResult missingItem(Item item, int have, int need, ItemMatcher matcher) {
		Kv kv = Kv.of().put("item", Inv.id(item)).put("have", have).put("need", need);
		if (matcher != null && !matcher.isAny()) kv.put("match", matcher.raw());
		return ToolResult.error(ErrorCode.MISSING_MATERIALS, kv, "not enough in inventory");
	}

	/** 物品鍵 {@code id} 或 {@code id[條件]}。 */
	static ItemMatcher.Spec parseSpec(String raw) {
		try {
			return ItemMatcher.parseSpec(raw);
		} catch (IllegalArgumentException e) {
			throw new Args.BadArgument(e.getMessage());
		}
	}

	/** 逗號分隔的物品鍵清單；方括號裡的逗號屬於條件，不拆開。 */
	static List<String> splitSpecs(String raw) {
		List<String> out = new ArrayList<>();
		int depth = 0, start = 0;
		for (int i = 0; i <= raw.length(); i++) {
			char c = i < raw.length() ? raw.charAt(i) : ',';
			if (c == '[') depth++;
			else if (c == ']') depth = Math.max(0, depth - 1);
			else if (c == ',' && depth == 0) {
				String part = raw.substring(start, i).strip();
				if (!part.isEmpty()) out.add(part);
				start = i + 1;
			}
		}
		if (out.isEmpty()) throw new Args.BadArgument("store must list at least one item");
		return out;
	}

	static ItemMatcher parseMatch(Args g) {
		if (!g.has("match")) return ItemMatcher.ANY;
		try {
			return ItemMatcher.parse(g.str("match"));
		} catch (IllegalArgumentException e) {
			throw new Args.BadArgument(e.getMessage());
		}
	}


	// ---- 註冊 ----

	public static void registerAll(Agent a) {
		ToolRegistry t = a.tools;
		ObserveTools.register(t, a);
		ActionTools.register(t, a);
		WorldTools.register(t, a);
		EntityTools.register(t, a);
		StationTools.register(t, a);
	}

	// ---- 實作細節 ----

	static boolean isChest(BlockState st) {
		return st.is(Blocks.CHEST) || st.is(Blocks.TRAPPED_CHEST) || st.is(Blocks.BARREL) || st.is(BlockTags.SHULKER_BOXES) || st.is(Blocks.ENDER_CHEST);
	}

	/** 挖得到掉落物的最低工具(A14、H12：原本鎬子等級錯一階)。 */
	static String toolHint(BlockState st) {
		if (st.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
			if (st.is(BlockTags.NEEDS_DIAMOND_TOOL)) return "diamond_pickaxe+";
			if (st.is(BlockTags.NEEDS_IRON_TOOL)) return "iron_pickaxe+";
			if (st.is(BlockTags.NEEDS_STONE_TOOL)) return "stone_pickaxe+";
			return "wooden_pickaxe+";
		}
		if (st.is(BlockTags.MINEABLE_WITH_AXE)) return "axe";
		if (st.is(BlockTags.MINEABLE_WITH_SHOVEL)) return "shovel";
		if (st.is(BlockTags.MINEABLE_WITH_HOE)) return "hoe";
		return "suitable_tool";
	}

	static ToolResult notFoundBlocks(String type, int radius, java.util.Collection<Block> blocks) {
		String hint = TaggedBlocks.hasOre(blocks)
			? "use dig_tunnel with stop_on to dig downward or horizontal branches for ores"
			: "explore elsewhere, or mine with search=true";
		return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("type", type).put("radius", radius), "none found in loaded chunks", hint);
	}


	static ItemMatcher parseNamedMatch(Args g, String key) {
		if (!g.has(key)) return ItemMatcher.ANY;
		try {
			return ItemMatcher.parse(g.str(key));
		} catch (IllegalArgumentException e) {
			throw new Args.BadArgument(e.getMessage());
		}
	}

	static BlockPos optionalPos(Args g) {
		boolean hx = g.has("x"), hy = g.has("y"), hz = g.has("z");
		if (!hx && !hy && !hz) return null;
		if (!hx || !hy || !hz) throw new Args.BadArgument("x, y and z must all be provided together");
		return pos(g, "");
	}

}
