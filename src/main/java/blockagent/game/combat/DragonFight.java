package blockagent.game.combat;

import blockagent.core.combat.Posture;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.Incoming;
import blockagent.game.scan.RangedItems;
import blockagent.core.combat.Ballistics;
import blockagent.game.world.Projectiles;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.item.component.SwingAnimation;
import blockagent.core.combat.Tactics;
import blockagent.game.act.Bite;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.world.Hazards;
import blockagent.core.Survival;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.act.Moves;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.projectile.hurtingprojectile.DragonFireball;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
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
	/** 側跑閃開時要離那條線多遠：衝過來的龍頭連翅膀掃過的寬度約 6 格；龍火球落地的龍息雲初始半徑 3 格(javap 26.3 {@code DragonFireball.onHit})再留 1 格。 */
	private static final double DIVE_LANE = 6, FIREBALL_LANE = 4;
	/** 近戰站位從龍身下方幾格找到上方幾格：伸手碰得到龍頭的高度。 */
	private static final int SPOT_BELOW = 3, SPOT_ABOVE = 1;
	/** 挑近戰站位時，爬一格算兩格路(要跳或墊)；離虛空近的代價只算一半(打一下就走)。 */
	private static final double SPOT_CLIMB_COST = 2, SPOT_VOID_WEIGHT = 0.5;
	/** 回血時不知道島中心就先背對龍退這麼遠；離要去的地方這麼近就停下來吃。 */
	private static final double REST_BACK_OFF = 8, REST_ARRIVED = 3;
	/** 找龍火球的範圍、飛過身邊多近算會中：龍息雲初始半徑 3 格、之後慢慢變大(javap 26.3 {@code DragonFireball.onHit})，多留 1.5 格。 */
	private static final double FIREBALL_SCAN = 32, FIREBALL_MISS = 4.5;
	/** 龍火球往前看這麼久：火球最快約 1 格/tick，剛好是找的範圍。 */
	private static final int FIREBALL_LOOKAHEAD = 30;
	/** 慢於這個速度(格/tick)的火球當成還沒飛起來(剛生成、速度還沒同步)。 */
	private static final double FIREBALL_MIN_SPEED = 0.05;
	/** 換目的地至少隔這麼久才重新規劃；同一個目的地隔一秒(尋路是非同步的，太密只會一直重算)。 */
	private static final int REPATH_TICKS = 5, SAME_GOAL_REPATH_TICKS = 20;
	/** 目的地站不住時，改成走到那一柱周圍這麼多格內。 */
	private static final int COLUMN_REACH = 2;
	/** 走一步的代價：周圍和原地差不多時留在原地，不來回晃。 */
	private static final double STEP_PENALTY = 0.5;
	/** 繞島等待點的找法：從正對面起左右輪流、每 20 度試一個(到 180 度)，半徑先試等待圈、再試內外各 3 格。 */
	private static final int RING_TRIES = 18, RING_STEP_DEG = 20;
	private static final double RING_BAND = 3;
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
	private final Bite bite;
	/** 這一 tick 有沒有在走(尋路或按方向鍵)；沒在走就是刻意站著等、拉弓或砍。 */
	private boolean moving;
	/**
	 * 正在離開雲邊(ARCHITECTURE §4.2)：離雲邊不到 1(算離開)就走開，走到 1.5(挑落腳點)以外才停，
	 * 中間的差是緩衝，免得在邊界上每 tick 換來換去；龍飛著、停著都一樣(R44)。
	 */
	private boolean keepingOff;
	private BlockPos pathKey;
	private long lastPathTick;
	private RuleGuard.Verdict blocked;
	/** 噴泉中心(龍上次停下來的地方；還沒看過龍停就用 0,0，centerKnown 是 false)。 */
	private double centerX, centerZ;
	private boolean centerKnown;

	public DragonFight(Agent agent, EnderDragon dragon, Combat.Mover mover) {
		this.agent = agent;
		this.dragon = dragon;
		this.mover = mover;
		this.bite = new Bite(agent.hands);
	}

	// ---- 給工具、觀察用的查詢 ----

	public record Crystal(EndCrystal entity, boolean caged) {
	}

	/** 載入中的終界水晶，近的在前；caged 是被鐵柵欄籠子圍住({@link DragonPolicy#caged})。 */
	public static List<Crystal> crystals(Minecraft mc) {
		List<Crystal> out = new ArrayList<>();
		for (Entity e : Sense.all(mc.level)) {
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
		for (Entity e : Sense.all(level)) {
			if (e instanceof EnderDragon d && d.isAlive()) return d;
		}
		return null;
	}

	public static int phase(EnderDragon d) {
		return d.getPhaseManager().getCurrentPhase().getPhase().getId();
	}

	// ---- 狀態 ----

	/** 客戶端把龍重新送了一次(同一隻、新的物件)：換成新的繼續打。 */
	public void retarget(EnderDragon d) {
		dragon = d;
	}

	/** 龍暫時不在視野裡：放開按鍵、收弓，站著等牠飛回來。 */
	public void waitOutOfView(Minecraft mc) {
		agent.body.standStill();
		cancelDraw(mc);
		bite.stop(mc);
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
		agent.hands.keepUsing(mc);
		blocked = null;
		moving = false;
		int phase = phase(dragon);
		DragonPolicy.Stance stance = DragonPolicy.stance(phase);
		if (stance == DragonPolicy.Stance.PERCHED) {
			centerX = dragon.getX();
			centerZ = dragon.getZ();
			centerKnown = true;
			if (perchStartHp < 0) perchStartHp = dragon.getHealth();
		} else if (perchStartHp >= 0) {
			perchDamage += currentPerchDamage();
			perchStartHp = -1;
		}
		DragonPolicy.Parts parts = HazardScan.dragonParts(dragon);
		// 龍息雲(半徑用當下的值)加上龍在吼叫或噴火時預測噴出的範圍
		List<DragonPolicy.Cloud> zones = HazardScan.clouds(mc, CLOUD_RANGE);

		// 保命與進攻的先後照戰鬥同一張優先序表(Tactics)：離開腳下的危險 → 休息進食 → 閃衝撞與火球 → 打
		Now now = new Now(mc, stance, phase, zones, parts);
		Tactics.Move move = null;
		while ((move = Tactics.next(now, move)) != null) {
			Outcome done = now.perform(move);
			if (done != null) return done;
		}
		return Outcome.CONTINUE;
	}

	/** 這個 tick 的局面：龍戰會的四種動作現在可不可以({@link #can})、怎麼做({@link #perform})。 */
	private final class Now implements Tactics.Facts {
		private final Minecraft mc;
		private final LocalPlayer p;
		private final DragonPolicy.Stance stance;
		private final int phase;
		private final List<DragonPolicy.Cloud> zones;
		private final DragonPolicy.Parts parts;
		private double stop;
		/** 最快到、盾擋不住的那一次攻擊(龍的衝撞或龍火球)。 */
		private Incoming.Hit coming;
		private DragonFireball ball;

		Now(Minecraft mc, DragonPolicy.Stance stance, int phase, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
			this.mc = mc;
			this.p = mc.player;
			this.stance = stance;
			this.phase = phase;
			this.zones = zones;
			this.parts = parts;
		}

		@Override
		public boolean can(Tactics.Move move) {
			return switch (move) {
				// 站的地方會被龍息、翅膀或龍頭碰到：先走開，別的都等一下(龍息用落地的高度看，跳起來不算離開)
				case HANDLE_HAZARD -> {
					Vec3 feet = HazardScan.standingPos(p);
					yield hazard(p.getX(), p.getY(), p.getZ(), zones, parts) || Hazards.breathTouches(feet.x, feet.y, feet.z, zones);
				}
				// 停手線(ARCHITECTURE §5.1)：龍算一隻，取龍咬和龍息較痛的；回到回來線(+6)再打
				case EAT -> {
					stop = SurvivalScan.stopHp(mc);
					resting = Survival.resting(resting, SurvivalScan.hp(p), stop);
					if (!resting) bite.stop(mc);
					yield resting;
				}
				// 龍衝過來、龍火球飛過來：盾擋不住，離開牠的路線(兩個都來就先躲快到的那一個)
				case DODGE_UNBLOCKABLE -> {
					if (stance == DragonPolicy.Stance.PERCHED) yield false;
					coming = watchIncoming().soonest(h -> !h.blockable() && h.dodgeable());
					yield coming != null;
				}
				case SHOOT -> stance != DragonPolicy.Stance.PERCHED;
				case STRIKE -> stance == DragonPolicy.Stance.PERCHED;
				default -> false;
			};
		}

		/**
		 * 這個 tick 龍打過來的東西，寫成來襲時間表({@link Incoming})：正衝過來的龍、會從身邊飛過的龍火球。
		 * 兩種盾都擋不住，離開牠的路線就閃得掉；多久到照牠現在的速度估。
		 */
		private Incoming watchIncoming() {
			List<Incoming.Hit> hits = new ArrayList<>();
			Vec3 moved = dragon.position().subtract(dragon.xo, dragon.yo, dragon.zo);
			Vec3 toMe = p.position().subtract(dragon.head.position());
			if (DragonPolicy.charging(phase, toMe.length(), moved.dot(toMe) > 0)) {
				double speed = moved.length();
				int eta = speed < 1e-3 ? 0 : (int) Math.ceil(toMe.length() / speed);
				hits.add(new Incoming.Hit(dragon.getId(), Incoming.Kind.DIVE, eta, false).from(-toMe.x, -toMe.z).blockable(false).dodgeable(true));
			}
			ball = incomingFireball(mc);
			if (ball != null) {
				Vec3 from = ball.position().subtract(p.position());
				hits.add(new Incoming.Hit(ball.getId(), Incoming.Kind.FIREBALL, fireballEta(ball, p), false).from(from.x, from.z)
					.blockable(false).dodgeable(true));
			}
			return Incoming.of(hits);
		}

		Outcome perform(Tactics.Move move) {
			switch (move) {
				case HANDLE_HAZARD -> {
					cancelDraw(mc);
					bite.stop(mc);
					halt();
					step(mc, null, hazardSource(p, zones), zones, parts, true);
					tactic("step_off_dragon_hazard");
				}
				case EAT -> {
					cancelDraw(mc);
					return rest(mc, zones, parts, stop);
				}
				case DODGE_UNBLOCKABLE -> {
					cancelDraw(mc);
					if (coming.source() == dragon.getId()) {
						dodgeLine(mc, dragon.head.position(), dragon.position().subtract(dragon.xo, dragon.yo, dragon.zo), zones, parts, DIVE_LANE);
						tactic("dodge_dragon");
					} else {
						dodgeLine(mc, ball.position(), ball.getDeltaMovement(), zones, parts, FIREBALL_LANE);
						tactic("dodge_dragon_fireball");
					}
				}
				case SHOOT -> flying(mc, zones, parts);
				case STRIKE -> {
					cancelDraw(mc);
					perched(mc, zones, parts);
					if (blocked != null) return Outcome.BLOCKED;
				}
				default -> throw new IllegalStateException("dragon fight cannot " + move);
			}
			return Outcome.CONTINUE;
		}
	}

	private void flying(Minecraft mc, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		// 還不知道噴泉在哪(沒看過龍停下來，也不在主島上)：不走去等待區，原地射
		double ring = centerKnown(p) ? DragonPolicy.outsideWaitRing(Math.hypot(p.getX() - centerX, p.getZ() - centerZ)) : 0;
		boolean bow = Bow.bowAndAmmo(p);
		// 離雲邊不到 1 格就先走開(雲會落在附近、龍火球的雲還會慢慢變大)，走到 1.5 格外才停，免得站著拉弓時被雲蓋到
		keepingOff = keepOffBreath(p, zones);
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
		if (drawSlot < 0 || !p.isUsingItem() || !RangedItems.isBow(p.getUseItem())) {
			if (!agent.hands.hold(mc, RangedItems::isBow)) return;
			drawSlot = p.getInventory().getSelectedSlot();
			agent.hands.startUsing(mc, InteractionHand.MAIN_HAND);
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
		int drawTicks = p.getTicksUsingItem();
		p.connection.send(new ServerboundMovePlayerPacket.Rot(p.getYRot(), p.getXRot(), p.onGround(), p.horizontalCollision));
		agent.hands.stopUsing(mc);
		drawSlot = -1;
		arrows++;
		agent.archery.fired(p, dragon, agent.tick(), 0, ActionLog.Source.ai, "hunt", "bow", drawTicks, _ -> {});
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
		EnderDragonPart neck = HazardScan.dragonPart(dragon, "neck", 0);
		Entity target = parts.head().distanceTo(p.getX(), ey, p.getZ()) <= parts.neck().distanceTo(p.getX(), ey, p.getZ()) ? dragon.head : neck;
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		agent.hands.holdWeapon(mc, s -> s.is(ItemTags.SWORDS) || s.is(ItemTags.AXES));
		if (p.getAttackStrengthScale(0) < CombatPolicy.READY_SWING || !p.hasLineOfSight(target)) return;
		RuleGuard.Verdict v = agent.guard.canAttack(target);
		if (!v.allowed()) {
			blocked = v;
			return;
		}
		agent.log.log(ActionLog.Source.ai, "hunt_attack", "ender_dragon " + ((EnderDragonPart) target).name + " 距離 "
			+ Combat.fmt(target.distanceTo(p)));
		agent.attackConfirm.recordAttack(dragon.getId(), agent.tick(), ActionLog.Source.ai, agent.log);
		mc.gameMode.attack(p, target);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		hits++;
	}

	/** 頭的周圍找近戰站的格子：站得住、符合 {@link DragonPolicy#meleeSpot}，離自己近、離虛空遠的優先。 */
	private BlockPos meleeSpot(Minecraft mc, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		BlockPos head = dragon.head.blockPosition();
		int y0 = (int) Math.floor(dragon.getY()) - SPOT_BELOW, y1 = (int) Math.floor(dragon.getY()) + SPOT_ABOVE;
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dx = -SPOT_RANGE; dx <= SPOT_RANGE; dx++) {
			for (int dz = -SPOT_RANGE; dz <= SPOT_RANGE; dz++) {
				for (int y = y0; y <= y1; y++) {
					m.set(head.getX() + dx, y, head.getZ() + dz);
					if (!HazardScan.standable(mc.level, m)) continue;
					double x = m.getX() + 0.5, z = m.getZ() + 0.5;
					if (!DragonPolicy.meleeSpot(x, y, z, parts, zones)) continue;
					double cost = Math.hypot(x - p.getX(), z - p.getZ()) + Math.abs(y - p.getY()) * SPOT_CLIMB_COST
						+ Hazards.voidCost(voidDistance(x, z)) * SPOT_VOID_WEIGHT;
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
	private Outcome rest(Minecraft mc, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts, double stop) {
		LocalPlayer p = mc.player;
		tactic("rest_and_eat");
		keepingOff = keepOffBreath(p, zones);
		if (keepingOff && !p.isUsingItem()) {
			halt();
			step(mc, null, hazardSource(p, zones), zones, parts, false);
			return Outcome.CONTINUE;
		}
		Vec3 away;
		if (centerKnown(p)) {
			away = ringPoint(mc, p.position(), dragon.position(), zones);
		} else {
			Vec3 off = new Vec3(p.getX() - dragon.getX(), 0, p.getZ() - dragon.getZ());
			away = p.position().add(off.lengthSqr() < 1e-6 ? Vec3.ZERO : off.normalize().scale(REST_BACK_OFF));
		}
		if (Math.hypot(p.getX() - away.x, p.getZ() - away.z) > REST_ARRIVED && !p.isUsingItem()) moveTo(mc, away, zones, parts);
		else halt();
		if (bite.chew(mc)) return Outcome.CONTINUE;
		// 吃什麼照 Survival.pickFood(ARCHITECTURE §5.3)
		Item item = SurvivalScan.pickFood(p, stop);
		if (item == null) {
			// 飽食度高的話會自己回血；不然就打不下去了
			return p.getFoodData().getFoodLevel() >= Posture.REGEN_FOOD ? Outcome.CONTINUE : Outcome.NO_FOOD;
		}
		if (bite.start(mc, item)) {
			agent.log.log(ActionLog.Source.ai, "hunt_eat", Inv.id(item) + " hp=" + Math.round(p.getHealth()) + " food=" + p.getFoodData().getFoodLevel());
		}
		return Outcome.CONTINUE;
	}

	/** 快要從身邊飛過的龍火球({@link #fireballEta})。 */
	private DragonFireball incomingFireball(Minecraft mc) {
		for (DragonFireball f : Sense.now(mc).around(DragonFireball.class, FIREBALL_SCAN, Entity::isAlive)) {
			if (fireballEta(f, mc.player) != Incoming.NEVER) return f;
		}
		return null;
	}

	/** 這顆龍火球幾 tick 後從身邊({@link #FIREBALL_MISS} 內)飛過；不會經過、或還要 {@link #FIREBALL_LOOKAHEAD} 以上是 {@link Incoming#NEVER}。 */
	private static int fireballEta(DragonFireball f, LocalPlayer p) {
		Vec3 v = f.getDeltaMovement();
		double speed = v.length();
		if (speed < FIREBALL_MIN_SPEED) return Incoming.NEVER;
		Vec3 to = p.position().add(0, p.getBbHeight() / 2, 0).subtract(f.position());
		double along = to.dot(v) / speed;
		double ticks = along / Math.max(speed, 1);
		if (along <= 0 || ticks > FIREBALL_LOOKAHEAD) return Incoming.NEVER;
		double miss = to.subtract(v.scale(along / speed)).length();
		return miss < FIREBALL_MISS ? (int) Math.ceil(ticks) : Incoming.NEVER;
	}

	// ---- 移動 ----

	/** 往 goal 走：遠的交給 Baritone，近的自己挑方向按鍵(避開龍息、翅膀、虛空邊緣)。 */
	private void moveTo(Minecraft mc, Vec3 goal, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		LocalPlayer p = mc.player;
		moving = true;
		double far = Math.hypot(goal.x - p.getX(), goal.z - p.getZ());
		// 直走會穿過龍息時自己一步一步繞(按鍵走位會避開雲)，不交給 Baritone 直直穿過去
		boolean throughCloud = far <= LOCAL_DETOUR && zones.stream()
			.anyMatch(c -> DragonPolicy.crossesCloud(p.getX(), p.getZ(), goal.x, goal.z, c, Hazards.BREATH_FOOTHOLD));
		if (far > PATH_FAR && !throughCloud) {
			BlockPos key = BlockPos.containing(goal);
			long now = agent.tick();
			if (now - lastPathTick < REPATH_TICKS || key.equals(pathKey) && now - lastPathTick < SAME_GOAL_REPATH_TICKS) return;
			pathKey = key;
			lastPathTick = now;
			mover.path(key.getY() > mc.level.getMinY() && HazardScan.standable(mc.level, key) ? Goals.at(key)
				: new Goal.NearColumn(key.getX(), key.getZ(), COLUMN_REACH));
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
			double s = score(q, goal, zones, parts) - awayBonus(q, away) + STEP_PENALTY;
			if (s < bestScore) {
				bestScore = s;
				best = dir;
			}
		}
		if (best != null) press(mc, best, sprint);
	}

	private static double awayBonus(Vec3 q, Vec3 away) {
		return away == null ? 0 : DragonPolicy.stepDistanceCost(Math.hypot(q.x - away.x, q.z - away.z));
	}

	/** 自己站在哪個危險範圍裡：離雲邊不到 1.5 就離那朵雲的中心遠一點，不然(翅膀、龍頭)離龍的身體遠一點。 */
	private Vec3 hazardSource(LocalPlayer p, List<DragonPolicy.Cloud> zones) {
		Vec3 feet = HazardScan.standingPos(p);
		for (DragonPolicy.Cloud c : zones) {
			if (Hazards.breathEdge(feet.x, feet.y, feet.z, c) < Hazards.BREATH_FOOTHOLD) return new Vec3(c.x(), p.getY(), c.z());
		}
		return dragon.position();
	}

	/** 一步走到 q 的分數：碰到危險、或離雲邊不到 1.5(挑落腳點)扣大分，離虛空越近扣越多，再看離 goal 多遠。 */
	private double score(Vec3 q, Vec3 goal, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		boolean unsafe = hazard(q.x, q.y, q.z, zones, parts) || !Hazards.breathFoothold(q.x, q.y, q.z, zones);
		double distance = goal == null ? 0 : Math.hypot(goal.x - q.x, goal.z - q.z);
		return DragonPolicy.stepCost(unsafe, voidDistance(q.x, q.z), distance);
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
			double s = DragonPolicy.dodgeExposureCost(need, off) + score(q, null, zones, parts);
			if (s < bestScore) {
				bestScore = s;
				best = dir;
			}
		}
		if (best != null) {
			Moves.lookAngles(p, Footwork.faceToward(here, here.add(best)), p.getXRot());
			press(mc, best, true);
		}
	}

	/** 碰到(ARCHITECTURE §4.2)：在龍息雲或預測的噴火裡，或會被龍頭咬到、被翅膀甩飛。 */
	private boolean hazard(double x, double y, double z, List<DragonPolicy.Cloud> zones, DragonPolicy.Parts parts) {
		return Hazards.breathTouches(x, y, z, zones)
			|| Hazards.dragonTouches(x, y, z, parts, HazardScan.dragonFlying(dragon));
	}

	/** 要不要走開：沒在走開時離雲邊 &lt; 1(算離開)就走開；走開中要到 ≥ 1.5(挑落腳點)才停。 */
	private boolean keepOffBreath(LocalPlayer p, List<DragonPolicy.Cloud> zones) {
		Vec3 feet = HazardScan.standingPos(p);
		double edge = Hazards.breathEdge(feet.x, feet.y, feet.z, zones);
		return keepingOff ? edge < Hazards.BREATH_FOOTHOLD : edge < Hazards.BREATH_CLEAR;
	}

	/** 知道噴泉在哪：看過龍停下來，或自己就在主島上(用 0,0)。 */
	private boolean centerKnown(LocalPlayer p) {
		return centerKnown || Math.hypot(p.getX(), p.getZ()) < MAIN_ISLAND;
	}

	/**
	 * 等待區上的一點：從噴泉中心往 from 的方向(away 不是 null 時改成背對 away)走 14 格。那裡有龍息或下面是虛空時，
	 * 沿著圈往兩邊找(每次轉 20 度，也試半徑 11、17)，挑第一個離雲邊 1.5 格以上(挑落腳點)、有地面的點。
	 */
	private Vec3 ringPoint(Minecraft mc, Vec3 from, Vec3 away, List<DragonPolicy.Cloud> zones) {
		double dx = (away == null ? from.x : 2 * centerX - away.x) - centerX, dz = (away == null ? from.z : 2 * centerZ - away.z) - centerZ;
		double base = Math.hypot(dx, dz) < 1e-3 ? 0 : Math.atan2(dz, dx);
		for (int i = 0; i <= RING_TRIES; i++) {
			double angle = base + Math.toRadians(RING_STEP_DEG * ((i + 1) / 2) * (i % 2 == 0 ? 1 : -1));
			for (double r : new double[]{WAIT_RADIUS, WAIT_RADIUS - RING_BAND, WAIT_RADIUS + RING_BAND}) {
				double x = centerX + Math.cos(angle) * r, z = centerZ + Math.sin(angle) * r;
				int top = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, (int) Math.floor(x), (int) Math.floor(z));
				if (top <= mc.level.getMinY()) continue;
				if (!Hazards.breathFoothold(x, top, z, zones)) continue;
				return new Vec3(x, top, z);
			}
		}
		return new Vec3(centerX + Math.cos(base) * WAIT_RADIUS, from.y, centerZ + Math.sin(base) * WAIT_RADIUS);
	}

	private static double voidDistance(double x, double z) {
		return HazardScan.voidDistance(Minecraft.getInstance().player, x, z);
	}

	/** 這一 tick 按方向鍵往 dir(水平)走。 */
	private void press(Minecraft mc, Vec3 dir, boolean sprint) {
		LocalPlayer p = mc.player;
		agent.body.standStill();
		boolean forward = agent.body.walk(p, dir);
		p.setSprinting(sprint && forward && p.getFoodData().hasEnoughFood() && !p.isUsingItem());
	}

	private void halt() {
		if (pathKey == null) return;
		pathKey = null;
		mover.stop();
	}

	private void cancelDraw(Minecraft mc) {
		if (drawSlot < 0) return;
		agent.log.log(ActionLog.Source.ai, "hunt_draw_cancel", "target=ender_dragon");
		agent.hands.cancelUse(mc, drawSlot);
		drawSlot = -1;
	}

	private void tactic(String t) {
		if (t.equals(tactic)) return;
		tactic = t;
		used.add(t);
		agent.log.log(ActionLog.Source.ai, "hunt_tactic", "ender_dragon：" + t);
	}

	/** 暫停或結束：放開按鍵、收弓、停下 Baritone。 */
	public void release(Minecraft mc) {
		agent.body.standStill();
		cancelDraw(mc);
		bite.stop(mc);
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
