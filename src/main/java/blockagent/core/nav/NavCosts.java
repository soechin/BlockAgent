package blockagent.core.nav;

/**
 * 尋路成本與原版物理常數(單位：tick)。每個數值皆依 DEV_RULES §9 標明原版 26.3 位元碼出處、物理推導或沿用依據。
 */
public final class NavCosts {
	private NavCosts() {
	}

	/** 原版玩家預設走路速度(26.3 javap {@code Player.createAttributes}：{@code MOVEMENT_SPEED = 0.1}，穩態約 4.317 格/秒 → 4.633 tick/格)。 */
	public static final double WALK_ONE_BLOCK_TICKS = 20.0 / 4.317;
	/** 原版玩家衝刺速度(走路 × 1.3 ≈ 5.612 格/秒 → 3.564 tick/格)。 */
	public static final double SPRINT_ONE_BLOCK_TICKS = 20.0 / 5.612;
	/** 原版玩家潛行速度(走路 × 0.3 ≈ 1.295 格/秒 → 15.44 tick/格；搭橋時需潛行至邊緣)。 */
	public static final double SNEAK_ONE_BLOCK_TICKS = 20.0 / 1.295;
	/** 對角線長度倍率(幾何推導：sqrt(2))。 */
	public static final double DIAGONAL_FACTOR = Math.sqrt(2.0);

	/** 原版玩家自動跨台階高度上限(26.3 javap {@code Attributes.STEP_HEIGHT} 預設值 0.6 格)。 */
	public static final double MAX_AUTO_STEP_HEIGHT = 0.6;
	/**
	 * 原版玩家跳躍最高上升量(26.3 javap {@code Attributes.JUMP_STRENGTH = 0.42f}、{@code GRAVITY = 0.08}、
	 * 垂直阻力 0.98：第 6 tick 達頂點 1.2522 格；保留些許餘裕取 1.25 格)。
	 */
	public static final double MAX_JUMP_HEIGHT = 1.25;
	/** 原版玩家碰撞箱半寬(26.3 {@code Avatar.STANDING_DIMENSIONS} 寬 0.6 → 半寬 0.3)。 */
	public static final double PLAYER_HALF_WIDTH = 0.3;
	/** 原版玩家站立高度(26.3 {@code Avatar.STANDING_DIMENSIONS} 高 1.8)。 */
	public static final double PLAYER_HEIGHT = 1.8;
	/**
	 * 動作規則不擠縫餘裕(設計取捨：兩側預留額外淨空，排除需要極限對齊才過得去的擦牆縫，
	 * 同時保留開著的門旁 0.0125 格餘裕——門格單獨由 {@code DoorwayPolicy} 對齊中線通行)。
	 */
	public static final double SQUEEZE_MARGIN = 0.05;

	/** 自動跨上半格台階/樓梯的額外成本(物理推導：幾乎不減速，加 0.5 tick 確保上坡啟發式嚴格一致)。 */
	public static final double AUTO_STEP_EXTRA_TICKS = 0.5;
	/** 啟發式估計每上升一格的嚴格下界(對應 {@link #AUTO_STEP_EXTRA_TICKS}，同時小於攀爬與起跳成本)。 */
	public static final double HEURISTIC_UP_EXTRA_PER_BLOCK = AUTO_STEP_EXTRA_TICKS;

	/**
	 * 往上 {@code blocks} 格在水平成本之外至少要多花的 tick。少算一格：目標格正下方若是低地板，
	 * 站在低地板那一格就算到了({@link ActionRules#reaches})，實際要爬的格數可能少一格。
	 */
	public static double ascentLowerBoundTicks(int blocks) {
		return blocks <= 1 ? 0.0 : (blocks - 1) * HEURISTIC_UP_EXTRA_PER_BLOCK;
	}
	/** 跳上一格全高台階的額外時間(物理推導：起跳到越過 1.0 格需 3 tick、落地約 5–6 tick，取 4.0 tick 加水平成本)。 */
	public static final double JUMP_UP_EXTRA_TICKS = 4.0;
	/** 走下一格台階的額外時間(物理推導：墜落 1 格約 4.5 tick，連同水平步進加 1.5 tick)。 */
	public static final double STEP_DOWN_EXTRA_TICKS = 1.5;

