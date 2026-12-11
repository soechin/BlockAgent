package blockagent.game.reflex;

import blockagent.core.combat.Posture;
import blockagent.game.act.Occupancy;
import blockagent.game.scan.SurvivalScan;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.effect.MobEffects;

/**
 * 受威脅時的控制器：每 tick 用 {@link Posture} 決定一次態勢，撤退、自衛、進食三個反射是「退、打、恢復」各自的做法，
 * 何時輪到誰只在這裡決定。對外仍是三個反射(名稱、開關、事件都不變)。
 */
final class ThreatResponse {
	/** 進食距離：這麼近有怪就不吃(SPEC §8 反射表)。 */
	private static final double EAT_CLEAR_RANGE = 8;
	/** 一口食物吃到一半，這麼近有怪就不等它吃完(近戰怪打得到的距離)。 */
	private static final double BITE_YIELD_RANGE = 3;

	private final Occupancy busy;
	private final BooleanSupplier taskEatsByItself;
	private final LongSupplier clock;
	private final RetreatReflex retreat;
	private final DefenseReflex defense;
	private final EatReflex eat;
	private final Predicate<Reflexes.Kind> enabled;
	private Posture.Stance stance;

	ThreatResponse(RetreatReflex retreat, DefenseReflex defense, EatReflex eat, Predicate<Reflexes.Kind> enabled, Occupancy busy,
		BooleanSupplier taskEatsByItself, LongSupplier clock) {
		this.busy = busy;
		this.taskEatsByItself = taskEatsByItself;
		this.clock = clock;
		this.retreat = retreat;
		this.defense = defense;
		this.eat = eat;
		this.enabled = enabled;
	}

	static boolean decides(Reflexes.Kind kind) {
		return kind == Reflexes.Kind.RETREAT || kind == Reflexes.Kind.SELF_DEFENSE || kind == Reflexes.Kind.EAT;
	}

	/** 新的一個 tick：態勢重新判斷。 */
	void newTick() {
		stance = null;
	}

	/** 這個 tick 的態勢輪到 {@code kind} 接手就回傳原因，否則 null。 */
	String trigger(Minecraft mc, Reflexes.Kind kind) {
		if (stance == null) stance = Posture.of(facts(mc));
		return switch (kind) {
			case RETREAT -> stance == Posture.Stance.RETREAT ? retreat.why(mc) : null;
			case SELF_DEFENSE -> stance == Posture.Stance.FIGHT ? defense.why() : null;
			case EAT -> stance == Posture.Stance.RECOVER ? eat.why(mc) : null;
			default -> throw new IllegalArgumentException(kind.id() + " is not a threat response");
		};
	}

	private Posture.Facts facts(Minecraft mc) {
		LocalPlayer p = mc.player;
		double stop = SurvivalScan.stopHp(mc);
		return new Posture.Facts() {
			@Override
			public double hp() {
				return SurvivalScan.hp(p);
			}

			@Override
			public double stopHp() {
				return stop;
			}

			@Override
			public boolean threatened() {
				return retreat.threatened(mc);
			}

			@Override
			public boolean cannotOutrun() {
				return SurvivalScan.cannotOutrun(mc);
			}

			@Override
			public boolean retreatUnavailable() {
				return !enabled.test(Reflexes.Kind.RETREAT) || retreat.gaveUp();
			}

			@Override
			public boolean busy() {
				Occupancy.Grip grip = busy.held(clock.getAsLong());
				if (grip == null) return false;
				return grip == Occupancy.Grip.FIRM || Reflexes.hostiles(mc, BITE_YIELD_RANGE).isEmpty();
			}

			@Override
			public boolean threatToFight() {
				return enabled.test(Reflexes.Kind.SELF_DEFENSE) && defense.hasThreat(mc);
			}

			@Override
			public boolean hostileClose() {
				return !Reflexes.hostiles(mc, EAT_CLEAR_RANGE).isEmpty();
			}

			@Override
			public int food() {
				return p.getFoodData().getFoodLevel();
			}

			@Override
			public boolean poisoned() {
				return p.hasEffect(MobEffects.POISON);
			}

			@Override
			public boolean hasFood() {
				return SurvivalScan.pickFood(p, stop) != null;
			}

			@Override
			public boolean taskEatsByItself() {
				return taskEatsByItself.getAsBoolean();
			}

			@Override
			public boolean usingItem() {
				return p.isUsingItem();
			}
		};
	}
}
