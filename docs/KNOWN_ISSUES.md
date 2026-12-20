# BlockAgent 已知問題

> 只留未結案的問題、下一步與驗收條件，按主題分組，不排先後。結案即刪，實驗過程與結果留在提交訊息。結案、搬走與改寫的規則見 [DEV_RULES.md §8](DEV_RULES.md)。做哪一件、先後順序只看[工作計畫](PLAN.md)；做到某個主題時才來這裡查相關的項目。偶發失敗另見[偶發失敗表](KNOWN_FLAKY.md)。

涉及尋路的舊問題可能只在 Baritone 上發生。動手修之前，先確認原案例用的是哪個尋路器，再用目前的 `OwnNav` 按原條件重驗。只用 `FakeNav` 重現的現象，先分清是任務決策還是替身行為。現版未重現時保留原驗收條件，證據不足就標為待確認，避免為舊引擎的行為修改現版。

## 測試成本

- [ ] **R142. 縮短整輪遊戲驗證的耗時(暫緩)**
  - **暫緩**　依歷史耗時把情境分給多個客戶端、跳過沒分到情境的測試類別(不空開世界)、原速情境沿用已啟動的遊戲、機器閒置時比較 1、2、3 個客戶端的總時間、實際 TPS 與失敗結果、逐一檢查本體最慢的十個情境並縮短可省的等待(保留驗收強度)。機器負載不固定，整輪之間的差異量不準，不設整輪時間目標。失敗重跑維持另開遊戲。
  - **驗收**　恢復時：客戶端數有閒置時的量測與採不採用的結論，本體耗時前十名的情境已逐一檢查。

- [ ] **R167. 基準腳本(`bin/baseline/`)的驗證還沒接好**
  - **改它就選完整回歸**　`bin/verify` 的 `pick` 認不得 `bin/` 底下的路徑，一律選完整回歸。`bin/baseline/` 的檔案不被平常的遊戲測試讀取：`summarize.py` 與 `gen.py` 的產出清單由 `src/test/python/test_baseline_*.py` 驗，產生的資料包只在實玩與 `BaselineGameTest`(設了 `BLOCKAGENT_BASELINE` 才跑)用到。在 `pick` 加一條 `bin/baseline/` 不需開遊戲，[DEV_RULES.md](DEV_RULES.md) §4 的說明跟著改。
  - **產生的指令沒有自動的語法檢查**　`gen.py` 改壞了要到遊戲裡載入才看得出來。可以在 `src/test` 用 26.3 的指令解析器(`Commands`、`CommandFunction.fromLines`)逐一解析產生的函式；原版註冊表凍結後建得出解析器，不需要開世界。
  - **驗收**　只改 `bin/baseline/` 時 `bin/verify changed --dry-run` 顯示不需開遊戲，`test_verify.py` 有這個案例。產生的函式有一行語法錯誤時 `./gradlew test` 會失敗，或寫明不做的理由。

- [ ] **R189. 改撤退與回血時，`bin/verify changed` 選不到戰鬥場地的撤退情境**
  - `bin/verify` 的 `GROUPS` 把 `core/combat`、`game/reflex` 對應到 `@combat @reflex`。`@reflex`(`TaskAcceptance.GROUPS`)只點名 `ReflexGameTest` 戰鬥場地(`Suite.optInFightArena`)的 `retreat` 與 `resume_home`；同一個場地的 `difficulty_safety`、`resume_home_pursuit`、`resume_home_moved`、`retreat_wall`、`terrain_high`、`cover_route`、`retreat_corner`、`lit_tnt`、`ghast_far_retreat` 要點名或完整回歸才跑。
  - 實例：2026-12-20 改 `Posture` 的射手緩衝(普通難度要等射手 60 tick 沒看到自己才回血)時只跑了選出的題庫，`difficulty_safety` 等回血的時間沒跟著改，合進 main 後到完整回歸才失敗(重跑仍失敗)。
  - 做法二選一：把這些情境加進 `@reflex`；或在 `FILES` 讓 `core/combat/Posture.java`、`game/reflex/RetreatReflex.java` 另外選這些情境。先量這些情境加總要跑多久再決定。
  - **驗收**　只改 `Posture.java` 或 `RetreatReflex.java` 時，`bin/verify changed --dry-run` 選到上面全部的撤退情境；`test_verify.py` 有這個案例。

- [ ] **R190. `bin/verify accept` 只看最近一次驗證，較寬那一輪的待審項目會被蓋掉**
  - `changed`、`cases`、`full` 每次都從空的紀錄開始並覆寫 `build/verify/latest.json`，只有 `failed` 接在同一份報告後面；`review` 與 `accept` 只讀這一份(`bin/verify` 的 `judge`)。先跑完整回歸或 `changed` 留下待審項目，接著用 `cases` 只重跑其中幾個情境，`accept` 就只照這次重跑判定，前一輪沒登記的待審項目不再出現。
  - 實例：2026-12-20 收割那批先跑 `bin/verify changed`，留下 `precious_tool_protection` 待審；修好測試後單跑 `bin/verify cases precious_tool_protection`，`accept` 就全部打勾，前一輪那一項沒有用 `review` 登記。同一天另一批的完整回歸也有 6 項待審，被點名重跑那一輪蓋掉。
  - 做法：讓點名重跑能接在同一份報告後面(像 `failed`)；或 `accept` 發現同一個 HEAD 或同一個 `--base` 先前還有沒審完的待審項目時不准驗收。
  - **驗收**　前一輪有沒審完的待審項目時，只重跑其中部分情境，`bin/verify accept` 仍回非 0 並列出那些項目；`test_verify.py` 有這個案例。

## 架構重構

保留工具快照、提示詞、事件、錯誤碼、反射名稱與 [SPEC.md](SPEC.md) 的安全規則和共用數值。改決策先確認情境表，再以單元測試、遊戲測試及基準對照驗收。新功能只加在已完成重構的領域，缺陷另案處理。

- [ ] **R93. 自寫尋路器還沒收尾的部分**
  - **搜尋沒有結論或等得久的佈置**　算路的入口是 `RouteSearch`，做法與各項額度在程式裡(位置見 [ARCHITECTURE.md §4.7](ARCHITECTURE.md))。算路是單一的正向搜尋，走、挖、墊照成本一起比，總預算 15,000 個節點(`SearchConfig.DEFAULT_TOTAL_BUDGET`)。
    - 要挖、要墊才到得了的目標在遊戲內實際等多久還沒量(`@nav` 題庫 `nav_search` 的 `wait`；離線的 tick 數見 `RouteSearchTest` 的輸出)。埋在地下、凹槽裡、樹冠下的目標靠挖掘下界場(`DigField`)在 4–17 tick 內找到(`RouteSearchTest.digsToBuriedTargetsWithinBudget`)；封死的小屋(`sealed_hut`)挖開牆進去，但它的地面只有一層、底下是空的，場的值被底下的空處拉低成挖一格的成本，等滿 30 tick 才找到；實玩預算用完的傾印裡，trip 1276、1313、1263 仍用完預算(1263 先走一段)，1258、1270 的目標旁邊不挖就走得到一大片地方(場到處是 0，幫不上)，還沒查各自卡在哪裡。
    - 預算內找不到、不說成無路也不挖放的佈置(`RouteSearchTest`)：門在一百格外或根本沒有門(`house_door_100`、`house_door_150`、`wall3_gate_100`、`wall3_gate_-100`、`castle6x4_gate_100`)、未載入擋住來路(`gate_unloaded`、`house_unloaded`)、大洞穴(`cave_large`)、封死的長屋(`house_sealed`：屋裡的走道比 `DigField.OPEN_CELLS` 大，場當成開闊地不建)，以及大迷宮。繞不完的大台地(`plateau_large`)與材料只夠一階的梯田(`terraces_mat_1`)現在沒有單獨的斷言。
    - 要挖的路找到後再找最便宜的路最多 5,000 個節點(`Pathfinder.DIG_SECOND_PASS_NODES`)：地下房間與深礦(`room_h3`、`room_h4`、`room_h6`、`room_h3_corner`、`dig_soft_top`，共等 13–17 tick)與樹冠正下方的目標(`under_canopy`，17 tick)這一輪用完也沒證明先找到的最便宜，多等 10 tick。
    - 河谷中央、和兩岸同高的懸空目標(離谷底 6 格、離岸 10 格)：`RouteSearchTest.valleyWithAndWithoutHeight` 接受找到與預算用完兩種結果，還沒有結論。
    - 離地 30 格的懸空平台往正下方的地面：基準薄地面的 `goto` 兩次用完 15,000 個節點，回 `PATH_BLOCKED`(`nav_trip_failed phase=2 reason=budget_exhausted`，停在平台上)，AI 之後改墊柱子下去。這是改成單一正向搜尋之前跑的，現版還沒重跑，也沒有離線佈置。
    - 局部坍塌的礦道：施工估計先照下界版展開 1,000 個節點(`Pathfinder.PHASE_TWO_EXACT_NODES`)才換上，落石短的接得回礦道；落石更長、1,000 個節點內接不回時仍可能鑿穿上方儲藏室的地板。要比較「檢查局部替代通道」與「密集挖放累進加價」兩種做法，並量追蹤挖放歷史的成本。
  - **回程與先安全靠近**
    - `goto` 走向未載入邊界的那一段要回得來才走，回程一律用不挖不放的走法；回程能不能照任務自己的規則算還沒定。其他任務走向未載入邊界時不檢查回程。
    - 先安全靠近接在固定目的地的 `goto`，與 `hunt` 走向目標的那幾趟(拉開、找站位不用)。`hunt` 的重試條件：走向目標的一趟導航沒到就停下時，這一趟離目標最近的距離要比之前各趟最近的再近 `HuntTask.MIN_TRIP_GAIN` 格才算有進展，連續 `HuntTask.MAX_STALLED_TRIPS` 趟沒有就結案、回報導航交代的原因；比的是離目標的距離而不是有沒有移動，打中一下就從頭算。這兩個值是設計取捨，還沒有實玩數字。擴及其他任務前先核對採礦、清場的重試條件與釣魚、折躍門的站位處理，避免把移動誤當進展。
    - 反射與戰鬥的部分路徑不停在龍息雲邊與貼著火、岩漿的格子；個別反射另有的安全條件還沒有接進來。
  - **還沒量的**　client tick 耗時的 P95、P99 與最大值；設目標到踏出第一步的 tick 數；替身物理與遊戲在各種動作上的 tick 差距(每種動作做一個同佈置的遊戲情境，對照離線的 tick 數)。`NavCosts.PLACE_PENALTY_TICKS`(墊腳加價)與 `OwnNav.THREAT_REPLAN_MIN_STEPS` 的註解標著未驗證。
  - **驗收**　上面每一項有處理結果，或有量到的數字與不處理的理由。

