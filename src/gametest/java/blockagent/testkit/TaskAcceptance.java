package blockagent.testkit;

import java.util.List;
import java.util.Map;

/**
 * 大型任務的驗收題庫：改動施工、採礦、趕牲畜、畜欄作業或種田之後，用 {@code -PtestCase=@build}、{@code @mine}、{@code @herd}、
 * {@code @livestock}、{@code @farm} 跑對應的那一份。每一行註解是一條不能錯的底線，後面是驗它的情境；情境本身在各個測試類別裡。
 */
final class TaskAcceptance {
	/** 施工({@code build_wall}、{@code build_blueprint}、{@code build_house}、{@code make_path}、傳送門框)。 */
	static final List<String> BUILD = List.of(
		// 開工前就知道做不了(缺料、懸空)：不開工、不動世界
		"build_wall_missing_materials", "build_portal", "creative_build_permissions",
		// 有些格子被別人的方塊佔住：其餘照蓋，別人與自己原有的方塊不動
		"build_wall_clears_natural_terrain",
		// 每一格與設計一致(朝向、上下半)；快捷列沒有建材就從背包補；每格只用一塊料
		"build_wall_large", "build_wall_refill_hotbar", "blueprint_pitched_roof_high_cleanup", "blueprint_over_snow",
		// 放到一半做不下去(缺料、缺墊腳方塊)：不空等，直接失敗並說原因
		"blueprint_high_fail_fast_and_resume_cleanup",
		// 門在其他格子放完後裝上，朝向正確
		"blueprint_places_door",
		// 門口、預留的空位與要蓋的格子不出現鷹架；結束時拆乾淨；不把後來放的自有方塊當鷹架拆
		"build_spares_blocks_where_scaffold_stood",
		// 被反射打斷：回來後已放好的不重放，接著放剩下的
		"build_resumes_after_takeover",
		// 藍圖改版只拆自己蓋的舊格子；拆除只拆自己蓋的；房子照設計蓋好
		"blueprint_update_and_demolish", "build_house_small",
		// 開路：天然的牆打通、溝填平、岩漿蓋掉、高差鋪朝前的樓梯、露天鋪路面，別人的方塊繞開不動，只用走的就到得了終點
		"make_path_road");

	/**
	 * 採礦({@code mine}、{@code dig_tunnel})。
	 * <ul>
	 * <li>伺服器放回或不回應挖掉的方塊、挖到一半被接管或取消、缺工具、連挖兩格的間隔、不挖別人放的方塊、
	 *     單格挖太久、連續走不到就結案、目標被別人挖走、{@code tool_match} 的工具中途壞掉、收尾背包滿不撿與撿東西的時限，
	 *     由離線的 {@code MineTaskFlowTest} 驗；它的導航往下挖與墊高靠替身的挖墊代價且不受重力，走到的 tick 只代表替身。</li>
	 * <li>這裡守離線驗不到的：工具層的開工前檢查與提醒、真的工具耐久與附魔、原版的樹與掉落物(卡在樹葉上)、
	 *     真的導航被別人的牆擋住、被傳送走後走回來、暫停鍵。</li>
	 * <li>{@code dig_tunnel} 的挖掘順序、交給導航的時機與頂完時人在半空先等落地由離線的 {@code DigTunnelTaskFlowTest} 驗；這裡只收真的導航接手那一條，
	 *     其餘挖隧道情境由 {@code bin/verify} 的採集範圍點名。</li>
	 * </ul>
	 */
	static final List<String> MINE = List.of(
		// 用合用的工具，必要時從背包換上快捷列；不耗珍貴的附魔工具；tool_match 指定的工具只用在目標上
		"mine_brings_tool_to_hotbar", "precious_tool_protection", "tool_match_mine",
		// 砍樹：整棵砍完、鷹架拆乾淨、卡在樹冠上的掉落物撿回
		"mine_tall_dense_tree",
		// 目標被別人的方塊圍住：不拆別人的方塊，回報被擋住
		"mine_respects_friend_wall",
		// 被反射打斷：回來後數量保留，重新挑目標接著挖
		"mine_resumes_after_takeover",
		// 使用者按暫停鍵或接手：任務取消，不再送出操作
		"pause_stops",
		// 挖隧道時規劃後才落進下一格的礫石：直接走不進去就交給真的導航挖開走進去，接著挖完
		"dig_tunnel_gravel_after_planning");

