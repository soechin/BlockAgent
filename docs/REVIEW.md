# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的缺陷、架構收斂與待驗證項目；已修畢項目(含 R1–R25、R27–R42、R44–R45、R52–R53 與更早批次)皆已移除，歷史留存於 git。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，問題、事故分析、未定案設計與待辦統一記在這裡，不散落到其他文件。

---

## 缺陷與行為問題

- [ ] **R50. 混戰多方向攻擊時盾朝錯方向；只剩烈焰使者時放下盾閃火球被燒**
  - **位置**：`ShieldGuard`(`bisector`)、`Combat`(挑要擋的方向與放下盾去閃的條件)、`Footwork`(`shotRisk`)
  - **現象**：`mixed_nether` 約一半失敗(共用規則重構前即存在)。多隻怪從不同方向同時打來時會轉向另一隻怪露出背後；最後只剩烈焰使者時放下盾側移，卻沒閃開而正面吃火球。
  - **原因**：`shield_both_sides` 只在所有攻擊方向落在 180° 內時有效，超出時只照顧正前方近戰怪；火球被誤判為「閃得開」而提早放下盾。
  - **方向**：擋不住全部時，換站位讓攻擊方向收進 180° 內或擋最痛的方向；閃火球前確認來得及，否則維持舉盾。驗證：`mixed_nether` 6 次至少 5 次通過，加跑 `shield`、`ghast_no_bow`、`blaze_burst`。

- [ ] **R51. 在終界閒置被龍攻擊，只躲龍息，不躲龍頭咬、翅膀撞與飛行中龍火球**
  - **位置**：`Reflexes`(`BREATH_AVOID` 只看 `breathEdge`)、`Threats`(`isThreat` 不含終界龍)、`Deflect`
  - **問題**：不主動打龍是刻意的(只由 `hunt(target=ender_dragon)` 處理)，但躲龍頭咬(10 點)、飛行中翅膀撞擊與甩飛(5 點並推向虛空)與飛行中龍火球目前只寫在 `DragonFight`，反射沒用 `Hazards.dragonTouches`。只有龍時 `retreat` 也不會觸發(只靠 `eat` 回血)。
  - **方向**：把 `breath_avoid` 擴大成躲龍的所有危險(`breathEdge` + `dragonTouches`，避開虛空邊緣，共用 [SPEC.md](SPEC.md) §7.1)；一併決定是否由反射閃避飛行中龍火球。補終界閒置遊戲測試驗證。

- [ ] **R26. Planner(`gpt-6.2-sol`)Prompt Cache 命中率仍為 0%**
  - **位置**：`bin/blockagent-planner`
  - **問題**：雖然已固定工作目錄、輸入順序與 `plan_stale` 檢查，但每次仍啟動全新 `codex exec --ephemeral`，產生不同 `prompt_cache_key`，跨次規劃無法命中快取。
  - **方向**：評估讓規劃服務重用長駐 session 或固定 `prompt_cache_key` 並驗證快取命中率。

- [ ] **R46. 打龍前先清水晶的實玩驗證**
  - **位置**：`prompts/how-to-play.md`、`prompts/planner.md`、`Tools`(`hunt` 開工 hint)
  - **現況**：已於提示詞與 `hunt` 開工 hint 講明「`hunt(target=ender_dragon)` 不會射水晶，要先用 `shoot` 清掉」，尚未實際試玩驗證 AI 是否會先清水晶再開打。

---

## 架構收斂與覆蓋範圍

- [ ] **R48. 剩餘的重複控制與交接收斂**
  - **已完成**：地形與危險(`core/Hazards`、`game/HazardScan`)、生存決策(`core/Survival`、`game/SurvivalScan`)、提示詞與事件 hint、Baritone 設定全面改由 `Task.adjustBaritone` 宣告並由 `Bari`/`TaskRunner` 統一套用與還原。
  - **尚未實作**(規則已定案見 [ARCHITECTURE.md](ARCHITECTURE.md) §5)：
    1. **卡住偵測統一**：目前 7 種門檻(`UNSTUCK`、`FollowTask`、`BuildTask`、`Combat`、`CoverRoute`、岩漿反射、`GotoTask`)收斂為唯一出處與三種門檻(戰鬥、走路、施工挖掘)，累計 3 次取消。
    2. **視角控制通則**：對準動作(舉盾、瞄準、射擊、放/挖方塊、打怪)先停下 Baritone 走路再轉頭，落實到目前分散於 22 處的視角設定。
  - **尚未決定**(等上面收斂後看交接問題剩多少再定)：
    - 自己逐步走位的幾套(`Footwork`、`DragonFight.step`、`ShoreExit`…)要不要合併。
    - 直接按鍵與叫 Baritone 尋路(「誰在動角色」)要不要統一成一層。
    - `Inv` 挑工具的 5 種變體要不要收斂。

