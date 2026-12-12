# BlockAgent 待辦與已知問題

> 只放還沒做的事：哪裡不對、要做什麼、怎樣算做完(寫法見 [DEV_RULES.md](DEV_RULES.md) §8)。玩法上的空缺記在 [GAMEPLAY.md](GAMEPLAY.md)。

---

## 順序

1. **測試成本**(先於重構：跑遊戲測試的時間是開發的主要成本)：依序 R122(畜欄卡門待重現、撿拾等待未單獨驗證)、R118(任務流程不進遊戲的測試)、R119(未驗證常數的依據)、R120(完整回歸的耗時)、R121(驗證入口的缺口)。
2. **架構重構**：R93(換掉 Baritone)。R94–R96、R100 各剩幾個小項，隨 R93 或在它之後處理。
3. **重構之後**：處理 R101 與戰鬥的缺口(R105–R107)，用 `bin/flaky-rate` 量修前修後的通過率。
4. **依需要挑**：R84、R102、R103、R109、R110。
5. **玩法缺口的候選**(內容在 [GAMEPLAY.md](GAMEPLAY.md))：營火烤食物(§3.4)、床等雙格家具進藍圖與擺放物品展示框(§3.6)、漏斗與發射器等功能性容器(§3.7)。

不做的事：讓 Minecraft 常駐並熱替換程式(啟動到第一個情境只要十幾秒，省不到什麼)、兩套尋路器在背景同時算路互相比對(路徑不同是常態，差異無法判讀)、先蓋通用的事件重播平台、再提高加速倍率。

---

## 測試成本

原則：

- 不進遊戲的測試能直接用原版類別與演算法(如 AABB、VoxelShape、Vec3)就直接用，避免複製原版行為。測試跑的是主程式的決策程式碼，只替換外部環境(時鐘、導航、伺服器回應、世界)；替身的行為要有依據(原版程式碼或記錄下來的時序)，每個主題至少留一個遊戲測試確認替身與遊戲一致。
- 偶發失敗先查對遊戲機制的理解有沒有錯([DEV_RULES.md](DEV_RULES.md) §2)，再考慮調等待時間、容錯距離或重試次數。

- [ ] **R118. 具體任務的流程只能進遊戲驗證**
  - **位置** `FarmTask`、`game/act` 的 `PlaceBlock`、`UseBlock`、`UseItemAt`、`src/test/java/blockagent/game/tasks`(`TaskHarness`、`ProbeTask`)、`TaskAcceptance` 的 `@farm`
  - **現況**
    - 排程器的生命週期(開始、暫停與恢復、逾時、取消、換任務、與反射交接通道)已經能用 `TaskHarness` 不進遊戲驗證，原版的標籤與物品元件用 `Vanilla.boot()` 也讀得到。但具體任務還跑不起來：`FarmTask` 約 50 處直接讀 `ClientLevel`、`LocalPlayer` 與背包，動作(`PlaceBlock`、`UseBlock`、`UseItemAt`)直接點遊戲。
    - 所以任務流程的邊界情境(確認延遲或被拒、被接管後交還、材料用完、取消時的收尾)仍然只有遊戲測試驗得到，遊戲裡也很難安排這些時序。
    - 讀程式看到兩處可能的缺陷，還沒重現：被接管後交還時，`sow` 的 `PlaceBlock.unlessAlready` 只看方塊是不是同種作物就計入 `planted`，不管是不是伺服器確認過、是不是別人種的；`nextWell` 恢復時看到洞裡有水就計入 `water_placed`。
    - `FarmTask` 沒有覆寫 `tidy`，撿拾與出欄寫在流程最後；取消或逾時時不會撿、不會出欄、挖到一半的水洞也不補。這是不是要的行為沒有定義。
    - `@farm` 18 個情境的本體合計約 25 秒，其中 9 個跑 `FarmTask`。這一項做完後遊戲測試的時間不會明顯變短；效益是新的邊界情境不必再寫成遊戲情境，以及改任務邏輯時不進遊戲就能發現錯誤。
  - **待辦**
    1. 讓真正的 `FarmTask` 在 `TaskHarness` 裡跑：它讀世界、玩家位置與背包的地方改經介面，正式版本讀遊戲，測試版本是稀疏的方塊表(原版 `BlockState`、`FluidState`)與背包。測試的世界分成「客戶端看到的」與「伺服器確認的」，伺服器的回應由測試排定在第幾 tick 到達；替身只記錄任務要求的操作與送回排定的回應，不替任務做決定，沒排定的操作讓測試失敗。不把流程搬到另一個類別。
    2. 一格田的完整流程(走到田邊、鋤地、等回報、播種、等確認、撿拾、出欄、結案)，至少涵蓋：已經是耕地、上方有草、只有客戶端預測、耕地與上方方塊的回報順序互換、種子不足、鋤頭消失、播種被拒、播種逾時、等待時被接管、交還時作物已存在、取消與逾時。把 `tillConfirmed` 的等待拿掉時要有測試失敗。
    3. 把 `PlaceBlock`、`UseBlock`、`UseItemAt` 點遊戲的那一層也換成可控制的出口，讓確認、被拒、意外開容器與逾時測到的是正式的動作程式碼；再補灌溉(沒有桶、空桶取水、水洞漏水、倒水被拒後補洞、背包滿)。
    4. 用上面的測試重現或排除現況列的兩處可能缺陷；定下取消與逾時時該不該撿拾、出欄與補洞，並寫成測試。
    5. `@farm` 每條底線列出由哪個不進遊戲的測試驗決策、哪個遊戲情境驗原版互動；兩邊都有之後才合併重複的遊戲情境(候選：`till_refills_bucket` 併入 `till_preserves_flowing_water_supply`、縮小 `till_skips_leaking_well` 的場地)。伺服器真的拒絕倒水(`till_restores_well_after_rejected_water`)與穿門(`farm_fenced_field_through_gate`)留在遊戲裡。
    6. 下一個任務先做 `HarvestTask`(它共用 `FarmTask.seedFarmland`)：需要重寫另一套世界或動作替身，就表示介面切錯了，回頭改。
  - **完成條件** 真正的 `FarmTask` 從開工到結案有不進遊戲的測試，涵蓋待辦 2、3 列的情境；兩處可能缺陷有結論；`@farm` 每條底線都對得到兩層測試；`HarvestTask` 用同一套替身跑得起來，或寫明做不到的原因。

