package blockagent.core.nav;

import java.util.List;

/**
 * 開路時身上的填料夠不夠這一段：開路的搜尋當作填料夠用來選路(缺料不進價錢，回去拿只走一次，繞路卻每趟都付)，
 * 採用路線前才照身上有的填料核對，不夠就停在要放方塊的那一串動作之前(岸上、缺口這一側，或上一段鋪好的路上)。
 *
 * @param cut     路線要截在第幾步之前(這一步起不走)；夠用時是路線的長度
 * @param need    從截斷處到這段路線結束要放的方塊數(目前看到的這一段)
 * @param haveLeft 走到截斷處時身上還剩的填料
 */
public record RoadFill(int cut, int need, int haveLeft) {

	/** 填料夠走完整段。 */
	public boolean enough() {
		return need <= haveLeft;
	}

	/**
	 * 照身上有 {@code have} 個填料核對路線 {@code steps}：只算這段路線上看得到要放的(後面還有路時，最後一串放方塊的動作
	 * 一直放到路線結束也只算到這裡；不夠時才停在這一串之前)。
	 */
	public static RoadFill check(List<PathStep> steps, int have) {
		int used = 0;
		int runStart = 0;
		int usedAtRunStart = 0;
		for (int i = 0; i < steps.size(); i++) {
			int n = steps.get(i).scaffoldUsed();
			if (n == 0) {
				runStart = i + 1;
				usedAtRunStart = used;
				continue;
			}
			used += n;
			if (used > have) {
				int need = 0;
				for (int j = runStart; j < steps.size(); j++) need += steps.get(j).scaffoldUsed();
				return new RoadFill(runStart, need, have - usedAtRunStart);
			}
		}
		return new RoadFill(steps.size(), 0, have - used);
	}
}
