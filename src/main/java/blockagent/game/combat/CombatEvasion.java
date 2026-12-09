package blockagent.game.combat;

import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalRunAway;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.core.StuckPolicy;
import blockagent.core.Survival;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.UseKey;
import blockagent.game.tasks.Moves;
import blockagent.game.scan.Threats;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 戰鬥走位、閃避、邊打邊吃、埋伏與脫身協作者：
 * 集中管理 {@link Footwork}、{@link CoverRoute}、按鍵釋放、閃箭/尖牙/雷射/火格、苦力怕避爆與脫身狀態機。
 */
final class CombatEvasion {
	/** 脫身時躲進掩體至少離所有威脅這麼遠(與 finished() 連續 3 秒不見面的 12 格門檻一致，避免 1 格樹幹來回震盪)。 */
	static final double ESCAPE_COVER_MIN_DIST = 12;
	/** 走位退不開時提早起盾的門檻(原版 5 tick 預熱 + 2 tick 同步緩衝 + 1 tick 餘裕)：等到 < 6 tick 才起盾來不及生效。 */
	private static final int CORNERED_SHIELD_TICKS = 8;
	/** 等空檔最多這麼久(tick)：怪一直貼著也要吃，挨打不會打斷吃東西。 */
	private static final int EAT_WAIT_TICKS = 40;
	private static final byte FANGS = 2;

	private final Agent agent;
	private final ActionLog.Source source;
	private final String logPrefix;
	private final Combat owner;

	private final CoverRoute coverRoute = new CoverRoute();
	private final Footwork footwork = new Footwork();
	/** 這 tick 的站位判斷(S9.1b)。 */
	private Footwork.Plan plan = Footwork.Plan.NONE;
	/** 這 tick 站位按了前進鍵：下一 tick 先放開(跟苦力怕的衝刺、水裡的前進分開)。 */
	private boolean footUp;
	/** 這 tick 按著後退或側移鍵(拉開距離、閃尖牙)：下一 tick 先放開。 */
	private boolean stepKeys;
	/** 在開放水域近戰或追擊水面目標時，由戰鬥邏輯按住空白鍵/前進鍵(與 sprintWindup 獨立清理)。 */
	private boolean waterJumpHeld;
	private boolean waterForwardHeld;

	/** 正在掩體後埋伏等遠程怪繞過來(容許較長的失去視線時間)。 */
	private boolean ambushing;
	/**
	 * 打不贏，正在脫身(一旦決定就不再改主意，換目標也一樣，免得一下打一下跑)：借掩護擋住射手、
	 * 往遠離整群怪的方向跑，甩掉整群才收手。
	 */
	private boolean outmatched;
	/** 脫身時記給 AI 看的戰術：近戰怪是 disengage_outmatched，遠程怪是 back_off。 */
	private String escapeTactic = "back_off";
	/** 脫身時連續多少 tick 沒有任何威脅看得到自己。 */
	private int unseenTicks;
	private long lastFleeAllTick = -100;

	/** 停手回血中(ARCHITECTURE §5.1：血到停手線開始，回到回來線結束)。 */
	private boolean resting;
	/** 正在吃的食物；從哪個 tick 開始等空檔。 */
	private Item eatingFood;
	private long eatWaitFrom = -1;

	CombatEvasion(Agent agent, ActionLog.Source source, String logPrefix, Combat owner) {
		this.agent = agent;
		this.source = source;
		this.logPrefix = logPrefix;
		this.owner = owner;
	}

	Footwork footwork() {
		return footwork;
	}

	Footwork.Plan plan() {
		return plan;
	}

	void computePlan(Minecraft mc, LivingEntity target, boolean closeIn) {
		LocalPlayer p = mc.player;
		plan = p.isInWater() || p.isInLava()
			? Footwork.Plan.NONE
			: footwork.plan(mc, owner.foes(mc), target, CombatSensing.cooldownTicks(p),
				(int) Math.ceil(p.getCurrentItemAttackStrengthDelay()), closeIn);
	}

	boolean outmatched() {
		return outmatched;
	}

	void clearOutmatched() {
		outmatched = false;
	}

