# BlockAgent 開發與審查護欄

> 凡是修改 `src/main`、`src/gametest`、`bin/` 或 `prompts/`，開發者與 AI 助理皆須遵守以下規則，避免修舊問題時引入同類回歸。

---

## 1. 修改前必查呼叫端與實作(杜絕局部視野盲點)

- **變更回傳條件或前置假設必 grep 所有呼叫端**：例如在出手的方法加上「看不到就不打」時，逐一檢查各呼叫端「打得到就返回」的分支會不會因此跳過靠近；變更事前檢查的材料計數規則時，同步檢查工具的錯誤回報公式。
- **不靠函式名稱猜語意**：呼叫任何既有輔助方法(例如 `Inv.worthDigging`、`RuleGuard.isInteractive`、`TaskRunner.claim`)前，先讀其實作確認邊界條件。
- **注意語句順序與短路**：在 `if/else if` 鏈、早期 `return` 或狀態轉換前，檢查新分支是否會被前置條件吞掉成為死碼。
- **跨線改動必對齊共用入口**：像 `TaskRunner.claim()`、`RuleGuard.blockMark()`/`blockedAfter()` 這類跨模組護欄，新增條件時同步檢查所有平行入口。
- **同一種判斷只寫一處**：每個主題的出處與用法在 [ARCHITECTURE.md](ARCHITECTURE.md) §4。動到某個主題前先讀那一小節；要用就去問出處，不抄一份自己改；改之前先 grep 有沒有別處也在判斷同一件事(常數歸屬與依據見 §9)。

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

兩條執行緒的分工與交接見 [ARCHITECTURE.md](ARCHITECTURE.md) §3。

**規則**：凡是背景執行緒會讀取的欄位，禁止直接讀普通 `HashMap`/`LinkedHashMap`/`ArrayList`；必須改用 `volatile` 不可變快照、`ConcurrentHashMap`(或 `newKeySet()`)、或 `synchronized`，並在欄位註解標明哪條執行緒會讀取。MCP HTTP thread 操作遊戲狀態一律經 `ClientThread.call(...)`。

---

## 4. 可測試性與分批驗證

- **驗收分三類**：每一條斷言屬於其中一類，看它驗的是什麼，不看它在哪個情境裡。分不出來的算實機必過。

  | 類別 | 驗什麼 | 失敗時 |
  |---|---|---|
  | 離線必過 | 非遊戲檢查的全部(`./gradlew test spotlessCheck pmdMain pmdTest pmdGametest build`) | 每次都要全過，不接受偶發；失敗就查明並修好 |
  | 實機必過 | 遊戲測試裡不該受運氣影響的行為：安全紅線、物品保護、基本操作、任務取消與正常結束、回報與世界一致、導航基本能力 | 算失敗，重跑通過也一樣。查明原因並處理：修程式、修測試，或確認是測試環境造成並記下依據。不能以運氣不好結案；那條斷言驗的結果真的受運氣影響時，照「改必過斷言的預期」把它改列必審 |
  | 實機必審 | 遊戲測試裡受地形與生物隨機行為影響的結果：自然地形上的戰鬥有沒有在時限內清場、自然地形上的路有沒有開到終點 | 一定要跑，允許失敗；每次失敗都照審查表審查 |
- **分級細到斷言**：同一個情境可以同時有必過與必審的斷言，不把整個情境列成必審，免得基本功能失效也跟著放行。例：被骷髏包圍的情境，低血量會撤退、不卡死、任務正常結束、回報符合實際是必過，60 秒內清場是必審。受運氣影響的結果不靠放寬必過斷言來容納(例如改成「做到，或說得出沒做到的原因」)：必過的部分照驗，做到與否另列一條必審。遊戲測試裡必審斷言寫成 `TestKit.review(條件, 名稱, 細節)`：不成立時不中止情境，後面的必過斷言照跑，成立與否都印一行 `[review]`；名稱是那條斷言固定不變的文字(成功率靠它認同一條)，會變的數字放細節。沒有這樣標的斷言(`check` 等)都是必過。有必審斷言不成立的情境結束後換新世界，和失敗的情境一樣。
- **實機失敗都要審查**：實機測試的每一次失敗(必過與必審、首次與重跑)都要看過這一次的證據(失敗訊息、情境印的 `[data]`、動作紀錄、尋路失敗傾印)再歸到下表的一類；必過斷言的失敗不能歸第一列。

  | 審查結果 | 能不能驗收 |
  |---|---|
  | 正常的遊戲隨機性，而且當下的決策合理 | 可以 |
  | 已知問題，而且確認沒有惡化 | 可以，保留追蹤 |
  | 測試環境或測試設計的問題 | 可以，記下依據並追蹤 |
  | 新發現的程式缺陷 | 評估影響後修復，或登記到[已知問題](KNOWN_ISSUES.md) |
  | 這次修改造成的退步 | 不可以 |
  | 違反安全紅線 | 不可以 |
  | 原因不明或證據不足 | 審查還沒完成 |

  審查結果用 `bin/verify review` 登記在那一輪的報告裡，`bin/verify accept` 的輸出貼進回報；要追蹤的另記在[偶發失敗表](KNOWN_FLAKY.md)那一列或[已知問題](KNOWN_ISSUES.md)。
