package blockagent.game.tools;


import blockagent.game.act.PlaceBlock;
import blockagent.game.ActionLog;
import blockagent.game.scan.AreaInspection;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.game.act.Hands;
import blockagent.game.scan.BlockScan;
import blockagent.game.scan.DangerZones;
import blockagent.game.scan.Reach;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.FillCommands;
import blockagent.game.act.Facing;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import blockagent.core.ChatPolicy;
import blockagent.core.items.ItemMatcher;
import blockagent.game.combat.Bow;
import blockagent.game.combat.DragonFight;
import blockagent.game.tasks.build.BreakTask;
import blockagent.game.tasks.build.CommandBlockTask;
import blockagent.game.tasks.combat.CrystalTask;
import blockagent.game.tasks.combat.DragonTask;
import blockagent.game.tasks.move.EatTask;
import blockagent.game.tasks.move.GotoTask;
import blockagent.game.tasks.combat.HuntTask;
import blockagent.game.tasks.station.LecternReadTask;
import blockagent.game.tasks.build.PlaceTask;
import blockagent.game.act.Moves;
import blockagent.mcp.Args;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry;
import blockagent.mcp.ToolRegistry.Hints;
import blockagent.core.result.ToolResult;
import blockagent.mixin.ClientLevelAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static blockagent.game.tools.Tools.*;

/** 基本動作工具：移動、轉向、挖放方塊、互動、裝備、進食、攻擊、丟棄與創造模式取物。 */
final class ActionTools {
	private ActionTools() {
	}

	static List<ToolDef> defs(ToolHost a) {
		return List.of(
			stopTool(a),
			setStatusTool(a),
			gotoTool(a),
			gotoBlockTool(a),
			lookAtTool(a),
			breakBlockTool(a),
			placeBlockTool(a),
			useBlockTool(a),
			equipTool(a),
			eatTool(a),
			attackTool(a),
			huntTool(a),
			dropTool(a),
			creativeTakeTool(a));
	}

	// ===== 基本動作 =====
	private static ToolDef stopTool(ToolHost a) {
		return ToolDef.of("stop", "Stop the current background task.", Hints.IDEMPOTENT, Schema.object().build(),
			args -> act(a, mc -> {
				ToolResult busy = a.tasks.reflexBusy();
				if (busy != null) return busy;
				var cur = a.tasks.current();
				if (cur != null) ToolRegistry.setCurrentTaskId(cur.id());
				a.tasks.cancel("stopped by AI");
				a.kit.walks.release();
				return ToolResult.ok(cur != null ? Kv.of("OK stopped").put("task", cur.name()).toString() : "OK no_task");
			}));
	}

	private static ToolDef setStatusTool(ToolHost a) {
		return ToolDef.of("set_status", "Set the one sentence the user sees on the HUD under the task line: what you are doing and why, "
				+ "in the user's language. It stays until you set another; empty clears.",
			Hints.IDEMPOTENT, Schema.object().string("text", "Max " + STATUS_TEXT_MAX + " chars", true).build(),
			args -> {
				a.statusText.accept(hudText(new Args(args).str("text"), STATUS_TEXT_MAX));
				return ToolResult.ok("OK status_set");
			});
	}

