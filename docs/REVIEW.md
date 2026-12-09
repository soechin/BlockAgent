# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的具體缺陷/安全缺口、未定案設計取捨與明確待辦(修畢即清除)。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要。

---

## 修復順序

| 優先度 | 處理順序 | 排序依據 |
|---|---|---|
| 後續改善 | R84 | 畜欄進出門時，貼在門邊的牲畜偶爾溜出欄(`livestock_cull_keeps_breeders` 偶發失敗)。 |
| 基地發展 | R67、R68、R70、R72 | 個別小缺口，依需要挑選。 |
| 架構評估 | R93 | 評估剩餘 7 個 Baritone 尋路/移動 Mixin 的長期維護成本，決定維持官方 jar+Mixin 或改採 clean-room 自寫尋路器。 |

---

## 基地發展(生存前中期)

- [ ] **R84. 畜欄進出門時貼在門邊的牲畜偶爾溜出欄**
  - **位置** `LivestockTask.waitGateClear`、`PenDoor.close`、`PenGate`、`TaskGameTest/livestock_cull_keeps_breeders`
  - **現況** 開門前會等門邊 2 格內的欄內牲畜走開(最多 5 秒)，但站著不動的牲畜等不走；門開著時牠走到門板上，人出去後關門前等門板讓開的 2 秒內就晃出去。關上時身體已碰到門板的牲畜也擋不住(原版碰撞略過已重疊的形狀)。這個測試約 1/12–1/25 場回報 `escaped=1`。
  - **待辦** 讓門邊不動的牲畜離開門口(例如進出前把牠擠開或引開)，或關門後發現有牲畜跑出去時把牠趕回欄裡；修好後讓這個測試穩定通過。

- [ ] **R67. 藍圖支援床等雙格家具**
  - **位置** `GAMEPLAY.md` §3.6、`build_blueprint`
  - **現況** 藍圖支援門，但床等其他雙格方塊不能進藍圖，要另外用 `place_block` 放。
  - **待辦** 讓藍圖儲存與施工支援床(含朝向與頭尾)，拆除與續建時把兩格當成一件處理。

- [ ] **R68. 營火烤食物**
  - **位置** `GAMEPLAY.md` §3.4
  - **現況** 沒有放生食到營火上、等烤熟再撿回來的流程。
  - **待辦** 用附近已點燃的營火(或從背包放一座並點燃)烤生食，等熟後撿回並回報數量。

- [ ] **R70. 擺放物品展示框並放入物品**
  - **位置** `GAMEPLAY.md` §3.6
  - **現況** 讀得到展示框的物品與朝向，但擺不了展示框，也不會放入或旋轉物品。
  - **待辦** 把展示框貼在指定方塊面上並放入指定物品(例如在倉庫箱子上做分類標記)，可旋轉物品方向。

- [ ] **R72. 漏斗、發射器等功能性容器存取**
  - **位置** `GAMEPLAY.md` §3.7、§3.11、`chest`
  - **現況** `chest` 只接受 5 種箱子方塊。
  - **待辦** 讓漏斗、發射器、投擲器的內容能查看與放取，作為自動熔爐等基本紅石設施的前提。

---

## 架構與相依

- [ ] **R93. 評估 Baritone 尋路器去留**
  - **位置** `Bari`、`CalculationContextMixin`、`ToolSetMixin`、`AvoidanceMixin`、`AStarPathFinderMixin`、`PathExecutorMixin`、`MovementMixin`、`MovementTraverseMixin`
  - **現況** Baritone 僅用於點對點尋路移動(`CustomGoalProcess`/`PathingBehavior`)，並以 7 個 Mixin 掛在 `baritone-unoptimized-fabric` 尋路與移動內部類別上；各任務透過 `Bari` 查詢尋路狀態，直接依賴多半僅為 `Goal*` 資料物件。
  - **原則** 不 fork Baritone(LGPL-3.0)，僅以外部獨立 jar 搭配執行期 Mixin 使用；未來若改為自寫尋路器，須採 clean-room 從頭實作，不複製或對照改寫 Baritone 原始碼。現階段不為 `Goal*` 預建抽象層，避免在確定抽換前引入與實際語意不合的介面。
  - **待辦** 依剩餘 7 個尋路/移動 Mixin 的維護成本與 Minecraft 升版壓力，決定維持官方 jar+Mixin，或改採 clean-room 自寫尋路器。
