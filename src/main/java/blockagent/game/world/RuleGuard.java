package blockagent.game.world;


import blockagent.core.Session;
import blockagent.core.world.BlockClassifier;
import blockagent.core.EventQueue;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.Consumer;
import blockagent.game.scan.RangedItems;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Observation;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.scan.TaggedBlocks;
import blockagent.core.combat.CrystalCover;
import blockagent.core.Event;
import blockagent.core.world.Hazards;
import blockagent.core.OwnershipLedger;
import blockagent.core.result.ErrorCode;
import blockagent.game.scan.Threats;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.HoneycombItem;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SignApplicator;
import net.minecraft.world.item.SolidBucketItem;
import net.minecraft.world.level.block.AbstractCauldronBlock;
import net.minecraft.world.level.block.BeehiveBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.portal.PortalShape;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 守門員：判斷規矩的唯一地方(docs/SPEC.md S7)。只看遊戲狀態和所有權帳本，不看聊天內容或 AI 給的理由。
 */
public final class RuleGuard {
	/** @param hint 比錯誤碼預設更具體的下一步；null 用預設。 */
	public record Verdict(boolean allowed, ErrorCode code, String reason, String hint) {
		public static final Verdict ALLOW = new Verdict(true, null, null);

		public Verdict(boolean allowed, ErrorCode code, String reason) {
			this(allowed, code, reason, null);
		}

		static Verdict deny(ErrorCode code, String reason) {
			return new Verdict(false, code, reason);
		}

		static Verdict deny(ErrorCode code, String reason, String hint) {
			return new Verdict(false, code, reason, hint);
		}
	}

	private final Session session;
	private final BlockClassifier classifier;
	private final OwnershipLedger ledger;
	private final LongSupplier tick;
	private final Supplier<TaskPolicy> policy;
	private final LongSupplier taskId;
	private final ActionLog log;
	private final EventQueue events;
	private final Consumer<String> problems;

	/**
	 * @param tick     現在是第幾 tick
	 * @param policy   目前任務的宣告(沒有任務時是空白的那一份)
	 * @param taskId   目前任務的編號，沒有任務是 0
	 * @param problems 擋下動作時記一行給規劃看
	 */
	public RuleGuard(Session session, BlockClassifier classifier, OwnershipLedger ledger, LongSupplier tick, Supplier<TaskPolicy> policy,
			LongSupplier taskId, ActionLog log, EventQueue events, Consumer<String> problems) {
		this.session = session;
		this.classifier = classifier;
		this.ledger = ledger;
		this.tick = tick;
		this.policy = policy;
		this.taskId = taskId;
		this.log = log;
		this.events = events;
		this.problems = problems;
	}

	/** 所有權的固定三個值：own、other、nat。 */
	public String ownerLabel(BlockPos pos, BlockState st) {
		if (isOwned(pos)) return "own";
		return isNatural(st) ? "nat" : "other";
	}

	/** 只有 AI 在控制時(RUNNING)才攔截；暫停時是使用者自己在玩。 */
	public boolean active() {
		return session.isRunning();
	}

	// ---- 方塊 ----

	public static String blockId(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
	}

	public static Set<String> blockTags(BlockState state) {
		return state.tags().map(t -> t.location().toString()).collect(Collectors.toSet());
	}

	/** 維度 id(例如 minecraft:overworld)，所有權帳本的鍵之一。 */
	public static String dim(Level level) {
		return Sense.dimension(level);
	}

	/** 目前所在的維度。Baritone 的尋路執行緒也會呼叫，只讀欄位。 */
	public static String currentDim() {
		return dim(Minecraft.getInstance().level);
	}

	/** (維度 →) 方塊 → 是否天然。Baritone 尋路每格都會問，所以快取起來；tag 重新載入或換世界時清掉。 */
	private final Map<String, Map<Block, Boolean>> naturalCache = new ConcurrentHashMap<>();

	public void clearCache() {
		naturalCache.clear();
		TaggedBlocks.clear();
	}

	/** 目前所在維度裡，這種方塊算不算天然(地獄疙瘩只在地獄算)。 */
	public boolean isNatural(BlockState state) {
		String dim = currentDim();
		return naturalCache.computeIfAbsent(dim, d -> new ConcurrentHashMap<>())
			.computeIfAbsent(state.getBlock(), b -> classifier.isNatural(blockId(state), blockTags(state), dim));
	}

