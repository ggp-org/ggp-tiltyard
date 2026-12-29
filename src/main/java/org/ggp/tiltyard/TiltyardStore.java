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

    record SchedulerState(boolean isDrained, boolean isDrainedExceptTournament) {
        public static SchedulerState pausedDefault() {
            return new SchedulerState(true, false);
        }
    }
}
