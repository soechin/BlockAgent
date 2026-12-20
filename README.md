# BlockAgent

讓 AI(Claude Code 或 Codex)以一般玩家的身分玩 Minecraft Java 26.3。遊玩能力全圖鑑見 [docs/GAMEPLAY.md](docs/GAMEPLAY.md)，定位與架構見 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)，安全紅線、共用規則與系統契約見 [docs/SPEC.md](docs/SPEC.md)，開發護欄見 [docs/DEV_RULES.md](docs/DEV_RULES.md)，工作計畫見 [docs/PLAN.md](docs/PLAN.md)，已知問題見 [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md)。

```mermaid
flowchart LR
    AI["AI(Claude Code / Codex)"] <-->|"MCP(127.0.0.1)"| Mod["BlockAgent 模組(你的 Minecraft 客戶端)"]
    Mod --> World["遊戲世界"]
```

AI 啟動時會帶上提示詞 [prompts/how-to-play.md](prompts/how-to-play.md)。

## 需要的東西

- Minecraft Java 26.3、Java 25
- Fabric Loader 0.20.1 以上、Fabric API `0.166.2+26.3`
- Claude Code 2.1.331 或 codex-cli 0.172.0(其他版本啟動時會警告)

## 建置與安裝

```bash
./gradlew build
```

把 `build/libs/blockagent-<版本>.jar`(版本號為建置時的日期與時間，例如 `blockagent-2026.11.22-1853.jar`)與 Fabric API 兩個 jar 放進 `.minecraft/mods/`。

## 使用

