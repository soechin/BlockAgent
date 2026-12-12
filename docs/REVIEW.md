# BlockAgent 待辦與已知問題

> 只放還沒做的事：哪裡不對、要做什麼、怎樣算做完(寫法見 [DEV_RULES.md](DEV_RULES.md) §8)。玩法上的空缺記在 [GAMEPLAY.md](GAMEPLAY.md)。

---

## 順序

1. **測試成本**(先於重構：跑遊戲測試的時間是開發的主要成本)：依序 R112(量尺)、R113(驗證入口)、R114(平行執行實驗)、R115(不進遊戲的決策測試，連同三個缺陷)、R111 與 R117(常數的依據與模型差異)、R104(確認時序)、R116(無圖形伺服器，限時)。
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

- [ ] **R112. 遊戲測試的通過率會算錯，部分情境不能重複跑**
  - **位置** `TestKit.Arena.test`、`TestKit.Suite.run`、`bin/flaky-rate`、`ServerAndCreativeGameTest`
  - **現況**
    - `Arena.test` 先印 `[pass]` 才跑 `after`；收尾丟例外時同一次會同時有 `[pass]` 與 `[FAIL]`，`bin/flaky-rate` 以 `[pass]` 計數，算成通過。
    - `Suite.run` 不套用 `-PtestRepeat`，經它跑的情境(`left_world`、`creative_take`、`creative_movement_mining`、`creative_build_permissions`、`server_survival_latency`、`disconnected_by_kick`)指定重複也只跑一次。這些情境的伺服器與連線建在 `suite.run()` 外面，`disconnected_by_kick` 還會中斷連線，不能只包一層迴圈。
    - `bin/flaky-rate` 不檢查 Gradle 的結束狀態，也不比對要求的次數：跑到一半當掉時，表上只看得到「通過/開始」，看不出沒跑完。
  - **待辦**
    1. `[pass]` 移到 `after` 之後。
    2. `Suite.run` 的情境逐一決定：能重置的就重複、會破壞連線或世界的每次重建環境、不支援的在指定重複時明確拒絕並說明。
    3. `bin/flaky-rate` 的表加上要求次數與跑完次數，沒跑完時以非零狀態結束。
  - **完成條件** 收尾失敗的情境不計入通過；每個情境指定 `-PtestRepeat=N` 時不是跑滿 N 次就是明確拒絕；中途當掉的量測看得出來。

- [ ] **R113. 沒有依改動範圍挑測試、只重跑失敗情境的入口**
  - **位置** `bin/`、`TaskAcceptance.GROUPS`、`NavAcceptance`、`AGENTS.md` 的驗證指令、[DEV_RULES.md](DEV_RULES.md) §4
  - **現況**
    - 完整的 `runClientGameTest` 在 10 倍速下約 8 分鐘，幾乎全花在情境本體；單跑一份題庫(`@nav`、`@build`、`@mine`、`@herd`、`@livestock`)的本體只要十幾到幾十秒，但要跑哪些得自己判斷。
    - 題庫只涵蓋導航、施工、採礦、趕牲畜與畜欄；種田、戰鬥、反射、背包、所有權、連線沒有題庫。
    - 加速下固定失敗的情境([DEV_RULES.md](DEV_RULES.md) §4)每輪都亮紅字；有情境失敗時只能整輪重跑或手動點名。
  - **待辦**
    1. 補齊缺的題庫。
    2. 一個驗證入口：依 `git diff` 動到的套件挑題庫(認不出範圍就跑完整回歸)；只重跑上一輪失敗的情境；加速下固定失敗的情境自動改用原速跑；最後出一份保留首次結果與重跑結果的報告。對應以套件為單位，不逐檔列。
    3. `AGENTS.md` 的驗證指令與 [DEV_RULES.md](DEV_RULES.md) §4 改成引用這個入口。
  - **完成條件** 改動單一任務後的日常驗證在一分鐘內跑完；完整回歸的報告裡沒有已知的加速失敗。

