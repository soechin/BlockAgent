package blockagent.game.combat;

import blockagent.game.scan.Sense;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.monster.Blaze;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 記住每隻烈焰使者什麼時候開始冒火(docs/SPEC.md S9.1b)。原版 26.3 的節奏：冒火蓄力 60 tick，
 * 之後第 60、66、72 tick 各射一發小火球，第 78 tick 熄火，休息 100 tick 再重來。
 * 盾要舉 5 tick 才生效，所以從第 {@link #GUARD_FROM} tick 舉到熄火；其他時間照常攻擊。
 * 牠中途看不到人時倒數照走、但要等看得到才射，所以火球可能比第 60 tick 晚：第 {@link #GUARD_FROM} tick 之後只要還在冒火
 * 就當成隨時會射。看到時牠已經在冒火(不知道何時開始)也當成隨時會射，舉盾到熄火。只在 client thread 使用。
 */
public final class BlazeWatch {
	static final int FIRST_SHOT = 60;
	static final int LAST_SHOT = 72;
	/** 第一發前 8 tick 舉盾：5 tick 生效，加上伺服器同步的延遲。 */
	static final int GUARD_FROM = FIRST_SHOT - 8;
	static final double RANGE = 48;
	private static final long UNKNOWN = Long.MIN_VALUE;

	private final Map<Integer, Long> chargeStart = new HashMap<>();
	private final Set<Integer> seenCalm = new HashSet<>();

	public void tick(Minecraft mc, long now) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) {
			clear();
			return;
		}
		Set<Integer> present = new HashSet<>();
		for (Blaze b : Sense.now(mc).around(Blaze.class, RANGE, Blaze::isAlive)) {
			int id = b.getId();
			present.add(id);
			if (b.isOnFire()) {
				if (!chargeStart.containsKey(id)) chargeStart.put(id, seenCalm.contains(id) ? now : UNKNOWN);
			} else {
				chargeStart.remove(id);
				seenCalm.add(id);
			}
		}
		chargeStart.keySet().retainAll(present);
		seenCalm.retainAll(present);
	}

	public void clear() {
		chargeStart.clear();
		seenCalm.clear();
	}

	/** 現在要不要對這隻舉盾：快射了、正在射，或看到時已經在冒火。 */
	public boolean shouldGuard(Blaze b, long now) {
		Long start = chargeStart.get(b.getId());
		if (start == null) return false;
		if (start == UNKNOWN) return true;
		return now - start >= GUARD_FROM;
	}

	/** 下一發還要幾 tick；沒在冒火回傳 -1，不知道何時開始回傳 0。 */
	public int nextShotIn(Blaze b, long now) {
		Long start = chargeStart.get(b.getId());
		if (start == null) return -1;
		if (start == UNKNOWN) return 0;
		long t = now - start;
		for (int shot = FIRST_SHOT; shot <= LAST_SHOT; shot += 6) {
			if (t <= shot + 1) return (int) Math.max(0, shot - t);
		}
		// 過了預定的最後一發還在冒火：牠剛才看不到人、延後了，隨時會射
		return 0;
	}
}