- **驗收等級與偶發紀錄是兩回事**：驗收等級決定這項行為是不是一定要成功；偶發失敗表用來判斷原因、頻率與有沒有退步。重跑通過不能免除審查，表裡已經有的失敗也不能自動免除審查。原因相同時可以沿用表裡的分析，但要核對這一次的證據確實是同一個原因。
- **必審項目留長期成功率**：`bin/verify` 與 `bin/flaky-rate` 每次開遊戲，都把每條必審斷言成立與否、每個情境收拾時停不停得下來記進帳本(一行一筆，含時間、提交、工作區有沒有未提交的改動、倍速)；`bin/verify review` 登記的審查類別也記進去。帳本在 git 共用目錄的 `blockagent-verify/ledger.jsonl`，所有 worktree 共用、不進提交。`bin/flaky-rate --history [情境,…]` 每條必審斷言列出全部、最近 30 次與之前的成立次數、最後不成立的日期、歷次審查各類幾次；最近 30 次比之前低、而且碰巧的機率不到 5% 時標「退化」(工作區有未提交改動時量到的預設不算，`--all` 才算)。審查必審失敗前先看這張表：標了退化的不能歸成「正常的遊戲隨機性」或「沒有惡化」，先當退步查。每次失敗都有合理解釋不代表能力沒有退化，以這張表為準。
- **改必過斷言的預期視同一次失敗**：刪除、放寬或反轉既有必過斷言的預期(含刪掉或停用測試、把必過改列必審；離線測試的斷言也算)時，在 commit 訊息與回報寫明原本驗什麼、改成驗什麼、為什麼，並照審查表歸類。歸到「這次修改造成的退步」或「違反安全紅線」的不能改；「原因不明或證據不足」的先查清楚。
- **合併前列出測試異動(`bin/assert-diff`)**：`bin/assert-diff <起點> <終點>` 列出兩個提交之間 `src/test`、`src/gametest` 裡被刪除或修改的斷言、測試、遊戲情境的登記與題庫項目，必過改成必審的斷言(列為「降級」)，以及新增的停用標記(`@Disabled`、`assume…`、`@unittest.skip`)，依檔案分組、附行號與原文；不給終點就比到工作區。每一批改動合併前跑一次，把結果附在回報裡，列出的每一條照「改必過斷言的預期」交代。原文不變、只搬位置或改排版的只計數；斷言吃的值在別處改掉(等待上限、場地佈置、算出條件的輔助方法)不會列出來，審查時仍要看那些改動。
- **故意改壞檢查(`bin/break-check`)**：確認一條保證真的有離線測試在擋。清單在 `config/break-checks.json`，每項寫保護的是什麼、檔案、檔案裡剛好出現一次的原文、改壞成什麼、預期變紅的測試類別(空的就跑全部離線測試)。指令先不改任何東西跑一次當基準，再逐項原地改壞、跑 `./gradlew test`、寫回原文，報告每項是「擋住」「沒擋住」「找不到原文」還是「編不過」；每項約一分鐘。要在沙箱外跑，開頭就是 `bin/break-check`：沙箱裡 JUnit 建不了暫存目錄(`Failed to create default temp directory`)，幾十個無關的測試會變紅，指令在基準看到這種失敗就停下來不判斷。不是每次提交都跑：整體驗收時跑全部，平常用 `bin/break-check --base <提交>` 只跑改壞的檔案或預期的測試動過的項目。清單放安全紅線與曾經發現沒人擋的保證，不超過 15 項；原文在重構後對不上時，`./gradlew test` 裡的 `test_break_check.py` 會失敗，更新那一項。「沒擋住」的項目補上會變紅的測試，或在回報裡寫明由哪個遊戲情境擋。
- **總驗收**：一批改動同時符合四項才算驗收：離線必過全過；實機必過全過；實機的失敗全部審查完，沒有停在「原因不明或證據不足」的；沒有還沒處理的退步。`bin/verify accept` 照這四項判定(見下面「驗證入口」)。
- **驗證範圍照改了什麼決定**：開遊戲前先回答三件事：這次改動要驗什麼、離線測試為什麼驗不到、選的情境有沒有涵蓋受影響的範圍。改決策時用離線流程測試反覆跑，遊戲只驗需要真 Minecraft 的部分。提交是版本管理的單位，一次提交不等於一輪完整回歸。

  | 改了什麼 | 改的過程中 | 收尾 |
  |---|---|---|
  | 文件、註解 | 不開遊戲 | 不開遊戲 |
  | `src/test`(單元測試、替身) | 相關的測試類別(`./gradlew test --tests`) | 全部非遊戲檢查 |
  | 個別遊戲情境(`src/gametest` 裡某幾個情境的方法與它在題庫的登記) | `bin/verify cases <情境>` | `bin/verify changed` 選出的情境 |
  | 任務的決策(`src/main` 某個任務或套件) | 離線流程測試 | `bin/verify changed` 選出的題庫 |
  | 好幾個任務共用的出手、步驟、掃描 | 離線測試加代表情境 | `bin/verify changed` 選出的題庫 |
  | 遊戲用不到的工具(`bin/assert-diff`、`bin/break-check` 與它的清單、`bin/flaky-rate`、`bin/review_ledger.py`、`bin/compare-combat-benchmark`) | 它的 Python 測試 | 全部非遊戲檢查 |
  | 遊戲測試的共用底座(`TestKit`、`Suite`、`Fixtures`、場地、啟動與收尾)、全域 Mixin、其餘 `bin/`、建置設定 | 代表情境 | 完整回歸 |
  | 大型重構做完、整體驗收 | 分段照上面各列 | 完整回歸 |

  `bin/verify changed` 從原始碼認得只改了哪些情境：情境是測試類別裡的 `arena.test("名稱", …)`、`arena.continues("名稱", …)` 或 `suite.run("名稱", …)`；改到的成員(註解、排版與 import 不算)屬於登記時寫到它的情境，或屬於唯一呼叫它的那個成員的情境；用 `continues` 登記的情境接著前一個情境的狀態做，前一個情境被選中或被刪掉時也一起選；題庫(`TaskAcceptance`、`NavAcceptance`)新增的項目選那個情境。分不清就選完整回歸：好幾個成員共用的輔助方法、哪個情境都碰不到的成員、別的測試檔也提到的名稱、登記情境的方法在登記以外的部分、類別開頭、情境的先後順序、沒有登記情境的檔案(`TestKit`、場地、Mixin)、新增或刪除的測試檔。判斷寫在 `bin/gametest_diff.py`；`--dry-run` 每個改動的檔案印一行它的理由。
