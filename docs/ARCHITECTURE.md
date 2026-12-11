# BlockAgent 架構

> 本文件只定義**定位、角色分工、系統元件與判斷的唯一出處**。安全紅線、共用規則數值與系統契約見 [SPEC.md](SPEC.md)，玩法完整度見 [GAMEPLAY.md](GAMEPLAY.md)，開發護欄見 [DEV_RULES.md](DEV_RULES.md)，未結案問題與待辦見 [REVIEW.md](REVIEW.md)。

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
2. **同一種判斷只有一個出處**：所有子系統都問同一處，跨模組共用數值只寫在出處與 [SPEC.md](SPEC.md)(常數歸屬與原版依據見 [DEV_RULES.md](DEV_RULES.md) §9)。
3. **給 AI 的話只寫模組前提與它負責的事**：模組做不到的準備不建議，模組在做的事不叫 AI 重做；原版 Minecraft 玩法不教。

| 角色 | 負責 | 不負責 |
|---|---|---|
| **AI**(遊玩模型、規劃模型) | 事前與事後：目標、去哪裡、帶什麼、何時撤離該區或補給、失敗後換方法 | 當下幾秒內的保命動作 |
| **任務**(`hunt`、`goto`、`mine`…) | 把 AI 指定的一件事做完；走位時依共用規則避開危險 | 另訂危險距離或停手血量 |
| **反射** | 當下保命：離開危險、還手、跑不掉就打、低血時找空檔吃東西回血，**接手後做到底** | 決定之後要去哪裡(結束後交回任務或 AI) |
| **守門員**(`RuleGuard`) | 安全規矩：能不能挖、放、互動、攻擊、射擊 | 安全與戰術 |

- **任務先避、反射兜底**：任務走位照 [SPEC.md](SPEC.md) §7.1 保持「挑落腳點」距離；真正踏入危險才由反射接手，退到「算離開」距離再交回。
- **事件只當規劃資訊**：反射執行時動作工具一律回 `BUSY`，因此 `health_low` 與 `danger_rising` 的 hint 只給 AI 做事後判斷，不叫它當下去吃或逃。

---

## 3. 系統元件與執行緒

```mermaid
flowchart TD
    AI["AI 端(Claude Code / Codex)"] -->|"MCP Streamable HTTP(127.0.0.1 + Bearer token)"| McpServer
    subgraph Mod["BlockAgent 模組(客戶端 JVM)"]
        McpServer["McpServer"] --> ToolRegistry["ToolRegistry"] --> Tools["Tools"] --> CTE["ClientThread"]
        CTE --> Obs["Observation"]
        CTE --> TaskRunner["TaskRunner(背景任務)"]
        Reflex["Reflexes(反射)"]
        Obs --> Core["Baritone 尋路 + 原版輸入 + 共用規則(Hazards/Survival)"]
        TaskRunner --> Core
        Reflex --> Core
        Core --> RuleGuard["RuleGuard(最後防線 Mixin)"]
        RuleGuard --> MC["Minecraft 客戶端"]
    end
    MC --> Server["伺服器"]
```

- **三條執行緒**：Minecraft client thread(遊戲狀態與 tick)、MCP HTTP thread(解析參數並透過 `ClientThread` 轉交主執行緒，逾時 5 秒)、Baritone pathing background thread(只讀 `Nav.policy()` 這一份 `PathPolicy`，由 `Agent` 在 client thread 每 tick 與每次出發前合成後整份換掉)。
- **Client tick 順序**：`Control(暫停/接手/工作階段)` → `Reflexes` → `TaskRunner` → `EventQueue` 合併；非 `RUNNING` 時略過 `Control` 之後所有步驟。

---

## 4. 判斷的唯一出處

