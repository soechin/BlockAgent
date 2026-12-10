package blockagent.game.scan;


import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Inv;
import blockagent.game.tasks.Moves;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.world.Hazards;
import blockagent.core.Survival;
import blockagent.game.combat.DragonFight;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;

import java.util.ArrayList;
import java.util.List;

/**
 * 讀世界給 {@link Hazards} 用的唯一一處(docs/ARCHITECTURE.md §3、§4)：龍息雲、預測的噴火、岩漿和火、站不站得住、
 * 碰到才傷人的方塊、摔落。反射、打龍、近戰走位、找掩體、尋路成本都從這裡拿，不各自掃。
 */
public final class HazardScan {
	private HazardScan() {
	}

	// ---- 終界龍 ----

	public static EnderDragonPart dragonPart(EnderDragon dragon, String name, int index) {
		int seen = 0;
		for (EnderDragonPart part : dragon.getSubEntities()) {
			if (part.name.equals(name) && seen++ == index) return part;
		}
		return dragon.head;
	}

	public static DragonPolicy.Parts dragonParts(EnderDragon dragon) {
		return new DragonPolicy.Parts(dragonBox(dragon.head), dragonBox(dragonPart(dragon, "neck", 0)),
			dragonBox(dragonPart(dragon, "wing", 0)), dragonBox(dragonPart(dragon, "wing", 1)));
	}

	private static DragonPolicy.Box dragonBox(EnderDragonPart part) {
		AABB b = part.getBoundingBox();
		return new DragonPolicy.Box(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ);
	}

	public static boolean dragonFlying(EnderDragon dragon) {
		return !dragon.getPhaseManager().getCurrentPhase().isSitting();
	}


	/**
	 * 龍息雲(粒子是 DRAGON_BREATH)。半徑是呼叫當下的值：龍火球的雲會從 3 變大到 7。
	 * 還在等待(isWaiting，龍火球的雲落地後等 20 tick 才開始傷人)的也算：馬上就會傷人，不能站在裡面等
	 * (遊戲測試：客戶端先看到已生效 1 tick，接著同步成等待中，只看生效的雲會讓反射立刻收手、站在雲中央等它生效)。
	 */
	public static List<DragonPolicy.Cloud> breathClouds(Level level, AABB area) {
		List<DragonPolicy.Cloud> out = new ArrayList<>();
		for (AreaEffectCloud c : Sense.live(level, AreaEffectCloud.class, area, c -> c.isAlive() && c.getParticle().getType() == ParticleTypes.DRAGON_BREATH)) {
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

			@Override
			public boolean water(int x, int y, int z) {
				return level.getFluidState(m.set(x, y, z)).is(FluidTags.WATER);
			}
		};
	}

	/** 岩漿。 */
	public static boolean isLava(BlockState s) {
		return s.getFluidState().is(FluidTags.LAVA);
	}

	/** 火或靈魂火({@link BaseFireBlock}，原版 26.3 硬度 0 瞬碎，不耗工具耐久)。 */
	public static boolean isFire(BlockState s) {
		return s.getBlock() instanceof BaseFireBlock;
	}

	public static boolean isFire(Level level, BlockPos pos) {
		return isFire(level.getBlockState(pos));
	}

	/** 走進去會被纏住、幾乎動不了的方塊({@link Hazards#STUCK_INSIDE})。 */
	public static boolean snares(BlockState s) {
		return Hazards.STUCK_INSIDE.contains(BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath());
	}

	/** 踩在上面會受傷的方塊({@link Hazards#HURT_ON})。 */
	public static boolean hurtsToStandOn(BlockState s) {
		return Hazards.HURT_ON.contains(BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath());
	}

	/** 岩漿或火(含靈魂火)。 */
	public static boolean burns(BlockState s) {
		return isLava(s) || isFire(s);
	}

