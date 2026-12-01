# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的缺陷、架構收斂與待驗證項目；已修畢項目(含 R1–R25、R27–R42、R44–R45 與更早批次)皆已移除，歷史留存於 git。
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
  - **已完成**：地形與危險(`core/Hazards`、`game/HazardScan`)、生存決策(`core/Survival`、`game/SurvivalScan`)、提示詞與事件 hint 已集中。
  - **尚未實作**(規則已定案見 [ARCHITECTURE.md](ARCHITECTURE.md) §5)：
    1. **Baritone 設定全改宣告**：`MineTask`(`exploreForBlocks`)、`NetherPortalTask`(`maxFallHeightNoWater`)、`ClearAreaTask`、`BuildTask` 改為只透過 `Task.adjustBaritone` 宣告，不再直接改寫 `BaritoneAPI.getSettings()`。
    2. **卡住偵測統一**：目前 7 種門檻(`UNSTUCK`、`FollowTask`、`BuildTask`、`Combat`、`CoverRoute`、岩漿反射、`GotoTask`)收斂為唯一出處與三種門檻(戰鬥、走路、施工挖掘)，累計 3 次取消。
    3. **視角控制通則**：對準動作(舉盾、瞄準、射擊、放/挖方塊、打怪)先停下 Baritone 走路再轉頭，落實到目前分散於 22 處的視角設定。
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
  - **問題**：14 個遊戲測試檔中大多數仍沿用 Fabric 預設超平坦、停晝夜、不生怪、`difficulty easy` 與手鋪平地，容易漏掉實際遊玩才會出現的交接與地形問題。
  - **方向**：新測試與關鍵回歸改用原版地形、`normal`、照常生怪、有晝夜與原版機制產生的物件，流程涵蓋任務間空檔並觀察一段時間是否再出事；不得不簡化時註記於案例中。

- [ ] **R43. 全面檢查規格門檻與紀錄缺口**
  - **範圍**：
    1. 檢查各子系統的關鍵門檻(角度、距離、格數、tick、次數上限)代入實際遊玩數值會不會必然失敗。
    2. 搭配 R47 檢視比實際過於簡化的遊戲測試設定。
    3. 盤點 ActionLog 紀錄缺口(例如非背景任務工具成功只記 `ok` 導致事後查不到回傳內容)。
  - **交付**：整理清單後由使用者決定調整優先序，定案前不改程式。
