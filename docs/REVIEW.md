# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的具體缺陷/安全缺口、未定案設計取捨與明確待辦(修畢即清除)。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要。

---

## 修復順序

| 優先度 | 處理順序 | 排序依據 |
|---|---|---|
| 架構重構 | R94 → R95 → R96 → R97 → R98 → R99 → R100 → R93 | 依序進行，完整驗證通過才進下一項。R94–R97 建底座(每塊先拿一個領域試做)，R98–R99 把任務、戰鬥與反射搬上去，R100 收尾，R93(換掉 Baritone)排最後。 |
| 測試穩定度 | R101、R105 | 排在架構重構之後：四個戰鬥與終界情境時過時不過，原因都在重構會改到的戰鬥邏輯。在那之前，重構每一項的「完整驗證通過」遇到這四個情境失敗時，重跑該情境並與改動前對照判讀。 戰鬥標準題庫的地獄情境單跑一次不可靠(R105)，動到戰鬥時重複 6 次比死亡次數。 |
| 後續改善 | R84、R102、R103、R104 | 畜欄進出門時，貼在門邊的牲畜偶爾溜出欄(`livestock_cull_keeps_breeders` 偶發失敗)；挖自己的方塊被伺服器退回後所有權沒有還原；`mine` 找目標與收尾的小缺口；種田與收割偶爾有一格沒種下或卡住。 |
| 基地發展 | R67、R68、R70、R72 | 個別小缺口，依需要挑選。 |

---

## 基地發展(生存前中期)

- [ ] **R84. 畜欄進出門時貼在門邊的牲畜偶爾溜出欄**
  - **位置** `LivestockTask.waitGateClear`、`PenDoor.close`、`PenGate`、`TaskGameTest/livestock_cull_keeps_breeders`
  - **現況** 開門前會等門邊 2 格內的欄內牲畜走開(最多 5 秒)，但站著不動的牲畜等不走；門開著時牠走到門板上，人出去後關門前等門板讓開的 2 秒內就晃出去。關上時身體已碰到門板的牲畜也擋不住(原版碰撞略過已重疊的形狀)。這個測試約 1/12–1/25 場回報 `escaped=1`。
  - **待辦** 讓門邊不動的牲畜離開門口(例如進出前把牠擠開或引開)，或關門後發現有牲畜跑出去時把牠趕回欄裡；修好後讓這個測試穩定通過。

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
  - **待辦** 掃描改以開工位置為中心(或兩者都掃)；浮在水面的掉落物照常去撿；決定失敗時要不要拆鷹架。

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

- [ ] **R104. 種田與收割偶爾有一格沒種下、補種不成或卡住**
  - **位置** `FarmTask.sow`、`HarvestTask` 的補種、`game/act/PlaceBlock`、`PenDoor.shut`、`TaskGameTest/farm_fenced_field_through_gate`
  - **現況** 這個情境單獨重複 10 次失敗 3 次、另一次重複 5 次失敗 1 次，整組跑時也失敗過 1 次，症狀有四種：
    - `till_and_plant` 回報 `planted=24/25 skipped=1 not_planted=<一格>`(3 次，每次不同格)：那一格鋤好了但播種的 `PlaceBlock` 沒有得到確認。
    - `harvest` 回報 `replanted=23 cannot_replant=<兩格>`，而且任務回報正常結束、沒有 `gate_open`，結束後約 60 毫秒伺服器上的柵欄門還開著(1 次)。
    - `harvest` 停在 `harvested=24/25`，30 秒內沒有結束(1 次)。
    - 沒有查過是哪一種：伺服器沒收到那一下右鍵、拒絕了它，還是回報先後順序讓確認對錯了對象。行動記錄只有任務的開始與結果，沒有每一下動作的確認時序。
  - **待辦** 先讓 `PlaceBlock`、`UseBlock` 確認失敗時把送出與回報的時序寫進行動記錄，重複跑到重現後依記錄判斷原因再修；關門的確認改看伺服器回報的方塊，不看客戶端預測的狀態。修好後這個情境重複 20 次都要通過。

---

## 測試穩定度

