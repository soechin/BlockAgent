# BlockAgent 開發與審查護欄

> 凡是修改 `src/main`、`src/gametest`、`bin/` 或 `prompts/`，開發者與 AI 助理皆須遵守以下規則，避免修舊問題時引入同類回歸。

---

## 1. 修改前必查呼叫端與實作(杜絕局部視野盲點)

下列條款有幾條已由結構與測試守住，違反時 `./gradlew test` 會失敗，不必靠審查抓：

| 條款 | 守住它的是 |
|---|---|
| 任務、戰鬥、反射拿 `Kit`，不拿 `Agent`；任務領域之間不互相引用 | `LayeringTest`(套件不能往上引用)與 `LegacyPrimitivesTest` 的「`Agent.get()`」 |
| 查周圍實體一律經 `Sense` | `LegacyPrimitivesTest` 的「自行掃實體」 |
| 移動鍵經 `Body` | `LegacyPrimitivesTest` 的「直接按鍵」 |
| 任務的流程用步驟寫 | `LegacyPrimitivesTest` 的「階段列舉」「任務的暫停與收尾覆寫」 |
| `baritone.*` 只出現在 `game/nav/baritone` | `LegacyPrimitivesTest` 的「引用 Baritone」 |

其餘條款(以及表中條款裡測試數不到的部分，例如「不寫我按過什麼的欄位」)仍靠修改前自己查。

