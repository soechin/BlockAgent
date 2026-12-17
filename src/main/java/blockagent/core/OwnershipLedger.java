package blockagent.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Map;

/**
 * 所有權帳本：只記錄自己放的方塊。以(維度, 位置)為鍵，維度是
 * {@code minecraft:overworld} 這種 id，位置用 BlockPos.asLong 相同的打包方式。
 * 不依賴 Minecraft，方便單元測試。
 */
public final class OwnershipLedger {
	/** 放置後要在幾個 tick 內收到伺服器的方塊更新才算數。 */
	public static final int CONFIRM_TICKS = 100;
	/** 舊版帳本(沒有分維度)的方塊都算在主世界。 */
	public static final String OVERWORLD = "minecraft:overworld";

	private record Owned(String blockId, boolean pathScaffold) {
	}

	private record Pending(String blockId, long tick, boolean pathScaffold) {
	}

	private final Map<String, Map<Long, Owned>> ownedBlocks = new HashMap<>();
	private final Map<String, Map<Long, Pending>> pendingPlacements = new HashMap<>();
	private boolean dirty;

	public static long pack(int x, int y, int z) {
		return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFFL);
	}

	public static int unpackX(long p) {
		return (int) (p >> 38);
	}

	public static int unpackY(long p) {
		return (int) (p << 52 >> 52);
	}

	public static int unpackZ(long p) {
		return (int) (p << 26 >> 38);
	}

	private Map<Long, Owned> owned(String dim) {
		return ownedBlocks.computeIfAbsent(dim, d -> new HashMap<>());
	}

	private Map<Long, Pending> pending(String dim) {
		return pendingPlacements.computeIfAbsent(dim, d -> new HashMap<>());
	}

	// ---- 方塊 ----

	public synchronized boolean isOwned(String dim, long pos) {
		Map<Long, Owned> m = ownedBlocks.get(dim);
		return m != null && m.containsKey(pos);
	}

	public synchronized String ownedBlockId(String dim, long pos) {
		Map<Long, Owned> m = ownedBlocks.get(dim);
		Owned o = m == null ? null : m.get(pos);
		return o == null ? null : o.blockId();
	}

	/** 此格是否為尋路墊腳放置的方塊(尋路遇阻時仍可拆掉，正式建造方塊則禁拆)。 */
	public synchronized boolean isPathScaffold(String dim, long pos) {
		Map<Long, Owned> m = ownedBlocks.get(dim);
		Owned o = m == null ? null : m.get(pos);
		return o != null && o.pathScaffold();
	}

	private synchronized Pending activePending(String dim, long pos, long tick) {
		Map<Long, Pending> m = pendingPlacements.get(dim);
		if (m == null) return null;
		Pending p = m.get(pos);
		return p != null && withinConfirmationWindow(p.tick(), tick) ? p : null;
	}

	/** 本客戶端剛送出放置、尚未逾期的等待確認格(供拆鷹架暫時保留，避免確認未回就移出名單)。 */
	public boolean hasPendingPlacement(String dim, long pos, long tick) {
		return activePending(dim, pos, tick) != null;
	}

	/** 本客戶端剛送出放置、尚未逾期的同種方塊(供 canPlaceInto 避免墊腳競態誤報，不放寬 canBreak)。 */
	public boolean isPendingSelf(String dim, long pos, String blockId, long tick) {
		Pending p = activePending(dim, pos, tick);
		return p != null && p.blockId().equals(blockId);
	}

	/** 本客戶端剛送出正式放置、尚未確認進帳本的同種方塊(防止確認前就被尋路拆掉)。 */
	public boolean isPendingFormal(String dim, long pos, String blockId, long tick) {
		Pending p = activePending(dim, pos, tick);
		return p != null && !p.pathScaffold() && p.blockId().equals(blockId);
	}

	public static boolean withinConfirmationWindow(long sent, long received) {
		return received >= sent && received - sent <= CONFIRM_TICKS;
	}

	/** 本客戶端送出正式放置動作時呼叫。 */
	public void expectPlacement(String dim, long pos, String blockId, long tick) {
		expectPlacement(dim, pos, blockId, tick, false);
	}

	/** 本客戶端送出放置動作時呼叫；{@code pathScaffold} 標記此格是否為尋路順手墊腳。 */
	public synchronized void expectPlacement(String dim, long pos, String blockId, long tick, boolean pathScaffold) {
		pending(dim).put(pos, new Pending(blockId, tick, pathScaffold));
	}

	/**
	 * 收到伺服器的方塊更新時呼叫。
	 *
	 * @return 此更新確認了一筆尚未逾期的自有放置
	 * @param causedBySelf 這次變化是不是自己造成的(自己挖掉、自己放置)
	 */
	public synchronized boolean onBlockUpdate(String dim, long pos, String newBlockId, boolean isAir, long tick, boolean causedBySelf) {
		Map<Long, Pending> pend = pending(dim);
		Map<Long, Owned> own = owned(dim);
		Pending p = pend.remove(pos);
		if (p != null && !isAir && withinConfirmationWindow(p.tick(), tick) && p.blockId().equals(newBlockId)) {
			own.put(pos, new Owned(newBlockId, p.pathScaffold()));
			dirty = true;
			return true;
		}
		Owned owned = own.get(pos);
		if (owned == null || owned.blockId().equals(newBlockId)) {
			// 作物長大、熔爐點火、門開關：方塊 id 不變，保留
			return false;
		}
		if (p != null || isAir || !causedBySelf) {
			// 被挖掉或被別人換掉：不再是自己的
			own.remove(pos);
		} else {
			// 自己把自己的方塊變成別的(例如剝掉樹皮)：仍是自己的，保留原來源分類
			own.put(pos, new Owned(newBlockId, owned.pathScaffold()));
		}
		dirty = true;
		return false;
	}

	/**
	 * 自己留下的尋路墊腳改記成正式放置(開路留作路面、藍圖裡已和設計相符的格子)：之後尋路與施工都把它當自己正式蓋的，不再順手拆掉。
	 *
	 * @return 這一格原本是記著的尋路墊腳
	 */
	public synchronized boolean keepAsFormal(String dim, long pos) {
		Map<Long, Owned> m = ownedBlocks.get(dim);
		Owned o = m == null ? null : m.get(pos);
		if (o == null || !o.pathScaffold()) return false;
		m.put(pos, new Owned(o.blockId(), false));
		dirty = true;
		return true;
	}

	/** 自己挖掉自己的方塊。 */
	public synchronized void onSelfBroke(String dim, long pos) {
		var pending = pendingPlacements.get(dim);
		if (pending != null) pending.remove(pos);
		Map<Long, Owned> m = ownedBlocks.get(dim);
		if (m != null && m.remove(pos) != null) dirty = true;
	}

	public synchronized void expireTick(long tick) {
		for (var m : pendingPlacements.values()) m.values().removeIf(p -> tick - p.tick() > CONFIRM_TICKS);
	}

	/** 換世界時清掉只在這次連線有效的資料。 */
	public synchronized void clearTransient() {
		pendingPlacements.clear();
	}

	/** 清空所有已記錄的自有方塊與待確認放置(重設場地時使用)。 */
	public synchronized void clearAll() {
		ownedBlocks.clear();
		pendingPlacements.clear();
		dirty = true;
	}

	public synchronized int ownedBlockCount() {
		int n = 0;
		for (var m : ownedBlocks.values()) n += m.size();
		return n;
	}

	// ---- 存檔 ----

	public synchronized boolean takeDirty() {
		boolean d = dirty;
		dirty = false;
		return d;
	}

	/**
	 * {@code {"dims": {"minecraft:overworld": [[x, y, z, "minecraft:oak_planks"], [x, y, z, "minecraft:dirt", true], ...], ...}}}
	 * 第五欄僅在為尋路墊腳({@code true})時寫出。
	 */
	public synchronized JsonObject toJson() {
		JsonObject o = new JsonObject();
		JsonObject dims = new JsonObject();
		for (var d : ownedBlocks.entrySet()) {
			if (d.getValue().isEmpty()) continue;
			JsonArray blocks = new JsonArray();
			for (var e : d.getValue().entrySet()) {
				JsonArray a = new JsonArray();
				a.add(unpackX(e.getKey()));
				a.add(unpackY(e.getKey()));
				a.add(unpackZ(e.getKey()));
				a.add(e.getValue().blockId());
				if (e.getValue().pathScaffold()) a.add(true);
				blocks.add(a);
			}
			dims.add(d.getKey(), blocks);
		}
		o.add("dims", dims);
		return o;
	}

	/** 也讀舊版的 {@code {"blocks": [...]}}：當時沒有分維度，一律算主世界；未帶第 5 欄的舊資料一律視為正式放置。 */
	public synchronized void loadJson(JsonObject o) {
		ownedBlocks.clear();
		if (o == null) return;
		if (o.has("blocks")) readBlocks(OVERWORLD, o.getAsJsonArray("blocks"));
		if (o.has("dims")) {
			for (var d : o.getAsJsonObject("dims").entrySet()) readBlocks(d.getKey(), d.getValue().getAsJsonArray());
		}
	}

	private void readBlocks(String dim, JsonArray blocks) {
		Map<Long, Owned> m = owned(dim);
		for (JsonElement el : blocks) {
			JsonArray a = el.getAsJsonArray();
			boolean pathScaffold = a.size() > 4 && a.get(4).getAsBoolean();
			m.put(pack(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt()), new Owned(a.get(3).getAsString(), pathScaffold));
		}
	}
}