- [ ] **R119. 標「未驗證」的常數還沒有找依據**
  - **位置** `src/main` 中註解含「未驗證」的常數(約 75 處，`grep -rn "未驗證" src/main/java`)
  - **現況** 這些常數只有標籤與一句估法，沒有查過。集中在 `HerdTask`、`LivestockTask`、`PenDoor`、`FarmTask`、`DigTunnelTask`、`FishTask`、`DepositTask`。
  - **待辦** 逐一分類並處理，每個常數的註解寫明屬於哪一類與依據([DEV_RULES.md](DEV_RULES.md) §9)：
    1. 原版有對應的規則：引用類別與方法，數值改成直接讀原版或與之一致。
    2. 能用幾何或物理推導：寫出公式，補邊界測試。
    3. 等待、逾時、重試的期限：先看能不能改成等一個可驗證的結果(確認成功、明確拒絕、世界變了)而不是等時間；不能的用不進遊戲的測試掃過各種延遲與順序，找出互相衝突或永遠用不上的。
    4. 取決於動物、戰況等實際互動：用 `bin/flaky-rate` 或 無圖形伺服器的 `PenExperiment`([DEV_RULES.md](DEV_RULES.md) §4)量，寫下量到的數字。
    5. 純粹的策略或顯示取捨：寫明目標與代價，改標「設計取捨」。

    先做偶發情境會經過的路徑(穿門、帶動物、種田的確認)。只換標籤不算處理。
  - **完成條件** `src/main` 沒有標「未驗證」的常數：每個不是有原版出處、公式或量測數字，就是標明為設計取捨。

- [ ] **R120. 完整回歸仍要 8 分鐘；同時跑多個客戶端還不是 `bin/verify` 的選項**
  - **位置** `bin/verify`、`runClientGameTest`
  - **現況** 完整的遊戲測試在 10 倍速下約 8 分鐘，幾乎全在情境本體。電腦平常還有別的工作在跑，測試不會獨佔機器。同時開多個客戶端只試過一次，當時另有遊戲與建置在執行，1、2、3 個客戶端分別是 157.8、167.7、181.9 秒，沒有變快。本體最久的情境(`realistic_end_island` 約 39 秒)沒有檢查過時間花在哪裡。
  - **待辦**
    1. `bin/verify` 加一個選項把情境依歷史耗時分給 N 個客戶端同時跑(各自的遊戲目錄與輸出檔)，預設關閉；報告照常合併。
    2. 用 2 個客戶端簡單跑一輪完整回歸，記下總時間、各自的 tick 速度與失敗數，寫進 [DEV_RULES.md](DEV_RULES.md) §4 的用法說明，不要求閒置時的嚴格量測。
    3. 本體耗時前十名的情境逐一看時間花在哪，能縮短而不削弱驗證的就改。
  - **完成條件** `bin/verify` 有同時跑多個客戶端的選項且跑得完；文件有一輪實測的數字；耗時前十名的情境都看過。