- **驗證入口**：`bin/verify changed` 執行 `./gradlew test spotlessCheck pmdMain pmdTest pmdGametest build`，再依工作區相對於 HEAD 的改動(含暫存與未追蹤檔案)選遊戲題庫。可用 `--base <提交>` 指定比較起點、`--dry-run` 預覽。只有文件或單元測試(含 `src/test/resources`；遊戲測試會讀的檔案除外，例如 `tools-snapshot.json` 只選比對它的 `loads`)時略過遊戲。對應表在 `bin/verify` 的 `GROUPS`(依套件)與 `FILES`(比所在套件窄的檔案)：任務、反射、戰鬥共用的底層(`game/act`、`game/step`、`game/scan`、`game/tools`、`game/tasks` 根目錄、`core/world`、`core/body`、`core/result`)跑全部題庫，不跑完整回歸；`src/gametest` 照上一段挑情境；`mixin`、`game` 與 `core` 根目錄、`bin/`(遊戲用不到的工具除外，列在 `bin/verify` 的 `NO_GAME`)、建置設定與無差異時跑完整回歸。新增套件時在 `GROUPS` 補上對應。`bin/verify full` 包含耗時情境(仍須另點名的龍戰除外)。`bin/verify cases @farm,@inventory` 可指定情境或題庫，另有 `@reflex`、`@combat`、`@ownership`、`@session`。已知加速固定失敗情境分開用原速跑。`--clients N` 同時開 N 個遊戲客戶端分攤加速的情境(各自的遊戲目錄 `build/run/clientGameTest-<i>`、記錄檔與戰鬥基準 `build/reports/combat-benchmark-<i>.json`；通過與失敗的報告合併成一份，戰鬥基準不合併)，預設 1；電腦同時在跑另一個 Minecraft 時實測，2 個時加速那一段從約 250 秒降到約 180 秒，3 個反而變慢且偶發失敗變多(機器閒置時的結果沒有量過)([已知問題](KNOWN_ISSUES.md) R142)。專用伺服器題須先有本機 EULA 設定。有情境失敗(必過斷言不成立)時把失敗的情境重跑一次，當成診斷：報告的 `verdicts` 記每個失敗是 `failed`(重跑仍失敗)、`new_flaky`(重跑通過，[偶發失敗表](KNOWN_FLAKY.md)沒有這種訊息)還是 `known_flaky`(重跑通過，表裡有)；只有必審斷言不成立的情境不重跑。每一輪的實機失敗都列進待審清單(報告的 `pending`，也印在最後)：必過失敗(重跑通過的也列)、不成立的必審斷言、收拾時停不下來的情境(算必審，名稱是「收拾時任務與反射 5 秒內停下」)。每筆有編號、等級、情境、斷言、訊息、重跑結果、偶發失敗表有沒有同訊息、證據(記錄檔與行號、那一輪保留的動作紀錄與尋路失敗傾印)。結束碼：0 是沒有任何失敗；1 是離線必過沒過(不開遊戲)、必過重跑仍失敗或測試沒有正常跑完；2 是只剩待審項目。看過證據後用 `bin/verify review <編號> <類別> <依據>` 登記審查(類別：`隨機`、`已知`、`環境`、`缺陷`、`退步`、`紅線`、`不明`，對應審查表七列；必過項目不接受 `隨機`；`--by` 寫審查的人，預設 git 的 `user.name`)，不帶參數的 `bin/verify review` 列出清單與審查狀態。`bin/verify accept` 照總驗收的四項判定並逐項列出，可以驗收時結束碼才是 0；輸出貼進回報。偶發失敗表只用來提示有沒有同訊息，不影響結束碼。表裡列出的情境失敗或必審斷言不成立、且訊息含有某列最後一欄的片段時，`bin/verify` 就把那一列的「最後失敗」改成當天日期，久未失敗的症狀看得出來。有情境失敗或收拾時停不下來(見下)的那一輪，遊戲目錄裡的動作紀錄(`blockagent/logs`)與尋路失敗傾印(`blockagent/nav-dumps`，含搜尋輸入，可重播)複製到那一輪記錄檔旁的 `actions-<記錄檔名>`、`nav-dumps-<記錄檔名>`(重跑那一輪在 `retry/` 底下)，之後再跑遊戲也查得到失敗當時的紀錄。`bin/verify failed` 只重跑最近一次驗證裡重跑仍失敗的情境，結果接在 `build/verify/latest.json` 同一份報告後面(先前的待審項目與編號留著)，未跑完時請重跑原題庫。
- **任務決策測試**：先用實際的決策程式碼重現邊界條件(延遲與拒絕、接管與恢復、取消、材料用完)，只替換時鐘、導航、伺服器回應或世界。原版可直接呼叫的類別與演算法優先沿用，替身要能對應原版機制或實際時序。保留遊戲測試核對真實互動。
  - **排程與生命週期**：`src/test` 的 `TaskHarness` 用正式的 `TaskRunner`、`Kit`、通道與事件佇列跑任務，只換掉時鐘、導航(`FakeNav`)、`TaskWorld` 與反射仲裁；`tick()` 過一個 tick，`reflexBegins`/`reflexEnds` 安排反射接手與交還，`drain()` 取出送給 AI 的事件。只想驗排程行為時用 `ProbeTask`(一步的任務，每個 tick 的結果由測試決定)。
  - **具體任務的流程**：`TaskHarness` 再接上 `FakeClient`，正式的任務、動作、`OwnershipTracker` 與 `RuleGuard` 照常讀 `Minecraft` 的世界與玩家、照常出手。`FakeClient` 分開客戶端看到的世界與伺服器的世界，出手、伺服器回送、預測結算的時機照原版(依據寫在它的類別註解)；伺服器接不接受由測試決定(`refuse`，只拒絕其中一下時用 `allow` 撤銷；`refuseUsing`、`ignore`、`serverSets`、`refuseBuckets`、`refusePours`；伺服器落後、ack 之後才挖掉用 `delaysDestroy`)，其他由測試決定的還有：客戶端哪些區塊沒載入(`unload`，客戶端照原版讀成 `VOID_AIR`、伺服器的世界不變)、魚何時咬鉤、漁獲何時進背包與浮標被收走(`biteAfter`、`catchDelay`、`removeBobber`)、挖掉的方塊掉什麼(`drops`)、生物被右鍵或被打後伺服器怎麼反應(`spawn`、`whenUsed`、`whenAttacked`、`dropAt`，`refuseUses` 讓伺服器不理對牠的右鍵)、生物每個 tick 怎麼動(`eachTick`、`move`，或用 `chases` 追著玩家打、`tempted` 跟著食物走、`panics` 被打後亂跑)、箱子與熔爐裡有什麼與點擊會不會被彈回(`chest`、`furnace`、`bounceClicks`；容器畫面客戶端與伺服器各一份，伺服器另有一份背包(`serverCount` 讀它，點擊沒照預測時兩邊會不同)，狀態編號過期的點擊整包重送)、伺服器認得哪些合成、切石、鍛造與釀造配方(`craftingTable`、`stonecutter`、`smithingTable`、`brewingStand`、`knows`)、鐵砧、砂輪與附魔台放在哪(`anvil`、`grindstone`、`enchantingTable`，附魔選項看 `enchantmentSeed`)、書台上擺什麼書(`lectern`)、告示牌放在哪(`sign`)、導航多久走到哪裡或走不走得到(`walkArrives`、`ticksPerBlock`、`noPath`)。對著視線用桶子照原版撈水、倒水；寫書的封包到了伺服器才改書，排版量字寬用原版預設字型的 ASCII 字寬。正式程式按的移動鍵照原版公式移動玩家(走動、跳躍、落下、撞牆、跨上半格台階、在水裡游、爬梯子)；導航沿路線逐格走、會上一格台階與往下跳、遇到關著的門會開，不挖不墊就走不到時照任務的路徑規則與規矩挖穿擋路的方塊、用快捷列的墊腳方塊原地墊高(放的方塊記成尋路墊腳)；玩家被打照原版的受傷冷卻與難度扣血、會自然回血、摔落會受傷，打中生物會把牠擊退；拴繩照原版牽、解、綁柱，被拴住的生物跟著走、拉太遠會斷。碰在一起的生物與玩家照原版互相推開。右鍵用盾會舉起、放開使用鍵就放下；拿弓的生物照原版骷髏的節奏拉弓放箭、邊射邊走位(`archer`)，箭照原版飛行、帶著隨機偏差，打中扣血；伺服器上的玩家位置、視角與舉盾都晚 `serverDelay` 到，舉盾滿 5 tick 而且面對來源就擋下，舉著盾走路減速。送出的操作記在 `sent`。它只支援類別註解列出的操作，沒列的原版方法讀到的是沒初始化的欄位，結果不能信；要擴充時先用 `javap` 查原版在那一步做什麼、何時通知客戶端，再寫進去。每個案例結束後呼叫 `FakeClient.release()`。範例見 `AnvilAndGrindstoneFlowTest`、`BrewTaskFlowTest`、`CraftTaskFlowTest`、`EnchantTaskFlowTest`、`FarmTaskFlowTest`、`FishTaskFlowTest`、`LecternReadTaskFlowTest`、`MineTaskFlowTest`、`SmeltTaskFlowTest`、`SmithingTaskFlowTest`、`StonecutTaskFlowTest`、`UseEntityTaskFlowTest`、`WriteBookTaskFlowTest`、`WriteSignTaskFlowTest`。工具從呼叫到檔案(工具建 `ToolHost` 時只給用得到的底座與任務排程)的範例見 `BlueprintsFlowTest`。
  - **斷言照要驗的事挑**：整串操作連同 tick(`"t7 click slot 30 …"`)只用在驗期限、等待間隔或重試時機的案例。驗不得提早就斷言最少等了多久，驗順序就比對動作的先後，驗不重複就數次數，驗成果就看最後的世界、背包、事件與回報。只想確認做成了的案例不把每一下的 tick 寫死，免得導航早一個 tick 到就讓不相干的案例一起失敗。
  - **原版資料**：測試要用標籤(`state.is(BlockTags.X)`)或 `new ItemStack(Items.X)` 時在 `@BeforeAll` 呼叫 `blockagent.Vanilla.boot()`；只做 `Bootstrap.bootStrap()` 時標籤與物品元件都沒有綁定。
