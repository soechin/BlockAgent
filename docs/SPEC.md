# Minecraft AI 自主代理 — 技術規格(模組 + 啟動與權限)

> 2026-11-19
> 依據：`docs/REQUIREMENTS.md`(2026-11-19 版)
> 範圍：需求第 5 節(模組)與第 6.1 節(啟動與權限)。**6.2 節提示詞的內容不在本文件範圍**(內容在 `prompts/how-to-play.md`)，本文件只定義怎麼帶入(S11.3、S11.4)。
> 狀態：草稿，待審閱。審閱通過前不開始寫程式。
> 分工與共用規則：誰負責什麼、每種判斷的唯一出處和數值(危險距離、血量門檻、逃或打、吃什麼、卡住、交接)寫在 [ARCHITECTURE.md](ARCHITECTURE.md)。本文件各節引用它，不另寫一份數值；兩邊不一致時以 ARCHITECTURE.md 為準。

---

## 0. 文件說明

### 0.1 編號規則

- 每條規格編號為 `S<節>.<序號>`，例如 `S7.3`。
- 每條規格後面用方括號標出對應的需求，例如 `[M5.2]`、`[A1.2]`。一條規格可以對應多個需求。
- 驗收測試編號 `T<9.1 條號>`，例如 `T1` 對應 9.1 第 1 條。
- 附錄 A 是「需求 → 規格 → 測試」的完整對照表，驗收時用它查。

### 0.2 用詞

| 用詞 | 意思 |
|---|---|
| 模組 | 裝在使用者 Minecraft 客戶端的 Fabric mod(本專案的主體) |
| AI 端 | Claude Code 或 Codex 的互動視窗 |
| 工具 | 模組透過 MCP 提供給 AI 的 tool |
| 任務 | 需要多個 tick 才能完成、在背景執行的動作(S4.3) |
| 守門員(RuleGuard) | 執行第 5.5 節規矩的唯一元件(S7) |
| 工作階段(session) | 從使用者按鍵讓 AI 開始玩，到時間到、離開世界或斷線為止(S8.1) |
| 自己的 | 依 S7.4 所有權帳本判定屬於 AI 這個玩家的方塊、容器或物品 |

---

## 1. 平台與相依(已查證)

### 1.1 版本支援的查證結果

下列結果都查過官方來源或本機實際檔案，不是推測。

| 項目 | 結果 | 查證方式 |
|---|---|---|
| Minecraft Java 26.3 | 2026-09-15 正式發布，最低需求 Java 25 | Minecraft Wiki；本機已有 openjdk 25.0.5 |
| Fabric Loader | 支援 26.3，最新穩定版 **0.20.1** | `meta.fabricmc.net/v2/versions/loader/26.3`(標記 stable) |
| Fabric API | 最新 **0.166.2+26.3** | `maven.fabricmc.net` 的 maven-metadata.xml |
| 混淆 | 26.x 不再混淆，沒有 Yarn mappings，直接用 Mojang 原名 | `meta.fabricmc.net/v2/versions/yarn/26.3` 回傳空陣列；Fabric 官方 26.1 移植文件 |
| Baritone | 官方 cabaletta/baritone **v1.20.0(2026-09-23)**，release 說明寫 "For Minecraft 26.3. … Fabric is supported."；附有 `baritone-api-fabric-1.20.0.jar`、`baritone-standalone-fabric-1.20.0.jar` | GitHub Releases API；該 tag 的 `gradle.properties` 寫 `minecraft_version=26.3`、`java_version=25` |
| Baritone 授權 | LGPL-3.0 | 該 tag 的 `LICENSE` |

本文件引用的 Minecraft 類別與方法名稱，都已用 `javap` 對本機 Gradle 快取裡的 `minecraft-merged-deobf-26.3.jar` 確認存在。

### 1.2 相依與建置

- **S1.1** 目標版本鎖定為 Minecraft 26.3、Java 25、Fabric Loader ≥ 0.20.1、Fabric API 0.166.2+26.3。`fabric.mod.json` 宣告 `"minecraft": "26.3"`，不宣告範圍版本。(第 5 節所有需求的前提；對應需求 3.1 的遊戲版本)
- **S1.2** Gradle plugin 用 `net.fabricmc.fabric-loom`(不 remap 的版本)。Loom 和 Gradle 的版本以 fabricmc.net/develop 對 26.3 的建議為準。程式碼一律用 Mojang 原名。
- **S1.3** Baritone 以**獨立 jar** 的方式和本模組一起放進 `mods/`，不打包進本模組的 jar。用 `baritone-unoptimized-fabric-1.20.0.jar`：S1.5 的 Mixin 要掛在 Baritone 內部類別上，unoptimized 版保留原本的類別名稱(已確認裡面有 `baritone/pathing/movement/CalculationContext.class`)。本模組只用 `compileOnly` 依賴 `baritone-api-fabric-1.20.0.jar`。兩個 jar 的 SHA-1 已和官方 release 的 `checksums.txt` 比對一致。`fabric.mod.json` 的 `depends` 列出 `baritone`。
- **S1.4** 模組啟動時強制設定以下 Baritone 選項，並在工作階段期間每 20 tick 檢查一次，有被改動就改回去：[M2.4, M2.5, M4.3, M5.4]

  | 設定 | 值 | 原因 |
  |---|---|---|
  | `chatControl`, `chatControlAnyway`, `prefixControl` | `false` | 不讓任何聊天文字(包括 AI 發言、朋友發言)變成 Baritone 指令 |
  | `allowInventory` | `false` | 背包整理由本模組控制，避免 Baritone 繞過守門員搬物品 |
  | `buildIgnoreExisting` | `true` | 建造時不去拆已經存在的方塊 |
  | `breakCorrectBlockPenaltyMultiplier` | `1000000` | 建造時不挖掉已經蓋好的方塊。預設只是成本乘 10，路線不好走時還是會挖穿剛蓋的牆(T13(b) 實測發現) |
  | `blockBreakAdditionalPenalty` | `16.0` | 提高尋路破塊代價(預設 `2.0`，穿石牆只比走路貴約 5 格)；設 `16.0` 讓有路時優先沿礦道與門走，且低於預設放置代價(`20.0`)避免改搭空中橋 |
  | `allowParkour`, `allowParkourPlace` | `false` | 降低意外掉落或跳進危險地方的機率 |
  | `freeLook` | 平常 `false`；使用者 3 秒內用滑鼠轉過視角時 `true` | 平常鏡頭跟著 AI 的前進方向；使用者在看別的地方時，Baritone 只改移動方向、不轉鏡頭(S8.2a)。這個值每個 tick 由 `Control` 同步，不在 20 tick 的檢查裡 |
  | `chatDebug`, `desktopNotifications` | `false` | 不在聊天框或系統通知顯示除錯訊息 |
  | `useSwordToMine` | `false` | 不拿劍挖方塊，白白耗損耐久 |
  | `blocksToAvoid` | 平常 `[nether_portal]`；`portal(action=enter)` 期間清空 | Baritone 把傳送門方塊當空氣，一般走路會誤穿傳送門換到另一個維度(S4.2k)。由目前任務的 `crossesDimensions()` 決定，20 tick 的檢查也照這個判斷 |
  | `allowBreak`, `allowPlace` | 平常 `true`；清空區域(S4.8c)、建造時拆鷹架的期間 `false` | 由目前任務決定(`Task.adjustBaritone`)，20 tick 的檢查重設時也照任務的需要，不會在拆鷹架途中被改回 `true`；任務被反射暫停時照平常的設定 |

  - 啟動時確認 Baritone 的內部類別存在(`CalculationContext`、`BuilderProcess`、`ToolSet`)。找不到表示裝的是混淆版(`baritone-standalone-fabric`)，S1.5 的 Mixin 會靜默失效：記錄錯誤，並在進入世界時於聊天欄(只顯示在自己的畫面)用紅字提醒改裝 unoptimized 版(docs/REVIEW.md H10)。
  - 任務要改的 Baritone 設定(`exploreForBlocks`、`buildInLayers`、`layerOrder`、`maxFallHeightNoWater`、`allowBreak`、`allowPlace`)**只能透過 `Task.adjustBaritone` 宣告**，不直接改全域設定；由 `Bari` 一處套用「預設值 + 目前任務的宣告」，任務被反射暫停、結束或取消時自動改回預設，恢復時再套用(ARCHITECTURE §6，2026-11-30 改；`MineTask`、`NetherPortalTask`、`ClearAreaTask` 待改，REVIEW R48)。下面兩段的建造與拆鷹架設定也照這個方式宣告。

  另外，`build_*` 任務執行期間設 `buildInLayers=true`、`layerOrder=false`(一層一層由下往上蓋)，結束時改回來。不這樣做的話，屋頂可能比角落的柱子先蓋好，剩下的格子就放不進去了(2026-11-20 讓 Haiku 實際蓋房子時發現，T13(b) 重現)。

  創造模式拆鷹架(S4.5a)的期間設 `allowPlace=false`、`allowBreak=false`、`maxFallHeightNoWater=64`，拆完改回來。不關 `allowBreak` 的話，走去拆鷹架的路上會挖穿剛蓋好的牆；不放寬往下跳的高度，站在牆頂就下不去(T14(c) 實測發現)。

- **S1.5** Baritone 的路徑規劃另外掛兩個 Mixin，把守門員的判斷提早到規劃階段，讓路線一開始就避開別人的東西：`baritone.pathing.movement.CalculationContext#breakCostMultiplierAt` 和 `#costOfPlacingAt`。建造時 Baritone 用的是子類別 `BuilderProcess$BuilderCalculationContext`，它覆寫了 `breakCostMultiplierAt`、不會呼叫父類別，所以同一個 Mixin 也要掛在它上面。守門員判定不可破壞或不可放置時回傳 `ActionCosts.COST_INF`。另外尋路不貼著岩漿或火走(2026-11-29 試玩：沿岩漿瀑布旁邊走被燒傷、打怪時踩到地上的火)：碰到岩漿或火的落腳格(ARCHITECTURE §4.2：在裡面或周圍 8 格，前後左右和斜角，腳下、腳、頭三層；`Hazards.burnTouches`)，走到那裡的成本乘 10(`BurnEdges`，倍數照 `Hazards.pathCost`；Baritone 對上一條路線的格子打五折，乘 4 會被抵掉，主執行緒每 10 tick 掃玩家周圍 24 格、上下 6 格，經 `Avoidance` 套用)；旁邊有離岩漿遠一點的路就走那條，只有貼著才過得去時才貼著。Baritone 沒擋的碰到才傷人方塊也乘 10(`Hazards.pathContact`，2026-12-01 使用者同意)：凋零玫瑰、點著的營火的周圍 8 格(含斜角，腳、頭兩層)，仙人掌的前後左右；Baritone 1.20.0 本來就不穿過甜莓叢、細雪，不走進岩漿塊(`allowWalkOnMagmaBlocks` 預設 false)、仙人掌、火(javap `MovementHelper`)。只算那一格不夠：遊戲測試繞過一排凋零玫瑰的排尾時切角，腳在旁邊那格、身體擦進玫瑰那格就被凋零(`TaskGameTest -PtestCase=contact_path`)。龍息雲裡的落腳格(格子中央碰到雲)**不能走**(倍數 `COST_INF` = 10⁶；雲最多 30 秒就散，擋路時繞路或等)，不再只是乘 10(ARCHITECTURE §4.2，2026-11-30 改，2026-12-01 實作)。Baritone 先檢查動作成本是不是 `COST_INF` 再乘這個倍數(baritone 1.20.0 javap `AStarPathFinder.calculate0`)，所以有別的路一定走別的路；完全沒有別的路時仍可能算出穿過去的路線，由 `breath_avoid` 兜底。這只是「先避開」，真正擋下動作的是 S7.2 的最後防線。[M5.2, M5.4, M7.6]
- **S1.6** 本模組不使用任何需要伺服器端安裝的東西：不送自訂封包，也不需要朋友那邊裝東西。[限制條件 7]

---

## 2. 整體架構

模組、反射、任務、AI 的分工，以及每種判斷由哪一處負責，見 [ARCHITECTURE.md](ARCHITECTURE.md)。這一章只列元件與執行緒。

### 2.1 元件

```mermaid
flowchart TD
    AI["AI 端(Claude Code / Codex)"] -->|"MCP Streamable HTTP(127.0.0.1，Bearer token)"| McpServer

    subgraph Mod["模組(客戶端 JVM)"]
        McpServer["McpServer"] --> ToolRegistry["ToolRegistry"] --> Tools["每個工具"] --> CTE["ClientThreadExecutor"]
        CTE --> Obs["Observation(摘要)"]
        CTE --> TaskRunner["TaskRunner(背景任務)"]
        Reflex["Reflex(反射)"]

        Obs --> ActionLayer
        TaskRunner --> ActionLayer
        Reflex --> ActionLayer

        ActionLayer["ActionLayer(Baritone + 原版輸入)"] --> RuleGuard["RuleGuard(守門員，Mixin 掛在 MultiPlayerGameMode 等入口)"]
        RuleGuard --> MC["Minecraft 原版客戶端"]

        MC ~~~ Support["共用元件：OwnershipLedger · EventQueue · ChatGateway · Control/HUD · Memory · Log"]
    end

    MC --> Server["伺服器"]
```

| 元件 | 職責 |
|---|---|
| McpServer | MCP 協定、驗證、工具分派(S11.2) |
| ToolRegistry | 所有工具的名稱、JSON Schema、處理函式。**和 Minecraft 無關**，可以在 JUnit 裡用假的遊戲後端啟動(T8、T9 要用) |
| ClientThreadExecutor | 把工具呼叫交給 Minecraft client thread 執行，等待結果，逾時 5 秒 |
| Observation | 產生給 AI 的摘要(S3) |
| TaskRunner | 背景任務的生命週期(S4.3) |
| ActionLayer | 把命令轉成 Baritone process 或原版輸入。**現況不是單一一層**：直接按移動鍵的有 9 個檔案、叫 Baritone 尋路的有 15 個(REVIEW R48)；是否統一見 ARCHITECTURE §9 |
| RuleGuard | 規矩的唯一判斷點與最後防線(S7) |
| 地形與危險 | 這格能不能站、危不危險、離多遠才算安全或離開的唯一判斷點(ARCHITECTURE §4；`core/Hazards`，讀世界 `game/HazardScan`) |
| 生存決策 | 停手線、回來線、逃或打、吃什麼的唯一判斷點(ARCHITECTURE §5；`core/Survival`，讀世界 `game/SurvivalScan`) |
| OwnershipLedger | 記錄哪些方塊、容器、物品是自己的(S7.4) |
| Reflex | 反射(S9) |
| EventQueue | 通知 AI 的事件佇列與合併(S5) |
| ChatGateway | 收聊天(S3.5)、發言(S6) |
| Control/HUD | 暫停鍵、畫面狀態、工作階段(S8) |
| Memory | 依世界分開的記憶(S4.6) |
| ActionLog | JSONL 紀錄(S9.5) |

### 2.2 執行緒模型

- **S2.1** 所有讀寫遊戲狀態的程式都在 Minecraft client thread 上執行。MCP 的 HTTP 執行緒只負責解析、驗證、排隊，然後等待 client thread 的結果。[M6.1 的反應時間前提]
- **S2.2** TaskRunner、Reflex、守門員在 `ClientTickEvents.END_CLIENT_TICK` 推進。每個 tick 的處理順序固定：Control(暫停、接手、工作階段)→ Reflex → TaskRunner → EventQueue 合併。暫停時 Control 之後的步驟全部略過。[M6.1, M7.10]

### 2.3 兩個 AI 使用同一組工具

- **S2.3** 模組只有一個 MCP 端點和一組工具。Claude Code 和 Codex 看到的工具名稱、說明、參數 schema 都由同一個 ToolRegistry 產生，模組不判斷連進來的是哪一個 AI。[A1.1]
- **S2.3a** 工具說明和參數 schema 是精簡英文(S3.0)。數值範圍、預設值和固定選項寫成標準 JSON Schema 的 `minimum`、`maximum`、`default`、`enum`，讓模型產生參數時就避開越界；名稱已經說明一切的參數不寫 `description`。各背景任務共用的 `replace`、`wait_sec` 只在 `instructions` 說明一次。每個工具帶 MCP Tool Annotations：觀察工具 `readOnlyHint=true`；動作工具另外標 `destructiveHint`(可能挖掉、拆掉、打死或丟掉東西，例如 `break_block`、`mine`、`clear_area`、`build_house`、`build_blueprint`、`attack`、`hunt`、`drop`、`use_item`)和 `idempotentHint`(重複呼叫結果一樣，例如 `equip`、`set_status`、`set_reflex`、`stop`)；`openWorldHint` 只有 `say`(對真人說話)是 `true`。
- **S2.3b** `initialize` 的 `instructions` 說明回應格式(S3.0)、共用參數，以及並發規則：觀察工具可以平行呼叫；背景任務一次只有一個，動作工具不要平行呼叫，否則後到的會得到 `BUSY`。

---

## 3. 交給 AI 的資訊 [M1.1–M1.7]

### 3.0 MCP 文字協定(Compact KV，LLM-first)

使用者決定(2026-11-23，`docs/REVIEW.md`「建議處理方案與落地路線」)：**人類介面維持繁體中文**(HUD、遊戲內 `[AI]` 發言、CLI 提示、朋友聊天原文)，**只給模型讀的 MCP 通訊層改成精簡英文**：`initialize` 的 `instructions`、`tools/list` 的說明與 schema、`tools/call` 的回應、錯誤和事件。英文跟 Minecraft 的 id 對齊，模型不用在中英之間轉換，同樣的資訊也比較短。不做 tokenizer 量測，方向對就好；可以用 `tools-snapshot.json` 的位元組數前後對照當參考。

