package blockagent.game.tasks;

import blockagent.mixin.FishingHookAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 不進遊戲時給任務用的客戶端：任務、步驟、動作、所有權追蹤與規矩都是正式程式，照常讀 {@link Minecraft} 的世界與玩家、
 * 照常經 {@code mc.gameMode} 出手；這裡只提供它們背後的東西，不替任務做判斷。
 *
 * <p><b>支援的範圍</b>：右鍵點方塊({@code useItemOn})，手上是鋤頭(把 {@code #turns_into_farmland} 且上面是空氣的方塊變成耕地，
 * javap 26.3 {@code BlockTransformers})或方塊物品(放在點擊面旁邊那格的預設狀態，能不能留在那裡問原版的 {@code BlockState.canSurvive})。
 * 右鍵用手上的釣竿({@code useItem})：拋竿、浮標飛行與落水、咬鉤、收竿、漁獲進背包。走路由測試指定幾個 tick 後到哪裡({@link #walkArrives})。
 * 區塊掃描({@code BlockScan})讀得到佈置的方塊。其他物品、其他出手方式、浮標以外的實體都沒有；
 * 沒覆寫到的原版方法讀的是沒初始化的欄位(null、0、false)，結果不能信。
 *
 * <p><b>時序照原版</b>(javap 26.3)：
 * <ul>
 * <li>出手：{@code MultiPlayerGameMode.useItemOn} 不論本機有沒有預測出改變都送出封包，所以每一下都記在 {@link #sent}。
 *     預測出改變的格子記為「有預測」；通知所有權追蹤的條件照 {@code MultiPlayerGameModeMixin} 在 {@code useItemOn} 返回時的做法
 *     (那個 Mixin 出手前的規矩檢查這裡沒有，被規矩擋下的情境要進遊戲驗)。</li>
 * <li>{@link #serverDelay} 個 tick 後伺服器照<b>自己的世界</b>處理那一下，然後依序回送點擊格與 {@code clickedPos.relative(face)} 兩格
 *     ({@code ServerGamePacketListenerImpl.handleUseItemOn})，再送這一下的 ack(同一個 tick 的方塊更新之後)。</li>
 * <li>客戶端收到方塊更新：有預測的格子只記下伺服器的狀態、不套用，等 ack 才結算成最後收到的狀態(沒收到就是預測前的樣子)；
 *     沒有預測的格子立刻套用({@code ClientLevel.setServerVerifiedBlockState}、{@code handleBlockChangedAck})。
 *     兩種都在套用時經 {@code OwnershipTracker.onServerBlockState} 通知，與 {@code ClientLevelMixin} 相同。</li>
 * <li>背包不會自己同步：預測消耗的東西被伺服器拒絕後要不要回來，由測試用 {@link #give} 安排。</li>
 * <li>釣竿：客戶端不預測，{@code Player.fishing} 只跟著伺服器的浮標出現與消失變({@code FishingRodItem.use} 只在伺服器端生成浮標與
 *     {@code retrieve}；客戶端由 {@code FishingHook.setOwner}、{@code onClientRemoval} 更新)。這一下 {@link #serverDelay} 個 tick 後到伺服器：
 *     沒有浮標就拋出，有就收回。浮標從眼睛的高度、往前 0.3 格出發，初速照 {@code FishingHook(Player, Level, int, int)}
 *     (方向 (−sin yaw, −tan pitch, cos yaw)，長度乘上 0.6/長度 + 0.5)，每 tick 先受重力 0.03 再移動、速度乘 0.92({@code FishingHook.tick})；
 *     進到水的那一格就停在那裡，撞到實心方塊停在前一個位置。原版初速有一點隨機({@code triangle(0.5, 0.0103365)})，這裡沒有。</li>
 * <li>咬鉤：浮標落水 {@link #biteAfter} 個 tick 後咬住 {@link #nibbleTicks} 個 tick，放掉後照同樣的間隔再來(原版的等待是隨機的，
 *     咬住 20–40 tick：{@code FishingHook.catchingFish})。咬住時收竿才有漁獲({@code retrieve} 看 {@code nibble > 0})，
 *     {@link #catchDelay} 個 tick 後進背包；釣竿不會磨損。</li>
 * </ul>
 *
 * <p>伺服器要不要接受由測試決定({@link #refuse}、{@link #ignore})；別的玩家改了世界用 {@link #serverSets}。
 * 原版的 {@code ClientLevel}、{@code LocalPlayer}、{@code MultiPlayerGameMode} 與 {@code Minecraft} 沒有連線建不出來，這裡略過建構式配置出實例。
 * 同一時間只能有一個：新的會取代舊的，測試結束時呼叫 {@link #release} 還原全域的 {@code Minecraft} 實例。
 */
public final class FakeClient {
	private static FakeClient active;
	private static Minecraft before;

	/** 伺服器收到一下操作到客戶端收到回送之間隔幾個 tick。 */
	public int serverDelay = 3;
	/** 方塊更新到了之後，ack 再晚幾個 tick 到(0 是同一個 tick，原版的常態)。 */
	public int ackDelay;
	/** 送往伺服器的操作，照送出的順序：{@code t<tick> use <item> on <x, y, z> <face>}。 */
	public final List<String> sent = new ArrayList<>();
	/** 浮標落水後幾個 tick 咬鉤；負數是一直不咬。 */
	public int biteAfter = -1;
	/** 咬住幾個 tick 後放掉(原版 20–40 隨機，取最短的)。 */
	public int nibbleTicks = 20;
	/** 咬住時收竿，漁獲幾個 tick 後進背包；負數是不會自己進來(被地形擋住)。量測 fish_reachable_shore 20 次：48 尾都是 9 tick。 */
	public int catchDelay = 9;
	/** 釣上來的東西。 */
	public Item catches = Items.COD;
	public final Minecraft mc;
	public final ClientLevel level;
	public final LocalPlayer player;
	private final TaskHarness harness;
	private final World serverLevel;
	private final Map<BlockPos, BlockState> client = new HashMap<>();
	private final Map<BlockPos, BlockState> server = new HashMap<>();
	/** 有預測、還沒被 ack 結算的格子。 */
	private final Map<BlockPos, Prediction> predicted = new HashMap<>();
	private final Set<BlockPos> refused = new HashSet<>();
	private final Set<BlockPos> ignored = new HashSet<>();
	private final List<Use> inFlight = new ArrayList<>();
	private final List<long[]> acks = new ArrayList<>();
	private final Inventory inventory;
	private int sequence;
	/** 用釣竿的那幾下各自到伺服器的 tick。 */
	private final List<Long> rodUses = new ArrayList<>();
	/** 還在飛向玩家的漁獲各自進背包的 tick。 */
	private final List<Long> catchesInFlight = new ArrayList<>();
	private Hook hook;
	private Vec3 hookVelocity;
	/** 浮標落水的 tick；還在飛或停在地上是 -1。 */
	private long hookLanded = -1;
	private int navStarted;
	private long navStartedAt;
	private int walkTicks = -1;
	private Vec3 walkTo;

	/** 送出去、伺服器還沒處理的一下：手上的東西照送出當下的樣子。 */
	private record Use(long arrives, int sequence, BlockPos clicked, Direction face, ItemStack held) {}

	/** 一格的預測：最後一次預測的序號，以及結算時要套用的狀態(最後收到的伺服器狀態，沒收到就是預測前的樣子)。 */
	private static final class Prediction {
		int sequence;
		BlockState settle;
	}

	public FakeClient(TaskHarness harness) {
		this.harness = harness;
		World world = blank(World.class);
		world.blocks = client;
		world.chunks = blank(Chunks.class);
		world.chunks.world = world;
		serverLevel = blank(World.class);
		serverLevel.blocks = server;
		Body body = blank(Body.class);
		body.world = world;
		inventory = new Inventory(body, new EntityEquipment());
		body.items = inventory;
		set(LivingEntity.class, body, "attributes", new AttributeMap(Player.createAttributes().build()));
		set(Entity.class, body, "eyeHeight", 1.62f);
		set(Entity.class, body, "onGround", true);
		Clicks clicks = blank(Clicks.class);
		clicks.owner = this;
		mc = blank(Minecraft.class);
		mc.level = world;
		mc.player = body;
		mc.gameMode = clicks;
		level = world;
		player = body;
		standAt(0.5, 64, 0.5);
		if (active == null) before = (Minecraft) get(Minecraft.class, null, "instance");
		active = this;
		set(Minecraft.class, null, "instance", mc);
		harness.client = mc;
		harness.beforeTick = this::beforeTick;
	}

	/** 還原全域的 {@code Minecraft} 實例；用到 {@link FakeClient} 的測試在每個案例結束後呼叫。 */
	public static void release() {
		if (active == null) return;
		set(Minecraft.class, null, "instance", before);
		active = null;
		before = null;
	}

	// ---- 佈置 ----

	/** 開場的地形：客戶端與伺服器都有。 */
	public void block(BlockPos pos, Block block) {
		client.put(pos.immutable(), block.defaultBlockState());
		server.put(pos.immutable(), block.defaultBlockState());
	}

	/** 一片平地：{@code y} 那一層從 (x1, z1) 到 (x2, z2)。 */
	public void floor(int x1, int z1, int x2, int z2, int y, Block block) {
		for (BlockPos p : BlockPos.betweenClosed(x1, y, z1, x2, y, z2)) block(p, block);
	}

	/** 玩家站的位置(腳底)。 */
	public void standAt(double x, double y, double z) {
		set(Entity.class, player, "position", new Vec3(x, y, z));
		set(Entity.class, player, "blockPosition", BlockPos.containing(x, y, z));
		set(Entity.class, player, "bb", new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3));
	}

	/** 背包第 {@code slot} 格(0–8 是快捷列)變成這樣；開場佈置與伺服器同步背包都用它。 */
	public void give(int slot, Item item, int count) {
		inventory.setItem(slot, new ItemStack(item, count));
	}

	/** 伺服器同步背包：多了這些東西(先疊到同種的那一格，疊不下放進第一個空格)。 */
	public void receive(Item item, int count) {
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			ItemStack at = inventory.getItem(i);
			if (at.is(item) && at.getCount() + count <= at.getMaxStackSize()) {
				at.grow(count);
				return;
			}
		}
		for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
			if (inventory.getItem(i).isEmpty()) {
				inventory.setItem(i, new ItemStack(item, count));
				return;
			}
		}
	}

	/** 導航每次收到目標，{@code ticks} 個 tick 後玩家就站到這個位置(腳底)、導航停下；沒設定就一直走不到。 */
	public void walkArrives(int ticks, double x, double y, double z) {
		walkTicks = ticks;
		walkTo = new Vec3(x, y, z);
	}

	/** 浮標現在在哪一格；沒有浮標回 null。 */
	public BlockPos bobber() {
		return hook == null ? null : hook.blockPosition();
	}

	public int count(Item item) {
		int n = 0;
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			if (inventory.getItem(i).is(item)) n += inventory.getItem(i).getCount();
		}
		return n;
	}

	// ---- 伺服器 ----

	/** 伺服器拒絕之後點在這一格上的操作：自己的世界不改，照樣回送那兩格與 ack。 */
	public void refuse(BlockPos clicked) {
		refused.add(clicked.immutable());
	}

	/** 伺服器對點在這一格上的操作什麼都不回，也沒有 ack(伺服器卡住)。 */
	public void ignore(BlockPos clicked) {
		ignored.add(clicked.immutable());
	}

	/** 別的玩家或世界自己改了這一格：伺服器的世界立刻改變，更新在這個 tick 到客戶端。 */
	public void serverSets(BlockPos pos, BlockState state) {
		server.put(pos.immutable(), state);
		receive(pos.immutable());
	}

	public BlockState clientBlock(BlockPos pos) {
		return client.getOrDefault(pos, Blocks.AIR.defaultBlockState());
	}

	public BlockState serverBlock(BlockPos pos) {
		return server.getOrDefault(pos, Blocks.AIR.defaultBlockState());
	}

	private void beforeTick() {
		for (Use use : List.copyOf(inFlight)) {
			if (use.arrives() > harness.tick) continue;
			inFlight.remove(use);
			if (ignored.contains(use.clicked())) continue;
			if (!refused.contains(use.clicked())) server.putAll(effect(serverLevel, use.held(), use.clicked(), use.face()));
			receive(use.clicked());
			receive(use.clicked().relative(use.face()));
			acks.add(new long[]{harness.tick + ackDelay, use.sequence()});
		}
		for (long[] ack : List.copyOf(acks)) {
			if (ack[0] > harness.tick) continue;
			acks.remove(ack);
			settle((int) ack[1]);
		}
		walk();
		fish();
		harness.kit.tracker.tick(mc);
	}

	private void walk() {
		if (harness.nav.started != navStarted) {
			navStarted = harness.nav.started;
			navStartedAt = harness.tick;
		}
		if (walkTo == null || !harness.nav.busy || harness.tick - navStartedAt < walkTicks) return;
		standAt(walkTo.x, walkTo.y, walkTo.z);
		harness.nav.busy = false;
	}

	/** 伺服器這一 tick 的釣魚：浮標先動，再處理到達的那幾下，最後把飛到的漁獲放進背包。 */
	private void fish() {
		if (hook != null) tickHook();
		for (Long arrives : List.copyOf(rodUses)) {
			if (arrives > harness.tick) continue;
			rodUses.remove(arrives);
			if (hook == null) cast();
			else reel();
		}
		for (Long arrives : List.copyOf(catchesInFlight)) {
			if (arrives > harness.tick) continue;
			catchesInFlight.remove(arrives);
			receive(catches, 1);
		}
	}

	private void cast() {
		double yaw = Math.toRadians(player.getYRot()), pitch = Math.toRadians(player.getXRot());
		Vec3 heading = new Vec3(-Math.sin(yaw), Math.clamp(-Math.tan(pitch), -5, 5), Math.cos(yaw));
		hook = blank(Hook.class);
		hookVelocity = heading.scale(0.6 / heading.length() + 0.5);
		hookLanded = -1;
		moveHook(new Vec3(player.getX() - Math.sin(yaw) * 0.3, player.getEyeY(), player.getZ() + Math.cos(yaw) * 0.3));
		player.fishing = hook;
	}

	private void reel() {
		if (hook.bitten && catchDelay >= 0) catchesInFlight.add(harness.tick + catchDelay);
		hook = null;
		player.fishing = null;
	}

	private void tickHook() {
		if (hookLanded >= 0) {
			long cycle = (harness.tick - hookLanded) % (biteAfter + nibbleTicks);
			hook.bitten = biteAfter >= 0 && cycle >= biteAfter;
			return;
		}
		if (hookVelocity == null) return;
		hookVelocity = hookVelocity.add(0, -0.03, 0);
		Vec3 next = hook.position().add(hookVelocity);
		BlockState into = serverBlock(BlockPos.containing(next));
		if (!into.getFluidState().isEmpty()) {
			moveHook(next);
			hookLanded = harness.tick;
		} else if (into.isAir()) {
			moveHook(next);
			hookVelocity = hookVelocity.scale(0.92);
		} else {
			hookVelocity = null;
		}
	}

	private void moveHook(Vec3 to) {
		set(Entity.class, hook, "position", to);
		set(Entity.class, hook, "blockPosition", BlockPos.containing(to));
	}

	private InteractionResult useItem() {
		ItemStack held = inventory.getSelectedItem();
		sent.add("t" + harness.tick + " use " + blockagent.game.Inv.id(held));
		if (!held.is(Items.FISHING_ROD)) return InteractionResult.PASS;
		rodUses.add(harness.tick + serverDelay);
		return InteractionResult.SUCCESS;
	}

	/** 客戶端收到伺服器送來這一格現在的狀態。 */
	private void receive(BlockPos pos) {
		BlockState state = serverBlock(pos);
		Prediction pending = predicted.get(pos);
		if (pending != null) {
			pending.settle = state;
			return;
		}
		apply(pos, state);
	}

	/** ack 到了：序號不超過它的預測結算成最後收到的伺服器狀態。 */
	private void settle(int upTo) {
		for (BlockPos pos : List.copyOf(predicted.keySet())) {
			Prediction p = predicted.get(pos);
			if (p.sequence > upTo) continue;
			predicted.remove(pos);
			apply(pos, p.settle);
		}
		harness.kit.tracker.onBlockChangedAck(level, upTo);
	}

	private void apply(BlockPos pos, BlockState state) {
		client.put(pos, state);
		harness.kit.tracker.onServerBlockState(level, pos, state);
	}

	/** 這一下在 {@code world} 裡會改變哪些格子(客戶端預測與伺服器處理用同一套規則，各看各的世界)。 */
	private static Map<BlockPos, BlockState> effect(World world, ItemStack held, BlockPos pos, Direction face) {
		BlockState at = world.getBlockState(pos);
		if (held.is(ItemTags.HOES)) {
			boolean tills = face != Direction.DOWN && at.is(BlockTags.TURNS_INTO_FARMLAND) && world.getBlockState(pos.above()).isAir();
			return tills ? Map.of(pos, Blocks.FARMLAND.defaultBlockState()) : Map.of();
		}
		if (held.getItem() instanceof BlockItem item) {
			BlockPos target = pos.relative(face);
			BlockState placed = item.getBlock().defaultBlockState();
			return world.getBlockState(target).canBeReplaced() && placed.canSurvive(world, target) ? Map.of(target, placed) : Map.of();
		}
		return Map.of();
	}

	private InteractionResult useItemOn(BlockHitResult hit) {
		ItemStack held = inventory.getSelectedItem();
		BlockPos pos = hit.getBlockPos().immutable();
		Direction face = hit.getDirection();
		BlockState at = clientBlock(pos);
		int seq = ++sequence;
		sent.add("t" + harness.tick + " use " + blockagent.game.Inv.id(held) + " on " + pos.toShortString() + " " + face);
		inFlight.add(new Use(harness.tick + serverDelay, seq, pos, face, held.copy()));
		Map<BlockPos, BlockState> change = effect((World) level, held, pos, face);
		if (change.isEmpty()) return InteractionResult.PASS;
		// 工具把方塊變成別的：原本是天然或自己的，變完才算自己的；放出來的方塊都算
		boolean owned = held.getItem() instanceof BlockItem || harness.kit.guard.isNatural(at) || harness.kit.guard.isOwned(level, pos, at);
		if (held.getItem() instanceof BlockItem) held.shrink(1);
		change.forEach((p, state) -> {
			Prediction pending = predicted.computeIfAbsent(p, _ -> new Prediction());
			if (pending.settle == null) pending.settle = clientBlock(p);
			pending.sequence = seq;
			client.put(p, state);
			if (owned) harness.kit.tracker.onPlaceAttempt(p, state);
		});
		return InteractionResult.SUCCESS;
	}

	// ---- 略過建構式的原版類別 ----

	@SuppressWarnings("unchecked")
	private static <T> T blank(Class<T> type) {
		try {
			Class<?> unsafe = Class.forName("sun.misc.Unsafe");
			var field = unsafe.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (T) unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Object get(Class<?> owner, Object target, String name) {
		try {
			var field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return field.get(target);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void set(Class<?> owner, Object target, String name, Object value) {
		try {
			var field = owner.getDeclaredField(name);
			field.setAccessible(true);
			field.set(target, value);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static class World extends ClientLevel {
		Map<BlockPos, BlockState> blocks;
		Chunks chunks;

		@Override
		public ClientChunkCache getChunkSource() {
			return chunks;
		}

		World() {
			super(null, null, null, null, 0, 0, null, false, 0, 0);
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
		}

		@Override
		public FluidState getFluidState(BlockPos pos) {
			return getBlockState(pos).getFluidState();
		}

		@Override
		public ResourceKey<Level> dimension() {
			return Level.OVERWORLD;
		}

		@Override
		public boolean isClientSide() {
			return true;
		}

		@Override
		public boolean isLoaded(BlockPos pos) {
			return true;
		}

		@Override
		public int getMinY() {
			return -64;
		}

		@Override
		public int getHeight() {
			return 384;
		}

		@Override
		public int getRawBrightness(BlockPos pos, int darkening) {
			return 15;
		}

		@Override
		public long getOverworldClockTime() {
			return 1000;
		}

		@Override
		public List<Entity> getEntities(Entity except, AABB box, Predicate<? super Entity> keep) {
			return List.of();
		}

		@Override
		public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> type, AABB box, Predicate<? super T> keep) {
			return List.of();
		}
	}

	/** 每個區塊都算載入了，內容照佈置的方塊。 */
	private static class Chunks extends ClientChunkCache {
		World world;

		Chunks() {
			super(null, 0);
		}

		@Override
		public LevelChunk getChunkNow(int x, int z) {
			Column column = blank(Column.class);
			column.parts = new LevelChunkSection[world.getHeight() >> 4];
			for (int i = 0; i < column.parts.length; i++) {
				Part part = blank(Part.class);
				part.world = world;
				part.corner = new BlockPos(x << 4, world.getMinY() + (i << 4), z << 4);
				column.parts[i] = part;
			}
			return column;
		}
	}

	private static class Column extends LevelChunk {
		LevelChunkSection[] parts;

		Column() {
			super((Level) null, (net.minecraft.world.level.ChunkPos) null);
		}

		@Override
		public LevelChunkSection[] getSections() {
			return parts;
		}

		@Override
		public int getMinSectionY() {
			return -4;
		}
	}

	/** 一個 16 格見方的區段：不建調色盤，每格直接問世界。 */
	private static class Part extends LevelChunkSection {
		World world;
		BlockPos corner;

		Part() {
			super((PalettedContainerFactory) null);
		}

		@Override
		public BlockState getBlockState(int x, int y, int z) {
			return world.getBlockState(corner.offset(x, y, z));
		}

		@Override
		public boolean hasOnlyAir() {
			return false;
		}

		@Override
		public boolean maybeHas(Predicate<BlockState> wanted) {
			return true;
		}
	}

	/** 浮標：位置由 {@link FakeClient#tickHook} 決定；咬鉤與否走正式程式讀的那個介面(遊戲裡由 Mixin 接到 {@code biting} 欄位)。 */
	private static class Hook extends FishingHook implements FishingHookAccessor {
		boolean bitten;

		Hook() {
			super((EntityType<? extends FishingHook>) null, (Level) null);
		}

		@Override
		public boolean blockagent$isBiting() {
			return bitten;
		}
	}

	private static class Body extends LocalPlayer {
		World world;
		Inventory items;

		Body() {
			super(null, null, null, null, null, null, false, null, null);
		}

		@Override
		public Level level() {
			return world;
		}

		@Override
		public Inventory getInventory() {
			return items;
		}

		@Override
		public ItemStack getMainHandItem() {
			return items.getSelectedItem();
		}

		@Override
		public ItemStack getOffhandItem() {
			return ItemStack.EMPTY;
		}

		@Override
		public float getHealth() {
			return 20;
		}

		@Override
		public FoodData getFoodData() {
			return new FoodData();
		}

		@Override
		public boolean swing(InteractionHand hand, SwingAnimation how, boolean send) {
			return true;
		}

		/** 原版讀的是鍵盤輸入；視線檢查({@code CollisionContext.of})會問。 */
		@Override
		public boolean isShiftKeyDown() {
			return false;
		}
	}

	private static class Clicks extends MultiPlayerGameMode {
		FakeClient owner;

		Clicks() {
			super(null, null);
		}

		@Override
		public InteractionResult useItemOn(LocalPlayer p, InteractionHand hand, BlockHitResult hit) {
			return owner.useItemOn(hit);
		}

		@Override
		public InteractionResult useItem(Player p, InteractionHand hand) {
			return owner.useItem();
		}
	}
}