	/**
	 * 趕牲畜({@code herd})。
	 * <ul>
	 * <li>動物跟得慢時停下來等、不理食物的回報 {@code fell_behind}、拴繩斷了再牽、逐下開關門的順序、
	 *     食物或拴繩用完、輪數用完、走近逾時({@code not_following}、{@code unreachable})、上拴繩失敗的分類、一隻都沒帶進去，
	 *     由離線的 {@code HerdTaskFlowTest} 驗；它的引誘、拴繩與推擠是替身做的，tick 只代表替身。</li>
	 * <li>這裡守離線驗不到的：原版動物 AI 的引誘與推擠、真的拴繩與繩結、寵物與別的拴繩、被傳送走後走回來、工具層的開工前檢查。</li>
	 * </ul>
	 */
	static final List<String> HERD = List.of(
		// 用食物帶：動物進欄、關門、人在欄外
		"herd_sheep_through_gate",
		// 用食物帶的動物翻過土丘落後：停下等牠們跟上(行動記錄有 herd_wait)，最後照樣進欄關門
		"herd_waits_for_stragglers",
		// 用栓繩牽：動物進欄、解繩、關門、人在欄外
		"herd_lead_into_pen",
		// 綁在柱子上：寵物不牽；玩家原本牽著的別的動物不受影響
		"herd_lead_tie_skips_pet", "herd_tie_preserves_unrelated_lead",
		// 被反射打斷：回來後接著帶完
		"herd_resumes_after_takeover");

	/**
	 * 畜欄作業({@code livestock})。
	 * <ul>
	 * <li>剪毛與宰殺的進出門順序、跳劈的節奏、門開著時溜出去的回報 {@code escaped}、開工就在欄裡、出了門後被接管不再進出、
	 *     一隻都沒處理到、掉落物撿不到的回報 {@code drops_left}，由離線的 {@code LivestockTaskFlowTest} 驗；
	 *     它的動物不會自己動、沒有繁殖與橫掃，tick 只代表替身。</li>
	 * <li>這裡守離線驗不到的：原版動物 AI 與推擠、繁殖出小牛、橫掃不傷留下的動物、L 形畜欄與隔間門、被傳送走後走回來、
	 *     改請 AI 用 livestock 的工具層判斷。工具層的開工前檢查另由不在題庫的 {@code livestock_breed_precheck}、
	 *     {@code livestock_no_gate} 驗。</li>
	 * </ul>
	 */
	static final List<String> LIVESTOCK = List.of(
		// 進出都走門、進去後與出來後門都關著、動物不逃出欄
		"livestock_shear_5x5", "livestock_breed_5x5", "livestock_l_shaped_pen",
		// 宰殺留下指定數量的成年動物與所有幼崽，留下的不受傷
		"livestock_cull_keeps_breeders",
		// 被反射打斷：回來後已做的不重做，做完出欄關門
		"livestock_resumes_after_takeover",
		// 對欄內動物直接出手的工具不開門，改請 AI 用 livestock
		"redirect_penned_to_livestock");

	/**
	 * 種田、種植與收成({@code till_and_plant}、{@code plant}、{@code harvest})。
	 * <ul>
	 * <li>{@code till_and_plant} 的決策與時序(確認的等待、伺服器拒絕或不回應、被接管後交還、取消與逾時、材料用完、水洞放不成)
	 *     由離線的 {@code FarmTaskFlowTest} 驗；這裡的情境守離線驗不到的：原版的水流與耕地保濕、伺服器真的拒絕、真的水桶、
	 *     兩格高的草、柵欄門、被傳送走後用真的導航走回來。</li>
	 * <li>{@code plant}、{@code harvest} 沒有離線流程測試，只有這裡的情境驗。</li>
	 * </ul>
	 */
	static final List<String> FARM = List.of(
		// 打掉擋路的天然草花(含兩格高的草)，別人的方塊與它底下那格不動；挖洞倒水後原版耕地都被保濕
		"till_clears_grass_and_waters",
		// 只有空桶：去不供應水道的水源裝水(原版水流)，回田裡挖洞倒水，整片種下不缺水
		"till_preserves_flowing_water_supply",
		// 伺服器真的拒絕鋤地：以 untillable 略過、只鋤一次不播種；連續被拒絕到門檻就結案
		"till_reports_refused_tilling", "till_stops_after_refused_tilling_in_a_row",
		// 伺服器真的拒絕倒水：不算放好，身上有土就把洞填回去改種
		"till_restores_well_after_rejected_water",
		// 伺服器改了世界(洞底被拆、背包被填滿)：客戶端讀到後不挖洞、不裝水，照常種
		"till_skips_leaking_well", "till_skips_refill_when_inventory_full",
		// 被接手、人被傳送走：交還後走回來，已鋤、已種、已收的不重做，其餘做完
		"till_resumes_after_takeover", "harvest_resumes_after_takeover",
		// 柵欄圍起來的田：種田與收成都從柵欄門進出、隨手關門，做完人在田外，收成的小麥撿齊
		"farm_fenced_field_through_gate",
		// 種下的西瓜記成自己的；結果後只收果實、留藤蔓
		"farm_melon",
		// plant 只種在原版准種的地方(甘蔗靠水、地獄疙瘩在靈魂沙、樹苗整組 2x2、缺格只補缺的)，其餘回報原因；缺料不開工
		"plant_sugar_cane_water", "plant_nether_wart_soil", "plant_dark_oak_2x2", "plant_repairs_2x2",
		// plant 站在要種的格子上先讓開，搆不到的走過去種
		"plant_cactus_walks_and_steps_aside",
		// harvest 只收自己的：柱狀作物留底格、甜莓留植株、地獄疙瘩補種，掉落物撿回，不被仙人掌刺傷
		"harvest_columns_keep_base", "harvest_berries_and_wart", "harvest_cactus_keeps_base");

