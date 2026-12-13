package blockagent.game.tasks;

import net.minecraft.world.Difficulty;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageSources;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.food.FoodData;

import static blockagent.game.tasks.Blank.get;
import static blockagent.game.tasks.Blank.set;

/**
 * {@link FakeClient} 的玩家血量：伺服器判定玩家受傷、自然回血與飢餓消耗，結果同一 tick 同步到客戶端。依據都是 javap 26.3：
 * <ul>
 * <li>受傷照 {@code Player.hurtServer} 再 {@code LivingEntity.hurtServer} 的順序：傷害來源會隨難度縮放的
 *     ({@code DamageSource.scalesWithDifficulty}，生物造成的)和平 0、簡單 {@code min(傷害 / 2 + 1, 傷害)}、困難 × 1.5；
 *     接著伺服器上舉著的盾擋掉它擋得住的部分({@link FakeShooting#blocked})；再看受傷冷卻({@code damageCooldownTime})：
 *     還剩 10 tick 以上時只有比上一下({@code lastHurt})重的才扣血，而且只扣多出來的部分；否則記下這一下、冷卻設成 20 tick
 *     (完全被盾擋下的也一樣，記下的是 0)。冷卻每 tick 減一({@code ServerPlayer.tick})。</li>
 * <li>扣血({@code Player.actuallyHurt})：傷害不是 0 就加上來源的飢餓消耗({@code DamageSource.getFoodExhaustion})。</li>
 * <li>摔落：落地時照 {@code LivingEntity.calculateFallDamage}(安全高度 3 格，倍率 1)算傷害，來源是 {@code DamageSources.fall}。</li>
 * <li>自然回血與飢餓照 {@code FoodData.tick}(遊戲規則 {@code naturalRegeneration} 開著)：消耗滿 4 先扣飽和度、沒有飽和度才扣飢餓值；
 *     飢餓值 20 而且還有飽和度時每 10 tick 回 {@code min(飽和度, 6) / 6} 點、消耗加上同樣的量；飢餓值 18 以上時每 80 tick 回 1 點、
 *     消耗加 6；飢餓值 0 時每 80 tick 餓 1 點(一般難度餓到剩 1 點為止)。</li>
 * <li>活動的消耗({@code ServerPlayer.checkMovementStatistics}、{@code jumpFromGround}、{@code Player.attack})：在地上衝刺每公尺 0.1
 *     (以公分四捨五入)、跳躍 0.05(衝刺中 0.2)、攻擊 0.1；走路與潛行是 0。</li>
 * </ul>
 * 沒有的：護甲、附魔與藥水效果的減傷，吸收心，圖騰，傷害造成的擊退(玩家被打不會被推開)，受傷冷卻期間被擋掉的箭彈開
 * (這裡箭一律消失)，導航帶著走時的衝刺消耗(導航走路不經過按鍵)。
 */
final class FakeHealth {
	/** 受傷冷卻還剩超過這麼多 tick 時，新的一下只扣比上一下重的部分({@code LivingEntity.hurtServer} 的 10.0F)。 */
	private static final int COOLDOWN_PARTIAL = 10;
	/** 受傷後的冷卻({@code LivingEntity.hurtServer} 的 20)。 */
	private static final int COOLDOWN_TICKS = 20;
	/** 受傷的動畫長度({@code hurtDuration} 與 {@code hurtTime} 的 10)。 */
	private static final int HURT_ANIMATION = 10;
	/** 摔落傷害的倍率({@code Entity.checkFallDamage} 呼叫 {@code causeFallDamage(fallDistance, 1.0F, …)})。 */
	private static final float FALL_MULTIPLIER = 1;
	/** 消耗滿這麼多扣一格飽和度或飢餓值({@code FoodData.tick} 的 4.0F)。 */
	private static final float EXHAUSTION_STEP = 4;
	/** 飽和回血的間隔與飢餓值門檻、一般回血的間隔與門檻({@code FoodData.tick})。 */
	private static final int SATURATED_TICKS = 10, SATURATED_FOOD = 20, REGEN_TICKS = 80, REGEN_FOOD = 18;
	/** 飽和回血每次最多用掉的飽和度({@code FoodData.tick} 的 6.0F)，一般回血每次的消耗。 */
	private static final float SATURATED_MAX = 6, REGEN_EXHAUSTION = 6;
	/** 衝刺每公分、跳躍、衝刺跳躍與攻擊的消耗(javap 26.3 {@code ServerPlayer.checkMovementStatistics} 的 0.1 × 0.01、{@code jumpFromGround} 的 0.05 與 0.2、{@code Player.attack} 的 0.1)。 */
	static final float SPRINT_PER_CM = 0.1f * 0.01f, JUMP = 0.05f, SPRINT_JUMP = 0.2f, ATTACK = 0.1f;

	private final FakeClient c;
	final DamageSources sources = new DamageSources(blockagent.Vanilla.registries());
	final FoodData food = new FoodData();
	private int cooldown;
	private float lastHurt;
	private int foodTimer;