- **變更回傳條件或前置假設必 grep 所有呼叫端**：例如在 `Combat.strike()` 加 `!hasLineOfSight` 時，必須逐一檢查 `melee`/`creeper`/`ranged` 的 `if (inReach) return;` 是否因此跳過 `approach()`；變更 `BuildPreflight` 的材料計數規則時，必須同步檢查 `Tools.build` 的錯誤回報公式。
- **不靠函式名稱猜語意**：呼叫任何既有輔助方法(例如 `Inv.worthDigging`、`RuleGuard.isInteractive`、`TaskRunner.claim`)前，必須先讀其實作確認邊界條件。
- **注意語句順序與短路**：在 `if/else if` 鏈、早期 `return`(例如 `if (state == null) return TIMEOUT` 之後的容器補救)或狀態轉換前，檢查新分支是否會被前置條件吞掉成為死碼。
- **同一種判斷只寫一處**：危險距離、站不站得住、血量門檻、逃或打、吃什麼、卡住、規矩，各有唯一出處(`docs/ARCHITECTURE.md` §4)。要用就去問它，不抄一份自己改；改之前先 grep 有沒有別處也在判斷同一件事(常數歸屬與依據見 §9)。
- **威脅判斷讀快照**：某隻實體算不算威脅、哪一類、離多遠、看不看得到，用 `Sense.now(mc).threats(range)` 或 `sighting(e)`；最近打過自己的是誰用 `Sense.now(mc).attacker()`。不在任務、反射或戰鬥裡自己呼叫 `Threats.isThreat`、`Threats.kind` 帶玩家與攻擊者。
- **查周圍實體一律經 `Sense`**：每 tick 的決策(反射、任務、戰鬥)用 `Sense.now(mc)`，同一 tick 只掃一次；守門員、Mixin 與不以玩家為中心的查詢用 `Sense.live(...)`。不直接呼叫 `level.getEntities`、`getEntitiesOfClass`、`entitiesForRendering`。
- **怪的固定特性加在 `MobTable`**：攻擊距離、遠程或近戰、盾擋不擋得住、傷害數值等種類固定的特性，在 `core/entity/MobTable` 加欄位或改那一列(附依據，§9)，由 `game/scan/Threats` 讀出；不在任務、反射或戰鬥裡用 `instanceof` 判斷種類。只有讀當下狀態(膨脹、蓄力、施法)才直接問實體。
- **作物的固定特性加在 `CropTable`**：用什麼種、種在哪、怎麼算成熟、怎麼收、要不要補種，在 `core/world/CropTable` 加一列或改那一列(附依據，§9)，由 `game/scan/Crops` 讀出；不在任務、工具或觀察裡比對作物的方塊或種子種類。
- **對實體出手經 `Attack`**：近戰(對實體按左鍵)只由 `game/act/Attack` 送出並揮手，打活的東西時記一筆等伺服器的受傷封包(`AttackConfirm`)；准不准打先問 `RuleGuard.canAttack`。丟出投擲物、射出上好弦的弩用 `Hands.useOnce`，不直接呼叫 `gameMode`。
- **會射或丟的物品查 `RangedItems`**：是不是弓、弩、三叉戟或投擲物，以及出手的彈道，在 `core/combat/RangedTable` 一種一列，由 `game/scan/RangedItems` 讀出；不在任務、反射或戰鬥裡用 `instanceof BowItem` 這類寫法判斷。
- **工作站與容器查 `Stations`**：工作台、熔爐、釀造台、鐵砧、箱子這些對應哪些方塊、帶哪個物品去放，在 `core/world/Station` 一種一列，由 `game/scan/Stations` 讀出；「箱子類」「熔爐類」這種集合用 `Station.sortedStorage()`、`Station.furnaces()`，不要再抄一份方塊清單。
- **任務、戰鬥、反射拿 `Kit`，不拿 `Agent`**：`game/step/Kit` 是做事用的那一組底座(身體的出口、導航、守門員、紀錄、跨 tick 的觀測)，由 `Agent` 組好交下來；任務排程、反射仲裁、工具、MCP 與畫面不在裡面，要用到它們的東西由建構子另外給(函式或介面)。任務排程與反射仲裁互相要問的事寫在 `game/step` 的 `TaskLink`、`ReflexLink`。這個世界裡要留給之後的任務或工具的東西(熔爐裡的批次、終界之眼的上一擲、沒拆完的鷹架)放 `game/world/Carryover`，不加在 `Agent` 或靜態欄位上。`Agent.get()` 只在 Mixin 裡呼叫；Mixin 轉進來的靜態方法要知道「AI 是不是在控制」，由 Mixin 把 `Agent.aiInControl()` 當參數傳入。
- **一個工具一份 `ToolDef`**：新增工具是在所屬領域的檔案(`ObserveTools`、`ActionTools`、`WorldTools`、`EntityTools`、`StationTools`)加一個回傳 `ToolDef` 的方法並列進 `defs`(順序就是給 AI 看的順序)；會開始背景任務的用 `ToolDef.task`，`replace` 與 `wait_sec` 兩個參數由它補上。工具要用的東西從 `ToolHost` 拿，不引用 `Agent`。
- **任務指名的道具由任務宣告一次**：任務非帶不可的那一樣東西(釣竿、栓繩、剪刀、交易的金錠、終界之眼)在任務類別宣告成一個公開常數(`FishTask.ROD`、`HerdTask.LEAD`)，任務自己與工具的事前檢查都讀它；不在工具裡再寫一次 `Items.X`。
- **任務的流程用步驟寫**：任務在 `Task.flow` 用 `game/step` 的步驟描述(`Steps.seq`/`loop`/`retry`/`until`/`during`、`Wait`、`WalkTo`、`WalkToEntity`、`OpenMenu`、`MenuSettle`)，做到哪裡記在任務欄位上；不自己寫階段列舉與 tick 計數欄位：某件事發生後過了多久用 `Since`，條件連續成立了幾個 tick 用 `Streak`，有限的重試次數用 `Attempts`；任務沒有可覆寫的暫停、恢復與收尾，結束時要收的東西寫在步驟的 `release` 或 `Task.tidy`，被反射打斷就該結束的在 `declare()` 寫 `endsWhenInterrupted`。步驟被放棄後會從頭重做，所以每一步要先看「要的結果是不是已經成立」，或放在 `Steps.defer`、`Steps.loop` 裡重新產生。
- **任務的要求用 `declare()` 宣告，世界事件用 `events` 訂閱**：任務對守門員、反射、導航與手上物品的要求(走路准不准挖放、核准破壞哪些方塊、不准放、正式建造格、要留在快捷列的東西、不當成威脅的對象、自己處理低血進食)覆寫 `Task.declare()` 寫成一份 `game/world/TaskPolicy`。宣告只組一次，會隨任務進度變的項目給判斷式或供給器(只在 client thread 被呼叫)；守門員、反射、Mixin 與 `Agent` 只讀 `TaskRunner.policy()`，不呼叫任務的方法。不准拆、正要清、不准墊腳的格子與尋路可順手開採的方塊不寫成判斷式，放進不可變的 `game/world/WorkSite`：任務的資料有變動就整份換新，宣告的 `site` 交出當下那一份。自己挖掉或放下方塊、伺服器改了方塊、掉落物生成與撿起、愛心粒子、系統訊息、脫身反射結束，在建構子用 `events.when…` 訂閱(`game/world/WorldEvents`)；不在 `Task` 為某一種要求或事件加可覆寫的方法。
- **任務領域之間不互相引用**：兩個領域都要用的東西依性質下放：純規則與數值放 `core`(掉落物歸屬 `core/entity/Loot`)，讀世界的判斷放 `game/scan`(作物熟了沒 `Crops.status`、畜欄 `Pens`、傳送門框 `PortalScan`、懸空格 `BuildSite`)，規矩放 `RuleGuard`(`clearablePlant`、`clearableNatural`)，共用的流程寫成 `game/step` 的步驟或放任務基底套件 `game/tasks`(進出柵欄門 `FenceRoute`、`PenDoor`)；開工前的編排(檢查、建立任務、組回覆)放 `game/tools`。
- **等伺服器的期限加在 `Confirm`**：送出動作後憑什麼算完成、最多等幾個 tick，在 `game/act/Confirm` 一種一列(附依據，§9)；要等確認的動作繼承 `game/act/Action`，失敗以 `core/result/Outcome` 回報。把背包裡的方塊放到一格用 `game/act/PlaceBlock`(它等 `OwnershipTracker` 的伺服器回報)，不自己呼叫 `OwnershipTracker.confirmPlacement`；挖一格用 `BreakBlock`、對方塊按右鍵用 `UseBlock`、對實體按右鍵用 `UseEntity`、用手上的物品用 `UseItem`(效果落在某一格上的用 `UseItemAt`)，任務不直接呼叫 `mc.gameMode`。創造模式用 `/fill` 改方塊用 `Fill`(額度沒輪到就等，送出後等伺服器逐格回報)，不直接呼叫 `FillCommands`。
- **移動鍵經 `Body`**：前後左右、跳、潛行、衝刺一律用 `kit.body.press(...)`，每個要按的 tick 都說一次；不呼叫 `KeyMapping.setDown`，也不寫「我按過什麼」的欄位與結束時的放開。同一 tick 裡改變主意用 `cancel`/`standStill`。
- **使用鍵經 `Hands`**：吃、喝、舉盾、拉弓用 `kit.hands.startUsing(...)` 開始，之後每個還要繼續用的 tick 呼叫 `keepUsing`；沒有人續用時 tick 結尾自動收掉(拉著的弓取消、不射出去)，要放出去或用完用 `stopUsing`。不呼叫 `mc.options.keyUse.setDown`，也不寫結束時的放開。做到一半不能被打斷的動作向 `kit.busy`(`game/act/Occupancy`)宣告佔用到何時，態勢(`Posture` 的 `busy`)會等它做完才撤退或開吃，脫困也等它做完；一口食物、舉盾預熱、容器點到一半(游標上拿著東西)由 `Hands` 自己宣告。不在反射的觸發條件裡加「正在做某事就不觸發」的例外。吃一口食物用 `game/act/Bite`(拿出來、續按、吃完了沒)，不自己記正在吃哪一種。
- **手上物品經 `Hands`**：主手、副手、快捷列一律用 `kit.hands`：要拿到手上用 `hold…`，預先備在快捷列用 `stage…`；不呼叫 `Inventory.setSelectedSlot`，也不自己用 SWAP 點背包格子、自己挑要擠掉哪一格。任務要留在快捷列的東西在 `Task.declare()` 用 `hotbarKeep(...)` 宣告。
- **「還有多久會挨打」查來襲時間表**：戰鬥與保命的決策要知道近戰怪何時打得到、箭何時到，一律問這個 tick 的 `core/combat/Incoming`(`Combat.incoming()`；遠程由 `ShieldGuard` 登記、近戰由 `CombatSensing.incoming` 算)，不自己再用距離與速度推。一個動作會讓盾放下幾 tick、要留多少安全餘裕，只在 `core/combat/Busy` 具名(舉盾、放箭、砍一下、跳劈…)，用 `Incoming.clearFor`/`rangedClearFor`/`meleeClearFor` 問這段時間內有沒有攻擊會到；其他地方不另外寫 tick 數，也不對 `Busy` 的數字加減。表上每一筆帶來向、盾擋不擋得住、閃不閃得開：舉盾朝哪邊問 `core/combat/ShieldFacing`，近戰這一下是先擋、等、起跳還是砍問 `core/combat/Strike.decide`；龍的衝撞與龍火球由 `DragonFight` 寫成同一種表。評估「如果站到別的位置」才用 `Footwork.arriveTicks`。
- **受威脅時該退、該打還是該吃問 `Posture`**：撤退、自衛、進食三個反射何時接手，由 `game/reflex/ThreatResponse` 每 tick 問一次 `core/combat/Posture.of(...)`(退、打、恢復、沒事)決定；這三個反射不覆寫 `Reflex.trigger`，只寫接手之後怎麼做。接手之後也問它：打起來之後留下來打、脫身還是已經甩掉是 `Posture.fighting`(自衛與主動狩獵差在 `Posture.Terms` 兩組參數)，撤退中繼續跑、停下來回血、交回任務還是改成打是 `Posture.retreating`；停手線與回來線的遲滯是 `Survival.resting`(戰鬥中找空檔吃也用它)。反射與戰鬥不自己寫階段列舉、進出門檻與「主動狩獵就怎樣」的分支。條件要改就改 `Posture` 並補 `PostureTest` 的情境。
- **閃箭、舉盾、躲爆的做法各只有一份**：閃箭的一步是 `Dodge.step`，對準來向舉盾是 `ShieldGuard.hold`，擋爆還是跑開是 `Combat.avoidBlast`(怎麼停、怎麼跑由呼叫的人給)；戰鬥與撤退都呼叫它們，不各寫一份。
- **戰鬥動作的先後只寫在 `Tactics`**：`core/combat/Tactics.Move` 的宣告順序就是優先序，主動狩獵與自衛(`Combat.Now`)、撤退(`RetreatReflex.Guarding`)、龍戰(`DragonFight.Now`)各自回答自己會的動作「現在可不可以」(`can`)與「去做」(`perform`)。主動狩獵與自衛每個動作的條件是 `Tactics.allows(move, Situation)`：`Combat.Now` 只提供事實(`Tactics.Situation`：看得到的在建立時整理一次、之後不變；要搜尋的決定如站位、盾向、打法問到才算)，以及走到那一列才做的記帳(`reach`)，不在裡面寫條件。動作之間要互相知道的出手狀態(跳劈起跳、衝刺蓄勢、戒備遠程、打不過)只經 `game/combat/FightState` 讀寫，不各自留旗標。新增一種情況是在表上加一列、在 `allows` 寫條件並補 `TacticsTest` 的情境，不在 `tick` 裡插提前返回，也不替排在前面的動作加例外。
- **該對付誰由 `Targeting.choose` 一次決定**：每 tick 把附近每一隻怪整理成同一份評分資料(`Targeting.Rival`；威脅評分來自 `CombatSensing.survey`，戰鬥中的站位資訊由 `Combat.Now.rivals` 補上)，`core/combat/Targeting.choose` 回傳要不要改打、改打誰、為什麼(`Why`：更急的威脅、先到的近戰怪、追兵、跑不掉的追兵、先清近戰怪)；還沒開打時挑第一個對象是同一份資料的 `mostUrgent`。動作表上會換目標的幾列只讀這個結果。要改換目標的條件、加一種理由就改那裡並補 `TargetingTest`，不另外掃一次怪。
- **走路經自己的 `Walk`**：要走到哪裡用 `core/nav/Goal` 描述(有遊戲座標時用 `game/nav/Goals` 建)，交給自己那一個 `game/nav/Walk`(反射、戰鬥用 `kit.walks.open()` 開一個，任務用 `walk()`)：`to` 設目標，`toward` 設目標並節流重算，`active` 問自己設的目標還在不在走，`halt` 放掉。導航當下那一步不能安全中斷時(人在半空、被擠動)會走完那一步才停，所以停下導航後要自己按鍵走位的地方，每個 tick 都再 `halt` 一次。別人設的目標問不到也停不掉；不分是誰的 `Walks.release`、`Walks.any` 只給換人接手與停下一切的進入點用，不直接呼叫 `kit.nav.go`/`stop`/`busy`。任務的步驟用 `WalkTo`(走到定點或任意目標)與 `WalkToEntity`(走到會動的實體旁)。`baritone.*` 只出現在 `game/nav/baritone` 與 Baritone Mixin，其他地方不引用它的類別、不認它的內部細節；需要導航多回答一件事時加在 `Nav` 介面。
- **身體分三個通道，反射只拿它宣告的**：移動、視角、手是 `core/body/Channel`。反射在 `Reflexes.Kind` 宣告要哪些(沒寫就是全部)；步驟用 `Step.uses()` 回答當下用到哪些，沒宣告就是全部，所以新寫的步驟預設照舊被任何反射暫停。確定只用一部分的步驟用 `Steps.using(...)` 宣告(空著手走路是 `Channel.WALKING`；導航接下來要挖、要放方塊時問 `Nav.handsFree`，那時手也算)。宣告只決定「要不要暫停」，把關在出口：`Hands`、`Body`、`Walks` 與轉頭在動作前問 `kit.claims`，任務用到反射拿著的通道就中斷那一輪、暫停到反射結束再從第一步接著做，所以不必在步驟裡自己查「現在有沒有反射」。換人接手時收掉按鍵與導航一律呼叫 `Agent.handOver(mc, 通道)`。
- **導航的限制只能由任務宣告**：在 `Task.declare()` 用 `path(...)` 給一個回傳 `PathRules` 的供給器(反射只有 `Reflexes.Kind.walksOnly`，`ARCHITECTURE.md` §5)；供給器要照任務當下的狀態算，導航每次出發前與每 tick 結尾會自己重讀，不用通知它。不直接改 `BaritoneAPI.getSettings()`。

