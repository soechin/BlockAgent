# BlockAgent 待辦與已知問題

> 只留未結案的問題、下一步與驗收條件。結案即刪，實驗過程與結果留在提交訊息。見 [DEV_RULES.md §8](DEV_RULES.md)。

## 順序

1. [測試成本](#測試成本)　先做 R118，R120、R122、R123 隨後處理。
2. [架構重構](#架構重構)　先做 R93，R94–R96、R100 隨後處理。
3. [測試穩定度](#測試穩定度)　重構後處理 R101、R105–R107。
4. [已知缺陷](#已知缺陷)　按需要處理 R84、R102、R103、R109、R110、R126。玩法缺口另見 [GAMEPLAY.md](GAMEPLAY.md)。

## 測試成本

- [ ] **R118. 建立共用的離線任務測試能力**
  - **目的**　改任務的決策時先用離線測試反覆除錯，遊戲只做最後驗收。`TaskHarness`、`FakeClient`、`FakeNav` 是共用底座，逐個任務擴充。某個任務難以模擬時重新評估該任務，整項建設照常進行。
  - **現有**　時鐘、正式的排程與反射接手、客戶端與伺服器分開的方塊、區塊掃描、背包、右鍵點方塊(鋤地、放方塊、開關柵欄門)、挖方塊與掉落物、釣竿與浮標、原版建構式生成的生物、對牠按右鍵與攻擊、照劇本每 tick 移動生物、原地跳、箱子與容器點擊(伺服器可彈回)、依目標走到、找不到路與走不到。已有流程測試的任務：`FarmTask`(一格田)、`FishTask`、`MineTask`(露天礦)、`UseEntityTask`(剪羊毛)、`LivestockTask`(進欄剪毛、宰殺、羊溜出門)、`DepositTask`(兩個箱子)。
  - **移動缺口**　沿路線逐格移動(目前直接站到達標格，不看中間有沒有路)。按鍵移動沒有物理：戰鬥的走位靠按鍵與原版移動，`HuntTask` 離線開工後站在原地不出手，要先有照原版 `LivingEntity.travel` 的平面移動與碰撞。
  - **出手缺口**　裝水與倒水、箱子以外的容器與工作站、拉繩。伺服器不驗挖掘時間。
  - **世界缺口**　生物沒有自己的行為(跟隨食物、逃跑、推擠)，只能照測試給的劇本移動。掉落物不會彈或滾。
  - **重播缺口**　行動記錄只有工具呼叫、任務結果與戰鬥摘要，時間是牆上時鐘，沒有遊戲 tick，也沒有伺服器送來的方塊更新、ack、實體與容器內容，無法拿來重播。要重播得另外在 `OwnershipTracker` 的回呼與容器、實體封包的入口記下 tick 與內容，並存下開工時的場地。
  - **接著做**　按鍵移動的物理(之後補 `HuntTask`)、帶動物(`HerdTask`，生物要跟著食物走，連同 R109、R122)、採礦的地下與搭鷹架、種田(見下)、其他站台。每完成一個，就把遊戲情境裡只驗決策的部分移到離線，例如 `fish_reachable_shore` 等滿 60 秒驗的逾時回報。
  - **種田**　先定行為：伺服器拒絕鋤地時回 `untillable` 還是 `not_planted`，接管期間別人種的同種作物要不要計入 `planted`，取消或逾時後是否撿拾、出欄及補回未完成的水洞。`FakeClient` 無法重現 `tillConfirmed` 註解描述的舊空氣覆蓋，進遊戲記錄該格方塊更新與 ack 的順序後修正註解和替身。測 `nextWell` 會不會把尚未確認的水計入 `water_placed`。
  - **驗收**　各類缺口各有替身與原版依據，或有做不到的理由。帶動物與戰鬥各有流程測試。種田三項行為與 `nextWell` 有結論，`tillConfirmed` 註解符合實際機制。

- [ ] **R120. 去掉驗證流程裡明顯的浪費**
  - **火場**　`goto_fire_edge_outside_scan` 與 `goto_new_fire_edge` 用 `tick freeze` 凍住火與岩漿，加速那一輪實測只有 20 TPS。查能否保留火場的驗收並恢復加速。
  - **排查**　重跑 `group_geared`、`breeze`、`nether_bed_refused`，確認偶發後才列入 R101。
  - **暫緩**　依歷史耗時分片、跳過沒分到情境的類別、原速情境沿用已啟動的遊戲、比較客戶端數。機器負載不固定，整輪之間的差異量不準，不設整輪時間目標。失敗重跑維持另開遊戲。
  - **驗收**　兩個火場情境有結論，三個偶發已確認或列入 R101。

- [ ] **R122. 查明出欄卡門原因，單獨驗證收割撿拾期限**
  - **卡門**　`livestock_shear_5x5` 和 `herd_resumes_after_takeover` 都可能在門格以 `phase=exit`、`PATH_BLOCKED` 結束。後者曾回報 `inside=2`，隨後伺服器卻查到 `inside=false`。讓它失敗時也印出當次行動記錄。
  - **再發時**　查 `PenDoor.toFarSide` 的 `gate_blocked`，區分 `approach` 和 `push`。用玩家位置與 `animals_in_gate` 查證是動物推擠(R84)或碰到門旁柵欄。若要改走法，補離線測試。中途失敗後關門見 R109。
  - **撿拾**　只把 `HarvestTask.BREAK_PICKUP_TICKS` 從 40 改回 20，跑 `farm_fenced_field_through_gate` 20 次。依小麥是否撿齊決定保留哪個值，將單獨量測結果寫回註解。
  - **驗收**　卡門有記錄佐證且已處理，或連續三次完整回歸未再發生即可移除卡門項。撿拾期限另行驗收。

- [ ] **R123. 驗證挖掘、交易、站位與後備路徑的限制**
  - **挖掘**　離地或頭在水中時，挖掘可能超過 `MineTask.MAX_DIG_TICKS` 或 `HarvestTask.BREAK_GIVE_UP_TICKS`。決定先站穩或依狀態延長期限。
  - **以物易物**　先處理 R110 的走近終止條件，再量走近、給金錠、欣賞與撿回禮各需多久，據此決定 `BarterPolicy.PER_INGOT_TICKS`。
  - **水晶站位**　用 `bin/flaky-rate` 重跑 `melee_crystal_on_pillar`。失敗時比對距格心偏差與 `CrystalTask.REACH_MARGIN`，確認相關再調整。
  - **後備路徑**　讓 `DigTunnelTask` 因落差或障礙改走導航，讓 `HerdTask` 因動物落後停下等待。分別量 `NAV_ENTER_TICKS`、`LANDING_TICKS`、`WAIT_MAX_TICKS` 的實際用量。
  - **驗收**　四項各有調整或維持原值的理由，兩條後備路徑各有可觸發的測試。

## 架構重構

保留工具快照、提示詞、事件、錯誤碼、反射名稱與 [SPEC.md](SPEC.md) 的安全規則和共用數值。改決策先確認情境表，再以單元測試、遊戲測試及基準對照驗收。新功能只加在已完成重構的領域，缺陷另案處理。R93 完成前不新增 Baritone Mixin，保留現有鐵門通行實作。

- [ ] **R93. 以自寫尋路器換掉 Baritone**
  - 依原版機制與 `NavAcceptance` 獨立實作，不 fork、複製或對照改寫 Baritone。`core` 用合成地形測 A*，以知識表取得方塊特性，`PathPolicy` 決定挖放、禁區與危險成本。
  - 支援平走、斜走、上下台階、墜落、墊高、往下挖、游泳、梯子與藤蔓、門與柵欄門、有開關的鐵門。固定鄰居與同分節點順序，以展開節點數限制預算。
  - 尋路執行緒與 `RuleGuard.canPathBreak` 共用不可變區塊快照。分段計算，進入未載入區塊前、偏離路徑或前方變動時重算。用 `Body`、`Hands` 執行，挖放須確認結果。
  - 區分無路、預算耗盡、區塊未載入、缺材料、路徑失效與執行受阻。記錄展開數、各類拒絕次數與最近位置。任務原因見 R103。
  - 用開發設定切換實作，對照導航、相關遊戲與戰鬥題庫的到達率、耗時、受傷、挖放量與卡住次數。保護規則零違反，`mine_respects_friend_wall` 必須在預算內由尋路器判定無路(`decided_by=pathfinder`)。
  - **驗收**　移除相依、7 個 Mixin、`IronDoorSupport`、轉接套件與啟動檢查，更新 README 與 SPEC §1。無 `baritone.*` 引用，安裝只需本模組與 Fabric API。

- [ ] **R94. 將分散的種類判斷移入知識表**
  - 各任務與工具的書、桶、打火石，以及 `TotemRefill`、`Hands`、`CombatSensing`、`SurvivalScan` 的圖騰與牛奶改查物品表。
  - 傳送門任務改問 `PortalScan`。講台、堆肥桶和拉桿隨 R95 處理。鐵門特判隨 R93 移除，腳下與釣點的水改查共用快照。
  - **驗收**　`Combat`、`CombatSensing` 等只保留即時狀態與戰術判斷，固定特性進 `MobTable`。其餘種類判斷只留在知識表與轉接點。

- [ ] **R95. 工具共用帶結果的動作**
  - 為 `ActionTools`、`EntityTools` 加入每 tick 驅動動作的入口。`place_block`、`use_block`、`use_item` 改用 `PlaceBlock`、`UseBlock`、`UseItem`，一併整理 `Moves.useOn` 與滅火。
  - **驗收**　放置確認統一由 `PlaceBlock` 負責。`LegacyPrimitivesTest` 的「直接出手」只剩讀遊戲模式、創造模式拿物品與容器輸入。

- [ ] **R96. 統一視角、通道與換物品操作**
  - 讓靜態呼叫端取得所需依賴(R100)，再把視角移入 `Body`，移除 `Moves.beforeAim`，維持動作與導航的分層。
  - 逐段確認任務走路與 `Reflexes.Kind` 實際需要的通道，釋出未使用的手或視角。處理 `CombatArchery` 射弩後切格與 `Inv.unequip` 卸副手。
  - **驗收**　拆完 `Moves`，「直接換物品」歸零。

- [ ] **R100. 收斂依賴與可變狀態**
  - 按需要拆小 `Kit`、`ToolHost`。等參數解析有獨立測試或共用需求，再從 `ToolDef` 的任務建立流程抽出。
  - `Combat.Now` 的來襲、站位、盾向與換目標改用不可變結果。變更 `reach` 記帳順序須對照戰鬥標準題庫。評估讓 `Approach` 改讀處境物件，減少布林參數。
  - **驗收**　`layering-baseline.json` 為空，`legacy-primitives.json` 歸零或僅剩底座內部，`ToolsSnapshotTest` 通過且快照無差異。

## 測試穩定度

- [ ] **R101. 排查偶發失敗**
  - 用 `bin/flaky-rate` 量修正前後的通過率，重複次數見 [DEV_RULES.md §4](DEV_RULES.md)。`bin/verify` 讀取下表首欄與末欄，新增時填入斷言訊息的固定片段。

    | 情境 | 症狀 | 下一步 | 失敗訊息特徵 |
    |---|---|---|---|
    | `MobCombatGameTest/mixed_nether` | 混戰著火或未清場 | 分辨戰術缺口與可接受變異，後者改驗通過率 | `混戰不應著火` `混戰應活下來並打死全部` |
    | `MobCombatGameTest/evoker_pursuit` | 遭惱鬼牽制、脫身或未打到喚魔者 | 查目標、視線與行動記錄，決定何時優先攻擊本體 | `喚魔者交手應每場都打到本體` |
    | `RangedGameTest/bow_kite_lava`、`bow_kite` | 殭屍不追，無法驗證邊退邊射 | 查追蹤條件 | `被殭屍追時應邊拉弓邊退` |
    | `DragonGameTest/realistic_end_island` | 摔落、龍息打斷射擊或登柱失敗 | 查落點、射擊重試與墊高。同世界重跑須排除水晶已被摧毀的影響 | `應用弓射爆無籠終界水晶` `reflex=breath_avoid` `應墊高到籠柱頂` |
    | `DragonGameTest/enderman` | 低血開局進食後超時 | 記錄終界使者位置與交手過程 | `秒內應打死惹毛的終界使者` |
    | `DragonGameTest/gateway_trip` | 同世界重跑時墊高卡住 | 隨 R93 查門下站位與脫困 | `應穿過主島的門到外圍島` |
    | `DragonGameTest/melee_crystal_on_pillar` | 放掩體後停在出手階段 | 見 R123 站位偏差 | `應放掩體後近戰打掉水晶` |
    | `MobCombatGameTest/ghast_no_bow` | 未進入自衛 | 記錄地獄幽靈的目標與距離 | `沒弓被地獄幽靈攻擊時應舉盾` |
    | `MobCombatGameTest/piglin` | 弩手逼近 8 格內才觸發自衛 | 查觸發距離 | `遠程豬布林弩手應在近戰範圍` |
    | `MeleeGameTest/flank_melee` | 背後著火的殭屍點燃玩家 | 查漏擋哪一擊 | `背後著火的殭屍不應打到自己` |
    | `RangedGameTest/bow_button` | 箭落在按鈕格卻未觸發 | 核對碰撞箱與讀取時機 | `按鈕應被箭按下` |
    | `ItemGameTest/smithing_trim` | 重複紋飾遭拒後材料未回背包 | 查多組連跑時的背包同步 | `失敗時東西應收回背包` |
    | `MobCombatGameTest/ravager` | 40 秒內未打死劫毀獸 | 查交手過程 | `秒內應打死劫毀獸` |
    | `TaskGameTest/herd_lead_into_pen` | 出門時牛已在欄外 | 區分進門時沒跟上與等待時逃出 | `應把牛牽進圍欄` |
    | `TaskGameTest/livestock_shear_5x5`、`livestock_breed_5x5`、`livestock_cull_keeps_breeders` | 牲畜逃出或柵欄頂羊毛漏撿 | 逃出見 R84。確認羊毛是否可及，再決定是否接受 `drops_left` | `不該有羊跑掉` `不該有牛跑出去` `留 2 頭成年牛與小牛` |
    | `TaskGameTest/livestock_breed_5x5` | 配對後未見小牛 | 查餵食數與兩頭牛能否靠近 | `配對後圍欄裡應生出小牛` |
    | `RulesGameTest/own_block_lifecycle` | 放好銅方塊 5 tick 後拿蜂巢點它，伺服器端沒上蠟(11 次出現 1 次) | 失敗時印出那一下的回報與伺服器收到的方塊，分辨是沒送出還是被規矩擋下 | `自己的銅方塊應該上蠟成功` |

  - **驗收**　程式未改動時，完整的 `./gradlew runClientGameTest` 連續數輪全數通過。

- [ ] **R105. 降低地獄伏擊死亡率，讓標準題庫能比較版本**
  - `nether_mixed_ambush` 轉向凋零骷髏時，豬布林蠻兵可能從盾外補擊。先在 `TargetingTest`、`ShieldFacingTest` 補雙向夾擊，驗證退位讓兩敵都在盾前或先處理高傷害目標。滿血滿裝不應在 6 秒內死亡。
  - `NaturalCombatGameTest` 標準題庫預設重複執行。先量森林各種子的變異，再定次數。龍戰每次重新生成龍。
  - **驗收**　地獄伏擊重複 20 次不死，`bin/compare-combat-benchmark` 以多場統計比較版本。

- [ ] **R106. 校正盾擋、射擊間隔與虛弱傷害**
  - 先補 `PostureTest`、`TargetingTest`。合併 `MobTable.shieldBlocks` 與 `rangedShieldable`，核對伏守者與地獄幽靈。
  - `CombatSensing.rangedPressure` 改讀 `MobTable` 的射擊間隔，區分沼骸、旱骸與其他骷髏。`Inv.weaponStats` 計入虛弱效果。
  - **驗收**　三項各有唯一出處，情境測試通過，戰鬥標準題庫不低於基準。

- [ ] **R107. 龍停棲時繞過龍息到達近戰位置**
  - `DragonFight.meleeSpot` 漏掉噴泉凹槽。停棲時先找龍身中心水平 2.5 格內、往下 4 格的柱腳站位，排除啟動的終界傳送門。
  - `HANDLE_HAZARD` 區分預測與生效中的龍息。來得及在噴火前進入安全區就直走，否則沿雲外繞行。讓 `step` 能跳上一格台階。
  - **驗收**　`perch_podium` 重複 10 次全過後納入每輪測試。`end_dragon_fight` 連續 10 場都在 120 秒內打死龍。

## 已知缺陷

- [ ] **R84. 牲畜趁進出欄時溜出門**
  - `PenDoor` 關門後比對開工時在欄內的動物，將逃出的帶回。涵蓋進門時牛往外走、出門時羊貼在柵欄角落兩種情況。
  - **驗收**　進出欄都能找回逃出的動物，`livestock_cull_keeps_breeders` 連續 25 次通過。

- [ ] **R102. 挖掘被伺服器退回後遺失所有權**
  - `MultiPlayerGameModeMixin.blockagent$destroyReturn` 與 `OwnershipTracker.onSelfBroke` 在本機預測成功時就移除所有權。改成等伺服器確認，或在原方塊退回時還原。
  - **驗收**　以 `harvest_resumes_after_takeover` 的挖掘後傳送情境驗證，退回的自有作物仍可收割。

- [ ] **R103. 採礦離開範圍後漏找目標，收尾與失敗原因不完整**
  - `MineTask.pickNextLocalTarget` 掃描須涵蓋開工位置。`MineFinish.nextGroundDrop` 應主動撿水面掉落物。決定失敗或逾時時是否拆鷹架。
  - **驗收**　被接管帶離 `radius` 後仍找得到原範圍內的礦，水面掉落物能撿回。`MineTask.exhausted` 分開回報走不到、沒有站位與挖不掉。

- [ ] **R109. 趕牲畜與畜欄任務中斷後未收尾，結果回報不完整**
  - 實玩遇到時，決定 `HerdTask`、`LivestockTask` 取消、逾時或失敗後是否關門解繩，`herd` 如何回報未關門，以及已帶進部分動物卻走不出欄時如何結案。`livestock` 一隻都沒做成時須區分缺材料、缺工具與路徑受阻。
  - **驗收**　依決定補情境，核對門、繩、玩家位置與任務回報。遇到拒絕開工、欄內起步、`lost`、`stopped`、`skipped`、`drops_left` 時按需補測。施工與採礦同樣追蹤 `not_cleared`、`doors_failed`、`scaffold_left`、20 秒無進展、逾時延長、工具損壞與 `trapped`，重要案例納入 `TaskAcceptance`。

- [ ] **R110. 走不到豬布林時誤報目標離開**
  - `BarterTask.nextGold` 的 `WalkToEntity` 缺少不可達的終止條件。區分走不到與目標消失，避免一直重試到整體逾時。
  - **驗收**　目標仍在但無路時，`BarterTask.conclude` 回 `PATH_BLOCKED` 並提示清路或走近。目標消失或超出範圍才回 `NOT_FOUND`。

- [ ] **R126. 伺服器彈回容器點擊時，存放仍回報已存入**
  - `DepositTask.putSlot` 點完當下就讀箱子格子的數量，那是客戶端自己的預測。伺服器不接受(例如箱子受保護)時稍後整個畫面被改回去，任務仍回 `stored=...`，還會再排一輪重存。離線重現：`FakeClient.bounceClicks = true` 跑 `DepositTaskFlowTest` 的場地，箱子與背包都沒變卻回 `stored=cobblestone:80,wheat:12`。
  - 放完後等畫面靜下來(`MenuSettle`)再以箱子實際的增減計數。先量本機與遠端伺服器重送畫面要幾個 tick，確認 `MenuSettle.QUIET_TICKS` 夠不夠。同一箱裡各物品的回報順序每次不同，一併固定。
  - **驗收**　點擊被彈回時 `stored` 不含沒存進去的數量，剩下的列在 `left`。有離線測試。
