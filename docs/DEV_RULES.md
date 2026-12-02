# BlockAgent 開發與審查護欄

> 凡是修改 `src/main`、`src/gametest`、`bin/` 或 `prompts/`，開發者與 AI 助理皆須遵守以下規則，避免修舊問題時引入同類回歸。

---

## 1. 修改前必查呼叫端與實作(杜絕局部視野盲點)

- **變更回傳條件或前置假設必 grep 所有呼叫端**：例如在 `Combat.strike()` 加 `!hasLineOfSight` 時，必須逐一檢查 `melee`/`creeper`/`ranged` 的 `if (inReach) return;` 是否因此跳過 `approach()`；變更 `BuildPreflight` 的材料計數規則時，必須同步檢查 `Tools.build` 的錯誤回報公式。
- **不靠函式名稱猜語意**：呼叫任何既有輔助方法(例如 `Inv.worthDigging`、`RuleGuard.isInteractive`、`TaskRunner.claim`)前，必須先讀其實作確認邊界條件。
- **注意語句順序與短路**：在 `if/else if` 鏈、早期 `return`(例如 `if (state == null) return TIMEOUT` 之後的容器補救)或狀態轉換前，檢查新分支是否會被前置條件吞掉成為死碼。
- **同一種判斷只寫一處**：危險距離、站不站得住、血量門檻、逃或打、吃什麼、卡住、規矩，各有唯一出處(`docs/ARCHITECTURE.md` §4)。要用就去問它，不抄一份自己改；改之前先 grep 有沒有別處也在判斷同一件事。新的數值寫進出處與 `docs/SPEC.md`，不在其他地方另寫。
- **Baritone 設定只能由任務宣告**：任務要的設定一律寫在 `Task.adjustBaritone`，由 `Bari` 套用與還原(`ARCHITECTURE.md` §5)；不直接改 `BaritoneAPI.getSettings()`，也不在建構子(`new XxxTask()`)碰全域設定，因為建構子執行時機早於 `TaskRunner.start()` 取消舊任務。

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

本專案存在三種執行緒：
1. **Minecraft client thread**：玩家操作、世界方塊、容器、`TaskRunner`、`Reflexes`。
2. **MCP HTTP thread(`blockagent-mcp-*`)**：工具參數解析與等待；操作遊戲狀態一律經 `ClientThread.call(...)`。
3. **Baritone pathing background thread**：呼叫 `CalculationContextMixin`、`RuleGuard`、`ToolSetMixin`、`BuildTask.protects/reserves/forbidsScaffold`。

**規則**：凡是背景執行緒會讀取的欄位，禁止直接讀普通 `HashMap`/`LinkedHashMap`/`ArrayList`；必須改用 `volatile` 不可變快照、`ConcurrentHashMap`(或 `newKeySet()`)、或 `synchronized`，並在欄位註解標明哪條執行緒會讀取。

---

## 4. 可測試性與分批驗證

- **三層測試各司其職**：
  - **純邏輯單元測試(`src/test`)**：高風險狀態決策與演算法權重(冷卻時間、戰術切換、盾向/走位評分、掩體搜尋、掃描上限、體積溢位、停滯判斷、時間切點等不依賴 `Minecraft.getInstance()` 的邏輯)優先放在 `blockagent.core`(如 `DayClock`、`CombatPolicy`、`OwnershipLedger`)或 package-private 純靜態方法，以毫秒級 JUnit 驗證精確邊界與權重。
  - **遊戲測試(`src/gametest`)**：保持簡單直接、單一案例只驗一個清晰意圖，**只守「絕對不能錯」的行為底線**(例如切斷視線且存活、不誤傷保護目標)，不鎖死單一座標、路徑或內部白箱呼叫，避免日後改用更優策略時誤殺測試。
  - **多場基準評測(`NaturalCombatGameTest`)**：沒有單一標準答案的連續最佳化指標(勝率、剩血、耗時、動作乾淨度)以固定多種子基準與 JSON 報告做前後 A/B 對照，不把不穩定的效能指標硬塞成一般遊戲測試的脆弱斷言。
