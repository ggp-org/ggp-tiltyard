package org.ggp.tiltyard;

import java.util.List;
import java.util.Optional;

/**
 * Immutable representation of a legacy Datastore {@code TournamentData} entity.
 */
public record TournamentRecord(
    String tournamentKey,
    boolean hasBegun,
    boolean hasFinished,
    List<String> playersInvolved,
    List<String> adminActions,
    String cachedDisplayDataJson,
    String configYaml
) {}
