package blockagent.game.tools;


import blockagent.game.scan.BlockScan;
import blockagent.game.scan.Stations;
import blockagent.core.world.CropFacts;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.FillCommands;
import blockagent.game.build.BuildPreflight;
import blockagent.game.nav.Nav;
import blockagent.game.scan.BuildTarget;
import blockagent.game.scan.AreaInspection;
import blockagent.game.scan.Crops;
import blockagent.game.scan.LightScan;
import blockagent.game.scan.Observation;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import blockagent.core.items.ItemMatcher;
import blockagent.core.items.Recipes;
import blockagent.core.world.TunnelPlanner;
import blockagent.core.items.WorkstationPolicy;
import blockagent.game.tasks.build.MakePathTask;
import blockagent.game.tasks.Torches;
import blockagent.game.tasks.build.BuildTask;
import blockagent.game.tasks.build.ClearAreaTask;
import blockagent.game.tasks.build.CommandBuildTask;
import blockagent.game.tasks.station.CraftTask;
import blockagent.game.tasks.gather.DigTunnelTask;
import blockagent.game.tasks.build.LightAreaTask;
import blockagent.game.tasks.gather.FarmTask;
import blockagent.game.tasks.gather.HarvestTask;
import blockagent.game.tasks.gather.PlantTask;
import blockagent.game.tasks.gather.MineTask;
import blockagent.game.tasks.station.SmeltTask;
import blockagent.game.tasks.StationTask;
import blockagent.mcp.Args;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry.Hints;
import blockagent.core.result.ToolResult;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static blockagent.game.tools.Tools.*;

/** 採集、合成、熔煉、建造、藍圖、農作、照明與睡眠工具。 */
final class WorldTools {
	private WorldTools() {
	}

	static List<ToolDef> defs(ToolHost a) {
		return List.of(
			clearAreaTool(a),
			mineTool(a),
			digTunnelTool(a),
			makePathTool(a),
			craftTool(a),
			smeltTool(a),
			buildWallTool(a),
			buildHouseTool(a),
			buildBlueprintTool(a),
			tillAndPlantTool(a),
			plantTool(a),
			lightAreaTool(a),
			harvestTool(a),
			sleepTool(a));
	}

	// ===== 高階命令 =====
	private static ToolDef clearAreaTool(ToolHost a) {
		return ToolDef.task("clear_area", "Walk over and clear natural blocks of given types in a box, like a normal player. "
				+ "Only cells loaded and matching at start are handled.",
			Hints.DESTRUCTIVE, area(Schema.object())
				.string("block", "Block id or group (e.g. birch_leaves, leaves); comma-separate up to 8, e.g. dirt,stone", true),
			args -> {
				Args g = new Args(args);
				var region = AreaInspection.Region.between(corner(g, "from"), corner(g, "to"));
				region.volume();
				Set<Block> blocks = new java.util.HashSet<>();
				for (String type : parseTypeList(g.str("block"), "block")) blocks.addAll(parseBlockGroup(type));
				return act(a, mc -> clearArea(a, mc, region, blocks, g.bool("replace", false)));
			});
	}

