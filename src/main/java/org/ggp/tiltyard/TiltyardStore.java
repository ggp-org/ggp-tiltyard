package org.ggp.tiltyard;

import java.util.List;
import java.util.Optional;

/**
 * Persistence abstraction for Tiltyard entities (players, tournaments, scheduler config).
 */
public interface TiltyardStore {
    List<PlayerRecord> listPlayers();

    Optional<PlayerRecord> getPlayer(String name);

    void savePlayer(PlayerRecord record);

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