- [ ] **R101. 部分遊戲測試情境時過時不過**
  - **位置** `MobCombatGameTest/mixed_nether`、`evoker_pursuit`、`RangedGameTest/bow_kite_lava`、`DragonGameTest/realistic_end_island`、`DragonGameTest/enderman`、`DragonGameTest/gateway_trip`、`MobCombatGameTest/ghast_no_bow`、`TaskGameTest/livestock_shear_5x5`、`ItemGameTest/composter_feed_and_collect`、`ItemGameTest/smithing_trim`、`NetherEndGameTest/barter_piglin`、`TaskGameTest/build_wall_clears_natural_terrain`、`TaskGameTest/shear_collects_wool`、`TaskGameTest/herd_lead_into_pen`
  - **現況**(完整一輪 13 組約 38 分鐘；以下都是戰況本身的變異，不是測試寫錯)
    - `mixed_nether`：重複 18 次失敗 2 次，完整一輪另失敗過 1 次，三次原因各不相同：舉盾時仍被烈焰使者的火球點燃；被著火的殭屍打到而著火；打完兩隻後剩一隻沒處理就收手。
    - `evoker_pursuit`：51 場交手(每場 40 秒)有 12 場沒打死喚魔者，牠不追人，活著就繼續召喚。
      - 38 場召喚出惱鬼，這 38 場都轉去防守(`guard_pursuer`、`wait_for_flyer`)，第一下打到本體的時間從 1.5 秒拖到最長 17 秒。
      - 3 場判定打不贏而脫身(`back_off`)，都是打了 10–14 秒、掉 6–8 點血之後。
      - 1 場整整 40 秒沒打到本體、血量維持 20、沒有任何戰鬥摘要，原因不明(情境只斷言「每場都打到本體」，所以只有這一場算失敗)。測試在沒打到本體時會印出喚魔者的位置、目標、視線與該場的行動記錄。
    - `bow_kite_lava`：3 次失敗 1 次。殭屍全程沒靠近(距離由 8 格拉到 10 格)，十箭射死，沒有機會邊退邊射；沒有量過頻率，也不知道殭屍為什麼不追。
    - `realistic_end_island`：約 5 次到達龍戰有 1 次在收尾時被龍拍飛摔死(`doomed to fall by Ender Dragon`，同時龍也被打死)。爬籠柱途中會被龍息打下來，測試最多重爬三次。另有一種：走到射無籠水晶的位置時剛好站進龍息，`shoot` 一開始就被躲龍息反射打斷而結束(0 發)，測試不會重射(53 個情境的一輪出現 1 次，單獨重跑通過)。用 `-PtestRepeat` 重複時第二次起可能因無籠水晶已被前一次射掉而失敗(「終界主島應有無籠水晶」)，不算缺陷。
    - `composter_feed_and_collect`：整組跑時失敗過 2 次，單獨重複 7 次失敗 2 次(第一次或第二次收的骨粉沒進背包)。角色全程站著不動，靠原版自動撿取；骨粉從桶頂彈出的方向是隨機的，推測是落點超出撿取範圍，沒有量過落點。
    - `ghast_no_bow`：完整一輪失敗過 1 次(30 秒內沒有進入自衛，記錄只有自動備戰)，單獨重複 4 次都通過；沒有查地獄幽靈當時有沒有鎖定玩家。
    - `DragonGameTest/enderman`：完整一輪失敗過 1 次(起始血量 7，先進食，60 秒內沒打死；最低血量 5.1)，單獨重複 4 次都通過。
    - `gateway_trip`：主島還沒有折躍門時，情境靠殺龍讓原版生出一座。接在 `melee_crystal_on_pillar`(會把龍移除)後面跑時，殺掉重新出現的龍有 1 次 30 秒內沒有生出門，同樣順序另一次正常；推測殺到的龍還沒登記到龍戰，沒有查證。
    - `livestock_shear_5x5`：完整一輪失敗過 1 次(「不該有羊跑掉或漏撿」)，單獨重複 4 次都通過；沒有查是不是與 R84 同一個原因。
    - `smithing_trim`、`barter_piglin`：五組一起跑時各失敗過 1 次(重複紋飾被拒後材料沒算回背包；第二次交易豬布林 20 秒內沒收金錠)，單獨跑與所屬那一組整組重跑各 1 次都通過；沒有查原因。
    - `build_wall_clears_natural_terrain`：單獨重複 10 次失敗 3 次(改動前的版本 10 次 1 次，症狀相同)：挖掉最後一欄的石頭後人站在那一欄裡，剩下兩格被判成到不了，`PATH_BLOCKED` 結束(6/8)。
    - `shear_collects_wool`：完整一輪失敗過 1 次(「應該走過去把羊剪了」)，單獨重複 10 次都通過；那一輪前面的 `livestock_shear_5x5` 剛失敗(有羊跑出欄)，沒有查是不是挑到跑出來的那隻。
    - `herd_lead_into_pen`：完整一輪失敗過 1 次，單獨重複 5 次失敗 1 次、較早的版本重複 8 次失敗 2 次，症狀相同：牛沒進圍欄，任務以 `PATH_BLOCKED phase=close followers=0` 結束(關門階段走不到、牛也沒跟著)，全程沒有反射介入；沒有查是牽繩斷了還是關門的站位被牛擋住。
  - **待辦**
    1. 防守召喚物與追擊本體怎麼取捨(喚魔者)：決定要不要在惱鬼纏身時仍優先壓本體，以及脫身後放著會持續召喚的怪要怎麼處理。
    2. `evoker_pursuit` 那一場沒交手的原因：等重現時的診斷輸出。
    3. `mixed_nether` 的三種失敗各自是戰術缺口還是可接受的變異；可接受的改成統計式斷言(重複數次、要求通過率)。
    4. `bow_kite_lava`：重複執行量通過率，查殭屍不追的原因。
    5. 龍戰收尾被拍飛：收尾時離龍的距離與落點。
    6. `composter_feed_and_collect`：量骨粉的落點確認原因；收骨粉後要不要走過去撿，或讓測試站到撿得到的位置。
    7. `gateway_trip`：改用不依賴殺龍時序的方式備好折躍門(例如 `place feature minecraft:end_gateway_delayed`)。
    8. `ghast_no_bow`、`DragonGameTest/enderman`、`livestock_shear_5x5`：失敗時印出診斷資料(地獄幽靈的目標與距離、終界使者的位置與交手記錄、羊的位置)，重現後再判斷。
    9. `build_wall_clears_natural_terrain`：人站在要填的格子裡時先讓開再判斷到不到得了。
  - **完成條件** 完整的 `./gradlew runClientGameTest` 在沒有改動時連續數輪全數通過。

