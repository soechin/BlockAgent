# BlockAgent 待辦與已知問題

> 只放還沒做的事：哪裡不對、要做什麼、怎樣算做完(寫法見 [DEV_RULES.md](DEV_RULES.md) §8)。玩法上的空缺記在 [GAMEPLAY.md](GAMEPLAY.md)。

---

## 順序

1. **測試成本**(先於重構：跑遊戲測試的時間是開發的主要成本)：依序 R120(遊戲驗證的耗時)、R122(畜欄卡門待重現、撿拾等待未單獨驗證)、R119(未驗證常數的依據)。R118(任務流程不進遊戲的測試)不排進順序，遇到遊戲裡難重現的時序問題時再擴充。
2. **架構重構**：R93(換掉 Baritone)。R94–R96、R100 各剩幾個小項，隨 R93 或在它之後處理。
3. **重構之後**：處理 R101 與戰鬥的缺口(R105–R107)，用 `bin/flaky-rate` 量修前修後的通過率。
4. **依需要挑**：R84、R102、R103、R109、R110。
5. **玩法缺口的候選**(內容在 [GAMEPLAY.md](GAMEPLAY.md))：營火烤食物(§3.4)、床等雙格家具進藍圖與擺放物品展示框(§3.6)、漏斗與發射器等功能性容器(§3.7)。

不做的事：讓 Minecraft 常駐並熱替換程式(啟動到第一個情境只要十幾秒，省不到什麼)、兩套尋路器在背景同時算路互相比對(路徑不同是常態，差異無法判讀)、先蓋通用的事件重播平台、再提高加速倍率。

---

## 測試成本

原則：

- 不進遊戲的測試能直接用原版類別與演算法(如 AABB、VoxelShape、Vec3)就直接用，避免複製原版行為。測試跑的是主程式的決策程式碼，只替換外部環境(時鐘、導航、伺服器回應、世界)；替身的行為要有依據(原版程式碼或記錄下來的時序)，每個主題至少留一個遊戲測試確認替身與遊戲一致。
- 偶發失敗先查對遊戲機制的理解有沒有錯([DEV_RULES.md](DEV_RULES.md) §2)，再考慮調等待時間、容錯距離或重試次數。

- [ ] **R118. 不進遊戲的任務流程測試只涵蓋一格田的鋤地與播種**
  - **位置** `src/test/java/blockagent/game/tasks`(`TaskHarness`、`FakeClient`)、`gather/FarmTaskFlowTest`、`FarmTask`
  - **現況**
    - 正式的 `FarmTask` 能不進遊戲從開工跑到結案：`FakeClient` 提供假的世界、玩家與右鍵點方塊的出口，出手、伺服器回送與預測結算的時機照原版。場地是一格搆得到的田，只有鋤地與放方塊。
    - 它的用途是重現遊戲裡要靠運氣才遇到的時序(回應晚到、被拒、不回應、被接管)，不會縮短遊戲測試的時間。走不走得過去、碰撞、推擠、導航這類問題它幫不上。
    - `FakeClient` 沒有的：走路、挖方塊、使用手上的物品(裝水、倒水)、實體與掉落物、環境屬性、鋤頭耐久、伺服器主動同步背包、`MultiPlayerGameModeMixin` 出手前的規矩檢查。每加一項都要先查原版的行為與通知時機，否則測試結果會誤導；裝水倒水與掉落物需要的原版內部狀態多，適合改成小介面由測試安排結果，不模擬水流與實體。
    - 讀程式看到、還沒重現的可能缺陷：`nextWell` 在倒過水之後看到洞裡有水就計入 `water_placed`，不管那格水有沒有被伺服器確認。要先有倒水的出口才能測。
    - 搶先播種(不等鋤地的回送)在 `FakeClient` 下種得下去、作物也記成自己的，重現不了 `tillConfirmed` 註解說的失敗(鋤地回送的舊空氣讓種子的待確認放置作廢)。原版對有預測的格子不立刻套用中途的更新，與註解的說法對不上；遊戲裡這個等待加上之後 `farm_fenced_field_through_gate` 才穩定，真正的機制還不知道(候選：`ServerGamePacketListenerImpl.forceSendPlayerSupportBlocks` 重送腳下的方塊，`FakeClient` 沒有)。
    - 測試記下的現有行為，是不是要的還沒決定：
      - 伺服器拒絕鋤地時，`tillConfirmed` 只看上方那格的回送，地面被結算回泥土要到播種前才發現，於是補鋤一次、試著播種，最後回報 `not_planted` 而不是 `untillable`。
      - 被接管期間別人在格子上種了同種作物，交還後這一格算進 `planted`(作物不記成自己的)。
      - `FarmTask` 沒有覆寫 `tidy`，取消或逾時時不撿拾、不出欄、不補挖到一半的水洞。
  - **待辦**
    1. 定下上面三個未定的行為，改成要的樣子並寫成測試。
    2. 查搶先播種在遊戲裡失敗的真正機制(在遊戲測試裡暫時拿掉等待、印出那一格收到的更新與 ack 的順序)，修正 `tillConfirmed` 的註解；機制確定後補進 `FakeClient`。
    3. 需要多格田時，讓 `FakeNav` 依測試指定的 tick 把玩家移到目標，不模擬移動。
    4. 倒水的出口(小介面，由測試安排伺服器接不接受)，測 `nextWell` 的可能缺陷。
  - **完成條件** 未定的行為與 `nextWell` 的可能缺陷都有結論並有測試；`tillConfirmed` 的註解與實際機制一致。

