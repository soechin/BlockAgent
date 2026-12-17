package blockagent.testkit;

import java.util.Locale;
import java.util.Set;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;

/**
 * 伺服器把玩家傳送到某處、開始等客戶端確認時(mixin.TeleportRecorder 呼叫)，寫一行 {@code [server-teleport]} 進測試 log。
 * 等確認的期間伺服器不處理右鍵方塊({@link SkippedUses} 的 {@code awaiting_teleport=true})，這一行看是誰拉的：
 * {@code caller} 是呼叫堆疊裡 {@code teleport} 之外的前幾層。26.3 的 {@code ServerGamePacketListenerImpl} 裡(javap 行號)：
 * {@code handlePlayerPositionChange:1216} 睡覺中移動、{@code :1235} moved too quickly(會寫 log)、
 * {@code :1276} moved wrongly(會寫 log)或移動後撞進原本沒碰到的方塊(不寫 log)；{@code updateAwaitingTeleport} 是一直沒確認時重送；
 * 其他是指令等外部呼叫。log 裡的 {@code [case]} 行分開各情境。
 */
public final class ServerTeleports {
	/** 印幾層呼叫者：夠看到 handlePlayerPositionChange 或指令的進入點，設計取捨。 */
	private static final int CALLER_FRAMES = 4;

	private ServerTeleports() {
	}

	/** 寫下這次傳送：玩家原本在哪、要拉到哪、之前是不是已經在等確認、是誰呼叫的。 */
	public static void record(ServerPlayer player, PositionMoveRotation to, Set<Relative> relatives, boolean wasAwaiting) {
		Vec3 from = player.position(), target = to.position();
		StringBuilder caller = new StringBuilder();
		int shown = 0;
		for (StackTraceElement f : Thread.currentThread().getStackTrace()) {
			String m = f.getMethodName();
			if (f.getClassName().equals(Thread.class.getName()) || f.getClassName().equals(ServerTeleports.class.getName()) || m.startsWith("handler$")
				|| m.contains("blockagent$") || (m.equals("teleport") && f.getClassName().endsWith("ServerGamePacketListenerImpl"))) continue;
			if (shown++ > 0) caller.append('<');
			String cls = f.getClassName();
			caller.append(cls.substring(cls.lastIndexOf('.') + 1)).append('.').append(m).append(':').append(f.getLineNumber());
			if (shown == CALLER_FRAMES) break;
		}
		System.out.println(String.format(Locale.ROOT, "[server-teleport] tick=%d thread=%s from=%.2f,%.2f,%.2f to=%.2f,%.2f,%.2f relative=%s was_awaiting=%b caller=%s",
			player.level().getServer().getTickCount(), Thread.currentThread().getName(), from.x, from.y, from.z, target.x, target.y, target.z,
			relatives.isEmpty() ? "none" : relatives, wasAwaiting, caller));
	}
}
