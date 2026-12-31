import { AlertBanner, SandboxedBoardFrame, StatusBadge } from '@ggp/ui';
import {
  formatSeatSummary,
  matchSummaryUrl,
  toneForStatus,
  type GameMeta,
  type MatchSnapshot,
  type PlayerInfo
} from '../types';

export interface PlayTabProps {
  games: Record<string, GameMeta>;
  sortedGameKeys: string[];
  groupedGameKeys: {
    interactive: string[];
    visual: string[];
    textOnly: string[];
  };
  selectedGameKey: string;
  onSelectGameKey: (key: string) => void;
  startClock: number;
  onChangeStartClock: (val: number) => void;
  playClock: number;
  onChangePlayClock: (val: number) => void;
  seatChoices: string[];
  onChangeSeatChoices: (choices: string[]) => void;
  players: PlayerInfo[];
  startingMatch: boolean;
  onStartMatch: () => void;
  playError: string;
  activeMatch: MatchSnapshot | null;
  activeMatchIsFinished: boolean;
  waitingForSpectatorPublish: boolean;
  publishTimedOut: boolean;
  setupExpanded: boolean;
  onToggleSetupExpanded: (open: boolean) => void;
  boardHtml: string;
  uiScriptText: string;
  selectedMove: string;
  onSetSelectedMove: (move: string) => void;
  onSelectMove: (seatIndex: number, move: string) => void;
  onAbortMatch: () => void;
}

