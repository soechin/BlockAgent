package blockagent.game;

import blockagent.BlockAgentMod;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.AdvancementBook;
import blockagent.core.BarterPolicy;
import blockagent.core.ChatPolicy;
import blockagent.core.EventQueue;
import blockagent.core.ItemMatcher;
import blockagent.core.Recipes;
import blockagent.core.TunnelPlanner;
import blockagent.core.WorkstationPolicy;
import blockagent.game.reflex.Reflexes;
import blockagent.game.combat.Bow;
import blockagent.game.combat.DragonFight;
import blockagent.game.tasks.AnvilTask;
import blockagent.game.tasks.BreakTask;
import blockagent.game.tasks.BuildTask;
import blockagent.game.tasks.ClearAreaTask;
import blockagent.game.tasks.CommandBlockTask;
import blockagent.game.tasks.CommandBuildTask;
import blockagent.game.tasks.CraftTask;
import blockagent.game.tasks.CrystalTask;
import blockagent.game.tasks.DepositTask;
import blockagent.game.tasks.DigTunnelTask;
import blockagent.game.tasks.DismountTask;
import blockagent.game.tasks.LightAreaTask;
import blockagent.game.tasks.DragonTask;
import blockagent.game.tasks.EatTask;
import blockagent.game.tasks.EnchantTask;
import blockagent.game.tasks.FarmTask;
import blockagent.game.tasks.HarvestTask;
import blockagent.game.tasks.HerdTask;
import blockagent.game.tasks.PlantTask;
import blockagent.game.tasks.FishTask;
import blockagent.game.tasks.FollowTask;
import blockagent.game.tasks.GotoTask;
import blockagent.game.tasks.BrewTask;
import blockagent.game.tasks.GrindstoneTask;
import blockagent.game.tasks.SmithingTask;
import blockagent.game.tasks.StonecutTask;
import blockagent.game.tasks.WriteBookTask;
import blockagent.game.tasks.WriteSignTask;
import blockagent.game.tasks.HuntTask;
import blockagent.game.tasks.EyeThrowTask;
import blockagent.game.tasks.ShootTask;
import blockagent.game.tasks.LecternReadTask;
import blockagent.game.tasks.LivestockTask;
import blockagent.game.tasks.MineTask;
import blockagent.game.tasks.MountTask;
import blockagent.game.tasks.PlaceTask;
import blockagent.game.tasks.Moves;
import blockagent.game.tasks.SmeltTask;
import blockagent.game.tasks.StationTask;
import blockagent.game.tasks.BarterTask;
import blockagent.game.tasks.TradeTask;
import blockagent.game.tasks.UseEntityTask;
import blockagent.mcp.Args;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry;
import blockagent.mcp.ToolRegistry.Hints;
import blockagent.mcp.ToolResult;
import blockagent.mixin.ClientLevelAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

	private interface GameFn extends Function<Minecraft, ToolResult> {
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

	private static ToolResult notInWorld() {
		return ToolResult.error(ErrorCode.SESSION_ENDED, "not in a world");
	}

	private static ToolResult memorySaveError(String key, IOException e) {
		BlockAgentMod.LOG.warn("寫入記憶失敗：{}", e.toString());
		return ToolResult.error(ErrorCode.INTERNAL, Kv.of().put("key", key), "could not save the world's memory",
			"check the game log and retry after fixing storage");
	}

	/** 觀察類：在世界裡就能用(包括暫停時)。 */
	private static ToolResult observe(GameFn fn) throws Exception {
		return ClientThread.call(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (mc.player == null || mc.level == null) return notInWorld();
			return fn.apply(mc);
		});
	}

	/** 動作類：只有 RUNNING 才能用(S8.1)。 */
	private static ToolResult act(Agent a, GameFn fn) throws Exception {
		return actConfirmed(a, mc -> CompletableFuture.completedFuture(fn.apply(mc)));
	}

	private static ToolResult actExclusive(Agent a, String name, GameFn fn) throws Exception {
		return actExclusiveConfirmed(a, name, mc -> CompletableFuture.completedFuture(fn.apply(mc)));
	}

	private static ToolResult actExclusiveConfirmed(Agent a, String name, Function<Minecraft, CompletableFuture<ToolResult>> fn) throws Exception {
		return actConfirmed(a, mc -> {
			ToolResult busy = a.tasks.claim(name, false);
			return busy == null ? fn.apply(mc) : CompletableFuture.completedFuture(busy);
		});
	}

	private static ToolResult actConfirmed(Agent a, Function<Minecraft, CompletableFuture<ToolResult>> fn) throws Exception {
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
	private static void taskTool(ToolRegistry t, Agent a, String name, String description, Hints hints, Schema schema,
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

	private static String statusOf(ToolResult r) {
		var s = r.structured().get("status");
		return s == null || s.isJsonNull() ? null : s.getAsString();
	}

	private static long startedTaskId(ToolResult result) {
		return result.structured().get("task_id").getAsLong();
	}

	/** taskOnly：特定任務結束或目前無任務時回傳，進度事件留在佇列。 */
	private static String awaitTask(Agent a, String via, String toolName, int sec, boolean taskOnly, long expectedId) throws InterruptedException {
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

	static final int STATUS_TEXT_MAX = 30;

	private static String hudText(String raw, int maxLength) {
		if (raw == null) return null;
		String text = ChatPolicy.sanitize(raw);
		if (text.codePointCount(0, text.length()) <= maxLength) return text;
		return text.substring(0, text.offsetByCodePoints(0, maxLength));
	}

	static String norm(String id) {
		String s = id.trim().toLowerCase(java.util.Locale.ROOT);
		return s.contains(":") ? s : "minecraft:" + s;
	}

	static Item parseItem(String id) {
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

	/** 終界龍飛得遠：找整個已載入範圍。 */
	private static final double DRAGON_RANGE = 512;

	/** hunt(target=ender_dragon)(S4.2o)：開工前的檢查與提醒。 */
	private static ToolResult startDragon(Agent a, Minecraft mc, EnderDragon dragon, String target, boolean replace) {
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
		return a.tasks.start(new DragonTask(a, dragon), replace, pre.toString());
	}

	/** use_on_entity 拿這個物品對這隻動物做的事 livestock 也會的話回對應的 action：剪羊毛、餵成年牲畜繁殖食物；其他回 null。 */
	private static String livestockAction(Entity e, Item item) {
		if (item == null || !(e instanceof net.minecraft.world.entity.animal.Animal animal)) return null;
		if (item == Items.SHEARS && animal instanceof net.minecraft.world.entity.animal.sheep.Sheep) return "shear";
		String type = BuiltInRegistries.ENTITY_TYPE.getKey(animal.getType()).getPath();
		boolean breed = !animal.isBaby() && blockagent.core.LivestockPlan.canBreedType(type) && animal.isFood(new ItemStack(item));
		return breed ? "breed" : null;
	}

	/**
	 * 目標在圍起來的畜欄裡、自己在欄外，而且 livestock 從欄外做得到(有能直直穿過的柵欄門、欄內站得住)：回 PATH_BLOCKED，
	 * 附上可以照抄的 livestock 參數(from/to 給目標腳下那格)。隔著柵欄搆得到也一樣，交給 livestock 進欄做、撿得到掉落物。
	 * 其他情況回 null 照常執行。
	 */
	private static ToolResult useLivestock(Minecraft mc, Entity e, String action) {
		BlockPos at = e.blockPosition(), feet = mc.player.blockPosition();
		var area = HerdTask.penAround(mc.level, at);
		if (area == null || area.contains(feet.getX(), feet.getY(), feet.getZ())) return null;
		HerdTask.Pen pen = HerdTask.inspect(mc.level, area, feet);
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
	private static ToolResult herd(Agent a, Minecraft mc, String type, AreaInspection.Region region, int count, HerdTask.Method asked,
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
		var located = HerdTask.locate(mc.level, blockagent.core.HerdPlan.Pen.between(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ()));
		if (located.pen() == null) return twoPens(where, located.pens());
		HerdTask.Pen pen = HerdTask.inspect(mc.level, located.pen(), p.blockPosition());
		HerdTask.Survey s = HerdTask.survey(mc, type, pen, java.util.Set.of());
		Kv found = Kv.of().put("inside", s.penned().size()).putIf(!s.skipped().isEmpty(), "skipped", Kv.counts(s.skipped()));
		if (s.candidates().isEmpty()) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("target", shortType).put("range", HerdTask.SEARCH_RANGE).add(found),
				"no " + shortType + " to bring in nearby", "skipped= counts animals left alone (pets, led or tied by others); "
					+ "look around with get_surroundings");
		}
		var lure = HerdTask.lure(s.candidates().getFirst());
		boolean hasFood = lure != null && Inv.countWithOffhand(p, lure) > 0;
		int leads = Inv.countWithOffhand(p, Items.LEAD);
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
			return missingItem(Items.LEAD, 0, 1);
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
		return a.tasks.start(new HerdTask(a, mc.level, type, pen, method, lure, count, tie, s.penned()), replace, pre.toString());
	}

	private static ToolResult livestock(Agent a, Minecraft mc, LivestockTask.Action action, String type, AreaInspection.Region region,
										Integer count, int keep, boolean replace) {
		LocalPlayer p = mc.player;
		if (type.isEmpty() || type.equals("minecraft:")) {
			throw new Args.BadArgument("target is required for action=" + action.name().toLowerCase(java.util.Locale.ROOT));
		}
		Identifier id = Identifier.tryParse(type);
		if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) throw new Args.BadArgument("unknown entity type: " + type);
		String shortType = id.getPath();
		if (action == LivestockTask.Action.SHEAR && !shortType.equals("sheep")) throw new Args.BadArgument("only sheep can be sheared");
		if (action == LivestockTask.Action.BREED && !blockagent.core.LivestockPlan.canBreedType(shortType)) {
			throw new Args.BadArgument("action=breed supports only " + String.join(", ", blockagent.core.LivestockPlan.BREEDABLE_TYPES) + "; got " + shortType);
		}
		BlockPos min = region.min(), max = region.max();
		Kv where = Kv.of().put("from", Fmt.pos(min)).put("to", Fmt.pos(max));
		var middle = new net.minecraft.world.phys.Vec3((min.getX() + max.getX() + 1) / 2.0, min.getY(), (min.getZ() + max.getZ() + 1) / 2.0);
		if (p.position().distanceTo(middle) > HerdTask.MAX_PEN_DISTANCE) {
			return ToolResult.error(ErrorCode.PATH_BLOCKED, where, "the pen is more than " + HerdTask.MAX_PEN_DISTANCE + " blocks away",
				"goto near the pen first");
		}
		var located = HerdTask.locate(mc.level, blockagent.core.HerdPlan.Pen.between(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ()));
		if (located.pen() == null) return twoPens(where, located.pens());
		HerdTask.Pen pen = HerdTask.inspect(mc.level, located.pen(), p.blockPosition());
		BlockPos feet = p.blockPosition();
		boolean inside = located.pen().contains(feet.getX(), feet.getY(), feet.getZ());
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
			if (blockagent.core.LivestockPlan.cullQuota(c.adults().size(), keep, wanted) == 0) {
				return ToolResult.error(ErrorCode.NOT_FOUND, pre.put("keep", keep).add(where), c.adults().isEmpty()
						? "no adult " + shortType + " in the pen" : "only " + c.adults().size() + " adult " + shortType + " in the pen; keep=" + keep,
					"breed them first (livestock action=breed), or lower keep");
			}
		} else if (action == LivestockTask.Action.SHEAR) {
			if (c.shearable().isEmpty()) {
				return ToolResult.error(ErrorCode.NOT_FOUND, pre.add(where), "no sheep with wool in the pen",
					"sheared sheep regrow wool by eating grass; check back later");
			}
			if (Inv.countWithOffhand(p, Items.SHEARS) == 0) return missingItem(Items.SHEARS, 0, 1);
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
			int maxPairs = blockagent.core.LivestockPlan.breedPairsQuota(c.adults().size(), foodCount, null, creative);
			wanted = count == null ? maxPairs : count;
			pre.put("food_count", foodCount);
		}
		java.util.function.Predicate<ItemStack> breedFood = food;
		java.util.function.Predicate<ItemStack> herdLure = c.adults().isEmpty() ? null : HerdTask.lure(c.adults().getFirst());
		java.util.function.Predicate<ItemStack> avoidAtGate = breedFood == null ? herdLure
			: herdLure == null ? breedFood : s -> herdLure.test(s) || breedFood.test(s);
		pre.putIf(!inside, "gate", pen.gate() == null ? null : Fmt.pos(pen.gate()));
		return a.tasks.start(new LivestockTask(a, mc.level, type, pen, action, wanted, keep, avoidAtGate, breedFood, inside, LivestockTask.animalsInside(mc, pen)),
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
		for (Entity x : mc.level.getEntities(mc.player, mc.player.getBoundingBox().inflate(range), x -> x.isAlive() && pred.test(x))) {
			double d = x.distanceTo(mc.player);
			if (d <= range && d < bestD) {
				bestD = d;
				best = x;
			}
		}
		return best;
	}

	/** trade：找商人(可用 id、種類或村民職業指定)並擋下一定開不了交易畫面的情況(幼年、睡覺、沒職業或傻子)。 */
	private static ToolResult trade(Agent a, Minecraft mc, String target, boolean list, int offer, int count, boolean replace) {
		java.util.function.Predicate<Entity> merchant = x -> x instanceof net.minecraft.world.entity.npc.villager.AbstractVillager;
		String job = target == null ? null : professionName(target);
		Entity e;
		if (target == null || job != null) {
			java.util.function.Predicate<Entity> wanted = job == null ? merchant
				: x -> x instanceof net.minecraft.world.entity.npc.villager.Villager v && Fmt.profession(v).equals(job);
			// 先挑現在就能交易的；都不行時退回最近的那個，讓下面的檢查說明為什麼不行(睡覺、傻子…)
			e = nearestWithin(mc, TRADE_RANGE, wanted.and(Tools::tradable));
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
		return a.tasks.start(new TradeTask(a, e, mode, offer, count), replace, who.toString());
	}

	/** barter：確認有金錠、有金甲可穿，再挑成年、不生氣的豬布林(沒指定時先挑手上沒在看別的金錠、最近的)。 */
	private static ToolResult barter(Agent a, Minecraft mc, String target, int count, boolean replace) {
		LocalPlayer p = mc.player;
		int gold = Inv.count(p, Items.GOLD_INGOT);
		if (gold < 1) return missingItem(Items.GOLD_INGOT, 0, count);
		boolean armored = blockagent.game.combat.Threats.hasPiglinSafeArmor(p);
		if (!armored && Inv.pickPiglinSafeArmor(p) < 0) {
			return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("armor", "none"),
				"need to wear a piece of gold armor to barter (piglins attack players without one)",
				"craft golden_boots (4 gold_ingot) or a golden_helmet (5)");
		}
		int range = (int) BarterTask.RANGE;
		Piglin e;
		if (target == null) {
			List<Piglin> ps = mc.level.getEntitiesOfClass(Piglin.class, p.getBoundingBox().inflate(range),
				x -> x.isAlive() && x.distanceTo(p) <= range);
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
		return a.tasks.start(new BarterTask(a, e, count), replace, who.put("gold", gold).toString());
	}

	/** 還沒穿金甲時豬布林本來就會對你有敵意，穿上後才會消，所以不把牠的敵意算進去(任務穿上後再看)。 */
	private static BarterPolicy.Candidate barterCandidate(Piglin x, LocalPlayer p, boolean armored) {
		return new BarterPolicy.Candidate(!x.isBaby(), armored && blockagent.game.combat.Threats.angry(x), BarterTask.admiring(x), x.distanceTo(p));
	}

	private static ToolResult entityNotFound(String target, int range) {
		return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("target", target).put("range", range), "no such entity nearby",
			"get_surroundings for ids, or move closer");
	}

	static BlockPos pos(Args a, String prefix) {
		return new BlockPos(a.integer(prefix + "x"), a.integer(prefix + "y"), a.integer(prefix + "z"));
	}

	/** 區域端點等 "x,y,z" 參數(S3.0b)。 */
	static BlockPos corner(Args a, String name) {
		String[] parts = a.str(name).split("[ ,]+");
		if (parts.length != 3) throw new Args.BadArgument(name + " must be \"x,y,z\"");
		try {
			return new BlockPos(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()), Integer.parseInt(parts[2].trim()));
		} catch (NumberFormatException e) {
			throw new Args.BadArgument(name + " must be \"x,y,z\" (integers)");
		}
	}

	private static Schema xyz(Schema s) {
		return s.integer("x", null, true).integer("y", null, true).integer("z", null, true);
	}

	private static Schema area(Schema s) {
		return s.string("from", "Corner \"x,y,z\"", true).string("to", "Opposite corner \"x,y,z\", inclusive", true);
	}

	private static Schema blueprintPart() {
		return Schema.object().string("from", "Relative \"x,y,z\"", true)
			.string("to", "Relative opposite corner, inclusive; omit for one block", false)
			.string("block", "Block with optional state, e.g. oak_stairs[facing=north]; air = keep empty", true);
	}

	static ToolResult tooFar(BlockPos p) {
		return ToolResult.error(ErrorCode.PATH_BLOCKED, Kv.of().put("pos", Fmt.pos(p)), "out of reach", "goto closer first");
	}

	private static ToolResult invalidBlockTarget(BlockPos pos) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(pos)), "position is unloaded or outside the world");
	}

	/** 放置失敗時檢查目標格(含門/床等雙格方塊的配對格)是否被玩家自己或其他實體碰撞箱擋住。 */
	public static boolean entityBlocksPlacement(Minecraft mc, BlockPos pos, BlockState state) {
		var box = new net.minecraft.world.phys.AABB(pos);
		BlockPos companion = RuleGuard.companionCell(state, pos);
		if (companion != null) box = box.minmax(new net.minecraft.world.phys.AABB(companion));
		return !mc.level.getEntitiesOfClass(Entity.class, box, e -> e.isAlive() && e.blocksBuilding).isEmpty();
	}

	private static ToolResult missingItem(Item item, int have, int need) {
		return missingItem(item, have, need, null);
	}

	private static ToolResult missingItem(Item item, int have, int need, ItemMatcher matcher) {
		Kv kv = Kv.of().put("item", Inv.id(item)).put("have", have).put("need", need);
		if (matcher != null && !matcher.isAny()) kv.put("match", matcher.raw());
		return ToolResult.error(ErrorCode.MISSING_MATERIALS, kv, "not enough in inventory");
	}

	/** 物品鍵 {@code id} 或 {@code id[條件]}。 */
	private static ItemMatcher.Spec parseSpec(String raw) {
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

	private static ItemMatcher parseMatch(Args g) {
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

		// ===== 觀察(S3.2) =====
		t.register("get_self", "Own status: pos, dimension, biome, facing, game mode, hp/food/air/xp, effects, held items "
				+ "(durability, enchantments, potion), armor, inventory, task, session, reflexes, time.",
			Hints.READ, Schema.object().build(), args -> observe(mc -> ToolResult.ok(a.observation.self(mc))));
		t.register("get_surroundings", "Nearby summary: ground, light, terrain, biome directions, time, weather, notable blocks "
				+ "with owner (incl. written signs), item frames, mobs per species (nearest id; villager jobs), vehicles, dropped items.",
			Hints.READ, Schema.object().integer("radius", null, false).range(4, 48).def(16)
				.bool("detail", "List more entries", false).def(false).build(),
			args -> {
				Args g = new Args(args);
				int r = g.integer("radius", 16, 4, 48);
				boolean d = g.bool("detail", false);
				return observe(mc -> ToolResult.ok(a.observation.surroundings(mc, r, d)));
			});
		t.register("inspect_area", "Read a box of blocks in the current dimension: per-block pos, state, owner (and sign text), "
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
				return observe(mc -> AreaInspection.inspect(mc.level, a.observation, region, details, filter, offset, limit));
			});
		t.register("find_blocks", "Find the nearest blocks of given types in loaded chunks, with owner.",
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
		t.register("get_players", "Other players in tracking range: pos, direction, held item, armor, recent activity (guessed).",
			Hints.READ, Schema.object().build(), args -> observe(mc -> ToolResult.ok(a.observation.players(mc))));
		t.register("get_advancements", "Your advancements as the game shows them (like the advancement screen): done/visible per tab and "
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
		t.register("get_chat", "Recent public chat, verbatim (private messages never appear).",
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
		t.register("get_task", "Current background task and progress, or the latest result if idle. Pass task_id to look up a specific task.",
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

		// ===== 叫醒(S5.1) =====
		t.register("wait_events", "Wait for game events (long poll). task_only=true returns as soon as the current task ends; "
				+ "progress events do not wake it.",
			Hints.READ, Schema.object().integer("max_wait_sec", null, false).range(1, 120).def(30)
				.bool("task_only", null, false).def(false).build(),
			args -> {
				Args g = new Args(args);
				int requested = g.integer("max_wait_sec", 30, 1, 120);
				boolean taskOnly = g.bool("task_only", false);
				if (a.session.state() == blockagent.core.Session.State.ENDED && a.events.size() == 0) {
					return ToolResult.error(ErrorCode.SESSION_ENDED, "session ended", "end your turn");
				}
				boolean running = a.session.state() == blockagent.core.Session.State.RUNNING;
				boolean hasTask = a.tasks.current() != null;
				boolean hasReflex = a.reflexes.active() != null;
				int sec = effectiveWaitSec(requested, running, hasTask, hasReflex);
				String res = awaitTask(a, "wait_events", "wait_events", sec, taskOnly, 0);
				if (sec < requested && res.startsWith("OK no_events")) {
					res += " | hint=idle (no task running); check status or act";
				}
				return ToolResult.ok(res);
			});

		// ===== 發言(S6) =====
		t.register("say", "Say something in game chat ([AI] prefix is added). Must not start with /. Rate-limited.",
			Hints.CHAT, Schema.object().string("text", "Message, in the language the players use", true).build(),
			args -> {
				String text = new Args(args).str("text");
				return act(a, mc -> {
					ChatPolicy.Rejected rej = a.chat.say(text);
					if (rej == null) return ToolResult.ok("OK said");
					return ToolResult.error(ErrorCode.valueOf(rej.code()), rej.reason());
				});
			});

		// ===== 記憶(S4.8) =====
		t.register("memory_read", "Read this world's memory.", Hints.READ, Schema.object().build(),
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
		t.register("memory_write", "Write one memory entry; the same key overwrites, so write the whole entry. Only these keys: "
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
		t.register("memory_delete", "Delete one memory entry.", new Hints(false, true, true, false),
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

		// ===== 計畫(S5.6) =====
		t.register("plan", "Your current plan (kept by the mod; a fresh result from request_plan replaces it). "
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
								a.planChanged();
								next = a.plan.current();
								suffix = a.planSuffix();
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
							a.planChanged();
							suffix = a.planSuffix();
						}
						return ToolResult.ok(Kv.of("OK plan_set") + suffix);
					}
					case "clear" -> {
						synchronized (a.plan) {
							if (!a.memory.loaded()) return notInWorld();
							a.plan.clear();
							a.planChanged();
						}
						return ToolResult.ok("OK plan_cleared");
					}
					default -> throw new Args.BadArgument("action must be show, done, set or clear");
				}
			});

		// ===== 反射開關(S9.4) =====
		t.register("list_reflexes", "List reflexes and whether each is on.", Hints.READ, Schema.object().build(),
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
		t.register("set_reflex", "Turn one reflex on or off (all reset to on in a new session).", Hints.IDEMPOTENT,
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

		// ===== 基本動作 =====
		t.register("stop", "Stop the current background task.", Hints.IDEMPOTENT, Schema.object().build(),
			args -> act(a, mc -> {
				ToolResult busy = a.tasks.reflexBusy();
				if (busy != null) return busy;
				var cur = a.tasks.current();
				if (cur != null) ToolRegistry.setCurrentTaskId(cur.id());
				a.tasks.cancel("stopped by AI");
				Bari.stopAll();
				return ToolResult.ok(cur != null ? Kv.of("OK stopped").put("task", cur.name()).toString() : "OK no_task");
			}));
		t.register("set_status", "Set the one sentence the user sees on the HUD under the task line: what you are doing and why, "
				+ "in the user's language. It stays until you set another; empty clears.",
			Hints.IDEMPOTENT, Schema.object().string("text", "Max " + STATUS_TEXT_MAX + " chars", true).build(),
			args -> {
				a.setStatusText(hudText(new Args(args).str("text"), STATUS_TEXT_MAX));
				return ToolResult.ok("OK status_set");
			});
		taskTool(t, a, "goto", "Walk to a position. Omit y to follow the terrain (good for rough terrain): near the target it only accepts existing "
			+ "spots to stand on (or float on water) within range, on the layer closest to your height (reported as layer_y); "
			+ "give y for another level. Refused when every column within range is void.",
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
						ToolResult r = a.tasks.start(new GotoTask(a, "goto", new GoalNear(p, range), Fmt.pos(p), p), replace, null);
						if (r.isOk()) warnHostileDestination(a, mc, x, p.getY(), z);
						return r;
					});
				}
				return act(a, mc -> {
					var goal = new GotoTask.GoalNearXZ(x, z, range);
					if (goal.overVoid(GotoTask.columns(mc.level))) {
						return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("target", x + ",~," + z).put("range", range),
							"the target is over the void: no block in any column within range",
							"pick a target on land; walking toward it only reaches the nearest island edge");
					}
					ToolResult r = a.tasks.start(new GotoTask(a, "goto", goal, x + ",~," + z, x, null, z), replace, null);
					if (r.isOk()) warnHostileDestination(a, mc, x, null, z);
					return r;
				});
			});
		taskTool(t, a, "goto_block", "Walk next to the nearest block of a type.",
			Hints.ACTION, Schema.object().string("type", "Block id or group", true).integer("radius", null, false).range(4, 96).def(48),
			args -> {
				Args g = new Args(args);
				List<Block> blocks = parseBlockGroup(g.str("type"));
				int r = g.integer("radius", 48, 4, 96);
				return act(a, mc -> {
					List<BlockPos> found = Moves.scan(mc, blocks, r, 1, null);
					if (found.isEmpty()) return notFoundBlocks(g.str("type"), r);
					BlockPos p = found.getFirst();
					return a.tasks.start(new GotoTask(a, "goto_block", new GoalGetToBlock(p), Fmt.pos(p), p), g.bool("replace", false),
						Kv.of().put("target", RuleGuard.shortId(mc.level.getBlockState(p))).put("pos", Fmt.pos(p)).toString());
				});
			});
		t.register("look_at", "Turn to look at a position.", Hints.IDEMPOTENT, xyz(Schema.object()).build(),
			args -> {
				BlockPos p = pos(new Args(args), "");
				return actExclusive(a, "look_at", mc -> {
					Moves.lookAt(mc.player, Vec3.atCenterOf(p));
					return ToolResult.ok(Kv.of("OK looking").put("pos", Fmt.pos(p)).put("face", Fmt.facing(mc.player.getYRot())));
				});
			});
		taskTool(t, a, "break_block", "Break one block within reach (usually a few seconds). Optional tool_match selects a specific "
				+ "tool by enchantment/durability (e.g. silk_touch, fortune).",
			Hints.DESTRUCTIVE, xyz(Schema.object())
				.string("tool_match", "Optional tool filter: silk_touch, fortune, efficiency:3, best_dur...", false),
			args -> {
				Args g = new Args(args);
				BlockPos p = pos(g, "");
				boolean replace = g.bool("replace", false);
				ItemMatcher toolMatcher = parseNamedMatch(g, "tool_match");
				return act(a, mc -> {
					boolean direct = BuildCommands.available(mc);
					if (!BuildCommands.validTarget(mc.level, p)) return invalidBlockTarget(p);
					RuleGuard.Verdict v = a.guard.canBreak(mc.level, p);
					if (!v.allowed()) return ToolResult.error(v.code(), Kv.of().put("pos", Fmt.pos(p)), v.reason(), v.hint());
					BlockState before = mc.level.getBlockState(p);
					// 容器等方塊保留原版玩家挖掘的物品掉落與方塊實體處理。
					if (direct && !before.hasBlockEntity()) {
						return a.tasks.start(new CommandBlockTask(a, mc.level, p, before, Blocks.AIR.defaultBlockState()), replace, null);
					}
					if (!Moves.canReach(mc.player, p)) return tooFar(p);
					if (!toolMatcher.isAny() && !Creative.isCreative(mc)
						&& Inv.findBestMiningTool(mc.player, before, toolMatcher, true) < 0) {
						return ToolResult.error(ErrorCode.MISSING_TOOL,
							Kv.of().put("block", RuleGuard.shortId(before)).put("tool_match", toolMatcher.raw()),
							"no suitable tool matching " + toolMatcher.raw() + " in inventory",
							"equip or craft a matching tool, or omit tool_match");
					}
					return a.tasks.start(new BreakTask(a, p, toolMatcher), replace, null);
				});
			});
		taskTool(t, a, "place_block", "Place a block item at a position within reach, next to a solid face; waits for server "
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
		t.register("use_block", "Right-click a block within reach: doors, switches, containers, composter (collect ready bone_meal), "
				+ "or read a book on a lectern; reports open/powered/lit/level or book contents when applicable.",
			Hints.ACTION, xyz(Schema.object()).build(),
			args -> {
				BlockPos p = pos(new Args(args), "");
				ToolResult r = actExclusiveConfirmed(a, "use_block", mc -> useBlock(a, mc, p));
				if (r.isOk() && "running".equals(statusOf(r))) return r.withSuffixHandled(awaitTask(a, "task_wait", "use_block", 10, true, startedTaskId(r)));
				return r;
			});
		t.register("equip", "Equip an item to the main hand, off hand, or an armor slot; pass item=\"none\" with "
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
				return actExclusive(a, "equip", mc -> equip(mc, item, slot, matcher));
			});
		taskTool(t, a, "eat", "Eat food or drink a consumable (potion, milk_bucket, honey_bottle). Omit item to pick the best safe food.",
			Hints.ACTION, Schema.object().string("item", null, false)
				.string("match", "Attribute filter, e.g. fire_resistance, potion=long_night_vision", false),
			args -> {
				Args g = new Args(args);
				Item item = g.has("item") ? parseItem(g.str("item")) : null;
				ItemMatcher matcher = parseMatch(g);
				boolean replace = g.bool("replace", false);
				return act(a, mc -> startEat(a, mc, item, matcher, replace));
			});
		taskTool(t, a, "attack", "Hit a mob once within reach (entity id, or type = nearest within 16). To fight until it dies, use hunt. "
				+ "For end_crystal, get near the pillar top first. The task finds a safe position and can place one block as cover "
				+ "before hitting the crystal. It refuses if the blast is unsafe.",
			Hints.DESTRUCTIVE, Schema.object().string("target", "Entity id (e.g. \"1538\") or type (e.g. zombie, end_crystal)", true),
			args -> {
				Args g = new Args(args);
				String target = g.strOrInt("target");
				boolean replace = g.bool("replace", false);
				return act(a, mc -> attack(a, mc, target, replace));
			});
		taskTool(t, a, "hunt", "Track a mob, kill it and pick up keepable drops. Same tactics as the self_defense reflex "
				+ "(hit-and-back on creepers, shield toward ranged mobs, bow at range if you have bow and arrows). "
				+ "target=ender_dragon (in the End) fights the dragon: shoots it in flight, melees its head when it perches. "
				+ "Animals inside a fenced pen you are outside of are refused with the matching livestock call.",
			Hints.DESTRUCTIVE, Schema.object().string("target", "Entity id or type (nearest within 48), e.g. sheep", true),
			args -> {
				Args g = new Args(args);
				String target = g.strOrInt("target");
				boolean replace = g.bool("replace", false);
				return act(a, mc -> {
					// 終界龍(S4.2o)：AI 明講要打的是龍，改用龍戰打法，不受 48 格限制
					Entity dragon = resolveEntity(mc, target, DRAGON_RANGE, x -> x instanceof EnderDragon);
					if (dragon != null || norm(target).equals("minecraft:ender_dragon")) return startDragon(a, mc, (EnderDragon) dragon, target, replace);
					Entity e = resolveEntity(mc, target, 48, x -> x instanceof LivingEntity && x != mc.player);
					if (!(e instanceof LivingEntity mob) || !mob.isAlive()) return entityNotFound(target, 48);
					var verdict = a.guard.canAttack(mob);
					if (!verdict.allowed()) return ToolResult.error(verdict.code(), Kv.of().put("target", target), verdict.reason(), verdict.hint());
					if (mob instanceof net.minecraft.world.entity.animal.Animal && !blockagent.game.combat.Threats.isHostileType(mob)) {
						ToolResult penned = useLivestock(mc, mob, "cull");
						if (penned != null) return penned;
					}
					return a.tasks.start(new HuntTask(a, mob), replace,
						Kv.of().put("target", Fmt.entityId(mob)).put("id", mob.getId()).toString());
				});
			});
		t.register("drop", "Drop items from the inventory (incl. offhand), optionally facing a position or filtered by match.",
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

		t.register("creative_take", "Creative mode only: take items from the creative inventory into your inventory.",
			Hints.ACTION, Schema.object().string("item", null, true).integer("count", null, false).range(1, 64 * 36).def(1).build(),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				int count = g.integer("count", 1, 1, 64 * 36);
				return actExclusive(a, "creative_take", mc -> Creative.take(mc, item, count));
			});

		// ===== 高階命令(S4.1、S4.4) =====
		taskTool(t, a, "clear_area", "Walk over and clear natural blocks of given types in a box, like a normal player. "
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
		taskTool(t, a, "mine", "Find blocks, walk there, mine and pick them up until count is reached. Checks tool and inventory "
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
					List<BlockPos> found = Moves.scan(mc, blocks, r, count, p -> a.guard.canBreak(mc.level, p).allowed());
					if (found.isEmpty() && !search) return notFoundBlocks(label, r);
					List<String> warnings = new ArrayList<>();
					if (found.size() < count) warnings.add(search ? "not enough loaded; will search outward" : "not enough loaded; may stop early");
					if (!creative && toolMatcher.isAny() && !st.requiresCorrectToolForDrops()) {
						var tag = st.is(BlockTags.MINEABLE_WITH_AXE) ? ItemTags.AXES
							: st.is(BlockTags.MINEABLE_WITH_SHOVEL) ? ItemTags.SHOVELS : null;
						if (tag != null && Inv.find(mc.player, stack -> stack.is(tag)) < 0) warnings.add("no " + toolHint(st) + " in inventory");
					}
					Kv pre = Kv.of().put("found", found.size() + (found.size() >= count ? "+" : ""))
						.putIf(!warnings.isEmpty(), "warn", String.join("; ", warnings)).raw(Creative.noDropsNote(mc));
					return a.tasks.start(new MineTask(a, blocks, label, count, r, search, toolMatcher), g.bool("replace", false), pre.toString());
				});
			});
		taskTool(t, a, "dig_tunnel", "Dig a stepped 1x3 downward staircase (stairs_down), 1x3 upward staircase (stairs_up), or 1x2 flat "
				+ "tunnel (flat) step by step. Checks ahead for lava, water, drops, protected blocks and optional stop_on ores before "
				+ "swinging, places torches every torch_every steps (torch_every=0 is limited to 12 steps), and reports all ores exposed along the tunnel.",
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
		taskTool(t, a, "craft", "Craft items. Prefers a reachable or owned crafting table; can place one nearby from inventory "
				+ "materials. Missing materials are reported up front; it never gathers.",
			Hints.ACTION, Schema.object().string("item", null, true).integer("count", null, false).range(1, 64 * 9).def(1),
			args -> {
				Args g = new Args(args);
				Item item = parseItem(g.str("item"));
				int count = g.integer("count", 1, 1, 64 * 9);
				return act(a, mc -> {
					String id = BuiltInRegistries.ITEM.getKey(item).toString();
					BlockPos table = CraftTask.findTable(a, mc);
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
						// 材料在副手(R12)：先做純檢查，通過 BUSY 後再於 CraftTask.start 換回主背包(工作台畫面沒有副手格)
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
						: table != null ? Kv.of().put("uses", "table").put("table", Fmt.pos(table)).put("owner", Fmt.owner(a, table, mc.level.getBlockState(table)))
						: Kv.of().put("uses", "new_table");
					return a.tasks.start(new CraftTask(a, plan, id, count, table, pullOffhandKeep), g.bool("replace", false), pre.toString());
				});
			});
		taskTool(t, a, "smelt", "Load input and fuel into furnaces, blast_furnaces or smokers within 32 blocks (fast ones first; "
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
		taskTool(t, a, "build_wall", "Build a straight wall between two points (same x or same z), height blocks up from the lower "
				+ "point. Clears blocking natural blocks first by default (protecting artificial and others' blocks); pass clear_natural=false "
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
					return observe(mc -> BuildPreflight.inspect(a, mc, design).preview("design=wall", offset));
				}
				return act(a, mc -> build(a, mc, "build_wall", "牆", design, g.bool("replace", false)));
			});
		taskTool(t, a, "build_house", "Build a livable house (walls, windows, flat roof, door; keeps natural ground by default and fills only dips, pass floor to pave) fitted to the "
				+ "terrain; refuses if the ground varies more than 3. Saved as a blueprint: the id and origin are in the result, resume with "
				+ "build_blueprint. Pass id to regenerate it with changed params. Touches only natural blocks and its own blocks. "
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
		taskTool(t, a, "build_blueprint", "Save, build, show, modify or demolish multi-block blueprints. Building only touches "
				+ "natural blocks and blocks this blueprint placed. Kept after missing materials; resume by id. For a plain "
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
		taskTool(t, a, "till_and_plant", "Till natural dirt or grass and plant seeds. Use ground-level y. Clears natural grass and flowers "
				+ "in the way, and digs one-block water holes where the field is out of reach of water (uses water buckets, "
				+ "refilling empty ones from nearby water). Reports cells left dry and why cells were skipped. "
				+ "Leave an empty adjacent cell over soil for melons/pumpkins to grow.",
			Hints.ACTION, area(Schema.object()).enumString("seed", null, true, "wheat_seeds", "carrot", "potato", "beetroot_seeds", "melon_seeds", "pumpkin_seeds"),
			args -> {
				Args g = new Args(args);
				BlockPos c1 = corner(g, "from"), c2 = corner(g, "to");
				Item seed = parseItem(g.str("seed"));
				if (!FarmTask.CROP_OF.containsKey(seed)) throw new Args.BadArgument("unsupported seed: " + g.str("seed"));
				return act(a, mc -> tillAndPlant(a, mc, c1, c2, seed, g.bool("replace", false)));
			});
		taskTool(t, a, "plant", "Plant saplings, sugar cane, bamboo, nether wart, sweet berries or cactus on the ground in an area, "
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
				if (!PlantTask.SUPPORTED.contains(item)) throw new Args.BadArgument("cannot plant " + g.str("item") + " with this tool");
				PlantTask.TwoByTwo grows = PlantTask.twoByTwo(item);
				boolean group = g.bool("two_by_two", grows == PlantTask.TwoByTwo.REQUIRED);
				if (group && grows == PlantTask.TwoByTwo.NO) throw new Args.BadArgument(Inv.id(item) + " does not grow from 2x2 groups");
				if (!group && grows == PlantTask.TwoByTwo.REQUIRED) throw new Args.BadArgument(Inv.id(item) + " only grows from 2x2 groups");
				int min = PlantTask.minSpacing(item, group);
				int spacing = g.integer("spacing", min, 1, PlantTask.MAX_SPACING);
				if (spacing < min) throw new Args.BadArgument("spacing must be at least " + min + " here");
				AreaInspection.Region.between(c1, c2).volume(); // 太大的區域會卡住 client thread(H12)
				return act(a, mc -> plant(a, mc, c1, c2, item, spacing, group, g.bool("replace", false)));
			});
		taskTool(t, a, "light_area", "Find where monsters can spawn in a box by the vanilla light and floor rules of this dimension "
				+ "(always = dark even by day, night = only at night or in thunderstorms), then place torches or lanterns until no "
				+ "lightable spot is left; each next light covers the most dark spots. The y range covers the standing cells (one above "
				+ "the floor). Lights go only on your own or natural floors, never on someone else's build. dry_run=true only lists "
				+ "the spots and a light estimate (also while paused).",
			Hints.ACTION, area(Schema.object()).enumString("item", null, false, LightScan.itemIds().toArray(String[]::new)).def("torch")
				.bool("dry_run", null, false).def(false),
			args -> {
				Args g = new Args(args);
				var region = AreaInspection.Region.between(corner(g, "from"), corner(g, "to"));
				region.volume(); // 太大的區域會卡住 client thread(H12)
				Item item = parseItem(g.str("item", "torch"));
				if (!LightScan.LIGHTS.contains(item)) throw new Args.BadArgument("item must be one of " + String.join(", ", LightScan.itemIds()));
				if (g.bool("dry_run", false)) {
					return observe(mc -> lightScan(a, mc, region, item));
				}
				return act(a, mc -> lightArea(a, mc, region, item, g.bool("replace", false)));
			});
		taskTool(t, a, "harvest", "Harvest ripe crops you planted: farmland crops and nether wart (replanted), fruits of your melon or "
				+ "pumpkin stems (stems kept), the growth above your sugar cane, bamboo or cactus (bottom block kept to regrow) and sweet "
				+ "berries (bush kept). Reports harvests per crop and counts of unripe plants and plants of others.",
			Hints.ACTION, area(Schema.object()).bool("replant", null, false).def(true),
			args -> {
				Args g = new Args(args);
				BlockPos c1 = corner(g, "from"), c2 = corner(g, "to");
				// 作物可能比給的高度低一格或高兩格；from/to 的 y 誰大都一樣(H12)，先擋極端整數溢位(P3-M10)
				var box = AreaInspection.Region.between(c1, c2);
				if (box.min().getY() == Integer.MIN_VALUE || box.max().getY() > Integer.MAX_VALUE - 2) {
					throw new Args.BadArgument("y coordinate out of supported range");
				}
				var scan = new AreaInspection.Region(box.min().below(), box.max().above(2));
				scan.volume();
				return act(a, mc -> {
					var survey = HarvestTask.survey(a, mc.level, scan.positions());
					Kv counts = Kv.of().putIf(survey.unripe() > 0, "unripe", survey.unripe()).putIf(survey.others() > 0, "others", survey.others());
					if (survey.targets().isEmpty()) {
						return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("from", Fmt.pos(c1)).put("to", Fmt.pos(c2)).add(counts),
							"no ripe crops you planted in this area", "wait for crops to grow, or check the area with inspect_area");
					}
					var fences = HarvestTask.fences(mc.level, survey.targets(), mc.player.blockPosition());
					return a.tasks.start(new HarvestTask(a, mc.level, survey.targets(), g.bool("replant", true), fences), g.bool("replace", false),
						Kv.of().put("ripe", survey.targets().size()).put("crops", Kv.counts(survey.crops())).add(counts).add(fences.report()).toString());
				});
			});
		taskTool(t, a, "sleep", "Walk to a bed and sleep; night or thunderstorm only. Omit x,y,z to use the nearest free bed within "
				+ "32 blocks (anyone's).",
			Hints.ACTION, Schema.object().integer("x", null, false).integer("y", null, false).integer("z", null, false),
			args -> {
				Args g = new Args(args);
				BlockPos chosen = g.has("x") ? pos(g, "") : null;
				return act(a, mc -> sleep(a, mc, chosen, g.bool("replace", false)));
			});

		// ===== 跟其他玩家、生物、載具互動 =====
		taskTool(t, a, "follow", "Follow a player at a distance until time is up, they vanish, stop, or pause. Only when you decide to.",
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
					return a.tasks.start(new FollowTask(a, name, dist, sec), g.bool("replace", false), null);
				});
			});
		taskTool(t, a, "use_on_entity", "Walk to a mob and right-click it holding an item: shear, breed, leash, milk... Omit item "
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
					var v = a.guard.canInteract(e);
					if (!v.allowed()) return ToolResult.error(v.code(), Kv.of().put("target", target), v.reason(), v.hint());
					String livestock = livestockAction(e, item);
					ToolResult penned = livestock == null ? null : useLivestock(mc, e, livestock);
					if (penned != null) return penned;
					return a.tasks.start(new UseEntityTask(a, e, item), g.bool("replace", false),
						Kv.of().put("target", Fmt.entityId(e)).put("id", e.getId()).toString());
				});
			});
		taskTool(t, a, "herd", "Bring nearby untamed animals of one type into a pen. method=food walks them in holding a food they "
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
				region.volume(); // 太大的區域會卡住 client thread(H12)
				int count = g.integer("count", 2, 1, HerdTask.MAX_COUNT);
				HerdTask.Method method = g.has("method") ? HerdTask.Method.valueOf(g.str("method").toUpperCase(java.util.Locale.ROOT)) : null;
				boolean tie = g.bool("tie", false);
				if (tie && method == HerdTask.Method.FOOD) throw new Args.BadArgument("tie=true needs method=lead");
				return act(a, mc -> herd(a, mc, type, region, count, tie ? HerdTask.Method.LEAD : method, tie, g.bool("replace", false)));
			});
		taskTool(t, a, "livestock", "Work a batch of animals of one type inside a pen. action=cull kills adults for meat and leaves "
				+ "keep adults (default 2) and all babies; prefers an axe, and with a sword only jump-crits when other animals stand "
				+ "next to the target (no sweep). action=shear shears every sheep with wool (needs shears). action=breed feeds pairs of "
				+ "adults with their breeding food (cow, mooshroom, sheep, pig, chicken, rabbit, goat; count is in pairs). You put lure "
				+ "food away, enter through a fence gate on the pen edge and close it behind you, pick up each animal's drops inside "
				+ "the pen, then put food away, walk out and close the gate; started inside the pen, you stay inside. from/to = any block of the pen's inside at the ani"
				+ "mals' standing height (one is enough): a fenced pen of any shape is found from there, and walls or cliffs may close some sides; if nothing closes it, the from/to box itself is the pen. Reports killed, sheared or pairs, picked, adults_left, babies_left, "
				+ "escaped, and drops_left for drops outside the pen or out of reach.",
			Hints.DESTRUCTIVE, area(Schema.object()).enumString("action", null, true, "cull", "shear", "breed")
				.string("target", "Animal type, e.g. cow; default sheep for shear", false)
				.integer("count", "Default 1 for cull, all with wool for shear, all possible pairs for breed", false).range(1, HerdTask.MAX_COUNT)
				.integer("keep", null, false).range(0, HerdTask.MAX_COUNT).def(blockagent.core.LivestockPlan.DEFAULT_KEEP),
			args -> {
				Args g = new Args(args);
				var action = LivestockTask.Action.valueOf(g.str("action").toUpperCase(java.util.Locale.ROOT));
				String type = norm(g.has("target") ? g.str("target") : action == LivestockTask.Action.SHEAR ? "sheep" : "");
				var region = AreaInspection.Region.between(corner(g, "from"), corner(g, "to"));
				region.volume(); // 太大的區域會卡住 client thread(H12)
				Integer count = g.has("count") ? g.integer("count", 1, 1, HerdTask.MAX_COUNT) : null;
				int keep = g.integer("keep", blockagent.core.LivestockPlan.DEFAULT_KEEP, 0, HerdTask.MAX_COUNT);
				return act(a, mc -> livestock(a, mc, action, type, region, count, keep, g.bool("replace", false)));
			});
		taskTool(t, a, "mount", "Walk to and ride a boat, minecart or similar. The driver steers; you never drive. Dismount before walking. "
				+ "Tamed horses (anyone's, yours too), villagers and wandering traders are blocked.",
			Hints.ACTION, Schema.object().string("target", "Entity id or type, e.g. oak_boat", true),
			args -> {
				Args g = new Args(args);
				String target = g.strOrInt("target");
				return act(a, mc -> {
					Entity e = resolveEntity(mc, target, 24, x -> x != mc.player && !(x instanceof net.minecraft.world.entity.player.Player));
					if (e == null || !e.isAlive()) return entityNotFound(target, 24);
					if (mc.player.getVehicle() == e) return ToolResult.ok(Kv.of("OK already_riding").put("target", Fmt.entityId(e)).put("id", e.getId()));
					var v = a.guard.canInteract(e);
					if (!v.allowed()) return ToolResult.error(v.code(), Kv.of().put("target", target), v.reason(), v.hint());
					return a.tasks.start(new MountTask(a, e), g.bool("replace", false), null);
				});
			});
		taskTool(t, a, "trade", "Trade with a villager or wandering trader within 32 blocks (target = id, type or a villager profession such as "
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
		taskTool(t, a, "barter", "Barter with a piglin within 16 blocks (target = id or type; omit for the nearest calm adult). "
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
		taskTool(t, a, "portal", "Nether and End portals. build: make and light a nether portal; needs 10 obsidian, 4 plain blocks "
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
		taskTool(t, a, "dismount", "Get off a boat, minecart or similar (usually under 1 s).", Hints.IDEMPOTENT, Schema.object(),
			args -> act(a, mc -> a.tasks.start(new DismountTask(a), new Args(args).bool("replace", false), null)));
		t.register("use_item", "Use an item (incl. offhand): on the block at x,y,z within reach (fill/pour bucket, flint_and_steel, "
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
				if (p == null && (Projectiles.isThrowable(item) || item instanceof net.minecraft.world.item.TridentItem)) {
					return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)), "use shoot to throw this",
						"shoot item=" + Inv.id(item) + " with a target or x,y,z (aims along the real arc and checks the line of fire)");
				}
				if (p == null && item == Items.ENDER_EYE) {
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
		taskTool(t, a, "write_sign", "Write one side of your own sign at x,y,z (walks to that side, opens the editor, types, confirms). "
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
				return act(a, mc -> WriteSignTask.start(a, mc, p, slot, text, replace));
			});
		taskTool(t, a, "write_book", "Write a writable_book (book and quill) in your inventory: text flows onto pages automatically "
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
				return act(a, mc -> WriteBookTask.start(a, mc, text, title, append, replace));
			});
		taskTool(t, a, "shoot", "Aim and shoot or throw at a mob/end_crystal (target) or a block (x,y,z): bow, crossbow, trident, snowball, egg, "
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
					ToolResult err = ShootTask.check(a, mc, item, matcher, e, p, count, plan);
					if (err != null) return err;
					return a.tasks.start(new ShootTask(a, item, matcher, e, p, count), g.bool("replace", false), plan.toString());
				});
			});
		taskTool(t, a, "fish", "Fish at water within 16 blocks from a reachable shore. Needs a fishing rod. "
				+ "An unenchanted rod can take about 6–34s for the first bite in clear open water, plus walking and casting. "
				+ "At the deadline, return catches collected so far, or TIMEOUT if none.",
			Hints.ACTION, Schema.object().integer("count", "Catches", false).range(1, 16).def(1)
				.integer("max_sec", "Active time before stopping new casts; an already reeled catch may still be collected", false)
				.range(FishTask.MIN_SECONDS, 300).def(120),
			args -> {
				Args g = new Args(args);
				int count = g.integer("count", 1, 1, 16), sec = g.integer("max_sec", 120, FishTask.MIN_SECONDS, 300);
				return act(a, mc -> {
					if (Inv.count(mc.player, Items.FISHING_ROD) == 0) {
						return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("need", "fishing_rod"), "no fishing rod in inventory",
							"craft fishing_rod (3 stick + 2 string)");
					}
					return a.tasks.start(new FishTask(a, count, sec), g.bool("replace", false), null);
				});
			});

		taskTool(t, a, "chest", "Walk to a chest, barrel, shulker box or ender chest and list its contents, put items in (incl. "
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
					if (!isChest(st)) {
						return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(p)).put("block", RuleGuard.shortId(st)),
							"not a chest", "find_blocks type=chest,barrel");
					}
					return a.tasks.start(new StationTask(a, mode, p, entries, pullOffhandKeep), g.bool("replace", false), null);
				});
			});
		taskTool(t, a, "deposit", "Store the main inventory into nearby chests and barrels in one go: each item goes to a chest that "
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
					DepositTask.Found found = DepositTask.find(a, mc, radius, others);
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
					return a.tasks.start(new DepositTask(a, found, keeps, forces, others), g.bool("replace", false), plan);
				});
			});
		taskTool(t, a, "enchant", "Use an enchanting table within 32 blocks (prefers own; omit x,y,z to auto-find). action=preview "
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
		taskTool(t, a, "anvil", "Use an anvil within 32 blocks (prefers own; anyone's anvil allowed; omit x,y,z to auto-find). "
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
		taskTool(t, a, "grindstone", "Use a grindstone within 32 blocks (prefers own; omit x,y,z to auto-find) to disenchant an item "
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
		taskTool(t, a, "smithing", "Use a smithing table within 32 blocks (prefers own; anyone's allowed; omit x,y,z to auto-find, "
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
		taskTool(t, a, "stonecut", "Cut stone-type blocks in a stonecutter within 32 blocks (prefers own; anyone's allowed; omit x,y,z "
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
		taskTool(t, a, "brew", "Brew potions in a brewing stand within 32 blocks (omit x,y,z to use an empty one, own first, or place one "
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

	private static ToolResult notFoundBlocks(String type, int radius) {
		return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("type", type).put("radius", radius), "none found in loaded chunks",
			"explore elsewhere, or mine with search=true");
	}

	private static ToolResult findBlocks(Agent a, Minecraft mc, Map<String, List<Block>> groups, int r, int max, int minY, int maxY, boolean sourceOnly) {
		List<String> missing = new ArrayList<>();
		StringBuilder sb = new StringBuilder();
		Vec3 me = mc.player.position();
		for (var en : groups.entrySet()) {
			List<BlockPos> found = Moves.scan(mc, en.getValue(), r, max, minY, maxY, sourceOnly ? p -> mc.level.getFluidState(p).isSource() : null);
			if (found.isEmpty()) {
				missing.add(en.getKey());
				continue;
			}
			if (!sb.isEmpty()) sb.append('\n');
			sb.append(Kv.of().put("type", en.getKey()).put("found", found.size()));
			for (BlockPos p : found) {
				BlockState st = mc.level.getBlockState(p);
				sb.append("\n- ").append(Fmt.rel(Kv.of(RuleGuard.shortId(st)).put("pos", Fmt.pos(p)), me, Vec3.atCenterOf(p))
					.put("owner", Fmt.owner(a, p, st)));
			}
		}
		if (sb.isEmpty()) {
			if (mc.level.dimension().equals(Level.NETHER)
				&& (groups.containsKey("nether_bricks") || groups.containsKey("spawner"))) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("type", String.join(",", missing)).put("radius", r),
					"none found in the spherical scan of loaded chunks", "change height or scan laterally; client chunk loading limits coverage");
			}
			if (minY == Integer.MIN_VALUE && maxY == Integer.MAX_VALUE && !sourceOnly) return notFoundBlocks(String.join(",", missing), r);
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("type", String.join(",", missing)).put("radius", r)
				.putIf(minY != Integer.MIN_VALUE, "min_y", minY).putIf(maxY != Integer.MAX_VALUE, "max_y", maxY)
				.putIf(sourceOnly, "source_only", true), "none found in loaded chunks matching the filters");
		}
		if (!missing.isEmpty()) sb.append('\n').append(Kv.of().put("not_found", String.join(",", missing)).put("radius", r));
		return ToolResult.ok(sb.toString());
	}

	private static CompletableFuture<ToolResult> useBlock(Agent a, Minecraft mc, BlockPos p) {
		if (!Moves.canReach(mc.player, p)) return CompletableFuture.completedFuture(tooFar(p));
		BlockState st = mc.level.getBlockState(p);
		if (st.is(Blocks.LECTERN) && st.getValue(LecternBlock.HAS_BOOK)) {
			return CompletableFuture.completedFuture(a.tasks.start(new LecternReadTask(a, p), false, null));
		}
		Kv at = Kv.of().put("block", RuleGuard.shortId(st)).put("pos", Fmt.pos(p));
		if (a.tracker.placementPending(p)) {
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
		long mark = a.guard.blockMark();
		var r = Moves.useOn(mc, p, Moves.faceToward(mc.player, p));
		var blocked = a.guard.blockedAfter(mark);
		if (blocked != null) return CompletableFuture.completedFuture(ToolResult.error(blocked.code(), at, blocked.reason(), blocked.hint()));
		if (leading > 0) return CompletableFuture.completedFuture(ToolResult.ok(Kv.of("OK used").add(at).put("tying", leading)));
		if (!r.consumesAction()) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, at, "right-click had no effect"));
		}
		if (st.is(Blocks.COMPOSTER)) {
			int wasLevel = st.getValue(ComposterBlock.LEVEL);
			var level = mc.level;
			int seq = ((ClientLevelAccessor) level).blockagent$predictionHandler().currentSequence();
			return a.tracker.confirmBlockChangedAck(level, seq).thenApply(acked -> {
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
			return a.tracker.confirmBlockUpdate(mc.level, p).thenApply(confirm -> {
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
	private static void appendComposter(Kv kv, BlockPos pos, int wasLevel, BlockState state) {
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

	private static ToolResult composterWaitingError(Kv at) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("level", ComposterBlock.MAX_LEVEL),
			"composter is full and composting (ready in ~1s)", "wait ~1s, then use_block to collect bone_meal");
	}

	private static CompletableFuture<ToolResult> placeBlock(Agent a, Minecraft mc, BlockPos p, Item item, boolean replace) {
		if (!(item instanceof BlockItem bi)) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)), "not a block item"));
		}
		// 特殊 BlockItem 和雙格方塊(含 MC 26.3 的 straw_bed、pitcher_plant)會決定附著面或連帶佔用第二格，沿用原版放置。
		boolean direct = bi.getClass() == BlockItem.class
			&& RuleGuard.companionCell(bi.getBlock().defaultBlockState(), BlockPos.ZERO) == null
			&& BuildCommands.available(mc);
		if (!BuildCommands.validTarget(mc.level, p)) return CompletableFuture.completedFuture(invalidBlockTarget(p));
		BlockState cur = mc.level.getBlockState(p);
		direct &= BuildCommands.directAllowed(mc, cur, bi);
		if (!direct && !Moves.canReach(mc.player, p)) return CompletableFuture.completedFuture(tooFar(p));
		RuleGuard.Verdict v = a.guard.canPlaceInto(mc.level, p);
		if (!v.allowed()) return CompletableFuture.completedFuture(ToolResult.error(v.code(), Kv.of().put("pos", Fmt.pos(p)), v.reason(), v.hint()));
		if (!cur.isAir() && !cur.canBeReplaced()) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT,
				Kv.of().put("pos", Fmt.pos(p)).put("block", RuleGuard.shortId(cur)), "position is occupied", "break_block first if it is yours or natural"));
		}
		if (direct) {
			BlockState desired = bi.getBlock().defaultBlockState();
			if (cur == desired) return CompletableFuture.completedFuture(ToolResult.ok(Kv.of("OK already").put("item", Inv.id(item)).put("pos", Fmt.pos(p))));
			return CompletableFuture.completedFuture(a.tasks.start(new CommandBlockTask(a, mc.level, p, cur, desired), replace, null));
		}
		// 不貼箱子、工作台、門、按鈕這類方塊：沒蹲下右鍵會打開介面或切換方塊(P2-1，跟 facing 共用判斷)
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
		if (a.tracker.placementPending(p)) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.BUSY, Kv.of().put("pos", Fmt.pos(p)),
				"still confirming the previous placement here", "retry in a moment"));
		}
		int idx = Inv.findBestWithOffhand(mc.player, item, ItemMatcher.ANY);
		if (idx < 0) return CompletableFuture.completedFuture(missingItem(item, 0, 1));
		// 不是背景任務，但會搶快捷列和視角：照樣尊重進行中的任務和 replace(P2-5)
		ToolResult busy = a.tasks.claim("place_block", replace);
		if (busy != null) return CompletableFuture.completedFuture(busy);
		if ((idx >= 9 || idx == Inv.OFFHAND_SLOT) && mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
		if (!Inv.selectInHandWithOffhand(mc, s -> s.is(item))) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", Inv.id(item)),
				"could not take the item into the hand"));
		}
		BlockPos against = p.relative(support);
		var menu = mc.player.containerMenu;
		long mark = a.guard.blockMark();
		var r = Moves.useOn(mc, against, support.getOpposite());
		if (!r.consumesAction()) {
			var blocked = a.guard.blockedAfter(mark);
			if (blocked != null) return CompletableFuture.completedFuture(ToolResult.error(blocked.code(), Kv.of().put("pos", Fmt.pos(p)), blocked.reason(), blocked.hint()));
			if (entityBlocksPlacement(mc, p, bi.getBlock().defaultBlockState())) {
				return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(p)),
					"position is blocked by your body or another entity", "step back one block and retry"));
			}
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("pos", Fmt.pos(p))
				.put("against", Fmt.pos(against)), "could not place (that face does not accept it)"));
		}
		BlockState predicted = mc.level.getBlockState(p);
		Block expected = predicted != cur && !predicted.isAir() ? predicted.getBlock() : bi.getBlock();
		BlockState expectedState = expected.defaultBlockState();
		var call = ToolRegistry.currentCall();
		return a.tracker.confirmPlacement(mc.level, p, expected).thenApply(confirm -> {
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

	/** place_block 指定 facing/half/sneak(A6、S4.2b)：創造模式能用指令時直接寫進狀態，否則模擬鄰格與點擊高度。 */
	private static ToolResult placeStructured(Agent a, Minecraft mc, BlockPos p, Item item, Direction facing, String half, boolean sneak, boolean replace) {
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
		if (!BuildCommands.validTarget(mc.level, p)) return invalidBlockTarget(p);
		BlockState cur = mc.level.getBlockState(p);
		RuleGuard.Verdict v = a.guard.canPlaceInto(mc.level, p);
		if (!v.allowed()) return ToolResult.error(v.code(), at, v.reason(), v.hint());
		if (!cur.isAir() && !cur.canBeReplaced()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(cur)), "position is occupied",
				"break_block first if it is yours or natural");
		}
		boolean direct = bi.getClass() == BlockItem.class
			&& RuleGuard.companionCell(def, BlockPos.ZERO) == null
			&& BuildCommands.available(mc) && BuildCommands.directAllowed(mc, cur, bi);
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
			return a.tasks.start(new CommandBlockTask(a, mc.level, p, cur, desired), replace, null);
		}
		if (!Moves.canReach(mc.player, p)) return tooFar(p);
		if (a.tracker.placementPending(p)) {
			return ToolResult.error(ErrorCode.BUSY, at, "still confirming the previous placement here", "retry in a moment");
		}
		if (Inv.countWithOffhand(mc.player, item) == 0) return missingItem(item, 0, 1);
		return switch (Facing.solve(mc.level, mc.player, p, bi, facing, half, sneak)) {
			case Facing.Found f -> a.tasks.start(new PlaceTask(a, mc.level, p, item, facing, half, sneak, f.plan()), replace,
				Kv.of().put("against", Fmt.pos(f.plan().hit().getBlockPos())).put("click", f.plan().hit().getDirection().getSerializedName()).toString());
			case Facing.NoFacing _ -> noFacing(at, def);
			case Facing.NoHalf _ -> noHalf(at, def);
			case Facing.NoWay w -> ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.putIf(!w.possible().isEmpty(), "possible", w.possible()),
				facing != null || half != null ? "no adjacent face here can give that placement state"
					: "no adjacent block face here can accept this block",
				sneak ? "place a supporting block on the needed side, or pick another state"
					: "use sneak=true for interactive neighbors, or place a supporting block first");
		};
	}

	private static ToolResult noFacing(Kv at, BlockState st) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(st)), "this block has no facing property",
			"omit facing");
	}

	private static ToolResult noHalf(Kv at, BlockState st) {
		return ToolResult.error(ErrorCode.INVALID_ARGUMENT, at.put("block", RuleGuard.shortId(st)), "this block has no half property",
			"omit half");
	}

	/** use_item(item=ender_eye) 不給座標：丟出去並跟著它飛，回報方向(S4.2m)。 */
	private static ToolResult throwEye(Agent a, Minecraft mc, ItemMatcher matcher) {
		LocalPlayer p = mc.player;
		if (Inv.countWithOffhand(p, Items.ENDER_EYE, matcher) == 0) return missingItem(Items.ENDER_EYE, 0, 1, matcher);
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		if (!Inv.selectBestInHand(mc, Items.ENDER_EYE, matcher)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("item", "ender_eye"), "could not take the item into the hand");
		}
		return a.tasks.start(new EyeThrowTask(a), false, null);
	}

	/** use_item：不給座標且為成書/書與羽毛筆時直接讀內容(S3.2a)；其餘對方塊用或直接使用(支援副手與 match，S4.2d)。 */
	static CompletableFuture<ToolResult> useItem(Agent a, Minecraft mc, Item item, BlockPos pos, ItemMatcher matcher, int page) {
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
		if (pos != null && !BuildCommands.validTarget(mc.level, pos)) return CompletableFuture.completedFuture(invalidBlockTarget(pos));
		if (pos != null && !Moves.canReach(p, pos)) return CompletableFuture.completedFuture(tooFar(pos));
		BlockState was = pos == null ? null : mc.level.getBlockState(pos);
		Kv at = Kv.of().put("item", Inv.id(item)).put("pos", pos == null ? null : Fmt.pos(pos))
			.put("block", was == null ? null : RuleGuard.shortId(was));
		boolean targetComposter = was != null && was.is(Blocks.COMPOSTER);
		int wasComposterLevel = targetComposter ? was.getValue(ComposterBlock.LEVEL) : -1;
		boolean heldCompostable = targetComposter && Inv.stackAt(p, itemIdx).has(DataComponents.COMPOSTABLE);
		// 26.3 ComposterBlock.useItemOn：第 7 層對可堆肥物仍回 SUCCESS，但不扣物品、不送事件也不改方塊。
		if (targetComposter && wasComposterLevel == ComposterBlock.MAX_LEVEL && heldCompostable) {
			return CompletableFuture.completedFuture(composterWaitingError(at));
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
		if (!Inv.selectBestInHand(mc, item, matcher)) {
			return CompletableFuture.completedFuture(ToolResult.error(ErrorCode.INVALID_ARGUMENT,
				Kv.of().put("item", Inv.id(item)), "could not take the item into the hand"));
		}
		var before = Inv.summaryWithOffhand(p);
		long mark = a.guard.blockMark();
		InteractionResult r = InteractionResult.PASS;
		if (bucketHit != null) {
			r = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, bucketHit);
		} else if (pos != null) {
			r = Moves.useOnWithShieldBypass(mc, pos, Moves.exposedFaceToward(mc, pos));
		}
		BlockPos fluidTarget = null;
		if (!r.consumesAction() && a.guard.blockedAfter(mark) == null) {
			if (bucketHit != null) fluidTarget = BucketUse.fluidTarget(mc.level, p, bucket, bucketHit);
			r = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
		}
		var blocked = a.guard.blockedAfter(mark);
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
			return a.tracker.confirmBlockChangedAck(level, seq).thenApply(acked -> {
				if (!acked || mc.level != level || mc.player == null) {
					return ToolResult.ok(Kv.of("OK used").add(at).put("level", wasComposterLevel).put("state_pending", true));
				}
				String change = Inv.diff(before, Inv.summaryWithOffhand(mc.player));
				Kv ok = Kv.of("OK used").add(at).putIf(!change.isEmpty(), "inv_change", change);
				appendComposter(ok, pos, wasComposterLevel, level.getBlockState(pos));
				return ToolResult.ok(ok);
			});
		}
		String change = Inv.diff(before, Inv.summaryWithOffhand(p));
		Kv ok = Kv.of("OK used").add(at).put("fluid_target", fluidTarget == null ? null : Fmt.pos(fluidTarget))
			.putIf(!change.isEmpty(), "inv_change", change);
		if (item == Items.ENDER_EYE && was != null && was.is(Blocks.END_PORTAL_FRAME)) ok.raw(Portals.frameStatus(mc.level, pos, true));
		return CompletableFuture.completedFuture(ToolResult.ok(ok));
	}

	private static BlockHitResult aimBucket(Minecraft mc, BlockPos pos, BucketItem bucket) {
		LocalPlayer player = mc.player;
		// 滿桶優先瞄露出的面。空桶瞄源頭中央，避免射線擦過低於方塊上緣的液面。
		if (bucket.getContent() != Fluids.EMPTY) {
			Moves.lookAt(player, Moves.hit(pos, Moves.exposedFaceToward(mc, pos)).getLocation());
			BlockHitResult hit = BucketUse.hit(mc.level, player, bucket);
			if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos)) return hit;
		}
		Moves.lookAt(player, Vec3.atCenterOf(pos));
		return BucketUse.hit(mc.level, player, bucket);
	}

	/** eat：未指定 item 照 {@link blockagent.core.Survival#pickFood} 挑(ARCHITECTURE §5.3)；指定 item 支援所有帶 CONSUMABLE 的食物與飲品(S4.2c)。 */
	private static ToolResult startEat(Agent a, Minecraft mc, Item item, ItemMatcher matcher, boolean replace) {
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
			var pick = blockagent.core.Survival.pickFood(foods, SurvivalScan.hp(p), SurvivalScan.stopHp(mc, a),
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
		return a.tasks.start(new EatTask(a, chosenItem, matcher, consumable), replace, null);
	}

	/**
	 * 目的地被怪物圍住(在遠程怪射程或近戰怪 8 格內)：尋路會盡量繞開，但目的地本身繞不開，先告訴 AI(S9.1b)。
	 */
	static void warnHostileDestination(Agent a, Minecraft mc, int x, Integer y, int z) {
		String near = a.danger.nearDestination(mc, a.observation.attacker(mc), x, y, z, a.tick());
		if (near.isEmpty()) return;
		a.events.add("destination_hostile", blockagent.core.Event.Level.PROMPT, Kv.of().put("target", x + "," + (y == null ? "~" : y) + "," + z)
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

	static ToolResult equip(Minecraft mc, Item item, String slot, ItemMatcher matcher) {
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
					Inv.swapToOffhand(mc, p.getInventory().getSelectedSlot());
				} else {
					if (!Inv.pullOffhandToMain(mc, s -> false)) {
						return ToolResult.error(ErrorCode.MISSING_MATERIALS, Kv.of().put("free_slots", 0),
							"item is in the offhand and the main inventory is full");
					}
					int idx = Inv.findBest(p, item, matcher);
					if (idx >= 0) Inv.wear(mc, idx);
				}
			} else {
				if ((target != EquipmentSlot.MAINHAND || bestIdx >= 9) && p.containerMenu != p.inventoryMenu) p.closeContainer();
				switch (target) {
					case MAINHAND -> Inv.selectSlotInHand(mc, bestIdx);
					case OFFHAND -> Inv.swapToOffhand(mc, bestIdx);
					default -> Inv.wear(mc, bestIdx);
				}
			}
		}
		if (!Inv.matches(p.getItemBySlot(target), item, matcher)) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, what.put("now", Inv.id(p.getItemBySlot(target))), "item was not equipped");
		}
		return ToolResult.ok(Kv.of("OK equipped").add(what));
	}

	static ToolResult attack(Agent a, Minecraft mc, String target, boolean replace) {
		LocalPlayer p = mc.player;
		Entity e = resolveEntity(mc, target, 16, x -> x instanceof LivingEntity || x instanceof EndCrystal);
		if (e == null || !e.isAlive()) return entityNotFound(target, 16);
		Kv who = Kv.of().put("target", Fmt.entityId(e)).put("id", e.getId());
		if (e instanceof EndCrystal crystal) return CrystalTask.begin(a, mc, crystal, who, replace);
		RuleGuard.Verdict v = a.guard.canAttack(e);
		if (!v.allowed()) return ToolResult.error(v.code(), who, v.reason(), v.hint());
		if (!p.isWithinEntityInteractionRange(e, 0)) {
			return ToolResult.error(ErrorCode.PATH_BLOCKED, who.put("dist", Math.round(e.distanceTo(p))), "out of reach",
				"hunt it, or goto closer first");
		}
		ToolResult busy = a.tasks.claim("attack", replace);
		if (busy != null) return busy;
		Moves.lookAt(p, e.getBoundingBox().getCenter());
		mc.gameMode.attack(p, e);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return ToolResult.ok(Kv.of("OK hit").add(who).put("hp_left", e instanceof LivingEntity le ? Math.round(le.getHealth()) : null));
	}

	private static ToolResult sleep(Agent a, Minecraft mc, BlockPos chosen, boolean replace) {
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
			List<BlockPos> beds = Moves.scan(mc, blocksInTag(BlockTags.BEDS), 32, 16, null);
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
		var bedRule = Observation.bedRule(mc.level, bed, mc.level.getBlockState(bed));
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
		return a.tasks.start(new StationTask(a, StationTask.Mode.SLEEP, bed, List.of(), null), replace,
			Kv.of().put("bed", Fmt.pos(bed)).put("owner", Fmt.owner(a, bed, mc.level.getBlockState(bed))).toString());
	}

	private static ToolResult smeltInspectOrTake(Agent a, Minecraft mc, SmeltTask.Mode mode, BlockPos pos, boolean replace) {
		if (!BuildCommands.validTarget(mc.level, pos)) return invalidBlockTarget(pos);
		BlockState st = mc.level.getBlockState(pos);
		if (!SmeltTask.isFurnaceBlock(st)) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(pos)).put("block", RuleGuard.shortId(st)),
				"not a furnace, blast_furnace or smoker", "find_blocks type=furnaces");
		}
		return a.tasks.start(new SmeltTask(a, mode, List.of(pos), false), replace,
			Kv.of().put("furnace", Fmt.pos(pos)).put("furnace_type", RuleGuard.shortId(st)).toString());
	}

	/** {@code smelt(action=list)} 不帶座標：直接回報登記的批次與預估時間，不走路也不開爐。 */
	private static ToolResult smeltBatchList(Agent a, Minecraft mc) {
		String dim = RuleGuard.dim(mc.level);
		long now = mc.level.getGameTime();
		List<String> lines = new ArrayList<>();
		for (var b : a.smelting.in(dim)) {
			BlockPos p = BlockPos.of(b.pos());
			if (mc.level.isLoaded(p) && !SmeltTask.isFurnaceBlock(mc.level.getBlockState(p))) {
				a.smelting.remove(dim, b.pos()); // 爐子已經不在了
				continue;
			}
			lines.add(SmeltTask.batchText(b, now));
		}
		Kv kv = Kv.of("OK").put("furnaces", lines.size());
		if (!lines.isEmpty()) kv.quoted("batches", String.join("; ", lines)).put("note", "estimate; furnaces only cook while loaded");
		int elsewhere = a.smelting.countOutside(dim);
		if (elsewhere > 0) kv.put("other_dims", elsewhere);
		if (lines.isEmpty()) kv.put("hint", "pass x,y,z to inspect a furnace, or find_blocks type=furnaces");
		return ToolResult.ok(kv);
	}

	/** {@code smelt(action=take)} 不帶座標：依近到遠走訪這個維度登記的批次熔爐收產物。 */
	private static ToolResult smeltTakeAll(Agent a, Minecraft mc, boolean replace) {
		String dim = RuleGuard.dim(mc.level);
		BlockPos me = mc.player.blockPosition();
		List<BlockPos> targets = new ArrayList<>();
		for (var b : a.smelting.in(dim)) targets.add(BlockPos.of(b.pos()));
		if (targets.isEmpty()) {
			return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("other_dims", a.smelting.countOutside(dim)),
				"no loaded furnaces recorded in this dimension", "pass x,y,z of a furnace, or find_blocks type=furnaces");
		}
		targets.sort(java.util.Comparator.comparingDouble(p -> p.distSqr(me)));
		return a.tasks.start(new SmeltTask(a, SmeltTask.Mode.TAKE, targets, true), replace,
			Kv.of().put("furnaces", targets.size()).put("first", Fmt.pos(targets.getFirst())).toString());
	}

	static ToolResult smelt(Agent a, Minecraft mc, Item item, int count, Item fuelArg, boolean replace) {
		String id = BuiltInRegistries.ITEM.getKey(item).toString();
		Recipes.Recipe r = a.recipes.cookingFor(id);
		Item input = item;
		if (r == null) {
			// 給的是產物：找背包(含副手)裡有的原料，優先選數量夠的，都不夠就選最多的(M10、S4.2d)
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
			// 沒有其他燃料時，若原料本身可燃且扣掉要燒的數量後仍有餘量(例如只帶原木燒木炭)，允許用剩餘原料當燃料(S4.2e)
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
		List<BlockPos> furnaces = SmeltTask.findFurnaces(a, mc, supported);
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
		return a.tasks.start(new SmeltTask(a, input, result, count, fuel, furnaces, supported, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult clearArea(Agent a, Minecraft mc, AreaInspection.Region region, Set<Block> blocks, boolean replace) {
		var candidates = new LinkedHashMap<BlockPos, Block>();
		int protectedCount = 0;
		int unloaded = 0;
		for (BlockPos pos : region.positions()) {
			if (!BuildCommands.validTarget(mc.level, pos)) {
				unloaded++;
				continue;
			}
			BlockState state = mc.level.getBlockState(pos);
			if (state.isAir() || !blocks.contains(state.getBlock())) continue;
			if (ClearAreaTask.eligible(a, mc.level, pos, state)) candidates.put(pos.immutable(), state.getBlock());
			else protectedCount++;
		}
		Kv skipped = Kv.of().putIf(protectedCount > 0, "protected", protectedCount).putIf(unloaded > 0, "unloaded", unloaded);
		if (candidates.isEmpty()) {
			return ToolResult.ok(Kv.of("OK done").put("task", "clear_area").put("targets", 0).add(skipped)
				.put("note", "no matching natural blocks"));
		}
		String summary = Kv.of().put("targets", candidates.size()).add(skipped).toString();
		// 創造模式挖掉本來就不會掉落，有指令權限時直接用 /fill 換成空氣(只換開工時看到的原狀態)
		if (BuildCommands.available(mc)) {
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
				return a.tasks.start(new CommandBuildTask(a, mc.level, "clear_area", "天然方塊", air, previous, false, Map.of())
					.clearing().onComplete("cleared", null), replace, summary);
			}
		}
		return a.tasks.start(new ClearAreaTask(a, mc.level, candidates, protectedCount), replace, summary);
	}

	private static ToolResult build(Agent a, Minecraft mc, String name, String what, BuildPreflight.Design design, boolean replace) {
		var check = BuildPreflight.inspect(a, mc, design);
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
			// 創造非指令模式只需要 1 個材料，不能用 fill - missing 反推持有量(P3-M7)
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
			return a.tasks.start(new CommandBuildTask(a, mc.level, name, what, block, check.previous()), replace, summary.raw(skipped).toString());
		}
		String scaffolds = BuildTask.scaffoldPlan(mc);
		return a.tasks.start(new BuildTask(a, name, what, design.bounds().min(), design.bounds().max(),
			check.targets().keySet(), block, check.clearing(), design.reserved()), replace,
			summary.raw(skipped).raw(scaffolds).toString());
	}

	/** till_and_plant：整地檢查、灌溉規劃與種子數量；缺水的格數與原因、要清的植物一併回報。 */
	static ToolResult tillAndPlant(Agent a, Minecraft mc, BlockPos c1, BlockPos c2, Item seed, boolean replace) {
		if (Inv.find(mc.player, s -> s.is(ItemTags.HOES)) < 0) {
			return ToolResult.error(ErrorCode.MISSING_TOOL, Kv.of().put("need", "hoe"), "no hoe in inventory", "craft wooden_hoe or better");
		}
		int y = Math.min(c1.getY(), c2.getY());
		AreaInspection.Region.between(c1.atY(y), c2.atY(y)).volume(); // 太大的區域會卡住 client thread(H12)
		var survey = FarmTask.survey(a, mc.level, c1, c2);
		Kv reasons = Kv.of();
		blockagent.core.PlantLayout.reasons(survey.skipped()).forEach(reasons::put);
		if (survey.cells().isEmpty()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("y", y).add(reasons),
				"no tillable dirt or grass at this y", "set y to the ground level");
		}
		var water = FarmTask.irrigation(a, mc, survey);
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
		return a.tasks.start(new FarmTask(a, mc.level, survey, water, seed, fences), replace, pre.add(fences.report()).toString());
	}

	/** plant：先排好要種的格子並回報略過原因；身上不夠就先種前面幾株(2x2 整組計)。 */
	static ToolResult plant(Agent a, Minecraft mc, BlockPos c1, BlockPos c2, Item item, int spacing, boolean group, boolean replace) {
		var survey = PlantTask.survey(a, mc.level, item, c1, c2, spacing, group);
		Kv reasons = Kv.of();
		blockagent.core.PlantLayout.reasons(survey.skipped()).forEach(reasons::put);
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
		return a.tasks.start(new PlantTask(a, mc.level, item, cells), replace, pre.toString());
	}

	private static ToolResult lightScan(Agent a, Minecraft mc, AreaInspection.Region region, Item item) {
		var scan = LightScan.scan(a, mc.level, region.min(), region.max(), LightScan.block(item));
		BlockPos from = mc.player.blockPosition();
		return ToolResult.ok(Kv.of().put("from", Fmt.pos(region.min())).put("to", Fmt.pos(region.max()))
			.put("dim", mc.level.dimension().identifier().getPath())
			.add(LightScan.summary(mc.level, scan, from, item, LightScan.estimate(scan, from, item))));
	}

	static ToolResult lightArea(Agent a, Minecraft mc, AreaInspection.Region region, Item item, boolean replace) {
		var scan = LightScan.scan(a, mc.level, region.min(), region.max(), LightScan.block(item));
		BlockPos from = mc.player.blockPosition();
		int estimate = LightScan.estimate(scan, from, item);
		Kv summary = LightScan.summary(mc.level, scan, from, item, estimate);
		if (scan.spots().isEmpty()) return ToolResult.ok(summary);
		if (scan.lightable().isEmpty()) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, summary, "no dark spot here can take a light",
				"the dark spots are on someone else's build or occupied; light your own spots with place_block, or tell the owner");
		}
		if (Inv.countWithOffhand(mc.player, s -> s.is(item)) == 0) return missingItem(item, 0, 1);
		return a.tasks.start(new LightAreaTask(a, mc.level, region.min(), region.max(), item, estimate), replace, summary.toString());
	}

	private static ItemMatcher parseNamedMatch(Args g, String key) {
		if (!g.has(key)) return ItemMatcher.ANY;
		try {
			return ItemMatcher.parse(g.str(key));
		} catch (IllegalArgumentException e) {
			throw new Args.BadArgument(e.getMessage());
		}
	}

	private static BlockPos optionalPos(Args g) {
		boolean hx = g.has("x"), hy = g.has("y"), hz = g.has("z");
		if (!hx && !hy && !hz) return null;
		if (!hx || !hy || !hz) throw new Args.BadArgument("x, y and z must all be provided together");
		return pos(g, "");
	}

	private static BlockPos findWorkstation(Agent a, Minecraft mc, List<Block> blocks, int radius) {
		List<BlockPos> own = Moves.scan(mc, blocks, radius, 1, a.guard::isOwned);
		if (!own.isEmpty()) return own.getFirst();
		List<BlockPos> any = Moves.scan(mc, blocks, radius, 1, null);
		return any.isEmpty() ? null : any.getFirst();
	}

	private static ToolResult enchant(Agent a, Minecraft mc, EnchantTask.Mode mode, Item item, ItemMatcher matcher,
									  int option, BlockPos target, boolean replace) {
		BlockPos station = target;
		if (station != null) {
			BlockState st = mc.level.getBlockState(station);
			if (!st.is(Blocks.ENCHANTING_TABLE)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not an enchanting_table", "find_blocks type=enchanting_table");
			}
		} else {
			station = findWorkstation(a, mc, List.of(Blocks.ENCHANTING_TABLE), 32);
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
		Kv pre = Kv.of().put("table", Fmt.pos(station)).put("owner", Fmt.owner(a, station, mc.level.getBlockState(station)));
		return a.tasks.start(new EnchantTask(a, mode, station, item, matcher, option, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult anvil(Agent a, Minecraft mc, AnvilTask.Mode mode, Item item, ItemMatcher matcher,
									Item secondItem, ItemMatcher secondMatcher, String rename, BlockPos target, boolean replace) {
		List<Block> anvils = List.of(Blocks.ANVIL, Blocks.CHIPPED_ANVIL, Blocks.DAMAGED_ANVIL);
		BlockPos station = target;
		if (station != null) {
			BlockState st = mc.level.getBlockState(station);
			if (!st.is(BlockTags.ANVIL)) {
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
		Kv pre = Kv.of().put("anvil", Fmt.pos(station)).put("owner", Fmt.owner(a, station, mc.level.getBlockState(station)));
		return a.tasks.start(new AnvilTask(a, mode, station, item, matcher, secondItem, secondMatcher, rename, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult grindstone(Agent a, Minecraft mc, Item item, ItemMatcher matcher,
										 Item secondItem, ItemMatcher secondMatcher, BlockPos target, boolean replace) {
		BlockPos station = target;
		if (station != null) {
			BlockState st = mc.level.getBlockState(station);
			if (!st.is(Blocks.GRINDSTONE)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a grindstone", "find_blocks type=grindstone");
			}
		} else {
			station = findWorkstation(a, mc, List.of(Blocks.GRINDSTONE), 32);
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
		Kv pre = Kv.of().put("grindstone", Fmt.pos(station)).put("owner", Fmt.owner(a, station, mc.level.getBlockState(station)));
		return a.tasks.start(new GrindstoneTask(a, station, item, matcher, secondItem, secondMatcher, pullOffhandKeep), replace, pre.toString());
	}

	private static ToolResult smithing(Agent a, Minecraft mc, SmithingTask.Mode mode, Item item, ItemMatcher matcher,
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
			if (!BuildCommands.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!st.is(Blocks.SMITHING_TABLE)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a smithing_table", "find_blocks type=smithing_table");
			}
		} else {
			station = findWorkstation(a, mc, List.of(Blocks.SMITHING_TABLE), 32);
			if (station == null && Inv.count(mc.player, Items.SMITHING_TABLE) < 1) {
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
		if (station != null) pre.put("table", Fmt.pos(station)).put("owner", Fmt.owner(a, station, mc.level.getBlockState(station)));
		else pre.put("place_table", true);
		return a.tasks.start(new SmithingTask(a, mode, station, item, matcher, template, material, recipe.trim(), pullOffhandKeep),
			replace, pre.toString());
	}

	/** stonecut：找配方和材料、算要切幾次，再找或準備切石機。count=0 表示切一次。 */
	private static ToolResult stonecut(Agent a, Minecraft mc, Item item, Item input, int count, BlockPos target, boolean replace) {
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
			if (!BuildCommands.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!st.is(Blocks.STONECUTTER)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a stonecutter", "find_blocks type=stonecutter");
			}
		} else {
			station = findWorkstation(a, mc, List.of(Blocks.STONECUTTER), 32);
			if (station == null && Inv.count(mc.player, Items.STONECUTTER) < 1) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32),
					"no stonecutter within 32 blocks or in inventory", "craft a stonecutter and retry");
			}
		}
		Kv pre = Kv.of().put("input", Inv.id(in)).put("cuts", cuts).put("expect", Fmt.item(new ItemStack(item, cuts * recipe.resultCount())));
		if (station != null) pre.put("cutter", Fmt.pos(station)).put("owner", Fmt.owner(a, station, mc.level.getBlockState(station)));
		else pre.put("place_cutter", true);
		return a.tasks.start(new StonecutTask(a, station, in, item, recipe.resultCount(), cuts), replace, pre.toString());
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

	private static ToolResult brewInspectOrTake(Agent a, Minecraft mc, BrewTask.Mode mode, BlockPos target, boolean replace) {
		BlockPos station = target;
		if (station != null) {
			if (!BuildCommands.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!st.is(Blocks.BREWING_STAND)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a brewing_stand", "find_blocks type=brewing_stand");
			}
		} else {
			station = findWorkstation(a, mc, List.of(Blocks.BREWING_STAND), 32);
			if (station == null) {
				return ToolResult.error(ErrorCode.NO_STATION, Kv.of().put("radius", 32), "no brewing_stand within 32 blocks");
			}
		}
		return a.tasks.start(new BrewTask(a, mode, station), replace,
			Kv.of().put("stand", Fmt.pos(station)).put("owner", Fmt.owner(a, station, mc.level.getBlockState(station))).toString());
	}

	private static ToolResult brew(Agent a, Minecraft mc, Item reagent, ItemMatcher matcher, int count, BlockPos target, boolean replace) {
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
			if (!BuildCommands.validTarget(mc.level, station)) return invalidBlockTarget(station);
			BlockState st = mc.level.getBlockState(station);
			if (!st.is(Blocks.BREWING_STAND)) {
				return ToolResult.error(ErrorCode.NOT_FOUND, Kv.of().put("pos", Fmt.pos(station)).put("block", RuleGuard.shortId(st)),
					"not a brewing_stand", "find_blocks type=brewing_stand");
			}
		} else {
			List<BlockPos> found = Moves.scan(mc, List.of(Blocks.BREWING_STAND), 32, 24, null);
			BlockPos me = mc.player.blockPosition();
			List<WorkstationPolicy.StandCandidate<BlockPos>> cands = new ArrayList<>(found.size());
			for (BlockPos p : found) {
				cands.add(new WorkstationPolicy.StandCandidate<>(p, BrewTask.hasBottles(mc.level.getBlockState(p)), a.guard.isOwned(p), p.distSqr(me)));
			}
			station = WorkstationPolicy.selectBrewingStand(cands);
			if (station == null && Inv.count(mc.player, Items.BREWING_STAND) < 1) {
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
		if (station != null) pre.put("stand", Fmt.pos(station)).put("owner", Fmt.owner(a, station, mc.level.getBlockState(station)));
		else pre.put("place_stand", true);
		return a.tasks.start(new BrewTask(a, station, reagent, brewable, want, pullOffhandKeep), replace, pre.toString());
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

	private static ToolResult digTunnel(Agent a, Minecraft mc, TunnelPlanner.Mode mode, TunnelPlanner.Dir dir,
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
		int torches = Inv.countWithOffhand(mc.player, Items.TORCH);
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
		return a.tasks.start(new DigTunnelTask(a, mode, dir, steps, torchEvery, stopOn, toolMatcher), replace, pre.toString());
	}
}