- [ ] **R121. `bin/verify` 的對應表涵蓋不到底層，失敗不會自動重跑**
  - **位置** `bin/verify` 的 `GROUPS`、`failed` 模式
  - **現況**
    - 只有 17 個套件有對應的題庫。改到 `game/act`、`game/step`、`game/scan`、`game/tools`、`game/tasks` 根目錄(如 `PenDoor`)、`core/world`、`core/body`、`mixin`、測試程式或建置設定都退回完整回歸。
    - 有情境失敗時要再手動執行 `bin/verify failed`；報告不分已知偶發(R101)與新失敗。
    - `bin/verify full` 沒有實際跑完的紀錄，延後到原速的情境在完整回歸裡是否正常還沒看過。
  - **待辦**
    1. 上列套件各自決定對應哪些題庫；底層(`game/act`、`game/step`)對應到用得到它的幾份題庫的聯集，確實無法界定的才留給完整回歸。
    2. 失敗的情境自動重跑一次，報告分開列首次失敗、重跑結果，以及它是否在 R101 的已知清單裡。
    3. 跑一次 `bin/verify full` 並確認報告。
  - **完成條件** 改動 `game/act` 或 `game/tasks` 根目錄的檔案時不必跑完整回歸；失敗的報告看得出是已知偶發還是新失敗；`bin/verify full` 跑完且沒有已知的加速失敗。

- [ ] **R122. `livestock` 偶爾卡在門格走不出畜欄，原因不明；撿收成的等待沒有單獨驗證**
  - **位置** `PenDoor.toFarSide` 與 `cannotPass`、`UseBlock.serverConfirmed`、`HarvestTask.BREAK_PICKUP_TICKS`、`TaskGameTest/livestock_shear_5x5`
  - **現況**
    - `livestock_shear_5x5` 在 10 倍速下偶爾(49 次裡 2 次，之後 120 次沒有再出現)在出欄時以 `PATH_BLOCKED`、`phase=exit`、「cannot walk out of the pen through the gate」結束，人停在門那一格，門開著(門沒關是後果，R109)。位置與訊息符合 `PenDoor.toFarSide` 裡「身體已在門格、自己按前進鍵往前擠」那一段滿 `DOORWAY_MAX_TICKS` 仍沒過去。`LivestockTask` 的出欄與種田共用 `PenDoor.cross`，不缺門格的處理。
    - 原因沒有證據。兩個假設：被門格裡的動物擋住；身體偏一邊、肩膀頂在門旁的柵欄上(開著的柵欄門沒有碰撞，兩旁的柵欄有，javap 26.3 `FenceGateBlock.getCollisionShape`)。試過「還沒過門中線且身體超出開口時先對準門心」的走法，60 次對 60 次看不出差別，沒有採用。
    - 過不了門時行動記錄會多一筆 `gate_blocked`(卡在 `approach` 或 `push`、人的位置、門格裡的動物數)，`livestock_shear_5x5` 失敗時測試會印出當次的行動記錄。
    - `HarvestTask.BREAK_PICKUP_TICKS` 從 20 加到 40 tick 是與補鋤、出門的修正一起測的，分不出小麥沒撿齊是哪一項解決的。
  - **待辦**
    1. 不主動追卡門：下次出現時看 `gate_blocked` 那一筆，`animals_in_gate` 大於 0 就是被動物擋住(併入 R84 的處理)，等於 0 且位置貼著門格邊緣就是卡柵欄(改走法並補不進遊戲的測試)。
    2. `BREAK_PICKUP_TICKS` 改回 20 重複跑 `farm_fenced_field_through_gate` 20 次，確認沒撿齊是否重現；需要 40 就寫下量到的數字，不需要就改回。
  - **完成條件** 卡門的原因有 `gate_blocked` 的紀錄佐證並已處理，或連續三次完整回歸都沒有出現後刪除該項；`BREAK_PICKUP_TICKS` 的註解有單獨量測的數字。

---

## 架構重構

進度以 `LayeringTest` 與 `LegacyPrimitivesTest` 的基準檔衡量([DEV_RULES.md](DEV_RULES.md) §4)。重構期間：

- **對外契約不變**：`tools-snapshot.json`、`prompts/`、事件、錯誤碼、反射名稱，以及 [SPEC.md](SPEC.md) 的安全紅線與共用數值都不動。
- **要改內部決策時先寫情境**：先把「這個局面下應該做什麼」整理成情境表並經確認，再照情境表實作，以情境單元測試、底線遊戲測試與基準對照驗收。
- **新功能只加在已搬完的領域**；途中發現的缺陷另開條目，不混進重構提交。
- **不再加深 Baritone**：R93 完成前不新增 Baritone Mixin；鐵門通行(`MovementMixin`、`MovementTraverseMixin`、`IronDoorSupport`)原樣保留到 R93 一併刪除。

