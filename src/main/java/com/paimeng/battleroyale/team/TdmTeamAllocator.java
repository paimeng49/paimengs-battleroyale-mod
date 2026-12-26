package com.paimeng.battleroyale.team;

import java.util.ArrayList;
import java.util.List;

/** 以整支预组队为单位寻找容量内最均衡的双阵营分法。 */
final class TdmTeamAllocator {
    static final int RED = 1, BLUE = 2;
    record Plan(List<MatchTeamAllocator.Member> red, List<MatchTeamAllocator.Member> blue,
                int redBots, int blueBots, String error) {}

    static boolean fits(List<Integer> groupSizes, int capacity) {
        boolean[] reachable = new boolean[capacity + 1];
        reachable[0] = true;
        int total = 0;
        for (int size : groupSizes) {
            if (size > capacity || (total += size) > 2 * capacity) return false;
            for (int n = capacity; n >= size; n--) reachable[n] |= reachable[n - size];
        }
        for (int n = Math.max(0, total - capacity); n <= capacity; n++) if (reachable[n]) return true;
        return false;
    }

    static Plan plan(List<MatchTeamAllocator.Premade> groups, int capacity, int botBudget) {
        int total = groups.stream().mapToInt(g -> g.members().size()).sum();
        if (total == 0) return fail("至少需要一名在线玩家。");
        if (total > 2 * capacity || groups.stream().anyMatch(g -> g.members().size() > capacity)) {
            return fail("报名人数或整组人数超过红蓝阵营容量，不会拆队。");
        }
        // take[i][n]：前 i 组能否凑出 n 名红队玩家，以及第 i 组是否选入红队。
        byte[][] take = new byte[groups.size() + 1][capacity + 1];
        take[0][0] = 1;
        for (int i = 1; i <= groups.size(); i++) {
            int size = groups.get(i - 1).members().size();
            for (int n = 0; n <= capacity; n++) {
                if (take[i - 1][n] != 0) take[i][n] = 1;
                else if (n >= size && take[i - 1][n - size] != 0) take[i][n] = 2;
            }
        }
        int red = -1;
        for (int n = Math.min(total, capacity); n >= Math.max(0, total - capacity); n--) {
            if (take[groups.size()][n] == 0 || ((n == 0 || n == total) && botBudget == 0)) continue;
            if (red < 0 || Math.abs(2 * n - total) < Math.abs(2 * red - total)) red = n;
        }
        if (red < 0) return fail("无法在不拆队的情况下组成红蓝两队。请调整每队人数、参赛组合或增加人机填充。");
        boolean[] toRed = new boolean[groups.size()];
        int left = red;
        for (int i = groups.size(); i > 0; i--) {
            if (take[i][left] == 2) {
                toRed[i - 1] = true;
                left -= groups.get(i - 1).members().size();
            }
        }
        List<MatchTeamAllocator.Member> redMembers = new ArrayList<>(), blueMembers = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            (toRed[i] ? redMembers : blueMembers).addAll(groups.get(i).members());
        }
        int blue = total - red, redBots = 0, blueBots = 0;
        for (int i = 0; i < Math.min(botBudget, 2 * capacity - total); i++) {
            if (red + redBots < capacity && (red + redBots <= blue + blueBots || blue + blueBots == capacity)) redBots++;
            else blueBots++;
        }
        return new Plan(redMembers, blueMembers, redBots, blueBots, null);
    }

    private static Plan fail(String reason) { return new Plan(List.of(), List.of(), 0, 0, reason); }
}