- [ ] **R119. 標「未驗證」的常數還沒有找依據**
  - **位置** `src/main` 中註解含「未驗證」的常數(26 處，`grep -rn "未驗證" src/main/java`)
  - **現況**
    - 已查過原版(javap 26.3)並把依據寫回註解的不再標「未驗證」：挖掘期限(`HarvestTask.BREAK_GIVE_UP_TICKS`、`MineTask.MAX_DIG_TICKS`)、引誘與拴繩的停等距離(`HerdPlan`)、繁殖的走近期限、釣魚收竿後的等待、掉落物的歸屬範圍與時間(`Loot`)、放置前的等待(`PlaceTask`)、`FillCommands` 與 `LightAreaTask` 的上限、撿掉落物的等待(`MineFinish`、`HarvestTask.SIDE_PICKUP_MAX_TICKS`)。
    - 量測後改了數值的一處：`UseEntityTask.COLLECT_TICKS` 從 60 改成 100 tick。`shear_collects_wool` 在 60 tick 時 38/40 通過，失敗都是羊毛掉在推不動的羊另一側、繞過去超過期限；改成 100 後 80/80。
    - 查到與原本註解不符的一處：挖掘期限的註解說留了餘裕給「跳著或泡在水裡挖」，但原版離地或頭在水裡各慢 5 倍，`BREAK_GIVE_UP_TICKS`(100 tick)與 `MAX_DIG_TICKS`(15 秒)都撐不到，遇到就會放棄。註解已改成實際涵蓋的範圍；期限要不要放寬、或開挖前先確認站在地上，還沒決定。
    - 畜欄門的期限(`PenDoor`、`PenGate`)量過實際用量並寫回註解：8 個穿門情境各 15 次，往前擠、擠開動物、關門重試、開門後的觀察都沒有一次到期或用到。開門前等動物離開的 5 秒經對照後拿掉了：等與不等各 160 次，通過 153 對 155、動物跑掉 5 對 3，而等的時候門口有動物的 47 次裡 32 次等滿期限；拿掉後 `livestock_breed_5x5` 的中位數從 289 tick 降到 158 tick。
    - 帶動物與畜牧的期限(`HerdTask`、`LivestockTask` 的走向動物、打一隻、撿掉落物、撿回拴繩)量過實際用量：9 個情境各 20 次，沒有一次到期，用量多在期限的六分之一以下；只有撿回拴繩(`HerdTask.COLLECT_MAX_TICKS`)最久用到期限的三分之二。這些都是在 5×5 的小圍欄量的，大圍欄沒有量。停下來等落後動物的期限(`HerdTask.WAIT_MAX_TICKS`)在這些情境裡沒有走到，仍未驗證。
    - 釣魚的四個期限(`FishTask`)量過：浮標 4 tick 落水、漁獲收竿後 9 tick 進背包(與原版初速推導的 10 tick 相符)，沒有一次到期，也沒有一次要走去撿。挖隧道直接走進下一格(`DigTunnelTask.DIRECT_ENTER_TICKS`)399 步最久 9 tick，從沒到期。
    - 沒有任何情境會走到的路徑，期限因此量不到、仍標「未驗證」：挖隧道走不進下一格後改交給導航的那一段(`NAV_ENTER_TICKS`、`LANDING_TICKS`)，以及帶動物時停下來等落後動物(`HerdTask.WAIT_MAX_TICKS`)。這兩條路徑本身也就沒有遊戲測試在驗；要先補會走到它們的場地(隧道前方有落差或障礙、動物被地形拖慢)。
    - 純粹的參數範圍、數量上限與回報長度(`PenScan.MAX_CELLS`、`PlantLayout`、`LightScan`、`SpawnLight`、`PlantTask`、`FarmTask` 的找水半徑與次數、`DepositTask`、`HerdTask` 的半徑與批次、`BlueprintPlacer`、`RemoveScaffold`)改標設計取捨並寫明代價；其中沒量過的地方照實註明(存 24 箱花多久、一批幾隻會堵住門口、帶多遠開始常跟丟、挑光源位置的評分成本)。
    - 查到與原本註解不符的第二處：`BarterPolicy.PER_INGOT_TICKS` 的註解說各段「湊成 15 秒」，實際加起來是 379 tick(約 19 秒)。註解已改成實際的算法；數值沒動，整件事的逾時在多個金錠都拖到期限時會比個別步驟先到。
    - `PenScan.MAX_DROP` = 3 對上原版：沒有攻擊目標的生物尋路時最多願意往下走 3 格(`Mob.getMaxFallDistance`)。
    - 剩下 26 處：
      - 還沒量或量不到的期限：`HerdTask` 的停等、卡門與換站位、`DigTunnelTask` 的導航後備與回填上限、`FarmTask` 的找視角與收尾、`ClearAreaTask`、`BarterTask`、`TradeTask`、`CrystalTask.SETTLE_TICKS`、`Confirm.LEASH_MOVED`、`LightAreaTask.LIGHT_SETTLE_MAX_TICKS`。
      - 距離與站位的餘裕：`HerdPlan.LURE_RESUME`、`NUDGE_MARGIN`、兩處 `RETARGET_DISTANCE`、`LivestockTask.SWEEP_MARGIN`、`CrystalTask.REACH_MARGIN`、`WriteSignTask` 的兩個餘裕、`FarmTask.SWEEP_MARGIN`。
      - 評分權重與門檻：`CrystalCover.STEP_COST`、`GatewayTask` 的出手位置排序、`Hazards.SMALL_FIRE_MAX`。
  - **待辦** 逐一分類並處理，每個常數的註解寫明屬於哪一類與依據([DEV_RULES.md](DEV_RULES.md) §9)：
    1. 原版有對應的規則：引用類別與方法，數值改成直接讀原版或與之一致。
    2. 能用幾何或物理推導：寫出公式，補邊界測試。
    3. 等待、逾時、重試的期限：先看能不能改成等一個可驗證的結果(確認成功、明確拒絕、世界變了)而不是等時間；不能的用不進遊戲的測試掃過各種延遲與順序，找出互相衝突或永遠用不上的。
    4. 取決於動物、戰況等實際互動：用 `bin/flaky-rate` 或 無圖形伺服器的 `PenExperiment`([DEV_RULES.md](DEV_RULES.md) §4)量，寫下量到的數字。
    5. 純粹的策略或顯示取捨：寫明目標與代價，改標「設計取捨」。

    下一批：站位的餘裕(對照導航實際停下的偏差，可以從既有情境量)，以及替沒測到的兩條路徑補場地。只換標籤不算處理。
  - **完成條件** `src/main` 沒有標「未驗證」的常數：每個不是有原版出處、公式或量測數字，就是標明為設計取捨。