	String escapeTactic() {
		return escapeTactic;
	}

	boolean ambushing() {
		return ambushing;
	}

	void clearAmbushing() {
		ambushing = false;
	}

	int unseenTicks() {
		return unseenTicks;
	}

	void resetOnTargetChange(boolean died) {
		// 舊目標已死或原本只是避開深水目標時，換目標後重新評估勝算，不沿用舊的脫身狀態。
		if (Combat.shouldResetOutmatchedOnRetarget(died, escapeTactic)) {
			outmatched = false;
			escapeTactic = "disengage_outmatched";
		}
		coverRoute.clear();
		ambushing = false;
		footwork.clear();
	}

	void resetForNewTarget() {
		coverRoute.clear();
		ambushing = false;
		footwork.clear();
	}

	void releaseMoveKeys(Minecraft mc) {
		if (mc == null || mc.options == null) return;
		mc.options.keyUp.setDown(false);
		releaseStepKeys(mc);
		if (waterJumpHeld) mc.options.keyJump.setDown(false);
		waterJumpHeld = false;
		waterForwardHeld = false;
	}

	void releaseStepKeys(Minecraft mc) {
		if (!stepKeys || mc == null || mc.options == null) return;
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
		if (footUp) mc.options.keyUp.setDown(false);
		footUp = false;
		stepKeys = false;
	}

	void releaseWaterKeys(Minecraft mc) {
		if (mc != null && mc.options != null) {
			if (waterJumpHeld) mc.options.keyJump.setDown(false);
			if (waterForwardHeld) mc.options.keyUp.setDown(false);
		}
		waterJumpHeld = false;
		waterForwardHeld = false;
	}

	void holdWaterKeys(Minecraft mc, boolean forward) {
		if (mc == null || mc.options == null) return;
		mc.options.keyJump.setDown(true);
		waterJumpHeld = true;
		mc.options.keyUp.setDown(forward);
		waterForwardHeld = forward;
	}

	void sprintStepForward(Minecraft mc) {
		LocalPlayer p = mc.player;
		mc.options.keyUp.setDown(true);
		footUp = true;
		stepKeys = true;
		if (p.getFoodData().getFoodLevel() > 6 && !p.isUsingItem()) p.setSprinting(true);
	}

	/** 朝目標直線前方 0.6 與 1.2 格皆可平穩通行且無火/岩漿時直接衝刺逼近，免除 Baritone 非同步尋路起跑延遲。 */
	boolean tryDirectSprintToward(Minecraft mc, LivingEntity target) {
		LocalPlayer p = mc.player;
		Vec3 flat = target.position().subtract(p.position()).multiply(1, 0, 1);
		double len = flat.length();
		if (len < 1e-4) return false;
		Vec3 dir = flat.scale(1.0 / len);
		Vec3 here = p.position();
		for (double probe : new double[]{0.6, 1.2}) {
			Vec3 pt = here.add(dir.scale(probe));
			BlockPos feet = BlockPos.containing(pt.x, p.getY() + 0.1, pt.z);
			if (!Footwork.walkable(mc.level, p, pt) || HazardScan.burnTouches(mc.level, feet)) return false;
		}
		owner.halt();
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		sprintStepForward(mc);
		return true;
	}