	/** 水中水平移動基礎成本(原版水中涉水/游泳速度約 2.2 格/秒 → 9.1 tick/格，保守估算)。 */
	public static final double SWIM_ONE_BLOCK_TICKS = 9.1;
	/**
	 * 岩漿內逃生移動基礎成本(僅在人已身處岩漿格時展開)。
	 * 依據：26.3 javap {@code LivingEntity.travelInLava} 推動 0.02、深岩漿阻力 0.5(比水 0.8 強許多)，
	 * 且每 tick 燒傷扣血；設計取捨：取水中的兩倍以上(20 tick/格)，促使尋路以最短距離離開岩漿上岸。
	 */
	public static final double LAVA_SWIM_TICKS = 20.0;
	/** 從水裡跳上岸邊格的成本(物理推導：{@code jumpOutOfFluid} 垂直速度 0.3 需對準上岸，約 11 tick)。 */
	public static final double EXIT_WATER_TICKS = 11.0;
	/** 落進水裡多算的時間(未驗證的估計：入水後減速、浮回水面再開始游)。 */
	public static final double WATER_ENTRY_EXTRA_TICKS = 2.0;
	/** 從水裡往上跳一格上岸比同高度上岸多算的時間(未驗證的估計：多一次出水跳躍)。 */
	public static final double EXIT_WATER_JUMP_EXTRA_TICKS = 2.0;
	/** 從平台橫向踏上沒有地板的梯子或藤蔓多算的時間(未驗證的估計：貼上去抓穩才開始爬)。 */
	public static final double GRAB_CLIMB_EXTRA_TICKS = 2.0;
	/** 梯子/藤蔓往上爬一格(26.3 {@code LivingEntity.travelInAir} 爬升速度 0.2 格/tick → 5.0 tick/格)。 */
	public static final double CLIMB_UP_TICKS = 5.0;
	/** 梯子/藤蔓往下爬一格(26.3 {@code LivingEntity.handleOnClimbable} 下滑上限 0.15 格/tick → 6.67 tick/格)。 */
	public static final double CLIMB_DOWN_TICKS = 1.0 / 0.15;

	/** 走過需手開木門或柵欄門的額外開門時間(實測/設計取捨：瞄準、點擊與伺服器同步約 6 tick)。 */
	public static final double WOOD_DOOR_OPEN_EXTRA_TICKS = 6.0;
	/** 走過需觸發壓力板/按鈕/拉桿的鐵門額外成本(設計取捨：進出兩格 + 對準開關取 8 tick)。 */
	public static final double IRON_DOOR_SWITCH_EXTRA_TICKS = 8.0;

	/** 尋路預設最大無水安全摔落高度(原版 26.3 {@code Attributes.SAFE_FALL_DISTANCE = 3.0}：掉 3 格不扣血)。 */
	public static final int DEFAULT_MAX_FALL = 3;

	/**
	 * 破塊額外加價(設計取捨：挖一格除了挖的時間再加 390 tick，約等同衝刺 110 格。走、挖、放由同一個搜尋照成本決定，
	 * 這個值要高到有路可繞時不破牆、不鑿地板；代價是真的要挖才到得了的地方，搜尋額度內可能輪不到，要改用開路的工具。
	 * 依據：離線人造場景 67 筆的比較，65 tick 的 1、3 倍有通道時仍會動手挖，6 倍剩一筆；五座村莊實走 168 趟都到、一格都不挖)。
	 */
	public static final double BREAK_PENALTY_TICKS = 390.0;
	/**
	 * 拆自己先前墊腳放的方塊的額外加價(設計取捨：自己堵住的路要拆得掉，沿用調高前的 65 tick，約等同衝刺 18 格)。
	 */
	public static final double OWN_SCAFFOLD_BREAK_PENALTY_TICKS = 65.0;
	/**
	 * 挖掉受保護方塊旁邊那一格的額外加價：周圍一圈 26 格裡有尋路不能拆的方塊，但沒有直接貼著(設計取捨：一般挖掘的兩倍，
	 * 原本 65 tick 的 12 倍；不得不挖穿地板或牆時，離床、箱子、熔爐遠一格。
	 * 依據：{@code DigRulesTest}，另一處要挖的格數一樣時會改挖那一處，只有這裡能過時照挖)。
	 */
	public static final double BESIDE_PROTECTED_BREAK_PENALTY_TICKS = 780.0;
	/**
	 * 挖掉直接貼著受保護方塊(六面有一面共面，例如箱子正下方)的那一格的額外加價(設計取捨：比旁邊那一格再多一份一般挖掘，
	 * 三格都離不開傢俱時先挖旁邊、最後才挖正下方。依據同上，箱子壓在三格寬隔牆上的場景)。
	 */
	public static final double TOUCHING_PROTECTED_BREAK_PENALTY_TICKS = 1170.0;
	/**
	 * 放置墊腳方塊額外加價(設計取捨：約等同衝刺 19 格，遠低於破塊的加價：墊腳和挖都行得通時先墊，放下的方塊拆得掉。
	 * 未驗證：沒有量過這個值)。
	 */
	public static final double PLACE_PENALTY_TICKS = 68.0;
	/**
	 * {@code PathRules.cheapScaffold} 啟用時的放置加價(設計取捨：確定只能靠墊高才到得了時降到 20 tick，
	 * 搜尋不必先把繞路的可能找完。未驗證：沒有量過這個值)。
	 */
	public static final double CHEAP_PLACE_PENALTY_TICKS = 20.0;
	/**
	 * 放一格方塊花的時間：原版按住右鍵每 4 tick 放一格(26.3 javap {@code Minecraft.startUseItem} 把 {@code rightClickDelay} 設為 4)，
	 * 加上選槽對準與等伺服器回送約 2 tick(估計，沒有單獨量過)。開路({@code PathRules.builds})的放置只算這一項。
	 */
	public static final double PLACE_ACTION_TICKS = 6.0;