- [ ] **R114. 完整回歸能不能分給多個 Minecraft 同時跑，還沒量過**
  - **現況** 縮短完整回歸本身只有同時跑這條路。加速時客戶端每幀只跑一個 tick，多個執行個體搶 CPU 與 GPU 後實際的 tick 速度可能下降，偶發失敗也可能變多。
  - **待辦** 依情境的歷史耗時分成 2 組與 3 組，各用獨立的遊戲目錄與輸出檔同時跑，量總時間、各自實測的 tick 速度(`[time]` 的 `rate`)與比單跑多出的失敗；依結果決定要不要併入 R113 的入口。
  - **完成條件** 有量測結果與採不採用的結論。

- [ ] **R115. 決策邏輯多半要進遊戲才驗得到；連同三個可用替身重現的缺陷**
  - **位置** `src/test/java/blockagent/game`(`FakeNav`、`WalkToTest`、`ActionTest`、`StepsTest`、`WaitEventsTest`)、`WalkTo.tick`、`TaskRunner.finish`、`Tools.awaitTask`、`FarmTask.till`
  - **現況**
    - 時鐘、導航啟停、動作的延遲確認與拒絕已有替身，但任務層級(伺服器回應的延遲與順序、被反射接管後交還、最小的假世界)沒有，任務流程的邊界情境只能靠遊戲測試碰運氣遇到。
    - `WalkTo` 的 `idleTicks` 只在出發與停下時歸零；導航停下後被重新啟動(例如反射交還)再停下時，先前的停頓會累加，可能提早判定走不到。`WalkToEntity` 在導航恢復時會歸零。
    - `TaskRunner.finish` 先發結案事件、寫行動記錄，最後才清 `pendingResult`；`Tools.awaitTask` 在這段空檔醒來時，會在同一個回應裡回結案事件與 `WAIT task_running`。
    - `FarmTask.till` 外層只等 `TILL_TICKS`(10 tick)就以 `untillable` 略過那一格，內層 `UseBlock` 的確認期限(`Confirm.BLOCK_USED`，100 tick)因此用不上；之後只看 `tillEcho.isDone()`，分不出收到回報還是逾時。這條路的症狀是 `untillable`，與 R104 的 `not_planted` 不同。
  - **待辦**
    1. 三個缺陷各先寫出不進遊戲的重現測試，缺的替身隨之補上，再修：`WalkTo` 在導航恢復時歸零；`awaitTask` 判斷還在跑之前先看這次送出的事件裡有沒有該任務的結案；`till` 的兩個期限合成一個，並分開處理回報與逾時。
    2. 之後新增的任務邊界情境(確認延遲、被拒、中途被接管、材料用完、取消)寫在這一層，遊戲測試只留底線。
  - **完成條件** 三個缺陷各有不進遊戲的回歸測試且已修正；改任務的決策邏輯時不必啟動遊戲就能驗證。對照相同驗證工作改前與改後的總耗時、啟動 Minecraft 次數與遊戲情境數。

- [ ] **R116. 動物行為的統計實驗能不能不開客戶端跑，還沒驗證**
  - **現況** 動物會不會溜出欄、門口會不會卡住這類結果取決於多條原版規則與亂數的互動，只能多次統計(R84、R101)，現在每次都要開完整的客戶端。模組是客戶端模組，沒有客戶端就沒有它控制的玩家，伺服器端能測的只有動物自己的行為。
  - **待辦** 限時試作：用 Fabric 的伺服器端 GameTest 搭一個畜欄，以腳本移動的假玩家重現開門、拿食物的動作，量啟動成本與每秒能跑的 tick 數。不可行或不划算就放棄並刪掉這一條。
  - **完成條件** 有可行與否的結論。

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
    | `TaskGameTest/farm_fenced_field_through_gate` | 有一格沒種下；沒有收完撿齊 | 見 R104 |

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