- [ ] **R93. 以自寫尋路器換掉 Baritone**
  - **位置** `game/nav/baritone`、7 個 Baritone Mixin、`IronDoorSupport`、`build.gradle` 的 Baritone 相依、`README.md` 安裝步驟、[SPEC.md](SPEC.md) §1
  - **現況** Baritone 僅用於點對點尋路移動，但修尋路問題時常得反編譯它、推測內部行為；另以 7 個 Mixin 掛在它的內部類別上，其中鐵門通行等於外掛一種新的移動方式。它照真實時間算路，結果隨機器快慢與測試加速倍率改變。
  - **原則** 不 fork Baritone(LGPL-3.0)；自寫採 clean-room 從頭實作，不複製或對照改寫 Baritone 原始碼。行為規格來自原版機制([DEV_RULES.md](DEV_RULES.md) §2 的 `javap`)與導航驗收題庫(`NavAcceptance`)。
  - **待辦**
    1. `core` 純邏輯尋路：以方塊格快照介面為輸入的 A*，移動方式含平走、斜走、上一格、下一格、墜落、墊高、往下挖、游泳、梯子與藤蔓、門與柵欄門、有開關的鐵門；挖與放的成本、禁區與危險成本全部來自 `PathPolicy`，方塊特性來自知識表。以合成地形做單元測試。
    2. 算路的預算數展開的節點，不數毫秒，讓同一個局面在快慢不同的機器與加速的測試裡算出同一條路；鄰居的展開順序與同分節點的先後固定，不依賴集合的迭代順序。
    3. 算不出路時分清原因並回報：確定沒有路、預算用完、碰到未載入的區塊、缺墊腳材料、路徑因世界變動失效、照著走卻走不過去；另留展開的節點數、各種被拒原因的次數與離目標最近的位置供除錯。任務自己的失敗原因仍由任務回報(R103)。
    4. 世界快照提供不可變的區塊資料供尋路執行緒讀取(同時是方塊的共用查詢入口)，規矩的判斷(`RuleGuard.canPathBreak` 現在在尋路執行緒上讀 `Minecraft.getInstance().level`)也改讀快照；路徑分段計算，走進未載入區塊前重算。
    5. 執行端透過 `Body`、`Hands` 行動，挖與放使用帶結果的動作；偏離路徑或前方變動時重算。
    6. 開發用設定切換兩個實作，以導航驗收題庫、相關遊戲測試與戰鬥標準題庫並排對照結果(到了沒、耗時、受傷、挖與墊的方塊數、卡住次數；違反保護規矩必須為零)。
    7. 對照通過後刪除 Baritone 相依、7 個 Mixin、轉接套件與啟動時的類別檢查，更新 `README.md` 與 [SPEC.md](SPEC.md) §1。
  - **完成條件** 專案不再引用 `baritone.*`；安裝只需本模組與 Fabric API。

- [ ] **R94. 剩下的種類判斷收進知識表**
  - **位置** `LegacyPrimitivesTest` 的怪、方塊、物品「種類特判」
  - **待辦** 處理完一列就刪掉。

    | 在判斷什麼 | 在哪裡 | 去處 |
    |---|---|---|
    | 書、桶、打火石等一處一用的道具 | 各任務與工具 | 物品知識表 |
    | 不死圖騰、牛奶 | `TotemRefill`、`Hands` 挑副手、`CombatSensing`、`SurvivalScan` | 成為物品知識的一類後改查表 |
    | 門框與傳送門方塊還在不在 | 三個傳送門任務 | 改問 `PortalScan` |
    | 講台、堆肥桶、拉桿 | 工具 | 隨 R95 |
    | 鐵門 | `IronDoorSupport` | 隨 R93 刪除 |
    | 腳下或釣點是不是水 | 任務 | R93 的方塊查詢入口 |
    | 對怪的 `instanceof` | `Combat`、`CombatSensing` 等 | 多數是讀當下狀態或戰術分支；逐一分出種類固定的特性收進 `MobTable` |

  - **完成條件** 剩餘的種類判斷都在知識表或它的轉接點。