- **測試放在哪**：單元測試照它測的主程式套件放；任務流程與導航共用的替身(`FakeClient`、`FakeWalking` 等)在 `blockagent.fake`，`TaskHarness` 留在 `blockagent.game.tasks`。遊戲測試的共用底座(`TestKit`、`Suite`、`CaseState`、`McpTestClient`、題庫)在 `blockagent.testkit`，各測試類別照主題放子套件(`build`、`gather`、`entity`、`nav`、`station`、`item`、`combat`、`world`、`session`)；好幾個測試類別都用的佈置與讀取放 `Fixtures`。`bin/verify changed` 一個檔案一個檔案判斷，別的測試檔也提到的成員改了就選完整回歸，所以輔助方法只給一個類別用時留在那個類別裡。
- **三層測試各司其職**：
  - **純邏輯單元測試(`src/test`)**：高風險狀態決策與演算法權重(冷卻時間、戰術切換、盾向/走位評分、掩體搜尋、掃描上限、體積溢位、停滯判斷、時間切點等不依賴 `Minecraft.getInstance()` 的邏輯)優先放在 `blockagent.core`(如 `DayClock`、`Odds`、`OwnershipLedger`)或 package-private 純靜態方法，以毫秒級 JUnit 驗證精確邊界與權重。
  - **遊戲測試(`src/gametest`)**：保持簡單直接、單一案例只驗一個清晰意圖，必過斷言**只守「絕對不能錯」的行為底線**(例如切斷視線且存活、不誤傷保護目標)，不鎖死單一座標、路徑或內部白箱呼叫；受地形與生物運氣影響的結果另列必審斷言。環境採貼近實玩的設定：原版地形、normal 難度、照常生怪、有晝夜，用原版機制產生的物件(真的龍火球、真的水晶)，物資照實際量，流程含任務間空檔並觀察後續一段時間是否再出事；不得已簡化時於測試註明簡化了什麼及實玩風險。
  - **多場基準評測(`NaturalCombatGameTest`)**：沒有單一標準答案的連續最佳化指標(勝率、剩血、耗時、動作乾淨度)標準題庫使用 `-PtestOnly=NaturalCombatGameTest -PtestSeed=standard -PtestCase=forest_geared_ambush,nether_mixed_ambush,end_dragon_fight`。前後兩輪使用相同題庫與不同 `-PbenchmarkOut`，再用 `bin/compare-combat-benchmark <基準> <候選>` 對照。單場多半是運氣：兩輪都加 `-PtestRepeat=N`(地獄情境至少 6)，以對照表最後那張每個情境的統計(存活次數、達標次數、剩血與耗時的中位數)為準，逐場的 improved/regressed 只用來找要看哪一場的記錄。採樣血量、交戰、達標、揮擊傷害確認、收弓、消耗及反射，並保留每場 ActionLog 供追查。效能變動不當成一般遊戲測試的硬斷言。
