# BlockAgent 待辦與已知問題

> 只保留**尚未結案**的具體缺陷/安全缺口、未定案設計取捨與明確待辦(修畢即清除)。
> 依 [DEV_RULES.md](DEV_RULES.md) §8，不為新功能例行新增「尚未人工實玩/未測高延遲多人」免責條目，也不記錄已通過的測試覆蓋摘要。

---

## 修復順序

| 優先度 | 處理順序 | 排序依據 |
|---|---|---|
| 後續改善 | R58 | 全副武裝對 2 骷髏與 2 殭屍會在開打初期誤判不划算而脫身(`group_geared` 失敗)。 |
| 後續改善 | R59 | 追擊喚魔者時常未命中本體就在惱鬼出現後脫身(`evoker_pursuit` 失敗)。 |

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
