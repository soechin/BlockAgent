package blockagent.game.combat;

import blockagent.core.combat.FootworkCost;
import blockagent.core.combat.ShieldFacing;
import blockagent.core.combat.Busy;
import blockagent.game.scan.RangedItems;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.level.ClipContext;
import blockagent.core.world.Hazards;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.scan.Threats;
import blockagent.game.scan.Sense;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 站位：近戰時每 tick 在身邊(原地和 8 個方向各一步)挑下一步站哪裡。安全靠站位，
 * 盾是站不到安全位置時才用的保險。面向目標只能按方向鍵走，實際只走得出相對臉的 8 個方向(前後左右與斜角)，
 * 所以只考慮這 8 個方向，檢查過的就是實際會走的({@link #keyDirections})。
 * <p>
 * 原版數值(26.3)：
 * <ul>
 *   <li>近戰怪打得到的距離：牠的碰撞箱水平各加 0.828 格、分軸比({@link Combat#inMobReach})，殭屍正面約 1.43 格；
 *   玩家攻擊距離 3 格(量到對方碰撞箱)，所以中間有約 1.5 格是「我打得到、牠打不到」。</li>
 *   <li>地面移動：每 tick 加速度 = 速度²(速度 = 移動速度屬性 × AI 給的倍率)，地面摩擦 0.546，
 *   最後的速度約 速度² / 0.454 格/tick：玩家走路 0.216、殭屍(0.23)0.117、骷髏(0.25)0.138、蜘蛛(0.3)0.198、
 *   衛道士和豬布林(0.35)0.27(比玩家走路快，退不開)。移動速度屬性有同步到客戶端；AI 的倍率看不到，
 *   取「實際速度」和「倍率 1 的估計」比較大的那個，再多算 20%。</li>
 * </ul>
 * 每一格的扣分(越低越好)：
 * <ol>
 *   <li>近戰怪：每隻走到打得到這格要多久(牠還在近戰冷卻就取冷卻)，比「自己下一刀能出手 + 6 tick」短的部分平方扣分。</li>
 *   <li>多隻時：所有怪要在前方 160 度內(盾擋得到、不會被夾在中間)，超過的角度扣分。</li>
 *   <li>多隻時：最先到的兩隻近戰怪，到的時間差比自己一刀的冷卻短就扣分(怪之間要有距離差，打退一隻、下一隻還沒到；
 *   往側邊走會讓一隻變近、一隻變遠)。</li>
 *   <li>遠程怪看得到這格：扣分(能斷視線就斷)。</li>
 *   <li>站著的格子旁邊(含斜對角)有岩漿或火，或被擊退的方向(背對最近的近戰怪)有岩漿、火、落差：扣分。
 *   要走去的格子腳下或旁邊(含斜對角)是岩漿或火、站不住的，不考慮。</li>
 *   <li>冷卻快好時離目標超過自己的攻擊距離：扣分(往前補位)。</li>
 *   <li>箭(拉弓的骷髏、已經飛過來的箭)會打到這個方向：扣分(側移閃箭，見下)。</li>
 * </ol>
 * 閃箭(原版 26.3)：骷髏一類拉弓 20 tick 放箭，瞄準的是放箭當下自己的位置(不抓提前量)，箭速 1.6 格/tick；
 * 隨機偏差每軸最多 0.0172275 ×(14 − 4 × 難度)(簡單 10、普通 6、困難 2)。所以放箭後還在往側邊跑就打不中。
 * 每個方向假設自己照這個方向衝刺(0.28 格/tick；沒在往這邊動要先加速約 2 tick)，算箭到的時候離箭的線多遠，
 * 要大於半個身體 0.3 + 0.3 + 偏差上限的一半 × 距離。舉盾時只能用 20% 速度走(原版 use_effects)，追不近邊退邊射的骷髏，
 * 所以閃得開就閃，閃不開(太近、沒地方跑)才舉盾。
 */
final class Footwork {
	/** 一步看幾 tick 後的位置(走路 4 tick 約 0.86 格)。 */
	static final int STEP_TICKS = 4;
	static final double STEP = 0.216 * STEP_TICKS;
	/** 近戰怪打到自己之前至少要留的 tick：來得及把盾舉到擋得住。 */
	static final int MARGIN = Busy.RAISE_SHIELD;
	/** 冷卻還要這麼多 tick 以內才往前補位；冷卻中不往前。 */
	private static final int CLOSE_IN_TICKS = 8;
	/** 所有怪要收在盾牌安全格擋角內(同 {@link ShieldFacing#SAFE_ARC_DEGREES})，避免側面擦邊繞盾。 */
	private static final double FRONT_ARC = ShieldFacing.SAFE_ARC_DEGREES;
	private static final double W_EXPOSED = 30;
	private static final double W_EXPOSED_ANGRY = 60;
	private static final double W_HAZARD = 60;
	private static final double W_CLOSE_IN = 8;
	private static final double W_MOVE = 1;
	/** 跟上一步同方向的優惠，免得在分數差不多的方向之間來回抖。 */
	private static final double KEEP_DIR = 0.5;
	private static final double W_SHOT = 40;
	/** 骷髏拉滿幾 tick 放箭(RangedBowAttackGoal)。 */
	private static final int BOW_DRAW = 20;
	/** 還要這麼多 tick 以內會放箭才算進來，再早的下一 tick 重算。 */
	private static final int DRAW_LOOKAHEAD = 12;
	private static final double DRAW_RANGE = 16;
	private static final double ARROW_RANGE = 24;
	private static final int ARROW_LOOKAHEAD = 15;
	/** 箭的水平速度(1.6，每 tick 阻力 0.99)。 */
	private static final double ARROW_SPEED = 1.55;
	/** 箭的線離身體中心至少要這麼遠：半個身體 0.3 + 估計誤差 0.3。 */
	private static final double BODY = 0.6;
	/** 火球命中鄰近地面會點火，閃避時多留 0.3 格餘裕。 */
	private static final double FIREBALL_EXTRA_MARGIN = 0.3;
	private static final double SPREAD = 0.0172275;
	static final double SPRINT = 0.28;
	static final double WALK = 0.216;
	/** 高低差超過這麼多格的怪走不到自己(一次只能跳上一格，要繞路)：站位與時間表不算牠。 */
	static final double SAME_LEVEL = 3;
	/** 玩家速度屬性的基準值與衝刺時的值(原版預設 0.1，衝刺加三成)：用來換算藥水與裝備造成的倍率。 */
	private static final double BASE_SPEED_ATTR = 0.1, SPRINT_SPEED_ATTR = 0.13;
	/** 在水裡移動的速度(格/tick)，以及估速度的下限(免得除以零)。 */
	private static final double SWIM = 0.1, MIN_SPEED = 0.05;
	/** 飛行怪追人的速度下限(格/tick，實測調校值)：衝鋒中的惱鬼、其他會飛的。 */
	private static final double VEX_CHARGE_SPEED = 0.35, FLYER_SPEED = 0.18;
	/** 怪的前進輸入就是速度屬性本身，所以地面速度與屬性的平方成正比：屬性 0.1、輸入 1 的玩家走 0.216 格/tick，換算成屬性² ÷ 0.454。 */
	private static final double MOB_SPEED_DIVISOR = 0.454;
	/** 估怪的速度時多算兩成(牠可能正在加速，或速度加成還沒同步)。 */
	private static final double PURSUIT_SLACK = 1.2;
	/** 這個距離內的近戰怪才算進「被幾個方向包夾」。 */
	private static final double FLANK_RANGE = 10;
	/** 補位時要比自己的攻擊距離再近一點才算打得到(伺服器看到的位置可能差一點)。 */
	private static final double REACH_INSET = 0.2;
	/** 兩個方向的夾角餘弦超過這個值算同一個方向。 */
	private static final double SAME_DIR_COS = 0.99;
	/** 已經朝那個方向有這個速度(格/tick)就算在動，不用再算起步的延遲。 */
	private static final double MOVING = 0.1;
	/** 骷髏射箭的散布：14 − 難度 × 4(javap 26.3 {@code RangedAttackMob.rangedAttackUncertainty})。 */
	private static final int SKELETON_SPREAD = 14, SKELETON_SPREAD_PER_DIFFICULTY = 4;
	/** 苦力怕在這個距離內開始膨脹({@code SwellGoal})。 */
	private static final double CREEPER_SWELL_RANGE = 3.0;
	/** 怪的近戰攻擊距離：包圍盒外擴 sqrt(2.04) − 0.6 格(javap 26.3 {@code Mob.DEFAULT_ATTACK_REACH})。 */
	private static final double MOB_ATTACK_REACH = 0.828;
	/** 拉弓、弩上弦時移動輸入乘 0.2(原版 UseEffects 預設，弓弩沒另外設)：走路約 0.043 格/tick。 */
	static final double DRAW_WALK = WALK * 0.2;
	/** 沒在往這個方向動時要先加速的 tick。 */
	private static final int LAG = 2;

	/** 一隻怪：melee 是會走過來打的(苦力怕也算，打得到的距離是膨脹的 3 格)；不是 melee 的是遠程。 */
	record Foe(LivingEntity e, boolean melee, double speed, int readyIn) {
	}

	/**
	 * @param step     往哪個方向走一步(水平單位向量)；null 是原地不動
	 * @param front    最快能打到自己的近戰怪；沒有是 null
	 * @param safeNext 走這一步之後最快幾 tick 會被打到
	 * @param cornered 不管往哪走，{@link #MARGIN} tick 內都會被近戰怪打到(被逼到牆角、或怪比自己快)
	 * @param shotClear 有箭會飛過來，而且這一步(或原地)閃得開全部
	 * @param why      這一步主要是為了什麼(給戰術紀錄)
	 */
	record Plan(Vec3 step, LivingEntity front, int safeNext, boolean cornered, boolean shotClear, String why) {
		static final Plan NONE = new Plan(null, null, Integer.MAX_VALUE, false, false, "hold_ground");
	}

	/**
	 * 會飛過來的一箭。shooter 不是 null：還在拉弓，releaseIn tick 後朝那時的自己放；line 不是 null：已經射出，
	 * from 是箭的位置、line 是水平方向。hitIn 是大約幾 tick 後到；need 是箭的線至少要離身體中心多遠。
	 */
	record Shot(LivingEntity shooter, Vec3 from, Vec3 line, int releaseIn, int hitIn, double need) {
	}

	private Vec3 lastDir;

	void clear() {
		lastDir = null;
	}

	static double groundSpeed(LivingEntity e) {
		return blockagent.game.scan.SurvivalScan.groundSpeed(e);
	}

	static double travelSpeed(LocalPlayer p) {
		double multiplier = p.getAttributeValue(Attributes.MOVEMENT_SPEED) / (p.isSprinting() ? SPRINT_SPEED_ATTR : BASE_SPEED_ATTR);
		return Math.max(MIN_SPEED, multiplier * (p.isInWater() ? SWIM : p.getFoodData().hasEnoughFood() ? SPRINT : WALK));
	}

	static double flyingPursuitSpeed(LivingEntity e) {
		double seen = e.position().distanceTo(new Vec3(e.xo, e.yo, e.zo));
		return Math.max(seen, e instanceof Vex vex && vex.isCharging() ? VEX_CHARGE_SPEED : FLYER_SPEED);
	}

	/**
	 * 由屬性估計這隻怪在地面追人的速度(格/tick，{@link #MOB_SPEED_DIVISOR})，和實際移動取大的，再多算一點({@link #PURSUIT_SLACK})。
	 * 被看著而不能動的嘎枝({@link Threats#frozenByGaze})照 0 估：近戰走位一直面向目標，照屬性估會站著等牠靠過來，牠卻一直不動。
	 */
	static double speedOf(LivingEntity e) {
		if (Threats.frozenByGaze(e)) return 0;
		double attr = e.getAttributeValue(Attributes.MOVEMENT_SPEED);
		double est = attr * attr / MOB_SPEED_DIVISOR;
		double seen = Math.hypot(e.getX() - e.xo, e.getZ() - e.zo);
		return Math.max(MIN_SPEED, Math.max(est, seen) * PURSUIT_SLACK);
	}

	/**
	 * 挑下一步。
	 *
	 * @param cooldown  自己還要幾 tick 才能全力出手
	 * @param swing     自己一刀的冷卻(tick)
	 * @param target    目前的目標
	 * @param closeIn   要不要往目標補位(目標是近戰怪、在視線內)
	 */
	Plan plan(Minecraft mc, List<Foe> foes, LivingEntity target, int cooldown, int swing, boolean closeIn) {
		// 近戰走位面向目標按方向鍵(Combat.footwork)：只考慮相對「面向目標」的 8 個方向；閃箭轉身衝刺時任何方向都走得出來
		LocalPlayer p = mc.player;
		float face = target == null ? p.getYRot() : faceToward(p.position(), target.position());
		return plan(mc, foes, target, cooldown, swing, closeIn, STEP, -1, STEP, face);
	}

	/** 從 from 面向 to 的原版 yaw。 */
	static float faceToward(Vec3 from, Vec3 to) {
		return (float) Math.toDegrees(Math.atan2(to.z - from.z, to.x - from.x)) - 90f;
	}

	/**
	 * 邊拉弓邊走、兩箭之間換位：不往目標補位，近戰怪走到打得到自己的時間要比 ticksLeft(放箭前剩下的 tick，
	 * 換位時是想拉開的時間)多。speed 是自己實際能走的速度(拉弓時 0.2 倍走路約 0.043，衝刺 0.28)。
	 * <ul>
	 *   <li>faceYaw：拉弓時臉要對著目標，只能按方向鍵走，實際只走得出相對臉的 8 個方向，所以只考慮這 8 個方向
	 *   (檢查過的就是實際會走的)；NaN 表示可以轉身面向要走的方向(換位衝刺)，用世界的 8 個方向。</li>
	 *   <li>probe：往前檢查站不站得住的距離(檢查一半和全部兩個點)；衝刺有慣性，放開按鍵後還會滑約 0.3–0.6 格，要查遠一點。</li>
	 * </ul>
	 */
	Plan kite(Minecraft mc, List<Foe> foes, int ticksLeft, double speed, double probe, float faceYaw) {
		return plan(mc, foes, null, ticksLeft, 0, false, speed * STEP_TICKS, speed, probe, faceYaw);
	}

	/** 相對臉朝 faceYaw(原版 yaw)、按方向鍵走得出的 8 個方向；跟 {@code Combat.press} 的拆法一致。 */
	static Vec3[] keyDirections(float faceYaw) {
		double y = Math.toRadians(faceYaw);
		Vec3 forward = new Vec3(-Math.sin(y), 0, Math.cos(y)), left = new Vec3(Math.cos(y), 0, Math.sin(y));
		Vec3[] out = new Vec3[8];
		int n = 0;
		for (int f = -1; f <= 1; f++) {
			for (int l = -1; l <= 1; l++) {
				if (f != 0 || l != 0) out[n++] = forward.scale(f).add(left.scale(l)).normalize();
			}
		}
		return out;
	}

	/**
	 * step：一步評估走多遠；run：閃箭時假設的速度(負的照飢餓度用衝刺或走路)；probe：往前檢查站不站得住的距離；
	 * faceYaw：只能按方向鍵走時的臉朝方向(NaN 用世界的 8 個方向)。旁邊有岩漿或火的格子不走。
	 */
	private Plan plan(Minecraft mc, List<Foe> foes, LivingEntity target, int cooldown, int swing, boolean closeIn, double step, double run,
		double probe, float faceYaw) {
		LocalPlayer p = mc.player;
		List<Shot> shots = shots(mc, p);
		if (foes.isEmpty() && shots.isEmpty()) return Plan.NONE;
		int need = cooldown + MARGIN;
		Vec3 here = p.position();
		double look = Math.max(probe, step);
		Eval stay = eval(mc, foes, shots, here, null, target, cooldown, swing, need, closeIn, run);
		Eval best = stay;
		Vec3[] dirs = Float.isNaN(faceYaw) ? worldDirections() : keyDirections(faceYaw);
		for (Vec3 dir : dirs) {
			Vec3 q = here.add(dir.scale(step));
			Vec3 mid = here.add(dir.scale(look / 2)), far = here.add(dir.scale(look));
			if (!walkable(mc.level, p, mid) || !walkable(mc.level, p, far)) continue;
			if (burnsNear(mc.level, feet(p, mid)) || burnsNear(mc.level, feet(p, far))) continue;
			Eval e = eval(mc, foes, shots, q, dir, target, cooldown, swing, need, closeIn, run);
			if (e.score < best.score) best = e;
		}
		lastDir = best.dir;
		String why = best.dir == null ? "hold_ground" : reason(stay, best);
		return new Plan(best.dir, stay.front, best.arrive, best.arrive < MARGIN, !shots.isEmpty() && best.shot == 0, why);
	}

	private static Vec3[] worldDirections() {
		Vec3[] out = new Vec3[8];
		for (int i = 0; i < 8; i++) out[i] = new Vec3(Math.cos(Math.PI / 4 * i), 0, Math.sin(Math.PI / 4 * i));
		return out;
	}

	private static BlockPos feet(LocalPlayer p, Vec3 q) {
		return BlockPos.containing(q.x, p.getY() + 0.1, q.z);
	}

	private static String reason(Eval stay, Eval best) {
		double melee = stay.melee - best.melee, spread = stay.spread - best.spread, exposed = stay.exposed - best.exposed;
		double hazard = stay.hazard - best.hazard, close = stay.close - best.close, shot = stay.shot - best.shot;
		double top = Math.max(Math.max(Math.max(melee, spread), shot), Math.max(Math.max(exposed, hazard), close));
		if (top == hazard && hazard > 0) return "step_off_hazard";
		if (top == shot && shot > 0) return "dodge_arrow";
		if (top == exposed && exposed > 0) return "break_los";
		if (top == spread && spread > 0) return "keep_in_front";
		if (top == close && close > 0) return "close_in";
		return "keep_distance";
	}

	private record Eval(Vec3 dir, double score, double melee, double spread, double exposed, double hazard, double close,
		double shot, int arrive, LivingEntity front) {
	}

	private Eval eval(Minecraft mc, List<Foe> foes, List<Shot> shots, Vec3 q, Vec3 dir, LivingEntity target, int cooldown, int swing, int need,
		boolean closeIn, double run) {
		LocalPlayer p = mc.player;
		double melee = 0, exposed = 0, spread, hazard = 0, close = 0;
		int arrive = Integer.MAX_VALUE, second = Integer.MAX_VALUE;
		LivingEntity front = null;
		Foe nearestMelee = null;
		double nearestD = Double.MAX_VALUE;
		List<Vec3> dirs = new ArrayList<>();
		for (Foe f : foes) {
			LivingEntity e = f.e();
			Vec3 to = new Vec3(e.getX() - q.x, 0, e.getZ() - q.z);
			if (f.melee()) {
				if (Math.abs(e.getY() - p.getY()) > SAME_LEVEL) continue;
				int t = arriveTicks(f, q, p);
				if (t < arrive) {
					second = arrive;
					arrive = t;
					front = e;
				} else if (t < second) {
					second = t;
				}
				melee += FootworkCost.meleeArrivalCost(t, need);
				double d = to.length();
				if (d < nearestD) {
					nearestD = d;
					nearestMelee = f;
				}
				if (d <= FLANK_RANGE && to.lengthSqr() > 1e-4) dirs.add(to.normalize());
			} else if (e.distanceTo(p) <= Threats.attackRange(e) && sees(mc, e, q, p)) {
				exposed += Threats.angry(e) ? W_EXPOSED_ANGRY : W_EXPOSED;
				if (to.lengthSqr() > 1e-4) dirs.add(to.normalize());
			}
		}
		spread = FootworkCost.flankingCost(dirs.size() < 2 ? 0 : arc(dirs), FRONT_ARC, arrive, second, swing);
		BlockPos feet = BlockPos.containing(q.x, p.getY() + 0.1, q.z);
		if (burnsNear(mc.level, feet)) hazard += W_HAZARD;
		hazard += Hazards.voidCost(HazardScan.voidDistance(p, q.x, q.z));
		if (nearestMelee != null) {
			double kbDist = Hazards.knockbackDistance(Hazards.BASE_KNOCKBACK_STRENGTH,
				Inv.enchantLevel(nearestMelee.e().getMainHandItem(), "knockback"),
				p.getAttributeValue(Attributes.KNOCKBACK_RESISTANCE));
			if (HazardScan.knockbackEndangers(mc.level, p, q, nearestMelee.e().position(), kbDist)) hazard += W_HAZARD;
		}
		if (closeIn && target != null && cooldown <= CLOSE_IN_TICKS) {
			double reach = target.getBbWidth() / 2 + p.entityInteractionRange() - REACH_INSET;
			double d = Math.hypot(target.getX() - q.x, target.getZ() - q.z);
			if (d > reach) close = (d - reach) * W_CLOSE_IN;
		}
		double shot = shotRisk(mc, p, shots, dir, run);
		double move = dir == null ? 0 : W_MOVE - (lastDir != null && dir.dot(lastDir) > SAME_DIR_COS ? KEEP_DIR : 0);
		double score = melee + spread + exposed + hazard + close + shot + move;
		return new Eval(dir, score, melee, spread, exposed, hazard, close, shot, arrive, front);
	}

	/** 閃箭/閃火球起跑延遲：使用物品中(例如舉盾)需先放開再轉身加速，多計 1 tick。 */
	static int dodgeLag(boolean movingTowardDir, boolean usingItem) {
		if (usingItem) return LAG + 1;
		return movingTowardDir ? 0 : LAG;
	}

	/** 照 dir 衝刺(null 是原地不動)，每支箭到的時候離箭的線不夠遠的部分扣分。 */
	private static double shotRisk(Minecraft mc, LocalPlayer p, List<Shot> shots, Vec3 dir, double speed) {
		if (shots.isEmpty()) return 0;
		Vec3 here = p.position();
		double run = speed >= 0 ? speed : p.getFoodData().hasEnoughFood() ? SPRINT : WALK;
		Vec3 v = p.getDeltaMovement();
		int lag = dodgeLag(dir != null && v.x * dir.x + v.z * dir.z > MOVING, p.isUsingItem());
		double risk = 0;
		for (Shot s : shots) {
			Vec3 at = at(here, dir, s.hitIn(), run, lag);
			Vec3 line = s.line();
			if (line == null) {
				Vec3 aim = at(here, dir, s.releaseIn(), run, lag);
				// 放箭時看不到自己就不會放(原版要看得到才放)
				if (!sees(mc, s.shooter(), aim, p)) continue;
				line = new Vec3(aim.x - s.from().x, 0, aim.z - s.from().z);
				if (line.lengthSqr() < 1e-4) continue;
				line = line.normalize();
			}
			double miss = offLine(at, s.from(), line);
			if (miss < s.need()) risk += W_SHOT * (s.need() - miss) / s.need();
		}
		return risk;
	}

	private static Vec3 at(Vec3 here, Vec3 dir, int ticks, double run, int lag) {
		return dir == null ? here : here.add(dir.scale(run * Math.max(0, ticks - lag)));
	}

	/** 點離水平線(過 from、方向 line，單位向量)的距離。 */
	static double offLine(Vec3 pt, Vec3 from, Vec3 line) {
		double rx = pt.x - from.x, rz = pt.z - from.z;
		return Math.abs(rx * line.z - rz * line.x);
	}

	/**
	 * 會打到自己的箭：16 格內看得到自己、快放箭的骷髏一類(拿弓拉著)，24 格內正朝自己飛的箭、三叉戟和火球。
	 * 火球也是直線飛，閃箭時不能跑進它的線(遊戲測試：側移閃箭跑進烈焰使者火球的路線，著火)；
	 * 火球一開始飛得慢、會加速到約 1.9 格/tick，用至少 1.5 算到的時間。
	 */
	static List<Shot> shots(Minecraft mc, LocalPlayer p) {
		List<Shot> out = new ArrayList<>();
		double spread = SPREAD * Math.max(0, SKELETON_SPREAD - SKELETON_SPREAD_PER_DIFFICULTY * mc.level.getDifficulty().getId());
		for (Entity e : Sense.now(mc).around(DRAW_RANGE, Footwork::drawingBow)) {
			LivingEntity le = (LivingEntity) e;
			double d = e.distanceTo(p);
			int release = Math.max(0, BOW_DRAW - le.getTicksUsingItem());
			if (d > DRAW_RANGE || release > DRAW_LOOKAHEAD || !p.hasLineOfSight(e)) continue;
			out.add(new Shot(le, le.getEyePosition(), null, release, release + (int) Math.ceil(d / ARROW_SPEED), BODY + spread * d / 2));
		}
		for (Entity e : Sense.now(mc).around(ARROW_RANGE, x -> (x instanceof AbstractArrow || x instanceof AbstractHurtingProjectile) && x.isAlive())) {
			if (((Projectile) e).getOwner() == p) continue;
			boolean fireball = e instanceof AbstractHurtingProjectile;
			Vec3 v = new Vec3(e.getDeltaMovement().x, 0, e.getDeltaMovement().z);
			double speed = v.length();
			if (speed < (fireball ? 0.05 : 0.3)) continue;
			double along = ((p.getX() - e.getX()) * v.x + (p.getZ() - e.getZ()) * v.z) / speed;
			if (along <= 0) continue;
			int t;
			if (e instanceof AbstractHurtingProjectile hp) {
				double inertia = hp.isInWater() ? ShieldGuard.FIREBALL_LIQUID_INERTIA : ShieldGuard.FIREBALL_INERTIA;
				t = ShieldGuard.fireballTravelTicks(along, speed, hp.accelerationPower, inertia, ARROW_LOOKAHEAD);
				if (t <= 0) continue;
			} else {
				t = (int) Math.ceil(along / speed);
				if (t > ARROW_LOOKAHEAD) continue;
			}
			double need = BODY + (fireball ? e.getBbWidth() / 2 + FIREBALL_EXTRA_MARGIN : 0);
			out.add(new Shot(null, e.position(), v.scale(1 / speed), 0, t, need));
		}
		return out;
	}

	private static boolean drawingBow(Entity e) {
		return e instanceof LivingEntity le && e instanceof Enemy && le.isAlive() && le.isUsingItem() && RangedItems.isBow(le.getUseItem());
	}

	/** 這隻近戰怪最快幾 tick 打得到站在 q 的自己：走到打得到的距離要多久，牠還在冷卻就取冷卻。 */
	static int arriveTicks(Foe f, Vec3 q, LocalPlayer p) {
		LivingEntity e = f.e();
		double gap;
		if (Threats.flying(e)) {
			Vec3 center = q.add(0, p.getBbHeight() / 2, 0);
			gap = e.getBoundingBox().getCenter().distanceTo(center) - 1;
		} else if (e instanceof Creeper) {
			// 苦力怕離 3 格內開始膨脹(SwellGoal)：用直線距離
			gap = Math.hypot(e.getX() - q.x, e.getZ() - q.z) - CREEPER_SWELL_RANGE;
		} else {
			double reach = e.getBbWidth() / 2 + MOB_ATTACK_REACH + p.getBbWidth() / 2;
			gap = Math.max(Math.abs(e.getX() - q.x), Math.abs(e.getZ() - q.z)) - reach;
		}
		int walk = gap <= 0 ? 0 : (int) Math.ceil(gap / f.speed());
		return Math.max(walk, Math.max(0, f.readyIn()));
	}

	/** 所有方向都在多大的角度內(度)：360 減掉相鄰方向間最大的空隙。 */
	static double arc(List<Vec3> dirs) {
		List<Double> angles = new ArrayList<>();
		for (Vec3 d : dirs) angles.add(Math.toDegrees(Math.atan2(d.z, d.x)));
		angles.sort(Double::compare);
		double gap = 360 - (angles.getLast() - angles.getFirst());
		for (int i = 1; i < angles.size(); i++) gap = Math.max(gap, angles.get(i) - angles.get(i - 1));
		return 360 - gap;
	}

	private static boolean sees(Minecraft mc, LivingEntity shooter, Vec3 q, LocalPlayer p) {
		Vec3 eyes = q.add(0, p.getEyeHeight(), 0);
		return mc.level.clip(new ClipContext(shooter.getEyePosition(), eyes, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter))
			.getType() == HitResult.Type.MISS;
	}

	/**
	 * 走得過去、站得住：腳和頭那格空著、沒有液體或火，腳下(或往下一格)有地板，
	 * 而且不碰到碰到才傷人的方塊(甜莓叢、凋零玫瑰、點著的營火、細雪、岩漿塊、仙人掌旁；SPEC §7.1)。
	 * 最多往下走一格(摔 1 格不扣血，Hazards.SAFE_FALL)。
	 */
	static boolean walkable(Level level, LocalPlayer p, Vec3 q) {
		BlockPos feet = BlockPos.containing(q.x, p.getY() + 0.1, q.z);
		if (!level.isLoaded(feet) || !open(level, feet) || !open(level, feet.above())) return false;
		if (solid(level, feet.below())) return !HazardScan.contactTouches(level, feet);
		return open(level, feet.below()) && solid(level, feet.below(2)) && !HazardScan.contactTouches(level, feet.below());
	}

	private static boolean open(Level level, BlockPos b) {
		var s = level.getBlockState(b);
		return s.getCollisionShape(level, b).isEmpty() && s.getFluidState().isEmpty() && !(s.getBlock() instanceof BaseFireBlock);
	}

	private static boolean solid(Level level, BlockPos b) {
		var s = level.getBlockState(b);
		return !s.getCollisionShape(level, b).isEmpty() && s.getFluidState().isEmpty();
	}

	/** 碰到岩漿或火(SPEC §7.1：在裡面或相鄰 1 格，含斜角；腳下、腳、頭三層)。 */
	private static boolean burnsNear(Level level, BlockPos feet) {
		return HazardScan.burnTouches(level, feet);
	}
}