- **只觀察原版動物**：`./gradlew -PpenTest runGameTest` 用 Fabric 無圖形伺服器執行 `PenExperiment`(同樣需要同意 EULA)。搜尋 `[pen]` 看觀察期間的實際 TPS 與牛最後距離門格北邊界的 Z 偏移。假玩家按腳本開門、拿小麥與退後，無法驗證客戶端任務與尋路。偶發失敗先核對原版機制(§2)，再考慮調整等待、容錯或重試。
- **加速跑遊戲測試(`-PtestTickRate=N`)**：伺服器用 `/tick rate N`，客戶端靠測試套件的 Mixin 跟上(原版客戶端不會快過每秒 20 tick)，情境裡的等待與逾時都數 tick，不用改。實測上限約每秒 220 tick；建議 100(5 倍)，200(10 倍)可用但失敗較多。加速只用來快速迭代：工具的 `wait_sec` 與測試端讀狀態的往返都照真實時間，加速後相對變慢，會多出原速沒有的失敗(倍率越高越多)。已知加速下固定失敗的情境：`pause_stops`、`blueprint_high_fail_fast_and_resume_cleanup`(5 倍起)、`pearl`(10 倍)。加速下失敗的情境要確認時以原速單獨重跑為準，不為了加速去改情境或主程式；原速通過時，加速下那次失敗歸「測試環境或測試設計的問題」，依據是原速那次的結果。
- **量偶發情境的通過率(`bin/flaky-rate`)**：`bin/flaky-rate <情境,…> --repeat N` 用 `-PtestRepeat` 重複跑並整理成通過率表(失敗訊息的特徵、本體耗時)；預設 10 倍速，`--rate 20` 是原速，`--parse <log>` 只整理已跑完的 log；有必審斷言的情境另列每條成立幾次。修偶發情境前後各量一次，以通過率為準。離開世界與專用伺服器情境會改變連線或共用場地，請分次執行，不接受重複。表中區分要求、開始、結束與通過次數，未跑完回非零狀態。同一個場地的情境(含重複)共用場地設定，情境之間預設互不相干：下一個情境開始前(或場地結束時)，`TestKit` 把上一個通過的情境留下的代理人(任務、反射、危險區記憶、事件佇列)、玩家(背包、狀態效果、血量與飢餓、遊戲模式)、生物與掉落物、情境生出的假玩家朋友、遊戲規則、難度、時間與天氣恢復到場地設定完的樣子(`CaseState`)，收拾到東西時印一行 `[close]`。收拾時任務或反射 5 秒內停不下來，就什麼都不收拾，印一行 `[settle-timeout] <情境> task=… task_id=… reflex=… waited_ticks=…` 並淘汰世界，下一個情境從全新世界重開；`bin/verify` 把它列進待審清單並保留那一輪的動作紀錄，不判情境失敗。地形、位置與維度不恢復：情境自己傳送到開始的地方，要用的地形自己準備，挖過炸過的地方會留給下一個情境。接著上一個情境的狀態做的情境用 `arena.continues` 登記，開始前不恢復；它單獨點名或上一個情境失敗(換了新世界)時要能自己補做前面的步驟。每個情境結束時 log 會印一行 `[time]`(建世界、場地、開始前恢復、本體、收拾各花幾秒與本體實際的 tick 速度)，`rate` 遠低於設定的倍率表示時間花在不隨加速變快的地方。
- **重複跑幾次由要回答的問題決定**：每次情境都要花時間，次數夠回答問題就停，不統一跑同一個數字。
  - **看一個期限或等待實際用了多少**：先跑 5 次看分布。每次數值都一樣(差在一兩個 tick 內)就停；有變動的才加到 20 次看最久的那幾次。
  - **確認偶發失敗修好了**：以連續通過約 3/p 次當工程上的參考(p 是修之前的失敗率；5% 是 60 次、10% 是 30 次)：失敗率若沒變，連續通過這麼多次的機率不到 5%，所以這個結果和「沒修好」不太相容。它不等於「有九成五的機率修好了」：各次共用世界與場地、未必獨立，p 本身也常只來自少量樣本。基準的失敗率先量一次，或取 [偶發失敗表](KNOWN_FLAKY.md)記的比例。量到的分布已能算出修正夠不夠時(例如最慢的一次仍在新期限內)，不必再重跑一輪確認。
  - **比較兩種設定下罕見事件的比例**：事件比例只有百分之幾時，每邊一兩百次分不出小差異；先找用量、位置這類每次都量得到的證據，分不出來就照實寫「看不出差別」，不為了分出差別跑到上千次。
  - **和手上工作無關的失敗**：照審查表看過這一次的證據並歸類，不為了它順手重複跑。
