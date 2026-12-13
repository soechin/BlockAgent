# BlockAgent 待辦與已知問題

> 只留未結案的問題、下一步與驗收條件。結案即刪，實驗過程與結果留在提交訊息。見 [DEV_RULES.md §8](DEV_RULES.md)。

## 順序

新發現的問題照樣登記，不自動排到前面；只有會弄丟資料、有安全風險，或擋住手上工作的才插隊。

1. [測試成本](#測試成本)　先做 R137。R142 暫緩，不排進順序。
2. [已知缺陷](#已知缺陷)裡把預測當成伺服器確認的那一類　先做 R139，再做 R141；R138、R140、R136 連同 R141 找到的一起處理。
3. [架構重構](#架構重構)　先做 R93，R94–R96、R100 隨後處理。
4. [測試穩定度](#測試穩定度)　重構後處理 R101、R105–R107、R145。
5. [已知缺陷](#已知缺陷)的其餘項目　按需要處理 R84、R102、R103、R109、R110、R126、R127、R128、R129、R130、R131、R132、R133、R135、R143、R144、R146、R147。玩法缺口另見 [GAMEPLAY.md](GAMEPLAY.md)。

## 測試成本

- [ ] **R137. 補齊遊戲與離線都沒驗、離線做得到的任務分支**
  - **位置**　各任務的離線流程測試(`src/test/java/blockagent/game/tasks` 的 `*FlowTest`)。下列分支在正式程式裡有，遊戲情境與離線案例都沒有斷言，現有替身就做得到。
  - **採礦**　單格挖太久轉成挖不了(`MineTask` 的 `MAX_DIG_TICKS`)、連續幾個目標走不到就結案(`STRANDED_TARGETS`)、走到一半目標被別人挖走就換下一輪、`tool_match` 中途沒有合用的工具、收尾時背包滿不撿與撿東西的時限(`MineFinish`)。
  - **存放**　箱子途中不見、走不到、畫面中途被關、只有部分被彈回、開工前就是雙箱、被接管後回來接著處理同一箱。
  - **釣魚**　浮標連續沒落在水上(`MAX_MISSES`)、等咬鉤時浮標消失、有水但沒有拋得到的岸位。
  - **對生物使用**　要空手但背包沒有空格、掉落物撿不到時回報 `drops_left`。
  - **狩獵**　只收目標身旁、死後期限內生成的掉落物，看到掉落物卻一個都沒撿到、撿不到的逾時。
  - **趕牲畜與畜欄**　食物或拴繩用完、輪數用完、走近逾時(`not_following`、`unreachable`)、上拴繩失敗的分類、一隻都沒帶進去；畜欄開工時就在欄內、被打斷後人已在外面就不再進出、一隻都沒處理到、留下掉落物時回報 `drops_left`。
  - **挖隧道**　導航沒把人帶進下一格、人還在半空時等落地再往前頂(`DigTunnelTask.LANDING_TICKS`)。現有的離線案例與遊戲情境走到這裡時人都在地上，這個期限只有物理推算(跳一下 12 tick 落地，掉 1、2 格 6、8 tick)，沒有量過實際用量。安排導航放棄時人在半空的離線案例，量到的用量寫回常數的註解；離線做不出來才補遊戲情境。
  - **寫書與告示牌**　書不在快捷列要換進來、多本書時挑哪一本、伺服器沒確認書或告示牌的內容(`TIMEOUT`)、告示牌途中不見、找不到站位或走不到那一面、主手拿著染料或蜂巢時先換掉。
  - **驗收**　每一項有離線案例，或在那個測試檔的類別說明寫明替身為什麼做不到，並另立編號補替身。

- [ ] **R142. 縮短整輪遊戲驗證的耗時(暫緩)**
  - **暫緩**　依歷史耗時把情境分給多個客戶端、跳過沒分到情境的測試類別(不空開世界)、原速情境沿用已啟動的遊戲、機器閒置時比較 1、2、3 個客戶端的總時間、實際 TPS 與失敗結果、逐一檢查本體最慢的十個情境並縮短可省的等待(保留驗收強度)。機器負載不固定，整輪之間的差異量不準，不設整輪時間目標。失敗重跑維持另開遊戲。
  - **驗收**　恢復時：客戶端數有閒置時的量測與採不採用的結論，本體耗時前十名的情境已逐一檢查。

## 架構重構

保留工具快照、提示詞、事件、錯誤碼、反射名稱與 [SPEC.md](SPEC.md) 的安全規則和共用數值。改決策先確認情境表，再以單元測試、遊戲測試及基準對照驗收。新功能只加在已完成重構的領域，缺陷另案處理。R93 完成前不新增 Baritone Mixin，保留現有鐵門通行實作。

- [ ] **R93. 以自寫尋路器換掉 Baritone**
  - 依原版機制與 `NavAcceptance` 獨立實作，不 fork、複製或對照改寫 Baritone。`core` 用合成地形測 A*，以知識表取得方塊特性，`PathPolicy` 決定挖放、禁區與危險成本。
  - 支援平走、斜走、上下台階、墜落、墊高、往下挖、游泳、梯子與藤蔓、門與柵欄門、有開關的鐵門。固定鄰居與同分節點順序，以展開節點數限制預算。
  - 尋路執行緒與 `RuleGuard.canPathBreak` 共用不可變區塊快照。分段計算，進入未載入區塊前、偏離路徑或前方變動時重算。用 `Body`、`Hands` 執行，挖放須確認結果。
  - 區分無路、預算耗盡、區塊未載入、缺材料、路徑失效與執行受阻。記錄展開數、各類拒絕次數與最近位置。任務原因見 R103。
  - 用開發設定切換實作，對照導航、相關遊戲與戰鬥題庫的到達率、耗時、受傷、挖放量與卡住次數。保護規則零違反，`mine_respects_friend_wall` 必須在預算內由尋路器判定無路(`decided_by=pathfinder`)。
  - 合成地形與離線流程測試的替身(`FakeClient` 的世界)共用同一份假世界，尋路器的單元測試與任務的流程測試讀同一種方塊格快照。
  - **驗收**　移除相依、7 個 Mixin、`IronDoorSupport`、轉接套件與啟動檢查，更新 README 與 SPEC §1。無 `baritone.*` 引用，安裝只需本模組與 Fabric API。合成地形與離線替身共用同一份假世界。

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
    | `DragonGameTest/realistic_end_island` | 摔落、龍息打斷射擊或登柱失敗 | 查落點、射擊重試與墊高。同世界重跑須排除水晶已被摧毀的影響 | `應用弓射爆無籠終界水晶` `reflex=breath_avoid` `應墊高到籠柱頂` `墊高到籠柱頂應存活` |
    | `DragonGameTest/enderman` | 低血開局進食後超時 | 記錄終界使者位置與交手過程 | `秒內應打死惹毛的終界使者` |
    | `DragonGameTest/gateway_trip` | 同世界重跑時墊高卡住 | 隨 R93 查門下站位與脫困 | `應穿過主島的門到外圍島` |
    | `NetherEndGameTest/barter_piglin` | 第二次交易時豬布林 20 tick 內沒收下金錠(原速 5 次 1 次，`given=0/2`「the piglin did not take the gold」)，情境等不到回禮可鎖 | 失敗時印出豬布林的副手、記憶(`ADMIRING_DISABLED`、`ADMIRING_ITEM`)與上一輪的回禮去向，對照原版 `PiglinAi.mobInteract` 的收下條件 | `應在原版回禮的撿取延遲中鎖住回禮` |
    | `DragonGameTest/melee_crystal_on_pillar` | 水晶任務還在 `state=hit` 時情境就判失敗：`attacked` 這類緊急事件提早叫醒等待，同一批事件夾著前一個情境(回主世界的出口傳送門)留下的 `task_done: task=portal`，`TestKit.untilDone` 看到任何一個 `task_done:` 就不再等(近期報告 4 次都是這樣)。單獨重複跑時(10 倍速 10 次 1 次)開場躲龍息反射正在跑，`attack` 回 `BUSY`。開場就站在站位那一格，出手時離格心 0、離水晶 2.0 格(手長 3.0)，失敗和站位偏差無關 | `untilDone` 只認自己那個 `task_id` 的結案(其他用它的情境也可能被別的任務的結案騙到)；開場等反射結束再下指令 | `應放掩體後近戰打掉水晶` `應找到安全的近戰站位` |
    | `MobCombatGameTest/ghast_no_bow` | 未進入自衛 | 記錄地獄幽靈的目標與距離 | `沒弓被地獄幽靈攻擊時應舉盾` |
    | `MobCombatGameTest/ghast_deflect` | 備戰後沒把火球打回去打死地獄幽靈 | 記錄火球飛行與揮擊時機 | `應把火球打回去打死地獄幽靈` |
    | `MobCombatGameTest/piglin` | 弩手逼近 8 格內才觸發自衛 | 查觸發距離 | `遠程豬布林弩手應在近戰範圍` |
    | `MeleeGameTest/flank_melee` | 背後著火的殭屍點燃玩家 | 查漏擋哪一擊 | `背後著火的殭屍不應打到自己` |
    | `RangedGameTest/bow_button` | 箭落在按鈕格卻未觸發 | 核對碰撞箱與讀取時機 | `按鈕應被箭按下` |
    | `ItemGameTest/smithing_trim` | 重複紋飾遭拒後材料未回背包 | 查多組連跑時的背包同步 | `失敗時東西應收回背包` |
    | `MobCombatGameTest/ravager` | 40 秒內未打死劫毀獸 | 查交手過程 | `秒內應打死劫毀獸` |
    | `TaskGameTest/herd_lead_into_pen` | 出門時牛已在欄外 | 區分進門時沒跟上與等待時逃出 | `應把牛牽進圍欄` |
    | `TaskGameTest/livestock_shear_5x5`、`livestock_breed_5x5`、`livestock_cull_keeps_breeders`、`livestock_l_shaped_pen` | 牲畜逃出或柵欄頂羊毛漏撿 | 逃出見 R84。確認羊毛是否可及，再決定是否接受 `drops_left` | `不該有羊跑掉` `不該有牛跑出去` `留 2 頭成年牛與小牛` |
    | `TaskGameTest/farm_fenced_field_through_gate` | 種田時一格回報 `untillable` 跳過(原速 20 次 1 次，`till_and_plant` 回 `planted=24/25 skipped=1 untillable=…`) | 失敗時印出行動記錄，查那一格當時的方塊與鋤地有沒有送出、伺服器怎麼回 | `應從柵欄門進出並整片種完` |
    | `TaskGameTest/livestock_breed_5x5` | 配對後未見小牛 | 查餵食數與兩頭牛能否靠近 | `配對後圍欄裡應生出小牛` |
    | `MeleeGameTest/chase` | 自衛接手時殭屍已貼到 1.6 格，第一個 tick 選了近戰揮兩下，勝算算完才改脫身(`Posture.fighting` 在 `cannotOutrun` 或 `worthFighting` 時留下來打) | 決定被貼身時該不該先還手：該還手就把斷言改成只看勝算算出打不贏之後；不該就查貼身時的 `cannotOutrun` | `打不贏不應該出手` |
    | `MobCombatGameTest/breeze` | 10 倍速下沒打死旋風人，約一半失敗(重跑 5 次失敗 3 次)，加速的失敗重跑也常再失敗；原速 5 次全過 | 查加速下的交手過程，分辨是戰術缺口還是只在加速下失敗(後者照 DEV_RULES §4 的加速固定失敗處理) | `應打死旋風人` |
    | `MeleeGameTest/group_geared` | 全副武裝對骷髏與殭屍時勝算判成脫身(10 倍速 5 次失敗 1 次；原速 5 次全過) | 失敗時對照 `expected_loss`、`ranged_exposed` 與血量，分辨評估偏差或加速影響 | `全副武裝不應該決定脫身` |
    | `RulesGameTest/own_block_lifecycle` | 拿蜂巢點自己的銅方塊，伺服器端沒上蠟 | 失敗時印出那一下的回報，分辨沒送出或被規矩擋下 | `自己的銅方塊應該上蠟成功` |

  - **驗收**　程式未改動時，完整的 `./gradlew runClientGameTest` 連續數輪全數通過。

- [ ] **R145. 遊戲情境失敗時一律印出當次行動記錄**
  - 現在由各情境自己判斷何時印(`System.out.println(since(k, mark))`)，條件常比下面的驗收少：`herd_resumes_after_takeover`、`herd_sheep_through_gate` 與 `herd_waits_for_stragglers` 在柵欄門沒關、人沒出欄、關門後羊又跑出來時不印；`dig_tunnel_gravel_after_planning` 在最後站位不對時不印。
  - 改由共用的測試框架處理：情境的任何一條 `check` 沒過時印出從情境開始到當下的行動記錄，各情境不再自己寫條件。這是遊戲測試的共用底座，收尾要完整回歸。
  - **驗收**　任何一條驗收沒過都有行動記錄，情境裡沒有自己判斷要不要印的程式。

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
  - 門口的動物也會讓人出不了欄：門內那格有不讓開的羊時，人被牠頂到門旁的柵欄上，往前擠滿 `PenDoor.DOORWAY_MAX_TICKS` 後以 `PATH_BLOCKED`、`phase=exit` 結案(離線重現 `LivestockTaskFlowTest.aSheepThatWillNotLeaveTheInnerDoorwayCellIsLoggedAsTouching`，劇本每 tick 把羊放回門內那格；原版的羊會被人推開，真遊戲裡多常這樣沒有量過)。`livestock_shear_5x5` 曾在 10 倍速下以同樣的結案失敗，原因當時沒有記錄。再發時看行動記錄的 `gate_blocked`：羊不在門格裡，`animals_in_gate` 是 0，要看 `animals_touching`。
  - `herd_resumes_after_takeover` 曾回報帶進 2 隻，隨後伺服器查到羊不在欄內；情境失敗時會印出當次行動記錄。
  - `herd_resumes_after_takeover` 只在任務沒做完或羊不在欄內時印行動記錄；`brought` 數量不對、柵欄門沒關、人沒出欄而失敗時不會印。統一的做法見 R145。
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

- [ ] **R128. 拴繩牽著的動物卡住時，趕牲畜一直站著等**
  - 離線重現(`HerdTaskFlowTest`，劇本每 tick 把一隻被牽著的羊放回原處)：玩家帶隊走到離牠約 9 格(`HerdPlan.lead` 的停下距離)就停下來等。`paced` 等滿 `WAIT_MAX_TICKS` 後把步調設回走，下一刻又因為牠還在 9 格外改回等，3000 tick 沒有結案，只能等脫困反射接手。食物引誘時落後的那隻會被算跟丟，所以不會這樣。
  - 決定等不到之後怎麼做：繼續走讓拴繩扯斷(算 `leash_broke`，拴繩留在原地)，或走回去解開拴繩、撿回後算跟丟。也決定要不要撿回扯斷後掉在圍欄外的拴繩(現在 `nextLead` 只撿圍欄裡的)。
  - **驗收**　上述情境有離線流程測試，任務在期限內結案並回報那一隻沒帶到的原因。

- [ ] **R129. 沒有盾時遇到拉弓的骷髏不閃箭**
  - 離線重現(`RangedHuntFlowTest` 的場地拿掉盾)：玩家直線衝向 12 格外的骷髏，第一箭(t21 放)在 t25 打中 4 點，第二箭射偏；伺服器延遲 0–5 tick 時第一箭都中，延遲 0、1、4、5 tick 時第二箭也中。`Tactics.dodgesInsteadOfShielding` 要 `s.guarding()`，而 `ShieldGuard.update` 沒盾就回 false，所以沒盾時連來箭都沒登記，`Footwork` 的閃箭用不上。
  - 決定沒盾時要不要照站位閃箭，以及閃箭的判斷要不要從 `ShieldGuard` 拆出來。
  - **驗收**　沒盾的同一個情境，骷髏放第一箭時玩家已經跑開，沒有被打中。

- [ ] **R130. 逼近拉弓的骷髏時，閃不開了才舉盾，來不及擋**
  - 離線重現(`RangedHuntFlowTest` 開闊地的案例)：第二輪骷髏拉弓時玩家邊閃邊往前，拉到第 12 tick(t74)才算出閃不開而舉盾。伺服器延遲 3 tick(替身預設)時伺服器 t77 收到、t82 舉滿 5 tick，正好是放箭的那一刻，t84 擋下；延遲 0–2 tick 也擋下。延遲 4 tick 時第二箭 t83 打中 4 點，6 tick 時 t84 打中 4 點。延遲 3 tick 以內擋得住，4 tick(200 ms)以上擋不住：`dodgesInsteadOfShielding` 在還沒舉盾、箭還沒射出時「不必閃得乾淨，先動起來」，沒有留舉盾到伺服器、再舉滿 5 tick 的時間。
  - 決定還要閃多久才該改舉盾(例如放箭前少於 `Busy.RAISE_SHIELD` 加延遲就不再賭閃得開)。
  - **驗收**　同一個情境第二箭被擋下或閃開，第一箭照樣閃開；伺服器延遲 4 到 6 個 tick 時第二箭也要擋下或閃開。

- [ ] **R131. 一般難度狩獵脫身後不會結案**
  - 離線重現(一般難度、6 點血、三隻殭屍)：狩獵算出打不過就脫身，跑到 20 格外(已經甩掉)後仍一直跑，1500 tick 沒有結案，只會等到 10 分鐘的任務逾時。`DISENGAGE` 只有困難難度才在甩掉後回 `OUTMATCHED`；`Posture.fighting` 甩掉時回的 `CALM` 沒有人接，血回上來也不會回頭打(讀程式推得，沒有測到；替身照原版回血，離線測得到)。真實遊戲裡血量低到停手線時撤退反射會先接手，這只發生在血量介於停手線與回來線之間的時候。
  - 決定一般難度甩掉後怎麼做：像困難難度一樣結案回報，或血回到回來線後回頭再打。
  - **驗收**　同一個情境在期限內結案或回頭打完，並有離線流程測試。

- [ ] **R132. 站在半磚上時近戰站位哪裡都不走**
  - 離線重現(`HuntTaskFlowTest` 的平地鋪一排半磚，殭屍站在半磚後面不動)：玩家走上半磚後戰術一直是 `hold_ground`，300 tick 沒有出手(案例裡的殭屍不會動，真的殭屍會走過來)。`Footwork.walkable` 拿 `p.getY() + 0.1` 那一格當腳的格子，站在半磚上時那一格就是半磚本身，碰撞箱不空，八個方向全被判成走不過去；殭屍估計很快會到(`meleeClearFor` 不成立)，也不改用導航靠近。站在靈魂沙這類不滿一格高的方塊上同理。
  - 改成用玩家的碰撞箱放在那個位置會不會卡到方塊來判斷，並確認下坡一格、上半格台階的情況。
  - **驗收**　同一個情境走到殭屍面前砍死牠，`FootworkTest` 補站在半磚與靈魂沙上的案例。

- [ ] **R133. 拴繩帶進圍欄的羊，在玩家出門時被推出門外**
  - 離線重現(`HerdTaskFlowTest` 的 5 格深圍欄、拴繩帶兩隻羊)：第二隻羊跟在第一隻後面，停在門內約 1 格處就解開；玩家從門走出去時碰到牠，原版的推擠把牠推出門外，任務又去牽牠，來回到 `max_rounds` 只帶進一隻。`fetchesASheepAgainAfterItsLeashSnaps` 也因此多牽一次。原版的羊解開後會亂走，可能更常停在門邊。
  - 決定怎麼避免：帶到圍欄深處再解開、出門前等門口沒有動物，或出門後馬上關門前先確認。誘餌引誘時有沒有同樣的情況一起看。
  - **驗收**　5 格深圍欄拴繩帶兩隻羊都留在裡面，`fetchesASheepAgainAfterItsLeashSnaps` 回到牽三次。

- [ ] **R135. 狩獵時隔著牆，導航拿手上的劍挖牆**
  - 離線重現(`HuntTaskFlowTest.aWallInTheWayStopsTheWalk`)：殭屍在石牆後面，狩獵沒有限制導航挖路，玩家拿著鐵劍從頭部那一格開始挖石牆；案例現在斷言送出 `start_break`，名稱仍是「停下來」。
  - 決定狩獵時准不准導航挖路：不准就讓狩獵的路徑規則關掉挖掘，繞不過去時結案回報；准就限定只在有對的工具時挖。
  - **驗收**　照決定改路徑規則，案例的名稱與斷言和決定一致。

- [ ] **R136. 拿剪刀對動物按下去、伺服器沒有反應時回報成功**
  - `UseEntity` 的確認以客戶端接受為準(`Confirm.ENTITY_ACCEPTED`)，原版客戶端對剪刀一律判有作用，所以伺服器沒剪(例如領地插件擋下)時 `UseEntityTask` 照樣以 `task_done`、`state=collecting` 結案，只是沒有 `inv_change`。離線重現：`UseEntityTaskFlowTest` 的場地不設 `whenUsed` 時就是這個結果。
  - 剪刀這類看得到結果的用法，改成等伺服器同步過來的狀態(羊的 `isSheared`)或掉落物出現才算成功，期限內沒看到就以 `TIMEOUT` 回報。
  - **驗收**　伺服器沒有反應時回報失敗，並有離線案例。

- [ ] **R138. 合成等產物格只等 5 tick，伺服器慢一點就誤報配方不成立**
  - `CraftTask.takeResult` 等產物格用 `Confirm.RESULT_SLOT`(5 tick)，它的說明寫客戶端自己會算；原版合成格的產物只有伺服器算(javap 26.3：`CraftingMenu.slotsChanged` 透過位置存取、`InventoryMenu.slotsChanged` 只在 `ServerLevel` 呼叫 `slotChangedCraftingGrid`)，要等一趟來回。離線重現：`CraftTaskFlowTest` 做得出來的兩個案例在 `serverDelay` 8 tick 時以 `MISSING_MATERIALS`「grid did not produce」結案；7 tick 以內做得出來，是因為前一步 `MenuSettle` 多等了幾個 tick，拿掉它 6 tick 就誤報。替身的回程是 0 tick，真的伺服器來回更長。
  - 合成的產物格改用等伺服器的期限(`SERVER_RESULT`，或照量到的來回時間)，`RESULT_SLOT` 的說明照原版改正；其他地方沒有用到 `RESULT_SLOT`。
  - **`MenuSettle` 到底擋了什麼**　拿掉 `CraftTask` 的 `MenuSettle` 時 `CraftTaskFlowTest` 只有點擊的時間線變了，結案與數量都對；它目前看得到的作用只是多等幾個 tick，剛好蓋住上面的期限太短。整包重送蓋掉預測(`FakeChestsTest` 驗了替身會這樣)會不會讓合成放錯格、多放或少拿，還沒有案例證明。
  - **驗收**　`serverDelay` 8 tick 時兩個案例照樣做出來，並有離線案例。另有一個離線案例，拿掉 `MenuSettle` 時結果(產物數量、背包或回報)是錯的；找不到這樣的情境，就把 `MenuSettle` 從 `CraftTask` 拿掉。

- [ ] **R139. 熔爐點完馬上關畫面，伺服器沒照做時背包與回報都照預測算**
  - `SmeltTask.takeOutput` 用客戶端預測的背包增量當取到的數量，同一個 tick 就關畫面(`leave`)。產物在點擊送到前被別人拿走(漏斗、另一個玩家)時，伺服器照原版處理(javap 26.3)：先把客戶端宣稱的格子記成已同步，`broadcastChanges` 送出更正；但客戶端已經關了畫面，`containerId` 對不上就丟掉。伺服器關畫面時 `inventoryMenu.transferState` 接收的是已更正的同步狀態，背包畫面也不會再送。結果客戶端背包留著那疊產物，回報 `took=` 照算。
  - 離線重現(做替身時發現，案例沒有提交)：`SmeltTaskFlowTest` 的 TAKE 案例在第 8 tick(點擊 t7 送出、t10 到)把伺服器的產物格清空，結案回報 `took=iron_ingot:6`，客戶端背包有 6 個鐵錠，伺服器的背包沒有。
  - 放料也一樣：`workSmelt` 放完原料與燃料同一個 tick 就關畫面，`placed=` 用的是 `placeInto` 預測的數量。離線重現：`putsTheOreAndJustEnoughFuelInAndLeaves` 的佈置加上 `bounceClicks`(伺服器不接受點擊)，結案回報 `placed=raw_iron:8 fuel=coal:1`，爐子是空的，客戶端背包少了八個生鐵與一塊煤，伺服器的背包都還在。
  - **驗收**　放料與取產物後等伺服器確認(例如 `MenuSettle`)才關畫面，並以確認後的爐子與背包算數量；上述兩個情境分別回報 `took=none`、沒有放進去(不算已放)，客戶端背包與伺服器一致，並各有離線案例(放不進去的案例也是站台案例裡唯一還沒補的一項，修好時補上斷言)。

- [ ] **R140. 鐵砧用到碎掉時回報沒有 `anvil_broken`**
  - `AnvilTask` 取產物後只等客戶端預測的產物格變空(`RESULT_TAKEN`，至少 1 tick)就關畫面，`finishApply` 用客戶端世界判斷鐵砧還在不在。原版的碎裂在伺服器處理取產物時才擲(javap 26.3 `AnvilMenu.onTake` 透過位置存取 12% 受損，受損到底就 `removeBlock`)，方塊更新要一趟來回才到，任務看的時候鐵砧都還在，`anvil_broken` 實際上報不出來。取到的數量同樣只看預測，跟 R139 同一類。
  - 離線案例：`AnvilAndGrindstoneFlowTest.aChippedAnvilThatBreaksOnTheTakeIsGoneOnBothSides`(種子挑中碎裂)，取產物 t10 送出、t13 伺服器碎掉鐵砧，任務 t12 已結案，回報沒有 `anvil_broken`；案例目前只驗兩邊的方塊都沒了。
  - **驗收**　等伺服器確認取產物(或鐵砧的方塊更新)再判斷，上述案例回報 `anvil_broken=true` 並加上斷言。

- [ ] **R141. 逐一檢查會改變世界、背包、容器與生物的任務，成功是不是以伺服器確認為準**
  - **目的**　同一類缺陷一再出現：正式程式把客戶端的預測當成伺服器已經接受。修過的有挖掘、播種、灌溉、存放；還開著的有 R102、R136、R139、R140。一次找出其餘的，不再一個任務一個任務碰到才修。
  - **範圍**　`src/main/java/blockagent/game/tasks` 的每個任務，與它們用到的出手和確認(`game/act`、`game/step`、`Confirm`)。`Confirm.ENTITY_ACCEPTED` 這類以客戶端接受為準的確認逐一看呼叫端。
  - **每個任務回答**　成功與數量根據什麼算(伺服器同步過來的狀態，還是客戶端預測)；客戶端會不會先預測；伺服器拒絕時會不會還原、任務看不看得到；確認還沒回來時被接管、取消、逾時或關畫面，會怎樣；最後回報的成果可不可能和伺服器的實際狀態不同。
  - **做法**　先讀程式列表，再用離線流程測試重現有疑慮的(替身的 `refuse`、`refuseUsing`、`bounceClicks`、`ackDelay`、`serverDelay` 與接管)。只找出來並登記，不在這一項裡修。
  - **驗收**　每個任務有結論：以伺服器確認為準，或有離線重現並各自登記編號；重現不了的寫明為什麼替身做不到。

- [ ] **R143. 採礦挖太久放棄時回報成走不到**
  - `MineTask.dig` 把挖太久(`TIMEOUT`)與被規矩擋下都轉成 `CANNOT_DIG`，`nextRound` 再把它當成走不到記進 `unreachableTargets`，結案回報 `PATH_BLOCKED`「… is unreachable for Baritone」與清路的提示。離線重現：`MineTaskFlowTest.obsidianUnderWaterTakesFiveTimesLongerAndIsStillDug` 的佈置在挖掘期限沒有照水下速度換算時，第 300 tick 放開左鍵，結案回報 `PATH_BLOCKED`「obsidian is unreachable for Baritone」；現在把 `MAX_DIG_TICKS` 暫時調小就能重現。
  - 挖不動與走不到分開記，結案照原因回報(挖太久提示換工具，被擋下照規矩的原因)。
  - 挖太久放棄已有離線案例 `MineTaskFlowTest.aBlockThatTakesTooLongIsLetGoAtTheDigDeadline`(中了挖礦疲勞的石鎬挖鐵礦)，現在只驗到期放手、礦還在；修好時補上回報原因與提示的斷言。
  - **驗收**　挖太久放棄與被規矩擋下各有離線案例，回報的原因與提示和實際情況一致。

- [ ] **R144. 挖掘期限沒有算進挖礦疲勞**
  - `BreakBlock.stancePace` 只照原版 `Player.getDestroySpeed` 換算頭在水裡與離地；同一個方法裡的挖礦疲勞(`MINING_FATIGUE`，乘 0.3 的「等級+1」次方，海底神殿的遠古守衛者給 III 級時約 0.0027 倍)沒有算進去，期限照站穩時計，挖一格多半到期放棄並誤報(見 R143)。
  - 替身的玩家可以直接 `addEffect` 挖礦疲勞(見上面 R143 的案例)。
  - 決定疲勞時要不要放寬期限：放寬就挖得完但可能拖很久；不放寬就到期時回報是因為挖礦疲勞並提示先解掉(牛奶、離開守衛者範圍)。
  - **驗收**　照決定改，並有挖礦疲勞下的離線案例。

- [ ] **R146. 存放被打斷時，已放進箱子的東西沒算進回報**
  - `DepositTask.work` 放完東西後等 `STORE_SETTLE_TICKS` 再由 `record` 計數；這段期間被反射接手或畫面被關掉，`record` 沒跑，那一箱放進去的東西不算進 `stored` 與 `per_chest`。被接手的話回來時 `current` 還是那一箱，重開後背包已經沒有那些東西，`put` 是空的，就此跳過。
  - 離線重現(`DepositTaskFlowTest`)：`aTakeoverWhileWaitingOnTheServerAfterStoringStillFinishesTheRest` 的佈置回報 `stored=wheat:12`、`per_chest` 只有小麥那一箱，鵝卵石其實已經在箱子裡(50 個)、背包是空的。`theChestScreenClosedByTheServerEndsTheTask` 的佈置改成在存放的點擊之後(第一個 `click` 後 4 tick)關畫面，回報 `stored=none`、`left=wheat:12`，鵝卵石同樣已經在箱子裡。
  - 決定怎麼算：被打斷時先照箱子的實際內容(或重開後讀到的增量)補記，或在回報裡標出那一箱沒有確認。
  - **驗收**　上面兩個情境回報 `stored` 含 `cobblestone:40`，第一個案例補上回報數量的斷言，第二個情境補成案例。

- [ ] **R147. 拋竿後 1 秒內浮標消失，釣魚重拋時自己把浮標收回來，連續三竿判成沒拋出去**
  - `FishTask.bobberWillBeOut` 只看 `player.fishing` 與上一下的預期是否相符、距離上一下有沒有超過 `Confirm.BOBBER_CAST`(20 tick)，不記得那一下其實已經生效過。拋竿生效、浮標又在 20 tick 內消失時，`miss` 裡的 `reelIn` 把它當成拋竿還沒生效、照預期浮標在外面而按一下；伺服器收到時沒有浮標就變成拋竿，緊接著任務自己重拋的那一下又把它收回。重拋的確認 20 tick 到期時，期限用的是 `<=`，同樣的事每一竿重演，最後以 `PATH_BLOCKED`「bobber was not cast (3 times in a row)」結案。
  - 離線重現(`FishTaskFlowTest.aBobberRemovedWhileWaitingForABiteIsCastAgain` 的佈置)：把移除浮標的時間從第 30 tick 改到第 20 tick(拋竿在第 1 tick 送出)，送出 `t21 use`×2、`t41 use`×2、`t61 use` 後結案失敗；改到第 12 tick 也一樣(`t13`、`t33` 各兩下)。第 20 tick 的佈置只把 `<=` 改成 `<` 就會在第二竿恢復。原版浮標在 1 秒內消失的情況(落進岩漿、被別的外掛清掉)多常見沒有量過；拋竿確認真的到期(伺服器慢於 1 秒)時會不會同樣卡住也沒有驗。
  - 記下那一下已經生效過(看到 `player.fishing` 變過)就不再當成還沒生效；期限的邊界與 `UseItem` 的確認期限對齊。
  - **驗收**　上面的佈置在第 12 與第 20 tick 移除浮標時照常重拋並釣起來，並有離線案例。

- [ ] **R110. 走不到豬布林時誤報目標離開**
  - `BarterTask.nextGold` 的 `WalkToEntity` 缺少不可達的終止條件。區分走不到與目標消失，避免一直重試到整體逾時。
  - **驗收**　目標仍在但無路時，`BarterTask.conclude` 回 `PATH_BLOCKED` 並提示清路或走近。目標消失或超出範圍才回 `NOT_FOUND`。

- [ ] **R126. 量遠端伺服器彈回容器點擊要幾個 tick**
  - `DepositTask.STORE_SETTLE_TICKS`(6 tick)是推算的。在有延遲的伺服器上量畫面被重送的 tick 數，結果寫回註解。

- [ ] **R127. 近戰怪停在搆不到的距離不過來時，狩獵一直站著**
  - 離線重現：平地上殭屍被打兩下後每 tick 退 0.1 格、退到 x=12 停住，玩家停在離牠約 3.4 格(劍差 0.1 格搆不到)，戰術在 `hold_ground` 與 `close_in` 之間來回，6000 tick 沒有出手也沒有結案。`Footwork.eval` 裡再走近一步的代價(怪更早貼身)大於 `W_CLOSE_IN` 的好處，站位是在等怪自己過來。
  - 進遊戲確認會不會發生(白天的蜘蛛、目標是別人的殭屍、被地形卡住的怪)。會的話決定怪多久沒靠近就改成走過去打，或結案回報。
  - **驗收**　上述情境有離線流程測試，玩家出手或任務在期限內結案並說明原因。