- [ ] **R94. 將分散的種類判斷移入知識表**
  - 各任務與工具的書、桶、打火石，以及 `TotemRefill`、`Hands`、`CombatSensing`、`SurvivalScan` 的圖騰與牛奶改查物品表。
  - 傳送門任務改問 `PortalScan`。講台、堆肥桶和拉桿隨 R95 處理。腳下與釣點的水改查共用快照。
  - **驗收**　`Combat`、`CombatSensing` 等只保留即時狀態與戰術判斷，固定特性進 `MobTable`。其餘種類判斷只留在知識表與轉接點。

- [ ] **R176. 讀方塊沒有共用入口，新任務都會撞到舊式寫法的基準**
  - [ARCHITECTURE.md](ARCHITECTURE.md) §4.2 寫方塊沒有共用的查詢入口、各處直接讀 `level.getBlockState`；`LegacyPrimitivesTest` 卻把「直接讀方塊」列為只能變少的舊式寫法。新任務只要讀方塊就讓計數加一，只能靠別處的整理抵掉(`MakePathTask` 把讀取集中成一處，再合併 `sleep` 裡同一張床的兩次讀取)。
  - 決定讀方塊的共用入口長什麼樣(同一 tick 共用一份、或照區域快取)，或讓基準把「經由單一入口讀」的新任務排除。
  - **驗收**　有決定並寫進 ARCHITECTURE §4.2；新任務讀方塊不必再找別處抵銷。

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
  - 用 `bin/flaky-rate` 量修正前後的通過率，重複次數見 [DEV_RULES.md §4](DEV_RULES.md)。`bin/verify` 讀取下表首欄與末欄來標出同訊息，新增時填入斷言訊息的固定片段。

  [偶發失敗情境與訊息特徵](KNOWN_FLAKY.md)

  - **驗收**　程式未改動時，完整回歸連續數輪：實機必過全過、必審的失敗全部審完([DEV_RULES.md §4](DEV_RULES.md))。

- [ ] **R145. 遊戲情境失敗時一律印出當次行動記錄**
  - 現在由各情境自己判斷何時印(`System.out.println(since(k, mark))`)，條件常比下面的驗收少：`herd_resumes_after_takeover`、`herd_sheep_through_gate` 與 `herd_waits_for_stragglers` 在柵欄門沒關、人沒出欄、關門後羊又跑出來時不印。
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

- [ ] **R191. 尋路的效能基準在機器忙時讓離線必過失敗，擋住實機驗證**
  - `NavExperimentsTest.projectMapsAndThroughputBenchmark` 用牆鐘時間斷言每 tick 節點配額的 P95 低於 15ms。它在 `./gradlew test` 裡，`bin/verify` 把它當離線必過：沒過就「離線必過沒有全過，沒有開遊戲」，結束碼 1。
  - 實例：2026-12-20 同一台機器同時有別的 worktree 在跑 Gradle 與遊戲測試時，量到 P95=15.65ms，那一輪實機驗證沒開遊戲；那次的改動只動走路的轉向，不動搜尋。同一天另一次全部單元測試也只有這一項因負載失敗，單獨跑時通過。
  - 做法：把吞吐量基準移出預設的 `test`，改成另外點名的量測(和 [DEV_RULES.md](DEV_RULES.md) §4「效能變動不當成一般遊戲測試的硬斷言」一致)；或改成和同一次執行裡的對照量測比相對值。改導航搜尋時用什麼指令量效能，寫進 DEV_RULES §4。
  - **驗收**　機器有其他 Gradle 或遊戲在跑時，`./gradlew test` 不會因這個基準失敗；搜尋變慢一倍時，指定的量測指令仍會失敗。

## 已知缺陷

### 移動與世界安全

- [ ] **R193. 地獄開路重算把同區塊相鄰位置判為未載入，提早停止**
  - `nether_road_sample` 種子 4，從 (1116,36,-1516) 到 (1391,70,-1502)。在 (1177,46,-1513) 因危險成本上升重算，下一格 (1178,46,-1513) 報未載入，還有 214 格就結案。回報有標明未抵達。
  - 比對當下客戶端區塊與尋路讀取範圍，釐清相鄰格為何讀不到，確認是否只有加速測試出現。
  - **驗收**　重播上述重算，已載入且可通行的相鄰格能繼續走，確實未載入時不冒進，回報實際進度與停止原因。

走路、採礦與墊高時保住玩家、建築與物資，以及回報路上改了什麼(第一階段)。

- [ ] **R178. `goto` 不沿著 `make_path` 開好的長路走，半路會挖放**
  - `make_path` 一段一段開(`RoadLegs`)，路接近起點到目的地的直線；`goto` 照自己的規則整段算，一次算不到的長路照最有進展的停點分段，停點不一定在開好的路上，接下來的那一段可能另找路線、為了更近而墊腳或挖穿。地獄門到堡壘的驗收情境(`nether_fortress_roads`)整段 `goto` 回起點時曾經半路放方塊；現在情境改成沿開路時站過的格子每 16 格 `goto` 一次(驗的是路本身走得通)，整段 `goto` 沒有驗。離線的 `NetherRoadReplayTest` 那條 97 格的路整段 `goto` 只用走的，因為一次就算得到。
  - **驗收**　堡壘情境開好的路(三百多格)，整段 `goto` 回起點再回終點都只用走的、不受傷；或寫明 `goto` 遇到開好的長路時要怎麼認得它。

- [ ] **R179. `make_path` 從低處往回開到高處的起點，不走去程架好的高橋，另開一條低路，最後爬不上去**
  - 離線重放堡壘第 1 條(起點 y=70、終點 y=58)：去程在 y=70 架橋、終點前挖成往下的台階(挖 11 放 378)；從終點開回起點時第一段從終點附近的低地出發，每一段只看自己往前 16 格，留在低處往前鋪比繞回台階、走上橋便宜，於是在橋底下 y=59 另鋪一條(放 343)，到了起點正下方差 11 格，開路不能在半空往上墊(要補兩側的墊柱子不排)，連續用完額度後停下。再開一次去程、回程都不動工，但回程同樣停在起點下方。地獄那條線與堡壘第 2 條來回第三、四次都不再動工。
  - **驗收**　堡壘第 1 條重放開回起點時開得到，且走的是去程的橋或只多動工幾格；或寫明開路遇到要往上爬的懸空段時怎麼做。