---

## 2. Minecraft 26.3 原版行為必查位元碼，不可靠記憶猜測

凡涉及方塊互動、物品繼承、容器封包、實體狀態或 Mixin 目標簽章，實作前必須先用 `javap` 核對本機快取之反編譯 jar(`.gradle/loom-cache/minecraftMaven/net/minecraft/minecraft-merged-*/26.3/minecraft-merged-*-26.3.jar`)：

- **確認繼承階層**：例如 `SolidBucketItem extends BlockItem`、`StrawBedBlock extends AbstractBedBlock`、`Items.STRAW_BED`/`Items.PITCHER_PLANT` 使用普通 `BlockItem`。
- **確認互動落點與執行順序**：例如 `FlintAndSteelItem.useOn`/`FireChargeItem.useOn` 一律在 `clickedPos.relative(clickedFace)` 生火(不看 `canBeReplaced()`)；`MultiPlayerGameMode.performUseItemOn` 先跑方塊 `useItemOn` 再跑 `Item.useOn`。
- **確認封包與同步時序**：
  - `setSelectedSlot()` 不會立刻送出 `ServerboundSetCarriedItemPacket`，須由 `ensureHasSentCarriedItem()` 刷出。
  - `ClientboundOpenScreenPacket` 到達早於 `ClientboundContainerSetContentPacket`；所有開啟/恢復容器的階段(`OPEN` → `SYNC`)都必須等內容封包同步後才讀槽位或點擊，且每個容器操作階段開頭都要驗證畫面仍是預期容器。