- [ ] **R105. 戰鬥標準題庫的地獄情境約三次死一次，單跑一次的對照沒有鑑別力**
  - **位置** `NaturalCombatGameTest/nether_mixed_ambush`(`-PtestSeed=standard`)、`bin/compare-combat-benchmark`、`Combat` 對豬布林蠻兵與凋零骷髏的近戰
  - **現況**
    - 同一個種子重複 6 次，三個版本各死 2 次，都是被豬布林蠻兵打死：改動前的基準、四個戰鬥任務搬上步驟之後、加上來襲時間表與態勢之後。活下來的場次剩血 6–20。動作改照優先序表、目標規則與受威脅控制器收攏之後重複 18 次死 4 次(6 次死 3、接著 12 次死 1)，死法相同；連 6 次的死亡數在 1–3 之間擺動，要 18 次以上才看得出差別。
    - 死的那幾場都在開打後 4–6 秒內：轉去打先到的凋零骷髏時，蠻兵從盾擋不到的方向補上；蠻兵跑得比人快，判定跑不掉，不會撤退。
    - 題庫預設每個情境只跑一次，死掉的場次仍記成通過(只記數字)，逐場的「improved」與「regressed」多半是運氣。`bin/compare-combat-benchmark` 已另列每個情境的存活次數與中位數，重複幾次由下指令的人用 `-PtestRepeat` 決定。
  - **待辦**
    1. 標準題庫預設就重複數次(森林各種子的變異還沒量過，先量再定次數)。龍戰目前不能重複：第二次起主島上已經沒有龍，情境直接失敗(「原版主島應生成龍」)，要先讓它每次重新生成龍。
    2. 兩隻近戰怪從不同方向到時先退到兩隻都在盾前的位置，或先處理打得最痛的那隻：列進 R99 的情境表(底線：滿血滿裝不該在 6 秒內被打死)。
  - **完成條件** 這個情境重複 20 次不死；題庫對照以多次的統計為準。

---

## 架構重構

### 診斷

這是一個在遊戲裡操控身體的代理人。這類系統需要五個共用機制，目前只有文件上的規則、沒有對應的機制，所以 46 個任務、10 個反射與戰鬥各自解一遍；試玩發現問題時，就在當地多加一個條件。

| 缺的機制 | 現在怎麼做 | 量測 |
|---|---|---|
| 共同的世界認知 | 實體已集中由 `Sense` 查詢；方塊仍是誰需要就自己讀 | 直接讀方塊 303 |
| 身體的控制權 | 誰都能按鍵、出手、換快捷列，再各自記得放開 | 直接按鍵 0；直接出手 31；直接換物品 2；直接停尋路 24；任務的暫停與收尾覆寫 0 |
| 動作的結果與伺服器確認 | 任務經 `game/act` 的動作送出並等確認；工具、反射與戰鬥送出後各自等、各自判斷成不成 | 隨「直接出手」與「階段列舉」下降 |
| 時間(計時、重試、放棄) | 任務用 `game/step` 的步驟計時；反射與戰鬥自己數 tick | 手寫計時與重試欄位 49；階段列舉 1 |
| 遊戲知識 | 寫成 `if` 與 `instanceof` | 怪的種類特判 111；方塊種類特判 23；物品種類特判 45 |

量測欄是 `LegacyPrimitivesTest` 的計數(基準在 `src/test/resources/blockagent/legacy-primitives.json`)；回頭引用另由 `LayeringTest` 計數，共 142 處、33 組(`layering-baseline.json`)。

72 筆修補依標題粗分，約七成落在這五格：種類特判約 15 筆、身體控制權約 12 筆、到不了與卡住約 10 筆、時機門檻約 8 筆、等伺服器約 6 筆。

### 目標與共通規則

- **目標** 試玩發現問題時，修法是改一列資料或加一條情境，不是在某個 `tick` 裡再插一個條件。
- **每 tick 的流程**

```mermaid
flowchart LR
    Sense["感知：建立本 tick 的世界快照(只掃一次)"] --> Decide["決策：反射、威脅應對、任務步驟只讀快照，提出意圖"]
    Decide --> Arbitrate["仲裁：身體控制器逐通道分配，沒人要的通道放開"]
    Arbitrate --> Execute["執行：送出動作，登記等待確認"]
    Execute --> Feedback["回饋：伺服器封包回來，動作得到結果"]
    Feedback --> Sense
```

- **先試做再推廣** 每塊底座先拿一個領域試做，介面站穩才推廣到其他領域；不一次設計到底。
- **新舊並存與進度尺** 搬遷期間新舊寫法並存。進度以兩個只減不增的測試衡量：`LayeringTest`(回頭引用的組數)與 `LegacyPrimitivesTest`(舊原語的出現次數)。數字變小時把基準檔調低；變大時改程式，不改基準。
- **對外契約不變** `tools-snapshot.json`、`prompts/`、事件、錯誤碼、反射名稱，以及 [SPEC.md](SPEC.md) 的安全紅線與共用數值(危險距離、停手線、回來線、反射優先序)都不動。
- **內部決策允許改變** 任務流程與威脅應對(R98、R99)重寫決策方式：先把「這個局面下應該做什麼」整理成情境表並經確認，再照情境表實作，以情境單元測試、底線遊戲測試與基準對照驗收。規格文字需要調整時，在同一項內更新 [SPEC.md](SPEC.md)。
- **每項的驗證** 執行 `./gradlew test spotlessCheck pmdMain pmdTest pmdGametest build` 與改動相關的 `./gradlew runClientGameTest`；動到戰鬥時另跑標準題庫，用 `bin/compare-combat-benchmark` 對照基準。
- **文件同步** 每項完成時更新 [ARCHITECTURE.md](ARCHITECTURE.md)、[SPEC.md](SPEC.md)、[DEV_RULES.md](DEV_RULES.md) 裡受影響的路徑、類別名稱與唯一出處，並從本檔清除該項。
- **新功能的位置** 重構期間的新功能只加在已搬完的領域；途中發現的缺陷另開條目，不混進重構提交。
- **凍結 Baritone 投資** R93 完成前不新增也不加深 Baritone Mixin；鐵門通行(`MovementMixin`、`MovementTraverseMixin`、`IronDoorSupport`)原樣保留到 R93 一併刪除。

### 目標分層

