package org.ggp.tiltyard;

import java.time.Duration;
import java.util.List;

/**
 * Asynchronous task dispatcher for running scheduled matches, chunk continuations,
 * and automatic post-match follow-up scheduling rounds.
 */
public interface MatchTaskDispatcher {
    record MatchRunTask(
        String matchKey,
        String gameUrl,
        List<String> playerCodes,
        int previewClock,
        int startClock,
        int playClock,
        String tournamentName
    ) {}

    void enqueueMatchRun(MatchRunTask task);

    void enqueueMatchContinuation(String matchKey, int continuationSeq);

    void scheduleNextRound(Duration delay);
}