- [ ] **R95. 工具的出手改用帶結果的動作**
  - **位置** `ActionTools`、`EntityTools` 的 `place_block`、`use_block`、`use_item`；`Moves` 的對方塊出手(`useOn`、打滅腳邊的火)
  - **現況** 這些工具直接呼叫 `gameMode` 送出，再各自等伺服器、各自判斷成敗(`place_block` 自己等 `confirmPlacement`)；工具沒有每 tick 驅動動作的地方。
  - **待辦** 給工具一個每 tick 驅動動作的地方，改用 `PlaceBlock`、`UseBlock`、`UseItem`。
  - **完成條件** `OwnershipTracker.confirmPlacement` 的呼叫端只剩 `PlaceBlock`；`LegacyPrimitivesTest` 的「直接出手」只剩讀遊戲模式、創造模式拿物品與容器輸入。

- [ ] **R96. 身體控制的收尾**
  - **位置** `game/act/Moves`、`game/act/Body`、`Reflexes.Kind`、各任務的走路段
  - **待辦**
    1. 視角併入 `Body`，拿掉 `Moves.beforeAim` 這個靜態鉤子(`game/act` 與 `game/nav` 同層不能互相引用，轉頭前要停下導航只能靠它)。約 65 個呼叫端有三分之一是只拿得到 `mc` 的靜態方法，要先讓那些類別由建構子拿到自己需要的東西(R100)。
    2. 實際並行的只有邊走邊吃：只有進食收窄成只拿手，只有 `goto` 的走路段宣告空著手走路。其餘任務空著手走路的段落逐一宣告通道，其餘反射逐一收窄(防摔只要視角與手、躲爆炸不用手)；各自確認那一段真的用不到那個通道再宣告。
    3. 「直接換物品」剩兩處：`CombatArchery` 射完弩後切走快捷列格、`Inv.unequip` 卸下副手。
  - **完成條件** `Moves` 拆完；「直接換物品」歸零。

- [ ] **R100. 收尾**
  - **位置** `game/step/Kit`、`game/tools/ToolHost`、`ToolDef`、`core/combat/Approach`、`Combat.Now`
  - **待辦**
    1. `Kit`(約 20 個底座)與 `ToolHost` 是整組給出去的；視情況拆小，讓各類別只拿自己需要的。
    2. 工具的參數解析、事前檢查與建立任務寫在同一個 lambda，參數沒有解析後的記錄。等有要單獨測參數解析或共用解析結果的使用者再做；`tools-snapshot.json` 逐字不變。
    3. `Combat.Now` 的來襲、站位、盾向與換目標仍記在可變欄位，因為它們接在 `reach` 的記帳之後，順序一動行為就變；各自收成算好就不變的結果，動到記帳順序時以戰鬥標準題庫對照。
    4. `Approach` 的 6 個函式是只有一個呼叫端、把一長串布林值相與的條件(參數最多 9 個)；視情況改成讀一份處境(同 `Tactics.Situation`)。
  - **完成條件** `layering-baseline.json` 為空；`legacy-primitives.json` 全部歸零或只剩底座內部；`ToolsSnapshotTest` 通過且快照檔無差異。

---

## 測試穩定度