	/**
	 * 照 {@link Footwork} 的判斷走一步(S9.1b)：面向目標，直接按方向鍵(倒退、側移)，不交給 Baritone(走路會轉視角)。
	 * 每一步都退不到安全的地方(被逼到牆角、比自己快的怪)才舉盾。跳劈在空中時不動。
	 */
	void footwork(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (owner.jumpedForCrit() && !p.onGround()) return;
		if (!p.onGround()) return;
		LivingEntity target = owner.target();
		// 最先到的是史萊姆、岩漿怪：盾擋一下就扣一大截耐久、也換不到砍的空檔，照站位退開(Threats.bodySlams)
		if (owner.hasShield(mc) && plan.front() != null && !Threats.bodySlams(plan.front())) {
			Vec3 shieldDir = meleeShieldDir(mc, p);
			boolean earlyShield = plan.safeNext() < CORNERED_SHIELD_TICKS
				&& (shieldDir != null || SurvivalScan.isFastChaser(p, plan.front(), plan.front().distanceTo(p)));
			if (plan.cornered() || earlyShield) {
				owner.halt();
				boolean faceOther = shieldDir != null || plan.front() != target;
				if (shieldDir != null) Moves.lookAt(p, p.getEyePosition().add(shieldDir.scale(4)));
				else Moves.lookAt(p, (faceOther ? plan.front() : target).getBoundingBox().getCenter());
				owner.raiseShield(mc);
				owner.tactic("cornered_shield");
				if (plan.step() != null && !faceOther) press(mc, plan.step());
				return;
			}
		}
		// 遠程怪看得到自己、近戰怪還要一陣子才到：先躲到牠們看不到的地方，讓近戰怪跟過來在那裡打(斷視線，S9.1b)
		List<LivingEntity> seeing = CombatSensing.archersSeeingMe(mc, agent, target);
		if (!seeing.isEmpty() && plan.safeNow() > 2 * Footwork.MARGIN) {
			BlockPos spot = coverInTime(mc, seeing, plan.safeNow() - Footwork.MARGIN);
			if (spot != null) {
				owner.relaxShield(mc);
				owner.tactic("fight_from_cover");
				owner.goTo(new GoalBlock(spot), spot);
				return;
			}
		}
		// 一步一步走不近(目標站在高一格、中間有坑或淺水)，而且近戰怪暫時打不到自己：交給 Baritone 繞過去；
		// 一旦交給 Baritone 接近，在安全且走位無防禦需求前維持由 Baritone 走完，不因岸邊微調的 close_in 立刻中斷(R85)
		boolean keepApproach = CombatPolicy.shouldKeepBaritoneApproach(owner.isApproaching(), Bari.busy(), owner.inReach(mc),
			plan.safeNow(), 2 * Footwork.MARGIN, plan.step() != null, plan.why());
		if (keepApproach || (plan.step() == null && !owner.inReach(mc) && owner.noCloserTicks() >= StuckPolicy.IDLE_CONFIRM_TICKS
			&& plan.safeNow() >= 2 * Footwork.MARGIN)) {
			owner.relaxShield(mc);
			owner.tactic("melee");
			if (!keepApproach) owner.approach(mc);
			return;
		}
		owner.halt();
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		owner.relaxShield(mc);
		if (plan.step() != null) press(mc, plan.step());
		owner.tactic(plan.why());
	}

	/** 兩隻以上近戰怪同時迫近時，用 {@link ShieldGuard#chooseFacing} 挑能同時涵蓋牠們的最佳舉盾朝向。 */
	private Vec3 meleeShieldDir(Minecraft mc, LocalPlayer p) {
		List<ShieldGuard.GuardThreat> close = new ArrayList<>();
		for (Footwork.Foe f : owner.foes(mc)) {
			if (!f.melee() || Threats.bodySlams(f.e())) continue;
			int eta = Footwork.arriveTicks(f, p.position(), p);
			if (eta > Combat.SWING_SAFE) continue;
			Vec3 flat = f.e().position().subtract(p.position()).multiply(1, 0, 1);
			if (flat.lengthSqr() > 1e-4) {
				close.add(ShieldGuard.GuardThreat.of(flat.normalize(), eta, ShieldGuard.SEVERITY_MELEE));
			}
		}
		if (close.size() < 2) return null;
		ShieldGuard.FacingChoice choice = ShieldGuard.chooseFacing(close);
		return choice == null ? null : choice.dir();
	}

	/**
	 * 閃箭：面向站位挑的方向衝刺(側移比倒退快，衝刺 0.28 格/tick)，放下盾；站位說原地就閃得開就停著。
	 * 方向鍵下一 tick 開頭放開。
	 */
	void dodge(Minecraft mc) {
		LocalPlayer p = mc.player;
		owner.halt();
		owner.lowerShield(mc);
		owner.clearWindups();
		owner.tactic("dodge_arrow");
		Vec3 dir = plan.step();
		if (dir == null) {
			Moves.lookAt(p, owner.target().getBoundingBox().getCenter());
			return;
		}
		Moves.lookAt(p, p.getEyePosition().add(dir.scale(4)));
		sprintStepForward(mc);
	}

