# BlockAgent 開發指引

修改 `src/main`、`src/gametest`、`src/test`、`bin/`、`prompts/` 或 `docs/` 前，**必須先閱讀 [docs/DEV_RULES.md](docs/DEV_RULES.md)** 並遵守所有條款。動到某個主題(感知、身體、動作、任務、導航、戰鬥、反射、工具)前，先讀 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §4 對應的小節。

## 文件分工(每種內容只寫在一處)

| 文件 | 回答什麼 |
|---|---|
| [docs/DEV_RULES.md](docs/DEV_RULES.md) | 怎麼改：查呼叫端(§1)、26.3 `javap` 驗證(§2)、執行緒(§3)、測試(§4)、排版(§5)、死碼(§6)、提示詞(§7)、文件寫法(§8)、常數依據(§9) |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 東西在哪：定位、角色分工、元件與分層，以及每個主題的唯一出處與用法(§4) |
| [docs/SPEC.md](docs/SPEC.md) | 不能違反什麼：安全紅線、跨模組共用的規則與數值、對外的協定 |
| [docs/GAMEPLAY.md](docs/GAMEPLAY.md) | 玩家做得到什麼：玩法完整度圖鑑 |
| [docs/REVIEW.md](docs/REVIEW.md) | 還沒做的事：未結案缺陷與待辦(做完即清除) |

各工具的參數、回報欄位與錯誤碼以工具說明(`tools-snapshot.json`)與 `ErrorCode.java` 為準，文件不逐一描述。

## 驗證指令

改動完成後執行 `bin/verify changed`，已提交的改動用 `--base <修改前的提交>`。完整回歸用 `bin/verify full`，用法見 [DEV_RULES.md](docs/DEV_RULES.md) §4。
