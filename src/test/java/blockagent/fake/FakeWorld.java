package blockagent.fake;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static blockagent.fake.Blank.blank;

/**
 * 假的世界：方塊照一張表、方塊實體與實體各一份，除了 {@link #unloaded} 列出的區塊都算載入了。客戶端看到的世界與伺服器的世界各一個。
 */
public class FakeWorld extends ClientLevel {
	Map<BlockPos, BlockState> blocks;
	/** 方塊實體(告示牌這類)：方塊被換掉時不會跟著消失。 */
	Map<BlockPos, net.minecraft.world.level.block.entity.BlockEntity> blockEntities;
	Chunks chunks;
	/**
	 * 客戶端沒載入的區塊(ChunkPos 的 long 值)，null 是全部載入。照原版：{@code Level.getBlockState} 經 {@code getChunk(x, z)} 拿到
	 * {@code ClientChunkCache} 的空區塊，讀到 {@code VOID_AIR}(javap 26.3 {@code EmptyLevelChunk.getBlockState})；
	 * {@code getChunk(x, z, status, false)} 回 null，所以 {@code isLoaded}、{@code hasChunk}、{@code getChunkNow} 都說沒有。
	 */
	java.util.Set<Long> unloaded;
	public List<Entity> entities;
	/** 固定種子：原版建構式要的亂數(例如生物的初始朝向)每次都一樣。 */
	net.minecraft.util.RandomSource dice;

	@Override
	public Iterable<Entity> entitiesForRendering() {
		return entities;
	}