---

## 3. 跨執行緒邊界顯式化

三條執行緒分工見 [ARCHITECTURE.md](ARCHITECTURE.md) §3。其中 Baritone pathing background thread 只透過 `Nav.policy()` 讀 `PathPolicy`：裡面的清單與對照表不可變，`breaks`(`RuleGuard.canPathBreak`)與 `noScaffold` 兩個判斷會在這條執行緒被呼叫：任務標的格子與方塊由合成當下那一份不可變的 `WorkSite` 回答，這條執行緒不讀任務的欄位，也不呼叫 `TaskPolicy` 的判斷式；`breaks` 另外讀所有權帳本(執行緒安全)與目前世界的傳送門框。另外 `ToolSetMixin` 估算挖掘速度時會讀背包。MCP HTTP thread 操作遊戲狀態一律經 `ClientThread.call(...)`。

**規則**：凡是背景執行緒會讀取的欄位，禁止直接讀普通 `HashMap`/`LinkedHashMap`/`ArrayList`；必須改用 `volatile` 不可變快照、`ConcurrentHashMap`(或 `newKeySet()`)、或 `synchronized`，並在欄位註解標明哪條執行緒會讀取。

---

## 4. 可測試性與分批驗證

- **三層測試各司其職**：
  - **純邏輯單元測試(`src/test`)**：高風險狀態決策與演算法權重(冷卻時間、戰術切換、盾向/走位評分、掩體搜尋、掃描上限、體積溢位、停滯判斷、時間切點等不依賴 `Minecraft.getInstance()` 的邏輯)優先放在 `blockagent.core`(如 `DayClock`、`Odds`、`OwnershipLedger`)或 package-private 純靜態方法，以毫秒級 JUnit 驗證精確邊界與權重。
  - **遊戲測試(`src/gametest`)**：保持簡單直接、單一案例只驗一個清晰意圖，**只守「絕對不能錯」的行為底線**(例如切斷視線且存活、不誤傷保護目標)，不鎖死單一座標、路徑或內部白箱呼叫。環境採貼近實玩的設定：原版地形、normal 難度、照常生怪、有晝夜，用原版機制產生的物件(真的龍火球、真的水晶)，物資照實際量，流程含任務間空檔並觀察後續一段時間是否再出事；不得已簡化時於測試註明簡化了什麼及實玩風險。
  - **多場基準評測(`NaturalCombatGameTest`)**：沒有單一標準答案的連續最佳化指標(勝率、剩血、耗時、動作乾淨度)標準題庫使用 `-PtestOnly=NaturalCombatGameTest -PtestSeed=standard -PtestCase=forest_geared_ambush,nether_mixed_ambush,end_dragon_fight`。前後兩輪使用相同題庫與不同 `-PbenchmarkOut`，再用 `bin/compare-combat-benchmark <基準> <候選>` 對照。單場多半是運氣：兩輪都加 `-PtestRepeat=N`(地獄情境至少 6)，以對照表最後那張每個情境的統計(存活次數、達標次數、剩血與耗時的中位數)為準，逐場的 improved/regressed 只用來找要看哪一場的記錄。採樣血量、交戰、達標、揮擊傷害確認、收弓、消耗及反射，並保留每場 ActionLog 供追查。效能變動不當成一般遊戲測試的硬斷言。
