package blockagent.game.tools;


import blockagent.game.scan.AreaInspection;
import blockagent.game.scan.BlockScan;
import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import blockagent.core.items.ItemMatcher;
import blockagent.core.items.Recipes;
import blockagent.core.items.WorkstationPolicy;
import blockagent.game.tasks.station.AnvilTask;
import blockagent.game.tasks.station.DepositTask;
import blockagent.game.tasks.station.EnchantTask;
import blockagent.game.tasks.station.BrewTask;
import blockagent.game.tasks.station.GrindstoneTask;
import blockagent.game.tasks.station.SmithingTask;
import blockagent.game.tasks.station.StonecutTask;
import blockagent.game.tasks.StationTask;
import blockagent.mcp.Args;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry.Hints;
import blockagent.core.result.ToolResult;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static blockagent.game.tools.Tools.*;

/** 箱子、批次存放與功能性工作站(附魔台、鐵砧、砂輪、鍛造台、切石機、釀造台)工具。 */
final class StationTools {
	private StationTools() {
	}

	static List<ToolDef> defs(ToolHost a) {
		return List.of(
			chestTool(a),
			depositTool(a),
			enchantTool(a),
			anvilTool(a),
			grindstoneTool(a),
			smithingTool(a),
			stonecutTool(a),
			brewTool(a));
	}