| 判斷 | 唯一出處 | 規則定義 |
|---|---|---|
| 安全規矩 | `game/world/RuleGuard`、`core/OwnershipLedger`、`core/world/BlockClassifier` | [SPEC.md](SPEC.md) §2 |
| 怪的種類與威脅分類 | `core/entity/MobTable`(種類固定的特性，一種一列)；讀實體的當下狀態 `game/scan/Threats` | `MobTable.java`、`Threats.java` |
| 作物怎麼種、怎麼收 | `core/world/CropTable`(種類固定的特性，一種一列)；讀方塊的年齡與對應到表 `game/scan/Crops` | `CropTable.java`、`Crops.java` |
| 會射或丟的物品(弓、弩、三叉戟、投擲物) | `core/combat/RangedTable`(種類與彈道，一種一列)；對應到表與讀弩有沒有上箭 `game/scan/RangedItems` | `RangedTable.java`、`RangedItems.java` |
| 工作站與存放容器是哪些方塊 | `core/world/Station`(一種一列，含熔爐種類與容器類別)；把世界裡的方塊對到表 `game/scan/Stations` | `Station.java`、`Stations.java` |
| 周圍有哪些實體 | `game/scan/Sense`(每 tick 的決策共用一份 `WorldSnapshot`；守門員與 Mixin 用 `Sense.live`) | `Sense.java` |
| 某隻實體對自己算不算威脅、哪一類、看不看得到 | `WorldSnapshot.threats`、`WorldSnapshot.sighting`(規則在 `Threats`，結果記在 `Sighting`，同一 tick 只算一次) | `Sighting.java` |
| 跨 tick 的觀測與尋路要繞開的範圍 | `game/scan` 的 `SwingWatch`、`BlazeWatch`、`BurnEdges`、`DangerZones`，由 `Agent.observeWorld` 在決策之前更新 | 各自的類別 |
| 戰鬥每 tick 先做哪個動作 | `core/combat/Tactics`(動作的優先序，一種一列；主動狩獵與自衛每個動作的條件是 `Tactics.allows`，`Combat.Now` 提供事實)；撤退在 `RetreatReflex.Guarding`、龍戰在 `DragonFight.Now` 回答各動作可不可以、怎麼做 | `Tactics.java` |
| 近戰這一下先擋、等、起跳還是砍 | `core/combat/Strike`(讀來襲時間表與武器冷卻) | `Strike.java` |
| 現在該對付誰、何時換目標 | `core/combat/Targeting`(威脅的優先度與排序；`choose` 對同一份評分資料一次決定換不換、換誰、為什麼) | `Targeting.java` |
| 勝算、遠程怪怎麼打、站位代價、怎麼靠近目標 | `core/combat` 的 `Odds`、`RangedStance`、`FootworkCost`、`Approach`；龍戰是 `DragonPolicy` | 各自的純邏輯 |
| 舉盾守備 | `game/combat/ShieldGuard`(登記遠程攻擊、舉放盾)；盾朝哪邊是 `core/combat/ShieldFacing`(讀時間表上的來向) | `ShieldGuard.java`、`ShieldFacing.java` |
| 閃箭、舉盾、躲爆怎麼做 | `Dodge.step`、`ShieldGuard.hold`、`Combat.avoidBlast`(戰鬥與撤退共用) | `Dodge.java`、`ShieldGuard.java`、`Combat.java` |
| 接下來何時會從誰那裡挨打、一個動作來不來得及 | `core/combat/Incoming`(來襲時間表與准入規則 `clearFor`)、`core/combat/Busy`(各動作讓盾放下幾 tick 與安全餘裕，唯一出處)；每 tick 由 `CombatSensing.incoming` 建一次，遠程攻擊由 `ShieldGuard` 登記；每一筆帶來向、盾擋不擋得住、閃不閃得開(久貼不揮手的怪由 `SwingWatch.silent` 標成擋不住)；龍的衝撞與龍火球由 `DragonFight` 寫成同一種表 | `Incoming.java`、`Busy.java` |
| 受威脅時該退、該打還是該吃 | `core/combat/Posture`(退、打、恢復、沒事；情境表在 `PostureTest`)：`of` 決定撤退、自衛、進食哪一個反射接手(`game/reflex/ThreatResponse` 每 tick 問一次)；`fighting` 決定打起來之後留下來打、脫身還是已經甩掉(自衛與主動狩獵是 `Posture.Terms` 兩組參數)；`retreating` 決定撤退中繼續跑、停下來回血、交回任務還是改成打 | `Posture.java`、`ThreatResponse.java` |
| 反射各自做什麼、誰先誰後 | 每種反射一個 `game/reflex/Reflex` 實作(觸發、開始、每 tick 的動作、結束；撤退、自衛、進食的觸發在 `ThreatResponse`)，每 tick 固定執行的監看是 `Watch`；優先序、時限、任務的暫停與恢復、事件在 `game/reflex/Reflexes`；判斷的純邏輯在 `core/reflex` | `Reflex.java`、`Reflexes.java` |
| 彈道與瞄準 | `core/combat/Ballistics`、`game/combat/Bow` | `Ballistics.java` |
| 挑工具 | `game/Inv` | 指定條件時共享同一套背包/快捷列搜尋；預設另按保護珍貴工具的規則挑選 |
| 地形與危險 | `core/world/Hazards`；讀世界 `game/scan/HazardScan` | [SPEC.md](SPEC.md) §7.1 |
| 生存決策 | `core/Survival`；讀世界 `game/scan/SurvivalScan` | [SPEC.md](SPEC.md) §7.2 |
| 卡住與無進展 | `core/StuckPolicy` | [SPEC.md](SPEC.md) §8 |
| 動作送出後憑什麼算完成、最多等多久 | `game/act/Confirm`(一種確認一列)；檢查、送出、等確認、結果四段在 `game/act/Action` | `Confirm.java` |
| 這一 tick 按哪些移動鍵 | `game/act/Body`(各處每 tick 提出，tick 結尾一次按下，沒人要的放開) | `Body.java` |
| 使用鍵由誰按著、做到一半能不能被打斷 | `game/act/Hands`(開始用之後每 tick 續用，沒人續用就在 tick 結尾收掉；換人接手時立刻收)；不可打斷的動作(一口食物、舉盾預熱、舉盾擋爆、容器點到一半)向 `game/act/Occupancy`(`kit.busy`)宣告佔用到何時，態勢會等它做完才撤退或開吃，脫困也等；吃一口食物是 `game/act/Bite` | `Hands.java`、`Occupancy.java`、`Bite.java` |
| 手上拿什麼、換上快捷列時擠掉哪一格 | `game/act/Hands`(先用空格，再換一般物品、補給、工具，最後才動任務在 `TaskPolicy.hotbarKeep` 宣告要留的) | `Hands.java` |
| 走到哪裡算到、怎麼叫導航走過去 | `core/nav/Goal`(目標型別與到達判定)；導航介面 `game/nav/Nav`(`kit.nav`)，用遊戲座標建目標 `game/nav/Goals`；Baritone 的實作與目標轉換只在 `game/nav/baritone` | `Goal.java`、`Nav.java` |
| 走路時准不准挖、放、衝刺，摔多高 | `core/nav/PathRules`：任務在 `TaskPolicy.path` 宣告，`Agent` 加上只用走的反射後交給導航 | `PathRules.java` |
| 執行中的任務對守門員、反射、導航與手上物品的要求 | `game/world/TaskPolicy`：任務覆寫 `Task.declare()` 宣告一次，各處只讀 `TaskRunner.policy()`；任務標在世界上的格子(不准拆、正要清、不准墊腳)與尋路可順手開採的方塊是不可變的 `game/world/WorkSite`，`Agent` 合成 `PathPolicy` 時帶上當下那一份 | `TaskPolicy.java`、`WorkSite.java` |
| 任務要知道的世界事件(自己挖放、伺服器改方塊、掉落物、系統訊息) | `game/world/WorldEvents`：任務在建構子訂閱，封包與 Mixin 經 `TaskRunner.events()` 通知 | `WorldEvents.java` |
| 算路時要避開什麼、哪些格子不能拆或墊腳 | `game/nav/PathPolicy`：`Agent.pathPolicy` 把要求、禁墊腳格、可拆規則、避怪圈、灼傷邊緣與龍息雲合成一份；導航每次出發前與每 tick 結尾自己換上最新的 | `PathPolicy.java` |
| 放下去的方塊算不算放成 | `game/act/PlaceBlock`：等 `OwnershipTracker` 回報伺服器那一格的方塊，與客戶端那一下預測的相同才算 | `PlaceBlock.java` |
| 創造模式的 `/fill` 由誰送、多快送、算不算成 | `game/act/FillCommands`(唯一送出 `/fill` 的地方，照伺服器會不會限速決定間隔，吃掉指令的回饋訊息)；一塊長方體改成功與否是 `game/act/Fill`(伺服器逐格回報才算) | `FillCommands.java`、`Fill.java` |
| 挖、按右鍵、用物品算不算成 | `game/act` 的 `BreakBlock`(那一格換成別的方塊)、`UseBlock`(那一格變成要的樣子)、`UseEntity`(呼叫端給的條件成立)、`UseItem`(呼叫端給的條件成立)、`UseItemAt`(伺服器回報那一格是要的樣子)；期限都在 `Confirm` | `Action.java` |
| 任務流程的計時、重試與被打斷後怎麼接 | `game/step`(`Steps`、`Wait`、`WalkTo`、`WalkToEntity`、`OpenMenu`、`MenuSettle`)；結果一律是 `core/result/Outcome` | `Step.java` |

