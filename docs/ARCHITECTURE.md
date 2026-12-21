# BlockAgent 架構

> 定位、分工、元件，以及「什麼事在哪裡做、要改去哪裡改」的地圖。文件分工見 [AGENTS.md](../AGENTS.md)。

---

## 1. 定位與邊界

讓 AI(Claude Code 或 Codex)使用使用者的 Minecraft Java 26.3 帳號，以一般玩家的身分在自己的世界或朋友的私人世界(LAN/私人伺服器，無陌生人、朋友端免裝模組)自主遊玩，觀察 AI 本來的選擇。

### 角色權限

| 能力 | 使用者 | 朋友 | AI |
|---|---|---|---|
| 指揮 AI(透過 AI 視窗) | ✅ 唯一能指揮 | ❌ | — |
| 隨時暫停、接手、看想法 | ✅ | ❌ | — |
| 說話轉交給 AI | ✅(AI 視窗) | ✅(遊戲公開聊天原文) | — |
| 讓 AI 違反安全規矩 | ❌ | ❌ | ❌ |
| 遊戲內公開發言(固定 `[AI]` 前綴) | — | — | ✅ |

### 原則不做

- 不在公開或含陌生人的伺服器遊玩；不讓 AI 自行連線、切換世界或執行伺服器指令(創造模式受限 `/fill` 除外)。
- 不內建任何依其他玩家或聊天觸發的自動配合行為(`follow` 僅在 AI 主動呼叫時執行)。
- 創造模式不飛行、不使用管理員方塊；不採視覺截圖，全面使用精簡文字摘要。

---

## 2. 分工原則與四個角色

1. **同一件事只由一方決定**：決定的那一方負責做到底，其他方不重做、不另算。
2. **同一種判斷只有一個出處**：所有子系統都問同一處(§4)，跨模組共用的數值只寫在出處與 [SPEC.md](SPEC.md)。
3. **給 AI 的話只寫模組前提與它負責的事**：模組做不到的準備不建議，模組在做的事不叫 AI 重做；原版 Minecraft 玩法不教。遊玩提示詞([prompts/how-to-play.md](../prompts/how-to-play.md))、規劃提示詞([prompts/planner.md](../prompts/planner.md))、工具說明與事件 hint 四處口徑一致，規矩只用同一份措辭。

| 角色 | 負責 | 不負責 |
|---|---|---|
| **AI**(遊玩模型、規劃模型) | 事前與事後：目標、去哪裡、帶什麼、何時撤離該區或補給、失敗後換方法 | 當下幾秒內的保命動作 |
| **任務**(`hunt`、`goto`、`mine`…) | 把 AI 指定的一件事做完；走位時依共用規則避開危險 | 另訂危險距離或停手血量 |
| **反射** | 當下保命：離開危險、還手、跑不掉就打、低血時找空檔吃東西回血，**接手後做到底** | 決定之後要去哪裡(結束後交回任務或 AI) |
| **守門員**(`RuleGuard`) | 安全規矩：能不能挖、放、互動、攻擊、射擊 | 安全與戰術 |

- **任務先避、反射兜底**：任務走位照 [SPEC.md](SPEC.md) §7.1 保持「挑落腳點」距離；真正踏入危險才由反射接手，退到「算離開」距離再交回。
- **事件只當規劃資訊**：反射執行時動作工具一律回 `BUSY`，因此 `health_low` 與 `danger_rising` 的 hint 只給 AI 做事後判斷，不叫它當下去吃或逃。

---

## 3. 元件、執行緒與分層

```mermaid
flowchart TD
    AI["AI 端(Claude Code / Codex)"] -->|"MCP Streamable HTTP(127.0.0.1 + Bearer token)"| McpServer
    subgraph Mod["BlockAgent 模組(客戶端 JVM)"]
        McpServer["McpServer"] --> ToolRegistry["ToolRegistry"] --> Tools["工具(game/tools)"] --> CTE["ClientThread"]
        CTE --> Obs["Observation"]
        CTE --> TaskRunner["TaskRunner(背景任務)"]
        Reflex["Reflexes(反射)"]
        Obs --> Core["導航 + 身體 + 共用規則"]
        TaskRunner --> Core
        Reflex --> Core
        Core --> RuleGuard["RuleGuard(最後防線 Mixin)"]
        RuleGuard --> MC["Minecraft 客戶端"]
    end
    MC --> Server["伺服器"]
```

### 執行緒

| 執行緒 | 做什麼 | 與別的執行緒怎麼交接 |
|---|---|---|
| Minecraft client thread | 遊戲狀態、尋路搜尋與每 tick 的決策 | — |
| MCP HTTP thread | 解析工具參數 | 操作遊戲狀態一律經 `ClientThread.call(...)` 轉到 client thread，逾時 5 秒 |

背景執行緒會讀的欄位怎麼寫，見 [DEV_RULES.md](DEV_RULES.md) §3。

### 每 tick 的順序(`Agent.onEndTick`)

1. `Control`：暫停、接手、工作階段。不是 `RUNNING` 或正在等重生時，只放開自己按著的鍵，以下都不做。
2. **感知**：開一份這個 tick 共用的世界快照；`Agent.observeWorld` 更新跨 tick 的觀測(§4.2)。
3. **決策**：`Reflexes`，然後 `TaskRunner`。兩者只提出「這個 tick 要按什麼、手上要拿什麼、要走去哪」。
4. **執行**：tick 結尾 `Body`、`Hands` 一次按下與收掉，導航換上最新的 `PathPolicy`。
5. `Observation` 產生事件，沒事做太久發閒置提醒。

伺服器的封包回來時，動作才得到結果(§4.5)，下一個 tick 的決策讀到它。

### 分層

```mermaid
flowchart TD
    Entry["進入點：BlockAgentMod、Agent、Hud、mixin"] --> Tools["game/tools：工具定義與開工編排"]
    Tools --> Mcp["mcp：HTTP 傳輸、工具註冊、參數結構"]
    Tools --> Behavior["行為：game/tasks、game/combat、game/reflex、game/build"]
    Behavior --> Step["game/step：步驟與時間"]
    Step --> Act["game/act：身體與帶結果的動作；game/nav：導航"]
    Act --> Root["game 根套件：Inv、Control、ChatGateway 等工具類別"]
    Root --> World["game/world：規矩、所有權、任務的宣告"]
    World --> Scan["game/scan：讀世界"]
    Scan --> Core["core：純邏輯、決策、知識表、結果與錯誤碼"]
    Mcp --> Core
```

- 只能往下引用；同層互不引用，共用的東西下放一層。任務的領域套件(`game/tasks/build`、`combat`、`entity`、`gather`、`move`、`station`)可以引用任務基底套件 `game/tasks`，領域之間不互相引用。
- `core` 不引用 Minecraft 的類別，全部以 JUnit 驗證。
- `mixin` 的 `*Accessor`、`*Invoker` 與 `Config` 是葉節點，任何層都可引用；其他 Mixin 只引用別人、不被引用。
- 層級表在 `LayeringTest`，新增套件要先登記；還沒消掉的回頭引用記在 `layering-baseline.json`，只能變少([DEV_RULES.md](DEV_RULES.md) §4)。

**兩個領域都要用的東西放哪裡**：純規則與數值放 `core`；讀世界的判斷放 `game/scan`；規矩放 `RuleGuard`；共用的流程寫成 `game/step` 的步驟或放 `game/tasks`；開工前的編排(檢查、建立任務、組回覆)放 `game/tools`。

**誰拿得到什麼**：`Agent` 把底座組成一份 `game/step/Kit`(身體、導航、守門員、紀錄、跨 tick 的觀測)交給任務、戰鬥與反射；任務排程、反射仲裁、工具、MCP 與畫面不在裡面，要用到的由建構子另外給。任務排程與反射仲裁互相要問的事寫在 `TaskLink`、`ReflexLink`。工具拿的是 `game/tools/ToolHost`(`Kit` 加任務排程、反射、配方、記憶與計畫)。`Agent.get()` 只在 Mixin 裡呼叫；Mixin 轉進來的靜態方法要知道「AI 是不是在控制」，由 Mixin 把 `Agent.aiInControl()` 當參數傳入。