	/** 按方向鍵往 dir(水平)走：依目前的視角拆成前後、左右。下一 tick 開頭放開。 */
	void press(Minecraft mc, Vec3 dir) {
		LocalPlayer p = mc.player;
		double yaw = Math.toRadians(p.getYRot());
		double forward = dir.x * -Math.sin(yaw) + dir.z * Math.cos(yaw);
		double left = dir.x * Math.cos(yaw) + dir.z * Math.sin(yaw);
		mc.options.keyUp.setDown(forward > 0.38);
		mc.options.keyDown.setDown(forward < -0.38);
		mc.options.keyLeft.setDown(left > 0.38);
		mc.options.keyRight.setDown(left < -0.38);
		if (forward > 0.38 && p.isSprinting()) p.setSprinting(false);
		footUp = forward > 0.38;
		stepKeys = true;
	}

	/**
	 * 邊打邊吃(ARCHITECTURE §2、§5)：血到停手線就停手回血，回到回來線(停手線 + 6)才不吃。吃什麼照 {@link Survival#pickFood}。
	 * 空檔：剛砍中(怪被擊退)、3.5 格內沒有近戰怪，而且沒有箭或火球快到；等了 2 秒還沒有空檔也吃(挨打不會打斷吃東西，一口 32 tick)。
	 * 開始吃之後吃完這一口才回去打。
	 */
	boolean eatInGap(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (eatingFood != null) {
			if (p.isUsingItem() && p.getUseItem().is(eatingFood)) {
				owner.halt();
				releaseMoveKeys(mc);
				UseKey.holdOff(mc);
				return true;
			}
			eatingFood = null;
			eatWaitFrom = agent.tick();
		}
		double stop = SurvivalScan.stopHp(mc, agent);
		resting = Survival.resting(resting, SurvivalScan.hp(p), stop);
		if (!resting) {
			eatWaitFrom = -1;
			return false;
		}
		if (eatWaitFrom < 0) eatWaitFrom = agent.tick();
		Item food = SurvivalScan.pickFood(p, stop);
		if (food == null) return false;
		boolean waited = agent.tick() - eatWaitFrom >= EAT_WAIT_TICKS;
		boolean gap = (agent.tick() - owner.lastHitTick() <= 3
			|| CombatSensing.nearestMelee(mc, agent, owner.target()) > 3.5) && !owner.guard().arrowImminent();
		if (!gap && !waited) return false;
		owner.archery().cancelDraw(mc, "eat");
		owner.lowerShield(mc);
		owner.halt();
		releaseMoveKeys(mc);
		if (!Inv.selectInHand(mc, s -> s.getItem() == food)) return false;
		eatingFood = food;
		UseKey.startEating(mc);
		owner.tactic("eat_in_gap");
		agent.log.log(source, logPrefix + "_eat", Inv.id(food) + " hp=" + Combat.fmt(SurvivalScan.hp(p)) + " stop=" + Combat.fmt(stop)
			+ (gap ? "" : " no_gap"));
		return true;
	}

