package blockagent.game.world;

import blockagent.core.StuckPolicy;

/**
 * 目前任務這一刻的脈搏，給脫困反射判斷卡住了沒：哪個任務、推進過幾次、多久沒有進展、這一刻是不是在走路、
 * 卡住門檻屬於哪一類。
 */
public record TaskPulse(long id, int progressCount, long ticksSinceProgress, boolean moving, StuckPolicy.Category stuck) {
}
