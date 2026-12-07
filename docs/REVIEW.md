# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的具體缺陷/安全缺口、未定案設計取捨與明確待辦(修畢即清除)。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要。

---

## 修復順序

| 優先度 | 處理順序 | 排序依據 |
|---|---|---|
| 優先 | R89 | Baritone 尋路會挖穿天然材質的自有屋牆(如紫水晶/凝灰岩)，且有城門仍愛疊土翻牆。 |
| 優先 | R91 | `mine` 砍高大茂密樹常留浮空樹幹並卡死 `PATH_BLOCKED`，掉落物也常卡在樹葉上。 |
| 優先 | R92 | `build_wall` 只填空氣格，有地形起伏時會把泥土夾進城牆裡。 |
| 優先 | R76 | Claude 自動壓縮後回覆幾乎全轉英文，不符合提示詞要求的繁體中文。 |
| 優先 | R77 | 烈焰使者在高處時持盾仍持續受傷，打生怪磚會陣亡。 |
| 優先 | R79 | 地上的單格小火會觸發躲避，反覆打斷自衛與任務(與 R77 一起處理)。 |
| 後續改善 | R90 | 尋路無法通過附有壓力板/按鈕的鐵門。 |
| 後續改善 | R58 | 全副武裝對 2 骷髏與 2 殭屍會在開打初期誤判不划算而脫身(`group_geared` 失敗)。 |
| 後續改善 | R59 | 追擊喚魔者時常未命中本體就在惱鬼出現後脫身(`evoker_pursuit` 失敗)。 |
| 後續改善 | R85 | 一格淺水上的蜘蛛打不到，`hunt` 原地僵持到逾時(`shallow_water` 失敗)。 |
| 後續改善 | R86 | 背後著火的殭屍偶爾先打到自己而著火(`flank_melee` 約 1/3 失敗)。 |
| 後續改善 | R84 | 畜欄進出門時，貼在門邊的牲畜偶爾溜出欄(`livestock_cull_keeps_breeders` 偶發失敗)。 |
| 基地發展 | R67、R68、R70、R72 | 個別小缺口，依需要挑選。 |
| 架構評估 | R93 | 分階段收斂 Baritone 相依：先抽離高階流程(`MineProcess`/`BuilderProcess`)，不 fork LGPL，尋路器留待最後評估。 |

---

## CLI 與提示詞

- [ ] **R76. Claude 自動壓縮後回覆改用英文**
  - **位置** `bin/compact-hook`、`bin/blockagent-claude`、`prompts/how-to-play.md`(對使用者的回覆用繁體中文)
  - **現況** Claude Code 遊玩時，壓縮前的回覆大多是繁體中文，自動壓縮後幾乎全轉成英文，Opus 與 Sonnet 都會(Opus 一場 137 則回覆有 90 則英文，集中在第一次壓縮之後)；`set_status`、`say` 仍是中文。Claude Code 的壓縮摘要是英文，接手後跟著摘要的語言回覆。Codex 的 `compact_prompt` 是中文，紀錄中沒有這個現象。
  - **待辦** 在 `compact-hook` 的 `additionalContext` 重申回覆語言，必要時評估自訂壓縮摘要的指示，確認壓縮後仍維持繁體中文。

---

## 戰鬥與追擊

- [ ] **R77. 烈焰使者在高處時持盾仍持續受傷**
  - **位置** `Combat.approach`(`wait_under_blaze`)、`Combat.holdGuard`、`Reflexes`(`LAVA_AVOID` 的 `burn_adjacent`)
  - **現況** 地獄要塞生怪磚旁有多隻烈焰使者在上方 8–10 格時，自衛反射以 `shield_block`、`wait_under_blaze` 舉盾，仍持續被火球打中並著火，盾牌耐久快速下降，最後陣亡。另外火球落地的火讓 `lava_avoid` 以 `burn_adjacent` 觸發(自衛期間任務暫停，不算執行中，會檢查 `burnTouches`)，多次 `preempted_by_lava_avoid` 中斷自衛、放下盾牌。
  - **待查** 先用 `javap` 核對 26.3 盾牌格擋的角度判斷(是否只看水平方向、來源幾乎在正上方時能否擋下)；多隻從不同方向攻擊時的盾向；火球留下的火是否應觸發 `lava_avoid` 搶占自衛。
  - **待辦** 補上方有烈焰使者的戰鬥遊戲測試，確認舉盾擋得下火球，擋不下時改用不站正下方、找掩體或弓箭等站位。