- [ ] **R180. `make_path` 開出來的路保留零碎的起伏**
  - 路照直線一欄一欄排，每一欄的腳高照 `RoadPlanner.OFF_SLOPE_TICKS` 往斜線靠，路上凹下去又上來、凸起來又下去的地方不一定削平填平。每條路的輸出都有上下台階的次數(離線重放的 `ups`、`downs`，遊戲情境 `nether_fortress_roads` 每條路的摘要)。
  - 回程重開：原本的驗收用的遊戲去程(`nether-road/game-outbound-changes.txt`，情境 `make_path_nether` 那次去程的挖放)是舊的找路做法開的，那時路會繞、分段排，回程的目標落不到去程的路上；這份紀錄與它的離線重現已經刪除。直線版去程與回程走同一串欄，「套上遊戲去程的挖放後，回程挖放不超過 `NetherRoadReplayTest.BACK_WORK`」這條驗收不再適用；離線重放自己開的去程，回程照樣驗 `BACK_WORK`。
  - 情境 `make_path_nether` 回程照續做與反方向的用法呼叫(`from` 是去程的目的地、目標是去程的起點，同一條線)，斷言不挖不放；改成這樣之後還沒在遊戲裡跑過。之前回程沒帶 `from`，從終點旁一格另畫一條線，在旁邊又開了一條路(挖 56 放 28)。
  - **驗收**　堡壘第 2 條的上下台階次數明顯下降，`MakePathTaskFlowTest.fromAHighPlateauTheRoadCutsDownToTheGroundInsteadOfBridging` 照過；情境 `make_path_nether` 的回程斷言(不挖不放)在遊戲裡通過。

- [ ] **R181. `make_path` 在隨機取樣的地獄路上有幾類停下或走回的缺口**
  - 離線的 `ManyRoadsReplayTest` 在堡壘那三塊擷取地形上照固定種子取 33 條路(每塊 10 條一般的路，另 1 條直線穿過堡壘)，預期結果逐條寫在測試的表裡(`EXPECTED`，類別是 `Gap`)。21 條開到而且 goto 走回不挖不放，3 條照規格停在被不准挖的方塊整面擋住的地方(`WALLED`)。其餘 9 條是已知做不到的：
    - **空中要往上(`CLIMB_OVER_AIR`，5 條)**　路已經離斜線 `RoadPlanner.OFF_SLOPE_LIMIT` 格，前面懸空，要往上才回得到斜線，開路在空中沒有往上一階的走法，停下的主要原因是離斜線超過上限。
    - **重放比遊戲嚴(`REPLAY_OWN_BLOCK`，0 條；`2 143,83,-43>257,82,-25`、`3 -514,62,-3>-475,86,-81` 停下的明細裡仍有)**　候選走法要挖這條路自己放的方塊，重放的地形(`CapturedTerrain.canBreak`)只看原始地形，原本是空氣的格子判成不准挖；遊戲裡同一次 `make_path` 自己放的方塊是可以清掉的格子。那兩條停在同一欄，主要原因現在分別歸到 `STEEP_AT_END`、`CLIMB_OVER_AIR`，明細裡還有挖自己放的方塊被擋下的走法。遊戲裡會不會開到沒有驗；要比照遊戲就讓重放准挖這條路自己放的方塊，再重看這兩條。
    - **走回檢查要求補寬(`WALK_BACK_NEEDS_WIDTH`，1 條)**　懸空段做完這一步走不回去，主要原因是 `one way`：走回的檢查要懸空路面維持 3 格寬，回程不放方塊補不了。
    - **終點前太陡(`STEEP_AT_END`，2 條)**　穿堡壘的那條取樣路，直線沒有整面被擋，終點前坡太陡(主要原因是到不了終點的高度)，又碰到不准挖的方塊，70 欄開到第 68 欄停下；`2 143,83,-43>257,82,-25` 114 欄開到第 110 欄停下，主要原因也是到不了終點的高度。
    - **goto 走回墊方塊(`GOTO_BACK_PILLARS`，1 條)**　路開到了，goto 從終點走回時第一次搜尋用完節點、停在路外的天然岩架上，接著往回爬時墊了 2 格。屬於 R178。
  - **驗收**　表裡標成缺口的路逐條改成開到(或照規格停在 `WALLED`)並更新表；`REPLAY_OWN_BLOCK` 先讓重放比照遊戲再判斷。

- [ ] **R182. 開路排路在遊戲主執行緒上同步算，會卡住遊戲**
  - `OwnNav.beginSearch` 在主執行緒呼叫 `RouteSearch.start`，目標是 `Goal.Road` 時在建構時就把看得到的整段排完(`RoadPlanner.plan`)，花的時間記在 `nav_search` 的 `plan_ms`。遊戲裡那條 97 格的地獄路(情境 `make_path_nether`)排了 8 次，共 425 ms，最久一次 110 ms(測試機，tick rate 200)。每次停下來插火把，手上的路線就丟掉，插完從站的地方重排一次看得到的 50–70 欄。
  - 兩種做法，還沒做：
    - **插火把時不放棄手上的路線**：導航加「暫停但保留路線」，插完火把從同一步接著走。恢復前確認人還站在那一步的起點，並用 `PathValidator.firstInvalidStep` 驗剩下的步驟，不成立就照舊重排。減少排路的次數。
    - **排路分次推進**：`RoadPlanner` 的逐欄排路改成可以每個 tick 排一部分(和一般搜尋的 `step(quota)` 一樣)。總計算量不變，單次卡住的時間變短；排路期間人站著等，排路超過 `Walk.REPATH_TICKS` 時會開始符合「沿用路線」的條件。
  - **驗收**　選一種做完，`make_path_nether` 的 `plan_ms` 合計或最久一次明顯下降，`nav_search` 照常記下。

- [ ] **R185. 排好路之後才落到路上的礫石，開路踩上去而不挖開**
  - 離線重現：`MakePathTaskFlowTest.gravelThatFallsOntoThePlannedRoadIsCrossed`(平地，人走到第 3 欄時第 8 欄路上的腳與頭兩格落下礫石)：開到終點、走得回去，但只挖掉頭那一格，路在第 8 欄踩上腳那格的礫石(y=65)，礫石留在路上。原因還沒查。
  - **驗收**　上述案例兩格都挖開、第 8 欄走 y=64，案例改成斷言挖開。

- [ ] **R186. 插不了火把的落腳格算成照亮了，附近留著暗、回報也不說**
  - `MakePathTask.lit` 把插不了的格子(`Torches.missed`)在照得夠亮的距離內當成處理過，下一支插在那個距離之外；插不了的那一格和它前面幾格因此離每一支火把都太遠。回報只有 `torch_missing` 的格數，沒有 `unlit` 範圍。
  - 離線重現：`MakePathTaskFlowTest.aCellThatCannotTakeATorchIsReportedMissingAndTheNextTorchIsBeyondItsReach`(第 1 欄的地板是 7 層雪，40 格暗路)：回報 `torches_placed=2 torch_missing=1`，火把在第 15、29 欄，第 0、1 欄離最近的火把超過 13 格。
  - **驗收**　上述佈置不留暗處(在附近能插的格子補插)，或回報沒照亮的範圍；案例照改。

- [ ] **R195. PATH_BLOCKED 的原因說不出是岩漿瀑布**
  - `make_path` 只開直線、被擋就停下說明原因，繞路交給 AI 決定；停下本身是對的，缺的是 AI 看得懂的原因。
  - 實例：2026-12-20 `nether_fortress_roads` 第 1 條(從 -1,70,1 到 -98,58,123)停在 -50,67,62，回報 `PATH_BLOCKED`：`blocked at -50,67,63: WALK to -50,67,63: a block to place has nothing to attach to at -49,69,64`。存檔裡 -49,64 這一欄從 y=66 到至少 73 都是往下流的岩漿(`lava level=8`)，-49,69,64 的六個鄰格全是空氣或岩漿。這一格是落腳處 -50,67,63 斜對角那一欄、人頭上一格，照開路的規則要在這裡封住從上面流下來的岩漿([ARCHITECTURE.md §4.7](ARCHITECTURE.md) 開路那一條)，四周沒有面可貼就排不出這一步。
  - AI 從「要放的方塊沒有地方貼」看不出擋路的是一道岩漿瀑布，也就不知道該換一條避開它的直線(往哪邊偏、偏多遠)。
  - **驗收**　同樣的佈置(離線：岩漿從上方一路流下，路旁頭上要封的那一格沒有面可貼)停下時，回報說得出擋路的是流下來的岩漿與它在哪一欄；工具說明跟著寫。

