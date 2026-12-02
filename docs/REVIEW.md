# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的缺陷、架構收斂與待驗證項目。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，問題、事故分析、未定案設計與待辦統一記在這裡，不散落到其他文件。

---

## 缺陷與行為問題

- [ ] **R46. 打龍前先清水晶的實玩驗證**
  - **位置**：`prompts/how-to-play.md`、`prompts/planner.md`、`Tools`(`hunt` 開工 hint)
  - **現況**：已於提示詞與 `hunt` 開工 hint 講明「`hunt(target=ender_dragon)` 不會射水晶，要先用 `shoot` 清掉」，尚未實際試玩驗證 AI 是否會先清水晶再開打。
  - **實際帶的箭不夠**：使用者實際打龍只帶兩三支箭。主島 10 根柱子各一顆水晶，射中水晶的箭會消失，兩三支清不完；試玩要照實際的箭量，見 R55。

- [ ] **R55. 不能爬上柱子用近戰打水晶**
  - **位置**：`Tools.attack`(只接受 `LivingEntity`)、`RuleGuard`(`canShootCrystal`)、`HazardScan.explosionExposureAt`、`Hazards.explosionDamage`
  - **問題**：使用者沒有足夠的箭時，會爬上柱子、放一個方塊擋在自己和水晶之間，再打水晶。模組爬得上去(`goto` 帶 `y` 邊走邊墊)，但 `attack` 只打生物，水晶不是 `LivingEntity`，所以 AI 沒有工具能用近戰打水晶，只剩 `shoot`。
  - **危險**：水晶爆炸威力 6，爆炸中心在水晶底部。照 `Hazards.explosionDamage`，站在 3 格(打得到的距離)、身體全部露出時是 56 點，全套鑽石盔甲後仍遠超過 20 血，一定會死。用 `Hazards.seenPercent` 算：站在離水晶 3 格、腳和水晶底部同高、中間擋一格高的方塊時，露出比例 0.2(只剩腳底那排射線)，未減傷 8.2、全套鑽石後 2.3；擋兩格高也是 0.2，但眼睛(1.62)會被擋住打不到水晶，所以要剛好一格。離 4 格已在打得到的距離邊緣(3 格)。這是只放一個方塊的簡化模型，沒算柱頂的火、籠子和腳底射線貼地時原版怎麼判定，要用遊戲測試確認。
  - **方向(已定案)**：
    - **AI**：用 `goto` 帶 `y` 爬到柱頂附近，再明講要打水晶(例如 `attack(target=end_crystal)`)。
    - **模組**：在打得到的範圍內挑能站、擋一格就安全的位置，用身上的方塊放那一格，再用 `HazardScan.explosionDamageAt` 確認照護甲算完後血量留在停手線以上才出手；找不到安全位置或身上沒有方塊就拒絕並說明原因。跟 `shoot` 射水晶前的爆炸範圍檢查共用同一份判斷。打完後的龍息、龍頭和翅膀照舊由反射處理。
    - **驗證**：原版主島的真實柱子上，只帶劍、全套鑽石、身上有方塊，打掉一顆水晶後還活著，扣的血接近計算值。

---

## 架構收斂與覆蓋範圍

- [ ] **R48. 尚未決定的三項架構收斂取捨**
  - **性質**：非現有缺陷，保留供實玩或後續迭代時觀察交接表現再拍板。
  - **項目**：
    1. **統一移動控制層(優先評估)**：目前共 13 個檔案直接操控移動按鍵(`mc.options.keyUp/Down/Left/Right/Jump/Sprint/Shift.setDown`)並各自手動呼叫 `Bari.stopAll()` 與釋放按鍵。漏放鍵或未先停 Baritone 容易造成卡鍵或搶控制；可評估收斂成單一移動控制層，在切換或暫停時統一停 Baritone 並全釋放按鍵。
    2. **`Inv` 挖掘工具挑選去重(低優先、小改)**：`Inv.java` 並存「預設保護珍貴工具」與「指定 `ItemMatcher`」兩套邏輯(含 `findDefaultMiningTool`、`pullBetterDefaultHotbarTool`、`findBestMiningTool`、`findHotbarMiningTool` 與兩版 `ensureHotbarTool`)，其中 `findBestMiningTool` 與 `findHotbarMiningTool` 掃描與比較幾乎重複，可評估共用同一搜尋核心。
    3. **逐步走位是否抽共用輔助(低優先、不建議硬併)**：`Footwork`(一般戰鬥閃避/切位)、`DragonFight.step`(躲龍息/龍頭/虛空)、`ShoreExit`(上岸爬出水面)各自計算單步方向與落腳點。三者目標差異大、硬併反而複雜，僅在日後「單步腳下安全性」出現重複問題時再抽底層小工具。

---

## 基準評測與戰鬥最佳化

- [ ] **R54. 戰鬥最佳化閉環：基準評測補齊、純邏輯單測與 A/B 迭代**
  - **位置**：`NaturalCombatGameTest`、`TestKit`、`Footwork`、`Combat`、`DragonFight`、`src/test`
  - **目標**：將「底線測試(守不退步)」與「多場基準評測(推向最優解)」徹底接通，形成「跑基準 → 翻 `ActionLog` 誤差分析 → 調整策略 → A/B 比對 → 穩定項目升級底線」的持續最佳化閉環。
  - **待補項目**：
    - **補齊評測計分板指標**：在 `NaturalCombatGameTest` 的 `RunStat` 與 JSON 報告補上動作乾淨度與消耗指標(`draw_cancelled` 無效收弓率、揮空率、食物與盾牌耐久消耗、`unstuck` 卡住/溺水次數)。
    - **建立高鑑別力標準題庫**：固定一組確認會發生交戰的標準多種子(5–8 個種子)，並將高壓混戰場景(如下界混戰、群怪圍攻、終界龍戰)納入統一基準報表。
    - **最新 Baseline 與自動 A/B Diff 工具**：以現行 `main` 跑出標準 baseline，並補一支輕量比對腳本直接 diff 兩份基準 JSON，標出退步/進步場次。
    - **其餘吃權重的戰鬥決策抽純邏輯單測**：比照 `CoverRoute` 與 `ShieldGuard`，將 `Footwork`(走位評分)、`Combat`(目標優先序與弓劍切換)、`DragonFight` 決策抽出純邏輯至 `src/test`。
    - **展開誤差分析迭代**：依最新 baseline 挑出表現最差的 2–3 場，透過 `ActionLog` 找戰術/演算法瓶頸，推動下一輪最佳化並以 A/B 數據驗證。
