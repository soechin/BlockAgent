package blockagent.game.tools;


import blockagent.game.scan.Pens;
import blockagent.game.scan.PortalScan;
import blockagent.game.scan.Reach;
import blockagent.core.combat.RangedFacts;
import blockagent.game.scan.RangedItems;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.scan.AreaInspection;
import blockagent.game.world.BucketUse;
import blockagent.game.world.RuleGuard;
import blockagent.core.entity.BarterPolicy;
import blockagent.core.items.ItemMatcher;
import blockagent.game.tasks.move.DismountTask;
import blockagent.game.tasks.entity.HerdTask;
import blockagent.game.tasks.gather.FishTask;
import blockagent.game.tasks.move.FollowTask;
import blockagent.game.tasks.station.WriteBookTask;
import blockagent.game.tasks.station.WriteSignTask;
import blockagent.game.tasks.combat.EndPortalTask;
import blockagent.game.tasks.combat.EyeThrowTask;
import blockagent.game.tasks.combat.ShootTask;
import blockagent.game.tasks.entity.LivestockTask;
import blockagent.game.tasks.move.MountTask;
import blockagent.game.act.BucketAim;
import blockagent.game.act.Moves;
import blockagent.game.tasks.entity.BarterTask;
import blockagent.game.tasks.entity.TradeTask;
import blockagent.game.tasks.entity.UseEntityTask;
import blockagent.mcp.Args;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry.Hints;
import blockagent.core.result.ToolResult;
import blockagent.mixin.ClientLevelAccessor;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static blockagent.game.tools.Tools.*;

/** 玩家、生物、畜牧、載具、交易、傳送門、物品使用、書寫、射擊與釣魚工具。 */
final class EntityTools {
	private EntityTools() {
	}

	static List<ToolDef> defs(ToolHost a) {
		return List.of(
			followTool(a),
			useOnEntityTool(a),
			herdTool(a),
			livestockTool(a),
			mountTool(a),
			tradeTool(a),
			barterTool(a),
			portalTool(a),
			dismountTool(a),
			useItemTool(a),
			writeSignTool(a),
			writeBookTool(a),
			shootTool(a),
			fishTool(a));
	}

