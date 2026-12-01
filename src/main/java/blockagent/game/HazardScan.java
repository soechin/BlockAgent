package blockagent.game;

import blockagent.core.DragonPolicy;
import blockagent.core.Hazards;
import blockagent.game.combat.DragonFight;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 讀世界給 {@link Hazards} 用的唯一一處(docs/ARCHITECTURE.md §3、§4)：龍息雲、預測的噴火、岩漿和火、站不站得住、
 * 碰到才傷人的方塊、摔落。反射、打龍、近戰走位、找掩體、尋路成本都從這裡拿，不各自掃。
 */
public final class HazardScan {
	private HazardScan() {
	}

	// ---- 龍息 ----

	/**
	 * 龍息雲(粒子是 DRAGON_BREATH)。半徑是呼叫當下的值：龍火球的雲會從 3 變大到 7。
	 * 還在等待(isWaiting，龍火球的雲落地後等 20 tick 才開始傷人)的也算：馬上就會傷人，不能站在裡面等
	 * (遊戲測試：客戶端先看到已生效 1 tick，接著同步成等待中，只看生效的雲會讓反射立刻收手、站在雲中央等它生效)。
	 */
	public static List<DragonPolicy.Cloud> breathClouds(Level level, AABB area) {
		List<DragonPolicy.Cloud> out = new ArrayList<>();
		for (AreaEffectCloud c : level.getEntitiesOfClass(AreaEffectCloud.class, area,
			c -> c.isAlive() && c.getParticle().getType() == ParticleTypes.DRAGON_BREATH)) {
			out.add(new DragonPolicy.Cloud(c.getX(), c.getY(), c.getZ(), c.getRadius()));
		}
		return out;
	}

	/**
	 * 玩家周圍 range 格內的龍息雲，加上龍在吼叫或噴火時預測會噴出的範圍({@link Hazards#predictedFlame})。
	 * 碰到、挑落腳點、算離開都用 {@link Hazards#breathEdge} 對這份清單算。
	 */
	public static List<DragonPolicy.Cloud> clouds(Minecraft mc, double range) {
		List<DragonPolicy.Cloud> out = breathClouds(mc.level, mc.player.getBoundingBox().inflate(range));
		EnderDragon d = DragonFight.findDragon(mc.level);
		if (d != null && d.distanceTo(mc.player) <= range + DragonPolicy.FLAME_AHEAD + DragonPolicy.FLAME_RADIUS + 16) {
			Hazards.predictedFlame(DragonFight.phase(d), d.head.getX(), d.head.getZ(), d.getX(), d.getZ()).ifPresent(out::add);
		}
		return out;
	}

	/**
	 * 玩家碰不碰到雲用的腳的位置：在空中(跳起來、被擊退)時用正下方落地的高度。雲只有 0.5 格高，跳起來時腳在雲上面，
	 * 但馬上就落回雲裡(遊戲測試：Baritone 起步跳一下，反射在半空算成離開雲而收手，落地又觸發)。
	 */
	public static Vec3 standingPos(net.minecraft.client.player.LocalPlayer p) {
		if (p.onGround() || p.isInLiquid() || p.onClimbable()) return p.position();
		Level level = p.level();
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos(p.getBlockX(), p.getBlockY(), p.getBlockZ());
		for (int i = 0; i < 4 && m.getY() > level.getMinY(); i++) {
			m.move(0, -1, 0);
			BlockState s = level.getBlockState(m);
			if (!s.getCollisionShape(level, m).isEmpty()) {
				return new Vec3(p.getX(), Math.min(p.getY(), m.getY() + s.getCollisionShape(level, m).max(net.minecraft.core.Direction.Axis.Y)), p.getZ());
			}
		}
		return p.position();
	}

	/** 腳在 pos 那格中央時離最近的雲邊多遠(負的是在雲裡)。 */
	public static double breathEdge(BlockPos feet, List<DragonPolicy.Cloud> clouds) {
		return Hazards.breathEdge(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, clouds);
	}

	public static double breathEdge(Vec3 feet, List<DragonPolicy.Cloud> clouds) {
		return Hazards.breathEdge(feet.x, feet.y, feet.z, clouds);
	}

	// ---- 方塊 ----