- [ ] **R120. 遊戲驗證一輪要 5 到 12 分鐘，時間幾乎都在情境本體**
  - **位置** `bin/verify`、`runClientGameTest`、`TestKit`
  - **現況**
    - 下面的數字都是電腦同時在跑另一個 Minecraft 時量的，不是機器閒置時的上限。
    - 實測(10 倍速、1 個客戶端)：完整回歸 624 與 703 秒(後者含失敗重跑)；改到共用底層時跑全部題庫 292 到 323 秒。
    - 323 秒那一輪的組成：加速的 129 個情境 261 秒(本體 215、開世界 18、收尾 12、啟動 12)，原速的 2 個情境另開一次遊戲 38 秒，失敗重跑再開一次 18 秒，其餘是非遊戲檢查。遊戲每啟動一次約 10 到 14 秒。
    - 加速設的是每秒 200 tick，實際中位數只有 142 到 165；機器閒置時到不到得了 200 沒有量過。
    - 同時開多個客戶端(`bin/verify --clients N`，預設 1)實測同一份題庫：2 個時加速那一段 179 秒(1 個時 241 到 261 秒)，各自的 tick 速度 137 與 147；3 個時 222 秒，tick 速度掉到 71 到 90，偶發失敗從 1 個變成 4 個。在這種負載下 2 個有幫助、3 個沒有；機器閒置時 3 個以上的結果沒有量過。
    - 完整回歸用 2 個客戶端：整輪 587 秒(1 個時 624 與 703 秒)，加速那一段 475 秒。首次失敗 6 個(1 個時各 2 個)，重跑全部通過，其中 4 個不在 R101：`group_geared`(全副武裝卻決定脫身)、`breeze`(沒打死旋風人)、`mine_respects_friend_wall`(有回報 `PATH_BLOCKED`，但不是尋路判定到不了，而是脫困反射失敗 3 次後打斷；當時測試還要求訊息含 `unreachable`，這個要求已移到 R93)、`nether_bed_refused`(客戶端沒載入地獄的床)。`breeze` 與 `mine_respects_friend_wall` 在只開 1 個客戶端的舊記錄裡也失敗過。三輪的程式版本與機器負載不同，還不能說同時跑會讓失敗變多。這一輪兩個客戶端分到的本體時間是 374 與 334 秒(依名稱雜湊分配)。
    - 分片後每個客戶端仍會把每個類別的世界都開一次，即使那個類別沒有分到情境；2 個客戶端時本體以外的時間各約 45 到 55 秒。
    - 本體最久的情境(`realistic_end_island` 約 46 秒、`forest_geared_ambush` 與 `end_dragon_fight` 各約 15 秒)沒有檢查過時間花在哪裡。
  - **待辦**
    1. 分片時沒有分到情境的類別不開世界；依歷史耗時而不是名稱雜湊分配，讓各客戶端的時間接近。
    2. 原速的情境與失敗重跑不要各自再啟動一次遊戲(例如同一次執行裡先加速、再降速跑那幾個)。
    3. 機器閒置時量一次 1、2、3 個客戶端的 tick 速度與總時間；閒置時仍到不了 200 再查原因(伺服器執行緒、客戶端繪圖、還是測試執行緒的等待)。
    4. 本體耗時前十名的情境逐一看時間花在哪，能縮短而不削弱驗證的就改。
    5. `group_geared`、`breeze`、`nether_bed_refused` 三個新的偶發重複跑量通過率，確定是偶發再記進 R101。
  - **完成條件** 改到共用底層時的一輪驗證在 3 分鐘內；`--clients 2` 的結果與 1 個客戶端一致；耗時前十名的情境都看過。