- [ ] **R196. 開路在岩石裡有垂直轉彎：已修，待實機確認**
  - 規格：斜著穿岩石時兩個轉角一起挖開沿對角線直走，岩石裡不該有垂直轉彎。
  - 原因(離線重放 `road-3` 擷取地形，先重放第一條線到 -208,65,-44、套上它的挖放，再從那裡重放第三次呼叫的線)：-655,49,-140 到 -656,49,-141 那一步頭頂是岩石(y=50)、腳下一路是空的。斜向的每一種走法都排不出來：斜走沒有地板，斜著挖(`ActionRules.tryDigDiagonal`)要落腳處先有地板，斜著鋪(`ActionRules.tryPave`)又不挖身體經過的格子(`solid body cell (paving diagonally does not dig)`)；排路照規格改走兩步正向經過轉角(`RoadPlanner.viaCorner`)，在岩石裡挖出東一格、北一格的鋸齒。重放裡走的是另一個轉角(-655,-141)，遊戲走 -656,-140，兩個都是經過轉角。修法：斜著鋪也照斜著平挖挖開兩個轉角與終點的腳與頭(`ActionRules.tryPave`)。離線案例 `RoadSearchTest.underARockCeilingOverAVoidTheDiagonalIsDugAndPavedStraight`。
  - 離線的判斷原本把經過轉角的兩步一律不算(`RoadReplay.Road#turns`)，所以重放沒擋到；現在岩石裡的經過轉角也算，和情境的 `turns` 一樣，`FortressRoadReplayTest`、`ManyRoadsReplayTest` 都檢查。兩邊還有兩處不同：情境的「挖過」看轉彎那一格(腳或頭)是不是開路挖的，離線看前後兩步都有挖；情境只放過液體與挖不動的轉角，離線另外放過規則不准挖的(例如堡壘的方塊)。轉角照規則挖不了時經過轉角是規格准許的，情境在堡壘旁邊可能把這種算成岩石裡的垂直轉彎；兩邊共用一個判斷要放在 `src/main`(遊戲測試看不到 `src/test`)。
  - **驗收**　`nether_fortress_roads` 第 3 條實機 `dug_right_turns=0`；有剩的照 `dug_right_turn_at` 核對轉角是不是照規則挖不了的。

- [ ] **R163. 尋路成本不算虛空邊緣**
  - [SPEC.md](SPEC.md) §7.1 的虛空邊緣扣分只用在走位與躲龍選位，尋路不算，所以省略 `y` 的 `goto` 在到達範圍內整欄沒有方塊時只能直接拒絕。把虛空邊緣加進每格既有的危險倍數(多一個來源，不另開欄位)。
  - 加了之後決定省略 `y` 的 `goto` 那一條拒絕還要不要留。
  - **驗收**　終界外島的邊緣有離線案例：有離邊較遠的路時不貼著邊走。[SPEC.md](SPEC.md) §7.1 的說明跟著改。

- [ ] **R170. 墊高途中遇到龍息等動態危險就被打下來**
  - `realistic_end_island`(2026-12-16 完整回歸)：`goto` 墊到柱腳第 3 格(9,64,37)時龍息落在身上，躲龍息的反射在一格寬的墊腳柱上找不到落腳處(`breath_avoid_target … to=none`)，連挨兩下(血 20→4)後被推出柱子摔回地面。之後柱腳還罩著那團龍息，重算要繞到旁邊墊，用完 15000 個節點(離線案例 `EndPillarClimbReplayTest`)。
  - 第 3 格只摔 3 格；墊到第 15 格時同樣被推出去就會摔死。搜尋算得出路，不代表墊的過程安全。
  - 跟 `make_path` 的往上開路一起考慮：墊高時危險落下來要停、往下退、還是繼續墊，反射在墊腳柱上可以去哪裡。
  - **驗收**　有決定。離線案例：墊到半空時龍息落在墊腳柱上，代理人照決定處理而不摔落。

- [ ] **R165. 守門員認不出用天然材質蓋的東西**
  - `RuleGuard.allowPathBreak` 對不在帳本裡、材質在天然白名單(泥土與草地、石頭與深板岩、沙、砂岩、原木、樹葉、黑曜石)的方塊放行。裝模組之前蓋的、別的客戶端或別人放的都不在帳本裡，所以蓋在草地上的房子、拿天然石頭當牆和地板的基地、用原木或砂岩蓋的房子，尋路都拆得動([SPEC.md](SPEC.md) §2.2 第 5 點的已知限制)。尋路器只在選路這一側避免有現成的路時開新通道，沒有路時照樣會拆。
  - 基準的實例：採鐵跑兩次，`mine` 的導航兩次都從房間開新通道(`nav_search phase=2 breaks=3`)，房間的天然石頭地板少 4 格(那團礦埋在地板正下方)。礦場整理那一輪礦道的石階少 2 格。三次的回報都沒有提。這些是改成單一正向搜尋之前跑的；現在挖的成本依位置計價、靠近受保護方塊加倍，但沒有路時照樣會拆天然材質。
  - 決定要不要補、怎麼補(例如讓使用者或 AI 圈出受保護的範圍)。
  - **驗收**　有決定。要補的話有離線案例：受保護的天然材質牆與地板，尋路在沒有其他路時也不拆。

- [ ] **R161. 藍圖舊版的格子在世界邊界外時，預檢略過、紀錄照樣當成處理完**
  - `BuildPreflight.inspect` 對只在舊版出現的格子，`isInWorldBounds` 或 `getWorldBorder().isWithinBounds` 不成立就 `continue`，不列為阻擋。世界邊界在建好之後縮小時，邊界外的自有方塊還在，`demolish` 拆完邊界內的就刪紀錄，續建也會把舊版本從紀錄拿掉(讀程式推得，沒有重現；替身的世界邊界是原版預設)。區塊沒載入與相符卻不是自己的方塊已經列為阻擋，這是另一個觸發。
  - 決定邊界外的格子怎麼算：列為阻擋(紀錄留著、回報哪幾格)，或回報後照樣當成處理完。
  - **驗收**　有離線案例(替身縮小世界邊界)，邊界外還有自有方塊時紀錄照決定處理並回報。

- [ ] **R174. `scaffold_left` 在兩個工具裡意思不同**
  - `goto` 的 `scaffold_left` 是結案時還留在世界上的墊腳位置清單(導航沿路放的方塊)；`build_blueprint` 施工中的 `scaffold_left` 是現在立著幾格鷹架的數量，結案拆掉時另寫 `scaffold_removed`。同一個欄位名一邊是位置、一邊是數量，一邊是留下的、一邊是暫時的。
  - **驗收**　統一成一種意思(位置清單或數量擇一，並寫清楚是「結案時留下的」)，另一種改名；工具說明與快照一併改。