- [ ] **R104. 種田與收割偶爾有一格沒種下、補種不成或卡住**
  - **位置** `FarmTask.sow`、`HarvestTask` 的補種、`game/act/PlaceBlock`、`PenDoor.shut`、`TaskGameTest/farm_fenced_field_through_gate`、`harvest_resumes_after_takeover`
  - **現況** 症狀有三種：
    - `till_and_plant` 回報 `planted=24/25 skipped=1 not_planted=<一格>`(每次不同格)：那一格鋤好了但播種的 `PlaceBlock` 沒有得到確認。
    - `harvest` 回報 `cannot_replant=<幾格>`；其中一次任務回報正常結束、沒有 `gate_open`，結束後約 60 毫秒伺服器上的柵欄門還開著。
    - `harvest` 30 秒內沒有收完撿齊(停在 `harvested=24/25`)。
    - 沒有查過是哪一種：伺服器沒收到那一下右鍵、拒絕了它，還是回報先後順序讓確認對錯了對象。行動記錄只有任務的開始與結果，沒有每一下動作的確認時序。
  - **待辦** 先讓 `PlaceBlock`、`UseBlock` 確認失敗時把送出與回報的時序寫進行動記錄，重複跑到重現後依記錄判斷原因再修；關門的確認改看伺服器回報的方塊，不看客戶端預測的狀態。
  - **完成條件** `farm_fenced_field_through_gate` 重複 20 次都通過。

- [ ] **R117. 門口讓路的站位只算水平距離，原版的引誘停止距離是三維的**
  - **位置** `HerdPlan.nudgeSpot`、`HerdTask.unjam`
  - **現況** 原版 `TemptGoal.tick` 以 `mob.distanceToSqr(player)`(含高度)與停止距離比較；`nudgeSpot` 只用 X、Z，`unjam` 傳進去的也只有 `getX()`、`getZ()`。站位與動物有高度差時兩者不一致：水平 2.3 格、高一格時實際是 2.51 格，超過 `TEMPT_STOP_DISTANCE`(2.5)，預期會停下讓路的那隻其實繼續跟。`NUDGE_MARGIN`(0.2)擋不住一格的落差。還沒有證據顯示它造成了現有的偶發失敗。
  - **待辦** 先在 `HerdPlan` 的單元測試補有高度差的情境，再改成三維距離；改完看 `JAM_TICKS`、`MAX_NUDGES` 是否還需要現在的值。
  - **完成條件** `nudgeSpot` 的距離算法與 `TemptGoal` 一致，有高度差的情境測試通過。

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

- [ ] **R111. 只寫「經驗值」的常數沒有量測紀錄**
  - **位置** `src/main` 中註解含「經驗值」的常數(約 80 個，`grep -rn "經驗值" src/main/java`)
  - **現況** 多數只寫「經驗值」三個字，沒有寫量了什麼、量到多少，分不出是調校過的還是寫程式時估的；除錯時容易把它當成有依據的設計來推論。例：關門前等門板上的動物讓開的 2 秒(原 `PenGate.CLEAR_MAX_TICKS`)沒有量測紀錄，A/B 量過後發現等待沒有幫助(250 次中 `escaped` 11 次，不等 4 次)，已移除。
  - **待辦** 先看偶發情境會經過的路徑(穿門、帶動物、施工站位)，每個常數依序判斷，照 [DEV_RULES.md](DEV_RULES.md) §9 補上依據或改標「未驗證」：
    1. 原版有對應的規則就引用或核對位元碼。
    2. 能用幾何或物理推導的寫出公式並補邊界測試。
    3. 等待、逾時、重試這類期限用不進遊戲的測試(R115)掃過各種延遲與順序，找互相衝突或用不上的。
    4. 取決於動物、戰況等實際互動的才用 `bin/flaky-rate` 量。
    5. 純粹的策略取捨寫明目標與代價。

    `HerdTask`、`LivestockTask`、`PenDoor` 的這類常數多數是策略取捨，原版只能給邊界；查的重點是找出對原版機制的假設不符之處(例 R117)。
  - **完成條件** `src/main` 沒有只寫「經驗值」、既無量測內容也沒標「未驗證」的常數。
