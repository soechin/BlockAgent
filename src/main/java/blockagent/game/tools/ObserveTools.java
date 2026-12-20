package blockagent.game.tools;


import blockagent.game.scan.BlockScan;
import blockagent.game.Advancements;
import blockagent.game.ClientThread;
import blockagent.game.Fmt;
import blockagent.game.scan.AreaInspection;
import blockagent.game.scan.Observation;
import blockagent.game.world.RuleGuard;
import blockagent.core.AdvancementBook;
import blockagent.core.ChatPolicy;
import blockagent.game.reflex.Reflexes;
import blockagent.mcp.Args;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry.Hints;
import blockagent.core.result.ToolResult;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static blockagent.game.tools.Tools.*;

/** 觀察、叫醒、發言、記憶、計畫與反射開關工具。 */
final class ObserveTools {
	private ObserveTools() {
	}

	static List<ToolDef> defs(ToolHost a) {
		return List.of(
			getSelfTool(a),
			getSurroundingsTool(a),
			inspectAreaTool(a),
			findBlocksTool(a),
			getPlayersTool(a),
			getAdvancementsTool(),
			getChatTool(a),
			getTaskTool(a),
			waitEventsTool(a),
			sayTool(a),
			memoryReadTool(a),
			memoryWriteTool(a),
			memoryDeleteTool(a),
			planTool(a),
			listReflexesTool(a),
			setReflexTool(a));
	}

	// ===== 觀察 =====
	private static ToolDef getSelfTool(ToolHost a) {
		return ToolDef.of("get_self", "Own status: pos, dimension, biome, facing, game mode, hp/food/air/xp, effects, held items "
				+ "(durability, enchantments, potion), armor, inventory, task, session, reflexes, time.",
			Hints.READ, Schema.object().build(), args -> observe(mc -> ToolResult.ok(a.kit.observation.self(mc))));
	}

	private static ToolDef getSurroundingsTool(ToolHost a) {
		return ToolDef.of("get_surroundings", "Nearby summary: ground, light, terrain, biome directions, time, weather, notable blocks "
				+ "with owner (incl. written signs), item frames, mobs per species (nearest id; villager jobs), vehicles, dropped items.",
			Hints.READ, Schema.object().integer("radius", "Blocks within this distance; mobs, items, vehicles and frames within a box "
					+ "reaching this far along each axis, so a corner one's dist can be up to 1.7x radius", false).range(4, 48).def(16)
				.bool("detail", "List more entries", false).def(false).build(),
			args -> {
				Args g = new Args(args);
				int r = g.integer("radius", 16, 4, 48);
				boolean d = g.bool("detail", false);
				return observe(mc -> ToolResult.ok(a.kit.observation.surroundings(mc, r, d)));
			});
	}

	private static ToolDef inspectAreaTool(ToolHost a) {
		return ToolDef.of("inspect_area", "Read a box of blocks in the current dimension: per-block pos, state, owner (and sign text), "
				+ "or a summary of block counts. Unloaded cells are marked.",
			Hints.READ, area(Schema.object())
				.enumString("mode", "auto: per-block when small or filtered", false, "auto", "summary", "blocks").def("auto")
				.string("type", "Only this block id", false)
				.integer("offset", "Per-block page start", false).range(0, AreaInspection.MAX_VOLUME).def(0)
				.integer("limit", null, false).range(1, AreaInspection.MAX_LIMIT).def(AreaInspection.PAGE_SIZE).build(),
			args -> {
				Args g = new Args(args);
				var region = AreaInspection.Region.between(corner(g, "from"), corner(g, "to"));
				int volume = region.volume();
				Block filter = g.has("type") ? parseBlock(g.str("type")) : null;
				boolean details = switch (g.str("mode", "auto")) {
					case "auto" -> volume <= AreaInspection.PAGE_SIZE || filter != null || g.has("offset") || g.has("limit");
					case "summary" -> false;
					case "blocks" -> true;
					default -> throw new Args.BadArgument("mode must be auto, summary or blocks");
				};
				int offset = g.integer("offset", 0, 0, AreaInspection.MAX_VOLUME);
				int limit = g.integer("limit", AreaInspection.PAGE_SIZE, 1, AreaInspection.MAX_LIMIT);
				return observe(mc -> AreaInspection.inspect(mc.level, a.kit.observation, region, details, filter, offset, limit));
			});
	}

