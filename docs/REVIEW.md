# BlockAgent 待辦與已知問題

> 只留未結案的問題、下一步與驗收條件。結案即刪，實驗過程與結果留在提交訊息。見 [DEV_RULES.md §8](DEV_RULES.md)。

## 順序

新發現的問題照樣登記，不自動排到前面；只有會弄丟資料、有安全風險，或擋住手上工作的才插隊。

涉及尋路的舊問題可能只在 Baritone 上發生。動手修之前，先確認原案例用的是哪個尋路器，再用目前的 `OwnNav` 按原條件重驗。只用 `FakeNav` 重現的現象，先分清是任務決策還是替身行為。現版未重現時保留原驗收條件，證據不足就標為待確認，避免為舊引擎的行為修改現版。

**一次做一件，不並行。** 基準已用現版跑過一次。先交出第一階段的四項產出，再動程式：R166、R163 → R161、R165 → R150、R138 → 第二階段其餘各項。

### 1. 討論工具分工，排查安全問題

- 用採鐵、兩座地獄門之間的永久道路、從倉庫備料製作石鋤、沒給數量的「採鐵並整理礦場」四個案例，決定哪些取捨由 AI 做、哪些步驟由工具接續、部分完成時要回報什麼。分開驗收伺服器是否接受動作、任務承諾是否兌現、玩家原本的目的是否達成。這一步保留現有工具介面。場地、玩家的話與三層清單見 [bin/baseline/README.md](../bin/baseline/README.md)，基準不再加案例。現版跑出的問題登記在 R162、R165、R166、R168–R171 與 R93。
- 交出四樣，範圍是採礦、道路、倉庫、製作：
  1. 各案例的分工表：哪些由 AI 決定、哪些由工具接續。
  2. 部分完成、失敗原因與剩餘工作的共用回報方式。第二階段各項決定「未確認怎麼回報」時沿用。任務在路上放了、挖了什麼(R169)與留下的鷹架(R162)一併定。
  3. 各任務移動時能不能改動世界的規則表。R135(狩獵時挖牆)要不要放行、墊腳能用哪些物品(R168)在這裡決定，程式留在第四階段修。
  4. 現有工具的處置：保留、擴充、合併、新增或暫緩，各附理由。