- [ ] **R101. 時過時不過的遊戲測試情境**
  - **現況** 下列情境在沒有改動時也會偶爾失敗，多數是戰況本身的變異。加速下固定失敗的情境另列在 [DEV_RULES.md](DEV_RULES.md) §4。通過率用 `bin/flaky-rate <情境> --repeat 10` 量。

    | 情境 | 失敗時的症狀 | 線索與待辦 |
    |---|---|---|
    | `MobCombatGameTest/mixed_nether` | 舉盾時仍被烈焰使者的火球點燃；被著火的殭屍打到而著火；剩一隻沒處理就收手 | 三種各自是戰術缺口還是可接受的變異；可接受的改成統計式斷言(重複數次、要求通過率) |
    | `MobCombatGameTest/evoker_pursuit` | 沒打死喚魔者：惱鬼一出現就轉去防守(`guard_pursuer`、`wait_for_flyer`)，打到本體的時間拖得很長；或打一陣子後判定打不贏而脫身。另有整場沒打到本體、原因不明的一種 | 惱鬼纏身時要不要仍優先壓本體；脫身後放著會持續召喚的怪怎麼處理；沒交手的那種等測試印出的診斷(喚魔者的位置、目標、視線與行動記錄) |
    | `RangedGameTest/bow_kite_lava`、`bow_kite` | 殭屍全程沒靠近，沒有機會邊退邊射 | 查殭屍為什麼不追 |
    | `DragonGameTest/realistic_end_island` | 收尾時被龍拍飛摔死；走到射無籠水晶的位置時站進龍息，`shoot` 一開始就被躲龍息反射打斷，測試不會重射 | 收尾時離龍的距離與落點。用 `-PtestRepeat` 重複時第二次起無籠水晶已被射掉而失敗，不算缺陷 |
    | `DragonGameTest/enderman` | 低血開局先進食，60 秒內沒打死 | 失敗時印出終界使者的位置與交手記錄 |
    | `DragonGameTest/gateway_trip` | 用 `-PtestRepeat` 在同一個世界重跑時，第二次起要墊高到門下的站位卻原地卡住，被脫困反射(`stuck_10s`、`unstuck_failed=3`)打斷 | Baritone 的走位，隨 R93 |
    | `DragonGameTest/melee_crystal_on_pillar` | 放好掩體後停在出手階段，60 秒內沒打掉水晶 | 未查 |
    | `MobCombatGameTest/ghast_no_bow` | 30 秒內沒有進入自衛 | 失敗時印出地獄幽靈的目標與距離 |
    | `MobCombatGameTest/piglin` | 弩手豬布林走到 7.3 格才觸發自衛(應在 8 格外) | 未查 |
    | `MeleeGameTest/flank_melee` | 打完骷髏與殭屍後，被背後著火的殭屍打到而著火 | 查是哪一下沒擋到 |
    | `RangedGameTest/bow_button` | 箭落在預期的那一格，按鈕卻沒被觸發 | 查是箭擦過按鈕的碰撞箱，還是測試看按鈕狀態的時機 |
    | `ItemGameTest/smithing_trim` | 重複紋飾被拒後材料沒算回背包(多組一起跑時) | 未查 |
    | `TaskGameTest/herd_lead_into_pen` | 牛沒進圍欄(約 1/20)：`lost=stuck_outside`、`stopped=out_of_leads`，出門時牛已在門外 | 未查：牛是在帶進欄的途中就沒跟進門，還是等 `settle` 時從開著的門走出去 |
    | `TaskGameTest/livestock_shear_5x5`、`livestock_breed_5x5`、`livestock_cull_keeps_breeders` | 有動物跑掉(`escaped=1`)；剪下的羊毛落在柵欄頂上而回報 `drops_left=`(約 1/40，例 `10,-59,1`) | 跑掉的見 R84；落在柵欄頂上的羊毛從欄內撿不撿得到未查，撿不到的話讓測試接受這種 `drops_left` |
    | `TaskGameTest/precious_tool_protection` | 10 倍速下單獨跑每次都失敗(挖地獄岩沒有優先用鐵鎬，或附魔鑽石鎬有損耗)；接在 `@mine` 其他情境後面時第 1 次通過、重複的幾次失敗 | 未查；先確認原速下會不會失敗，只在加速下失敗就列進 [DEV_RULES.md](DEV_RULES.md) §4 |
    | `TaskGameTest/shear_collects_wool` | 剪下的羊毛掉在羊的斜後方，3 秒內沒撿到就以 `PATH_BLOCKED` 結束(原速也會，約 1/10) | 未確定：測試把羊設成 `NoAi`(推不動)，推測人被羊擋住繞不過去 |

  - **完成條件** 完整的 `./gradlew runClientGameTest` 在沒有改動時連續數輪全數通過。

- [ ] **R105. 戰鬥標準題庫的地獄情境常被豬布林蠻兵打死，單跑一次的對照沒有鑑別力**
  - **位置** `NaturalCombatGameTest/nether_mixed_ambush`(`-PtestSeed=standard`)、`bin/compare-combat-benchmark`、`Combat` 對豬布林蠻兵與凋零骷髏的近戰
  - **現況**
    - 同一個種子大約三到四場死一場，死法相同：開打後 4–6 秒內，轉去打先到的凋零骷髏時，蠻兵從盾擋不到的方向補上；蠻兵跑得比人快，判定跑不掉，不會撤退。
    - 連跑 6 場的死亡數在 1–3 之間擺動，要 18 場以上才看得出兩個版本的差別。
    - 題庫預設每個情境只跑一次，死掉的場次仍記成通過(只記數字)。龍戰不能重複：第二次起主島上已經沒有龍，情境直接失敗。
  - **待辦**
    1. 標準題庫預設就重複數次(森林各種子的變異還沒量過，先量再定次數)；龍戰先改成每次重新生成龍。
    2. 兩隻近戰怪從不同方向到時先退到兩隻都在盾前的位置，或先處理打得最痛的那隻：先在 `TargetingTest`、`ShieldFacingTest` 補成情境再改規則(底線：滿血滿裝不該在 6 秒內被打死)。
  - **完成條件** 這個情境重複 20 次不死；題庫對照以多次的統計為準。