---

## 4. 什麼事在哪裡做

每個主題只有下面這一處。要用就去問它，不抄一份自己改；要改行為就改那裡。新增一種情況是在表上加一列或補一條情境測試，不是在某個 `tick` 裡再插一個條件。標「測試守住」的寫法，違反時 `./gradlew test` 會失敗。

### 4.1 遊戲知識

種類固定的特性一種一列放在 `core` 的表，世界裡的實體與方塊由 `game/scan` 的轉接點對到表上。

| 知識 | 表 | 轉接點 |
|---|---|---|
| 怪：攻擊距離、遠程或近戰、盾擋不擋得住、傷害 | `core/entity/MobTable` | `Threats` |
| 作物：用什麼種、種在哪、怎麼算成熟、怎麼收、要不要補種 | `core/world/CropTable` | `Crops` |
| 會射或丟的物品與出手的彈道 | `core/combat/RangedTable` | `RangedItems` |
| 工作站與容器：對應哪些方塊、帶哪個物品去放 | `core/world/Station` | `Stations` |
| 危險方塊的類別 | `core/world/Hazards` | `HazardScan` |
| 食物安不安全 | `core/Survival` | `SurvivalScan` |
| 存箱時隨身保留哪些類別 | `core/items/StashPlan` | — |
| 打倒或剪下之後，哪些新出現的物品算這一下掉的 | `core/entity/Loot` | — |
| 挖掉一格方塊可能掉什麼、一定掉幾個(照原版方塊掉落表與手上的工具) | `core/items/BlockLoot` | `BlockDrops` |

- 要加一種特性就在表上加欄位或改那一列，附依據([DEV_RULES.md](DEV_RULES.md) §9)。任務、反射、戰鬥與工具不用 `instanceof` 或比對方塊、物品種類來判斷；只有讀當下狀態(膨脹、蓄力、施法)才直接問實體。
- 「箱子類」「熔爐類」這種集合用 `Station.sortedStorage()`、`Station.furnaces()`，不另抄一份方塊清單。
- 任務非帶不可的那一樣東西(釣竿、栓繩、剪刀、交易的金錠、終界之眼)在任務類別宣告成公開常數(`FishTask.ROD`、`HerdTask.LEAD`)，任務自己與工具的事前檢查都讀它。
- 還沒收進表的種類判斷由 `LegacyPrimitivesTest` 計數，只能變少。

### 4.2 感知

- **周圍的實體**：每 tick 的決策(反射、任務、戰鬥)用 `Sense.now(mc)`，共用一份 `WorldSnapshot`，同一 tick 只掃一次；守門員、Mixin 與不以玩家為中心的查詢用 `Sense.live(...)`。不直接呼叫 `level.getEntities`、`getEntitiesOfClass`、`entitiesForRendering`(測試守住)。
- **某隻實體算不算威脅、哪一類、離多遠、看不看得到**：`Sense.now(mc).threats(range)` 或 `sighting(e)`；最近打過自己的是誰用 `attacker()`。規則在 `Threats`，結果記在 `Sighting`，同一 tick 只算一次。任務、反射、戰鬥不自己呼叫 `Threats.isThreat`、`Threats.kind`。
- **跨 tick 的觀測**：`SwingWatch`(怪的揮手)、`BlazeWatch`(烈焰使者蓄力)、`BurnEdges`(龍息與會燒傷的邊緣)、`DangerZones`(尋路要繞開的怪)，由 `Agent.observeWorld` 在決策之前更新。
- **方塊**沒有共用的查詢入口，各處直接讀 `level.getBlockState`。
- **給 AI 的觀察摘要與事件**：`game/scan/Observation`。

### 4.3 規矩、所有權與任務的宣告

- **安全規矩**只在 `game/world/RuleGuard` 判斷，規則見 [SPEC.md](SPEC.md) §2。所有權帳本是 `core/OwnershipLedger`(存讀 `LedgerFile`，等伺服器確認 `OwnershipTracker`)，方塊算不算天然是 `core/world/BlockClassifier`。
- **任務對各處的要求**覆寫 `Task.declare()` 寫成一份 `game/world/TaskPolicy`：走路准不准挖放、核准破壞哪些方塊、不准放、正式建造格、要留在快捷列的東西、不當成威脅的對象、自己處理低血進食、被反射打斷就結束。宣告只組一次，會隨進度變的項目給判斷式或供給器(只在 client thread 被呼叫)。守門員、反射、Mixin 與 `Agent` 只讀 `TaskRunner.policy()`，不呼叫任務的方法。
- **任務標在世界上的格子**(不准拆、正要清、不准墊腳)與尋路可順手開採的方塊放進不可變的 `game/world/WorkSite`：資料有變動就整份換新。
- **任務要知道的世界事件**(自己挖放、伺服器改方塊、掉落物生成與撿起、愛心粒子、系統訊息、脫身反射結束)在建構子用 `events.when…` 訂閱(`game/world/WorldEvents`)。不在 `Task` 為某一種要求或事件加可覆寫的方法。
- **要留給之後的任務或工具的東西**(熔爐裡的批次、終界之眼的上一擲、沒拆完的鷹架)放 `game/world/Carryover`，不加在 `Agent` 或靜態欄位上。

### 4.4 身體：按鍵、手、視角

身體分三個通道：移動、視角、手(`core/body/Channel`)。各處每個 tick 說自己要什麼，tick 結尾一次執行，沒人要的自動放開，所以沒有人需要記「我按過什麼」。

- **移動鍵**(前後左右、跳、潛行、衝刺)用 `kit.body.press(...)`，每個要按的 tick 都說一次；同一 tick 改變主意用 `cancel`、`standStill`。不呼叫 `KeyMapping.setDown`(測試守住)。
- **使用鍵**(吃、喝、舉盾、拉弓)用 `kit.hands.startUsing(...)` 開始，之後每個還要用的 tick 呼叫 `keepUsing`；沒人續用時 tick 結尾自動收掉(拉著的弓取消、不射出去)，要放出去或用完用 `stopUsing`。吃一口食物用 `game/act/Bite`。
- **主手、副手、快捷列**用 `kit.hands`：要拿到手上用 `hold…`，預先備在快捷列用 `stage…`。擠掉哪一格由 `Hands` 一條規則決定(先用空格，再換一般物品、補給、工具，最後才動任務用 `hotbarKeep(...)` 宣告要留的)；反射、戰鬥與尋路開路換工具都走這一條。不呼叫 `Inventory.setSelectedSlot`，也不自己點背包格子。
- **視角**：需要對準的動作(舉盾、瞄準、射擊、放挖方塊、打怪)經 `Moves.lookAngles`、`lookAt`、`lookAtWithPitch`，它會先停下導航再轉頭。使用者用滑鼠轉視角時 `freeLook` 優先。
- **做到一半不能被打斷的動作**向 `kit.busy`(`game/act/Occupancy`)宣告佔用到何時；一口食物、舉盾預熱、容器點到一半(游標上拿著東西)由 `Hands` 自己宣告。態勢(§4.9)會等它做完才撤退或開吃，脫困也等；保命反射不看佔用。不在反射的觸發條件裡加「正在做某事就不觸發」的例外。
- **反射只拿它宣告的通道**：反射在 `Reflexes.Kind` 宣告要哪些(沒寫就是全部)，步驟用 `Step.uses()` 回答當下用到哪些(沒宣告就是全部，確定只用一部分的用 `Steps.using(...)`；導航接下來要挖、要放方塊時問 `Nav.handsFree`，那時手也算)。兩邊有重疊，任務才暫停；沒有重疊就並行(空著手走路時邊走邊吃)。反射拿著的通道記在 `core/body/Claims`，出口(`Hands`、`Body`、`Walks`、轉頭)在動作前問它，所以步驟不必自己查「現在有沒有反射」。
- **換人接手**(任務被暫停或結束、反射結束)一律呼叫 `Agent.handOver(mc, 通道)` 收掉交出的通道上按著的鍵與導航目標。使用者接手時 `Control` 經 `Body.surrender` 放開全部按鍵。

