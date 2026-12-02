# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的缺陷、架構收斂與待驗證項目。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，問題、事故分析、未定案設計與待辦統一記在這裡，不散落到其他文件。

---

## 缺陷與行為問題

- [ ] **R46. 打龍前先清水晶的實玩驗證**
  - **位置**：`prompts/how-to-play.md`、`prompts/planner.md`、`Tools`(`hunt` 開工 hint)
  - **現況**：已於提示詞與 `hunt` 開工 hint 講明「`hunt(target=ender_dragon)` 不會射水晶，要先用 `shoot` 清掉」，尚未實際試玩驗證 AI 是否會先清水晶再開打。

---

## 架構收斂與覆蓋範圍

- [ ] **R48. 剩餘的重複控制與交接收斂(未決定項目)**
  - **尚未決定**(觀察既有收斂後的交接表現再定)：
    - 自己逐步走位的幾套(`Footwork`、`DragonFight.step`、`ShoreExit`…)要不要合併。
    - 直接按鍵與叫 Baritone 尋路(「誰在動角色」)要不要統一成一層。
    - `Inv` 挑工具的 5 種變體要不要收斂。