- [ ] **R49. 共用生存與危險規則還沒涵蓋的情況**
  - **位置**：`core/Hazards`、`core/Survival`、`game/HazardScan`、`game/SurvivalScan`
  - **未算項目**：
    - 怪的鋒利附魔、附魔弓，以及怪穿盔甲對打死時間(勝算)的影響。
    - 自己身上的保護類附魔(保護、火焰/爆炸/投射物/摔落保護)：目前不算，停手線偏安全。
    - 盾牌格擋要不要與停手線連動；手上不死圖騰要不要讓停手線打更久(待決定)。
    - 負面效果對機動的影響：緩速降低跑不掉門檻、飄浮結束後的摔落高度預測、窒息持續傷害(待 `javap` 確認無敵幀)。
    - 被擊退撞進岩漿、虛空或仙人掌的方向與距離預測(併同按鍵走位評估)。
    - 爆炸露出比例(`getSeenPercent`)：目前停手線不算苦力怕，尚未使用。

---

## 測試與全面體檢

- [ ] **R47. 遊戲測試改用接近真實遊玩的環境**
  - **問題**：15 個遊戲測試檔中大多數仍沿用 Fabric 預設超平坦、停晝夜、不生怪、`difficulty easy` 與手鋪平地，容易漏掉實際遊玩才會出現的交接與地形問題。
  - **方向**：新測試與關鍵回歸改用原版地形、`normal`、照常生怪、有晝夜與原版機制產生的物件，流程涵蓋任務間空檔並觀察一段時間是否再出事；不得不簡化時註記於案例中。

