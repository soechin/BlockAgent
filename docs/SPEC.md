# BlockAgent 技術規格(安全紅線、共用規則與系統契約)

> 本文件定義**安全紅線、跨模組共用規則與數值、外部協定與系統契約**。定位與架構見 [ARCHITECTURE.md](ARCHITECTURE.md)，玩法圖鑑見 [GAMEPLAY.md](GAMEPLAY.md)，工具參數/回傳欄位/錯誤碼以 `Tools.java`、`tools-snapshot.json`、`ErrorCode.java` 為準；單一任務內部演算法與實作步驟不進本文件(見 [DEV_RULES.md](DEV_RULES.md) §8)。

---

## 1. 平台與 Baritone 契約

- **執行環境**：Minecraft Java 26.3、Java 25、Fabric Loader ≥ 0.20.1、Fabric API `0.166.2+26.3`。純客戶端運作，不送自訂封包，朋友端免裝模組。
- **Baritone**：外部獨立放入 `baritone-unoptimized-fabric-1.20.0.jar`(不打包進本模組)，僅作為點對點尋路移動引擎(只由 `game/nav/baritone` 的 `BaritoneNav` 呼叫 `CustomGoalProcess`/`PathingBehavior`)。啟動時驗證 `CalculationContext`、`Movement`、`ToolSet`、`Avoidance`、`AStarPathFinder`、`PathExecutor`、`MovementTraverse` 類別存在；若裝成混淆版導致 Mixin 靜默失效，進世界時於本機聊天欄紅字警告。
- **強制 Baritone 設定**(`BaritoneNav.sync`，進世界、工作階段改變、每次出發前與執行中的每個 tick 結尾套用)：
  - 禁聊天與背包介入：`chatControl`/`chatControlAnyway`/`prefixControl`/`allowInventory`/`chatDebug`/`desktopNotifications` = `false`。
  - 移動與挖掘限制：`allowParkour`/`allowParkourPlace`/`allowWaterBucketFall`/`useSwordToMine` = `false`、`avoidance` = `true`、`blockBreakAdditionalPenalty` = `65.0`、`blockPlacementPenalty` = `68.0`(`goto` 的目標在正上方 5 格以上、照這個成本找不到路時，改用 Baritone 預設值重算一次)。
  - 動態選項：`blocksToAvoid` 預設 `[nether_portal]`(僅 `portal enter` 清空)；`freeLook` 每 tick 依使用者轉視角狀態同步；任務專屬選項(`allowBreak`/`allowPlace`/`allowSprint`/`maxFallHeightNoWater`)依任務宣告的 `TaskPolicy.path` 套用與還原；自衛、撤退反射期間(`Reflexes.Kind.walksOnly`)一律不准放或挖方塊，與當下有沒有任務無關。
- **尋路與工具 Mixin**：
  - 算路的 4 個 Mixin(`CalculationContext`、`AStarPathFinder`、`PathExecutor`、`Avoidance`)只讀 `PathPolicy`(`agent.nav.policy()`)；AI 沒在執行時它是 null，連同 `ToolSetMixin` 都不介入。
  - `CalculationContextMixin`：守門員禁止破壞/放置的格子、尋路禁拆的自有正式放置方塊(`RuleGuard.canPathBreak`)以及施工禁墊腳格一律回 `COST_INF`。
  - `AStarPathFinder`、`PathExecutor`、`Avoidance`：依 §7.1 處理龍息禁入與危險方塊成本；威脅繞路只算敵意生物(遠程 16 格、近戰 8 格，成本 ×4，`DangerZones` 脫身後記 60 秒)。
  - `ToolSetMixin`：僅在 `RUNNING` 時介入尋路開路選工具，預設保護珍貴與附魔工具不拿去挖普通開路方塊，並保護 `MineTask` 指定 `tool_match` 的工具留在快捷列。
  - `MovementTraverseMixin`、`MovementMixin`：門口具可觸發紅石開關(壓力板、按鈕、拉桿)的鐵門放行尋路並依序等壓力板或轉頭點開關(不挖門)，無開關鐵門維持 `COST_INF` / `PATH_BLOCKED`；木門旁有壓力板時不搶按右鍵。

---

## 2. 安全規矩與守門員(`RuleGuard`)

守門員是規矩的**唯一判斷點與最後防線**。AI 命令、Baritone、反射皆經同一套檢查；判斷只看遊戲狀態與所有權帳本，絕不採信聊天內容或 AI 理由。使用者手動接手時不攔截。

### 2.1 攔截點(`MultiPlayerGameMode` Mixin)

| 入口 | 檢查內容 |
|---|---|
| `startDestroyBlock`、`continueDestroyBlock`、`destroyBlock` | 方塊破壞權限(§2.2) |
| `useItemOn` | 方塊放置(含蹲下與多格方塊)、工具轉換方塊、生火(§2.3)；一般右鍵可使用門/柵欄門/容器/工作台及安全的床。原版會在使用時破壞的床一律擋下 |
| `useItem` | 桶子裝取/傾倒(比照破壞/放置，含水方塊兩格同檢、倒岩漿加檢生火)；投射物與丟擲物路線檢查(§2.5) |
| `attack`、`piercingAttack` | 受保護生物與揮砍範圍檢查；近戰終界水晶加驗爆炸(§2.5) |
| `interact` | 禁止改變玩家或寵物狀態的互動(含綁有受保護生物的拴繩結)；村民與流浪商人只放行 `trade` 空手開交易畫面的那一下，其他互動(含空手右鍵)一律禁止 |
| `handleContainerInput` | 僅擋創造模式複製(`ContainerInput.CLONE`) |
| `handleCreativeModeItemAdd`、`handleCreativeModeItemDrop` | `Drop` 一律擋下；`Add` 僅在創造模式 `creative_take` 放行 |