- **導航驗收題庫(`NavAcceptance`)**：改導航的實作或算路的規矩(`PathPolicy`、`PathRules`)後跑 `./gradlew runClientGameTest -PtestCase=@nav`。題庫是一份情境名稱清單，情境本身留在各測試類別；只看結果(到了沒、世界被動了什麼、人受了什麼傷)，不看路徑與導航內部狀態。`-PtestCase` 點名的情境沒有跑到(改了名、打錯字)會算失敗。
- **大型任務驗收題庫(`TaskAcceptance`)**：改動施工、採礦、趕牲畜或畜欄作業後跑對應的 `-PtestCase=@build`、`@mine`、`@herd`、`@livestock`(可用逗號並列)。題庫的每一行註解是一條不能錯的底線，後面列驗它的情境；新增底線時在題庫加一行並補上情境。只是偏好的行為(各種部分結果的回報)不進題庫。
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

## 8. 文件只寫現在的樣子，一件事只寫一處

`docs/`(工作計畫、已知問題與偶發失敗表除外)、`prompts/`、程式碼與註解只寫**現在**的規則、分工、行為和依據；讀的人不需要知道它是怎麼演變來的。以下內容不寫進去：

- **進度與狀態**：第幾階段做完什麼、哪些檔案已經改用、哪些還沒做。
- **日期與誰決定的**：例如「(2026-12-01 定案)」「使用者定案」。
- **改之前的樣子**：舊數值、舊做法、前後比較。
- **待辦**：待確認、之後再定、要改成什麼。
- **某次的經過**：事故分析、某次試玩或測試的結果(「第一次跑時…」)。