- [ ] **R43. 全面檢查規格門檻與紀錄缺口**
  - **範圍**：
    1. 檢查各子系統的關鍵門檻(角度、距離、格數、tick、次數上限)代入實際遊玩數值會不會必然失敗。
    2. 搭配 R47 檢視比實際過於簡化的遊戲測試設定。
    3. 盤點 ActionLog 紀錄缺口(例如非背景任務工具成功只記 `ok` 導致事後查不到回傳內容)。
  - **交付**：審查清單已整理，調整優先序待使用者決定。

  #### 規格門檻與失敗情境

  - **射水晶的安全距離只在開工時檢查**。玩家開工時距水晶 13 格，隊友在弓蓄力的 20 tick 內走到距水晶 10 格且站在射線外，開工檢查仍會放行，發射前只重算彈道。水晶爆炸威力為 6，隊友已進入 12 格範圍。建議發射前用共用守門員重查爆炸範圍，並驗證蓄力期間走入範圍的情境。見 [ShootTask](../src/main/java/blockagent/game/tasks/ShootTask.java#L275)、[RuleGuard](../src/main/java/blockagent/game/RuleGuard.java#L341) 與原版 `EndCrystal.hurtServer`。
  - **連鎖 TNT 的引信短於跑出爆炸範圍所需時間**。由爆炸引燃的原版 TNT 引信為 10–29 tick。從距 TNT 1 格起跑，即使用理想平地衝刺 0.28 格/tick，10 tick 後也只到約 3.8 格，離 8 格危險線仍遠。建議判斷剩餘引信與可達位置，來不及跑出時才評估就近掩體。見 [Reflexes](../src/main/java/blockagent/game/reflex/Reflexes.java#L794)、[Survival](../src/main/java/blockagent/core/Survival.java#L292) 與原版 `PrimedTnt.getRandomShortFuse`。
  - **放置成功與所有權確認的有效期間不一致**。普通 `place` 等伺服器方塊更新最多約 5 秒，帳本等 10 client tick。若首次正確更新在第 11 tick 到達，工具可回成功，但新放的人造方塊沒入帳，後續可能被當成別人的而不能修改。建議同一筆放置共用確認條件與期限，驗證第 10、11 tick、超時及他人替換。見 [OwnershipTracker](../src/main/java/blockagent/game/OwnershipTracker.java#L64)、[OwnershipLedger](../src/main/java/blockagent/core/OwnershipLedger.java#L84) 與 [PlaceTask](../src/main/java/blockagent/game/tasks/PlaceTask.java#L147)。
  - **龍息的 `COST_INF` 是尋路加權**。SPEC §7.1 寫「禁止進入」，Baritone 1.20.0 的 `AStarPathFinder.calculate0` 卻先剔除不可走的動作，再乘落腳格權重。龍息封住唯一通道時，穿雲仍是候選路線。建議定清楚一般任務的禁入與人在雲內的撤離條件，並測同一條窄路的進、出兩方向及反射交接。見 [BurnEdges](../src/main/java/blockagent/game/BurnEdges.java#L24) 與 [AvoidanceMixin](../src/main/java/blockagent/mixin/AvoidanceMixin.java#L66)。
  - **原版終界出口會被算成基岩格**。`portal action=enter` 用目標周圍 ±2 格內的門格平均值當入口。原版出口是半徑 2.5 格的門面，中央為基岩柱。指定相對柱心 `(1,0)` 的合法門格時，取樣 17 格，平均偏移 `(6/17,0)` 四捨五入後落在基岩柱，任務立即回 `NOT_FOUND`。現有測試只驗證主世界平地上的 3×3 入口，完整龍戰也只驗到 `killed=true`。建議保留已驗證的門格作進入目標，並用原版出口驗證確實返回主世界。見 [Portals](../src/main/java/blockagent/game/Portals.java#L129)、[門格平均](../src/main/java/blockagent/game/Portals.java#L208)、[EndPortalTask](../src/main/java/blockagent/game/tasks/EndPortalTask.java#L218)、[DragonGameTest](../src/gametest/java/blockagent/testkit/DragonGameTest.java#L412) 與原版 `EndPodiumFeature.place`。
  - **終界之眼的 `side` 提示仍承諾下一次得到 `est`**。150 格垂直基線對 10,000 格距離只差約 0.86°，過不了 1°。同一座要塞一直是最近目標且連續照著 `side` 走時，每一步都垂直於當前方位，距離只會增加，仍拿不到交點。即使在第一圈，跨到另一座要塞的最近區域也可能產生向後交點。建議回報拒絕交叉的原因，並依原因提供延長基線或先沿方位推進的提示。見 [EyeTrack](../src/main/java/blockagent/core/EyeTrack.java#L11) 與 [EyeThrowTask](../src/main/java/blockagent/game/tasks/EyeThrowTask.java#L203)。
  - **地獄找堡壘的掃描步距有盲區**。照提示每 100 格掃半徑 96 格，目標若在兩站中間、側偏 70 格、高差 45 格，兩站都距離約 97.1 格，區塊即使已載入也掃不到。未載入區塊另會直接跳過。建議提示依高差調整步距，查不到時換高度或橫向補掃，並說明有效範圍受客戶端載入距離限制。見 [遊玩提示](../prompts/how-to-play.md#L36) 與 [Moves.scan](../src/main/java/blockagent/game/tasks/Moves.java#L129)。
  - **釣魚的水面選擇與最短時限**。16 格內如果最近的 3×3 水面周圍 5 格沒有合格岸位，工具立即回 `PATH_BLOCKED`，即使掃描結果另有可拋竿的水面。未附魔釣竿在晴天開闊水域，原版等待 100–600 tick 加上魚靠近的 20–80 tick，共 6–34 秒，還未計走路、拋投與收竿，所以選 10 秒可能在第一口前結束。建議以水面＋可達岸位成對選擇，並說清時限內可回報部分漁獲。見 [FishTask](../src/main/java/blockagent/game/tasks/FishTask.java#L98)、[時限參數](../src/main/java/blockagent/game/Tools.java#L1302) 與原版 `FishingHook.catchingFish`。
  - **挖隧道的間距與火把預檢有缺口**。石壁中的水平暗道採預設 8 格間隔，開工只要 1 支火把即可，挖 64 格時可在第 8 格插上第一支、第 16 格因缺第二支中止。另有無法放置或等 6 tick 未見火把就把間距歸零的分支，可能無聲跨過下一個照明區間。建議開工回報暗道耗材估計，並明確回報未插成的位置。見 [Tools](../src/main/java/blockagent/game/Tools.java#L2419) 與 [DigTunnelTask](../src/main/java/blockagent/game/tasks/DigTunnelTask.java#L328)。
  - **事件滿佇列時，重要事件也可能丟失**。200 則上限優先踢最舊 `BATCH`，但全部是 `URGENT`/`PROMPT` 時，第 201 則會踢佇列首筆，可能是 `task_done` 或 `session_ended`。建議明定各級溢位契約和任務結案的補查方式。見 [EventQueue](../src/main/java/blockagent/core/EventQueue.java#L32)。
  - **另外三處契約要對齊**。SPEC §4 的預設 10 分鐘逾時有熔爐例外，例如 64 格普通熔爐工件是 700 秒；`shoot` 是背景任務但等待上限固定為 30 秒，schema 未提供 `wait_sec`；SPEC §5 的觀察摘要 1,500 字元與實作 2,400 字元不同，而且截斷可吃掉晚於方塊和生物清單的終界水晶。建議分別補實際逾時與工具契約，並把戰鬥所需水晶資料排在可截斷明細之前。見 [SmeltTask](../src/main/java/blockagent/game/tasks/SmeltTask.java#L130)、[Tools](../src/main/java/blockagent/game/Tools.java#L1266) 與 [Observation](../src/main/java/blockagent/game/Observation.java#L610)。

  #### R47 測試缺口

  - **基準場地與自然戰鬥**。`TestKit` 預設超平坦、easy、凍結時間與天氣、關閉自然生怪。戰鬥場地另關 `mob_griefing`，各案補滿血和食物、清掉所有怪。已有多種自然地形、normal、自然生怪的 `NaturalCombatGameTest`，但仍固定午夜且需選跑。建議沿用定點測例，另用自然世界連測移動→停工→反射→恢復，跨黃昏並保留前一任務的損耗與周邊怪物。見 [TestKit](../src/gametest/java/blockagent/testkit/TestKit.java#L57) 與 [NaturalCombatGameTest](../src/gametest/java/blockagent/testkit/NaturalCombatGameTest.java#L110)。
  - **水、爆炸與施工交接**。現有 TNT 案是平地、離玩家約 2 格、80 tick 引信；上岸案用淺水與 5×5 人工水窪；隧道案是指令造的規則石山。建議補連鎖短引信、自然水域的水下出口、實際洞穴的亮暗與落差交界，並驗最後血量、照明與任務恢復。見 [ReflexGameTest](../src/gametest/java/blockagent/testkit/ReflexGameTest.java#L531) 與 [TaskGameTest](../src/gametest/java/blockagent/testkit/TaskGameTest.java#L614)。
  - **終界流程**。1800 格丟眼案已覆蓋 R41 原距離，但特意挑兩點指向同一座、直接傳送並整平。單顆水晶測試在平地，完整龍戰直接清水晶、傳送入場、戴南瓜、帶 192 支箭。建議補切換到另一座要塞的案例，以及原版主島從入口、觀察柱頂/拆籠、逐顆射擊到開打的流程，保留任務空檔與補給限制。見 [NetherEndGameTest](../src/gametest/java/blockagent/testkit/NetherEndGameTest.java#L310)、[RangedGameTest](../src/gametest/java/blockagent/testkit/RangedGameTest.java#L232) 與 [DragonGameTest](../src/gametest/java/blockagent/testkit/DragonGameTest.java#L339)。
  - **專用伺服器與工具回應**。現有專用伺服器場地是創造模式，覆蓋權限、挖建與斷線。建議補 survival 方塊/容器延遲確認、射擊蓄力期間有實體進入保護範圍，以及 MCP 實際回應與 JSONL 的對應，包括並行同名工具。見 [ServerAndCreativeGameTest](../src/gametest/java/blockagent/testkit/ServerAndCreativeGameTest.java#L34)。

  #### ActionLog 紀錄缺口

  - **立即回傳值缺失**。`actConfirmed` 成功只寫 `ok`，失敗只寫錯誤碼及原因。即時 `equip` 的選中項目、`shoot` 的開工瞄準資料與立即錯誤的座標、材料計數及 `hint` 都無法從該列回查。建議記可稽核的回傳欄位，保留現有任務結案資料。見 [Tools](../src/main/java/blockagent/game/Tools.java#L133)、[TaskRunner](../src/main/java/blockagent/game/tasks/TaskRunner.java#L200)。
  - **唯讀結果與事件實際送達缺失**。`get_surroundings`、`find_blocks`、`inspect_area`、`dry_run` 不經 `actConfirmed`，`wait_events` 與回應附帶的事件在其他入口清空，沒有送達紀錄。難以辨別沒掃到地標、輸出被截斷、事件被丟棄，或 AI 已收到但改選別的路。建議記查詢條件、結果摘要、截斷狀態、送出的事件種類與丟棄量，延續私訊排除規則，避免整批落盤聊天、書籍和其他玩家文字。見 [Tools](../src/main/java/blockagent/game/Tools.java#L439)、[Agent](../src/main/java/blockagent/game/Agent.java#L629) 與 [EventQueue](../src/main/java/blockagent/core/EventQueue.java#L152)。
  - **呼叫、任務與事件無一致識別碼**。`task_start`、結束事件及工具呼叫各寫一列，但無可串接的 ID；`replace`、並行同名工具或反射插入時，靠時間和任務名難以配對。參數解析例外只存錯誤文字，未知工具直接返回。建議串接呼叫 ID、任務 ID 與事件 ID，針對確認失敗也保留發送 tick、收到 tick 和結果，讓延遲、覆蓋與規則拒絕可重建。見 [ActionLog](../src/main/java/blockagent/game/ActionLog.java#L46)、[TaskRunner](../src/main/java/blockagent/game/tasks/TaskRunner.java#L124) 與 [ToolRegistry](../src/main/java/blockagent/mcp/ToolRegistry.java#L111)。
