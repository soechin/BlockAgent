package blockagent.testkit;

import java.util.List;
import java.util.Map;

/**
 * 大型任務的驗收題庫：改動施工、採礦、趕牲畜、畜欄作業或種田之後，用 {@code -PtestCase=@build}、{@code @mine}、{@code @herd}、
 * {@code @livestock}、{@code @farm} 跑對應的那一份。每一行註解是一條不能錯的底線，後面是驗它的情境；情境本身在各個測試類別裡。
 */
final class TaskAcceptance {
	/** 施工({@code build_wall}、{@code build_blueprint}、{@code build_house}、傳送門框)。 */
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
		"blueprint_update_and_demolish", "build_house_small");

	/** 採礦({@code mine})。 */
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
		"pause_stops");

	/** 趕牲畜({@code herd})。 */
	static final List<String> HERD = List.of(
		// 用食物帶：動物進欄、關門、人在欄外
		"herd_sheep_through_gate",
		// 用栓繩牽：動物進欄、解繩、關門、人在欄外
		"herd_lead_into_pen",
		// 綁在柱子上：寵物不牽；玩家原本牽著的別的動物不受影響
		"herd_lead_tie_skips_pet", "herd_tie_preserves_unrelated_lead",
		// 被反射打斷：回來後接著帶完
		"herd_resumes_after_takeover");

	/** 畜欄作業({@code livestock})。 */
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

	/** {@code -PtestCase} 裡代表整份題庫的名稱。 */
	static final Map<String, List<String>> GROUPS = Map.of(
		"@build", BUILD, "@mine", MINE, "@herd", HERD, "@livestock", LIVESTOCK,
		"@farm", FARM,
		"@combat", List.of("crit", "shield", "mixed", "group_cover", "bow_duel", "bow_cancel_shield", "ranged_enderman",
			"creeper", "evoker", "blaze_combat_fire", "breath", "perch", "hunt_keeps_target", "defense_no_scaffold"),
		"@reflex", List.of("eat_while_walking", "eat_pauses_digging_walk", "fall_keeps_task", "totem_refill",
			"lava_avoid_no_path", "extinguish_small_fire", "retreat", "resume_home", "paused_no_reflex", "movement_handoff_releases_keys"),
		"@inventory", List.of("chest_take_by_attr", "offhand_materials", "equip_armor_swap", "craft_in_batches",
			"deposit_sorts_into_own_chests", "smelt_resume_after_pause", "brew", "anvil", "grindstone", "smithing_trim",
			"enchant", "stonecut_full_result", "write_sign_and_book", "read_lectern_and_book", "trade_villager"),
		"@ownership", List.of("protect_others_blocks", "own_block_lifecycle", "stale_ownership", "placement_confirmation_window",
			"stale_update_before_ack", "path_keeps_own_wall", "path_keeps_own_natural_wall", "mine_respects_friend_wall"),
		"@session", List.of("loads", "pause_stops", "pause_cancels_bow", "end_session_handback", "task_result_overflow",
			"left_world", "disconnected_by_kick", "server_survival_latency"));

	private TaskAcceptance() {
	}
}