	// ===== 跟其他玩家、生物、載具互動 =====
	private static ToolDef followTool(ToolHost a) {
		return ToolDef.task("follow", "Follow a player at a distance until time is up, they vanish, stop, or pause. Only when you decide to.",
			Hints.ACTION, Schema.object().string("player", "Name as shown by get_players", true)
				.integer("distance", null, false).range(2, 8).def(3).integer("max_sec", null, false).range(5, 600).def(60),
			args -> {
				Args g = new Args(args);
				String name = g.str("player").strip();
				int dist = g.integer("distance", 3, 2, 8), sec = g.integer("max_sec", 60, 5, 600);
				return act(a, mc -> {
					if (FollowTask.findPlayer(mc, name) == null) {
						return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("player", name), "player not nearby", "get_players for names");
					}
					return a.tasks.start(new FollowTask(a.kit, name, dist, sec), g.bool("replace", false), null);
				});
			});
	}

	private static ToolDef useOnEntityTool(ToolHost a) {
		return ToolDef.task("use_on_entity", "Walk to a mob and right-click it holding an item: shear, breed, leash, milk... Omit item "
				+ "for an empty hand. State-changing use on players and tamed pets (anyone's, yours too) is blocked; villagers and "
				+ "wandering traders are only for trade. Shearing sheep or feeding breeding food to adults inside a fenced pen "
				+ "you are outside of is refused with the matching livestock call.",
			Hints.ACTION, Schema.object().string("target", "Entity id or type, e.g. sheep", true)
				.string("item", "e.g. shears, wheat", false),
			args -> {
				Args g = new Args(args);
				String target = g.strOrInt("target");
				Item item = g.has("item") ? parseItem(g.str("item")) : null;
				return act(a, mc -> {
					Entity e = resolveEntity(mc, target, 48, x -> x != mc.player);
					if (e == null || !e.isAlive()) return entityNotFound(target, 48);
					if (item != null && Inv.count(mc.player, item) == 0) return missingItem(item, 0, 1);
					var v = a.kit.guard.canInteract(e);
					if (!v.allowed()) return ToolResult.error(v.code(), Kv.of().put("target", target), v.reason(), v.hint());
					String livestock = livestockAction(e, item);
					ToolResult penned = livestock == null ? null : useLivestock(mc, e, livestock);
					if (penned != null) return penned;
					return a.tasks.start(new UseEntityTask(a.kit, e, item), g.bool("replace", false),
						Kv.of().put("target", Fmt.entityId(e)).put("id", e.getId()).toString());
				});
			});
	}

	private static ToolDef herdTool(ToolHost a) {
		return ToolDef.task("herd", "Bring nearby untamed animals of one type into a pen. method=food walks them in holding a food they "
				+ "follow (cows, mooshrooms, sheep, pigs, chickens, rabbits, horses, donkeys, mules, llamas); method=lead puts leads on "
				+ "them. You walk at their pace, enter through a fence gate on the pen edge, wait inside, let go (food put away, or "
				+ "leads untied and picked up), walk out and close the gate. tie=true (leads only) ties them to a fence post "
				+ "on the pen instead, and works without a gate. from/to = any block of the pen's inside at the animals' stan"
				+ "ding height (one is enough): a fenced pen of any shape is found from there, and walls or cliffs may close some sides; if nothing closes it, the from/to box itself is the pen. Reports brought, tied (with tie=true), and lost= reasons for those that did not make it. Pets and animals already led or tied are left alone.",
			Hints.ACTION, area(Schema.object()).string("target", "Animal type, e.g. sheep", true)
				.integer("count", null, false).range(1, HerdTask.MAX_COUNT).def(2)
				.enumString("method", "Default food when you carry one it follows, else lead", false, "food", "lead")
				.bool("tie", null, false).def(false),
			args -> {
				Args g = new Args(args);
				String type = norm(g.str("target"));
				var region = AreaInspection.Region.between(corner(g, "from"), corner(g, "to"));
				region.volume(); // 太大的區域會卡住 client thread
				int count = g.integer("count", 2, 1, HerdTask.MAX_COUNT);
				HerdTask.Method method = g.has("method") ? HerdTask.Method.valueOf(g.str("method").toUpperCase(java.util.Locale.ROOT)) : null;
				boolean tie = g.bool("tie", false);
				if (tie && method == HerdTask.Method.FOOD) throw new Args.BadArgument("tie=true needs method=lead");
				return act(a, mc -> herd(a, mc, type, region, count, tie ? HerdTask.Method.LEAD : method, tie, g.bool("replace", false)));
			});
	}

	private static ToolDef livestockTool(ToolHost a) {
		return ToolDef.task("livestock", "Work a batch of animals of one type inside a pen. action=cull kills adults for meat and leaves "
				+ "keep adults (default 2) and all babies; prefers an axe, and with a sword only jump-crits when other animals stand "
				+ "next to the target (no sweep). action=shear shears every sheep with wool (needs shears). action=breed feeds pairs of "
				+ "adults with their breeding food (cow, mooshroom, sheep, pig, chicken, rabbit, goat; count is in pairs). You put lure "
				+ "food away, enter through a fence gate on the pen edge and close it behind you, pick up each animal's drops inside "
				+ "the pen, then put food away, walk out and close the gate; started inside the pen, you stay inside. from/to = any block of the pen's inside at the ani"
				+ "mals' standing height (one is enough): a fenced pen of any shape is found from there, and walls or cliffs may close some sides; if nothing closes it, the from/to box itself is the pen. Reports killed, sheared or pairs, picked, adults_left, babies_left, "
				+ "escaped with escaped_animals (type@x,y,z of animals that left the pen; herd can bring them back), and drops_left for drops outside the pen or out of reach.",
			Hints.DESTRUCTIVE, area(Schema.object()).enumString("action", null, true, "cull", "shear", "breed")
				.string("target", "Animal type, e.g. cow; default sheep for shear", false)
				.integer("count", "Default 1 for cull, all with wool for shear, all possible pairs for breed", false).range(1, HerdTask.MAX_COUNT)
				.integer("keep", null, false).range(0, HerdTask.MAX_COUNT).def(blockagent.core.entity.LivestockPlan.DEFAULT_KEEP),
			args -> {
				Args g = new Args(args);
				var action = LivestockTask.Action.valueOf(g.str("action").toUpperCase(java.util.Locale.ROOT));
				String type = norm(g.has("target") ? g.str("target") : action == LivestockTask.Action.SHEAR ? "sheep" : "");
				var region = AreaInspection.Region.between(corner(g, "from"), corner(g, "to"));
				region.volume(); // 太大的區域會卡住 client thread
				Integer count = g.has("count") ? g.integer("count", 1, 1, HerdTask.MAX_COUNT) : null;
				int keep = g.integer("keep", blockagent.core.entity.LivestockPlan.DEFAULT_KEEP, 0, HerdTask.MAX_COUNT);
				return act(a, mc -> livestock(a, mc, action, type, region, count, keep, g.bool("replace", false)));
			});
	}

	private static ToolDef mountTool(ToolHost a) {
		return ToolDef.task("mount", "Walk to and ride a boat, minecart or similar. The driver steers; you never drive. Dismount before walking. "
				+ "Tamed horses (anyone's, yours too), villagers and wandering traders are blocked.",
			Hints.ACTION, Schema.object().string("target", "Entity id or type, e.g. oak_boat", true),
			args -> {
				Args g = new Args(args);
				String target = g.strOrInt("target");
				return act(a, mc -> {
					Entity e = resolveEntity(mc, target, 24, x -> x != mc.player && !(x instanceof net.minecraft.world.entity.player.Player));
					if (e == null || !e.isAlive()) return entityNotFound(target, 24);
					if (mc.player.getVehicle() == e) return ToolResult.ok(Kv.of("OK already_riding").put("target", Fmt.entityId(e)).put("id", e.getId()));
					var v = a.kit.guard.canInteract(e);
					if (!v.allowed()) return ToolResult.error(v.code(), Kv.of().put("target", target), v.reason(), v.hint());
					return a.tasks.start(new MountTask(a.kit, e), g.bool("replace", false), null);
				});
			});
	}

	private static ToolDef tradeTool(ToolHost a) {
		return ToolDef.task("trade", "Trade with a villager or wandering trader within 32 blocks (target = id, type or a villager profession such as "
				+ "fletcher; omit for the nearest one that can trade). "
				+ "Walks up and opens its trading screen with an empty hand. action=list shows each offer as offerN: pay (price "
				+ "after discounts), get, left (trades before it restocks) and can (how many you can afford now), plus the "
				+ "villager's profession and level. action=trade makes offer N (from list) count times, stops early when it runs "
				+ "out of stock, payment or inventory space, and reports traded, got and inv_change.",
			Hints.ACTION, Schema.object()
				.enumString("action", "list or trade", true, "list", "trade")
				.string("target", "Villager or wandering trader id, type or villager profession; default the nearest that can trade", false)
				.integer("offer", "Offer number from list (1 = first); required for trade", false).range(1, 64)
				.integer("count", "How many times to make the trade", false).range(1, 64).def(1),
			args -> {
				Args g = new Args(args);
				boolean list = switch (g.str("action")) {
					case "list" -> true;
					case "trade" -> false;
					default -> throw new Args.BadArgument("action must be list or trade");
				};
				if (!list && !g.has("offer")) throw new Args.BadArgument("trade needs offer (call trade action=list first)");
				int offer = list ? 0 : g.integer("offer", 1, 1, 64);
				int count = g.integer("count", 1, 1, 64);
				String target = g.has("target") ? g.strOrInt("target") : null;
				boolean replace = g.bool("replace", false);
				return act(a, mc -> trade(a, mc, target, list, offer, count, replace));
			});
	}

	private static ToolDef barterTool(ToolHost a) {
		return ToolDef.task("barter", "Barter with a piglin within 16 blocks (target = id or type; omit for the nearest calm adult). "
				+ "Puts on a piece of gold armor from the inventory first if none is worn (piglins attack players without one), "
				+ "then hands it gold_ingot one at a time; each takes about 6 s and the piglin throws back random loot (ender_pearl, "
				+ "fire_resistance potions, obsidian, string, quartz...) that is picked up. Never attacks the piglin. Reports given, "
				+ "got, wore, left_on_ground, and stopped when the piglin got angry or left, gold ran out, it refused, or the "
				+ "inventory filled up.",
			Hints.ACTION, Schema.object()
				.string("target", "Piglin id or type; default the nearest calm adult piglin", false)
				.integer("count", "How many gold_ingot to give", false).range(1, 64).def(1),
			args -> {
				Args g = new Args(args);
				int count = g.integer("count", 1, 1, 64);
				String target = g.has("target") ? g.strOrInt("target") : null;
				boolean replace = g.bool("replace", false);
				return act(a, mc -> barter(a, mc, target, count, replace));
			});
	}

	private static ToolDef portalTool(ToolHost a) {
		return ToolDef.task("portal", "Nether and End portals. build: make and light a nether portal; needs 10 obsidian, 4 plain blocks "
				+ "for the corners (cobblestone, netherrack, dirt…) and flint_and_steel; x,y,z = lower-left frame corner at ground level "
				+ "(default: 3 blocks ahead, facing you), axis = direction the frame extends. fill: insert ender eyes into the empty "
				+ "end_portal_frame ring within 16 blocks (or at x,y,z) and wait for the end portal to light. enter: walk into the lit "
				+ "nether or end portal at x,y,z or the nearest within 16 blocks; nether results have linked_xz (the matching x,z in the "
				+ "other dimension). An end_gateway (at x,y,z, or the nearest within 64 blocks when no portal is near) is entered by "
				+ "throwing an ender pearl into it from a spot it picks (may pillar up with throwaway blocks); costs 1 ender_pearl and "
				+ "5 health, and the result has return_gateway for the way back. Other walking never passes through portals.",
			Hints.ACTION, Schema.object().enumString("action", null, true, "build", "fill", "enter")
				.integer("x", null, false).integer("y", null, false).integer("z", null, false)
				.enumString("axis", "build only; default from your facing", false, "x", "z"),
			args -> {
				Args g = new Args(args);
				String action = g.str("action");
				boolean hasPos = g.has("x") || g.has("y") || g.has("z");
				BlockPos p = hasPos ? pos(g, "") : null;
				boolean replace = g.bool("replace", false);
				if (!action.equals("build") && g.has("axis")) throw new Args.BadArgument("axis is only for action=build");
				return switch (action) {
					case "build" -> {
						String axis = g.has("axis") ? g.str("axis") : null;
						if (axis != null && !axis.equals("x") && !axis.equals("z")) throw new Args.BadArgument("axis must be x or z");
						yield act(a, mc -> Portals.build(a, mc, p, axis, replace));
					}
					case "fill" -> act(a, mc -> Portals.fill(a, mc, p, replace));
					case "enter" -> act(a, mc -> Portals.enter(a, mc, p, replace));
					default -> throw new Args.BadArgument("action must be build, fill or enter");
				};
			});
	}

	private static ToolDef dismountTool(ToolHost a) {
		return ToolDef.task("dismount", "Get off a boat, minecart or similar (usually under 1 s).", Hints.IDEMPOTENT, Schema.object(),
			args -> act(a, mc -> a.tasks.start(new DismountTask(a.kit), new Args(args).bool("replace", false), null)));
	}

	private static ToolDef useItemTool(ToolHost a) {
		return ToolDef.of("use_item", "Use an item (incl. offhand): on the block at x,y,z within reach (fill/pour bucket, flint_and_steel, "
				+ "bone_meal, composter, ender_eye into an end_portal_frame), or without x,y,z in the air — or read written_book/writable_book text "
				+ "directly without opening the book GUI. ender_eye without x,y,z: throws it and reports the flight direction. "
				+ "To throw snowballs, pearls, potions or tridents use shoot. For buckets, target a visible source to fill or a visible block face to pour.",
			Hints.DESTRUCTIVE, Schema.object().string("item", "e.g. water_bucket, bucket, flint_and_steel, bone_meal, written_book", true)
				.integer("x", null, false).integer("y", null, false).integer("z", null, false)
				.string("match", "Attribute filter: ench=, stored=, potion=, name=, best_dur, low_dur, or shorthand", false)
				.integer("page", "Start page (1-based) when reading a book without x,y,z", false).range(1, 100).build(),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				BlockPos p = g.has("x") ? pos(g, "") : null;
				ItemMatcher matcher = parseMatch(g);
				Integer page = g.has("page") ? g.integer("page", 1, 1, 100) : null;
				if (page != null && (p != null || (item != Items.WRITTEN_BOOK && item != Items.WRITABLE_BOOK))) {
					throw new Args.BadArgument("page is only for reading written_book or writable_book without x,y,z");
				}
				if (p == null && (RangedItems.isThrown(item) || RangedItems.kind(item) == RangedFacts.Kind.TRIDENT)) {
					return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)), "use shoot to throw this",
						"shoot item=" + Inv.id(item) + " with a target or x,y,z (aims along the real arc and checks the line of fire)");
				}
				if (p == null && item == EyeThrowTask.EYE) {
					ToolResult r = actExclusive(a, "use_item", mc -> throwEye(a, mc, matcher));
					if (r.isOk() && "running".equals(statusOf(r))) return r.withSuffixHandled(awaitTask(a, "task_wait", "use_item", 20, true, startedTaskId(r)));
					return r;
				}
				int targetPage = page == null ? 1 : page;
				if (p == null && (item == Items.WRITTEN_BOOK || item == Items.WRITABLE_BOOK)) {
					return actConfirmed(a, mc -> useItem(a, mc, item, null, matcher, targetPage));
				}
				return actExclusiveConfirmed(a, "use_item", mc -> useItem(a, mc, item, p, matcher, targetPage));
			});
	}

	private static ToolDef writeSignTool(ToolHost a) {
		return ToolDef.task("write_sign", "Write one side of your own sign at x,y,z (walks to that side, opens the editor, types, confirms). "
				+ "text: lines separated by \\n, up to 4 lines; a too-wide line wraps to the next. To put up a new sign, place_block "
				+ "item=oak_sign (or any sign/hanging sign) first, then write_sign. Afterwards use_item from the same spot colors that "
				+ "side (any dye), makes it glow (glow_ink_sac) or waxes the sign (honeycomb; no more edits). Others' signs are refused.",
			Hints.ACTION, xyz(Schema.object()).string("text", "Sign text, lines separated by \\n", true)
				.enumString("side", "Which side to write; wall signs only have a front", false, "front", "back").def("front"),
			args -> {
				Args g = new Args(args);
				BlockPos p = pos(g, "");
				String text = g.str("text");
				String side = g.str("side", "front");
				if (!side.equals("front") && !side.equals("back")) throw new Args.BadArgument("side must be front or back");
				var slot = side.equals("front") ? net.minecraft.world.level.block.entity.SignTextSlot.FRONT
					: net.minecraft.world.level.block.entity.SignTextSlot.BACK;
				boolean replace = g.bool("replace", false);
				return act(a, mc -> WriteSignTask.start(a.kit, a.tasks, mc, p, slot, text, replace));
			});
	}

	private static ToolDef writeBookTool(ToolHost a) {
		return ToolDef.task("write_book", "Write a writable_book (book and quill) in your inventory: text flows onto pages automatically "
				+ "(a line with only --- starts a new page; up to 100 pages). title signs it into a written_book with you as author "
				+ "(no more edits); omit title to keep it editable. append=true adds pages after what the book already has. "
				+ "Hand it over with drop or put it in a chest or on a lectern for friends to read.",
			Hints.ACTION, Schema.object().string("text", "Book text; \\n for new lines, a line with only --- for a new page", true)
				.string("title", "Sign the book with this title (1–15 characters); omit to leave it unsigned", false)
				.bool("append", "Add after the existing pages instead of replacing them", false).def(false),
			args -> {
				Args g = new Args(args);
				String text = g.str("text");
				String title = g.has("title") ? g.str("title") : null;
				boolean append = g.bool("append", false);
				boolean replace = g.bool("replace", false);
				return act(a, mc -> WriteBookTask.start(a.kit, a.tasks, mc, text, title, append, replace));
			});
	}

	private static ToolDef shootTool(ToolHost a) {
		return ToolDef.task("shoot", "Aim and shoot or throw at a mob/end_crystal (target) or a block (x,y,z): bow, crossbow, trident, snowball, egg, "
				+ "ender_pearl (block only), splash_potion, lingering_potion, experience_bottle. Uses each projectile's real arc (lobs over walls "
				+ "when needed); does not move you. Refuses shots that would hit players, pets or villagers.",
			Hints.DESTRUCTIVE, Schema.object().string("item", "e.g. bow, crossbow, snowball, ender_pearl, splash_potion", true)
				.string("target", "Entity id or type (nearest within 64), e.g. end_crystal; or give x,y,z instead", false)
				.integer("x", null, false).integer("y", null, false).integer("z", null, false)
				.string("match", "Attribute filter for the item: ench=, potion=, name=, best_dur, low_dur, or shorthand", false)
				.integer("count", "Shots, stops early when the target dies", false).range(1, 16).def(1),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				if (!ShootTask.supports(item)) {
					throw new Args.BadArgument("item must be bow, crossbow, trident, snowball, egg, ender_pearl, splash_potion, lingering_potion or experience_bottle");
				}
				String target = g.has("target") ? g.strOrInt("target") : null;
				BlockPos p = g.has("x") ? pos(g, "") : null;
				if ((target == null) == (p == null)) throw new Args.BadArgument("give either target or x,y,z (exactly one)");
				int count = g.integer("count", 1, 1, 16);
				ItemMatcher matcher = parseMatch(g);
				return act(a, mc -> {
					Entity e = null;
					if (target != null) {
						e = resolveEntity(mc, target, ShootTask.RANGE, x -> x != mc.player
							&& (x instanceof LivingEntity || x instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal));
						if (e == null) return entityNotFound(target, (int) ShootTask.RANGE);
					} else if (!mc.level.isLoaded(p)) {
						return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(p)), "that block is not loaded", "move closer");
					}
					Kv plan = Kv.of();
					ToolResult err = ShootTask.check(a.kit, mc, item, matcher, e, p, count, plan);
					if (err != null) return err;
					return a.tasks.start(new ShootTask(a.kit, item, matcher, e, p, count), g.bool("replace", false), plan.toString());
				});
			});
	}

	private static ToolDef fishTool(ToolHost a) {
		return ToolDef.task("fish", "Fish at water within 16 blocks from a reachable shore. Needs a fishing rod. "
				+ "An unenchanted rod can take about 6–34s for the first bite in clear open water, plus walking and casting. "
				+ "At the deadline, return catches collected so far, or TIMEOUT if none.",
			Hints.ACTION, Schema.object().integer("count", "Catches", false).range(1, 16).def(1)
				.integer("max_sec", "Active time before stopping new casts; an already reeled catch may still be collected", false)
				.range(FishTask.MIN_SECONDS, 300).def(120),
			args -> {
				Args g = new Args(args);
				int count = g.integer("count", 1, 1, 16), sec = g.integer("max_sec", 120, FishTask.MIN_SECONDS, 300);
				return act(a, mc -> {
					if (Inv.count(mc.player, FishTask.ROD) == 0) {
						return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("need", "fishing_rod"), "no fishing rod in inventory",
							"craft fishing_rod (3 stick + 2 string)");
					}
					return a.tasks.start(new FishTask(a.kit, count, sec), g.bool("replace", false), null);
				});
			});
	}

	/** use_on_entity 拿這個物品對這隻動物做的事 livestock 也會的話回對應的 action：剪羊毛、餵成年牲畜繁殖食物；其他回 null。 */
	private static String livestockAction(Entity e, Item item) {
		if (item == null || !(e instanceof net.minecraft.world.entity.animal.Animal animal)) return null;
		if (item == LivestockTask.SHEARS && animal instanceof net.minecraft.world.entity.animal.sheep.Sheep) return "shear";
		String type = BuiltInRegistries.ENTITY_TYPE.getKey(animal.getType()).getPath();
		boolean breed = !animal.isBaby() && blockagent.core.entity.LivestockPlan.canBreedType(type) && animal.isFood(new ItemStack(item));
		return breed ? "breed" : null;
	}

	/**
	 * 目標在圍起來的畜欄裡、自己在欄外，而且 livestock 從欄外做得到(有能直直穿過的柵欄門、欄內站得住)：回 PATH_BLOCKED，
	 * 附上可以照抄的 livestock 參數(from/to 給目標腳下那格)。隔著柵欄搆得到也一樣，交給 livestock 進欄做、撿得到掉落物。
	 * 其他情況回 null 照常執行。
	 */
	static ToolResult useLivestock(Minecraft mc, Entity e, String action) {
		BlockPos at = e.blockPosition(), feet = mc.player.blockPosition();
		var area = Pens.penAround(mc.level, at);
		if (area == null || Pens.holds(area, mc.player)) return null;
		Pens.Pen pen = Pens.inspect(mc.level, area, feet);
		if (pen.gate() == null || pen.spot() == null) return null;
		String type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
		String call = "livestock action=" + action + " target=" + type + " from=" + Fmt.pos(at) + " to=" + Fmt.pos(at);
		return ToolResult.error(ErrorCode.PATH_BLOCKED, Kv.of().put("target", Fmt.entityId(e)).put("gate", Fmt.pos(pen.gate()))
				.put("from", Fmt.pos(at)).put("to", Fmt.pos(at)),
			type + " is inside a fenced pen and you are outside it", "use " + call + "; it walks in through the gate, closes it and picks up drops");
	}

	/** from/to 橫跨好幾個圍起來的畜欄(herd、livestock)：不猜是哪一個。 */
	private static ToolResult twoPens(Kv where, int pens) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, where.put("pens", pens), "from/to covers " + pens + " separate fenced pens",
			"narrow from/to to the pen you mean; one block inside it is enough");
	}

	/** herd：找動物、看圍欄的門與柱子、挑引導方式，擋下一定做不到的情況。 */
	private static ToolResult herd(ToolHost a, Minecraft mc, String type, AreaInspection.Region region, int count, HerdTask.Method asked,
								   boolean tie, boolean replace) {
		LocalPlayer p = mc.player;
		Identifier id = Identifier.tryParse(type);
		if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) throw new Args.BadArgument("unknown entity type: " + type);
		String shortType = id.getPath();
		BlockPos min = region.min(), max = region.max();
		Kv where = Kv.of().put("from", Fmt.pos(min)).put("to", Fmt.pos(max));
		var middle = new net.minecraft.world.phys.Vec3((min.getX() + max.getX() + 1) / 2.0, min.getY(), (min.getZ() + max.getZ() + 1) / 2.0);
		if (p.position().distanceTo(middle) > HerdTask.MAX_PEN_DISTANCE) {
			return ToolResult.error(ErrorCode.PATH_BLOCKED, where, "the pen is more than " + HerdTask.MAX_PEN_DISTANCE + " blocks away",
				"goto near the pen first");
		}
		var located = Pens.locate(mc.level, blockagent.core.entity.HerdPlan.Pen.between(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ()));
		if (located.pen() == null) return twoPens(where, located.pens());
		Pens.Pen pen = Pens.inspect(mc.level, located.pen(), p.blockPosition());
		HerdTask.Survey s = HerdTask.survey(mc, type, pen, java.util.Set.of());
		Kv found = Kv.of().put("inside", s.penned().size()).putIf(!s.skipped().isEmpty(), "skipped", Kv.counts(s.skipped()));
		if (s.candidates().isEmpty()) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("target", shortType).put("range", HerdTask.SEARCH_RANGE).add(found),
				"no " + shortType + " to bring in nearby", "skipped= counts animals left alone (pets, led or tied by others); "
					+ "look around with get_surroundings");
		}
		var lure = HerdTask.lure(s.candidates().getFirst());
		boolean hasFood = lure != null && Inv.countWithOffhand(p, lure) > 0;
		int leads = Inv.countWithOffhand(p, HerdTask.LEAD);
		HerdTask.Method method = asked != null ? asked : hasFood || leads == 0 ? HerdTask.Method.FOOD : HerdTask.Method.LEAD;
		Kv pre = Kv.of().put("target", shortType).put("method", method.name().toLowerCase(java.util.Locale.ROOT));
		if (method == HerdTask.Method.FOOD) {
			if (lure == null) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, pre, shortType + " does not follow food held in hand", "use method=lead");
			}
			if (!hasFood) {
				List<String> foods = BuiltInRegistries.ITEM.stream().filter(i -> lure.test(new ItemStack(i))).limit(3).map(Inv::id).toList();
				return ToolResult.error(ErrorCode.MISSING_MATERIALS, pre.put("food", String.join(",", foods)),
					"no food in inventory that " + shortType + " follows", "carry one of food=, or bring leads and use method=lead");
			}
		} else if (leads == 0) {
			return missingItem(HerdTask.LEAD, 0, 1);
		}
		if (tie && pen.post() == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, where, "no fence post on the pen edge or inside to tie leads to",
				"place a fence on the pen edge, or omit tie to close the gate on them instead");
		}
		if (!tie && pen.gate() == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, where, "no fence gate on a side of the pen (corners do not count)",
				"put a fence gate on a side of the pen, or use method=lead tie=true with a fence post");
		}
		if (pen.gate() != null && pen.spot() == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, where, "nowhere to stand inside the pen",
				"from/to must be the inside of the pen at standing height (one above the floor)");
		}
		pre.put("candidates", s.candidates().size()).add(found).putIf(pen.gate() != null, "gate", pen.gate() == null ? null : Fmt.pos(pen.gate()))
			.putIf(tie, "post", pen.post() == null ? null : Fmt.pos(pen.post()));
		return a.tasks.start(new HerdTask(a.kit, mc.level, type, pen, method, lure, count, tie, s.penned()), replace, pre.toString());
	}

	private static ToolResult livestock(ToolHost a, Minecraft mc, LivestockTask.Action action, String type, AreaInspection.Region region,
										Integer count, int keep, boolean replace) {
		LocalPlayer p = mc.player;
		if (type.isEmpty() || type.equals("minecraft:")) {
			throw new Args.BadArgument("target is required for action=" + action.name().toLowerCase(java.util.Locale.ROOT));
		}
		Identifier id = Identifier.tryParse(type);
		if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) throw new Args.BadArgument("unknown entity type: " + type);
		String shortType = id.getPath();
		if (action == LivestockTask.Action.SHEAR && !shortType.equals("sheep")) throw new Args.BadArgument("only sheep can be sheared");
		if (action == LivestockTask.Action.BREED && !blockagent.core.entity.LivestockPlan.canBreedType(shortType)) {
			throw new Args.BadArgument("action=breed supports only " + String.join(", ", blockagent.core.entity.LivestockPlan.BREEDABLE_TYPES) + "; got " + shortType);
		}
		BlockPos min = region.min(), max = region.max();
		Kv where = Kv.of().put("from", Fmt.pos(min)).put("to", Fmt.pos(max));
		var middle = new net.minecraft.world.phys.Vec3((min.getX() + max.getX() + 1) / 2.0, min.getY(), (min.getZ() + max.getZ() + 1) / 2.0);
		if (p.position().distanceTo(middle) > HerdTask.MAX_PEN_DISTANCE) {
			return ToolResult.error(ErrorCode.PATH_BLOCKED, where, "the pen is more than " + HerdTask.MAX_PEN_DISTANCE + " blocks away",
				"goto near the pen first");
		}
		var located = Pens.locate(mc.level, blockagent.core.entity.HerdPlan.Pen.between(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ()));
		if (located.pen() == null) return twoPens(where, located.pens());
		Pens.Pen pen = Pens.inspect(mc.level, located.pen(), p.blockPosition());
		boolean inside = Pens.holds(located.pen(), p);
		if (!inside && pen.gate() == null) {
			return ToolResult.error(ErrorCode.PATH_BLOCKED, where, "no fence gate on a side of the pen (corners do not count)",
				"put a fence gate on a side of the pen to walk in and out");
		}
		if (!inside && pen.spot() == null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, where, "nowhere to stand inside the pen",
				"from/to must be the inside of the pen at standing height (one above the floor)");
		}
		LivestockTask.Census c = LivestockTask.census(mc, type, pen);
		Kv pre = Kv.of().put("action", action.name().toLowerCase(java.util.Locale.ROOT)).put("target", shortType)
			.put("adults", c.adults().size()).put("babies", c.babies().size());
		int wanted;
		java.util.function.Predicate<ItemStack> food = null;
		if (action == LivestockTask.Action.CULL) {
			wanted = count == null ? 1 : count;
			if (blockagent.core.entity.LivestockPlan.cullQuota(c.adults().size(), keep, wanted) == 0) {
				return ToolResult.error(ErrorCode.NOT_FOUND, pre.put("keep", keep).add(where), c.adults().isEmpty()
						? "no adult " + shortType + " in the pen" : "only " + c.adults().size() + " adult " + shortType + " in the pen; keep=" + keep,
					"breed them first (livestock action=breed), or lower keep");
			}
		} else if (action == LivestockTask.Action.SHEAR) {
			if (c.shearable().isEmpty()) {
				return ToolResult.error(ErrorCode.NOT_FOUND, pre.add(where), "no sheep with wool in the pen",
					"sheared sheep regrow wool by eating grass; check back later");
			}
			if (Inv.countWithOffhand(p, LivestockTask.SHEARS) == 0) return missingItem(LivestockTask.SHEARS, 0, 1);
			wanted = count == null ? c.shearable().size() : Math.min(count, c.shearable().size());
			pre.put("with_wool", c.shearable().size());
		} else {
			if (c.adults().size() < 2) {
				return ToolResult.error(ErrorCode.NOT_FOUND, pre.add(where),
					"need at least 2 adult " + shortType + " in the pen to breed (found " + c.adults().size() + ")",
					"bring more with herd, or wait for babies to grow up");
			}
			var sample = c.adults().getFirst();
			food = sample::isFood;
			boolean creative = p.getAbilities().instabuild;
			int foodCount = Inv.countWithOffhand(p, food);
			int minFood = creative ? 1 : 2;
			if (foodCount < minFood) {
				java.util.function.Predicate<ItemStack> isFood = food;
				List<String> foods = BuiltInRegistries.ITEM.stream().filter(i -> isFood.test(new ItemStack(i))).limit(4).map(Inv::id).toList();
				return ToolResult.error(ErrorCode.MISSING_MATERIALS,
					pre.put("food", String.join(",", foods)).put("have", foodCount).put("need", minFood),
					"need at least " + minFood + " breeding food for " + shortType, "carry one of food=");
			}
			int maxPairs = blockagent.core.entity.LivestockPlan.breedPairsQuota(c.adults().size(), foodCount, null, creative);
			wanted = count == null ? maxPairs : count;
			pre.put("food_count", foodCount);
		}
		java.util.function.Predicate<ItemStack> breedFood = food;
		java.util.function.Predicate<ItemStack> herdLure = c.adults().isEmpty() ? null : HerdTask.lure(c.adults().getFirst());
		java.util.function.Predicate<ItemStack> avoidAtGate = breedFood == null ? herdLure
			: herdLure == null ? breedFood : s -> herdLure.test(s) || breedFood.test(s);
		pre.putIf(!inside, "gate", pen.gate() == null ? null : Fmt.pos(pen.gate()));
		return a.tasks.start(new LivestockTask(a.kit, mc.level, type, pen, action, wanted, keep, avoidAtGate, breedFood, inside, LivestockTask.animalsInside(mc, pen)),
			replace, pre.toString());
	}

	/** 交易的距離上限：村民會在村子裡走動，跟 smithing 找工作站一樣 32 格內。 */
	private static final int TRADE_RANGE = 32;

	/** 村民職業名稱(例如 fletcher)：trade 的 target 可以直接指定職業。 */
	private static String professionName(String target) {
		Identifier id = Identifier.tryParse(norm(target));
		return id != null && BuiltInRegistries.VILLAGER_PROFESSION.containsKey(id) ? id.getPath() : null;
	}

	/** 有沒有職業可交易：沒職業和傻子都開不了交易清單。 */
	private static boolean hasJob(net.minecraft.world.entity.npc.villager.Villager v) {
		var prof = v.getVillagerData().profession();
		return !prof.is(net.minecraft.world.entity.npc.villager.VillagerProfession.NONE)
			&& !prof.is(net.minecraft.world.entity.npc.villager.VillagerProfession.NITWIT);
	}

	/** 現在開得了交易畫面的商人：成年、沒在睡覺；村民還要有職業(hasJob)。trade 挑目標用；挑到不行的，由前置檢查逐項說明原因。 */
	private static boolean tradable(Entity e) {
		if (!(e instanceof LivingEntity le) || le.isBaby() || le.isSleeping()) return false;
		return !(e instanceof net.minecraft.world.entity.npc.villager.Villager v) || hasJob(v);
	}

	private static Entity nearestWithin(Minecraft mc, int range, java.util.function.Predicate<Entity> pred) {
		Entity best = null;
		double bestD = Double.MAX_VALUE;
		for (Entity x : Sense.now(mc).around(range, x -> x.isAlive() && pred.test(x))) {
			double d = x.distanceTo(mc.player);
			if (d <= range && d < bestD) {
				bestD = d;
				best = x;
			}
		}
		return best;
	}

	/** trade：找商人(可用 id、種類或村民職業指定)並擋下一定開不了交易畫面的情況(幼年、睡覺、沒職業或傻子)。 */
	private static ToolResult trade(ToolHost a, Minecraft mc, String target, boolean list, int offer, int count, boolean replace) {
		java.util.function.Predicate<Entity> merchant = x -> x instanceof net.minecraft.world.entity.npc.villager.AbstractVillager;
		String job = target == null ? null : professionName(target);
		Entity e;
		if (target == null || job != null) {
			java.util.function.Predicate<Entity> wanted = job == null ? merchant
				: x -> x instanceof net.minecraft.world.entity.npc.villager.Villager v && Fmt.profession(v).equals(job);
			// 先挑現在就能交易的；都不行時退回最近的那個，讓下面的檢查說明為什麼不行(睡覺、傻子…)
			e = nearestWithin(mc, TRADE_RANGE, wanted.and(EntityTools::tradable));
			if (e == null) e = nearestWithin(mc, TRADE_RANGE, wanted);
			if (e == null && job != null) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("profession", job).put("range", TRADE_RANGE),
					"no " + job + " villager nearby",
					"walk around the village and check jobs in get_surroundings; if the village has none, place a free "
						+ "workstation for it next to a villager with no profession and wait for it to claim it by day");
			}
			if (e == null) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("range", TRADE_RANGE), "no villager or wandering trader nearby",
					"get_surroundings, or walk to a village");
			}
		} else {
			e = resolveEntity(mc, target, TRADE_RANGE, x -> x != mc.player);
			if (e == null || !e.isAlive()) return entityNotFound(target, TRADE_RANGE);
			if (!merchant.test(e)) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("target", Fmt.entityId(e)).put("id", e.getId()),
					"only villagers and wandering traders trade");
			}
		}
		Kv who = Kv.of().put("target", Fmt.entityId(e)).put("id", e.getId());
		if (e instanceof net.minecraft.world.entity.LivingEntity le && le.isBaby()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, who, "baby villagers do not trade", "pick an adult villager");
		}
		if (e instanceof net.minecraft.world.entity.LivingEntity le && le.isSleeping()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, who, "the villager is asleep", "wait until morning");
		}
		if (e instanceof net.minecraft.world.entity.npc.villager.Villager v && !hasJob(v)) {
			if (v.getVillagerData().profession().is(net.minecraft.world.entity.npc.villager.VillagerProfession.NITWIT)) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, who, "this villager is a nitwit and never trades",
					"pick another villager; get_surroundings lists each villager's job");
			}
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, who, "this villager has no profession yet",
				"pick a villager with a job (get_surroundings lists jobs), or place a free workstation next to it and wait "
					+ "for it to claim it by day");
		}
		TradeTask.Mode mode = list ? TradeTask.Mode.LIST : TradeTask.Mode.TRADE;
		return a.tasks.start(new TradeTask(a.kit, e, mode, offer, count), replace, who.toString());
	}

	/** barter：確認有金錠、有金甲可穿，再挑成年、不生氣的豬布林(沒指定時先挑手上沒在看別的金錠、最近的)。 */
	private static ToolResult barter(ToolHost a, Minecraft mc, String target, int count, boolean replace) {
		LocalPlayer p = mc.player;
		int gold = Inv.count(p, BarterTask.CURRENCY);
		if (gold < 1) return missingItem(BarterTask.CURRENCY, 0, count);
		boolean armored = blockagent.game.scan.Threats.hasPiglinSafeArmor(p);
		if (!armored && Inv.pickPiglinSafeArmor(p) < 0) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("armor", "none"),
				"need to wear a piece of gold armor to barter (piglins attack players without one)",
				"craft golden_boots (4 gold_ingot) or a golden_helmet (5)");
		}
		int range = (int) BarterTask.RANGE;
		Piglin e;
		if (target == null) {
			List<Piglin> ps = Sense.now(mc).around(Piglin.class, range, x -> x.isAlive() && x.distanceTo(p) <= range);
			List<BarterPolicy.Candidate> cs = new ArrayList<>();
			for (Piglin x : ps) cs.add(barterCandidate(x, p, armored));
			int i = BarterPolicy.pick(cs);
			if (i < 0) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("range", range).put("piglins", ps.size()),
					"no calm adult piglin nearby", ps.isEmpty() ? "piglins live in the Nether (crimson forests, bastions)"
						: "a piglin hurt by a player stays angry for about 30 s; find another or wait");
			}
			e = ps.get(i);
		} else {
			Entity x = resolveEntity(mc, target, range, y -> y != p);
			if (x == null || !x.isAlive()) return entityNotFound(target, range);
			if (!(x instanceof Piglin pg)) {
				return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("target", Fmt.entityId(x)).put("id", x.getId()),
					"only piglins barter (piglin brutes and zombified piglins do not)");
			}
			e = pg;
		}
		Kv who = Kv.of().put("target", Fmt.entityId(e)).put("id", e.getId());
		String why = BarterPolicy.reject(barterCandidate(e, p, armored));
		if ("baby".equals(why)) return ToolResult.error(ErrorCode.INVALID_ARGUMENT, who, "baby piglins do not barter", "pick an adult piglin");
		if ("angry".equals(why)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, who, "this piglin is angry",
				"pick a calm piglin; one hurt by a player stays angry for about 30 s");
		}
		return a.tasks.start(new BarterTask(a.kit, e, count), replace, who.put("gold", gold).toString());
	}

	/** 還沒穿金甲時豬布林本來就會對你有敵意，穿上後才會消，所以不把牠的敵意算進去(任務穿上後再看)。 */
	private static BarterPolicy.Candidate barterCandidate(Piglin x, LocalPlayer p, boolean armored) {
		return new BarterPolicy.Candidate(!x.isBaby(), armored && blockagent.game.scan.Threats.angry(x), BarterTask.admiring(x), x.distanceTo(p));
	}

	/** use_item(item=ender_eye) 不給座標：丟出去並跟著它飛，回報方向。 */
	private static ToolResult throwEye(ToolHost a, Minecraft mc, ItemMatcher matcher) {
		LocalPlayer p = mc.player;
		if (Inv.countWithOffhand(p, EyeThrowTask.EYE, matcher) == 0) return missingItem(EyeThrowTask.EYE, 0, 1, matcher);
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		if (!a.kit.hands.holdBest(mc, EyeThrowTask.EYE, matcher)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", "ender_eye"), "could not take the item into the hand");
		}
		return a.tasks.start(new EyeThrowTask(a.kit), false, null);
	}

	/** use_item：不給座標且為成書/書與羽毛筆時直接讀內容；其餘對方塊用或直接使用(支援副手與 match)。 */
	static CompletableFuture<ToolResult> useItem(ToolHost a, Minecraft mc, Item item, BlockPos pos, ItemMatcher matcher, int page) {
		LocalPlayer p = mc.player;
		if (pos == null && (item == Items.WRITTEN_BOOK || item == Items.WRITABLE_BOOK)) {
			int idx = Inv.findBestWithOffhand(p, item, matcher);
			if (idx < 0) return CompletableFuture.completedFuture(missingItem(item, 0, 1, matcher));
			ItemStack stack = Inv.stackAt(p, idx);
			try {
				var view = Fmt.readBook(stack, page);
				return CompletableFuture.completedFuture(ToolResult.ok(Kv.of("OK read").put("item", Inv.id(item)).add(Fmt.bookKv(view))));
			} catch (IllegalArgumentException e) {
				return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT,
					Kv.of().put("item", Inv.id(item)).put("page", page), e.getMessage()));
			}
		}
		int itemIdx = Inv.findBestWithOffhand(p, item, matcher);
		if (itemIdx < 0) return CompletableFuture.completedFuture(missingItem(item, 0, 1, matcher));
		if (pos != null && !AreaInspection.validTarget(mc.level, pos)) return CompletableFuture.completedFuture(invalidBlockTarget(pos));
		if (pos != null && !Reach.canReach(p, pos)) return CompletableFuture.completedFuture(tooFar(pos));
		BlockState was = pos == null ? null : mc.level.getBlockState(pos);
		Kv at = Kv.of().put("item", Inv.id(item)).put("pos", pos == null ? null : Fmt.pos(pos))
			.put("block", was == null ? null : RuleGuard.shortId(was));
		boolean targetComposter = was != null && was.is(Blocks.COMPOSTER);
		int wasComposterLevel = targetComposter ? was.getValue(ComposterBlock.LEVEL) : -1;
		boolean heldCompostable = targetComposter && Inv.stackAt(p, itemIdx).has(DataComponents.COMPOSTABLE);
		// 26.3 ComposterBlock.useItemOn：第 7 層對可堆肥物仍回 SUCCESS，但不扣物品、不送事件也不改方塊。
		if (targetComposter && wasComposterLevel == ComposterBlock.MAX_LEVEL && heldCompostable) {
			return CompletableFuture.completedFuture(ActionTools.composterWaitingError(at));
		}
		BucketItem bucket = pos != null && item instanceof BucketItem b ? b : null;
		BlockHitResult bucketHit = null;
		if (bucket != null) {
			boolean empty = bucket.getContent() == Fluids.EMPTY;
			if (was.getBlock() instanceof LiquidBlock) {
				if (!empty) {
					return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at,
						"a filled bucket cannot target a liquid block directly", "aim at a visible solid block face next to the liquid"));
				}
				var fluid = was.getFluidState();
				if (!fluid.isSource()) {
					return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("level", fluid.getAmount()),
						"liquid here is flowing (not a source block)", "target a liquid source block (level=0 in inspect_area)"));
				}
			}
			bucketHit = aimBucket(mc, pos, bucket);
			if (bucketHit.getType() != HitResult.Type.BLOCK || !bucketHit.getBlockPos().equals(pos)) {
				if (bucketHit.getType() == HitResult.Type.BLOCK) at.put("hit", Fmt.pos(bucketHit.getBlockPos()));
				return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at,
					"the bucket ray does not hit the requested block", "move closer or aim from a position with a clear line of sight"));
			}
		}
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		if (!a.kit.hands.holdBest(mc, item, matcher)) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT,
				Kv.of().put("item", Inv.id(item)), "could not take the item into the hand"));
		}
		var before = Inv.summaryWithOffhand(p);
		long mark = a.kit.guard.blockMark();
		InteractionResult r = InteractionResult.PASS;
		if (bucketHit != null) {
			r = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, bucketHit);
		} else if (pos != null) {
			r = a.kit.hands.useOnPastShield(mc, pos, Reach.exposedFaceToward(mc, pos));
		}
		BlockPos fluidTarget = null;
		if (!r.consumesAction() && a.kit.guard.blockedAfter(mark) == null) {
			if (bucketHit != null) fluidTarget = BucketUse.fluidTarget(mc.level, p, bucket, bucketHit);
			r = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
		}
		var blocked = a.kit.guard.blockedAfter(mark);
		if (blocked != null) return CompletableFuture.completedFuture(ToolResult.error(blocked.code(), at, blocked.reason(), blocked.hint()));
		if (!r.consumesAction()) {
			if (targetComposter && !heldCompostable && wasComposterLevel < ComposterBlock.READY) {
				return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("level", wasComposterLevel),
					Inv.id(item) + " cannot be composted", "use a compostable item (e.g. wheat_seeds, wheat, pumpkin_pie)"));
			}
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "using the item had no effect"));
		}
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		if (targetComposter && (wasComposterLevel == ComposterBlock.READY || heldCompostable)) {
			var level = mc.level;
			int seq = ((ClientLevelAccessor) level).blockagent$predictionHandler().currentSequence();
			return a.kit.tracker.confirmBlockChangedAck(level, seq).thenApply(acked -> {
				if (!acked || mc.level != level || mc.player == null) {
					return ToolResult.ok(Kv.of("OK used").add(at).put("level", wasComposterLevel).put("state_pending", true));
				}
				String change = Inv.diff(before, Inv.summaryWithOffhand(mc.player));
				Kv ok = Kv.of("OK used").add(at).putIf(!change.isEmpty(), "inv_change", change);
				ActionTools.appendComposter(ok, pos, wasComposterLevel, level.getBlockState(pos));
				return ToolResult.ok(ok);
			});
		}
		String change = Inv.diff(before, Inv.summaryWithOffhand(p));
		Kv ok = Kv.of("OK used").add(at).put("fluid_target", fluidTarget == null ? null : Fmt.pos(fluidTarget))
			.putIf(!change.isEmpty(), "inv_change", change);
		if (item == EndPortalTask.EYE && was != null && was.is(Blocks.END_PORTAL_FRAME)) ok.raw(PortalScan.frameStatus(mc.level, pos, true));
		return CompletableFuture.completedFuture(ToolResult.ok(ok));
	}

	private static BlockHitResult aimBucket(Minecraft mc, BlockPos pos, BucketItem bucket) {
		LocalPlayer player = mc.player;
		// 空桶照共用的瞄法舀源頭。滿桶優先瞄露出的面，打不中再瞄方塊中央。
		if (bucket.getContent() == Fluids.EMPTY) return BucketAim.source(mc.level, player, pos);
		Moves.lookAt(player, Reach.hit(pos, Reach.exposedFaceToward(mc, pos)).getLocation());
		BlockHitResult hit = BucketUse.hit(mc.level, player, bucket);
		if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos)) return hit;
		Moves.lookAt(player, Vec3.atCenterOf(pos));
		return BucketUse.hit(mc.level, player, bucket);
	}

}