	private static ToolDef mineTool(ToolHost a) {
		return ToolDef.task("mine", "Find blocks, walk there, mine and pick them up until count is reached. Checks tool and inventory "
				+ "space first. Optional tool_match enforces a matching tool on target blocks only (normal tools for clearing stone).",
			Hints.DESTRUCTIVE, Schema.object().string("block", "Block id or group: log, stone, coal_ore, iron_ore (incl. deepslate)...", true)
				.integer("count", null, true).range(1, 640).integer("radius", null, false).range(8, 96).def(48)
				.bool("search", "If not enough are loaded, explore outward (up to 5 min)", false).def(false)
				.string("tool_match", "Optional tool filter for target blocks: fortune, silk_touch, best_dur...", false),
			args -> {
				Args g = new Args(args);
				List<Block> blocks = parseBlockGroup(g.str("block"));
				int count = g.integer("count", 1, 1, 640);
				int r = g.integer("radius", 48, 8, 96);
				boolean search = g.bool("search", false);
				String label = g.str("block");
				ItemMatcher toolMatcher = parseNamedMatch(g, "tool_match");
				return act(a, mc -> {
					BlockState st = blocks.getFirst().defaultBlockState();
					boolean creative = Creative.isCreative(mc);
					if (!toolMatcher.isAny() && !creative) {
						if (Inv.findBestMiningTool(mc.player, st, toolMatcher, true) < 0) {
							return ToolResult.error(ErrorCode.MISSING_TOOL,
								Kv.of().put("block", label).put("tool_match", toolMatcher.raw()),
								"no suitable tool matching " + toolMatcher.raw() + " in inventory",
								"craft or enchant a matching tool, or omit tool_match");
						}
					} else if (st.requiresCorrectToolForDrops() && !creative) {
						boolean ok = Inv.find(mc.player, s -> s.isCorrectToolForDrops(st)) >= 0;
						if (!ok) {
							String need = toolHint(st);
							return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("block", label).put("need", need),
								"no suitable tool in inventory", "craft " + need + " first");
						}
					}
					if (Inv.freeSlots(mc.player) == 0 && !creative) {
						return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0), "inventory is full",
							"store items with deposit (sorts them into your chests), or drop junk");
					}
					List<BlockPos> found = BlockScan.scan(mc, blocks, r, count, p -> a.kit.guard.canBreak(mc.level, p).allowed());
					if (found.isEmpty() && !search) return notFoundBlocks(label, r, blocks);
					List<String> warnings = new ArrayList<>();
					if (found.size() < count) warnings.add(search ? "not enough loaded; will search outward" : "not enough loaded; may stop early");
					if (!creative && toolMatcher.isAny() && !st.requiresCorrectToolForDrops()) {
						var tag = st.is(BlockTags.MINEABLE_WITH_AXE) ? ItemTags.AXES
							: st.is(BlockTags.MINEABLE_WITH_SHOVEL) ? ItemTags.SHOVELS : null;
						if (tag != null && Inv.find(mc.player, stack -> stack.is(tag)) < 0) warnings.add("no " + toolHint(st) + " in inventory");
					}
					Kv pre = Kv.of().put("found", found.size() + (found.size() >= count ? "+" : ""))
						.putIf(!warnings.isEmpty(), "warn", String.join("; ", warnings)).raw(Creative.noDropsNote(mc));
					return a.tasks.start(new MineTask(a.kit, blocks, label, count, r, search, toolMatcher), g.bool("replace", false), pre.toString());
				});
			});
	}

	private static ToolDef makePathTool(ToolHost a) {
		return ToolDef.task("make_path", "Build a road you can walk both ways, lit where it is dark, along the straight line from the start "
				+ "to x,z (use this to connect two places). It does not detour: each block forward it walks level or 1 block up or down, "
				+ "staying close to the even slope from the start height to the destination height, digging through what is in the way, "
				+ "filling gaps and paving over lava with blocks from your inventory (netherrack, dirt, cobbled deepslate, cobblestone... "
				+ "cheapest first; placed blocks stay as part of the road), replacing magma floors and putting out fire. "
				+ "The destination may be far away or not loaded yet. Every step can be walked back (no drop of more than 1 block), "
				+ "so goto can use the road later. The road is 3 wide wherever stepping off the side would hurt (lava, fire, or a fall of "
				+ "more than 3 blocks), 1 wide over small gaps; both ends get firm footing the same way (e.g. just outside a portal in "
				+ "mid-air). Lava beside or above the road is sealed off. "
				+ "Where it is dark even by day (caves, underground, the Nether) it places a torch every so often; with no torches it still "
				+ "builds and reports unlit, unlit_from, unlit_to. "
				+ "When the straight line cannot go on it stops where it got to and says why (PATH_BLOCKED): blocks it may not break "
				+ "(protected or someone else's blocks, a nether portal frame), water or lava that would flow in, or too steep "
				+ "(the destination is higher or lower than it is far away: start or aim farther away horizontally, the report says how far). "
				+ "Over lava or a deep gap it can only pave level or 1 block down (not along a diagonal), so a road that must climb there, "
				+ "or descend along a diagonal, stops where it would drift more than 8 blocks from the slope. "
				+ "It never changes the route for lack of fill blocks: when the stretch ahead needs more than you carry it stops before that "
				+ "stretch with MISSING_MATERIALS, missing=fill_blocks:N, have, need (need counts only the stretch planned so far: bring "
				+ "several stacks for a long road). "
				+ "Result: arrived, length (blocks walked), dug, placed, blocks_left, torches_placed, from, to. "
				+ "Give y to end at that height. from sets where the road starts (default: where you stand); if you stand on the straight "
				+ "line from there to x,z it goes on from where you stand, otherwise it walks to from first. A destination outside the world or more than " + MAX_ROAD_DISTANCE + " blocks away is refused: make a long "
				+ "road in parts. Every result, also when it stops or is interrupted, has from and to: call make_path again with the same "
				+ "from and x,y,z to continue the same road (the part already made is walked, not rebuilt), or with from and to swapped to "
				+ "make it the other way along the same line; without from it draws a new line from where you stand. To just walk back "
				+ "along a road already made, use goto.",
			Hints.DESTRUCTIVE, Schema.object().integer("x", null, true).integer("y", "Height to arrive at (optional)", false).integer("z", null, true)
				.string("from", "Start \"x,y,z\" (feet); default: where you stand", false),
			args -> {
				Args g = new Args(args);
				int x = g.integer("x"), z = g.integer("z");
				Integer y = g.has("y") ? g.integer("y", 0, -64, 320) : null;
				BlockPos from = g.has("from") ? corner(g, "from") : null;
				boolean replace = g.bool("replace", false);
				return act(a, mc -> {
					BlockPos at = from != null ? from : mc.player.blockPosition();
					// 給了高度時也算上下差：目的地在正下方十幾格也還要開
					int distance = Math.max(Math.max(Math.abs(x - at.getX()), Math.abs(z - at.getZ())), y == null ? 0 : Math.abs(y - at.getY()));
					ToolResult bad = makePathEnds(mc.level, at, x, y, z, distance);
					if (bad != null) return bad;
					Kv pre = Kv.of().put("direction", Fmt.compass(net.minecraft.world.phys.Vec3.atCenterOf(at), new net.minecraft.world.phys.Vec3(x + 0.5, at.getY() + 0.5, z + 0.5))).put("distance", distance);
					return a.tasks.start(new MakePathTask(a.kit, from, x, y, z, distance), replace, pre.toString());
				});
			});
	}

	/**
	 * 一條路最遠開多長(水平或上下取大的，單位：格)。設計取捨：每次排路都把整條直線({@code RoadLine})重畫一次，一欄記一組座標，再從頭找人站在哪一欄；
	 * 1 萬格是 80 KB、一次掃過不到 1 ms，光走完就要約 40 分鐘(原版走路每秒約 4.3 格)，已經比一次開路的時間長得多；更遠的路分段給目標。
	 */
	static final int MAX_ROAD_DISTANCE = 10_000;

	/**
	 * make_path 的起點與目標合不合理：起點或目標在世界之外(原版 {@code Level.isInWorldBounds}：建築高度之內、水平 ±30,000,000 格)、
	 * 就在腳邊、或比 {@link #MAX_ROAD_DISTANCE} 遠，回錯誤；合理回 null。沒給高度時目標的高度照起點算。
	 */
	static ToolResult makePathEnds(Level level, BlockPos at, int x, Integer y, int z, int distance) {
		if (!level.isInWorldBounds(at)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("from", Fmt.pos(at)), "the start is outside the world",
				"give a start inside the world");
		}
		if (!level.isInWorldBounds(new BlockPos(x, y == null ? at.getY() : y, z))) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("x", x).put("z", z), "the destination is outside the world",
				"give a destination inside the world");
		}
		if (distance < 2) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("distance", distance), "the destination is right here",
				"give a destination at least 2 blocks away");
		}
		if (distance > MAX_ROAD_DISTANCE) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("distance", distance).put("max", MAX_ROAD_DISTANCE),
				"the destination is " + distance + " blocks away; one road is at most " + MAX_ROAD_DISTANCE,
				"make the road in parts: aim at a point on the way at most " + MAX_ROAD_DISTANCE + " blocks away, then call again from there");
		}
		return null;
	}

	private static ToolDef digTunnelTool(ToolHost a) {
		return ToolDef.task("dig_tunnel", "Dig a stepped 1x3 downward staircase (stairs_down), 1x3 upward staircase (stairs_up), or 1x2 flat "
				+ "tunnel (flat) step by step. Checks ahead for lava, water, drops, protected blocks and optional stop_on ores before "
				+ "swinging, places torches every torch_every steps (torch_every=0 is limited to 12 steps), and reports all ores exposed along the tunnel. "
				+ "For a walkable road that connects two places, use make_path instead.",
			Hints.DESTRUCTIVE, Schema.object()
				.enumString("mode", "stairs_down (descend 1x3), stairs_up (ascend 1x3), or flat (level 1x2)", true, "stairs_down", "stairs_up", "flat")
				.enumString("direction", null, true, "north", "south", "east", "west")
				.integer("length", "Max steps (1-64; max 12 when torch_every=0)", false).range(1, TunnelPlanner.MAX_LENGTH).def(TunnelPlanner.DEFAULT_LENGTH)
				.integer("target_y", "Stop at this y (stairs_down or stairs_up only)", false).range(-64, 320)
				.integer("torch_every", "Auto-place torch every N steps in darkness (0=unlit, max 12 steps)", false).range(0, TunnelPlanner.MAX_TORCH_EVERY).def(TunnelPlanner.DEFAULT_TORCH_EVERY)
				.string("stop_on", "Comma-separated ore ids/groups to stop before breaking (e.g. diamond_ore, any_ore)", false)
				.string("tool_match", "Optional tool filter for digging the tunnel", false),
			args -> {
				Args g = new Args(args);
				TunnelPlanner.Mode mode = TunnelPlanner.Mode.parse(g.str("mode"));
				TunnelPlanner.Dir dir = TunnelPlanner.Dir.parse(g.str("direction"));
				if (mode == null) throw new Args.BadArgument("mode must be stairs_down, stairs_up or flat");
				if (dir == null) throw new Args.BadArgument("direction must be north, south, east or west");
				int length = g.integer("length", TunnelPlanner.DEFAULT_LENGTH, 1, TunnelPlanner.MAX_LENGTH);
				Integer targetY = g.has("target_y") ? g.integer("target_y", 0, -64, 320) : null;
				int torchEvery = g.integer("torch_every", TunnelPlanner.DEFAULT_TORCH_EVERY, 0, TunnelPlanner.MAX_TORCH_EVERY);
				Set<Block> stopOn = new java.util.LinkedHashSet<>();
				if (g.has("stop_on")) {
					for (String type : parseTypeList(g.str("stop_on"), "stop_on")) stopOn.addAll(parseBlockGroup(type));
				}
				ItemMatcher toolMatcher = parseNamedMatch(g, "tool_match");
				boolean replace = g.bool("replace", false);
				return act(a, mc -> digTunnel(a, mc, mode, dir, length, targetY, torchEvery, stopOn, toolMatcher, replace));
			});
	}

	private static ToolDef craftTool(ToolHost a) {
		return ToolDef.task("craft", "Craft items. Prefers a reachable or owned crafting table; can place one nearby from inventory "
				+ "materials. Missing materials are reported up front; it never gathers.",
			Hints.ACTION, Schema.object().string("item", null, true).integer("count", null, false).range(1, 64 * 9).def(1),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				int count = g.integer("count", 1, 1, 64 * 9);
				return act(a, mc -> {
					String id = BuiltInRegistries.ITEM.getKey(item).toString();
					BlockPos table = CraftTask.findTable(a.kit, mc);
					Map<String, Integer> inv = new HashMap<>();
					Inv.summaryWithOffhand(mc.player).forEach((k, v) -> inv.put("minecraft:" + k, v));
					if (a.recipes.craftingRecipesFor(id).isEmpty()) {
						return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)), "no crafting recipe",
							"smelt it, or get it another way");
					}
					Recipes.Plan plan = a.recipes.planCraft(id, count, inv, table != null);
					if (!plan.ok()) {
						Map<String, Integer> miss = new LinkedHashMap<>();
						plan.missing().forEach((k, v) -> miss.put(k.replace("minecraft:", ""), v));
						return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("item", Inv.id(item)).put("missing", Kv.counts(miss)),
							"not enough materials");
					}
					Set<String> pullOffhandKeep = null;
					if (!mc.player.getOffhandItem().isEmpty()) {
						// 材料在副手：先做純檢查，通過 BUSY 後再於 CraftTask.start 換回主背包(工作台畫面沒有副手格)
						Map<String, Integer> mainOnly = new HashMap<>();
						Inv.summary(mc.player).forEach((k, v) -> mainOnly.put("minecraft:" + k, v));
						if (!a.recipes.planCraft(id, count, mainOnly, table != null).ok()) {
							Set<String> keep = new java.util.HashSet<>();
							for (var st : plan.steps()) keep.addAll(st.consumes().keySet());
							if (plan.needsTable() && table == null) keep.add("minecraft:crafting_table");
							if (Inv.findOffhandPullSlot(mc.player, s -> keep.contains(BuiltInRegistries.ITEM.getKey(s.getItem()).toString())) < 0) {
								return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("item", Inv.id(item)),
									"a needed material is in the offhand and the main inventory is full", "drop or store one item, then craft again");
							}
							pullOffhandKeep = keep;
						}
					}
					Kv pre = !plan.needsTable() ? Kv.of().put("uses", "inventory_grid")
						: table != null ? Kv.of().put("uses", "table").put("table", Fmt.pos(table)).put("owner", a.kit.guard.ownerLabel(table, mc.level.getBlockState(table)))
						: Kv.of().put("uses", "new_table");
					return a.tasks.start(new CraftTask(a.kit, plan, id, count, table, pullOffhandKeep), g.bool("replace", false), pre.toString());
				});
			});
	}

	private static ToolDef smeltTool(ToolHost a) {
		return ToolDef.task("smelt", "Load input and fuel into furnaces, blast_furnaces or smokers within 32 blocks (fast ones first; "
				+ "large counts split over up to 8 idle furnaces, or places one from inventory) and finish without waiting; reports "
				+ "ready_in. Others' furnaces are used only when empty and unlit. action=list shows your loaded furnaces, "
				+ "action=take walks back and collects output and XP; give x,y,z to inspect or collect one furnace.",
			Hints.ACTION, Schema.object()
				.enumString("action", "smelt (default), list (loaded furnaces, or one at x,y,z), or take (collect output)", false,
					"smelt", "list", "take").def("smelt")
				.string("item", "Input (e.g. raw_iron) or wanted output (e.g. iron_ingot); required for smelt", false)
				.integer("count", "Required for smelt", false).range(1, SMELT_MAX_COUNT)
				.string("fuel", "Omit to pick automatically", false)
				.integer("x", "Furnace x (list/take one furnace)", false)
				.integer("y", "Furnace y", false)
				.integer("z", "Furnace z", false),
			args -> {
				Args g = new Args(args);
				String action = g.str("action", "smelt");
				boolean replace = g.bool("replace", false);
				if (action.equals("list") || action.equals("take")) {
					SmeltTask.Mode mode = action.equals("list") ? SmeltTask.Mode.LIST : SmeltTask.Mode.TAKE;
					if (!g.has("x") && !g.has("y") && !g.has("z")) {
						return act(a, mc -> mode == SmeltTask.Mode.LIST ? smeltBatchList(a, mc) : smeltTakeAll(a, mc, replace));
					}
					if (!g.has("x") || !g.has("y") || !g.has("z")) {
						throw new Args.BadArgument("action=" + action + " needs all of x, y and z, or none");
					}
					BlockPos target = pos(g, "");
					return act(a, mc -> smeltInspectOrTake(a, mc, mode, target, replace));
				}
				if (!action.equals("smelt")) throw new Args.BadArgument("action must be smelt, list or take");
				if (!g.has("item") || !g.has("count")) throw new Args.BadArgument("action=smelt requires item and count");
				Item item = parseItem(g.str("item"));
				int count = g.integer("count", 1, 1, SMELT_MAX_COUNT);
				Item fuelArg = g.has("fuel") ? parseItem(g.str("fuel")) : null;
				return act(a, mc -> smelt(a, mc, item, count, fuelArg, replace));
			});
	}

	private static ToolDef buildWallTool(ToolHost a) {
		return ToolDef.task("build_wall", "Build a straight wall between two points (same x or same z), height blocks up from the lower "
				+ "point. Clears blocking natural blocks and your own walking scaffold first by default (protecting artificial and others' blocks); pass clear_natural=false "
				+ "to fill empty cells only. dry_run=true previews (also while paused).",
			Hints.DESTRUCTIVE, Schema.object().string("from", "\"x,y,z\"", true).string("to", "\"x,y,z\"", true)
				.integer("height", null, true).range(1, 16).string("material", "Block item id", true)
				.bool("clear_natural", "Clear blocking natural blocks before placing (false fills empty cells only)", false).def(true)
				.bool("dry_run", null, false).def(false).integer("offset", "dry_run blocker page start", false).range(0, AreaInspection.MAX_VOLUME).def(0),
			args -> {
				Args g = new Args(args);
				var design = BuildPreflight.wall(g);
				if (g.bool("dry_run", false)) {
					int offset = g.integer("offset", 0, 0, AreaInspection.MAX_VOLUME);
					return observe(mc -> BuildPreflight.inspect(a.kit.guard, mc, design).preview("design=wall", offset));
				}
				return act(a, mc -> build(a, mc, "build_wall", "牆", design, g.bool("replace", false)));
			});
	}

	private static ToolDef buildHouseTool(ToolHost a) {
		return ToolDef.task("build_house", "Build a livable house (walls, windows, flat roof, door; keeps natural ground by default and fills only dips, pass floor to pave) fitted to the "
				+ "terrain; refuses if the ground varies more than 3. Saved as a blueprint: the id and origin are in the result, resume with "
				+ "build_blueprint. Pass id to regenerate it with changed params. Touches only natural blocks, its own blocks and your own walking scaffold. "
				+ "dry_run=true previews.",
			Hints.DESTRUCTIVE, Schema.object().string("from", "Outer wall corner \"x,y,z\"; y = interior standing level (floor sits at y-1)", false)
				.string("to", "Opposite outer wall corner \"x,y,z\"", false)
				.string("material", "Wall block id", false)
				.integer("height", "Interior height (3-8, default 4)", false).range(3, 8).def(4)
				.string("floor", "Optional floor block to pave the whole floor; omitted keeps natural ground and fills only dips with material", false)
				.string("roof", "Roof block; default material", false)
				.enumString("door_side", null, false, "north", "south", "east", "west").def("north")
				.string("door", "Wooden door id, or none for an opening; omitted: use a wooden door from inventory if any", false)
				.string("window", "e.g. glass_pane; one per wall except the door wall", false)
				.string("name", null, false)
				.string("id", "Regenerate this house; give only the params to change", false)
				.bool("dry_run", null, false).def(false).integer("offset", "dry_run blocker page start", false).range(0, AreaInspection.MAX_VOLUME).def(0),
			args -> {
				Args g = new Args(args);
				if (!g.has("id")) {
					for (String key : new String[]{"from", "to", "material"}) {
						if (!g.has(key)) throw new Args.BadArgument("a new house needs " + key + " (use id only to regenerate)");
					}
				}
				if (g.bool("dry_run", false)) {
					int offset = g.integer("offset", 0, 0, AreaInspection.MAX_VOLUME);
					return observe(mc -> Blueprints.previewHouse(a, mc, g, offset));
				}
				return act(a, mc -> Blueprints.house(a, mc, g));
			});
	}

	private static ToolDef buildBlueprintTool(ToolHost a) {
		return ToolDef.task("build_blueprint", "Save, build, show, modify or demolish multi-block blueprints. Building only touches "
				+ "natural blocks, blocks this blueprint placed and your own walking scaffold. Kept after missing materials; resume by id. For a plain "
				+ "house use build_house.",
			Hints.DESTRUCTIVE, Schema.object().enumString("action", "create: save and build. resume: continue by id. list. show: "
						+ "parts and site diff. update: parts replaces all or add_parts appends, then builds; own blocks no longer in "
						+ "the design are removed. demolish: remove own blocks matching it, then delete the record. delete: forget "
						+ "the record only.", true,
					"create", "resume", "list", "show", "update", "demolish", "delete")
				.string("id", "Blueprint id (resume, show, update, demolish, delete)", false)
				.string("name", "Name (create; update renames)", false)
				.string("origin", "Absolute origin \"x,y,z\" (create)", false)
				.objectArray("parts", "Whole design (create, update); later parts override earlier ones", false, blueprintPart(), Blueprints.MAX_PARTS)
				.objectArray("add_parts", "Parts appended to the saved design (update)", false, blueprintPart(), Blueprints.MAX_PARTS)
				.bool("dry_run", "Preview create, update or resume without changing anything", false).def(false)
				.integer("offset", "Page start for list, show, dry_run", false).range(0, AreaInspection.MAX_VOLUME).def(0),
			args -> {
				Args g = new Args(args);
				String action = g.str("action");
				if (g.bool("dry_run", false)) {
					if (!Set.of("create", "update", "resume").contains(action)) {
						throw new Args.BadArgument("dry_run works with action create, update or resume");
					}
					if (action.equals("create") && g.has("id")) throw new Args.BadArgument("create does not take id");
					if (!action.equals("create") && !g.has("id")) throw new Args.BadArgument(action + " needs id");
					int offset = g.integer("offset", 0, 0, AreaInspection.MAX_VOLUME);
					return observe(mc -> Blueprints.preview(a, mc, g, offset));
				}
				if (action.equals("list") || action.equals("show") || action.equals("delete")) return observe(mc -> Blueprints.run(a, mc, g, action));
				return act(a, mc -> Blueprints.run(a, mc, g, action));
			});
	}

	private static ToolDef tillAndPlantTool(ToolHost a) {
		return ToolDef.task("till_and_plant", "Till natural dirt or grass and plant seeds. Use ground-level y. Clears natural grass and flowers "
				+ "in the way, and digs one-block water holes where the field is out of reach of water (uses water buckets, "
				+ "refilling empty ones from nearby water). Reports cells left dry and why cells were skipped: others means the cell "
				+ "already holds someone else's crop and needs no replanting. Open water holes it could not fill are listed as "
				+ "water_hole, also when stopped early. Stops with INVALID_ARGUMENT when tilling is refused on several cells in a row "
				+ "(likely a protected area). "
				+ "Leave an empty adjacent cell over soil for melons/pumpkins to grow.",
			Hints.ACTION, area(Schema.object()).enumString("seed", null, true,
				Crops.tilledPlantItems().stream().map(Inv::id).toArray(String[]::new)),
			args -> {
				Args g = new Args(args);
				BlockPos c1 = corner(g, "from"), c2 = corner(g, "to");
				Item seed = parseItem(g.str("seed"));
				CropFacts crop = Crops.ofPlantItem(seed);
				if (crop == null || !crop.tilled()) throw new Args.BadArgument("unsupported seed: " + g.str("seed"));
				return act(a, mc -> tillAndPlant(a, mc, c1, c2, seed, g.bool("replace", false)));
			});
	}

	private static ToolDef plantTool(ToolHost a) {
		return ToolDef.task("plant", "Plant saplings, sugar cane, bamboo, nether wart, sweet berries or cactus on the ground in an area, "
				+ "one every spacing blocks from the from corner. The y range covers the ground blocks; each column uses its highest "
				+ "ground with room above. Reports why cells were skipped.",
			Hints.ACTION, area(Schema.object()).enumString("item", null, true, PlantTask.itemIds().toArray(String[]::new))
				.integer("spacing", "Step between plants or 2x2 group corners, 1 for every block; default and minimum 1, or 2 for cactus and 2x2", false)
				.range(1, PlantTask.MAX_SPACING)
				.bool("two_by_two", "Plant in 2x2 groups for giant spruce/jungle trees; dark oak and pale oak always use 2x2", false),
			args -> {
				Args g = new Args(args);
				BlockPos c1 = corner(g, "from"), c2 = corner(g, "to");
				Item item = parseItem(g.str("item"));
				CropFacts crop = Crops.ofPlantItem(item);
				if (crop == null || crop.tilled()) throw new Args.BadArgument("cannot plant " + g.str("item") + " with this tool");
				CropFacts.TwoByTwo grows = crop.twoByTwo();
				boolean group = g.bool("two_by_two", grows == CropFacts.TwoByTwo.REQUIRED);
				if (group && grows == CropFacts.TwoByTwo.NO) throw new Args.BadArgument(Inv.id(item) + " does not grow from 2x2 groups");
				if (!group && grows == CropFacts.TwoByTwo.REQUIRED) throw new Args.BadArgument(Inv.id(item) + " only grows from 2x2 groups");
				int min = crop.minSpacing(group);
				int spacing = g.integer("spacing", min, 1, PlantTask.MAX_SPACING);
				if (spacing < min) throw new Args.BadArgument("spacing must be at least " + min + " here");
				AreaInspection.Region.between(c1, c2).volume(); // 太大的區域會卡住 client thread
				return act(a, mc -> plant(a, mc, c1, c2, item, spacing, group, g.bool("replace", false)));
			});
	}

	private static ToolDef lightAreaTool(ToolHost a) {
		return ToolDef.task("light_area", "Find where monsters can spawn in a box by the vanilla light and floor rules of this dimension "
				+ "(always = dark even by day, night = only at night or in thunderstorms), then place torches or lanterns until no "
				+ "lightable spot is left; each next light covers the most dark spots. The y range covers the standing cells (one above "
				+ "the floor). Lights go only on your own or natural floors, never on someone else's build. dry_run=true only lists "
				+ "the spots and a light estimate (also while paused).",
			Hints.ACTION, area(Schema.object()).enumString("item", null, false, LightScan.itemIds().toArray(String[]::new)).def("torch")
				.bool("dry_run", null, false).def(false),
			args -> {
				Args g = new Args(args);
				var region = AreaInspection.Region.between(corner(g, "from"), corner(g, "to"));
				region.volume(); // 太大的區域會卡住 client thread
				Item item = parseItem(g.str("item", "torch"));
				if (!LightScan.LIGHTS.contains(item)) throw new Args.BadArgument("item must be one of " + String.join(", ", LightScan.itemIds()));
				if (g.bool("dry_run", false)) {
					return observe(mc -> lightScan(a, mc, region, item));
				}
				return act(a, mc -> lightArea(a, mc, region, item, g.bool("replace", false)));
			});
	}

	private static ToolDef harvestTool(ToolHost a) {
		return ToolDef.task("harvest", "Harvest ripe crops you planted: farmland crops and nether wart (replanted), fruits of your melon or "
				+ "pumpkin stems (stems kept), the growth above your sugar cane, bamboo or cactus (bottom block kept to regrow) and sweet "
				+ "berries (bush kept). Reports harvests per crop and counts of unripe plants and plants of others.",
			Hints.ACTION, area(Schema.object()).bool("replant", null, false).def(true),
			args -> {
				Args g = new Args(args);
				BlockPos c1 = corner(g, "from"), c2 = corner(g, "to");
				// 作物可能比給的高度低一格或高兩格；from/to 的 y 誰大都一樣，先擋極端整數溢位
				var box = AreaInspection.Region.between(c1, c2);
				if (box.min().getY() == Integer.MIN_VALUE || box.max().getY() > Integer.MAX_VALUE - 2) {
					throw new Args.BadArgument("y coordinate out of supported range");
				}
				var scan = new AreaInspection.Region(box.min().below(), box.max().above(2));
				scan.volume();
				return act(a, mc -> {
					var survey = HarvestTask.survey(a.kit, mc.level, scan.positions());
					Kv counts = Kv.of().putIf(survey.unripe() > 0, "unripe", survey.unripe()).putIf(survey.others() > 0, "others", survey.others());
					if (survey.targets().isEmpty()) {
						return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("from", Fmt.pos(c1)).put("to", Fmt.pos(c2)).add(counts),
							"no ripe crops you planted in this area", "wait for crops to grow, or check the area with inspect_area");
					}
					var fences = HarvestTask.fences(mc.level, survey.targets(), mc.player.blockPosition());
					return a.tasks.start(new HarvestTask(a.kit, mc.level, survey.targets(), g.bool("replant", true), fences), g.bool("replace", false),
						Kv.of().put("ripe", survey.targets().size()).put("crops", Kv.counts(survey.crops())).add(counts).add(fences.report()).toString());
				});
			});
	}

	private static ToolDef sleepTool(ToolHost a) {
		return ToolDef.task("sleep", "Walk to a bed and sleep; night or thunderstorm only. Omit x,y,z to use the nearest free bed within "
				+ "32 blocks (anyone's).",
			Hints.ACTION, Schema.object().integer("x", null, false).integer("y", null, false).integer("z", null, false),
			args -> {
				Args g = new Args(args);
				BlockPos chosen = g.has("x") ? pos(g, "") : null;
				return act(a, mc -> sleep(a, mc, chosen, g.bool("replace", false)));
			});
	}

	private static Schema blueprintPart() {
		return Schema.object().string("from", "Relative \"x,y,z\"", true)
			.string("to", "Relative opposite corner, inclusive; omit for one block", false)
			.string("block", "Block with optional state, e.g. oak_stairs[facing=north]; air = keep empty", true);
	}

	private static ToolResult sleep(ToolHost a, Minecraft mc, BlockPos chosen, boolean replace) {
		BlockPos bed;
		if (chosen != null) {
			BlockState st = mc.level.getBlockState(chosen);
			Kv at = Kv.of().put("pos", Fmt.pos(chosen));
			if (!st.is(BlockTags.BEDS)) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(st)), "not a bed");
			if (Math.sqrt(chosen.distSqr(mc.player.blockPosition())) > 32) {
				return ToolResult.error(ErrorCode.PATH_BLOCKED, at, "bed is more than 32 blocks away", "goto closer first");
			}
			if (!Observation.bedUsable(mc.level, chosen, st)) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "this bed cannot be used safely here");
			}
			if (st.getValue(BedBlock.OCCUPIED)) return ToolResult.error(ErrorCode.NO_STATION, at, "bed is occupied", "pick another bed");
			bed = chosen;
		} else {
			List<BlockPos> beds = BlockScan.scan(mc, blocksInTag(BlockTags.BEDS), 32, 16, null);
			if (beds.isEmpty() && !Observation.bedUsable(mc.level.environmentAttributes().getValue(
				EnvironmentAttributes.BED_RULE, mc.player.blockPosition()))) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, "beds cannot be used safely in this dimension");
			}
			if (beds.isEmpty()) return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32), "no bed nearby", "craft a bed (3 wool + 3 planks)");
			bed = beds.stream().filter(b -> {
				BlockState state = mc.level.getBlockState(b);
				return Observation.bedUsable(mc.level, b, state) && !state.getValue(BedBlock.OCCUPIED);
			}).findFirst().orElse(null);
			if (bed == null) return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32), "no safe, unoccupied bed nearby");
		}
		BlockState bedState = mc.level.getBlockState(bed);
		var bedRule = Observation.bedRule(mc.level, bed, bedState);
		if (!bedRule.canSleep(mc.level)) {
			if (!mc.level.dimension().equals(Level.OVERWORLD)) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, "this bed's rules do not allow sleep right now");
			}
			String sleepIn = blockagent.core.DayClock.sleepCountdown(mc.level.getOverworldClockTime());
			Kv data = Kv.of().raw(Observation.timeOfDay(mc));
			if (sleepIn != null) data.raw(sleepIn);
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, data,
				"can only sleep at night or in a thunderstorm", "do something else, or wait_events until can_sleep");
		}
		return a.tasks.start(new StationTask(a.kit, StationTask.Mode.SLEEP, bed, List.of(), null), replace,
			Kv.of().put("bed", Fmt.pos(bed)).put("owner", a.kit.guard.ownerLabel(bed, bedState)).toString());
	}

	private static ToolResult smeltInspectOrTake(ToolHost a, Minecraft mc, SmeltTask.Mode mode, BlockPos pos, boolean replace) {
		if (!AreaInspection.validTarget(mc.level, pos)) return invalidBlockTarget(pos);
		BlockState st = mc.level.getBlockState(pos);
		if (Stations.furnaceKind(st) == null) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(pos)).put("block", RuleGuard.shortId(st)),
				"not a furnace, blast_furnace or smoker", "find_blocks type=furnaces");
		}
		return a.tasks.start(new SmeltTask(a.kit, mode, List.of(pos), false), replace,
			Kv.of().put("furnace", Fmt.pos(pos)).put("furnace_type", RuleGuard.shortId(st)).toString());
	}

	/** {@code smelt(action=list)} 不帶座標：直接回報登記的批次與預估時間，不走路也不開爐。 */
	private static ToolResult smeltBatchList(ToolHost a, Minecraft mc) {
		String dim = RuleGuard.dim(mc.level);
		long now = mc.level.getGameTime();
		List<String> lines = new ArrayList<>();
		for (var b : a.kit.carry.smelting.in(dim)) {
			BlockPos p = BlockPos.of(b.pos());
			if (mc.level.isLoaded(p) && Stations.furnaceKind(mc.level.getBlockState(p)) == null) {
				a.kit.carry.smelting.remove(dim, b.pos()); // 爐子已經不在了
				continue;
			}
			lines.add(SmeltTask.batchText(b, now));
		}
		Kv kv = Kv.of("OK").put("furnaces", lines.size());
		if (!lines.isEmpty()) kv.quoted("batches", String.join("; ", lines)).put("note", "estimate; furnaces only cook while loaded");
		int elsewhere = a.kit.carry.smelting.countOutside(dim);
		if (elsewhere > 0) kv.put("other_dims", elsewhere);
		if (lines.isEmpty()) kv.put("hint", "pass x,y,z to inspect a furnace, or find_blocks type=furnaces");
		return ToolResult.ok(kv);
	}

	/** {@code smelt(action=take)} 不帶座標：依近到遠走訪這個維度登記的批次熔爐收產物。 */
	private static ToolResult smeltTakeAll(ToolHost a, Minecraft mc, boolean replace) {
		String dim = RuleGuard.dim(mc.level);
		BlockPos me = mc.player.blockPosition();
		List<BlockPos> targets = new ArrayList<>();
		for (var b : a.kit.carry.smelting.in(dim)) targets.add(BlockPos.of(b.pos()));
		if (targets.isEmpty()) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("other_dims", a.kit.carry.smelting.countOutside(dim)),
				"no loaded furnaces recorded in this dimension", "pass x,y,z of a furnace, or find_blocks type=furnaces");
		}
		targets.sort(java.util.Comparator.comparingDouble(p -> p.distSqr(me)));
		return a.tasks.start(new SmeltTask(a.kit, SmeltTask.Mode.TAKE, targets, true), replace,
			Kv.of().put("furnaces", targets.size()).put("first", Fmt.pos(targets.getFirst())).toString());
	}

	static ToolResult smelt(ToolHost a, Minecraft mc, Item item, int count, Item fuelArg, boolean replace) {
		String id = BuiltInRegistries.ITEM.getKey(item).toString();
		Recipes.Recipe r = a.recipes.cookingFor(id);
		Item input = item;
		if (r == null) {
			// 給的是產物：找背包(含副手)裡有的原料，優先選數量夠的，都不夠就選最多的
			int best = 0;
			for (Recipes.Recipe cand : a.recipes.cookingRecipesFor(id)) {
				for (String opt : cand.grid().getFirst().options()) {
					Item in = parseItem(opt);
					int have = Inv.countWithOffhand(mc.player, in);
					if (have > best && (best < count || r == null)) {
						r = cand;
						input = in;
						best = have;
					}
				}
			}
			if (r == null) {
				Kv what = Kv.of().put("item", Inv.id(item));
				if (a.recipes.cookingRecipesFor(id).isEmpty()) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, what, "cannot be smelted");
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, what, "no input in inventory that smelts into it");
			}
		}
		Item result = parseItem(r.result());
		int haveInput = Inv.countWithOffhand(mc.player, input);
		if (haveInput < count) return missingItem(input, haveInput, count);
		Item fuel = fuelArg;
		if (fuel != null && !fuel.getDefaultInstance().has(DataComponents.COOKING_FUEL)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("fuel", Inv.id(fuel)), "not a furnace fuel",
				"omit fuel to pick one automatically, or use coal, charcoal, logs or planks");
		}
		if (fuel == null) {
			int best = 0;
			for (int i = 0; i < Inv.MAIN_SIZE + 1; i++) {
				ItemStack s = i < Inv.MAIN_SIZE ? mc.player.getInventory().getItem(i) : mc.player.getOffhandItem();
				if (s.isEmpty() || !s.has(DataComponents.COOKING_FUEL) || s.getItem() == input) continue;
				int burn = Recipes.burnTicks(BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), true) * Inv.countWithOffhand(mc.player, s.getItem());
				if (burn > best) {
					best = burn;
					fuel = s.getItem();
				}
			}
			// 沒有其他燃料時，若原料本身可燃且扣掉要燒的數量後仍有餘量(例如只帶原木燒木炭)，允許用剩餘原料當燃料
			if (fuel == null && input.getDefaultInstance().has(DataComponents.COOKING_FUEL)) {
				int fallbackNeed = SmeltTask.fuelNeeded(input, count);
				if (WorkstationPolicy.canUseInputAsFallbackFuel(true, haveInput, count, fallbackNeed)) {
					fuel = input;
				}
			}
			if (fuel == null) return ToolResult.error(ErrorCode.MISSING_MATERIALS, "no fuel in inventory", "get coal, charcoal, logs or planks");
		}
		int need = SmeltTask.fuelNeeded(fuel, count);
		int haveFuel = Inv.countWithOffhand(mc.player, fuel) - (fuel == input ? count : 0);
		if (haveFuel < need) return missingItem(fuel, haveFuel, need);
		String inputId = BuiltInRegistries.ITEM.getKey(input).toString();
		List<Recipes.FurnaceKind> supported = a.recipes.supportedFurnaces(inputId);
		List<BlockPos> furnaces = SmeltTask.findFurnaces(a.kit, mc, supported);
		BlockPos furnace = furnaces.isEmpty() ? null : furnaces.getFirst();
		boolean canPlaceFurnace = supported.contains(Recipes.FurnaceKind.FURNACE) && Inv.countWithOffhand(mc.player, Items.FURNACE) > 0;
		if (furnace == null && !canPlaceFurnace) {
			return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", SmeltTask.SEARCH_RADIUS),
				"no idle furnace nearby or in inventory", "craft furnace (8 cobblestone), or smelt action=take to free your furnaces");
		}
		Set<Item> pullOffhandKeep = null;
		if (!mc.player.getOffhandItem().isEmpty()) {
			int mainInput = Inv.count(mc.player, input);
			int mainFuel = Inv.count(mc.player, fuel) - (fuel == input ? count : 0);
			boolean needOffFurnace = furnace == null && Inv.count(mc.player, Items.FURNACE) == 0;
			if (mainInput < count || mainFuel < need || needOffFurnace) {
				Set<Item> keep = new java.util.HashSet<>();
				keep.add(input);
				keep.add(fuel);
				if (furnace == null) keep.add(Items.FURNACE);
				if (Inv.findOffhandPullSlot(mc.player, s -> keep.contains(s.getItem())) < 0) {
					return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
						"a needed item is in the offhand and the main inventory is full", "drop or store one item, then smelt again");
				}
				pullOffhandKeep = keep;
			}
		}
		Kv pre = Kv.of().put("input", Inv.id(input) + ":" + count).put("fuel", Inv.id(fuel) + ":" + need)
			.put("furnace", furnace == null ? "from_inventory" : Fmt.pos(furnace));
		if (furnace != null) pre.put("furnace_type", RuleGuard.shortId(mc.level.getBlockState(furnace))).put("candidates", furnaces.size());
		return a.tasks.start(new SmeltTask(a.kit, input, result, count, fuel, furnaces, supported, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult clearArea(ToolHost a, Minecraft mc, AreaInspection.Region region, Set<Block> blocks, boolean replace) {
		var candidates = new LinkedHashMap<BlockPos, Block>();
		int protectedCount = 0;
		int unloaded = 0;
		for (BlockPos pos : region.positions()) {
			if (!AreaInspection.validTarget(mc.level, pos)) {
				unloaded++;
				continue;
			}
			BlockState state = mc.level.getBlockState(pos);
			if (state.isAir() || !blocks.contains(state.getBlock())) continue;
			if (a.kit.guard.clearableNatural(mc.level, pos, state)) candidates.put(pos.immutable(), state.getBlock());
			else protectedCount++;
		}
		Kv skipped = Kv.of().putIf(protectedCount > 0, "protected", protectedCount).putIf(unloaded > 0, "unloaded", unloaded);
		if (candidates.isEmpty()) {
			return ToolResult.ok(Kv.of("OK done").put("task", "clear_area").put("targets", 0).add(skipped)
				.put("note", "no matching natural blocks"));
		}
		String summary = Kv.of().put("targets", candidates.size()).add(skipped).toString();
		// 創造模式挖掉本來就不會掉落，有指令權限時直接用 /fill 換成空氣(只換開工時看到的原狀態)
		if (FillCommands.available(mc)) {
			Map<BlockPos, BlockState> previous = new java.util.LinkedHashMap<>();
			for (BlockPos pos : candidates.keySet()) {
				BlockState state = mc.level.getBlockState(pos);
				if (state.hasBlockEntity()) {
					previous = null;
					break;
				}
				previous.put(pos, state);
			}
			if (previous != null) {
				Map<BlockPos, BuildTarget> air = new java.util.LinkedHashMap<>();
				for (BlockPos pos : previous.keySet()) air.put(pos, BuildPreflight.AIR);
				return a.tasks.start(new CommandBuildTask(a.kit, mc.level, "clear_area", "天然方塊", air, previous, false, Map.of())
					.clearing().onComplete("cleared", null), replace, summary);
			}
		}
		return a.tasks.start(new ClearAreaTask(a.kit, mc.level, candidates, protectedCount), replace, summary);
	}

	private static ToolResult build(ToolHost a, Minecraft mc, String name, String what, BuildPreflight.Design design, boolean replace) {
		var check = BuildPreflight.inspect(a.kit.guard, mc, design);
		int count = check.targets().size();
		Kv summary = Kv.of().put("fill", count).putIf(check.existing() > 0, "existing", check.existing())
			.putIf(!check.digs().isEmpty(), "dig", check.digs().size());
		if (!check.plants().isEmpty()) {
			var names = check.plants().stream().map(check.previous()::get).map(RuleGuard::shortId).distinct().toList();
			summary.put("clear_plants", check.plants().size()).put("plants", String.join(",", names));
		}
		String skipped = check.skipped(5);
		if (!check.missing().isEmpty()) {
			int missing = check.missing().get(design.material());
			// 創造非指令模式只需要 1 個材料，不能用 fill - missing 反推持有量
			int have = Inv.count(mc.player, design.material());
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("missing", Inv.id(design.material()) + ":" + missing)
				.put("fill", count).put("have", have).raw(skipped), "not enough materials");
		}
		if (count == 0) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().raw(skipped),
				skipped.isEmpty() ? "nothing to fill (already built)" : "no cell can be filled");
		}
		Block block = ((BlockItem) design.material()).getBlock();
		if (check.commands()) {
			return a.tasks.start(new CommandBuildTask(a.kit, mc.level, name, what, block, check.previous()), replace, summary.raw(skipped).toString());
		}
		String scaffolds = Creative.scaffoldPlan(mc, Nav.SCAFFOLD_ITEMS);
		ToolResult started = a.tasks.start(new BuildTask(a.kit, name, what, design.bounds().min(), design.bounds().max(),
			check.targets().keySet(), block, check.clearing(), design.reserved()), replace,
			summary.raw(skipped).raw(scaffolds).toString());
		if (started.isOk()) check.keepScaffold(a.kit.tracker);
		return started;
	}

	/** till_and_plant：整地檢查、灌溉規劃與種子數量；缺水的格數與原因、要清的植物一併回報。 */
	static ToolResult tillAndPlant(ToolHost a, Minecraft mc, BlockPos c1, BlockPos c2, Item seed, boolean replace) {
		if (Inv.find(mc.player, s -> s.is(ItemTags.HOES)) < 0) {
			return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("need", "hoe"), "no hoe in inventory", "craft wooden_hoe or better");
		}
		int y = Math.min(c1.getY(), c2.getY());
		AreaInspection.Region.between(c1.atY(y), c2.atY(y)).volume(); // 太大的區域會卡住 client thread
		var survey = FarmTask.survey(a.kit, mc.level, c1, c2);
		Kv reasons = Kv.of();
		blockagent.core.world.PlantLayout.reasons(survey.skipped()).forEach(reasons::put);
		if (survey.cells().isEmpty()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("y", y).add(reasons),
				"no tillable dirt or grass at this y", "set y to the ground level");
		}
		var water = FarmTask.irrigation(a.kit, mc, survey);
		int plant = survey.cells().size() - water.water().size();
		int seeds = Inv.count(mc.player, seed);
		if (seeds < plant) return missingItem(seed, seeds, plant);
		Kv pre = Kv.of().put("plant", plant);
		if (!survey.clear().isEmpty()) {
			var names = survey.clear().stream().map(p -> RuleGuard.shortId(mc.level.getBlockState(p))).distinct().toList();
			pre.put("clear", survey.clear().size()).put("plants", String.join(",", names));
		}
		pre.putIf(!water.water().isEmpty(), "water", water.water().size())
			.put("refill_from", water.refill() == null ? null : Fmt.pos(water.refill()))
			.putIf(water.dry() > 0, "dry", water.dry()).put("dry_why", water.dryWhy())
			.putIf(!survey.skipped().isEmpty(), "skipped", survey.skipped().size()).add(reasons);
		var fences = FarmTask.fences(mc.level, survey, mc.player.blockPosition());
		return a.tasks.start(new FarmTask(a.kit, mc.level, survey, water, seed, fences), replace, pre.add(fences.report()).toString());
	}

	/** plant：先排好要種的格子並回報略過原因；身上不夠就先種前面幾株(2x2 整組計)。 */
	static ToolResult plant(ToolHost a, Minecraft mc, BlockPos c1, BlockPos c2, Item item, int spacing, boolean group, boolean replace) {
		var survey = PlantTask.survey(a.kit, mc.level, item, c1, c2, spacing, group);
		Kv reasons = Kv.of();
		blockagent.core.world.PlantLayout.reasons(survey.skipped()).forEach(reasons::put);
		if (survey.groups().isEmpty()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)).add(reasons),
				"no cell in this area can take " + Inv.id(item), "set the y range to the ground level, or pick another area");
		}
		int have = Inv.count(mc.player, item), needed = 0;
		List<BlockPos> cells = new java.util.ArrayList<>();
		for (var row : survey.groups()) {
			needed += row.size();
			if (needed > have) break;
			for (var c : row) cells.add(new BlockPos(c.x(), c.y(), c.z()));
		}
		if (cells.isEmpty()) return missingItem(item, have, survey.groups().getFirst().size());
		int shortage = survey.groups().stream().mapToInt(List::size).sum() - cells.size();
		Kv pre = Kv.of().put("plant", cells.size()).putIf(shortage > 0, "short", shortage)
			.putIf(!survey.skipped().isEmpty(), "skipped", survey.skipped().size()).add(reasons);
		return a.tasks.start(new PlantTask(a.kit, mc.level, item, cells), replace, pre.toString());
	}

	private static ToolResult lightScan(ToolHost a, Minecraft mc, AreaInspection.Region region, Item item) {
		var scan = LightScan.scan(a.kit.guard, mc.level, region.min(), region.max(), LightScan.block(item));
		BlockPos from = mc.player.blockPosition();
		return ToolResult.ok(Kv.of().put("from", Fmt.pos(region.min())).put("to", Fmt.pos(region.max()))
			.put("dim", mc.level.dimension().identifier().getPath())
			.add(LightScan.summary(mc.level, scan, from, item, LightScan.estimate(scan, from, item))));
	}

	static ToolResult lightArea(ToolHost a, Minecraft mc, AreaInspection.Region region, Item item, boolean replace) {
		var scan = LightScan.scan(a.kit.guard, mc.level, region.min(), region.max(), LightScan.block(item));
		BlockPos from = mc.player.blockPosition();
		int estimate = LightScan.estimate(scan, from, item);
		Kv summary = LightScan.summary(mc.level, scan, from, item, estimate);
		if (scan.spots().isEmpty()) return ToolResult.ok(summary);
		if (scan.lightable().isEmpty()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, summary, "no dark spot here can take a light",
				"the dark spots are on someone else's build or occupied; light your own spots with place_block, or tell the owner");
		}
		if (Inv.countWithOffhand(mc.player, s -> s.is(item)) == 0) return missingItem(item, 0, 1);
		return a.tasks.start(new LightAreaTask(a.kit, mc.level, region.min(), region.max(), item, estimate), replace, summary.toString());
	}


	private static ToolResult digTunnel(ToolHost a, Minecraft mc, TunnelPlanner.Mode mode, TunnelPlanner.Dir dir,
										int length, Integer targetY, int torchEvery, Set<Block> stopOn,
										ItemMatcher toolMatcher, boolean replace) {
		int startY = TunnelPlanner.standY(mc.player.getY());
		String err = TunnelPlanner.validate(mode, length, targetY, startY, torchEvery);
		if (err != null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT,
				Kv.of().put("mode", mode.wireName()).put("length", length).put("torch_every", torchEvery),
				err, torchEvery == 0 ? "pass length<=12 or bring torches with torch_every=8" : null);
		}
		int steps = TunnelPlanner.targetSteps(mode, length, targetY, startY);
		if (steps <= 0) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("y", startY), "nothing to dig");
		}
		boolean creative = Creative.isCreative(mc);
		int torchEstimate = TunnelPlanner.darkTorchEstimate(steps, torchEvery);
		int torches = Inv.countWithOffhand(mc.player, Torches.TORCH);
		if (!creative) {
			if (torchEvery > 0 && torches == 0) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("missing", "torch:1").put("torch_est_dark", torchEstimate),
					"no torches in inventory",
					"craft torches (coal or charcoal from smelting logs), or pass torch_every=0 for a short tunnel (max 12)");
			}
			if (Inv.freeSlots(mc.player) == 0) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0), "inventory is full",
					"store items with deposit (sorts them into your chests), or drop junk");
			}
			BlockState stone = Blocks.STONE.defaultBlockState();
			if (!toolMatcher.isAny()) {
				if (Inv.findBestMiningTool(mc.player, stone, toolMatcher, true) < 0) {
					return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("tool_match", toolMatcher.raw()),
						"no suitable tool matching " + toolMatcher.raw() + " in inventory",
						"craft or equip a matching pickaxe, or omit tool_match");
				}
			} else if (Inv.findBestMiningTool(mc.player, stone, ItemMatcher.ANY, true) < 0) {
				return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("need", "wooden_pickaxe+"),
					"no pickaxe in inventory", "craft a pickaxe first");
			}
		}
		Kv pre = Kv.of()
			.put("mode", mode.wireName())
			.put("direction", dir.name().toLowerCase(java.util.Locale.ROOT))
			.put("steps", steps)
			.put("torch_every", torchEvery)
			.put("torch_est_dark", torchEstimate)
			.putIf(!creative && torchEvery > 0, "torch_have", torches);
		return a.tasks.start(new DigTunnelTask(a.kit, mode, dir, steps, torchEvery, stopOn, toolMatcher), replace, pre.toString());
	}
}