- **加速跑遊戲測試(`-PtestTickRate=N`)**：伺服器用 `/tick rate N`，客戶端靠測試套件的 Mixin 跟上(原版客戶端不會快過每秒 20 tick)，情境裡的等待與逾時都數 tick，不用改。實測上限約每秒 220 tick；建議 100(5 倍)，200(10 倍)可用但失敗較多。加速只用來快速迭代：Baritone 算路、工具的 `wait_sec` 與測試端讀狀態的往返都照真實時間，加速後相對變慢，會多出原速沒有的失敗(倍率越高越多)。已知加速下固定失敗的情境：`pause_stops`、`blueprint_high_fail_fast_and_resume_cleanup`、`breeze`、`realistic_end_island`(5 倍起)、`pearl`(10 倍)。加速下失敗的情境以原速單獨重跑為準，不為了加速去改情境或主程式；合併前的完整一輪用原速。
- **導航驗收題庫(`NavAcceptance`)**：換導航的實作或改算路的規矩(`PathPolicy`、`PathRules`、尋路 Mixin)後跑 `./gradlew runClientGameTest -PtestCase=@nav`。題庫是一份情境名稱清單，情境本身留在各測試類別；只看結果(到了沒、世界被動了什麼、人受了什麼傷)，不看路徑與導航內部狀態。`-PtestCase` 點名的情境沒有跑到(改了名、打錯字)會算失敗。
- **大型任務驗收題庫(`TaskAcceptance`)**：改動施工、採礦、趕牲畜或畜欄作業後跑對應的 `-PtestCase=@build`、`@mine`、`@herd`、`@livestock`(可用逗號並列)。題庫的每一行註解是一條不能錯的底線，後面列驗它的情境；新增底線時在題庫加一行並補上情境。只是偏好的行為(各種部分結果的回報)不進題庫。
- **跨線改動必對齊共用入口**：像 `TaskRunner.claim()`、`Blueprints.precheckStart()`、`RuleGuard.blockMark()`/`blockedAfter()` 這類跨模組護欄，新增條件時必須同步檢查所有平行入口。
- **結構的進度尺(`src/test/java/blockagent/arch`)**：`LayeringTest` 數回頭引用(層級表在測試裡，新增套件要先登記)，`LegacyPrimitivesTest` 數各處自己掃世界、按鍵、出手、計時、判斷種類的寫法(方塊與物品的種類判斷不計 `Portals` 與 `RuleGuard`，那兩處是傳送門結構與規矩的唯一出處；計時欄位不計 `game/act/Action`、`game/step` 與 `game/tasks/Task`，那是代替各任務計時的底座)。基準檔在 `src/test/resources/blockagent/`，數字只能變小：變小時把基準調低，變大時改程式而不是改基準。
- **小步驗證**：每個子系統改完立刻執行 `./gradlew test`；涉及安全防線、容器恢復或 Mixin 時，補齊對應 `RulesGameTest`/`SessionGameTest` 回歸案例並執行 `./gradlew build`(驗證 `verifyReleaseJar`)與改動相關的 `./gradlew runClientGameTest`。