- **跨線改動必對齊共用入口**：像 `TaskRunner.claim()`、`Blueprints.precheckStart()`、`RuleGuard.blockMark()`/`blockedAfter()` 這類跨模組護欄，新增條件時必須同步檢查所有平行入口。
- **遊戲測試用真實環境**：原版地形、normal 難度、照常生怪、有晝夜，用原版機制產生的東西(真的龍火球、真的水晶)，物資照實際會帶的量，流程照 AI 實際的呼叫方式(含任務之間的空檔)；檢查也要看之後一段時間有沒有再出事。真的要簡化時，在測試裡寫明簡化了什麼、實際遊玩可能怎樣失敗。仍然只跑跟改動有關的測試。
- **小步驗證**：每個子系統改完立刻執行 `./gradlew test`；涉及安全防線、容器恢復或 Mixin 時，補齊對應 `RulesGameTest`/`SessionGameTest` 回歸案例並執行 `./gradlew build`(驗證 `verifyReleaseJar`)與 `./gradlew runClientGameTest`。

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
| 沒用到的區域變數、`private` 欄位/方法、`private` 方法參數 | PMD(`config/pmd/unused.xml`) | 依 `./gradlew pmdMain pmdTest pmdGametest` 列出的位置刪掉 |
| 被棄用或即將移除的 API | `javac -Xlint:deprecation,removal -Werror` | 改用替代 API，先用 `javap` 確認替代方法的行為(見 §2) |

- **刪不掉的就用 `_`**：型別模式、`for` 迴圈、lambda 參數必須存在但用不到時，寫成 `_`；方法參考要配合固定簽章時改成 lambda(例：`(g, _) -> render(g)`)。
- **`mixin` 套件不跑 PMD**：handler 由 Mixin 依註解呼叫，參數也得照目標方法簽章，PMD 會全部誤報。改 Mixin 時自己檢查有沒有留下沒用到的東西。
- **Python 要自己檢查**：`bin/`、`src/test/python` 沒有接工具，刪除、搬移或改寫程式碼後，回頭看 import 和變數，把不再使用的一起刪掉。
- **不要留著「以後可能用到」**：改動後不再被呼叫的程式碼直接刪除，需要時從 git 歷史找回。

---

## 7. 提示詞撰寫原則(`prompts/`，針對高服從度模型)

目前主力模型對字面指令服從度極高，撰寫或精簡 `prompts/how-to-play.md`、`prompts/planner.md`、`prompts/kickoff.md` 時遵守以下原則：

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
- **重複的推導與程式碼翻譯**：數值的原版依據(例如 `javap` 出處)寫在程式碼註解，工具參數與錯誤碼明細以 `Tools.java`、`tools-snapshot.json`、`ErrorCode.java` 為準，測試細節寫在測試檔；文件只寫分工、契約、規則和數值，不重抄推導、算例或實作步驟。

這些各有地方放：問題、待辦、未定案設計與事故分析寫進 `docs/REVIEW.md`(修畢即清除，歷史留存於 git)；改了什麼、為什麼改寫在 commit 訊息；工作進度與交接寫在會話筆記(不進 repo)。

---

## 9. 常數具名與門檻依據(杜絕 magic number)

主程式與測試中凡涉及距離、角度、時間(tick/秒)、血量、格數、次數上限等規則數值，皆須具名且交代依據：

- **禁止無依據的裸數字**：新增門檻或數值時抽出具名常數並簡短註明來源，明確歸屬以下三類之一：
  1. **原版 26.3 機制**(附 §2 `javap` 出處或原版欄位)。
  2. **幾何/物理公式推導**(例如爆炸直徑、碰撞箱對角距離、彈道與移動速度換算)。
  3. **實測調校經驗值**(簡述取捨代價或取樣容差，避免留下看不出用意的數字)。
- **引用唯一出處，禁止私抄數字**：呼叫端與測試需要主程式的規則門檻時，將常數公開並直接引用(如 `Observation.LOW_LIGHT_NOTICE_TICKS`、`Combat.MELEE_RANGE`、`ShootTask.CRYSTAL_HURT_RADIUS`)；原版常數與共用測試設定直接沿用原版欄位與 `TestKit` 輔助(如 `Inv.MAIN_SIZE`、`Block.UPDATE_ALL`、`TestKit.ticks(...)`、`TestKit.disableNaturalRegen`)，禁止在測試或另一處另抄一份裸值。
- **代入實戰數值驗算邊界**：新增或調整門檻前，代入真實地形落差、實體碰撞箱與客戶端/伺服器同步延遲驗算邊界，確認不會在實際遊玩下必然失敗或誤觸。