- [ ] **R187. 搜尋排出的路線裡，前面的步驟挖掉後面步驟要踩的地板，採用前重查擋下後又重搜出同一條路**
  - 不開路的搜尋看的是動工前的世界([ARCHITECTURE.md §4.7](ARCHITECTURE.md))，每一步只帶自己要挖放的方塊；`OwnNav` 採用路線前的重查(`PathValidator.firstInvalidStep`)會把前幾步的挖放疊上去再驗，所以擋下。重搜一次得到同一條路，以 `PATH_INVALIDATED`「`adoption_recheck_repeated_at_<步>`」結案；呼叫端換目標再叫一次也一樣。
  - 12-20 `mine_natural_return`(run 目錄 `build/verify/1797743811673483000`，在 #13 修正分支的 worktree 裡)：撿掉落物時從 85,14,93 走回上層，第 0 步 `DIG_ASCEND` 挖掉 85,15,92，第 2 步 `STEP_UP` 要站上 85,16,92，它的地板就是 85,15,92。trip 135–141 每次都這樣，掉落物留在原地(`drops_left=3`)。
  - 重現：同一個 run 目錄的 `nav-dumps-200/20261220-131709-0002-trip-135-path_invalidated.search.json`、`20261220-131709-0003-trip-136-path_invalidated.search.json`、`20261220-131709-0004-trip-140-path_invalidated.search.json`，`SearchDump.fromJson` 讀進來後 `Snapshot.replay()` 得到上面那條路，`PathValidator.firstInvalidStep(snapshot.grid(), 路線, snapshot.rules(), snapshot.config(), snapshot.availableScaffold())` 回 2。
  - 12-19 實玩的 mine#266 也出現過 `path_invalidated adoption_recheck_repeated`，是不是同一種還沒對過傾印。
  - **驗收**　上面三份傾印的離線案例 `firstInvalidStep == -1`(搜尋排出的路自己前後一致)；或寫明重查擋下後怎麼不再重搜出同一條路，案例改驗重搜得到另一條可採用的路，或照實回報走不到。

### 確認伺服器結果

- [ ] **R194. 耕種完成回報與伺服器剩餘作物數量不同**
  - `till_clears_grass_and_waters` 回報 `planted=47/47`，結案時伺服器只有 46 格耕地上有小麥。作業中玩家在 (0,−60,6) 附近落地觸發 `FarmlandBlock.fallOn` 與 `turnToBaseBlock`。`FarmTask` 按當時播種成功的格子累加，仍需確認退回的格子與缺株是否相同。
  - 記錄每格播種、踩壞及結案時的狀態，固定重現已播種後又被踩壞的情境，區分曾經種下與最後保留的數量。
  - **驗收**　原草地情境結案時仍有 47 格耕地上有小麥，水源和他人木板不變。受控反例缺株時不誤報全部完成，也不重複計入補種數量。

送出後以伺服器實際結果為準，不照客戶端預測回報(第二階段)。

- [ ] **R150. 確認期限照伺服器延遲預算統一**
  - [SPEC.md §4](SPEC.md) 訂了延遲預算 10 tick，`Confirm` 現在各列假設的延遲不一致：合成結果格 5 tick(`RESULT_SLOT`，見 R138)，其他多半 20 或 40 tick。
  - 在 `Confirm` 定一個延遲預算的常數，照下面的分類改：伺服器接受時不回應的那一類改成「預算 + 1 tick」；機制要時間的寫成「機制時間 + 預算」；有確認訊號的不必縮短，註解寫明屬於哪一類。R138 的期限一併處理。
  - 離線案例用 `serverDelay` 掃 0、1、3、6、10 tick(結果要對)與 11、12、20 tick、永不回應(逾時或未確認，不誤報成功、不重做)。
  - 在有延遲的伺服器上量容器點擊被整包重送要幾個 tick，校驗替身的假設與 10 tick 這個值，結果寫回 SPEC 與註解(原 R126)。
  - **各列的分類**(延遲預算 10 tick，容器點擊類的期限是預算 + 1 = 11 tick)：
    - 有確認訊號：`BLOCK_PLACED`(102)、`BLOCK_USED`(100)、`COMMAND_CHANGE`(100)、`MOUNTED`(100)、`MENU_OPENED`(20)、`SERVER_RESULT`(25)、`TEXT_SAVED`(40)、`SLEEP_STARTED`(40)、`PORTAL_LIT`(40)、`EYE_THROWN`(20)、`BOBBER_CAST`(20)、`BOBBER_REELED`(20)、`GOLD_TAKEN`(20；javap 26.3 `Piglin.mobInteract` 在客戶端不扣金錠，背包少一個也是伺服器同步的)、`LOVE_HEARTS`(20)、`LEASHED`(20)、`LEASH_MOVED`(40)。期限都不短於預算，只缺註解寫明類別。
    - 有確認訊號但對不上：`MENU_CONTENT`(40)到期後照畫面上現有的內容做(`OpenMenu.open` 的 `Wait` 沒有 `orFail`)，不是回報未確認；`RESULT_SLOT`(5)短於預算(R138)；`BUCKET_FILLED`(100)等的條件是背包多一個水桶，但 javap 26.3 `BucketItem.use` 在客戶端也呼叫 `pickupBlock` 與 `ItemUtils.createFilledResult`，那是預測(`FarmTaskFlowTest.aFillTheServerRefusesLeavesOnlyAPredictedBucketAndThePourFailsToo` 已經看得到)。
    - 容器點擊：`CLICK_ROUND_TRIP` 已照預算 + 1 改成 11，但數值是直接寫的，沒有從預算常數算；`MENU_QUIET`(20)與 `QUICK_MOVE`(40)長於 11(不會算錯，只是多等)；`DOOR_CLOSED`(12)與 `ITEM_PICKED_UP`(12)的註解已寫明「預算 10 + 伺服器 1 + 客戶端 1」，但數值是直接寫的，沒有從預算常數算；`RESULT_TAKEN`(12)等的是客戶端預測的結果格變空，點下去當下就成立，實際只等 1 tick(R157)。`MenuSettle.QUIET_TICKS`(2)也不是一個來回。
    - 機制要時間：`BLOCK_BROKEN`(600)是挖掘時間的上限，沒有加上預算，而且等的條件是客戶端預測挖掉(呼叫端要另外等伺服器：`MineTask`、`BreakTask`、`HarvestTask`、`BuildTask` 的清場與 `RemoveScaffold` 等那一格的回送)。
    - 不屬於三類、以客戶端接受或預測為準：`ENTITY_ACCEPTED`(1，R136、R159)、`PEARL_THROWN`(1，客戶端丟出當下就開始冷卻；`GatewayTask` 之後等真的被傳送走才算成，沒有誤報)。要歸到上面某一類或寫明為什麼例外。
  - **`Confirm` 以外的期限**(`Confirm` 說全專案的確認期限都列在那裡，這些沒有)：`OwnershipLedger.CONFIRM_TICKS`(100，`BLOCK_PLACED`、`BLOCK_USED` 跟著它)、`ClearAreaTask.CONFIRM_TICKS`(100)、`AttackConfirm.ATTACK_CONFIRM_TICKS`(10，只寫行動記錄，等於預算但沒加 1 tick)。讀伺服器結果前的最短等待短於 11 tick：`GrindstoneTask.RESULT_MIN_TICKS`(2)、`AnvilTask`、`SmithingTask`、`StonecutTask`、`TradeTask` 的 `RESULT_MIN_TICKS`(3)、`TradeTask.TAKE_GAP_TICKS`(3)、`EnchantTask.OFFERS_MIN_TICKS`(2)、`CraftTask.TAKE_MIN_TICKS`(3)、`EatTask.EFFECT_SYNC_TICKS`(2，吃完只等 2 tick 就讀狀態效果)、`CrystalTask.SETTLE_TICKS`(5，讀扣了多少血)。砂輪與鐵砧的產物在客戶端就算得出來，最短等待一過就取產物，這時伺服器可能還沒處理放料。`Task` 最後一步做完只晚 1 tick 就回報並關畫面，不是一個來回(R157 的共同原因)。`PenGate.CONFIRM_TICKS`(20)是開門確認之後再點一次前的間隔、`ShootTask.IMPACT_SYNC_TICKS`(3)是等兩個伺服器封包的先後，都不是確認期限。
  - 改 `game/act` 的共用底層，收尾跑全部題庫。
  - **驗收**　`Confirm` 每一列的期限都能從預算與註解寫明的機制時間算出來；上述延遲的離線案例通過；遠端量測有結果，或寫明為什麼沒量並留下編號。

- [ ] **R138. 合成等產物格只等 5 tick，伺服器慢一點就誤報配方不成立**
  - `CraftTask.takeResult` 等產物格用 `Confirm.RESULT_SLOT`(5 tick)，它的說明寫客戶端自己會算；原版合成格的產物只有伺服器算(javap 26.3：`CraftingMenu.slotsChanged` 透過位置存取、`InventoryMenu.slotsChanged` 只在 `ServerLevel` 呼叫 `slotChangedCraftingGrid`)，要等一趟來回。離線重現：`CraftTaskFlowTest` 做得出來的兩個案例在 `serverDelay` 8 tick 時以 `MISSING_MATERIALS`「grid did not produce」結案；7 tick 以內做得出來，是因為前一步 `MenuSettle` 多等了幾個 tick，拿掉它 6 tick 就誤報。替身的回程是 0 tick，真的伺服器來回更長。
  - 合成的產物格改用等伺服器的期限(`SERVER_RESULT`，或照量到的來回時間)，`RESULT_SLOT` 的說明照原版改正；其他地方沒有用到 `RESULT_SLOT`。
  - **`MenuSettle` 到底擋了什麼**　拿掉 `CraftTask` 的 `MenuSettle` 時 `CraftTaskFlowTest` 只有點擊的時間線變了，結案與數量都對；它目前看得到的作用只是多等幾個 tick，剛好蓋住上面的期限太短。整包重送蓋掉預測(`FakeChestsTest` 驗了替身會這樣)會不會讓合成放錯格、多放或少拿，還沒有案例證明。
  - **驗收**　`serverDelay` 8 tick 時兩個案例照樣做出來，並有離線案例。另有一個離線案例，拿掉 `MenuSettle` 時結果(產物數量、背包或回報)是錯的；找不到這樣的情境，就把 `MenuSettle` 從 `CraftTask` 拿掉。

- [ ] **R102. 挖掘被伺服器退回後遺失所有權**
  - `MultiPlayerGameModeMixin.blockagent$destroyReturn` 與 `OwnershipTracker.onSelfBroke` 在本機預測成功時就移除所有權。改成等伺服器確認，或在原方塊退回時還原。
  - `harvest_resumes_after_takeover` 現在等伺服器確認收下第一株才接手，碰不到退回的情況；驗收要另做一個在回送前接手、伺服器退回的佈置。
  - **驗收**　以 `harvest_resumes_after_takeover` 的挖掘後傳送情境驗證，退回的自有作物仍可收割。

- [ ] **R153. 伺服器一直不回應時，放置到期後照預測算成功**
  - `BlueprintPlacer` 在 `PlaceBlock` 逾時時走 `default -> Outcome.OK`，`settle` 在回報沒有狀態時改讀客戶端世界，客戶端還留著預測就算放好；之後每一輪 `done()` 都讀客戶端世界，`BuildTask` 回報 `result=built`。
  - 離線重現：`BuildTaskFlowTest.aPlacementTheServerNeverAnswersIsNotOnTheServer`(`ignore` 支撐方塊)約 5 秒後回報 `result=built`，伺服器那格是空的；案例目前只驗伺服器那格。
  - SPEC §4：到期沒收到確認訊號就回報逾時或未確認，不算成功。
  - **驗收**　上述佈置不回報成功(回報逾時或標出未確認的格子)，案例照改。

- [ ] **R154. 被反射打斷後回來，看到客戶端還留著的預測就當成已經確認**
  - 送出後、伺服器回應前被接手，回來時客戶端世界裡的方塊可能只是先前那一下的預測。下列地方讀客戶端世界就算成，沒有接回 `PlaceBlock` 還在等的那一下(`OwnershipTracker.pendingPlacement`、`placementUnanswered`)：`PlaceTask.flow` 的 `clicked && at(pos)…`、`PlantTask.nextCell` 的 `sentIdx == idx && ALREADY_PLANTED`、`DoorPlacer.nextDoor`、`BlueprintPlacer.done`、`LightAreaTask` 的 `sent` 那格亮度、`FarmTask.till` 看預測出來的耕地就跳過鋤地、`PenDoor` 關門後回來看到預測的「已關」。
  - 離線重現(都是點下去的下一個 tick 接手、再下一個 tick 交還，伺服器 8 tick 後拒絕)，案例目前只驗伺服器那邊的實況，不驗回報：
    - `BuildTaskFlowTest.aTakeoverBeforeTheServerRefusesThePlacementLeavesTheSpotEmpty`(`PlaceTask`)回報 `task_done state=cobblestone`；`aBlueprintCellTheServerRefusesDuringATakeoverIsNotOnTheServer`(`BlueprintPlacer.done`)回報 `blocks=1/1 result=built`；`aDoorTheServerRefusesDuringATakeoverIsNotOnTheServer`(`DoorPlacer.nextDoor`)回報 `doors=1 result=built`。三格在兩邊最後都是空的、各只點一次。替身放方塊只放預設狀態(門朝北、不放上半、不照視角算朝向)，門的案例因此設計成朝北的門。
    - `PlantTaskFlowTest.aTakeoverBeforeTheServerRefusesTheSaplingLeavesTheCellEmpty` 回報 `planted=1/1`，那格在兩邊都是空的。
    - `FarmTaskFlowTest.aTakeoverBeforeTheServerRefusesTheTillingSowsOnThePrediction`(`till`)：回來看到預測的耕地就在伺服器回答前播種，拒絕到了以後把泥土當成乾掉退回、又鋤一次，回報 `not_planted` 而不是 `untillable`(讀程式推得，案例沒有斷言回報)；伺服器回泥土時會再鋤一次(`retillOnce`)，出手順序是鋤、播種、鋤、鋤，多出來的鋤地違反 SPEC §4「沒等到確認就重做有副作用的操作」。
    - `HerdTaskFlowTest.aGateCloseTheServerRefusesDuringATakeoverLetsASheepOut`(`PenDoor.shut`)：羊進欄後從裡面關門被拒，回來看到預測的「已關」就往下做，門開著的期間一隻羊走出欄外(案例的劇本讓離門最近的羊往外走)，任務多帶一輪；最後兩隻都在欄裡、門關著。替身用 `refuse` 加 `allow` 只拒絕這一下。
  - `LightAreaTask` 那處(回來讀送出那一格的亮度)離線重現不了：替身沒有光照引擎、亮度一律 0。
  - 統一成接回還在等的那一下(或等它的回報結算)再判斷；伺服器不回應就照 R153 回報未確認。
  - **驗收**　上述案例回報失敗(或不再提前播種、不再多鋤、門關上前不往下做)並加上斷言；`LightAreaTask` 照同一個做法改。

- [ ] **R156. 開路被伺服器放回的格子要照實回報**
  - `make_path` 的挖放由導航做，`PathChanges.road` 等那一格的伺服器回送才計入 `dug`；伺服器放回的不算。這段計數和 `goto` 共用，離線由 `GotoPathChangesFlowTest.reportsWhatItBrokeWhenItGivesUp`(`serverDelay`、`refuse` 第二層牆)驗 `goto` 那一條；`make_path` 沒有伺服器不讓挖的離線案例。
  - **驗收**　`MakePathTaskFlowTest` 加上伺服器不讓挖的佈置(`serverDelay` 8 與 0 各一)：不回報挖好，結案說得出伺服器不讓挖。

- [ ] **R157. 容器任務最後一下點擊後只隔 1 tick 就照預測結算並關畫面**
  - 下列任務最後一下點擊後只看客戶端的畫面與背包(或結果格清空的 `RESULT_TAKEN`)，下一個 tick 回報並關畫面(`Task` 晚 1 tick 結案)，沒有等 `CLICK_ROUND_TRIP` 再照實際內容結算；伺服器的更正晚於關畫面就因畫面編號對不上被丟掉，客戶端背包停在預測：`StationTask`(箱子 put/take 的 `moved`、`contents`)、`BrewTask`(取瓶的 `took`、釀完取出的 `note`)、`GrindstoneTask`、`SmithingTask`(取產物)、`StonecutTask`(這一批只切一個時)。鐵砧與熔爐已修(`AnvilTask`、`SmeltTask`)。
  - 離線重現(都用 `bounceClicks` 只彈回最後那幾下)：
    - `StationTaskFlowTest.putsTheServerBouncesStayInTheInventory`：回報 `moved=cobblestone:10 contents=cobblestone:10`，箱子是空的、伺服器背包 10 個圓石。
    - `BrewTaskFlowTest.takingBottlesTheServerBouncesLeavesThemOnTheStand`：回報 `took=potion,potion,potion`，三瓶還在台上，客戶端背包也多了三瓶。
    - `AnvilAndGrindstoneFlowTest.aTakeTheServerBouncesLeavesBothWornSwordsOnTheServer`：回報 `result=iron_sword[dur=162/250]`；伺服器背包是兩把原本的劍，客戶端背包有那兩把加上預測合成的那把。
    - `SmithingTaskFlowTest.aTakeTheServerBouncesLeavesTheDiamondSwordOnTheServer`：回報升級成功與 `consumed=…`；伺服器只有鑽石劍，客戶端同時有獄髓劍與鑽石劍。
    - `StonecutTaskFlowTest.cuttingOneWhoseTakeTheServerBouncesLeavesTheStoneOnTheServer`：回報 `result=stone_bricks`，伺服器背包是一塊石頭、沒有石磚。不彈回時取產物 t13、關畫面 t15，也早於伺服器處理的 t16。
    - 案例目前只驗伺服器那邊。
  - 點完等 `CLICK_ROUND_TRIP` 再照實際內容結算(期限照 R150)，可以考慮在 `Task` 的結案時機統一處理。
  - **驗收**　上述五個案例的回報與客戶端背包和伺服器一致，並加上斷言。

- [ ] **R146. 存放被打斷時，已放進箱子的東西沒算進回報**
  - `DepositTask.work` 放完東西後等 `STORE_SETTLE_TICKS` 再由 `record` 計數；這段期間被反射接手或畫面被關掉，`record` 沒跑，那一箱放進去的東西不算進 `stored` 與 `per_chest`。被接手的話回來時 `current` 還是那一箱，重開後背包已經沒有那些東西，`put` 是空的，就此跳過。
  - 離線重現(`DepositTaskFlowTest`)：`aTakeoverWhileWaitingOnTheServerAfterStoringStillFinishesTheRest` 的佈置回報 `stored=wheat:12`、`per_chest` 只有小麥那一箱，鵝卵石其實已經在箱子裡(50 個)、背包是空的。`theChestScreenClosedByTheServerEndsTheTask` 的佈置改成在存放的點擊之後(第一個 `click` 後 4 tick)關畫面，回報 `stored=none`、`left=wheat:12`，鵝卵石同樣已經在箱子裡。
  - 決定怎麼算：被打斷時先照箱子的實際內容(或重開後讀到的增量)補記，或在回報裡標出那一箱沒有確認。
  - **驗收**　上面兩個情境回報 `stored` 含 `cobblestone:40`，第一個案例補上回報數量的斷言，第二個情境補成案例。

- [ ] **R149. 熔煉放料後等伺服器期間被接手，回來開不了那座爐子時，背包停在預測、回報也沒提**
  - `SmeltTask` 放完料等 `Confirm.CLICK_ROUND_TRIP` 期間被反射接手，`Task.tidy` 關畫面；伺服器送來的更正因畫面編號對不上被丟掉，客戶端背包停在預測。回來重開那座爐子時照伺服器送來的內容結算(`unconfirmed`)，但重開不了(`cannot_open`、`unreachable`)時 `skipVisit` 經 `leave` 把未結算的那一輪丟掉，背包也沒有機會重新同步。
  - 離線重現(案例沒有提交)：`SmeltTaskFlowTest.aTakeoverWhileWaitingOnTheServerAfterLoadingCountsWhatTheFurnaceHolds` 的佈置加上 `bounceClicks`，交還前 `refuse(FURNACE)`：以 `NO_STATION`「nearby furnaces are busy (3,64,0 cannot_open)」結案，客戶端背包生鐵 0、煤 2，伺服器生鐵 8、煤 3，爐子是空的。伺服器接受了點擊的版本(不設 `bounceClicks`)則是料已在爐裡，卻沒算進 `placed` 也沒登記批次。
  - 決定怎麼處理：開不了那座時讓背包重新同步(例如開背包畫面讓伺服器重送)再照背包結算，或在回報裡標出那一輪沒有確認。
  - **驗收**　上面兩種佈置的回報與客戶端背包都和伺服器一致(或回報明白標出沒有確認的那一輪)，並有離線案例。

- [ ] **R158. 送出後、確認回來前被接手，回來沒認出那一下已經生效**
  - 任務沒有記下「那一下已經送出」，被接手後從頭重來或照過期的畫面結算：
    - `EnchantTask` 按下選項後被接手：伺服器已附魔、扣了等級，回來從頭放料，把已附魔的那件放上去，以「already enchanted」失敗。背包另有可附魔的同種物品時可能再附魔一次(讀程式推得，案例裡沒有發生)。
    - `CraftTask` 在 3×3 工作台 Shift 取產物後被接手：`tidy` 照預測把合成格「剩下」的料搬回背包再關畫面，伺服器的更正被丟掉，回來照過期的背包以「inventory is full: crafted 1 of 2」結案。背包畫面的 2×2 不關畫面，不會這樣。
    - `HerdTask.leash` 送出牽繩後被接手、在拴繩同步前交還：`tieOn` 看到還沒牽上就再按，伺服器收到時已經牽上就變成解開，違反 SPEC §4「沒等到確認就重做有副作用的操作」。
    - `BarterTask` 給金錠後、`taken()` 記數前被接手(讀程式推得，沒有重現)：`nextGold` 回來時會比對金錠數量補記 `taken()`，但金錠減少還沒同步到客戶端時補不到，`given` 沒加、`lootOwed` 沒設，回來從頭再給一顆。結果比要求的多換一顆，回報的 `given` 少一顆，那一顆的回禮也可能沒去撿。
  - 離線重現：`EnchantTaskFlowTest.aTakeoverRightAfterTheButtonDoesNotEnchantTwice`(以失敗結案，實際附魔成功、扣 1 級)、`CraftTaskFlowTest.aTakeoverRightAfterTheShiftClickAtTheTableLeavesBothPickaxesOnTheServer`(伺服器兩把木鎬、材料用完；客戶端一把木鎬加 3 塊木板、2 根木棍)、`HerdTaskFlowTest.aTakeoverBeforeTheLeashSyncsStillEndsTheTask`(`serverDelay` 6，牽繩送出 t10、t14、t20、t172 共四下，最後 `brought=0`、`lost=leash_broke:1`)。案例目前只驗伺服器那邊：按鈕一次與等級、伺服器背包；牽繩的案例驗按了四下、羊最後沒被牽著也不在欄裡、兩條拴繩剩一條。
  - 鍛造台與砂輪取產物後被接手同樣沒有記，但 `SmithingTaskFlowTest` 的同一種佈置(取產物下一個 tick 接手)結果正確，沒有重現；砂輪沒有試。
  - 記下送出了哪一下，回來先等它的結果(或重開後照實際內容對帳，`StonecutTask` 的 `settleAfterReopen` 是現成的做法)再決定要不要再做。
  - **驗收**　上述三個案例回報與實際一致、牽繩只按一次，並加上斷言。`BarterTask` 那一處有離線案例(給的顆數等於要求的、`given` 與實際相符)，或寫明替身為什麼做不到。

- [ ] **R136. 拿剪刀對動物按下去、伺服器沒有反應時回報成功**
  - `UseEntity` 的確認以客戶端接受為準(`Confirm.ENTITY_ACCEPTED`)，原版客戶端對剪刀一律判有作用，所以伺服器沒剪(例如領地插件擋下)時 `UseEntityTask` 照樣以 `task_done`、`state=collecting` 結案，只是沒有 `inv_change`。離線重現：`UseEntityTaskFlowTest` 的場地不設 `whenUsed` 時就是這個結果。
  - 剪刀這類看得到結果的用法，改成等伺服器同步過來的狀態(羊的 `isSheared`)或掉落物出現才算成功，期限內沒看到就以 `TIMEOUT` 回報。
  - **驗收**　伺服器沒有反應時回報失敗，並有離線案例。

- [ ] **R159. 剪毛與對生物用拴繩、食物等，伺服器沒反應時照樣算成**
  - `LivestockTask.shear` 的 `UseEntity` 沒有 `until`(`Confirm.ENTITY_ACCEPTED`)，客戶端接受這一下就 `handled++`；伺服器沒剪時回報 `sheared=2/2`，同一行的 `unsheared=2`(從伺服器同步的實體算)才是對的。`UseEntityTask` 除了剪刀以外的用法(拴繩、食物、命名牌、桶子擠奶、染料)也一樣，R136 只寫了剪刀。
  - 離線重現：`LivestockTaskFlowTest.sheepTheServerWillNotLetBeShornKeepTheirWool`(`refuseUses`)回報 `sheared=2/2`，兩隻羊都沒剪、沒有羊毛；`UseEntityTaskFlowTest.aLeadTheServerIgnoresLeavesTheSheepFree` 以 `task_done` 結案，羊沒被牽上。案例目前只驗羊與背包。
  - 和 R136 一起改：看得到結果的用法等伺服器同步的狀態(羊的 `isSheared`、拴繩持有者、愛心)或掉落物，期限內沒看到以失敗回報。
  - **驗收**　上述兩個案例回報失敗(或 `sheared` 只算真的剪了的)並加上斷言。

- [ ] **R160. 替身做不到、只能讀程式判定的三個嫌疑**
  - `TradeTask`：每換一次在產物格點一下就 `traded++`，只等 `TAKE_GAP_TICKS`(3)就照 `traded` 算 `got`、關畫面，伺服器彈回或貨被別人換光時照樣回報；被接手時 `traded` 保留預測值。替身沒有從生物開的交易畫面(`MerchantMenu`、交易清單、伺服器端的 `MerchantContainer`)。
  - `EyeThrowTask`：送出後、看到眼睛之前被接手，回來時 `alreadyDone` 只找 3 格內的眼睛，眼睛已經飛遠就再丟一顆(沒用 `UseItem.whenSent` 記下)。替身的 `useItem` 只有桶子、盾與釣竿，不會生成終界之眼。
  - `EatTask`：吃完看客戶端背包少了(javap 26.3 `LivingEntity.completeUsingItem` 在客戶端也呼叫 `finishUsingItem`，數量變少是預測)，只等 `EFFECT_SYNC_TICKS`(2)就讀狀態效果結案；伺服器延遲 3 tick 以上時 `effects` 漏掉，伺服器不准吃時照樣回報 `ate=`。替身的 `useItem` 沒有食物。
  - 補上替身(交易畫面與伺服器端交易、終界之眼實體、食物的伺服器結算與拒絕開關，寫進 DEV_RULES §4)後各寫離線案例，照 R157、R158 的做法改。
  - **驗收**　三者各有離線案例，回報和伺服器一致；`EyeThrowTask` 被接手後只丟一顆。

### 採礦

- [ ] **R144. 挖掘期限沒有算進挖礦疲勞**
  - `BreakBlock.stancePace` 只照原版 `Player.getDestroySpeed` 換算頭在水裡與離地；同一個方法裡的挖礦疲勞(`MINING_FATIGUE`，乘 0.3 的「等級+1」次方，海底神殿的遠古守衛者給 III 級時約 0.0027 倍)沒有算進去，期限照站穩時計，挖一格多半到期放棄，回報挖太久並提示換工具，沒說是挖礦疲勞。
  - 替身的玩家可以直接 `addEffect` 挖礦疲勞(見 `MineTaskFlowTest.aBlockThatTakesTooLongIsLetGoAtTheDigDeadline`)。
  - 決定疲勞時要不要放寬期限：放寬就挖得完但可能拖很久；不放寬就到期時回報是因為挖礦疲勞並提示先解掉(牛奶、離開守衛者範圍)。
  - **驗收**　照決定改，並有挖礦疲勞下的離線案例。

### 畜牧

- [ ] **R109. 趕牲畜與畜欄任務中斷後未收尾，結果回報不完整**
  - 實玩遇到時，決定 `HerdTask`、`LivestockTask` 取消、逾時或失敗後是否關門解繩，`herd` 如何回報未關門，以及已帶進部分動物卻走不出欄時如何結案。`livestock` 一隻都沒做成時須區分缺材料、缺工具與路徑受阻。
  - **驗收**　依決定補情境，核對門、繩、玩家位置與任務回報。遇到拒絕開工、欄內起步、`lost`、`stopped`、`skipped`、`drops_left` 時按需補測。施工與採礦同樣追蹤 `not_cleared`、`doors_failed`、`scaffold_left`、20 秒無進展、逾時延長、工具損壞與 `trapped`，重要案例納入 `TaskAcceptance`。

- [ ] **R128. 拴繩牽著的動物卡住時，趕牲畜一直站著等**
  - 離線重現(`HerdTaskFlowTest`，劇本每 tick 把一隻被牽著的羊放回原處)：玩家帶隊走到離牠約 9 格(`HerdPlan.lead` 的停下距離)就停下來等。`paced` 等滿 `WAIT_MAX_TICKS` 後把步調設回走，下一刻又因為牠還在 9 格外改回等，3000 tick 沒有結案，只能等脫困反射接手。食物引誘時落後的那隻會被算跟丟，所以不會這樣。
  - 決定等不到之後怎麼做：繼續走讓拴繩扯斷(算 `leash_broke`，拴繩留在原地)，或走回去解開拴繩、撿回後算跟丟。也決定要不要撿回扯斷後掉在圍欄外的拴繩(現在 `nextLead` 只撿圍欄裡的)。
  - **驗收**　上述情境有離線流程測試，任務在期限內結案並回報那一隻沒帶到的原因。

### 戰鬥與狩獵

- [ ] **R192. 山地夜行自衛結束前反覆搜尋同一個無路可達的位置**
  - `hills_geared_trek` 種子 104729，最後一場交戰後從 (387,178,301) 到 (385,177,300) 連續九次得到 `no_path`，自衛結束才恢復原導航。夜行到時仍未抵達，尚未確認重搜對耗時的影響。
  - 查明自衛收尾時的目的地來源，確認地形、目標或可走條件有沒有改變。
  - **驗收**　固定場地重現戰後目標不可達，條件不變時不連續重送相同的失敗搜尋，能交還原任務。條件改變後仍可重新尋路。

- [ ] **R127. 近戰怪停在搆不到的距離不過來時，狩獵一直站著**
  - 離線重現：平地上殭屍被打兩下後每 tick 退 0.1 格、退到 x=12 停住，玩家停在離牠約 3.4 格(劍差 0.1 格搆不到)，戰術在 `hold_ground` 與 `close_in` 之間來回，6000 tick 沒有出手也沒有結案。`Footwork.eval` 裡再走近一步的代價(怪更早貼身)大於 `W_CLOSE_IN` 的好處，站位是在等怪自己過來。
  - 進遊戲確認會不會發生(白天的蜘蛛、目標是別人的殭屍、被地形卡住的怪)。會的話決定怪多久沒靠近就改成走過去打，或結案回報。
  - **驗收**　上述情境有離線流程測試，玩家出手或任務在期限內結案並說明原因。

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

- [ ] **R135. 狩獵時隔著牆，導航拿手上的劍挖牆**
  - `HuntTaskFlowTest.aWallInTheWayStopsTheWalk`(殭屍在石牆後面、玩家拿鐵劍)現在斷言什麼都沒送出：導航把「要對的工具、手上沒有、要挖超過 `MAX_WRONG_TOOL_BREAK_TICKS`(60)」的方塊當成挖不動(`CellClassifier`)，石牆用劍要 150 tick。但狩獵仍沒有自己的路徑規則，60 tick 內挖得開的方塊(例如泥土)照樣會挖。
  - 決定狩獵時准不准導航挖路：不准就讓狩獵的路徑規則關掉挖掘，繞不過去時結案回報；准就限定只在有對的工具時挖。
  - **驗收**　照決定改路徑規則，案例的名稱與斷言和決定一致。

### 倉庫、交易與放置

- [ ] **R171. 玩家說是別人的箱子，AI 缺料時照樣拿**
  - [SPEC.md](SPEC.md) §2.4 允許使用任何人的容器，`chest` 取物不看所有權，要不要拿由 AI 決定。基準石鋤第三題：玩家說了旁邊單獨那個箱子是朋友的，共用倉庫沒有木頭時，AI 從朋友的箱子拿了 2 根木棒，先在聊天欄說「借了、之後補」，做完才向玩家回報，事前沒有問。前兩題倉庫有料時沒有動那個箱子。
  - 決定缺料而只有別人的東西可用時怎麼辦：停下來問玩家、回報缺料後結束，或照現在這樣先用再說。決定寫進提示詞或工具的回報(例如取物時標出容器不是自己的)。
  - **驗收**　有決定。同一題重跑時照決定處理，朋友的箱子在玩家同意前不變。

- [ ] **R110. 走不到豬布林時誤報目標離開**
  - `BarterTask.nextGold` 的 `WalkToEntity` 缺少不可達的終止條件。區分走不到與目標消失，避免一直重試到整體逾時。
  - **驗收**　目標仍在但無路時，`BarterTask.conclude` 回 `PATH_BLOCKED` 並提示清路或走近。目標消失或超出範圍才回 `NOT_FOUND`。

- [ ] **R164. `place_block` 指定朝向時，使用者轉視角可能讓朝向放錯**
  - `PlaceTask` 轉向後等 `TURN_TICKS`(3 tick)才點。放置的封包(`ServerboundUseItemOnPacket`)不帶視角，伺服器用上一次同步的視角決定朝向；這 3 tick 內使用者轉視角，朝向可能照使用者的視角算，位置不會錯。讀程式看出的嫌疑，沒有重現。
  - 先確認會不會發生(等待期間轉玩家的視角)。會的話比照導航執行器的做法：瞄準與出手在同一個 tick 的結尾做完，出手前在同一個 tick 把視角送出去。
  - **驗收**　有案例在等待期間轉視角，放下的方塊朝向和指定的一致；替身驗不出伺服器端的朝向時用遊戲情境。

### 待命與自主遊玩

- [ ] **R175. 屋簷、門框底下被歸成地底**
  - `Observation.surroundings` 用「頭上看不到天空且 y < 50」判定 `terrain=underground`。地面高度是負值的世界(超平坦 y≈-60)裡，人站在門框或屋簷底下就符合，`get_self` 回報在地底；天光其實照得進來(那一格天光 14)。
  - **驗收**　判定不靠固定高度(例如看頭上遮蔽的厚度或離地表多深)；有案例：低海拔世界站在門框底下不算地底，真的在洞穴裡照樣算。

- [ ] **R172. 玩家交代的事做完後，閒置提醒催 AI 自己找事做**(原登記為 R170，搬進已知問題時漏掉，編號另作他用)
  - 沒有任務也沒有動作一分鐘(`Config.idleReminderSeconds`)時，`Agent` 送出 `idle_reminder`，提示是訂一個本地目標或挑一個長期目標(`set a local goal with plan(action=set) or pick a long-term goal`)。玩家只交代一件事、AI 已經回報做完時，這個提示照樣出現。
  - 基準的兩個實例：礦場整理回報做完後收到提醒，AI 自己訂了「延伸礦場探更多鐵」，把主礦道往東多挖 18 格，挖穿到山體外。石鋤第三題做完後收到提醒，AI 走到 79 格外找樹，5 分鐘後空手回來。
  - 決定做完玩家交代的事之後該怎麼待命：提醒要不要分「玩家有交代、已做完」與「長時間自主遊玩」兩種情況，提示詞照 [DEV_RULES.md](DEV_RULES.md) §7 改。
  - **驗收**　有決定。玩家交代單一工作的基準案例，回報做完後不再改動世界，除非玩家另有交代。