1. 開 Minecraft、進入世界。左上角會顯示「○ 待命 按 ` 開始」。
2. 在終端機啟動 AI 端(互動視窗，你可以直接看輸出、跟它說話)。進入互動畫面後輸入「開始」(或直接指定目標)就會開始遊玩：

```bash
bin/blockagent
```

使用 Codex 遊玩或當規劃模型前，第一次要先登入專用的設定目錄 `~/.blockagent/codex-home`(不碰 `~/.codex`)：

```bash
bin/blockagent --login codex
```

也可以直接指定模型或跨 CLI 混搭(簡稱與預設模型定義在 [bin/models.default.json](bin/models.default.json))：

```bash
bin/blockagent --player haiku --planner sol
bin/blockagent --player terra --planner none
```

想讓 AI 邊玩邊找模組的問題時加上 `--tester`(兩個 CLI 都支援，可和其他參數並用)：它照常遊玩，另外依 [prompts/tester.md](prompts/tester.md)(接在 `how-to-play.md` 之後)把查證過的問題寫成回覆裡以 `【測試紀錄】` 開頭的一行，事後從對話記錄整理：

```bash
bin/blockagent --tester
```

腳本會自動尋找執行中的遊戲：正式版連線資訊在 `~/.blockagent/runtime.json`，開發版(`./gradlew runClient`)在專案的 `build/blockagent-home/runtime.json`。

### 模型設定與背景規劃

- 專案預設與簡稱統一放在 [bin/models.default.json](bin/models.default.json)(不開背景規劃時將 `planner` 設為空字串)。
- 本機覆寫可寫在 `bin/models.json`(不進 git，只放要改的欄位)：`player`、`planner` 直接取代預設，`aliases` 逐項合併。
- 個人預設組合可寫在 `~/.blockagent/cli.json`(不進 git，開發版與正式版共用)：

```json
{
  "player": "haiku",
  "planner": "sol"
}
```

- 優先序為命令列參數(`--player` / `--planner`) ＞ 環境變數(`BLOCKAGENT_PLAYER` / `BLOCKAGENT_PLANNER` / `BLOCKAGENT_PLANNER_MODEL`) ＞ `~/.blockagent/cli.json` ＞ `bin/models.json` ＞ [bin/models.default.json](bin/models.default.json)。原本的 `bin/blockagent-claude` 與 `bin/blockagent-codex` 仍可直接呼叫，且兩者皆支援以簡稱或 `codex:<模型>` / `claude:<模型>` 跨 CLI 指定規劃模型。
- 啟用背景規劃(`request_plan`)時，短期與現場規劃由遊玩模型以 `plan(action=set)` 處理，長程里程碑選擇與卡關換路交給規劃模型。規劃服務需要 Python 3.11 以上，耗時與 token 用量記在專用目錄的 `blockagent-planner-usage.jsonl`(細節見 [docs/SPEC.md](docs/SPEC.md) §9)。

### 遊戲內操作

3. 在遊戲裡按 `` ` `` 讓 AI 開始，再按一次立刻暫停；按 `\` 收起或展開左上角的 AI 面板(按鍵可在控制設定裡改)。

左上角面板最多 2 行：第一行由模組顯示狀態、反射標籤、目前任務與進度；第二行顯示 AI 用 `set_status` 寫的一句話。

交給 AI 時會自動放開游標，方便切到其他視窗。想看看周圍時點一下遊戲畫面抓回游標(不算攻擊，AI 也不會停)，轉視角時鏡頭交給你，停 3 秒後恢復跟隨；按左 Alt 可切換放開或抓回游標。預設在遊戲畫面無介面時按下移動、跳躍、蹲下、攻擊或使用鍵即接手。

生存和創造模式都能玩。創造模式下 AI 用 `creative_take` 拿材料、不會飛，飛著時一開始移動會先落地。

AI 端只能使用模組工具，碰不到本機其他檔案與程式，也不能上網([docs/SPEC.md](docs/SPEC.md) §9)。

- 設定檔：`.minecraft/config/blockagent.json`(發言間隔、閒置提醒、鎖定反射等，AI 改不了)。
- 各世界資料：`.minecraft/blockagent/`(記憶、目前計畫、所有權帳本、藍圖與紀錄)。

## 測試(皆不呼叫 AI)

```bash
./gradlew test
./gradlew cliTest
./gradlew runClientGameTest
```

- `test`：JUnit 單元測試(MCP、規則、帳本、配方、彈道、共用危險與生存決策)與規劃服務的 `pythonTest`(需要 Python 3.11 以上，`bin/python311` 會依序尋找 `python3.15`–`python3.11` 與 `python3`，亦可用 `BLOCKAGENT_PYTHON` 指定)。
- `cliTest`：以本機假模型伺服器啟動 Claude Code 與 Codex，驗證兩者僅看得到模組工具且越權呼叫全部失敗(需要本機裝有兩個 CLI)。
- `runClientGameTest`：無頭啟動 Minecraft 客戶端跑整合測試(依功能分為 `Smoke`、`Rules`、`Session`、`Reflex`、`Melee`、`Ranged`、`Task`、`Item`、`Observe`、`NetherEnd`、`Dragon`、`ServerAndCreative`、`NaturalCombat`、`Report` 等測試檔)。
  - 只跑指定檔案或案例：`-PtestOnly=RulesGameTest,SessionGameTest`、`-PtestCase=pearl,brew`。
  - 加速：`-PtestTickRate=100` 讓遊戲每秒跑 100 個 tick(原版 20)，完整一輪從約 23 分鐘降到 5 分鐘上下；用法與限制見 [docs/DEV_RULES.md](docs/DEV_RULES.md) §4。
  - 驗證專用伺服器(`ServerAndCreativeGameTest`)需先同意 [Minecraft EULA](https://aka.ms/MinecraftEULA)：執行時加 `-Peula=true`，或在專案根目錄的 `local.properties`(不進版控)寫一行 `eula=true`。沒同意時這一組會跳過。
  - 戰鬥測試可指定難度，例如 `./gradlew runClientGameTest -PtestOnly=ReflexGameTest,MeleeGameTest -PtestDifficulty=hard -PtestCase=difficulty_safety,hard_hunt,mixed,group_geared,group_cover`。