### 2.2 方塊破壞與所有權帳本

1. 帳本記錄為「自己放的」，且種類與目前方塊一致(同種作物的掛果/未掛果藤蔓、竹筍與長成的竹子視為同一株)→ 允許。
2. 位於天然方塊白名單(`natural_blocks.json`，採白名單使新版/未知方塊預設受保護)→ 允許。
   - **維度特例**：地獄的 `nether_wart`，終界的 `iron_bars`(水晶籠子)、`chorus_plant`、`chorus_flower` 算天然；終界城與終界船的方塊(紫珀塊、終界石磚、終界燭等)照要塞維持人造。
   - **門框保護**：任一面緊貼 `nether_portal` 的黑曜石不算天然；尋路與脫困連自有門框也不拆。
3. 其他(他人或自然生成之人造方塊)→ 拒絕(`RULE_PROTECTED_BLOCK`)。
4. **所有權帳本**(`ownership.json`，以 `(維度, 座標)` 為鍵、原子寫入)：一般放置與帳本共用伺服器確認：送出後 100 client tick 內收到同種方塊更新才確認(含第 100 tick；客戶端有預測的格子以伺服器 ack 結算時的最終狀態為準，中途收到的舊狀態不算；門、高植物、床的另一格也由伺服器更新確認)。同種且未逾期的 pending 放置供自家墊腳暫時放行；被他人換成其他方塊即失效。帳本區分尋路墊腳(`Bari.placingForPath`)與正式放置：尋路可拆掉自己墊腳放下的方塊與未入帳的天然方塊，禁拆自有正式放置方塊(含天然材質建材)。
5. **已知限制**：別人用天然方塊蓋的東西分辨不出來(地獄疙瘩、終界鐵柵欄與紫頌植物亦有相同代價)；使用者用同一帳號親手放的方塊也會被記成自己的。

### 2.3 放置、工具轉換與生火

- **放置**：目標格須為空氣或可替換方塊，會覆蓋或疊合他人方塊者一律擋下(蹲下放半磚同檢)；多格方塊連占用格一併檢查。
- **工具轉換**：對他人方塊禁止使用 `BLOCK_TRANSFORMER`(斧/鏟/鋤)、打火石、火焰彈、骨粉、蜂巢、染料/墨囊、剪刀、桶/瓶改動狀態(終界之眼嵌門框放行)。
- **生火與倒岩漿**：火或岩漿落點比照放置檢查，且周圍 5×5×5 內不得有他人可燃方塊(`BlockState.ignitedByLava()`)。
- **告示牌文字**：`write_sign` 只寫自己(或天然)的告示牌，他人的回 `RULE_PROTECTED_BLOCK`；AI 在玩時沒有 `write_sign` 等著的告示牌編輯畫面(放下告示牌時原版自動打開)立刻原文關閉。

### 2.4 容器與掉落物

- 所有容器與工作站(箱子、木桶、界伏盒、終界箱、漏斗、熔爐類、工作台、附魔台、鐵砧、砂輪、鍛造台、切石機、釀造台)，不論自有、他人或自然生成，皆可使用。
- 撿起的掉落物一律歸自己，不另行退還或強制通知。

### 2.5 受保護生物與投射物防線

- **受保護對象**：所有 `Player`、所有已馴服寵物(`OwnableEntity` 有主人或已馴服 `AbstractHorse`，不分主人)、`Villager`、`WanderingTrader`；綁有受保護對象的拴繩結同樣不可互動、攻擊或射擊。未馴服的牲畜不分在誰的畜欄裡、被誰牽著或綁在誰的柵欄上都不受保護，可以宰殺、剪毛、繁殖與拴繩。
- **近戰**：攻擊前檢查射線與劍的橫掃範圍(碰撞箱水平擴 1、上下擴 0.25)，有受保護生物時擋下或改用非劍武器。
- **投射物與丟擲物**(弓、弩、三叉戟、雪球、蛋、珍珠、噴濺/滯留藥水、經驗瓶)：依 `Ballistics` 含射手移動速度與水阻力模擬拋物線，先撞到受保護生物(碰撞箱放寬 0.6；無害藥水除外)、盔甲座/展示框/畫，或會被打壞/點燃的他人方塊(飾紋陶罐、紫頌花、滴水石尖、著火箭射 TNT/營火/蠟燭)時取消發射。`shoot` 丟珍珠的路線會穿過終界折躍門時不丟，改請用 `portal enter`。
- **範圍傷害**：有害噴濺/滯留藥水在開工與每次出手前檢查預測落點的影響範圍，禁止波及自己或受保護生物；射終界水晶在開工及每次發射前檢查：自己與受保護生物距水晶須 > 12 格，且 10 格內無可被炸壞的受保護方塊。近戰水晶沿用受保護生物與方塊的檢查，另要求實際站位和掩體下的預估爆炸傷害不會讓血量掉到停手線，且擊退不會落入危險。

---

## 3. 聊天過濾與發言防線(`ChatGateway`)