	/**
	 * 背包、容器與站台。
	 * <ul>
	 * <li>站台(合成、熔爐、鐵砧、砂輪、切石機、鍛造台、附魔台、釀造台)的離線流程測試驗點擊的順序與失敗後收回；
	 *     它的熔爐不會自己燒，經驗球由案例自己生成與給經驗(鐵砧照原版擲碎裂)，不能頂替這裡。
	 *     這裡守真的容器同步、伺服器算的產物與花費、經驗與等級、站台從背包放下、工具層的開工前檢查。</li>
	 * <li>存放、寫書、告示牌與講台各自的分工見 {@code DepositTaskFlowTest}、{@code WriteBookTaskFlowTest}、
	 *     {@code WriteSignTaskFlowTest}、{@code LecternReadTaskFlowTest} 的類別說明。</li>
	 * </ul>
	 */
	static final List<String> INVENTORY = List.of(
		// 依物品屬性從箱子精準取物；換護甲時舊的回背包
		"chest_take_by_attr", "equip_armor_swap",
		// 材料在副手也照常存放、丟棄、放置與熔煉
		"offhand_materials",
		// 合成依堆疊上限分批，數量正確
		"craft_in_batches",
		// 存放只用自己的箱子、同類併在一起、空箱收雜物，隨身物品與 keep 留著，別人的箱子不動
		"deposit_sorts_into_own_chests",
		// 熔爐：從背包放下、暫停後重開、放好料就結束不等燒完，之後收成品與經驗、收完不再登記
		"smelt_resume_after_pause",
		// 站台用真的容器做出原版的產物：釀造、鐵砧(合書、修補、改名、太貴拒絕)、砂輪(拆附魔得經驗、合修)、
		// 鍛造紋飾(沒有產物時東西收回)、附魔(書櫃決定上限、等級不足拒絕)
		"brew", "anvil", "grindstone", "smithing_trim", "enchant",
		// 切石機成品只放得下一部分時停下，多的不丟在地上
		"stonecut_full_result",
		// 告示牌：放下時自動開的編輯畫面關掉、兩面分開寫、上蠟與別人的拒寫；書：分頁、接著寫、署名後伺服器上的內容
		"write_sign_and_book",
		// 讀講台上的書(讀完關畫面)與背包裡的成書(分頁)
		"read_lectern_and_book",
		// 跟村民交易：清單、換到材料不夠為止、沒貨拒絕、畫面關掉
		"trade_villager");

	/** {@code -PtestCase} 裡代表整份題庫的名稱。 */
	static final Map<String, List<String>> GROUPS = Map.of(
		"@build", BUILD, "@mine", MINE, "@herd", HERD, "@livestock", LIVESTOCK,
		"@farm", FARM,
		"@combat", List.of("crit", "shield", "mixed", "group_cover", "bow_duel", "bow_cancel_shield", "ranged_enderman",
			"creeper", "evoker", "blaze_combat_fire", "breath", "perch", "hunt_keeps_target", "defense_no_scaffold"),
		"@reflex", List.of("eat_while_walking", "eat_pauses_digging_walk", "fall_keeps_task", "totem_refill",
			"lava_avoid_no_path", "extinguish_small_fire", "retreat", "resume_home", "paused_no_reflex", "movement_handoff_releases_keys"),
		"@inventory", INVENTORY,
		"@ownership", List.of("protect_others_blocks", "own_block_lifecycle", "stale_ownership", "placement_confirmation_window",
			"stale_update_before_ack", "path_keeps_own_wall", "path_keeps_own_natural_wall", "mine_respects_friend_wall"),
		"@session", List.of("loads", "pause_stops", "pause_cancels_bow", "end_session_handback", "task_result_overflow",
			"left_world", "disconnected_by_kick", "server_survival_latency"));

	private TaskAcceptance() {
	}
}