	/**
	 * 戰鬥中處理腳邊或腳下的火(R79)：
	 * <ul>
	 *   <li>非投射物迫近空檔：可打滅的單格/小撮火直接左鍵打滅，不走開也不中斷自衛。</li>
	 *   <li>投射物迫近中且人站在火裡：不放盾也不交給 Baritone 轉頭，改持盾面向威脅並按方向鍵滑出火格。</li>
	 *   <li>投射物迫近中且火只在旁邊(未燒到自己)：先專心舉盾擋完這波，空檔再打滅。</li>
	 *   <li>成片火或打不到的火：走開一格({@link #stepOutOfFire})。</li>
	 * </ul>
	 */
	boolean handleCombatFire(Minecraft mc, boolean guardActive) {
		LocalPlayer p = mc.player;
		Level level = mc.level;
		BlockPos feet = p.blockPosition();
		boolean inFire = CombatSensing.touchingFireBlock(level, p.getBoundingBox()) || CombatSensing.isFire(level, feet.below());
		boolean imminent = guardActive && owner.guard().arrowImminent();
		if (inFire) {
			if (!imminent) {
				if (HazardScan.allTouchingFiresExtinguishable(mc, agent)) {
					owner.lowerShield(mc);
					owner.halt();
					releaseMoveKeys(mc);
					BlockPos ext = HazardScan.extinguishOne(mc, agent, HazardScan.touchingFires(level, feet), true);
					if (ext != null) {
						agent.log.log(source, "extinguish_fire", Fmt.pos(ext));
						owner.tactic("extinguish_fire");
						return true;
					}
				}
				return stepOutOfFire(mc);
			}
			BlockPos dry = dryAdjacentSpot(level, feet);
			if (dry == null) return false;
			owner.halt();
			Vec3 face = owner.guard().faceAt();
			if (face != null) Moves.lookAt(p, face);
			owner.raiseShield(mc);
			Vec3 dir = Vec3.atBottomCenterOf(dry).subtract(p.position()).multiply(1, 0, 1);
			if (dir.lengthSqr() > 1e-4) press(mc, dir.normalize());
			owner.tactic("shield_step_out_of_fire");
			return true;
		}
		if (!imminent && !CombatArchery.drawingBow(p) && HazardScan.allTouchingFiresExtinguishable(mc, agent)) {
			owner.lowerShield(mc);
			owner.halt();
			releaseMoveKeys(mc);
			BlockPos ext = HazardScan.extinguishOne(mc, agent, HazardScan.touchingFires(level, feet), true);
			if (ext != null) {
				agent.log.log(source, "extinguish_fire", Fmt.pos(ext));
				owner.tactic("extinguish_fire");
				return true;
			}
		}
		return false;
	}

	/** 碰撞箱接觸到火方塊(含跨格邊緣)或腳底是火時，立刻走到旁邊沒火、沒岩漿、站得住的一格，優先離目標遠的方向。 */
	private boolean stepOutOfFire(Minecraft mc) {
		BlockPos best = dryAdjacentSpot(mc.level, mc.player.blockPosition());
		if (best == null) return false;
		owner.tactic("step_out_of_fire");
		owner.goTo(new GoalBlock(best), best);
		return true;
	}