---

## 5. 中文排版與符號慣例

凡撰寫文件、提示詞、註解或介面文字，一律遵循以下符號慣例：

- **標準中文標點保留全形**：`，。、：；「」…—？`。
- **括號與運算/分隔符號一律半形(不額外加空白)**：`()`、`/`、`=`、`+`(例：`設定檔(時間上限)`、`開啟/恢復`、`0=不限時`、`單人+專用伺服器`)；程式碼內的運算子仍照語言慣例留白。
- **數值與編號範圍用 en-dash**：`–`(例：`§4–§6`、`範圍 3–8`)，不用全形波浪號。
- **遊戲內 HUD 用顏色和空白分段**(例：`● 挖 鐵礦 4/10`)。
- **文件圖表用 Mermaid**：架構圖、流程圖、狀態機一律使用 `mermaid` 區塊(`flowchart` / `stateDiagram-v2`)，不用 ASCII 框線繪圖。

---

## 6. 不留多餘的 import、死碼與棄用 API

Java 由工具把關，`./gradlew build` 任一項不過就失敗：

| 問題 | 工具 | 怎麼處理 |
|---|---|---|
| 沒用到的 import(含 `import static`) | Spotless `removeUnusedImports` | 跑 `./gradlew spotlessApply` 自動刪掉 |
| 名稱有出現但其實沒用到的 import(檔案裡宣告了同名的型別、重複匯入、匯入同套件或 `java.lang`) | PMD `UnnecessaryImport`(`config/pmd/unused.xml`) | Spotless 只看名稱有沒有出現，清不掉；依 PMD 列出的位置刪掉 |
| 沒用到的區域變數、`private` 欄位/方法、`private` 方法參數 | PMD(`config/pmd/unused.xml`) | 依 `./gradlew pmdMain pmdTest pmdGametest` 列出的位置刪掉 |
| 被棄用或即將移除的 API | `javac -Xlint:deprecation,removal -Werror` | 改用替代 API，先用 `javap` 確認替代方法的行為(見 §2) |