### 4.5 帶結果的動作

送出動作後憑什麼算完成、最多等幾個 tick，在 `game/act/Confirm` 一種一列(附依據)。要等確認的動作繼承 `game/act/Action`(檢查、送出、等確認、結果)，結果一律是 `core/result/Outcome`。

| 要做的事 | 用什麼 | 憑什麼算成 |
|---|---|---|
| 把背包裡的方塊放到一格 | `PlaceBlock` | `OwnershipTracker` 回報伺服器那一格與客戶端預測的相同 |
| 挖一格 | `BreakBlock` | 客戶端那一格換成別的方塊(預測) |
| 對方塊按右鍵 | `UseBlock` | 客戶端那一格變成呼叫端要的樣子(可能是預測)；`serverConfirmed()` 才等伺服器回報。柵欄門用 `serverConfirmed()` 等伺服器回報，`UseBlock` 與 `PlaceBlock` 失敗時都會記下確認時序 |
| 對實體按右鍵、用手上的物品 | `UseEntity`、`UseItem` | 呼叫端給的條件成立；`UseEntity` 沒給條件時客戶端接受這一下就算(`Confirm.ENTITY_ACCEPTED`) |
| 用物品而效果落在某一格(倒水) | `UseItemAt` | 伺服器回報那一格是要的樣子 |
| 開容器 | `OpenBlockMenu` | 畫面開了而且內容同步 |
| 近戰打實體 | `Attack` | 打活的東西時等伺服器的受傷封包(`AttackConfirm`)；准不准打先問 `RuleGuard.canAttack` |
| 丟投擲物、射上好弦的弩 | `Hands.useOnce` | — |
| 創造模式用 `/fill` 改方塊 | `Fill` | 伺服器逐格回報；送出與限速在 `FillCommands` |

表上標「預測」的結果只代表客戶端這一下做了，伺服器可能不接受。要拿它計數、回報或結案的呼叫端另外等伺服器：挖掉的格子用 `OwnershipTracker.confirmBlockUpdate` 或 `events.whenServerBlock` 等那一格的回送(`MineTask`、`HarvestTask`、`BuildTask` 的清場、`RemoveScaffold`、`ClearAreaTask`、`goto` 與 `make_path` 回報導航沿路挖放的 `PathChanges`)；回送的是挖之前的方塊時，`OwnershipTracker` 先等伺服器可能的延後挖再結算與通知(期限與依據在 `OwnershipTracker.DELAYED_DESTROY_SLACK_TICKS`)，呼叫端不自己再等。掉落物用撿起事件。容器裡的點擊同樣是客戶端先套用，伺服器接受時不回應：點完等 `Confirm.CLICK_ROUND_TRIP` 再照畫面與背包的實際內容結算(`SmeltTask`、`DepositTask`)，結果格清空(`Confirm.RESULT_TAKEN`)不能當成伺服器收下了。被反射打斷後回來時，客戶端世界裡的方塊也可能只是先前那一下的預測：放方塊交給 `PlaceBlock`(它會接回還沒回報的那一下)，不自己讀那一格就算放好。跨任務也一樣：自己挖掉、伺服器到現在還沒有結論的格子(還沒回，或回了原本的方塊、還在等延後挖)，`OwnershipTracker.breakUnanswered` 答得出來，客戶端看到的空氣不能當成拆掉了(藍圖的拆除與續建在預檢時把它列為阻擋，紀錄留著)。期限怎麼訂見 [SPEC.md](SPEC.md) §4 的伺服器延遲預算。

任務要從背包放一座工作站時用 `PlaceBlock.findSpot` 挑格子，放下去會不會把路堵住由 `core/world/Passage` 判斷(規則見 [SPEC.md](SPEC.md) §4)。
拿空桶瞄液體源頭(依序試幾個瞄點)只在 `BucketAim`，`farm` 舀水與 `use_item` 拿空桶共用。

任務不直接呼叫 `mc.gameMode`、`OwnershipTracker.confirmPlacement` 或 `FillCommands`。工具的 `place_block`、`use_block`、`use_item` 還是自己送出、自己等，由 `LegacyPrimitivesTest` 的「直接出手」計數。

### 4.6 步驟與任務

- **任務的流程**在 `Task.flow` 用 `game/step` 的步驟描述：`Steps.seq`、`loop`、`retry`、`until`、`during`，以及 `Wait`、`WalkTo`、`WalkToEntity`、`OpenMenu`、`MenuSettle`、`RemoveScaffold`。別的任務可以當成一步來跑(`Task.asStep`)。
- **走去撿掉落物**一律用 `game/tasks/Pickup`：站位由 `Goals.pickup` 挑，到了自己對正格子中央(有些格子只在中央附近撿得到，導航只看到了哪一格)，再等伺服器撿起(`Confirm.ITEM_PICKED_UP`)。
- **計時與重試**：某件事發生後過了多久用 `Since`，條件連續成立了幾個 tick 用 `Streak`，有限的重試次數用 `Attempts`。不自己寫階段列舉與 tick 計數欄位(測試守住階段列舉)。
- **被打斷怎麼接**：反射接手時任務放棄所有步驟、由 `Task.tidy` 收拾畫面，恢復後從第一步照當下的狀態重新走。所以做到哪裡記在任務的欄位上，每一步要先看「要的結果是不是已經成立」，或放在 `Steps.defer`、`Steps.loop` 裡重新產生。步驟自己數 tick，暫停時不前進。
- **收尾**：結束時要收的東西寫在步驟的 `release` 或 `Task.tidy`；任務沒有可覆寫的暫停與恢復(測試守住)。步驟全部做完後晚一個 tick 才回報結果並關畫面，讓最後送出的點擊先到伺服器。
- **排程向遊戲問的事**：`TaskRunner` 要知道的遊戲狀態(有沒有坐著載具、在哪個維度)與交還身體都經 `TaskWorld`，自己不呼叫 `Minecraft.getInstance()`。正式版本是 `TaskWorld.game`；不進遊戲的測試換成受控的版本(用法見 [DEV_RULES.md](DEV_RULES.md) §4)。

### 4.7 導航