	private BlockPos dryAdjacentSpot(Level level, BlockPos feet) {
		BlockPos best = null;
		double bestScore = -Double.MAX_VALUE;
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockPos c = feet.relative(dir);
			if (CombatSensing.isFire(level, c) || !HazardScan.standable(level, c) || HazardScan.isLava(level.getBlockState(c.below()))) continue;
			double score = Vec3.atCenterOf(c).distanceToSqr(owner.target().position());
			if (score > bestScore) {
				bestScore = score;
				best = c;
			}
		}
		return best;
	}

	/**
	 * 面對高懸頭頂的烈焰使者(R77)：優先進掩體斷視線(逼牠停火下降)，無掩體且位於陡峭錐內時水平拉開至安全格擋距離；
	 * 若火球正迫近，持盾面向來向同時按方向鍵退離正下方，不放盾也不背對火球。
	 */
	boolean positionForHighBlaze(Minecraft mc, List<Blaze> overhead, boolean guardActive) {
		if (overhead.isEmpty()) return false;
		LocalPlayer p = mc.player;
		boolean imminent = guardActive && owner.guard().arrowImminent();
		double maxSafeDist = 0;
		boolean steep = false;
		double cx = 0, cz = 0;
		for (Blaze b : overhead) {
			double dy = b.getY() - p.getY();
			double h = Math.hypot(b.getX() - p.getX(), b.getZ() - p.getZ());
			maxSafeDist = Math.max(maxSafeDist, CombatPolicy.blazeSafeHorizontalDist(dy));
			if (CombatPolicy.isBlazeSteep(h, dy)) steep = true;
			cx += b.getX();
			cz += b.getZ();
		}
		cx /= overhead.size();
		cz /= overhead.size();

		if (!imminent) {
			BlockPos cover = guardActive
				? coverInTime(mc, overhead, owner.guard().impactIn())
				: coverRoute.choose(mc, overhead, agent.tick());
			if (cover != null && !p.blockPosition().equals(cover)) {
				owner.lowerShield(mc);
				owner.archery().cancelDraw(mc, "high_blaze_cover");
				owner.tactic("cover_from_high_blaze");
				owner.goTo(new GoalBlock(cover), cover);
				return true;
			}
		}
		if (!steep) return false;

		if (imminent) {
			Vec3 away = new Vec3(p.getX() - cx, 0, p.getZ() - cz);
			if (away.lengthSqr() < 1e-4) {
				double yaw = Math.toRadians(p.getYRot());
				away = new Vec3(Math.sin(yaw), 0, -Math.cos(yaw));
			} else {
				away = away.normalize();
			}
			Vec3 stepDir = pickWalkableAwayDir(mc.level, p, away);
			owner.halt();
			Vec3 face = owner.guard().faceAt();
			if (face != null) Moves.lookAt(p, face);
			else Moves.lookAt(p, new Vec3(cx, p.getEyeY(), cz));
			owner.raiseShield(mc);
			if (stepDir != null) press(mc, stepDir);
			owner.tactic("shield_back_off_blaze");
			return true;
		}

		owner.lowerShield(mc);
		owner.archery().cancelDraw(mc, "high_blaze_standoff");
		BlockPos[] from = new BlockPos[overhead.size()];
		for (int i = 0; i < overhead.size(); i++) from[i] = overhead.get(i).blockPosition();
		owner.tactic("back_off_high_blaze");
		owner.goTo(new GoalRunAway((int) Math.ceil(maxSafeDist), from), from[0]);
		return true;
	}

	private static Vec3 pickWalkableAwayDir(Level level, LocalPlayer p, Vec3 away) {
		double[] offsets = {0, Math.PI / 4, -Math.PI / 4, Math.PI / 2, -Math.PI / 2};
		for (double angle : offsets) {
			double cos = Math.cos(angle), sin = Math.sin(angle);
			Vec3 dir = new Vec3(away.x * cos - away.z * sin, 0, away.x * sin + away.z * cos).normalize();
			if (Footwork.walkable(level, p, p.position().add(dir.scale(0.8)))) return dir;
		}
		return null;
	}

	/** 在攻擊打到之前走得到的掩體(走路每 tick 約 0.215 格，再留 2 tick)；來不及或沒有回傳 null。 */
	BlockPos coverInTime(Minecraft mc, List<? extends Entity> from, int impactTicks) {
		BlockPos spot = coverRoute.choose(mc, from, agent.tick());
		if (spot == null || mc.player.blockPosition().equals(spot)) return null;
		if (impactTicks == Integer.MAX_VALUE) return spot;
		double ticks = Math.sqrt(mc.player.blockPosition().distSqr(spot)) / 0.215 + 2;
		return ticks <= impactTicks ? spot : null;
	}

	/** 深海守衛瞄準自己時找掩體，尖牙則避開實際會咬到的落點。 */
	boolean dodgeUnblockable(Minecraft mc) {
		LocalPlayer p = mc.player;
		List<LivingEntity> lasers = new ArrayList<>();
		for (Guardian g : Sense.now(mc).around(Guardian.class, Combat.TRIGGER_RANGE, Guardian::isAlive)) {
			if (g.getActiveAttackTarget() == p && p.hasLineOfSight(g)) lasers.add(g);
		}
		if (!lasers.isEmpty()) {
			BlockPos spot = coverRoute.choose(mc, lasers, agent.tick());
			if (spot != null && !p.blockPosition().equals(spot)) {
				owner.lowerShield(mc);
				owner.archery().cancelDraw(mc, "laser");
				owner.tactic("break_laser_los");
				owner.goTo(new GoalBlock(spot), spot);
				return true;
			}
		}
		return dodgeFangs(mc);
	}

	private boolean dodgeFangs(Minecraft mc) {
		LocalPlayer p = mc.player;
		// 尖牙在開始動畫後約 8 tick 咬一次。同步剛到或動畫過半以前都視為有風險。
		AABB body = p.getBoundingBox();
		Vec3 velocity = p.getDeltaMovement().multiply(1, 0, 1);
		List<EvokerFangs> fangs = Sense.now(mc).in(EvokerFangs.class, body.inflate(4), fang -> fang.getAnimationProgress(0f) < 0.5f);
		// 近距離尖牙會在施法者 1.5/2.5 格形成兩圈，生成前先為自己留出空間。
		Evoker caster = fangs.isEmpty() ? Sense.now(mc).in(Evoker.class, body.inflate(3.2), ev -> ev.isAlive() && ev.distanceTo(p) < 3.2 && p.hasLineOfSight(ev) && CombatSensing.evokerSpell(ev) == FANGS)
			.stream().min(Comparator.comparingDouble(p::distanceToSqr)).orElse(null) : null;
		if (caster == null && !CombatSensing.fangsHit(fangs, body.inflate(0.2, 0, 0.2).expandTowards(velocity.scale(3)))) return false;

		Vec3 forward = owner.target().position().subtract(p.position()).multiply(1, 0, 1).normalize();
		Vec3 move = null;
		double best = -Double.MAX_VALUE;
		for (int i = 0; i < 8; i++) {
			double angle = i * Math.PI / 4;
			Vec3 dir = new Vec3(Math.cos(angle), 0, Math.sin(angle));
			Vec3 step = dir.scale(0.85);
			if (!Footwork.walkable(mc.level, p, p.position().add(step.scale(0.5)))
				|| !Footwork.walkable(mc.level, p, p.position().add(step)) || CombatSensing.fangsHit(fangs, body.move(step))) continue;
			double score = (outmatched ? -1 : 1) * dir.dot(forward) + 0.25 * dir.dot(velocity.normalize());
			if (caster != null) score = p.position().add(step).distanceToSqr(caster.position());
			if (score > best) {
				best = score;
				move = dir;
			}
		}
		owner.lowerShield(mc);
		owner.archery().cancelDraw(mc, "fangs");
		owner.halt();
		releaseWaterKeys(mc);
		if (move != null) {
			Moves.lookAt(p, p.getEyePosition().add(move));
			mc.options.keyUp.setDown(true);
			footUp = true;
			stepKeys = true;
			if (p.getFoodData().getFoodLevel() > 6) p.setSprinting(true);
		}
		owner.tactic("dodge_fangs");
		return true;
	}

	/** 引爆比持續追擊、舉盾擋箭或走向原本的掩體更急迫。 */
	void avoidExplosion(Minecraft mc, Creeper creeper) {
		owner.archery().cancelDraw(mc, "creeper_fuse");
		owner.clearWindups();
		releaseMoveKeys(mc);
		LocalPlayer p = mc.player;
		if (owner.hasShield(mc) && creeper.distanceTo(p) < Combat.CREEPER_SHIELD_DIST && creeper.getSwelling(1f) > Combat.CREEPER_SHIELD_SWELL) {
			owner.tactic("creeper_shield");
			owner.halt();
			Moves.lookAt(p, creeper.getBoundingBox().getCenter());
			owner.raiseShield(mc);
		} else {
			owner.lowerShield(mc);
			if (!"creeper_run".equals(owner.currentTactic())) {
				owner.halt();
				owner.resetPathThrottle();
			}
			owner.tactic("creeper_run");
			// 跑出爆炸範圍(ARCHITECTURE §4.2：威力 × 2，苦力怕 6、充能 12)再多 2 格
			owner.flee(creeper, (int) Math.ceil(CombatSensing.explosionRange(creeper)) + 2);
		}
	}

	/**
	 * 埋伏：打得贏但追不近(骷髏邊退邊射)。躲到擋住射手的位置等牠繞過來，走進攻擊距離就砍；
	 * 找不到(或走不到)掩體就重新算「走不近」，再往前推。不是脫身，不會一直跑。
	 */
	void ambush(Minecraft mc) {
		ambushing = true;
		if (owner.strike(mc)) {
			owner.tactic("hit_from_cover");
			return;
		}
		if (owner.blocked() != null) return;
		List<LivingEntity> seeing = CombatSensing.archersSeeingMe(mc, agent, owner.target());
		if (!seeing.isEmpty()) {
			BlockPos spot = coverRoute.choose(mc, seeing, agent.tick());
			if (spot == null) {
				// 附近沒有走得到的掩體可以埋伏：重新往前推
				ambushing = false;
				owner.resetApproachProgress(mc);
				return;
			}
			if (!mc.player.blockPosition().equals(spot)) {
				owner.lowerShield(mc);
				owner.tactic("ambush_from_cover");
				owner.goTo(new GoalBlock(spot), spot);
				return;
			}
		}
		// 躲好了：停下來等牠繞過來(箭飛來時 ShieldGuard 會先擋)
		owner.halt();
		owner.tactic("ambush_from_cover");
	}

	void startEscape(String tactic) {
		if (outmatched) return;
		outmatched = true;
		ambushing = false;
		escapeTactic = tactic;
		unseenTicks = 0;
		coverRoute.clear();
		agent.danger.setIgnoredEntity(-1);
	}

	/**
	 * 脫身(R7、S9.1b)：射手看得到自己時，先躲到擋住所有射手、而且離射手比現在更遠的位置(不會往回躲)；
	 * 沒有射手看得到(或找不到/走不到掩體)就往遠離整群怪的方向跑。遠程目標繞過來走進攻擊距離時照樣砍。
	 */
	void escape(Minecraft mc) {
		LocalPlayer p = mc.player;
		LivingEntity target = owner.target();
		List<LivingEntity> seeing = CombatSensing.archersSeeingMe(mc, agent, target);
		unseenTicks = seeing.isEmpty() && !CombatSensing.anyThreatSees(mc, agent, target) ? unseenTicks + 1 : 0;
		if (!CombatSensing.hardDifficulty(p) && !p.isEyeInFluid(FluidTags.WATER) && owner.targetKind(mc, false) == ThreatKind.RANGED) {
			if (owner.strike(mc)) {
				owner.tactic("hit_from_cover");
				return;
			}
			if (owner.blocked() != null) return;
		}
		owner.lowerShield(mc);
		double meleeDist = CombatSensing.nearestMelee(mc, agent, target);
		if (!seeing.isEmpty() && meleeDist > Survival.MELEE_RANGE) {
			BlockPos spot = coverRoute.choose(mc, seeing, agent.tick());
			if (spot != null && CombatPolicy.shouldUseEscapeCover(meleeDist, CombatSensing.nearestThreatTo(mc, agent, target, spot),
				Survival.MELEE_RANGE, ESCAPE_COVER_MIN_DIST)) {
				owner.tactic("hide_from_" + Combat.id(seeing.getFirst()));
				if (!p.blockPosition().equals(spot)) owner.goTo(new GoalBlock(spot), spot);
				else owner.halt();
				return;
			}
		}
		owner.tactic(escapeTactic);
		fleeAll(mc, CombatSensing.hardDifficulty(p) ? 24 : Combat.TRIGGER_RANGE + 6);
	}

	/** 往遠離 24 格內所有威脅的方向跑(節流重規劃：4 格內有怪半秒一次、否則 1.5 秒一次)。 */
	private void fleeAll(Minecraft mc, double distance) {
		long now = agent.tick();
		LivingEntity target = owner.target();
		int interval = CombatSensing.nearestThreat(mc, agent, target, 4) <= 4 ? 10 : 30;
		if (now - lastFleeAllTick < interval && Bari.busy()) return;
		List<BlockPos> from = new ArrayList<>();
		for (Entity e : CombatSensing.threats(mc, agent, target, 24)) from.add(e.blockPosition());
		if (from.isEmpty()) from.add(target.blockPosition());
		lastFleeAllTick = now;
		releaseWaterKeys(mc);
		owner.forcePath(new GoalRunAway(distance, from.toArray(new BlockPos[0])), from.getFirst(), now);
	}
}