	private static ToolDef chestTool(ToolHost a) {
		return ToolDef.task("chest", "Walk to a chest, barrel, shulker box or ender chest and list its contents, put items in (incl. "
				+ "offhand), or take items out. items keys accept item_id or item_id[filter] (e.g. potion[fire_resistance]). "
				+ "Anyone's chests and naturally generated ones are allowed. The result lists the contents. "
				+ "To unload a full inventory into several chests at once, use deposit.",
			Hints.ACTION, xyz(Schema.object().enumString("action", null, true, "list", "put", "take"))
				.itemCounts("items", "{item_id or item_id[filter]: count}; required for put and take", false),
			args -> {
				Args g = new Args(args);
				String action = g.str("action");
				BlockPos p = pos(g, "");
				StationTask.Mode mode = switch (action) {
					case "list" -> StationTask.Mode.CHEST_LIST;
					case "put" -> StationTask.Mode.CHEST_PUT;
					case "take" -> StationTask.Mode.CHEST_TAKE;
					default -> throw new Args.BadArgument("action must be list, put or take");
				};
				Map<String, Integer> rawItems = mode == StationTask.Mode.CHEST_LIST ? Map.of() : g.itemCounts("items");
				List<StationTask.ChestEntry> entries = new ArrayList<>();
				for (var en : rawItems.entrySet()) {
					ItemMatcher.Spec spec;
					try {
						spec = ItemMatcher.parseSpec(en.getKey());
					} catch (IllegalArgumentException e) {
						throw new Args.BadArgument(e.getMessage());
					}
					entries.add(new StationTask.ChestEntry(en.getKey(), parseItem(spec.itemId()), spec.matcher(), en.getValue()));
				}
				return act(a, mc -> {
					java.util.function.Predicate<ItemStack> pullOffhandKeep = null;
					if (mode == StationTask.Mode.CHEST_PUT) {
						boolean needsOffhand = false;
						for (StationTask.ChestEntry e : entries) {
							int have = Inv.countWithOffhand(mc.player, e.item(), e.matcher());
							if (have < e.count()) return missingItem(e.item(), have, e.count(), e.matcher());
							if (Inv.count(mc.player, e.item(), e.matcher()) < e.count()) needsOffhand = true;
						}
						if (needsOffhand) {
							java.util.function.Predicate<ItemStack> keep = s -> entries.stream().anyMatch(e -> Inv.matches(s, e.item(), e.matcher()));
							if (Inv.findOffhandPullSlot(mc.player, keep) < 0) {
								return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
									"a needed item is in the offhand and the main inventory is full", "drop or store one item, then chest again");
							}
							pullOffhandKeep = keep;
						}
					}
					BlockState st = mc.level.getBlockState(p);
					if (!Stations.storage(st)) {
						return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(p)).put("block", RuleGuard.shortId(st)),
							"not a chest", "find_blocks type=chest,barrel");
					}
					return a.tasks.start(new StationTask(a.kit, mode, p, entries, pullOffhandKeep), g.bool("replace", false), null);
				});
			});
	}

	private static ToolDef depositTool(ToolHost a) {
		return ToolDef.task("deposit", "Store the main inventory into nearby chests and barrels in one go: each item goes to a chest that "
				+ "already holds it, else one holding the same kind (minerals, stone/dirt, wood, crops, mob drops), else the chest with "
				+ "the most free slots. Carry items stay: tools, weapons and arrows, armor, shield, food (not rotten_flesh/spider_eye), "
				+ "torches, buckets, beds, potions, totems, ender pearls, compass/map. Only your own chests unless others=true; never "
				+ "takes items out, never touches offhand or worn armor. The result lists what went into each chest and what was left.",
			Hints.ACTION, Schema.object()
				.integer("radius", "Search radius for chests", false).range(DepositTask.MIN_RADIUS, DepositTask.MAX_RADIUS)
				.def(DepositTask.DEFAULT_RADIUS)
				.itemCounts("keep", "Also keep up to this many: {item_id or item_id[filter]: count}, e.g. {cobblestone:64}", false)
				.string("store", "Comma-separated item_id or item_id[filter] to store even if they are carry items, "
					+ "e.g. stone_pickaxe,golden_sword,potion[night_vision]", false)
				.bool("others", "Also use chests you did not place (anyone's chests are allowed)", false).def(false),
			args -> {
				Args g = new Args(args);
				int radius = g.integer("radius", DepositTask.DEFAULT_RADIUS, DepositTask.MIN_RADIUS, DepositTask.MAX_RADIUS);
				boolean others = g.bool("others", false);
				List<DepositTask.Keep> keeps = new ArrayList<>();
				if (g.has("keep")) {
					for (var en : g.itemCounts("keep").entrySet()) {
						ItemMatcher.Spec spec = parseSpec(en.getKey());
						keeps.add(new DepositTask.Keep(parseItem(spec.itemId()), spec.matcher(), en.getValue()));
					}
				}
				List<DepositTask.Force> forces = new ArrayList<>();
				if (g.has("store")) {
					for (String raw : splitSpecs(g.str("store"))) {
						ItemMatcher.Spec spec = parseSpec(raw);
						forces.add(new DepositTask.Force(parseItem(spec.itemId()), spec.matcher()));
					}
				}
				return act(a, mc -> {
					var toStore = DepositTask.toStore(mc.player.getInventory(), keeps, forces);
					if (toStore.isEmpty()) return ToolResult.ok(Kv.of("OK nothing to store").put("free_slots", Inv.freeSlots(mc.player)));
					DepositTask.Found found = DepositTask.find(a.kit, mc, radius, others);
					if (found.usable().isEmpty()) {
						return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", radius).put("others", others)
								.putIf(!found.skipped().isEmpty(), "lid_blocked", found.skipped().size()),
							others ? "no usable chest or barrel within " + radius + " blocks"
								: "none of your own chests or barrels within " + radius + " blocks",
							others ? "place a chest nearby" : "place a chest nearby, or others=true to use anyone's chests");
					}
					Map<String, Integer> counts = new java.util.LinkedHashMap<>();
					toStore.forEach(l -> counts.merge(l.id(), l.count(), Integer::sum));
					String plan = Kv.of().put("chests", found.usable().size()).put("to_store", Kv.counts(counts)).toString();
					return a.tasks.start(new DepositTask(a.kit, found, keeps, forces, others), g.bool("replace", false), plan);
				});
			});
	}

	private static ToolDef enchantTool(ToolHost a) {
		return ToolDef.task("enchant", "Use an enchanting table within 32 blocks (prefers own; omit x,y,z to auto-find). action=preview "
				+ "reads the 3 offers, clues and max_level (to verify 15 bookshelves = 30) and returns the item to inventory; "
				+ "action=apply spends lapis_lazuli and levels on option 1, 2 or 3.",
			Hints.ACTION, Schema.object()
				.enumString("action", "preview or apply", true, "preview", "apply")
				.string("item", "Item id to enchant (incl. offhand)", true)
				.string("match", "Optional attribute filter", false)
				.integer("option", "Enchant slot 1-3 (required for apply)", false).range(1, 3)
				.integer("x", "Optional table x", false).integer("y", "Optional table y", false).integer("z", "Optional table z", false),
			args -> {
				Args g = new Args(args);
				String action = g.str("action");
				EnchantTask.Mode mode = switch (action) {
					case "preview" -> EnchantTask.Mode.PREVIEW;
					case "apply" -> EnchantTask.Mode.APPLY;
					default -> throw new Args.BadArgument("action must be preview or apply");
				};
				Item item = parseItem(g.str("item"));
				ItemMatcher matcher = parseMatch(g);
				int option = 0;
				if (mode == EnchantTask.Mode.APPLY) {
					if (!g.has("option")) throw new Args.BadArgument("action=apply requires option (1-3)");
					option = g.integer("option", 1, 1, 3);
				}
				BlockPos target = optionalPos(g);
				boolean replace = g.bool("replace", false);
				int finalOption = option;
				return act(a, mc -> enchant(a, mc, mode, item, matcher, finalOption, target, replace));
			});
	}

	private static ToolDef anvilTool(ToolHost a) {
		return ToolDef.task("anvil", "Use an anvil within 32 blocks (prefers own; anyone's anvil allowed; omit x,y,z to auto-find). "
				+ "action=preview reports result, level cost and too_expensive; action=apply combines items/books, repairs or renames "
				+ "(incl. name_tag).",
			Hints.ACTION, Schema.object()
				.enumString("action", "preview or apply", true, "preview", "apply")
				.string("item", "Left slot item id (incl. offhand)", true)
				.string("match", "Optional filter for item", false)
				.string("second_item", "Optional right slot item id (book, tool, repair material)", false)
				.string("second_match", "Optional filter for second_item", false)
				.string("rename", "Optional new name (max 50 chars); at least second_item or rename is required", false)
				.integer("x", "Optional anvil x", false).integer("y", "Optional anvil y", false).integer("z", "Optional anvil z", false),
			args -> {
				Args g = new Args(args);
				String action = g.str("action");
				AnvilTask.Mode mode = switch (action) {
					case "preview" -> AnvilTask.Mode.PREVIEW;
					case "apply" -> AnvilTask.Mode.APPLY;
					default -> throw new Args.BadArgument("action must be preview or apply");
				};
				Item item = parseItem(g.str("item"));
				ItemMatcher matcher = parseMatch(g);
				Item secondItem = g.has("second_item") ? parseItem(g.str("second_item")) : null;
				ItemMatcher secondMatcher = secondItem != null ? parseNamedMatch(g, "second_match") : ItemMatcher.ANY;
				String rename = g.has("rename") ? g.str("rename") : null;
				if (secondItem == null && rename == null) {
					throw new Args.BadArgument("anvil requires at least second_item or rename");
				}
				if (rename != null && rename.length() > net.minecraft.world.inventory.AnvilMenu.MAX_NAME_LENGTH) {
					throw new Args.BadArgument("rename must be at most " + net.minecraft.world.inventory.AnvilMenu.MAX_NAME_LENGTH + " characters");
				}
				BlockPos target = optionalPos(g);
				boolean replace = g.bool("replace", false);
				return act(a, mc -> anvil(a, mc, mode, item, matcher, secondItem, secondMatcher, rename, target, replace));
			});
	}

	private static ToolDef grindstoneTool(ToolHost a) {
		return ToolDef.task("grindstone", "Use a grindstone within 32 blocks (prefers own; omit x,y,z to auto-find) to disenchant an item "
				+ "for XP or combine-repair two identical items while removing non-curse enchantments.",
			Hints.ACTION, Schema.object()
				.string("item", "Item id (incl. offhand)", true)
				.string("match", "Optional filter for item", false)
				.string("second_item", "Optional second identical item id to combine-repair", false)
				.string("second_match", "Optional filter for second_item", false)
				.integer("x", "Optional grindstone x", false).integer("y", "Optional grindstone y", false).integer("z", "Optional grindstone z", false),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				ItemMatcher matcher = parseMatch(g);
				Item secondItem = g.has("second_item") ? parseItem(g.str("second_item")) : null;
				ItemMatcher secondMatcher = secondItem != null ? parseNamedMatch(g, "second_match") : ItemMatcher.ANY;
				BlockPos target = optionalPos(g);
				boolean replace = g.bool("replace", false);
				return act(a, mc -> grindstone(a, mc, item, matcher, secondItem, secondMatcher, target, replace));
			});
	}

	private static ToolDef smithingTool(ToolHost a) {
		return ToolDef.task("smithing", "Use a smithing table within 32 blocks (prefers own; anyone's allowed; omit x,y,z to auto-find, "
				+ "or place one from inventory) with template + item + material, e.g. netherite_upgrade_smithing_template + "
				+ "diamond_sword + netherite_ingot, or an armor trim template + armor + trim material. action=preview reports "
				+ "the result and returns everything; action=apply takes the result, using 1 template and 1 material, "
				+ "and reports before/after with ench_kept and damage_kept.",
			Hints.ACTION, Schema.object()
				.enumString("action", "preview or apply", true, "preview", "apply")
				.string("item", "Item to upgrade or trim (incl. offhand; worn armor must be unequipped first)", true)
				.string("match", "Optional filter for item", false)
				.string("template", "Smithing template item id", true)
				.string("material", "Material item id (netherite_ingot, or a trim material)", true)
				.integer("x", "Optional table x", false).integer("y", "Optional table y", false).integer("z", "Optional table z", false),
			args -> {
				Args g = new Args(args);
				SmithingTask.Mode mode = switch (g.str("action")) {
					case "preview" -> SmithingTask.Mode.PREVIEW;
					case "apply" -> SmithingTask.Mode.APPLY;
					default -> throw new Args.BadArgument("action must be preview or apply");
				};
				Item item = parseItem(g.str("item"));
				ItemMatcher matcher = parseMatch(g);
				Item template = parseItem(g.str("template"));
				Item material = parseItem(g.str("material"));
				BlockPos target = optionalPos(g);
				boolean replace = g.bool("replace", false);
				return act(a, mc -> smithing(a, mc, mode, item, matcher, template, material, target, replace));
			});
	}

	private static ToolDef stonecutTool(ToolHost a) {
		return ToolDef.task("stonecut", "Cut stone-type blocks in a stonecutter within 32 blocks (prefers own; anyone's allowed; omit x,y,z "
				+ "to auto-find, or place one from inventory): each input block becomes the result, some give 2 (slabs), so it "
				+ "uses less than crafting. item = result, e.g. stone_brick_stairs; input defaults to the one you have the most of. "
				+ "Reports result, consumed and stopped when it ran short of input or inventory space.",
			Hints.ACTION, Schema.object()
				.string("item", "Result item id, e.g. stone_brick_slab, polished_andesite", true)
				.string("input", "Input block to cut, e.g. stone, cobblestone; default the one you have the most of", false)
				.integer("count", "How many result items; default one cut's worth", false).range(1, 64 * 36)
				.integer("x", "Optional stonecutter x", false).integer("y", "Optional stonecutter y", false)
				.integer("z", "Optional stonecutter z", false),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				Item input = g.has("input") ? parseItem(g.str("input")) : null;
				int count = g.has("count") ? g.integer("count", 1, 1, 64 * 36) : 0;
				BlockPos target = optionalPos(g);
				boolean replace = g.bool("replace", false);
				return act(a, mc -> stonecut(a, mc, item, input, count, target, replace));
			});
	}

	private static ToolDef brewTool(ToolHost a) {
		return ToolDef.task("brew", "Brew potions in a brewing stand within 32 blocks (omit x,y,z to use an empty one, own first, or place one "
				+ "from inventory). action=brew adds blaze_powder fuel if needed, puts up to 3 bottles the ingredient can brew "
				+ "(water bottle + nether_wart = awkward; awkward + magma_cream = fire_resistance) plus the ingredient, waits about "
				+ "20s and takes the potions. action=list shows bottles, ingredient, fuel and progress; action=take collects the bottles.",
			Hints.ACTION, Schema.object()
				.enumString("action", "brew (default), list or take", false, "brew", "list", "take").def("brew")
				.string("ingredient", "Ingredient item id, e.g. nether_wart, magma_cream, golden_carrot; required for brew", false)
				.string("match", "Optional filter for the bottles, e.g. water, awkward", false)
				.integer("count", "Bottles to brew; default all brewable up to 3", false).range(1, 3)
				.integer("x", "Optional stand x", false).integer("y", "Optional stand y", false).integer("z", "Optional stand z", false),
			args -> {
				Args g = new Args(args);
				String action = g.str("action", "brew");
				BlockPos target = optionalPos(g);
				boolean replace = g.bool("replace", false);
				if (action.equals("list") || action.equals("take")) {
					BrewTask.Mode mode = action.equals("list") ? BrewTask.Mode.LIST : BrewTask.Mode.TAKE;
					return act(a, mc -> brewInspectOrTake(a, mc, mode, target, replace));
				}
				if (!action.equals("brew")) throw new Args.BadArgument("action must be brew, list or take");
				if (!g.has("ingredient")) throw new Args.BadArgument("action=brew requires ingredient");
				Item reagent = parseItem(g.str("ingredient"));
				ItemMatcher matcher = parseMatch(g);
				int count = g.has("count") ? g.integer("count", 3, 1, 3) : 0;
				return act(a, mc -> brew(a, mc, reagent, matcher, count, target, replace));
			});
	}

	private static BlockPos findWorkstation(ToolHost a, Minecraft mc, List<Block> blocks, int radius) {
		List<BlockPos> own = BlockScan.scan(mc, blocks, radius, 1, a.kit.guard::isOwned);
		if (!own.isEmpty()) return own.getFirst();
		List<BlockPos> any = BlockScan.scan(mc, blocks, radius, 1, null);
		return any.isEmpty() ? null : any.getFirst();
	}

	private static ToolResult enchant(ToolHost a, Minecraft mc, EnchantTask.Mode mode, Item item, ItemMatcher matcher,
									  int option, BlockPos target, boolean replace) {
		BlockPos station = target;
		if (station != null) {
			BlockState st = mc.level.getBlockState(station);
			if (!Stations.is(st, Station.ENCHANTING_TABLE)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not an enchanting_table", "find_blocks type=enchanting_table");
			}
		} else {
			station = findWorkstation(a, mc, Stations.blocks(Station.ENCHANTING_TABLE), 32);
			if (station == null) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32),
					"no enchanting_table within 32 blocks", "place an enchanting_table nearby");
			}
		}
		int haveItem = Inv.countWithOffhand(mc.player, item, matcher);
		if (haveItem < 1) return missingItem(item, 0, 1, matcher);
		boolean creative = Creative.isCreative(mc);
		if (mode == EnchantTask.Mode.APPLY && !creative) {
			int haveLapis = Inv.countWithOffhand(mc.player, Items.LAPIS_LAZULI);
			if (haveLapis < option) return missingItem(Items.LAPIS_LAZULI, haveLapis, option);
		}
		boolean needsOffhand = Inv.count(mc.player, item, matcher) < 1
			|| (mode == EnchantTask.Mode.APPLY && !creative && Inv.count(mc.player, Items.LAPIS_LAZULI) < option);
		java.util.function.Predicate<ItemStack> pullOffhandKeep = null;
		if (needsOffhand) {
			java.util.function.Predicate<ItemStack> keep = s -> Inv.matches(s, item, matcher)
				|| (mode == EnchantTask.Mode.APPLY && s.is(Items.LAPIS_LAZULI));
			if (Inv.findOffhandPullSlot(mc.player, keep) < 0) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
					"a needed item is in the offhand and the main inventory is full", "drop or store one item, then enchant again");
			}
			pullOffhandKeep = keep;
		}
		Kv pre = Kv.of().put("table", Fmt.pos(station)).put("owner", a.kit.guard.ownerLabel(station, mc.level.getBlockState(station)));
		return a.tasks.start(new EnchantTask(a.kit, mode, station, item, matcher, option, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult anvil(ToolHost a, Minecraft mc, AnvilTask.Mode mode, Item item, ItemMatcher matcher,
									Item secondItem, ItemMatcher secondMatcher, String rename, BlockPos target, boolean replace) {
		List<Block> anvils = Stations.blocks(Station.ANVIL);
		BlockPos station = target;
		if (station != null) {
			BlockState st = mc.level.getBlockState(station);
			if (!Stations.is(st, Station.ANVIL)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not an anvil", "find_blocks type=anvil");
			}
		} else {
			station = findWorkstation(a, mc, anvils, 32);
			if (station == null) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32),
					"no anvil within 32 blocks", "craft and place an anvil nearby");
			}
		}
		ToolResult inputErr = checkTwoInputs(mc, item, matcher, secondItem, secondMatcher);
		if (inputErr != null) return inputErr;
		java.util.function.Predicate<ItemStack> pullOffhandKeep = checkOffhandPullForTwo(mc, item, matcher, secondItem, secondMatcher);
		if (pullOffhandKeep == OFFHAND_FULL_SENTINEL) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
				"a needed item is in the offhand and the main inventory is full", "drop or store one item, then retry anvil");
		}
		Kv pre = Kv.of().put("anvil", Fmt.pos(station)).put("owner", a.kit.guard.ownerLabel(station, mc.level.getBlockState(station)));
		return a.tasks.start(new AnvilTask(a.kit, mode, station, item, matcher, secondItem, secondMatcher, rename, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult grindstone(ToolHost a, Minecraft mc, Item item, ItemMatcher matcher,
										 Item secondItem, ItemMatcher secondMatcher, BlockPos target, boolean replace) {
		BlockPos station = target;
		if (station != null) {
			BlockState st = mc.level.getBlockState(station);
			if (!Stations.is(st, Station.GRINDSTONE)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a grindstone", "find_blocks type=grindstone");
			}
		} else {
			station = findWorkstation(a, mc, Stations.blocks(Station.GRINDSTONE), 32);
			if (station == null) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32),
					"no grindstone within 32 blocks", "craft and place a grindstone nearby");
			}
		}
		ToolResult inputErr = checkTwoInputs(mc, item, matcher, secondItem, secondMatcher);
		if (inputErr != null) return inputErr;
		java.util.function.Predicate<ItemStack> pullOffhandKeep = checkOffhandPullForTwo(mc, item, matcher, secondItem, secondMatcher);
		if (pullOffhandKeep == OFFHAND_FULL_SENTINEL) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
				"a needed item is in the offhand and the main inventory is full", "drop or store one item, then retry grindstone");
		}
		Kv pre = Kv.of().put("grindstone", Fmt.pos(station)).put("owner", a.kit.guard.ownerLabel(station, mc.level.getBlockState(station)));
		return a.tasks.start(new GrindstoneTask(a.kit, station, item, matcher, secondItem, secondMatcher, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult smithing(ToolHost a, Minecraft mc, SmithingTask.Mode mode, Item item, ItemMatcher matcher,
									   Item template, Item material, BlockPos target, boolean replace) {
		String itemId = BuiltInRegistries.ITEM.getKey(item).toString();
		Recipes.SmithingRecipe recipe = a.recipes.smithingFor(BuiltInRegistries.ITEM.getKey(template).toString(), itemId,
			BuiltInRegistries.ITEM.getKey(material).toString());
		if (recipe == null) {
			List<String> options = a.recipes.smithingOptions(itemId);
			Kv kv = Kv.of().put("item", Inv.id(item)).put("template", Inv.id(template)).put("material", Inv.id(material));
			if (options.isEmpty()) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, kv, "this item cannot be used in a smithing table");
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, kv, "no smithing recipe for this template, item and material",
				Inv.id(item) + " takes " + String.join(" or ", options));
		}
		int haveItem = Inv.countWithOffhand(mc.player, item, matcher);
		if (haveItem < 1) {
			EquipmentSlot worn = wornSlot(mc, item, matcher);
			if (worn != null) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("item", Inv.id(item)).put("worn", worn.getName()),
					"the item is worn, not in the inventory", "equip item=none slot=" + worn.getName() + ", then retry smithing");
			}
			return missingItem(item, 0, 1, matcher);
		}
		int haveTemplate = Inv.countWithOffhand(mc.player, template);
		if (haveTemplate < 1) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("item", Inv.id(template)).put("have", 0).put("need", 1),
				"no smithing template in inventory", "ask a player to give you a " + Inv.id(template));
		}
		int haveMaterial = Inv.countWithOffhand(mc.player, material);
		if (haveMaterial < 1) return missingItem(material, 0, 1);

		BlockPos station = target;
		if (station != null) {
			if (!AreaInspection.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!Stations.is(st, Station.SMITHING_TABLE)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a smithing_table", "find_blocks type=smithing_table");
			}
		} else {
			station = findWorkstation(a, mc, Stations.blocks(Station.SMITHING_TABLE), 32);
			if (station == null && Inv.count(mc.player, Stations.item(Station.SMITHING_TABLE)) < 1) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32),
					"no smithing_table within 32 blocks or in inventory", "craft a smithing_table and retry");
			}
		}

		java.util.function.Predicate<ItemStack> pullOffhandKeep = null;
		if (Inv.count(mc.player, item, matcher) < 1 || Inv.count(mc.player, template) < 1 || Inv.count(mc.player, material) < 1) {
			java.util.function.Predicate<ItemStack> keep = s -> Inv.matches(s, item, matcher) || s.is(template) || s.is(material);
			if (Inv.findOffhandPullSlot(mc.player, keep) < 0) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
					"a needed item is in the offhand and the main inventory is full", "drop or store one item, then retry smithing");
			}
			pullOffhandKeep = keep;
		}
		Kv pre = Kv.of().put("kind", recipe.trim() ? "trim" : "upgrade");
		if (!recipe.trim()) pre.put("expect", Recipes.shortId(recipe.result()));
		if (station != null) pre.put("table", Fmt.pos(station)).put("owner", a.kit.guard.ownerLabel(station, mc.level.getBlockState(station)));
		else pre.put("place_table", true);
		return a.tasks.start(new SmithingTask(a.kit, mode, station, item, matcher, template, material, recipe.trim(), pullOffhandKeep),
			replace, pre.toString());
	}

	/** stonecut：找配方和材料、算要切幾次，再找或準備切石機。count=0 表示切一次。 */
	private static ToolResult stonecut(ToolHost a, Minecraft mc, Item item, Item input, int count, BlockPos target, boolean replace) {
		String resultId = BuiltInRegistries.ITEM.getKey(item).toString();
		List<String> inputs = a.recipes.stonecutInputs(resultId);
		if (inputs.isEmpty()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)), "the stonecutter cannot make this item",
				"use craft instead");
		}
		Item in = input;
		if (in == null) {
			int best = 0;
			for (String id : inputs) {
				Item cand = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(id));
				int have = Inv.count(mc.player, cand);
				if (have > best) {
					best = have;
					in = cand;
				}
			}
			if (in == null) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("item", Inv.id(item)).put("inputs", shortIds(inputs)),
					"none of the inputs for this item are in the inventory", null);
			}
		}
		Recipes.StonecutRecipe recipe = a.recipes.stonecutFor(BuiltInRegistries.ITEM.getKey(in).toString(), resultId);
		if (recipe == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)).put("input", Inv.id(in)),
				"this input cannot be cut into this item", Inv.id(item) + " is cut from " + shortIds(inputs));
		}
		int cuts = count <= 0 ? 1 : (count + recipe.resultCount() - 1) / recipe.resultCount();
		int have = Inv.count(mc.player, in);
		if (have < cuts) return missingItem(in, have, cuts);

		BlockPos station = target;
		if (station != null) {
			if (!AreaInspection.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!Stations.is(st, Station.STONECUTTER)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a stonecutter", "find_blocks type=stonecutter");
			}
		} else {
			station = findWorkstation(a, mc, Stations.blocks(Station.STONECUTTER), 32);
			if (station == null && Inv.count(mc.player, Stations.item(Station.STONECUTTER)) < 1) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32),
					"no stonecutter within 32 blocks or in inventory", "craft a stonecutter and retry");
			}
		}
		Kv pre = Kv.of().put("input", Inv.id(in)).put("cuts", cuts).put("expect", Fmt.item(new ItemStack(item, cuts * recipe.resultCount())));
		if (station != null) pre.put("cutter", Fmt.pos(station)).put("owner", a.kit.guard.ownerLabel(station, mc.level.getBlockState(station)));
		else pre.put("place_cutter", true);
		return a.tasks.start(new StonecutTask(a.kit, station, in, item, recipe.resultCount(), cuts), replace, pre.toString());
	}

	private static String shortIds(List<String> ids) {
		List<String> out = new ArrayList<>();
		for (String id : ids) out.add(Recipes.shortId(id));
		return String.join(",", out);
	}

	/** 身上穿著、符合篩選的這件物品在哪個盔甲格；沒穿回 null。 */
	private static EquipmentSlot wornSlot(Minecraft mc, Item item, ItemMatcher matcher) {
		for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
			if (Inv.matches(mc.player.getItemBySlot(slot), item, matcher)) return slot;
		}
		return null;
	}

	private static ToolResult brewInspectOrTake(ToolHost a, Minecraft mc, BrewTask.Mode mode, BlockPos target, boolean replace) {
		BlockPos station = target;
		if (station != null) {
			if (!AreaInspection.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!Stations.is(st, Station.BREWING_STAND)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a brewing_stand", "find_blocks type=brewing_stand");
			}
		} else {
			station = findWorkstation(a, mc, Stations.blocks(Station.BREWING_STAND), 32);
			if (station == null) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32), "no brewing_stand within 32 blocks");
			}
		}
		return a.tasks.start(new BrewTask(a.kit, mode, station), replace,
			Kv.of().put("stand", Fmt.pos(station)).put("owner", a.kit.guard.ownerLabel(station, mc.level.getBlockState(station))).toString());
	}

	private static ToolResult brew(ToolHost a, Minecraft mc, Item reagent, ItemMatcher matcher, int count, BlockPos target, boolean replace) {
		String rid = BuiltInRegistries.ITEM.getKey(reagent).toString();
		if (!a.recipes.isBrewingReagent(rid)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("ingredient", Inv.id(reagent)), "not a brewing ingredient",
				"e.g. nether_wart, magma_cream, golden_carrot, sugar, redstone, glowstone_dust, gunpowder");
		}
		java.util.function.Predicate<ItemStack> brewable = s -> !s.isEmpty() && (matcher.isAny() || matcher.matches(Inv.infoOf(s)))
			&& a.recipes.brewingFor(BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), Inv.infoOf(s).potion(), rid) != null;
		int haveBottles = Inv.countWithOffhand(mc.player, brewable);
		if (haveBottles < 1) {
			java.util.Set<String> bases = new java.util.LinkedHashSet<>();
			for (Recipes.BrewRecipe r : a.recipes.brewingRecipesFor(rid)) bases.add(r.inputLabel());
			Kv kv = Kv.of().put("ingredient", Inv.id(reagent)).put("have", 0);
			if (!matcher.isAny()) kv.put("match", matcher.raw());
			String hint = Inv.id(reagent) + " brews " + String.join(", ", bases)
				+ (bases.contains("potion[water]") ? "; fill a glass_bottle at water with use_item" : "");
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, kv, "no bottle in inventory that this ingredient can brew", hint);
		}
		int want = count > 0 ? count : Math.min(3, haveBottles);
		if (haveBottles < want) {
			Kv kv = Kv.of().put("item", "brewable_bottles").put("have", haveBottles).put("need", want);
			if (!matcher.isAny()) kv.put("match", matcher.raw());
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, kv, "not enough bottles this ingredient can brew");
		}
		int haveReagent = Inv.countWithOffhand(mc.player, reagent);
		if (haveReagent < 1) return missingItem(reagent, 0, 1);

		BlockPos station = target;
		if (station != null) {
			if (!AreaInspection.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!Stations.is(st, Station.BREWING_STAND)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a brewing_stand", "find_blocks type=brewing_stand");
			}
		} else {
			List<BlockPos> found = BlockScan.scan(mc, Stations.blocks(Station.BREWING_STAND), 32, 24, null);
			BlockPos me = mc.player.blockPosition();
			List<WorkstationPolicy.StandCandidate<BlockPos>> cands = new ArrayList<>(found.size());
			for (BlockPos p : found) {
				cands.add(new WorkstationPolicy.StandCandidate<>(p, BrewTask.hasBottles(mc.level.getBlockState(p)), a.kit.guard.isOwned(p), p.distSqr(me)));
			}
			station = WorkstationPolicy.selectBrewingStand(cands);
			if (station == null && Inv.count(mc.player, Stations.item(Station.BREWING_STAND)) < 1) {
				if (found.isEmpty()) {
					return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32),
						"no brewing_stand within 32 blocks or in inventory", "craft brewing_stand (blaze_rod + 3 cobblestone)");
				}
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("busy", found.stream().map(Fmt::pos).collect(java.util.stream.Collectors.joining(","))),
					"nearby brewing stands hold bottles and none in inventory", "brew action=take x,y,z to collect them");
			}
		}

		java.util.function.Predicate<ItemStack> keep = s -> brewable.test(s) || s.is(reagent) || s.is(Items.BLAZE_POWDER);
		java.util.function.Predicate<ItemStack> pullOffhandKeep = null;
		boolean needsOffhand = Inv.count(mc.player, brewable) < want || Inv.count(mc.player, reagent) < 1
			|| (Inv.count(mc.player, Items.BLAZE_POWDER) < 1 && mc.player.getOffhandItem().is(Items.BLAZE_POWDER));
		if (needsOffhand) {
			if (Inv.findOffhandPullSlot(mc.player, keep) < 0) {
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
					"a needed item is in the offhand and the main inventory is full", "drop or store one item, then brew again");
			}
			pullOffhandKeep = keep;
		}
		java.util.Set<String> expect = new java.util.LinkedHashSet<>();
		for (int i = 0; i <= Inv.MAIN_SIZE; i++) {
			ItemStack s = i < Inv.MAIN_SIZE ? mc.player.getInventory().getItem(i) : mc.player.getOffhandItem();
			if (!brewable.test(s)) continue;
			Recipes.BrewRecipe r = a.recipes.brewingFor(BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), Inv.infoOf(s).potion(), rid);
			if (r != null) expect.add(r.outputLabel());
		}
		Kv pre = Kv.of().put("bottles", want).put("expect", String.join(",", expect));
		if (station != null) pre.put("stand", Fmt.pos(station)).put("owner", a.kit.guard.ownerLabel(station, mc.level.getBlockState(station)));
		else pre.put("place_stand", true);
		return a.tasks.start(new BrewTask(a.kit, station, reagent, brewable, want, pullOffhandKeep), replace, pre.toString());
	}

	private static final java.util.function.Predicate<ItemStack> OFFHAND_FULL_SENTINEL = _ -> false;

	private static ToolResult checkTwoInputs(Minecraft mc, Item item, ItemMatcher matcher, Item secondItem, ItemMatcher secondMatcher) {
		int c1 = Inv.countWithOffhand(mc.player, item, matcher);
		if (c1 < 1) return missingItem(item, 0, 1, matcher);
		if (secondItem == null) return null;
		int c2 = Inv.countWithOffhand(mc.player, secondItem, secondMatcher);
		if (c2 < 1) return missingItem(secondItem, 0, 1, secondMatcher);
		int union = Inv.countWithOffhand(mc.player, s -> Inv.matches(s, item, matcher) || Inv.matches(s, secondItem, secondMatcher));
		if (!WorkstationPolicy.hasDistinctInputs(c1, c2, union)) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("item", Inv.id(item)).put("second_item", Inv.id(secondItem)),
				"need two distinct matching items in inventory");
		}
		return null;
	}

	private static java.util.function.Predicate<ItemStack> checkOffhandPullForTwo(Minecraft mc, Item item, ItemMatcher matcher,
																				   Item secondItem, ItemMatcher secondMatcher) {
		int main1 = Inv.count(mc.player, item, matcher);
		boolean needPull = main1 < 1;
		if (!needPull && secondItem != null) {
			int main2 = Inv.count(mc.player, secondItem, secondMatcher);
			int mainUnion = Inv.count(mc.player, s -> Inv.matches(s, item, matcher) || Inv.matches(s, secondItem, secondMatcher));
			needPull = !WorkstationPolicy.hasDistinctInputs(main1, main2, mainUnion);
		}
		if (!needPull) return null;
		java.util.function.Predicate<ItemStack> keep = s -> Inv.matches(s, item, matcher)
			|| (secondItem != null && Inv.matches(s, secondItem, secondMatcher));
		if (Inv.findOffhandPullSlot(mc.player, keep) < 0) return OFFHAND_FULL_SENTINEL;
		return keep;
	}

}
