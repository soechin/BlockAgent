# 已知的偶發失敗

`bin/verify` 依首欄的情境名稱與末欄的斷言訊息片段比對重跑結果。每個名稱和片段各用一對反引號標示。「最後失敗」由 `bin/verify` 在該列的情境失敗、且首次或重跑的失敗訊息含有該列末欄的片段時，自動填上當天日期(不論重跑是否通過)，同一個情境的另一種症狀不會改到這一列；「2026-12-12 前」表示從有保留驗證報告的 2026-12-12 起沒有失敗過。

| 情境 | 症狀 | 下一步 | 最後失敗 | 失敗訊息特徵 |
|---|---|---|---|---|
| `MobCombatGameTest/mixed_nether` | 混戰著火或未清場 | 分辨戰術缺口與可接受變異，後者改驗通過率 | 2026-12-15 | `混戰不應著火` `混戰應活下來並打死全部` |
| `MobCombatGameTest/evoker_pursuit` | 遭惱鬼牽制、脫身或未打到喚魔者 | 查目標、視線與行動記錄，決定何時優先攻擊本體 | 2026-12-13 | `喚魔者交手應每場都打到本體` |
| `RangedGameTest/bow_kite_lava`、`bow_kite` | 殭屍不追，無法驗證邊退邊射 | 查追蹤條件 | 2026-12-12 前 | `被殭屍追時應邊拉弓邊退` |
| `DragonGameTest/realistic_end_island` | 摔落、龍息打斷射擊或登柱失敗；站上柱頂開始拆鐵欄杆、或墊高途中躲龍息反射觸發，代理人摔下柱子(還不知道是什麼把它弄下去) | 下次失敗看動作紀錄的 `breath_avoid_target`(反射選的落腳點)與 `hurt`(傷害種類與來源)，再查落點、射擊重試與墊高。同世界重跑須排除水晶已被摧毀的影響 | 2026-12-16 | `應用弓射爆無籠終界水晶` `應墊高到籠柱頂` `墊高到籠柱頂應存活` `應能墊高並拆掉水晶鐵欄杆` |
| `DragonGameTest/enderman` | 低血開局進食後超時 | 記錄終界使者位置與交手過程 | 2026-12-12 前 | `秒內應打死惹毛的終界使者` |
| `DragonGameTest/gateway_trip` | 同世界重跑時墊高卡住 | 查門下站位與脫困 | 2026-12-12 前 | `應穿過主島的門到外圍島` |
| `NetherEndGameTest/barter_piglin` | 第二次交易時豬布林 20 tick 內沒收下金錠(原速 5 次 1 次，`given=0/2`「the piglin did not take the gold」)，情境等不到回禮可鎖 | 失敗時印出豬布林的副手、記憶(`ADMIRING_DISABLED`、`ADMIRING_ITEM`)與上一輪的回禮去向，對照原版 `PiglinAi.mobInteract` 的收下條件 | 2026-12-14 | `應在原版回禮的撿取延遲中鎖住回禮` |
| `DragonGameTest/melee_crystal_on_pillar` | 單獨重複跑時(10 倍速 10 次 1 次)開場躲龍息反射正在跑，`attack` 回 `BUSY`。開場就站在站位那一格，出手時離格心 0、離水晶 2.0 格(手長 3.0)，失敗和站位偏差無關 | 開場等反射結束再下指令 | 2026-12-16 | `應找到安全的近戰站位` |
| `MobCombatGameTest/ghast_no_bow` | 未進入自衛 | 記錄地獄幽靈的目標與距離 | 2026-12-15 | `沒弓被地獄幽靈攻擊時應舉盾` |
| `MobCombatGameTest/ghast_deflect` | 備戰後沒把火球打回去打死地獄幽靈 | 記錄火球飛行與揮擊時機 | 2026-12-13 | `應把火球打回去打死地獄幽靈` |
| `MobCombatGameTest/piglin` | 弩手逼近 8 格內才觸發自衛 | 查觸發距離 | 2026-12-15 | `遠程豬布林弩手應在近戰範圍` |
| `MeleeGameTest/flank_melee` | 背後著火的殭屍點燃玩家 | 查漏擋哪一擊 | 2026-12-12 前 | `背後著火的殭屍不應打到自己` |
| `ItemGameTest/smithing_trim` | 重複紋飾遭拒後材料未回背包 | 查多組連跑時的背包同步 | 2026-12-12 | `失敗時東西應收回背包` |
| `MobCombatGameTest/ravager` | 40 秒內未打死劫毀獸 | 查交手過程 | 2026-12-12 | `秒內應打死劫毀獸` |
| `TaskGameTest/herd_lead_into_pen` | 出門時牛已在欄外 | 區分進門時沒跟上與等待時逃出 | 2026-12-12 | `應把牛牽進圍欄` |
| `TaskGameTest/livestock_shear_5x5`、`livestock_breed_5x5`、`livestock_cull_keeps_breeders`、`livestock_l_shaped_pen` | 牲畜逃出或柵欄頂羊毛漏撿 | 逃出見 R84。確認羊毛是否可及，再決定是否接受 `drops_left` | 2026-12-16 | `不該有羊跑掉` `不該有牛跑出去` `留 2 頭成年牛與小牛` |
| `TaskGameTest/farm_fenced_field_through_gate` | 種田時一格回報 `untillable` 跳過(原速 20 次 1 次，`till_and_plant` 回 `planted=24/25 skipped=1 untillable=…`) | 失敗時印出行動記錄，查那一格當時的方塊與鋤地有沒有送出、伺服器怎麼回。收成那一段在 10 倍速下也失敗過(`harvest` 開始後沒收完，重跑通過)，失敗時一併印出收成任務的結案 | 2026-12-16 | `應從柵欄門進出並整片種完` `應收完並補種 25 株小麥` |
| `TaskGameTest/livestock_breed_5x5` | 配對後未見小牛 | 查餵食數與兩頭牛能否靠近 | 2026-12-15 | `配對後圍欄裡應生出小牛` |
| `MeleeGameTest/chase` | 自衛接手時殭屍已貼到 1.6 格，第一個 tick 選了近戰揮兩下，勝算算完才改脫身(`Posture.fighting` 在 `cannotOutrun` 或 `worthFighting` 時留下來打) | 決定被貼身時該不該先還手：該還手就把斷言改成只看勝算算出打不贏之後；不該就查貼身時的 `cannotOutrun` | 2026-12-13 | `打不贏不應該出手` |
| `MobCombatGameTest/breeze` | 10 倍速下沒打死旋風人，約一半失敗(重跑 5 次失敗 3 次)，加速的失敗重跑也常再失敗；原速 5 次全過 | 查加速下的交手過程，分辨是戰術缺口還是只在加速下失敗(後者照 DEV_RULES §4 的加速固定失敗處理) | 2026-12-16 | `應打死旋風人` |
| `MeleeGameTest/group_geared` | 全副武裝對骷髏與殭屍時勝算判成脫身(10 倍速 5 次失敗 1 次；原速 5 次全過) | 失敗時對照 `expected_loss`、`ranged_exposed` 與血量，分辨評估偏差或加速影響 | 2026-12-12 | `全副武裝不應該決定脫身` |
| `TaskGameTest/mine_tall_dense_tree` | 砍樹砍到 9/10 時判一根原木走不到，以 `PATH_BLOCKED`「oak_log is unreachable」結案(10 倍速 1 次，重跑通過；還沒進收尾拆鷹架) | 失敗時印出行動記錄，查那根原木當時的站位與導航為什麼放棄 | 2026-12-13 | `砍高大茂密樹應順利完成` |
| `RulesGameTest/own_block_lifecycle` | 拿蜂巢點自己的銅方塊，伺服器端沒上蠟 | 失敗時印出那一下的回報，分辨沒送出或被規矩擋下 | 2026-12-12 | `自己的銅方塊應該上蠟成功` |
| `ReflexGameTest/resume_home_pursuit` | 被追擊的骷髏逼退後沒在時限內回到家：代理人活著、血滿，但一再 `back_off`，也因移動中的威脅一再重新規劃路線(12-15 尋路改寫後出現，之後 15 次失敗 5 次；12-15 有一次重跑也失敗) | 比對通過與失敗時重新規劃的路線(失敗時的動作紀錄與尋路傾印會保留)，分辨是繞路太遠、來回擺盪還是撤退與回家互相打斷 | 2026-12-16 | `應保有原目標並成功回家` |