	@Override
	public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
		return net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS;
	}

	@Override
	public net.minecraft.util.RandomSource getRandom() {
		return dice;
	}

	@Override
	public Entity getEntity(int id) {
		for (Entity e : entities) if (e.getId() == id) return e;
		return null;
	}

	@Override
	public ClientChunkCache getChunkSource() {
		return chunks;
	}

	FakeWorld() {
		super(null, null, null, null, 0, 0, null, false, 0, 0);
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		if (!chunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return Blocks.VOID_AIR.defaultBlockState();
		return blocks.getOrDefault(pos, Blocks.AIR.defaultBlockState());
	}

	boolean chunkLoaded(int x, int z) {
		return unloaded == null || !unloaded.contains(net.minecraft.world.level.ChunkPos.pack(x, z));
	}

	/**
	 * 主世界的維度型別(建構時沒有登記，原版的 {@code dimensionTypeRegistration} 是 null)。參數照 26.3 {@code DimensionTypes.bootstrap}
	 * 主世界那一個(javap：沒有固定時間、有天空光、沒有天花板、沒有龍戰、座標比例 1、y -64 起 384 格高、環境光 0、
	 * 生怪亮度 {@code UniformInt.of(0, 7)} 與方塊光上限 0)；燃燒標籤、時間線與時鐘用空的(替身不看)。
	 */
	private static final net.minecraft.world.level.dimension.DimensionType OVERWORLD = new net.minecraft.world.level.dimension.DimensionType(
		false, true, false, false, 1.0, -64, 384, 384, net.minecraft.core.HolderSet.empty(), 0.0f,
		new net.minecraft.world.level.dimension.DimensionType.MonsterSettings(net.minecraft.util.valueproviders.UniformInt.of(0, 7), 0),
		net.minecraft.world.level.dimension.DimensionType.Skybox.OVERWORLD, net.minecraft.world.level.CardinalLighting.Type.DEFAULT,
		net.minecraft.world.attribute.EnvironmentAttributeMap.EMPTY, net.minecraft.core.HolderSet.empty(), java.util.Optional.empty());

	@Override
	public net.minecraft.world.level.dimension.DimensionType dimensionType() {
		return OVERWORLD;
	}

	/** 沒有光照引擎：方塊光與天空光一律 0，像沒有光源的地底；放了火把也不會變亮。 */
	@Override
	public int getBrightness(net.minecraft.world.level.LightLayer layer, BlockPos pos) {
		return 0;
	}

	/**
	 * 只有伺服器的世界有：原版程式改了伺服器的一格(例如 {@code AnvilMenu.onTake} 讓鐵砧受損或碎掉)時，照方塊更新送到客戶端。
	 * 客戶端的世界不設，{@link #setBlock} 照舊交給原版(假的區塊不存方塊，客戶端的預測由 {@code FakeBlocks} 自己記)。
	 */
	java.util.function.Consumer<BlockPos> changed;

	@Override
	public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursion) {
		if (changed == null) return super.setBlock(pos, state, flags, recursion);
		if (getBlockState(pos) == state) return false;
		blocks.put(pos.immutable(), state);
		changed.accept(pos.immutable());
		return true;
	}

	/** 方塊換成不帶這個方塊實體的就沒有了(原版 {@code LevelChunk.setBlockState} 在新方塊不合 {@code isValidBlockState} 時 {@code removeBlockEntity})。 */
	@Override
	public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
		var entity = blockEntities.get(pos);
		return entity != null && entity.isValidBlockState(getBlockState(pos)) ? entity : null;
	}

	/** 區塊不用存檔(原版在這裡把方塊實體所在的區塊標成要存)。 */
	@Override
	public void blockEntityChanged(BlockPos pos) {
	}

	/** 沒有畫面要重畫(原版客戶端在這裡通知畫面，伺服器在這裡把方塊與方塊實體送給玩家：後者由各個替身自己送)。 */
	@Override
	public void sendBlockUpdated(BlockPos pos, BlockState before, BlockState after, int flags) {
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
		return chunkLoaded(pos.getX() >> 4, pos.getZ() >> 4);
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

	/** 假的世界沒有聲音與粒子(世界事件，例如鐵砧碎裂的聲音 1029)。 */
	@Override
	public void levelEvent(Entity source, int type, BlockPos pos, int data) {
	}

	/** 假的世界沒有聲音。 */
	@Override
	public void playSound(Entity source, double x, double y, double z, net.minecraft.sounds.SoundEvent sound, net.minecraft.sounds.SoundSource category,
		float volume, float pitch) {
	}

	@Override
	public long getOverworldClockTime() {
		return 1000;
	}

	@Override
	public List<Entity> getEntities(Entity except, AABB box, Predicate<? super Entity> keep) {
		return entities.stream().filter(e -> e != except && e.getBoundingBox().intersects(box) && keep.test(e)).toList();
	}

	@Override
	public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> type, AABB box, Predicate<? super T> keep) {
		List<T> found = new ArrayList<>();
		for (Entity e : entities) {
			T cast = type.tryCast(e);
			if (cast != null && e.getBoundingBox().intersects(box) && keep.test(cast)) found.add(cast);
		}
		return found;
	}

	/** 沒列在 {@link #unloaded} 的區塊都算載入了，內容照佈置的方塊；沒載入的照原版 {@code ClientChunkCache.getChunk}：要建就給空區塊，不建回 null。 */
	static class Chunks extends ClientChunkCache {
		FakeWorld world;
		Map<Long, Column> cache;

		Chunks() {
			super(null, 0);
		}

		@Override
		public LevelChunk getChunk(int x, int z, net.minecraft.world.level.chunk.status.ChunkStatus status, boolean create) {
			return create ? column(x, z) : getChunkNow(x, z);
		}

		@Override
		public LevelChunk getChunkNow(int x, int z) {
			return world.chunkLoaded(x, z) ? column(x, z) : null;
		}

		/** 一柱區塊；沒載入的那柱每格讀到的是 {@code VOID_AIR}(世界的 {@code getBlockState} 決定)，當成原版的空區塊。 */
		private LevelChunk column(int x, int z) {
			if (cache == null) cache = new java.util.HashMap<>();
			long key = net.minecraft.world.level.ChunkPos.pack(x, z);
			Column existing = cache.get(key);
			if (existing != null) return existing;
			Column column = blank(Column.class);
			column.world = world;
			column.cornerX = x << 4;
			column.cornerZ = z << 4;
			column.parts = new LevelChunkSection[world.getHeight() >> 4];
			for (int i = 0; i < column.parts.length; i++) {
				Part part = blank(Part.class);
				part.world = world;
				part.corner = new BlockPos(x << 4, world.getMinY() + (i << 4), z << 4);
				column.parts[i] = part;
			}
			cache.put(key, column);
			return column;
		}
	}

	static class Column extends LevelChunk {
		LevelChunkSection[] parts;
		FakeWorld world;
		int cornerX;
		int cornerZ;

		/**
		 * 這一柱最高的非空氣方塊的高度(javap 26.3 {@code ChunkAccess.getHeight} 回 {@code getFirstAvailable - 1}，{@code Level.getHeight} 再加一)；
		 * 各種高度圖在佈置出來的小場地上沒有差別，整柱是空的回最低高度減一。
		 */
		@Override
		public int getHeight(net.minecraft.world.level.levelgen.Heightmap.Types type, int x, int z) {
			int wx = cornerX + (x & 15), wz = cornerZ + (z & 15);
			var pred = type.isOpaque();
			int top = world.getMinY() - 1;
			if (world.blocks.size() <= 256) {
				for (BlockPos p : world.blocks.keySet()) {
					if (p.getX() == wx && p.getZ() == wz && p.getY() > top && pred.test(world.blocks.get(p))) top = p.getY();
				}
				return top;
			}
			BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
			for (int y = world.getMinY() + world.getHeight() - 1; y >= world.getMinY(); y--) {
				BlockState st = world.blocks.get(m.set(wx, y, wz));
				if (st != null && pred.test(st)) return y;
			}
			return top;
		}

		Column() {
			super((Level) null, (net.minecraft.world.level.ChunkPos) null);
		}

		/** 原版的碰撞直接問區塊柱。 */
		@Override
		public BlockState getBlockState(BlockPos pos) {
			return world.getBlockState(pos);
		}

		@Override
		public FluidState getFluidState(BlockPos pos) {
			return world.getFluidState(pos);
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
	static class Part extends LevelChunkSection {
		FakeWorld world;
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

		/** 原版查流體前先問區段有沒有流體(沒建調色盤，一律說有，再逐格問世界)。 */
		@Override
		public boolean hasFluid() {
			return true;
		}
	}
}