- **走去哪裡**用 `core/nav/Goal` 描述(有遊戲座標時用 `game/nav/Goals` 建)，交給自己那一個 `game/nav/Walk`：反射、戰鬥用 `kit.walks.open()` 開一個，任務用 `walk()`。`to` 設目標，`toward` 設目標並節流重算，`active` 問自己設的目標還在不在走，`outcome` 取這一趟的結案結果(`NavOutcome`)，`halt` 放掉。別人設的目標問不到也停不掉。任務的步驟用 `WalkTo`(導航停下或回報失敗即結案)、`WalkToEntity`。
- **停下之後自己按鍵走位**的地方每個 tick 都再 `halt` 一次：導航當下那一步不能安全中斷時(人在半空、被擠動)會走完那一步才停。
- **走路時准不准挖、放、衝刺、摔多高**是 `core/nav/PathRules`，只能由任務在 `Task.declare()` 的 `path(...)` 宣告(供給器照任務當下的狀態算)；反射只有 `Reflexes.Kind.walksOnly`(自衛、撤退只用走的)。
- **算路時要避開什麼**是 `game/nav/PathPolicy`：`Agent.pathPolicy` 把走路的要求、禁墊腳格、可拆規則、避怪圈、灼傷邊緣與龍息雲合成一份不可變快照，導航每次出發前與每 tick 結尾自己換上最新的，任務與反射改了要求不用通知它。AI 沒在執行時它是 null，導航不介入。搜尋看的 `NavGrid.canPlace` 只回答規則(禁墊腳格)，那一格現在能不能直接放上去由 `ActionRules` 各動作看格子(同一步先挖掉再放的照樣准)；`NavWindow`、離線的合成地形與擷取地形同一個語意。
- **介面與實作**：導航介面是 `game/nav/Nav`(`kit.nav`)，狀態統一以 `Nav.state()` 回傳 `Nav.State(Activity, NavOutcome)`，墊腳方塊清單統一在 `Nav.SCAFFOLD_ITEMS`。不分是誰的 `Walks.release`、`Walks.any` 只給換人接手與停下一切的進入點用；其他地方不直接呼叫 `kit.nav.go`、`stop`。搜尋、動作規則與成本在 `core/nav`，不引用 Minecraft；格子分類(`CellClassifier`)、每次搜尋的視窗(`NavWindow`)、執行器(`OwnNav` 與各動作的驅動)、失敗傾印(`NavTrace`)在 `game/nav`。尋路必守的限制見 [SPEC.md](SPEC.md) §1。
  - 站位算在哪一格只有一個定義：`Cell.lowFloor`(半磚、地毯這類低地板，站位是它自己那一格)與 `Cell.floorBelowFeet`(其餘可站的方塊，站位是它上面那一格)。`ActionRules.standSurfaceY`、`OwnNav.feet`、`NavWindow.isLowFloor` 與驅動用的 `NavWindow.liveStandSurfaceY` 都照它，不另寫高度門檻。`goto` 判定抵達也用 `Nav.feet()`，不用 `player.blockPosition()`(土徑、耕地上兩者差一格高度)。
  - 到了沒有問 `ActionRules.reaches`：站在低地板上時，目標寫的是低地板那格或它上面那格都算。
  - 成本與估計值的常數在 `NavCosts`，搜尋預算與繞路上限在 `SearchConfig`，各動作的逾時與類別在 `MoveKind`。
  - 算路的入口是 `RouteSearch`，`OwnNav` 與傾印重播(`SearchDump.Snapshot.replay`)都走它。目標是開路的直線(`Goal.Road`)時不搜尋，交給 `RoadPlanner` 沿直線一次排完(見下面開路那一條)；其他目標的搜尋只有一個：`Pathfinder` 的正向 A*，走、挖、放在同一次搜尋裡照成本決定，沒有「先找不挖的路、找不到才挖」的順序。`RouteSearch` 只在它之後加上先安全靠近與回程確認，額度的常數寫在 `RouteSearch`。`Pathfinder.find` 只做正向搜尋，留給離線對照。
  - 搜尋展開每個節點時，看的是原始世界疊上走到它的這條路自己挖放過的方塊(`OverlayGrid`，只疊離它兩欄內的，`Pathfinder.OVERLAY_REACH`)：後面的步驟站得上前面挖開、墊好的格子(例如挖進一格後在那格原地墊高往上)，也不會站上前面挖掉的地板，和採用前重查(`PathValidator`)看的是同一個世界。去重只看位置，同一格只留走到那裡最便宜的那條路的世界。開路排路時疊上這條路最近幾步的挖放(`RoadPlanner` 的 `OVERLAY_STEPS`)。
  - 規則或驅動不准開闢新通道時，搜尋只用既有通道與局部修整，並受繞路上限(`SearchConfig.withDetourCap`)限制；`SearchResult.phase` 這時是 1，准許開闢新通道時是 2。
  - 挖一格的固定代價照位置算，由地形回答(`NavGrid.breakPenaltyTicks`，遊戲裡是 `NavWindow`)：自己墊腳的方塊最便宜，一般方塊其次，周圍 26 格內有受保護的方塊(守門員不准尋路拆的非空氣方塊)更貴，六面直接貼著的最貴；四個常數與依據在 `NavCosts`。開路自己走過的路面是例外：一樣不准拆，但不讓旁邊的格子加價(任務標的 `WorkSite.ownRoad`，`PathPolicy.BreakRule.ownRoad` 回答)，中途停下來插火把或重排後，第一步才不會為了離腳下的地板遠一點先往上挖一格。這只在別處要挖的格數一樣時讓開，只有那裡能過時照挖。
  - 支撐保護：挖掉後會讓受保護的方塊失去支撐(火把、告示牌、門、地毯這類靠鄰格才留得住的方塊，或上方會掉落的方塊)的那一格不挖。判斷用原版的 `canSurvive`，寫在 `SupportCheck` 與 `NavWindow.holdsUpProtected`；搜尋時(`NavWindow.canBreak`)與動手前、挖掘途中(`DigDrivers.checkBreakAllowed`)都查同一個函式。
  - 反射與戰鬥的小預算(`SearchConfig.forReflex`)只做正向搜尋，用完先走一段、不檢查回程。先安全靠近由走路的一方用 `PathRules.approach` 開啟(只有 `GotoTask`)；開啟後，預算用完時先走的那一段與走向未載入邊界的那一段都要確認回得來才走；預算用完先走的那一段停在待得住的地方(地上、梯子上或一格深的淺水，`Pathfinder.Session.canWaitAt`)，不停在深水裡。驗證回程的節點額度一趟共用，由 `OwnNav` 經 `SearchConfig.returnNodeBudget` 傳進每次搜尋並扣掉用過的。
  - 無路的結論分三種：缺驅動(`MISSING_DRIVER`)、缺材料(`MISSING_MATERIALS`)、兩者都不是(`NO_PATH`)。分辨前兩種的診斷搜尋沒查完時回報 `NO_PATH` 並帶 `SearchResult.undiagnosed`，失敗訊息與 `nav_search` 紀錄都會寫出來。`nav_search` 的 `wait` 是那次搜尋算了幾個 tick。路線要挖放時 `nav_search` 另帶 `plan`(每個要挖放的步驟與格子)，每做完一步有挖放的動作再記一筆 `nav_step`(天然方塊也記，`ticks` 是那一步花了幾個 tick)。人記著站在地上、腳下卻沒有站得住的格子時，搜尋從正下方站得住的那一格起算，並記一筆 `nav_start_unsupported`(當時的座標與落下速度)。走到一半重算時記一筆 `nav_replan`(原因與當時的位置，成功的那一趟也記)。一步逾時時另記一筆 `nav_step_timeout`(那一步的起訖、走了幾 tick、精確位置與速度、碰撞、在不在水裡與剩多少氣、按著哪些移動鍵、腳下與終點附近的方塊狀態)，而且逾時後還要重算的那幾次也把這一趟的逐 tick 軌跡傾印下來(`NavTrace`，每 tick 帶按著的移動鍵)。
  - 准許開闢新通道的搜尋先照下界版的估計值找一小段，沒找到才從起點重來，估計值換上兩樣：挖掘下界場(`DigField`：從目標反向算每一格到目標至少要挖掉多少方塊的成本，加在走路的下界上；照動工前的世界算，剩下的路要經過自己先前挖開的格子時會多算，其餘是下界；目標附近不挖就走得到一大片地方、或規則不准挖、開路時不用)，與施工估計(`ConstructionEstimate`，只估垂直方向的墊高與下挖，不是下界)，兩者都有時取大。重來之後有兩個佇列輪流展開、共用同一格的成本：一個照換上的估計值排，一個照下界版(走路的下界加挖掘下界場)排，每 3 個節點有 1 個從後者拿(`Pathfinder.LOWER_BOUND_TURN`)，施工估計估錯方向時預算不會全押在一邊。挖掘下界場分幾個 tick 建，運算量換成節點算進預算。施工估計找到的路不一定最便宜，所以再找一次：路上要挖時照下界(含挖掘下界場)只找比先找到的更便宜的路，只是往上墊時放大估計值找。倍數與節點數的常數在 `Pathfinder`，建場的常數在 `DigField`。
  - 開路(`PathRules.builds`，只有 `MakePathTask` 宣告)換一套要求，都在 `core/nav`：路線不搜尋，`RouteSearch` 遇到 `Goal.Road` 交給 `RoadPlanner`：水平固定在這次開路的起點到目的地的直線上(`RoadLine`，8 連通，一律從座標較小的一端畫，去程與回程是同一串欄)，每一步往前一欄，只決定每一欄的腳高與那一步怎麼施工(動態規劃，狀態是「第幾欄 × 腳高」，不繞路)；斜向的一步任何高度都排不出來時，改走兩步正向經過兩個轉角欄之一(`RoadPlanner.viaCorner`：兩個轉角都試，落到下一欄同一個高度的留便宜的，價錢一樣時留座標順序在前的(x 小的)；兩步合計上下不超過一格)，斜向只有要挖放的走法時，兩步都不挖不放的也一起比價(回程走在去程開好的轉角上)，人站在轉角上重排算在線上(`RoadLine.cornerBefore`)；腳高離斜線最多 `RoadPlanner.OFF_SLOPE_LIMIT` 格，價錢是那一步的時間加上離斜線的格數乘 `OFF_SLOPE_TICKS`；挖放只算時間，不加挖與放的固定代價(`NavCosts.breakPenalty`、`NavCosts.placeTicks`)，離受保護方塊近的差額照留；每一步做完都要只用走的回得去(`RoadPlanner.oneWay`：兩步內走不回起點、斜著上下一階把方塊補進自己的轉角，都排掉，記在停下原因的 `one_way`)；排完再看整條路開完的世界有沒有把原本走得通的通道切斷(`PassageGuard`：碰到動工前站位的改動格(放進腳或頭、挖掉地板)各自外擴水平與上下 2 格的聯集範圍裡，只看範圍邊上、一步走得出範圍的站位(人從外面走進走出的地方)：動工前只用走的在範圍內互相走得到、開完還站得住的，開完要仍互相走得到，繞路可以多用外擴 2 格的範圍；整塊在範圍裡、不通到外面的小平台或死胡同被切開不算；不分洞穴、礦道或誰挖的，施工中途暫時的坑不算)；切斷了就把夾在斷開兩塊之間的改動格列為不准動、重排(`RoadPlanner.PASSAGE_ROUNDS` 次為限，到限停在切斷之前，原因寫「會切斷既有通道」；重排不整條重排，展開讀不到新列為不准動格子的欄、狀態又和上一次一樣的，照上一次排的沿用，依據見 `RoadPlanner.Run`)，排到看不到的地方(載入範圍或下面的欄數上限)為止的計畫尾端碰得到下一段會改動的格子的切斷先不算、那幾步先不做，等下一段再判斷；被不准動的格子排掉的走法記在停下原因的 `cuts_passage`，最主要的一條是別的原因時附在後面；寫到切斷的那一條後面附上被切開的一對邊界站位與做到切開的改動(`PassageGuard.Apart`：夾在兩塊之間的改動格，只改那幾格切不開時加上附近少不了的改動)，遊戲測試核對停下原因用同一份 `Apart.holds` 在伺服器的世界上重新判斷)；下一欄任何高度都排不出步驟時排到擋住之前，停下原因(`SearchResult.phase1StopReason`)寫成 `blocked`(擋住的那一欄、停下那個高度往下一欄最主要的一條擋法：哪個走法被哪條規則在哪一格擋下、那一格是什麼方塊(`RoadPlanner.STOP_FORMAT`)，附註各種擋下的次數；明細只在排不下去時開著 `ActionRules.Rejections.detail` 重跑那一欄收集，平常不收集；一條規則只說一件事：挖不動、缺工具、不准挖接哪一種保護(`NavGrid.breakDenial`，遊戲端照 `RuleGuard.pathBreakDenial` 與挖了會讓受保護方塊掉下來的那一格)、挖開會流進哪一格的液體、要放的是什麼(路面、路邊、堵岩漿；那一格在一道流下來的岩漿裡或上面有岩漿流下來時，說出那一欄與岩漿的高度範圍，`ActionRules.lavaRun`)沒有地方貼或任務不准放、哪一格裡有什麼；方塊照 `NavGrid.describe`，遊戲端是註冊名稱與液體的狀態(`NavWindow.blockText`)；`MakePathTask` 給 AI 的回報只留原因(`RoadPlanner.stopReason`)，次數留在導航紀錄的 `p1_stop`)、`unloaded`(下一欄的可落高度還沒載入，走到再接著排)、`horizon`(一次最多往前排 `RoadPlanner.HORIZON` 欄，排滿了停在那裡，走到再接著排)、`too_steep`(目的地的高度差比剩下的水平距離大)或 `off_line`(人不在線上，也不在線的鄰格)；排滿或排到沒載入而停下的計畫只留前 `RoadPlanner.KEEP` 欄，後面幾欄只用來往前看(選留下這一段的高度時看得到後面的死路)，走到再接著排，不算失敗；留下的這一段單獨開完會切斷通道的(後面的步驟原本會接回去)截在切斷之前(`RoadPlanner.near`)；排路在遊戲主執行緒上同步算，欄數上限讓單次的時間不跟著視距變長(依據寫在常數，還剩的問題見[已知問題](KNOWN_ISSUES.md) R182)；路面的寬度看掉下去的後果(`ActionRules.withRoadSides`)：路上每一格的東南西北，掉下去會出事的(`ActionRules.dangerousEdge`：岩漿、火、傷人的方塊，或落差超過預設的安全摔落高度)一律補成實心，所以高空與岩漿上方是 3 格寬、矮的缺口 1 格寬，懸空的一段路一旦 3 格寬就維持到踩上實地(寬度在一段懸空的路裡最多變一次)；路的兩頭另外照同一條規則補成落腳處：周圍八格裡掉下去會出事的補成實心，不准放的(門框、傳送門、別人的方塊)、沒有地方貼的、料不夠的跳過，不因此不走那一步；終點是走到目的地的那一步補，起點是人還站在這次開路的起點時(`PathRules.padsStart`，`MakePathTask` 照人站在哪裡開關)第一步補；路面旁邊腳與頭那兩層的岩漿(落腳那一格周圍八格、補的路面上方與它四邊；人寬 0.6 格靠邊會伸進隔壁格，崖邊流下來的岩漿會流上新補的路面)同一步放實心方塊堵成路的一部分；落腳那一欄與周圍八欄頭上一路空著、幾格內有岩漿的(會流下來，`ActionRules.lavaFallsTo`)，那幾欄連同人的頭上在頭上一格封住；堵不了這一步就不走(`ActionRules.lavaToSeal`)；路不站在比整格矮的地板(靈魂沙這類)上、周圍八格同一層有岩漿塊的格子，斜著走的轉角腳下也不是岩漿塊(人寬 0.6 格，靠邊或斜走時原版把比較高、離中心近的岩漿塊當成踩著的方塊；`ActionRules.hotBesideLowFloor`、`hotCornerFloor`，goto 照危險倍數加價)；挖出來的階梯每一階頭上比剛好過得去多留一格、共 4 格高(`ActionRules.stairHeadroom`，goto 自己挖的不留)；往下鋪又要挖開身體那幾格的也一樣；斜著穿岩石時兩個轉角一起挖開沿對角線直走，平的與上下一階都可以(`ActionRules.tryDigDiagonal`，記成 `DIG_HORIZONTAL`、`DIG_ASCEND`、`DIG_DESCEND`，goto 自己挖仍照東南西北)，平的那一步落腳處腳下是空的(頭頂是岩石、底下懸空)就斜著平鋪，照同樣的挖法挖開再鋪(`ActionRules.tryPave`)；能放方塊的開路不用一格寬的 `BRIDGE`，腳下是岩漿、傷人的方塊或空的都用 `PAVE` 換成實心：平鋪與斜著平鋪，東南西北另外可以往下一階(空中沒有往上一階；斜著往下一階靠經過轉角的兩步正向；空中路得往上貼著斜線時排不出來，在離斜線超過上限的那一欄停下)；其他自己有放方塊的步驟(墊柱子、補缺口)遇到要補兩側的就不排；執行在 `game/nav/RoadDriver`：站在路上不蹲，先挖、再放這一步要放的方塊(`PAVE` 全部放好才走，其他步驟放得到的先放)，走過去之後把剩下的放完才讓出換路，人站上目的地時這一步還有沒放完的格子也不算到(`OwnNav.hasStepPlacementLeft`)；`MakePathTask` 每走到導航排過的一個落腳格就把腳下自家的尋路墊腳改記成正式方塊，並把那格地板交給尋路當作不准挖的格子(任務標的 `WorkSite` 的 `kept`，同時標成 `ownRoad`，挖旁邊不加價)，這次自己放下、不是走過的地板的方塊標成可以清掉的格子(`clearing`：3 格寬的路往下開一階，要挖開前一步補在前方的那一格，自己放的正式方塊尋路照規則不拆)；缺料不進價錢：排路當作填料夠用(`RoadPlanner.PLANNING_SCAFFOLD`)，採用路線前 `RoadFill` 照身上的量核對，不夠就截在要放方塊的那一串動作之前、停在站得穩的地方，以 `MISSING_MATERIALS` 回報這一段還缺幾個(只算留下的這一段)；挖開會流進水或岩漿的格子不挖(`ActionRules.floods`，goto 只擋岩漿)，只有 `PAVE` 換掉的落腳面例外：挖掉後同一步馬上放回填料，旁邊有岩漿也照換(上面有岩漿不挖，執行時 `DigDrivers.checkBreakAllowed` 照同一條規則重查)；人被反射或擊退推離直線時，`MakePathTask` 用一般的走路導航(和 goto 同一套規則)走回這條路開好的最後一欄再接著排；給了起點(續做)而人站在這條線的某一欄或經過的轉角上時，從站的地方接著排(路線的第一格是站的地方，回報的 `from` 仍是指定的起點，起點的落腳處不再補)，不在線上才先走到起點；沿路的照明用同套件的 `Torches`(插在哪、插不了的位置、伺服器確認)，不照欄數隔開：站到的落腳格白天也暗(`SpawnLight.exposure`)、而且這條線上沒有一支火把離它在照得夠亮的距離內(`SpawnLight.reach`，照這個維度的規則；曼哈頓距離)，就停下來插一支，走過的每一格都夠亮，同一條路反方向或再開一次不會再插；插的火把不算進回報的 `placed`(另報 `torches_placed`)；身上沒有火把不擋開路，記下沒照亮的落腳格(同一個距離內只記一處)、結案時回報。離線調這些數字用存下來的真實地形重放(`src/test` 的 `RoadReplay`、`NetherRoadReplayTest`、`FortressRoadReplayTest`、`ManyRoadsReplayTest`)。
  - 政策(`PathPolicy`)裡的危險只經 `NavWindow` 進搜尋：落腳格的成本倍數 `dangerOf`、龍息擋住的移動 `breathBlocked`、部分路徑能不能停 `partialStopAllowed`。走路途中由 `OwnNav.upcomingHazard` 每個 tick 用同一組函式重查前方路段。
  - 穿過自己點開的門後關門：`PassDoorDriver` 開門成功、而且點之前門是關著的，才經 `StepDriver.Context.openedDoor` 記給 `OwnNav`；`OwnNav` 每個 tick 照 `core/nav/DoorClosing` 決定關、等或忘掉(條件與理由在那裡)，關門用 `UseBlock` 等 `Confirm.DOOR_CLOSED`，不重試。記下的門同一趟重算或換目標都留著，換一趟、停下或結案時清掉；到達目的地時能關就先關再結案；任務比導航先判定到了時，`WalkTo` 經 `Walk.arrive` 交給導航這樣收尾、等它結案，不直接停下(停下會清掉記下的門)。要不要關由走路的一方在 `PathRules.closesDoors` 宣告，自己管門的任務關掉(`HerdTask` 全程，`LivestockTask` 在 `PenDoor.handling()`、`HarvestTask`/`FarmTask` 在 `FenceRoute.crossing()` 期間)。
  - 執行器驅動集中在 `OwnNav.defaultDrivers()`：移動與木門/柵欄門(`WalkDrivers`)、游泳與攀爬(`WaterClimbDrivers`)、只挖不放的挖掘(`DigDrivers`：`DIG_HORIZONTAL`、`DIG_DESCEND`、`DIG_DOWN`、`DIG_ASCEND`、`SHAVE_AND_STEP`)、放方塊(`PlaceDrivers`：`PILLAR_UP`、`STEP_PILLAR_TO_LEDGE`、`BRIDGE`、`FILL_GAP_AND_CROSS`、`PAVE`)、有開關的鐵門(`IronDoorDriver`：`PASS_IRON_DOOR`)。挖掘與放置分別透過 `BreakBlock`、`PlaceBlock` 在 `Moves.asNavAim` 下指定座標與面出手，不讀準星，等伺服器確認後才踏入；挖掘前與挖掘途中每個 tick 都共用 `DigDrivers.checkBreakAllowed` 重查即時保護規則、岩漿安全與支撐保護，並由 `DigDrivers` 同步重查落腳處與落差上限，條件失效立刻收手重算；碰了會受傷但挖得掉的方塊(岩漿塊、蜘蛛網、甜莓叢)照搜尋排的挖掉，挖開並確認清空後才踏入，岩漿不挖。非藍圖規劃格的墊腳透過 `PlaceBlock.asPathScaffold()` 標記，由 `OwnershipTracker` 記成尋路墊腳；開路放的是路的一部分，記成正式放置。墊腳用哪一種方塊照 `Nav.SCAFFOLD_ITEMS` 的順序(`PlaceDrivers.scaffoldToUse`)。`CellClassifier` 對需要對應工具才有掉落且徒手耗時超過 60 tick 的方塊，背包沒有對應工具時不視為可開挖；人被關住時例外：搜尋回報無路、而且不挖不放走得到的範圍很小(`WalkReach.enclosed`)，`OwnNav` 這一趟就放行徒手慢挖再搜一次。
  - 同一個任務接著換目標(追會動的對象)時，`OwnNav.go` 只在原搜尋目標仍朝著新目標時沿用還沒算完的搜尋，方向無關就立刻丟棄重搜；正在走的路線若算得比重設目標的間隔(`Walk.REPATH_TICKS`)慢、終點又還朝著新目標，也照走，走完再接著算。搜尋結果若對新目標沒有用就替新目標重搜，最多兩次(第二次是替最新的目標搜最後一次)；連那一次的結果也沒有用時不採用往錯方向走的路線，以 `PATH_INVALIDATED` 交還呼叫端。反射與戰鬥每次換目標都重算。