- [ ] **R122. `livestock` 偶爾卡在門格走不出畜欄，原因不明；撿收成的等待沒有單獨驗證**
  - **位置** `PenDoor.toFarSide` 與 `cannotPass`、`UseBlock.serverConfirmed`、`HarvestTask.BREAK_PICKUP_TICKS`、`TaskGameTest/livestock_shear_5x5`
  - **現況**
    - `livestock_shear_5x5` 在 10 倍速下偶爾(49 次裡 2 次，之後 120 次沒有再出現)在出欄時以 `PATH_BLOCKED`、`phase=exit`、「cannot walk out of the pen through the gate」結束，人停在門那一格，門開著(門沒關是後果，R109)。位置與訊息符合 `PenDoor.toFarSide` 裡「身體已在門格、自己按前進鍵往前擠」那一段滿 `DOORWAY_MAX_TICKS` 仍沒過去。`LivestockTask` 的出欄與種田共用 `PenDoor.cross`，不缺門格的處理。
    - 原因沒有證據。兩個假設：被門格裡的動物擋住；身體偏一邊、肩膀頂在門旁的柵欄上(開著的柵欄門沒有碰撞，兩旁的柵欄有，javap 26.3 `FenceGateBlock.getCollisionShape`)。試過「還沒過門中線且身體超出開口時先對準門心」的走法，60 次對 60 次看不出差別，沒有採用。
    - 過不了門時行動記錄會多一筆 `gate_blocked`(卡在 `approach` 或 `push`、人的位置、門格裡的動物數)，`livestock_shear_5x5` 失敗時測試會印出當次的行動記錄。
    - `HarvestTask.BREAK_PICKUP_TICKS` 從 20 加到 40 tick 是與補鋤、出門的修正一起測的，分不出小麥沒撿齊是哪一項解決的。
  - **待辦**
    1. 不主動追卡門：下次出現時看 `gate_blocked` 那一筆，`animals_in_gate` 大於 0 就是被動物擋住(併入 R84 的處理)，等於 0 且位置貼著門格邊緣就是卡柵欄(改走法並補不進遊戲的測試)。
    2. `BREAK_PICKUP_TICKS` 改回 20 重複跑 `farm_fenced_field_through_gate` 20 次，確認沒撿齊是否重現；需要 40 就寫下量到的數字，不需要就改回。
  - **完成條件** 卡門的原因有 `gate_blocked` 的紀錄佐證並已處理，或連續三次完整回歸都沒有出現後刪除該項；`BREAK_PICKUP_TICKS` 的註解有單獨量測的數字。

---

## 架構重構

進度以 `LayeringTest` 與 `LegacyPrimitivesTest` 的基準檔衡量([DEV_RULES.md](DEV_RULES.md) §4)。重構期間：

- **對外契約不變**：`tools-snapshot.json`、`prompts/`、事件、錯誤碼、反射名稱，以及 [SPEC.md](SPEC.md) 的安全紅線與共用數值都不動。
- **要改內部決策時先寫情境**：先把「這個局面下應該做什麼」整理成情境表並經確認，再照情境表實作，以情境單元測試、底線遊戲測試與基準對照驗收。
- **新功能只加在已搬完的領域**；途中發現的缺陷另開條目，不混進重構提交。
- **不再加深 Baritone**：R93 完成前不新增 Baritone Mixin；鐵門通行(`MovementMixin`、`MovementTraverseMixin`、`IronDoorSupport`)原樣保留到 R93 一併刪除。

- [ ] **R93. 以自寫尋路器換掉 Baritone**
  - **位置** `game/nav/baritone`、7 個 Baritone Mixin、`IronDoorSupport`、`build.gradle` 的 Baritone 相依、`README.md` 安裝步驟、[SPEC.md](SPEC.md) §1
  - **現況** Baritone 僅用於點對點尋路移動，但修尋路問題時常得反編譯它、推測內部行為；另以 7 個 Mixin 掛在它的內部類別上，其中鐵門通行等於外掛一種新的移動方式。它照真實時間算路，結果隨機器快慢與測試加速倍率改變。
  - **原則** 不 fork Baritone(LGPL-3.0)；自寫採 clean-room 從頭實作，不複製或對照改寫 Baritone 原始碼。行為規格來自原版機制([DEV_RULES.md](DEV_RULES.md) §2 的 `javap`)與導航驗收題庫(`NavAcceptance`)。
  - **待辦**
    1. `core` 純邏輯尋路：以方塊格快照介面為輸入的 A*，移動方式含平走、斜走、上一格、下一格、墜落、墊高、往下挖、游泳、梯子與藤蔓、門與柵欄門、有開關的鐵門；挖與放的成本、禁區與危險成本全部來自 `PathPolicy`，方塊特性來自知識表。以合成地形做單元測試。
    2. 算路的預算數展開的節點，不數毫秒，讓同一個局面在快慢不同的機器與加速的測試裡算出同一條路；鄰居的展開順序與同分節點的先後固定，不依賴集合的迭代順序。
    3. 算不出路時分清原因並回報：確定沒有路、預算用完、碰到未載入的區塊、缺墊腳材料、路徑因世界變動失效、照著走卻走不過去；另留展開的節點數、各種被拒原因的次數與離目標最近的位置供除錯。任務自己的失敗原因仍由任務回報(R103)。 驗收情境：`mine_respects_friend_wall`(唯一的礦被別人的牆整個包住)要在預算內由尋路自己判定沒有路；現在的 Baritone 有時判定不出來，卡住後由脫困反射失敗 3 次才以 `PATH_BLOCKED` 結束，測試把這個差別印成 `[nav] mine_respects_friend_wall decided_by=pathfinder|reflex`，換掉後要求一律是 `pathfinder`。
    4. 世界快照提供不可變的區塊資料供尋路執行緒讀取(同時是方塊的共用查詢入口)，規矩的判斷(`RuleGuard.canPathBreak` 現在在尋路執行緒上讀 `Minecraft.getInstance().level`)也改讀快照；路徑分段計算，走進未載入區塊前重算。
    5. 執行端透過 `Body`、`Hands` 行動，挖與放使用帶結果的動作；偏離路徑或前方變動時重算。
    6. 開發用設定切換兩個實作，以導航驗收題庫、相關遊戲測試與戰鬥標準題庫並排對照結果(到了沒、耗時、受傷、挖與墊的方塊數、卡住次數；違反保護規矩必須為零)。
    7. 對照通過後刪除 Baritone 相依、7 個 Mixin、轉接套件與啟動時的類別檢查，更新 `README.md` 與 [SPEC.md](SPEC.md) §1。
  - **完成條件** 專案不再引用 `baritone.*`；安裝只需本模組與 Fabric API。

