package org.ggp.tiltyard;

import java.util.List;
import java.util.Optional;

/**
 * Persistence abstraction for Tiltyard entities (players, tournaments, scheduler config).
 */
public interface TiltyardStore {
    List<PlayerRecord> listPlayers();

    default List<PlayerRecord> listEnabledPlayers() {
        return listPlayers().stream().filter(PlayerRecord::enabled).toList();
    }

    Optional<PlayerRecord> getPlayer(String name);

    void savePlayer(PlayerRecord record);

    /**
     * Atomically inserts a new player record only if no player with the same name exists.
     */
    default boolean createPlayerIfAbsent(PlayerRecord record) {
        synchronized (this) {
            if (getPlayer(record.name()).isPresent()) {
                return false;
            }
            savePlayer(record);
            return true;
        }
    }

    /**
     * Atomically reads the latest player record, applies {@code mutator}, and saves if non-null.
     */
    default Optional<PlayerRecord> updatePlayer(String name, java.util.function.UnaryOperator<PlayerRecord> mutator) {
        synchronized (this) {
            Optional<PlayerRecord> existing = getPlayer(name);
            if (existing.isEmpty()) {
                return Optional.empty();
            }
            PlayerRecord updated = mutator.apply(existing.get());
            if (updated == null) {
                return existing;
            }
            savePlayer(updated);
            return Optional.of(updated);
        }
    }

    default java.util.Set<String> listBusyPlayerNames(long nowMs) {
        return java.util.Set.of();
    }

    default boolean tryMarkPlayerBusy(String playerName, String matchKey, long nowMs, long ttlMs) {
        return true;
    }

    default void clearPlayerBusy(String playerName, String matchKey) {
    }

    default void saveMatchCheckpoint(MatchCheckpoint checkpoint) {
    }

    default Optional<MatchCheckpoint> getMatchCheckpoint(String matchKey) {
        return Optional.empty();
    }

    default void deleteMatchCheckpoint(String matchKey) {
    }

    List<TournamentRecord> listTournaments();

    Optional<TournamentRecord> getTournament(String tournamentKey);

    void saveTournament(TournamentRecord record);

    SchedulerState getSchedulerState();

    void saveSchedulerState(SchedulerState state);

    default boolean tryAcquireSchedulingLease(String ownerId, long nowMs, long ttlMs) {
        return true;
    }

    default boolean renewSchedulingLease(String ownerId, long nowMs, long ttlMs) {
        return true;
    }

    default void releaseSchedulingLease(String ownerId) {
    }

    default void saveBugReportContact(BugReportContact record) {
    }

    record BugReportContact(
        String id,
        String repo,
        int issueNumber,
        String issueUrl,
        String contactEmail,
        String pageUrl,
        long createdAtMs
    ) {}

    record SchedulerState(boolean isDrained, boolean isDrainedExceptTournament) {
        public static SchedulerState pausedDefault() {
            return new SchedulerState(true, false);
        }
    }
}
