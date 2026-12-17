package blockagent.game.act;

import blockagent.core.OwnershipLedger;

/** 送出一個動作後，憑什麼認定伺服器收到了、最多等幾個 tick。全專案的確認期限都列在這裡。 */
public enum Confirm {
	/**
	 * 放方塊：伺服器回報那一格的方塊。等多久由 {@code OwnershipLedger.CONFIRM_TICKS} 決定(到期時 {@code OwnershipTracker}
	 * 會以 timeout 結案)，這裡多留 2 tick 只是保底，不另訂一個期限。
	 */
	BLOCK_PLACED(OwnershipLedger.CONFIRM_TICKS + 2),
	/** 對方塊按右鍵開容器：客戶端換成預期的畫面。開畫面的封包通常下一個 tick 就到，20 tick 沒到就再按一次。 */
	MENU_OPENED(20),
	/** 剛開的畫面收到伺服器送來的內容(狀態編號不再是 0)。超過 40 tick(2 秒)就照畫面上現有的內容做。 */
	MENU_CONTENT(40),
	/** 點了格子以後游標清空、狀態編號不再變動。20 tick(1 秒)還沒靜下來就主動把游標上的東西放回背包。 */
	MENU_QUIET(20),
	/**
	 * 容器裡點完格子後等伺服器處理完，再照畫面的實際內容結算。伺服器接受點擊時不回應，不接受或內容和客戶端的預測不同時才送更正
	 * (javap 26.3 {@code ServerGamePacketListenerImpl.handleContainerClick}：狀態編號不同就 {@code broadcastFullState}，
	 * 否則 {@code broadcastChanges} 只送和客戶端宣稱不同的格子)，所以只能等一個來回的時間：照 SPEC §4 容器點擊這一類，
	 * 延遲預算 10 tick 加伺服器處理 1 tick。更正晚於預算才到時會晚於結算(SPEC 接受的限制)。遠端伺服器實際要幾個 tick 沒有量過。
	 * {@code MenuSettle} 只等狀態編號安靜 2 tick，伺服器接受時什麼都不送，短於一個來回，不能當成這裡的確認。
	 */
	CLICK_ROUND_TRIP(11),
	/** 合成格、切石機這類畫面算出結果格。客戶端自己就會算，5 tick 還沒出現就是配方不成立。 */
	RESULT_SLOT(5),
	/** 鐵砧、砂輪、鍛造台的結果格與附魔台的選項：由伺服器算好送來，通常 1–2 tick。25 tick 沒到就是這組材料沒有結果。 */
	SERVER_RESULT(25),
	/** Shift 點擊結果格後結果格清空。背包滿了拿不走時格子不會空，12 tick 還沒空就當成拿不走。 */
	RESULT_TAKEN(12),
	/** 寫書、署名、寫告示牌：伺服器把改好的文字同步回來(手上的書、告示牌的方塊實體)。來回一趟，多人伺服器延遲 2 秒內都等得到。 */
	TEXT_SAVED(40),
	/** 對床按右鍵後自己躺下。不能睡時伺服器會回系統訊息；40 tick(2 秒)都沒躺下也沒訊息就當不能睡。 */
	SLEEP_STARTED(40),
	/** Shift 點擊把整疊移走：狀態編號變了。一次移走幾個由伺服器決定，最多等 40 tick(2 秒)再照背包實際數量結算。 */
	QUICK_MOVE(40),
	/** 點地獄門框：門裡那一格變成傳送門方塊。火與傳送門都由伺服器生成，40 tick(2 秒)沒亮就是這一下沒點著。 */
	PORTAL_LIT(40),
	/** 丟終界珍珠：珍珠開始冷卻。客戶端丟出去的當下就開始，1 tick 內沒有就是沒丟出去。 */
	PEARL_THROWN(1),
	/** 丟終界之眼：眼睛實體出現在客戶端。由伺服器生成，20 tick(1 秒)沒出現就是沒丟出去(這個維度沒有要塞可找時原版不丟也不扣)。 */
	EYE_THROWN(20),
	/** 拋竿：浮標實體出現在客戶端。浮標由伺服器生成，20 tick(1 秒)沒出現就當這一竿沒拋出去。 */
	BOBBER_CAST(20),
	/** 收竿：浮標實體消失(26.3 javap FishingHook.onClientRemoval 清掉 Player.fishing)。20 tick(1 秒)還在就不再等。 */
	BOBBER_REELED(20),
	/**
	 * 挖方塊：那一格換成別的方塊。最久挖 30 秒(站穩時的 tick；泡在水裡或離地挖得慢時照 {@code BreakBlock.stancePace} 換算)：
	 * 最耗時的正常情況是鑽石鎬挖黑曜石 9.4 秒(硬度 50×1.5÷8 的速度)，空手挖石頭 7.5 秒；挖更久的是用錯工具，不值得等。
	 * 要更早放棄的呼叫端自己再加期限。
	 */
	BLOCK_BROKEN(600),
	/** 對方塊按右鍵(採收、開關)：伺服器回報那一格的新狀態。同放方塊，等 {@code OwnershipLedger.CONFIRM_TICKS}。 */
	BLOCK_USED(OwnershipLedger.CONFIRM_TICKS),
	/**
	 * 導航穿過門後回頭關門：伺服器回報那一格關上了。人站著等，所以不照 {@link #BLOCK_USED} 等 5 秒：
	 * 伺服器延遲預算 10 tick(docs/SPEC.md §4)加伺服器處理 1 tick、客戶端套用回送 1 tick。
	 * 設計取捨：關門不重試，更慢的伺服器上門其實關了也只是記成沒確認，代價是一筆紀錄，不會重複點門。
	 */
	DOOR_CLOSED(12),
	/**
	 * 站到撿得到的位置後掉落物在客戶端消失。要一個來回：客戶端的位置傳到伺服器、伺服器碰到就撿起來、把消失傳回客戶端；
	 * 同 {@link #DOOR_CLOSED}，伺服器延遲預算 10 tick(docs/SPEC.md §4)加伺服器處理 1 tick、客戶端套用 1 tick。到期還在就是沒撿到。
	 */
	ITEM_PICKED_UP(12),
	/** 用空桶裝水：背包裡多一個水桶。背包由伺服器處理完才同步回來，同放方塊等 {@code OwnershipLedger.CONFIRM_TICKS}。 */
	BUCKET_FILLED(OwnershipLedger.CONFIRM_TICKS),
	/**
	 * 用指令改方塊(創造模式的 fill)：伺服器回報那些格子換好了。指令在伺服器下一個 tick 就執行，
	 * 5 秒涵蓋大範圍 fill 的區塊更新分批送達；超過多半是指令被擋下或權限被收回。
	 */
	COMMAND_CHANGE(5 * 20),
	/**
	 * 對生物按右鍵(剪羊毛、餵食、拴繩)：效果因生物而異，沒有共通的伺服器回報，客戶端這一下被接受就算成功，
	 * 下一個 tick 就結案。
	 */
	ENTITY_ACCEPTED(1),
	/** 坐上載具：自己的載具變成它。伺服器同意後送乘客封包；5 秒沒坐上去多半是滿了或不能坐。 */
	MOUNTED(100),
	/**
	 * 給豬布林金錠：牠的副手出現金錠，或自己背包的金錠少了一個。裝備同步通常下一個 tick 就到，
	 * 1 秒沒看到就是牠不收(同交易等產物的 1 秒)。
	 */
	GOLD_TAKEN(20),
	/**
	 * 餵食繁殖：伺服器廣播那隻動物的愛心事件({@code EntityEvent.IN_LOVE_HEARTS})。客戶端對冷卻中的成年動物也回報這一下被接受，
	 * 20 tick(1 秒)沒看到愛心就是牠還不能繁殖。
	 */
	LOVE_HEARTS(20),
	/** 對動物用拴繩：伺服器同步牠被自己牽著。20 tick(1 秒；涵蓋一般延遲)沒牽上就是這種動物不能牽。 */
	LEASHED(20),
	/** 綁到柵欄柱或解開拴繩等伺服器同步。設計取捨：與 {@link #TEXT_SAVED} 同樣容許 2 秒的來回延遲；再慢的連線會當成沒綁上、沒解開。 */
	LEASH_MOVED(40);

	private final int ticks;

	Confirm(int ticks) {
		this.ticks = ticks;
	}

	public int ticks() {
		return ticks;
	}
}
