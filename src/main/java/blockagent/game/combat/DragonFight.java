package blockagent.game.combat;

import baritone.api.pathing.goals.GoalBlock;
import blockagent.core.Ballistics;
import blockagent.core.DragonPolicy;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.Projectiles;
import blockagent.game.RuleGuard;
import blockagent.game.UseKey;
import blockagent.game.tasks.GotoTask;
import blockagent.game.tasks.Moves;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.entity.projectile.hurtingprojectile.DragonFireball;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 終界龍戰(docs/SPEC.md S4.2o)：每 tick 看龍的階段決定做什麼。飛行時射龍(瞄頭)、衝過來時側跑閃開、
 * 停在噴泉上時走到打得到頭或脖子、又碰不到的格子近戰；全程避開龍息、翅膀與虛空邊緣，血少時退開吃東西。
 * 幾何判斷在 {@link DragonPolicy}；這裡讀客戶端的狀態、按鍵、轉頭。
 */
public final class DragonFight {
	public enum Outcome {CONTINUE, NO_FOOD, BLOCKED}

	/** 一次看多遠內的龍息雲。 */
	private static final double CLOUD_RANGE = 40;
	/** 近戰站位往頭的周圍找幾格。 */
	private static final int SPOT_RANGE = 6;
	/** 離目的地超過這麼遠交給 Baritone 走，近了才自己按方向鍵。 */
	private static final double PATH_FAR = 4;
	/** 龍在這麼遠內才射(S4.2n 射擊目標也是 64 格內)。 */
	private static final double SHOOT_RANGE = 64;
	/** 還沒看過龍停下來時，離 0,0 這麼近才算在主島上、用 0,0 當噴泉中心。 */
	private static final double MAIN_ISLAND = 64;
	/** 離開等待區超過這麼多格才走回去；不遠就原地射。 */
	private static final double RING_SLACK = 6;
	/** 直走會穿過龍息、目的地又在這麼近時，自己按鍵繞過去，不交給 Baritone。 */
	private static final double LOCAL_DETOUR = 24;
	/** 等待區的半徑(噴泉中心水平 8–20 格的中間)。 */
	private static final double WAIT_RADIUS = 14;
	private static final double W_HAZARD = 100, W_VOID = 60, W_GOAL = 3, W_LINE = 12;
	/** 虛空距離場的範圍(玩家周圍)。 */
	private static final int VOID_GRID = 40;
	private static final Set<Item> BAD_FOOD = Set.of(Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO, Items.PUFFERFISH,
		Items.CHORUS_FRUIT, Items.SUSPICIOUS_STEW);

	private final Agent agent;
	private EnderDragon dragon;
	private final Combat.Mover mover;
	private final Set<String> used = new LinkedHashSet<>();
	private String tactic;
	private int hits, arrows;
	private float perchDamage;
	private float perchStartHp = -1;
	private boolean resting;
	private int drawSlot = -1;
	private Item eatingFood;
	private int eatStartCount;
	private boolean stepKeys;
	/** 這一 tick 有沒有在走(尋路或按方向鍵)；沒在走就是刻意站著等、拉弓或砍。 */
	private boolean moving;
	/** 走位時離雲邊留多少：龍停著時跟近戰站位一樣 0.5，其他時候 {@link DragonPolicy#KEEP_OFF}。 */
	private double keepOff = DragonPolicy.KEEP_OFF;
	/** 正在離開雲邊：走到多出 0.5 格才停，免得在邊界上每 tick 換來換去。 */
	private boolean keepingOff;
	private BlockPos pathKey;
	private long lastPathTick;
	private RuleGuard.Verdict blocked;
	/** 噴泉中心(龍上次停下來的地方；還沒看過龍停就用 0,0，centerKnown 是 false)。 */
	private double centerX, centerZ;
	private boolean centerKnown;
	private double[] voidField;
	private int voidX0, voidZ0;
	private long voidAt = Long.MIN_VALUE;

	public DragonFight(Agent agent, EnderDragon dragon, Combat.Mover mover) {
		this.agent = agent;
		this.dragon = dragon;
		this.mover = mover;
	}

	// ---- 給工具、觀察用的查詢 ----