### 4.8 地形、生存與卡住

| 判斷 | 純邏輯 | 讀世界 | 規則 |
|---|---|---|---|
| 這格能不能站、碰不碰到危險、離危險夠不夠遠 | `core/world/Hazards` | `game/scan/HazardScan` | [SPEC.md](SPEC.md) §7.1 |
| 血多少要停手、回到多少才繼續、跑不跑得掉、吃什麼 | `core/Survival` | `game/scan/SurvivalScan` | [SPEC.md](SPEC.md) §7.2 |
| 卡住與無進展 | `core/StuckPolicy` | — | [SPEC.md](SPEC.md) §8 |
| 挑哪一把工具 | — | `game/Inv` | 指定條件時共用同一套搜尋；預設保護珍貴工具 |

戰鬥、龍戰和上岸各自決定單步方向與站位，用的是同一套地形危險規則。

從水裡回到站位只有 `game/step/ShoreExit` 一處，`goto` 的補救與脫困反射都用它：淺水沿水面走上乾地；深水把範圍內深水一步到得了的站位(`Hazards.foothold`：乾地或淺水)交給導航游過去，游法、換氣照導航與溺水反射既有的規則。上不了岸的原因由它交代(`ShoreExit.failure`)。

### 4.9 戰鬥與受威脅時的應對