	private static ToolDef findBlocksTool(ToolHost a) {
		return ToolDef.of("find_blocks", "Find the nearest blocks of given types in loaded chunks, with owner.",
			Hints.READ, Schema.object().string("type", "Block id or group (log, bed, door, stairs, slab, fence, trapdoor, plank, wool, crop, sapling, iron_ore incl. deepslate, "
				+ "end_city = purpur, end stone bricks, end rods); comma-separate up to 8", true)
				.integer("radius", null, false).range(4, 96).def(48).integer("max", "Per type", false).range(1, 50).def(10)
				.integer("min_y", "Minimum Y (inclusive)", false).integer("max_y", "Maximum Y (inclusive)", false)
				.bool("source_only", "Only fluid source blocks", false).def(false).build(),
			args -> {
				Args g = new Args(args);
				List<String> types = parseTypeList(g.str("type"), "type");
				Map<String, List<Block>> groups = new LinkedHashMap<>();
				for (String s : types) groups.put(s, parseBlockGroup(s));
				int r = g.integer("radius", 48, 4, 96), max = g.integer("max", 10, 1, 50);
				int minY = g.integer("min_y", Integer.MIN_VALUE), maxY = g.integer("max_y", Integer.MAX_VALUE);
				if (minY > maxY) throw new Args.BadArgument("min_y must be <= max_y");
				boolean sourceOnly = g.bool("source_only", false);
				return observe(mc -> findBlocks(a, mc, groups, r, max, minY, maxY, sourceOnly));
			});
	}

	private static ToolDef getPlayersTool(ToolHost a) {
		return ToolDef.of("get_players", "Other players in tracking range: pos, direction, held item, armor, recent activity (guessed).",
			Hints.READ, Schema.object().build(), args -> observe(mc -> ToolResult.ok(a.kit.observation.players(mc))));
	}

	private static ToolDef getAdvancementsTool() {
		return ToolDef.of("get_advancements", "Your advancements as the game shows them (like the advancement screen): done/visible per tab and "
				+ "the open ones with their description; open ones with several criteria list the missing ones. Hidden ones and ones "
				+ "deeper in a tab appear as you progress. When truncated, repeat with the same tab/status and offset=next_offset.",
			Hints.READ, Schema.object()
				.enumString("tab", "Only this tab", false, AdvancementBook.VANILLA_TABS.toArray(String[]::new))
				.enumString("status", "open: not done yet; done: ids only", false, "open", "done", "all").def("open")
				.integer("offset", "Next offset from a truncated response", false).range(0, Integer.MAX_VALUE).def(0).build(),
			args -> {
				Args g = new Args(args);
				String tab = g.has("tab") ? g.str("tab") : null;
				if (tab != null && !AdvancementBook.VANILLA_TABS.contains(tab)) {
					throw new Args.BadArgument("tab must be one of " + String.join(", ", AdvancementBook.VANILLA_TABS));
				}
				var status = switch (g.str("status", "open")) {
					case "open" -> AdvancementBook.Status.OPEN;
					case "done" -> AdvancementBook.Status.DONE;
					case "all" -> AdvancementBook.Status.ALL;
					default -> throw new Args.BadArgument("status must be open, done or all");
				};
				int offset = g.integer("offset", 0, 0, Integer.MAX_VALUE);
				return observe(mc -> ToolResult.ok(AdvancementBook.render(Advancements.read(mc), tab, status, Observation.MAX_CHARS, offset)));
			});
	}

	private static ToolDef getChatTool(ToolHost a) {
		return ToolDef.of("get_chat", "Recent public chat, verbatim (private messages never appear).",
			Hints.READ, Schema.object().integer("count", null, false).range(1, 100).def(20).build(),
			args -> {
				int n = new Args(args).integer("count", 20, 1, 100);
				var lines = a.chat.recent(n);
				if (lines.isEmpty()) return ToolResult.ok("chat=none");
				StringBuilder sb = new StringBuilder();
				for (var l : lines) {
					if (!sb.isEmpty()) sb.append('\n');
					sb.append("- ").append(l.time()).append(' ').append(l.sender()).append('=').append(Kv.quote(l.text()));
				}
				return ToolResult.ok(sb.toString());
			});
	}