export function PlayTab({
  games,
  sortedGameKeys,
  groupedGameKeys,
  selectedGameKey,
  onSelectGameKey,
  startClock,
  onChangeStartClock,
  playClock,
  onChangePlayClock,
  seatChoices,
  onChangeSeatChoices,
  players,
  startingMatch,
  onStartMatch,
  playError,
  activeMatch,
  activeMatchIsFinished,
  waitingForSpectatorPublish,
  publishTimedOut,
  setupExpanded,
  onToggleSetupExpanded,
  boardHtml,
  uiScriptText,
  selectedMove,
  onSetSelectedMove,
  onSelectMove,
  onAbortMatch
}: PlayTabProps) {
  const startMatchForm = (
    <>
      <div className="ty-form-grid">
        <div className="ty-field">
          <label htmlFor="game-select">Game</label>
          <select
            id="game-select"
            value={selectedGameKey}
            onChange={(e) => onSelectGameKey(e.target.value)}
          >
            {sortedGameKeys.length === 0 && <option value="ticTacToe">Tic-Tac-Toe (2p)</option>}
            {groupedGameKeys.interactive.length > 0 && (
              <optgroup label="Interactive Board UI (click to play)">
                {groupedGameKeys.interactive.map((k) => (
                  <option key={k} value={k}>
                    {games[k]?.gameName || k} ({games[k]?.numRoles ?? '?'}p)
                  </option>
                ))}
              </optgroup>
            )}
            {groupedGameKeys.visual.length > 0 && (
              <optgroup label="Board Visual (move picker)">
                {groupedGameKeys.visual.map((k) => (
                  <option key={k} value={k}>
                    {games[k]?.gameName || k} ({games[k]?.numRoles ?? '?'}p)
                  </option>
                ))}
              </optgroup>
            )}
            {groupedGameKeys.textOnly.length > 0 && (
              <optgroup label="Text Mode (move picker)">
                {groupedGameKeys.textOnly.map((k) => (
                  <option key={k} value={k}>
                    {games[k]?.gameName || k} ({games[k]?.numRoles ?? '?'}p)
                  </option>
                ))}
              </optgroup>
            )}
          </select>
        </div>
        <div className="ty-field">
          <label htmlFor="start-clock">Start Clock (s)</label>
          <input
            id="start-clock"
            type="number"
            min={2}
            max={120}
            value={startClock}
            onChange={(e) => onChangeStartClock(Number(e.target.value) || 15)}
          />
        </div>
        <div className="ty-field">
          <label htmlFor="play-clock">Play Clock (s)</label>
          <input
            id="play-clock"
            type="number"
            min={2}
            max={60}
            value={playClock}
            onChange={(e) => onChangePlayClock(Number(e.target.value) || 15)}
          />
        </div>
      </div>

      <div className="ty-form-grid">
        {seatChoices.map((choice, idx) => {
          const roleName = games[selectedGameKey]?.roleNames?.[idx];
          return (
            <div className="ty-field" key={idx}>
              <label htmlFor={`seat-${idx}`}>
                Seat {idx + 1}{roleName ? ` (${roleName})` : ''}
              </label>
              <select
                id={`seat-${idx}`}
                value={choice}
                onChange={(e) => {
                  const next = [...seatChoices];
                  next[idx] = e.target.value;
                  onChangeSeatChoices(next);
                }}
              >
                <option value="human">Human (Guest)</option>
                <option value="random">Random Player</option>
                {players
                  .filter((p) => p.isEnabled)
                  .map((p) => (
                    <option key={p.name} value={`tiltyard://${p.name}`}>
                      Bot: {p.name}
                    </option>
                  ))}
              </select>
            </div>
          );
        })}
      </div>

      <button type="button" className="ty-btn ty-btn-primary" disabled={startingMatch} onClick={onStartMatch}>
        {startingMatch ? 'Starting...' : 'Start Match'}
      </button>
    </>
  );

  return (
    <div role="tabpanel" id="panel-play" aria-labelledby="tab-play">
      <div className="ty-page-head">
        <h1 className="ty-page-title">Play a Match</h1>
        <p className="ty-page-subtitle">
          No account required — challenge built-in bots or registered players right in your browser.
        </p>
      </div>
      {playError && (
        <div role="alert" aria-live="polite">
          <AlertBanner tone="danger">
            <strong>Match Error:</strong> {playError}
          </AlertBanner>
        </div>
      )}
      {startingMatch && (
        <div role="status" aria-live="polite">
          <AlertBanner tone="info">
            Starting {games[selectedGameKey]?.gameName || selectedGameKey}…
          </AlertBanner>
        </div>
      )}

      {activeMatch ? (
        <details
          className="ty-card ty-setup-details"
          open={setupExpanded}
          onToggle={(e) => onToggleSetupExpanded(e.currentTarget.open)}
        >
          <summary className="ty-setup-summary">
            <span className="ty-setup-title">New Match</span>
            <span className="ty-setup-meta">
              {games[selectedGameKey]?.gameName || selectedGameKey} · {formatSeatSummary(seatChoices)} · {startClock}s/{playClock}s
            </span>
            <span className="ty-setup-cue" aria-hidden="true">
              {setupExpanded ? 'Hide setup' : 'Change game'}
            </span>
          </summary>
          <div className="ty-setup-body">{startMatchForm}</div>
        </details>
      ) : (
        <section className="ty-card">
          <h2>Start a Match (No Sign-In Required)</h2>
          <p>
            Play immediately against built-in bots or registered players — no account required.
          </p>
          {startMatchForm}
        </section>
      )}

      {activeMatch && (() => {
        const waitingSeatIdx = activeMatch.gameRoleNames.findIndex(
          (_, idx) => activeMatch.isPlayerHuman[idx] && (activeMatch.legalMoves[String(idx)]?.length ?? 0) > 0
        );
        const waitingLegals = waitingSeatIdx >= 0 ? activeMatch.legalMoves[String(waitingSeatIdx)] || [] : [];
        const hasInteractiveUi = Boolean(boardHtml && uiScriptText);
        const summaryHref = matchSummaryUrl(activeMatch.spectatorMatchKey);
        const showSummaryLink = Boolean(
          summaryHref &&
            (activeMatch.spectatorPublished || publishTimedOut || Boolean(activeMatch.lastPublishedError))
        );
        const rawFallbackBlock = (
          <>
            {activeMatch.gameRoleNames.map((role, idx) => {
              const moves = activeMatch.legalMoves[String(idx)] || [];
              if (!activeMatch.isPlayerHuman[idx] || moves.length === 0) return null;
              return (
                <div key={role} style={{ marginTop: '0.75rem' }}>
                  <strong>Your turn as {role}:</strong>
                  <div className="ty-moves-grid">
                    {moves.map((move) => (
                      <button
                        type="button"
                        key={move}
                        className="ty-btn"
                        onClick={() => onSelectMove(idx, move)}
                      >
                        {move}
                      </button>
                    ))}
                  </div>
                </div>
              );
            })}
            <h3 style={{ marginTop: '1rem' }}>Current State</h3>
            <pre className="ty-pre">{activeMatch.currentState}</pre>
          </>
        );

        return (
          <section className="ty-card">
            <div className="ty-row-actions" style={{ justifyContent: 'space-between' }}>
              <h2 style={{ margin: 0 }}>
                {activeMatch.gameName} — Step {activeMatch.step}
              </h2>
              <div className="ty-row-actions">
                <StatusBadge
                  tone={toneForStatus(
                    activeMatch.isAborted ? 'aborted' : activeMatch.isCompleted ? 'completed' : 'active'
                  )}
                  label={activeMatch.isAborted ? 'Aborted' : activeMatch.isCompleted ? 'Completed' : 'In Progress'}
                />
                {!activeMatchIsFinished && (
                  <button
                    type="button"
                    className="ty-btn ty-btn-danger ty-btn-sm"
                    onClick={onAbortMatch}
                  >
                    Abort
                  </button>
                )}
              </div>
            </div>

            <p className="ty-mono" style={{ margin: '0.35rem 0 0.5rem', color: 'var(--ggp-text-muted)' }}>
              Match ID: {activeMatch.matchId}
            </p>

            {activeMatchIsFinished && (
              <div className="ty-postmatch-banner" role="region" aria-label="Post-match summary">
                <div className="ty-postmatch-info">
                  <strong>{activeMatch.isAborted ? 'Match Aborted' : 'Match Complete'}</strong>
                  {activeMatch.goalValues && (
                    <span className="ty-postmatch-scores">
                      {activeMatch.gameRoleNames
                        .map((role, idx) => {
                          const player = activeMatch.playerNamesFromHost[idx];
                          const label = player ? `${role} (${player})` : role;
                          return `${label}: ${activeMatch.goalValues?.[idx] ?? 0}`;
                        })
                        .join(' · ')}
                    </span>
                  )}
                </div>
                <div className="ty-row-actions">
                  {showSummaryLink ? (
                    <a className="ty-btn ty-btn-primary" href={summaryHref}>
                      View Post-Match Summary →
                    </a>
                  ) : waitingForSpectatorPublish ? (
                    <span className="ty-postmatch-saving" role="status" aria-live="polite">
                      Saving match summary…
                    </span>
                  ) : null}
                  <button
                    type="button"
                    className="ty-btn"
                    disabled={startingMatch}
                    onClick={onStartMatch}
                  >
                    {startingMatch ? 'Starting…' : 'Play Again'}
                  </button>
                </div>
              </div>
            )}

            {waitingSeatIdx >= 0 && hasInteractiveUi && (
              <p style={{ margin: '0.5rem 0', color: 'var(--ggp-text-muted)' }}>
                Your turn as <strong>{activeMatch.gameRoleNames[waitingSeatIdx]}</strong> — click a highlighted square on the board.
              </p>
            )}

            {boardHtml ? (
              <>
                <SandboxedBoardFrame
                  html={boardHtml}
                  legacyScript={uiScriptText || undefined}
                  legalMoves={waitingLegals}
                  title={`${activeMatch.gameName} board`}
                  onSelectMove={(move) => onSetSelectedMove(move)}
                  onSubmitMove={(move) => {
                    onSetSelectedMove('');
                    if (waitingSeatIdx >= 0) {
                      onSelectMove(waitingSeatIdx, move);
                    }
                  }}
                />

                {hasInteractiveUi && selectedMove && waitingSeatIdx >= 0 && (
                  <div className="ty-row-actions" style={{ marginTop: '0.75rem' }}>
                    <span className="ty-mono">Selected move: <strong>{selectedMove}</strong></span>
                    <button
                      type="button"
                      className="ty-btn ty-btn-primary"
                      onClick={() => {
                        const m = selectedMove;
                        onSetSelectedMove('');
                        onSelectMove(waitingSeatIdx, m);
                      }}
                    >
                      Submit Move
                    </button>
                    <button type="button" className="ty-btn" onClick={() => onSetSelectedMove('')}>
                      Clear
                    </button>
                  </div>
                )}

                {hasInteractiveUi ? (
                  <details style={{ marginTop: '1rem' }}>
                    <summary style={{ cursor: 'pointer', color: 'var(--ggp-text-muted)' }}>
                      Raw moves &amp; GDL state
                    </summary>
                    {rawFallbackBlock}
                  </details>
                ) : (
                  rawFallbackBlock
                )}
              </>
            ) : (
              rawFallbackBlock
            )}
          </section>
        );
      })()}
    </div>
  );
}