- [ ] **R79. 地上的單格小火直接打滅，不要躲開**
  - **位置** `Reflexes`(`LAVA_AVOID` 的 `burn_adjacent`)、`HazardScan.burnTouches`、`Hazards.burnClear`
  - **現況** 火球、打火石等留下的單格火(`fire`、`soul_fire`)和岩漿一樣算燃燒源，碰到就由 `lava_avoid` 移開(3 格內沒有才算離開)，在地獄要塞反覆打斷自衛與任務(見 R77)。原版左鍵點火就會熄滅，不需要繞路。
  - **待查** 用 `javap` 確認 26.3 左鍵滅火的方塊與互動流程，以及規矩(`RuleGuard`)對滅火的判定(火在他人方塊上時能否打滅)。
  - **待辦** 腳邊或路上的單格火先打滅再繼續，只有岩漿、成片的火或打不到時才躲開；補遊戲測試確認自衛中打滅火後能繼續舉盾作戰。


- [ ] **R58. 全副武裝對怪群在開打初期誤判不划算而脫身**
  - **位置** `MeleeGameTest/group_geared`、`Combat.ranged`、`CombatPolicy.expectedLoss`
  - **重現** 執行 `./gradlew runClientGameTest -PcombatTest=true -PtestOnly=MeleeGameTest -PtestCase=group_geared`。普通難度穿鐵甲拿石劍與盾牌面對 12 格外夾角 90 度的 2 隻骷髏與 5 格外 2 隻殭屍，以骷髏為目標評估 `expectedLoss` 時因 `melee=2`、`ranged_exposed=1.0` 算出 `expected_loss=12.1–12.3`，低於 `stopHp` 後觸發 `RangedStance.COVER`(`back_off`)，導致 `全副武裝不應該決定脫身` 斷言失敗。
  - **待辦** 釐清混戰中先追遠程或先清貼近近戰怪的勝算估計，避免全副武裝在滿血時直接觸發 `back_off`，並讓 `group_geared` 穩定通過。

- [ ] **R59. 追擊喚魔者常未命中本體就在惱鬼出現後脫身**
  - **位置** `MobCombatGameTest/evoker_pursuit`、`Combat.ranged`、`Combat.approach`
  - **重現** 執行 `./gradlew runClientGameTest -PcombatTest=true -PtestOnly=MobCombatGameTest -PtestCase=evoker_pursuit`。全套鑽石裝與盾牌面對 8 格外喚魔者，三場中多場在 `press_during_summon` 期間未能追上命中本體，待喚魔者召出惱鬼後 `expectedLoss` 因近戰威脅暴增觸發 `back_off` 脫身，導致 `喚魔者交手應每場都打到本體、全部存活` 失敗(實測 `hits=0–1/3`)。
  - **待辦** 檢視 `press_during_summon` 追擊喚魔者的移動與切入效率，以及惱鬼出現時對喚魔者本體的勝算與脫身判斷，讓 `evoker_pursuit` 穩定每場命中本體並存活。

- [ ] **R85. 一格淺水上的蜘蛛打不到**
  - **位置** `MeleeGameTest/shallow_water`、`Combat.strike`
  - **重現** 執行 `./gradlew runClientGameTest -PcombatTest=true -PtestOnly=MeleeGameTest -PtestCase=shallow_water`。石劍 `hunt` 浮在一格深水上的蜘蛛(沒有 AI、不受重力)，戰術在 `melee`、`close_in`、`hold_ground` 間切換，一刀都沒揮，10 秒後觸發脫困，20 秒逾時蜘蛛仍活著；每次都失敗。
  - **待辦** 查人在水邊或水中時為何進不了攻擊距離或不出手，讓 `shallow_water` 穩定通過。

- [ ] **R86. 背後著火的殭屍偶爾先打到自己而著火**
  - **位置** `MeleeGameTest/flank_melee`、`Combat`(換目標與舉盾)
  - **重現** 執行 `./gradlew runClientGameTest -PcombatTest=true -PtestOnly=MeleeGameTest -PtestCase=flank_melee`。全副武裝舉盾對 10 格外的骷髏，著火的殭屍從背後 4 格貼上來，約 1/3 場次殭屍在被打死前打到自己 1–3 下而著火(`hits_taken=3`、`hp=20->19`)。
  - **待辦** 釐清背後近戰怪貼近時轉身與舉盾的時機，讓 `flank_melee` 穩定通過。

---

## 基地發展(生存前中期)

