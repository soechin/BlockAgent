# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的具體缺陷/安全缺口、未定案設計取捨與明確待辦(修畢即清除)。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要。

---

## 修復順序

| 優先度 | 處理順序 | 排序依據 |
|---|---|---|
| 優先 | R76 | Claude 自動壓縮後回覆幾乎全轉英文，不符合提示詞要求的繁體中文。 |
| 優先 | R77 | 烈焰使者在高處時持盾仍持續受傷，打生怪磚會陣亡。 |
| 優先 | R79 | 地上的單格小火會觸發躲避，反覆打斷自衛與任務(與 R77 一起處理)。 |
| 優先 | R80 | 門口有壓力板時開門錯亂，進出據點會卡住。 |
| 後續改善 | R58 | 全副武裝對 2 骷髏與 2 殭屍會在開打初期誤判不划算而脫身(`group_geared` 失敗)。 |
| 後續改善 | R59 | 追擊喚魔者時常未命中本體就在惱鬼出現後脫身(`evoker_pursuit` 失敗)。 |
| 基地發展 | R81、R83、R67、R68、R70–R72 | 個別小缺口，依需要挑選。 |
| 待定設計 | R82 | 多人所有權規則一起討論時再定。 |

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

---

## 基地發展(生存前中期)

- [ ] **R81. 在畜欄裡餵食繁殖(`livestock(action=breed)`)**
  - **位置** `LivestockTask`、`Tools.livestock`、`GAMEPLAY.md` §3.5
  - **現況** `livestock` 只會宰殺與剪羊毛，繁殖要逐隻用 `use_on_entity` 餵，較大畜欄中央的動物走不到(同 `livestock` 解掉的進出欄問題)。
  - **待辦** 加 `action=breed`：進欄關門後成對餵食、收起食物再出欄。原版成年動物繁殖後的冷卻(`AgeableMob.age > 0`)在客戶端只同步是否為幼年，看不出誰還在冷卻，要另外記錄餵過的對象或以「餵了沒反應」判斷；`count` 以對數計，補遊戲測試。

- [ ] **R83. 欄外對欄內牲畜用 `hunt`、`use_on_entity` 時改指向 `livestock`**
  - **位置** `HuntTask`、`UseEntityTask`、`Tools.hunt`、`Tools.use_on_entity`
  - **現況** AI 不知道目標在畜欄裡時會用 `hunt` 或 `use_on_entity`(拿剪刀)處理欄內牲畜。兩者不會墊方塊翻欄，但走不進去時只回一般的走不到，不會提示改用 `livestock`。
  - **待辦** 開工前從目標腳下那格往外找封閉範圍(邊界只認柵欄、圍牆、柵欄門，設格數上限，純邏輯放 `core` 配 JUnit)；人在欄外且目標被圍住時，`hunt` 的非敵對動物與 `use_on_entity` 拿剪刀剪羊回 `PATH_BLOCKED`，附上偵測到的 `from`/`to` 提示改用 `livestock`。人已在同一個畜欄裡、`hunt` 的目標是敵對怪、`use_on_entity` 用 `livestock` 還不會的物品(餵食、擠奶等，見 R81)時照常執行。

- [ ] **R80. 門口有壓力板時開門錯亂**
  - **位置** Baritone 尋路時的開門動作、`CalculationContextMixin`(門口保留)、`RuleGuard.alwaysConsumesUse`
  - **現況** 木門內外放了壓力板時，進出門會錯亂。推測踩上壓力板已由紅石把門打開，尋路仍依原本看到的狀態再按右鍵，反而把門關上，門在開關之間來回，人卡在門口。
  - **待辦** 重現並確認原因；開門前先看門目前是否已開、是否由紅石供電，已開就直接通過，補門口有壓力板的遊戲測試。

- [ ] **R82. 他人畜欄裡的牲畜不受保護(未定案)**
  - **位置** `RuleGuard.isProtectedEntity`、`RuleGuard.canAttack`、`livestock`、`hunt`
  - **現況** 守門員只保護玩家、有主人的寵物、馴服的馬與村民；別人用柵欄圍起來養的牛羊不受保護，`livestock`、`hunt` 照樣可以進他人畜欄(柵欄門照一般門使用)宰殺。
  - **待定** 是否以畜欄柵欄或柵欄門的所有權(`ownership.json`)判斷牲畜歸屬、多人時擋下宰殺與剪毛，與多人所有權規則一起討論後再定。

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

- [ ] **R71. 讀取堆肥桶層數**
  - **位置** `GAMEPLAY.md` §3.3
  - **現況** 可用 `use_item` 逐次投入，但看不到目前層數與是否可收骨粉。
  - **待辦** 回報堆肥桶層數，滿了可以收骨粉時一併提示。

- [ ] **R72. 漏斗、發射器等功能性容器存取**
  - **位置** `GAMEPLAY.md` §3.7、§3.11、`chest`
  - **現況** `chest` 只接受 5 種箱子方塊。
  - **待辦** 讓漏斗、發射器、投擲器的內容能查看與放取，作為自動熔爐等基本紅石設施的前提。
