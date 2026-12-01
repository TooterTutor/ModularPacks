package io.github.tootertutor.ModularPacks.modules;

import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.UUID;
import java.util.function.Predicate;

/** Server-thread scheduler for pumps backed by shared tanks. */
final class SharedPumpSchedule {

    private static final int PRUNE_INTERVAL_TICKS = 1200;
    private static final int MAX_IDLE_TICKS = 12_000;

    enum Kind {
        FLUID("Pump"), EXPERIENCE("ExpPump");

        private final String upgradeId;

        Kind(String upgradeId) {
            this.upgradeId = upgradeId;
        }

        String upgradeId() {
            return upgradeId;
        }
    }

    record Key(UUID storageId, UUID moduleId, Kind kind) {
    }

    private static final class State {
        private int lastTick;
        private int cooldown;
        private UUID lastServed;

        State(int tick) {
            // Let a newly seen pump run on its first scheduled pass.
            lastTick = tick - 1;
        }
    }

    private final Map<Key, State> states = new HashMap<>();
    private int lastPruned;
    private boolean pruned;

    <T> boolean run(Key key, NavigableMap<UUID, T> candidates, int tick, int elapsedTicks, int interval,
            Predicate<T> transfer) {
        if (candidates.isEmpty())
            return false;

        State state = states.computeIfAbsent(key, ignored -> new State(tick));
        if (state.lastTick == tick)
            return false;
        state.lastTick = tick;
        state.cooldown = Math.max(0, state.cooldown - elapsedTicks);
        if (state.cooldown > 0)
            return false;

        if (state.lastServed == null)
            return transferFirst(candidates, state, interval, transfer);

        UUID previous = state.lastServed;
        return transferFirst(candidates.tailMap(previous, false), state, interval, transfer)
                || transferFirst(candidates.headMap(previous, true), state, interval, transfer);
    }

    private static <T> boolean transferFirst(NavigableMap<UUID, T> candidates, State state, int interval,
            Predicate<T> transfer) {
        for (var entry : candidates.entrySet()) {
            try {
                if (!transfer.test(entry.getValue()))
                    continue;
            } catch (RuntimeException ex) {
                // A transfer may already have touched the player inventory.
                // Do not retry against another carrier in this pass.
                state.cooldown = interval;
                throw ex;
            }

            state.lastServed = entry.getKey();
            state.cooldown = interval;
            return true;
        }
        return false;
    }

    void prune(int tick) {
        if (pruned && tick - lastPruned < PRUNE_INTERVAL_TICKS)
            return;
        states.entrySet().removeIf(entry -> tick - entry.getValue().lastTick > MAX_IDLE_TICKS
                && tick - entry.getValue().lastTick > entry.getValue().cooldown);
        lastPruned = tick;
        pruned = true;
    }

    void clear() {
        states.clear();
        pruned = false;
    }
}