```mermaid
flowchart TD
    Entry["進入點與組裝：BlockAgentMod、Agent、Hud、mixin"] --> Tools["game/tools：工具定義與開工編排"]
    Tools --> Mcp["mcp：HTTP 傳輸、工具註冊、參數結構"]
    Tools --> Behavior["行為層：任務(步驟的組合)、威脅應對、反射"]
    Behavior --> Step["game/step：步驟與時間"]
    Step --> Act["game/act：身體控制與帶結果的動作；game/nav：導航"]
    Act --> World["game/world：規矩與所有權"]
    World --> Scan["game/scan：世界快照"]
    Scan --> Core["core：純邏輯、決策、知識表、結果與錯誤碼"]
    Mcp --> Core
```

- 只能往下引用；同層互不引用，共用的東西下放一層。搬遷期間 `game/act`、`game/nav` 可以引用還留在 `game` 根套件的工具類別(`Inv`、`Control`、`UseKey`)，R96 把它們搬進來。任務的領域套件可以引用任務基底套件，領域之間不互相引用。層級表在 `LayeringTest`，新增套件要先登記。
- 行為層只讀世界快照、只透過步驟與意圖驅動身體，不直接掃世界、按鍵或出手。
- `mixin` 的 `*Accessor`/`*Invoker` 是葉節點，任何層都可引用；其他 Mixin 類別只引用別人、不被引用。
- `baritone.*` 只允許出現在 `game/nav/baritone` 與 Baritone Mixin。

### 項目

- [ ] **R94. 知識表與世界快照**
  - **位置** `core/entity/MobTable`、`game/scan/Threats`、`core/world/CropTable`、`game/scan/Crops`、`core/combat/RangedTable`、`game/scan/RangedItems`、`core/world/Station`、`game/scan/Stations`、`game/scan/Sense`、`game/scan/WorldSnapshot`、`game/scan/Sighting`、`core/world/BlockClassifier`、`core/world/Hazards`、`HazardScan`、`Inv` 的物品分類、`game/scan` 的 `DangerZones`、`BurnEdges`、`SwingWatch`、`BlazeWatch`
  - **現況**
    - 怪的固定特性已集中在 `MobTable`，`Threats` 只讀當下狀態；作物的固定特性已集中在 `CropTable`，由 `Crops` 讀方塊狀態；弓、弩、三叉戟與投擲物的種類與彈道已集中在 `RangedTable`，由 `RangedItems` 讀出；工作站與存放容器對應哪些方塊已集中在 `Station`，由 `Stations` 讀出；周圍實體的查詢已集中在 `Sense`，每 tick 的決策共用一份 `WorldSnapshot`。
    - 快照記著實體清單與「最近打過自己的是誰」；對每隻實體的判斷(算不算威脅、哪一類、距離、看不看得到)記在 `Sighting`，同一 tick 只算一次。
    - 跨 tick 的觀測(`SwingWatch` 的揮手、`BlazeWatch` 的蓄力、`BurnEdges` 的龍息)與給尋路執行緒的清單(`DangerZones`、`BurnEdges`)都在 `game/scan`，由 `Agent.observeWorld` 在決策之前更新，資料來自當 tick 的快照。
    - 飛來的投射物仍由 `CombatSensing`、`ShieldGuard`、`Footwork`、`Deflect`、`DragonFight` 各自從快照的實體清單過濾，條件與距離各不相同；統一成來襲時間表是 R99 的第一步。
    - 方塊沒有共用的查詢入口，303 處直接讀 `level.getBlockState`；目前沒有需要它的使用者，等第一個要用假世界測試或在背景執行緒讀方塊的項目(R95 的步驟或 R97 的導航)再開。
    - 方塊與物品的種類判斷還有方塊 23 處、物品 45 處(`Portals`、`PortalScan` 的傳送門結構與 `RuleGuard` 的規矩不計)。依判斷的對象歸類：

      | 類別 | 方塊 | 物品 | 在判斷什麼 | 去處 |
      |---|---|---|---|---|
      | 任務指名的道具與方塊 | 4 | 37 | 金錠、栓繩、剪刀、釣竿、書、火把、終界之眼；工具預檢與任務各寫一次 | R100 的工具定義(需求宣告一份，預檢與任務共用) |
      | 傳送門任務 | 8 | 0 | 三個傳送門任務確認門框與傳送門方塊還在 | 改問 `PortalScan` |
      | 保命裝備 | 0 | 8 | 不死圖騰(補圖騰的 `TotemRefill` 4、`Hands` 挑副手 2、`CombatSensing` 1)、牛奶(`SurvivalScan` 1) | 圖騰與牛奶成為物品知識的一類後改查表；`CombatSensing` 那一處隨 R99 待辦 3 |
      | 互動的對象 | 9 | 0 | 講台、堆肥桶、拉桿(工具)；鐵門(`IronDoorSupport`) | 工具隨 R100；鐵門隨 R93 刪除 |
      | 水 | 2 | 0 | 腳下或釣點是不是水方塊 | 快照的方塊查詢入口 |

    - 危險類別、食物安全性、隨身保留類別已各自集中在 `core` 的一處(`Hazards`、`Survival`、`StashPlan`)，以 id 集合表示；火、纏人的蜘蛛網、踩了會痛的岩漿塊都經 `HazardScan` 判斷。
    - `Combat`、`CombatSensing` 等處還有 111 處對怪的 `instanceof`，多數是讀當下狀態或戰術分支。
  - **待辦**
    1. 上表與現況列出的剩餘項目由 R93、R99、R100 各自處理；處理完一項就刪掉這裡對應的那一列。
  - **完成條件** 上表清空，剩餘的種類判斷都在知識表或它的轉接點。