每一種內容只有一個地方放，別處只引用、不重述：

| 內容 | 放哪裡 |
|---|---|
| 什麼事在哪個類別做、怎麼用它 | [ARCHITECTURE.md](ARCHITECTURE.md) §4。類別改名或搬家時只改這一處 |
| 安全規矩、跨模組共用的數值、對外的協定 | [SPEC.md](SPEC.md) |
| 玩家看得到的能力與限制 | [GAMEPLAY.md](GAMEPLAY.md) |
| 各工具的參數、回報欄位與錯誤碼 | 工具說明(`tools-snapshot.json`)與 `ErrorCode.java`；文件不逐一描述工具 |
| 數值的原版依據、推導、單一任務內部的演算法 | 那個類別的註解 |
| 測試量得到的數字(回頭引用幾處、種類判斷幾處) | 基準檔(`src/test/resources/blockagent/`)；文件不抄 |
| 測試在驗什麼 | 測試檔 |
| 改了什麼、為什麼改、驗證結果 | commit 訊息 |
| 工作進度與交接 | 會話筆記(不進 repo) |

`docs/PLAN.md` 是工作計畫，只放還沒做的事：現在做什麼、接下來做什麼、各用什麼驗收。做完的部分隨即刪掉(歷史在 git)；不記歷次測試的次數，不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要。玩法上的空缺記在 `GAMEPLAY.md`，不記在這裡。偶發失敗的情境與訊息特徵記在 `docs/KNOWN_FLAKY.md`(`bin/verify` 會讀)。