- [ ] **R106. 戰鬥估算用的三個怪物數值不準**
  - **位置** `core/entity/MobTable` 的 `shieldBlocks`、`rangedShieldable`，`CombatSensing.rangedPressure`，`Inv.weaponStats`
  - **現況**
    - `MobTable` 有兩個意思相近但名單不同的欄位：`shieldBlocks`(舉盾判斷用)與 `rangedShieldable`(估停手線用)，差在伏守者與地獄幽靈。
    - 估射手壓力時所有骷髏類都當成每 40 tick 一箭(困難 20)；沼骸與旱骸實際是 70 tick(困難 50，`getAttackInterval`)，壓力被高估。射擊間隔還不是 `MobTable` 的欄位。
    - 估自己的近戰傷害時沒有算身上的虛弱效果(攻擊 −4；旱骸的箭給 600 tick)：虛弱時空手與木劍打不出傷害、石劍 1、鐵劍 2，勝算與停手線仍照原本的傷害算。
  - **待辦** 三項都會改變行為：先各補成 `PostureTest`、`TargetingTest` 的情境再改；兩個盾欄位併成一個，射擊間隔進 `MobTable`，武器傷害扣掉虛弱。
  - **完成條件** 三個數值各有一個出處，對應的情境測試通過，戰鬥標準題庫不低於基準。

- [ ] **R107. 龍停在噴泉上時，龍息擋在人和近戰站位中間**
  - **位置** `DragonFight.perched`、`DragonFight.meleeSpot`、`DragonFight.step`、`DragonFight.Now.can` 的 `HANDLE_HAZARD`、`Hazards.predictedFlame`、`DragonGameTest/perch_podium`、`NaturalCombatGameTest/end_dragon_fight`
  - **現況**
    - 原版(26.3 `javap`)：停著時一輪是掃視 25 tick(會轉向玩家)、吼叫 40 tick、噴火 200 tick(第 10 tick 龍息落地，雲再等 20 tick 才生效)，噴滿 4 次起飛。停著時箭無效，頭和脖子都吃全額近戰傷害，累計超過 50 點也起飛。龍息落在頭前 2.5 格、半徑 5，頭在龍身中心前 6.5 格，所以龍身中心 4 格內永遠噴不到。
    - 噴泉凹槽(柱腳，比柱頂低 4 格)在那 4 格內，而且咬不到、也在翅膀範圍下面，龍面向自己時伸手打得到脖子。現在的站位只在頭的周圍找(往下 3 格，凹槽不在範圍內)。
    - 吼叫一開始，預測的噴火範圍罩住站位，`HANDLE_HAZARD` 把人往外帶。之後龍息擋在人和龍之間，`step` 一步一步挑方向繞不過去，停在雲外等約 12 秒；雲散後龍轉向人的新位置，走過去砍 2–5 下又到下一次吼叫。有的場次整段停棲一下都沒砍到，或踩進龍息被 `breath_avoid` 拉出來。
    - `step` 不會跳：走進凹槽後爬不上一格高的邊。
    - 標準題庫的龍戰(龍從 60 HP 開始、120 秒上限)因此取決於降落前射中幾箭；逾時的場次都是停棲時砍不到。
    - `perch_podium`(只在 `-PtestCase` 點名時跑)重現這個場地；人碰巧走進凹槽時會通過。
  - **待辦**
    1. 停棲時站位先找柱腳的安全區(龍身中心水平 2.5 格內：4 格減挑落腳點的 1.5 格)，往下找到 4 格；排除終界傳送門方塊(龍重生的場次，凹槽裡是啟動的出口門)。
    2. 預測的噴火還沒落下、來得及衝進站位時直接穿過去，不當成現在的危險；來不及或雲已落下時挑雲外一圈上的繞行點走過去，不停在雲外等。
    3. `step` 遇到一格高的台階會跳。
  - **完成條件** `perch_podium` 重複 10 次都通過並改成每輪都跑；題庫的龍戰連 10 場都在 120 秒內打死。

---

## 已知缺陷

- [ ] **R84. 畜欄進出門時貼在門邊的牲畜偶爾溜出欄**
  - **位置** `LivestockTask.gateCrowded`、`PenDoor.close`、`PenGate`、`TaskGameTest/livestock_cull_keeps_breeders`
  - **現況** 出門前 `PenDoor` 會把門口(`HerdPlan.DOORWAY_RADIUS` 內)的欄內動物擠開，最多 3 次，門開著就先從裡面關上；開門前再等門口的牲畜走開(最多 5 秒)；人過門後站好就關門。10 倍速下 5 個 `livestock_*` 情境 250 次裡仍有 4 次回報 `escaped=1`，看到的兩種：進欄時人從外面開門走進來，欄內的牛走進門那一格再出去(人在欄外擠不到牠)；出欄時羊在門旁的角落，另一側是柵欄，沒有擠開牠的走法，門一開牠就走進門格。關上時身體已碰到門板的牲畜擋不住(程式註解引 `VoxelShape.collideX`，未再核對)。
  - **待辦** 關門後發現開工時在欄內的牲畜到了門外，就把牠帶回欄裡(進欄、出欄兩種都接得住)。
  - **完成條件** `livestock_cull_keeps_breeders` 重複 25 次都通過。