- [ ] **R94. 剩下的種類判斷收進知識表**
  - **位置** `LegacyPrimitivesTest` 的怪、方塊、物品「種類特判」
  - **待辦** 處理完一列就刪掉。

    | 在判斷什麼 | 在哪裡 | 去處 |
    |---|---|---|
    | 書、桶、打火石等一處一用的道具 | 各任務與工具 | 物品知識表 |
    | 不死圖騰、牛奶 | `TotemRefill`、`Hands` 挑副手、`CombatSensing`、`SurvivalScan` | 成為物品知識的一類後改查表 |
    | 門框與傳送門方塊還在不在 | 三個傳送門任務 | 改問 `PortalScan` |
    | 講台、堆肥桶、拉桿 | 工具 | 隨 R95 |
    | 鐵門 | `IronDoorSupport` | 隨 R93 刪除 |
    | 腳下或釣點是不是水 | 任務 | R93 的方塊查詢入口 |
    | 對怪的 `instanceof` | `Combat`、`CombatSensing` 等 | 多數是讀當下狀態或戰術分支；逐一分出種類固定的特性收進 `MobTable` |

  - **完成條件** 剩餘的種類判斷都在知識表或它的轉接點。

- [ ] **R95. 工具的出手改用帶結果的動作**
  - **位置** `ActionTools`、`EntityTools` 的 `place_block`、`use_block`、`use_item`；`Moves` 的對方塊出手(`useOn`、打滅腳邊的火)
  - **現況** 這些工具直接呼叫 `gameMode` 送出，再各自等伺服器、各自判斷成敗(`place_block` 自己等 `confirmPlacement`)；工具沒有每 tick 驅動動作的地方。
  - **待辦** 給工具一個每 tick 驅動動作的地方，改用 `PlaceBlock`、`UseBlock`、`UseItem`。
  - **完成條件** `OwnershipTracker.confirmPlacement` 的呼叫端只剩 `PlaceBlock`；`LegacyPrimitivesTest` 的「直接出手」只剩讀遊戲模式、創造模式拿物品與容器輸入。

- [ ] **R96. 身體控制的收尾**
  - **位置** `game/act/Moves`、`game/act/Body`、`Reflexes.Kind`、各任務的走路段
  - **待辦**
    1. 視角併入 `Body`，拿掉 `Moves.beforeAim` 這個靜態鉤子(`game/act` 與 `game/nav` 同層不能互相引用，轉頭前要停下導航只能靠它)。約 65 個呼叫端有三分之一是只拿得到 `mc` 的靜態方法，要先讓那些類別由建構子拿到自己需要的東西(R100)。
    2. 實際並行的只有邊走邊吃：只有進食收窄成只拿手，只有 `goto` 的走路段宣告空著手走路。其餘任務空著手走路的段落逐一宣告通道，其餘反射逐一收窄(防摔只要視角與手、躲爆炸不用手)；各自確認那一段真的用不到那個通道再宣告。
    3. 「直接換物品」剩兩處：`CombatArchery` 射完弩後切走快捷列格、`Inv.unequip` 卸下副手。
  - **完成條件** `Moves` 拆完；「直接換物品」歸零。

- [ ] **R100. 收尾**
  - **位置** `game/step/Kit`、`game/tools/ToolHost`、`ToolDef`、`core/combat/Approach`、`Combat.Now`
  - **待辦**
    1. `Kit`(約 20 個底座)與 `ToolHost` 是整組給出去的；視情況拆小，讓各類別只拿自己需要的。
    2. 工具的參數解析、事前檢查與建立任務寫在同一個 lambda，參數沒有解析後的記錄。等有要單獨測參數解析或共用解析結果的使用者再做；`tools-snapshot.json` 逐字不變。
    3. `Combat.Now` 的來襲、站位、盾向與換目標仍記在可變欄位，因為它們接在 `reach` 的記帳之後，順序一動行為就變；各自收成算好就不變的結果，動到記帳順序時以戰鬥標準題庫對照。
    4. `Approach` 的 6 個函式是只有一個呼叫端、把一長串布林值相與的條件(參數最多 9 個)；視情況改成讀一份處境(同 `Tactics.Situation`)。
  - **完成條件** `layering-baseline.json` 為空；`legacy-primitives.json` 全部歸零或只剩底座內部；`ToolsSnapshotTest` 通過且快照檔無差異。

---

## 測試穩定度