純邏輯置於 `blockagent.core`(子套件 `combat/`、`world/`、`entity/`、`items/`、`portal/`)以 JUnit 驗證；讀世界集中於 `game/scan/`，帶結果的動作在 `game/act/`，導航在 `game/nav/`，可組合的步驟在 `game/step/`，任務與其他決策依領域分置於 `game/`(`tools/`、`build/`、`world/`、`combat/`、`reflex/`、`tasks/`)。`Agent` 把底座組成一份 `game/step/Kit` 交給任務、戰鬥與反射；工具拿的是 `game/tools/ToolHost`(`Kit` 加任務排程、反射、配方、記憶與計畫)，每個工具是一份 `ToolDef`。

---

## 5. 交接與給 AI 的指示

- **反射交接**：反射依固定優先序搶佔(見 [SPEC.md](SPEC.md) §8)；結束時必須已在「算離開」距離外，先停尋路再交回任務。移動鍵(前後左右、跳、潛行、衝刺)只由 `game/act/Body` 按：反射、任務、戰鬥每個 tick 說這一 tick 要按哪些，tick 結尾一次按下，沒人要的自動放開，所以各處不必記自己按過什麼；身體分成移動、視角、手三個通道(`core/body/Channel`)：反射接手時只拿它宣告的通道(目前只有進食只拿手)，任務當下那一步用到同一個通道才暫停，否則照常進行(空著手走路時邊走邊吃)；反射拿著的通道記在 `core/body/Claims`，任務之後才要用時在出口(`Hands`、`Body`、`Walks`、轉頭)被擋下並暫停到反射結束。換人接手時(任務被暫停或結束、反射結束)由 `Agent.handOver` 收掉交出的通道上按著的鍵與導航的目標。AI 開始或恢復時先放開使用者留下的移動鍵，使用者接手時由 `Control` 經 `Body.surrender` 放開全部按鍵。使用鍵由 `UseKey` 管(按下就開始使用物品，要按到用完)。主手、副手與快捷列只由 `game/act/Hands` 換：反射與戰鬥從背包拿東西時不擠掉被暫停任務宣告要留的工具與建材，尋路開路換工具、補墊腳方塊也走同一條規則。戰鬥、龍戰和上岸各自決定單步方向與站位，使用同一套地形危險規則。
- **被打斷的任務怎麼接**：任務(`Task.flow`)在反射接手時放棄所有步驟、由 `Task.tidy` 收拾畫面，恢復後從第一步照當下的狀態重新走；做到哪裡記在任務的欄位上，步驟自己數 tick，暫停時不前進。步驟全部做完後晚一個 tick 才回報結果並關畫面，讓最後送出的點擊先到伺服器。被打斷就不該接著做的任務(射擊)在 `Task.declare()` 寫 `endsWhenInterrupted`，反射一接手就以那個結果結束。
- **卡住與無進展**：由 `core/StuckPolicy` 統一判定「離目標未變近且無實質進展(挖、放、打中、撿取)，同時軌跡困在小範圍或原地繞圈/折返」；先由 `unstuck` 脫困，連續失敗即取消任務(門檻與次數見 [SPEC.md](SPEC.md) §8)。
- **導航的設定與視角**：任務走路時對導航的要求(能不能挖、放、衝刺，摔落上限，墊腳成本)在任務的宣告(`Task.declare()` 的 `path`)裡寫成 `core/nav/PathRules`；`Agent` 把執行中任務的要求與反射的 `Reflexes.Kind.walksOnly`(自衛、撤退只用走的)合成進 `PathPolicy`，`kit.nav`(`BaritoneNav`)每次出發前與每 tick 結尾自己換上最新的一份並套用成 Baritone 設定，任務與反射改了要求不用再通知導航；暫停或結束時回到不設限。導航的目標歸誰由 `game/nav/Walks` 記：每個反射、每場戰鬥、每個任務各拿一個 `Walk`，只管得到自己設的目標；任務被反射暫停、任務結束與反射結束時，`TaskRunner` 與 `Reflexes` 把導航和按鍵、手一起放掉。需要對準的動作(舉盾、瞄準、射擊、放/挖方塊、打怪)一律經 `Moves.lookAngles`/`lookAt`/`lookAtWithPitch` 先停下導航再轉頭；使用者滑鼠轉視角時維持 `freeLook` 優先。
- **指示一致性**：遊玩提示詞([prompts/how-to-play.md](../prompts/how-to-play.md))、規劃提示詞([prompts/planner.md](../prompts/planner.md))、工具說明(`Tools`)與事件 hint 四處口徑一致，規矩只用同一份措辭。