`docs/KNOWN_ISSUES.md`(已知問題)記錄先前登記的問題與還沒達成的驗收條件，按需查閱。裡面的項目可以拆分、合併、換做法、搬進工作計畫，但要留著原本的目的與還沒達成的驗收條件。要取消或降低某一條驗收，先問使用者。結案前回到這個編號最早的版本(`git log -S"R<編號>" -- docs/KNOWN_ISSUES.md docs/REVIEW-archive.md docs/REVIEW.md`；後兩個是這些編號待過的舊檔名)逐條核對：沒做到的留在原編號或移到另一個寫明的編號，不能跟著結案一起消失。

---

## 9. 常數具名與門檻依據(杜絕 magic number)

主程式與測試中凡涉及距離、角度、時間(tick/秒)、血量、格數、次數上限等規則數值，皆須具名且交代依據：

- **禁止無依據的裸數字**：新增門檻或數值時抽出具名常數並簡短註明來源，明確歸屬以下四類之一：
  1. **原版 26.3 機制**(附 §2 `javap` 出處或原版欄位)。
  2. **幾何/物理公式推導**(例如爆炸直徑、碰撞箱對角距離、彈道與移動速度換算)。
  3. **實測調校值**：註解寫出量了什麼(哪個情境或指令、量到的數字)與取捨代價。
  4. **設計取捨**：參數範圍、數量上限、回報長度、評分權重、容許的延遲這類沒有事實可查的選擇，寫明目標與選這個值的代價。

  對事實的估計(某件事要多久、會偏多遠)還沒量過時，標「未驗證」或寫明哪一部分「沒有量過」，並寫出是怎麼估的，不得只寫「經驗值」；設計取捨的代價取決於沒量過的事時也一樣。
- **未驗證的數字不當依據**：除錯時經過標「未驗證」、寫著「沒有量過」或只寫「經驗值」的常數，先當成嫌疑，用 A/B 量測(改值前後各跑 `bin/flaky-rate`，次數見 §4)確認它有沒有作用，再據此推論或調整；量完把結果寫回註解。
- **引用唯一出處，禁止私抄數字**：跨模組共用的規則數值寫進出處與 `docs/SPEC.md`，單一任務/演算法內部常數只留該類別註解(不進 `SPEC.md`)。呼叫端與測試需要主程式門檻時，公開並直接引用常數(如 `Observation.LOW_LIGHT_NOTICE_TICKS`、`Combat.MELEE_RANGE`、`RuleGuard.CRYSTAL_HURT_RADIUS`)；原版常數與共用測試設定沿用原版欄位與 `TestKit` 輔助(如 `Inv.MAIN_SIZE`、`Block.UPDATE_ALL`、`TestKit.ticks(...)`、`TestKit.disableNaturalRegen`)，禁止另抄裸值。
- **代入實戰數值驗算邊界**：新增或調整門檻前，代入真實地形落差、實體碰撞箱與客戶端/伺服器同步延遲驗算邊界，確認不會在實際遊玩下必然失敗或誤觸。