純規則在 `core/combat`，讀世界與出手在 `game/combat`。主動狩獵(`hunt`)與自衛反射共用 `Combat`。

| 問題 | 出處 |
|---|---|
| 接下來何時會從誰那裡挨打、一個動作來不來得及 | `Incoming`(來襲時間表，每 tick 由 `CombatSensing.incoming` 建一次)與 `Busy`(各動作讓盾放下幾 tick、要留多少餘裕) |
| 該退、該打還是該吃 | `Posture` |
| 這個 tick 先做哪個動作 | `Tactics` |
| 現在該對付誰、何時換目標 | `Targeting` |
| 近戰這一下先擋、等、起跳還是砍 | `Strike` |
| 盾朝哪邊、舉放盾 | `ShieldFacing`、`game/combat/ShieldGuard` |
| 勝算、遠程怪怎麼打、站位代價、怎麼靠近 | `Odds`、`RangedStance`、`FootworkCost`、`Approach` |
| 彈道與瞄準 | `Ballistics`、`game/combat/Bow` |
| 龍戰 | `DragonPolicy`、`game/combat/DragonFight` |

- **來襲時間表**：決策要知道近戰怪何時打得到、箭何時到，一律問這個 tick 的 `Incoming`(`Combat.incoming()`)，不自己用距離與速度推。遠程攻擊由 `ShieldGuard` 登記，龍的衝撞與龍火球由 `DragonFight` 寫成同一種表；每一筆帶來向、盾擋不擋得住、閃不閃得開。一段時間內有沒有攻擊會到問 `Incoming.clearFor`、`rangedClearFor`、`meleeClearFor`；動作佔多久只在 `Busy` 具名，其他地方不另外寫 tick 數，也不對它的數字加減。評估「如果站到別的位置」才用 `Footwork.arriveTicks`。
- **態勢**：撤退、自衛、進食三個反射何時接手，由 `game/reflex/ThreatResponse` 每 tick 問一次 `Posture.of(...)`(退、打、恢復、沒事)；這三個反射只寫接手之後怎麼做。打起來之後留下來打、脫身還是已經甩掉是 `Posture.fighting`(自衛與主動狩獵差在 `Posture.Terms` 兩組參數)；撤退中繼續跑、停下來回血、交回任務還是改成打是 `Posture.retreating`。停手線與回來線之間的遲滯是 `Survival.resting`(戰鬥中找空檔吃也用它)。反射與戰鬥不自己寫進出門檻與「主動狩獵就怎樣」的分支；條件要改就改 `Posture` 並補 `PostureTest` 的情境。
- **動作的先後**：`Tactics.Move` 的宣告順序就是優先序。每個動作的條件是 `Tactics.allows(move, Situation)`；`Combat.Now` 只提供事實(看得到的在建立時整理一次，要搜尋的決定如站位、盾向、打法問到才算)與走到那一列才做的記帳(`reach`)。撤退(`RetreatReflex.Guarding`)與龍戰(`DragonFight.Now`)各自回答自己會的動作可不可以、怎麼做。新增一種情況是在表上加一列、在 `allows` 寫條件並補 `TacticsTest`，不在 `tick` 裡插提前返回，也不替排在前面的動作加例外。
- **動作之間共用的狀態**(跳劈起跳、衝刺蓄勢、戒備遠程、打不過)只經 `game/combat/FightState` 讀寫；一場戰鬥的統計在 `FightRecord`。
- **換目標**：每 tick 把附近每一隻怪整理成同一份評分資料(`Targeting.Rival`；評分來自 `CombatSensing.survey`，站位資訊由 `Combat.Now.rivals` 補上)，`Targeting.choose` 一次回傳要不要改打、改打誰、為什麼；還沒開打時挑第一個對象是同一份資料的 `mostUrgent`。要改條件就改那裡並補 `TargetingTest`，不另外掃一次怪。
- **閃箭、舉盾、躲爆的做法各只有一份**：`Dodge.step`、`ShieldGuard.hold`、`Combat.avoidBlast`，戰鬥與撤退都呼叫它們。