- [ ] **R89. 尋路挖穿自有天然材質屋牆且頻繁疊土翻城牆**
  - **位置** `OwnershipLedger`、`OwnershipTracker`、`RuleGuard.canPathBreak`、`Bari`(`applySettings`、`enforceSettings`、`placingForPath`)
  - **現況** `RuleGuard.canPathBreak` 結尾對天然方塊直接回 `true`，導致以紫水晶、凝灰岩、原木等天然材質蓋的自有建築(即使已記在所有權帳本)仍會在遇阻(如無法開啟的鐵門)時被 Baritone 挖穿；另 `Bari` 未覆寫 `blockPlacementPenalty`(維持預設 20.0 tick)，疊 4–5 塊土翻越城牆的成本低於繞行 20+ 格去走城門，造成城內外出頻繁亂疊土柱。
  - **待辦** 在 `OwnershipLedger` 依 `Bari.placingForPath()` 區分「尋路墊腳」與「正式放置」方塊，讓 `canPathBreak` 禁拆非墊腳的自有方塊(進行中 `BuildTask` 清場格除外)同時仍允許尋路拆掉墊腳土塊；將 `blockPlacementPenalty` 調高至 60.0–80.0 區間(保持高於 `blockBreakAdditionalPenalty`)，讓有城門時優先走門、無路可走時仍可墊腳，並補單元與遊戲測試。

- [ ] **R90. 尋路支援附紅石開關的鐵門**
  - **位置** `DoorwayPolicy.decide`、`MovementTraverseMixin`、Baritone 尋路門成本計算
  - **現況** `DoorwayPolicy.decide` 對 `!canOpenByHand` 一律回 `PASS`，且 Baritone 預設不將關著的鐵門視為可通行格，導致門口裝有壓力板或按鈕/拉桿的鐵門無法通行。
  - **待查** 以 `javap` 確認 Baritone `MovementHelper`/`MovementTraverse` 對 `DoorBlock` 與鐵門的通行成本判斷及可攔截點。
  - **待辦** 優先支援「鐵門+壓力板」(尋路放行門口具可觸發壓力板的鐵門，並讓 `DoorwayPolicy` 走 `WAIT_FOR_PLATE`)，視需要再補門旁按鈕/拉桿的轉頭點擊開門，無任何開關的鐵門維持回 `PATH_BLOCKED`；補單元與遊戲測試。

- [ ] **R91. 砍高大茂密樹易留浮空樹幹、卡死且掉落物卡樹葉**
  - **位置** `MineTask`、掉落物撿取邏輯
  - **現況** `mine` 直接將原木目標交給 Baritone `MineProcess`，面對高樹(如白楊樹)時常只砍下半截留下浮空樹幹，後續又選中懸空原木反覆 `PATH_BLOCKED`；高處原木砍下後也容易卡在樹葉上無法撿取，迫使 AI 用 `build_blueprint` 搭臨時階梯並逐格敲葉子。
  - **待辦** 目標為原木(`#logs`)時改為整棵樹由下往上清理：找接地樹幹砍完可及範圍，上方仍有連通原木時自動 1×1 墊腳清完再拆回墊塊(不留浮空樹幹)；撿掉落物時若目標物品停在上方且正下方為 `#leaves`，主動敲掉托住它的樹葉格；補高樹砍伐與撿取遊戲測試。

- [ ] **R92. `build_wall` 只填空氣格導致城牆夾雜天然泥土**
  - **位置** `Tools`(`build_wall`)、`BuildPreflight`
  - **現況** `build_blueprint` 與 `build_house` 會自動由上往下清理擋路的天然方塊再砌建材，唯獨 `build_wall` 走 `!design.blueprint()` 分支只填空氣與花草，在有地形起伏處蓋城牆會把泥土/草方塊夾進牆面，被迫額外分層 `clear_area` 重砌。
  - **待辦** 替 `build_wall` 加上 `clear_natural` 選填參數(建議預設 `true`，複用 `BuildPreflight` 現有天然方塊清場規則，仍嚴格保護人造與他人方塊；填坑不挖地時可傳 `false`)，並補對應測試。

