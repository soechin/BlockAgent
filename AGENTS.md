# BlockAgent 開發指引

修改 `src/main`、`src/gametest`、`src/test`、`bin/`、`prompts/` 或 `docs/` 前，**必須先閱讀 [docs/DEV_RULES.md](docs/DEV_RULES.md)** 並遵守所有條款。動到某個主題(感知、身體、動作、任務、導航、戰鬥、反射、工具)前，先讀 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §4 對應的小節。

## 文件分工(每種內容只寫在一處)

| 文件 | 回答什麼 |
|---|---|
| [docs/DEV_RULES.md](docs/DEV_RULES.md) | 怎麼改：查呼叫端(§1)、26.3 `javap` 驗證(§2)、執行緒(§3)、測試(§4)、排版(§5)、死碼(§6)、提示詞(§7)、文件寫法(§8)、常數依據(§9) |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 東西在哪：定位、角色分工、元件與分層，以及每個主題的唯一出處與用法(§4) |
| [docs/SPEC.md](docs/SPEC.md) | 不能違反什麼：安全紅線、跨模組共用的規則與數值、對外的協定 |
| [docs/GAMEPLAY.md](docs/GAMEPLAY.md) | 玩家做得到什麼：玩法完整度圖鑑 |
| [docs/PLAN.md](docs/PLAN.md) | 現在做什麼：工作計畫與各項的驗收(做完即清除)，先後順序只寫在這裡。已知的問題按主題記在[已知問題](docs/KNOWN_ISSUES.md)，做到才查，偶發失敗在[偶發失敗表](docs/KNOWN_FLAKY.md) |

各工具的參數、回報欄位與錯誤碼以工具說明(`tools-snapshot.json`)與 `ErrorCode.java` 為準，文件不逐一描述。

## 驗證指令

驗證範圍照改了什麼決定，範圍表見 [DEV_RULES.md](docs/DEV_RULES.md) §4：

- 只改文件、註解：不開遊戲。只改 `src/test`：跑非遊戲檢查(`./gradlew test spotlessCheck pmdMain pmdTest pmdGametest build`)。
- 改 `src/main` 或個別遊戲情境：`bin/verify changed`，已提交的改動用 `--base <修改前的提交>`；先用 `--dry-run` 看它選了什麼、每個檔案為什麼這樣選。要自己點名時用 `bin/verify cases <情境或題庫>`。
- 完整回歸(`bin/verify full`，或 `bin/verify changed` 選出完整回歸)只用在動到遊戲測試的共用底座、全域 Mixin、建置設定，以及大型重構做完或整體驗收時。不是每次提交都跑。

驗收照 [DEV_RULES.md](docs/DEV_RULES.md) §4 的三類(離線必過、實機必過、實機必審)：`bin/verify` 把實機測試的每個失敗(重跑通過的、偶發失敗表已有的也算)列進待審清單，結束碼 2 表示只剩待審項目；逐項看過證據後用 `bin/verify review <編號> <類別> <依據>` 登記，`bin/verify accept` 回 0 才算驗收，把它的輸出貼進回報。每一批改動合併前跑 `bin/assert-diff <起點> <終點>`，把它列出的斷言與測試異動附在回報裡並逐條交代。動到安全規矩或 `config/break-checks.json` 列的檔案時跑 `bin/break-check --base <起點>`。