- **刪不掉的就用 `_`**：型別模式、`for` 迴圈、lambda 參數必須存在但用不到時，寫成 `_`；方法參考要配合固定簽章時改成 lambda(例：`(g, _) -> render(g)`)。
- **`mixin` 套件不跑 PMD**：handler 由 Mixin 依註解呼叫，參數也得照目標方法簽章，PMD 會全部誤報。改 Mixin 時自己檢查有沒有留下沒用到的東西。
- **Python 要自己檢查**：`bin/`、`src/test/python` 沒有接工具，刪除、搬移或改寫程式碼後，回頭看 import 和變數，把不再使用的一起刪掉。
- **不要留著「以後可能用到」**：改動後不再被呼叫的程式碼直接刪除，需要時從 git 歷史找回。

---

## 7. 提示詞撰寫原則(`prompts/`，針對高服從度模型)

目前主力模型對字面指令服從度極高，撰寫或精簡 `prompts/how-to-play.md`、`prompts/planner.md` 時遵守以下原則：

- **用正向分工與比重引導，少用否定禁令與二分門檻**：寫「有 X 時不要一直 Y」容易被模型理解成「有 X 時絕對不可 Y」；寫「已有 A 後，不要 B」容易變成死板前置清單，或讓模型在真遇危機時不敢做 B。改為正向說明各工具/行動的職責與優先比重(例：說明 `request_plan` 負責開新目標、`plan(action=set)` 負責無顧問或臨場微調；把日常小補給併作第 1 步，讓整份計畫重心推進到下一個里程碑)。
- **硬限制與遊玩建議明確分流**：只有模組會擋下的硬規矩才用禁止語氣；其餘策略只描述優先方向與判斷依據，保留模型依現場地形與狀況調整的空間。
- **精簡腳本時保留「目標推進閉環」，分開寫目標與手段**：可以拿掉過細的操作教學，但須明確寫出計畫閉環的正向觸發點(開局無計畫、`plan=finished`、`idle_reminder`、換大方向時呼叫 `request_plan`，一步達標呼叫 `plan(action=done)`)，並區分「照計畫推進目標」與「達成步驟的做法臨場變通」，避免把計畫弱化成「只是參考路線」導致整場失去目標感。
- **步驟必須有可判讀的階段成果**：要求規劃端把每步寫成能判斷做完與否的具體成果，避免「逐步…」「持續留意…」等不會結束的語句，執行端才能穩定結案並銜接下一階段。