- [ ] **R84. 畜欄進出門時貼在門邊的牲畜偶爾溜出欄**
  - **位置** `LivestockTask.waitGateClear`、`PenDoor.close`、`PenGate`、`TaskGameTest/livestock_cull_keeps_breeders`
  - **現況** 開門前會等門邊 2 格內的欄內牲畜走開(最多 5 秒)，但站著不動的牲畜等不走；門開著時牠走到門板上，人出去後關門前等門板讓開的 2 秒內就晃出去。關上時身體已碰到門板的牲畜也擋不住(原版碰撞略過已重疊的形狀)。這個測試約 1/12–1/25 場回報 `escaped=1`。
  - **待辦** 讓門邊不動的牲畜離開門口(例如進出前把牠擠開或引開)，或關門後發現有牲畜跑出去時把牠趕回欄裡；修好後讓這個測試穩定通過。

- [ ] **R67. 藍圖支援床等雙格家具**
  - **位置** `GAMEPLAY.md` §3.6、`build_blueprint`
  - **現況** 藍圖支援門，但床等其他雙格方塊不能進藍圖，要另外用 `place_block` 放。
  - **待辦** 讓藍圖儲存與施工支援床(含朝向與頭尾)，拆除與續建時把兩格當成一件處理。

- [ ] **R68. 營火烤食物**
  - **位置** `GAMEPLAY.md` §3.4
  - **現況** 沒有放生食到營火上、等烤熟再撿回來的流程。
  - **待辦** 用附近已點燃的營火(或從背包放一座並點燃)烤生食，等熟後撿回並回報數量。

- [ ] **R70. 擺放物品展示框並放入物品**
  - **位置** `GAMEPLAY.md` §3.6
  - **現況** 讀得到展示框的物品與朝向，但擺不了展示框，也不會放入或旋轉物品。
  - **待辦** 把展示框貼在指定方塊面上並放入指定物品(例如在倉庫箱子上做分類標記)，可旋轉物品方向。

- [ ] **R72. 漏斗、發射器等功能性容器存取**
  - **位置** `GAMEPLAY.md` §3.7、§3.11、`chest`
  - **現況** `chest` 只接受 5 種箱子方塊。
  - **待辦** 讓漏斗、發射器、投擲器的內容能查看與放取，作為自動熔爐等基本紅石設施的前提。

---

## 架構與相依

- [ ] **R93. 分階段收斂 Baritone 相依並評估尋路器去留**
  - **位置** `Bari`、`BuildTask`、`BlueprintPlacer`、`MineTask`、`BuilderProcessMixin`、`CalculationContextMixin`、`ToolSetMixin` 及其他尋路 Mixin
  - **現況** 目前以 7 個 Mixin 掛在 `baritone-unoptimized-fabric` 內部類別上，涵蓋高階流程(`BuilderProcess`、`MineProcess`)與低階尋路/移動執行。`BuildTask` 目前為混用模式(純方塊層交由 `BuilderProcess`，精準朝向與高處屋簷交由 `BlueprintPlacer`)；各任務對 Baritone 的直接依賴多半為 `Goal*` 資料物件，以及散落各處的尋路閒置判斷(`!getCustomGoalProcess().isActive() && !getPathingBehavior().isPathing()`)。
  - **原則** 不 fork Baritone(LGPL-3.0)，僅以外部獨立 jar 搭配執行期 Mixin 使用；未來若改為自寫尋路器，須採 clean-room 從頭實作，不複製或對照改寫 Baritone 原始碼。現階段不為 `Goal*` 預建抽象層，避免在確定抽換前引入與實際語意不合的介面。
  - **待辦**
    1. 在 `Bari` 新增只看走路尋路是否閒置的輔助方法(區分含挖掘/建造的 `Bari.busy()`)，收斂各任務重複的狀態判斷。
    2. 處理 R91 時，先將砍樹與 `search=false` 局部挖掘抽離 `MineProcess`，順手移除 `CalculationContextMixin` 的 `rejectsMineTarget` 特判；`search=true` 因依賴 Baritone 的卸載區塊快取與 `exploreForBlocks`，暫留 `MineProcess`(保留 `ToolSetMixin` 的 `tool_match` 處理)。
    3. 以遊戲測試實測 `BlueprintPlacer` 與 `BuilderProcess` 蓋同一面純方塊城牆的耗時，視差距決定是否替無朝向要求的純方塊補上同站位批次連放，再完整移除 `BuilderProcess`、`BuilderProcessMixin` 與相關建造設定(`buildIgnoreExisting`、`breakCorrectBlockPenaltyMultiplier`)。
    4. 待 Baritone 縮減為純尋路器後，再依剩餘尋路 Mixin 的維護成本與 Minecraft 升版壓力，決定維持官方 jar+Mixin，或改採 clean-room 自寫尋路器。