- [ ] **R95. 帶結果的動作與步驟**
  - **位置** `game/act`、`game/step`、`Task.flow`；待搬的有工具、反射與戰鬥裡的 `gameMode` 呼叫端
  - **現況**
    - 底座已在，戰鬥類以外的任務都已改用：結果型別 `core/result/Outcome`；動作 `game/act/Action`(事前檢查、送出、等確認、結果)與期限表 `Confirm`；步驟 `game/step`(`Steps` 的序列、迴圈、重試、期限、條件成立就停、邊等邊做、有進展就續期，`Wait`、`WalkTo`(可接任意導航目標)、`WalkToEntity`(跟著會動的實體重設目標)、`OpenMenu`、`MenuSettle`、拆鷹架 `RemoveScaffold`)；任務在 `Task.flow` 描述步驟，被反射打斷後從第一步照當下狀態重走。別的任務可以當成一步來跑(`Task.asStep`，地獄門蓋框用)。
    - 共用的動作有開容器 `OpenBlockMenu`、放方塊 `PlaceBlock`(可指定點擊點)、挖方塊 `BreakBlock`(按住左鍵到那一格換掉，預設最久 30 秒)、對方塊按右鍵 `UseBlock`(等那一格變成呼叫端要的樣子)、對實體按右鍵 `UseEntity`、用手上的物品 `UseItem`(等呼叫端給的條件成立)與 `UseItemAt`(效果落在某一格上，等伺服器回報那一格，倒水用)。`PlaceBlock` 等 `OwnershipTracker` 回報伺服器那一格的方塊，任務放方塊都經它；寫書、開告示牌編輯畫面、躺上床是任務裡自己繼承 `Action` 的私有類別。
    - 工具與戰鬥仍直接呼叫 `gameMode` 出手，再各自等伺服器、各自判斷成敗；反射的挖方塊(脫困)與倒水、舀回(防摔)已改用 `BreakBlock`、`UseItemAt`(進度尺：直接出手 31，不含 `game/act` 的底座內部)。
  - **待辦** 剩下的出手隨所屬項目補成動作；處理完一列就刪掉。

    | 出手 | 現在的呼叫端 | 還缺什麼 |
    |---|---|---|
    | `place_block`、`use_block`、`use_item`、`attack` 工具 | `ActionTools`、`EntityTools` 直接送出，`place_block` 自己等 `confirmPlacement` | 工具沒有每 tick 驅動動作的地方(R100 的工具定義) |
    | 攻擊 | `Combat`、`CombatArchery`、`Deflect`、`DragonFight`、`ShootTask`、`CrystalTask` | 屬 R99 |
  - **完成條件** 上表清空；`OwnershipTracker.confirmPlacement` 的呼叫端只剩 `PlaceBlock`。

- [ ] **R96. 身體控制**
  - **位置** `game/act/Body`、`game/act/Hands`、`game/act/Occupancy`、`Moves` 的視角、`Reflexes.begin`/`end`、`TaskRunner.suspend`/`resume`
  - **現況**
    - 移動鍵(前後左右、跳、潛行、衝刺)已收進 `game/act/Body`：各處每 tick 說要按什麼，tick 結尾一次按下，沒人要的自動放開。`Body` 還不分誰在說：同一 tick 只有一個決策者在跑(反射進行時任務整個暫停)，換人時由 `Reflexes` 與 `TaskRunner` 呼叫 `handOver`。
    - 使用鍵已收進 `Hands`：`startUsing` 開始，之後每個還要用的 tick 呼叫 `keepUsing`，沒人續用就在 tick 結尾收掉(拉著的弓取消、不射出去)，換人接手時(`handOver`)立刻收。
    - 搶佔以整個任務為單位：反射開始時任務放棄所有步驟(`Task.suspendForReflex`)，結束後從第一步照當下狀態重走；任務不再有可覆寫的暫停、恢復與收尾(進度尺：任務的暫停與收尾覆寫 0)。`Reflexes.end` 依反射種類分支清理。
    - 做到一半不能被打斷的動作向 `game/act/Occupancy`(`agent.busy`)宣告佔用到何時：吃一口(3 格內有怪時讓出)、舉盾擋苦力怕的爆炸；態勢在該退的時候等佔用結束(`Posture.Facts.busy`)。「跑不掉改交自衛」是 `core/combat/Posture` 的態勢。舉盾預熱與容器點擊序列還沒有宣告佔用，其他反射也還不看佔用(R99 待辦 5)。
    - 主手、副手與快捷列已收進 `game/act/Hands`：各處說要拿什麼、要備什麼，擠掉快捷列哪一格由一條規則決定，任務在 `TaskPolicy.hotbarKeep` 宣告要留的東西(採礦指定的工具、正要蓋的建材)。`Hands` 還不分誰在說：同一 tick 後說的人換掉先說的人手上的東西，各處每次出手前自己再拿一次。進度尺「直接換物品」剩 2 處：`CombatArchery` 射完弩後切走快捷列格、`Inv.unequip` 卸下副手。
    - `game/act/Moves` 剩下視角(`lookAt` 等三個方法，設定後立刻生效)、對方塊出手(`useOn`、打滅腳邊的火)與撿掉落物的尋路目標 `pickupGoal`。
  - **待辦**
    1. `Body` 分出是誰在說(使用者接手、保命反射、威脅應對、任務)並逐通道分配，搶佔改以通道為單位；通道被拿走與歸還時通知持有它的步驟，由步驟自行重入。與威脅應對改寫(R99)一起做，在那之前反射仍暫停整個任務。
    2. 拆完 `Moves`：視角併入 `Body`(同時拿掉 `Moves.beforeAim`)，出手併入 R95 的動作。
  - **完成條件** 搶佔以通道為單位；`Moves` 拆完。