- [ ] **R101. 時過時不過的遊戲測試情境**
  - **現況** 下列情境在沒有改動時也會偶爾失敗，多數是戰況本身的變異。加速下固定失敗的情境另列在 [DEV_RULES.md](DEV_RULES.md) §4。通過率用 `bin/flaky-rate <情境> --repeat 10` 量。`bin/verify` 讀這張表：失敗的情境重跑通過，而且首次的失敗訊息含有該列最後一欄的任一段文字，才算已知的偶發；同一個情境出現表裡沒有的失敗訊息算新的偶發。新增一列時從失敗訊息抄一段固定的文字(斷言的說明)填進最後一欄。

    | 情境 | 失敗時的症狀 | 線索與待辦 | 失敗訊息(判定已知偶發時比對) |
    |---|---|---|---|
    | `MobCombatGameTest/mixed_nether` | 舉盾時仍被烈焰使者的火球點燃；被著火的殭屍打到而著火；剩一隻沒處理就收手 | 三種各自是戰術缺口還是可接受的變異；可接受的改成統計式斷言(重複數次、要求通過率) | `混戰不應著火` `混戰應活下來並打死全部` |
    | `MobCombatGameTest/evoker_pursuit` | 沒打死喚魔者：惱鬼一出現就轉去防守(`guard_pursuer`、`wait_for_flyer`)，打到本體的時間拖得很長；或打一陣子後判定打不贏而脫身。另有整場沒打到本體、原因不明的一種 | 惱鬼纏身時要不要仍優先壓本體；脫身後放著會持續召喚的怪怎麼處理；沒交手的那種等測試印出的診斷(喚魔者的位置、目標、視線與行動記錄) | `喚魔者交手應每場都打到本體` |
    | `RangedGameTest/bow_kite_lava`、`bow_kite` | 殭屍全程沒靠近，沒有機會邊退邊射 | 查殭屍為什麼不追 | `被殭屍追時應邊拉弓邊退` |
    | `DragonGameTest/realistic_end_island` | 收尾時被龍拍飛摔死；走到射無籠水晶的位置時站進龍息，`shoot` 一開始就被躲龍息反射打斷，測試不會重射；墊高到籠柱頂試了 3 次都沒上去(未查) | 收尾時離龍的距離與落點。用 `-PtestRepeat` 重複時第二次起無籠水晶已被射掉而失敗，不算缺陷 | `應用弓射爆無籠終界水晶` `reflex=breath_avoid` `應墊高到籠柱頂` |
    | `DragonGameTest/enderman` | 低血開局先進食，60 秒內沒打死 | 失敗時印出終界使者的位置與交手記錄 | `秒內應打死惹毛的終界使者` |
    | `DragonGameTest/gateway_trip` | 用 `-PtestRepeat` 在同一個世界重跑時，第二次起要墊高到門下的站位卻原地卡住，被脫困反射(`stuck_10s`、`unstuck_failed=3`)打斷 | Baritone 的走位，隨 R93 | `應穿過主島的門到外圍島` |
    | `DragonGameTest/melee_crystal_on_pillar` | 放好掩體後停在出手階段，60 秒內沒打掉水晶 | 未查 | `應放掩體後近戰打掉水晶` |
    | `MobCombatGameTest/ghast_no_bow` | 30 秒內沒有進入自衛 | 失敗時印出地獄幽靈的目標與距離 | `沒弓被地獄幽靈攻擊時應舉盾` |
    | `MobCombatGameTest/piglin` | 弩手豬布林走到 7.3 格才觸發自衛(應在 8 格外) | 未查 | `遠程豬布林弩手應在近戰範圍` |
    | `MeleeGameTest/flank_melee` | 打完骷髏與殭屍後，被背後著火的殭屍打到而著火 | 查是哪一下沒擋到 | `背後著火的殭屍不應打到自己` |
    | `RangedGameTest/bow_button` | 箭落在預期的那一格，按鈕卻沒被觸發 | 查是箭擦過按鈕的碰撞箱，還是測試看按鈕狀態的時機 | `按鈕應被箭按下` |
    | `ItemGameTest/smithing_trim` | 重複紋飾被拒後材料沒算回背包(多組一起跑時) | 未查 | `失敗時東西應收回背包` |
    | `MobCombatGameTest/ravager` | 40 秒內沒打死劫毀獸(完整回歸裡 1 次，重跑通過) | 未查 | `秒內應打死劫毀獸` |
    | `TaskGameTest/herd_lead_into_pen` | 牛沒進圍欄(約 1/20)：`lost=stuck_outside`、`stopped=out_of_leads`，出門時牛已在門外 | 未查：牛是在帶進欄的途中就沒跟進門，還是等 `settle` 時從開著的門走出去 | `應把牛牽進圍欄` |
    | `TaskGameTest/livestock_shear_5x5`、`livestock_breed_5x5`、`livestock_cull_keeps_breeders` | 有動物跑掉(`escaped=1`)；剪下的羊毛落在柵欄頂上而回報 `drops_left=`(約 1/40，例 `10,-59,1`) | 跑掉的見 R84；落在柵欄頂上的羊毛從欄內撿不撿得到未查，撿不到的話讓測試接受這種 `drops_left` | `不該有羊跑掉` `不該有牛跑出去` `留 2 頭成年牛與小牛` |
    | `TaskGameTest/livestock_breed_5x5` | 任務結束後測試等不到欄裡出現小牛(10 倍速，兩天內 5 次，重跑通過) | 未查：是沒餵到兩頭、還是餵了但兩頭走不到一起 | `配對後圍欄裡應生出小牛` |

  - **完成條件** 完整的 `./gradlew runClientGameTest` 在沒有改動時連續數輪全數通過。

