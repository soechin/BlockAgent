# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的具體缺陷/安全缺口、未定案設計取捨與明確待辦(修畢即清除)。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要。

---

## 修復順序

| 優先度 | 處理順序 | 排序依據 |
|---|---|---|
| 立即修復 | R56 | 快捷列全滿就無法空手，交易與實體互動直接失敗。 |
| 立即修復 | R57 | AI 分不出村民能不能就業，放了工作站還是換不到想要的交易。 |
| 後續改善 | R58 | 全副武裝對 2 骷髏與 2 殭屍會在開打初期誤判不划算而脫身(`group_geared` 失敗)。 |
| 後續改善 | R59 | 追擊喚魔者時常未命中本體就在惱鬼出現後脫身(`evoker_pursuit` 失敗)。 |

---

## 背包與手持

- [ ] **R56. 快捷列全滿時無法空手**
  - **位置** `Inv.selectInHand`；`Inv.find` 會跳過空格，所以 `selectInHand(mc, ItemStack::isEmpty)` 找不到主背包的空格
  - **重現** 快捷列 9 格都有物品、主背包還有很多空格時呼叫 `trade`，回傳 `INVALID_ARGUMENT need an empty hand to trade but the inventory has no free slot`。AI 照提示把東西存進箱子，交易仍然失敗，只好在箱子和村民之間來回跑，直到把快捷列上的工具存掉才交易成功。
  - **影響** `TradeTask`、`UseEntityTask`、`WriteSignTask` 直接失敗；`AnvilTask`、`BrewTask`、`SmithingTask`、`StationTask`、`GrindstoneTask`、`EnchantTask`、`MountTask`、`BreakTask` 不檢查回傳值，會拿著原本的物品繼續做。
  - **待辦** 快捷列沒有空格時，把主背包的一格空格換到目前選的快捷列格；錯誤訊息改成快捷列和背包都沒有空格；補單元測試。

---

## 交易與村民

- [ ] **R57. 看不出村民能不能就業**
  - **位置** `Tools.java` 的 `trade` 前置檢查、`get_surroundings` 的生物清單
  - **重現** 要買箭時，村民回傳 `this villager has no trades (no profession or a nitwit)`，提示叫 AI 認領空的工作站。AI 做了製箭台放在旁邊，之後幾次回來問都是同樣的錯誤，最後沒換到箭。日誌看不出這個村民是沒有職業還是傻子。
  - **原因** 前置檢查把 `VillagerProfession.NONE` 和 `NITWIT` 回成同一個錯誤，提示也都叫 AI 放工作站；傻子永遠不會就業，沒有職業的村民則是要等白天去認領。`get_surroundings` 只列 `protected:villager`，職業要等交易畫面打開才知道，AI 找特定職業只能一個一個試。
  - **待辦** 傻子和沒有職業分成兩種錯誤與提示(傻子：換一個村民；沒有職業：放空的工作站，白天等它認領)；`get_surroundings` 的村民帶上職業與等級。

---

## 戰鬥與追擊

- [ ] **R58. 全副武裝對怪群在開打初期誤判不划算而脫身**
  - **位置** `MeleeGameTest/group_geared`、`Combat.ranged`、`CombatPolicy.expectedLoss`
  - **重現** 執行 `./gradlew runClientGameTest -PcombatTest=true -PtestOnly=MeleeGameTest -PtestCase=group_geared`。普通難度穿鐵甲拿石劍與盾牌面對 12 格外夾角 90 度的 2 隻骷髏與 5 格外 2 隻殭屍，以骷髏為目標評估 `expectedLoss` 時因 `melee=2`、`ranged_exposed=1.0` 算出 `expected_loss=12.1–12.3`，低於 `stopHp` 後觸發 `RangedStance.COVER`(`back_off`)，導致 `全副武裝不應該決定脫身` 斷言失敗。
  - **待辦** 釐清混戰中先追遠程或先清貼近近戰怪的勝算估計，避免全副武裝在滿血時直接觸發 `back_off`，並讓 `group_geared` 穩定通過。

- [ ] **R59. 追擊喚魔者常未命中本體就在惱鬼出現後脫身**
  - **位置** `MobCombatGameTest/evoker_pursuit`、`Combat.ranged`、`Combat.approach`
  - **重現** 執行 `./gradlew runClientGameTest -PcombatTest=true -PtestOnly=MobCombatGameTest -PtestCase=evoker_pursuit`。全套鑽石裝與盾牌面對 8 格外喚魔者，三場中多場在 `press_during_summon` 期間未能追上命中本體，待喚魔者召出惱鬼後 `expectedLoss` 因近戰威脅暴增觸發 `back_off` 脫身，導致 `喚魔者交手應每場都打到本體、全部存活` 失敗(實測 `hits=0–1/3`)。
  - **待辦** 檢視 `press_during_summon` 追擊喚魔者的移動與切入效率，以及惱鬼出現時對喚魔者本體的勝算與脫身判斷，讓 `evoker_pursuit` 穩定每場命中本體並存活。