- **收聊(白名單)**：僅轉交 `CHAT`、`SAY_COMMAND`、`EMOTE_COMMAND` 與未命中私訊樣式的系統訊息，標記發言者(`me`/`system`/玩家名)並保留原文。所有私訊(`MSG_*`、`TEAM_MSG_*`、自訂類型與符合 `config.privateMessagePatterns` 的系統訊息)一律丟棄，不進工具、事件或日誌。
- **發言(`say`)**：剝除頭尾空白、控制字元與 `§`；以 `/` 開頭回 `CHAT_BLOCKED`；自動加前綴 `[AI] `(截斷至 256 字仍保留前綴)；預設每 15 秒最多 1 則(`config.chatIntervalSeconds`)；`config.chatEnabled=false` 時回 `CHAT_DISABLED`。
- **最後防線**：Mixin 攔截 `ClientPacketListener.sendChat`/`sendCommand`/`sendUnattendedCommand`。`RUNNING` 且非使用者介面送出時，聊天須帶 `[AI] ` 前綴，指令僅放行創造模式授權的 `/fill`。

---

## 4. 動作、任務、創造模式與存檔契約

- **單一目標與事前檢查**：每個高階命令只完成一件事，不展開配方樹也不自動採集缺料；開工前執行只讀 `preflight()`，缺料或受阻直接回 `ERR`。
- **背景任務**：同時僅能跑 1 個任務；有任務或非 `unstuck` 反射進行中時回 `BUSY`(`replace=true` 取消舊任務；騎乘中檢查先於取消)。背景工具(含 `shoot`)支援 `wait_sec`(0–120，預設 30，0=立即回傳)。開工與 `WAIT task_running` 都回報 `task_id`。單一任務預設逾時 10 分鐘(打龍 20 分鐘)。反射暫停期間不計時；中途換維度(除 `portal enter`)立即 `INTERRUPTED`。
- **終界折躍門**：`portal enter` 目標 2 格內為 `end_gateway`(或未指定座標、16 格內無地獄/終界門而 64 格內有折躍門)時改以終界珍珠穿門；生存須血量 > 6，不自動搭橋過虛空，無安全出手點回 `PATH_BLOCKED`，未穿過回 `INVALID_ARGUMENT`。
- **省略 `y` 的 `goto`**：走近目標後只收到達範圍內現有的落腳格(站得住或浮在水面，§7.1)，挖出來的洞與比參考層高出一截的位置不算到；範圍內沒有落腳格回 `PATH_BLOCKED`。
- **寫告示牌與書**：`write_sign` 走到指定那一面、照原版編輯畫面送出(每行限原版字寬、最多 4 行，上蠟或有指令文字的不能寫)；`write_book` 照原版書本畫面送出書與羽毛筆的頁面(每頁 ≤ 1024 字且排得進書頁、≤ 100 頁)，給書名(1–15 字)即署名成成書。
- **熔煉**：`smelt` 放好原料與燃料即結束，以剛好燒完整數個燃料的件數為一批，分到 32 格內最多 8 座爐(加速爐優先，依預估完成時間分配)，批次記在記憶體供不帶座標的 `list`/`take` 回頭查看與收取。原料格有東西的爐子一律不放(不混料)；別人的爐子(非自有、也沒放著自己的批次)只在熄火且原料、產物格皆空時使用，產物只從自己的爐子收；一座都放不成回 `NO_STATION`。
- **交易**：`trade` 只對成年、有職業(非傻子)、沒在睡覺的村民與流浪商人開工，空手開交易畫面，結束、失敗或被反射打斷都關畫面；換到一半沒貨、付款或背包不夠時回報已換次數與 `stopped`，一次都沒換到才回 `INVALID_ARGUMENT`/`MISSING_MATERIALS`。
- **種植**：`plant` 開工前逐格以原版 `canSurvive` 與 §2.3 放置檢查決定能不能種，略過的格子依原因回報；2x2 樹苗有一格不能種就整組略過；身上不夠時只種前面幾株(2x2 整組計)，一株都種不了才回 `MISSING_MATERIALS`，沒有格子能種回 `INVALID_ARGUMENT`。
- **種田**：`till_and_plant` 只鋤天然或自己的土，鋤前打掉上面擋路的天然植物(作物與甜莓叢不動)；照原版耕地保濕範圍找出缺水的格子，在自己挖得動、底下與四周擋得住水的田格挖洞倒水源(水會蒸發的維度不倒)，施工時重新檢查洞底與側壁，倒水以伺服器確認為準。水桶不夠時保留直接或經水流供應這片田的水源，放不了水就照常種並回報缺水格數與原因。
- **收成**：`harvest` 只收帳本裡自己種的作物(甘蔗、竹子、仙人掌以自己種的底格判定)：耕地作物與地獄疙瘩成熟才挖並補種，西瓜/南瓜只採相連自有藤蔓的果實，直立作物只挖底格以上、留底格，甜莓叢右鍵採收留植株；範圍內沒有可收的回 `NOT_FOUND`。
- **圍起來的田**：`till_and_plant`、`harvest` 開工時從每格田與自己腳下往外找圍欄(同畜欄範圍)，有柵欄門的圍欄要進出時從門走、穿過後關門，收工時開工前在圍欄外就走出來；期間不准 Baritone 挖或放方塊。穿不過門回 `PATH_BLOCKED`，門關不上回報 `gate_open`；沒有柵欄門的圍欄照常尋路。
- **畜欄範圍**：`herd`、`livestock` 從 `from`/`to` 範圍內可站的格子往外找畜欄(`PenScan`)：碰到柵欄、圍牆、柵欄門或其他走不過的方塊就停，可上下一格，走不出去且邊界上有柵欄或圍牆才算畜欄，最多 1024 格、離起點水平 32 格內，形狀不限(L 形、貼屋牆或山壁)。剛好找到一個就用它，找不到就用 `from`/`to` 長方形本身，橫跨多個回 `INVALID_ARGUMENT`。柵欄門要能從欄內直直穿出去，挑門時門外通往開放處的優先，通往另一個畜欄的隔間門最後。
- **引導動物進圍欄**：`herd` 只帶未馴服、沒被牽著或綁著的動物，手持原版引誘食物或用拴繩照牠們的步調走；從圍欄邊上的柵欄門進出、放開後關門，`tie=true` 綁在圍欄的柵欄柱上，若原版綁繩會轉移任務以外的動物則保留既有牽繩並回報衝突。一隻都沒帶進去(綁繩模式為一隻都沒綁上)時回 `PATH_BLOCKED` 並附失敗原因。
- **畜欄作業**：`livestock` 在指定圍欄內宰殺、剪羊毛或餵食繁殖，進出柵欄門前收起引誘與繁殖食物並隨手關門(開工時已在欄內則不進出)，期間不准 Baritone 挖或放方塊；宰殺只殺成年、至少保留 `keep` 隻成年，繁殖僅支援常見餵食即發情動物(牛、哞菇、羊、豬、雞、兔、山羊)並成對餵食。人在欄外而圍欄沒有柵欄門回 `PATH_BLOCKED`，可殺、可剪或可配對成年數不足回 `NOT_FOUND`。
- **欄內牲畜改用 `livestock`**：人在畜欄外、目標所在的畜欄有能進出的柵欄門時，`hunt` 非敵對動物、`use_on_entity` 拿剪刀剪羊或拿繁殖食物餵 `livestock` 支援的成年牲畜，回 `PATH_BLOCKED` 並附上對應的 `livestock` 參數，隔著柵欄搆得到也一樣；人在同一個畜欄裡時照常執行。
- **分類存放**：`deposit` 預設只用自己放的箱子、陷阱箱與木桶(雙箱兩格都要是自己的；`others=true` 才用別人的)，只放不拿、不動副手與護甲欄，隨身物品(工具、武器與箭、護甲、盾牌、可吃的食物、火把、桶、床、藥水、圖騰、終界珍珠、羅盤地圖)預設保留。開不了或到不了的箱子跳過並回報；附近沒有可用的箱子，或一件都沒存進去時回 `NO_STATION`。
- **以物易物**：`barter` 只對 16 格內成年、不生氣的豬布林開工；沒穿金甲(`piglin_safe_armor`)就先從背包穿一件，背包也沒有回 `MISSING_MATERIALS`。拿金錠右鍵一次給一個，等牠丟出回禮撿回再給下一個，全程不攻擊豬布林；剛穿上金甲的 2 秒內自衛反射不對沒打過自己的豬布林出手。豬布林生氣、走掉、不收、金錠用完或背包滿時停下回報已給數量與 `stopped`，一個都沒給出才回錯誤。
- **釣魚**：以可達岸位與可見水面成對挑選；主動操作最短時限 10 秒，時限到停止新拋竿，已有漁獲回報收穫、零漁獲回 `TIMEOUT`。
- **隧道照明**：開工回報全暗路段火把估計；放置失敗或逾時回報未照亮座標。
- **區域補光**：`light_area` 照所在維度 `DimensionType` 的生怪亮度欄位與原版站立格條件(比照殭屍)找生怪點，光源只放在自己或天然的地板上，地板屬於別人的暗處以 `others_floor` 回報不補；`dry_run=true` 為唯讀掃描。
- **建造與藍圖**：`dry_run=true` 為唯讀預檢(暫停時也可用)；藍圖施工/修改只改得動天然方塊與同一藍圖舊版且屬自己的方塊，不動他人方塊與自己另外放的家具；`build_house` 的 `y` 為屋內站立高度，地表須在地板上下 3 格內；創造模式可自動補泥土墊腳並於完工後由上往下拆鷹架。
- **創造模式**：AI **不飛**(開始移動前落地並記錄 `stop_flying`)；`creative_take` 僅限創造物品欄物品(排除管理員方塊)；有伺服器指令權限時，建造、`clear_area` 與單格置拆自動使用帶狀態篩選的 `/fill … replace <原狀態>`，目標與原狀態相同的格子合併成長方體，一則最多 4096 格(排除管理員方塊，也不蓋掉有方塊實體的格子；以伺服器方塊更新確認進度與所有權，每批 100 tick 未確認即中止)。單人世界與 OP 每 tick 最多送 8 則、合計 4096 格；其他情況每秒 1 則，不觸發原版指令洗頻踢人。
- **即時動作互斥**：佔用視角、背包、互動或攻擊的即時工具遇到背景任務或非 `unstuck` 反射時回 `BUSY`。非 `unstuck` 反射接手時，`stop` 也回 `BUSY`。
- **依世界存檔**(`.minecraft/blockagent/worlds/<worldKey>/`)：單人 `sp-<資料夾名[-雜湊]>`、多人 `mp-<正規化位址雜湊>`、LAN `lan-<正規化位址與 MOTD 的雜湊>`(位址、連接埠或 MOTD 改變會使用另一份資料；舊版僅用 MOTD 的資料夾保留供手動辨認)，分別存放 `memory.json`(只能寫入 `user_prefs`、`places`/`places_<區域>`、`blueprints`、`agreements`、`world_rules`，其他 key 回 `INVALID_ARGUMENT`，白名單外的舊 key 仍可讀、可刪；單值 ≤ 500 字、總計 ≤ 16 KB)、`ownership.json`、`plan.json`、`blueprints/`。