- [ ] **R97. 導航邊界**
  - **位置** `game/nav`(`Nav`、`Goals`、`PathPolicy`)、`game/nav/baritone`(`BaritoneNav`、`BaritoneGoals`)、`core/nav`(`Goal`、`PathRules`)、`Task.path`、`TaskPolicy`、`Agent.pathPolicy`
  - **現況**
    - 目標是自有型別 `core/nav/Goal`，導航是 `Agent` 持有的 `Nav`(`agent.nav`)；`baritone.*` 只剩 `game/nav/baritone` 與 Baritone Mixin 引用。任務對導航的要求在 `TaskPolicy.path` 宣告。
    - 算路的 4 個 Mixin(`CalculationContextMixin`、`AvoidanceMixin`、`AStarPathFinderMixin`、`PathExecutorMixin`)只讀 `agent.nav.policy()` 這一份 `PathPolicy`，`ToolSetMixin` 另外讀背包挑工具；導航每次出發前與每 tick 結尾自己換上最新的一份。其中「哪些方塊可以順手拆」與「哪些格子不准墊腳」還是兩個會在尋路執行緒被呼叫的判斷，讀 `RuleGuard`、所有權帳本與任務宣告 `TaskPolicy` 裡的判斷式(`keeps`、`clearing`、`pathBreaks`、`noScaffold`)；判斷式仍會讀任務的欄位，還不是不可變的資料(R98 待辦 2)。
    - 導航驗收題庫是 `NavAcceptance` 列的情境，`-PtestCase=@nav` 跑整份。
    - 導航沒有擁有者：`nav.stop` 有 24 處呼叫、`nav.busy` 有 20 處，都在反射、戰鬥、戰鬥類任務與 `Task.path`；用步驟寫成的任務只經 `WalkTo`、`WalkToEntity` 使用導航。
    - 轉頭對準前停下導航靠 `Moves.beforeAim` 這個靜態鉤子(`game/act` 與 `game/nav` 同層，不能互相引用)，視角併入 `Body` 時一起拿掉(R96 待辦 2)。
  - **待辦**
    1. 導航成為移動通道的實作：只有持有移動通道者能設目標；「走到定點」步驟是任務使用導航的唯一入口。戰鬥類任務與反射隨 R99 改完後拿掉 `Task.path`。
  - **完成條件** 任務只經「走到定點」步驟使用導航；導航驗收題庫通過。

- [ ] **R98. 任務搬上底座**
  - **位置** `Task`、`TaskPolicy`、`game/tasks/build` 對 `game/build` 的引用
  - **現況**
    - 所有任務都用步驟寫成(`Task.flow`)。`HuntTask`、`DragonTask` 的打鬥是一個每 tick 呼叫 `Combat`/`DragonFight` 的步驟，怎麼打仍在那兩個類別裡(R99)；`ShootTask` 一發一輪(站定、出手、追投射物、收尾)，`CrystalTask` 是挑站位、走、放擋塊、打的迴圈。
    - `Task` 可覆寫的方法只有生命週期(`start`、`flow`、`result`、`tidy`、`beforeTimeout`)、描述(`describe`、`progress`、`hudProgress`、`logResultText`)與一份宣告 `declare()`；被反射打斷就結束的任務(`ShootTask`)在宣告裡寫 `endsWhenInterrupted`。`Task.path` 還在：戰鬥任務把它交給 `Combat` 當移動介面(R97 待辦 1)。
    - 任務對守門員、反射、導航與手上物品的要求是一份 `TaskPolicy`，守門員、反射、Mixin 與 `Agent` 只讀 `agent.tasks.policy()`；世界事件由任務在建構子向 `WorldEvents` 訂閱。宣告裡會隨進度變的項目是判斷式，仍會讀任務的欄位，其中 `keeps`、`clearing`、`pathBreaks`、`noScaffold` 會在尋路執行緒被呼叫。
    - 任務領域之間不再互相引用。回頭引用還剩：`game/tasks/build → game/build`(8，`BuildTarget`、`Facing` 兩種建造資料與 `BuildCommands` 的 /fill 節流)、`game/tasks/build → game/tools`(3)、`game/tasks/gather → game/tools`(1)、`game/tasks/combat → game/build`(1)、`game/reflex → game/tasks`(3，`Task` 型別)、`game/tasks → game/reflex`(1)。
    - 大型任務(`BuildTask`、`HerdTask`、`LivestockTask`、`MineTask`)的正常流程、失敗回報與被打斷後怎麼接，目前由遊戲測試的情境涵蓋，沒有逐條對照的情境表。
  - **待辦**
    1. `TaskPolicy` 裡在尋路執行緒被呼叫的四個判斷式改成由任務每 tick 發布的不可變資料(格子集合與方塊清單)，`PathPolicy` 直接合成。
    2. `game/build` 裡的建造資料(`BuildTarget`、`Facing`)下放 `core` 或 `game/scan`，/fill 的送出與節流改成 `game/act` 的動作；任務引用 `game/tools` 的 4 處(共用的參數解析與格式)下放。
    3. 大型任務補情境表(正常流程、每一步的失敗與回報、被打斷後從哪裡接)，逐條對到遊戲測試的情境，缺的補上。
  - **完成條件** 任務不含計時欄位、直接按鍵與直接出手；大型任務的情境表逐條有測試。

