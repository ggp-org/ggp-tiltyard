package org.ggp.tiltyard;

import java.util.List;
import java.util.Set;

/**
 * Serializable snapshot of an in-progress match handed off between worker task chunks
 * so matches can run indefinitely past App Engine Standard's 10-minute request deadline.
 */
public record MatchCheckpoint(
    String matchKey,
    int continuationSeq,
    String matchId,
    String gameMetaUrl,
    String matchJson,
    List<String> roleNames,
    List<String> playerNames,
    List<String> playerUrls,
    List<Boolean> isHuman,
    List<Boolean> isRandom,
    Set<String> registeredBusyPlayers,
    String spectatorAuthToken,
    String spectatorMatchKey,
    List<Integer> legalMoveCounts,
    String tournamentName,
    long createdAtMs,
    long updatedAtMs
) {}