---

## 5. MCP 協定、事件與目前計畫

- **Compact KV 格式**：人類介面(HUD、`[AI]` 聊天、CLI 提示)用繁體中文；MCP 層用精簡英文 `key=value`(座標 `x,y,z`、物品 `id[:n][k=v]`、所有權 `own|other|nat`、玩家文字加雙引號)。成功以 `OK` 開頭，失敗為一行 `ERR <CODE> <kv> | <reason> | hint=<next>`；觀察摘要上限 2,400 字元(含截斷提示)。終界水晶先於方塊和生物明細。一般工具回應尾端附 `[EVENTS]`(`set_status`、`wait_events` 除外)。
- **長輪詢與事件分級**：`wait_events(max_wait_sec=30, task_only=false)` 上限 120 秒；事件佇列上限 200 則。滿載時依 `BATCH`、普通 `PROMPT`、普通 `URGENT`、任務結案的順序選可淘汰級別，同級選最舊；新事件可擠掉同級或較低級別，沒有可淘汰項目時捨棄新事件。`session_ended` 保留至送出或切換世界。丟棄附 `[WARN] events_dropped`。
- **結案補查**：工作階段內保存最近 200 筆結案。`get_task(task_id=…)` 依 ID 查目前任務或結案。`get_task()` 顯示目前任務，閒置時附最近一筆結案。

