package blockagent.core.reflex;

/** 水裡怎麼浮：待機時要不要按住空白鍵浮著，以及缺氧時直接上浮還是找路換氣。 */
public final class DrowningPolicy {
	private DrowningPolicy() {
	}

	/**
	 * 待機或沒有移動流程控制按鍵時，是否要在水中按住空白鍵保持浮在水面，避免思考空檔直接沉底溺水。
	 * 踩在一格淺水底部且頭露在水面上({@code onGround && !eyeInWater})時不跳，免得原地一直上下跳。
	 */
	public static boolean shouldKeepAfloat(boolean inWater, boolean onGround, boolean eyeInWater, boolean passenger,
		boolean flying, boolean openSurfaceAbove, boolean movementOwned) {
		return inWater && (!onGround || eyeInWater) && !passenger && !flying && openSurfaceAbove && !movementOwned;
	}

	public enum Action {
		/** 上方直通空氣水面：直接按住空白鍵垂直上浮換氣，不交給 Baritone 算懸空路徑。 */
		SWIM_UP,
		/** 上方被冰層或方塊擋住：用 Baritone 找最近可達的岸邊或水面破口。 */
		PATH_TO_AIR
	}

	public static Action action(boolean openSurfaceAbove) {
		return openSurfaceAbove ? Action.SWIM_UP : Action.PATH_TO_AIR;
	}
}