	FakeHealth(FakeClient c) {
		this.c = c;
	}

	/**
	 * 伺服器判定玩家被 {@code source} 打中 {@code amount} 點(難度縮放前)：照類別註解的順序算出扣多少血，客戶端同一 tick 看到。
	 * {@link FakeClient#hits} 記成 {@code t<tick> <who> hits <扣的血>}，完全被盾擋下記成 {@code t<tick> <who> blocked}，
	 * 被受傷冷卻吃掉的不記。
	 */
	void hurt(DamageSource source, String who, float amount) {
		if (c.player.getHealth() <= 0) return;
		if (source.scalesWithDifficulty()) amount = scale(c.level.getDifficulty(), amount);
		if (amount == 0) return;
		float blocked = c.shooting.blocked(source, amount);
		amount -= blocked;
		if (cooldown > COOLDOWN_PARTIAL) {
			if (amount <= lastHurt) return;
			float extra = amount - lastHurt;
			lastHurt = amount;
			damage(source, who, extra);
			return;
		}
		lastHurt = amount;
		cooldown = COOLDOWN_TICKS;
		if (blocked > 0 && amount <= 0) {
			c.hits.add("t" + c.harness.tick + " " + who + " blocked");
			return;
		}
		damage(source, who, amount);
	}

	/** {@code Player.hurtServer} 的難度縮放。 */
	private static float scale(Difficulty difficulty, float amount) {
		return switch (difficulty) {
			case PEACEFUL -> 0;
			case EASY -> Math.min(amount / 2 + 1, amount);
			case HARD -> amount * 3 / 2;
			default -> amount;
		};
	}

	private void damage(DamageSource source, String who, float amount) {
		if (amount <= 0) return;
		FakePlayer player = (FakePlayer) c.player;
		food.addExhaustion(source.getFoodExhaustion());
		player.health = Math.max(0, player.health - amount);
		// 客戶端的受傷動畫跟著伺服器的受傷事件(被盾擋下時送的是格擋事件，沒有動畫)
		player.hurtTime = HURT_ANIMATION;
		player.hurtDuration = HURT_ANIMATION;
		set(LivingEntity.class, player, "lastDamageSource", source);
		set(LivingEntity.class, player, "lastDamageStamp", c.level.getGameTime());
		c.hits.add("t" + c.harness.tick + " " + who + " hits " + amount);
	}

	/** 玩家落地時摔了 {@code fallDistance} 格：照原版算傷害，有的話照一般的受傷流程扣血。 */
	void fell(double fallDistance) {
		int damage = (int) Blank.call(LivingEntity.class, c.player, "calculateFallDamage", new Class<?>[]{double.class, float.class}, fallDistance, FALL_MULTIPLIER);
		if (damage > 0) hurt(sources.fall(), "fall", damage);
	}

	/** 伺服器上的玩家這一 tick：受傷冷卻減一，照 {@code FoodData.tick} 消耗、回血或挨餓。 */
	void tick() {
		if (cooldown > 0) cooldown--;
		FakePlayer player = (FakePlayer) c.player;
		float exhaustion = (float) get(FoodData.class, food, "exhaustionLevel");
		if (exhaustion > EXHAUSTION_STEP) {
			set(FoodData.class, food, "exhaustionLevel", exhaustion - EXHAUSTION_STEP);
			if (food.getSaturationLevel() > 0) food.setSaturation(Math.max(food.getSaturationLevel() - 1, 0));
			else if (c.level.getDifficulty() != Difficulty.PEACEFUL) food.setFoodLevel(Math.max(food.getFoodLevel() - 1, 0));
		}
		float max = player.getMaxHealth();
		boolean hurt = player.health > 0 && player.health < max;
		if (food.getSaturationLevel() > 0 && hurt && food.getFoodLevel() >= SATURATED_FOOD) {
			if (++foodTimer >= SATURATED_TICKS) {
				float used = Math.min(food.getSaturationLevel(), SATURATED_MAX);
				player.health = Math.min(max, player.health + used / SATURATED_MAX);
				food.addExhaustion(used);
				foodTimer = 0;
			}
		} else if (food.getFoodLevel() >= REGEN_FOOD && hurt) {
			if (++foodTimer >= REGEN_TICKS) {
				player.health = Math.min(max, player.health + 1);
				food.addExhaustion(REGEN_EXHAUSTION);
				foodTimer = 0;
			}
		} else if (food.getFoodLevel() <= 0) {
			if (++foodTimer >= REGEN_TICKS) {
				Difficulty difficulty = c.level.getDifficulty();
				if (player.health > 10 || difficulty == Difficulty.HARD || player.health > 1 && difficulty == Difficulty.NORMAL) {
					hurt(sources.starve(), "starve", 1);
				}
				foodTimer = 0;
			}
		} else {
			foodTimer = 0;
		}
	}
}