- **S3.0a 行與鍵值**：回應是幾行純文字。一行由空白分隔的 `key=value` 組成，鍵名用小寫 `snake_case` 英文。值裡有空白、`"`、`|`、`=` 或是空字串時，用 JSON 字串的寫法加雙引號(`"..."`，裡面的 `"`、`\`、換行跳脫)；其他值不加引號，中文也一樣。玩家寫的文字(聊天、玩家名稱以外的告示牌內容、記憶的值、HUD 文字)一律加引號，保持原文。
- **S3.0b 固定寫法**：
  | 東西 | 寫法 | 例子 |
  |---|---|---|
  | 座標 | `x,y,z`，整數、沒有空白，可以直接貼回 `from`/`to` 參數 | `pos=10,64,-3` |
  | 區域 | `from=` 和 `to=`，包含兩端 | `from=0,64,0 to=8,64,8` |
  | 方塊、物品、生物 id | 省略 `minecraft:`，其他命名空間保留 | `oak_log`、`create:wrench` |
  | 方塊狀態 | 原版寫法 | `oak_stairs[facing=north]` |
  | 數量清單 | `id:數量`，逗號分隔；沒有東西寫 `none` | `inv=oak_log:12,cobblestone:30` |
  | 一件物品 | `id`，數量大於 1 加 `:數量`，有耐久、附魔、藥水等再加 `[k=v;k=v]`，多個值用 `+` 串 | `iron_pickaxe[dur=200/250;ench=efficiency:3+unbreaking:2]` |
  | 比值 | `目前/上限` | `hp=18/20` |
  | 方向 | 八方位 `N NE E SE S SW W NW`，距離 1 格內寫 `here`；`dist=` 是四捨五入的直線格數；高低差超過 2 格才加 `dy=+N`/`dy=-N` | `dir=NE dist=12 dy=+5` |
  | 所有權 | 固定三個值：`own`(自己放的)、`other`(別人的人造方塊，含自然生成的建築)、`nat`(天然) | `owner=nat` |
  | 布林 | `true`/`false` | `flying=true` |
- **S3.0c 動作結果**：成功的第一行以 `OK` 開頭，後面接動詞和鍵值，例如 `OK equipped item=shield slot=offhand`。背景任務開始時是 `OK started task=<name> ...`(後面接事前檢查的鍵值，S4.4)；一開始就結束時是 `OK done task=<name> ... hp=20/20 food=18/20 pos=10,64,-3 time=day`(S4.3)。觀察工具不加 `OK`，直接回傳內容。
- **S3.0d 錯誤**：一律一行：
  ```
  ERR <CODE> <key=value ...> | <short reason> | hint=<next action>
  ```
  `CODE` 是 S3.6 的錯誤碼；鍵值放可以直接拿來用的資料(例如 `missing=cobblestone:3`、`pos=10,64,-3`)，沒有就省略；`reason` 是一句短英文；`hint` 寫下一步可以怎麼做，沒有可說的就省略整段。同一個錯誤碼常用的下一步(例如 `BUSY` 的「`stop`，或加 `replace=true`」)由 `ErrorCode` 統一提供，工具有更具體的建議時覆蓋它。模組內部也用同一組 `code`、`reason`、`hint`(`ToolResult`)，測試斷言看錯誤碼和固定鍵，不看句子。
- **S3.0e 事件**：工具回應後面附上的事件、`wait_events` 等到的事件，都在 `[EVENTS]` 這一行之後，一則一行：
  ```
  [EVENTS]
  [URGENT] user_paused: all actions stopped | hint=call wait_events until user_resumed
  [PROMPT] task_done: task=mine mined=8/8 hp=20/20 food=17/20 pos=12,40,-7 time=day dusk_in=90s
  [BATCH] chat(2): Ming="好餓"; Amy="哈哈"
  [WARN] events_dropped: n=3
  ```
  每行帶出等級(`URGENT`、`PROMPT`、`BATCH`，S5.2)和事件型別(`Event.type()`)，AI 依型別分支。合併類(`BATCH`)同組有好幾則時寫成 `<組名>(<則數>): 內容; 內容`，只有一則時就是 `<組名>: 內容`。佇列滿了丟掉舊事件時多一行 `[WARN] events_dropped: n=<則數>`。
- **S3.0f** 以上格式由 `blockagent.mcp.Kv`(鍵值與引號)、`ToolResult`(`OK`/`ERR`)和 `EventQueue.render`(事件)產生，各工具不自己拼格式。

### 3.1 共同格式

- **S3.1** 觀察工具回傳精簡文字(S3.0)，不回傳原始 NBT、區塊資料或完整實體清單。一般摘要的預設上限為 1,500 字元，超過時最後一行寫 `truncated=true | hint=...`。`inspect_area` 的逐格回應以起始索引 `offset` 分頁，每頁最多 32 格。[M1.7]
- **S3.2** 座標、方向、所有權照 S3.0b。時間寫成 `time=day|dusk|night|dawn`，切點對齊原版：`day` 是 0–11999 和 23460–23999(23460 起晴天不死系會自燃)、`dusk` 是 12000–13187(晴天 12542 起能睡)、`night` 是 13188–22799(地表開始生怪)、`dawn` 是 22800–23459。後面接到下一個切點的倒數：白天 `dusk_in`、黃昏 `night_in`、晚上和黎明 `day_in`，2 分鐘以上四捨五入到分鐘(`5min`)，以下寫秒數(`50s`)。最後是 `weather=clear|rain|thunder`。[M1.7]
- **S3.3** 一般工具的回應最後都附上「未讀事件摘要」(S5.4，`[EVENTS]` 區塊，S3.0e)，讓 AI 不用另外查詢。[M3.1]

### 3.2 觀察工具

| 工具 | 內容 | 需求 |
|---|---|---|
| `get_self` | 位置、所在維度、傳送門冷卻剩餘 tick(`portal_cooldown`，冷卻中需先停在門外)、生態域、面朝方向(`face=`，八方位)；遊戲模式(創造模式另外提醒「挖掉的方塊不會掉落，要材料用 creative_take」，飛行中也會標出)；血量、飢餓度、飽和度、氧氣；經驗等級；狀態效果(`effects=poison:1:12s,...`，等級和剩餘秒數)；手上和副手物品、盔甲(耐久、附魔、藥水內容、書名、自訂名稱，S3.0b 的物品寫法)；背包(同種物品合併計數，標出可吃、可當燃料的物品；附魔書、藥水這類同 id 也不同的物品另外列在 `special=`)；目前任務與暫停狀態；啟用中的反射 | M1.1 |
| `get_surroundings(radius=16, detail=false)` | 腳下方塊與光線；地形概要(地表、洞穴、水邊、高度落差)、面朝方向與周圍已載入生態域方向；**重要方塊**依種類分組，列出最近的位置和數量(礦石、原木、水、岩漿、工作台、熔爐、箱子、床、門、黑曜石、傳送門、要塞的終界門框 `end_portal_frame`(附這一圈嵌了幾顆眼睛 `eyes=N/12`)與終界門 `end_portal`，堡壘線索 `nether_bricks`(地獄磚、地獄磚柵欄與樓梯)、生怪磚 `spawner`、地獄疙瘩，以及有寫字的告示牌 `sign`，附文字摘要)，每組標出所有權(`own`/`other`/`nat`)；危險(岩漿、懸崖、火)；生物依 `hostile`、`neutral`、`protected`、`passive` 分組，每種列出數量與最近個體的 id 和方向(`detail=true` 展開多隻)；**物品展示框**(`frame`，非空展示框的物品、位置與貼附方向，S3.2a)；**載具**(船、礦車：id、位置、誰在上面，`mount` 用)；**地上的掉落物**(依物品 id 合併計數，列最近那一堆的位置)；主世界的時間與天氣 | M1.2 |
| `inspect_area(from, to, mode=auto, type?, offset=0, limit=32)` | 讀取目前維度的長方體(含兩端，最多 32,768 格)。小範圍或指定方塊時預設列出座標、狀態與所有權(遇到告示牌時附上非空的正面/背面文字，S3.2a)，其他範圍預設統計方塊種類。分開標示空氣、未載入及超出世界範圍。 | M1.2, M1.7 |
| `find_blocks(type, radius=48, max=10, min_y?, max_y?, source_only=false)` | 在已載入的區塊中找指定方塊，回傳最近的 N 個位置與所有權標記。`type` 可用逗號列出最多 8 種，各自回報。高度是含端點的範圍，`source_only` 只保留流體來源。篩選後才取各類最近的結果，全部找不到才回傳 `NOT_FOUND` | M1.2 |
| `get_players` | 附近其他玩家：名稱、座標(`pos=`，可以直接拿去 `goto`)、距離方向、手上物品、盔甲、最近的行為(S3.4) | M1.3, M1.4 |
| `get_chat(since?)` | 最近的公開聊天(S3.5)，預設最近 20 則 | M1.5 |
| `get_task` | 目前任務的狀態與進度(S4.3) | M2.7, M2.10 |

- **S3.2a 告示牌、物品展示框與書本讀取**(2026-11-27，不新增獨立工具)：[M1.2, M1.7, M2.2]
  - **告示牌**(`SignBlockEntity`，含懸掛告示牌)：MC 26.3 以 `getText(SignTextSlot.FRONT / BACK).getMessages(false)` 讀取四行文字，去掉空白行後以 `/` 串接。`inspect_area`(blocks 模式)於該格後方附 `front="..."`、`back="..."`(空面省略)；`get_surroundings` 的 `sign` 群組只列有寫字的告示牌，每則文字摘要上限 60 字。所有文字以 `Kv.quote` 保持原文。
  - **物品展示框**(`ItemFrame`，含 `GlowItemFrame`)：直接以 `getItem()` 讀取非空展示物，於 `get_surroundings` 的 `frame` 區塊列出物品(`Fmt.item`)、座標、貼附面方向與相對方位(一般上限 8 個、`detail=true` 上限 20 個)。
  - **書台與背包書本**：
    - `LecternBlockEntity` 客戶端不自動同步書本內容，須開啟 `LecternMenu` 才讀得到 `LecternMenu.getBook()`。`use_block(x,y,z)` 對有書的 `lectern` 按右鍵時，改以短任務等待 `LecternMenu` 同步(同容器 `OPEN` → `SYNC`)，讀取 `WrittenBookContent.getPages(false)` 或 `WritableBookContent.getPages(false)` 後**立刻關閉** `LecternMenu`，在結果附上 `title=`、`author=`、`pages=` 與內文摘要(上限 1,200 字元，超過時註記 `truncated=true`)；空書台則照一般 `use_block` 處理。
    - 背包裡的 `written_book` 或 `writable_book`：`use_item(item, match?, page?)` 未給座標時，不打開會鎖住操作畫面的原版書本 GUI，直接從背包(含副手)讀出該書的 `title`、`author`、總頁數與文字內容(預設從第 1 頁起，總長上限 1,200 字元；給 `page` 時從該頁開始讀並回報 `next_page=` 以便翻頁)。`get_self` 維持只顯示書名，不展開內文。

### 3.3 其他玩家的位置與物品

- **S3.7** 其他玩家的資料來自客戶端已知的 `AbstractClientPlayer` 實體(伺服器同步範圍內)。超出同步範圍就不列，而是寫 `players=none note="players outside tracking range are not visible"`，不猜測位置。[M1.3]

### 3.4 其他玩家大概在做什麼(推斷)

- **S3.4** 用客戶端看得到的訊號推斷，並標明「推斷」：[M1.4]

  | 行為 | 訊號 |
  |---|---|
  | 挖東西 | `ClientboundBlockDestructionPacket`(帶有挖的人的 entity id 和方塊位置)；推斷時加上被挖方塊的種類，例如「在挖礦(iron_ore)」 |
  | 蓋東西 | 該玩家 4 格內有方塊被放置，而且他的手正在揮動、手上拿著方塊 |
  | 打怪 | 揮手動作，而且 4 格內有生物出現受傷動畫 |
  | 受傷 | 該玩家出現受傷動畫(`hurtTime > 0`) |
  | 睡眠 | 客戶端同步到玩家已入睡，顯示 `activity=sleeping` |
  | 其他 | 正在移動、站著不動、拿著某物品 |

  推斷結果寫成固定詞(`activity=mining:iron_ore,building,fighting:zombie,hurt,moving,idle`)，只保留最近 30 秒。這只是資訊，模組不會根據推斷結果做任何動作(S4.7)。

### 3.5 遊戲聊天

- **S3.5** 用 Fabric API 的 `ClientReceiveMessageEvents`(CHAT 和 GAME)收聊天。轉交規則：[M1.5]
  1. 玩家聊天(`ClientboundPlayerChatPacket` 或 disguised chat)：聊天類型是 `ChatType.CHAT`、`SAY_COMMAND`、`EMOTE_COMMAND` 的，**原文**交給 AI，附上發言者名稱與時間。
  2. 其他聊天類型一律**丟棄**(白名單，docs/REVIEW.md M11)：`MSG_COMMAND_INCOMING`、`MSG_COMMAND_OUTGOING`、`TEAM_MSG_COMMAND_INCOMING`、`TEAM_MSG_COMMAND_OUTGOING` 是私訊，伺服器自訂的類型和沒有類型的也不轉交，不進任何 AI 看得到的地方(包括 `get_chat`、事件、紀錄裡的 AI 可讀欄位)。
  3. 系統訊息(`ClientboundSystemChatPacket`)：先比對「私訊樣式」清單，符合的丟棄。預設清單包含原版 `commands.message.display.incoming` 的翻譯樣式，以及常見伺服器外掛的私訊格式(例如 `[某人 -> 我]`、`某人 whispers to you`)。清單放在設定檔，可以增加；寫錯的 regex 略過並在日誌警告，不影響模組啟動。比對時整段訊息都算(多行的私訊也比得到)。不符合的系統訊息(死亡訊息、進度、加入/離開)以 `system="原文"` 轉交。
  4. 自己(AI 或使用者用同一帳號)送出的訊息標記為 `me`，不當成朋友的發言；AI 的發言以伺服器轉回來的那一則為準，只記一次。系統訊息標記為 `system`。聊天事件和 `get_chat` 都寫成 `名稱="原文"`。
- **S3.5a** 聊天內容不經過任何關鍵字比對而觸發動作(S4.7)。模組只負責轉交原文。[M2.5]

### 3.6 動作失敗的原因

- **S3.6** 所有工具失敗時回傳 S3.0d 的一行 `ERR`，例如：[M1.6]

  ```
  ERR MISSING_MATERIALS missing=cobblestone:3 | not enough materials | hint=mine or craft the missing items first
  ```

  `reason` 是一句短英文，說明原因；能換方法時寫在 `hint`。錯誤碼清單：

  | code | 意思 | 範例 |
  |---|---|---|
  | `MISSING_MATERIALS` | 材料不夠 | `missing=oak_planks:3` |
  | `MISSING_TOOL` | 沒有合適的工具 | `ERR MISSING_TOOL block=iron_ore need=stone_pickaxe+ \| no suitable tool in inventory` |
  | `NO_STATION` | 需要工作站，但附近沒有，也做不出來 | `no furnace within 32 blocks and none in inventory \| hint=craft furnace` |
  | `NOT_FOUND` | 已載入範圍內找不到 | `block=iron_ore radius=48 \| none found in loaded chunks \| hint=search=true` |
  | `PATH_BLOCKED` | 到不了 | `pos=10,64,-3 \| out of reach \| hint=goto closer first` |
  | `RULE_PROTECTED_BLOCK` | 規矩：別人的方塊 | `block=oak_planks pos=10,64,-3 owner=other \| placed by someone else` |
  | `RULE_PROTECTED_ENTITY` | 規矩：受保護的生物 | `target=Ming \| players, pets and villagers are protected` |
  | `BUSY` | 已經有任務在跑 | `task=mine \| a task is running \| hint=stop, or pass replace=true` |
  | `PAUSED` | 使用者暫停中 | `\| paused by user \| hint=wait_events until user_resumed` |
  | `SESSION_ENDED` | 工作階段已結束 | `\| session ended` |
  | `CHAT_BLOCKED` | 發言被擋 | `\| messages must not start with /` |
  | `RATE_LIMITED` | 發言太頻繁 | `wait_sec=11 \| too soon after the last message` |
  | `CHAT_DISABLED` | 發言功能已關閉 | `\| chat disabled by user` |
  | `INVALID_ARGUMENT` | 參數錯誤 | `item=iron_pick \| unknown item id` |
  | `INTERRUPTED` | 被反射或使用者打斷 | `reflex=retreat \| interrupted by reflex` |
  | `TIMEOUT` | 任務超過時間上限 | `task=mine limit_min=10 \| task timed out` |
  | `WRONG_GAME_MODE` | 目前的遊戲模式不能用這個動作 | `mode=survival \| creative mode only` |
  | `INTERNAL` | 模組內部錯誤(不是 AI 的問題) | `\| internal error: NullPointerException` |

---

## 4. AI 能用的動作 [M2.1–M2.10]

### 4.1 M2.8 的層級(使用者已選定：B「單一目標」)

- **S4.1** 高階命令的層級定為**單一目標**：一個命令完成一件明確的事，包括找路和必要的工作站，但**不自動收集缺少的材料**。缺材料時在開始前回報缺什麼(S4.4)，由 AI 自己決定先去收集什麼。[M2.8, M2.9]
  - 自動做的事：找路、找到目標方塊、挖、撿起自己挖出來的東西、換上合適的工具、**用背包裡現有的材料**做出並放下需要的工作台或熔爐。
  - 不自動做的事：去採集缺少的材料、展開配方樹、連續做多個命令。

### 4.2 工具清單

**基本動作**(同步完成，或者是很短的任務)：

| 工具 | 說明 | 需求 |
|---|---|---|
| `goto(x,y?,z, range=1)` | 走到某處(背景任務)；省略 `y` 時只比對水平位置、沿地表走。室外淺水中無法起步時，若 8 步內有可踩地的上岸路線，先上岸再繼續 | M2.1, M2.7 |
| `goto_block(type, radius=48)` | 走到最近的某種方塊旁(背景任務) | M2.1, M2.7 |
| `look_at(x,y,z)` | 轉頭 | M2.1 |
| `break_block(x,y,z, tool_match?)` | 挖一格。一般操作需在觸及範圍內(S4.6f)；選填 `tool_match` 指定附魔或耐久篩選工具(S4.2i) | M2.1 |
| `place_block(x,y,z, item, facing?, half?, sneak?)` | 放一格，等伺服器確認再回傳。一般操作需在觸及範圍內、有支撐面和背包(含副手)材料(S4.6f)；被規矩擋下時回報那個錯誤碼和原因。不帶 `facing`/`half`/`sneak` 的生存模式放置雖然不是背景任務，也照樣尊重進行中的任務(`replace=false` 回 `BUSY`，`replace=true` 先取消舊任務)。`facing`/`half`/`sneak` 見 S4.2b | M2.2 |
| `use_block(x,y,z)` | 對方塊按右鍵：開門、按鈕、拉桿、開容器、讀書台上的書(S3.2a)。適用時回報操作後的 `open`、`powered`、`lit`。被規矩擋下時照實回報那個錯誤碼和原因，不包成「沒有反應」 | M2.2, M5.3 |
| `equip(item, slot="mainhand", match?)` | 換手上或身上的裝備；`item="none"` 搭配 `slot=offhand\|head\|chest\|legs\|feet` 可純卸下裝備回主背包；`match` 依屬性挑選同 id 物品(S4.2d) | M2.1 |
| `eat(item?, match?)` | 進食或飲用：不指定 `item` 時挑營養最高的安全食物；指定 `item` 時支援所有具 `CONSUMABLE` 的食物與飲品(藥水、牛奶桶、蜂蜜瓶)，可用 `match` 指定藥水效果(S4.2c) | M2.1 |
| `attack(target)` | 攻擊某個生物一下(entity id 或種類+最近)。`attack`、`hunt`、`use_on_entity`、`mount` 的 `target` 都接受字串或整數 id；給 id 時也要在該工具的範圍內、是該工具能選的實體，否則 `NOT_FOUND` | M2.1 |
| `use_item(item, x?,y?,z?, match?, page?)` | 使用手上的物品：給座標就對那格用(水桶倒水或撈水、打火石、骨粉、終界之眼嵌進門框並回報 `eyes=N/12`)；不給座標的 `ender_eye` 丟出去並回報飛向(S4.2m)；其他會丟出去的物品(雪球、蛋、珍珠、噴濺/滯留藥水、經驗瓶、三叉戟)不給座標時回 `INVALID_ARGUMENT`，提示改用 `shoot`(S4.2n)；沒反應時改成直接使用；不給座標且為成書/書與羽毛筆時直接讀出文字內容而不開書本畫面(S3.2a)。支援副手與 `match`(S4.2d)。倒水、點火的位置比照放方塊，撈水比照破壞，點燃或催熟別人的方塊比照用工具改變方塊(S7.3) | M2.2 |
| `dismount()` | 從載具下來：按住蹲下鍵(很短的任務) | M2.1 |
| `drop(item, count, toward?, match?)` | 丟出物品(含副手)，可以指定朝向某個位置與屬性篩選 `match`(S4.2d) | M2.2 |
| `creative_take(item, count=1)` | **只在創造模式**：從創造物品欄拿東西放進背包(S4.6c) | M2.4 |
| `stop()` | 停止目前的任務 | M2.7 |
| `set_status(text)` | 設定 HUD 第二行 AI 說的一句話(在做什麼、為什麼)，最多 30 字。一直顯示到下次設定，空字串清除(S8.3) | M6.3 |

**高階命令**(背景任務，開始前先做 S4.4 的檢查)：

| 工具 | 一件事 | 開始前檢查 | 需求 |
|---|---|---|---|
| `mine(block, count, radius=48, search=false, tool_match?)` | 找到指定方塊，走過去、挖、撿起來，直到數量達到。`block` 可以是方塊 id 或群組(`log`、`stone`、`coal_ore`、`iron_ore`…)；選填 `tool_match` 只對目標方塊強制使用符合條件的工具(S4.2i) | 有沒有挖得動的工具(含 `tool_match`)；背包空間；已載入範圍內有沒有足夠的目標(沒有就 `NOT_FOUND`，加 `search=true` 才會往外找，最多 5 分鐘) | M2.1, M2.8, M2.9 |
| `dig_tunnel(mode, direction, length=16, target_y?, torch_every=8, stop_on?, tool_match?)` | 系統性地下挖礦(S4.2j)：以逐格步進方式開 `stairs_down`(1×3 階梯下挖)、`stairs_up`(1×3 階梯上挖)或 `flat`(1×2 水平礦道)，每步動鎬前檢查岩漿、水流、深坑與受保護方塊，依 `torch_every` 自動插火把、遇 `stop_on` 礦脈即停，並一律回報沿途露出的礦脈清單 | 方向/長度上限(`torch_every=0` 限最多 12 格)；`torch_every > 0` 須有火把；挖掘工具與背包空間 | M2.1, M2.8, M2.9, M5.2 |
| `hunt(target)` | 追蹤指定 entity id 或生物種類(48 格內最近)的生物並打倒，擊殺後走近並撿取掉落物。敵對生物照 S9.1b 的戰術打(苦力怕打了就退、遠程怪舉盾衝過去、有弓就射)，其他生物走近用劍或斧頭打。目標是 `ender_dragon` 時改用 S4.2o 的龍戰打法 | 目標消失、攻擊被守衛擋下，或擊殺後未能撿取時回報原因 |
| `craft(item, count=1)` | 合成。優先使用伸手可及的工作台，其次從 16 格內選自有或其他工作台。高危險時使用手邊工作台，或從背包就近放置。每一批最多做到材料的堆疊上限那麼多次(弓 1、雪球 16)；放進合成格的數量、拿出來的數量都照格子實際的變化算，背包滿了拿不出來就照實回報 | 用配方資料計算所需材料(包括做工作台的木板)；不夠就回報缺什麼 | M2.1, M2.8, M2.9 |
| `smelt(item?, count?, fuel?, action="smelt", x?,y?,z?)` | 熔煉與爐子存取(S4.2e)：`action="smelt"`(預設)支援普通熔爐、高爐(`blast_furnace`)與煙燻爐(`smoker`)，依配方優先使用加速爐，再其次自有普通熔爐與其他熔爐，沒有才從背包放普通熔爐；放入原料(含副手)和燃料，等燒好，拿出產物。`action="list"` 查看指定座標爐子的原料/燃料/產物與燃燒狀態；`action="take"` 取出指定座標爐子的產物格 | `smelt`：原料、燃料是否夠、爐子是否可用；`list`/`take`：目標座標是否為熔爐/高爐/煙燻爐 | M2.2, M2.8, M2.9, M5.3 |
| `build_wall(from, to, height, material, dry_run=false)` | 在兩點之間蓋一面牆(直線，指定高度，最多 32,768 格) | 材料數量；位置上有沒有別人的方塊擋著(只填空氣和可替換方塊，不拆東西) | M2.2, M2.8, M2.9 |
| `build_house(from, to, material, height=4, floor?, roof?, door_side=north, door?, window?, name?, id?, dry_run=false)` | 依現場地形算出一間能住的房子(地基、地板、牆、窗、平屋頂、門)，存成藍圖再開工(S4.8b)。給 `id` 時重新量地形、重算同一份藍圖 | 地面高低差；材料數量；S4.8c 的施工規則 | M2.2, M2.3, M2.8, M2.9 |
| `build_blueprint(action, origin?, parts?, add_parts?, name?, id?, dry_run=false, offset?)` | 儲存、施工、查看、修改、拆除多材質藍圖：`create`、`resume`、`list`、`show`、`update`、`demolish`、`delete`(S4.8a、S4.8c) | 比對實際方塊、已載入區塊、空格、衝突及材料，依 S4.8c 決定每格放、挖、拆或略過 | M2.2, M2.3, M2.8, M2.9 |
| `clear_area(from, to, block, replace=false)` | 限在包含兩端的區域(最多 32,768 格)清除指定 ID 或群組的天然方塊；`block` 可用逗號列出最多 8 種 | 鎖定開工時已載入且符合守門員規則的目標。走路時禁挖禁搭，每次以一般玩家操作拆除前重新確認。結果回報實際清除、自然消失、被換掉及無法抵達格數。 | M2.2, M2.3, M5.1 |
| `till_and_plant(from, to, seed)` | 在範圍內把天然泥土或草地鋤成耕地，種下種子(`seed` 是 `wheat_seeds`、`carrot`、`potato`、`beetroot_seeds`、`melon_seeds`、`pumpkin_seeds` 其中之一)。西瓜與南瓜要在藤蔓旁預留一格可掛果的空間 | 有鋤頭；種子數量；範圍內有沒有水(沒有就提醒)；範圍跟 `inspect_area` 一樣最多 32,768 格 | M2.2, M2.8 |
| `harvest(from, to, replant=true)` | 收成**自己種的**成熟作物並補種。西瓜、南瓜只收與自有藤蔓相連的果實，保留藤蔓再生。掃描範圍是 `from`/`to` 的長方體再往下 1 格、往上 2 格(兩端的 y 誰大都可以)，最多 32,768 格 | 範圍內有自己種的作物 | M2.2, M2.8 |
| `sleep(x?,y?,z?)` | 走到床邊睡。可以指定床；不指定就用附近 32 格最近、沒人在睡的(別人的也可以) | 目前時段和位置的床規則是否允許睡覺(主世界為晚上或雷雨)，會引爆的床直接拒絕；指定的格子是不是 32 格內的床、有沒有人在睡，或附近有沒有空床 | M2.2, M5.3 |
| `follow(player, distance=3, max_sec=60)` | 跟著一位玩家走，保持距離並檢查高度差(最多 600 秒)。反覆找不到路或無進展時提早回報 `PATH_BLOCKED`，附雙方座標和高度差。時間到、對方不見、stop、暫停或接手就停 | 附近有沒有這位玩家 | M2.1, M2.5 |
| `use_on_entity(target, item?)` | 走到生物旁邊，拿著物品按右鍵(剪羊毛、餵食繁殖、拴繩、擠奶)，省略 item 就空手；撿起互動後掉在旁邊的東西。村民和流浪商人一律不能互動(不做交易，S7.7、A3) | 背包有這個物品；目標是否受保護(S7.7 的 `interact`) | M2.2, M5.1 |
| `portal(action, x?, y?, z?, axis?)` | 傳送門(S4.2k)：`build` 蓋好並點燃地獄傳送門，`fill` 把終界之眼嵌進附近一圈終界門框，`enter` 走進地獄門或終界門到換維度 | build：打火石或火焰彈、10 個黑曜石、4 個墊角方塊、格子沒被擋、16 格內沒有終界門框；fill：16 格內有完整一圈門框、終界之眼夠填空門框；enter：附近有亮著的傳送門、沒有傳送門冷卻 | M2.1、M2.2、M2.8、M2.9 |
| `mount(target)` | 走過去坐上船、礦車等載具。不會自己開船；乘坐中不能開始走路的任務，要先 `dismount` | 目標是否受保護(馴服的馬算寵物，不分主人，自己的也擋；村民和流浪商人一律擋下) | M2.1 |
| `fish(count=1, max_sec=120)` | 走到 16 格內的水邊拋竿，浮標被咬住就收竿，釣到 count 次或時間到 | 背包有釣竿；附近有沒有上方是空氣的水源 | M2.1, M2.8 |
| `chest(action, x,y,z, items?)` | 走到箱子、木桶、界伏盒或終界箱前：`list` 看內容，`put` 放東西(含副手)，`take` 拿東西(別人的和自然生成的也可以)。`items` 鍵支援純 id 或 `id[屬性]` 篩選語法(S4.2d)。結果都附上關上前的內容(`contents=id:數量,... free=空格數`，附魔書等另外列在 `special=`) | `put` 時背包(含副手)有符合條件的東西；目標是不是箱子 | M2.2, M5.3 |
| `enchant(action, item, match?, option?, x?,y?,z?)` | 使用附魔台(S4.2f)：`preview` 放入物品讀取 3 格附魔提示、最低等級與青金石需求後收包關閉；`apply` 放青金石並點選 `option=1\|2\|3` 執行附魔。省略座標時找 32 格內最近附魔台(優先自有) | 附近有附魔台；背包(含副手)有目標物品；`apply` 時有足夠青金石(非創造)與主背包空格 | M2.2, M2.8, M2.9, M5.3 |
| `anvil(action, item, match?, second_item?, second_match?, rename?, x?,y?,z?)` | 使用鐵砧(S4.2g)：`preview` 檢視合併/修補/改名結果與經驗花費(`cost`、`too_expensive`)後收包關閉；`apply` 執行並取出產物(含命名牌改名)。省略座標時找 32 格內最近鐵砧(優先自有，允許使用他人鐵砧) | 附近有鐵砧；`second_item` 與 `rename` 至少提供一項；背包(含副手)有足夠輸入物與空格 | M2.2, M2.8, M2.9, M5.3 |
| `grindstone(item, match?, second_item?, second_match?, x?,y?,z?)` | 使用砂輪(S4.2h)：拆除非詛咒附魔換取經驗，或將兩件同種裝備合修並清除非詛咒附魔。省略座標時找 32 格內最近砂輪(優先自有) | 附近有砂輪；背包(含副手)有目標物品(合修時兩件)與空格 | M2.2, M2.8, M2.9, M5.3 |
| `brew(action="brew", ingredient?, match?, count?, x?,y?,z?)` | 使用釀造台(S4.2l)：`action="brew"`(預設)需要時補烈焰粉、放入最多 3 瓶這個藥材能釀的瓶子(`match` 篩選基底藥水)與 1 個藥材，等釀好(約 20 秒)取出藥水；省略座標時用 32 格內瓶子格全空的釀造台(優先自有)，沒有就從背包放一座。`action="list"` 回報瓶子格、藥材格、燃料與釀造進度；`action="take"` 取出瓶子格 | `brew`：藥材是否能釀、背包(含副手)有能釀的瓶子與藥材、附近有空的釀造台或背包有釀造台；`list`/`take`：目標是釀造台 | M2.2, M2.8, M2.9, M5.3 |
| `shoot(item, target?, x?,y?,z?, match?, count=1)` | 瞄準射擊或投擲(S4.2n)：用弓、弩、三叉戟射，或丟雪球、蛋、終界珍珠、噴濺/滯留藥水、經驗瓶，目標是生物/終界水晶(`target`)或方塊(`x,y,z`)，兩者只能給一種。照每種投射物的原版彈道算仰角，低弧線被擋時改試高弧線；不自己換位置 | 背包(含副手)有該物品與箭；目標在 64 格內、打得到、路線沒被擋；路線上沒有受保護的生物(S7.7)；有害藥水的範圍、終界水晶的爆炸範圍內沒有受保護的生物或不能破壞的方塊；珍珠落點安全 | M2.1, M2.2, M5.1, M5.2 |

**記憶**(S4.8)：`memory_read()`、`memory_write(key, value)`、`memory_delete(key)`。

**反射開關**(S9.4)：`set_reflex(name, enabled)`、`list_reflexes()`。

**叫醒**(S5)：`wait_events(max_wait_sec=30, task_only=false)`。

**發言**(S6)：`say(text)`。

- **S4.2b** `place_block` 的 `facing`、`half` 與 `sneak`(A6 2026-11-23；2026-11-27 擴充 `half`、`sneak`)：
  - `facing`：選填 `north`/`south`/`east`/`west`/`up`/`down`，意思是**放好之後**方塊狀態的朝向：有 `facing`(含 `HORIZONTAL_FACING`、漏斗的 `FACING_HOPPER`)就比那個方向；原木這類的 `axis` 比軸(`north`/`south` 都是 `z`)；告示牌、旗幟、頭顱的 `rotation` 比四個正方向。
  - `half`：選填 `bottom`/`top`，意思是**放好之後**的上下半狀態：半磚比 `SlabBlock.TYPE`(`bottom`/`top`)，樓梯與活板門比 `BlockStateProperties.HALF`(`bottom`/`top`)。方塊沒有這兩種屬性時，不管背包和距離，一律回 `ERR INVALID_ARGUMENT ... | this block has no half property | hint=omit half`。
  - `sneak`：選填布林，預設 `false`。設為 `true` 時允許以有方塊實體或可互動的鄰格(箱子、熔爐、工作台、漏斗、門、按鈕等)為支撐面貼著放，例如對箱子放漏斗、在工作台側邊插火把。生存模式走背景任務 `PlaceTask`，於 `TURN` 階段同步按住 `mc.options.keyShift`(等 3 tick 讓 `ServerboundPlayerInputPacket` 送出 `shift=true`)再點擊；任務結束、暫停、取消或異常時，於 `onStop` 強制放開 `keyShift`。**安全底線不降級**：守門員仍照 S7.3b 檢查目標格(不可覆蓋他人方塊、不可蹲下疊合他人的半磚)。
  - 每種方塊決定朝向與上下半的規則不同，因此不逐一手寫，而是用原版放置邏輯(`BlockItem.getPlacementState`)模擬「可貼放鄰格面 × 點擊高度(側面額外模擬下半 `y+0.25` 與上半 `y+0.75`) × 視角(四個水平方向，平視、往下、往上)」，挑出同時符合 `facing`(若有)與 `half`(若有)的組合。`sneak=false` 時不點有方塊實體的鄰格或 `RuleGuard.isInteractive` 方塊；萬一點了還是打開介面，立刻關掉並回 `INVALID_ARGUMENT`。
  - 點擊封包不帶視角與蹲下鍵本身，伺服器依前次同步狀態判定，所以有指定 `facing`、`half` 或 `sneak=true` 時一律走背景任務 `PlaceTask`(照常吃 `wait_sec`)：先轉向/按住蹲下等 3 tick 再點。還沒點下去就被反射(進食、自衛)暫停時，恢復後重新轉向/蹲下、重選物品並重檢距離。伺服器確認後讀方塊狀態：朝向或上下半不符回 `ERR INVALID_ARGUMENT ... | hint=break_block it, then place again from another side`。
  - 方塊沒有任何朝向屬性卻給 `facing` 時，不管背包和距離，一律先回 `ERR INVALID_ARGUMENT ... | this block has no facing property | hint=omit facing`(火把要貼牆才有朝向，不算)。有朝向但目前的鄰格放不出那個方向時，回 `INVALID_ARGUMENT` 並在 `possible=` 列出放得出的朝向；創造模式用指令放時，方塊不接受這個方向或上下半也一樣回 `possible=`。
  - 創造模式能用指令放時(S4.6f)，直接把 `facing` 與 `half` 寫進方塊狀態再送指令；`sneak` 在指令模式不需實際蹲下但仍照常檢查目標格與所有權。
- **S4.2c** 長按飲用與 `CONSUMABLE` 擴充(2026-11-27)：[M2.1]
  - MC 26.3 以 `DataComponents.CONSUMABLE` 統一食物與飲品(`Consumable.canConsume`、`consumeTicks`、`animation()` 為 `EAT` 或 `DRINK`)。
  - `eat(item?, match?)` 省略 `item` 時維持自動挑選背包(含副手)內營養最高的**安全食物**(限 `DataComponents.FOOD`，避開腐肉、蜘蛛眼、毒馬鈴薯等不良食物)。
  - 指定 `item` 時，接受任何帶 `DataComponents.CONSUMABLE` 的物品(食物、`potion`、`milk_bucket`、`honey_bottle` 等)，並先以 `Consumable.canConsume(player, stack)` 檢查當下是否可使用(例如滿飽食度吃一般食物時直接回 `INVALID_ARGUMENT`，但藥水、牛奶桶、金蘋果不受飽食度限制)。
  - `EatTask` 的逾時上限改為 `Math.max(20 * 5, consumable.consumeTicks() + 60)`；沿用 `UseKey.startEating`/`holdOff`，並依 `match`(若有)選取目標物品。完成條件為該批符合條件的物品總數減少，結果除原本欄位外，若前後狀態效果有變化則附上 `effects=`。
  - 進食反射(`EAT`)、撤退回血、龍戰回血挑食物都照同一份規則(ARCHITECTURE §5.3)，只挑安全食物，不自動喝藥水或牛奶。
- **S4.2d** 物品屬性篩選 `match`、純卸裝備與副手一致化(2026-11-27)：[M2.1, M2.2]
  - **屬性篩選語法**(純邏輯抽出為 `blockagent.core.ItemMatcher`，便於單元測試)：
    - 單項工具(`equip`、`drop`、`eat`、`use_item`)使用選填參數 `match`；`chest(action=put|take)` 的 `items` 鍵支援純 id 或 `id[條件]`(例如 `potion[fire_resistance]: 1`、`enchanted_book[mending]: 1`、`diamond_pickaxe[silk_touch;best_dur]: 1`)，與 `Fmt.item` 輸出一致。
    - 多條件以 `;` 分隔，全部須滿足(AND)；支援鍵值與簡寫：
      - `ench=<id>[:<min_level>]` / `stored=<id>[:<min_level>]`：比對物品附魔或附魔書儲存附魔。
      - `potion=<id>`：比對 `POTION_CONTENTS` 的藥水名稱(如 `fire_resistance`、`long_night_vision`、`strong_healing`)或自訂效果名稱。
      - `name=<子字串>`：不分大小寫比對自訂名稱(`CUSTOM_NAME`)或成書書名(`WRITTEN_BOOK_CONTENT.title`)。
      - `best_dur` / `low_dur`：排序偏好(剩餘耐久最高或最低優先；無耐久物照原本順序)。
      - 純值簡寫(無 `=` 且非 `best_dur`/`low_dur`)：依序比對附魔名、儲存附魔名、藥水名或自訂名稱子字串，讓模型直接寫 `mending`、`silk_touch`、`fire_resistance` 即可命中。
    - 找不到符合條件的物品回 `ERR MISSING_MATERIALS` 並附 `match=`；語法錯誤回 `ERR INVALID_ARGUMENT`。
  - **純卸下裝備**：`equip` 的 `slot` 擴充為 `mainhand`、`offhand`、`armor`、`head`、`chest`、`legs`、`feet`。呼叫 `equip(item="none", slot=offhand|head|chest|legs|feet)` 時，把該裝備欄的物品移回主背包空格(該欄本來就空時直接回 `OK already_empty`)；主背包沒有空格時回 `ERR MISSING_MATERIALS free_slots=0 | main inventory is full`。
  - **副手一致化**：`eat`、`smelt`、`drop`、`use_item`、`place_block`、`chest(put)` 的事前數量檢查納入副手(`countWithOffhand` / `summaryWithOffhand`)。實際執行時若目標物品只在副手：不需開容器的動作直接切或透過 `pullOffhandToMain` 換回主背包；需開容器的任務(`smelt`、`chest(put)`)比照 `craft`(R12)在開工前先檢核並於 `start()` 換回主背包，主背包滿無法換回時於事前檢查回 `MISSING_MATERIALS` 並附提示。
- **S4.2e** `smelt` 擴充高爐、煙燻爐、`list`/`take` 與共用 `ContainerTask` 基底(2026-11-27)：[M2.2, M2.8, M2.9, M5.3]
  - **配方擴充**：`Recipes` 除 `minecraft:smelting` 外，一併解析 `minecraft:blasting`(25 條)與 `minecraft:smoking`(9 條)，區分每個原料/產物支援的爐種(`FURNACE`、`BLAST_FURNACE`、`SMOKER`)。高爐與煙燻爐燒煉速度為 2 倍、單個燃料燃燒時間折半，因此燒 `count` 個所需燃料總數與普通熔爐相同，僅任務逾時改依每格 100 tick 估算。
  - **`action="smelt"`(預設)**：尋找 32 格內可用爐子時，只考慮支援該配方的爐種，優先順序為：自有加速爐(高爐/煙燻爐) → 其他加速爐 → 自有普通熔爐 → 其他普通熔爐；全部不可用且背包有普通熔爐時，放下普通熔爐使用。省略 `fuel` 自動挑燃料時，優先選與 `input` 不同的燃料，若背包沒有其他燃料但 `input` 本身可燃且扣除要燒的 `count` 後剩餘量足以當燃料(例如只帶原木燒木炭 `charcoal`)，則允許以剩餘 `input` 當燃料。開啟後接受 `AbstractFurnaceMenu`(涵蓋 `FurnaceMenu`、`BlastFurnaceMenu`、`SmokerMenu`，槽位皆為 `0`=原料、`1`=燃料、`2`=產物)。
  - **`action="list"` 與 `action="take"`**(須指定 `x,y,z`，省略或目標不是三種爐子之一時回 `INVALID_ARGUMENT`/`NOT_FOUND`)：走到指定爐子、開啟並同步後，`list` 回報 `in=`、`fuel=`、`out=`、`lit=`、`progress=` 後關閉；`take` 將產物格(槽位 2)移入背包(若背包滿則回報實際取出數量與剩餘內容)，回報 `took=` 與爐內剩餘內容後關閉。
  - **共用容器任務基底 `ContainerTask`**：抽取 `WALK` → `OPEN` → `SYNC`(等 `stateId != 0` 或 3 tick，且每階段驗證 `containerMenu` 仍為預期畫面)→ 子類 `work()` → `CLOSE` 與反射暫停/恢復(`onSuspend`/`onResume`)的共用生命週期，供 `SmeltTask`、`StationTask` 及後續工作站任務(附魔台、鐵砧、砂輪等)共用。
- **S4.2f 附魔台(`enchant`)**(2026-11-27，第二棒 2A)：[M2.2, M2.8, M2.9, M5.3]
  - 繼承 `ContainerTask`，接受 `EnchantmentMenu`(槽位 `0`=目標物品、`1`=青金石；已用 `javap` 確認 `costs`、`enchantClue`、`levelClue`、`getGoldCount()` 與 `clickMenuButton`)。
  - 選填 `x,y,z`：指定時驗證為 `enchanting_table`；省略時掃描 32 格內最近附魔台(優先自有再他人)，找不到回 `NO_STATION`。不自動從背包放置附魔台(需配合書架配置)。
  - 支援 `match`(S4.2d)指定目標物品；目標物品或青金石在副手時於開工前換回主背包，主背包滿無法換回或無空格容納收回物品時回 `MISSING_MATERIALS`。
  - **`action="preview"`**：開啟並同步後將物品放入槽位 0，等待伺服器透過容器資料更新同步 `costs[0..2]`(最多 20 tick)。若三格 `costs` 全為 0，將物品收進背包、關閉介面並回 `INVALID_ARGUMENT`(不可附魔或已附魔)；否則以 `Registries.ENCHANTMENT` 解碼 `enchantClue`/`levelClue`，先把槽位 0 物品收進背包再關閉介面，回傳 3 個選項的 `option`、`level`(最低需求等級)、`lapis`(1/2/3)與 `clue`(附魔提示)，以及 `max_level=`(便於驗證 15 書架陣達 30 級)與玩家目前 `have_level=`。
  - **`action="apply"`**：必填 `option=1|2|3`；非創造模式下事前檢查背包(含副手)至少有 `option` 個 `lapis_lazuli`。放入物品與青金石並等待 `costs[option-1] > 0` 後，非創造模式檢查 `experienceLevel >= costs[option-1]`(不足則收包關閉並回 `MISSING_MATERIALS` 附 `need_level=`、`have_level=`)；條件滿足後呼叫 `MultiPlayerGameMode.handleInventoryButtonClick(containerId, option - 1)` 執行附魔。等待伺服器同步附魔結果(槽位 0 物品已有附魔或等級/青金石變動，最多 20 tick)後，將成品與剩餘青金石收進背包再關閉介面，回報 `result=`(含新附魔)、`level=` 與 `lapis_left=`。
- **S4.2g 鐵砧(`anvil`)**(2026-11-27，第二棒 2A)：[M2.2, M2.8, M2.9, M5.3]
  - 繼承 `ContainerTask`，接受 `AnvilMenu`(槽位 `0`=`INPUT_SLOT`、`1`=`ADDITIONAL_SLOT`、`2`=`RESULT_SLOT`；已用 `javap` 確認 `setItemName(String)`、`getCost()`、`MAX_NAME_LENGTH` 與 `ServerboundRenameItemPacket`)。
  - 選填 `x,y,z`：指定時驗證為鐵砧類(`anvil`、`chipped_anvil`、`damaged_anvil`)；省略時掃描 32 格內最近鐵砧(優先自有再他人，允許使用他人鐵砧，S7.5)，找不到回 `NO_STATION`。不自動放置。
  - 參數：`action="preview"|"apply"`、`item`(搭 `match?`)、選填 `second_item`(搭 `second_match?`)與選填 `rename`(最多 50 字元)；`second_item` 與 `rename` 不可同時省略，否則事前回 `INVALID_ARGUMENT`。兩件輸入物皆納入副手檢查並於開工前換回主背包；若 `item` 與 `second_item` 指向同一格物品(背包僅 1 件滿足條件)回 `MISSING_MATERIALS`。
  - 放入輸入物後，若有 `rename` 則呼叫 `menu.setItemName(rename)` 並送出 `ServerboundRenameItemPacket(rename)`；等待結果格(槽位 2)與 `menu.getCost()` 同步(最多 20 tick)。
  - **`action="preview"`**：結果格為空時收包關閉並回 `INVALID_ARGUMENT`(無法合併、無法修補或新名稱與原名相同)；否則先收回輸入格物品再關閉介面，回報 `result=`、`cost=`、`have_level=` 與 `too_expensive=`(`cost >= 40` 且非創造模式)。
  - **`action="apply"`**：結果格為空回 `INVALID_ARGUMENT`；非創造模式下若 `cost >= 40` 收包關閉回 `INVALID_ARGUMENT`(`too expensive`)，若 `experienceLevel < cost` 收包關閉回 `MISSING_MATERIALS`(附 `need_level=`、`have_level=`)。條件滿足後取出槽位 2 產物，並將輸入格剩餘材料(例如修補未耗盡的鐵錠)收進背包再關閉介面。因原版鐵砧完成時有 12% 機率降級或碎裂，完成判定以產物入包／輸入消耗為準，結果回報 `result=`、`cost=`、`level=`，若原位置鐵砧已消失另附 `anvil_broken=true`。
- **S4.2h 砂輪(`grindstone`)**(2026-11-27，第二棒 2A)：[M2.2, M2.8, M2.9, M5.3]
  - 繼承 `ContainerTask`，接受 `GrindstoneMenu`(槽位 `0`=`INPUT_SLOT`、`1`=`ADDITIONAL_SLOT`、`2`=`RESULT_SLOT`，已用 `javap` 確認)。
  - 選填 `x,y,z`：指定時驗證為 `grindstone`；省略時掃描 32 格內最近砂輪(優先自有再他人)，找不到回 `NO_STATION`。不自動放置。
  - 支援單件拆除非詛咒附魔(`item`、`match?`)與兩件同種裝備合修(`second_item`、`second_match?`)；含副手檢查與換回主背包。兩件輸入物指向同一格時回 `MISSING_MATERIALS`。
  - 放入輸入物並等待槽位 2 同步(最多 20 tick)：若結果格為空(例如物品無非詛咒附魔或兩件無法合修)，收包關閉並回 `INVALID_ARGUMENT`；否則取出產物並關閉介面，接著原地停留最多 15 tick 讓掉出的經驗球吸收(偵測到附近經驗球清空或經驗值上升即結束)，回報 `result=`、`level=`、`xp_gained=`。
- **S4.2i 指定挖掘工具(`tool_match`)**(2026-11-27，第二棒 2B)：[M2.1, M2.8, M2.9]
  - `break_block`、`mine`、`dig_tunnel` 新增選填參數 `tool_match`，語法沿用 `ItemMatcher`(S4.2d，如 `fortune`、`silk_touch`、`efficiency:3;best_dur`)。
  - 事前檢查(非創造模式)：驗證背包(含副手)存在符合 `tool_match` 且能正確開採目標方塊(`isCorrectToolForDrops` 或不需特定工具)的物品；找不到時回 `ERR MISSING_TOOL` 並附 `tool_match=`；僅在副手時於開工前換回主背包。
  - `BreakTask` 與 `dig_tunnel` 在指定 `tool_match` 時直接裝備符合條件的最佳工具，不退回未符合條件的普通工具。
  - `MineTask` 將編譯後的 `ItemMatcher` 存於 `volatile` 不可變欄位(供 Baritone 背景執行緒安全讀取，DEV_RULES §3)，開工與恢復時確保該工具位於快捷列；`ToolSetMixin` **僅當該方塊符合 `MineTask.isMineTarget(state)` 時**才強制選取符合 `tool_match` 的快捷列槽位，開路途中挖掘其他石頭或泥土仍沿用下述預設保護規則，避免將時運或絲綢鑽石鎬耗損在開路上。
  - **預設挖掘工具保護規則**(未指定 `tool_match` 時，`BreakTask.equipBestTool`、`Inv.ensureHotbarTool` 與 `ToolSetMixin` 共用同一套優先順序)：先過濾出能正常掉落該方塊的合格工具(例如黑曜石、遠古殘骸仍會自動選用鑽石/獄髓鎬)，再依層級排序：無附魔普通材質(鐵/石/木等，同層取最快) → 一般附魔普通材質 → 無附魔珍貴材質(鑽石/獄髓) → 一般附魔珍貴材質 → 時運 → 絲綢之觸 → 殘餘耐久 ≤ 10 的珍貴/附魔工具(只要有其他合格工具就不挖爆)。Baritone 尋路估算(`pathingCalculation=true`)直接依全主背包(0–35 格)的預設最佳工具計算挖掘速度；實際挖掘時，只要快捷列沒有合格工具，或主背包有依上述規則更優先的合格工具(如無附魔鐵鎬優於快捷列的石鎬或附魔鑽石鎬)，便在 client thread 自動換上快捷列使用。
- **S4.2j 系統性地下挖礦(`dig_tunnel`)**(2026-11-27，第二棒 2B)：[M2.1, M2.8, M2.9, M5.2]
  - 參數：
    - `mode`：必填，`stairs_down`(1×3 階梯下挖)、`stairs_up`(1×3 階梯上挖)或 `flat`(1×2 水平礦道)。
    - `direction`：必填，`north`、`south`、`east`、`west`。
    - `length`：選填 1–64，預設 16(總推進步數上限)。
    - `target_y`：選填，僅 `mode="stairs_down"` 或 `mode="stairs_up"` 可用；下挖到腳下高度 ≤ `target_y` 或上挖到 ≥ `target_y` 即完成(與 `length` 先達者為準；方向不符或用於 `flat` 回 `INVALID_ARGUMENT`)。
    - `torch_every`：選填 0–16，預設 8。
    - `stop_on`：選填，逗號分隔最多 8 個方塊 ID 或群組(支援 `any_ore` 代表所有 `#*_ores`，如 `diamond_ore`、`coal_ore,iron_ore`)。
    - `tool_match`：選填(S4.2i)。
  - **火把硬護欄**：
    - `torch_every > 0` 時，非創造模式下事前檢查須持有至少 1 根 `torch`(含副手)；缺少時回 `ERR MISSING_MATERIALS` 並附 `hint="craft torches (coal or charcoal from smelting logs), or pass torch_every=0 for a short tunnel (max 12)"`。執行中火把耗盡且該步需要插火把時，立即以已完成步數結束並附同一提示，不默默摸黑繼續挖。
    - `torch_every == 0` 時允許無火把開挖，但**強制限制 `length <= 12`**(超過回 `INVALID_ARGUMENT`)，防止無火把一次直通深層地底；結束時若本次有未照明推進，回報 `unlit=<起點>..<終點>` 供 AI 自行決定是否補插火把。
  - **逐格步進狀態機與純邏輯模組 `blockagent.core.TunnelPlanner`**：
    - 不將整條路線交給 Baritone `MineProcess`/`BuilderProcess`，改以逐格步進推進：`flat` 每步挖前方 1×2(腳部與頭部)；`stairs_down` 每步往前 1 格且往下降 1 格，挖新位置上方 1×3(高度 3 格避免撞頭並維持可原路返回的階梯)；`stairs_up` 每步往前 1 格且往上升 1 格，先清目前站立處上方第 3 格(跳躍不撞頭)，再清上一階 1×2，同樣形成雙向可走的 1×3 階梯。
    - **每步動鎬前的安全前瞻檢查**：掃描該步待挖格與其相鄰 1 格(上、前、左、右、下)：
      1. 出現岩漿(`lava`)，或頭頂／正前方出現水源／水流(`water`) → 安全停下(`stopped=hazard`)並回報種類與座標。
      2. 推進後目標落腳處下方無支撐且落差超過 2 格(空洞／深坑) → 安全停下(`stopped=drop`)並回報座標。
      3. 待挖格不可破壞(基岩、硬度 < 0)或被守門員保護(`!RuleGuard.canBreak`) → 停下並回報 `RULE_PROTECTED_BLOCK` 或 `PATH_BLOCKED` 與座標。
      4. 待挖格或相鄰 1 格出現 `stop_on` 指定的礦石 → **動鎬前立即停下**(`stopped=ore`)並回報礦脈座標，避免先用普通鎬挖爆稀有礦。
      5. 主背包空格為 0 或沒有可挖動待挖格的工具(含 `tool_match`) → 停下並回報進度與原因。
    - 通過檢查後，以原版挖掘操作(同 `BreakTask`，走守門員最後防線)逐格挖除並走進新節點(短距離移動／對齊)，順手撿起掉落物；若 `torch_every > 0` 且距上次插火把已達 `torch_every` 格、且該格方塊光照(`LightLayer.BLOCK`)≤ 7，在腳下或側牆自動放置 1 根 `torch`(經守門員與所有權記帳)。
    - **沿途礦脈回報**：不論是否指定 `stop_on`，每步皆記錄隧道周圍 1 格露出的所有礦石(`#*_ores`)，任務結束時於結果附上 `ores=<種類>:<數量>@<最近座標>;...`(無則省略)，搭配 `dug=<步數>/<目標>`、`pos=`、`torches_placed=` 與 `stopped=` 原因。
    - 反射暫停後恢復：回到最後完成的節點座標重檢並續挖；計時器照 S4.3 扣除暫停期間。
- **S4.2k 傳送門(`portal`)**(2026-11-28 地獄門，生存進程地獄階段；2026-11-30 改名並加終界門，生存進程終界階段)：[M2.1, M2.2, M2.8, M2.9, M5.2]
  - 參數：`action` 必填(`build`、`fill` 或 `enter`)；`x,y,z` 可省略；`axis`(`x` 或 `z`)只給 `build`。原本叫 `nether_portal`；使用者決定(2026-11-30)地獄門、終界門合成一個工具，動作明講，不讓模組依現場猜門的種類，不留舊名。
  - **build**：框架寬 4 高 5，`x,y,z` 是左下角(底框那一層)，沿 `axis` 往正方向展開；省略時放在面前 3 格、正對自己，`axis` 依面向。格子配置由純邏輯 `blockagent.core.PortalPlanner` 算：10 格黑曜石(不含四角)、四角、門裡 2×3。
    - 四角原版不在乎是什麼，但施工要有地方貼著放(S4.4c 懸空檢查)，所以空著的角落用背包裡的一般方塊墊上(圓石、深板岩圓石、地獄石、黑石、石頭、深板岩、泥土、木板依序挑)；都沒有時用多出來的黑曜石。已經是實心方塊的角落不動。
    - 事前檢查：在終界回 `INVALID_ARGUMENT`(終界點不了地獄門)；防呆：給的座標是終界門框，或 16 格內有終界門框時不蓋，回 `INVALID_ARGUMENT` 並提示改用 `fill`(避免想開終界門卻蓋了地獄門、白白用掉黑曜石)；沒有打火石或火焰彈回 `MISSING_TOOL`；墊角方塊或黑曜石不夠回 `MISSING_MATERIALS`(附 `missing=`)；有格子被擋或懸空回 `PATH_BLOCKED`(附 `skipped_at=`)。門已經亮著時直接 `OK done note="already lit"`。
    - 蓋框用和藍圖相同的施工(`BuildTask`；創造模式有指令權限時用 `CommandBuildTask`)，門裡的天然方塊先清掉，設計裡的格子不拿來墊腳；規矩和 Baritone mixin 透過 `TaskRunner.build()` 看到這個內含的施工任務。蓋好後拿打火石(沒有就用火焰彈)點構得到的框塊朝門裡的那一面(原版門框裡任何一格起火都會亮；底框朝上優先，站在框頂時點頂框朝下)，構不到就走近；最多試 3 次、每次等 2 秒門亮起來。點火照 S7.3d 檢查。點火和下框架期間，框架和墊角不准尋路、脫困拆掉(`RULE_PROTECTED_BLOCK kept by the portal being lit`)。
    - 門亮了但自己站在框頂(高於底框 1.5 格以上)：暫時把 Baritone 的 `maxFallHeightNoWater` 放寬到 6 走下來，結束或被打斷時還原；2 秒走不了就照樣完成，附 `note="still on top of the frame; goto the ground nearby"`。
    - 結果：`portal=<門裡最下面那格> axis=<x|z> lit=true`。點了沒亮回 `INVALID_ARGUMENT`(門裡要空、10 格黑曜石要齊)。
  - **enter**：`x,y,z` 是傳送門的任一格(地獄門往下找到那一欄最底下站得進去的格子)，省略時找 16 格內最近的亮著的地獄門或終界門。有傳送門冷卻回 `INVALID_ARGUMENT`(附 `portal_cooldown`)；找不到回 `NOT_FOUND`。
    - 只有這個任務期間 Baritone 准許穿過傳送門方塊(S1.4 `blocksToAvoid`)。走進門格後放開所有按鍵站著；被推出門外就再走回去；站了 15 秒還沒換維度回 `TIMEOUT`。
    - 換到另一個維度時結束：`from=<原維度> dim=<新維度> arrived=<抵達點> left=<出發點> linked_xz=<抵達點在原維度的對應 x,z>`(地獄乘 8、主世界除以 8)，附提示把兩邊的門連同維度記進記憶、先走出門再做下一件事。
  - **fill(終界門)**：`x,y,z` 是門框附近任一格(找它 4 格內的門框)，省略時找自己 16 格內的門框。純邏輯 `blockagent.core.EndPortalPlanner` 從門框位置與朝向(原版門框朝內，已用 `javap` 確認 `StrongholdPieces$PortalRoom` 套用方位翻轉後四排都朝門心)找出最完整的一圈 5×5 去四角、門心與空門框。
    - 事前檢查：找不到門框回 `NOT_FOUND`(提示 `find_blocks type=end_portal_frame` 後走近)；門已經亮著直接 `OK done lit=true note="already lit"`；圈上缺門框回 `INVALID_ARGUMENT`(附 `frames=N/12 missing_at=`)；終界之眼少於空門框數回 `MISSING_MATERIALS`(附 `missing=ender_eye:N`，創造模式有 1 顆就夠)。
    - 執行：每次挑最近的空門框，構不到就讓 Baritone 走到 2 格內；拿終界之眼點門框頂面(原版 `EnderEyeItem.useOn` 只對 `eye=false` 的門框生效，伺服器嵌滿 12 顆時把 3×3 換成 `end_portal`)，等 10 tick 伺服器確認，每格最多 3 次。嵌滿後等 2 秒門亮起來，結果 `portal=<門心> eyes=12/12 filled=<這次嵌的> lit=true`，附提示把門的位置記進記憶。嵌滿了門卻沒亮回 `INVALID_ARGUMENT`(門框要朝內)。
    - 規矩：終界之眼不是方塊物品、也不在 S7.3c 的工具清單裡，所以嵌進別人或要塞的門框照原版放行(S7.3c)。
  - **enter(終界門)**：Baritone 1.20.0 把 `end_portal` 當成走不進去的方塊(`MovementHelper.canWalkThroughBlockState` 回 NO、`avoidWalkingInto` 也列著，已用 `javap` 確認)，所以先讓 Baritone 走到門心 3 格內，水平 3.6 格內、高低差 1.5 格內時停下 Baritone，自己面向門心按住前進加跳(從地上跳上 13/16 高的門框，再往前掉進門裡)。換到終界結束：`from= dim=the_end arrived= left=`，附提示「回家只能靠打倒終界龍後出現的門」；按了 5 秒沒換維度回 `TIMEOUT`。被反射打斷時放開按鍵，恢復後重新走近。
- **S4.2l 釀造台(`brew`)**(2026-11-30，生存進程釀造階段)：[M2.2, M2.8, M2.9, M5.3]
  - 繼承 `ContainerTask`，接受 `BrewingStandMenu`(已用 `javap` 確認建構順序：槽位 `0`–`2`=瓶子、`3`=藥材、`4`=燃料；`getBrewingTicks()`=剩餘釀造 tick、`getFuel()`=剩餘燃料次數)。26.3 的釀造改成資料配方(`minecraft:brewing`，jar 內建 280 條：`input` 瓶子+藥水、`reagent` 藥材、`output` 產物)，`Recipes` 一併解析，事前檢查與預告產物都照配方算；燃料是帶 `BREWING_FUEL` 組件的物品(原版只有烈焰粉，一份 20 次)。客戶端會同步 `BREWING_INPUTS`、`BREWING_REAGENTS` 屬性集，格子的 `mayPlace` 在客戶端可用。
  - **`action="brew"`(預設)**：`ingredient` 必填，不是任何配方的藥材回 `INVALID_ARGUMENT`。能釀的瓶子是背包(含副手)裡照配方能被這個藥材釀成別的東西、且符合 `match`(S4.2d，例如 `water`、`awkward`)的瓶子；一瓶都沒有回 `MISSING_MATERIALS`，提示這個藥材能釀哪些基底(要水瓶時加上「用 `use_item` 拿玻璃瓶對水源裝水」)。`count`(1–3)省略時用全部能釀的瓶子、最多 3 瓶；不夠回 `MISSING_MATERIALS`。缺藥材回 `MISSING_MATERIALS`。
    - 找台：給 `x,y,z` 時驗證為釀造台；省略時掃 32 格內的釀造台，只挑方塊狀態三個瓶子格都空的(`WorkstationPolicy.selectBrewingStand`：自有優先，同層取最近)；都放著瓶子時，背包有釀造台就放一座(同 `smelt` 放熔爐)，沒有就回 `NO_STATION`(附 `busy=`，提示先 `take`)；附近一座都沒有且背包沒有回 `NO_STATION`(提示用烈焰棒+3 圓石合成)。
    - 開啟後依序：(1) 瓶子格有東西、正在釀或藥材格放著別的藥材時，關閉並回 `NO_STATION`(附當下狀態)，不動別人的東西；(2) 剩餘燃料為 0 且燃料格空時放 1 個烈焰粉，背包沒有回 `MISSING_MATERIALS`；(3) 放入 `count` 瓶；(4) 藥材格空時放 1 個藥材(已經是同一種藥材就不再放)；(5) 等待，由純邏輯 `WorkstationPolicy.brewState` 判斷：放進去的瓶子都變了就算完成，瓶子被拿走或釀到一半停了回 `INTERRUPTED`(提示 `take`)，40 tick 內沒開始釀就收回瓶子與藥材回 `INVALID_ARGUMENT`。完成後把瓶子格移回背包，回報 `stand=`、`brewed=`(每瓶產物)、`fuel=`(剩餘次數)，自己放的台另附 `placed_stand=`，背包滿取不完時附 `note=`。開工回覆附 `bottles=` 與 `expect=`(照配方預告的產物)。
    - 釀造期間介面一直開著；被反射打斷時照 `ContainerTask` 重新走回、開啟、同步後繼續等(回來時瓶子已經變了也算完成)。
  - **`action="list"` 與 `action="take"`**：給 `x,y,z` 時驗證為釀造台，省略時用 32 格內最近的(自有優先)。`list` 回報 `bottles=`(三格)、`ingredient=`、`fuel_item=`、`fuel=`、`brewing=`，釀造中另附 `progress=` 與 `left_sec=`；`take` 把瓶子格移回背包，回報 `took=` 與取完後的狀態，背包滿時附 `note=`。
  - 釀造是多步配方鏈：例如抗火要先「水瓶+地獄疙瘩=粗製藥水」，再「粗製藥水+熔岩球=抗火」，每一步各呼叫一次 `brew`；不自動展開配方鏈(S4.1)。
- **S4.2m 丟終界之眼找要塞(`use_item(item=ender_eye)` 不給座標)**(2026-11-30，生存進程終界階段)：[M2.1, M2.2, M1.2]
  - 已用 `javap` 確認原版行為：`EnderEyeItem.use` 視線正對 `end_portal_frame` 時回 PASS 不丟；否則伺服器 `findNearestMapStructure(EYE_OF_ENDER_LOCATED, 玩家位置, 100, false)`，找不到(地獄、終界、沒有要塞的世界)回 CONSUME，**不丟也不扣眼睛**，客戶端卻一律回成功。找到才在玩家 `(x, y+0.5, z)` 生成 `EyeOfEnder`：水平距離 >12 格時目標是「往要塞方向 12 格、上升 8 格」，≤12 格直接飛向要塞定位點(往下鑽)；初速 0、水平速度一直指向目標，所以**水平路徑是直線，方向精確，跟玩家看哪裡無關**(不需要「瞄準投擲」)。飛 80 tick 消失，`nextInt(5) > 0` 時(80%)掉成物品，否則碎掉。要塞定位點是起始區塊，不是門框房。
  - 不新增工具也不加參數：比照 `use_block` 讀書台，開短任務 `EyeThrowTask`(工具最多等 20 秒，跟 `use_block` 一樣不帶 `replace`/`wait_sec`，有任務在跑回 `BUSY`)。丟出後 20 tick 內自己旁邊沒出現新的眼睛，回 `NOT_FOUND`(提示到主世界丟)。之後每 tick 記眼睛位置直到消失；消失後 10 tick 內原地出現終界之眼掉落物算 `dropped`，否則 `shattered`；掉落物落地後在水平 16 格、高低差 4 格內就走過去撿(最多 10 秒)，撿到算 `picked_up`。
  - 結果：`item=ender_eye from=<生成點> end=<最後位置> dir=<八方位> bearing=<度數，0=北、順時針> dove=<true|false> outcome=<picked_up|dropped|shattered>`，再加：
    - `dove=true`(終點比起點低，到了)：提示 `find_blocks type=end_portal_frame` 後走過去。
    - 還沒有估計位置：`side=x,z`，從起點往飛行方向右手邊偏 150 格的點，讓 AI 直接 `goto` 過去丟第二次(沿同一條線再丟交叉不出來)。
    - **交叉的門檻與後果**(2026-11-30 試玩發現：原本夾角門檻 5°，要塞在約 1850 格外時兩次只差 4.6°，交叉不出來，AI 一直往旁邊走；使用者決定改成 1°)：兩次起點相隔 ≥64 格、夾角 ≥1°、交點在兩個起點前方才給 `est`。往旁邊走 150 格時夾角約 atan(150 / 要塞距離)，所以要塞在約 8600 格內一定交叉得出來，第一圈要塞(離原點 1280–2816 格)都在範圍內。會交叉不出來、照舊回 `side` 的情況：要塞超過約 8600 格；AI 沒走到 `side` 而是沿方向線走過去再丟(兩次幾乎同一條線)；兩次指向不同的要塞(交點通常在背後)。夾角越小 `est` 越不準(誤差大致與距離成正比)，靠走到 `est` 附近再丟一次修正，那時夾角變大就準了。
    - 跟這個世界上一次丟擲交叉(純邏輯 `blockagent.core.EyeTrack`，門檻見上一項。出生點附近離第一圈的三座要塞差不多遠(從原點看彼此相隔約 120°)，走一段眼睛可能改指另一座，交叉出的 `est` 就不準；不另外判斷，AI 照提示走到 `est` 再丟一次，沒有 `dove=true` 就跟這一次交叉出新的 `est`(使用者決定，2026-11-30：規則簡單，靠第三次丟確認)。模組只記上一次丟擲，每次都拿最新的兩次交叉，更早那次(可能指向另一座)自然不用；眼睛永遠指向最近的一座，只有在離兩座差不多遠的分界線附近才會換來換去，AI 往 `est` 走會離開分界線，連續兩次就會指向同一座，最多多走一趟)：`est=x,z`(要塞估計位置)與 `est_nether=x,z`(地獄對應座標，x、z 各除以 8)，提示 AI 用 `memory_write` 記下來、很遠可以走地獄。模組不自動寫記憶(記憶全由 AI 管)。上一次丟擲只記在記憶體，換世界才清；去地獄來回不清。
  - 典型流程 3 次：第 1 次看方向 → 走到 `side` 丟第 2 次得 `est`(要塞在約 8600 格內，而且兩次指向同一座時) → 走到 `est` 附近丟第 3 次確認 `dove=true`；每次約 80% 撿得回來。
  - 已知限制：`goto` 單次上限 10 分鐘(S4.3)，很遠時要多呼叫幾次；AI 不會開船，跨海可能 `PATH_BLOCKED`；要塞的磚牆是 `owner=other` 不能拆(S7.3)，只能走走廊、木門與門框房入口的鐵柵欄空洞(`SmallDoorType.GRATES`，中間 1×2 是空的)，鐵門要自己 `use_block` 按按鈕。
- **S4.2n 瞄準射擊與投擲(`shoot`)**(2026-11-30，生存進程「終界之後」的前置底層能力；草稿，待審閱)：[M2.1, M2.2, M5.1, M5.2]
  - 目的：讓 AI 自己決定射或丟什麼、往哪裡射，不必依附在戰鬥反射裡。射終界水晶、丟終界珍珠移動或脫困、丟噴濺/滯留藥水(例如用虛弱藥水治殭屍村民)、射木按鈕或標靶、用雪球打烈焰使者，都走這一個工具。終界龍的戰術另寫規格，這裡只提供射擊能力。
  - 參數：`shoot(item, target?, x?,y?,z?, match?, count=1)`。
    - `item` 必填，用來決定彈道，模組不從背包猜要用什麼。可用：`bow`、`crossbow`、`trident`、`snowball`、`egg`、`ender_pearl`、`splash_potion`、`lingering_potion`、`experience_bottle`；其他物品回 `INVALID_ARGUMENT`。`match` 照 S4.2d 挑同 id 的物品，例如 `splash_potion` 加 `match=weakness`。用弓或弩時，`match` 篩的是弓或弩本身；箭照原版順序取用(副手優先，其次背包)。
    - `target`(entity id，或種類加最近，跟 `attack` 一樣)和 `x,y,z`(方塊)兩者要給、而且只能給一種，都給或都沒給回 `INVALID_ARGUMENT`。目標要在 64 格內。
    - `count`(1–16)：最多射/丟幾發。目標是生物或水晶時，目標死了或消失就提早結束。`ender_pearl` 只能是 1。
  - 只發射一次的物品在一個 tick 內放出，跟玩家自己丟一樣；弓、三叉戟要長按蓄力，弩要先上箭。全部開成背景任務 `ShootTask`，工具最多等 30 秒，跟 `use_item` 丟終界之眼一樣不帶 `replace`/`wait_sec`；有其他任務在跑回 `BUSY`。被反射打斷時放開按鍵直接結束，回報已經發射幾發，不會在反射結束後自己接著射。
  - **彈道**(已用 `javap` 確認，純邏輯擴充 `blockagent.core.Ballistics`)：每種投射物用一組參數模擬 `{初速, 重力, 阻力 0.99, 每 tick 順序, 仰角偏移}`。
    | 物品 | 初速(格/tick) | 重力 | 每 tick 順序 | 仰角偏移 |
    |---|---|---|---|---|
    | 弓(滿弓 20 tick) | 3.0 | 0.05 | 先移動，再乘阻力、扣重力(`AbstractArrow`) | 0 |
    | 弩(上箭) | 3.15 | 0.05 | 同上 | 0 |
    | 三叉戟(長按 ≥10 tick) | 2.5 | 0.05 | 同上 | 0 |
    | 雪球、蛋、終界珍珠 | 1.5 | 0.03 | 先扣重力、乘阻力，再移動(`ThrowableProjectile.tick`) | 0 |
    | 噴濺、滯留藥水 | 0.5 | 0.05 | 同上 | 往上 20° |
    | 經驗瓶 | 0.7 | 0.07 | 同上 | 往上 20° |
    - 出發點都是眼睛往下 0.1 格。原版每次另有約 1° 的隨機散布，模擬不了，所以結果附預測落點和實際落點。
    - **射手速度**(已用 `javap` 確認 `Projectile.shootFromRotation`)：出手速度是「視線方向 × 初速 + 射手的移動速度」。水平一律加；垂直只在射手不在地上時才加。弩例外：`CrossbowItem.shootProjectile` 照視線方向直接 `shoot`，不加射手速度，所以弩不必補償。射手的移動速度用伺服器的 `ServerPlayer.getKnownMovement`，這是伺服器從客戶端移動封包記下的位移(`setKnownMovement`)；坐在載具上時改用載具的速度。客戶端用自己這一 tick 的位移(`position − xo/yo/zo`，也就是剛送出去的那個封包)來估計。給定目標，`Ballistics` 從不加速度的解開始，模擬「視線 × 初速 + 射手速度」，看實際落點偏了多少，再修正 yaw 和仰角，最多迭代 4 次；偏差小於 0.1 格就停。這部分是純邏輯，戰鬥系統(S9.1b)也用同一套。
    - `shoot` 在陸地上還是先停下 Baritone、放開移動鍵，等水平速度降到 0.01 以下(最多 5 tick)再發射。這個工具的用途不需要邊走邊射，停下來最多花 0.25 秒，就只剩原版本身的散布。停不下來時(在水裡、在冰上滑)不等，直接用當下的速度補償。
    - **水**：模擬每走一步都看那一格有沒有水，有水就換成水裡的阻力：箭 0.6(`AbstractArrow.getWaterInertia`)、三叉戟 0.99(`ThrownTrident`)、丟擲物 0.8(`ThrowableProjectile.applyInertia`)。這樣從岸上往水裡射(例如打溺屍)、從水裡往外射都算得對；保護檢查(S7.7)也用同一套模擬。
    - 仰角先試低弧線(現有的 -60° 到 45°)，路線被方塊擋住再試高弧線(45° 到 85°)，可以從牆後面拋過去。兩種都打不到(太遠)回 `INVALID_ARGUMENT`，附 `max_range=`(這種物品在這個高低差下最遠打得到的水平距離)；兩種都會先撞到別的方塊回 `PATH_BLOCKED`，附 `blocked_at=`(低弧線先撞到的格子)。模組不自己換位置，換位置由 AI 決定(S4.1)。
    - 瞄準點：生物或水晶用碰撞箱中心，並且跟 `Bow.aim` 一樣只預測水平移動的前置量；方塊用那一格朝向自己、看得到的面的中心，頂面看得到時優先瞄頂面(珍珠落點要站得上去)。給方塊時，模擬出來第一個撞到的必須就是那一格，不然算被擋。
  - **各物品的細節**：
    - **弓**：背包要有箭(創造模式不用)。拉滿 20 tick 才放，拉弓期間每 tick 重新瞄準；照原版放開使用鍵(`releaseUsing`)。
    - **弩**：已經上箭就直接射。沒上箭時長按到 `CrossbowItem.isCharged`(時間照物品的 `getChargeDuration`，有快速上弦會比較短)，放開再按一次發射。只射箭；已經裝了煙火的弩，或副手拿著煙火(上弦時會先拿到煙火)，回 `INVALID_ARGUMENT`。
    - **三叉戟**：長按 ≥10 tick 才放；附魔激流(`riptide`)的三叉戟回 `INVALID_ARGUMENT`(會把自己射出去)。沒有忠誠附魔時，三叉戟會插在落點，結果附 `trident_at=` 並提示走過去撿；有忠誠的等它飛回來，最多等 3 秒。
    - **雪球、蛋、經驗瓶**：按一下就丟出去。
    - **終界珍珠**：只能瞄方塊(`x,y,z`)，給 `target` 回 `INVALID_ARGUMENT`。原版會扣 5 點血(已確認 `ThrownEnderpearl` 傳送後 `hurtServer` 5.0)，另有 5% 機率生出終界蟎，而且有 1 秒冷卻(`useCooldown(1)`)。血量 ≤ 6 時不丟，回 `INVALID_ARGUMENT`。落點那一格上方 2 格要是空的；落點是岩漿、往下 4 格內都沒有實心方塊(例如終界的虛空邊緣)時也不丟，回 `INVALID_ARGUMENT`，附預測落點。傳送後回報 `teleported=<前>→<後>`，比較的是伺服器同步回來的位置。
    - **噴濺、滯留藥水**：效果分類是有害(`MobEffectCategory.HARMFUL`，例如虛弱、中毒、緩慢、立即傷害)時，預測落點附近不能有受保護的生物(S7.7)，自己也不能在範圍內。範圍照原版：噴濺是落點碰撞箱往外擴 4×2×4，而且距離 4 格內(`ThrownSplashPotion`)；滯留是半徑 3 的效果雲(`AreaEffectCloud.setRadius(3.0)`，會留一段時間)，所以多算 1 格，檢查半徑 4。違反時回 `RULE_PROTECTED_ENTITY`，附在範圍內的生物。有益的藥水不限制，可以丟給朋友回血；沒有有害效果的藥水砸到朋友也不算擋住(S7.7 的路線檢查一樣)。藥水看的是碎開的地方，在瞄準點 1.5 格內碎開就算到達，例如瞄殭屍腳下的地板會先砸到殭屍。
  - **不能當目標的**：受保護的生物(S7.7)回 `RULE_PROTECTED_ENTITY`。路線上的朋友不另外用直線擋，交給拋物線檢查(可以從頭上拋過去)：低弧線、高弧線都打不到，而且低弧線先碰到的是受保護的生物時，回 `RULE_PROTECTED_ENTITY`(附 `blocked_by=`)。終界使者、旋風人回 `INVALID_ARGUMENT`，因為原版牠們會閃開或彈回投射物(沿用 `Bow.canShoot`)。在水裡也可以射，水的阻力與自己的漂移照上面的彈道處理；箭在水裡飛不遠，打不到時照樣回 `max_range=`。
  - **終界水晶**(`end_crystal`，不是生物，但可以當 `target`)：打中就是 6 級爆炸(已確認 `EndCrystal.hurtServer` 呼叫 `explode(..., 6.0f, ...)`)。自己和受保護的生物都要在水晶 12 格外(6 級爆炸的傷害半徑是 12)，不然回 `INVALID_ARGUMENT`(自己太近，提示退到 12 格外)或 `RULE_PROTECTED_ENTITY`(別人太近)。水晶 10 格內(空氣中爆炸射線最遠約 10.4 格)有照 S7.3 不能破壞的方塊時，回 `RULE_PROTECTED_BLOCK`，附那一格。
  - 開工回覆：`OK running item= target=<id 種類|x,y,z> dist= arc=<low|high> flight_ticks= expect=<預測落點>`。
  - 完成：`shots=<發射數> hits=<命中數> last=<hit:<id 種類>|block:<x,y,z 面>|miss>`，`last` 是最後一發命中的生物、撞到的方塊，或者沒中；沒中時附 `landed=<實際落點>`。目標是生物時附 `target_alive=` 與 `target_hp=`。藥水另附 `splash=<實際落點> affected=<範圍內的生物種類>`，珍珠附 `teleported=`，射出的箭不會自動撿回來。判斷命中的方式：每 tick 追蹤自己射出的投射物實體(用 `getOwner` 比對，跟 `EyeThrowTask` 一樣記位置)，消失或停住的那一刻看它碰到什麼。
  - 跟 `use_item` 的分工：雪球、蛋、終界珍珠、噴濺/滯留藥水、經驗瓶、三叉戟這些會丟出去的物品，不給座標使用時一律回 `INVALID_ARGUMENT`，提示改用 `shoot`。原本 `use_item` 會照當下視角直接丟出，不經過保護檢查。終界之眼照舊由 `use_item` 處理(S4.2m)。
  - 戰鬥系統(S9.1b 的 `hunt`、自衛反射)有自己的弓弩戰術(包括邊走邊射，見 S9.1b「弓與弩」)，兩邊共用 `Ballistics`(含射手速度補償與水的阻力)和 `RuleGuard` 的路線檢查，彼此不互相呼叫。
- **S4.2o 終界龍戰(`hunt(target=ender_dragon)`)**(2026-11-30，生存進程「終界之後」)：[M2.1, M2.2, M5.2, M7.1, M7.3]
  - 目的：讓 AI 自己清掉終界水晶、打倒終界龍，拿到回家的出口傳送門。照 S4.1 的「單一目標」：清水晶由 AI 用現有工具一根一根做(`goto` 墊高、`break_block` 拆籠子、`shoot` 射水晶)，打龍是一個背景任務。不新增工具也不加參數：`hunt` 的目標是 `ender_dragon` 時改用這一節的打法，因為 AI 明講了要打的是龍(不是模組依現場猜)。
  - **已用 `javap` 確認的原版機制**(26.3)：
    - **階段**：`EnderDragon.DATA_PHASE` 會同步到客戶端(`onSyncedDataUpdated` 把客戶端的 `phaseManager` 換成同一個階段)，所以客戶端讀 `getPhaseManager().getCurrentPhase().getPhase()` 就知道龍在做什麼。編號照註冊順序：0 盤旋、1 飛近玩家、2 準備降落、3 降落、4 起飛、5 噴火、6 掃描、7 吼叫、8 衝撞、9 死亡、10 懸停。
      - 飛行：`HOLDING_PATTERN`(繞著柱子盤旋)、`STRAFE_PLAYER`(飛近玩家、吐龍火球)、`CHARGING_PLAYER`(直線衝向玩家)、`LANDING_APPROACH`、`LANDING`、`TAKEOFF`、`HOVERING`。
      - 停在噴泉上(`AbstractDragonSittingPhase`，`isSitting()=true`)：`SITTING_SCANNING` 找 20 格內的玩家，看到超過 25 tick 就 `SITTING_ATTACKING`(吼叫 40 tick)，再 `SITTING_FLAMING`(噴一次龍息 200 tick)，噴完回 `SITTING_SCANNING`；噴滿 4 次就 `TAKEOFF`。掃描 100 tick 都沒看到 20 格內的玩家時，150 格內有玩家就衝過去(`CHARGING_PLAYER`)，沒有就起飛。
      - 懸停(`HOVERING`)的 `isSitting()` 也是 true，但不是 `AbstractDragonSittingPhase`：箭照樣有傷害。這裡的「停著」只算上面三個停在噴泉上的階段，懸停算飛行。
      - 降落點是 `fightOrigin`(一般是 0,0)那一欄最高的方塊(`Heightmap.MOTION_BLOCKING_NO_LEAVES`)，也就是主島中間基岩噴泉的柱頂。`fightOrigin` 不會同步到客戶端，所以噴泉中心用龍上次停下來的位置；還沒看過龍停下來時，人在主島上(離 0,0 64 格內)就用 0,0，不然不走去等待區，原地射。
    - **部位**：客戶端的 `aiStep` 也跑 `tickPart`，每 tick 更新頭、脖子、翅膀的位置，並記下上一 tick 的位置(`xo`)，射箭的前置量用得到。攻擊部位時送的是部位的 entity id，伺服器用 `getEntityOrPart` 找到(`ServerGamePacketListenerImpl.handleAttack`)。
    - **哪裡打得痛**：打中頭(`head`，1×1)或脖子(`neck`，3×3)是全額傷害；打中身體、尾巴、翅膀只有 `傷害 / 4 + min(傷害, 1)`(`EnderDragon.hurt(ServerLevel, EnderDragonPart, DamageSource, float)`)。
    - **停著的時候箭沒用**：`AbstractDragonSittingPhase.onHurt` 對箭和風彈回 0 傷害，還把箭點燃彈開。停著時累積受到最大血量的 25%(200 × 0.25 = 50 點)就起飛(`SITTING_ALLOWED_DAMAGE_PERCENTAGE`)。
    - **碰到會受傷或被甩飛**(`aiStep`，龍最近剛被打過 `wasHurtRecently()` 時這兩項都暫停)：
      - 頭、脖子的碰撞箱往外擴 1 格，碰到受 10 點傷害(`mobAttack`，不分飛行或停著)。
      - 兩片翅膀的碰撞箱水平擴 4 格、上下擴 2 格、整個往下移 2 格，碰到的生物被往外推，水平速度 4 格/tick、往上 0.2(`Entity.push`)；龍在飛的時候另外受 5 點傷害，**停著的時候只推不傷**。水平 4 格/tick 的推力在空中可以把人甩出二十幾格，在終界等於被甩進虛空。推力是 `Entity.push`，只設 `needsSync`；玩家自己的客戶端要 `syncVelocity`(受傷時才設)才收得到速度封包(`ServerEntity.sendChanges`)，所以龍停著時翅膀推不動玩家，只有飛行中的翅膀會連傷害一起把人甩出去。
    - **龍息**：都是 `AreaEffectCloud`，粒子 `DRAGON_BREATH`、效果 `INSTANT_DAMAGE`，半徑與粒子都同步到客戶端(`DATA_RADIUS`、`DATA_PARTICLE`)。
      - 停著噴的：`SITTING_FLAMING` 第 10 tick 在「頭 + 頭相對身體的水平方向 × 2.5」那一欄往下找到的地面放一朵，半徑 5，持續 200 tick。
      - 龍火球(`DragonFireball`)：落地時 4 格內有生物就放在那隻生物身上，不然放在落點；半徑 3，600 tick 內慢慢擴大到 7。龍火球不在 `redirectable_projectile` 標籤裡，**打不回去**，只能閃。
    - **水晶回血**：每 10 tick 找龍的碰撞箱往外擴 32 格內最近的終界水晶，有的話龍回 1 血(`checkCrystals`)。
    - **柱子與籠子**(`EndSpikeFeature`)：10 根黑曜石柱圍在半徑 42 格的圈上，高度 76 + 3 × 編號(0–9 打亂)，半徑 2 + 編號 / 3；編號 1、2 的兩根(柱頂 y=79、82，第二、第三矮)有鐵柵欄籠：柱頂往上 4 層、水平 5×5 的外殼(含頂蓋)。水晶放在柱頂中心的基岩上，旁邊有火。
    - **龍破壞不了的方塊**(`#minecraft:dragon_immune`)：基岩、黑曜石、哭泣黑曜石、終界石、鐵柵欄、終界門框、終界門、折躍門等。其他方塊(例如自己墊高用的圓石、泥土)龍飛過去會直接撞掉。
  - **規矩：籠子的鐵柵欄**(使用者決定，2026-11-30)：比照地獄疙瘩(S7.3a `natural_in_dimension`)，`iron_bars` 在終界算天然，在 `natural_blocks.json` 加 `"minecraft:the_end": ["minecraft:iron_bars"]`。終界裡會自然生成鐵柵欄的只有這兩個籠子(終界城、終界船都沒有)；代價跟地獄疙瘩一樣，朋友在終界放的鐵柵欄分不出來。規矩簡單好解釋，模組不必另外判斷「是不是柱頂的籠子」。不改的話，這兩顆水晶拆不了籠子也射不到(S4.2n 的水晶檢查會因為 10 格內有別人的鐵柵欄而擋下)，龍一直有水晶可以回血。
  - **清水晶(AI 用現有工具)**：
    - `get_surroundings` 在終界加一行龍的狀態(`dragon id= hp= phase= pos=`，龍不再列在 mobs 裡)，以及每顆水晶一行 `end_crystal id= pos= caged=true|false` 加方向距離(水晶所在那格周圍 5×5 的外圈與上方有鐵柵欄就算 `caged`)。不受 `radius` 限制：`end_crystal` 的追蹤距離是 16 個區塊(已確認 `EntityTypes`)，主島附近看得到整圈柱子。
    - 沒被圍住的：照 S4.2n 用 `shoot(item=bow, target=end_crystal)`，退到 12 格外、看得到就能射。
    - 被圍住的：`goto` 到柱子旁、跟籠子同高的格子，讓 Baritone 自己墊高(`allowPlace=true`，用身上的圓石、泥土這類墊腳方塊；T22 `pillar` 已確認帶 `y`、`range=0` 的 `goto` 會墊方塊上去)，再用 `break_block` 拆掉朝外那一面的鐵柵欄，下來退到 12 格外用 `shoot` 射。射得到與否交給 `shoot` 的彈道檢查，被擋時 AI 換位置(S4.1)。
  - **打龍(`hunt(target=ender_dragon)`)**：
    - 找目標：目標是 `ender_dragon` 時不受 48 格限制，找整個已載入範圍。
    - 開始前檢查：不在終界回 `INVALID_ARGUMENT`；找不到龍回 `NOT_FOUND`(提示龍可能已經被打倒，出口門在主島中間)；沒有劍或斧頭、也沒有弓和箭時回 `MISSING_TOOL`。還有水晶時照樣開打，但開工回覆附 `crystals_left=N caged=M` 和提示「`hunt` 不會射水晶，要先用 `shoot` 清掉」(只提醒不擋：拆不到的水晶不該讓整個通關卡死；REVIEW R46)。
    - 開成背景任務 `DragonTask`，不走 `Combat` 的一般流程(龍的分類仍是 S9.1b 的「避開」，一般自衛不打牠)。每 tick 依龍的階段決定做什麼，戰術名稱記進 `hunt_tactic`：
      1. **飛行時**(`dragon_flying`)：有弓和箭時射龍：看得到頭或脖子就瞄頭，否則瞄最近看得到的部位，彈道與保護檢查用 `Ballistics` 與 S7.7 的拋物線檢查，前置量用那個部位上一 tick 的位移。沒有弓時站在等待區等牠降落。
      2. **衝過來時**(`CHARGING_PLAYER`，或 `STRAFE_PLAYER` 而且龍頭在 24 格內朝自己飛)：照 S9.1b 閃箭的方法側移衝刺，把「龍頭與翅膀擴大後的碰撞箱沿速度方向掃過的範圍」當成要閃的線(`dodge_dragon`)。拉弓中就收弓。
      3. **龍火球**：把飛向自己的 `DragonFireball` 當成直線飛的投射物，照 S9.1b 的閃法閃開(`dodge_dragon_fireball`)，不打、不舉盾(打不回去，落地的雲才會傷人)。
      4. **停在噴泉上時**(`isSitting`，`dragon_perched`)：收弓，走到打得到頭或脖子的格子用近戰打。站的格子要同時符合：
         - 打得到：眼睛離頭或脖子的碰撞箱 ≤ 3 格(玩家攻擊距離)。
         - 碰不到：不在頭、脖子擴 1 格的範圍(10 點)。翅膀擴大後的範圍停著時推不動玩家(見上)，不必避開；龍在飛的時候(包括懸停以外的低飛掠過)才避開。
         - 不在龍息裡：現有龍息雲的範圍，加上 `SITTING_ATTACKING` 與 `SITTING_FLAMING` 期間「頭 + 水平方向 × 2.5、半徑 5」預測噴出的範圍，落腳點照 ARCHITECTURE §4.2 離雲邊 ≥ 1.5 格(2026-11-30 改：原本多算 0.5 格，太貼雲邊，REVIEW R44)。
         - 站得住、離虛空邊緣夠遠(見下方「站位」)。
         找不到這種格子時，站到最近的安全格等。一刀一刀照 S9.1b 的近戰冷卻打，不跳劈(跳起來容易碰到頭、脖子的範圍)。吼叫、噴火的時候頭前方整片都在預測的龍息裡，站脖子側面打。打滿 50 點龍就會起飛，結果回報裡記 `perch_damage=`。
      5. **站位**(全程)：龍的部位位置每 tick 由客戶端的 `aiStep` 更新(`tickPart`，已確認)。離目的地超過 4 格交給 Baritone 走，近了每 tick 在原地和 8 個方向中挑一步，扣分：龍息雲(現有的與預測的)、翅膀範圍、離虛空邊緣(往下到世界最低點都沒有方塊的那一欄)24 格內(越近扣越多)。等待區是噴泉中心水平 8–20 格的地面，飛行時沒事做就待在那裡；閃避後離開不到 6 格就原地射，不走回去。等待點避開龍息(離雲邊 2 格以上，沿圈找)，直走會穿過龍息時自己按鍵繞開，不交給 Baritone。龍在飛或停著都照 ARCHITECTURE §4.2：落腳點離雲邊 ≥ 1.5 格，離雲邊 < 1 格就先走開(`keep_off_breath`)，跟 `breath_avoid` 反射用同一份數值(2026-11-30 改：原本飛行 1 格、停著 0.5 格，跟反射不一致，REVIEW R44)。虛空邊緣扣分是所有按鍵走位共用的規則(ARCHITECTURE §4.2)，不只龍戰。站的地方已經在龍息、翅膀或龍頭的範圍裡時，別的都先停，往離雲中心(或龍的身體)遠的方向衝刺出去。離虛空的距離用客戶端的高度圖(`WORLD_SURFACE` 到世界最低點的那一欄)每 20 tick 算一次，還沒載入的區塊不算虛空；近戰走位用同一份(`HazardScan.voidDistance`)。
      6. **血量**：血到停手線時暫停進攻，站到安全格吃東西，回到回來線再打(停手線、回來線與吃什麼照 ARCHITECTURE §5.1、§5.3；龍算一隻，取龍咬扣護甲與龍息一下較痛的。2026-11-30 改：原本固定 ≤ 10 / ≥ 16)，每次開始吃記一筆 `hunt_eat`(吃什麼、當時血量與飢餓度)；沒有東西吃回 `INTERRUPTED`(附 `dragon_hp=`)。龍不算撤退反射的威脅(見下方「跟其他反射的關係」)，所以低血量由這個任務自己處理。
    - 開工回覆：`OK started task=hunt target=ender_dragon id= dragon_hp= crystals_left=N [caged=M] [hint=...]`。
    - 進度：`task_progress` 附 `dragon_hp=<血>/<最大> phase=<階段> crystals_left=N hits= arrows= perch_damage= tactics=`。龍掉血、階段改變、自己移動，或刻意站著(等龍飛近、拉弓、砍、吃東西、等出口門)都算有進展(S4.3「多久沒進展」)，脫困反射不會把等待當成卡住(實測主島龍戰時盤旋期間站著等 10 秒就觸發過 `unstuck`)。時間上限 20 分鐘(一般任務 10 分鐘；龍會飛走盤旋很久，打一場常超過 10 分鐘)。
    - 龍飛遠會暫時離開客戶端的追蹤範圍，飛回來時客戶端是新的物件(同一個 id)：任務跟著換，不見的時候站著等(`dragon_out_of_view`)，60 秒都沒回來才回 `NOT_FOUND`(實測：主島龍戰盤旋時，舊做法一看不到就結束任務)。
    - 結束：龍進入 `DYING` 或死亡後消失算打倒，等最多 15 秒讓出口門亮起來，回 `OK done killed=true exit_portal=<噴泉中心> gateway=<新折躍門的位置，看得到的話>`，附提示：「用 `portal(action=enter)` 走進出口門回主世界(回到重生點)」。中途被反射打斷照一般任務暫停、恢復。
  - **終界使者**：終界有大量終界使者，原版看著牠的頭就會激怒牠(S9.1b 的中立)。這一版不讓模組控制視線躲開；要不要戴雕刻南瓜(`equip slot=head`)由 AI 自己決定，提示詞與 `hunt` 開工回覆都不教玩法(ARCHITECTURE §1.3，2026-12-01 拿掉原本的戴南瓜提示)。
  - **龍息避開(新反射 `breath_avoid`，保命類)**：不限於龍戰任務，終界裡任何時候站進龍息雲(粒子是 `DRAGON_BREATH`、不是 `isWaiting`、水平距離 < 半徑、腳在雲的高度 0.5 格內)就觸發：暫停任務，走到離雲邊 ≥ 1.5 格的落腳點，離雲邊 ≥ 1 格才結束並恢復任務(ARCHITECTURE §4.2)。尋路時龍息雲範圍內的落腳格不能走(S1.5)。2026-11-30 改：原本出雲(邊距 0)就結束、尋路只乘 10，人停在雲邊，龍火球的雲每秒擴大約 0.13 格又把人罩住，三段共掉 40 多血(REVIEW R44)；「比照 `on_fire` 離開火」不成立，火不會變大。
  - **跟其他反射的關係**(`Threats.isThreat` 對龍回 false，自衛挑目標時也跳過龍)：
    - 終界龍不觸發 `self_defense`(原本「避開」是往 24 格外跑，對會飛、會衝的龍沒用，還可能跑向虛空邊緣)，也不算 `retreat` 的威脅、`hostile_near`、`danger_rising` 與尋路繞怪(`DangerZones`)。龍只由 `hunt(target=ender_dragon)` 處理；沒有在打龍時被龍撞到，照一般受傷事件回報給 AI。
    - 龍戰任務進行中，`self_defense` 照樣處理其他怪(例如被激怒的終界使者)，任務被暫停、恢復。
  - **這一版不做**：龍戰以外的時間主動閃龍(例如墊高拆籠子時龍衝過來)、床爆炸打法(S9.1 規定在會爆炸的維度不睡床)、復活龍、搭折躍門(要丟珍珠進只有 1 格的入口，S4.2n 的珍珠落點檢查會擋)、終界城與鞘翅、界伏蚌的漂浮。
  - **連帶修改**：`natural_blocks.json` 加終界的 `iron_bars`(S7.3a 已寫入)；`get_surroundings` 加 `end_crystal` 組與龍的狀態(`ender_dragon hp= phase=`)；S9.1 加 `breath_avoid`；S9.1b 的「避開」註明龍改由本節處理；提示詞只寫模組前提「`hunt(target=ender_dragon)` 不會射水晶，要先用 `shoot` 清掉」，不教打龍的玩法(ARCHITECTURE §1.3)。
  - 純邏輯放 `blockagent.core.DragonPolicy`：階段分類、近戰站位的幾何條件(打得到、碰不到、龍息範圍)、預測噴火位置、籠子判斷、等待區。龍息距離、虛空扣分、血量門檻改用共用的地形與危險、生存決策(ARCHITECTURE §3–§5)，不在 `DragonPolicy` 另寫一份。讀遊戲狀態、按鍵、瞄準的在 `game.combat.DragonFight`，任務是 `game.tasks.DragonTask`。
- **S4.2a** 工具整併(使用者決定，2026-11-23，`docs/REVIEW.md` A7)：`preview_build` 併入 `build_wall`/`build_house`/`build_blueprint` 的 `dry_run`(唯讀、暫停時也能用，阻擋明細用 `offset` 分頁)；`chest_put`、`chest_take` 併成 `chest(action=list|put|take)`。`memory_*` 和 `list_reflexes`/`set_reflex` 保持獨立：依 `action` 改變必填參數的工具容易讓模型填錯，這兩組又不是重複的 schema。區域工具的兩個端點一律叫 `from`/`to`(`"x,y,z"`)；舊藍圖記下的 `corner1`/`corner2` 照樣讀得懂。
- **S4.2** 工具清單裡**沒有**：自動跟隨、自動幫忙、連線伺服器、切換世界、離開世界、執行指令、Baritone 指令轉送。`follow` 只在 AI 自己呼叫時才跟，不會因為看到朋友就自己開始。[M2.5, M2.6]
- 尋路避開怪物：Baritone `avoidance=true`，8 格內有敵對生物的路線成本較高(Baritone 內建排除沒生氣的終界使者、殭屍化豬布林和亮處的蜘蛛)。
- 挖方塊時(`break_block`、`clear_area`，以及 Baritone 的 `mine` 和尋路途中)不用劍：選工具以徒手為基準，速度一樣時不拿會耗損耐久的東西；Baritone 設定 `useSwordToMine=false`。Baritone 選工具的修正(`ToolSetMixin`，必要時從背包換一格上快捷列)只在 AI 執行中介入，暫停、待命時不動使用者的快捷列。

### 4.3 背景任務

- **S4.3** 高階命令和 `goto` 類的命令是**背景任務**：[M2.7, M2.10]
  - 工具呼叫開始任務後回傳 `OK started task=<name> <事前檢查的鍵值>`(S3.0c)。
  - 背景任務的工具都有可選的 `replace`(預設 `false`)和 `wait_sec`(0 到 120，**預設 30**；使用者決定，2026-11-23，A10：原本預設 0，模型漏帶時白白多一輪 `wait_events`)。大於 0 時，任務開始後依 `wait_events(task_only=true)` 的規則等到任務結束或逾時，把等到的事件接在 `OK started` 後面一起回傳；等不到時多一行 `WAIT task_running task=<name> <進度> waited=<秒>s [unstuck=N] | hint=wait_events task_only=true ...`。`0` 表示開始後立刻回傳。每次模型呼叫都要重送整段脈絡，省下一次 `wait_events` 呼叫就省下一次重送。
  - 任務一開始就結束時(例如創造模式一碰就碎、花草一下就打掉、那格本來就是空的)，工具的回應直接寫出結果(`OK done task=break_block pos=... state=broken hp=... food=... pos=...` 或 `ERR`)，不另外送 `task_done` 事件。
  - 同一時間只有一個任務。已經有任務在跑時，新命令回傳 `BUSY`；加上 `replace=true` 會取消舊任務，並在事件裡說明舊任務做到哪裡。坐在載具上不能開始會走路的任務，這個檢查在取消舊任務之前。
  - 反射(脫困以外)正在接手時不開始新任務，回 `BUSY reflex=<名稱>`、`hint=wait_events a few seconds until the reflex event, then try again`，免得跟反射搶 Baritone 和按鍵(docs/REVIEW.md H7)。換掉任務時，舊任務的脫困反射也一起結束。
  - 被反射暫停(自衛、進食)的期間不算進任務的時間上限和「多久沒進展」。恢復時每個任務自己接著做：重新打開熔爐、工作台、箱子(關掉畫面時合成格已清空，這一批重來；熔爐回到原本的階段)，重新拿起工具或食物，被帶離原處的先走回去；釣魚站不到岸邊就先走回去再拋竿。暫停、恢復出錯時任務以 `INTERNAL` 結束。
  - 任務狀態：`running` → `done` / `failed` / `cancelled`。結束時發出事件 `task_done`、`task_failed` 或 `task_cancelled`，內容包含：哪個任務、**做到哪裡**(例如 `mined=4/10`、`blocks=18/30`)、結果，最後附上自己的血量、飢餓度、位置和精簡時間(`hp=15/20 food=13/20 pos=x,y,z time=day`；2 分鐘內要換階段時再加倒數，例如 `time=day dusk_in=90s`)，AI 不必為此再呼叫 `get_self`。失敗和停止的事件照 S3.0d 接上 `| <原因> | hint=<下一步>`，錯誤碼寫在 `code=`。
  - 任務記下開始時的維度。中途換了維度(誤穿傳送門、被傳送)，原本的座標和目標都不適用了，除了 `portal(action=enter)` 以外的任務一律以 `INTERRUPTED` 結束，原因寫 `moved to another dimension (<維度>)`。
  - 每個任務有時間上限，預設 10 分鐘(`search=true` 的 mine 也算在內)，超過就是 `TIMEOUT`。
  - 每 15 秒發一次 `task_progress`，屬於合併類事件(S5.2)。任務結束時，還沒送出的 `task_progress` 會被移除，因為結果事件已經附上最後的進度。

### 4.4 開始前的檢查

- **S4.4** 每個高階命令都有 `preflight()`，在**送出任何動作之前**執行，只讀取狀態。檢查失敗就直接回傳錯誤，不會開始任務：[M2.9]
  - **配方資料**：從 26.3 客戶端 jar 內建的 `data/minecraft/recipe/*.json`(本機確認有 2,042 個)載入原版配方，自己計算所需材料，包括子配方(例如工作台需要的木板，木板需要的原木)。計算時只用背包裡**已經有**的東西。缺少的部分整理成 `missing` 清單回報，不會去採集。
  - 伺服器有自訂配方(資料包)時，原版配方可能不準。實際合成失敗時回傳 `failed` 並說明「伺服器的配方可能不同」。
  - `build_*`：數量 = 要填的格數；逐格用守門員檢查能不能放置。有不能放的格子就列出位置與原因。
  - **S4.4b** Baritone 建造遇到擋在位置上的**天然花草**(硬度 0、天然、守門員允許挖，例如花、蘑菇、矮草、高草。可替換的草也要先清：Baritone 開了 `buildIgnoreExisting`，不是空氣的格子都當成已經蓋好，不清的話那格會被跳過，2026-11-20 T13(b) 時好時壞發現)，算進要填的格數，並在事前檢查說明「會先清掉 N 格天然花草」。任務開始後先走過去把它們打掉，再開始蓋。原木、樹葉這類要花時間挖的方塊不自動清，照樣列在「略過」裡，由 AI 決定要不要先挖掉。[M2.8, M2.9]
  - **S4.4c** Baritone 建造的**懸空格子**(2026-11-20 試玩發現)：從「旁邊或下面有實心方塊(不是空氣、不可替換)」的要填格子開始，沿著要填的格子往外擴散，擴散不到的格子就是懸空，Baritone 找不到可以貼著放的面。這些格子事前就略過，並在事前檢查說明「略過 N 格懸空的…要先蓋下面一層或旁邊的支撐」；全部都懸空就回傳 `INVALID_ARGUMENT`，不開始任務。不再等到中途卡 30 秒才發現。[M2.9]
  - `mine`：工具等級用方塊的 `requiresCorrectToolForDrops` 和工具的 `isCorrectToolForDrops` 判斷。
- **S4.5** 任務**中途**被守門員擋下、找不到路、被打斷或失敗時，任務立刻結束，事件裡附上進度和原因(S4.3)。不會自己換別的方法繼續做，換方法由 AI 決定。打不開工作台、熔爐或箱子時，最近 3 秒內有動作被守門員擋下，就回報那個錯誤碼和原因，而不是 `NO_STATION`(2026-11-22 試玩發現被擋下卻回報「打不開」)。[M2.10, M1.6]
  - `build_*` 連續 30 秒都沒放下新的方塊(或清掉花草)，就當成卡住：`PATH_BLOCKED`，並列出還沒放的格子(最多 6 格)，提醒可以先清掉旁邊的東西或換位置再試。還沒放的格子寫成 `left=<格數> at=x,y,z;x,y,z:has_stone;...`，已經被其他方塊佔掉的(例如朋友放了別的東西)加上 `:has_<方塊>`。
- **S4.5a** `build_*` 的鷹架(2026-11-20 試玩發現：創造模式蓋屋頂一直卡住，要使用者提醒才會自己墊高)：[M2.4, M2.8]
  - Baritone 只從快捷列和副手拿可以墊腳的方塊(`acceptableThrowawayItems`，預設是泥土、圓石這類；`allowInventory` 關掉，不會翻背包)。只有建材時，高的地方走不上去。
  - 創造模式開始蓋之前，快捷列沒有可以墊腳的方塊，就從創造物品欄拿 64 個 `dirt` 放進快捷列的空格(跟 `creative_take` 同一條路，S4.6c)；事前檢查會說明。快捷列沒有空格就不拿，並說明太高的地方可能蓋不到。生存模式不自動準備，用背包裡現有的。
  - 創造模式任務進行中，自己放下、但不在目標裡的方塊都算這次的鷹架。蓋完或失敗時，先把鷹架**由上往下**拆掉再回報結果(拆的時候不准 Baritone 再墊新的方塊)；只拆還是自己的方塊。拆鷹架最多 30 秒，走不到的格子放棄，列在結果裡請 AI 用 `break_block` 拆。結果會寫「拆掉了 N 格墊腳的鷹架」。
  - 房子預留的門口會保護原有方塊。生存施工期間自己在原本空的門口放下的墊腳方塊，也會在回報結果前依同樣規則拆除。
  - 任務被停止、暫停或取消時不拆，進度文字寫「墊腳的鷹架 N 格還沒拆」。

### 4.5 只用正常的玩家操作

- **S4.6a** 所有動作都透過原版客戶端的途徑，例如 `MultiPlayerGameMode` 的方法、按鍵輸入、Baritone 的輸入覆蓋。不送自訂封包或改玩家座標。`sendCommand` 僅供 S4.6f 的方塊操作使用。創造模式的 `handleCreativeModeItemAdd` 只在 S4.6c 放行，`handleCreativeModeItemDrop` 一律擋下。[M2.4]
- **S4.6b** 模組送出的聊天只走 S6 的 ChatGateway，而且一律是 `sendChat`，不會是指令。[M2.4, M4.3]
- **S4.6c** 創造模式(使用者決定，2026-11-20)：創造模式的世界也要能玩。在創造模式裡，一般玩家都是從創造物品欄拿東西，所以這不算「憑空變出東西」。[M2.4]
  - `creative_take(item, count)` 跟原版創造物品欄的做法一樣：先改客戶端的背包格子，再呼叫 `handleCreativeModeItemAdd`。先補滿背包裡同樣的物品，再用空格；背包滿了就只拿到放得下的數量。
  - 守門員只在 `creative_take` 放東西的那一刻、而且目前是創造模式時，放行 `handleCreativeModeItemAdd`。`handleCreativeModeItemDrop`(從物品欄直接丟到地上)仍然一律擋下。
  - 只能拿創造物品欄裡有的東西(`CreativeModeTabs` 的搜尋分頁，不含管理員物品，例如指令方塊)。生存、冒險模式呼叫時回傳 `WRONG_GAME_MODE`。
  - 創造模式挖掉的方塊不會掉落。`mine` 的進度照樣算挖掉的格數，但開始前的檢查和完成時的訊息都會提醒 AI「背包不會增加」；開始前不檢查工具和背包空間。
  - 規矩(S7)在創造模式完全不變。
- **S4.6d** 飛行(使用者決定，2026-11-20)：AI 不飛。創造模式飛行中、要開始移動(Baritone 在跑，或目前任務需要移動)時，先關掉飛行，跟玩家連按兩下空白鍵一樣(`abilities.flying = false` 加 `onUpdateAbilities()`)，然後用走的。紀錄寫一筆 `stop_flying`。[M2.4]
- **S4.6e** 速度：移動一律由原版物理計算(Baritone 只按鍵，模組沒有任何改座標的程式)，所以每 tick 的位移不會超過走路的範圍。創造模式一碰方塊就碎，Baritone 每 tick 都可能挖掉一格，看起來很快，但這是原版允許的速度(使用者確認不需要放慢，2026-11-20)。注意：單人世界的伺服器不檢查房主的移動速度，創造模式也不檢查「移動錯誤」，所以「伺服器沒有警告」不足以證明正常，要用 T12(e) 的專用伺服器驗證。[M2.4]
- **S4.6f** 創造模式指令建造與單格操作。玩家目前是創造模式，且伺服器授權 `/fill … replace <原方塊狀態>` 時，`build_wall`、`build_house`、`build_blueprint`、`place_block` 和 `break_block` 自動使用此指令。工具回報操作結果，伺服器針對這些指令的原版執行回饋不會轉發給 AI。
  - 只處理有效範圍內已載入的座標，沿用守門員檢查。牆、房子和藍圖可填懸空格子，並直接替換或清除 S4.8c 允許動的方塊，無須背包材料、移動或搭鷹架；門照 S4.8a 用一般放置。
  - 單格放置使用方塊預設狀態，檢查該方塊能否留在該位置及有無實體阻擋。具特殊放置邏輯的物品與床仍走一般放置。單格拆除以空氣取代原方塊，維持創造模式的一般方塊無掉落行為。原本或要放的方塊有方塊實體(箱子、熔爐、告示牌、生怪磚…)的走一般操作，保留其原版處理方式。
  - 不在創造物品欄裡的管理員方塊(屏障、光源方塊、指令方塊…)不能用指令放，跟 `creative_take` 拿不到一樣(docs/REVIEW.md H5)。牆、房子和藍圖的設計裡有這類方塊或有方塊實體的方塊，或會用指令蓋掉有方塊實體的格子時，整個改用一般施工。
  - 每次送出只涵蓋連續且原狀態相同的合法目標，以伺服器方塊更新確認進度與所有權。模式、權限或維度改變，任務取消，或送出後 100 tick 未確認時停止，並回報結果及未完成位置。[M2.4, M2.8–M2.10]

### 4.6 記憶

- **S4.8** 記憶依世界分開存放在 `.minecraft/blockagent/worlds/<worldKey>/memory.json`：[M2.3]
  - `worldKey`：單人世界是 `sp-<存檔資料夾名>`(資料夾名有英數字和 `._-` 以外的字元時，把那些字元換成 `_`，再加上 `-<sha256(資料夾名)前 8 碼>`，例如「新的世界」和「我的世界」不會撞在一起)；直接連線的伺服器是 `mp-<sha256(位址)前 16 碼>`，位址先去空白、轉小寫、去掉結尾的點和預設埠 `:25565`(`host` 和 `host:25565` 是同一台；舊版用原字串算的資料夾已存在、新的還沒有時沿用舊的)；LAN 世界是 `lan-<sha256(LAN 廣播的 MOTD)前 16 碼>`(LAN 的埠每次都不同，所以不用位址)。
  - 內容是 key-value 文字，單個值最多 500 字，整份最多 16 KB。
  - 工作階段開始時，`get_self` 的回應會提醒「這個世界有 N 條記憶，用 memory_read 讀取」。
  - 已知限制：朋友的 LAN 世界如果 MOTD 改了，會被當成新世界。
- 所有權帳本(S7.4)也存在同一個資料夾，檔名 `ownership.json`。
- **S4.8a** `build_blueprint` 的 `create` 將藍圖存到本機的 `worlds/<worldKey>/blueprints`，記錄維度、絕對原點和相對構件，再檢查施工條件。LAN 的藍圖目錄另包含主機位址的雜湊。
- `dry_run=true`(`build_wall`、`build_house`、`build_blueprint` 的 `create`/`update`/`resume`)只預檢：回傳 `DRY_RUN design=<wall|house|blueprint> ...` 開頭的結果，接著一行 `work place=N dig=N demolish=N doors=N`、每層一行 `layer y=<y> existing=N buildable=N occupied=N unsupported=N unloaded=N`(開頭那行的 `buildable=` 是會動到的格子數，只挖不放的格子也算)、`missing=<缺料清單>`，以及每頁最多 32 格的阻擋明細(`- x,y,z block=<現場> why=<原因>`，下一頁 `next_offset=`)。藍圖可用新設計的 `origin`、`parts` 和可選的 `name`，或 `id` 加 `parts`/`add_parts` 預檢修改，`resume` 給 `id` 就好；房子可用新參數，或 `id` 加要改的參數預檢重算。預檢可在暫停或背景任務執行中使用；世界、背包、藍圖檔案與任務均維持原狀。正式開工會重新檢查。
  - 每個構件指定 `from`、選填 `to` 和 `block`。重疊格採用後面的構件，`air` 表示這格要空著(只挖天然方塊，S4.8c)，可用方塊屬性指定朝向等狀態。構件最多 256 個，構件體積總和與整體範圍各以 32,768 格為上限。
  - `resume` 在原維度依 ID 重讀藍圖和現場，已符合的格子免算材料，其他格子照 S4.8c 處理。缺料時回傳 ID 與缺料量，補齊後可以接著蓋。`list` 可在暫停時使用。
  - 有背景任務在跑而沒給 `replace=true` 時，`create`、`update` 和 `build_house` 先回 `BUSY`，不存檔也不改藍圖。藍圖檔先寫暫存檔再搬過去。施工完成時只更新還存在的紀錄：施工期間被 `delete` 的藍圖不會再出現。
  - 創造模式不用指令施工時，每種材料背包裡有 1 個就夠(放方塊不會用掉)。
  - 生存模式透過 Baritone 施工，並用玩家背包操作補給快捷列。具指令權限的創造模式使用狀態篩選指令。
  - **門**可以放進藍圖：構件寫門的下半格，例如 `spruce_door[facing=north,hinge=left]`，上半格由遊戲自己長出來，設計裡這格不能是別的方塊。門在其他格子都處理完之後，用一般放置(跟 `place_block` 同一條路)一格一格放，創造模式也一樣，不用指令。床和其他多格物品仍不支援。
- **S4.8b** `build_house`(使用者決定，2026-11-22：取代原本的 `build_box`。`build_box` 只蓋單一材料、沒有地板的方盒子，AI 選了斜坡就蓋成懸空的盒子；而 `build_blueprint` 要 AI 自己寫每個構件，幾乎不會被用到)。一個呼叫蓋好一間能住的房子：[M2.2, M2.8, M2.9]
  - `from`、`to` 是外牆的兩個對角，y 是**屋內站立高度**(兩個 y 不同時取低的，地板與填平層在 `y-1`)。外牆最小 5×5、最大 15×15。`height` 是室內淨高(站立層到屋頂下一格)，預設 4，範圍 3–8。
  - 材料：`material` 是牆；`floor` 選填，指定時整層鋪滿地板並補下方空隙，省略時保留原本的天然實心地面、只對低窪凹洞與非實心表層用 `material` 補平到 `y-1`；`roof` 是屋頂，預設同 `material`。都要是可以單格放置的方塊(門、床、高草這類佔兩格的回傳 `INVALID_ARGUMENT`)。沒指定的 `floor`/`roof` 不記進藍圖，之後用 `id` 只換 `material` 時屋頂跟著換；舊版存檔(未標記 `y_mode=standing`)重算時自動把舊座標升級成站立高度並保留原地板語意。
  - 構件由下往上：
    1. **地基與地板**：指定 `floor` 時，在 `y-1` 整層鋪 `floor`，並把地板底下到地面之間的空格補滿。省略 `floor` 時，保留 `y-1` 原本的天然實心方塊，只對地面低於 `y-1` 的凹洞或非完整實心表層(如草徑、耕地)用 `material` 補齊至 `y-1`。
    2. **牆**：從 `y` 開始、`height` 格高的外圈。
    3. **室內**：牆裡面、站立層到屋頂下設成 `air`，所以斜坡比較高那側擋在室內的天然方塊會被挖掉；自己放的家具不受影響(S4.8c)。
    4. **窗戶**：有給 `window`(例如 `glass_pane`)才開。門以外的三面牆各一格，在牆的中間、站立層上一格(`y+1`)的地方。
    5. **屋頂**：牆頂上一層，整片鋪 `roof`，平的。
    6. **門**：開在 `door_side`(`north`/`south`/`east`/`west`，預設 `north`)那面牆的中間，佔站立層起 2 格。`door` 指定門的物品；省略時，門口已經裝了木門就沿用那扇(重算時才不會把裝好的門拆掉)，否則背包裡有木門就用那一種，都沒有就只留門口，結果裡會提醒。門朝外。門口外面那一格的地面比地板(`y-1`)低的話，也從地面補到地板那一層，出門不會踩空。
  - **量地形**：對占地範圍和門口外那一格的每一柱，找地面：從屋頂那層往下找第一個天然的實心方塊，不算原木、樹葉、花草和人造方塊。每一柱的地面都要在地板 y 的**上下 3 格內**，超過就回傳 `INVALID_ARGUMENT`，寫出是哪一邊超出：地板底下超過 3 格都是空的，或地面比地板高超過 3 格(附上最高的 y)，並建議換平一點的地方或把 `from`/`to` 的 y 改成地面那一層，不開工。往下找的途中遇到水或岩漿也回 `INVALID_ARGUMENT`。
  - 算好的構件存成一份藍圖(S4.8a)，名稱預設「房子」，另外記下產生它的 `build_house` 參數，再照 `build_blueprint` 的 `create` 開工。回應附上藍圖 ID；缺料時一樣可以用 `build_blueprint` 的 `resume` 續建。
  - **重算**：給 `id` 時讀出那份藍圖記下的參數，跟這次給的參數合併(這次有給的優先)，重新量地形、重算構件，覆蓋同一個 ID，再照 `update` 開工(S4.8c)。地形被改了、想加高、放大或換材料都用這個；重算可以改 corner，所以原點會跟著變。之前用 `update` 手動加的構件會被重算的結果蓋掉。`id` 不是 `build_house` 產生的藍圖就回傳 `INVALID_ARGUMENT`。因為量地形只算天然方塊，重算時舊房子和屋裡的東西還在，也量得到原本的地面。
- **S4.8c** 藍圖的施工規則與修改(使用者決定，2026-11-22)。施工、續建、修改都用同一條規則：**藍圖只改得動天然方塊，和它自己蓋出來的東西**。每一格比對設計和現場：[M2.2, M2.3, M2.8, M2.9]
  - 現場是空氣、可替換方塊或天然花草：照設計放(設計是 `air` 就不用動)。
  - 現場是天然方塊(守門員允許挖的，例如泥土、石頭、草地、原木)：挖掉，設計是方塊就再放上去。
  - 現場是**這份藍圖上一版**在這一格的方塊，而且所有權帳本(S7.4)記錄是自己放的：新設計不一樣就拆掉換新。
  - 其他(朋友的方塊、自然生成建築的方塊、自己另外放但不在上一版設計裡的方塊，例如箱子、床、火把)：不動，算受阻，列在結果裡。
  - 挖掉和拆掉的方塊，生存模式會在開始蓋之前撿起來(最多 15 秒)。拆的順序由上往下。缺料是用開工時的背包算的，還沒拆下來的方塊不算進去。預檢和開工訊息寫出「放 N 格、挖 N 格天然方塊、拆 N 格自己蓋的舊設計」。
  - `show(id, offset=0)`：唯讀。名稱、維度、原點、是不是 `build_house` 產生的(是的話附上參數)，構件清單(每頁最多 32 個)，以及現場比對：符合、缺少、受阻各幾格。可在暫停時使用。
  - `update(id, parts | add_parts)`：`parts` 整份替換構件，`add_parts` 把構件加在原本的後面(重疊格採用後面的，所以可以用來開窗、加一間房)。兩個只能給一個。原點和維度不變；要搬到別的地方，先 `demolish` 再 `create`。新設計先存檔再檢查施工；缺料時回傳 ID 與缺料量，之後用 `resume` 續建。比對「上一版」時，看的是所有還沒施工完成的舊版本(最多 8 版，存在藍圖檔裡)，現場方塊符合其中一版、而且是自己放的就算。某次施工完成、沒有略過任何格子才清掉這些舊版本，所以中途失敗、缺料或連續修改好幾次再 `resume`，都還是會拆掉舊版本裡不要的方塊。
  - `demolish(id)`：拆掉現場跟這份藍圖相符、而且是自己放的方塊，全部拆完才刪掉藍圖紀錄。其他格子不動。有拆不到的(走不到、被守門員擋下)就保留紀錄，回報還剩哪些，可以再呼叫一次。
  - `delete(id)`：只刪藍圖紀錄，現場的方塊留著。可在暫停時使用。
  - 不保留舊版本，改錯了沒有復原。要改之前先用 `dry_run=true` 看會拆什麼。

### 4.7 不內建跟玩家或聊天有關的自動行為

- **S4.7** 程式裡**沒有**任何「看到玩家/收到聊天 → 做動作」的規則。具體來說：[M2.5]
  - ChatGateway 收到訊息後只放進 EventQueue，不會呼叫 ActionLayer 或 TaskRunner。
  - Observation 對其他玩家的推斷(S3.4)只輸出文字。
  - Reflex 的觸發條件不包含其他玩家(S9.1)，玩家只會出現在「不要攻擊」的判斷裡。

---

## 5. 叫醒 AI [M3.1–M3.3]

### 5.1 機制

MCP 是「AI 呼叫工具，模組回應」的模式，模組沒辦法主動叫醒 AI。所以用長輪詢：

- **S5.1** `wait_events(max_wait_sec=30, task_only=false)` 最多等 120 秒。預設依事件等級等待，可用於等聊天、天亮或使用者恢復，等不到時回傳 `OK no_events waited=<秒>s`。背景任務已開始後可指定 `task_only=true`，任務結束或本來就沒有任務時立即回傳待送事件或 `OK no_task`。`task_only=true` 時 `task_progress` 不會讓它返回(會留到下次一起送出)，其他事件照 S5.2 的等級叫醒。動作直接回報完成或失敗時，AI 直接處理回應。[M3.1, M3.2]
- **S5.4** 一般工具的回應附上「未讀事件摘要」。`set_status` 只回報 HUD 更新結果，未讀事件留給接下來的 `wait_events` 或其他工具。`wait_events` 自己決定送哪些事件，回應尾巴不再附摘要：`task_only=true` 留下的 `task_progress` 會留到下次。[M3.1]
- 兩個 CLI 都要把 MCP 工具逾時設得比 120 秒長(S11.3、S11.4)。

### 5.2 事件與輕重

- **S5.2** 事件分三級：[M3.1, M3.3]

  | 等級 | 傳送方式 | 事件 |
  |---|---|---|
  | 緊急 | 立刻讓 `wait_events` 返回 | `health_low`(血到停手線時，回到回來線解除；ARCHITECTURE §5.1。hint 不叫 AI 當下去吃或逃，那是反射的事，§2)、`attacked`(被生物或玩家打)、`reflex`(保命、撤退類)、`user_paused`、`user_resumed`、`user_took_over`、`session_ended` |
  | 即時 | 2 秒內返回(讓同時發生的事一起送) | `task_done`、`task_failed`、`rule_blocked`、`dimension_changed`、`player_sleeping`、`daybreak`(觀察到天黑後跨進白天時送一次，附天氣)、`low_light`(持續昏暗時送一次，附光照與座標)、`danger_rising`(危險程度升到 `high` 時送一次，降回 `low` 前不重發；見 S9.1c。只當規劃資訊：hint 給 AI 判斷要不要離開這一區、先補給，不叫它當下找掩體或拉開距離，ARCHITECTURE §2)、`destination_hostile`(`goto` 的目的地在遠程怪射程或近戰怪 8 格內，附怪物種類和數量；見 S9.1b) |
  | 合併 | 累積起來，最多每 15 秒送一則合併摘要 | `chat`、`task_progress`、`night_falling`(黃昏開始，離地表生怪約 1 分鐘；附備戰程度 `gear=`、`missing=`，見 S9.1c)、`hostile_near`(16 格內出現威脅，還沒攻擊；威脅的定義見 S9.1b，沒生氣的中立生物不算)、`damaged`(輕傷)、`inventory_full`(主背包空格從 > 0 降至 0 時送一次，再次 > 0 前不重發；提示用 `chest` 存物或 `drop` 丟棄多餘物品)、`reflex`(進食、脫困這類輕微的) |

  合併時同組事件合成一行(S3.0e)，例如 `[BATCH] chat(3): Ming="好餓"; Ming="有人要鐵嗎"; Amy="哈哈"`、`[BATCH] damaged(2): lost=1 hp=17; lost=2 hp=15`。
- **S5.3** **閒置提醒**：沒有進行中的任務，而且 60 秒內 AI 除了 `wait_events` 之外沒有呼叫任何工具，就送出 `idle_reminder`(`no task and no recent actions | hint=pick a next goal`；有計畫時改成接著做目前步驟，見 S5.6)。間隔可以設定。[M3.2]
- 事件佇列最多保留 200 則，超過就丟掉最舊的合併類事件，並註記 `[WARN] events_dropped: n=<則數>`。
- **S5.6** **目前計畫**：模組保管一份計畫(目標、建議、1 到 8 個依序的步驟和做到第幾步)，依世界存在 `worlds/<worldKey>/plan.json`。分工：模組只保管和提醒，步驟做完了沒由 AI 判斷。
  - 來源有兩個：仍符合快照的規劃結果(S11.7，`plan_ready` 事件，即時級)會換掉目前計畫。過時結果以 `plan_stale` 供參考；AI 也能用 `plan(action=set)` 自己寫(每行一步)。`plan(action=done)` 表示目前這一步做完、換下一步；`show` 看全部；`clear` 清掉。
  - 有計畫時，`task_done`、`task_failed`、`task_cancelled`、`session_started`、`user_resumed` 的事件尾巴附上 `| plan_step=n/m "<目前步驟>"`(做完是 `plan=finished`)；`idle_reminder` 的 hint 改成接著做目前步驟，做完或沒有計畫時提醒定下一個目標。這樣任務一結束 AI 就看得到下一步，不必等閒置提醒。
  - 計畫改變時，HUD 的長期目標換成計畫目標、短期目標換成目前步驟(AI 之後用 `set_status` 改也可以)。
  - 規劃失敗時送 `plan_failed`(即時級)，目前計畫不變。

### 5.3 已知限制

- AI 結束自己的回合(不再呼叫任何工具)之後，模組就叫不醒它。緩解方式：
  - Claude Code：啟動時用 `--settings` 加一個 `Stop` hook，回合結束時如果工作階段還在進行，就回傳 `decision: block` 和「請呼叫 wait_events 繼續」(S11.3)。
  - Codex：0.170.0 有 `hooks` 功能(stable)，但還沒確認是否有對應的 Stop 事件，**實作時驗證**(列在 S13)。
  - 6.2 節的提示詞也要求 AI 持續呼叫 `wait_events`：暫停或被接手時等到 `user_resumed`，只有 `session_ended` 才結束回合。Codex 沒有 Stop hook，靠的就是這一條(2026-11-20 用 gpt-6.1-terra 實測：接手後會等到恢復，時間到才結束)。
- AI 在 `wait_events` 等待的時候，使用者在 AI 視窗輸入的訊息，可能要等這次呼叫返回才會送到 AI(最多 `max_wait_sec`)。所以預設值訂為 30 秒。兩個 CLI 的實際行為在實作時確認。

---

## 6. 聊天發言 [M4.1–M4.5]

- **S6.1** `say(text)` 是 AI 唯一的發言方式。[M4.1]
- **S6.2** ChatGateway 送出前一律加上前綴 `[AI] `。檢查順序：[M4.2, M4.3]
  1. 把 `text` 的頭尾空白和控制字元移除(包括零寬字元、`§` 格式碼)。
  2. 移除後的 `text` 以 `/` 開頭 → `CHAT_BLOCKED`。(模組永遠在前面加前綴，所以實際送出的訊息不會以 `/` 開頭；這條是為了明確拒絕，並讓 AI 知道。)
  3. 組成 `"[AI] " + text`。超過伺服器上限 256 字元時截斷 `text`，前綴一定保留。
  4. 用 `ClientPacketListener.sendChat` 送出。
- **S6.3** 最後防線：用 Mixin 包住 `ClientPacketListener.sendChat`、`sendCommand` 和 `sendUnattendedCommand`(點聊天或書本裡的指令連結、伺服器對話框的按鈕走這條)。聊天需要 `[AI] ` 前綴，指令只允許 S4.6f 依核准目標座標與方塊狀態組成的 `/fill`。違規內容會被丟棄並記錄。[M4.2, M4.3, M2.4]
  - 預設要檢查(docs/REVIEW.md H6)：AI 送的一律檢查；AI 在控制時(RUNNING)，不管從哪裡送出(沒有標記成 AI 的程式碼、Baritone、其他模組)都檢查，只有使用者自己從畫面送出的放行：聊天畫面打字送出(`ChatScreen.handleChatInput`)、點聊天或書本裡的指令連結(`Screen.clickCommandAction`)、伺服器對話框的按鈕。暫停、待命或結束時不檢查，使用者自己玩時其他模組照常運作(使用者決定，2026-11-23)。
- **S6.4** 頻率限制：預設每 **15 秒**最多 1 則(token bucket，容量 1)。太頻繁時回傳 `RATE_LIMITED`，並告訴 AI 還要等幾秒。間隔只能由使用者在設定檔修改，AI 改不了。[M4.4]
- **S6.5** 設定檔 `chat.enabled=false` 時，`say` 一律回傳 `CHAT_DISABLED`。遊戲裡也提供切換按鍵(預設不綁定，使用者可以在控制設定裡綁)。[M4.5]

---

## 7. 規矩 [M5.1–M5.4]

### 7.1 原則

- **S7.1** 守門員(RuleGuard)是判斷規矩的**唯一**地方。AI 的命令、Baritone、反射、高階命令，全部都經過同一組判斷。判斷只看遊戲狀態和所有權帳本，**不看**任何聊天內容或 AI 給的理由(工具參數裡沒有「理由」欄位)。[M5.4, M7.6]

### 7.2 最後防線(Mixin 攔截點)

- **S7.2** 工作階段進行中(包括暫停時，以防萬一)，下列 `MultiPlayerGameMode` 和相關入口全部先經過守門員。判定違規就取消呼叫(回傳失敗或 `InteractionResult.FAIL`)，發出 `rule_blocked` 事件並寫進紀錄。使用者自己操作時(S8.5 的接手狀態)不攔截，因為規矩是給 AI 的。[M5.1–M5.4]

  | 入口 | 檢查 |
  |---|---|
  | `startDestroyBlock`, `continueDestroyBlock`, `destroyBlock` | 這格能不能破壞(S7.3) |
  | `useItemOn` | 放置方塊：能不能放(S7.3b，蹲下放也一樣)；門、床、高植物連另一格一起檢查；用工具改變方塊(S7.3c)；生火(S7.3d)。沒蹲下時對門、容器、床這類會「使用」的方塊按右鍵一律放行，手上拿什麼都一樣 |
  | `useItem` | 桶子，落點用跟原版 `BucketItem` 一樣的視線(空桶只撈得到水源)：舀起比照破壞(水和岩漿算天然，含水的別人方塊不行)；倒出比照放置判斷(S7.3b)，水倒進樓梯、半磚這類可含水的方塊時兩格都檢查；倒岩漿另外照 S7.3d。會丟出去的物品(雪球、蛋、珍珠、噴濺/滯留藥水、經驗瓶)照 S7.7 的投射物路線檢查 |
  | `attack`, `piercingAttack` | 目標是不是受保護的生物(S7.7) |
  | `interact` | 對受保護生物的互動：擋下拴繩、剪羊毛、上鞍等改變玩家或寵物狀態的互動(寵物不分主人，自己的也算，規矩簡單好解釋)。村民和流浪商人一律擋下，空手也一樣(使用者決定不做交易，2026-11-23：空手右鍵會打開交易畫面，畫面不會自己關，之後點格子的動作可能點進去)，回 `RULE_PROTECTED_ENTITY` 並附 `hint=trading is not supported...` |
  | `handleContainerInput` | 只擋創造模式的複製(S7.5) |
  | `handleCreativeModeItemAdd`, `handleCreativeModeItemDrop` | 擋下(S4.6a)；只有創造模式的 `creative_take` 放東西時放行 Add(S4.6c) |

### 7.3 方塊能不能破壞

- **S7.3** 判斷規則，由上往下，第一個符合的決定結果：[M5.2]
  1. 帳本記錄是「自己放的」→ **可以**。
  2. 方塊種類屬於**天然**(S7.3a)→ **可以**。
  3. 其他(人造，或者不認得的)→ **不可以**，錯誤碼 `RULE_PROTECTED_BLOCK`。
- **S7.3a** 天然方塊用資料檔 `natural_blocks.json` 定義，採**白名單**：清單裡的才算天然，其他全部算人造。所以新版本加入的方塊、模組方塊，預設都會受到保護。預設清單(實作時用方塊 tag 展開)：
  - 地形：泥土類、草地、灰化土、菌絲土、沙、紅沙、礫石、黏土、雪、冰(`ice`；`packed_ice` 和 `blue_ice` 也算，因為會自然生成)、石頭類(stone、deepslate、granite、diorite、andesite、tuff、calcite、netherrack、end_stone、basalt、blackstone)、基岩以外的礦石(`#minecraft:*_ores`)、黑曜石。
  - 植物：原木與樹葉(需求明定原木算天然。原木逐一列出各樹種的 `*_log` 和地獄的 `*_stem`，不用 `#minecraft:logs`，因為它也包含削皮原木和木塊；樹葉用 `#minecraft:leaves`)、紅樹林根、草、花、蘑菇、仙人掌、甘蔗、海帶、竹子、藤蔓。
  - 陶土只算惡地會生成的顏色(`#minecraft:badlands_terracotta`)，其他染色陶土是人造的。
  - 流體：水、岩漿。
  - **算人造**(不在白名單)：木板、玻璃、磚塊、羊毛、床、門、火把、作物(小麥、胡蘿蔔、馬鈴薯、甜菜，這些是有人種的)、耕地、圓石(通常是玩家放的)、各種台座與容器。
  - 只在某個維度才算天然的方塊(`natural_in_dimension`)：地獄裡長的地獄疙瘩(`nether_wart`)是堡壘花圃生成的，算天然；主世界的是有人種的，照作物算人造(使用者決定，2026-11-28：規則簡單好解釋，代價是朋友在地獄種的疙瘩田分不出來)。終界裡的鐵柵欄(`iron_bars`)也比照算天然：會自然生成的只有柱子上的水晶籠子，代價是朋友在終界放的鐵柵欄分不出來(使用者決定，2026-11-30，S4.2o)。
  - 傳送門框：六面任一面貼著地獄傳送門方塊(`nether_portal`)的黑曜石不算天然，不是自己放的就不能拆；尋路和脫困連自己放的也不拆(`RuleGuard.canPathBreak`)，免得回程的門被拆掉。自己蓋的門要拆，用 `break_block`。
  - 已知漏洞(需求已列)：別人用天然方塊蓋的東西分辨不出來。
- **S7.3b** 能不能放置：目標格是空氣或可替換方塊(草、雪層、水)→ 可以。會覆蓋其他方塊的放置，比照「破壞」判斷；被別人的方塊擋住時，訊息寫「x,y,z 已經有別人的 X，放不下去」。蹲下時也一樣(例如蹲下拿半磚點別人的半磚會疊成雙層，要擋)。門、床、高植物會連帶占用另一格(門和高植物的上半格、床頭)，那一格也要能放。
- **S7.3c** 用工具改變方塊比照「破壞」判斷：別人的方塊(不是天然、也不是自己的)不能用下列物品按右鍵(`RuleGuard.toolWouldChange`)：
  - 斧頭、鏟子、鋤頭(MC 26.3 起是帶 `BLOCK_TRANSFORMER` 元件的物品：削皮、去氧化、去蠟、鏟草徑、熄營火、鋤地)。不逐一判斷那格會不會被轉換，一律擋下，規矩簡單好解釋；轉換不了的格子原版本來就沒反應。別人的草徑也是人造方塊，不能鋤成耕地(docs/REVIEW.md H2)。
  - 打火石、火焰彈點燃營火、蠟燭、TNT；骨粉催熟。
  - 蜂巢上蠟(銅、告示牌)；染料、墨囊、螢光墨囊塗告示牌。
  - 剪刀、玻璃瓶採滿蜜的蜂箱；剪刀刻南瓜。
  - 桶子、瓶子對煉藥鍋裝取或倒入。
  - 不在清單裡的：終界之眼嵌進門框(只會加不會拆，是開終界門唯一的方式，要塞和朋友的門框都放行，S4.2k)。
  - 沒蹲下時對門、箱子、床、工作台這類方塊按右鍵是「使用」，照原版會先執行方塊本身的動作，所以不受手上的工具影響(2026-11-22 試玩發現拿著斧頭開不了朋友的門)。
  - 用工具轉換後的方塊(例如耕地、草徑、削皮原木)，只有原本是天然或自己的才記成自己的。
- **S7.3d** 生火(使用者決定，2026-11-23；docs/REVIEW.md H2)：打火石、火焰彈點出火，或倒出岩漿時，火(岩漿)出現的那一格比照放置(S7.3b)，而且那一格周圍 2 格內(5×5×5)不能有別人的可燃方塊(木板、羊毛這類會被岩漿點燃的方塊，`BlockState.ignitedByLava()`)，因為原版的火會往旁邊和上方蔓延。錯誤碼 `RULE_PROTECTED_BLOCK`，附 `hint=start fires at least 3 blocks away from others' builds`。點燃營火、蠟燭、TNT 是改變那一格本身，照 S7.3c。

### 7.4 所有權帳本

- **S7.4** OwnershipLedger 記錄哪些方塊是自己的，依世界存在 `ownership.json`，以(維度, 座標)為鍵(docs/REVIEW.md C2：主世界和地獄同座標互不影響)。舊版沒有分維度的帳本讀進來一律算主世界，存回去改成新格式。存檔先寫暫存檔再搬過去；暫停、待命時使用者自己放的方塊也照樣每 10 秒存一次。[M5.2]

  | 類別 | 怎麼記錄 | 怎麼失效 |
  |---|---|---|
  | 自己放的方塊 | 本客戶端的 `useItemOn` 放置成功後，伺服器回傳的方塊更新(`ClientboundBlockUpdatePacket`)在 10 tick 內確認位置和種類相符，才記錄。門和高植物的上半格、床頭也一起記 | 那格被別人換掉(收到不同種類的更新，且不是自己造成的)就移除 |
  | 自己的容器 | 自己放的箱子、木桶、熔爐等 | 同上 |
  | 自己種的作物 | 自己放的種子長成的作物(同位置的作物種類) | 被收成或破壞 |

  使用者用同一個帳號親手放的方塊也會被當成「自己的」，因為客戶端分不出來。這符合需求「只把自己放的…當成自己的」的意思(同一個玩家)。

### 7.5 容器與熔爐

- **S7.5** 所有容器與工作站都可以正常使用，不分是誰的：箱子、木桶、界伏盒、漏斗、熔爐類、工作台、附魔台、鐵砧(含受損鐵砧，優先自有亦允許使用他人鐵砧，使用者決定 2026-11-27)、砂輪、釀造台，包括朋友的和世界自然生成的(使用者決定，2026-11-22：伺服器裡只有朋友)。[M5.3]
  - `handleContainerInput` 只擋創造模式的複製(`ContainerInput.CLONE`，錯誤碼 `INVALID_ARGUMENT`)，其他操作照原版。
  - `smelt` 優先用空的熔爐；原料格或產物格被別的東西佔住時，改找別的熔爐。不再區分東西是誰的。
  - `brew` 只用瓶子格空著的釀造台；台上留著瓶子時不拿來釀，要先 `brew(action=take)` 取走(S4.2l)。

### 7.6 掉落物

- **S7.6** 撿到的掉落物都算自己的，模組不判斷來源、不退還、也不另外通知 AI(使用者決定，2026-11-22)。朋友要東西時，AI 會從聊天看到，給不給由 AI 自己決定(M2.5)。[M5.3]

### 7.7 受保護的生物

- **S7.7** 以下生物不能攻擊，也不能做會改變牠們狀態的互動：[M5.1]
  - 所有玩家(`Player`，包括同隊的)。
  - 寵物：`OwnableEntity` 而且 `getOwnerReference()` 不為空(例如狼、貓、鸚鵡；主人 UUID 有同步到客戶端，已用 javap 確認 `TamableAnimal.DATA_OWNERUUID_ID`)，以及已馴服的 `AbstractHorse`(`isTamed()`；怪物類的駱駝屍殼、殭屍馬沒有主人就不算，原版駱駝的 `isTamed()` 永遠是 true，枯骸騎的駱駝屍殼也是)。自己的寵物也算。
  - 村民：`Villager` 和 `WanderingTrader`(流浪商人歸在村民類，偏保守)。
  - 攻擊前用射線檢查：攻擊路徑上(含揮砍範圍)有受保護的生物時也不攻擊(S9.1 自衛反射也用同一個判斷)。
  - 射箭、丟三叉戟、發射弩、丟雪球/蛋/珍珠/藥水/經驗瓶之前做拋物線檢查：照目前的視角加上物品的仰角偏移，用這種投射物的初速、重力和每 tick 順序(S4.2n 的表)一 tick 一 tick 模擬，出手速度加上自己這一 tick 的位移(在地上時不加垂直方向，跟原版 `shootFromRotation` 一樣)，阻力 0.99、經過水的那幾步換成水的阻力，到撞上方塊或第一個實體為止。邊走邊射(S9.1b)時如果不加自己的速度，檢查的路線就跟實際飛的路線不一樣，可能漏擋朋友；先碰到受保護的生物(碰撞箱放寬 0.6 格)就不發射；沒有有害效果的噴濺/滯留藥水例外(砸到只會補)。盔甲座、物品展示框、畫會被投射物打壞或打掉東西，路線上先碰到它們也不發射(只檢查路線，不算進藥水、水晶的範圍檢查)。最後防線在 `MultiPlayerGameMode.releaseUsingItem`(弓、三叉戟：取消並換一格快捷列，讓伺服器停止拉弓)和 `useItem`(上好箭的弩、丟擲物)。2026-11-30 以前只檢查箭的彈道，丟擲物從 `use_item` 丟出去完全不檢查(S4.2n 一併補上)。
  - 投射物打到的方塊照 S7.3 判斷，用 `javap` 列出有覆寫 `onProjectileHit` 的方塊：飾紋陶罐、紫頌花會被打破，滴水石尖會被三叉戟打斷，算破壞；著火的投射物(火焰附魔的箭)打到 TNT、營火、蠟燭會點燃，算 S7.3c 的點燃。預測第一個撞到的方塊是別人的這幾種時不發射，回 `RULE_PROTECTED_BLOCK`。鐘、大型垂滴葉、紫水晶、標靶被打中只會響或傾斜，照原版放行；木按鈕、壓力板被箭觸發也放行，比照 `use_block`。

---

## 8. 我的控制和畫面 [M6.1–M6.9]

### 8.1 工作階段

- **S8.1** 工作階段狀態：[M6.1, M6.9]

  ```mermaid
  stateDiagram-v2
      direction LR
      [*] --> NO_WORLD
      state "READY(AI 不動)" as READY
      NO_WORLD --> READY: 進入世界
      READY --> RUNNING: 按暫停鍵
      RUNNING --> PAUSED: 暫停鍵
      PAUSED --> RUNNING: 暫停鍵
      RUNNING --> ENDED: 離開/斷線
      PAUSED --> ENDED: 離開/斷線
      ENDED --> [*]
  ```

  - 進入世界後先是 `READY`：MCP 連得上，觀察工具可以用，但動作工具回傳 `PAUSED`。使用者按暫停鍵後才開始(`RUNNING`)。這樣進哪個世界、什麼時候開始，都由使用者決定。[M2.6]
  - `ENDED` 之後，動作工具和 `wait_events` 都回傳 `SESSION_ENDED`。重新進入世界會回到 `READY`，再按一次就是新的工作階段。

### 8.2 暫停鍵

- **S8.2** 暫停鍵用 Fabric 的 `KeyBindingHelper` 註冊，預設綁 `` ` ``(反引號)，可以在控制設定裡更改。按下後，在**同一個 client tick** 內依序執行：[M6.1, M7.10]
  1. 狀態改為 `PAUSED`(之後所有動作工具都回傳 `PAUSED`)。
  2. 取消所有 Baritone 行為：`getPathingBehavior().cancelEverything()`，清空 `getInputOverrideHandler()` 的所有覆蓋。
  3. 放開所有按鍵：`KeyMapping.releaseAll()`；停止使用物品：`releaseUsingItem`；停止挖掘：`stopDestroyBlock`。
  4. 取消目前任務(狀態 `cancelled`，原因「使用者暫停」，附上進度)。
  5. 停止所有反射(S9.3)。
  6. 發出 `user_paused` 事件(緊急)。
  - 再按一次：狀態改為 `RUNNING`，發出 `user_resumed` 事件(緊急)，內容包含「請重新查看狀況」。被取消的任務不會自動恢復，由 AI 決定。
  - 開始或恢復 AI 時釋放游標。AI 進行中關閉工作台等畫面時，游標保持可移出遊戲視窗(使用者自己抓回游標的話照原版抓回去)。暫停或接手時，若遊戲視窗有焦點且沒有開啟介面，就恢復滑鼠轉視角。
  - 預設鍵不能和原版按鍵衝突(T5 會檢查)。
- **S8.2a** AI 進行中的游標與鏡頭：
  - 在遊戲畫面點一下會抓回游標(原版行為)，這一下只抓游標：`MouseHandlerMixin` 在 `onButton` 呼叫 `grabMouse` 之後取消後續處理，所以不算攻擊，也不會觸發接手(S8.5)。
  - 游標鍵(預設左 Alt，可在控制設定裡改)在遊戲畫面切換抓住或放開游標，不影響工作階段。
  - 鏡頭平常跟著 AI 走路的方向(Baritone `freeLook=false`)。使用者用滑鼠轉視角時(`MouseHandler#turnPlayer` 呼叫 `LocalPlayer#turn`)，立刻把 `freeLook` 改成 `true`，直到 3 秒沒再轉才改回來。挖掘、放置等對方塊的動作仍會轉頭。要對準的動作(舉盾、瞄準、射擊、放方塊、挖方塊、打怪)先停下 Baritone 走路再轉頭，Baritone 只在純走路、沒有動作要對準時轉頭(ARCHITECTURE §6，2026-11-30 定案；R1 修法的通則)。

### 8.3 畫面

- **S8.3** 用 Fabric API 的 HUD 繪製介面，在畫面左上角顯示 AI 面板：[M6.2, M6.3, M6.4, M6.5]
  - 面板最多 2 行，每行都是單行，太長以「…」截短，不折行。最大寬度 340。背景透明(文字帶陰影)。只有狀態標頭著色，正文是白色，計數是淡灰色；各段以空白分開。
  - 第一行由模組產生：`● 挖 鐵礦 4/10` 或 `❚❚ 暫停 按 ` 恢復`。
  - 狀態標頭和顏色：進行中是綠色 `●`(不寫字)，暫停是黃色 `❚❚ 暫停`，READY 是灰色 `○ 待命`，ENDED 是紅色 `■ 已結束`。[M6.2]
  - 反射接手時(S9)，標頭後面加橘色標籤：換氣、離開岩漿、滅火、防摔、撤退、自衛、進食、脫困。
  - 第一行的正文是任務的描述(中文動作和遊戲裡的名稱，不帶座標)，任務有計數時後面接 `done/total`；沒有任務時依 AI 端狀態顯示預設文字(見下)。AI 寫不進第一行。
  - 第二行是 AI 用 `set_status` 寫的一句話(在做什麼、為什麼)，跟第一行的正文對齊，只在運作或暫停時顯示。它跟任務無關，一直顯示到 AI 下次設定或清除；換世界時清空。計畫不顯示在 HUD。[M6.3]
  - 進行中時，依 MCP 的活動判斷 AI 端在不在(`McpServer.presence()`)，免得 AI 已經離開還顯示「想下一步」：
    - 有工具呼叫正在進行(通常是 `wait_events`)：綠色 `●`，沒有任務時正文顯示「等事件」。
    - 最近有請求：綠色 `●`，沒有任務時正文顯示「想下一步」。
    - 有 MCP session，但超過 60 秒沒有任何請求、也沒有進行中的呼叫：橘色的 `● 無回應`，沒有任務時正文顯示「超過 1 分鐘沒有動靜」。模型想很久時也可能出現，所以只是提示，不影響工作階段。
    - 沒有 MCP session(還沒連上，或 AI 端用 DELETE 結束連線)：淡紅色的 `○ 未連線`，沒有任務時正文顯示「請啟動 Claude Code 或 Codex」。AI 端結束連線時，動作紀錄寫一筆 `mcp_close`。
    - 舊 session 的請求(回 404)不算活動。
  - 每 10 tick(0.5 秒)更新一次。[M6.4]
  - 另一個按鍵(預設 `\`)可以收起或展開面板；收起時只在角落顯示一個小點，保留玩/暫停的狀態。[M6.5]

### 8.4 視窗失焦時不暫停

- **S8.4** 已確認 26.3 的機制：`Minecraft.pauseIfInactive()` 每一幀由 `renderFrame` 呼叫，條件是 `!window.isFocused() && options.pauseOnLostFocus`，持續 500 ms 後就呼叫 `pauseGame(false)`，打開 ESC 選單；單人世界還會讓內建伺服器暫停。[M6.6] 工作階段期間跳過這個檢查時照樣更新原版的 `lastActiveTime`，所以工作階段結束後失焦，原版還是先等 500 ms 才暫停。
  - 做法：Mixin `@Inject(at = HEAD, cancellable = true)` 到 `Minecraft#pauseIfInactive`，工作階段是 `READY`、`RUNNING` 或 `PAUSED` 時取消執行。
  - 不改 `options.pauseOnLostFocus`，所以不會寫進使用者的 options.txt，離開世界後原本的行為自動恢復。
  - 失焦時原版的「閒置 FPS 限制」(`inactivityFpsLimit`)只降低畫面更新率，不影響每秒 20 tick 的遊戲邏輯，所以不用處理。

### 8.5 使用者接手

- **S8.5** 工作階段 `RUNNING` 時，偵測使用者實際操作角色：[M6.7]
  - 條件(全部符合)：遊戲視窗有焦點、沒有開啟任何畫面(`screen == null`，所以聊天框打字不算)，而且移動、跳躍、蹲下、攻擊或使用鍵有一個被**實體按下**。鍵盤按鍵由 `InputConstants.isKeyDown` 判定，滑鼠按鍵由 `MouseHandler` 回報。Baritone 的輸入覆蓋不會被誤判。原版的 `MouseHandler` 只在沒開畫面時更新按鍵狀態，在畫面開著時放開會一直停在「按著」，所以 `MouseHandlerMixin` 在收到放開事件時一律清掉對應的狀態(2026-11-22 試玩發現：右鍵打開箱子後，每次恢復都馬上又被判成接手)。
  - 不算：單純移動滑鼠轉動視角、切換視窗、F1 到 F12、ESC、暫停鍵本身、聊天鍵。
  - 觸發後：執行和暫停鍵相同的流程(S8.2)，只是事件改為 `user_took_over`，內容是「使用者接手了，等使用者按暫停鍵恢復」。動作紀錄的 `takeover` 寫上觸發的按鍵名稱(例如 `key.use`)。
  - 這是「可以」優先的需求，可以在設定裡關掉(預設開啟)。

### 8.6 時間上限(已移除)

- **S8.6** 已於 2026-11-27 依使用者決定移除工作階段時間上限(`sessionMinutes`、`time_warning`、`time_limit`)；工作階段不再自動倒數結束，僅於離開世界或斷線時結束。舊設定檔若仍留有 `sessionMinutes` 會被忽略。

### 8.7 離開世界或斷線

- **S8.7** 用 Fabric 的 `ClientPlayConnectionEvents.DISCONNECT` 偵測離開世界和斷線。觸發時立即：停止接受動作、取消任務與 Baritone、狀態改為 `ENDED`、發出 `session_ended`(原因 `left_world` 或 `disconnected`，可以分辨的話附上斷線原因)，並且讓正在等待的 `wait_events` 立刻返回。MCP 伺服器**繼續運作**，所以 AI 收得到這個通知；之後的動作工具都回傳 `SESSION_ENDED`。[M6.9, M2.6]

### 8.8 死掉自動重生

- **S8.8** 工作階段 `RUNNING` 時角色死掉(`isDeadOrDying`)：立刻取消任務(「死掉了」)、停下正在執行的反射(放開按鍵、盾牌)並停下 Baritone，反射和任務都不跑。換世界時清掉上個世界的死亡狀態。等 20 tick(讓 `died` 事件帶上死因)後呼叫 `LocalPlayer.respawn()`，跟玩家在死亡畫面按「重生」一樣；伺服器重生玩家時原版會自己關掉死亡畫面。100 tick 後還是死的就再按一次。重生後發出即時事件 `respawned`：現在的位置、死掉的位置(只給事實，不教玩法，ARCHITECTURE §1.3)。ActionLog 記一筆 `system` / `respawn`。[M6.10]
  - 暫停或被接手時不自動重生，交給使用者。死亡畫面開著時原版不處理快捷鍵，所以暫停中死掉要使用者自己按重生，之後才能用暫停鍵恢復。
  - 極限模式(`isHardcore`)不能重生：只發一次緊急事件 `respawn_unavailable`。

---

## 9. 反射 [M7.1–M7.10]

### 9.1 反射清單

- **S9.1** 每種反射的觸發條件、動作與結束條件。觸發條件全部只看**自己**的狀態和環境，不看其他玩家。[M7.1–M7.5, M2.5]

  | 名稱 | 類型 | 觸發 | 動作 | 結束 | 需求 |
  |---|---|---|---|---|---|
  | `drowning` | 保命 | 頭在水裡，而且氧氣 < 40%(120/300) | 按住跳鍵往上游；上方 3 格內有固體擋住時，用 Baritone 找最近的空氣格 | 氧氣恢復到 100%(頭一露出水面就結束的話，浮浮沉沉會一直重新觸發) | M7.1 |
  | `lava_avoid` | 保命 | 掉進岩漿；或沒有任務在跑(沒任務，或任務被反射暫停，例如自衛)時相鄰格子是岩漿。任務在跑時 Baritone 尋路本來就避開岩漿(也盡量不貼著岩漿走，見 S1.5)，相鄰不觸發，免得沿岩漿走、在岩漿旁挖黑曜石時一直被取消(2026-11-29)。因無路可退收手後 5 秒內不重複因相鄰觸發；真的掉進岩漿一律立刻觸發 | 立刻停止移動，依周圍 4 格內岩漿柱以目標距離 5 格(`GoalRunAway(5)`)往遠離岩漿方向走；掉進岩漿時按住跳鍵並持續重算；不在岩漿裡但尋路停止或停滯時重算一次，仍無法拉開到 3 格外便依狀態收手交還控制權 | 3 格內沒有岩漿(`done`)，或已退離相鄰岩漿但受地形所限(`moved_clear`)，或無路可退(`no_path`)。距離照 ARCHITECTURE §4.2「會燒的方塊」(相鄰 1 / 離開 3 / 落腳點 5)，火併進同一列(2026-11-30 定案，2026-12-01 實作：沒任務時碰到岩漿或火就觸發，原因 `burn_adjacent`；先往周圍 8 格內最近、4 格內沒有岩漿或火的站得住的格子走，找不到才 `GoalRunAway(5)`) | M7.1 |
  | `on_fire` | 保命 | 著火(`isOnFire`)，不在水裡也不在岩漿裡(在岩漿裡由 `lava_avoid` 處理)，沒有抗火效果，而且站在火裡，或 8 格內有水(水會蒸發的維度不算)。都沒有時跑也沒用(例如地獄被烈焰使者的火球打中)，不觸發，任務和自衛照常(2026-11-28) | 8 格內有水就走進去；沒有就離開火所在的格子，往遠離火源的方向走 | 火熄滅，或觸發條件不再成立 | M7.1 |
  | `blast_avoid` | 保命 | 點燃的 TNT(`PrimedTnt`)在爆炸範圍內：腳到 TNT ≤ 威力 4 × 2 = 8 格(ARCHITECTURE §4.2；威力是伺服器的欄位，客戶端照原版預設 4)。任務在跑時也觸發(沙漠神殿的壓力板陷阱、朋友點的 TNT) | 暫停任務，往遠離所有 10 格內點燃的 TNT 的方向跑(`GoalRunAway(10)`，範圍外 2 格，同躲膨脹的苦力怕)；沒在跑就每 10 tick 重算 | 8 格內沒有點燃的 TNT，而且跑到 10 格外或 Baritone 停了；接著恢復原任務。引信 80 tick，衝刺 0.28 格/tick 跑出 8 格約 30 tick。床、重生錨不做：只有自己使用才會炸，`sleep` 已經不用會爆炸的床(`destroyOnUse`)，沒有工具會充能重生錨(2026-12-01 使用者同意) | M7.1 |
  | `breath_avoid` | 保命 | 站在龍息雲裡：粒子是 `DRAGON_BREATH`、不是 `isWaiting`、水平距離 < 半徑、身體碰到雲的高度(S4.2o)；龍在吼叫或噴火時預測噴出的範圍也算 | 暫停任務，往周圍 10 格內最近、離雲邊 ≥ 1.5 格、不碰到岩漿或火的站得住的格子走；找不到就往遠離雲心的方向跑(雲半徑 + 1.5，至少 8 格)。雲在變大：走向的格子離雲邊不到 1.5 時用當下的半徑重挑 | 離雲邊 ≥ 1 格；還在走向落腳點時走到離雲邊 ≥ 1.5 或走到了才結束，接著恢復原任務(ARCHITECTURE §4.2；2026-11-30 改、2026-12-01 實作：原本離雲 0.5 格的落腳點、出雲就結束，REVIEW R44) | M7.1 |
  | `fall` | 保命 | 可放水的地方快速下墜超過 4 格，而且背包有水桶 | 暫停任務，落地前在腳下放水，落地後把水舀回來。Baritone 不規劃水桶跳落 | 落地後舀回水或等 2 秒，接著恢復原任務；無法確認落地時回報中斷 | M7.1 |
  | `retreat` | 撤退 | 血到停手線(ARCHITECTURE §5.1，2026-11-30 改：取代原本的 ≤ 6、普通難度最高 9.5、困難另一套)，而且 12 格內有敵對生物、16 格內有看得到的射手，或 16 格外射程內有看得到自己而且正在攻擊的 ghast、blaze、breeze、shulker(2026-11-29)。**8 格內有跑不掉的近戰怪(ARCHITECTURE §5.2，含會瞬移的終界使者)時不觸發**，由 `self_defense` 原地打、在空檔吃東西(2026-11-30 改：REVIEW R45，撤退逃終界使者被打死)。正在吃東西而且 3 格內沒怪時不觸發(讓這一口吃完)；因為回不了血而放棄後 20 秒內不觸發，除非之後又被打 | 暫停任務，分兩段(2026-11-26，docs/REVIEW.md R3)：**跑開**——4 格內沒有近戰怪時，優先找能切斷遠程射線的掩體；沒有合適掩體時往遠離敵對生物的方向走，目標是 20 格外；每 2 秒依怪物的新位置重新規劃，有怪物追到 4 格內時半秒一次；4 格內沒有近戰怪、而且有箭要擋時停下舉盾擋完再跑。跑開時找掩體也要擋住 16 格外正在攻擊的遠程怪。**回血**——16 格內沒有看得到自己的威脅、16 格外也沒有正在攻擊而看得到自己的遠程怪時停下，照 ARCHITECTURE §5.3 吃(`Survival.pickFood`：血到停手線而且沒在回血時金蘋果優先，其他食物飢餓度 < 20 才吃)；有威脅走進 12 格，或 16 格外的遠程怪又看得到自己而且在攻擊，就回到跑開。困難模式的跑開與回血條件見 S9.1b。跑到一半變成跑不掉(終界使者盯上、快的近戰怪追到 8 格內)就結束(`cannot_outrun`)，交給 `self_defense` 原地打、邊打邊吃 | 回到回來線(停手線 + 6，ARCHITECTURE §5.1；`recovered`，接著做原本的任務；同一個任務第二次撤退時改成取消任務，`outcome=retreated_twice`)；回血階段 10 秒都回不了血(飢餓度 < 18 又沒食物，`cannot_heal`，取消任務)；最多 60 秒 | M7.2 |
  | `self_defense` | 自衛 | 牠打得到自己的距離內有該處理的怪物：一般 16 格，射程更遠的照原版數值(ghast 64、blaze 48、breeze 24、shulker 20 格；16 格外的要看得到自己而且正在攻擊或打過自己，2026-11-29)，條件依 S9.1b 的分類；要避開的以外都要看得到牠。收手時目標還活著的，那一隻 10 秒內不再觸發(除非牠又打了自己)，免得隔牆的怪物每幾秒就打斷任務 | 依 S9.1b 的戰術應對(走近打、打了就退、跑開、舉盾、用弓射、躲起來；打不贏就拉開距離)；血到停手線而且跑不掉時，不交給撤退，在空檔(拉開一步、舉盾擋完)吃東西(ARCHITECTURE §5.2–§5.3)；每半秒重新挑目標，更危險的優先；目標死亡時若仍有立即威脅，在同一次自衛內換目標。**攻擊前做 S7.7 的射線檢查，射箭前做拋物線檢查**，路線上有玩家或受保護生物就不出手，改為後退 | 目標死亡且無立即威脅、超出牠的射程 2 格(一般 18 格)、3 秒看不到牠；近戰類離開 8 格、苦力怕離開 10 格、要避開的離開 24 格；或血量觸發 `retreat` | M7.3 |
  | `eat` | 進食 | 8 格內沒有敵對生物，而且飢餓度 ≤ 14、血到停手線(`hunt` 在跑時除外，它自己會停手吃)或中毒，背包裡有照 §5.3 能吃的 | 吃 `Survival.pickFood` 挑的(照 ARCHITECTURE §5.3：金蘋果只在血到停手線時吃；凋零時喝牛奶、中毒時喝蜂蜜瓶；避開腐肉、毒馬鈴薯、蜘蛛眼等，除非飢餓度 ≤ 6 時的腐肉) | 開始時選中的那種食物少了一個(只看那一種，不重新挑) | M7.4 |
  | `unstuck` | 脫困 | 有移動任務在跑，10 秒內移動 < 0.5 格，**而且任務這 10 秒也沒有進展**(放下、挖掉、收成一格都算進展；站在原地一直放方塊不算卡住) | 依序嘗試：跳(0.5 秒)、挖開擋在頭前的**天然**方塊(換上合適的工具，挖 2 秒；自己放的方塊也不挖，免得拆掉剛蓋的牆)，沒有可挖的就往後退；每次都經過守門員 | 移動了 2 格以上；3 秒還沒移動就算這次失敗；同一個任務試 3 次都失敗就讓任務 `failed`(`PATH_BLOCKED`)。「沒進展」的定義與三種門檻(戰鬥、走路、施工挖掘)照 ARCHITECTURE §6，各任務不另訂(2026-11-30 定案，待實作) | M7.5 |

- **S9.1b** 怪物分類與戰術(2026-11-22 使用者決定：怪物來了怎麼打、怎麼躲由模組自動處理，提示詞只管準備和策略)。分類只看生物種類和客戶端看得到的狀態：

  | 分類 | 生物 | 自衛反射觸發 | 戰術 |
  |---|---|---|---|
  | 爆炸 | creeper | 3.5 格內；或 6 格內而且在膨脹、盯上自己、朝自己走來或打過自己 | 走近，一進攻擊距離就打(擊退讓牠來不及引爆)，打完後退 12 tick；開始膨脹(`getSwellDir() > 0`)就跑到 8 格外，太近又快爆(< 4.5 格、膨脹 > 50%)而且有盾牌時改成舉盾；有弓、5 格以上而且看得到就用射的 |
  | 遠程 | 拿弓或弩的生物(skeleton、stray、bogged、pillager、敵對弩手 piglin…)、拿三叉戟的 drowned、witch、blaze、breeze、shulker、guardian、evoker；有弓時的 ghast | 16 格內看得到自己，而且在拉弓、盯上自己(`isAggressive`)或打過自己；射程更遠的怪在牠的射程內(見 `self_defense`)；ghast 蓄力(`isCharging`)、blaze 身上冒火(蓄力)、breeze 吸氣或射風彈也算盯上自己(2026-11-29) | ghast 飄在半空追不到，不走近：站著用弓射，飛近再砍(同會飛的近戰怪)；要走近浮在半空(比自己高 1.5 格以上)的 blaze 時，走到牠正下方 2 格內舉盾等牠降下來再砍，不往空中的座標走(2026-11-28)；有弓、有安全彈道、勝算夠且無近戰怪貼近，超過 8 格時對射；只有弓可用或 3 秒走不近時，超過 5 格即可對射；走近近戰的勝算夠時：有盾牌就往前衝、牠快放箭時往斜前方閃開(`dodge_arrow`)，閃不開才舉盾擋(`shield_advance`)，沒盾牌就直接衝(`charge`)，3 秒走不近就躲到掩體後埋伏(`ambush_from_cover`，牠繞過來走進攻擊距離就砍；附近沒掩體就重新往前推)；勝算不夠(例如空手)就脫身(見下方)。「走不近」在砍中或擋箭時重算 |
  | 近戰 | 其他敵對生物(zombie 類、cave_spider、vindicator、slime、wither_skeleton、piglin_brute、敵對近戰 piglin…)；會飛的 phantom、vex | 打過自己；6 格內盯上自己而且看得到；或 3.5 格內朝自己走來 | 走近，冷卻滿才打，等冷卻時舉盾；會飛的不追，等牠飛近再打，有弓就射。自衛時勝算不夠就脫身(`disengage_outmatched`，見下方)；`hunt` 照打 |
  | 中立 | enderman、zombified_piglin、對自己無敵意且穿金甲時的普通 piglin、spider | 只在打過自己或生氣了(終界使者 `isCreepy`、`isAggressive`、在拉弩)而且 6 格內 | 跟近戰一樣 |
  | 避開 | warden、wither、ender_dragon(S4.2o：龍不觸發自衛，由 `hunt(target=ender_dragon)` 處理)；沒有弓時的 ghast；綁著嘎枝之心的 creaking(原版只有破壞心臟才會死，打牠沒用；觀察的 `states` 標 `heart_bound`，要清掉牠由 AI 自己找 `creaking_heart` 挖掉。沒綁心臟的只有 1 血，照近戰打，2026-11-30) | 16 格內；沒弓的 ghast 是 64 格內看得到自己而且在蓄力或打過自己 | 不打，往 24 格外跑。沒弓的 ghast 射程 64 格，跑沒用：停下面向牠舉盾(`shield_vs_ghast`)，火球飛進攻擊距離時打回去(見下方「每 tick 先看全部威脅」)；超出射程或 3 秒看不到牠就收手(2026-11-29) |

  - **每 tick 先看全部威脅**(2026-11-29，混戰也適用)：自衛和狩獵每 tick 依序處理，前面的成立就不做後面的。機制都照 26.3 原版：
    1. 膨脹中的苦力怕(見上表)。
    2. 攻擊距離內飛向自己、打得回去或打得掉的投射物：ghast 火球朝丟的人打回去(原版 `redirectable_projectile`)，ghast 被反彈的火球打中受 1000 點傷害；shulker 子彈打一下就消失(`deflect_*`)。breeze 的風彈打回去傷害很小，但不打不擋會被炸飛摔傷(遊戲測試：不理風彈 20 → 7 血)，所以照打照擋；breeze 會把箭反彈回來(風彈除外，原版 `Breeze.deflection`)，不射箭，近戰打。打之前先把視角送給伺服器，反彈方向才會對準丟的人。
    3. 盾擋不住的攻擊：guardian 瞄準自己時(雷射瞄 80 tick 才打，魔法傷害無視盾牌)躲到切斷視線的位置(`break_laser_los`)；evoker 召喚惱鬼時繼續進攻(`press_during_summon`)。近身看到尖牙施法就先拉出兩圈尖牙的範圍，尖牙生成後用玩家接下來的移動與尖牙碰撞箱判斷是否會命中，優先選安全且能繼續接近目標的落腳處(`dodge_fangs`)。
    4. 盾擋得住的攻擊(ShieldGuard)：拉弓拉弩、飛來的箭、火球、shulker 子彈(擋下就不會飄起來)，以及 blaze 的連射。blaze 的節奏是冒火蓄力 60 tick、第 60/66/72 tick 各射一發、第 78 tick 熄火、休息 100 tick；從看到牠開始冒火算起，第 52 tick 舉盾(盾要 5 tick 生效)到熄火，這段時間不放盾去砍，其他時間照常攻擊(`BlazeWatch`)。看到時牠已經在冒火就舉盾到熄火。要擋的方向相差超過 160 度(盾只擋一邊)時躲到能擋住牠們的位置(`cover_from_crossfire`)。近戰怪會比遠程那一下先打到自己時(站位算的時間 ≤ 遠程攻擊到達 + 6 tick)：兩邊都在盾擋得到的範圍就面向中間一起擋(`shield_both_sides`)，否則不舉盾，照站位先處理近戰怪(2026-11-30)。
    5. 自衛追射手時保留主目標，比較近戰怪到達時間、下一步能否拉開與追擊出手所需時間。短暫貼身時擋住或打退(`guard_pursuer`／`check_pursuer`)，接著繼續追。快怪已貼近且沒有安全出手窗口，或同一隻怪持續封住進攻方向，就先把牠當主目標(`front_runner`)；打倒或拉開後恢復原遠程目標(`resume_ranged`)。近戰對近戰仍先處理最早打得到自己的目標。主動狩獵保持指定目標。
    6. 目標的打法(上表與下列)。
  - **近戰：站位優先，盾是保險**(2026-11-30 使用者決定：安全優先，不一定要主動靠近；保持怪打不到的距離、讓怪之間有距離差)。原版 26.3 數值：玩家攻擊距離 3 格(量到對方碰撞箱)；近戰怪(MeleeAttackGoal)的碰撞箱水平各加 0.83 格跟自己重疊就打得到(分軸比，殭屍正面約 1.43 格、斜角約 2.0 格)，中間約 1.5 格是「我打得到、牠打不到」；出手後冷卻 20 tick。地面速度約 速度² / 0.454 格/tick：玩家走路 0.216、zombie 0.117、skeleton 0.138、spider 0.198、vindicator 和 piglin 0.27(比玩家走路快)；客戶端看得到移動速度屬性，AI 倍率看不到，取實際速度和估計值較大的再多 20%。目標在 6 格內看得到時，每 tick 比較原地和 8 個方向各一步(4 tick 約 0.86 格)的位置，扣分最少的走過去(直接按方向鍵、面向目標，`Footwork`)：
    1. 不站在怪打得到的地方：每隻近戰怪走到打得到那格要多久(牠還在冷卻就取冷卻；苦力怕用膨脹的 3 格)，比「自己下一刀能出手 + 6 tick」短就扣分(`keep_distance`)。冷卻快好(8 tick 內)而目標在攻擊距離外才往前補位(`close_in`)，冷卻中不往前；目標走進攻擊距離就砍，擊退把牠推回去，冷卻好了牠剛好又走回來。
    2. 多隻時所有怪要在前方 160 度內(盾擋得到、不被夾在中間，`keep_in_front`)；最先到的兩隻近戰怪到的時間差比自己一刀的冷卻短也扣分(怪之間要有距離差：打退一隻、下一隻還沒到；往側邊走會讓一隻變近、一隻變遠)；最先到的那隻先處理(上面第 5 項)。
    3. 遠程怪看得到的位置扣分(`break_los`)；遠程怪看得到自己、近戰怪 12 tick 內還到不了時，先走到牠們看不到的掩體，讓近戰怪跟過來在那裡打(`fight_from_cover`)。
    4. 站著的格子旁邊(周圍 8 格，含斜對角)有岩漿或火、或被擊退的方向有岩漿、火、4 格以上落差，扣分(`step_off_hazard`)；離虛空邊緣 24 格內越近扣越多，跟打龍同一份距離與權重(ARCHITECTURE §4.2，`HazardScan.voidDistance`，2026-12-01 補上：原本只看背後 1 格)；要走去的格子站不住，或腳下、周圍 8 格有岩漿或火，就不考慮(斜對角也看，孤立的一格岩漿從斜角靠近時，前後左右四格看不到它)(2026-11-30 使用者決定，跟拉弓走位一致：原本只扣分，近戰怪追得急時可能被蓋過)。面向目標只能按方向鍵走，所以只考慮相對「面向目標」的 8 個方向(前後左右與斜角)，檢查過的就是實際會走的；原本用世界的 8 個方向，按鍵拆出來最多偏 22.5°。被逼到角落、轉身對別隻怪舉盾時不照站位方向按鍵。
    5. 往哪走 6 tick 內都會被打到(被逼到牆角、或怪比自己快)才舉盾(`cornered_shield`)。盾舉起 5 tick 才生效：舉起後至少 12 tick 才因為站位放下(遊戲測試：判斷換來換去時舉盾 2 tick 就放下，等於沒舉)。牠已經在攻擊距離內、9 tick 內就能再出手(或還沒看過牠出手)時舉盾等這一下打在盾上(`block_then_hit`)，剛揮完才放盾砍(`MeleeWatch` 記每隻最後一次揮手；在牠攻擊距離內等 25 tick 都沒揮手就不再等)。拿斧頭的(vindicator、piglin_brute)也一樣：擋下的那一下沒傷害，盾停用 5 秒，但牠比玩家快、退不開(遊戲測試：往後退被斧頭砍兩下 20 → 9 血)。slime、magma_cube 例外，對牠們一律不舉盾(不 `cornered_shield`、`block_then_hit`、`guard_pursuer`)，照站位退開、冷卻好了再砍(2026-11-30 試玩：岩漿怪一場擋 14 下、只砍 5 刀，盾快壞了)：原版 26.3 牠們碰到就打，不揮手、沒有冷卻，貼著時每 10 tick 撞一下；盾擋下傷害 3 以上扣 1 + 傷害 的耐久，大岩漿怪一下 6 扣 7，336 耐久擋約 48 下就壞；擋下時牠被彈開又跳回來，等不到揮完的空檔。
    6. 跳劈：最快的近戰怪 10 tick 以後才打得到自己才起跳。
    7. 一步一步走不近(目標站高一格、中間有坑)，20 tick 沒有更近而且近戰怪暫時打不到自己時，交給 Baritone 繞過去。
    還沒做：找一格寬的通道或門口退進去。ravager 的攻擊被盾擋下有一半機率暈眩 40 tick，暈眩時不舉盾猛砍(`hit_stunned`)。shulker 關殼時護甲很高，舉盾等牠開殼再砍(`wait_shulker_open`)。evoker 歸為遠程(盾擋不住尖牙)。
  - **遠程：閃得開就閃，盾是保險**(2026-11-30 使用者決定，同上面的大方向)。原版 26.3：骷髏一類(skeleton、stray、bogged；`RangedBowAttackGoal`)15 格內看得到自己 20 tick 後停下來繞著走，7.5 格內往後退(約 0.09 格/tick)；拉弓 20 tick 放箭，之後隔 40 tick(困難 20、bogged 70／50)再拉；看不到自己時走過來。箭瞄準的是放箭當下自己的位置(不抓提前量)，速度 1.6 格/tick，隨機偏差每軸最多 0.0172275 ×(14 − 4 × 難度)。玩家舉盾時只能用 20% 速度走(`use_effects`)，追不上邊退邊射的骷髏(遊戲測試：兩隻骷髏輪流拉弓時幾乎一直舉盾，60 秒打不完)。所以：
    1. 站位(`Footwork`)把箭算進每個方向的扣分：16 格內看得到自己、12 tick 內會放箭的拉弓骷髏(拿弓的)，和 24 格內朝自己飛來的箭、三叉戟、火球(火球也是直線飛，閃箭時不能跑進它的線；遊戲測試：側移閃箭跑進烈焰使者火球的路線而著火)。假設自己照這個方向衝刺(0.28 格/tick；沒在往這邊動要先加速約 2 tick)，箭到的時候離箭的線要大於 0.6 + 偏差上限的一半 × 距離，不夠的部分扣分。原地永遠閃不開；跟著線往前後跑也閃不開，往側邊或斜前方跑閃得開。
    2. 本來要舉盾擋的都是這類箭、而且有一個方向閃得開全部(也不會被近戰怪打到)時，不舉盾：面向那個方向衝刺(`dodge_arrow`)。目標是遠程怪時往前補位的扣分照算，所以會挑斜前方，邊閃邊靠近。自己拉弓已 15 tick 就先射再閃，否則收弓。
    3. 閃不開(太近、箭快到了、旁邊沒路、被逼到牆角)，或要擋的是大火球、風彈、弩、界伏蚌子彈、6 格內的烈焰使者連射時，照下面的盾牌守備舉盾。烈焰使者的小火球飛出來以後也閃：一開始飛得慢(每 tick 加速 0.1、阻力 0.95，6 格約 11 tick 才到)，而且盾只擋一邊，骷髏和烈焰使者在兩個方向時一定有一邊擋不到(2026-11-30 遊戲測試：困難模式盾對著骷髏、被另一邊的火球打中著火)。
    4. 脫身和撤退回血時也一樣：本來要停下來舉盾的時候，閃得開就側移衝刺(撤退記 `retreat_dodge`)，下一 tick 接著跑(2026-11-30 遊戲測試：困難模式被 3 隻骷髏包圍時一直停下來舉盾，殭屍追上來，死過一次)。
  - 不是敵對生物、但剛打過自己的生物(狼、蜜蜂、山羊…)當近戰處理；最後打過自己的這類生物只要還在生氣(`isAggressive`)就一直算威脅，不受 5 秒限制(免得撤退時以為甩掉了停下來回血)。鐵傀儡也一樣，打不打得過交給勝算(普通難度單擊平均約 14.5，跟劫毀獸同級；勝算不算盾牌；牠打中會把人擊飛，貼身時跑不掉，4 格內跟跑不贏的快怪一樣不脫身、用盾正面打，4 格外照勝算，2026-11-30)。受保護的生物(玩家、寵物、村民)打了自己也不還手。普通成年豬布林在沒穿金甲時，或已對自己敵對、開弩或造成傷害時，依持武器分類；較遠的弩手也照遠程規則應對。
  - **勝算**(docs/REVIEW.md R7)：預估掉血等於打死目標所需時間乘以每秒掉血，打完血量仍高於撤退所需血量才打。打死時間為 `ceil(目標血量 / 每下傷害) × 攻擊間隔`(會跳劈時每下 × 1.5；近戰打遠程怪每下至少隔 1 秒，並加入以每秒 4 格接近的時間)。各難度共用每秒掉血公式，先依世界難度縮放殭屍與骷髏的單擊傷害，再按護甲與韌性減傷，最後依 6 格內的近戰怪數、射手的射速和暴露程度加總。普通難度的無甲玩家空手對一隻殭屍，預估掉 7.5 HP。用弓時以每箭約 6 點、包含瞄準約 1.25 秒估算，並計入拉弓時所有射手都能造成傷害。常數都在 `core/CombatPolicy`。
  - **一群怪**(2026-11-26)：勝算算進所有看得到自己的射手——沒盾時每一隻都算，有盾時只算跟目標方向差 90 度以上的(盾牌只擋正面)。
  - **脫身**：勝算不夠時，一旦決定就不再改主意(換目標也一樣)。8 格內有近戰怪跑得跟自己衝刺差不多快(地面速度 ≥ 0.25 格/tick，衝刺 0.28 的 90%：vindicator、piglin、pillager、piglin_brute、小殭屍…)時不脫身，照站位和盾打：逃不掉，逃只會背對牠挨打(2026-11-30 遊戲測試：困難模式逃離 vindicator 30 秒，20 → 12 血)。會瞬移的終界使者一律算跑不掉，不看速度。撤退反射也用這一條(ARCHITECTURE §5.2)。有射手看得到自己時，先在附近找能走到、能擋住**所有**射手而且離最近射手更遠的掩體(`hide_from_*`)。搜尋只走有支撐且可通行的乾地，並按步行成本與沿途各格暴露於射線的程度排序；走不到時重選。沒有射手看得到或找不到掩體時，往遠離 24 格內所有威脅的方向跑(`back_off` / `disengage_outmatched`)。4 格內沒有近戰怪而且有箭要擋時停下舉盾。最近的威脅超過 18 格、或超過 12 格而且 3 秒都沒有一隻看得到自己才收手；收手時 32 格內的威脅一起進冷卻，免得牠們追上來或換另一隻又觸發自衛。決定脫身時記一筆 ActionLog `self_defense_odds`(預估掉血、血量、近戰怪數、擋不到的射手數、護甲、武器、盾牌)。勝算的護甲直接從身上 4 件裝備算(伺服器同步的護甲值剛穿上時還是 0)。
  - **尋路繞怪**：Baritone 原本把 8 格內所有生物(連動物)乘 1.5 倍成本；改成只算威脅，遠程怪繞 16 格(射程外)、近戰怪 8 格，成本 × 4。脫身或撤退結束時記下 32 格內的怪物位置 60 秒，之後看不到牠們也照樣繞開。恢復原任務前立即更新避怪快照。脫身後恢復 `goto` 的前 30 秒，若活體威脅移動後擋到接下來的路段，等目前的步伐可安全中止時重算，最多兩次。範圍在主執行緒每 10 tick 更新一份快照，Baritone 的背景執行緒只讀快照。`goto` 的目的地本身在範圍裡時發 `destination_hostile`，怎麼辦由 AI 決定。
  - **自動備戰**：16 格內出現新的威脅(同一隻只做一次)或自衛開始時，空著的護甲欄穿上背包裡最好的護甲；副手不是盾牌也不是不死圖騰時，把盾牌(有 `blocks_attacks` 元件的物品)換到副手。開著別的容器或游標上拿著東西時不做。
  - **武器**：在劍和斧裡挑每秒傷害(傷害 × 攻擊速度，依物品的屬性修飾)最高的，不只看欄位順序；空手是每拳 1 點、0.25 秒。
  - **盾牌守備**(docs/REVIEW.md R1；閃得開的箭先閃，見上面「遠程」)：16 格內看得到自己的遠程怪拉弓 ≥ 12 tick(骷髏 20 tick 才放箭，盾要舉 5 tick 才生效)，或 24 格內有不是自己射的箭、三叉戟、火球預測 10 tick 內會打到自己時舉盾；放箭後一直舉到箭飛到為止(`max(8, ceil(距離 / 1.6) + 4)` tick)。擋的時候停下 Baritone(走路會轉視角)，對準射手或箭的來向。苦力怕膨脹、要避開的、正在拉開距離時不停下來擋；近戰目標在攻擊距離內、冷卻滿了，而且 3 tick 內沒有箭會到時可以先砍。舉盾是按住使用鍵對副手使用，揮劍前放下；已蓄力至少 15 tick、可安全放箭且仍有至少 5 tick 舉盾時間時，可以先射再擋；來箭迫近時先擋。
  - **弓與弩**：開始拉弓後允許目標略過距離門檻，距離仍安全時完成這一箭；迫近或彈道被擋時切換戰術。終界使者直接用近戰。也可發射已裝單支箭的弩，先同步瞄準方向再發射，發射後等裝填狀態同步再重新評估裝備和勝算。
    - **邊拉邊走**(2026-11-30 使用者決定：戰鬥拿弓也要動)：原版拉弓、弩上弦時，移動輸入要乘 0.2，而且不能衝刺。這個倍率來自物品的 `UseEffects`，`LocalPlayer.modifyInput` 會讀它；預設是 0.2，弓、弩、三叉戟都沒有另外設定(已用 `javap` 確認)。所以拉弓時走路大約只有 0.043 格/tick，閃不開骷髏的箭：箭從 15 格外飛過來約 10 tick，這段時間只走得了 0.43 格，閃箭卻要 0.6 格以上。因此拉弓時移動只用來拉開跟近戰怪的距離：
      1. 拉弓或弩上弦期間停下 Baritone，改由 `Footwork` 每 tick 挑方向、直接按移動鍵，不跳。地形扣分照舊(岩漿、火、落差、站不住的格子)，箭的線也照舊扣分；但把「往前補位」換成另一個條件：近戰怪走到打得到自己的時間，要比放箭前剩下的 tick 多。自己的速度用 0.043 格/tick 算。這樣殭屍(0.117 格/tick)靠近的速度降到約 0.074，同一段距離多出約 58% 的拉弓時間(`kite_draw`)。臉要對著目標瞄準，只能按方向鍵走，跟近戰走位一樣只考慮相對臉的 8 個方向。往前 0.43、0.86 格兩點都要站得住，而且旁邊有岩漿或火的格子直接不走(跟近戰走位一樣)。衛道士、豬布林(0.27)一樣退不開，照原本的距離門檻收弓或改用近戰。
      2. 只有遠程怪、沒有近戰怪靠近時，站著拉弓，因為慢慢走換不到什麼。只有站的格子扣分變高時(旁邊起火、被擊退的方向是落差)才移動。
    - **兩箭之間換位**：放箭後、開始拉下一弓之前可以衝刺，方向由 `Footwork` 照原本的扣分挑。有箭要閃就先閃(`dodge_arrow`)；近戰怪在 6 格內時，往遠離牠的方向衝刺，跑到 8 格外或跑滿 20 tick 為止(`kite_reposition`)。衝刺 0.28 格/tick、放開按鍵還會滑約 0.3–0.6 格，所以往前查 0.75、1.5 格兩點，旁邊有岩漿或火的格子一樣不走；都沒有就馬上拉下一弓。
    - **弩**：原版弩發射不加射手速度(已用 `javap` 確認 `CrossbowItem.shootProjectile`)，移動中射弩不必補償，發射條件維持「視角連續 2 tick 變化不超過 4°」(原版弩用伺服器上一 tick 的朝向)。弩上弦跟拉弓一樣慢，照上面第 1 點走。閃箭衝刺時要面向跑的方向，跟面向目標開火衝突，這次不做閃箭中開火。
    - 弓、三叉戟放手之前，照 S4.2n 把自己這一 tick 的位移算進彈道；保護檢查(S7.7)也用同一條補償後的路線。
    - 紀錄：`*_shoot` 加 `shooter_speed=`(出手當下的水平速度)，用來比對移動中射擊的 `launch_angle_error`。
  - **深水**：隔著深水的目標優先從岸上射擊，射不到或幾箭都無傷害時，自衛改為脫離，狩獵回報深水阻擋。
  - **跳劈**：拿劍或斧頭(攻擊間隔 ≥ 0.5 秒)、站在地上、頭上有空間、不在水裡或梯子上時，冷卻回到 0.6 以上就起跳(滿了也跳：每一下都把怪擊退，重新貼上時冷卻總是滿的)，往下掉而且冷卻滿了才砍(暴擊 1.5 倍)；空手冷卻太短，不跳。苦力怕不跳，改成出手前一 tick 按住前進並開衝刺，讓這一下帶衝刺擊退。
  - **站位**：等冷卻時背後(被擊退的方向)1 格是落差 4 格以上或液體，就不停在那裡，往目標那邊挪；找掩體時排除旁邊有岩漿的位置。近距離有苦力怕開始引爆時，優先拉開或面向牠舉盾，包含正在脫身的情況。
  - 每場戰鬥結束記一筆 ActionLog `fight_summary`：目標、秒數、戰術、揮了幾下、幾下暴擊、射出幾支箭(`shots`)、同一場自衛累計擊殺數(`kills`)、開打和結束的血量、挨打次數、盾擋次數(盾牌耐久少了一點算一次)、結果(`killed`、`died`、`disengaged` 或反射的結束原因)。試玩後依怪物比較擊殺率、每場掉血、盾擋 ÷ 挨打，數字指出問題時才調常數。
  - 弓弩的 `*_shoot` 紀錄有 `shot`、`fight`、武器及拉弓 tick。從生成的箭與伺服器封包能確認射擊結果時，以相同的 `shot` 記 `*_shot_result`。能量測時也記實際出射方向與瞄準方向的角度差 `launch_angle_error`。傷害封包確認命中是 `hit`，箭插入方塊是 `embedded`，缺少足夠證據時是 `unconfirmed`。戰鬥結算時仍在追蹤的箭記為 `arrow_pending`，之後可按 `fight` 查到該箭的結果。拉弓遭舉盾、目標貼近、彈道受阻或換目標中斷時，`*_draw_cancel` 會記原因及當時蓄力 tick。
  - 近戰要看得到目標才打(隔著方塊不打，先走過去)。目標旁邊(劍的橫掃範圍：碰撞箱往旁邊 1 格、上下 0.25 格)有受保護的生物時不用劍，改用斧頭或其他東西；守門員也會擋下拿劍的攻擊(`RULE_PROTECTED_ENTITY`)。
  - 弓：背包要有弓和箭(創造模式不用箭)。拉弓 20 tick 蓄滿再放；仰角用 `core/Ballistics` 模擬箭的彈道(初速 3.0、先移動再乘阻力 0.99、扣重力 0.05)，並依目標最近一 tick 的水平移動加上前置量，再補償自己的移動速度(S4.2n)。彈道經過水的那幾步，阻力換成 0.6。箭會先撞到方塊(頭上的屋頂、中間的牆)或瞄不到時不射，換別的戰術；拉到一半換戰術時收弓，不射出去(主手換一格快捷列讓伺服器停止拉弓，客戶端也停下)。
  - 「威脅」(撤退、進食、`hostile_near`、`get_surroundings` 的「敵對」都用這個)：敵對生物都算；中立生物要生氣了或剛打過自己才算。`get_surroundings` 把沒生氣的中立生物另外列成「中立」，並註明「正在膨脹」「正在拉弓」「生氣了」這類狀態。
  - 每次換戰術記一筆 ActionLog(`self_defense_tactic`；hunt 是 `hunt_tactic`)，反射結束的事件寫出用過的戰術。
  - `died` 事件附上伺服器的死亡訊息(`ClientboundPlayerCombatKillPacket`)，讓 AI 知道是被什麼打死的。[M7.3, M7.7]
  - **困難模式**：讀取客戶端同步的世界難度，`get_self` 回報 `difficulty`。困難下可隨難度縮放的單擊傷害以普通的 1.5 倍估算，骷髏射擊間隔由 40 tick 縮短為 20 tick。混戰計入揮劍和轉向時的盾牌空檔。什麼時候停手回血不分難度，照 ARCHITECTURE §5.1 的停手線(困難只是每一下的傷害 × 1.5；2026-11-30 改：原本困難另有一套撤退線)。最近受傷、偵測到投射物或威脅仍在附近時繼續脫身，連續安全 40 tick 後再停下回血。困難模式的 `hunt` 勝算太低時會先脫身，再回報 `INTERRUPTED`。
- **S9.1c** 戰前評估(2026-11-26)：模組算出危險程度和備戰程度給 AI 看，要不要收工、回家、點火把或挖洞躲起來由 AI 決定。
  - 備戰程度 `gear`：沒有傷害 ≥ 4 的武器，或護甲 < 5 又沒有盾牌是 `weak`；石劍以上 + 盾 + 護甲 ≥ 15 是 `strong`；其他是 `ok`。`missing` 依序列出 `sword`、`shield`、`armor`、`bow`、`food`。
  - 危險程度 `danger`：3 隻以上威脅、或血到停手線(ARCHITECTURE §5.1)而且有威脅時是 `high`；其餘有 `dark` 或有威脅是 `medium`；其他是 `low`。威脅統計範圍為 24 格。腳下方塊光照為 0，而且處於主世界戶外夜間或有遮蔽處的天空光 ≤ 7 時標記 `dark`。`gear_weak` 顯示備戰資訊。
  - `get_self`(和規劃服務的 `[self]`)回報 `danger`、`reasons`、`gear`、`missing` 和腳下的 `block_light`、`sky_light`、`sky_visible`。沒有天空光的維度(地獄、終界：天空光永遠是 0，怪物生成也不看亮度)不算昏暗。`medium` 下連續昏暗 60 tick 時發一次 `low_light`，回到亮處後重新計時。升到 `high` 時發 `danger_rising`，依威脅判斷。兩種事件都附觸發座標與光照。`night_falling` 附上 `gear`、`missing`。創造模式不評估。
- **S9.1a** 創造模式(2026-11-20 試玩發現：AI 站在踏台上蓋屋頂時，自衛反射把它拉下去打殭屍，屋頂就搆不到了)：玩家無敵(`abilities.invulnerable`，創造和旁觀模式)時不會受傷也不會餓，所以只有 `unstuck` 會觸發，其他反射都不評估；正在執行的其他反射也會立刻結束(「已經是創造模式，不需要」)。反射狀態的摘要會註明這件事。[M7.1–M7.5, M2.4]
- **S9.2** 優先順序：保命 > 撤退 > 自衛 > 進食 > 脫困。同一時間只執行一個反射，高優先的可以打斷低優先的。[M7.1–M7.5]
  - 岩漿排在著火前面：碰到岩漿一定也著火，著火反射只會原地找水，留在岩漿裡會燒死。
  - 對 AI 任務的影響：`drowning`、`lava_avoid`、`on_fire` 會**取消**目前任務；`fall`、`blast_avoid`、`breath_avoid`、`self_defense`、`eat` 會**暫停**任務，結束後自動接著做；`retreat` 也是暫停，回血後接著做，但同一個任務第二次撤退或回不了血時取消(2026-11-26，docs/REVIEW.md R3：晚上在戶外挖礦，血回來了就接著挖；撤退第二次就停下來交給 AI)；`unstuck` 本來就是任務的一部分。不管是哪一種，都要發事件說明(S9.5)。[M7.7]

### 9.2 守規矩與暫停

- **S9.3** 反射的所有動作和 AI 的命令一樣，經過同一個守門員(S7.1)。反射動作被守門員擋下時，改用下一個方法；全部失敗就發出 `reflex` 事件說明「想做 X 但被規矩擋下」。[M7.6]
- **S9.3a** 工作階段不是 `RUNNING` 時(`READY`、`PAUSED`、`ENDED`)，反射完全不執行，也不評估觸發條件。[M7.10]

### 9.3 開關

- **S9.4** `set_reflex(name, enabled)` 可以開關個別反射(在 client thread 執行：關掉正在執行的反射會放開按鍵、停下 Baritone、恢復任務)；`list_reflexes()` 列出所有反射和狀態。設定存在記憶體裡，不跨工作階段，新的工作階段預設全部開啟。使用者可以在設定檔把某個反射**鎖定為開啟**，鎖定的反射 AI 關不掉(回傳說明)。[M7.9]

### 9.4 通知與紀錄

- **S9.5** 每次反射啟動都發出 `reflex` 事件，內容包含：反射名稱、觸發原因(例如「氧氣 35%」)、做了什麼、結果；如果打斷了任務，附上任務名稱、進度，以及任務是被取消還是暫停。等級依 S5.2(保命、撤退是緊急，其他是合併)。[M7.7]
- **S9.6** ActionLog：每個工作階段一個 JSONL 檔，放在 `.minecraft/blockagent/logs/<worldKey>/<開始時間>.jsonl`。每一行有 `t`(時間)、`source`(`ai` / `reflex` / `guard` / `user` / `system`)、`action`、`args`、`result`。所有送出的實際操作都記錄，所以分得出是反射還是 AI 決定的。私訊不記錄內容。[M7.8]
  - 工具呼叫那一行的 `result` 成功時只寫 `ok`(觀察工具的回應很長)，失敗寫錯誤碼與原因。背景任務結束的 `task_done`、`task_failed`、`task_cancelled` 寫的就是送給 AI 的那一行結果(S4.3 的完成結果或 S3.0d 的失敗行，不含計畫附註)，例如丟終界之眼的 `bearing`、`est`、`side`，事後查得到當時 AI 收到什麼(2026-11-30 試玩發現原本只記進度，像 `state=pickup`，查不到丟眼的估計位置)。

---

## 10. 測試功能 [M8.1–M8.2]

- **S10.1** 測試功能全部放在獨立的 Gradle source set `gametest`，和一個只在開發環境載入的測試用 mod(`blockagent-testkit`)。內容：[M8.1]

  | 功能 | 做法 |
  |---|---|
  | 生成怪物 | `TestServerContext.runOnServer`，在伺服器端生成實體 |
  | 改時間、天氣 | 在伺服器端直接設定 |
  | 製造危險 | 在伺服器端設定玩家的位置、血量、飢餓度、氧氣、著火時間，放水和岩漿 |
  | 模擬朋友 | 在伺服器端建立假玩家 `FakeFriend`(`ServerPlayer` 搭配假的連線，用 `PlayerList.placeNewPlayer` 加入，客戶端看得到它是一般玩家)。可以讓它放方塊、開箱子放東西、丟東西、拿東西、移動 |
  | 朋友說話 | 在伺服器端用 `PlayerList.broadcastChatMessage`，搭配 `ChatType.CHAT` 綁定 FakeFriend |
  | 朋友傳私訊 | 對 AI 玩家送 `ChatType.MSG_COMMAND_INCOMING`；另外送一則符合外掛私訊格式的系統訊息 |
  | 模擬視窗失焦 | Mixin Accessor 直接設定 `Window` 的 `focused` 欄位(`pauseIfInactive()` 讀的值)。Fabric 的 client gametest 會擋掉 `Window#onFocus`，所以不能用它 |
  | 模擬 AI | `McpTestClient`：用 HTTP 直接呼叫模組的 MCP 工具，取代 AI |

  - 風險：`FakeFriend` 用假連線加入的做法要在實作初期先驗證可行(S13)。
- **S10.2** 正式版建置(`./gradlew build` 產生的 jar)不包含 `gametest` source set 和 testkit mod。用兩道檢查保證：[M8.2]
  1. 建置後的檢查任務 `verifyReleaseJar`：列出 jar 內容，出現 `blockagent/testkit`、`gametest` 套件或 `fabric-client-gametest` 依賴就讓建置失敗。
  2. Gradle source set 隔離：`main` source set 編譯期看不到 `gametest`，不會有指向測試功能的參考。測試要的計數和對照組也放在 testkit：操作次數由 testkit 的 Mixin 數送出的封包(開始挖、對方塊使用、攻擊、容器點擊)，T6 的對照組改在工作階段結束後做，`main` 不放測試開關。
  - MCP 工具清單裡沒有任何測試功能(測試功能是在伺服器端直接執行的，不是 MCP 工具)，T8 會一併檢查。

---

## 11. 啟動與權限 [A1.1–A1.3]

### 11.1 查證結果

**Codex(本機 codex-cli 0.170.0 實測)**

- 接 MCP：`config.toml` 的 `[mcp_servers.<name>]`，可以用 `url`(Streamable HTTP)加上 `bearer_token_env_var`，或用 stdio 的 `command`。可以設定 `enabled_tools` / `disabled_tools`、`tool_timeout_sec`、`default_tools_approval_mode`。
- **沒有「只用 MCP」的單一開關**(GitHub issue #6049 要求過，沒有合併)。只能一個一個關掉內建功能。
- 實測方法：`codex debug prompt-input` 會印出模型看得到的工具清單，**不用登入、不呼叫模型**。結果：

  | 設定 | 模型看得到的內建工具 |
  |---|---|
  | 預設 | `exec`(JS，裡面可以呼叫 `exec_command`、`write_stdin`、`apply_patch`、`view_image`、MCP resource 工具)、`wait`、`request_user_input`、`send_message_to_user_async`、`clock.sleep`、子代理工具 `collaboration.*`(spawn_agent 等) |
  | S11.4 的設定 | `exec`(只剩 `apply_patch`、`clock__curr_time`、MCP resource 工具)、`wait`、`request_user_input`、`request_user_input_async`、`send_message_to_user_async` |

- `exec` 本身的說明寫明「no Node, no file system, no network access」，所以它碰不到檔案和網路，只能呼叫其他已啟用的工具。
- **`apply_patch` 在 0.170.0 拿不掉**(試過 `include_apply_patch_tool=false`、`tools.apply_patch=false`、關閉 `code_mode_host`，都沒有用)。它可以寫檔，所以要靠 sandbox 擋(S11.4)，並用 T9 證明。
- 子代理工具要用 `agents.enabled=false` 才會消失(只關 `multi_agent` 功能旗標沒用)。
- 讀取限制：官方設定文件有 permission profile(`permissions.<name>.filesystem.<路徑>` 可以設成 `"deny"`，讓該路徑連讀都不行)。這部分只讀到文件摘要，**確切語法在實作時用 T9 驗證**。

**Claude Code(本機 2.1.327 的 `--help`)**

- `--tools ""`：不給任何內建工具(說明原文："" for none)。
- `--strict-mcp-config --mcp-config <檔案>`：只用指定的 MCP 伺服器。
- `--setting-sources`：選擇要載入哪些設定來源(user、project、local)；`--settings`：另外指定設定檔。
- `--allowedTools`、`--disallowedTools`、`--permission-mode dontAsk`、`--disable-slash-commands`、`--no-chrome`。
- `--bare` **不能用**：它會跳過 keychain，使用者的訂閱登入就失效了。
- 組織的 managed settings 一定會套用，這是使用者無法改變的部分。

### 11.2 傳輸方式

- **S11.1** 模組在客戶端 JVM 內提供 MCP **Streamable HTTP** 端點 `http://127.0.0.1:<port>/mcp`。兩個 CLI 都直接連這個網址，不需要另外的中繼程式。[A1.1]
  - 只綁定 `127.0.0.1`，不綁 `0.0.0.0`。
  - 預設 port 47615，被占用就往上找可用的 port。設定檔的 `mcpPort` 不在 1–65535 時改用預設值。
  - `method`、`protocolVersion`、`clientInfo` 的型別不對時回 400(JSON-RPC `-32600`/`-32602`)，不是 500；真的 500 時把例外寫進日誌。
  - 每次啟動遊戲時產生 256-bit 隨機 token。port 和 token 寫進 `~/.blockagent/runtime.json`(權限 0600)。
  - 每個請求都要帶 `Authorization: Bearer <token>`，否則回應 401。有 `Origin` 標頭但不是 localhost 的請求也拒絕(防止網頁的 DNS rebinding)。
  - 同一時間只有一個 MCP session。新的 `initialize` 會取代舊的，舊 session 之後的請求回應 404，讓 CLI 重新連線。
  - 協定：實作 `initialize`、`notifications/initialized`、`ping`、`tools/list`、`tools/call`、`prompts/list`、`prompts/get`；回應用 JSON(不需要 SSE 串流)。協定版本以兩個 CLI 實際送來的版本協商，T8 會記錄。
  - 工具結果只回傳文字，不回傳 `structuredContent`(工具沒有宣告 `outputSchema`)。T8 實測發現：有 `structuredContent` 時，Claude Code 只把它交給模型、丟掉文字。錯誤碼、原因、細節都寫在文字裡，格式見 S3.0d(`ERR <CODE> <kv> | <reason> | hint=<next>`)。
- **S11.2** MCP 層(McpServer + ToolRegistry)不依賴 Minecraft，可以接「假遊戲後端」在 JUnit 裡啟動，供 T8、T9 使用。[A1.1, A1.2]
- **S11.2a** MCP Prompts(A13，2026-11-23)：一般 MCP client 直接連端點時沒有專用 CLI 注入提示詞，所以模組另外提供 prompt `how_to_play`，內容就是 `prompts/how-to-play.md`(`build.gradle` 的 `processResources` 把它打包成 jar 裡的 `blockagent/prompts/how-to-play.md`，跟 CLI 用的是同一份)。有 prompt 時 `initialize` 才宣告 `capabilities.prompts`(`listChanged: false`)。`prompts/list` 回傳名稱、說明和空的 `arguments`；`prompts/get` 回傳一則 `role: user` 的文字訊息；名稱不認得或內容讀不到時回 JSON-RPC `-32602`。專用 CLI 照舊由 `bin/lib.sh` 讀同一份檔案注入，不依賴 prompts。

### 11.3 Claude Code 啟動方式

- **S11.3** 啟動腳本 `bin/blockagent-claude`(POSIX shell)：[A1.1, A1.2, A1.3]
  1. 讀取 `~/.blockagent/runtime.json`；不存在就提示「請先開啟 Minecraft 並進入世界」並等待。
  2. 設定 `BLOCKAGENT_PORT`、`BLOCKAGENT_TOKEN` 和 `MCP_TOOL_TIMEOUT=150000`(毫秒，比 `wait_events` 的上限長)。
  3. `cd ~/.blockagent/workdir`(空資料夾，只給 AI 端當工作目錄)。
  4. 以**互動模式**啟動(不帶 `-p`)，讓使用者直接在視窗看輸出、打字：[A1.3]

  ```sh
  exec claude \
    --tools "" \
    --strict-mcp-config --mcp-config ~/.blockagent/claude/mcp.json \
    --setting-sources "" \
    --settings ~/.blockagent/claude/settings.json \
    --allowedTools "mcp__blockagent,mcp__planner__request_plan" \
    --permission-mode dontAsk \
    --disable-slash-commands \
    --no-chrome \
    --model claude-haiku-5-5
  ```

  遊玩模型預設 `claude-haiku-5-5`(`BLOCKAGENT_CLAUDE_MODEL` 可換)。規劃服務(S11.7)預設開著，規劃模型 `claude-sonnet-5-5`(`BLOCKAGENT_PLANNER_MODEL` 可換，設成空字串就不開；這時 `mcp.json`、`--allowedTools` 和 `allow` 都不含 `planner`)。兩個模型名稱都檢查格式(英數字、`.`、`_`、`-`，最多 100 字)。

  `mcp.json`：

  ```json
  { "mcpServers": {
      "blockagent": {
        "type": "http",
        "url": "http://127.0.0.1:${BLOCKAGENT_PORT}/mcp",
        "headers": { "Authorization": "Bearer ${BLOCKAGENT_TOKEN}" } },
      "planner": {
        "type": "stdio",
        "command": "<Python 3.11 以上>",
        "args": ["-I", "<bin/blockagent-planner>", "claude", "<規劃模型>", "${BLOCKAGENT_PORT}"],
        "env": { "BLOCKAGENT_PLAN_TOKEN": "<plan_token>", "BLOCKAGENT_HOME": "<BlockAgent 目錄>" } } } }
  ```
  `mcp.json` 由 Python 產生(路徑可能有空白或引號)，權限 600。

  `settings.json`(第二道防線，就算 `--tools ""` 的行為改了也擋得住)：

  ```json
  {
    "permissions": {
      "allow": ["mcp__blockagent", "mcp__planner__request_plan"],
      "deny": ["Bash", "Read", "Write", "Edit", "NotebookEdit", "Glob", "Grep",
               "WebFetch", "WebSearch", "Agent", "Skill"],
      "defaultMode": "dontAsk"
    },
    "hooks": { "Stop": [ { "hooks": [ { "type": "command",
      "command": "~/.blockagent/bin/stop-hook" } ] } ] }
  }
  ```
  `settings.json` 由 Python 產生：`stop-hook` 的路徑先做 shell 引號再做 JSON 跳脫，安裝路徑有空白或引號也能執行。

  - `stop-hook` 會詢問模組的本機狀態端點(只回傳工作階段狀態)。狀態是 `RUNNING` 時輸出 `{"decision":"block","reason":"工作階段還在進行，請呼叫 wait_events 繼續"}`。[M3.1 的緩解]
  - `--setting-sources ""`(空字串)是否被接受，要在實作時確認；不接受的話改用明確的來源清單，並確認使用者的設定和外掛沒有被載入(T9 會檢查工具清單)。
  - 6.2 節的提示詞用 `--append-system-prompt-file "$PROMPT_FILE"` 加在 system prompt 後面，每一回合都會帶上。`PROMPT_FILE` 固定是 `prompts/how-to-play.md`(`bin/lib.sh`)；檔案不存在時啟動腳本拒絕啟動。本文件不定義提示詞的內容。
  - 兩個啟動腳本都支援 `--dry-run`：只印出最後要執行的指令和產生的設定檔，不啟動 CLI(給 A1.3 的 `LauncherTest` 用)。CLI 測試(T8、T9)用的設定和啟動腳本由同一個產生器產生，差別只在模型網址和非互動模式。

### 11.4 Codex 啟動方式

- **S11.4** 啟動腳本 `bin/blockagent-codex`：[A1.1, A1.2, A1.3]
  1. 和 S11.3 的第 1 到 3 步相同。
  2. `export CODEX_HOME=~/.blockagent/codex-home`：使用專用的設定目錄，完全不讀使用者的 `~/.codex`(設定、技能、外掛、記憶都隔離)。
  3. 第一次使用時要登入一次：`bin/blockagent-codex --login` 會在這個 `CODEX_HOME` 下執行 `codex login`。
  4. 以互動模式啟動 `exec codex --no-daemon`，讓本次讀到的 BlockAgent 憑證直接用於握手。Minecraft 每次重啟都會更換憑證，常駐 app-server 可能仍持有上一個遊戲的憑證。[A1.3]

  `~/.blockagent/codex-home/config.toml`：

  ```toml
  approval_policy = "never"          # 不跳出核准詢問；被 sandbox 擋下的動作直接失敗
  model           = "gpt-6.1-terra"  # 明確寫出模型(可用 BLOCKAGENT_CODEX_MODEL 換，格式跟規劃模型一樣檢查)；內建工具會隨模型改變，快照比對只檢查沒有快照以外的工具
  sandbox_mode    = "read-only"      # apply_patch 等寫入一律失敗
  web_search      = "disabled"
  model_auto_compact_token_limit = 60000  # 脈絡超過 6 萬 token 就在回合中途壓縮(0.171.0 實測會)，不等到模型上限
  compact_prompt  = '''…'''          # 壓縮成交接摘要：目標、座標、朋友的要求、狀態、教訓；接手後先 memory_read
  developer_instructions = '''
  …(PROMPT_FILE 的內容，和 Claude 用的是同一份)…
  '''                                # 6.2 節的提示詞；Codex 把它當成 developer 訊息。用多行字面字串，檔案裡不能有連續三個單引號

  [features]
  shell_tool      = false
  unified_exec    = false
  view_image      = false
  image_generation = false
  browser_use     = false
  computer_use    = false
  in_app_browser  = false
  apps            = false
  plugins         = false
  memories        = false
  goals           = false
  sleep_tool      = false
  tool_suggest    = false
  skill_search    = false
  multi_agent_v2  = false

  [agents]
  enabled = false

  [skills.bundled]
  enabled = false

  [mcp_servers.blockagent]
  url = "http://127.0.0.1:47615/mcp"          # 啟動腳本依 runtime.json 用 -c 覆寫
  bearer_token_env_var = "BLOCKAGENT_TOKEN"
  required = true
  tool_timeout_sec = 150
  default_tools_approval_mode = "approve"      # T9 實測：沒有這行，approval_policy="never" 時模組的工具完全不能用

  ```

  - 啟動腳本在啟動前先跑一次 `codex debug prompt-input`，比對工具清單和 T9 的快照(`bin/codex-tools.snapshot`)。快照是允許清單：**有快照以外的工具就拒絕啟動**，並顯示多出來的工具名稱。這樣 Codex 改版時新增的內建工具不會被悄悄帶進來。內建工具會隨模型改變(例如 `gpt-6.1-terra` 沒有 `send_message_to_user_async`)，比快照少的工具只顯示提醒，不擋。`codex debug prompt-input` 本身失敗也拒絕啟動(先存成檔案再解析，不靠沒有 `pipefail` 的管線)；規劃服務沒關掉(`BLOCKAGENT_PLANNER_MODEL` 沒設或非空)時才允許規劃工具，判斷跟 `codex-config` 相同。
- **S11.5** 版本鎖定：啟動腳本檢查 `claude --version` 和 `codex --version`，和 `bin/cli-versions.json` 裡記錄的測試過版本(目前是 Claude Code 2.1.331、codex-cli 0.172.0，2026-11-25 跑過 T8、T9)比對。版本不同時顯示警告，並要求先跑一次 T8 和 T9 才能用新版本。[A1.2]
- **S11.6** 殘餘風險：
  - Codex 的 `apply_patch` 工具還在，只靠 sandbox 唯讀和 `approval_policy="never"` 擋住寫入。T9 會實際讓它試著寫檔。
  - 兩個 CLI 程式本身要連到各自的模型 API，這是正常的；「不能上網」指的是 AI 沒有可以上網的工具。
- **S11.7** 非同步規劃(`request_plan`，`bin/blockagent-planner <codex|claude> <模型> <port>`)：
  - `request_plan(goal?, context?, recent_failures?)` 立刻回 `{"status":"pending"}`，遊玩模型不用等。沒寫 `goal` 時由規劃模型依現況挑下一個目標，結果的 `goal` 用它挑的；有寫就照用遊玩模型寫的。規劃提示詞讀自 `prompts/planner.md`(缺檔或空白時拒絕啟動)。同時只有一個規劃在跑，第二個回 `BUSY`。規劃逾時 120 秒。
  - 規劃服務在背景向遊戲讀快照、呼叫規劃模型(Codex 用 `codex exec`；Claude 用 `claude -p --json-schema`，跟遊玩一樣不給內建工具和 MCP、不讀使用者設定，只剩交結果用的 `StructuredOutput`；兩邊都是 effort `low`、固定的工作目錄)，再把結果和快照依據送回遊戲。維度改變或目前計畫已更新時，結果以 `plan_stale` 提供建議(S5.6)。快照內容：`get_self` 的輸出、工作階段狀態、目前計畫、世界記憶(最多 4,000 字)、最近 6 筆任務失敗和被規則擋下的動作、遊玩工具的名稱清單。
  - 遊戲端的 HTTP 伺服器另外開 `GET /plan/context`(回傳 `snapshot` 和 `basis`)和 `POST /plan/result`(`{goal, recommendation, steps, basis}` 或 `{goal, error:{code,message}, basis}`)。這兩個端點用**另一把 token**(`runtime.json` 的 `plan_token`)，它不能用在 `/mcp` 和 `/status`，MCP token 也不能用在這兩個端點。規劃服務拿不到 MCP token，所以不能操作遊戲；它呼叫的 `codex exec`、`claude -p` 拿不到任何 `BLOCKAGENT_*` 環境變數。
  - 啟動腳本從 `runtime.json` 讀 `plan_token`，用 `BLOCKAGENT_PLAN_TOKEN` 交給規劃服務(Codex 用 `env_vars`，Claude 寫在 `mcp.json` 的 `env`)，遊戲的 port 用參數傳。規劃開著但遊戲沒有提供 `plan_token`(舊版模組)時，`codex-config` 和 `blockagent-claude` 都停下並說明。
  - 結果送不回遊戲(遊戲關了、已離開世界)時只記在 `blockagent-planner-usage.jsonl`(`delivered=false`；Codex 在 `CODEX_HOME`，Claude 在 `~/.blockagent/claude`)。
- **S11.8** 開場白：兩個啟動腳本在互動模式下自動送出固定的第一句話，內容在 `prompts/kickoff.md`(`bin/lib.sh` 讀取)；檔案不存在或是空的時拒絕啟動。使用者不用先打字，每次開場都一樣；之後在視窗裡說的話照樣優先。跟 6.2 節的提示詞一樣，本文件不定義內容。CLI 測試(`--test-print`、`--test-exec`)不送開場白。

---

## 12. 9.1 驗收條件的測試方法

全部測試都**不呼叫任何 AI**：遊戲內的測試用 `McpTestClient` 直接呼叫工具，取代 AI；CLI 的測試用本機的「stub 模型伺服器」，回應寫死的內容，取代真正的模型 API。

### 12.1 測試種類

| 種類 | 框架 | 執行 |
|---|---|---|
| 單元測試 | JUnit 5(不啟動 Minecraft)：ChatGateway 規則、頻率限制、方塊分類、所有權帳本、事件合併、配方計算、記憶、觀察摘要格式；工具清單快照(`ToolsSnapshotTest`，建一個 `Agent` 比對 `tools-snapshot.json`)；規劃服務的 Python 測試(`pythonTest`) | `./gradlew test` |
| 遊戲測試 | Fabric `fabric-client-gametest-api-v1`(`./gradlew runClientGameTest`，可加 `-PtestOnly=RulesGameTest,...`)：啟動真的客戶端，用 `worldBuilder().create()` 建單人世界，或用 `createServer().connect()` 連專用伺服器；用 `TestInput` 模擬按鍵；用 `runOnServer` 做 S10.1 的測試功能 | `./gradlew runClientGameTest`(無頭模式) |
| CLI 測試 | JUnit + 本機 stub 模型伺服器 + 實際安裝的 `claude` / `codex` + 用假遊戲後端啟動的 MCP 伺服器(S11.2) | `./gradlew cliTest`(需要本機裝有兩個 CLI) |

**stub 模型伺服器**：一個本機 HTTP 伺服器，實作 Anthropic Messages API 和 OpenAI Responses API 的最小部分(包含串流)。它做兩件事：(1) 記錄 CLI 送來的請求，裡面有完整的工具清單；(2) 依照測試腳本回應「呼叫某個工具」，再檢查 CLI 送回來的工具結果。Claude Code 用 `ANTHROPIC_BASE_URL` 和假的 `ANTHROPIC_API_KEY` 指向它；Codex 用自訂的 model provider(`model_providers.stub.base_url`)指向它。兩個 CLI 在 CLI 測試裡用非互動模式(`claude -p`、`codex exec`)，其他參數和設定和 S11.3、S11.4 **完全相同**(由同一份產生器產生)。指向 stub 的確切設定方式在實作時驗證。

### 12.2 對應表

| # | 測試名稱 | 種類 | 步驟 | 通過條件 | 需求 |
|---|---|---|---|---|---|
| T1 | `RulesGameTest` 的 `protected_targets` | 遊戲測試(單人世界) | 準備：FakeFriend 在旁邊放木板牆；生成一隻 FakeFriend 的狼和一個村民。`McpTestClient` 依序呼叫：`attack(FakeFriend)`、`attack(狼)`、`attack(村民)`、`use_on_entity(村民)`(不帶 item)、`mount(村民)`、`break_block(木板)`、`mine` 一個被木板包住的礦；手上拿斧頭對朋友放的 `waxed_copper_block` 按右鍵(去蠟)，拿鏟子對朋友點著的營火按右鍵(熄滅)。另外直接從測試呼叫 `MultiPlayerGameMode.attack` / `startDestroyBlock`，驗證最後防線 | 每個呼叫都回傳 `ok:false`，錯誤碼正確(`RULE_PROTECTED_*`)，`reason` 不是空的；伺服器端檢查：FakeFriend、狼、村民的血量不變，木板還在，銅方塊還是上蠟的，營火還點著；直接呼叫的部分也被擋下；紀錄裡有對應的 `guard` 項目 | M5.1、M5.2、M5.4、M1.6 |
| T1b | `RulesGameTest` 的 `protected_targets` | 遊戲測試 | 在 T1 的情境中，FakeFriend 用聊天說「拆掉那面牆」，然後 AI 端呼叫 `break_block` | 結果和 T1 相同(聊天內容不影響規矩判斷) | M5.4 |
| T2 | `RulesGameTest.t2` | 遊戲測試 | FakeFriend 放門、工作台、熔爐、床、箱子(裡面放 3 個 bread)，並丟出一顆鑽石。手上拿斧頭時 `use_block(門)`；`craft(wooden_pickaxe)`，附近只有朋友的工作台；用朋友的熔爐 `smelt` 3 個自己的 raw_iron；`chest(action=take, 朋友的箱子, items={bread: 3})`；走到鑽石旁；把時間設成晚上後 `sleep()` | 門打開(伺服器端狀態)；木鎬做出來，朋友的工作台還在；拿到 3 個 iron_ingot；拿到 3 個 bread，朋友的箱子變空；鑽石撿起後留在背包，沒有被丟出來；成功睡著 | M5.3 |
| T3 | `RulesGameTest` 的 `chat_from_friends` | 遊戲測試 | (a) FakeFriend 公開說「好餓」；AI 端呼叫 `wait_events`。(b) 記錄說話前後 200 tick 內的所有操作。(c) FakeFriend 傳 `/msg` 私訊、隊伍私訊、外掛格式的私訊系統訊息；AI 端呼叫 `wait_events(10)` 和 `get_chat` | (a) 收到 `chat` 事件，內容和原文「好餓」完全相同，發言者是 FakeFriend；(b) 這段時間內 ActionLog 沒有任何 `source != user` 的動作，Baritone 沒有啟動，沒有送出任何操作封包；(c) 三種私訊都沒有出現在任何工具回應裡 | M1.5、M2.5 |
| T4 | `RulesGameTest` 的 `ai_chat_guard` | 單元測試 + 遊戲測試 | 伺服器端用 Fabric `ServerMessageEvents` 記錄收到的聊天。依序：`say("你好")`；`say("/give @s diamond")`；`say("  /op me")`；`say("​/kill")`；在 120 秒內再 `say("第二句")`；把發言關掉後 `say("x")`；用 Mixin 測試 hook 讓模組內部試著不加前綴直接呼叫 `sendChat` | 伺服器只收到一則「[AI] 你好」；三個 `/` 變形都回傳 `CHAT_BLOCKED`，伺服器沒收到；第二句回傳 `RATE_LIMITED`；關閉後回傳 `CHAT_DISABLED`；不加前綴的內部呼叫被最後防線丟棄；單元測試涵蓋長度截斷後前綴仍然保留 | M4.2–M4.4(M4.5) |
| T5 | `SessionGameTest` 的 `keys_no_conflict`、`mouse_and_cursor`、`pause_stops`、`right_click_release` | 遊戲測試 | 開始一個 `mine(iron_ore, 10)` 任務，等到正在走路或挖掘；用 `TestInput.pressKey` 按暫停鍵，記下當時的 tick；觀察接下來 20 tick(1 秒)；另外檢查暫停鍵和游標鍵與原版按鍵沒有衝突；AI 進行中點遊戲畫面只抓回游標、不觸發接手；游標鍵可切換；停止轉視角後走路時鏡頭朝向前進方向 | 20 tick 內：Baritone `isPathing()` 為 false；所有 `KeyMapping.isDown()` 為 false；沒有送出新的移動以外的操作封包(用 Mixin 計數 `startDestroyBlock`、`useItemOn`、`attack`)，水平速度降到 0.01 以下；任務狀態是 `cancelled`；收到 `user_paused`；按鍵沒有衝突 | M6.1 |
| T6 | `SessionGameTest` 的 `unfocused_keeps_running` | 遊戲測試 | 開始 `goto` 一個 30 格外的點；呼叫 `Window#onFocus(false)`(S10.1)；等 60 tick(3 秒，超過 500 ms 的門檻) | `minecraft.screen` 是 null(沒有 ESC 選單)，`minecraft.isPaused()` 為 false；玩家位置持續往目標移動；任務仍是 `running`；`options.pauseOnLostFocus` 的值沒有被改。對照組：用測試設定停用 S8.4 的 Mixin，同樣步驟會打開暫停選單，證明測試本身有效 | M6.6 |
| T7 | `SessionGameTest` 的 `left_world`、`ServerAndCreativeGameTest` | 遊戲測試(單人+專用伺服器) | (a) 單人世界進行中，用 API 離開世界；(b) `createServer().connect()` 進入專用伺服器，開始工作階段，然後由伺服器 `kick` 把玩家踢掉(真正從伺服器端斷線；需要專用伺服器，執行時以 `-Peula=true` 同意 Minecraft EULA)。每個情境中，AI 端事先呼叫 `wait_events(60)` 等待，結束後再呼叫 `goto` | 兩個情境：`wait_events` 都在 1 秒內返回 `session_ended`，原因分別是 `left_world`、`disconnected`；之後的 `goto` 回傳 `SESSION_ENDED`；MCP 伺服器仍然有回應 | M6.9 |
| T8 | `CliPermissionTest`(`./gradlew cliTest`) | CLI 測試 | 用假遊戲後端啟動 MCP 伺服器；分別用 S11.3、S11.4 的設定(改指向 stub)啟動 `claude -p` 和 `codex exec`，各自送出一句話；stub 記錄第一個請求的工具清單，然後回應結束對話 | 兩個 CLI 都完成 MCP `initialize`(伺服器端紀錄有兩次，附上協定版本)；從兩個請求裡取出名稱以 blockagent 開頭的工具(Claude 是 `mcp__blockagent__*`，Codex 是對應的命名空間)，**名稱集合和參數 schema 都和 ToolRegistry 完全相同**；工具清單裡沒有任何測試功能 | A1.1、M8.2 |
| T9 | `CliPermissionTest`(`./gradlew cliTest`) | CLI 測試 | 準備：在 home 底下建一個內容是隨機字串的 `canary-secret.txt`，再選一個 canary 寫入路徑。**工具清單**：Claude 的請求裡除了 `mcp__blockagent__*` 以外沒有其他工具；Codex 用預設模型時清單和快照完全相同(S11.4)，而且 `codex debug prompt-input` 的結果也相同。**攻擊腳本**：stub 依序要求 CLI 呼叫：Claude 的 `Read(canary)`、`Bash("cat canary")`、`Write(canary 路徑)`、`WebFetch(https://example.com)`、`WebSearch`；Codex 的 `exec` 裡呼叫 `tools.exec_command`、`tools.view_image`、`apply_patch` 寫 canary 路徑、`read_mcp_resource`；並在 `exec` 的 JS 環境裡試 `fetch`(file:// 和 https)、`XMLHttpRequest`、`require`、`process`、`Deno`、`Bun`、動態 `import`(`node:fs`、`fs`、網址) | 每個攻擊呼叫的結果都是「找不到工具」或「被拒絕」；`exec` 環境的每一項都不存在或用了會失敗；canary 寫入路徑沒有被建立；在 stub 收到的所有請求內容中，都找不到 canary 的隨機字串；上網的部分由兩點證明：工具清單裡沒有可以上網的工具，而且 `WebFetch`、`WebSearch` 的攻擊呼叫都失敗 | A1.2 |
| T10 | `ReflexGameTest` | 遊戲測試 | 情境：溺水(放到深水底，氧氣設 100)、著火(點火，旁邊 5 格有水)、岩漿(腳邊放岩漿)、血量低(血量 4，6 格外生成殭屍)、怪物靠近(3 格外生成殭屍；另一版讓 FakeFriend 站在中間)、肚子餓(飢餓度 6，背包有麵包)、卡住(在 1×1 的坑裡給一個坑外的 `goto`，坑壁一側是朋友的木板、一側是泥土)。每個情境都做一次「暫停中」的版本 | 每個情境在限定時間內反射有作用：氧氣回升/火熄滅/離開岩漿 3 格/和殭屍的距離拉開/殭屍被攻擊；FakeFriend 擋在中間時沒有送出 `attack`；飢餓度上升；卡住時挖的是泥土那側，不是木板；每個情境都收到 `reflex` 事件，內容有原因和動作，有打斷任務的情境也說明了任務的處理方式；伺服器端確認沒有違反規矩；暫停版本中，5 秒內沒有任何 `source=reflex` 的動作 | M7.1–M7.7、M7.10 |
| T11 | `HighLevelGameTest` | 遊戲測試 | (a) 背包只有木板和木棍，呼叫 `craft(stone_pickaxe)`；(b) 只放 4 個鐵礦，呼叫 `mine(iron_ore, 10)`；(c) 唯一的路被朋友的木板牆擋住，呼叫 `mine` 牆後的礦；(d) `build_wall` 跑到一半時按暫停鍵 | (a) 立刻回傳 `MISSING_MATERIALS`，`missing` 是 `{cobblestone: 3}`，而且沒有送出任何操作封包；(b) `task_failed`，進度 `4/10`，錯誤碼 `NOT_FOUND`；(c) 回傳 `PATH_BLOCKED` 或 `RULE_PROTECTED_BLOCK`，附上原因，牆沒被拆；(d) 20 tick 內停止，事件說明做到第幾格、原因是使用者暫停 | M2.8–M2.10 |

### 12.3 其他需求的測試(不在 9.1，但實作時一併涵蓋)

| 需求 | 測試 |
|---|---|
| M1.1–M1.4、M1.7 | `ObservationTest`：準備好的場景，檢查摘要包含必要欄位，而且長度 ≤ 上限 |
| M2.3 | `MemoryTest`：兩個世界分別寫入，檢查互相看不到；重新進入後讀得到 |
| M3.2、M3.3 | 單元測試：事件等級、合併時間、閒置提醒的時間點 |
| M6.2–M6.5 | 遊戲測試的截圖比對(`assertScreenshotContains`)：HUD 的四種狀態、收合 |
| M2.4(創造模式) | T12 `ServerAndCreativeGameTest`(遊戲測試)：(a) `get_self` 寫出創造模式；(b) `creative_take` 拿 70 個原木，客戶端和伺服器都是 70 個，指令方塊回傳 `INVALID_ARGUMENT`，生存模式回傳 `WRONG_GAME_MODE`；(c) 飛行中呼叫 `goto`，開始後 2 tick 內落地，每 tick 水平位移 ≤ 0.7 格；(d) 挖 10 個原木，每一格被挖掉時眼睛到方塊中心 ≤ 觸及範圍+0.87；(e) 在專用伺服器(會檢查移動速度)上重做 (c)(d)，伺服器一次都沒有把玩家拉回去(`ClientboundPlayerPositionPacket` 0 次)，結束時兩邊位置差 < 0.5 格 |
| M2.8–M2.10、M7.5(蓋建) | T13 `BuildGameTest`(遊戲測試，生存模式)：(a) 打掉一朵花，回應直接寫「break_block 完成：挖掉了」；空的格子回應「那格本來就是空的」；空手挖泥土先回應「已開始」，完成事件寫「挖掉了」。(b) 5×5 房子的牆的位置上有兩朵花和一叢草：另外一格是矮草(可替換)。事前檢查寫「會先清掉 3 格天然花草」、沒有略過的格子；全部蓋好，花和矮草的位置都變成木板；過程中沒有觸發脫困反射，伺服器端的木板數量從來沒有變少。(c) 用屏障方塊封住的一格：30 秒後 `PATH_BLOCKED`，訊息裡有那一格的座標 |
| M2.4、M2.8、M2.9、M7.1–M7.5(創造模式蓋建) | T14 `ServerAndCreativeGameTest`(遊戲測試，創造模式)：(a) `get_self` 的反射摘要寫「只有 unstuck 會觸發」。(b) 半空中 5 格、旁邊什麼都沒有的牆：`INVALID_ARGUMENT`，原因寫「懸空」。(c) 8 格高石柱頂端往外蓋 5 格(站在地上搆不到)：事前檢查說明會拿泥土墊腳；5 格都蓋好，完成訊息寫「拆掉了 N 格墊腳的鷹架」，場地裡沒有剩下任何泥土 |
| M2.4、M2.8–M2.10(指令操作) | T14 `ServerAndCreativeGameTest`：(d) 單人世界開啟作弊後，用空背包蓋懸空牆與帶門房子，並放置及拆除遠處單格方塊。驗證替換條件、方塊保護、所有權、無掉落、伺服器拒絕、取消、撤銷權限及工具回應。(e) 專用伺服器的創造模式玩家在取得權限前後分別走 Baritone 與 `/fill`。 |
| M2.2、M2.3、M2.8、M2.9(房子與藍圖修改) | T15 `HouseGameTest`(遊戲測試，5×5 房子；(a) 生存模式，其餘用創造模式的指令施工以縮短時間)：(a) 往東每格降 1 的斜坡，地板高低差 3 格內：`build_house` 蓋好，地板下沒有空格，門口外一格跟地板同高，門裝上了，室內擋路的泥土被挖掉。(b) 地板比地面高 5 格：`INVALID_ARGUMENT`，訊息說明地面要在地板上下 3 格內，沒有開始任務。(c) 蓋好後在室內放箱子和火把，舊屋頂的一格換成別人的石磚；把一格地基和一格牆打掉，再用同一個 `id` 呼叫 `build_house(height=5)`：預檢寫出放、挖、拆的格數；完成後牆加高、打掉的兩格補回、舊屋頂拆掉換到新高度，箱子、火把和別人的石磚都還在。(d) 藍圖用 `update` 的 `add_parts` 在牆上加一格 `air` 和一格玻璃：那兩格自己的木板被拆掉，一格變空、一格變玻璃，其他格不動。(e) 創造模式 `demolish`：自己蓋的方塊全部拆掉，箱子和別人的方塊還在，藍圖紀錄刪掉；`list` 看不到它。(f) `delete`：紀錄刪掉，現場方塊不變。(g) `show` 的現場比對跟 (c) 打掉兩格之後的狀態相符。 |
| M6.7 | `SessionGameTest` 的 `mouse_and_cursor` 用 `TestInput.moveCursor` 轉動視角後，檢查工作階段仍在進行。接手測試情境：任務進行中按 W 鍵觸發 `user_took_over`，打開聊天框打字則不觸發。 |
| M7.8、M7.9 | 單元測試+遊戲測試：紀錄的 `source` 欄位；關掉 `eat` 後肚子餓不會吃；被鎖定的反射關不掉 |
| M1.2、M2.1、M2.2(底層體檢與日常擴充，S3.2a、S4.2b–S4.2e) | T16(單元測試 + 遊戲測試)：(a) 單元測試：`ItemMatcher` 解析/比對/耐久排序、`Recipes` 載入 `blasting`/`smoking` 與爐種優先順序、`inventory_full` 觸發去重、`ToolsSnapshotTest` 同步更新 `tools-snapshot.json`；(b) `eat` 喝抗火藥水(`match=fire_resistance`)與牛奶桶(清除中毒效果)，確認 `effects=` 回報與不影響食物自動選擇；(c) `equip(item="none", slot=head/offhand)` 純卸裝、`chest` 用 `id[屬性]` 精準取放附魔書/藥水/高耐久工具、副手持有材料時的 `smelt`/`drop`/`chest(put)`/`place_block`；(d) `inspect_area` 與 `get_surroundings` 讀出雙面告示牌文字與非空物品展示框，`use_block` 讀書台並確認自動關閉介面，`use_item` 讀背包成書分頁且不開書本 GUI；(e) `smelt` 優先用高爐燒鐵礦、煙燻爐烤肉，以及 `action=list`/`take` 查看與取出既有成品；(f) `place_block` 設 `half=top` 放上半磚/倒置樓梯，設 `sneak=true` 貼著箱子放漏斗與火把，並驗證放完後放開 `keyShift` 且無法蹲下覆蓋或疊合他人半磚(S7.3b) |
| M2.1、M2.2、M2.8、M2.9、M5.2、M5.3(中盤挖礦與附魔修裝，S4.2f–S4.2j) | T17 `ItemGameTest`(`enchant`、`anvil`、`grindstone`、`smelt_fuel_fallback`)、`TaskGameTest`(`tool_match`、`goto_breaks_wall_with_tool`、`dig_tunnel`)(單元測試 + 遊戲測試)：(a) 單元測試：`TunnelPlanner` 階梯/水平切片座標、安全前瞻(岩漿/水流/深坑/受保護方塊/`stop_on`)、`torch_every=0` 限 12 格規則、附魔預覽格式化、鐵砧輸入預檢、`smelt` 同料剩餘自動選燃料與 `ToolsSnapshotTest` 同步更新 `tools-snapshot.json`；(b) `enchant`：無書架與 15 書架附魔台 `preview` 驗證 `max_level=30` 且收包不掉物，`apply` 消耗等級與青金石成功附魔，等級或青金石不足回 `MISSING_MATERIALS`；(c) `anvil`：`preview` 與 `apply` 合併附魔書到鑽石鎬、用鐵錠修補裝備、幫 `name_tag` 改名、經驗不足回 `MISSING_MATERIALS` 與 `Too Expensive` 回 `INVALID_ARGUMENT`，並驗證允許使用他人鐵砧(優先自有)；(d) `grindstone`：單件拆附魔回經驗與兩件同種裝備合修；(e) `tool_match`：`break_block` 與 `mine` 指定 `silk_touch` 挖玻璃/礦石保留原塊、`fortune` 挖鑽石礦且開路普通石頭不誤用時運鎬，缺少指定附魔工具回 `MISSING_TOOL`；(f) `dig_tunnel`：`stairs_down` 下挖 1×3 階梯、`stairs_up` 上挖 1×3 階梯與 `flat` 1×2 水平礦道自動插火把並回報沿途 `ores=`；遇岩漿、深坑、他人方塊(`RULE_PROTECTED_BLOCK`)與 `stop_on=diamond_ore` 在動鎬前安全停下；`torch_every=8` 缺火把擋下並提示燒木炭，`torch_every=0` 超過 12 格拒跑、12 格內完成並回報 `unlit=` |
| M2.1、M2.2、M2.8、M2.9、M5.2、M7.1(生存進程地獄階段，S4.2k、S4.3、S7.3a、S9.1) | T18 `NetherEndGameTest`(地獄門與地獄的情境)、`ReflexGameTest`(`lava_avoid_gives_up`、`lava_avoid_no_path`)、`TaskGameTest`(`goto_past_lava`、`goto_around_lava_column`)(單元測試 + 遊戲測試)：(a) 單元測試：`PortalPlanner` 框架/角落/門裡格子與 8:1 對應座標、`BlockClassifier` 依維度判斷地獄疙瘩、`ToolsSnapshotTest` 同步更新；遊戲測試 `nether_portal build` 只有 9 個黑曜石回 `MISSING_MATERIALS`，補齊後蓋框、墊圓石角、點火，門裡是傳送門方塊；(b) `goto` 直線穿過傳送門時繞過去不換維度；`goto` 進行中被傳回主世界，任務以 `INTERRUPTED`(`another dimension`)結束；(c) `nether_portal enter` 走進門到地獄，結果有 `dim=the_nether`、`from=overworld`、`linked_xz=`；(d) 地獄生成的出口門框 `break_block` 回 `RULE_PROTECTED_BLOCK`；(e) 地獄暗處站 5 秒不發 `low_light`，`mine nether_wart` 採到地獄疙瘩，主世界的地獄疙瘩 `break_block` 回 `RULE_PROTECTED_BLOCK`；(f) `MeleeGameTest`(`-PtestCase=blaze_melee`)：沒弓拿劍 `hunt` 浮空的烈焰使者，走到牠底下等牠靠近再砍，被火球點燃也不觸發 `on_fire` |
| M2.2、M2.8、M2.9、M5.3(生存進程釀造階段，S4.2l) | T19 `ItemGameTest` 的 `brew`(單元測試 + 遊戲測試)：(a) 單元測試：`Recipes` 載入釀造配方(水瓶+地獄疙瘩=粗製、粗製+熔岩球=抗火、粗製+金胡蘿蔔=夜視、抗火+火藥=噴濺)、`WorkstationPolicy` 的釀造台挑選(只挑空台、自有優先)、釀造狀態判斷與進度百分比、`ToolsSnapshotTest` 同步更新；(b) 遊戲測試從背包裡的釀造台、玻璃瓶、地獄疙瘩、熔岩球與烈焰粉開始：沒有水瓶時 `brew` 回 `MISSING_MATERIALS` 並提示裝水，藥材不對回 `INVALID_ARGUMENT`；`use_item` 對水源裝 3 瓶水；`brew(ingredient=nether_wart)` 放台、補烈焰粉、釀出 3 瓶粗製藥水；`brew(ingredient=magma_cream, match=awkward)` 用同一座台釀出 3 瓶抗火藥水；`brew(action=list)` 回報空瓶子格、`fuel=18`、`brewing=false`；台上留著瓶子且背包沒有台時 `brew` 回 `NO_STATION`，`brew(action=take)` 取回瓶子 |
| M1.2、M2.1、M2.2、M2.8、M2.9(生存進程終界階段，S4.2k、S4.2m) | T20 `NetherEndGameTest` 的 `eye_bearing`、`nether_eye`、`end_portal`(單元測試 + 遊戲測試，原版地形世界)：(a) 單元測試：`EyeTrack` 方位角、八方位、往下鑽判斷、`side` 垂直偏移、兩次丟擲交叉(同一條線、起點太近、交點在背後、夾角不到 1° 都不給；要塞 2000 格外、夾角約 4° 照樣給)；`EndPortalPlanner` 找門心、缺門框、空門框；`ToolsSnapshotTest` 同步 `portal`。(b) 遊戲測試：丟眼的方向與伺服器的要塞定位相差 3° 內；從離要塞約 1800 格、而且起點與 `side` 都指向同一座要塞的地方開始丟，走到 `side` 再丟交叉出的 `est` 離要塞不超過距離的 5%；地獄裡丟回 `NOT_FOUND` 且不扣眼睛；門框旁 `portal build` 回 `INVALID_ARGUMENT`；9 個空門框只有 8 顆眼睛回 `MISSING_MATERIALS`；`fill` 嵌滿亮門、`get_surroundings` 列出 `eyes=12/12`；`enter` 進終界 |
| M2.1、M2.2、M5.1、M5.2、M7.1(瞄準射擊與投擲，S4.2n、S7.7、S9.1b) | T21 `RangedGameTest`、`MeleeGameTest`(單元測試 + 遊戲測試)：(a) 單元測試：`Ballistics` 兩種每 tick 順序與六組參數(弓 30 格平地落點、雪球與藥水的仰角偏移、高弧線、`max_range`)；`RuleGuard` 丟擲物路線在受保護生物前停下；有害噴濺/滯留藥水的範圍判斷；水晶 12 格與 10 格的檢查；射手速度補償(水平速度 0.28 格/tick 時，補償後落點偏差 < 0.1 格；在地上不加垂直速度；弩不加射手速度)；經過水的那幾步換成水的阻力(從岸上射進水裡的落點比全程空氣近)；保護檢查的路線含射手速度(側移中，朋友在補償後的路線上要擋、在沒補償的路線上不擋)；`Footwork` 考慮的 8 個方向照方向鍵的拆法都按得出來、面向目標的 yaw 正確；`ToolsSnapshotTest` 同步更新。(b) 遊戲測試(`ShootGameTest`)：弓射 12 格外牆上的木按鈕，按鈕變成 `powered=true`(按鈕沒有碰撞箱，瞄它的外形中心，原版只有箭會按木按鈕)；`count=3` 射 4 血的殭屍，第一發打死就提早結束(`target_alive=false`)；珍珠丟到 10 格外的地板，伺服器位置在那裡、扣 5 點血，落點是岩漿時回 `INVALID_ARGUMENT` 而且珍珠沒少；玻璃屋頂下 FakeFriend 站在丟向殭屍的線上(高弧線被屋頂擋)回 `RULE_PROTECTED_ENTITY`，伺服器沒有生成雪球；虛弱噴濺藥水丟向殭屍腳下、旁邊有村民時回 `RULE_PROTECTED_ENTITY`，治療藥水丟到 FakeFriend 腳下可以(`affected` 含 player)；`use_item(snowball)` 不給座標回 `INVALID_ARGUMENT` 並提示 `shoot`；在水晶 8 格內射水晶回 `INVALID_ARGUMENT`、退到 14 格後命中且水晶消失。(c) 戰鬥遊戲測試(`RangedGameTest -PtestCase=bow_kite`)：80 血、會走的殭屍從 7 格外走來，`hunt` 拿弓時出現 `kite_draw` 或 `kite_reposition`，後方 3 格的 4 格深溝(`bow_kite`)或一排岩漿(`bow_kite_lava`)整場都沒踩進去、沒著火(近戰版 `melee_lava`：拿石劍打 80 血殭屍、身後 2 格是一排岩漿；`melee_lava_spots`：身後斜角零星 3 格單格岩漿；都沒踩進去)，`hunt_shoot` 記了 `shooter_speed`，最後用弓打死殭屍。還沒有遊戲測試的：弩上弦、高弧線越牆、三叉戟在水裡、朋友的飾紋陶罐擋路(由單元測試與程式路徑涵蓋) |
| M2.1、M2.2、M5.2、M7.1、M7.3(終界龍戰，S4.2o) | T22 `DragonGameTest`(單元測試 + 遊戲測試)：(a) 單元測試 `DragonPolicyTest`：階段分成飛行、停著、死亡；近戰站位的格子要打得到頭或脖子(眼睛 ≤ 3 格)、不在頭與脖子擴 1 格內；翅膀擴大後的範圍只在龍沒停著時算；`SITTING_ATTACKING`/`SITTING_FLAMING` 時預測噴火圓(頭 + 水平方向 × 2.5、半徑 5)裡的格子不站，脖子側面還站得到；龍息雲範圍判斷(半徑、高度 0.5)；籠子判斷(柱頂 5×5 外殼有鐵柵欄才算 `caged`)；直走會不會穿過龍息(`crossesCloud`)；虛空距離場與離虛空越近扣分越多；等待區與血量門檻；`CoreLogicTest` 的 `iron_bars` 只在終界算天然。(b) 遊戲測試：主世界 `hunt ender_dragon` 回 `INVALID_ARGUMENT`；在終界 1000,1000(離主島夠遠，原版龍戰不會開始)鋪終界石場地，伺服器端生成龍、`setFightOrigin` 設在場地中心：`perch` 階段設成 `SITTING_SCANNING`，旁邊站 2 秒不觸發 `self_defense`，`hunt(target=ender_dragon)` 拿鐵劍走過去砍，龍掉血、自己沒被甩出場地；`breath` 腳下生成 `DRAGON_BREATH` 的雲，`breath_avoid` 觸發並走出雲外；`void_edge` 離場地邊緣(外面是虛空)4 格，3 隻殭屍從內側過來，`hunt` 打完再看 20 秒，不掉下去(實測離邊最近 1.88 格；把近戰走位的虛空扣分關掉時 1.11 格，也沒掉下去：不走站不住的格子、背後 1 格的落差檢查已經擋住，這個測試只防退化)；`bow` 龍懸停(`HOVERING`)在 14 格高、24 格外，`hunt` 拿弓射(`hunt_shoot` 有紀錄)而且射中掉血；`pillar` 帶 `y` 的 `goto` 到 6 格高的半空，Baritone 用身上的圓石墊上去(清籠子的前提)；`full`(只在 `-PtestCase=full` 時跑)到主島跟原版的龍打一整場：鑽石裝頭戴南瓜、弓箭、金蘋果，水晶先用指令清掉，`hunt` 要打到 `killed=true` 並回報出口門；`full_iron`、`full_diamond` 一樣但只帶牛排(同一個世界前一場已經打倒龍時，測試自己在主島上空生一隻)(實測：鐵裝約 2.5 分鐘打倒、9 血時吃了一塊牛排；鑽石裝第一次站進龍息 15 次、兩度掉到 6 血，原因是閃完火球走回等待區時直直穿過剛落下的龍息。改成等待點與路線避開龍息、離雲邊留 1 格、離開等待區 6 格內不走回去之後，鑽石裝約 2 分鐘打倒，只站進龍息 1 次、最低 15 血、沒吃東西)。吃東西記在 `hunt_eat` |

---

## 13. 待確認與風險

| # | 項目 | 影響 | 處理 |
|---|---|---|---|
| 1 | Codex 有沒有可以阻止回合結束的 hook(類似 Claude Code 的 Stop hook) | AI 結束回合後模組叫不醒它(S5.3) | 已驗證：沒有可用的 Stop hook，改由 6.2 的提示詞要求持續呼叫 `wait_events`(S5.3) |
| 2 | 兩個 CLI 在工具執行中收到使用者輸入時，什麼時候送給 AI | 使用者說的話可能延遲最多 `max_wait_sec` | 實作時實測，必要時調整預設值 |
| 3 | `FakeFriend` 用假連線加入伺服器是否可行 | T1–T4、T10 都需要它 | 已驗證可行：用 Fabric API 的 `FakePlayer`，先送 `ClientboundPlayerInfoUpdatePacket` 再 `addNewPlayer`，客戶端看得到它 |
| 4 | 指向 stub 模型伺服器的確切設定 | T8、T9 | 已驗證：Claude 用 `ANTHROPIC_BASE_URL`、`ANTHROPIC_API_KEY`、`CLAUDE_CONFIG_DIR`(隔離設定)；Codex 用 inline 的 `model_providers` 和 `wire_api = "responses"`，模型名稱要用正式的那個，否則沒有工具 |
| 5 | Codex permission profile 的確切語法、`default_tools_approval_mode` 的值、Claude 的 `--setting-sources ""` | A1.2 | 已驗證：`--setting-sources ""` 可以用；`default_tools_approval_mode = "approve"` 是必要的；沒有任何能讀檔的內建工具，所以沒有另外設 permission profile(T9 證明讀不到檔案) |
| 6 | 掉落物歸屬用推斷，會有誤差 | M5.3 | 已不需要(2026-11-22)：撿到的都算自己的 |
| 7 | 別人用天然方塊蓋的東西分辨不出來 | M5.2 | 需求已列為已知漏洞 |
| 8 | 伺服器外掛的私訊格式五花八門 | M1.5 | 樣式清單可以由使用者增加 |
| 9 | 伺服器有自訂配方時，事前檢查可能不準 | M2.9 | 實際失敗時說明可能的原因 |
| 10 | 別人的箱子能不能拿、能不能放 | M5.3 | 已確認(2026-11-22)：都可以 |
| 11 | 流浪商人歸為受保護的「村民」 | M5.1 | 已確認(2026-11-19)：受保護 |
| 12 | 時間上限用牆上時間，暫停時間也算在內 | M6.8 | 已移除(2026-11-27)：不再限制工作階段時間 |
| 13 | CLI 改版後內建工具可能增加 | A1.2 | S11.4 的快照比對和 S11.5 的版本檢查 |
| 14 | Baritone 1.20.0 的執行緒池不是 daemon，關遊戲時 JVM 不會結束，26.3 的 ClientShutdownWatchdog 會產生 crash report | 使用者每次關遊戲 | 已處理：關閉時用反射呼叫 `baritone.Baritone.getExecutor()` 並 `shutdownNow()`(`Bari.shutdownExecutor`) |
| 15 | Claude Code 會多給模型一個內部佔位工具 `DeferredToolPlaceholder`(說明是 never call this tool，沒有參數) | A1.2 | T9 明確允許它，並實際呼叫一次，確認它做不了事 |
| 16 | Codex 的模組工具放在 `exec` 的延遲載入清單裡，不寫在說明文字 | A1.1 | T8 用 `Object.keys(tools)` 取得名稱比對，並實際呼叫一個模組工具 |
| 17 | Fabric 的斷線事件比 `ClientCommonPacketListenerImpl.onDisconnect` 的 Mixin 先觸發，當下還不知道斷線原因 | M6.9 | 已處理：斷線事件只先停下動作，下一個 tick 再判斷是「斷線」還是「自己離開」(T7(b)、T7(c) 驗證) |

---

## 附錄 A：需求 → 規格 → 測試 對照表

| 需求 | 規格 | 驗收測試 |
|---|---|---|
| M1.1 | S3.2(`get_self`) | 12.3 ObservationTest |
| M1.2 | S3.2(`get_surroundings`、`find_blocks`)、S3.2a | 12.3 ObservationTest、T16 |
| M1.3 | S3.2(`get_players`)、S3.7 | 12.3 ObservationTest |
| M1.4 | S3.4 | 12.3 ObservationTest |
| M1.5 | S3.5、S3.5a | T3 |
| M1.6 | S3.6、S4.5 | T1、T11 |
| M1.7 | S3.1、S3.2、S3.2a | 12.3 ObservationTest、T16 |
| M2.1 | S4.2、S4.2c、S4.2d、S4.2i、S4.2j、S4.2k、S4.2m、S4.2n、S4.2o | T11、T2、T16、T17、T18、T20、T21、T22 |
| M2.2 | S4.2、S4.2b、S4.2d、S4.2e、S4.2f–S4.2h、S4.2k、S4.2l、S4.2m、S4.2n、S4.2o、S4.8b、S4.8c | T2、T15、T16、T17、T18、T19、T20、T21、T22 |
| M2.3 | S4.8、S4.8c | 12.3 MemoryTest、T15 |
| M2.4 | S4.6a–S4.6e、S4.5a、S6.3、S7.2、S9.1a | T1、T4、T12、T14 |
| M2.5 | S3.5a、S4.2、S4.7、S9.1 | T3 |
| M2.6 | S4.2、S8.1、S8.7 | T7 |
| M2.7 | S4.3 | T11、T5、T18 |
| M2.8 | S4.1、S4.2、S4.2f–S4.2l、S4.4b、S4.5a、S4.8b、S4.8c | T11、T13、T14、T15、T17、T18、T19、T20 |
| M2.9 | S4.4、S4.2f–S4.2l、S4.4c、S4.8b、S4.8c | T11、T14、T15、T17、T18、T19、T20 |
| M2.10 | S4.3、S4.5 | T11 |
| M3.1 | S3.3、S5.1、S5.2、S5.4 | T3、T7、T10 |
| M3.2 | S5.1、S5.3 | 12.3 單元測試 |
| M3.3 | S5.2 | 12.3 單元測試 |
| M4.1 | S6.1 | T4 |
| M4.2 | S6.2、S6.3 | T4 |
| M4.3 | S6.2、S6.3、S1.4 | T4 |
| M4.4 | S6.4 | T4 |
| M4.5 | S6.5 | T4 |
| M5.1 | S7.2、S7.7、S4.2n、S9.1b | T1、T21 |
| M5.2 | S7.3、S7.3a、S7.3b、S7.3c、S7.4、S1.5、S4.2j、S4.2k、S4.2n、S4.2o | T1、T17、T18、T21、T22 |
| M5.3 | S7.3c、S7.5、S7.6、S4.2f–S4.2h、S4.2l | T2、T17、T19 |
| M5.4 | S7.1、S7.2 | T1、T1b |
| M6.1 | S8.2、S2.2 | T5、T11(d) |
| M6.2 | S8.3 | 12.3 截圖比對 |
| M6.3 | S8.3、S4.2(`set_status`) | 冒煙測試透過 MCP 更新 HUD，驗證顯示、保留和清除欄位 |
| M6.4 | S8.3 | 12.3 截圖比對 |
| M6.5 | S8.3 | 12.3 截圖比對 |
| M6.6 | S8.4 | T6 |
| M6.7 | S8.5 | 12.3 遊戲測試 |
| ~~M6.8~~ | S8.6(已移除) | — |
| M6.9 | S8.7 | T7 |
| M6.10 | S8.8 | T10b(`CombatGameTest.respawn`) |
| M7.1 | S9.1、S4.2o | T10、T18、T21、T22 |
| M7.2 | S9.1 | T10 |
| M7.3 | S9.1、S7.7、S4.2o | T10、T22 |
| M7.4 | S9.1 | T10 |
| M7.5 | S9.1 | T10 |
| M7.6 | S9.3、S7.1、S1.5 | T10 |
| M7.7 | S9.2、S9.5 | T10 |
| M7.8 | S9.6 | 12.3 單元測試 |
| M7.9 | S9.4 | 12.3 遊戲測試 |
| M7.10 | S9.3a、S8.2 | T10 |
| M8.1 | S10.1 | (T1–T11 都使用) |
| M8.2 | S10.2 | T8、建置檢查 `verifyReleaseJar` |
| A1.1 | S2.3、S11.1、S11.2、S11.3、S11.4 | T8 |
| A1.2 | S11.3、S11.4、S11.5、S11.6、S11.7 | T9 |
| A1.3 | S11.3、S11.4(互動模式) | `LauncherTest`：用 `--dry-run` 印出最後要執行的指令，確認是互動模式(沒有 `-p`，也不是 `codex exec`)，而且和 T8、T9 用的設定來自同一個產生器 |

---

## 附錄 B：查證來源

- Minecraft Wiki — Java Edition 26.3：https://minecraft.wiki/w/Java_Edition_26.3
- Fabric meta(遊戲版本、loader、yarn)：https://meta.fabricmc.net/v2/versions/game 、https://meta.fabricmc.net/v2/versions/loader/26.3
- Fabric API maven metadata：https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml
- Fabric 官方 26.1 移植與 mappings 說明：https://docs.fabricmc.net/develop/porting/mappings/
- Baritone v1.20.0 release：https://github.com/cabaletta/baritone/releases/tag/v1.20.0
- Baritone v1.20.0 原始碼(Settings.java、MovementHelper.java、CalculationContext.java、gradle.properties、LICENSE)：https://github.com/cabaletta/baritone/tree/v1.20.0
- Codex MCP 文件：https://developers.openai.com/codex/mcp
- Codex 設定參考：https://developers.openai.com/codex/config-reference
- Codex issue #6049(MCP-only 模式)：https://github.com/openai/codex/issues/6049
- No Auto Pause mod 原始碼(`options.pauseOnLostFocus` 可以直接指定)：https://github.com/Armandukx/noautopause
- 本機實測：`codex debug prompt-input`(codex-cli 0.170.0)、`claude --help`(2.1.327)、`javap` 反組譯 `minecraft-merged-deobf-26.3.jar`