	public static Hazards.Burning burning(Level level) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return (x, y, z) -> burns(level.getBlockState(m.set(x, y, z)));
	}

	public static Hazards.Burning lava(Level level) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return (x, y, z) -> isLava(level.getBlockState(m.set(x, y, z)));
	}

	public static Hazards.Burning fire(Level level) {
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return (x, y, z) -> isFire(level.getBlockState(m.set(x, y, z)));
	}

	/** 腳在 {@code feet} 附近 1 格(腳下、腳、頭三層)的所有火方塊，依距離由近到遠排序(腳下/腳上最優先)。 */
	public static List<BlockPos> touchingFires(Level level, BlockPos feet) {
		List<BlockPos> out = new ArrayList<>();
		for (int dy = -1; dy <= 1; dy++) {
			for (int dx = -Hazards.BURN_TOUCH; dx <= Hazards.BURN_TOUCH; dx++) {
				for (int dz = -Hazards.BURN_TOUCH; dz <= Hazards.BURN_TOUCH; dz++) {
					BlockPos pos = feet.offset(dx, dy, dz);
					if (isFire(level.getBlockState(pos))) out.add(pos);
				}
			}
		}
		out.sort(java.util.Comparator.comparingDouble(p -> p.distSqr(feet)));
		return out;
	}

	/** 這格火能不能安全左鍵打滅：確為火、伸手搆得到、無方塊遮擋且通過守門員與任務授權(火與靈魂火屬天然方塊)。 */
	public static boolean canExtinguish(Minecraft mc, Agent agent, BlockPos pos) {
		if (mc.player == null || mc.level == null || !isFire(mc.level.getBlockState(pos))) return false;
		if (!Moves.canReach(mc.player, pos)) return false;
		if (Moves.sightLine(mc.level, mc.player, mc.player.getEyePosition(), pos) == null) return false;
		if (!agent.guard.canBreak(mc.level, pos).allowed()) return false;
		var task = agent.tasks.current();
		return task == null || task.authorizesBreak(pos);
	}

	/** 腳邊碰到的燃燒源是否「全部都是可就地打滅的小撮火」(無岩漿、火團不超過上限且每格皆打得到)。 */
	public static boolean allTouchingFiresExtinguishable(Minecraft mc, Agent agent) {
		if (mc.player == null || mc.level == null) return false;
		BlockPos feet = mc.player.blockPosition();
		if (!Hazards.isSmallFirePatch(lava(mc.level), fire(mc.level), feet.getX(), feet.getY(), feet.getZ())) return false;
		List<BlockPos> fires = touchingFires(mc.level, feet);
		if (fires.isEmpty()) return false;
		for (BlockPos pos : fires) {
			if (!canExtinguish(mc, agent, pos)) return false;
		}
		return true;
	}

	/** 尋路接下來 2 步上出現的可就地打滅單格/小撮火。 */
	public static List<BlockPos> upcomingPathFires(Minecraft mc, Agent agent) {
		if (mc.player == null || mc.level == null || !Bari.hasCurrentPath()) return List.of();
		List<BlockPos> out = new ArrayList<>();
		Hazards.Burning l = lava(mc.level), f = fire(mc.level);
		for (BlockPos step : Bari.upcomingPath(2)) {
			for (int dy = 0; dy <= 1; dy++) {
				BlockPos pos = step.above(dy);
				if (isFire(mc.level.getBlockState(pos))
					&& Hazards.isSmallFirePatch(l, f, pos.getX(), pos.getY(), pos.getZ())
					&& canExtinguish(mc, agent, pos) && !out.contains(pos)) {
					out.add(pos);
				}
			}
		}
		return out;
	}

	/**
	 * 左鍵打滅候選清單中第一格打得到的火(26.3 javap {@code BaseFireBlock} 硬度 0，{@code startDestroyBlock} 1 tick 瞬滅且不耗工具耐久)。
	 * {@code aim=true} 時先轉頭對準(僅在未由 Baritone 走路時使用，避免 {@code Moves.lookAt} 停掉路徑)。
	 */
	public static BlockPos extinguishOne(Minecraft mc, Agent agent, List<BlockPos> candidates, boolean aim) {
		if (mc.player == null || mc.gameMode == null || candidates.isEmpty()) return null;
		for (BlockPos pos : candidates) {
			if (!canExtinguish(mc, agent, pos)) continue;
			if (aim) Moves.lookAt(mc.player, Vec3.atCenterOf(pos));
			Direction face = Moves.faceToward(mc.player, pos);
			if (mc.gameMode.startDestroyBlock(pos, face)) {
				mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
				return pos;
			}
		}
		return null;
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
		return fallDamage(level, feet, maxDrop, 0);
	}

	/** 同上，另套用摔落保護 EPF({@link Survival.Protection#epf})。 */
	public static double fallDamage(Level level, BlockPos feet, int maxDrop, int fallEpf) {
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
				return Hazards.fallDamage(dy - 1, id, fallEpf);
			}
		}
		return Double.POSITIVE_INFINITY;
	}

	/** 飄浮結束後的預測摔落傷害(無飄浮、有緩降或下方是水/免摔落方塊時回傳 0)。 */
	public static double predictedLevitationFallDamage(LocalPlayer p) {
		MobEffectInstance lev = p.getEffect(MobEffects.LEVITATION);
		if (lev == null || p.hasEffect(MobEffects.SLOW_FALLING)) return 0;
		Level level = p.level();
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		Hazards.Blocks ids = blocks(level);
		int bx = p.getBlockX(), bz = p.getBlockZ();
		int startY = (int) Math.floor(p.getY() + 0.01);
		double groundY = Double.NaN;
		String landing = null;
		for (int dy = 1; dy <= 64; dy++) {
			int y = startY - dy;
			if (y < level.getMinY()) break;
			m.set(bx, y, bz);
			BlockState s = level.getBlockState(m);
			if (s.getFluidState().is(FluidTags.WATER)) return 0;
			String id = ids.id(bx, y, bz);
			if (Hazards.NO_FALL_DAMAGE.contains(id)) return 0;
			if (!s.getCollisionShape(level, m).isEmpty() || !s.getFluidState().isEmpty()) {
				double top = s.getCollisionShape(level, m).isEmpty() ? 1.0 : s.getCollisionShape(level, m).max(net.minecraft.core.Direction.Axis.Y);
				groundY = y + top;
				landing = id;
				break;
			}
		}
		double heightAboveGround = Double.isNaN(groundY) ? 64.0 : Math.max(0.0, p.getY() - groundY);
		double ceilingClearance = Double.POSITIVE_INFINITY;
		double headTop = p.getBoundingBox().maxY;
		int headStart = (int) Math.floor(headTop);
		for (int dy = 0; dy <= 64; dy++) {
			int y = headStart + dy;
			m.set(bx, y, bz);
			BlockState s = level.getBlockState(m);
			if (!s.getCollisionShape(level, m).isEmpty()) {
				double bottom = y + s.getCollisionShape(level, m).min(net.minecraft.core.Direction.Axis.Y);
				if (bottom >= headTop - 1e-4) {
					ceilingClearance = Math.max(0.0, bottom - headTop);
					break;
				}
			}
		}
		int fallEpf = Inv.wornProtection(p).epf(Survival.DamageKind.FALL);
		return Hazards.levitationFallDamage(heightAboveGround, p.getDeltaMovement().y, lev.getAmplifier(),
			lev.getDuration(), ceilingClearance, landing, false, fallEpf);
	}

	private static final int KNOCKBACK_DROP_SCAN = 24;

	/**
	 * 從 {@code fromPos} 擊退 {@code distance} 格時，路徑或落點會不會撞進岩漿/火、仙人掌或傷人方塊、會扣血的深坑、或虛空。
	 */
	public static boolean knockbackEndangers(Level level, LocalPlayer p, Vec3 at, Vec3 fromPos, double distance) {
		return knockbackEndangers(level, p, at, p.getY(), fromPos, distance);
	}

	/** 同上，腳在 feetY 高度(還沒走過去的位置)。 */
	public static boolean knockbackEndangers(Level level, LocalPlayer p, Vec3 at, double feetY, Vec3 fromPos, double distance) {
		int fallEpf = Inv.wornProtection(p).epf(Survival.DamageKind.FALL);
		return Hazards.knockbackEndangers(at.x, feetY, at.z, at.x - fromPos.x, at.z - fromPos.z, distance, (bx, by, bz) -> {
			BlockPos b = new BlockPos(bx, by, bz);
			if (!level.isLoaded(b)) return false;
			if (burns(level.getBlockState(b)) || burns(level.getBlockState(b.below()))) return true;
			if (contactTouches(level, b)) return true;
			if (voidDistance(p, bx + 0.5, bz + 0.5) <= 0.5) return true;
			BlockState s = level.getBlockState(b);
			BlockState head = level.getBlockState(b.above());
			boolean openHere = s.getCollisionShape(level, b).isEmpty() && s.getFluidState().isEmpty();
			boolean openHead = head.getCollisionShape(level, b.above()).isEmpty() && head.getFluidState().isEmpty();
			if (!openHere || !openHead) return false;
			BlockPos land = b;
			while (land.getY() > level.getMinY() && b.getY() - land.getY() < KNOCKBACK_DROP_SCAN) {
				BlockPos below = land.below();
				BlockState bs = level.getBlockState(below);
				if (!bs.getCollisionShape(level, below).isEmpty() || !bs.getFluidState().isEmpty() || burns(bs)) break;
				land = below;
			}
			if (burns(level.getBlockState(land)) || burns(level.getBlockState(land.below()))) return true;
			return fallDamage(level, b, KNOCKBACK_DROP_SCAN, fallEpf) > 0;
		});
	}

	/** 26.3 ServerExplosion.getSeenPercent 對應的爆炸露出比例(0–1)。 */
	public static double explosionExposure(Level level, Vec3 explosionPos, Entity entity) {
		return explosionExposureAt(level, explosionPos, entity.getBoundingBox(), entity);
	}

	/** 指定碰撞箱對爆炸中心的露出比例(0–1)。 */
	public static double explosionExposureAt(Level level, Vec3 explosionPos, AABB box, Entity context) {
		return explosionExposureAt(level, explosionPos, box, context, null);
	}

	/** 同上；cover 不是 null 時當那格多了一格完整方塊(還沒放、先算放了之後會怎樣)。 */
	public static double explosionExposureAt(Level level, Vec3 explosionPos, AABB box, Entity context, BlockPos cover) {
		DragonPolicy.Box b = new DragonPolicy.Box(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
		return Hazards.seenPercent(explosionPos.x, explosionPos.y, explosionPos.z, b, (ax, ay, az, bx, by, bz) -> {
			Vec3 from = new Vec3(ax, ay, az), to = new Vec3(bx, by, bz);
			return level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, context)).getType() == HitResult.Type.MISS
				&& (cover == null || !lineHitsCell(from, to, cover));
		});
	}

	/**
	 * from 到 to 的線段碰不碰得到 cell 這一整格方塊。照 level.clip 的判定(26.3 javap BlockGetter.clip)：
	 * {@code BlockGetter.traverseBlocks} 逐格走訪線段經過的格子，走到這格時用整格的碰撞形狀 {@code VoxelShape.clip}。
	 */
	public static boolean lineHitsCell(Vec3 from, Vec3 to, BlockPos cell) {
		return BlockGetter.traverseBlocks(from, to, cell, (c, pos) -> pos.equals(c) ? Shapes.block().clip(from, to, pos) : null, c -> null) != null;
	}

	/** 預估站在指定碰撞箱處承受爆炸的傷害(套用 getSeenPercent 與防爆保護 EPF，尚未套用護甲與難度)。 */
	public static double explosionDamageAt(Level level, Vec3 explosionPos, double power, AABB box, Entity context, int blastEpf) {
		double dist = feet(box).distanceTo(explosionPos);
		if (!Hazards.explosionTouches(power, dist)) return 0;
		double exposure = explosionExposureAt(level, explosionPos, box, context);
		return Survival.damageAfterProtection(Hazards.explosionDamage(power, dist, exposure), blastEpf);
	}

	/**
	 * 玩家站在指定碰撞箱處挨這次爆炸(cover 見 {@link #explosionExposureAt(Level, Vec3, AABB, Entity, BlockPos)})：
	 * <ul>
	 *   <li>實際會掉的血：爆炸傷害類型的 scaling 是 always(26.3 data/minecraft/damage_type/explosion.json、player_explosion.json)，
	 *   先照難度調整、扣護甲，再扣保護附魔(LivingEntity.actuallyHurt 的順序，{@link Survival#taken})。不會受傷(創造模式)是 0。</li>
	 *   <li>會不會被推進危險：推開的距離照 {@link Hazards#explosionKnockbackDistance}，沿路或落點照 {@link #knockbackEndangers}
	 *   (柱頂被推下去就是會扣血的深坑)。</li>
	 * </ul>
	 */
	public static Hazards.Blast explosionBlastAt(Level level, Vec3 explosionPos, double power, AABB box, LocalPlayer p, BlockPos cover) {
		Vec3 feet = feet(box);
		double dist = feet.distanceTo(explosionPos);
		if (!Hazards.explosionTouches(power, dist)) return Hazards.Blast.NONE;
		double exposure = explosionExposureAt(level, explosionPos, box, p, cover);
		double taken = p.getAbilities().invulnerable ? 0 : Survival.taken(SurvivalScan.difficulty(p),
			new Survival.Hit(Hazards.explosionDamage(power, dist, exposure), 0), Inv.wornArmor(p), Inv.armorToughness(p),
			Inv.wornProtection(p), Survival.DamageKind.EXPLOSION);
		double push = Hazards.explosionKnockbackDistance(power, dist, exposure,
			p.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.EXPLOSION_KNOCKBACK_RESISTANCE));
		boolean pushed = push > 0 && knockbackEndangers(level, p, feet, box.minY, explosionPos, push);
		return new Hazards.Blast(taken, pushed);
	}

	/** 原版量爆炸距離用的腳底中心(ServerExplosion.hurtEntities：Entity.distanceToSqr(爆炸中心))。 */
	private static Vec3 feet(AABB box) {
		return new Vec3((box.minX + box.maxX) / 2.0, box.minY, (box.minZ + box.maxZ) / 2.0);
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