	public record Crystal(EndCrystal entity, boolean caged) {
	}

	/** 載入中的終界水晶，近的在前；caged 是被鐵柵欄籠子圍住({@link DragonPolicy#caged})。 */
	public static List<Crystal> crystals(Minecraft mc) {
		List<Crystal> out = new ArrayList<>();
		for (Entity e : mc.level.entitiesForRendering()) {
			if (!(e instanceof EndCrystal c) || !c.isAlive()) continue;
			BlockPos b = c.blockPosition();
			BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
			boolean caged = DragonPolicy.caged(b.getX(), b.getY(), b.getZ(), (x, y, z) -> mc.level.getBlockState(m.set(x, y, z)).is(Blocks.IRON_BARS));
			out.add(new Crystal(c, caged));
		}
		out.sort(Comparator.comparingDouble(c -> c.entity().distanceToSqr(mc.player)));
		return out;
	}

	/** 載入中、還活著的終界龍(一個維度通常只有一隻)。 */
	public static EnderDragon findDragon(ClientLevel level) {
		for (Entity e : level.entitiesForRendering()) {
			if (e instanceof EnderDragon d && d.isAlive()) return d;
		}
		return null;
	}

	public static int phase(EnderDragon d) {
		return d.getPhaseManager().getCurrentPhase().getPhase().getId();
	}

	/** 龍息雲(粒子是 DRAGON_BREATH、已經生效的)。 */
	public static List<DragonPolicy.Cloud> breathClouds(Level level, AABB area) {
		List<DragonPolicy.Cloud> out = new ArrayList<>();
		for (AreaEffectCloud c : level.getEntitiesOfClass(AreaEffectCloud.class, area,
			c -> c.isAlive() && !c.isWaiting() && c.getParticle().getType() == ParticleTypes.DRAGON_BREATH)) {
			out.add(new DragonPolicy.Cloud(c.getX(), c.getY(), c.getZ(), c.getRadius()));
		}
		return out;
	}

	static DragonPolicy.Box box(AABB b) {
		return new DragonPolicy.Box(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ);
	}

	private static EnderDragonPart part(EnderDragon d, String name, int nth) {
		int seen = 0;
		for (EnderDragonPart p : d.getSubEntities()) {
			if (p.name.equals(name) && seen++ == nth) return p;
		}
		return d.head;
	}

	static DragonPolicy.Parts parts(EnderDragon d) {
		return new DragonPolicy.Parts(box(d.head.getBoundingBox()), box(part(d, "neck", 0).getBoundingBox()),
			box(part(d, "wing", 0).getBoundingBox()), box(part(d, "wing", 1).getBoundingBox()));
	}

	// ---- 狀態 ----

	/** 客戶端把龍重新送了一次(同一隻、新的物件)：換成新的繼續打。 */
	public void retarget(EnderDragon d) {
		dragon = d;
	}

	/** 龍暫時不在視野裡：放開按鍵、收弓，站著等牠飛回來。 */
	public void waitOutOfView(Minecraft mc) {
		releaseStepKeys(mc);
		cancelDraw(mc);
		stopEating(mc);
		halt();
		tactic("dragon_out_of_view");
	}

	/** 這一 tick 沒在走：刻意站著等龍、拉弓、砍或吃東西，不算卡住。 */
	public boolean holding() {
		return !moving;
	}

	public RuleGuard.Verdict blocked() {
		return blocked;
	}

	public String summary() {
		return "hits=" + hits + " arrows=" + arrows + " perch_damage=" + Math.round(perchDamage + currentPerchDamage())
			+ (used.isEmpty() ? "" : " tactics=" + String.join(",", used));
	}

	private float currentPerchDamage() {
		return perchStartHp < 0 ? 0 : Math.max(0, perchStartHp - dragon.getHealth());
	}