	private static ToolDef gotoTool(ToolHost a) {
		return ToolDef.task("goto", "Walk to a position. Omit y to follow the terrain (good for rough terrain): near the target it only accepts existing "
			+ "spots to stand on (or float on water) within range, on the layer closest to your height (reported as layer_y); "
			+ "give y for another level. Refused when every column within range is void. "
			+ "If the route put down or broke blocks, the result (also on failure) has placed=N (blocks put down as steps or bridges), "
			+ "dug=N (existing blocks broken) and scaffold_left (placed blocks still there); none of these means nothing was placed or broken. "
			+ "If the destination is within " + DangerZones.AVOID_RANGED_RADIUS + " blocks of a ranged hostile or "
			+ DangerZones.AVOID_MELEE_RADIUS + " of a melee one (those within " + DangerZones.LIVE_RANGE + " blocks of you, plus ones you "
			+ "recently fled), a destination_hostile event lists them; without y only horizontal distance counts, so mobs in caves "
			+ "far below or above are included.",
			Hints.ACTION, Schema.object().integer("x", null, true).integer("y", null, false).integer("z", null, true)
				.integer("range", "Arrival distance", false).range(0, 32).def(1),
			args -> {
				Args g = new Args(args);
				int x = g.integer("x"), z = g.integer("z");
				int range = g.integer("range", 1, 0, 32);
				boolean replace = g.bool("replace", false);
				if (g.has("y")) {
					BlockPos p = new BlockPos(x, g.integer("y"), z);
					return act(a, mc -> {
						ToolResult r = a.tasks.start(new GotoTask(a.kit, "goto", Goals.near(p, range), Fmt.pos(p), p), replace, null);
						if (r.isOk()) warnHostileDestination(a, mc, x, p.getY(), z);
						return r;
					});
				}
				return act(a, mc -> {
					var goal = new Goal.NearColumn(x, z, range);
					if (GotoTask.overVoid(goal, GotoTask.columns(mc.level))) {
						return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("target", x + ",~," + z).put("range", range),
							"the target is over the void: no block in any column within range",
							"pick a target on land; walking toward it only reaches the nearest island edge");
					}
					ToolResult r = a.tasks.start(new GotoTask(a.kit, "goto", goal, x + ",~," + z, x, null, z), replace, null);
					if (r.isOk()) warnHostileDestination(a, mc, x, null, z);
					return r;
				});
			});
	}

	private static ToolDef gotoBlockTool(ToolHost a) {
		return ToolDef.task("goto_block", "Walk next to the nearest block of a type. Reports placed, dug and scaffold_left like goto.",
			Hints.ACTION, Schema.object().string("type", "Block id or group", true).integer("radius", null, false).range(4, 96).def(48),
			args -> {
				Args g = new Args(args);
				List<Block> blocks = parseBlockGroup(g.str("type"));
				int r = g.integer("radius", 48, 4, 96);
				return act(a, mc -> {
					List<BlockPos> found = BlockScan.scan(mc, blocks, r, 1, null);
					if (found.isEmpty()) return notFoundBlocks(g.str("type"), r, blocks);
					BlockPos p = found.getFirst();
					return a.tasks.start(new GotoTask(a.kit, "goto_block", Goals.beside(p), Fmt.pos(p), p), g.bool("replace", false),
						Kv.of().put("target", RuleGuard.shortId(mc.level.getBlockState(p))).put("pos", Fmt.pos(p)).toString());
				});
			});
	}

	private static ToolDef lookAtTool(ToolHost a) {
		return ToolDef.of("look_at", "Turn to look at a position.", Hints.IDEMPOTENT, xyz(Schema.object()).build(),
			args -> {
				BlockPos p = pos(new Args(args), "");
				return actExclusive(a, "look_at", mc -> {
					Moves.lookAt(mc.player, Vec3.atCenterOf(p));
					return ToolResult.ok(Kv.of("OK looking").put("pos", Fmt.pos(p)).put("face", Fmt.facing(mc.player.getYRot())));
				});
			});
	}

	private static ToolDef breakBlockTool(ToolHost a) {
		return ToolDef.task("break_block", "Break one block within reach (usually a few seconds). It does not walk to pick up the drop: "
				+ "only what lands within pickup reach is collected, the rest stays on the ground (goto there to collect it, or use mine). "
				+ "Optional tool_match selects a specific tool by enchantment/durability (e.g. silk_touch, fortune).",
			Hints.DESTRUCTIVE, xyz(Schema.object())
				.string("tool_match", "Optional tool filter by enchantment or custom name, not material: silk_touch, fortune, "
					+ "efficiency:3, best_dur...", false),
			args -> {
				Args g = new Args(args);
				BlockPos p = pos(g, "");
				boolean replace = g.bool("replace", false);
				ItemMatcher toolMatcher = parseNamedMatch(g, "tool_match");
				return act(a, mc -> {
					boolean direct = FillCommands.available(mc);
					if (!AreaInspection.validTarget(mc.level, p)) return invalidBlockTarget(p);
					RuleGuard.Verdict v = a.kit.guard.canBreak(mc.level, p);
					if (!v.allowed()) return ToolResult.error(v.code(), Kv.of().put("pos", Fmt.pos(p)), v.reason(), v.hint());
					BlockState before = mc.level.getBlockState(p);
					// 容器等方塊保留原版玩家挖掘的物品掉落與方塊實體處理。
					if (direct && !before.hasBlockEntity()) {
						return a.tasks.start(new CommandBlockTask(a.kit, mc.level, p, before, Blocks.AIR.defaultBlockState()), replace, null);
					}
					if (!Reach.canReach(mc.player, p)) return tooFar(p);
					if (!toolMatcher.isAny() && !Creative.isCreative(mc)
						&& Inv.findBestMiningTool(mc.player, before, toolMatcher, true) < 0) {
						return ToolResult.error(ErrorCode.MISSING_TOOL,
							Kv.of().put("block", RuleGuard.shortId(before)).put("tool_match", toolMatcher.raw()),
							"no suitable tool matching " + toolMatcher.raw() + " in inventory (" + ItemMatcher.TOOL_MATCH_SCOPE + ")",
							"equip or craft a matching tool, or omit tool_match");
					}
					return a.tasks.start(new BreakTask(a.kit, p, toolMatcher), replace, null);
				});
			});
	}

	private static ToolDef placeBlockTool(ToolHost a) {
		return ToolDef.task("place_block", "Place a block item at a position within reach, next to a solid face; waits for server "
				+ "confirmation. facing sets the placed block's facing (stairs, furnace, chest, hopper, wall torch, observer...; "
				+ "logs use its axis); half sets top/bottom for slabs, stairs and trapdoors; sneak=true holds shift to place "
				+ "against interactive blocks (chest, furnace, crafting table...). Results are verified.",
			Hints.ACTION, xyz(Schema.object()).string("item", "Block item id", true)
				.enumString("facing", "Facing of the placed block; omit for the default", false, "north", "south", "east", "west", "up", "down")
				.enumString("half", "Half for slabs, stairs and trapdoors", false, "bottom", "top")
				.bool("sneak", "Hold shift to place against interactive/block-entity neighbors", false).def(false),
			args -> {
				Args g = new Args(args);
				BlockPos p = pos(g, "");
				Item item = parseItem(g.str("item"));
				boolean replace = g.bool("replace", false);
				Direction facing = g.has("facing") ? Direction.byName(g.str("facing")) : null;
				if (g.has("facing") && facing == null) throw new Args.BadArgument("facing must be north, south, east, west, up or down");
				String half = g.has("half") ? g.str("half") : null;
				if (half != null && !half.equals("bottom") && !half.equals("top")) throw new Args.BadArgument("half must be bottom or top");
				boolean sneak = g.bool("sneak", false);
				if (facing != null || half != null || sneak) {
					return act(a, mc -> placeStructured(a, mc, p, item, facing, half, sneak, replace));
				}
				return actConfirmed(a, mc -> placeBlock(a, mc, p, item, replace));
			});
	}

	private static ToolDef useBlockTool(ToolHost a) {
		return ToolDef.of("use_block", "Right-click a block within reach: doors, switches, containers, composter (collect ready bone_meal), "
				+ "or read a book on a lectern; reports open/powered/lit/level or book contents when applicable.",
			Hints.ACTION, xyz(Schema.object()).build(),
			args -> {
				BlockPos p = pos(new Args(args), "");
				ToolResult r = actExclusiveConfirmed(a, "use_block", mc -> useBlock(a, mc, p));
				if (r.isOk() && "running".equals(statusOf(r))) return r.withSuffixHandled(awaitTask(a, "task_wait", "use_block", 10, true, startedTaskId(r)));
				return r;
			});
	}

	private static ToolDef equipTool(ToolHost a) {
		return ToolDef.of("equip", "Equip an item to the main hand, off hand, or an armor slot; pass item=\"none\" with "
				+ "slot=offhand|head|chest|legs|feet to unequip back to the main inventory.",
			Hints.IDEMPOTENT, Schema.object().string("item", "Item id, or \"none\" to unequip", true)
				.enumString("slot", null, false, "mainhand", "offhand", "armor", "head", "chest", "legs", "feet").def("mainhand")
				.string("match", "Attribute filter: ench=, stored=, potion=, name=, best_dur, low_dur, or shorthand", false).build(),
			args -> {
				Args g = new Args(args);
				String rawItem = g.str("item").trim();
				String slot = g.str("slot", "mainhand");
				ItemMatcher matcher = parseMatch(g);
				if (rawItem.equalsIgnoreCase("none")) {
					if (!matcher.isAny()) throw new Args.BadArgument("match cannot be used with item=none");
					return actExclusive(a, "equip", mc -> unequip(mc, slot));
				}
				Item item = parseItem(rawItem);
				return actExclusive(a, "equip", mc -> equip(a.kit.hands, mc, item, slot, matcher));
			});
	}

	private static ToolDef eatTool(ToolHost a) {
		return ToolDef.task("eat", "Eat food or drink a consumable (potion, milk_bucket, honey_bottle). Omit item to pick the best safe food.",
			Hints.ACTION, Schema.object().string("item", null, false)
				.string("match", "Attribute filter, e.g. fire_resistance, potion=long_night_vision", false),
			args -> {
				Args g = new Args(args);
				Item item = g.has("item") ? parseItem(g.str("item")) : null;
				ItemMatcher matcher = parseMatch(g);
				boolean replace = g.bool("replace", false);
				return act(a, mc -> startEat(a, mc, item, matcher, replace));
			});
	}

	private static ToolDef attackTool(ToolHost a) {
		return ToolDef.task("attack", "Hit a mob once within reach (entity id, or type = nearest within 16). To fight until it dies, use hunt. "
				+ "For end_crystal, get near the pillar top first. The task finds a safe position and can place one block as cover "
				+ "before hitting the crystal. It refuses if the blast is unsafe.",
			Hints.DESTRUCTIVE, Schema.object().string("target", "Entity id (e.g. \"1538\") or type (e.g. zombie, end_crystal)", true),
			args -> {
				Args g = new Args(args);
				String target = g.strOrInt("target");
				boolean replace = g.bool("replace", false);
				return act(a, mc -> attack(a, mc, target, replace));
			});
	}

	private static ToolDef huntTool(ToolHost a) {
		return ToolDef.task("hunt", "Track a mob, kill it and pick up keepable drops. Same tactics as the self_defense reflex "
				+ "(hit-and-back on creepers, shield toward ranged mobs, bow at range if you have bow and arrows). "
				+ "target=ender_dragon (in the End) fights the dragon: shoots it in flight, melees its head when it perches. "
				+ "Animals inside a fenced pen you are outside of are refused with the matching livestock call.",
			Hints.DESTRUCTIVE, Schema.object().string("target", "Entity id or type (nearest within 48), e.g. sheep", true),
			args -> {
				Args g = new Args(args);
				String target = g.strOrInt("target");
				boolean replace = g.bool("replace", false);
				return act(a, mc -> {
					// 終界龍：AI 明講要打的是龍，改用龍戰打法，不受 48 格限制
					Entity dragon = resolveEntity(mc, target, DRAGON_RANGE, x -> x instanceof EnderDragon);
					if (dragon != null || norm(target).equals("minecraft:ender_dragon")) return startDragon(a, mc, (EnderDragon) dragon, target, replace);
					Entity e = resolveEntity(mc, target, 48, x -> x instanceof LivingEntity && x != mc.player);
					if (!(e instanceof LivingEntity mob) || !mob.isAlive()) return entityNotFound(target, 48);
					var verdict = a.kit.guard.canAttack(mob);
					if (!verdict.allowed()) return ToolResult.error(verdict.code(), Kv.of().put("target", target), verdict.reason(), verdict.hint());
					if (mob instanceof net.minecraft.world.entity.animal.Animal && !blockagent.game.scan.Threats.isHostileType(mob)) {
						ToolResult penned = EntityTools.useLivestock(mc, mob, "cull");
						if (penned != null) return penned;
					}
					return a.tasks.start(new HuntTask(a.kit, mob), replace,
						Kv.of().put("target", Fmt.entityId(mob)).put("id", mob.getId()).toString());
				});
			});
	}

	private static ToolDef dropTool(ToolHost a) {
		return ToolDef.of("drop", "Drop items from the inventory (incl. offhand), optionally facing a position or filtered by match.",
			Hints.DESTRUCTIVE, Schema.object().string("item", null, true).integer("count", null, false).range(1, 64 * 36).def(1)
				.integer("toward_x", null, false).integer("toward_y", null, false).integer("toward_z", null, false)
				.string("match", "Attribute filter: ench=, stored=, potion=, name=, best_dur, low_dur, or shorthand", false).build(),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				int count = g.integer("count", 1, 1, 64 * 36);
				BlockPos toward = g.has("toward_x") ? pos(g, "toward_") : null;
				ItemMatcher matcher = parseMatch(g);
				return actExclusive(a, "drop", mc -> {
					int have = Inv.countWithOffhand(mc.player, item, matcher);
					if (have < count) return missingItem(item, have, count, matcher);
					if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
					if (toward != null) Moves.lookAt(mc.player, Vec3.atCenterOf(toward));
					int n = Inv.dropItem(mc, item, matcher, count);
					return ToolResult.ok(Kv.of("OK dropped").put("item", Inv.id(item)).put("count", n)
						.put("toward", toward == null ? null : Fmt.pos(toward)));
				});
			});
	}

	private static ToolDef creativeTakeTool(ToolHost a) {
		return ToolDef.of("creative_take", "Creative mode only: take items from the creative inventory into your inventory.",
			Hints.ACTION, Schema.object().string("item", null, true).integer("count", null, false).range(1, 64 * 36).def(1).build(),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				int count = g.integer("count", 1, 1, 64 * 36);
				return actExclusive(a, "creative_take", mc -> Creative.take(mc, item, count));
			});
	}

	static final int STATUS_TEXT_MAX = 30;

	private static String hudText(String raw, int maxLength) {
		if (raw == null) return null;
		String text = ChatPolicy.sanitize(raw);
		if (text.codePointCount(0, text.length()) <= maxLength) return text;
		return text.substring(0, text.offsetByCodePoints(0, maxLength));
	}

	/** 終界龍飛得遠：找整個已載入範圍。 */
	private static final double DRAGON_RANGE = 512;

	/** hunt(target=ender_dragon)：開工前的檢查與提醒。 */
	private static ToolResult startDragon(ToolHost a, Minecraft mc, EnderDragon dragon, String target, boolean replace) {
		LocalPlayer p = mc.player;
		if (!mc.level.dimension().equals(Level.END)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("target", target), "the ender dragon is only fought in the End",
				"find a stronghold and go through the end portal first");
		}
		if (dragon == null || !dragon.isAlive()) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("target", target), "no ender dragon loaded",
				"the dragon may already be dead; the exit portal is in the middle of the main island");
		}
		if (Inv.find(p, s -> s.is(ItemTags.SWORDS) || s.is(ItemTags.AXES)) < 0 && !Bow.ready(p)) {
			return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("target", target), "need a sword or axe, or a bow with arrows",
				"craft a sword, or a bow and arrows");
		}
		List<DragonFight.Crystal> crystals = DragonFight.crystals(mc);
		int caged = (int) crystals.stream().filter(DragonFight.Crystal::caged).count();
		Kv pre = Kv.of().put("target", "ender_dragon").put("id", dragon.getId()).put("dragon_hp", Math.round(dragon.getHealth()))
			.put("crystals_left", crystals.size()).putIf(caged > 0, "caged", caged);
		List<String> hints = new ArrayList<>();
		// hunt 不會射水晶，要 AI 先用 shoot 清
		if (!crystals.isEmpty()) hints.add("hunt does not shoot end crystals; clear them first with shoot (get_surroundings lists end_crystal)");
		if (!hints.isEmpty()) pre.quoted("hint", String.join("; ", hints));
		return a.tasks.start(new DragonTask(a.kit, dragon), replace, pre.toString());
	}


	private static CompletableFuture<ToolResult> useBlock(ToolHost a, Minecraft mc, BlockPos p) {
		if (!Reach.canReach(mc.player, p)) return CompletableFuture.completedFuture(tooFar(p));
		BlockState st = mc.level.getBlockState(p);
		if (st.is(Blocks.LECTERN) && st.getValue(LecternBlock.HAS_BOOK)) {
			return CompletableFuture.completedFuture(a.tasks.start(new LecternReadTask(a.kit, p), false, null));
		}
		Kv at = Kv.of().put("block", RuleGuard.shortId(st)).put("pos", Fmt.pos(p));
		if (a.kit.tracker.placementPending(p)) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.BUSY, at, "still confirming a block change here"));
		}
		// 26.3 ComposterBlock：第 7 層不論空手或拿可堆肥物都不會改方塊；未滿 8 層且主手不可堆肥時 useWithoutItem 回 PASS，
		// 事前直接回報層數，避免送出無效右鍵封包或誤放手上的方塊。
		if (st.is(Blocks.COMPOSTER)) {
			int lvl = st.getValue(ComposterBlock.LEVEL);
			if (lvl == ComposterBlock.MAX_LEVEL) {
				return CompletableFuture.completedFuture(composterWaitingError(at));
			}
			if (lvl < ComposterBlock.MAX_LEVEL && !mc.player.getMainHandItem().has(DataComponents.COMPOSTABLE)) {
				return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("level", lvl),
					"composter is not ready yet (level=" + lvl + "/" + ComposterBlock.MAX_LEVEL + ")",
					"use_item with a compostable item (e.g. wheat_seeds) to fill it"));
			}
		}
		// 牽著動物點柵欄：伺服器把牠們綁上去，客戶端原版只回 PASS(javap 26.3 FenceBlock.useWithoutItem)
		int leading = st.is(net.minecraft.tags.BlockTags.FENCES) ? net.minecraft.world.entity.Leashable.leashableLeashedTo(mc.player).size() : 0;
		long mark = a.kit.guard.blockMark();
		var r = Moves.useOn(mc, p, Reach.faceToward(mc.player, p));
		var blocked = a.kit.guard.blockedAfter(mark);
		if (blocked != null) return CompletableFuture.completedFuture(ToolResult.error(blocked.code(), at, blocked.reason(), blocked.hint()));
		if (leading > 0) return CompletableFuture.completedFuture(ToolResult.ok(Kv.of("OK used").add(at).put("tying", leading)));
		if (!r.consumesAction()) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "right-click had no effect"));
		}
		if (st.is(Blocks.COMPOSTER)) {
			int wasLevel = st.getValue(ComposterBlock.LEVEL);
			var level = mc.level;
			int seq = ((ClientLevelAccessor) level).blockagent$predictionHandler().currentSequence();
			return a.kit.tracker.confirmBlockChangedAck(level, seq).thenApply(acked -> {
				if (!acked || mc.level != level) {
					return ToolResult.ok(Kv.of("OK used").add(at).put("level", wasLevel).put("state_pending", true));
				}
				return usedBlock(at, p, wasLevel, level.getBlockState(p));
			});
		}
		BlockState now = mc.level.getBlockState(p);
		// 拉桿的 POWERED 只在伺服器更新；按鈕可能在網路同步前仍維持未按下的狀態。
		if (now == st && (st.is(Blocks.LEVER) || st.getBlock() instanceof net.minecraft.world.level.block.ButtonBlock
			&& !st.getValue(BlockStateProperties.POWERED))) {
			var call = ToolRegistry.currentCall();
			return a.kit.tracker.confirmBlockUpdate(mc.level, p).thenApply(confirm -> {
				if (confirm.state() == null) {
					if (call != null) call.addNote(confirm.logNote(null, null));
					return ToolResult.ok(Kv.of("OK used").add(at).put("state_pending", true));
				}
				return usedBlock(at, p, -1, confirm.state());
			});
		}
		return CompletableFuture.completedFuture(usedBlock(at, p, -1, now));
	}

	private static ToolResult usedBlock(Kv at, BlockPos pos, int wasComposterLevel, BlockState state) {
		Kv result = Kv.of("OK used").add(at).put("now", RuleGuard.shortId(state));
		for (var property : List.of(BlockStateProperties.OPEN, BlockStateProperties.POWERED, BlockStateProperties.LIT)) {
			if (state.hasProperty(property)) result.put(property.getName(), state.getValue(property));
		}
		appendComposter(result, pos, wasComposterLevel, state);
		return ToolResult.ok(result);
	}

	/**
	 * 堆肥桶狀態欄位(javap 26.3 ComposterBlock)：0–6 投料中、7 已滿等 20 tick 熟成、8 可收骨粉；
	 * extractProduce 會把骨粉當掉落物丟在桶頂(+1.01 Y)，不會直接進背包。
	 */
	static void appendComposter(Kv kv, BlockPos pos, int wasLevel, BlockState state) {
		if (!state.hasProperty(ComposterBlock.LEVEL)) return;
		int level = state.getValue(ComposterBlock.LEVEL);
		kv.put("level", level);
		if (wasLevel >= 0) kv.put("prev_level", wasLevel);
		if (wasLevel == ComposterBlock.READY && level == ComposterBlock.MIN_LEVEL) {
			kv.put("collected", "bone_meal").put("drop_pos", Fmt.pos(pos.above()))
				.put("hint", "bone_meal dropped on top of the composter; step close to pick it up");
		} else if (level == ComposterBlock.READY) {
			kv.put("ready", true).put("hint", "right-click once more (use_block) to collect bone_meal");
		} else if (level == ComposterBlock.MAX_LEVEL) {
			kv.put("full", true).put("hint", "composter is full; bone_meal will be ready in ~1s (then use_block to collect)");
		}
	}

	static ToolResult composterWaitingError(Kv at) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("level", ComposterBlock.MAX_LEVEL),
			"composter is full and composting (ready in ~1s)", "wait ~1s, then use_block to collect bone_meal");
	}

	private static CompletableFuture<ToolResult> placeBlock(ToolHost a, Minecraft mc, BlockPos p, Item item, boolean replace) {
		if (!(item instanceof BlockItem bi)) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)), "not a block item"));
		}
		// 特殊 BlockItem 和雙格方塊(含 MC 26.3 的 straw_bed、pitcher_plant)會決定附著面或連帶佔用第二格，沿用原版放置。
		boolean direct = bi.getClass() == BlockItem.class
			&& RuleGuard.companionCell(bi.getBlock().defaultBlockState(), BlockPos.ZERO) == null
			&& FillCommands.available(mc);
		if (!AreaInspection.validTarget(mc.level, p)) return CompletableFuture.completedFuture(invalidBlockTarget(p));
		BlockState cur = mc.level.getBlockState(p);
		direct &= FillCommands.directAllowed(mc, cur, bi);
		if (!direct && !Reach.canReach(mc.player, p)) return CompletableFuture.completedFuture(tooFar(p));
		RuleGuard.Verdict v = a.kit.guard.canPlaceInto(mc.level, p);
		if (!v.allowed()) return CompletableFuture.completedFuture(ToolResult.error(v.code(), Kv.of().put("pos", Fmt.pos(p)), v.reason(), v.hint()));
		if (!cur.isAir() && !cur.canBeReplaced()) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT,
				Kv.of().put("pos", Fmt.pos(p)).put("block", RuleGuard.shortId(cur)), "position is occupied", "break_block first if it is yours or natural"));
		}
		if (direct) {
			BlockState desired = bi.getBlock().defaultBlockState();
			if (cur == desired) return CompletableFuture.completedFuture(ToolResult.ok(Kv.of("OK already").put("item", Inv.id(item)).put("pos", Fmt.pos(p))));
			return CompletableFuture.completedFuture(a.tasks.start(new CommandBlockTask(a.kit, mc.level, p, cur, desired), replace, null));
		}
		// 不貼箱子、工作台、門、按鈕這類方塊：沒蹲下右鍵會打開介面或切換方塊(跟 facing 共用判斷)
		Direction support = null;
		for (Direction d : Direction.values()) {
			if (Facing.canPlaceAgainst(mc.level, mc.level.getBlockState(p.relative(d)), p.relative(d))) {
				support = d;
				break;
			}
		}
		if (support == null) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(p)),
				"no adjacent solid, non-interactive block to place against", "place a supporting block first"));
		}
		if (a.kit.tracker.placementPending(p)) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.BUSY, Kv.of().put("pos", Fmt.pos(p)),
				"still confirming the previous placement here", "retry in a moment"));
		}
		int idx = Inv.findBestWithOffhand(mc.player, item, ItemMatcher.ANY);
		if (idx < 0) return CompletableFuture.completedFuture(missingItem(item, 0, 1));
		// 不是背景任務，但會搶快捷列和視角：照樣尊重進行中的任務和 replace
		ToolResult busy = a.tasks.claim("place_block", replace);
		if (busy != null) return CompletableFuture.completedFuture(busy);
		if ((idx >= 9 || idx == Inv.OFFHAND_SLOT) && mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
		if (!a.kit.hands.holdOrFromOffhand(mc, s -> s.is(item))) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)),
				"could not take the item into the hand"));
		}
		BlockPos against = p.relative(support);
		var menu = mc.player.containerMenu;
		long mark = a.kit.guard.blockMark();
		var r = Moves.useOn(mc, against, support.getOpposite());
		if (!r.consumesAction()) {
			var blocked = a.kit.guard.blockedAfter(mark);
			if (blocked != null) return CompletableFuture.completedFuture(ToolResult.error(blocked.code(), Kv.of().put("pos", Fmt.pos(p)), blocked.reason(), blocked.hint()));
			if (PlaceBlock.entityBlocksPlacement(mc, p, bi.getBlock().defaultBlockState())) {
				return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(p)),
					"position is blocked by your body or another entity", "step back one block and retry"));
			}
			// 原版照放的人面向的水平方向決定床頭朝哪(BlockPlaceContext.getHorizontalDirection)；剛才那一下就是看著這個方向點的
			BlockState def = bi.getBlock().defaultBlockState();
			Direction dir = def.hasProperty(BlockStateProperties.HORIZONTAL_FACING) ? mc.player.getDirection() : null;
			ToolResult otherHalf = otherHalfBlocked(Kv.of().put("pos", Fmt.pos(p)), def, dir, p, mc.level::getBlockState, null);
			if (otherHalf != null) return CompletableFuture.completedFuture(otherHalf);
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(p))
				.put("against", Fmt.pos(against)), "could not place (that face does not accept it)"));
		}
		BlockState predicted = mc.level.getBlockState(p);
		Block expected = predicted != cur && !predicted.isAir() ? predicted.getBlock() : bi.getBlock();
		BlockState expectedState = expected.defaultBlockState();
		var call = ToolRegistry.currentCall();
		return a.kit.tracker.confirmPlacement(mc.level, p, expected).thenApply(confirm -> {
			BlockState state = confirm.state();
			Kv at = Kv.of().put("item", Inv.id(item)).put("pos", Fmt.pos(p));
			if (state != null && state.is(expected)) return ToolResult.ok(Kv.of("OK placed").add(at).put("state", RuleGuard.shortId(state)));
			// 若右鍵意外打開了貼放面的容器介面，伺服器不會送出目標格更新(state 會是 null)，須在 TIMEOUT 前先檢查並關閉
			LocalPlayer player = mc.player;
			if (player != null && player.containerMenu != menu) {
				if (call != null) call.addNote(confirm.logNote("opened_container", expectedState));
				mc.execute(() -> {
					if (mc.player == player && player.containerMenu != player.inventoryMenu) player.closeContainer();
				});
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("opened", Fmt.pos(against)),
					"right-click opened the block it was placed against", "pick a position next to a non-interactive block");
			}
			if (state == null) {
				if (call != null) call.addNote(confirm.logNote(null, expectedState));
				return ToolResult.error(ErrorCode.TIMEOUT, at, "no server confirmation for the placement", "inspect_area to check");
			}
			if (call != null) call.addNote(confirm.logNote("mismatch", expectedState));
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("now", RuleGuard.shortId(state)), "block was not placed");
		});
	}

	/** place_block 指定 facing/half/sneak：創造模式能用指令時直接寫進狀態，否則模擬鄰格與點擊高度。 */
	private static ToolResult placeStructured(ToolHost a, Minecraft mc, BlockPos p, Item item, Direction facing, String half, boolean sneak, boolean replace) {
		Kv at = Kv.of().put("item", Inv.id(item)).put("pos", Fmt.pos(p))
			.put("facing", facing == null ? null : facing.getSerializedName())
			.put("half", half)
			.putIf(sneak, "sneak", true);
		if (!(item instanceof BlockItem bi)) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "not a block item");
		BlockState def = bi.getBlock().defaultBlockState();
		if (facing != null && Facing.of(def) == null && !(bi instanceof net.minecraft.world.item.StandingAndWallBlockItem)) {
			return noFacing(at, def);
		}
		if (half != null && !Facing.hasHalf(def)) return noHalf(at, def);
		if (!AreaInspection.validTarget(mc.level, p)) return invalidBlockTarget(p);
		BlockState cur = mc.level.getBlockState(p);
		RuleGuard.Verdict v = a.kit.guard.canPlaceInto(mc.level, p);
		if (!v.allowed()) return ToolResult.error(v.code(), at, v.reason(), v.hint());
		if (!cur.isAir() && !cur.canBeReplaced()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(cur)), "position is occupied",
				"break_block first if it is yours or natural");
		}
		boolean direct = bi.getClass() == BlockItem.class
			&& RuleGuard.companionCell(def, BlockPos.ZERO) == null
			&& FillCommands.available(mc) && FillCommands.directAllowed(mc, cur, bi);
		if (direct) {
			BlockState desired = def;
			if (facing != null) {
				desired = Facing.apply(desired, facing);
				if (desired == null) {
					return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(def)).put("possible", Facing.possible(def)),
						"this block cannot face " + facing.getSerializedName(), "pick one of possible");
				}
			}
			if (half != null) {
				desired = Facing.applyHalf(desired, half);
				if (desired == null) {
					return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(def)).put("possible", "bottom,top"),
						"this block cannot have half=" + half, "pick bottom or top");
				}
			}
			if (cur == desired) return ToolResult.ok(Kv.of("OK already").add(at));
			return a.tasks.start(new CommandBlockTask(a.kit, mc.level, p, cur, desired), replace, null);
		}
		if (!Reach.canReach(mc.player, p)) return tooFar(p);
		if (a.kit.tracker.placementPending(p)) {
			return ToolResult.error(ErrorCode.BUSY, at, "still confirming the previous placement here", "retry in a moment");
		}
		if (Inv.countWithOffhand(mc.player, item) == 0) return missingItem(item, 0, 1);
		return switch (Facing.solve(mc.level, mc.player, p, bi, facing, half, sneak)) {
			case Facing.Found f -> a.tasks.start(new PlaceTask(a.kit, mc.level, p, item, facing, half, sneak, f.plan()), replace,
				Kv.of().put("against", Fmt.pos(f.plan().hit().getBlockPos())).put("click", f.plan().hit().getDirection().getSerializedName()).toString());
			case Facing.NoFacing _ -> noFacing(at, def);
			case Facing.NoHalf _ -> noHalf(at, def);
			case Facing.NoWay w -> {
				ToolResult otherHalf = facing == null ? null : otherHalfBlocked(at, def, facing, p, mc.level::getBlockState, w.possible());
				yield otherHalf != null ? otherHalf : ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.putIf(!w.possible().isEmpty(), "possible", w.possible()),
					facing != null || half != null ? "no adjacent face here can give that placement state"
						: "no adjacent block face here can accept this block",
					sneak ? "place a supporting block on the needed side, or pick another state"
						: "use sneak=true for interactive neighbors, or place a supporting block first");
			}
		};
	}

	/**
	 * 床、門這類雙格方塊朝 {@code facing} 放時另一半那格被佔住：原版 {@code getStateForPlacement} 直接回 null
	 * (26.3 javap：{@code AbstractBedBlock} 看 {@code clickedPos.relative(水平朝向)}、{@code DoorBlock} 看 {@code above()}，
	 * 都要 {@code canBeReplaced})，從哪一面點都放不下。回傳說出是哪一格的錯誤；不是這個原因回 null。
	 * {@code facing} 為 null 表示照方塊預設狀態。
	 */
	static ToolResult otherHalfBlocked(Kv at, BlockState def, Direction facing, BlockPos p,
									   java.util.function.Function<BlockPos, BlockState> world, String possible) {
		BlockState want = facing == null ? def : Facing.apply(def, facing);
		BlockPos other = want == null ? null : RuleGuard.companionCell(want, p);
		if (other == null) return null;
		BlockState there = world.apply(other);
		if (there.isAir() || there.canBeReplaced()) return null;
		boolean alternatives = possible != null && !possible.isEmpty();
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("other_half", Fmt.pos(other)).put("occupied_by", RuleGuard.shortId(there))
				.putIf(alternatives, "possible", possible),
			"the other half of this block would go at " + Fmt.pos(other) + ", which is occupied",
			alternatives ? "pick one of possible, or clear that cell first" : "clear that cell first, or place it facing another way");
	}

	private static ToolResult noFacing(Kv at, BlockState st) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(st)), "this block has no facing property",
			"omit facing");
	}

	private static ToolResult noHalf(Kv at, BlockState st) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(st)), "this block has no half property",
			"omit half");
	}


	/** eat：未指定 item 照 {@link blockagent.core.Survival#pickFood} 挑(SPEC §7.2)；指定 item 支援所有帶 CONSUMABLE 的食物與飲品。 */
	private static ToolResult startEat(ToolHost a, Minecraft mc, Item item, ItemMatcher matcher, boolean replace) {
		LocalPlayer p = mc.player;
		Item chosenItem = item;
		ItemStack chosenStack = ItemStack.EMPTY;
		if (chosenItem == null) {
			List<blockagent.core.Survival.Food> foods = new ArrayList<>();
			List<ItemStack> stacks = new ArrayList<>();
			boolean anyFood = false;
			for (int i = 0; i < Inv.MAIN_SIZE + 1; i++) {
				ItemStack s = i < Inv.MAIN_SIZE ? p.getInventory().getItem(i) : p.getOffhandItem();
				var f = SurvivalScan.food(s);
				if (f == null || (!matcher.isAny() && !matcher.matches(Inv.infoOf(s)))) continue;
				foods.add(f);
				stacks.add(s);
				anyFood |= s.has(DataComponents.FOOD) && !blockagent.core.Survival.BAD_FOOD.contains(f.id());
			}
			var pick = blockagent.core.Survival.pickFood(foods, SurvivalScan.hp(p), SurvivalScan.stopHp(mc),
				p.getFoodData().getFoodLevel(), SurvivalScan.status(p));
			if (pick == null) {
				Kv kv = Kv.of().putIf(!matcher.isAny(), "match", matcher.raw());
				if (anyFood) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, kv, "cannot consume right now (food bar is full)");
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, kv, "no food in inventory", "hunt, fish, or harvest crops");
			}
			chosenStack = stacks.get(foods.indexOf(pick));
			chosenItem = chosenStack.getItem();
		} else {
			int idx = Inv.findBestWithOffhand(p, chosenItem, matcher);
			if (idx < 0) return missingItem(chosenItem, 0, 1, matcher);
			chosenStack = Inv.stackAt(p, idx);
		}
		Consumable consumable = chosenStack.get(DataComponents.CONSUMABLE);
		if (consumable == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(chosenItem)), "not a consumable item");
		}
		if (!consumable.canConsume(p, chosenStack)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(chosenItem)),
				"cannot consume right now (food bar is full)");
		}
		return a.tasks.start(new EatTask(a.kit, chosenItem, matcher, consumable), replace, null);
	}

	/**
	 * 目的地被怪物圍住(在遠程怪射程或近戰怪 8 格內)：尋路會盡量繞開，但目的地本身繞不開，先告訴 AI。
	 */
	static void warnHostileDestination(ToolHost a, Minecraft mc, int x, Integer y, int z) {
		String near = a.kit.danger.nearDestination(mc, x, y, z, a.kit.tick());
		if (near.isEmpty()) return;
		a.kit.events.add("destination_hostile", blockagent.core.Event.Level.PROMPT, Kv.of().put("target", x + "," + (y == null ? "~" : y) + "," + z)
			.put("hostiles", near).toString());
	}

	static ToolResult unequip(Minecraft mc, String slot) {
		EquipmentSlot target = switch (slot) {
			case "offhand" -> EquipmentSlot.OFFHAND;
			case "head" -> EquipmentSlot.HEAD;
			case "chest" -> EquipmentSlot.CHEST;
			case "legs" -> EquipmentSlot.LEGS;
			case "feet" -> EquipmentSlot.FEET;
			default -> null;
		};
		if (target == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("slot", slot),
				"item=none requires slot=offhand, head, chest, legs or feet");
		}
		LocalPlayer p = mc.player;
		ItemStack cur = p.getItemBySlot(target);
		if (cur.isEmpty()) return ToolResult.ok(Kv.of("OK already_empty").put("slot", slot));
		if (Inv.freeSlots(p) == 0) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0).put("slot", slot),
				"main inventory is full", "drop or store an item first");
		}
		String removed = Inv.id(cur);
		if (!Inv.unequip(mc, target)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("slot", slot), "could not unequip item");
		}
		return ToolResult.ok(Kv.of("OK unequipped").put("item", removed).put("slot", slot));
	}

	static ToolResult equip(Hands hands, Minecraft mc, Item item, String slot, ItemMatcher matcher) {
		LocalPlayer p = mc.player;
		EquipmentSlot target = switch (slot) {
			case "mainhand" -> EquipmentSlot.MAINHAND;
			case "offhand" -> EquipmentSlot.OFFHAND;
			case "armor" -> {
				var eq = new ItemStack(item).get(DataComponents.EQUIPPABLE);
				yield eq == null || eq.slot() == EquipmentSlot.MAINHAND || eq.slot() == EquipmentSlot.OFFHAND ? null : eq.slot();
			}
			case "head" -> EquipmentSlot.HEAD;
			case "chest" -> EquipmentSlot.CHEST;
			case "legs" -> EquipmentSlot.LEGS;
			case "feet" -> EquipmentSlot.FEET;
			default -> null;
		};
		Kv what = Kv.of().put("item", Inv.id(item)).put("slot", slot).putIf(!matcher.isAny(), "match", matcher.raw());
		if (target == null) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, what, "slot=armor needs a wearable item");
		if (target.getType() == EquipmentSlot.Type.HUMANOID_ARMOR) {
			var eq = new ItemStack(item).get(DataComponents.EQUIPPABLE);
			if (eq == null || eq.slot() != target) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, what, "item cannot be worn in slot=" + slot);
			}
		}
		ItemStack equipped = p.getItemBySlot(target);
		boolean alreadyMatches = Inv.matches(equipped, item, matcher);
		int bestIdx = target == EquipmentSlot.OFFHAND
			? Inv.findBest(p, item, matcher)
			: Inv.findBestWithOffhand(p, item, matcher);
		boolean betterInInv = bestIdx >= 0 && alreadyMatches && matcher.durPref() != ItemMatcher.DurPref.NONE
			&& matcher.comparePreference(Inv.infoOf(Inv.stackAt(p, bestIdx)), Inv.infoOf(equipped)) < 0;
		if (!alreadyMatches || betterInInv) {
			if (bestIdx < 0) return missingItem(item, 0, 1, matcher);
			if (bestIdx == Inv.OFFHAND_SLOT) {
				if (p.containerMenu != p.inventoryMenu) p.closeContainer();
				if (target == EquipmentSlot.MAINHAND) {
					hands.swapOffhand(mc, p.getInventory().getSelectedSlot());
				} else {
					if (!hands.emptyOffhand(mc, s -> false)) {
						return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
							"item is in the offhand and the main inventory is full");
					}
					int idx = Inv.findBest(p, item, matcher);
					if (idx >= 0) Inv.wear(mc, idx);
				}
			} else {
				if ((target != EquipmentSlot.MAINHAND || bestIdx >= 9) && p.containerMenu != p.inventoryMenu) p.closeContainer();
				switch (target) {
					case MAINHAND -> hands.holdSlot(mc, bestIdx);
					case OFFHAND -> hands.swapOffhand(mc, bestIdx);
					default -> Inv.wear(mc, bestIdx);
				}
			}
		}
		if (!Inv.matches(p.getItemBySlot(target), item, matcher)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, what.put("now", Inv.id(p.getItemBySlot(target))), "item was not equipped");
		}
		return ToolResult.ok(Kv.of("OK equipped").add(what));
	}

	static ToolResult attack(ToolHost a, Minecraft mc, String target, boolean replace) {
		LocalPlayer p = mc.player;
		Entity e = resolveEntity(mc, target, 16, x -> x instanceof LivingEntity || x instanceof EndCrystal);
		if (e == null || !e.isAlive()) return entityNotFound(target, 16);
		Kv who = Kv.of().put("target", Fmt.entityId(e)).put("id", e.getId());
		if (e instanceof EndCrystal crystal) return CrystalTask.begin(a.kit, a.tasks, mc, crystal, who, replace);
		RuleGuard.Verdict v = a.kit.guard.canAttack(e);
		if (!v.allowed()) return ToolResult.error(v.code(), who, v.reason(), v.hint());
		if (!p.isWithinEntityInteractionRange(e, 0)) {
			return ToolResult.error(ErrorCode.PATH_BLOCKED, who.put("dist", Math.round(e.distanceTo(p))), "out of reach",
				"hunt it, or goto closer first");
		}
		ToolResult busy = a.tasks.claim("attack", replace);
		if (busy != null) return busy;
		Moves.lookAt(p, e.getBoundingBox().getCenter());
		a.kit.attack.strike(mc, e, ActionLog.Source.ai);
		return ToolResult.ok(Kv.of("OK hit").add(who).put("hp_left", e instanceof LivingEntity le ? Math.round(le.getHealth()) : null));
	}

}
