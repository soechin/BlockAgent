package blockagent.testkit;

import java.util.List;

/**
 * 導航驗收題庫：換導航的實作或改算路的規矩之後，用 {@code -PtestCase=@nav} 跑這一份。
 * 每個情境只看結果(到了沒、世界被動了什麼、人受了什麼傷)，不看導航內部怎麼算；情境本身在各個測試類別裡。
 */
final class NavAcceptance {
	/** {@code -PtestCase} 裡代表整份題庫的名稱。 */
	static final String GROUP = "@nav";

	static final List<String> CASES = List.of(
		// 跟隨轉彎後能停止，遮擋時找到可用的拉桿並準確對準
		"follow_turn_and_stop", "goto_block_and_look",
		// 到得了：挖開擋路的牆、墊腳翻過去、走木門、走有開關的鐵門、走柵欄門進圍欄
		"goto_breaks_wall_with_tool", "goto_brings_scaffold_to_hotbar", "goto_door_pressure_plate", "goto_iron_door_switches",
		"farm_fenced_field_through_gate",
		// 穿過自己點開的門後關上(目的地就在門後也關)，本來開著的門不動
		"goto_closes_gate_behind", "goto_closes_gate_at_short_goal",
		// 不拆受保護的方塊；有門走門，不墊腳翻牆
		"path_keeps_own_wall", "path_keeps_own_natural_wall", "path_prefers_gate_over_pillaring_and_tracks_scaffold",
		"path_keeps_block_holding_torch", "path_digs_away_from_chest",
		// 不在禁墊腳的格子(門口、預留的空位)放方塊；只准用走的時候不墊腳也不挖
		"blueprint_pitched_roof_high_cleanup", "defense_no_scaffold",
		// 不貼岩漿與火、繞開碰到會受傷的方塊
		"goto_past_lava", "goto_around_lava_column", "contact_path", "goto_new_fire_edge", "goto_fire_edge_outside_scan",
		// 不走進龍息
		"breath", "breath_narrow",
		// 繞開怪的射程；不穿過傳送門
		"route", "walk_around_portal",
		// 上得了岸(含浮在深水水面上出發)；爬得了梯子與藤蔓
		"goto_out_of_water", "goto_trapped_in_water", "goto_from_floating_on_deep_water", "goto_ladder_and_vine",
		// 不超過摔落上限
		"goto_keeps_fall_limit",
		// 走到一半被接手，交還後接著走
		"goto_continues_after_takeover",
		// 站在土徑這種略矮的方塊上，走到目的地旁邊算抵達
		"goto_arrives_on_dirt_path");

	private NavAcceptance() {
	}
}
