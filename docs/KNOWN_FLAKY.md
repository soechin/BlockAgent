# 已知的偶發失敗

這張表記每種失敗的原因、頻率與下一步，用來判斷這一次是不是同一個原因、有沒有退步。列在表裡不免除審查：每次失敗(重跑通過的也算)都照 [DEV_RULES.md §4](DEV_RULES.md) 的審查表看過這一次的證據再歸類，原因相同才沿用這裡的分析。這項行為是不是一定要成功由驗收等級決定，不由這張表決定。

`bin/verify` 依首欄的情境名稱與末欄的訊息片段，在待審清單標出「表裡有同訊息」；這只是提示，不影響結束碼。每個名稱和片段各用一對反引號標示。「最後失敗」由 `bin/verify` 在該列的情境失敗或必審斷言不成立、且訊息含有該列末欄的片段時，自動填上當天日期(不論重跑是否通過)，同一個情境的另一種症狀不會改到這一列。

「症狀」裡的「12-16 連跑 通過/次數」是那天用 `bin/flaky-rate` 在 10 倍速下單獨連跑的結果。必審斷言的長期成功率不記在這裡，用 `bin/flaky-rate --history` 看。單獨連跑 50 次全過的情境已移出這張表。

| 情境 | 症狀 | 下一步 | 最後失敗 | 失敗訊息特徵 |
|---|---|---|---|---|
| `MobCombatGameTest/mixed_nether` | 混戰著火或未清場(12-16 連跑 8/10：著火、沒清場各 1 次)。12-17 完整回歸那次是舉著盾仍被小火球點著(`last_damage=fireball using=true`，烈焰使者 10 格外)，和 `blaze_burst` 相近 | 分辨戰術缺口與可接受變異，後者改驗通過率；盾擋不住小火球的部分和 `blaze_burst` 一起查 | 2026-12-20 | `混戰不應著火` `混戰 90 秒內應打死全部` `混戰應活下來` |
| `MobCombatGameTest/evoker_pursuit` | 遭惱鬼牽制、脫身或未打到喚魔者(12-16 連跑 5/10，都是 `hits=` 少於場數；12-17 完整回歸 1 次 `hits=2 survived=3`、重跑通過) | 查目標、視線與行動記錄，決定何時優先攻擊本體 | 2026-12-20 | `喚魔者交手應每場都打到本體` `喚魔者交手應全部存活` |
| `MeleeGameTest/ring_geared` | 全副武裝被遠程包圍，60 秒內沒打完或甩掉整群(12-18 完整回歸 1 次：剩 3 隻骷髏，`result=preempted_by_retreat`、之後兩場 `disengaged`，重跑通過) | 連跑量通過率；再失敗時看撤退搶走戰鬥後為什麼沒回頭清掉骷髏 | 2026-12-18 | `全副武裝被遠程包圍` |
| `MobCombatGameTest/breeze` | 沒打死旋風人(12-18 完整回歸 1 次，重跑通過) | 連跑量通過率；再失敗時看旋風人跳開與風彈期間的追擊紀錄 | 2026-12-18 | `應打死旋風人` |
| `RangedGameTest/bow_kite_lava`、`bow_kite` | 沒有邊拉弓邊退或兩箭之間換位。較早的失敗是殭屍不追、無從驗證；12-16 連跑 `bow_kite_lava` 9/10(失敗那次殭屍有追、也打死了)、`bow_kite` 49/50 | 殭屍不追時查追蹤條件；殭屍有追時查失敗那次的走位紀錄 | 2026-12-20 | `被殭屍追時應邊拉弓邊退` |
| `DragonGameTest/realistic_end_island` | 摔落、龍息打斷射擊或登柱失敗。登柱：墊高途中龍息落在身上，躲龍息的反射在墊腳柱上沒有落腳處而被推下柱子(R170)，柱腳的龍息還沒散時重算用完 15000 個節點；重試已改成等附近龍息散了再算。走進終界出口門：伺服器落後時，打龍任務等出口門亮起來的 300 個客戶端 tick 先用完，把主島中心當出口門回報，客戶端到 `portal` 時還沒有出口門方塊(12-17 完整回歸的動作紀錄證實：`exit_source=center_fallback portal_wait_ticks=300`，同一份 log 20 次 `Can't keep up`、最多落後 2360 tick)。打龍時被終界龍打死(12-17 完整回歸 1 次，`dragon_hp=40 crystals_left=0`，水晶已全清)。從柱頂回主島中央時掉出世界(12-18 完整回歸 1 次：射完水晶後伺服器記到「standing on air」，接著 `fell out of the world`，重跑通過) | 登柱再失敗時看重試有沒有等到龍息散(`waited for dragon breath, faded=`)。出口門：決定打龍任務改成等龍被移除，或等客戶端看到出口門再結案。同世界重跑須排除水晶已被摧毀的影響。被龍打死時看打龍任務最後幾秒的走位與龍的衝撞或啃咬。掉出世界時看下柱與回主島那段的導航紀錄，是腳下方塊被打掉還是走出柱頂 | 2026-12-20 | `應用弓射爆無籠終界水晶` `應墊高到籠柱頂` `墊高到籠柱頂應存活` `應能墊高並拆掉水晶鐵欄杆` `走進原版終界出口門應啟動` `終界主島龍戰應打倒終界龍` `終界主島龍戰應存活` `打龍任務 6 分鐘內應結案` `從柱頂回主島中央應存活` |
| `DragonGameTest/enderman` | 低血開局進食後超時(12-16 連跑 49/50) | 記錄終界使者位置與交手過程 | 2026-12-16 | `秒內應打死惹毛的終界使者` |
| `NetherEndGameTest/barter_piglin` | 第二次交易時豬布林 20 tick 內沒收下金錠(原速 5 次 1 次，`given=0/2`「the piglin did not take the gold」)，情境等不到回禮可鎖(12-16 連跑 8/10，同樣 `task=none`)。另一種：傳送到地獄後 5 秒內客戶端沒看到伺服器剛挖好的小房間(12-16 完整回歸 1 次、重跑通過) | 失敗時印出豬布林的副手、記憶(`ADMIRING_DISABLED`、`ADMIRING_ITEM`)與上一輪的回禮去向，對照原版 `PiglinAi.mobInteract` 的收下條件 | 2026-12-18 | `應在原版回禮的撿取延遲中鎖住回禮` `客戶端沒看到地獄的小房間` |
| `MobCombatGameTest/piglin` | 弩手逼近 8 格內才觸發自衛(12-16 連跑 9/10) | 查觸發距離 | 2026-12-18 | `遠程豬布林弩手應在近戰範圍` |
| `MeleeGameTest/flank_melee` | 背後著火的殭屍點燃玩家(12-16 連跑 8/10) | 查漏擋哪一擊 | 2026-12-20 | `背後著火的殭屍不應打到自己` |
| `MobCombatGameTest/blaze_burst` | 打死烈焰使者卻著過火(12-17 完整回歸 1 次、重跑通過；12-17 連跑 49/50)。連跑失敗那次火是小火球打中點的：第一次著火時伺服器 `last_damage=fireball/small_fireball`、`server_fire_ticks=93`，客戶端 `blocking=true`，身邊沒有火方塊，烈焰使者在 7.1 格外的高處(`back_off_high_blaze`、`wait_high_blaze`)，整場 `hits_taken=3 shield_blocks=0` | 盾舉著卻沒擋到：小火球打中的那一刻記下盾舉了幾 tick(原版要過舉盾延遲才擋)、面向與火球來向的夾角，分辨是舉得太晚還是沒對準高處的火球 | 2026-12-20 | `打烈焰使者整場不應著火` |
| `CraftGameTest/smithing_trim` | 重複紋飾遭拒後材料未回背包(12-16 連跑 49/50) | 查多組連跑時的背包同步 | 2026-12-16 | `失敗時東西應收回背包` |
| `MeleeGameTest/chase` | 自衛接手時殭屍已貼到 1.6 格，第一個 tick 選了近戰揮兩下，勝算算完才改脫身(`Posture.fighting` 在 `cannotOutrun` 或 `worthFighting` 時留下來打)(12-16 連跑 48/50)。12-17 完整回歸那次：第一次自衛算出打不贏、甩掉後冷卻整群，接著被殭屍打中，第二次自衛在 1.4 格開始、1.6 格揮擊 | 決定被貼身時該不該先還手：該還手就把斷言改成只看勝算算出打不贏之後；不該就查貼身時的 `cannotOutrun` | 2026-12-17 | `打不贏不應該出手` |
| `ReflexGameTest/resume_home_pursuit` | 被追擊的骷髏逼退後沒在時限內回到家(12-15 尋路改寫後出現)。追上來的骷髏擋在人和家之間：尋路繞開牠周圍 16 格，牠跟到 15 格左右就再觸發自衛，往遠離牠也就是遠離家的方向退，繞一大圈還沒到家時間就用完；骷髏跟丟時就通過。6 次失敗裡有 2 次中箭掉到 4 血，撤退把人帶到很遠的地方(12-16 連跑 46/50) | 失敗時看 `[resume_home] trail` 每秒的人與骷髏位置，確認是不是骷髏跟上才失敗，再決定回家時怎麼面對擋在路上的追擊者 | 2026-12-20 | `被逼退後 30 秒內應回到家` `應保有原目標` `被逼退後回家途中應存活` |
| `NaturalCombatGameTest/realistic_water_cave_tnt` | 結束時人還在水裡，沒上到乾岸(12-16 完整回歸 1 次 `inWater=true`、重跑通過) | 再失敗時看最後幾秒的走位與水流，分辨是找不到岸還是上岸後又掉回水裡 | 2026-12-16 | `應上到自然乾岸` |
| `GotoGameTest/follow_unreachable_floor` | 跟隨不可達樓層的玩家時回 `NOT_FOUND`「player not nearby」，不是帶高度差的 `PATH_BLOCKED`(12-16 1 次、重跑通過) | 再失敗時看朋友假玩家的位置與客戶端看不看得到他 | 2026-12-16 | `不可達的樓層應回報高度差` |
| `NetherEndGameTest/eye_bearing` | 丟終界之眼的回報沒有方向與 `side`，只有 `OK started task=use_item`(12-17 1 次，重跑也失敗；同一輪專用伺服器情境逾時、另一個客戶端沒跑完，之後兩次都通過) | 再失敗時確認同一輪有沒有別的情境拖慢機器，再看丟出後到眼睛被看到的 tick 數 | 2026-12-17 | `應有方向與 side` |
| `AnimalGameTest/livestock_breed_5x5` | 做完要出欄時以 `PATH_BLOCKED`「cannot walk back to the gate」、`phase=exit` 結案，人留在欄裡(12-17 改成貼門板出欄之前出現過 1 次，當時沒有記錄；之後約 390 次沒再出現) | 再發時看 `gate_blocked`(人在不在欄內、在不在門格、門開著沒有、門口與貼著人的動物) | 2026-12-17 | `cannot walk back to the gate` |
| `MineGameTest/mine_natural_return` | 要 8 個卻挖了 10 格鐵礦，2 個粗鐵留在原地(12-20 #13 驗證 10 倍速 1 次、重跑通過；本機找得到的 6 次紀錄只有這 1 次) | 多挖見[已知問題](KNOWN_ISSUES.md) R188，結尾撿不回來見 R187；再失敗時看 R188 補的挑目標與撿取紀錄 | 2026-12-20 | `原有鐵礦、實挖與粗鐵不符` |

## 不屬於單一情境的

- **遊戲啟動後卡住，進不了世界**(12-18 完整回歸的重跑階段 1 次)。`200.log` 停在建完材質圖集、Realms 授權失敗那一行，之後 18 分鐘沒有輸出，`bin/verify` 也不會逾時結束。執行緒傾印(`build/verify/1797582530588350000/retry/stuck-threads.txt`)：
  - 「Render thread」在 `Minecraft.postRunTasks` 等 `Semaphore.acquire`(fabric-client-gametest-api 的 `postRunTasksHook`)。
  - 「Test thread」在 `ThreadingImpl.enterPhase` 等 `Phaser.arriveAndAwaitAdvance`。
  - 兩邊互等，堆疊裡沒有專案的程式。下一步：再出現時對照 fabric-client-gametest-api 的 `ThreadingImpl` 看兩個執行緒怎麼交接；考慮讓 `bin/verify` 在啟動後一段時間沒有輸出就停掉重開。處理方式：停掉那個遊戲程序，用 `bin/verify cases` 只重跑該輪要重跑的情境。
