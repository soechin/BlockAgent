# BlockAgent 待辦與已知問題

> 只留未結案的問題、下一步與驗收條件。結案即刪，實驗過程與結果留在提交訊息。見 [DEV_RULES.md §8](DEV_RULES.md)。

## 順序

1. [測試成本](#測試成本)　先做 R134 與 R137，R120、R122、R123 隨後處理。
2. [架構重構](#架構重構)　先做 R93，R94–R96、R100 隨後處理。
3. [測試穩定度](#測試穩定度)　重構後處理 R101、R105–R107。
4. [已知缺陷](#已知缺陷)　按需要處理 R84、R102、R103、R109、R110、R126、R127、R128、R129、R130、R131、R132、R133、R135、R136。玩法缺口另見 [GAMEPLAY.md](GAMEPLAY.md)。

## 測試成本

- [ ] **R120. 去掉驗證流程裡明顯的浪費**
  - **挑情境**　`bin/verify changed` 遇到 `src/gametest` 的任何改動都選完整回歸。讓它認得只改了個別情境(情境的方法與題庫登記)時只跑那些情境；改到共用的方法、場地、啟動與收尾才跑完整回歸。`src/test/resources`(例如 `tools-snapshot.json`)也被當成認不得的改動而選完整回歸，應該和 `src/test/java` 一樣略過遊戲。分不清時寧可多跑。
  - **排查**　重跑 `group_geared`、`breeze`、`nether_bed_refused`，確認偶發後才列入 R101。
  - **暫緩**　依歷史耗時分片、跳過沒分到情境的類別、原速情境沿用已啟動的遊戲、比較客戶端數。機器負載不固定，整輪之間的差異量不準，不設整輪時間目標。失敗重跑維持另開遊戲。
  - **驗收**　三個偶發已確認或列入 R101；只改一個遊戲情境時 `bin/verify changed --dry-run` 選出的是那個情境，並有 `test_verify.py` 的案例。

- [ ] **R122. 查明出欄卡門原因，單獨驗證收割撿拾期限**
  - **卡門**　`livestock_shear_5x5` 和 `herd_resumes_after_takeover` 都可能在門格以 `phase=exit`、`PATH_BLOCKED` 結束。後者曾回報 `inside=2`，隨後伺服器卻查到 `inside=false`。讓它失敗時也印出當次行動記錄。
  - **再發時**　查 `PenDoor.toFarSide` 的 `gate_blocked`，區分 `approach` 和 `push`。用玩家位置與 `animals_in_gate` 查證是動物推擠(R84)或碰到門旁柵欄。若要改走法，補離線測試。中途失敗後關門見 R109。
  - **撿拾**　只把 `HarvestTask.BREAK_PICKUP_TICKS` 從 40 改回 20，跑 `farm_fenced_field_through_gate` 20 次。依小麥是否撿齊決定保留哪個值，將單獨量測結果寫回註解。
  - **驗收**　卡門有記錄佐證且已處理，或連續三次完整回歸未再發生即可移除卡門項。撿拾期限另行驗收。

- [ ] **R123. 驗證挖掘、交易、站位與後備路徑的限制**
  - **挖掘**　離地或頭在水中時，挖掘可能超過 `MineTask.MAX_DIG_TICKS` 或 `HarvestTask.BREAK_GIVE_UP_TICKS`。決定先站穩或依狀態延長期限。
  - **以物易物**　先處理 R110 的走近終止條件，再量走近、給金錠、欣賞與撿回禮各需多久，據此決定 `BarterPolicy.PER_INGOT_TICKS`。
  - **水晶站位**　用 `bin/flaky-rate` 重跑 `melee_crystal_on_pillar`。失敗時比對距格心偏差與 `CrystalTask.REACH_MARGIN`，確認相關再調整。
  - **後備路徑**　讓 `DigTunnelTask` 因落差或障礙改走導航，讓 `HerdTask` 因動物落後停下等待。分別量 `NAV_ENTER_TICKS`、`LANDING_TICKS`、`WAIT_MAX_TICKS` 的實際用量。
  - **驗收**　四項各有調整或維持原值的理由，兩條後備路徑各有可觸發的測試。

- [ ] **R134. 離線替身和原版不一樣的地方，會讓流程測試的結論失真**
  - **射擊與受傷**(`FakeShooting`、`FakeWalking.move`、`FakeEntities.hurt`)
    - 箭的命中範圍固定外擴 0.3 格。原版 `ProjectileUtil.computeMargin` 是 `max(0, min(0.3, (tickCount - 2) / 20))`，前 3 個 tick 是 0。
    - 舉盾、放盾隔 `serverDelay` 才到伺服器，玩家位置與骷髏拉弓卻是即時的；`blocks()` 讀客戶端的 `getUseItem()`，一放開就不擋，原版伺服器在封包到之前照擋。合起來偏向「閃得開、舉盾來不及」。
    - 使用物品時不減速、照樣衝刺。原版 `LocalPlayer.modifyInput` 乘 `UseEffects.DEFAULT` 的 0.2，且不能衝刺。`RangedHuntFlowTest` 走廊案例的時間線是全速走出來的。
    - 骷髏橫移碰牆後只往玩家走。原版 `MoveControl.isWalkable` 失敗才改成往前，側向被方塊擋住時照樣後退。
    - 玩家受傷沒有無敵時間(`LivingEntity.hurtServer` 的 `damageCooldownTime`、`lastHurt`)、不依難度縮放(`Player.hurtServer`)，也不會自然回血(`FoodData.tick`)、摔落不扣血。
    - 擋箭角度用箭上一 tick 的位置，原版 `stepMoveAndHit` 先移到命中點。
  - **容器**(`FakeChests`)
    - 客戶端與伺服器共用同一個畫面物件，沒有「點擊帶的狀態編號過期就整包重送」(`ServerGamePacketListenerImpl.handleContainerClick` 的 `broadcastFullState`)。`CraftTask` 靠 `MenuSettle` 防的回滾在離線永遠不發生，拿掉 `MenuSettle` 案例多半照過。
    - 任何一下點擊到達都把狀態編號加一。原版合成只在合成格變了才加(`CraftingMenu.slotChangedCraftingGrid`)，切石機與鍛造台只在內容和客戶端不同時才送。
    - `open` 在已有畫面開著時不先關，舊畫面材料格的東西消失；`close` 不把游標上的東西放回(`AbstractContainerMenu.removed`)。
  - **走路與找路**(`FakeRoutes`、`FakeWalking.follow`、`FakeEntities.walkToward`)
    - 直線上沒有方塊擋就直接走，不看腳下有沒有地板，導航帶著走時也不受重力，會飄過坑洞；生物同樣。
    - 鐵門被當成手開得了的門。挖路與墊高的代價、每段墊幾格是替身自訂的，不是 Baritone 的；案例裡釘住的 tick 只代表替身。
  - **佈置和原版矛盾的案例**
    - `FakeClient.lectern` 放的是 `has_book=false` 的書台卻打得開(`LecternBlock.useWithoutItem` 這時不開畫面，`ActionTools` 也先看 `HAS_BOOK`)。
    - `aSignSomeoneElseIsEditingDoesNotOpen` 拿隨機 UUID 當編輯者，原版 `SignBlockEntity.tick` 找不到那個玩家就清掉；替身的告示牌與編輯畫面都不 tick。
  - **斷言驗的不是正式程式，或太鬆**
    - `RangedHuntFlowTest` 開闊地案例只看第一次揮劍前沒被打中，箭自己射偏也會過；補上閃箭真的發生(戰術紀錄)與結案時的血量。
    - `DepositTaskFlowTest.walksOverABankToTheChestsAStepAtATime` 的堤頂高度與每 tick 位移驗的是替身的走法；`WriteSignTaskFlowTest` 連兩個 `startsWith`，前一個是後一個的前綴。
  - **釣魚、動物與站台的世界**
    - `FakeFishing` 的浮標沒有隨機初速；漁獲直接進背包，沒有掉在地上的物品。`FishTask` 漁獲被擋住時走過去撿的分支離線測不到，`givesUpOnACatchThatNeverArrivesAndCastsAgain`、`afterGivingUpTheLastCatchAtTimeUpItDoesNotCastAgain` 等滿 200 tick 才重拋的時間線只在替身成立。
    - 動物沒有繁殖(愛心、配對、生出幼崽)，`LivestockTask` 的繁殖沒有離線案例；攻擊沒有橫掃，宰殺時留下的動物不受傷驗不到；剪毛等掉落物落在正下方，原版會噴出去(`UseEntityTask` 註解記的羊毛掉到羊另一側重現不了)。
    - 熔爐不會自己燒、沒有經驗球，鐵砧不會碎：`SmeltTaskFlowTest.putsTheOreAndJustEnoughFuelInAndLeaves` 的燃料格還剩 1 塊、`takeCollectsTheIngotsAndReportsWhatIsStillCooking` 與砂輪案例的 `xp=0` 只在替身成立。
  - **容器改好之後要補的站台案例**　站台任務在畫面裡的分支現在只能進遊戲，也還沒有遊戲情境：副手材料換不回主背包、放不進去、產物取不走(背包滿)、畫面中途被關，合成的補料不夠與 `GRID_STUCK`，熔爐清掉別種燃料與多座走訪時打不開或走不到，釀造沒有燃料或瓶子不夠，切石機重開畫面後對帳。
  - **做法**　先做會改變結論的：射擊的延遲與減速(R129、R130 的數字)、整包重送(`MenuSettle`)、直線走路看腳下。每改一項，受影響案例的期望值跟著重算；改不了的寫進那個替身的類別註解「沒有的」清單(`FakeChests`、`FakeEntities` 現在沒有這份清單)。
  - **驗收**　上列各項已照原版改。不改的，只在不影響任何案例通過與否時才以類別註解寫明了事；會影響的，相關案例的斷言縮到替身可信的範圍，或改由遊戲情境驗。拿掉 `MenuSettle` 時 `CraftTaskFlowTest` 會失敗；兩個佈置矛盾的案例改成原版成立的佈置。容器改好之後上列站台案例補齊。

- [ ] **R137. 補齊遊戲與離線都沒驗、離線做得到的任務分支**
  - **位置**　各任務的離線流程測試(`src/test/java/blockagent/game/tasks` 的 `*FlowTest`)。下列分支在正式程式裡有，遊戲情境與離線案例都沒有斷言，現有替身就做得到。
  - **採礦**　單格挖太久轉成挖不了(`MineTask` 的 `MAX_DIG_TICKS`)、連續幾個目標走不到就結案(`STRANDED_TARGETS`)、走到一半目標被別人挖走就換下一輪、`tool_match` 中途沒有合用的工具、收尾時背包滿不撿與撿東西的時限(`MineFinish`)。
  - **存放**　箱子途中不見、走不到、畫面中途被關、只有部分被彈回、開工前就是雙箱、被接管後回來接著處理同一箱。
  - **釣魚**　浮標連續沒落在水上(`MAX_MISSES`)、等咬鉤時浮標消失、有水但沒有拋得到的岸位。
  - **對生物使用**　要空手但背包沒有空格、掉落物撿不到時回報 `drops_left`。
  - **狩獵**　只收目標身旁、死後期限內生成的掉落物，看到掉落物卻一個都沒撿到、撿不到的逾時。
  - **趕牲畜與畜欄**　食物或拴繩用完、輪數用完、走近逾時(`not_following`、`unreachable`)、上拴繩失敗的分類、一隻都沒帶進去；畜欄開工時就在欄內、被打斷後人已在外面就不再進出、一隻都沒處理到、留下掉落物時回報 `drops_left`。
  - **寫書與告示牌**　書不在快捷列要換進來、多本書時挑哪一本、伺服器沒確認書或告示牌的內容(`TIMEOUT`)、告示牌途中不見、找不到站位或走不到那一面、主手拿著染料或蜂巢時先換掉。
  - **驗收**　每一項有離線案例，或在那個測試檔的類別說明寫明替身為什麼做不到並移到 R134。

## 架構重構

保留工具快照、提示詞、事件、錯誤碼、反射名稱與 [SPEC.md](SPEC.md) 的安全規則和共用數值。改決策先確認情境表，再以單元測試、遊戲測試及基準對照驗收。新功能只加在已完成重構的領域，缺陷另案處理。R93 完成前不新增 Baritone Mixin，保留現有鐵門通行實作。

- [ ] **R93. 以自寫尋路器換掉 Baritone**
  - 依原版機制與 `NavAcceptance` 獨立實作，不 fork、複製或對照改寫 Baritone。`core` 用合成地形測 A*，以知識表取得方塊特性，`PathPolicy` 決定挖放、禁區與危險成本。
  - 支援平走、斜走、上下台階、墜落、墊高、往下挖、游泳、梯子與藤蔓、門與柵欄門、有開關的鐵門。固定鄰居與同分節點順序，以展開節點數限制預算。
  - 尋路執行緒與 `RuleGuard.canPathBreak` 共用不可變區塊快照。分段計算，進入未載入區塊前、偏離路徑或前方變動時重算。用 `Body`、`Hands` 執行，挖放須確認結果。
  - 區分無路、預算耗盡、區塊未載入、缺材料、路徑失效與執行受阻。記錄展開數、各類拒絕次數與最近位置。任務原因見 R103。
  - 用開發設定切換實作，對照導航、相關遊戲與戰鬥題庫的到達率、耗時、受傷、挖放量與卡住次數。保護規則零違反，`mine_respects_friend_wall` 必須在預算內由尋路器判定無路(`decided_by=pathfinder`)。
  - 合成地形與離線流程測試的替身(`FakeClient` 的世界)共用同一份假世界，尋路器的單元測試與任務的流程測試讀同一種方塊格快照。
  - **驗收**　移除相依、7 個 Mixin、`IronDoorSupport`、轉接套件與啟動檢查，更新 README 與 SPEC §1。無 `baritone.*` 引用，安裝只需本模組與 Fabric API。合成地形與離線替身共用同一份假世界。

- [ ] **R94. 將分散的種類判斷移入知識表**
  - 各任務與工具的書、桶、打火石，以及 `TotemRefill`、`Hands`、`CombatSensing`、`SurvivalScan` 的圖騰與牛奶改查物品表。
  - 傳送門任務改問 `PortalScan`。講台、堆肥桶和拉桿隨 R95 處理。鐵門特判隨 R93 移除，腳下與釣點的水改查共用快照。
  - **驗收**　`Combat`、`CombatSensing` 等只保留即時狀態與戰術判斷，固定特性進 `MobTable`。其餘種類判斷只留在知識表與轉接點。

- [ ] **R95. 工具共用帶結果的動作**
  - 為 `ActionTools`、`EntityTools` 加入每 tick 驅動動作的入口。`place_block`、`use_block`、`use_item` 改用 `PlaceBlock`、`UseBlock`、`UseItem`，一併整理 `Moves.useOn` 與滅火。
  - **驗收**　放置確認統一由 `PlaceBlock` 負責。`LegacyPrimitivesTest` 的「直接出手」只剩讀遊戲模式、創造模式拿物品與容器輸入。

- [ ] **R96. 統一視角、通道與換物品操作**
  - 讓靜態呼叫端取得所需依賴(R100)，再把視角移入 `Body`，移除 `Moves.beforeAim`，維持動作與導航的分層。
  - 逐段確認任務走路與 `Reflexes.Kind` 實際需要的通道，釋出未使用的手或視角。處理 `CombatArchery` 射弩後切格與 `Inv.unequip` 卸副手。
  - **驗收**　拆完 `Moves`，「直接換物品」歸零。

- [ ] **R100. 收斂依賴與可變狀態**
  - 按需要拆小 `Kit`、`ToolHost`。等參數解析有獨立測試或共用需求，再從 `ToolDef` 的任務建立流程抽出。
  - `Combat.Now` 的來襲、站位、盾向與換目標改用不可變結果。變更 `reach` 記帳順序須對照戰鬥標準題庫。評估讓 `Approach` 改讀處境物件，減少布林參數。
  - **驗收**　`layering-baseline.json` 為空，`legacy-primitives.json` 歸零或僅剩底座內部，`ToolsSnapshotTest` 通過且快照無差異。

## 測試穩定度

- [ ] **R101. 排查偶發失敗**
  - 用 `bin/flaky-rate` 量修正前後的通過率，重複次數見 [DEV_RULES.md §4](DEV_RULES.md)。`bin/verify` 讀取下表首欄與末欄，新增時填入斷言訊息的固定片段。

    | 情境 | 症狀 | 下一步 | 失敗訊息特徵 |
    |---|---|---|---|
    | `MobCombatGameTest/mixed_nether` | 混戰著火或未清場 | 分辨戰術缺口與可接受變異，後者改驗通過率 | `混戰不應著火` `混戰應活下來並打死全部` |
    | `MobCombatGameTest/evoker_pursuit` | 遭惱鬼牽制、脫身或未打到喚魔者 | 查目標、視線與行動記錄，決定何時優先攻擊本體 | `喚魔者交手應每場都打到本體` |
    | `RangedGameTest/bow_kite_lava`、`bow_kite` | 殭屍不追，無法驗證邊退邊射 | 查追蹤條件 | `被殭屍追時應邊拉弓邊退` |
    | `DragonGameTest/realistic_end_island` | 摔落、龍息打斷射擊或登柱失敗 | 查落點、射擊重試與墊高。同世界重跑須排除水晶已被摧毀的影響 | `應用弓射爆無籠終界水晶` `reflex=breath_avoid` `應墊高到籠柱頂` `墊高到籠柱頂應存活` |
    | `DragonGameTest/enderman` | 低血開局進食後超時 | 記錄終界使者位置與交手過程 | `秒內應打死惹毛的終界使者` |
    | `DragonGameTest/gateway_trip` | 同世界重跑時墊高卡住 | 隨 R93 查門下站位與脫困 | `應穿過主島的門到外圍島` |
    | `DragonGameTest/melee_crystal_on_pillar` | 放掩體後停在出手階段 | 見 R123 站位偏差 | `應放掩體後近戰打掉水晶` |
    | `MobCombatGameTest/ghast_no_bow` | 未進入自衛 | 記錄地獄幽靈的目標與距離 | `沒弓被地獄幽靈攻擊時應舉盾` |
    | `MobCombatGameTest/ghast_deflect` | 備戰後沒把火球打回去打死地獄幽靈 | 記錄火球飛行與揮擊時機 | `應把火球打回去打死地獄幽靈` |
    | `MobCombatGameTest/piglin` | 弩手逼近 8 格內才觸發自衛 | 查觸發距離 | `遠程豬布林弩手應在近戰範圍` |
    | `MeleeGameTest/flank_melee` | 背後著火的殭屍點燃玩家 | 查漏擋哪一擊 | `背後著火的殭屍不應打到自己` |
    | `RangedGameTest/bow_button` | 箭落在按鈕格卻未觸發 | 核對碰撞箱與讀取時機 | `按鈕應被箭按下` |
    | `ItemGameTest/smithing_trim` | 重複紋飾遭拒後材料未回背包 | 查多組連跑時的背包同步 | `失敗時東西應收回背包` |
    | `MobCombatGameTest/ravager` | 40 秒內未打死劫毀獸 | 查交手過程 | `秒內應打死劫毀獸` |
    | `TaskGameTest/herd_lead_into_pen` | 出門時牛已在欄外 | 區分進門時沒跟上與等待時逃出 | `應把牛牽進圍欄` |
    | `TaskGameTest/livestock_shear_5x5`、`livestock_breed_5x5`、`livestock_cull_keeps_breeders` | 牲畜逃出或柵欄頂羊毛漏撿 | 逃出見 R84。確認羊毛是否可及，再決定是否接受 `drops_left` | `不該有羊跑掉` `不該有牛跑出去` `留 2 頭成年牛與小牛` |
    | `TaskGameTest/livestock_breed_5x5` | 配對後未見小牛 | 查餵食數與兩頭牛能否靠近 | `配對後圍欄裡應生出小牛` |
    | `MeleeGameTest/chase` | 自衛接手時殭屍已貼到 1.6 格，第一個 tick 選了近戰揮兩下，勝算算完才改脫身(`Posture.fighting` 在 `cannotOutrun` 或 `worthFighting` 時留下來打) | 決定被貼身時該不該先還手：該還手就把斷言改成只看勝算算出打不贏之後；不該就查貼身時的 `cannotOutrun` | `打不贏不應該出手` |
    | `RulesGameTest/own_block_lifecycle` | 拿蜂巢點自己的銅方塊，伺服器端沒上蠟 | 失敗時印出那一下的回報，分辨沒送出或被規矩擋下 | `自己的銅方塊應該上蠟成功` |

  - **驗收**　程式未改動時，完整的 `./gradlew runClientGameTest` 連續數輪全數通過。

- [ ] **R105. 降低地獄伏擊死亡率，讓標準題庫能比較版本**
  - `nether_mixed_ambush` 轉向凋零骷髏時，豬布林蠻兵可能從盾外補擊。先在 `TargetingTest`、`ShieldFacingTest` 補雙向夾擊，驗證退位讓兩敵都在盾前或先處理高傷害目標。滿血滿裝不應在 6 秒內死亡。
  - `NaturalCombatGameTest` 標準題庫預設重複執行。先量森林各種子的變異，再定次數。龍戰每次重新生成龍。
  - **驗收**　地獄伏擊重複 20 次不死，`bin/compare-combat-benchmark` 以多場統計比較版本。

- [ ] **R106. 校正盾擋、射擊間隔與虛弱傷害**
  - 先補 `PostureTest`、`TargetingTest`。合併 `MobTable.shieldBlocks` 與 `rangedShieldable`，核對伏守者與地獄幽靈。
  - `CombatSensing.rangedPressure` 改讀 `MobTable` 的射擊間隔，區分沼骸、旱骸與其他骷髏。`Inv.weaponStats` 計入虛弱效果。
  - **驗收**　三項各有唯一出處，情境測試通過，戰鬥標準題庫不低於基準。

- [ ] **R107. 龍停棲時繞過龍息到達近戰位置**
  - `DragonFight.meleeSpot` 漏掉噴泉凹槽。停棲時先找龍身中心水平 2.5 格內、往下 4 格的柱腳站位，排除啟動的終界傳送門。
  - `HANDLE_HAZARD` 區分預測與生效中的龍息。來得及在噴火前進入安全區就直走，否則沿雲外繞行。讓 `step` 能跳上一格台階。
  - **驗收**　`perch_podium` 重複 10 次全過後納入每輪測試。`end_dragon_fight` 連續 10 場都在 120 秒內打死龍。

## 已知缺陷

- [ ] **R84. 牲畜趁進出欄時溜出門**
  - `PenDoor` 關門後比對開工時在欄內的動物，將逃出的帶回。涵蓋進門時牛往外走、出門時羊貼在柵欄角落兩種情況。
  - **驗收**　進出欄都能找回逃出的動物，`livestock_cull_keeps_breeders` 連續 25 次通過。

- [ ] **R102. 挖掘被伺服器退回後遺失所有權**
  - `MultiPlayerGameModeMixin.blockagent$destroyReturn` 與 `OwnershipTracker.onSelfBroke` 在本機預測成功時就移除所有權。改成等伺服器確認，或在原方塊退回時還原。
  - **驗收**　以 `harvest_resumes_after_takeover` 的挖掘後傳送情境驗證，退回的自有作物仍可收割。

- [ ] **R103. 採礦離開範圍後漏找目標，收尾與失敗原因不完整**
  - `MineTask.pickNextLocalTarget` 掃描須涵蓋開工位置。`MineFinish.nextGroundDrop` 應主動撿水面掉落物。決定失敗或逾時時是否拆鷹架。
  - **驗收**　被接管帶離 `radius` 後仍找得到原範圍內的礦，水面掉落物能撿回。`MineTask.exhausted` 分開回報走不到、沒有站位與挖不掉。

- [ ] **R109. 趕牲畜與畜欄任務中斷後未收尾，結果回報不完整**
  - 實玩遇到時，決定 `HerdTask`、`LivestockTask` 取消、逾時或失敗後是否關門解繩，`herd` 如何回報未關門，以及已帶進部分動物卻走不出欄時如何結案。`livestock` 一隻都沒做成時須區分缺材料、缺工具與路徑受阻。
  - **驗收**　依決定補情境，核對門、繩、玩家位置與任務回報。遇到拒絕開工、欄內起步、`lost`、`stopped`、`skipped`、`drops_left` 時按需補測。施工與採礦同樣追蹤 `not_cleared`、`doors_failed`、`scaffold_left`、20 秒無進展、逾時延長、工具損壞與 `trapped`，重要案例納入 `TaskAcceptance`。

- [ ] **R128. 拴繩牽著的動物卡住時，趕牲畜一直站著等**
  - 離線重現(`HerdTaskFlowTest`，劇本每 tick 把一隻被牽著的羊放回原處)：玩家帶隊走到離牠約 9 格(`HerdPlan.lead` 的停下距離)就停下來等。`paced` 等滿 `WAIT_MAX_TICKS` 後把步調設回走，下一刻又因為牠還在 9 格外改回等，3000 tick 沒有結案，只能等脫困反射接手。食物引誘時落後的那隻會被算跟丟，所以不會這樣。
  - 決定等不到之後怎麼做：繼續走讓拴繩扯斷(算 `leash_broke`，拴繩留在原地)，或走回去解開拴繩、撿回後算跟丟。也決定要不要撿回扯斷後掉在圍欄外的拴繩(現在 `nextLead` 只撿圍欄裡的)。
  - **驗收**　上述情境有離線流程測試，任務在期限內結案並回報那一隻沒帶到的原因。

- [ ] **R129. 沒有盾時遇到拉弓的骷髏不閃箭**
  - 離線重現(`RangedHuntFlowTest` 的場地拿掉盾)：玩家直線衝向 12 格外的骷髏，兩箭都中(各 4 點)。`Tactics.dodgesInsteadOfShielding` 要 `s.guarding()`，而 `ShieldGuard.update` 沒盾就回 false，所以沒盾時連來箭都沒登記，`Footwork` 的閃箭用不上。
  - 決定沒盾時要不要照站位閃箭，以及閃箭的判斷要不要從 `ShieldGuard` 拆出來。
  - **驗收**　沒盾的同一個情境，骷髏放第一箭時玩家已經跑開，沒有被打中。

- [ ] **R130. 逼近拉弓的骷髏時，閃不開了才舉盾，來不及擋**
  - 離線重現(`RangedHuntFlowTest` 開闊地的案例)：第二輪骷髏拉弓時玩家邊閃邊往前，離牠約 2 格時才算出閃不開，改成舉盾，那時離放箭只剩 4 tick；伺服器 3 tick 後才收到舉盾，舉不滿 5 tick，被打中 4 點。`dodgesInsteadOfShielding` 在還沒舉盾、箭還沒射出時「不必閃得乾淨，先動起來」，沒有留舉盾要的時間。「離 2 格、差 4 tick 被打中」這組數字疊了替身的偏差(R134 的射擊各項)，單人遊戲裡落在邊界上，要進遊戲確認會不會被打中。
  - 決定還要閃多久才該改舉盾(例如放箭前少於 `Busy.RAISE_SHIELD` 加延遲就不再賭閃得開)。
  - **驗收**　同一個情境第二箭被擋下或閃開，第一箭照樣閃開。

- [ ] **R131. 一般難度狩獵脫身後不會結案**
  - 離線重現(一般難度、6 點血、三隻殭屍)：狩獵算出打不過就脫身，跑到 20 格外(已經甩掉)後仍一直跑，1500 tick 沒有結案，只會等到 10 分鐘的任務逾時。`DISENGAGE` 只有困難難度才在甩掉後回 `OUTMATCHED`；`Posture.fighting` 甩掉時回的 `CALM` 沒有人接，血回上來也不會回頭打(讀程式推得，替身不回血，沒有測到)。真實遊戲裡血量低到停手線時撤退反射會先接手，這只發生在血量介於停手線與回來線之間的時候。
  - 決定一般難度甩掉後怎麼做：像困難難度一樣結案回報，或血回到回來線後回頭再打。
  - **驗收**　同一個情境在期限內結案或回頭打完，並有離線流程測試。

- [ ] **R132. 站在半磚上時近戰站位哪裡都不走**
  - 離線重現(`HuntTaskFlowTest` 的平地鋪一排半磚，殭屍站在半磚後面不動)：玩家走上半磚後戰術一直是 `hold_ground`，300 tick 沒有出手(案例裡的殭屍不會動，真的殭屍會走過來)。`Footwork.walkable` 拿 `p.getY() + 0.1` 那一格當腳的格子，站在半磚上時那一格就是半磚本身，碰撞箱不空，八個方向全被判成走不過去；殭屍估計很快會到(`meleeClearFor` 不成立)，也不改用導航靠近。站在靈魂沙這類不滿一格高的方塊上同理。
  - 改成用玩家的碰撞箱放在那個位置會不會卡到方塊來判斷，並確認下坡一格、上半格台階的情況。
  - **驗收**　同一個情境走到殭屍面前砍死牠，`FootworkTest` 補站在半磚與靈魂沙上的案例。

- [ ] **R133. 拴繩帶進圍欄的羊，在玩家出門時被推出門外**
  - 離線重現(`HerdTaskFlowTest` 的 5 格深圍欄、拴繩帶兩隻羊)：第二隻羊跟在第一隻後面，停在門內約 1 格處就解開；玩家從門走出去時碰到牠，原版的推擠把牠推出門外，任務又去牽牠，來回到 `max_rounds` 只帶進一隻。`fetchesASheepAgainAfterItsLeashSnaps` 也因此多牽一次。原版的羊解開後會亂走，可能更常停在門邊。
  - 決定怎麼避免：帶到圍欄深處再解開、出門前等門口沒有動物，或出門後馬上關門前先確認。誘餌引誘時有沒有同樣的情況一起看。
  - **驗收**　5 格深圍欄拴繩帶兩隻羊都留在裡面，`fetchesASheepAgainAfterItsLeashSnaps` 回到牽三次。

- [ ] **R135. 狩獵時隔著牆，導航拿手上的劍挖牆**
  - 離線重現(`HuntTaskFlowTest.aWallInTheWayStopsTheWalk`)：殭屍在石牆後面，狩獵沒有限制導航挖路，玩家拿著鐵劍從頭部那一格開始挖石牆；案例現在斷言送出 `start_break`，名稱仍是「停下來」。
  - 決定狩獵時准不准導航挖路：不准就讓狩獵的路徑規則關掉挖掘，繞不過去時結案回報；准就限定只在有對的工具時挖。
  - **驗收**　照決定改路徑規則，案例的名稱與斷言和決定一致。

- [ ] **R136. 拿剪刀對動物按下去、伺服器沒有反應時回報成功**
  - `UseEntity` 的確認以客戶端接受為準(`Confirm.ENTITY_ACCEPTED`)，原版客戶端對剪刀一律判有作用，所以伺服器沒剪(例如領地插件擋下)時 `UseEntityTask` 照樣以 `task_done`、`state=collecting` 結案，只是沒有 `inv_change`。離線重現：`UseEntityTaskFlowTest` 的場地不設 `whenUsed` 時就是這個結果。
  - 剪刀這類看得到結果的用法，改成等伺服器同步過來的狀態(羊的 `isSheared`)或掉落物出現才算成功，期限內沒看到就以 `TIMEOUT` 回報。
  - **驗收**　伺服器沒有反應時回報失敗，並有離線案例。

- [ ] **R110. 走不到豬布林時誤報目標離開**
  - `BarterTask.nextGold` 的 `WalkToEntity` 缺少不可達的終止條件。區分走不到與目標消失，避免一直重試到整體逾時。
  - **驗收**　目標仍在但無路時，`BarterTask.conclude` 回 `PATH_BLOCKED` 並提示清路或走近。目標消失或超出範圍才回 `NOT_FOUND`。

- [ ] **R126. 量遠端伺服器彈回容器點擊要幾個 tick**
  - `DepositTask.STORE_SETTLE_TICKS`(6 tick)是推算的。在有延遲的伺服器上量畫面被重送的 tick 數，結果寫回註解。

- [ ] **R127. 近戰怪停在搆不到的距離不過來時，狩獵一直站著**
  - 離線重現：平地上殭屍被打兩下後每 tick 退 0.1 格、退到 x=12 停住，玩家停在離牠約 3.4 格(劍差 0.1 格搆不到)，戰術在 `hold_ground` 與 `close_in` 之間來回，6000 tick 沒有出手也沒有結案。`Footwork.eval` 裡再走近一步的代價(怪更早貼身)大於 `W_CLOSE_IN` 的好處，站位是在等怪自己過來。
  - 進遊戲確認會不會發生(白天的蜘蛛、目標是別人的殭屍、被地形卡住的怪)。會的話決定怪多久沒靠近就改成走過去打，或結案回報。
  - **驗收**　上述情境有離線流程測試，玩家出手或任務在期限內結案並說明原因。
