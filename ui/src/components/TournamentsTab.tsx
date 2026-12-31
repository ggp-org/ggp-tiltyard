import {
  AlertBanner,
  DataTable,
  PlayerStatusDot,
  StatusBadge,
  isRealPlayerName,
  type PlayerActivityStatus
} from '@ggp/ui';
import { toneForStatus, type TournamentInfo } from '../types';

interface PlayerActivityLookup {
  getEntry(name: string): { status: PlayerActivityStatus; lastActiveAt: number | null } | null;
}

export interface TournamentsTabProps {
  isAdmin: boolean;
  tournaments: TournamentInfo[];
  selectedTournament: TournamentInfo | null;
  onSelectTournamentId: (id: string | null) => void;
  playerActivity: PlayerActivityLookup;
  tourneyActionInput: string;
  onChangeTourneyActionInput: (val: string) => void;
  tourneyMsg: string;
  tourneyErr: string;
  onClearTourneyMessages: () => void;
  onOpenNewTournament: () => void;
  onUpdateTournamentState: (
    t: TournamentInfo,
    patch: { hasBegun: boolean; hasFinished: boolean },
    successMsg: string
  ) => void;
  onSubmitTourneyAction: (t: TournamentInfo) => void;
}

export function TournamentsTab({
  isAdmin,
  tournaments,
  selectedTournament,
  onSelectTournamentId,
  playerActivity,
  tourneyActionInput,
  onChangeTourneyActionInput,
  tourneyMsg,
  tourneyErr,
  onClearTourneyMessages,
  onOpenNewTournament,
  onUpdateTournamentState,
  onSubmitTourneyAction
}: TournamentsTabProps) {
  return (
    <div role="tabpanel" id="panel-tournaments" aria-labelledby="tab-tournaments">
      <div className="ty-page-head">
        <h1 className="ty-page-title">Tournaments</h1>
        <p className="ty-page-subtitle">
          Scheduled, active, and completed GGP tournaments hosted on Tiltyard.
        </p>
      </div>

      {selectedTournament && (
        <section className="ty-card ty-detail-drawer" aria-label={`Details for ${selectedTournament.name || selectedTournament.id}`}>
          <div className="ty-row-actions" style={{ justifyContent: 'space-between' }}>
            <h2 style={{ margin: 0 }}>{selectedTournament.name || selectedTournament.id}</h2>
            <button type="button" className="ty-btn ty-btn-sm" onClick={() => onSelectTournamentId(null)}>
              Close
            </button>
          </div>
          <p>
            Players:{' '}
            {selectedTournament.players.length === 0
              ? 'None recorded'
              : selectedTournament.players.map((pName, idx) => {
                  const entry = isRealPlayerName(pName) ? playerActivity.getEntry(pName) : null;
                  return (
                    <span key={`${pName}-${idx}`}>
                      {idx > 0 ? ', ' : null}
                      {entry ? (
                        <PlayerStatusDot status={entry.status} lastActiveAt={entry.lastActiveAt} size="sm" />
                      ) : null}
                      {pName}
                    </span>
                  );
                })}
          </p>
          {selectedTournament.displayData?.standings && (
            <>
              <h3>Standings</h3>
              <pre className="ty-pre">
                {selectedTournament.displayData.standings
                  .replace(/<br\s*\/?>/gi, '\n')
                  .split(/\r?\n/)
                  .map((line) => {
                    const cleaned = line.trim();
                    return selectedTournament.hasFinished
                      ? cleaned.replace(/\s*\(in contention\)/gi, '')
                      : cleaned;
                  })
                  .filter(Boolean)
                  .join('\n')}
              </pre>
            </>
          )}
          {selectedTournament.adminActions.length > 0 && (
            <details style={{ marginTop: '0.75rem' }}>
              <summary style={{ cursor: 'pointer', color: 'var(--ggp-text-muted)' }}>
                Technical log ({selectedTournament.adminActions.length} admin actions)
              </summary>
              <pre className="ty-pre" style={{ marginTop: '0.5rem' }}>
                {selectedTournament.adminActions.join('\n')}
              </pre>
            </details>
          )}

          {isAdmin && (
            <div className="ty-admin-section">
              <h4 style={{ margin: '0 0 0.6rem' }}>Admin Controls</h4>
              <div className="ty-row-actions" style={{ marginBottom: '0.75rem' }}>
                {!selectedTournament.hasBegun && !selectedTournament.hasFinished && (
                  <button
                    type="button"
                    className="ty-btn ty-btn-primary ty-btn-sm"
                    onClick={() =>
                      onUpdateTournamentState(
                        selectedTournament,
                        { hasBegun: true, hasFinished: false },
                        `Started ${selectedTournament.name || selectedTournament.id}.`
                      )
                    }
                  >
                    Start Tournament
                  </button>
                )}
                {!selectedTournament.hasFinished && (
                  <button
                    type="button"
                    className="ty-btn ty-btn-sm"
                    onClick={() =>
                      onUpdateTournamentState(
                        selectedTournament,
                        { hasBegun: true, hasFinished: true },
                        `Marked ${selectedTournament.name || selectedTournament.id} finished.`
                      )
                    }
                  >
                    Finish Tournament
                  </button>
                )}
                {selectedTournament.hasFinished && (
                  <button
                    type="button"
                    className="ty-btn ty-btn-sm"
                    onClick={() =>
                      onUpdateTournamentState(
                        selectedTournament,
                        { hasBegun: true, hasFinished: false },
                        `Reopened ${selectedTournament.name || selectedTournament.id}.`
                      )
                    }
                  >
                    Reopen Tournament
                  </button>
                )}
              </div>
              <div className="ty-row-actions">
                <input
                  type="text"
                  aria-label="Tournament admin action"
                  placeholder="Enter admin action..."
                  value={tourneyActionInput}
                  onChange={(e) => onChangeTourneyActionInput(e.target.value)}
                  style={{
                    padding: '0.45rem 0.65rem',
                    border: '1px solid var(--ggp-border)',
                    borderRadius: '6px',
                    background: 'var(--ggp-bg)',
                    color: 'var(--ggp-text)',
                    minWidth: '220px'
                  }}
                />
                <button
                  type="button"
                  className="ty-btn ty-btn-sm"
                  disabled={!tourneyActionInput.trim()}
                  onClick={() => onSubmitTourneyAction(selectedTournament)}
                >
                  Submit Action
                </button>
              </div>
            </div>
          )}
        </section>
      )}

      <section className="ty-card">
        <div className="ty-row-actions" style={{ justifyContent: 'space-between', marginBottom: '0.75rem' }}>
          <h2 style={{ margin: 0 }}>Tournament directory ({tournaments.length})</h2>
          {isAdmin && (
            <button
              type="button"
              className="ty-btn ty-btn-primary ty-btn-sm"
              onClick={onOpenNewTournament}
            >
              + New Tournament
            </button>
          )}
        </div>
        {tourneyMsg && (
          <div style={{ marginBottom: '0.75rem' }} role="status" aria-live="polite">
            <AlertBanner tone="success">{tourneyMsg}</AlertBanner>
          </div>
        )}
        {tourneyErr && (
          <div style={{ marginBottom: '0.75rem' }} role="alert" aria-live="polite">
            <AlertBanner tone="danger">{tourneyErr}</AlertBanner>
          </div>
        )}
        <DataTable<TournamentInfo>
          caption="Tournament directory"
          rows={tournaments}
          rowKey={(t) => t.id}
          emptyMessage="No tournaments found."
          columns={[
            {
              key: 'name',
              header: 'Tournament',
              isRowHeader: true,
              render: (t) => (
                <button
                  type="button"
                  onClick={() => {
                    onSelectTournamentId(t.id);
                    onClearTourneyMessages();
                  }}
                  style={{
                    background: 'none',
                    border: 'none',
                    padding: 0,
                    font: 'inherit',
                    fontWeight: 600,
                    color: 'var(--ggp-accent)',
                    cursor: 'pointer'
                  }}
                >
                  {t.name || t.id}
                </button>
              )
            },
            { key: 'players', header: 'Players', render: (t) => String(t.players.length) },
            {
              key: 'state',
              header: 'State',
              render: (t) => {
                const label = t.hasFinished ? 'completed' : t.hasBegun ? 'active' : 'scheduled';
                return <StatusBadge tone={toneForStatus(label)} label={label} />;
              }
            }
          ]}
        />
      </section>
    </div>
  );
}