- 採集期間失去支撐(R166)已在基準的薄地面重現。離線重現同一佈置，分別查 `mine` 選了哪一格、導航挖了哪一格，以及玩家落腳處的變化。另查[已知缺陷](#已知缺陷)的 R163(虛空邊緣選路)，不能只靠調整路線成本判定採礦安全。
- 重現 R161(世界邊界外的藍圖紀錄)，決定 R165(未入帳的天然材質建築)的保護範圍。R165 先定保護原則，不為了它展開領地管理功能。
- 決定玩家交代的事做完後 AI 該不該自己找事做(R170)，以及玩家說是別人的箱子能不能拿(R171)。

### 2. 確認伺服器結果

1. R150、R138　統一確認期限，先驗合成結果格。
2. R102、R151、R153–R156　核對挖放、所有權、收割與隧道進度。
3. R157、R140、R146、R149　核對容器最後一次操作與中斷後的實際物品數量。
4. R158、R136、R159、R147、R160　處理接手後恢復、生物互動與釣魚，查證替身尚未涵蓋的情境。

### 3. 完成必要的[架構重構](#架構重構)

先做 R95(共用動作)、R94(知識表)。接著先處理 R100 中 R96 需要的依賴，再做 R96(視角、通道與換物品)，一併重驗 R164(放置朝向)。最後收尾 R100 的其餘依賴與可變狀態。

### 4. 依玩家交代的工作逐項改善

依第一階段的分工結論逐項改善，玩法缺口見 [GAMEPLAY.md](GAMEPLAY.md)。每做完一個主題就實玩驗收一次，不等全部做完：採礦、道路、倉庫、製作用基準的對應案例；其餘主題還沒有基準，動手改善前先建立代表案例，用現版跑一次。

1. 採礦(R103、R143、R144、R162、R168)　從既有礦道接續探礦，分開核對挖掉的格數、背包實收與留下的鷹架。
2. 道路與施工(R169)　依 R165 的決定保護建築，分開驗收一次抵達與留下真人看得出走向、能連續通行的路。
3. 倉庫(R171)　分清指定箱子與跨箱存取的授權範圍，核對實收與缺口。
4. 製作　先驗背包內的中間材料合成，再驗需要另外取料時由誰決定。
5. 農業　沿用 R155 的確認結果，分開回報灌溉、收割與補種。
6. 畜牧(R84、R109、R128、R133)　驗長途引導、進出欄與中斷收尾。
7. 探索與感知　區分探索方向、已知目標的安全靠近與查詢結果是否完整。一併處理 R110(走不到交易對象時的回報)。
8. 戰鬥與狩獵(R127、R129–R132、R135)　驗接近、追逐、脫身與結案。

### 5. [測試穩定度](#測試穩定度)與長時間自主遊玩

先做 R145、R148，再排查 R101。R145 可併入較早需要完整回歸的工作。戰鬥先校正 R106，再驗 R105、R107。依長時間無人接手的遊玩紀錄安排 R93 剩餘的搜尋、回程與效能驗收，核對任務卡住、死亡與未完成工作的原因。

[測試成本](#測試成本)的 R142 暫緩，不排進順序。R167 併入下一次本來就要跑完整回歸的工作。

## 測試成本

- [ ] **R142. 縮短整輪遊戲驗證的耗時(暫緩)**
  - **暫緩**　依歷史耗時把情境分給多個客戶端、跳過沒分到情境的測試類別(不空開世界)、原速情境沿用已啟動的遊戲、機器閒置時比較 1、2、3 個客戶端的總時間、實際 TPS 與失敗結果、逐一檢查本體最慢的十個情境並縮短可省的等待(保留驗收強度)。機器負載不固定，整輪之間的差異量不準，不設整輪時間目標。失敗重跑維持另開遊戲。
  - **驗收**　恢復時：客戶端數有閒置時的量測與採不採用的結論，本體耗時前十名的情境已逐一檢查。

- [ ] **R167. 基準腳本(`bin/baseline/`)的驗證還沒接好**
  - **改它就選完整回歸**　`bin/verify` 的 `pick` 認不得 `bin/` 底下的路徑，一律選完整回歸。`bin/baseline/` 的檔案不被平常的遊戲測試讀取：`summarize.py` 與 `gen.py` 的產出清單由 `src/test/python/test_baseline_*.py` 驗，產生的資料包只在實玩與 `BaselineGameTest`(設了 `BLOCKAGENT_BASELINE` 才跑)用到。在 `pick` 加一條 `bin/baseline/` 不需開遊戲，[DEV_RULES.md](DEV_RULES.md) §4 的說明跟著改。
  - **產生的指令沒有自動的語法檢查**　`gen.py` 改壞了要到遊戲裡載入才看得出來。可以在 `src/test` 用 26.3 的指令解析器(`Commands`、`CommandFunction.fromLines`)逐一解析產生的函式；原版註冊表凍結後建得出解析器，不需要開世界。
  - **驗收**　只改 `bin/baseline/` 時 `bin/verify changed --dry-run` 顯示不需開遊戲，`test_verify.py` 有這個案例。產生的函式有一行語法錯誤時 `./gradlew test` 會失敗，或寫明不做的理由。

## 架構重構

保留工具快照、提示詞、事件、錯誤碼、反射名稱與 [SPEC.md](SPEC.md) 的安全規則和共用數值。改決策先確認情境表，再以單元測試、遊戲測試及基準對照驗收。新功能只加在已完成重構的領域，缺陷另案處理。

- [ ] **R93. 自寫尋路器還沒收尾的部分**
  - **搜尋沒有結論或等得久的佈置**　算路的入口是 `RouteSearch`，做法與各項額度在程式裡(位置見 [ARCHITECTURE.md §4.7](ARCHITECTURE.md))。
    - 正向搜尋要先用完 15,000 個節點，才輪到反查與開闢新通道，所以要挖、要墊才到得了的目標等得久(離線的 tick 數見 `RouteSearchTest` 的輸出)。這類路在遊戲內實際等多久還沒量(`@nav` 題庫 `nav_search` 的 `wait`)。
    - 預算內沒有結論、照實回報預算用完的佈置：繞不完的大台地(`plateau_large`)、未載入擋住來路的長屋(`house_unloaded`)、大洞穴(`cave_large`)、材料只夠一階的梯田(`terraces_mat_1`)。都不挖放。
    - 河谷中央、和兩岸同高的懸空目標(離谷底 6 格、離岸 10 格)：開闢新通道的 6,000 個節點內找不到，回報預算用完(`RouteSearchTest.valleyWithAndWithoutHeight`)。
    - 修整後坡面還有淺溝(`rolling_slope`)時會先另找不挖放的路，找不到才照原路修整，多等一輪。
    - 只有 XZ 的 `Column`、`NearColumn` 不反查。
    - 離地 30 格的懸空平台往正下方的地面：基準薄地面的 `goto` 兩次用完 15,000 個節點，回 `PATH_BLOCKED`(`nav_trip_failed phase=2 reason=budget_exhausted`，停在平台上)。AI 之後改墊柱子下去。沒有離線佈置。
    - 局部坍塌的礦道：第二階段先照下界版展開 1,000 個節點才換施工估計，落石短的接得回礦道；落石更長、1,000 個節點內接不回時仍可能鑿穿上方儲藏室的地板。要比較「檢查局部替代通道」與「密集挖放累進加價」兩種做法，並量追蹤挖放歷史的成本。
  - **回程與先安全靠近**
    - `goto` 走向未載入邊界的那一段要回得來才走，回程一律用不挖不放的走法；回程能不能照任務自己的規則算還沒定。其他任務走向未載入邊界時不檢查回程。
    - 先安全靠近只接在固定目的地的 `goto`。擴及其他任務前先核對採礦、清場的重試條件與釣魚、折躍門的站位處理，避免把移動誤當進展。
    - 反射與戰鬥的部分路徑不停在龍息雲邊與貼著火、岩漿的格子；個別反射另有的安全條件還沒有接進來。
  - **還沒量的**　client tick 耗時的 P95、P99 與最大值；設目標到踏出第一步的 tick 數；替身物理與遊戲在各種動作上的 tick 差距(每種動作做一個同佈置的遊戲情境，對照離線的 tick 數)。`NavCosts` 的挖放加價與 `OwnNav.THREAT_REPLAN_MIN_STEPS` 的註解標著未驗證。
  - **驗收**　上面每一項有處理結果，或有量到的數字與不處理的理由。

- [ ] **R94. 將分散的種類判斷移入知識表**
  - 各任務與工具的書、桶、打火石，以及 `TotemRefill`、`Hands`、`CombatSensing`、`SurvivalScan` 的圖騰與牛奶改查物品表。
  - 傳送門任務改問 `PortalScan`。講台、堆肥桶和拉桿隨 R95 處理。腳下與釣點的水改查共用快照。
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
    | `DragonGameTest/gateway_trip` | 同世界重跑時墊高卡住 | 查門下站位與脫困 | `應穿過主島的門到外圍島` |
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
    | `TaskGameTest/farm_fenced_field_through_gate` | 種田時一格回報 `untillable` 跳過(原速 20 次 1 次，`till_and_plant` 回 `planted=24/25 skipped=1 untillable=…`) | 失敗時印出行動記錄，查那一格當時的方塊與鋤地有沒有送出、伺服器怎麼回。收成那一段在 10 倍速下也失敗過(`harvest` 開始後沒收完，重跑通過)，失敗時一併印出收成任務的結案 | `應從柵欄門進出並整片種完` `應收完並補種 25 株小麥` |
    | `MobCombatGameTest/creaking` | 沒綁心臟的嘎枝 15 秒內沒被 `hunt` 打死(10 倍速 20 次失敗 2 次；失敗時沒有交手紀錄)。通過的那幾次也要 12.9 秒才打死，貼著期限：戰術一路是 `hold_ground`、`cornered_shield`，等嘎枝自己靠過來才揮一下 | 查 `hunt` 對 1 血的嘎枝為什麼站著等而不上前；用原速確認是不是只在加速下失敗 | `沒綁心臟的嘎枝只有` |
    | `TaskGameTest/livestock_breed_5x5` | 配對後未見小牛 | 查餵食數與兩頭牛能否靠近 | `配對後圍欄裡應生出小牛` |
    | `MeleeGameTest/chase` | 自衛接手時殭屍已貼到 1.6 格，第一個 tick 選了近戰揮兩下，勝算算完才改脫身(`Posture.fighting` 在 `cannotOutrun` 或 `worthFighting` 時留下來打) | 決定被貼身時該不該先還手：該還手就把斷言改成只看勝算算出打不贏之後；不該就查貼身時的 `cannotOutrun` | `打不贏不應該出手` |
    | `MobCombatGameTest/breeze` | 10 倍速下沒打死旋風人，約一半失敗(重跑 5 次失敗 3 次)，加速的失敗重跑也常再失敗；原速 5 次全過 | 查加速下的交手過程，分辨是戰術缺口還是只在加速下失敗(後者照 DEV_RULES §4 的加速固定失敗處理) | `應打死旋風人` |
    | `MeleeGameTest/group_geared` | 全副武裝對骷髏與殭屍時勝算判成脫身(10 倍速 5 次失敗 1 次；原速 5 次全過) | 失敗時對照 `expected_loss`、`ranged_exposed` 與血量，分辨評估偏差或加速影響 | `全副武裝不應該決定脫身` |
    | `TaskGameTest/mine_tall_dense_tree` | 砍樹砍到 9/10 時判一根原木走不到，以 `PATH_BLOCKED`「oak_log is unreachable」結案(10 倍速 1 次，重跑通過；還沒進收尾拆鷹架) | 失敗時印出行動記錄，查那根原木當時的站位與導航為什麼放棄 | `砍高大茂密樹應順利完成` |
    | `RulesGameTest/own_block_lifecycle` | 拿蜂巢點自己的銅方塊，伺服器端沒上蠟 | 失敗時印出那一下的回報，分辨沒送出或被規矩擋下 | `自己的銅方塊應該上蠟成功` |

  - **驗收**　程式未改動時，完整的 `./gradlew runClientGameTest` 連續數輪全數通過。

- [ ] **R145. 遊戲情境失敗時一律印出當次行動記錄**
  - 現在由各情境自己判斷何時印(`System.out.println(since(k, mark))`)，條件常比下面的驗收少：`herd_resumes_after_takeover`、`herd_sheep_through_gate` 與 `herd_waits_for_stragglers` 在柵欄門沒關、人沒出欄、關門後羊又跑出來時不印；`dig_tunnel_gravel_after_planning` 在最後站位不對時不印。
  - 改由共用的測試框架處理：情境的任何一條 `check` 沒過時印出從情境開始到當下的行動記錄，各情境不再自己寫條件。這是遊戲測試的共用底座，收尾要完整回歸。
  - **驗收**　任何一條驗收沒過都有行動記錄，情境裡沒有自己判斷要不要印的程式。

- [ ] **R148. 告示牌替身在告示牌被拆掉後還當它存在**
  - `FakeWriting` 用自己的 `signs` 記告示牌，方塊換掉後不會清。`hasSign`、`openSign` 與 `update` 都查它，不查世界裡的方塊實體；原版 `handleSignUpdate` 與 `SignBlock.useWithoutItem` 查的是那一格現在的方塊實體。
  - 文字送出後、伺服器收到前告示牌被拆掉時，`update` 從 `signs` 拿得到伺服器那一份，客戶端的 `getBlockEntity` 已經回傳 null(`FakeWorld.getBlockEntity` 會檢查方塊)，接著呼叫 `loadWithComponents` 會丟空指標例外。讀程式看出來的，沒有重現；現有案例都在送出文字前拆掉。
  - 改成查伺服器世界那一格的方塊實體，拿掉 `signs`。
  - **驗收**　有「文字送出後告示牌被拆掉」的離線案例，任務照常結案，替身不丟例外。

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

- [ ] **R140. 鐵砧用到碎掉時回報沒有 `anvil_broken`**
  - `AnvilTask` 取產物後只等客戶端預測的產物格變空(`RESULT_TAKEN`，至少 1 tick)就關畫面，`finishApply` 用客戶端世界判斷鐵砧還在不在。原版的碎裂在伺服器處理取產物時才擲(javap 26.3 `AnvilMenu.onTake` 透過位置存取 12% 受損，受損到底就 `removeBlock`)，方塊更新要一趟來回才到，任務看的時候鐵砧都還在，`anvil_broken` 實際上報不出來。取到的數量同樣只看預測(熔爐的做法：`SmeltTask` 點完等 `Confirm.CLICK_ROUND_TRIP` 再照實際內容結算)。
  - 離線案例：`AnvilAndGrindstoneFlowTest.aChippedAnvilThatBreaksOnTheTakeIsGoneOnBothSides`(種子挑中碎裂)，取產物 t10 送出、t13 伺服器碎掉鐵砧，任務 t12 已結案，回報沒有 `anvil_broken`；案例目前只驗兩邊的方塊都沒了。
  - **驗收**　等伺服器確認取產物(或鐵砧的方塊更新)再判斷，上述案例回報 `anvil_broken=true` 並加上斷言。

- [ ] **R150. 確認期限照伺服器延遲預算統一**
  - [SPEC.md §4](SPEC.md) 訂了延遲預算 10 tick，`Confirm` 現在各列假設的延遲不一致：容器點擊後結算 6 tick(`CLICK_ROUND_TRIP`)、合成結果格 5 tick(`RESULT_SLOT`，見 R138)，其他多半 20 或 40 tick。
  - 在 `Confirm` 定一個延遲預算的常數，照下面的分類改：伺服器接受時不回應的那一類改成「預算 + 1 tick」；機制要時間的寫成「機制時間 + 預算」；有確認訊號的不必縮短，註解寫明屬於哪一類。R138 的期限一併處理。
  - 離線案例用 `serverDelay` 掃 0、1、3、6、10 tick(結果要對)與 11、12、20 tick、永不回應(逾時或未確認，不誤報成功、不重做)。
  - 在有延遲的伺服器上量容器點擊被整包重送要幾個 tick，校驗替身的假設與 10 tick 這個值，結果寫回 SPEC 與註解(原 R126)。
  - **各列的分類**(延遲預算 10 tick，容器點擊類的期限是預算 + 1 = 11 tick)：
    - 有確認訊號：`BLOCK_PLACED`(102)、`BLOCK_USED`(100)、`COMMAND_CHANGE`(100)、`MOUNTED`(100)、`MENU_OPENED`(20)、`SERVER_RESULT`(25)、`TEXT_SAVED`(40)、`SLEEP_STARTED`(40)、`PORTAL_LIT`(40)、`EYE_THROWN`(20)、`BOBBER_CAST`(20)、`BOBBER_REELED`(20)、`GOLD_TAKEN`(20；javap 26.3 `Piglin.mobInteract` 在客戶端不扣金錠，背包少一個也是伺服器同步的)、`LOVE_HEARTS`(20)、`LEASHED`(20)、`LEASH_MOVED`(40)。期限都不短於預算，只缺註解寫明類別。
    - 有確認訊號但對不上：`MENU_CONTENT`(40)到期後照畫面上現有的內容做(`OpenMenu.open` 的 `Wait` 沒有 `orFail`)，不是回報未確認；`RESULT_SLOT`(5)短於預算(R138)；`BUCKET_FILLED`(100)等的條件是背包多一個水桶，但 javap 26.3 `BucketItem.use` 在客戶端也呼叫 `pickupBlock` 與 `ItemUtils.createFilledResult`，那是預測(`FarmTaskFlowTest.aFillTheServerRefusesLeavesOnlyAPredictedBucketAndThePourFailsToo` 已經看得到)。
    - 容器點擊：`CLICK_ROUND_TRIP`(6)短於 11；`MENU_QUIET`(20)與 `QUICK_MOVE`(40)長於 11(不會算錯，只是多等)；`RESULT_TAKEN`(12)等的是客戶端預測的結果格變空，點下去當下就成立，實際只等 1 tick(R157)。`MenuSettle.QUIET_TICKS`(2)也不是一個來回。
    - 機制要時間：`BLOCK_BROKEN`(600)是挖掘時間的上限，沒有加上預算，而且等的條件是客戶端預測挖掉(呼叫端要另外等伺服器：`MineTask`、`BuildTask` 的清場與 `RemoveScaffold` 等那一格的回送，R151、R155、R156 還沒有)。
    - 不屬於三類、以客戶端接受或預測為準：`ENTITY_ACCEPTED`(1，R136、R159)、`PEARL_THROWN`(1，客戶端丟出當下就開始冷卻；`GatewayTask` 之後等真的被傳送走才算成，沒有誤報)。要歸到上面某一類或寫明為什麼例外。
  - **`Confirm` 以外的期限**(`Confirm` 說全專案的確認期限都列在那裡，這些沒有)：`OwnershipLedger.CONFIRM_TICKS`(100，`BLOCK_PLACED`、`BLOCK_USED` 跟著它)、`ClearAreaTask.CONFIRM_TICKS`(100)、`AttackConfirm.ATTACK_CONFIRM_TICKS`(10，只寫行動記錄，等於預算但沒加 1 tick)。讀伺服器結果前的最短等待短於 11 tick：`GrindstoneTask.RESULT_MIN_TICKS`(2)、`AnvilTask`、`SmithingTask`、`StonecutTask`、`TradeTask` 的 `RESULT_MIN_TICKS`(3)、`TradeTask.TAKE_GAP_TICKS`(3)、`EnchantTask.OFFERS_MIN_TICKS`(2)、`CraftTask.TAKE_MIN_TICKS`(3)、`EatTask.EFFECT_SYNC_TICKS`(2，吃完只等 2 tick 就讀狀態效果)、`CrystalTask.SETTLE_TICKS`(5，讀扣了多少血)。砂輪與鐵砧的產物在客戶端就算得出來，最短等待一過就取產物，這時伺服器可能還沒處理放料。`Task` 最後一步做完只晚 1 tick 就回報並關畫面，不是一個來回(R157 的共同原因)。`PenGate.CONFIRM_TICKS`(20)是開門確認之後再點一次前的間隔、`ShootTask.IMPACT_SYNC_TICKS`(3)是等兩個伺服器封包的先後，都不是確認期限。
  - 改 `game/act` 的共用底層，收尾跑全部題庫。
  - **驗收**　`Confirm` 每一列的期限都能從預算與註解寫明的機制時間算出來；上述延遲的離線案例通過；遠端量測有結果，或寫明為什麼沒量並留下編號。

- [ ] **R151. 挖一格(`break_block`)只看客戶端預測就回報挖掉**
  - `BreakTask` 在 `BreakBlock` 回 OK(客戶端那一格換掉)時就記 `broken`，下一個 tick 以 `state=broken` 結案；伺服器不讓挖時 ack 到了才把方塊放回，任務已經結案。被打斷後回來看到那格是空氣也算挖掉。
  - 離線重現：`BreakTaskFlowTest.aBreakTheServerPutsBackLeavesTheStoneOnBothSides`(`refuse`)，任務回報 `task_done state=broken`，石頭在兩邊都還在；案例目前只驗石頭還在與只挖一次。所有權在預測時就移除是 R102，另一件事。
  - 改成等那一格的伺服器回送(`OwnershipTracker.confirmBlockUpdate`，`MineTask` 的做法)再判斷；伺服器放回時以失敗回報，期限內沒回送以未確認回報。
  - **驗收**　上述案例回報失敗並加上回報的斷言；伺服器不回應(`ignore`)時不回報 `state=broken`。

- [ ] **R153. 伺服器一直不回應時，放置與挖掘到期後照預測算成功**
  - `BlueprintPlacer` 在 `PlaceBlock` 逾時時走 `default -> Outcome.OK`，`settle` 在回報沒有狀態時改讀客戶端世界，客戶端還留著預測就算放好；之後每一輪 `done()` 都讀客戶端世界，`BuildTask` 回報 `result=built`。`MineTask.settleBreaks` 在回送等到期限(`OwnershipLedger.CONFIRM_TICKS`)時「等不到回送就照預測算」，`mined` 照算。
  - 離線重現：`BuildTaskFlowTest.aPlacementTheServerNeverAnswersIsNotOnTheServer`(`ignore` 支撐方塊)約 5 秒後回報 `result=built`，伺服器那格是空的；案例目前只驗伺服器那格。`MineTaskFlowTest.whenTheServerNeverAnswersTheBreakCountsAfterTheConfirmationWindow`(`ignore`)現在斷言 `task_done mined=1/1`，修的時候改成回報未確認。
  - SPEC §4：到期沒收到確認訊號就回報逾時或未確認，不算成功。
  - **驗收**　上述兩個佈置不回報成功(回報逾時或標出未確認的格子)，案例照改。

- [ ] **R154. 被反射打斷後回來，看到客戶端還留著的預測就當成已經確認**
  - 送出後、伺服器回應前被接手，回來時客戶端世界裡的方塊可能只是先前那一下的預測。下列地方讀客戶端世界就算成，沒有接回 `PlaceBlock` 還在等的那一下(`OwnershipTracker.pendingPlacement`、`placementUnanswered`)：`PlaceTask.flow` 的 `clicked && at(pos)…`、`PlantTask.nextCell` 的 `sentIdx == idx && ALREADY_PLANTED`、`DoorPlacer.nextDoor`、`BlueprintPlacer.done`、`LightAreaTask` 的 `sent` 那格亮度、`DigTunnelTask.torchIfDue` 的 `sentHere && torchHere`、`HarvestTask` 的 `sent && tookEffect`、`FarmTask.till` 看預測出來的耕地就跳過鋤地、`PenDoor` 關門後回來看到預測的「已關」。
  - 離線重現(都是點下去的下一個 tick 接手、再下一個 tick 交還，伺服器 8 tick 後拒絕)，案例目前只驗伺服器那邊的實況，不驗回報：
    - `BuildTaskFlowTest.aTakeoverBeforeTheServerRefusesThePlacementLeavesTheSpotEmpty`(`PlaceTask`)回報 `task_done state=cobblestone`；`aBlueprintCellTheServerRefusesDuringATakeoverIsNotOnTheServer`(`BlueprintPlacer.done`)回報 `blocks=1/1 result=built`；`aDoorTheServerRefusesDuringATakeoverIsNotOnTheServer`(`DoorPlacer.nextDoor`)回報 `doors=1 result=built`。三格在兩邊最後都是空的、各只點一次。替身放方塊只放預設狀態(門朝北、不放上半、不照視角算朝向)，門的案例因此設計成朝北的門。
    - `PlantTaskFlowTest.aTakeoverBeforeTheServerRefusesTheSaplingLeavesTheCellEmpty` 回報 `planted=1/1`，那格在兩邊都是空的。
    - `DigTunnelTaskFlowTest.aTorchTheServerRefusesDuringATakeoverIsNotOnTheServer`(`torchIfDue`，每一步插一支)回報 `torches_placed=2`，伺服器上只有第二支。
    - `HarvestTaskFlowTest.aTakeoverBeforeTheServerRefusesTheHarvestLeavesTheWheatStanding`(`sent && tookEffect`)回報 `harvested=1/1 crops=wheat:1`，小麥在兩邊都還在；不接手時同樣照預測算(R155)，這處要和 R155 一起改。右鍵採(甜莓叢)替身沒有做，測不到。
    - `FarmTaskFlowTest.aTakeoverBeforeTheServerRefusesTheTillingSowsOnThePrediction`(`till`)：回來看到預測的耕地就在伺服器回答前播種，拒絕到了以後把泥土當成乾掉退回、又鋤一次，回報 `not_planted` 而不是 `untillable`；第二次鋤地也違反 SPEC §4「沒等到確認就重做有副作用的操作」。
    - `HerdTaskFlowTest.aGateCloseTheServerRefusesDuringATakeoverLetsASheepOut`(`PenDoor.shut`)：羊進欄後從裡面關門被拒，回來看到預測的「已關」就往下做，門開著的期間一隻羊走出欄外，任務多帶一輪；最後兩隻都在欄裡、門關著。替身用 `refuse` 加 `allow` 只拒絕這一下。
  - `LightAreaTask` 那處(回來讀送出那一格的亮度)離線重現不了：替身沒有光照引擎、亮度一律 0。
  - 統一成接回還在等的那一下(或等它的回報結算)再判斷；伺服器不回應就照 R153 回報未確認。
  - **驗收**　上述案例回報失敗(或不再提前播種、不再多鋤、門關上前不往下做)並加上斷言；`LightAreaTask` 照同一個做法改。

- [ ] **R155. 收割(`harvest`)照預測算收成**
  - `HarvestTask` 的挖與砍(BREAK、COLUMN)在 `BreakBlock` 回 OK 時就設 `taken`；`pickUp` 等掉落物到時限後不論結果都 `doneCount++`、記進 `crops`。採摘(PICK)的 `UseBlock` 沒有 `serverConfirmed()`。全程沒看那一格的伺服器回送，也沒看撿起事件。
  - 離線重現：`HarvestTaskFlowTest.aHarvestTheServerPutsBackLeavesTheWheatStanding`(`refuse`)回報 `harvested=1/1 crops=wheat:1 cannot_replant=…`，小麥在兩邊都還在、背包沒有小麥；案例目前只驗世界與背包。替身沒有做甜莓叢的右鍵，PICK 離線測不到。
  - 改成等伺服器回送才算收成，伺服器放回的照實回報。
  - **驗收**　上述案例不回報收成並加上斷言；COLUMN(甘蔗、竹子)被放回也有案例。

- [ ] **R156. 挖隧道把伺服器放回的一步算成挖好**
  - `DigTunnelTask` 挖格子只看 `BreakBlock` 的 OK，`dugSteps` 在人走進下一格時加一，沒有等伺服器回送。伺服器回得比人走到慢時，被放回的那一步照樣算數。回得快時又會一直重挖，最後以「falling blocks keep refilling」結案(原因不對)。
  - 離線重現：`DigTunnelTaskFlowTest.aStepTheServerPutsBackAfterThePlayerWalkedInIsStillStone`(`serverDelay` 8、`refuse` 腳那一格)回報 `dug=1/1`，那一格在兩邊都是石頭；案例目前只驗那一格。
  - 改成等回送再算一步，伺服器放回時照實回報(不讓挖、不是礫石掉下來)。
  - **驗收**　上述案例不回報挖好並加上斷言；`serverDelay` 0 的同一佈置回報伺服器不讓挖。

- [ ] **R157. 容器任務最後一下點擊後只隔 1 tick 就照預測結算並關畫面**
  - 下列任務最後一下點擊後只看客戶端的畫面與背包(或結果格清空的 `RESULT_TAKEN`)，下一個 tick 回報並關畫面(`Task` 晚 1 tick 結案)，沒有等 `CLICK_ROUND_TRIP` 再照實際內容結算；伺服器的更正晚於關畫面就因畫面編號對不上被丟掉，客戶端背包停在預測：`StationTask`(箱子 put/take 的 `moved`、`contents`)、`BrewTask`(取瓶的 `took`、釀完取出的 `note`)、`GrindstoneTask`、`SmithingTask`(取產物)、`StonecutTask`(這一批只切一個時)。鐵砧同樣的事是 R140，熔爐已修(`SmeltTask`)。
  - 離線重現(都用 `bounceClicks` 只彈回最後那幾下)：
    - `StationTaskFlowTest.putsTheServerBouncesStayInTheInventory`：回報 `moved=cobblestone:10 contents=cobblestone:10`，箱子是空的、伺服器背包 10 個圓石。
    - `BrewTaskFlowTest.takingBottlesTheServerBouncesLeavesThemOnTheStand`：回報 `took=potion,potion,potion`，三瓶還在台上，客戶端背包也多了三瓶。
    - `AnvilAndGrindstoneFlowTest.aTakeTheServerBouncesLeavesBothWornSwordsOnTheServer`：回報 `result=iron_sword[dur=162/250]`；伺服器背包是兩把原本的劍，客戶端背包有那兩把加上預測合成的那把。
    - `SmithingTaskFlowTest.aTakeTheServerBouncesLeavesTheDiamondSwordOnTheServer`：回報升級成功與 `consumed=…`；伺服器只有鑽石劍，客戶端同時有獄髓劍與鑽石劍。
    - `StonecutTaskFlowTest.cuttingOneWhoseTakeTheServerBouncesLeavesTheStoneOnTheServer`：回報 `result=stone_bricks`，伺服器背包是一塊石頭、沒有石磚。不彈回時取產物 t13、關畫面 t15，也早於伺服器處理的 t16。
    - 案例目前只驗伺服器那邊。
  - 點完等 `CLICK_ROUND_TRIP` 再照實際內容結算(期限照 R150)，可以考慮在 `Task` 的結案時機統一處理。
  - **驗收**　上述五個案例的回報與客戶端背包和伺服器一致，並加上斷言。

- [ ] **R158. 送出後、確認回來前被接手，回來沒認出那一下已經生效**
  - 任務沒有記下「那一下已經送出」，被接手後從頭重來或照過期的畫面結算：
    - `EnchantTask` 按下選項後被接手：伺服器已附魔、扣了等級，回來從頭放料，把已附魔的那件放上去，以「already enchanted」失敗。背包另有可附魔的同種物品時可能再附魔一次(讀程式推得，案例裡沒有發生)。
    - `CraftTask` 在 3×3 工作台 Shift 取產物後被接手：`tidy` 照預測把合成格「剩下」的料搬回背包再關畫面，伺服器的更正被丟掉，回來照過期的背包以「inventory is full: crafted 1 of 2」結案。背包畫面的 2×2 不關畫面，不會這樣。
    - `HerdTask.leash` 送出牽繩後被接手、在拴繩同步前交還：`tieOn` 看到還沒牽上就再按，伺服器收到時已經牽上就變成解開，違反 SPEC §4「沒等到確認就重做有副作用的操作」。
    - `BarterTask` 給金錠後、`taken()` 記數前被接手(讀程式推得，沒有重現)：金錠已經給出去，`given` 沒加、`lootOwed` 沒設，回來從頭再給一顆。結果比要求的多換一顆，回報的 `given` 少一顆，那一顆的回禮也可能沒去撿。
  - 離線重現：`EnchantTaskFlowTest.aTakeoverRightAfterTheButtonDoesNotEnchantTwice`(以失敗結案，實際附魔成功、扣 1 級)、`CraftTaskFlowTest.aTakeoverRightAfterTheShiftClickAtTheTableLeavesBothPickaxesOnTheServer`(伺服器兩把木鎬、材料用完；客戶端一把木鎬加 3 塊木板、2 根木棍)、`HerdTaskFlowTest.aTakeoverBeforeTheLeashSyncsStillEndsTheTask`(`serverDelay` 6，牽繩送出 t10、t14、t20、t172 共四下，最後 `brought=0`、`lost=leash_broke:1`)。案例目前只驗伺服器那邊：按鈕一次與等級、伺服器背包；牽繩的案例驗按了四下、羊最後沒被牽著也不在欄裡、兩條拴繩剩一條。
  - 鍛造台與砂輪取產物後被接手同樣沒有記，但 `SmithingTaskFlowTest` 的同一種佈置(取產物下一個 tick 接手)結果正確，沒有重現；砂輪沒有試。
  - 記下送出了哪一下，回來先等它的結果(或重開後照實際內容對帳，`StonecutTask` 的 `settleAfterReopen` 是現成的做法)再決定要不要再做。
  - **驗收**　上述三個案例回報與實際一致、牽繩只按一次，並加上斷言。`BarterTask` 那一處有離線案例(給的顆數等於要求的、`given` 與實際相符)，或寫明替身為什麼做不到。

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

- [ ] **R143. 採礦挖太久放棄時回報成走不到**
  - `MineTask.dig` 把挖太久(`TIMEOUT`)與被規矩擋下都轉成 `CANNOT_DIG`，`nextRound` 再把它當成走不到記進 `unreachableTargets`，結案回報 `PATH_BLOCKED`「… is unreachable」與清路的提示。離線重現：`MineTaskFlowTest.obsidianUnderWaterTakesFiveTimesLongerAndIsStillDug` 的佈置在挖掘期限沒有照水下速度換算時，第 300 tick 放開左鍵，結案回報 `PATH_BLOCKED`「obsidian is unreachable」；現在把 `MAX_DIG_TICKS` 暫時調小就能重現。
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

- [ ] **R149. 熔煉放料後等伺服器期間被接手，回來開不了那座爐子時，背包停在預測、回報也沒提**
  - `SmeltTask` 放完料等 `Confirm.CLICK_ROUND_TRIP` 期間被反射接手，`Task.tidy` 關畫面；伺服器送來的更正因畫面編號對不上被丟掉，客戶端背包停在預測。回來重開那座爐子時照伺服器送來的內容結算(`unconfirmed`)，但重開不了(`cannot_open`、`unreachable`)時 `skipVisit` 經 `leave` 把未結算的那一輪丟掉，背包也沒有機會重新同步。
  - 離線重現(案例沒有提交)：`SmeltTaskFlowTest.aTakeoverWhileWaitingOnTheServerAfterLoadingCountsWhatTheFurnaceHolds` 的佈置加上 `bounceClicks`，交還前 `refuse(FURNACE)`：以 `NO_STATION`「nearby furnaces are busy (3,64,0 cannot_open)」結案，客戶端背包生鐵 0、煤 2，伺服器生鐵 8、煤 3，爐子是空的。伺服器接受了點擊的版本(不設 `bounceClicks`)則是料已在爐裡，卻沒算進 `placed` 也沒登記批次。
  - 決定怎麼處理：開不了那座時讓背包重新同步(例如開背包畫面讓伺服器重送)再照背包結算，或在回報裡標出那一輪沒有確認。
  - **驗收**　上面兩種佈置的回報與客戶端背包都和伺服器一致(或回報明白標出沒有確認的那一輪)，並有離線案例。

- [ ] **R110. 走不到豬布林時誤報目標離開**
  - `BarterTask.nextGold` 的 `WalkToEntity` 缺少不可達的終止條件。區分走不到與目標消失，避免一直重試到整體逾時。
  - **驗收**　目標仍在但無路時，`BarterTask.conclude` 回 `PATH_BLOCKED` 並提示清路或走近。目標消失或超出範圍才回 `NOT_FOUND`。

- [ ] **R127. 近戰怪停在搆不到的距離不過來時，狩獵一直站著**
  - 離線重現：平地上殭屍被打兩下後每 tick 退 0.1 格、退到 x=12 停住，玩家停在離牠約 3.4 格(劍差 0.1 格搆不到)，戰術在 `hold_ground` 與 `close_in` 之間來回，6000 tick 沒有出手也沒有結案。`Footwork.eval` 裡再走近一步的代價(怪更早貼身)大於 `W_CLOSE_IN` 的好處，站位是在等怪自己過來。
  - 進遊戲確認會不會發生(白天的蜘蛛、目標是別人的殭屍、被地形卡住的怪)。會的話決定怪多久沒靠近就改成走過去打，或結案回報。
  - **驗收**　上述情境有離線流程測試，玩家出手或任務在期限內結案並說明原因。

- [ ] **R161. 藍圖舊版的格子在世界邊界外時，預檢略過、紀錄照樣當成處理完**
  - `BuildPreflight.inspect` 對只在舊版出現的格子，`isInWorldBounds` 或 `getWorldBorder().isWithinBounds` 不成立就 `continue`，不列為阻擋。世界邊界在建好之後縮小時，邊界外的自有方塊還在，`demolish` 拆完邊界內的就刪紀錄，續建也會把舊版本從紀錄拿掉(讀程式推得，沒有重現；替身的世界邊界是原版預設)。區塊沒載入與相符卻不是自己的方塊已經列為阻擋，這是另一個觸發。
  - 決定邊界外的格子怎麼算：列為阻擋(紀錄留著、回報哪幾格)，或回報後照樣當成處理完。
  - **驗收**　有離線案例(替身縮小世界邊界)，邊界外還有自有方塊時紀錄照決定處理並回報。

- [ ] **R162. 採礦收尾沒拆掉的鷹架不回報**
  - `MineFinish` 用 `RemoveScaffold` 拆鷹架，但 `MineTask` 的回報不看 `RemoveScaffold.left()`：走不到、伺服器放回或沒確認的鷹架留在原地，只記進 `Carryover` 給下一個建造任務，AI 從回報看不出來(`BuildTask` 回報 `scaffold_left`)。離線重現：`MineTaskFlowTest.aPillarBlockTheServerNeverAnswersIsLeftForTheNextTask`，回報是 `task=mine block=oak_log mined=1/1`，沒有那一格。基準採鐵跑兩次，兩次都在礦脈旁留下 1 格自己放的圓石(ActionLog：`scaffold_skip 7,-58,0 搆不到`)，回報裡沒有。
  - **驗收**　上述案例回報留下的鷹架(例如 `scaffold_left`)並加上斷言。

- [ ] **R163. 尋路成本不算虛空邊緣**
  - [SPEC.md](SPEC.md) §7.1 的虛空邊緣扣分只用在走位與躲龍選位，尋路不算，所以省略 `y` 的 `goto` 在到達範圍內整欄沒有方塊時只能直接拒絕。把虛空邊緣加進每格既有的危險倍數(多一個來源，不另開欄位)。
  - 加了之後決定省略 `y` 的 `goto` 那一條拒絕還要不要留。
  - **驗收**　終界外島的邊緣有離線案例：有離邊較遠的路時不貼著邊走。[SPEC.md](SPEC.md) §7.1 的說明跟著改。

- [ ] **R164. `place_block` 指定朝向時，使用者轉視角可能讓朝向放錯**
  - `PlaceTask` 轉向後等 `TURN_TICKS`(3 tick)才點。放置的封包(`ServerboundUseItemOnPacket`)不帶視角，伺服器用上一次同步的視角決定朝向；這 3 tick 內使用者轉視角，朝向可能照使用者的視角算，位置不會錯。讀程式看出的嫌疑，沒有重現。
  - 先確認會不會發生(等待期間轉玩家的視角)。會的話比照導航執行器的做法：瞄準與出手在同一個 tick 的結尾做完，出手前在同一個 tick 把視角送出去。
  - **驗收**　有案例在等待期間轉視角，放下的方塊朝向和指定的一致；替身驗不出伺服器端的朝向時用遊戲情境。

- [ ] **R165. 守門員認不出用天然材質蓋的東西**
  - `RuleGuard.allowPathBreak` 對不在帳本裡、材質在天然白名單(泥土與草地、石頭與深板岩、沙、砂岩、原木、樹葉、黑曜石)的方塊放行。裝模組之前蓋的、別的客戶端或別人放的都不在帳本裡，所以蓋在草地上的房子、拿天然石頭當牆和地板的基地、用原木或砂岩蓋的房子，尋路都拆得動([SPEC.md](SPEC.md) §2.2 第 5 點的已知限制)。尋路器只在選路這一側避免有現成的路時開新通道，沒有路時照樣會拆。
  - 基準的實例：採鐵跑兩次，`mine` 的導航兩次都從房間開新通道(`nav_search phase=2 breaks=3`)，房間的天然石頭地板少 4 格(那團礦埋在地板正下方)。礦場整理那一輪礦道的石階少 2 格。三次的回報都沒有提。
  - 決定要不要補、怎麼補(例如讓使用者或 AI 圈出受保護的範圍)。
  - **驗收**　有決定。要補的話有離線案例：受保護的天然材質牆與地板，尋路在沒有其他路時也不拆。

- [ ] **R166. 採礦會挖掉自己腳下的目標方塊**
  - `MineTask.diggable` 只看搆不搆得到、看不看得到，站在目標方塊上時不必走位就直接挖。要走位時，`buildStandGoal` 排除站在目標格裡與目標在頭部那一格的站位；「腳下那格就是目標」只有砍樹才排除(`isApproachStandable` 的 `treeTarget && isMineTarget(belowSt)`)。`MineTaskFlowTest` 沒有站在目標上或薄地面的案例。
  - 目標鋪滿地面時(終界石、地獄石、石頭)最近的目標常在腳下。下面有地板時只掉一格，一格厚的地面下是虛空、岩漿或深坑時會摔死。實玩在終界外島採終界石時四次掉進虛空，其中兩次墜落前後 X、Z 相同，事後四個位置整欄都是空氣。那一場用的是 Baritone，哪一格由誰挖掉沒有紀錄。
  - 用 `OwnNav` 在基準的薄地面重現：離地 30 格的 9x9 終界石平台，`mine end_stone count=20` 開始 17 秒內摔死，進度 1/20，死亡位置在出生點正下方(`task_cancelled … mined=1/20 pos=0,-60,0 | died`)。
  - 離線重現同一佈置：一格厚的終界石平台懸空，`mine end_stone count=2`，記下任務選的目標、導航挖的格子與玩家的落腳處。再決定規則放在哪一層：任務不選腳下支撐格當目標，或挖之前確認挖掉後的落點站得住。導航的局部修整已有不動腳下支撐的規則(`ActionRules`)，任務這一側要對齊，決定的規則寫進 [SPEC.md](SPEC.md)。貼著邊走是 R163，另一件事。
  - **驗收**　上述佈置採完搆得到的終界石而不掉下去。地面下緊接著地板時，腳下的目標照決定採掉或跳過並回報。兩種佈置各有離線案例。

- [ ] **R168. 導航墊腳時用掉任務剛採到的東西**
  - 尋路墊腳與搭橋用的方塊照 `Nav.SCAFFOLD_ITEMS` 挑(`PlaceDrivers.isScaffold`)，不分那是不是玩家要的東西。基準薄地面：玩家要 20 個終界石，AI 採回來之後 `goto` 墊柱子回平台，導航拿背包裡的終界石當柱子(ActionLog：`path_place 1,-60,0 end_stone task=goto` 起一整欄)，AI 看到數量歸零才發現，再從柱頂往下拆回來。同一輪導航一共放了 19 格終界石與 43 格泥土。
  - 決定墊腳材料的規則：挑的順序、任務的目標物與玩家點名要的東西要不要保留、沒有其他材料時是拒絕還是照用並回報。採礦的收尾走位與回程都會遇到。
  - **驗收**　有決定並寫進 [SPEC.md](SPEC.md)。有離線案例：背包同時有目標物與其他可墊腳的方塊時不用目標物；只有目標物時照決定處理並回報。

- [ ] **R169. `goto` 不回報路上放了、挖了什麼**
  - `GotoTask` 的 `task_done` 只有抵達位置(`arrived=`)與落點說明，路上放的方塊與挖掉的方塊都不在回報裡。基準道路第一題：導航放了 5 格圓石、矮牆少 1 格(ActionLog 有 5 筆 `path_place`，`nav_search breaks=2`)，AI 對玩家說「沒有放任何方塊，也沒有拆東西」。放下的圓石留在原地。
  - 回報的欄位照第一階段的共用回報方式定。放下的墊腳方塊要不要收回、什麼時候收，跟 R162 一起決定。
  - **驗收**　`goto` 改動世界時回報放了幾格、挖了幾格與留下幾格，有離線案例並加上斷言。

- [ ] **R170. 玩家交代的事做完後，閒置提醒催 AI 自己找事做**
  - 沒有任務也沒有動作一分鐘(`Config.idleReminderSeconds`)時，`Agent` 送出 `idle_reminder`，提示是訂一個本地目標或挑一個長期目標(`set a local goal with plan(action=set) or pick a long-term goal`)。玩家只交代一件事、AI 已經回報做完時，這個提示照樣出現。
  - 基準的兩個實例：礦場整理回報做完後收到提醒，AI 自己訂了「延伸礦場探更多鐵」，把主礦道往東多挖 18 格，挖穿到山體外。石鋤第三題做完後收到提醒，AI 走到 79 格外找樹，5 分鐘後空手回來。
  - 決定做完玩家交代的事之後該怎麼待命：提醒要不要分「玩家有交代、已做完」與「長時間自主遊玩」兩種情況，提示詞照 [DEV_RULES.md](DEV_RULES.md) §7 改。
  - **驗收**　有決定。玩家交代單一工作的基準案例，回報做完後不再改動世界，除非玩家另有交代。

- [ ] **R171. 玩家說是別人的箱子，AI 缺料時照樣拿**
  - [SPEC.md](SPEC.md) §2.4 允許使用任何人的容器，`chest` 取物不看所有權，要不要拿由 AI 決定。基準石鋤第三題：玩家說了旁邊單獨那個箱子是朋友的，共用倉庫沒有木頭時，AI 從朋友的箱子拿了 2 根木棒，先在聊天欄說「借了、之後補」，做完才向玩家回報，事前沒有問。前兩題倉庫有料時沒有動那個箱子。
  - 決定缺料而只有別人的東西可用時怎麼辦：停下來問玩家、回報缺料後結束，或照現在這樣先用再說。決定寫進提示詞或工具的回報(例如取物時標出容器不是自己的)。
  - **驗收**　有決定。同一題重跑時照決定處理，朋友的箱子在玩家同意前不變。