### 4.10 反射

- 每種反射是一個 `game/reflex/Reflex` 實作(觸發、開始、每 tick 的動作、結束)；每 tick 固定執行的監看是 `Watch`。判斷的純邏輯在 `core/reflex`。
- 優先序、時限、任務的暫停與恢復、事件在 `game/reflex/Reflexes`；名稱、觸發與結束條件見 [SPEC.md](SPEC.md) §8。
- 反射結束時必須已在「算離開」距離外。結束時要交代的事(任務怎麼辦、是不是逃開的)寫在 `Ending`；它拿的通道上的導航、按鍵與手由 `Reflexes` 收掉。

### 4.11 工具

- 一個工具是一份 `ToolDef`：在所屬領域的檔案(`ObserveTools`、`ActionTools`、`WorldTools`、`EntityTools`、`StationTools`)加一個回傳 `ToolDef` 的方法並列進 `defs`，順序就是給 AI 看的順序。會開始背景任務的用 `ToolDef.task`，`replace` 與 `wait_sec` 兩個參數由它補上。
- 工具要用的東西從 `ToolHost` 拿，不引用 `Agent`。
- 工具的名稱、說明與參數以 `tools-snapshot.json` 為準(`ToolsSnapshotTest` 比對)，錯誤碼以 `core/result/ErrorCode` 為準。

### 4.12 附表：各任務憑什麼算成

`game/tasks` 每個任務拿什麼當成功依據、被反射接手後回來怎麼接、伺服器沒在期限內回答時怎麼算，對照 [SPEC.md](SPEC.md) §4 的伺服器延遲預算。「—」表示沒有另外的情況：被接手照 §4.6 從第一步重看當下狀態，讀到的是伺服器同步來的東西，或這一步本來就不必等伺服器。取消時每個任務都一樣：不再出手，照當下算到的回報，還在等的那一下不結算。編號是[已知問題](KNOWN_ISSUES.md)裡還沒修的缺陷，修好時一併改這一列。