---

## 8. 文件與程式碼只寫現在的樣子

`docs/`(`REVIEW.md` 除外)、`prompts/`、程式碼與註解只寫**現在**的規則、分工、行為和依據；讀的人不需要知道它是怎麼演變來的。以下內容不寫進去：

- **進度與狀態**：第幾階段做完什麼、哪些檔案已經改用、哪些還沒做。
- **日期與誰決定的**：例如「(2026-12-01 定案)」「使用者定案」。
- **改之前的樣子**：舊數值、舊做法、前後比較。
- **待辦**：待確認、之後再定、要改成什麼。
- **某次的經過**：事故分析、某次試玩或測試的結果(「第一次跑時…」)。
- **重複的推導與程式碼翻譯**：數值的原版依據(例如 `javap` 出處)寫在程式碼註解，工具參數、回傳欄位與錯誤碼明細以 `Tools.java`、`tools-snapshot.json`、`ErrorCode.java` 為準，測試細節寫在測試檔；文件只寫分工、契約、跨模組共用規則與數值，不重抄推導、算例、單一任務內部演算法/取樣步驟或回傳欄位明細(`docs/SPEC.md` §4 單一功能契約以 1–2 句為限，只記觸發條件、跨模組限制與錯誤碼)。

這些各有地方放：具體缺陷/安全缺口、未定案設計取捨、明確排入的待辦與事故分析寫進 `docs/REVIEW.md`(修畢即清除，歷史留存於 git；不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要)；改了什麼、為什麼改與測試驗證結果寫在 commit 訊息；工作進度與交接寫在會話筆記(不進 repo)。

---

## 9. 常數具名與門檻依據(杜絕 magic number)

主程式與測試中凡涉及距離、角度、時間(tick/秒)、血量、格數、次數上限等規則數值，皆須具名且交代依據：

- **禁止無依據的裸數字**：新增門檻或數值時抽出具名常數並簡短註明來源，明確歸屬以下三類之一：
  1. **原版 26.3 機制**(附 §2 `javap` 出處或原版欄位)。
  2. **幾何/物理公式推導**(例如爆炸直徑、碰撞箱對角距離、彈道與移動速度換算)。
  3. **實測調校經驗值**(簡述取捨代價或取樣容差，避免留下看不出用意的數字)。
- **引用唯一出處，禁止私抄數字**：跨模組共用的規則數值寫進出處與 `docs/SPEC.md`，單一任務/演算法內部常數只留該類別註解(不進 `SPEC.md`)。呼叫端與測試需要主程式門檻時，公開並直接引用常數(如 `Observation.LOW_LIGHT_NOTICE_TICKS`、`Combat.MELEE_RANGE`、`ShootTask.CRYSTAL_HURT_RADIUS`)；原版常數與共用測試設定沿用原版欄位與 `TestKit` 輔助(如 `Inv.MAIN_SIZE`、`Block.UPDATE_ALL`、`TestKit.ticks(...)`、`TestKit.disableNaturalRegen`)，禁止另抄裸值。
- **代入實戰數值驗算邊界**：新增或調整門檻前，代入真實地形落差、實體碰撞箱與客戶端/伺服器同步延遲驗算邊界，確認不會在實際遊玩下必然失敗或誤觸。
