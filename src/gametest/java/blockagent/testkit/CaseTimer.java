package blockagent.testkit;

import net.minecraft.server.MinecraftServer;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * 一個情境各段花了多少真實時間，印成一行 {@code [time]} 給 log 分析用。
 * 情境本體另外數伺服器 tick，算出實際跑到的 tick 速度：明顯低於 -PtestTickRate 時，
 * 時間花在不隨加速變快的地方(真實時間的等待、算路、MCP 來回)。
 */
final class CaseTimer {
	enum Part {
		/** 取得或建立世界。 */
		WORLD,
		/** 場地設定。 */
		SETUP,
		/** 開始前把上一個情境留下的狀態恢復到場地設定完的樣子。 */
		CLOSE,
		/** 情境本體。 */
		BODY,
		/** 通過後的收拾，或失敗後淘汰世界。 */
		AFTER
	}

	private static final double NANOS_PER_SECOND = 1e9;

	private final Map<Part, Long> nanos = new EnumMap<>(Part.class);
	private long mark = System.nanoTime();
	private boolean inBody;
	private boolean bodyDone;
	private long bodyStartTick = -1;
	private long bodyTicks = -1;

	/** 從上一個分段點到現在的時間記到 {@code part}。 */
	void lap(Part part) {
		long now = System.nanoTime();
		nanos.merge(part, now - mark, Long::sum);
		mark = now;
	}

	void startBody(TestKit k) {
		mark = System.nanoTime();
		bodyStartTick = serverTick(k);
		inBody = true;
	}

	void endBody(TestKit k) {
		if (!inBody) return;
		inBody = false;
		bodyDone = true;
		lap(Part.BODY);
		long end = serverTick(k);
		if (bodyStartTick >= 0 && end >= bodyStartTick) bodyTicks = end - bodyStartTick;
	}

	/** 失敗時收掉目前這一段：本體之前算場地設定，本體裡算本體，本體之後算收拾。 */
	void stop(TestKit k) {
		if (inBody) endBody(k);
		else lap(bodyDone ? Part.AFTER : Part.SETUP);
	}

	String report(String tag) {
		StringBuilder sb = new StringBuilder("[time] ").append(tag);
		for (var e : nanos.entrySet()) {
			sb.append(' ').append(e.getKey().name().toLowerCase(Locale.ROOT)).append('=').append(seconds(e.getValue())).append('s');
		}
		Long body = nanos.get(Part.BODY);
		if (bodyTicks >= 0 && body != null && body > 0) {
			sb.append(" ticks=").append(bodyTicks)
				.append(" rate=").append(Math.round(bodyTicks * NANOS_PER_SECOND / body)).append("/s");
		}
		return sb.toString();
	}

	private static String seconds(long n) {
		return String.format(Locale.ROOT, "%.1f", n / NANOS_PER_SECOND);
	}

	private static long serverTick(TestKit k) {
		if (k == null) return -1;
		try {
			return k.server.computeOnServer(MinecraftServer::getTickCount);
		} catch (RuntimeException e) {
			return -1;
		}
	}
}
