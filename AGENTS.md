# BlockAgent 開發指引

修改 `src/main`、`src/gametest`、`src/test`、`bin/`、`prompts/` 或 `docs/` 前，**必須先閱讀 [docs/DEV_RULES.md](docs/DEV_RULES.md)** 並遵守所有條款。

## 文件分工(唯一出處)

- [docs/DEV_RULES.md](docs/DEV_RULES.md)：開發護欄、26.3 `javap` 驗證(§2)、執行緒規則(§3)、三層測試(§4)、排版(§5)、文件粒度與現況原則(§8)、常數依據(§9)。
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)：定位、角色分工、系統元件與判斷的唯一出處。
- [docs/SPEC.md](docs/SPEC.md)：安全紅線、跨模組共用規則與數值、外部協定與系統契約(單一任務演算法與回傳欄位不進此檔，見 `DEV_RULES.md` §8)。
- [docs/GAMEPLAY.md](docs/GAMEPLAY.md)：玩法完整度圖鑑。
- [docs/REVIEW.md](docs/REVIEW.md)：未結案缺陷、未定案設計與待辦(修畢即清除)。

## 驗證指令

改動完成後執行 `./gradlew test spotlessCheck pmdMain pmdTest pmdGametest build`，並視改動範圍跑對應的 `./gradlew runClientGameTest`。