	private static ToolDef getTaskTool(ToolHost a) {
		return ToolDef.of("get_task", "Current background task and progress, or the latest result if idle. Pass task_id to look up a specific task.",
			Hints.READ, Schema.object().integer("task_id", "Background task id from the start or wait response", false).build(), args -> {
				Args g = new Args(args);
				long id = g.has("task_id") ? g.positiveLong("task_id") : 0;
				return ClientThread.call(() -> {
					var task = a.tasks.current();
					if (task != null && (id == 0 || task.id() == id)) {
						return ToolResult.ok(Kv.of().put("task", task.name()).put("task_id", task.id()).raw(task.progress()).toString());
					}
					var result = a.tasks.result(id);
					if (id == 0) return ToolResult.ok(result == null ? "task=none" : "task=none\n" + result.line());
					return result == null
						? ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("task_id", id), "no result in this session")
						: ToolResult.ok(result.line());
				});
			});
	}

	// ===== 叫醒 =====
	private static ToolDef waitEventsTool(ToolHost a) {
		return ToolDef.of("wait_events", "Wait for game events (long poll). task_only=true returns as soon as the current task ends; "
				+ "progress events do not wake it. With no task or reflex running it waits at most " + IDLE_MAX_WAIT_SEC
				+ "s whatever max_wait_sec asks (a shortened wait shows max_wait_sec=" + IDLE_MAX_WAIT_SEC + ").",
			Hints.READ, Schema.object().integer("max_wait_sec", null, false).range(1, 120).def(30)
				.bool("task_only", null, false).def(false).build(),
			args -> {
				Args g = new Args(args);
				int requested = g.integer("max_wait_sec", 30, 1, 120);
				boolean taskOnly = g.bool("task_only", false);
				if (a.session.state() == blockagent.core.Session.State.ENDED && a.kit.events.size() == 0) {
					return ToolResult.error(ErrorCode.SESSION_ENDED, "session ended", "end your turn");
				}
				boolean running = a.session.state() == blockagent.core.Session.State.RUNNING;
				boolean hasTask = a.tasks.current() != null;
				boolean hasReflex = a.reflexes.active() != null;
				int sec = effectiveWaitSec(requested, running, hasTask, hasReflex);
				return ToolResult.ok(idleCapped(awaitTask(a, "wait_events", "wait_events", sec, taskOnly, 0), sec, requested));
			});
	}

	// ===== 發言(S6) =====
	private static ToolDef sayTool(ToolHost a) {
		return ToolDef.of("say", "Say something in game chat ([AI] prefix is added). Must not start with /. Rate-limited.",
			Hints.CHAT, Schema.object().string("text", "Message, in the language the players use", true).build(),
			args -> {
				String text = new Args(args).str("text");
				return act(a, mc -> {
					ChatPolicy.Rejected rej = a.chat.say(text);
					if (rej == null) return ToolResult.ok("OK said");
					return ToolResult.error(ErrorCode.valueOf(rej.code()), rej.reason());
				});
			});
	}

	// ===== 記憶 =====
	private static ToolDef memoryReadTool(ToolHost a) {
		return ToolDef.of("memory_read", "Read this world's memory.", Hints.READ, Schema.object().build(),
			args -> {
				if (!a.memory.loaded()) return notInWorld();
				var all = a.memory.all();
				if (all.isEmpty()) return ToolResult.ok("memory=none");
				StringBuilder sb = new StringBuilder();
				all.forEach((k, v) -> sb.append(sb.isEmpty() ? "" : "\n").append("- ").append(k).append('=').append(Kv.quote(v)));
				var legacy = a.memory.legacyKeys();
				if (!legacy.isEmpty()) {
					sb.append('\n').append(Kv.of().put("legacy_keys", String.join(",", legacy))
						.quoted("hint", "merge what still fits into the allowed keys, then memory_delete these"));
				}
				return ToolResult.ok(sb.toString());
			});
	}

	private static ToolDef memoryWriteTool(ToolHost a) {
		return ToolDef.of("memory_write", "Write one memory entry; the same key overwrites, so write the whole entry. Only these keys: "
				+ "user_prefs (standing requests, habits and long-term goals the user gave), places or places_<area> (lasting coordinates: home, bed, "
				+ "what each chest holds, portals with their dim, mine entrances, farms, villages, structures, spawners; skip one-off ore veins and field-dropped tables/furnaces), "
				+ "blueprints (saved ids and origins from build_house/build_blueprint only), agreements (deals with other players, things the user said "
				+ "to leave alone), world_rules (this world's gamerules or server rules such as keepInventory; not general survival tips). "
				+ "Skip live state (gear, inventory, block states, todos) and overwrite stale entries when things change. Value up to 500 chars, total up to 16 KB.",
			Hints.IDEMPOTENT, Schema.object().string("key", "user_prefs, places, places_<area>, blueprints, agreements or world_rules", true)
				.string("value", null, true).build(),
			args -> {
				Args g = new Args(args);
				String key = g.str("key");
				try {
					String err = a.memory.put(key, g.str("value"));
					return err == null ? ToolResult.ok(Kv.of("OK saved").put("key", key))
						: ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("key", key), err);
				} catch (IOException e) {
					return memorySaveError(key, e);
				}
			});
	}

	private static ToolDef memoryDeleteTool(ToolHost a) {
		return ToolDef.of("memory_delete", "Delete one memory entry.", new Hints(false, true, true, false),
			Schema.object().string("key", null, true).build(),
			args -> {
				String k = new Args(args).str("key");
				try {
					return a.memory.delete(k) ? ToolResult.ok(Kv.of("OK deleted").put("key", k))
						: ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("key", k), "no such memory entry", "memory_read to list keys");
				} catch (IOException e) {
					return memorySaveError(k, e);
				}
			});
	}

	// ===== 計畫 =====
	private static ToolDef planTool(ToolHost a) {
		return ToolDef.of("plan", "Your current plan (kept by the mod; a fresh result from request_plan replaces it). "
				+ "Task results and idle reminders show the current step as plan_step=n/m. "
				+ "show (default); done = the current step is complete, move to the next; set = write or adjust a short-term/local plan yourself "
				+ "(replaces it); clear.",
			new Hints(false, false, false, false),
			Schema.object().enumString("action", null, false, "show", "done", "set", "clear").def("show")
				.string("goal", "For set: overall goal", false)
				.string("steps", "For set: 1 to 8 steps in order, one per line", false)
				.build(),
			args -> {
				Args g = new Args(args);
				String action = g.str("action", "show");
				if (!a.memory.loaded()) return notInWorld();
				switch (action) {
					case "show" -> {
						return ToolResult.ok(a.plan.render());
					}
					case "done" -> {
						int n;
						boolean empty;
						String next = null, suffix = "";
						synchronized (a.plan) {
							if (!a.memory.loaded()) return notInWorld();
							n = a.plan.done();
							empty = a.plan.isEmpty();
							if (n != 0) {
								a.planChanged.run();
								next = a.plan.current();
								suffix = a.planSuffix.get();
							}
						}
						if (n == 0) {
							return ToolResult.error(ErrorCode.NOT_FOUND, empty ? "there is no plan" : "the plan is already finished",
								"request_plan, or plan(action=set) to write one");
						}
						return ToolResult.ok(next != null ? Kv.of("OK step_done").put("step", n) + suffix
							: Kv.of("OK plan_finished").put("step", n) + " | hint=set a local follow-up with plan(action=set), or pick the next milestone (request_plan without goal if available)");
					}
					case "set" -> {
						if (!g.has("goal") || !g.has("steps")) throw new Args.BadArgument("set needs goal and steps");
						List<String> steps = java.util.Arrays.asList(g.str("steps").split("\\R"));
						String suffix;
						synchronized (a.plan) {
							if (!a.memory.loaded()) return notInWorld();
							String err = a.plan.set(g.str("goal"), "", steps, "ai");
							if (err != null) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, err);
							a.planChanged.run();
							suffix = a.planSuffix.get();
						}
						return ToolResult.ok(Kv.of("OK plan_set") + suffix);
					}
					case "clear" -> {
						synchronized (a.plan) {
							if (!a.memory.loaded()) return notInWorld();
							a.plan.clear();
							a.planChanged.run();
						}
						return ToolResult.ok("OK plan_cleared");
					}
					default -> throw new Args.BadArgument("action must be show, done, set or clear");
				}
			});
	}

	// ===== 反射開關 =====
	private static ToolDef listReflexesTool(ToolHost a) {
		return ToolDef.of("list_reflexes", "List reflexes and whether each is on.", Hints.READ, Schema.object().build(),
			args -> {
				Kv kv = Kv.of();
				List<String> locked = new ArrayList<>();
				a.reflexes.states().forEach((k, v) -> {
					kv.put(k.id(), v ? "on" : "off");
					if (a.reflexes.isLocked(k)) locked.add(k.id());
				});
				if (!locked.isEmpty()) kv.put("locked_on_by_user", String.join(",", locked));
				return ToolResult.ok(kv);
			});
	}

	private static ToolDef setReflexTool(ToolHost a) {
		return ToolDef.of("set_reflex", "Turn one reflex on or off (all reset to on in a new session). eat eats whenever food is at "
				+ blockagent.core.combat.Posture.HUNGRY_FOOD + " or below (also on low health or poison) and no hostile is close, "
				+ "picking the most nourishing safe food you carry, raw meat included; turn it off to keep raw food for cooking.",
			Hints.IDEMPOTENT,
			Schema.object().enumString("name", null, true,
					java.util.Arrays.stream(Reflexes.Kind.values()).map(Reflexes.Kind::id).toArray(String[]::new))
				.bool("enabled", null, true).build(),
			args -> {
				Args g = new Args(args);
				Reflexes.Kind k = Reflexes.Kind.byId(g.str("name"));
				if (k == null) throw new Args.BadArgument("unknown reflex: " + g.str("name"));
				boolean on = g.bool("enabled", true);
				// 關掉正在執行的反射會放開按鍵、停下 Baritone、恢復任務，要在 client thread 做(C3)
				String err = ClientThread.call(() -> a.reflexes.set(k, on));
				if (err != null) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("name", k.id()), err, "");
				return ToolResult.ok(Kv.of("OK reflex").put("name", k.id()).put("enabled", on));
			});
	}

	private static ToolResult memorySaveError(String key, IOException e) {
		org.slf4j.LoggerFactory.getLogger("blockagent").warn("寫入記憶失敗：{}", e.toString());
		return ToolResult.error(ErrorCode.INTERNAL, Kv.of().put("key", key), "could not save the world's memory",
			"check the game log and retry after fixing storage");
	}

	private static ToolResult findBlocks(ToolHost a, Minecraft mc, Map<String, List<Block>> groups, int r, int max, int minY, int maxY, boolean sourceOnly) {
		List<String> missing = new ArrayList<>();
		StringBuilder sb = new StringBuilder();
		Vec3 me = mc.player.position();
		for (var en : groups.entrySet()) {
			List<BlockPos> found = BlockScan.scan(mc, en.getValue(), r, max, minY, maxY, sourceOnly ? p -> mc.level.getFluidState(p).isSource() : null);
			if (found.isEmpty()) {
				missing.add(en.getKey());
				continue;
			}
			if (!sb.isEmpty()) sb.append('\n');
			sb.append(Kv.of().put("type", en.getKey()).put("found", found.size()));
			for (BlockPos p : found) {
				BlockState st = mc.level.getBlockState(p);
				sb.append("\n- ").append(Fmt.rel(Kv.of(RuleGuard.shortId(st)).put("pos", Fmt.pos(p)), me, Vec3.atCenterOf(p))
					.put("owner", a.kit.guard.ownerLabel(p, st)));
			}
		}
		if (sb.isEmpty()) {
			if (mc.level.dimension().equals(Level.NETHER)
				&& (groups.containsKey("nether_bricks") || groups.containsKey("spawner"))) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("type", String.join(",", missing)).put("radius", r),
					"none found in the spherical scan of loaded chunks", "change height or scan laterally; client chunk loading limits coverage");
			}
			if (minY == Integer.MIN_VALUE && maxY == Integer.MAX_VALUE && !sourceOnly) {
				List<Block> allBlocks = new ArrayList<>();
				groups.values().forEach(allBlocks::addAll);
				return notFoundBlocks(String.join(",", missing), r, allBlocks);
			}
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("type", String.join(",", missing)).put("radius", r)
				.putIf(minY != Integer.MIN_VALUE, "min_y", minY).putIf(maxY != Integer.MAX_VALUE, "max_y", maxY)
				.putIf(sourceOnly, "source_only", true), "none found in loaded chunks matching the filters");
		}
		if (!missing.isEmpty()) sb.append('\n').append(Kv.of().put("not_found", String.join(",", missing)).put("radius", r));
		return ToolResult.ok(sb.toString());
	}

}
