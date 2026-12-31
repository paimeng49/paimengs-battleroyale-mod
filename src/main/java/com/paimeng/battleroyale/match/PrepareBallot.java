package com.paimeng.battleroyale.match;

import java.util.HashMap;
import java.util.Set;
import java.util.UUID;

/** 单个房间的单次准备投票；离场的票不计数，但同一阶段重连也不能再投。 */
final class PrepareBallot {
    enum Result { PENDING, ACCEPTED, REJECTED }
    record Tally(int yes, int no, int eligible) {
        Result result() {
            if (yes > eligible / 2) return Result.ACCEPTED;
            if (no > eligible / 2) return Result.REJECTED;
            return Result.PENDING;
        }
    }

    final String token = UUID.randomUUID().toString();
    private final HashMap<UUID, Boolean> votes = new HashMap<>();
    private boolean open = true;

    boolean isOpen() { return open; }
    void close() { open = false; }
    boolean cast(UUID voter, boolean yes) { return open && votes.putIfAbsent(voter, yes) == null; }

    Tally tally(Set<UUID> eligible) {
        int yes = 0, no = 0;
        for (UUID id : eligible) {
            Boolean vote = votes.get(id);
            if (vote == null) continue;
            if (vote) yes++; else no++;
        }
        return new Tally(yes, no, eligible.size());
    }
}