	public BlockPos center(Minecraft mc) {
		int x = (int) Math.floor(centerX), z = (int) Math.floor(centerZ);
		return new BlockPos(x, mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z), z);
	}

	// ---- 每 tick ----

	public Outcome tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		releaseStepKeys(mc);
		blocked = null;
		moving = false;
		int phase = phase(dragon);
		DragonPolicy.Stance stance = DragonPolicy.stance(phase);
		keepOff = stance == DragonPolicy.Stance.PERCHED ? DragonPolicy.BREATH_MARGIN : DragonPolicy.KEEP_OFF;
		if (stance == DragonPolicy.Stance.PERCHED) {
			centerX = dragon.getX();
			centerZ = dragon.getZ();
			centerKnown = true;
			if (perchStartHp < 0) perchStartHp = dragon.getHealth();
		} else if (perchStartHp >= 0) {
			perchDamage += currentPerchDamage();
			perchStartHp = -1;
		}
		refreshVoid(mc);
		DragonPolicy.Parts parts = parts(dragon);
		List<DragonPolicy.Cloud> zones = breathClouds(mc.level, p.getBoundingBox().inflate(CLOUD_RANGE));
		if (stance == DragonPolicy.Stance.PERCHED && DragonPolicy.flameSoon(phase)) {
			double[] c = DragonPolicy.flameCenter(dragon.head.getX(), dragon.head.getZ(), dragon.getX(), dragon.getZ());
			zones.add(new DragonPolicy.Cloud(c[0], Double.NaN, c[1], DragonPolicy.FLAME_RADIUS));
		}

		// 站的地方會被龍息、翅膀或龍頭碰到：先走開，別的都等一下
		if (hazard(p.getX(), p.getY(), p.getZ(), zones, parts)) {
			cancelDraw(mc);
			stopEating(mc);
			halt();
			step(mc, null, hazardSource(p, zones), zones, parts, true);
			tactic("step_off_dragon_hazard");
			return Outcome.CONTINUE;
		}
		resting = DragonPolicy.resting(resting, p.getHealth());
		if (resting) {
			cancelDraw(mc);
			return rest(mc, zones, parts);
		}
		stopEating(mc);
		if (stance != DragonPolicy.Stance.PERCHED) {
			Vec3 head = dragon.head.position();
			Vec3 moved = dragon.position().subtract(dragon.xo, dragon.yo, dragon.zo);
			boolean approaching = moved.dot(p.position().subtract(head)) > 0;
			if (DragonPolicy.charging(phase, head.distanceTo(p.position()), approaching)) {
				cancelDraw(mc);
				dodgeLine(mc, head, moved, zones, parts, 6);
				tactic("dodge_dragon");
				return Outcome.CONTINUE;
			}
			DragonFireball ball = incomingFireball(mc);
			if (ball != null) {
				cancelDraw(mc);
				dodgeLine(mc, ball.position(), ball.getDeltaMovement(), zones, parts, 4);
				tactic("dodge_dragon_fireball");
				return Outcome.CONTINUE;
			}
			flying(mc, zones, parts);
			return Outcome.CONTINUE;
		}
		cancelDraw(mc);
		perched(mc, zones, parts);
		return blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
	}

	/** 飛行時：有弓和箭就射(看得到頭就瞄頭，不然瞄最近看得到的部位)，沒有就待在等待區。 */
	private void flying(Minecraft mc, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		// 還不知道噴泉在哪(沒看過龍停下來，也不在主島上)：不走去等待區，原地射
		double ring = centerKnown(p) ? DragonPolicy.outsideWaitRing(Math.hypot(p.getX() - centerX, p.getZ() - centerZ)) : 0;
		boolean bow = Bow.bowAndAmmo(p);
		// 離雲邊不到 1 格就先走開(雲會落在附近、龍火球的雲還會慢慢變大)，免得站著拉弓時被雲蓋到
		keepingOff = nearCloud(p, zones, keepingOff ? 0.5 : 0);
		if (keepingOff) {
			cancelDraw(mc);
			halt();
			step(mc, null, hazardSource(p, zones), zones, parts, false);
			tactic("keep_off_breath");
			return;
		}
		// 閃完火球、衝撞會離開等待區幾格：不遠就原地射，不急著走回去(走回去常常穿過剛落下的龍息)
		if (ring > RING_SLACK && drawSlot < 0) {
			moveTo(mc, ringPoint(mc, p.position(), null, zones), zones, parts);
			tactic("wait_ring");
			return;
		}
		halt();
		if (!bow) {
			tactic("wait_for_perch");
			return;
		}
		Entity aim = aimPart(p);
		if (aim == null) {
			tactic("wait_for_shot");
			if (drawSlot >= 0 && p.isUsingItem()) Moves.lookAt(p, dragon.head.position());
			return;
		}
		if (drawSlot < 0 || !p.isUsingItem() || !Bow.isBow(p.getUseItem())) {
			if (!Inv.selectInHand(mc, Bow::isBow)) return;
			drawSlot = p.getInventory().getSelectedSlot();
			UseKey.startUsing(mc, InteractionHand.MAIN_HAND);
			tactic("dragon_flying");
			return;
		}
		Bow.aim(p, aim, Ballistics.ARROW);
		if (p.getTicksUsingItem() < Bow.FULL_DRAW) return;
		Ballistics.Model model = Projectiles.releaseModel(p);
		if (model == null || !Bow.hasClearShot(p, aim, model) || !Bow.aim(p, aim, model)) return;
		if (!agent.guard.canShoot(p, model, p.getUseItem()).allowed()) {
			tactic("hold_fire_protected_in_line");
			return;
		}
		p.connection.send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
		UseKey.release(mc);
		drawSlot = -1;
		arrows++;
		agent.log.log(ActionLog.Source.ai, "hunt_shoot", "ender_dragon " + ((EnderDragonPart) aim).name + " 距離 " + Combat.fmt(aim.distanceTo(p)));
	}

	/** 要瞄的部位：頭看得到、射得到就瞄頭；否則最近的、射得到的部位。太遠(箭也飛不到)就不瞄。 */
	private Entity aimPart(LocalPlayer p) {
		if (dragon.distanceTo(p) > SHOOT_RANGE) return null;
		if (Bow.hasClearShot(p, dragon.head, Ballistics.ARROW)) return dragon.head;
		EnderDragonPart best = null;
		double bestD = Double.MAX_VALUE;
		for (EnderDragonPart part : dragon.getSubEntities()) {
			double d = part.distanceToSqr(p);
			if (d < bestD && Bow.hasClearShot(p, part, Ballistics.ARROW)) {
				best = part;
				bestD = d;
			}
		}
		return best;
	}

	/** 停在噴泉上：走到打得到頭或脖子、又碰不到的格子，一刀一刀砍(不跳劈)。 */
	private void perched(Minecraft mc, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		if (DragonPolicy.meleeSpot(p.getX(), p.getY(), p.getZ(), parts, zones) && p.onGround()) {
			tactic("dragon_perched");
			halt();
			strike(mc, parts);
			return;
		}
		BlockPos spot = meleeSpot(mc, zones, parts);
		if (spot == null) {
			// 找不到打得到又安全的格子(例如正在噴火)：待在附近安全的地方等
			tactic("wait_perched");
			halt();
			return;
		}
		tactic("dragon_perched");
		moveTo(mc, Vec3.atBottomCenterOf(spot), zones, parts);
	}

	private void strike(Minecraft mc, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		double ey = p.getEyeY();
		EnderDragonPart neck = part(dragon, "neck", 0);
		Entity target = parts.head().distanceTo(p.getX(), ey, p.getZ()) <= parts.neck().distanceTo(p.getX(), ey, p.getZ()) ? dragon.head : neck;
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		Inv.selectBestWeapon(mc, s -> s.is(ItemTags.SWORDS) || s.is(ItemTags.AXES));
		if (p.getAttackStrengthScale(0) < 0.9f || !p.hasLineOfSight(target)) return;
		RuleGuard.Verdict v = agent.guard.canAttack(target);
		if (!v.allowed()) {
			blocked = v;
			return;
		}
		agent.log.log(ActionLog.Source.ai, "hunt_attack", "ender_dragon " + ((EnderDragonPart) target).name + " 距離 "
			+ Combat.fmt(target.distanceTo(p)));
		mc.gameMode.attack(p, target);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		hits++;
	}

	/** 頭的周圍找近戰站的格子：站得住、符合 {@link DragonPolicy#meleeSpot}，離自己近、離虛空遠的優先。 */
	private BlockPos meleeSpot(Minecraft mc, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		BlockPos head = dragon.head.blockPosition();
		int y0 = (int) Math.floor(dragon.getY()) - 3, y1 = (int) Math.floor(dragon.getY()) + 1;
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dx = -SPOT_RANGE; dx <= SPOT_RANGE; dx++) {
			for (int dz = -SPOT_RANGE; dz <= SPOT_RANGE; dz++) {
				for (int y = y0; y <= y1; y++) {
					m.set(head.getX() + dx, y, head.getZ() + dz);
					if (!standable(mc.level, m)) continue;
					double x = m.getX() + 0.5, z = m.getZ() + 0.5;
					if (!DragonPolicy.meleeSpot(x, y, z, parts, zones)) continue;
					double cost = Math.hypot(x - p.getX(), z - p.getZ()) + Math.abs(y - p.getY()) * 2
						+ W_VOID / 2 * DragonPolicy.voidPenalty(voidDistance(x, z));
					if (cost < bestCost) {
						bestCost = cost;
						best = m.immutable();
					}
				}
			}
		}
		return best;
	}

	/** 血少：退到等待區遠離龍的那一邊吃東西；沒得吃又不會自然回血時回 NO_FOOD。 */
	private Outcome rest(Minecraft mc, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		tactic("rest_and_eat");
		if (nearCloud(p, zones, 0) && !p.isUsingItem()) {
			halt();
			step(mc, null, hazardSource(p, zones), zones, parts, false);
			return Outcome.CONTINUE;
		}
		Vec3 away;
		if (centerKnown(p)) {
			away = ringPoint(mc, p.position(), dragon.position(), zones);
		} else {
			Vec3 off = new Vec3(p.getX() - dragon.getX(), 0, p.getZ() - dragon.getZ());
			away = p.position().add(off.lengthSqr() < 1e-6 ? Vec3.ZERO : off.normalize().scale(8));
		}
		if (Math.hypot(p.getX() - away.x, p.getZ() - away.z) > 3 && !p.isUsingItem()) moveTo(mc, away, zones, parts);
		else halt();
		if (eatingFood != null) {
			if (Inv.count(p, eatingFood) < eatStartCount || !p.isUsingItem()) eatingFood = null;
			else {
				UseKey.holdOff(mc);
				return Outcome.CONTINUE;
			}
		}
		ItemStack food = pickFood(p);
		if (food == null) {
			// 飽食度高的話會自己回血；不然就打不下去了
			return p.getFoodData().getFoodLevel() >= 18 ? Outcome.CONTINUE : Outcome.NO_FOOD;
		}
		Item item = food.getItem();
		if (Inv.selectInHand(mc, s -> s.getItem() == item)) {
			eatingFood = item;
			eatStartCount = Inv.count(p, item);
			UseKey.startEating(mc);
			agent.log.log(ActionLog.Source.ai, "hunt_eat", Inv.id(item) + " hp=" + Math.round(p.getHealth()) + " food=" + p.getFoodData().getFoodLevel());
		}
		return Outcome.CONTINUE;
	}

	/** 金蘋果優先(還沒在回血時；飽了也能吃)，其次一般食物(飢餓度 < 20 才吃得下)；歌萊果會亂傳送，不吃。 */
	private static ItemStack pickFood(LocalPlayer p) {
		if (!p.hasEffect(MobEffects.REGENERATION)) {
			for (Item apple : List.of(Items.ENCHANTED_GOLDEN_APPLE, Items.GOLDEN_APPLE)) {
				int idx = Inv.find(p, s -> s.is(apple));
				if (idx >= 0) return p.getInventory().getItem(idx);
			}
		}
		if (p.getFoodData().getFoodLevel() >= 20) return null;
		ItemStack best = null;
		int bestN = -1;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = p.getInventory().getItem(i);
			FoodProperties fp = s.get(DataComponents.FOOD);
			if (fp == null || BAD_FOOD.contains(s.getItem())) continue;
			if (fp.nutrition() > bestN) {
				bestN = fp.nutrition();
				best = s;
			}
		}
		return best;
	}

	/** 30 tick 內會從身邊 4.5 格內飛過的龍火球。 */
	private DragonFireball incomingFireball(Minecraft mc) {
		LocalPlayer p = mc.player;
		for (DragonFireball f : mc.level.getEntitiesOfClass(DragonFireball.class, p.getBoundingBox().inflate(32), Entity::isAlive)) {
			Vec3 v = f.getDeltaMovement();
			double speed = v.length();
			if (speed < 0.05) continue;
			Vec3 to = p.position().add(0, 0.9, 0).subtract(f.position());
			double along = to.dot(v) / speed;
			if (along <= 0 || along / Math.max(speed, 1) > 30) continue;
			double miss = to.subtract(v.scale(along / speed)).length();
			if (miss < 4.5) return f;
		}
		return null;
	}

	// ---- 移動 ----

	/** 往 goal 走：遠的交給 Baritone，近的自己挑方向按鍵(避開龍息、翅膀、虛空邊緣)。 */
	private void moveTo(Minecraft mc, Vec3 goal, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		moving = true;
		double far = Math.hypot(goal.x - p.getX(), goal.z - p.getZ());
		// 直走會穿過龍息時自己一步一步繞(按鍵走位會避開雲)，不交給 Baritone 直直穿過去
		boolean throughCloud = far <= LOCAL_DETOUR && zones.stream()
			.anyMatch(c -> DragonPolicy.crossesCloud(p.getX(), p.getZ(), goal.x, goal.z, c, keepOff));
		if (far > PATH_FAR && !throughCloud) {
			BlockPos key = BlockPos.containing(goal);
			long now = agent.tick();
			if (now - lastPathTick < 5 || key.equals(pathKey) && now - lastPathTick < 20) return;
			pathKey = key;
			lastPathTick = now;
			mover.path(key.getY() > mc.level.getMinY() && standable(mc.level, key) ? new GoalBlock(key)
				: new GotoTask.GoalNearXZ(key.getX(), key.getZ(), 2));
			return;
		}
		halt();
		step(mc, goal, null, zones, parts, false);
	}

	/**
	 * 在原地和 8 個方向中挑一步：危險的格子扣大分，離虛空越近扣越多，再看離 goal 多遠。
	 * away 不是 null 時(站在危險範圍裡)，離它越遠越好：翅膀、龍息的範圍比一步大，周圍的格子常常一樣危險。
	 */
	private void step(Minecraft mc, Vec3 goal, Vec3 away, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts, boolean sprint) {
		LocalPlayer p = mc.player;
		moving = true;
		Vec3 here = p.position();
		Vec3 best = null;
		double bestScore = score(here, goal, zones, parts) - awayBonus(here, away);
		for (int i = 0; i < 8; i++) {
			Vec3 dir = new Vec3(Math.cos(Math.PI / 4 * i), 0, Math.sin(Math.PI / 4 * i));
			Vec3 near = here.add(dir.scale(0.6)), q = here.add(dir.scale(Footwork.STEP));
			if (!Footwork.walkable(mc.level, p, near) || !Footwork.walkable(mc.level, p, q)) continue;
			double s = score(q, goal, zones, parts) - awayBonus(q, away) + 0.5;
			if (s < bestScore) {
				bestScore = s;
				best = dir;
			}
		}
		if (best != null) press(mc, best, sprint);
	}

	private static double awayBonus(Vec3 q, Vec3 away) {
		return away == null ? 0 : W_GOAL * Math.hypot(q.x - away.x, q.z - away.z);
	}

	/** 自己站在哪個危險範圍裡：龍息雲就離雲的中心遠一點，不然(翅膀、龍頭)離龍的身體遠一點。 */
	private Vec3 hazardSource(LocalPlayer p, List<DragonPolicy.Cloud> zones) {
		for (DragonPolicy.Cloud c : zones) {
			if (DragonPolicy.inCloud(p.getX(), p.getY(), p.getZ(), c, keepOff + 0.5)) return new Vec3(c.x(), p.getY(), c.z());
		}
		return dragon.position();
	}

	private double score(Vec3 q, Vec3 goal, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		double s = hazard(q.x, q.y, q.z, zones, parts) || DragonPolicy.inAnyCloud(q.x, q.y, q.z, zones, keepOff) ? W_HAZARD : 0;
		s += W_VOID * DragonPolicy.voidPenalty(voidDistance(q.x, q.z));
		if (goal != null) s += W_GOAL * Math.hypot(goal.x - q.x, goal.z - q.z);
		return s;
	}

	/** 側跑閃開一條直線(衝過來的龍頭、龍火球)：挑跑 10 tick 後離線最遠、又不靠近虛空的方向。 */
	private void dodgeLine(Minecraft mc, Vec3 from, Vec3 velocity, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts, double need) {
		LocalPlayer p = mc.player;
		halt();
		moving = true;
		Vec3 line = new Vec3(velocity.x, 0, velocity.z);
		if (line.lengthSqr() < 1e-6) line = new Vec3(p.getX() - from.x, 0, p.getZ() - from.z);
		if (line.lengthSqr() < 1e-6) return;
		line = line.normalize();
		Vec3 here = p.position();
		Vec3 best = null;
		double bestScore = Double.MAX_VALUE;
		for (int i = 0; i < 8; i++) {
			Vec3 dir = new Vec3(Math.cos(Math.PI / 4 * i), 0, Math.sin(Math.PI / 4 * i));
			Vec3 q = here.add(dir.scale(Footwork.SPRINT * 10));
			if (!Footwork.walkable(mc.level, p, here.add(dir.scale(0.6))) || !Footwork.walkable(mc.level, p, here.add(dir.scale(Footwork.STEP)))) continue;
			double off = DragonPolicy.offLine(q.x, q.z, from.x, from.z, line.x, line.z);
			double s = W_LINE * Math.max(0, need - off) + score(q, null, zones, parts);
			if (s < bestScore) {
				bestScore = s;
				best = dir;
			}
		}
		if (best != null) {
			p.setYRot(Footwork.faceToward(here, here.add(best)));
			press(mc, best, true);
		}
	}

	private boolean hazard(double x, double y, double z, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		return DragonPolicy.inAnyCloud(x, y, z, zones, 0)
			|| DragonPolicy.touches(x, y, z, parts, !dragon.getPhaseManager().getCurrentPhase().isSitting());
	}

	private boolean nearCloud(LocalPlayer p, List<DragonPolicy.Cloud> zones, double extra) {
		return DragonPolicy.inAnyCloud(p.getX(), p.getY(), p.getZ(), zones, keepOff + extra);
	}

	/** 知道噴泉在哪：看過龍停下來，或自己就在主島上(用 0,0)。 */
	private boolean centerKnown(LocalPlayer p) {
		return centerKnown || Math.hypot(p.getX(), p.getZ()) < MAIN_ISLAND;
	}

	/**
	 * 等待區上的一點：從噴泉中心往 from 的方向(away 不是 null 時改成背對 away)走 14 格。那裡有龍息或下面是虛空時，
	 * 沿著圈往兩邊找(每次轉 20 度，也試半徑 11、17)，挑第一個離雲邊 2 格以上、有地面的點。
	 */
	private Vec3 ringPoint(Minecraft mc, Vec3 from, Vec3 away, List<DragonPolicy.Cloud> zones) {
		double dx = (away == null ? from.x : 2 * centerX - away.x) - centerX, dz = (away == null ? from.z : 2 * centerZ - away.z) - centerZ;
		double base = Math.hypot(dx, dz) < 1e-3 ? 0 : Math.atan2(dz, dx);
		for (int i = 0; i <= 18; i++) {
			double angle = base + Math.toRadians(20 * ((i + 1) / 2) * (i % 2 == 0 ? 1 : -1));
			for (double r : new double[]{WAIT_RADIUS, WAIT_RADIUS - 3, WAIT_RADIUS + 3}) {
				double x = centerX + Math.cos(angle) * r, z = centerZ + Math.sin(angle) * r;
				int top = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, (int) Math.floor(x), (int) Math.floor(z));
				if (top <= mc.level.getMinY()) continue;
				if (DragonPolicy.inAnyCloud(x, top, z, zones, 2)) continue;
				return new Vec3(x, top, z);
			}
		}
		return new Vec3(centerX + Math.cos(base) * WAIT_RADIUS, from.y, centerZ + Math.sin(base) * WAIT_RADIUS);
	}

	private static boolean standable(Level level, BlockPos feet) {
		if (!level.isLoaded(feet)) return false;
		var at = level.getBlockState(feet);
		var above = level.getBlockState(feet.above());
		var below = level.getBlockState(feet.below());
		return at.getCollisionShape(level, feet).isEmpty() && at.getFluidState().isEmpty()
			&& above.getCollisionShape(level, feet.above()).isEmpty() && above.getFluidState().isEmpty()
			&& !below.getCollisionShape(level, feet.below()).isEmpty();
	}

	/** 每 20 tick 用高度圖找出玩家周圍往下沒有方塊的欄(虛空)，算出每一欄離虛空多遠。 */
	private void refreshVoid(Minecraft mc) {
		if (agent.tick() - voidAt < 20) return;
		voidAt = agent.tick();
		LocalPlayer p = mc.player;
		int w = 2 * VOID_GRID + 1;
		voidX0 = p.getBlockX() - VOID_GRID;
		voidZ0 = p.getBlockZ() - VOID_GRID;
		boolean[] voids = new boolean[w * w];
		int floor = mc.level.getMinY();
		for (int x = 0; x < w; x++) {
			for (int z = 0; z < w; z++) {
				voids[x * w + z] = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, voidX0 + x, voidZ0 + z) <= floor;
			}
		}
		voidField = DragonPolicy.voidDistances(voids, w, w);
	}

	private double voidDistance(double x, double z) {
		if (voidField == null) return DragonPolicy.VOID_MARGIN;
		int w = 2 * VOID_GRID + 1;
		int ix = (int) Math.floor(x) - voidX0, iz = (int) Math.floor(z) - voidZ0;
		if (ix < 0 || iz < 0 || ix >= w || iz >= w) return DragonPolicy.VOID_MARGIN;
		return voidField[ix * w + iz];
	}

	/** 按方向鍵往 dir(水平)走：依目前的視角拆成前後、左右。下一 tick 開頭放開。 */
	private void press(Minecraft mc, Vec3 dir, boolean sprint) {
		LocalPlayer p = mc.player;
		double yaw = Math.toRadians(p.getYRot());
		double forward = dir.x * -Math.sin(yaw) + dir.z * Math.cos(yaw);
		double left = dir.x * Math.cos(yaw) + dir.z * Math.sin(yaw);
		mc.options.keyUp.setDown(forward > 0.38);
		mc.options.keyDown.setDown(forward < -0.38);
		mc.options.keyLeft.setDown(left > 0.38);
		mc.options.keyRight.setDown(left < -0.38);
		p.setSprinting(sprint && forward > 0.38 && p.getFoodData().getFoodLevel() > 6 && !p.isUsingItem());
		stepKeys = true;
	}

	private void releaseStepKeys(Minecraft mc) {
		if (!stepKeys || mc.options == null) return;
		mc.options.keyUp.setDown(false);
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
		stepKeys = false;
	}

	private void halt() {
		if (pathKey == null) return;
		pathKey = null;
		mover.stop();
	}

	private void cancelDraw(Minecraft mc) {
		if (drawSlot < 0) return;
		UseKey.cancelMainHandUse(mc, drawSlot);
		drawSlot = -1;
	}

	private void stopEating(Minecraft mc) {
		if (eatingFood == null) return;
		UseKey.release(mc);
		eatingFood = null;
	}

	private void tactic(String t) {
		if (t.equals(tactic)) return;
		tactic = t;
		used.add(t);
		agent.log.log(ActionLog.Source.ai, "hunt_tactic", "ender_dragon：" + t);
	}

	/** 暫停或結束：放開按鍵、收弓、停下 Baritone。 */
	public void release(Minecraft mc) {
		releaseStepKeys(mc);
		cancelDraw(mc);
		stopEating(mc);
		if (pathKey != null) {
			pathKey = null;
			mover.stop();
		}
		if (perchStartHp >= 0) {
			perchDamage += currentPerchDamage();
			perchStartHp = -1;
		}
		tactic = null;
	}
}