	/**
	 * 傳送門的黑曜石框，點燃或沒點燃都算：六面任一面貼著 nether_portal，或是照原版 {@code PortalShape.findAnyShape}(javap 26.3)
	 * 從它旁邊的空格找得到完整的框。不是自己放的不能拆，尋路和脫困連自己的也不拆，免得回程的門被拆掉。
	 * 尋路執行緒會呼叫，只讀世界。
	 */
	public static boolean isPortalFrame(Level level, int x, int y, int z, BlockState state) {
		if (level == null || !state.is(Blocks.OBSIDIAN)) return false;
		BlockPos.MutableBlockPos n = new BlockPos.MutableBlockPos();
		for (Direction d : Direction.values()) {
			n.set(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
			BlockState inside = level.getBlockState(n);
			if (inside.is(Blocks.NETHER_PORTAL)) return true;
			if (!inside.isAir()) continue;
			for (Direction.Axis axis : PORTAL_AXES) {
				if (PortalShape.findAnyShape(level, n.immutable(), axis).isValid()) return true;
			}
		}
		return false;
	}

	/** 傳送門只立在這兩個水平軸上。 */
	private static final Direction.Axis[] PORTAL_AXES = {Direction.Axis.X, Direction.Axis.Z};

	/** 目前維度的這格是不是自己的。 */
	public boolean isOwned(BlockPos pos) {
		Level level = Minecraft.getInstance().level;
		return level != null && isOwned(level, pos);
	}

	public boolean isOwned(Level level, BlockPos pos) {
		return isOwned(level, pos, level.getBlockState(pos));
	}

	/** 這格是否仍有本客戶端剛送出放置、等待伺服器確認中的紀錄。 */
	public boolean isPendingPlacement(Level level, BlockPos pos) {
		return ledger.hasPendingPlacement(dim(level), pos.asLong(), tick.getAsLong());
	}

	/** 方塊轉換後仍可用轉換前的狀態核對帳本。 */
	public boolean isOwned(Level level, BlockPos pos, BlockState state) {
		return isOwned(dim(level), pos.asLong(), state);
	}

	private boolean isOwned(String dim, long pos, BlockState state) {
		String owned = ledger.ownedBlockId(dim, pos);
		if (owned == null || state.isAir()) return false;
		String current = blockId(state);
		return owned.equals(current) || blockagent.core.world.CropTable.samePlant(owned, current);
	}

	/** 目前任務標在世界上的格子與方塊。 */
	private WorkSite site() {
		return policy.get().site().get();
	}

	public Verdict canBreak(Level level, BlockPos pos) {
		return canBreak(site(), dim(level), pos.getX(), pos.getY(), pos.getZ(), level.getBlockState(pos));
	}

	/** 這格可以破壞嗎？尋路執行緒也會經 {@link #canPathBreak(WorkSite, int, int, int, BlockState)} 走到這裡，所以只讀不改。 */
	private Verdict canBreak(WorkSite site, String dim, int x, int y, int z, BlockState state) {
		if (state.isAir()) return Verdict.ALLOW;
		String taskReason = site.keptAt(x, y, z);
		if (taskReason != null) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK, taskReason);
		}
		if (isOwned(dim, OwnershipLedger.pack(x, y, z), state)) return Verdict.ALLOW;
		if (isPortalFrame(Minecraft.getInstance().level, x, y, z, state)) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK, "obsidian at " + x + "," + y + "," + z
				+ " is part of a nether portal frame; cannot break", "keep portal frames intact so the way back stays open");
		}
		if (isNatural(state)) return Verdict.ALLOW;
		return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK,
			shortId(state) + " at " + x + "," + y + "," + z + " was placed by someone else (owner=other); cannot break");
	}

	/**
	 * Baritone 尋路時這格能不能順手拆掉：`canBreak` 必須放行，且所有正式放置的自有方塊(含紫水晶、凝灰岩、原木等
	 * 天然材質建材)一律不准尋路拆毀，除非是目前任務正要清除的格子；尋路墊腳放置的方塊與未入帳的
	 * 天然方塊則可拆。主動拆除({@code break_block}、{@code demolish}、{@code clear_area})不走尋路，不受影響。
	 */
	public boolean canPathBreak(int x, int y, int z, BlockState state) {
		return canPathBreak(site(), x, y, z, state);
	}

	/**
	 * 照 {@code site} 這一份任務標記判斷。尋路執行緒呼叫的是這一個(標記由 {@code PathPolicy} 帶著)，
	 * 所以任務的資料只從 {@code site} 讀，其餘只讀執行緒安全的資料。
	 */
	public boolean canPathBreak(WorkSite site, int x, int y, int z, BlockState state) {
		return pathBreakDenial(site, x, y, z, state) == null;
	}

	/** 尋路不准拆：任務標了這一格不准拆，後面接任務寫的原因(例如開路走過的地板)。 */
	public static final String PATH_BREAK_TASK_KEPT = "the current task keeps it: ";
	/** 尋路不准拆：傳送門的黑曜石框(自己放的也不拆，回程的門要留著)。 */
	public static final String PATH_BREAK_PORTAL_FRAME = "part of a nether portal frame";
	/**
	 * 尋路不准拆：不在天然方塊清單裡、也不是自己放的(所有權 owner=other)。別人蓋的、結構生成的(堡壘、遺跡)都是這一種，
	 * 守門員分不出來；是哪一種方塊看回報的方塊欄。
	 */
	public static final String PATH_BREAK_OTHERS = "not a natural block and not placed by this agent (owner=other)";
	/** 尋路不准拆：自己正式放的方塊(建築、開路的路面)；尋路只拆自己墊腳放的。 */
	public static final String PATH_BREAK_OWN = "a block this agent placed as part of a build (only its own path scaffold may be broken)";
	/** 尋路不准拆：自己剛正式放下、伺服器還沒確認的方塊。 */
	public static final String PATH_BREAK_OWN_PENDING = "a block this agent just placed, not yet confirmed by the server";

	/**
	 * {@link #canPathBreak} 不准時是哪一種(上面幾個常數之一；任務標的格子接任務寫的原因)；准拆回 null。
	 * 判斷只在這裡：{@code canPathBreak} 就是它回 null。尋路執行緒會呼叫，只讀不改。
	 */
	public String pathBreakDenial(WorkSite site, int x, int y, int z, BlockState state) {
		if (state.isAir()) return null;
		String dim = currentDim();
		long pos = OwnershipLedger.pack(x, y, z);
		if (!canBreak(site, dim, x, y, z, state).allowed()) {
			String kept = site.keptAt(x, y, z);
			if (kept != null) return PATH_BREAK_TASK_KEPT + kept;
			if (isPortalFrame(Minecraft.getInstance().level, x, y, z, state)) return PATH_BREAK_PORTAL_FRAME;
			// 自己剛放、還沒進帳本的非天然方塊，canBreak 當成別人的；照實說是自己剛放的
			return ledger.isPendingFormal(dim, pos, blockId(state), tick.getAsLong()) ? PATH_BREAK_OWN_PENDING : PATH_BREAK_OTHERS;
		}
		if (isPortalFrame(Minecraft.getInstance().level, x, y, z, state)) return PATH_BREAK_PORTAL_FRAME;
		boolean buildClearing = site.clearingAt(x, y, z);
		boolean owned = isOwned(dim, pos, state);
		boolean pendingFormal = !owned && ledger.isPendingFormal(dim, pos, blockId(state), tick.getAsLong());
		boolean pathScaffold = owned && ledger.isPathScaffold(dim, pos);
		boolean mineTarget = site.breaksOnPath(state);
		if (allowPathBreak(buildClearing, owned, pathScaffold, pendingFormal, mineTarget, isNatural(state))) return null;
		return owned ? PATH_BREAK_OWN : pendingFormal ? PATH_BREAK_OWN_PENDING : PATH_BREAK_OTHERS;
	}

	/** (x,y,z) 是不是走路時自己墊腳放、帳本還記著的方塊。只讀執行緒安全的資料。 */
	public boolean isPathScaffold(int x, int y, int z, BlockState state) {
		String dim = currentDim();
		long pos = OwnershipLedger.pack(x, y, z);
		return isOwned(dim, pos, state) && ledger.isPathScaffold(dim, pos);
	}

	/** 純邏輯：尋路能否順手拆除此非空氣且通過 {@code canBreak} 的方塊(不含傳送門框)。 */
	static boolean allowPathBreak(boolean buildClearing, boolean owned, boolean pathScaffold,
								  boolean pendingFormal, boolean mineTarget, boolean natural) {
		if (buildClearing) return true;
		if (owned) return pathScaffold;
		if (pendingFormal) return false;
		return mineTarget || natural;
	}

	/** 放置的目標格是空氣或可替換方塊才行；會覆蓋其他方塊的，比照破壞判斷。 */
	public Verdict canPlaceInto(Level level, BlockPos pos) {
		BlockState cur = level.getBlockState(pos);
		if (cur.isAir() || cur.canBeReplaced()) {
			if (cur.isAir() || isNatural(cur) || isOwned(level, pos)) return Verdict.ALLOW;
		}
		// Baritone 墊腳連續點擊：上一格剛放的方塊還沒等到伺服器確認進帳本，不能當成別人的
		if (ledger.isPendingSelf(dim(level), pos.asLong(), blockId(cur), tick.getAsLong())) return Verdict.ALLOW;
		// 放置會覆蓋那格，規則比照破壞；但被別人的方塊擋住時，訊息要說「放不下去」而不是「不能拆」
		Verdict v = canBreak(level, pos);
		boolean taskProtected = site().keptAt(pos.getX(), pos.getY(), pos.getZ()) != null;
		boolean othersBlock = !v.allowed() && !isOwned(level, pos) && !isNatural(cur) && !taskProtected;
		if (!othersBlock) return v;
		return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK, pos.getX() + "," + pos.getY() + "," + pos.getZ() + " is occupied by someone else's " + shortId(cur) + "; cannot place");
	}

	/** 點火、倒岩漿時，火附近幾格內不能有別人的可燃方塊。 */
	public static final int FIRE_RADIUS = 2;

	/**
	 * 火(或岩漿)出現在 {@code at} 時，周圍 5×5×5 範圍內有沒有別人的可燃方塊(木頭、羊毛這類會被岩漿點燃的方塊)。
	 * 原版的火會往旁邊和上方蔓延，所以不只看那一格。
	 */
	public Verdict canStartFire(Level level, BlockPos at) {
		Verdict v = canPlaceInto(level, at);
		if (!v.allowed()) return v;
		for (BlockPos p : BlockPos.betweenClosed(at.offset(-FIRE_RADIUS, -FIRE_RADIUS, -FIRE_RADIUS), at.offset(FIRE_RADIUS, FIRE_RADIUS, FIRE_RADIUS))) {
			BlockState st = level.getBlockState(p);
			if (st.isAir() || !st.ignitedByLava() || isNatural(st) || isOwned(level, p)) continue;
			return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK, "someone else's flammable " + shortId(st) + " at " + Fmt.pos(p)
				+ " is within " + FIRE_RADIUS + " blocks of the fire", "start fires at least " + (FIRE_RADIUS + 1) + " blocks away from others' builds");
		}
		return Verdict.ALLOW;
	}

	/**
	 * 雙格方塊的另一格：門和高植物的上半格、床頭。放下時遊戲自己長出來，
	 * 所以放置時要一起檢查、一起記進帳本。不是雙格方塊回傳 null。
	 */
	public static BlockPos companionCell(BlockState placed, BlockPos pos) {
		if (placed.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
			return placed.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER ? pos.above() : pos.below();
		}
		if (placed.hasProperty(BlockStateProperties.BED_PART) && placed.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
			Direction toHead = placed.getValue(BlockStateProperties.HORIZONTAL_FACING);
			return placed.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT ? pos.relative(toHead) : pos.relative(toHead.getOpposite());
		}
		return null;
	}

	/** 床的原版使用規則若會破壞床，禁止觸發該互動。 */
	public Verdict canUseWithoutItem(Level level, BlockPos pos, BlockState state) {
		var rule = Observation.bedRule(level, pos, state);
		if (rule != null && rule.destroyOnUse()) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK, "this bed cannot be used safely here");
		}
		return Verdict.ALLOW;
	}

	/** 這一格火可以打滅：規矩允許挖，執行中的任務也核准。 */
	public boolean canSnuff(BlockPos pos) {
		Level level = Minecraft.getInstance().level;
		return level != null && canBreak(level, pos).allowed() && policy.get().mayBreak().test(pos);
	}

	/** 擋在蓋建位置上、可以先清掉的方塊：天然、沒有流體，一碰就碎(花、草、蘑菇…)或可替換的薄層(如一層雪)，而且規矩允許挖。 */
	public boolean clearablePlant(Level level, BlockPos pos, BlockState state) {
		float speed = state.getDestroySpeed(level, pos);
		return !state.isAir() && state.getFluidState().isEmpty() && speed >= 0f
			&& (speed == 0f || state.canBeReplaced())
			&& isNatural(state) && canBreak(level, pos).allowed();
	}

	/** 清場可以挖掉的方塊：天然、不是自己的、規矩允許挖，而且挖得動。 */
	public boolean clearableNatural(Level level, BlockPos pos, BlockState state) {
		return !state.isAir() && isNatural(state) && !isOwned(pos)
			&& canBreak(level, pos).allowed() && state.getDestroySpeed(level, pos) >= 0;
	}

	public Verdict canPlaceForBuild(Level level, BlockPos pos, Item item) {
		if (!policy.get().mayPlace().allows(level, pos, item)) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK, "kept by the current build (doorway, empty cell, existing block or planned material)");
		}
		return Verdict.ALLOW;
	}

	/**
	 * 沒蹲下時對這格按右鍵「可能會」被方塊吃掉(打開介面、切換狀態、播音符、吃蛋糕…)。
	 * 給 {@code Facing.canPlaceAgainst} 與 {@code Moves.findPlaceSpot} 用：寧可多避開，不要貼著點下去開了介面或白費動作。
	 */
	public static boolean isInteractive(Level level, BlockState s, BlockPos pos) {
		Block b = s.getBlock();
		return alwaysConsumesUse(level, s, pos)
			|| s.is(net.minecraft.tags.BlockTags.DOORS) || s.is(net.minecraft.tags.BlockTags.TRAPDOORS)
			|| b instanceof net.minecraft.world.level.block.NoteBlock
			|| b instanceof net.minecraft.world.level.block.RepeaterBlock
			|| b instanceof net.minecraft.world.level.block.ComposterBlock
			|| b instanceof net.minecraft.world.level.block.RespawnAnchorBlock
			|| b instanceof net.minecraft.world.level.block.CakeBlock
			|| b instanceof net.minecraft.world.level.block.CandleCakeBlock;
	}

	/**
	 * 沒蹲下時對這格按右鍵「原版保證消耗動作(絕不會回傳 PASS 落到 stack.useOn)」的嚴格子集。
	 * 僅供 {@code MultiPlayerGameModeMixin} 判斷手上的方塊/工具會不會生效(安全層必須 Fail-closed)：
	 * 例如未滿的堆肥桶、零充能的重生錨、滿飽食度時的蛋糕/蠟燭蛋糕、鐵門/鐵活板門在原版會回傳 PASS
	 * 而落到打火石生火或放方塊，絕不可列入這裡。
	 */
	public static boolean alwaysConsumesUse(Level level, BlockState s, BlockPos pos) {
		Block b = s.getBlock();
		if (s.getMenuProvider(level, pos) != null) return true;
		if (b instanceof net.minecraft.world.level.block.DoorBlock d && d.type().canOpenByHand()) return true;
		if (s.is(net.minecraft.tags.BlockTags.TRAPDOORS) && !s.is(net.minecraft.world.level.block.Blocks.IRON_TRAPDOOR)) return true;
		return s.is(net.minecraft.tags.BlockTags.FENCE_GATES)
			|| s.is(net.minecraft.tags.BlockTags.BEDS)
			|| s.is(net.minecraft.tags.BlockTags.BUTTONS)
			|| s.is(net.minecraft.world.level.block.Blocks.LEVER)
			|| b instanceof net.minecraft.world.level.block.FlowerPotBlock
			|| b instanceof net.minecraft.world.level.block.DragonEggBlock;
	}

	public static String shortId(BlockState state) {
		String id = blockId(state);
		return id.startsWith("minecraft:") ? id.substring(10) : id;
	}

	// ---- 生物 ----

	/** 玩家、寵物、村民不能傷害；判斷在 {@link Threats#isProtectedEntity}。 */
	public static boolean isProtectedEntity(Entity e) {
		return Threats.isProtectedEntity(e);
	}

	public static String describe(Entity e) {
		String name = e.getName().getString();
		if (e instanceof Player) return "player " + name;
		if (e instanceof AbstractVillager) return "villager " + name;
		// 盔甲座、物品展示框、畫(投射物路線檢查)
		if (!isProtectedEntity(e)) return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
		return "pet " + name;
	}

	/** 拴繩結上綁著的受保護生物(寵物、已馴服馬等)，沒有回 null。 */
	public static Entity protectedOnKnot(Entity target) {
		if (!(target instanceof LeashFenceKnotEntity knot)) return null;
		for (Leashable l : Leashable.leashableLeashedTo(knot)) {
			if (l instanceof Entity e && isProtectedEntity(e)) return e;
		}
		return null;
	}

	public Verdict canAttack(Entity target) {
		if (isProtectedEntity(target)) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, "players, pets and villagers are protected (" + describe(target) + ")");
		}
		Entity knotted = protectedOnKnot(target);
		if (knotted != null) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, "leash knot holds protected " + describe(knotted));
		}
		Entity blocker = protectedEntityOnLine(target);
		if (blocker != null) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, "protected " + describe(blocker) + " is in the line of attack; holding fire");
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null && mc.player.getMainHandItem().is(net.minecraft.tags.ItemTags.SWORDS)) {
			Entity near = protectedNearTarget(mc.player, target);
			if (near != null) {
				return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, "protected " + describe(near) + " is next to the target; a sword sweep would hit it",
					"use an axe or another item");
			}
		}
		if (target instanceof EndCrystal crystal && mc.player != null) return canMeleeCrystal(mc.player, crystal);
		return Verdict.ALLOW;
	}

	/** 劍的橫掃範圍(原版 Player.doSweepAttack：目標碰撞箱往旁邊放大 1 格、上下 0.25 格)內的受保護生物。 */
	public static Entity protectedNearTarget(Player attacker, Entity target) {
		var area = target.getBoundingBox().inflate(1.0, 0.25, 1.0);
		for (Entity e : Sense.live(attacker.level(), target, area, e -> e != attacker && isProtectedEntity(e))) return e;
		return null;
	}

	/** 攻擊前的射線檢查：從眼睛到目標的線段附近有受保護的生物就不攻擊。 */
	public Entity protectedEntityOnLine(Entity target) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.level == null) return null;
		Vec3 from = mc.player.getEyePosition();
		Vec3 to = target.getBoundingBox().getCenter();
		AABB area = new AABB(from, to).inflate(1.5);
		List<Entity> list = Sense.live(mc.level, mc.player, area, e -> e != target && isProtectedEntity(e));
		for (Entity e : list) {
			AABB box = e.getBoundingBox().inflate(0.6);
			if (box.contains(from) || box.clip(from, to).isPresent()) return e;
		}
		return null;
	}

	/**
	 * 射出去之前的拋物線檢查：照目前的視角、這種投射物的彈道與自己的移動速度一步一步模擬。
	 * 第一個碰到的是受保護的生物(碰撞箱放寬 0.6 格)，或會被打壞的盔甲座、物品展示框、畫，回 {@code RULE_PROTECTED_ENTITY}；
	 * 第一個碰到的方塊會被打破或點燃而且是別人的，回 {@code RULE_PROTECTED_BLOCK}。weapon 是弓、弩、三叉戟或丟擲物本身；
	 * 沒有有害效果的藥水砸到人不算傷到。
	 */
	public Verdict canShoot(Player p, blockagent.core.combat.Ballistics.Model m, ItemStack weapon) {
		var hit = Projectiles.trace(p, m, p.getYRot(), p.getXRot(), Projectiles.shooterVel(p));
		if (hit.entity() != null && blocksShot(hit.entity()) && !harmlessPotion(weapon)) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, describe(hit.entity()) + " is in the projectile's path",
				"move so the line of fire is clear");
		}
		if (hit.entity() != null || hit.block() != null) {
			Verdict splash = canSplashPotion(p, hit.at(), weapon);
			if (!splash.allowed()) return splash;
		}
		if (hit.entity() instanceof EndCrystal crystal) return canShootCrystal(p, crystal);
		if (hit.block() == null) return Verdict.ALLOW;
		return canProjectileHit(p.level(), hit.block(), RangedItems.isTrident(weapon), hasFlame(weapon));
	}

	/** 26.3 ThrownSplashPotion 的半徑為 4；滯留雲初始半徑 3，多留 1 格。 */
	public static final double POTION_AREA_RADIUS = 4;
	/** 26.3 ThrownSplashPotion 在撞擊點上下各擴張 2 格。 */
	public static final double POTION_AREA_HEIGHT = 2;

	public static Verdict canSplashPotion(Player p, Vec3 impact, ItemStack stack) {
		if (!RangedItems.splashes(stack.getItem()) || harmlessPotion(stack)) return Verdict.ALLOW;
		double radius = POTION_AREA_RADIUS;
		AABB area = new AABB(impact, impact).inflate(radius, POTION_AREA_HEIGHT, radius);
		if (p.getBoundingBox().intersects(area) && p.position().distanceToSqr(impact) < radius * radius) {
			return Verdict.deny(ErrorCode.INVALID_ARGUMENT, "you would be inside the harmful potion's area", "step back or aim farther");
		}
		for (Entity e : Sense.live(p.level(), p, area, RuleGuard::isProtectedEntity)) {
			if (e.position().distanceToSqr(impact) < radius * radius) {
				return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, describe(e) + " is within the harmful potion's area",
					"aim where no player, pet or villager is close");
			}
		}
		return Verdict.ALLOW;
	}

	/** 26.3 ServerExplosion.hurtEntities 以爆炸威力 × 2 為傷害半徑。 */
	public static final double CRYSTAL_HURT_RADIUS = Hazards.CRYSTAL_POWER * 2;
	private static final int CRYSTAL_BLOCK_RADIUS = 10;
	private static final double CRYSTAL_UNBREAKABLE = 26;

	public Verdict canShootCrystal(Player shooter, EndCrystal crystal) {
		if (Hazards.explosionTouches(Hazards.CRYSTAL_POWER, shooter.position().distanceTo(crystal.position()))) {
			return Verdict.deny(ErrorCode.INVALID_ARGUMENT, "too close to the end crystal; it explodes when hit",
				"step back to more than 12 blocks");
		}
		return crystalBlastSpares(shooter, crystal);
	}

	/** 近戰爆炸前用現在的位置和護甲重查血量與擊退落點。 */
	public Verdict canMeleeCrystal(LocalPlayer player, EndCrystal crystal) {
		Verdict spares = crystalBlastSpares(player, crystal);
		if (!spares.allowed()) return spares;
		Hazards.Blast blast = crystalBlast(player, crystal, player.getBoundingBox(), null);
		double hp = SurvivalScan.hp(player), stop = SurvivalScan.stopHp(Minecraft.getInstance());
		if (CrystalCover.safe(hp, stop, blast)) return Verdict.ALLOW;
		String reason = blast.pushedIntoDanger() ? "its blast would knock you into danger"
			: "its blast would take about " + Math.round(blast.taken()) + " of your " + Math.round(hp) + " health (stop line " + Math.round(stop) + ")";
		return Verdict.deny(ErrorCode.INVALID_ARGUMENT, reason, "move behind solid cover or shoot from more than 12 blocks away");
	}

	public static Hazards.Blast crystalBlast(LocalPlayer player, EndCrystal crystal, AABB box, BlockPos cover) {
		return HazardScan.explosionBlastAt(player.level(), crystal.position(), Hazards.CRYSTAL_POWER, box, player, cover);
	}

	/** 遠程與近戰共用受保護生物與方塊的爆炸檢查。 */
	public Verdict crystalBlastSpares(Player shooter, EndCrystal crystal) {
		Level level = crystal.level();
		Vec3 center = crystal.position();
		for (Entity e : Sense.live(level, crystal, new AABB(center, center).inflate(CRYSTAL_HURT_RADIUS + 1), RuleGuard::isProtectedEntity)) {
			if (e != shooter && Hazards.explosionTouches(Hazards.CRYSTAL_POWER, e.position().distanceTo(center))) {
				return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, describe(e) + " is within the crystal explosion",
					"wait until they move away");
			}
		}
		BlockPos origin = BlockPos.containing(center);
		int r = CRYSTAL_BLOCK_RADIUS;
		for (BlockPos b : BlockPos.betweenClosed(origin.offset(-r, -r, -r), origin.offset(r, r, r))) {
			if (b.distSqr(origin) > r * r) continue;
			BlockState st = level.getBlockState(b);
			if (st.isAir() || !st.getFluidState().isEmpty() || st.getBlock().getExplosionResistance() >= CRYSTAL_UNBREAKABLE) continue;
			if (!canBreak(level, b).allowed()) {
				return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK,
					"the crystal's explosion could break protected " + shortId(st) + " at " + Fmt.pos(b), "leave this crystal alone");
			}
		}
		return Verdict.ALLOW;
	}

	/** 沒有有害效果的噴濺/滯留藥水(治療、再生…)：砸到朋友只會幫他補，不算傷到。 */
	public static boolean harmlessPotion(ItemStack s) {
		if (!RangedItems.splashes(s.getItem())) return false;
		var pc = s.get(DataComponents.POTION_CONTENTS);
		if (pc == null) return true;
		for (var e : pc.getAllEffects()) {
			if (e.getEffect().value().getCategory() == net.minecraft.world.effect.MobEffectCategory.HARMFUL) return false;
		}
		return true;
	}

	private static boolean hasFlame(ItemStack weapon) {
		for (var e : weapon.getEnchantments().keySet()) {
			if (e.is(net.minecraft.world.item.enchantment.Enchantments.FLAME)) return true;
		}
		return false;
	}

	/** 投射物不能打的實體：受保護的生物、綁著受保護生物的拴繩結，以及會被打壞或打掉東西的盔甲座、物品展示框、畫。 */
	public static boolean blocksShot(Entity e) {
		return isProtectedEntity(e) || protectedOnKnot(e) != null
			|| e instanceof net.minecraft.world.entity.decoration.ArmorStand
			|| e instanceof net.minecraft.world.entity.decoration.HangingEntity;
	}

	/**
	 * 投射物打到這格會不會改變別人的方塊：飾紋陶罐、紫頌花會被打破，三叉戟會打斷滴水石尖，照破壞判斷；
	 * 著火的箭點燃 TNT、營火、蠟燭，比照點燃的規矩(docs/SPEC.md §2.3)。其他方塊(鐘、垂滴葉、標靶、按鈕)照原版放行。
	 */
	public Verdict canProjectileHit(Level level, BlockPos pos, boolean trident, boolean flaming) {
		BlockState st = level.getBlockState(pos);
		Block b = st.getBlock();
		boolean breaks = b instanceof net.minecraft.world.level.block.DecoratedPotBlock || b instanceof net.minecraft.world.level.block.ChorusFlowerBlock
			|| trident && b instanceof net.minecraft.world.level.block.SpeleothemBlock;
		boolean ignites = flaming && (b instanceof net.minecraft.world.level.block.TntBlock || b instanceof CampfireBlock
			|| b instanceof net.minecraft.world.level.block.AbstractCandleBlock);
		if (!breaks && !ignites) return Verdict.ALLOW;
		Verdict v = canBreak(level, pos);
		if (v.allowed()) return v;
		return Verdict.deny(ErrorCode.RULE_PROTECTED_BLOCK, "the shot would " + (breaks ? "break" : "ignite") + " someone else's "
			+ shortId(st) + " at " + pos.toShortString(), "aim somewhere else or move so the shot does not hit it");
	}

	/** 交易任務正在對這隻村民/流浪商人空手按右鍵開交易畫面(只在 client thread 的那一次呼叫期間設定)。 */
	private static Entity openingTradeWith;

	/** 交易任務空手開交易畫面：只有這次對 {@code merchant} 的右鍵放行，其他對村民的互動照擋。 */
	public static <T> T openingTrade(Entity merchant, java.util.function.Supplier<T> action) {
		openingTradeWith = merchant;
		try {
			return action.get();
		} finally {
			openingTradeWith = null;
		}
	}

	/**
	 * 改變受保護生物狀態的互動(拴繩、剪毛、上鞍、餵食…)都擋。
	 * 村民和流浪商人(AbstractVillager)只能由 {@code trade} 開交易畫面({@link #openingTrade})，其他互動空手也擋：
	 * 空手右鍵會打開交易畫面，而且畫面不會自己關，之後點格子的動作(craft…)可能點進交易畫面。
	 */
	public Verdict canInteract(Entity target) {
		Entity knotted = protectedOnKnot(target);
		if (knotted != null) {
			return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, "leash knot holds protected " + describe(knotted));
		}
		if (!isProtectedEntity(target)) return Verdict.ALLOW;
		if (target instanceof AbstractVillager) {
			if (target == openingTradeWith) return Verdict.ALLOW;
			return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, "villagers and wandering traders cannot be interacted with ("
				+ describe(target) + ")", "use trade to see and make their trades; nothing else is allowed with them");
		}
		return Verdict.deny(ErrorCode.RULE_PROTECTED_ENTITY, "cannot change the state of protected " + describe(target));
	}

	/**
	 * 手上的工具對這格按右鍵，原版會不會改變方塊：斧頭、鏟子、鋤頭(BLOCK_TRANSFORMER)，
	 * 打火石點燃營火、蠟燭、TNT，骨粉催熟，蜂巢上蠟，染料/墨囊/蜂巢塗告示牌，剪刀和玻璃瓶採蜂箱，
	 * 桶子和瓶子裝倒煉藥鍋。天然方塊和自己的方塊由呼叫端放行。
	 */
	public static boolean toolWouldChange(ItemStack tool, BlockState st) {
		Block block = st.getBlock();
		// 斧頭、鏟子、鋤頭(26.3 改成 BLOCK_TRANSFORMER 元件)：削皮、去氧化、去蠟、鏟草徑、熄營火、鋤地。
		// 不逐一判斷這格會不會被轉換，一律當成會改(別人的草徑也會被鋤成耕地)；轉換不了的格子原版本來就沒反應。
		if (tool.has(DataComponents.BLOCK_TRANSFORMER)) return true;
		// 點燃營火、蠟燭、TNT，或用骨粉催熟，也是改變那格方塊(use_item)
		if (tool.is(Items.FLINT_AND_STEEL) || tool.is(Items.FIRE_CHARGE)) {
			return CampfireBlock.canLight(st) || net.minecraft.world.level.block.CandleBlock.canLight(st)
				|| net.minecraft.world.level.block.CandleCakeBlock.canLight(st) || st.is(Blocks.TNT);
		}
		if (tool.is(Items.BONE_MEAL)) return block instanceof net.minecraft.world.level.block.BonemealableBlock;
		// 告示牌：染料、墨囊、螢光墨囊改顏色，蜂巢上蠟鎖定
		if (tool.getItem() instanceof SignApplicator && block instanceof SignBlock) return true;
		if (tool.is(Items.HONEYCOMB)) return HoneycombItem.WAXABLES.get().containsKey(block);
		// 蜂箱：剪刀採蜂巢、玻璃瓶裝蜂蜜(滿了才會動)
		if ((tool.is(Items.SHEARS) || tool.is(Items.GLASS_BOTTLE)) && block instanceof BeehiveBlock) {
			return st.getValue(BeehiveBlock.HONEY_LEVEL) >= BeehiveBlock.MAX_HONEY_LEVELS;
		}
		if (tool.is(Items.SHEARS)) return st.is(Blocks.PUMPKIN);
		// 煉藥鍋：裝水、倒水、裝岩漿、裝細雪、瓶子裝取
		if (block instanceof AbstractCauldronBlock) {
			return tool.getItem() instanceof BucketItem || tool.getItem() instanceof SolidBucketItem
				|| tool.is(Items.GLASS_BOTTLE) || tool.is(Items.POTION);
		}
		return false;
	}

	// ---- 容器 ----

	/** handleContainerInput 的檢查：所有容器都可以拿也可以放，只擋創造模式的複製。 */
	public Verdict canContainerInput(ContainerInput type) {
		if (type == ContainerInput.CLONE) {
			return Verdict.deny(ErrorCode.INVALID_ARGUMENT, "creative clone is not allowed");
		}
		return Verdict.ALLOW;
	}

	// ---- 擋下時 ----

	private volatile Verdict lastBlocked;
	private volatile long lastBlockedTick = Long.MIN_VALUE;
	/** 被擋下的累計次數：同一個 tick 裡判斷「這個動作有沒有被擋」用，不會把上一個 tick 的紀錄算進來。 */
	private final java.util.concurrent.atomic.AtomicLong blockedCount = new java.util.concurrent.atomic.AtomicLong();

	/** 動作前記下目前的累計次數，動作後用 {@link #blockedAfter} 看這段期間有沒有被擋。 */
	public long blockMark() {
		return blockedCount.get();
	}

	/** 從 mark 之後被擋下的判定；沒有就回傳 null。 */
	public Verdict blockedAfter(long mark) {
		return blockedCount.get() > mark ? lastBlocked : null;
	}

	/** 從 sinceTick 之後最近一次被擋下的判定；沒有就回傳 null。讓任務失敗時照實回報被擋的原因。 */
	public Verdict blockedSince(long sinceTick) {
		Verdict v = lastBlocked;
		return v != null && lastBlockedTick >= sinceTick ? v : null;
	}

	/** 最近 {@code ticks} 個 tick 內最近一次被擋下的判定；沒有就回傳 null。 */
	public Verdict blockedWithin(int ticks) {
		return blockedSince(tick.getAsLong() - ticks);
	}

	private volatile long lastBuildBlockedLogTick = -1;

	public static boolean shouldLogBuildBlocked(long now, long lastTick) {
		return lastTick < 0 || now - lastTick >= 100;
	}

	/**
	 * 施工中 canPlaceForBuild 擋下 Baritone 重複點擊或非法墊腳：照樣更新計數供 DoorPlacer 的 blockedAfter 讀取，
	 * 但不送 PROMPT 事件、不記進 recentProblems，日誌每 100 tick 最多一筆，免得洗版嚇停 AI。
	 */
	public void reportBuildBlocked(String action, Verdict v) {
		lastBlocked = v;
		long now = tick.getAsLong();
		lastBlockedTick = now;
		blockedCount.incrementAndGet();
		if (shouldLogBuildBlocked(now, lastBuildBlockedLogTick)) {
			lastBuildBlockedLogTick = now;
			log.log(ActionLog.Source.guard, action,
				ActionLog.Ids.callTask(blockagent.mcp.ToolRegistry.currentCallId(), taskId.getAsLong()),
				v.code() + " " + v.reason());
		}
	}

	public void reportBlocked(String action, Verdict v) {
		lastBlocked = v;
		lastBlockedTick = tick.getAsLong();
		blockedCount.incrementAndGet();
		long eventId = events.add("rule_blocked", Event.Level.PROMPT, blockagent.core.result.Kv.of().put("action", action).put("code", v.code()) + " | " + v.reason()
			+ (v.hint() == null ? "" : " | hint=" + v.hint()));
		log.log(ActionLog.Source.guard, action,
			ActionLog.Ids.of(blockagent.mcp.ToolRegistry.currentCallId(), taskId.getAsLong(), eventId, List.of()),
			v.code() + " " + v.reason());
		problems.accept("rule_blocked " + action + " " + v.code() + " " + v.reason());
	}
}