| 等級 | 傳送時機 | 事件 |
|---|---|---|
| `URGENT` | 立刻返回 | `health_low`、`attacked`、`totem_used`、`reflex`(保命/撤退，或結束後沒有任務接著做)、`user_paused`、`user_resumed`、`user_took_over`、`session_ended`、`respawn_unavailable` |
| `PROMPT` | 2 秒內合併送出 | `task_done`、`task_failed`、`task_cancelled`、`rule_blocked`、`dimension_changed`、`player_sleeping`、`daybreak`、`low_light`、`danger_rising`、`destination_hostile`、`plan_ready`、`plan_stale`、`plan_failed`、`respawned` |
| `BATCH` | 最多每 15 秒合併 | `chat`、`task_progress`、`night_falling`、`hostile_near`、`damaged`、`inventory_full`、`reflex`(自衛/進食/脫困結束後任務接著做) |

- **閒置提醒與目前計畫**：無任務且 60 秒(`config.idleReminderSeconds`)無動作發 `idle_reminder`。`plan.json` 保存目標、建議與 1–8 個步驟，由 `request_plan` 或 `plan(action=set)` 更新(缺少規劃快照、規劃期間換維度或計畫版本變更時，改送 `plan_stale` 供參考；世界已變更則拒絕交付)；任務結束事件尾端附 `plan_step=n/m`。
- **遊戲進度**：`get_advancements` 與規劃快照的 `[advancements]` 段共用客戶端收到的進度(`core/AdvancementBook`)，範圍與原版進度畫面相同：伺服器不送隱藏或離已完成進度較遠的未完成進度，也不送條件本體，缺少的條件只列條件名稱；沒有顯示資訊的配方進度不列。

---

## 6. 工作階段、控制、HUD 與自動重生

```mermaid
stateDiagram-v2
    direction LR
    [*] --> NO_WORLD
    NO_WORLD --> READY: 進入世界
    READY --> RUNNING: 暫停鍵
    RUNNING --> PAUSED: 暫停鍵 / 接手
    PAUSED --> RUNNING: 暫停鍵
    RUNNING --> ENDED: 離開 / 斷線
    PAUSED --> ENDED: 離開 / 斷線
    ENDED --> [*]
```