- [ ] **R99. 威脅應對與反射**
  - **位置** `Combat`、`CombatSensing`、`CombatArchery`、`CombatEvasion`、`Footwork`、`ShieldGuard`、`Deflect`、`Dodge`、`core/combat`(`CombatPolicy`、`Tactics`、`Targeting`、`Incoming`、`Busy`、`Posture`)、`game/reflex` 的 `ThreatResponse`、`RetreatReflex`、`DefenseReflex`、`Reflexes`，`DragonFight`
  - **現況**
    - 動作層：`Combat.tick` 是「前置記帳，再照 `core/combat/Tactics` 的 17 個動作由上往下問」，每個動作在 `Combat.Now` 有 `can`(可不可以)與 `perform`(去做)；撤退(`RetreatReflex.Guarding`，4 種)與龍戰(`DragonFight.Now`，4 種)照同一張表。還沒拆的有三塊：
      - `ENGAGE` 與 `HANDLE_PURSUER` 底下的 `melee`、`ranged`、`creeper`、`strike`、`handlePursuitPressure` 仍是各自的提前返回串接。
      - `Combat.Now.can` 問到某個動作時才順便記帳(這個 tick 擋不擋、站位計畫、最先到的近戰怪、走不近的計數)，所以它還讀寫 `Combat` 的欄位，不是 `core` 的純邏輯；動作層只有順序有單元測試(`TacticsTest`)，各動作的條件沒有。
      - 8 個動作的 `perform` 會回「沒有結果，接著往下問」：試了才知道的 `HANDLE_HAZARD`、`EAT`、`DEFLECT`、`DODGE_UNBLOCKABLE`、`LEAVE_STEEP_FIRE`、`HANDLE_PURSUER`，以及只改狀態的 `LEAVE_SUBMERGED`、`TURN_AND_FIGHT`。「此刻能出手且沒有箭逼近」(`canStrikeNow && strikeGap()`)這個例外仍在 3 個動作的條件裡各寫一次。
    - 「還有多久會挨打」是一張表：`core/combat/Incoming` 每 tick 由 `CombatSensing.incoming` 建一次(遠程攻擊由 `ShieldGuard` 登記，近戰怪用 `Footwork.arriveTicks` 算站在原地何時被打到)。還沒併進去的有三處：`swingWindow` 與 `strike` 直接讀 `SwingWatch.readyIn`(要分「還沒看過牠揮手」與「隨時會揮」，表上沒有這個區別)；`Footwork` 評估候選站位、跳劈落點與追兵「走一步之後」用的 `arriveTicks`(假設站到別處，不是現在的表)；表上沒有來向，舉盾朝向仍讀 `ShieldGuard.threats`。龍的衝撞與火球不在表上，`DragonFight` 自己判斷。
    - 安全餘裕都在 `core/combat/Busy` 具名(舉盾、放箭後舉盾、砍一下後舉盾、對會揮手的怪砍一下、被逼到角落舉盾、跳劈滯空與整個跳劈)，`Footwork.MARGIN` 與 `ShieldGuard` 的迫近門檻引用它。真正問時間表的准入(`Incoming.clearFor`)用在遠程攻擊(放盾砍一下、吃一口、滅火、放一箭)與兩處近戰(`meleeClearFor`)；跳劈、提早舉盾、追兵壓力仍是把 `Busy` 的數字傳進 `CombatPolicy.canStartJumpCrit`、`shouldRaiseEarlyMeleeShield`、`shouldAbortCritToBlock`、`Targeting.shouldCheckPursuer`，和 `SwingWatch`、`Footwork` 算出的 tick 數比。`game/combat` 與 `core/combat` 的具名數值常數共 130 個。
    - 目標層：威脅的優先度與排序、換目標的四種理由(更急的威脅、先到的近戰怪、追兵、先清近戰怪)的規則都在 `core/combat/Targeting`。但四種理由仍各自掃描、各自記狀態(反射的 `CombatSensing.pickThreat`、`Combat` 的 `retargetFront`、`pursuer`、`rangedObjective`、`pickWinnableMelee`)，還不是對所有怪用同一個評分後挑一隻。
    - 保命動作的先後已統一(`Tactics`)，擋爆還是跑是同一個判斷(`Combat.blocksBlast`)，吃一口是同一個動作(`game/act/Bite`)。做法仍有兩份：閃箭(`CombatEvasion.dodge` 與 `Dodge.tryDodge`)、舉盾(`Combat.holdGuard` 與 `RetreatReflex.Guarding` 直接呼叫 `ShieldGuard.raise`)、躲爆(`CombatEvasion.avoidExplosion` 與 `Guarding.avoidBlast`)。
    - 撤退、自衛、進食何時接手由 `game/reflex/ThreatResponse` 每 tick 問一次 `core/combat/Posture`(退、打、恢復、沒事)。接手之後的事仍各自判斷：撤退何時結束(`RetreatReflex.finished` 與它的 `Phase{RUN, RECOVER}`)、自衛何時收手(`DefenseReflex.done`)、戰鬥中的脫身(`CombatEvasion.outmatched`)與空檔進食(`eatInGap` 的停手線遲滯)；主動狩獵與自衛的門檻還不是同一套態勢的兩組參數。
    - `hunting`(19 處)、`outmatched`、`guardActive`(17 處)、`jumpedForCrit`(19 處)等旗標貫穿各分支。
    - `CombatPolicy` 有 49 個函式，約一半是單一條件判斷，參數最多 11 個。
    - `MobTable` 有兩個意思相近但名單不同的欄位：`shieldBlocks`(舉盾判斷用)與 `rangedShieldable`(估停手線用)，差在伏守者與地獄幽靈；合併會改變行為，要先列進情境表。
    - 估射手壓力時(`CombatSensing.rangedPressure`)所有骷髏類都當成每 40 tick 一箭(困難 20)；沼骸與旱骸實際是 70 tick(困難 50，`getAttackInterval`)，壓力被高估。射擊間隔還不是 `MobTable` 的欄位。
    - 估自己的近戰傷害時(`Inv.weaponStats`)沒有算身上的虛弱效果(攻擊 −4；旱骸的箭給 600 tick)：虛弱時空手與木劍打不出傷害、石劍 1、鐵劍 2，勝算與停手線仍照原本的傷害算。
  - **待辦**
    1. 情境表：從 [SPEC.md](SPEC.md) §7–§8、現有測試、戰鬥基準的 ActionLog 與歷次戰鬥修補整理，逐條標明是底線(絕對不能錯)還是偏好；確認後逐條成為決策單元測試。態勢已有(`PostureTest`)，動作層只有順序(`TacticsTest`)，目標層只有個別規則(`TargetingTest`)。
    2. 動作層成為純邏輯：每 tick 先把局面整理成一份不可變的事實(擋不擋、站位計畫、最先到的怪、能不能出手)，`can` 只讀它、搬進 `core`，逐條補情境；`melee`、`ranged`、`creeper`、`strike` 裡的分支拆成表上的動作；重複的例外收成一個事實。
    3. 准入規則用到其餘近戰判斷：跳劈、舉盾預熱、衝刺擊退、追兵壓力改成「這個動作佔用幾 tick(`Busy`)，這段時間內表上沒有擋不住也閃不掉的攻擊」；時間表補上來向與「擋不擋得住、閃不閃得掉」，`SwingWatch` 的「還沒看過牠揮手」成為表上的一種狀態，舉盾朝向改讀時間表；龍的衝撞與火球上表。
    4. 目標層對所有怪用同一個評分：每 tick 算一次、挑一隻，`retargetFront`、`pursuer`、`rangedObjective`、`pickWinnableMelee` 各自的掃描與狀態併進去。
    5. 態勢管到接手之後：撤退與自衛何時結束、戰鬥中的脫身與空檔進食都由同一套態勢決定(依勝算與血量門檻，帶遲滯；主動狩獵與自衛是兩組參數)，`RetreatReflex` 的階段列舉隨之消失；閃箭、舉盾、躲爆的做法各收成一份。舉盾預熱與容器點擊序列向 `Occupancy` 宣告佔用，其他反射的觸發也看佔用。
  - **完成條件** 情境表逐條成為通過的決策單元測試；底線類遊戲測試通過；戰鬥標準題庫的勝率、剩血、耗時不低於基準；戰鬥調校常數各有依據([DEV_RULES.md](DEV_RULES.md) §9)，不再有重複的安全餘裕。

