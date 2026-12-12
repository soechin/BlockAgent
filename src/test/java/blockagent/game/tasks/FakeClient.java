package blockagent.game.tasks;

import net.minecraft.client.Minecraft;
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
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
 * 其他物品、其他出手方式、實體、走路都沒有；沒覆寫到的原版方法讀的是沒初始化的欄位(null、0、false)，結果不能信。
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
		serverLevel = blank(World.class);
		serverLevel.blocks = server;
		Body body = blank(Body.class);
		body.world = world;
		inventory = new Inventory(body, new EntityEquipment());
		body.items = inventory;
		set(LivingEntity.class, body, "attributes", new AttributeMap(Player.createAttributes().build()));
		set(Entity.class, body, "eyeHeight", 1.62f);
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
		harness.kit.tracker.tick(mc);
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
	}
}