- [ ] **R105. 戰鬥標準題庫的地獄情境常被豬布林蠻兵打死，單跑一次的對照沒有鑑別力**
  - **位置** `NaturalCombatGameTest/nether_mixed_ambush`(`-PtestSeed=standard`)、`bin/compare-combat-benchmark`、`Combat` 對豬布林蠻兵與凋零骷髏的近戰
  - **現況**
    - 同一個種子大約三到四場死一場，死法相同：開打後 4–6 秒內，轉去打先到的凋零骷髏時，蠻兵從盾擋不到的方向補上；蠻兵跑得比人快，判定跑不掉，不會撤退。
    - 連跑 6 場的死亡數在 1–3 之間擺動，要 18 場以上才看得出兩個版本的差別。
    - 題庫預設每個情境只跑一次，死掉的場次仍記成通過(只記數字)。龍戰不能重複：第二次起主島上已經沒有龍，情境直接失敗。
  - **待辦**
    1. 標準題庫預設就重複數次(森林各種子的變異還沒量過，先量再定次數)；龍戰先改成每次重新生成龍。
    2. 兩隻近戰怪從不同方向到時先退到兩隻都在盾前的位置，或先處理打得最痛的那隻：先在 `TargetingTest`、`ShieldFacingTest` 補成情境再改規則(底線：滿血滿裝不該在 6 秒內被打死)。
  - **完成條件** 這個情境重複 20 次不死；題庫對照以多次的統計為準。

- [ ] **R106. 戰鬥估算用的三個怪物數值不準**
  - **位置** `core/entity/MobTable` 的 `shieldBlocks`、`rangedShieldable`，`CombatSensing.rangedPressure`，`Inv.weaponStats`
  - **現況**
    - `MobTable` 有兩個意思相近但名單不同的欄位：`shieldBlocks`(舉盾判斷用)與 `rangedShieldable`(估停手線用)，差在伏守者與地獄幽靈。
    - 估射手壓力時所有骷髏類都當成每 40 tick 一箭(困難 20)；沼骸與旱骸實際是 70 tick(困難 50，`getAttackInterval`)，壓力被高估。射擊間隔還不是 `MobTable` 的欄位。
    - 估自己的近戰傷害時沒有算身上的虛弱效果(攻擊 −4；旱骸的箭給 600 tick)：虛弱時空手與木劍打不出傷害、石劍 1、鐵劍 2，勝算與停手線仍照原本的傷害算。
  - **待辦** 三項都會改變行為：先各補成 `PostureTest`、`TargetingTest` 的情境再改；兩個盾欄位併成一個，射擊間隔進 `MobTable`，武器傷害扣掉虛弱。
  - **完成條件** 三個數值各有一個出處，對應的情境測試通過，戰鬥標準題庫不低於基準。

- [ ] **R107. 龍停在噴泉上時，龍息擋在人和近戰站位中間**
  - **位置** `DragonFight.perched`、`DragonFight.meleeSpot`、`DragonFight.step`、`DragonFight.Now.can` 的 `HANDLE_HAZARD`、`Hazards.predictedFlame`、`DragonGameTest/perch_podium`、`NaturalCombatGameTest/end_dragon_fight`
  - **現況**
    - 原版(26.3 `javap`)：停著時一輪是掃視 25 tick(會轉向玩家)、吼叫 40 tick、噴火 200 tick(第 10 tick 龍息落地，雲再等 20 tick 才生效)，噴滿 4 次起飛。停著時箭無效，頭和脖子都吃全額近戰傷害，累計超過 50 點也起飛。龍息落在頭前 2.5 格、半徑 5，頭在龍身中心前 6.5 格，所以龍身中心 4 格內永遠噴不到。
    - 噴泉凹槽(柱腳，比柱頂低 4 格)在那 4 格內，而且咬不到、也在翅膀範圍下面，龍面向自己時伸手打得到脖子。現在的站位只在頭的周圍找(往下 3 格，凹槽不在範圍內)。
    - 吼叫一開始，預測的噴火範圍罩住站位，`HANDLE_HAZARD` 把人往外帶。之後龍息擋在人和龍之間，`step` 一步一步挑方向繞不過去，停在雲外等約 12 秒；雲散後龍轉向人的新位置，走過去砍 2–5 下又到下一次吼叫。有的場次整段停棲一下都沒砍到，或踩進龍息被 `breath_avoid` 拉出來。
    - `step` 不會跳：走進凹槽後爬不上一格高的邊。
    - 標準題庫的龍戰(龍從 60 HP 開始、120 秒上限)因此取決於降落前射中幾箭；逾時的場次都是停棲時砍不到。
    - `perch_podium`(只在 `-PtestCase` 點名時跑)重現這個場地；人碰巧走進凹槽時會通過。
  - **待辦**
    1. 停棲時站位先找柱腳的安全區(龍身中心水平 2.5 格內：4 格減挑落腳點的 1.5 格)，往下找到 4 格；排除終界傳送門方塊(龍重生的場次，凹槽裡是啟動的出口門)。
    2. 預測的噴火還沒落下、來得及衝進站位時直接穿過去，不當成現在的危險；來不及或雲已落下時挑雲外一圈上的繞行點走過去，不停在雲外等。
    3. `step` 遇到一格高的台階會跳。
  - **完成條件** `perch_podium` 重複 10 次都通過並改成每輪都跑；題庫的龍戰連 10 場都在 120 秒內打死。

---

## 已知缺陷