| 任務 | 成功依據 | 被接手後怎樣 | 沒等到確認時怎樣 | 編號 |
|---|---|---|---|---|
| `Task`(基底) | 最後一步做完後晚 1 tick 回報並關畫面 | 放棄所有步驟，`tidy` 收畫面，恢復後從第一步重看 | 晚的那 1 tick 不夠一個來回，之後到的更正被丟掉 | R150、R157 |
| `StationTask`(箱子、睡覺) | 箱子：點完當下畫面裡的內容(預測)；睡覺：伺服器同步的躺下 | — | 被彈回的點擊仍回報搬了 | R157 |
| `EntityTask`(基底) | `use()` 沒給條件時是 `Confirm.ENTITY_ACCEPTED`(客戶端接受) | 由子類別決定 | 見 `UseEntityTask` | R136、R159 |
| `BreakTask` | 自己挖掉後 `confirmBlockUpdate` 回送那一格換掉了才算；回送的還是原本的方塊以伺服器放回失敗 | 接著等還沒回送的那一下；沒挖過、回來那一格已經空了就照空了算 | 到期以 `TIMEOUT` 回報沒確認 | — |
| `BuildTask` | 放置：`BlueprintPlacer`、`DoorPlacer` 用 `PlaceBlock`；清場、拆舊設計、拆鷹架：`confirmBlockUpdate` 回送那一格換掉了才算(放回的記 `not_cleared`、`scaffold_left`)；有格子沒清掉不執行完成後的動作 | 放置：讀客戶端那一格對了就算放好；清場、拆鷹架：接著等還沒回送的那一下 | 放置等滿期限照預測算；清場、拆鷹架到期記成沒清掉(`unconfirmed`) | R153、R154 |
| `ClearAreaTask` | `events.whenServerBlock` 等那一格的伺服器回送 | — | 100 tick 沒回送就記成 `unreachable` | R150 |
| `CommandBlockTask` | `Fill` 伺服器逐格回報 | — | — | — |
| `CommandBuildTask` | `Fill` 伺服器逐格回報；門用 `DoorPlacer` | 門同 `BuildTask` | — | R154 |
| `LightAreaTask` | `PlaceBlock` 放火把 | 回來讀送出那一格的亮度就算(預測的火把也算亮) | 照 `PlaceBlock` | R154 |
| `PlaceTask` | `PlaceBlock` | 回來看到客戶端那一格對了就結案 | 等滿期限照預測算 | R153、R154 |
| `MakePathTask` | 挖放由導航做，`PathChanges.road` 等那一格的伺服器回送才計入 `dug`、`placed`(打滅火不算挖掉)；走到導航排過的新的一個落腳格才算進 `length`(3 格寬的路上腳下跨到兩側那幾格不算)；火把：`PlaceBlock` | 照當下的世界重排；反射接手期間的挖放不算；火把：送出後被接手，回來先接回那一下等伺服器回報(`PlaceBlock` 接回 `pendingPlacement`)再往前排 | 到結案還沒回送的不計入；火把照 `PlaceBlock` | — |
| `FarmTask` | 播種 `PlaceBlock`、鋤地 `UseBlock.serverConfirmed`、倒水 `UseItemAt`；清作物看預測 | 鋤地：回來看到預測的耕地就不等回答，提前播種；進出圍欄同 `PenDoor` | 鋤地期限到以 `untillable` 略過 | R154 |
| `FishTask` | 背包總數(伺服器同步) | — | — | — |
| `HarvestTask` | 挖：自己挖掉後 `confirmBlockUpdate` 回送那一格換掉了作物才算(放回的記 `server_refused`)；右鍵採：`UseBlock.serverConfirmed` | 挖：接著等還沒回送的那一下；右鍵採：回來看到退齡就算收到(客戶端不預測採甜莓)；進出圍欄同 `PenDoor` | 挖到期記成 `unconfirmed`、右鍵採到期記成 `not_picked`，都不算收成 | R154 |
| `MineTask` | 生存模式以背包實收目標物品(`collected/count`，涵蓋絲綢之觸與非絲綢之觸掉落)為完成條件，創造模式以破塊數計；預檢與途中依目前工具的預期掉落(`expectedDropItems`)檢查背包空間(`INVENTORY_FULL`)；採批次撿取，挑新目標前先算實收加上附近撿得起的與剛挖還沒出現的掉落物夠不夠，夠了先撿，試過沒撿到的在又挖過之後先再撿一次才挖新的；有實收進展時持續採集，連續 `DRY_BREAK_LIMIT` 格零實收或無目標且地上仍有目標掉落物時回 `PATH_BLOCKED`。預測挖掉先記，`events.whenServerBlock` 收到伺服器更新時結算(被拒扣回)；收尾拆鷹架用 `RemoveScaffold`(同 `BuildTask`，沒拆掉的交給 `Carryover` 並回報 `scaffold_left`) | — | 到期沒收到回送退回並計入 `unconfirmed`，以 `TIMEOUT` 結案；拆鷹架到期算沒拆掉 | — |
| `PlantTask` | `PlaceBlock` | 回來看到客戶端的作物或樹苗就算種下 | 照 `PlaceBlock` | R153、R154 |
| `DismountTask` | `getVehicle()`(伺服器同步) | — | — | — |
| `EatTask` | 手上的食物減少(客戶端)，再等 2 tick 讀效果 | — | 效果只等 2 tick | R150、R160 |
| `FollowTask` | 玩家位置，不改世界 | — | — | — |
| `GotoTask` | 玩家位置；導航沿路的挖放由 `PathChanges` 等那一格的伺服器回送才計入回報(`placed`、`dug`、`scaffold_left`)，被伺服器放回的不算 | 反射接手期間的挖放不算；滅火反射走路時順手打滅的火不暫停任務，也不算挖掉 | 到結案還沒回送的不計入 | — |
| `MountTask` | 伺服器的乘客封包 | — | — | — |
| `AnvilTask` | 取產物後等 `Confirm.CLICK_ROUND_TRIP`，照實際內容與鐵砧還在不在算 | — | — | — |
| `BrewTask` | 釀好：伺服器同步的釀造台；取瓶：預測 | — | 取瓶被彈回仍回報取走 | R157 |
| `CraftTask` | 狀態編號變了以後照背包 | 工作台取產物後被接手，照過期的背包再做 | — | R138、R158 |
| `DepositTask` | 點完等 `Confirm.CLICK_ROUND_TRIP`，照實際內容算 | 被打斷時漏算已送出的點擊 | — | R146、R150 |
| `EnchantTask` | 伺服器同步的物品與等級 | 按下選項後被接手，回來重新放料，回報失敗(其實已附魔) | — | R158 |
| `GrindstoneTask` | 預測的產物 | — | 被彈回也回報做好 | R157 |
| `LecternReadTask` | 等書的內容同步，不改世界 | — | — | — |
| `SmeltTask` | 點完等 `Confirm.CLICK_ROUND_TRIP`，照實際內容算 | 等伺服器時被接手，回來開不了爐 | — | R149 |
| `SmithingTask` | 結果格清空(`Confirm.RESULT_TAKEN`) | — | 被彈回也回報做好 | R157 |
| `StonecutTask` | 材料格清空 | — | 一批只切一個時，被彈回也回報切好 | R157 |
| `WriteBookTask` | 伺服器同步回來的書 | — | — | — |
| `WriteSignTask` | 伺服器同步回來的告示牌 | — | — | — |
| `BarterTask` | 金錠減少(客戶端不預測，`GOLD_TAKEN`)、撿起封包 | 金錠送出後、記數前被接手：那一顆不算進 `given`，回來多給一顆 | — | R158 |
| `HerdTask` | 伺服器同步的位置與拴繩 | 牽繩還沒同步就再按，把繩解開；關門同 `PenDoor` | — | R154、R158 |
| `LivestockTask` | 剪毛：`Confirm.ENTITY_ACCEPTED`；宰殺：血量；繁殖：愛心粒子 | 關門同 `PenDoor` | 剪毛被拒也算剪了 | R154、R159 |
| `TradeTask` | 點下交易當下就計數 | — | 被彈回也計數 | R160 |
| `UseEntityTask` | `Confirm.ENTITY_ACCEPTED` | — | 伺服器不理也回報完成 | R136、R159 |
| `CrystalTask` | 水晶實體移除、`PlaceBlock` | — | 扣血只等 5 tick | R150 |
| `DragonTask` | 伺服器同步的血量與階段 | — | — | — |
| `EndPortalTask` | 框架的 `HAS_EYE`(客戶端不預測放眼) | — | — | — |
| `EyeThrowTask` | 伺服器生成的終界之眼 | 回來可能再丟一顆 | — | R160 |
| `GatewayTask` | 冷卻(客戶端)加傳送(伺服器) | — | 冷卻的期限 | R150 |
| `HuntTask` | 伺服器同步的血量 | — | — | — |
| `NetherPortalTask` | 伺服器同步的傳送門方塊 | — | — | — |
| `ShootTask` | 伺服器生成的投射物 | — | — | — |

`PenDoor`(進出圍欄的任務共用)關門後被接手，回來看到客戶端預測的「已關」就往下做；伺服器沒關時門開著(R154)。