- [ ] **R102. 挖自己的方塊被伺服器退回後，那一格不再算自己的**
  - **位置** `MultiPlayerGameModeMixin.blockagent$destroyReturn`、`OwnershipTracker.onSelfBroke`
  - **現況** 客戶端預測挖掉方塊的當下就從帳本移除所有權；伺服器沒收這一下(例如當時離太遠)把方塊退回來時，所有權沒有還原，之後守門員把它當成別人的。寫 `harvest_resumes_after_takeover` 時觀察到：剛送出挖掘就把人傳走，那株地獄疙瘩被退回後變成 `someone else's`，收割略過它。
  - **待辦** 伺服器回報那一格仍是原本的方塊時還原所有權(或等伺服器確認挖掉才移除)。

- [ ] **R103. `mine` 找目標與收尾的小缺口**
  - **位置** `MineTask.pickNextLocalTarget`、`MineTask.exhausted`、`MineFinish.nextGroundDrop`
  - **現況**
    - 目標的範圍以開工位置為準，掃描卻以人現在的位置為中心：被反射帶離超過 `radius` 後交還，範圍內明明還有目標，卻回報 `NOT_FOUND`。
    - 掉落物不在地面上時(例如浮在水面)一律當成「還在半空」，收尾只等它落地、不會走過去撿，等滿 15 秒就結束(讀程式碼得知，還沒有情境測試)。
    - 任務失敗或逾時不拆鷹架，只記給下一個建造任務。
    - 走不到、挖不掉、沒有站位三種原因最後都回報成「unreachable for Baritone」，訊息不反映真正原因。
  - **待辦** 掃描改以開工位置為中心(或兩者都掃)；浮在水面的掉落物照常去撿；決定失敗時要不要拆鷹架；走不到、沒有站位、挖不掉各自回報(後兩種是任務自己的原因，換掉 Baritone 也不會自動分開)。

- [ ] **R109. 趕牲畜與畜欄作業中途結束時不收尾，部分結果的回報不準**
  - **位置** `HerdTask`、`LivestockTask`、`PenDoor`
  - **現況**
    - 兩個任務被取消、逾時或中途失敗時都不收尾：門可能開著、栓繩可能還牽著、人可能留在欄內(兩個任務都沒有覆寫 `tidy` 與 `beforeTimeout`)。
    - `herd` 的門關不上時只記在 `stuckGates`，結果完全不提；`livestock` 有 `gate_open=true`。
    - `herd` 走不出圍欄時整個任務以 `PATH_BLOCKED` 失敗，即使已經帶進去一些。
    - `livestock` 一隻都沒做成時一律回 `PATH_BLOCKED`，即使原因是食物或剪刀用完。
    - 下列行為只有程式、沒有遊戲測試：開工前的各種拒絕(`herd` 全部、`livestock` 的宰殺與剪毛)、動物跟丟時的 `lost=`、提前停下的 `stopped=`(只測了 `lead_conflict`)、單隻做不成的 `skipped=`(只測了 `not_ready`)、掉落物彈到欄外的 `drops_left=`、開工時人已在欄內。施工與採礦的同類項目：清場失敗的 `not_cleared=`、裝不上門的 `doors_failed=`、拆不掉的 `scaffold_left=`、連續 20 秒沒進展、逾時前延長拆鷹架、工具中途壞掉、連續走不到的 `trapped`。
  - **待辦** 實玩遇到時再決定：中途結束要不要關門解繩、`herd` 要不要回報門沒關上、部分成功時該算成功還是失敗、一隻都沒做成時改回報真正原因。沒有測試的行為在出問題時補情境，並視重要性加進 `TaskAcceptance`。

- [ ] **R110. `barter` 走不到豬布林時回報成牠離開了**
  - **位置** `BarterTask.nextGold` 的 `WalkToEntity` 失敗分支、`BarterTask.conclude`
  - **現況** 走近豬布林的那一步失敗(算不出路、走不過去)時一律記成 `GONE`，一個都沒給成就回 `NOT_FOUND` 和「the piglin left or is out of range」，AI 會以為要換一隻，而不是去清路。寫 `barter_piglin` 時觀察到：房間剛挖好、客戶端還沒同步時，尋路照舊地形算不出路，豬布林明明在 7 格外。
  - **待辦** 走不到另記一個停下原因(例如 `unreachable`)，回 `PATH_BLOCKED` 並提示清路或走近。