- [ ] **R84. 畜欄進出門時貼在門邊的牲畜偶爾溜出欄**
  - **位置** `PenDoor.clearDoorway`、`PenDoor.close`、`PenGate`、`TaskGameTest/livestock_cull_keeps_breeders`
  - **現況** 出門前 `PenDoor` 會把門口(`HerdPlan.DOORWAY_RADIUS` 內)的欄內動物擠開，最多 3 次，門開著就先從裡面關上；人過門後站好就關門。開門前不等門口的牲畜走開：等 5 秒與不等各跑 4 個 `livestock_*` 情境 160 次，`escaped=1` 是 5 次對 3 次，沒有差別。10 倍速下 5 個 `livestock_*` 情境 250 次裡仍有 4 次回報 `escaped=1`，看到的兩種：進欄時人從外面開門走進來，欄內的牛走進門那一格再出去(人在欄外擠不到牠)；出欄時羊在門旁的角落，另一側是柵欄，沒有擠開牠的走法，門一開牠就走進門格。關上時身體已碰到門板的牲畜擋不住(程式註解引 `VoxelShape.collideX`，未再核對)。
  - **待辦** 關門後發現開工時在欄內的牲畜到了門外，就把牠帶回欄裡(進欄、出欄兩種都接得住)。
  - **完成條件** `livestock_cull_keeps_breeders` 重複 25 次都通過。

- [ ] **R102. 挖自己的方塊被伺服器退回後，那一格不再算自己的**
  - **位置** `MultiPlayerGameModeMixin.blockagent$destroyReturn`、`OwnershipTracker.onSelfBroke`
  - **現況** 客戶端預測挖掉方塊的當下就從帳本移除所有權；伺服器沒收這一下(例如當時離太遠)把方塊退回來時，所有權沒有還原，之後守門員把它當成別人的。寫 `harvest_resumes_after_takeover` 時觀察到：剛送出挖掘就把人傳走，那株地獄疙瘩被退回後變成 `someone else's`，收割略過它。
  - **待辦** 伺服器回報那一格仍是原本的方塊時還原所有權(或等伺服器確認挖掉才移除)。

- [ ] **R103. `mine` 找目標與收尾的小缺口**
  - **位置** `MineTask.pickNextLocalTarget`、`MineTask.exhausted`、`MineFinish.nextGroundDrop`
  - **現況**
    - 目標的範圍以開工位置為準，掃描卻以人現在的位置為中心：被反射帶離超過 `radius` 後交還，範圍內明明還有目標，卻回報 `NOT_FOUND`。
    - 掉落物不在地面上時(例如浮在水面)一律當成「還在半空」，收尾只等它落地、不會走過去撿，等滿 15 秒就結束(讀程式碼得知，還沒有情境測試)。
    - 任務失敗或逾時不拆鷹架，只記給下一個建造任務。
    - 走不到、挖不掉、沒有站位三種原因最後都回報成「unreachable for Baritone」，訊息不反映真正原因。
  - **待辦** 掃描改以開工位置為中心(或兩者都掃)；浮在水面的掉落物照常去撿；決定失敗時要不要拆鷹架；走不到、沒有站位、挖不掉各自回報(後兩種是任務自己的原因，換掉 Baritone 也不會自動分開)。

- [ ] **R109. 趕牲畜與畜欄作業中途結束時不收尾，部分結果的回報不準**
  - **位置** `HerdTask`、`LivestockTask`、`PenDoor`
  - **現況**
    - 兩個任務被取消、逾時或中途失敗時都不收尾：門可能開著、栓繩可能還牽著、人可能留在欄內(兩個任務都沒有覆寫 `tidy` 與 `beforeTimeout`)。
    - `herd` 的門關不上時只記在 `stuckGates`，結果完全不提；`livestock` 有 `gate_open=true`。
    - `herd` 走不出圍欄時整個任務以 `PATH_BLOCKED` 失敗，即使已經帶進去一些。
    - `livestock` 一隻都沒做成時一律回 `PATH_BLOCKED`，即使原因是食物或剪刀用完。
    - 下列行為只有程式、沒有遊戲測試：開工前的各種拒絕(`herd` 全部、`livestock` 的宰殺與剪毛)、動物跟丟時的 `lost=`、提前停下的 `stopped=`(只測了 `lead_conflict`)、單隻做不成的 `skipped=`(只測了 `not_ready`)、掉落物彈到欄外的 `drops_left=`、開工時人已在欄內。施工與採礦的同類項目：清場失敗的 `not_cleared=`、裝不上門的 `doors_failed=`、拆不掉的 `scaffold_left=`、連續 20 秒沒進展、逾時前延長拆鷹架、工具中途壞掉、連續走不到的 `trapped`。
  - **待辦** 實玩遇到時再決定：中途結束要不要關門解繩、`herd` 要不要回報門沒關上、部分成功時該算成功還是失敗、一隻都沒做成時改回報真正原因。沒有測試的行為在出問題時補情境，並視重要性加進 `TaskAcceptance`。

- [ ] **R110. `barter` 走不到豬布林時回報成牠離開了**
  - **位置** `BarterTask.nextGold` 的 `WalkToEntity` 失敗分支、`BarterTask.conclude`
  - **現況** 走近豬布林的那一步失敗(算不出路、走不過去)時一律記成 `GONE`，一個都沒給成就回 `NOT_FOUND` 和「the piglin left or is out of range」，AI 會以為要換一隻，而不是去清路。寫 `barter_piglin` 時觀察到：房間剛挖好、客戶端還沒同步時，尋路照舊地形算不出路，豬布林明明在 7 格外。
  - **待辦** 走不到另記一個停下原因(例如 `unreachable`)，回 `PATH_BLOCKED` 並提示清路或走近。