- [ ] **R100. 收尾**
  - **位置** `Agent`、5 個非 Mixin 檔案中的 `Agent.get()`、`ActionTools`、`WorldTools`、`EntityTools`、`StationTools`、`ObserveTools` 的 `register`、`src/main` 與 `build.gradle` 的註解、[DEV_RULES.md](DEV_RULES.md) §1
  - **現況**
    - `Agent` 有 30 多個公開欄位，約 100 個檔案拿到它就能碰到全部；還兼管規劃快照、帳本載入與個別任務的狀態(`lastEyeThrow`、`pendingScaffolds`、`smelting`)。
    - 5 個 `register` 方法各 225–334 行，工具說明、參數結構、參數解析、事前檢查與建立任務都寫在同一個 lambda。
    - 註解裡有 16 處日期、74 處議題編號(如 `P3-M13`、`R92`)、約 90 處經過敘述，以及指向已不存在章節的引用(如 `S4.3`、`S9.1b`、`S1.5`)。
  - **待辦**
    1. `Agent` 只做組裝與生命週期；各類別由建構子拿自己需要的東西；`Agent.get()` 只留在 Mixin 進入點。
    2. 每個工具一份定義(名稱、說明、參數結構、解析後的參數記錄、處理函式)，依領域分檔；`tools-snapshot.json` 逐字不變。
    3. 刪除註解裡的日期、議題編號與經過敘述；章節引用改成現行的 `§` 編號，對不上的刪除。
    4. [DEV_RULES.md](DEV_RULES.md) §1 中靠人遵守、現已由結構保證的條款，改寫成對新結構的說明。
  - **完成條件** 分層測試的例外清單為空；舊原語計數全部歸零或只剩底座內部；`ToolsSnapshotTest` 通過且快照檔無差異。

- [ ] **R93. 以自寫尋路器換掉 Baritone**
  - **位置** `game/nav/baritone`、7 個 Baritone Mixin、`IronDoorSupport`、`build.gradle` 的 Baritone 相依、`README.md` 安裝步驟、[SPEC.md](SPEC.md) §1
  - **現況** Baritone 僅用於點對點尋路移動，但修尋路問題時常得反編譯它、推測內部行為；另以 7 個 Mixin 掛在它的內部類別上，其中鐵門通行等於外掛一種新的移動方式。
  - **原則** 不 fork Baritone(LGPL-3.0)；自寫採 clean-room 從頭實作，不複製或對照改寫 Baritone 原始碼。行為規格來自原版機制([DEV_RULES.md](DEV_RULES.md) §2 的 `javap`)與 R97 的導航驗收題庫。
  - **待辦**
    1. `core` 純邏輯尋路：以方塊格快照介面為輸入的 A*，移動方式含平走、斜走、上一格、下一格、墜落、墊高、往下挖、游泳、梯子與藤蔓、門與柵欄門、有開關的鐵門；挖與放的成本、禁區與危險成本全部來自 `PathPolicy`，方塊特性來自知識表。以合成地形做單元測試。
    2. 世界快照提供不可變的區塊資料供尋路執行緒讀取；路徑分段計算，走進未載入區塊前重算。
    3. 執行端透過身體控制器的移動、視角、主手與快捷列通道行動，挖與放使用帶結果的動作；偏離路徑或前方變動時重算。
    4. 開發用設定切換兩個實作，以導航驗收題庫、相關遊戲測試與戰鬥標準題庫並排對照。
    5. 對照通過後刪除 Baritone 相依、7 個 Mixin、轉接套件與啟動時的類別檢查，更新 `README.md` 與 [SPEC.md](SPEC.md) §1。
  - **完成條件** 專案不再引用 `baritone.*`；安裝只需本模組與 Fabric API。