- **狀態契約**：無工作階段時間上限。`READY` 可觀察但動作回 `PAUSED`；`ENDED` 後 MCP 仍回應 `SESSION_ENDED` 並立即喚醒 `wait_events`。
- **暫停鍵**(預設 `` ` ``)：同一 client tick 內切至 `PAUSED`、取消所有 Baritone 流程、放開按鍵並停止使用與挖掘、取消任務、停止所有反射、發 `user_paused`；再按切回 `RUNNING` 並發 `user_resumed`。
- **游標、視角與接手**：開始或恢復時釋放游標；點遊戲畫面只抓游標不觸發攻擊或接手；左 Alt 切換游標；滑鼠轉視角時切 `freeLook=true` 維持 3 秒；遊戲有焦點且無介面時實體按下移動/跳/蹲/攻/用鍵即觸發 `user_took_over`(`config.takeoverDetection` 可關)。視窗失焦時 Mixin 攔截 `Minecraft#pauseIfInactive` 避免彈出 ESC(不修改 `options.txt`)。
- **HUD**(左上角最多 2 行、寬 340、每 10 tick 更新、預設 `\` 收合)：第 1 行由模組產生(狀態色標、反射橘標：`換氣`/`離開岩漿`/`滅火`/`防摔`/`躲爆炸`/`躲龍`/`撤退`/`自衛`/`進食`/`脫困`、任務中文與計數，無任務時依 `McpServer.presence()` 顯示預設狀態)；第 2 行顯示 `set_status`(最多 30 字)；計畫不顯示在 HUD。
- **死亡自動重生**：`RUNNING` 時死亡立刻取消任務並停反射，等 20 tick 送出 `LocalPlayer.respawn()`(100 tick 未成再試)，重生後發 `respawned`；極限模式只發 `respawn_unavailable`；暫停時交由使用者手動重生。

---

## 7. 地形、危險與生存規則

### 7.1 地形與危險(`core/world/Hazards`、`game/scan/HazardScan`)

- **站立條件**：腳格與頭格無碰撞且無液體、腳下那格有碰撞、區塊已載入。按鍵走位以此為基礎，再加移動步幅與落差檢查。
- **浮在水面**：腳格是無碰撞的水、頭格無碰撞且無液體、區塊已載入(含踩在淺水裡)。
- **危險距離表**：**碰到**(會受傷，立即離開)、**挑落腳點**(新目標格至少離這麼遠)、**算離開**(走到這裡反射才結束，與「碰到」之間保留緩衝避免邊界抖動)。

| 危險 | 碰到 | 挑落腳點 | 算離開 | 補充 |
|---|---|---|---|---|
| 龍息雲 | 水平距離 < 半徑，且落地身體高度碰雲 | 離雲邊 ≥ 1.5 | 離雲邊 ≥ 1 | 含等待生效中的雲(`isWaiting`)。火球雲半徑隨時間由 3 擴大至 7，目標被追上時重挑 |
| 預測噴火 | 龍吼叫或噴火：頭前 2.5 格、半徑 5 | 同龍息雲 | 同龍息雲 | 噴火前先避開 |
| 龍頭、脖子 | 碰撞箱外擴 1 格 | 不碰到 | 不碰到 | 一下 10 點 |
| 龍翅膀 | 碰撞箱水平擴 4、上下擴 2、下移 2 | 不碰到 | 不碰到 | 飛行中造成 5 點傷害。靠近虛空時連停棲翅膀的擊退也避開 |
| 岩漿、火 | 在其中，或相鄰 1 格(含斜角) | 5 格外 | 3 格內沒有 | 腳邊/路上 1–3 格可左鍵打滅的小火(`SMALL_FIRE_MAX=3`)直接打滅不躲開；僅岩漿、成片火(≥ 4 格)或打不到時觸發 `lava_avoid`；身上著火另由 `on_fire` 反射滅火 |
| 碰到才傷人的方塊 | 腳或頭在甜莓叢、凋零玫瑰、點著的營火、細雪；踩在岩漿塊上；腳或頭前後左右有仙人掌 | 不碰到 | 不碰到 | 熄滅營火不計 |
| 爆炸(苦力怕、TNT) | 距離 ≤ 威力 × 2(苦力怕 6、充能 12、TNT 8) | 範圍外 | 範圍外 | 點燃的 TNT 由 `blast_avoid` 逃至 10 格外；短引信跑不出範圍時改依 `getSeenPercent` 露出比例挑就近掩體；苦力怕不算入停手線 |
| 摔落與擊退 | — | 按鍵走位不走會扣血的落差(> 3 格，水/細雪/藤蔓/梯子/蜘蛛網除外) | — | 預測被擊退 1–3 格後落點是否撞進岩漿、火、仙人掌、觸傷方塊、深坑或虛空，供近戰與閃箭走位避開 |
| 虛空邊緣 | — | 24 格內離邊越近扣分越多 | — | 走位與躲龍選位共用。Baritone 尋路不算這項，所以省略 `y` 的 `goto` 在到達範圍內每一欄都已載入且整欄沒有方塊時直接拒絕(`INVALID_ARGUMENT`) |

- **尋路成本**：Baritone 尋路禁止穿過龍息範圍，計算路線時將相交移動設為 `COST_INF`，執行路線時也重查當下的雲。`breath_avoid` 可以從已在其中的雲向外撤離，雲內落腳成本 ×10；一旦出雲即恢復禁入。岩漿、火、凋零玫瑰、點著的營火相鄰 1 格與仙人掌前後左右成本 ×10(`BurnEdges`)。

### 7.2 生存決策(`core/Survival`、`game/scan/SurvivalScan`)

- **血量門檻**(不分難度，自衛、撤退、打龍、`health_low` 共用)：
  - **停手線** = `min(14, 6 + 接下來會挨的傷害)`；**回來線** = `min(20, 停手線 + 6)`。
  - 「接下來會挨的傷害」= 6 格內最痛的 2 隻近戰怪各 1 下(含武器鋒利附魔) + 看得到自己的遠程攻擊最痛 2 發(含附魔弓力量與火焰燃燒) + 吃一口(32 tick)期間身上的持續傷害(中毒、凋零、著火、溺水、凍傷、飢餓、窒息 `in_wall` 每 10 tick 扣 1) + 飄浮效果結束後的預測摔落傷害。
  - 每一下依當前世界難度、護甲/韌性與自身保護類附魔(保護、火焰/爆炸/投射物/摔落保護，EPF 上限 20；僅 `sonic_boom` 不受保護減傷)折算(魔法與龍息不扣護甲)；終界龍在水平 64 格內算 1 隻(取龍咬與火球龍息較痛者)；血量含吸收黃心；副手持有可用盾牌且附近無破盾斧怪、威脅全落於單一安全格擋角內時，可格擋遠程傷害折減 0.5 倍；手上不死圖騰不降低停手線。
  - 勝算與擊殺時間估算(`CombatPolicy`)同步納入怪的護甲、韌性、鋒利武器與附魔弓。
  - 血到停手線時停手吃東西(跑不掉則邊打邊吃)，回到回來線才恢復進攻或交回任務；`health_low` 於同門檻觸發與解除。
- **逃或打**：8 格內有跑得跟衝刺差不多快的近戰怪(地面速度 ≥ 0.2525 格/tick；飢餓 ≤ 6 不能衝刺時門檻降為 0.1943；帶緩速等移速效果時依自身移速倍率同步下修)，或會瞬移的終界使者：**不逃**，原地打、舉盾並找空檔吃；其他情況才拉開距離，等威脅脫離視線再吃。
- **吃什麼**：
  1. 血 ≤ 停手線且沒在回血：金蘋果優先(飽了也能吃)；若處於凋零中且沒有金蘋果，喝牛奶。
  2. 中毒中：喝蜂蜜瓶解毒(飽了也能喝)。
  3. 其他時候：飢餓 < 20 才吃，挑營養最高的安全食物(排除腐肉、蜘蛛眼、毒馬鈴薯、河豚、歌萊果、可疑燉湯；飢餓 ≤ 6 時允許吃腐肉)。

---

## 8. 反射與 ActionLog

- **執行規則**：依下表順序由高到低搶佔，同時僅執行一個。「暫停」的反射只在任務當下那一步與它用到身體的同一部分(移動、視角、手)時暫停任務，否則任務照常進行、結束事件不附 `task_resumed`；目前只有 `eat` 只用手，其餘用全部。非 `RUNNING` 不評估；創造/旁觀模式僅評估 `unstuck`；`set_reflex` 只存在記憶體、不跨工作階段(新工作階段預設全開，停用執行中反射會放開按鍵、停 Baritone 並恢復任務)；`config.lockedReflexes` 鎖定的反射不可被關閉。

| 優先序 | 名稱 | 類型 | 觸發條件 | 對任務影響 | 結束條件 |
|---:|---|---|---|---|---|
| 1 | `drowning` | 保命 | 頭在水中且氧氣 < 40% | 取消 | 氧氣回滿 100% |
| 2 | `lava_avoid` | 保命 | 掉進岩漿；或無任務時相鄰 1 格有岩漿、成片火(≥ 4 格)或打不到的火 | 取消 | 3 格內無岩漿/火，或地形受限收手 |
| 3 | `on_fire` | 保命 | 著火、不在水/岩漿、無抗火，且在成片或打不到的火裡，或 8 格內有可用水源 | 取消 | 火滅或條件不再成立 |
| 4 | `fall` | 保命 | 可放水處快速下墜 > 4 格且有水桶 | 暫停 | 落地舀回水(無法確認落地時取消) |
| 5 | `blast_avoid` | 保命 | 8 格內有點燃的 TNT | 暫停 | 8 格內無點燃 TNT 且已退至 10 格外(短引信逃不出時就近找低露出掩體) |
| 6 | `breath_avoid` | 保命 | 龍息雲(含等待中)、預測噴火、龍頭/脖子或翅膀符合 §7.1 | 暫停 | 避開龍身且離雲邊 ≥ 1 格(走向落腳點時達 ≥ 1.5 格) |
| 7 | `retreat` | 撤退 | 血到停手線、有威脅、且 8 格內無跑不掉的近戰怪或終界使者 | 暫停(同任務第 2 次或回不了血則取消) | 回到回來線、變為跑不掉(交自衛)或逾 60 秒 |
| 8 | `self_defense` | 自衛 | 射程內有需處理威脅(不含終界龍) | 暫停 | 威脅清空、脫離範圍或觸發高優先反射 |
| 9 | `eat` | 進食 | 8 格內無威脅，且飢餓 ≤ 14、低血或中毒並有適用食物 | 任務用到手才暫停(`goto` 空著手走路、前方 10 步內不用挖或放方塊時照常走) | 該種食物數量減少 1 |
| 10 | `unstuck` | 脫困 | 移動任務無進展(`StuckPolicy` 三類門檻：戰鬥 3 秒、走路 10 秒、施工挖掘或破塊中 20 秒)，且軌跡困在小範圍(活動直徑 < 2.5 格)或原地繞圈/折返(活動直徑/路徑長 < 0.38；無進展滿 20 秒一併檢查近 20 秒) | 任務內附屬 | 陸上位移超過 2 格或失敗(累計 3 次回 `PATH_BLOCKED`)；水中須踩穩乾地，確認無法走上岸即回 `PATH_BLOCKED` |

- **戰鬥、自動備戰與龍戰邊界**：`self_defense` 與 `hunt` 共用 `Combat`/`ShieldGuard`/`Threats`/`Ballistics` 及 §7 門檻；16 格內出現新威脅或自衛開始時自動補穿空護甲欄最佳護甲、副手非盾牌非不死圖騰時換上盾牌(開容器或游標拿物品時不做)；收到本地玩家的圖騰發動事件並確認副手的圖騰已用掉後立刻從主背包補一顆，開著容器也照補，並送 `totem_used`；終界龍的攻擊、飛行中龍火球閃避與龍戰走位由 `hunt(target=ender_dragon)` 處理，一般任務與閒置時由 `breath_avoid` 依 §7.1 處理龍身與龍息，水晶由 `shoot` 遠程清除，或到柱頂附近用 `attack(target=end_crystal)` 選安全站位，必要時放一個掩體再打。
- **不跟終界使者對上眼**：工作階段進行中，每次送視角給伺服器前(`LocalPlayer.sendPosition`)，若視角照原版 `isLookingAtMe(player, 0.025, true, false, eyeY)` 會盯著 64 格內還沒生氣的終界使者(判斷時容許值放大一倍、不算遮擋)，只把送出的俯仰角往下或往上偏最少的整數度(最多 30°)，送完換回；客戶端畫面與瞄準不變。拉弓、蓄力三叉戟、拿著上好箭的弩、戴偽裝頭飾、創造或旁觀時不偏。開始偏時記 ActionLog `gaze_avoid`。
- **ActionLog**(`.minecraft/blockagent/logs/<worldKey>/<開始時間>.jsonl`)：記錄 `t`、`source`(`ai`/`reflex`/`guard`/`user`/`system`)、`action`，依關聯附加 `call_id`、`task_id`、`event_id`/`event_ids`，再記 `args` 與 `result`。所有工具呼叫(含唯讀查詢、未知工具、參數錯誤與即時動作)皆由 `ToolRegistry` 統一寫入：動作與錯誤保留完整可稽核回傳欄位與確認失敗時序(`confirm_sent`/`confirm_recv`/`confirm_outcome`)，唯讀查詢記條件摘要與截斷狀態；事件實際送達記 `events_delivered`(途徑、種類計數、丟棄數與 `event_ids`)，佇列溢位記 `event_dropped`；背景任務結束記送給 AI 的結果(不含計畫附註)；戰鬥結束記 `fight_summary`。延續私訊排除規則，絕不落盤私訊、聊天全文、書本正文、告示牌內容或其他玩家自由文字(`write_sign`/`write_book` 參數裡要寫的文字與書名只記字數)。

---

## 9. 網路驗證、CLI 權限隔離與正式版建置

- **MCP HTTP 端點**：僅綁 `127.0.0.1`(預設 47615 往上找)，每次啟動產生 256-bit Bearer token 寫入 `~/.blockagent/runtime.json`(0600，開發版在 `build/blockagent-home/runtime.json`)，離開時只刪除 PID 和 token 均屬於本程序的連線檔；拒絕無效 token 與非 localhost `Origin`；同時單一 session；工具僅回純文字(無 `structuredContent`)；另提供 `how_to_play` MCP prompt。
- **CLI 隔離紅線**(實作見 `bin/`，以 `./gradlew cliTest` 驗證)：
  - Claude Code 與 Codex 僅能使用 `blockagent` 工具(及啟用時的 `request_plan`)，完全隔絕本機檔案讀寫、本機命令執行與網路存取。
  - 啟動前比對 `bin/cli-versions.json`(版本不符警告)與 `bin/codex-tools.snapshot`(出現快照以外工具直接拒絕啟動)。
  - Claude Code 於隔離 `settings.json` 設 `language="Traditional Chinese"`、掛載 `bin/stop-hook` 於 `RUNNING` 期間阻止提前結束回合、設 `ENABLE_TOOL_SEARCH=false` 與 MCP `alwaysLoad: true` 確保第 1 輪即載入全部模組工具、預設 `CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=8` 提早壓縮並掛載 `bin/compact-hook`(`SessionStart` `compact` matcher)於壓縮後重申繁體中文回覆並提醒接回記憶與計畫，且**不可加 `--bare`**(會跳過 keychain 導致訂閱登入失效)。
  - Codex 的 code mode 一律延遲載入 MCP 工具，`bin/codex-config` 從 `tools-snapshot.json` 產生全部模組工具的參數簽名速查表放進 `developer_instructions`(壓縮不清除)，模型照表直接呼叫，只在需要完整說明時用 `ALL_TOOLS` 單查；快照檔不在時退回查 `ALL_TOOLS`。
  - Codex 殘餘風險與限制：`apply_patch` 拿不掉，靠 `sandbox_mode="read-only"` 與 `approval_policy="never"` 擋寫入(升級必跑 `cliTest`)；無可用 Stop hook(靠提示詞持續 `wait_events`)；須帶 `--no-daemon` 避免常駐程序沿用舊遊戲 token。
- **統一入口與模型設定(`bin/blockagent`、`bin/models.default.json`)**：`bin/models.default.json` 為預設模型與簡稱(`haiku`、`sonnet`、`opus`、`terra`、`luna`、`sol`)的唯一出處；`bin/models.json`(選填，不進 git)為本機覆寫，`player`/`planner` 取代預設、`aliases` 逐項合併；`~/.blockagent/cli.json`(選填，欄位 `player`/`planner`)保存個人預設組合。優先序為命令列參數 ＞ 環境變數 ＞ 個人檔 ＞ `bin/models.json` ＞ `bin/models.default.json`。`bin/blockagent` 依解析結果分派至 `bin/blockagent-claude` 或 `bin/blockagent-codex`，並支援跨 CLI 搭配規劃模型(如 `claude` 遊玩配 `codex` 規劃)。
- **非同步規劃(`bin/blockagent-planner`)**：預設不開，遊玩模型以 `plan(action=set)` 處理短期與現場規劃；指定規劃模型(`--planner`、`~/.blockagent/cli.json` 或 `BLOCKAGENT_PLANNER_MODEL`，支援簡稱與 `codex:<模型>`/`claude:<模型>` 跨 CLI 指定)才啟用。使用獨立 `plan_token` 呼叫 `GET /plan/context`(含可用工具、記憶、遊戲進度、目前計畫、近期任務、近期問題、近期公開聊天、自身狀態與周圍環境摘要)與 `POST /plan/result`(與 MCP token 互斥，規劃程序無權操作遊戲)，規劃單次逾時 120 秒。送出結果遇暫時性錯誤時用同一 `request_id` 重試，同一結果只套用一次。未收到結案事件時可用 `request_plan(request_id=…)` 補查目前程序的最近 16 筆結果與送達狀態。耗時與用量記於 `blockagent-planner-usage.jsonl`。
- **正式版不含測試功能**：所有測試輔助集中於獨立 `gametest` source set(`blockagent-testkit`)，不進正式 jar，由 `./gradlew build` 的 `verifyReleaseJar` 驗證，MCP 工具清單亦不含測試工具。