	/** 原版重力加速度(26.3 javap {@code Attributes.GRAVITY = 0.08})。 */
	private static final double GRAVITY = 0.08;
	/** 原版空氣垂直阻力(26.3 {@code LivingEntity.travelInAir}：每 tick 乘 0.98)。 */
	private static final double AIR_DRAG = 0.98;
	/** 終端下落速度(0.08 × 0.98 / 0.02 = 3.92 格/tick)。 */
	public static final double TERMINAL_FALL_SPEED = GRAVITY * AIR_DRAG / (1.0 - AIR_DRAG);
	private static final int FALL_TABLE_MAX = 256;
	private static final double[] FALL_TICKS = buildFallTable();

	private static double[] buildFallTable() {
		double[] table = new double[FALL_TABLE_MAX + 1];
		table[0] = 0.0;
		double y = 0.0;
		double vy = 0.0;
		int tick = 0;
		int dist = 1;
		while (dist <= FALL_TABLE_MAX) {
			double prevY = y;
			vy = (vy - GRAVITY) * AIR_DRAG;
			y += -vy; // 下落距離(正數)
			tick++;
			while (dist <= FALL_TABLE_MAX && y >= dist) {
				double frac = (dist - prevY) / (y - prevY);
				table[dist] = (tick - 1) + frac;
				dist++;
			}
		}
		return table;
	}

	/**
	 * 從靜止開始自由落體掉落 {@code blocks} 格所需的精確 tick 數(凹函數且過原點，
	 * 滿足次可加性 {@code fallTicks(a+b) <= fallTicks(a) + fallTicks(b)}，供墜落成本與 {@link #descentLowerBoundTicks} 共用)。
	 */
	public static double fallTicks(int blocks) {
		if (blocks <= 0) return 0.0;
		if (blocks <= FALL_TABLE_MAX) return FALL_TICKS[blocks];
		return FALL_TICKS[FALL_TABLE_MAX] + (blocks - FALL_TABLE_MAX) / TERMINAL_FALL_SPEED;
	}

	/**
	 * 往下 {@code blocks} 格在水平成本之外至少要多花的 tick：逐階走下(每階 {@link #STEP_DOWN_EXTRA_TICKS})與
	 * 自由落體({@link #fallTicks})兩者取小。往下的動作裡這兩種的垂直成本最低(爬梯、下潛、往下挖都更貴)；
	 * 兩者都是過原點的凹函數，取小之後仍然次可加，啟發式用它才不會高估。
	 */
	public static double descentLowerBoundTicks(int blocks) {
		if (blocks <= 0) return 0.0;
		return Math.min(blocks * STEP_DOWN_EXTRA_TICKS, fallTicks(blocks));
	}

	/** 依是否允許衝刺回傳平走一格的基準 tick 成本。 */
	public static double flatOneBlockTicks(boolean sprint) {
		return sprint ? SPRINT_ONE_BLOCK_TICKS : WALK_ONE_BLOCK_TICKS;
	}

	/**
	 * 放一格方塊的成本：開路只算放的時間；其餘加上「有路就別動地形」的加價({@code cheapScaffold} 時較低)。
	 */
	public static double placeTicks(PathRules rules) {
		if (rules.builds()) return PLACE_ACTION_TICKS;
		return PLACE_ACTION_TICKS + (rules.cheapScaffold() ? CHEAP_PLACE_PENALTY_TICKS : PLACE_PENALTY_TICKS);
	}

	/**
	 * 挖一格除了挖的時間另外加的成本：上層給的加價 {@code penalty}(見 {@code NavGrid.breakPenaltyTicks})。開路時扣掉
	 * 「有路就別動地形」的那一份 {@link #BREAK_PENALTY_TICKS}，只留離受保護方塊遠一點的差額，挖就只算挖的時間。
	 */
	public static double breakPenalty(PathRules rules, double penalty) {
		return rules.builds() ? Math.max(0.0, penalty - BREAK_PENALTY_TICKS) : penalty;
	}
}