	public static Hazards.Terrain terrain(Level level) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return new Hazards.Terrain() {
			@Override
			public boolean loaded(int x, int y, int z) {
				return level.isLoaded(m.set(x, y, z));
			}

			@Override
			public boolean solid(int x, int y, int z) {
				m.set(x, y, z);
				return !level.getBlockState(m).getCollisionShape(level, m).isEmpty();
			}

			@Override
			public boolean fluid(int x, int y, int z) {
				return !level.getFluidState(m.set(x, y, z)).isEmpty();
			}
		};
	}

	/** 岩漿或火(含靈魂火)。 */
	public static boolean burns(BlockState s) {
		return s.getFluidState().is(FluidTags.LAVA) || s.getBlock() instanceof BaseFireBlock;
	}

	public static Hazards.Burning burning(Level level) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return (x, y, z) -> burns(level.getBlockState(m.set(x, y, z)));
	}

	/** 方塊 ID(不含命名空間)；熄滅的營火回傳 {@code campfire_unlit}，不算會傷人(R49)。 */
	public static Hazards.Blocks blocks(Level level) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return (x, y, z) -> {
			BlockState s = level.getBlockState(m.set(x, y, z));
			String id = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
			if (s.getBlock() instanceof CampfireBlock && s.hasProperty(CampfireBlock.LIT) && !s.getValue(CampfireBlock.LIT)) return id + "_unlit";
			return id;
		};
	}

	/** 腳在 feet 站不站得住({@link Hazards#standable})。 */
	public static boolean standable(Level level, BlockPos feet) {
		return Hazards.standable(terrain(level), feet.getX(), feet.getY(), feet.getZ());
	}

	/** 腳在 feet 會不會被岩漿或火燒到(在裡面或相鄰 1 格，含斜角)。 */
	public static boolean burnTouches(Level level, BlockPos feet) {
		return Hazards.burnTouches(burning(level), feet.getX(), feet.getY(), feet.getZ());
	}

	/** 腳在 feet 會不會被碰到才傷人的方塊傷到(甜莓叢、凋零玫瑰、點著的營火、細雪、岩漿塊、仙人掌旁)。 */
	public static boolean contactTouches(Level level, BlockPos feet) {
		return Hazards.contactTouches(blocks(level), feet.getX(), feet.getY(), feet.getZ());
	}

	/**
	 * 從 feet 這格往下掉會扣多少血({@link Hazards#fallDamage})：往下找第一個有碰撞或有液體的方塊當落點。
	 * maxDrop 格內都沒有就當成摔到底(回傳正無限大：虛空或很深的洞)。
	 */
	public static double fallDamage(Level level, BlockPos feet, int maxDrop) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		Hazards.Blocks ids = blocks(level);
		for (int dy = 1; dy <= maxDrop; dy++) {
			m.set(feet.getX(), feet.getY() - dy, feet.getZ());
			if (m.getY() < level.getMinY()) return Double.POSITIVE_INFINITY;
			BlockState s = level.getBlockState(m);
			if (s.getFluidState().is(FluidTags.WATER)) return 0;
			String id = ids.id(m.getX(), m.getY(), m.getZ());
			if (Hazards.NO_FALL_DAMAGE.contains(id)) return 0;
			if (!s.getCollisionShape(level, m).isEmpty() || !s.getFluidState().isEmpty()) {
				return Hazards.fallDamage(dy - 1, id);
			}
		}
		return Double.POSITIVE_INFINITY;
	}

	// ---- 虛空邊緣 ----

	/** 虛空距離場的範圍(玩家周圍 ±40 格)：場內離邊緣 ≤ 16 格的格子才可能看不到場外的虛空，玩家 20 tick 衝刺最多走 5.6 格，查的點都在中間。 */
	private static final int VOID_GRID = 40;
	/** 每 20 tick 重算一次，或玩家離上次的中心超過 8 格時。 */
	private static final int VOID_REFRESH = 20;
	private static final double VOID_RECENTER = 8;
	private static double[] voidField;
	private static int voidX0, voidZ0;
	private static long voidAt = Long.MIN_VALUE;
	private static Level voidLevel;

	/**
	 * (x, z) 那一欄離虛空邊緣多遠(往下都沒有方塊的欄，{@link Hazards#voidDistances})，最多回傳 {@link Hazards#VOID_MARGIN}。
	 * 所有按鍵走位(打龍、近戰走位)都用這份距離配 {@link Hazards#voidPenalty} 扣分(ARCHITECTURE §4.2)。
	 * 還沒載入的區塊不算虛空(客戶端看不到的欄高度圖是最低，會被誤當成虛空)。
	 */
	public static double voidDistance(net.minecraft.client.player.LocalPlayer p, double x, double z) {
		refreshVoid(p);
		int w = 2 * VOID_GRID + 1;
		int ix = (int) Math.floor(x) - voidX0, iz = (int) Math.floor(z) - voidZ0;
		if (ix < 0 || iz < 0 || ix >= w || iz >= w) return Hazards.VOID_MARGIN;
		return voidField[ix * w + iz];
	}

	private static void refreshVoid(net.minecraft.client.player.LocalPlayer p) {
		Level level = p.level();
		long now = level.getGameTime();
		if (voidField != null && voidLevel == level && now >= voidAt && now - voidAt < VOID_REFRESH
			&& Math.abs(p.getBlockX() - VOID_GRID - voidX0) <= VOID_RECENTER && Math.abs(p.getBlockZ() - VOID_GRID - voidZ0) <= VOID_RECENTER) {
			return;
		}
		voidAt = now;
		voidLevel = level;
		int w = 2 * VOID_GRID + 1;
		voidX0 = p.getBlockX() - VOID_GRID;
		voidZ0 = p.getBlockZ() - VOID_GRID;
		boolean[] voids = new boolean[w * w];
		int floor = level.getMinY();
		for (int x = 0; x < w; x++) {
			for (int z = 0; z < w; z++) {
				int bx = voidX0 + x, bz = voidZ0 + z;
				voids[x * w + z] = level.hasChunk(bx >> 4, bz >> 4) && level.getHeight(Heightmap.Types.WORLD_SURFACE, bx, bz) <= floor;
			}
		}
		voidField = Hazards.voidDistances(voids, w, w);
	}
}
