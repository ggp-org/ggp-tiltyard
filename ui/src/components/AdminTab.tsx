import { AlertBanner, DataTable, MetricCard, StatusBadge, getMatchLifecycleStatus } from '@ggp/ui';
import {
  toneForStatus,
  type AdminSummary,
  type MatchSummary,
  type SchedulerState,
  type TabKey
} from '../types';

export interface AdminTabProps {
  auth: {
    user: { email: string; isAdmin: boolean } | null;
    authEnabled: boolean;
    openSignInModal: () => void;
  };
  adminSummary: AdminSummary | null;
  playersCount: number;
  tournamentsCount: number;
  matches: MatchSummary[];
  scheduler: SchedulerState;
  adminBusy: boolean;
  adminMsg: string;
  adminErr: string;
  onSetScheduler: (next: SchedulerState, successMsg: string) => void;
  onRunSchedulerCheck: () => void;
  onOpenNewTournament: () => void;
  onNavigateTab: (tab: TabKey, hashSuffix?: string) => void;
  onAdminAbortMatch: (matchKey: string) => void;
  onGoToMyPlayers: () => void;
}

export function AdminTab({
  auth,
  adminSummary,
  playersCount,
  tournamentsCount,
  matches,
  scheduler,
  adminBusy,
  adminMsg,
  adminErr,
  onSetScheduler,
  onRunSchedulerCheck,
  onOpenNewTournament,
  onNavigateTab,
  onAdminAbortMatch,
  onGoToMyPlayers
}: AdminTabProps) {
  return (
    <div role="tabpanel" id="panel-admin" aria-labelledby="tab-admin">
      <div className="ty-page-head">
        <h1 className="ty-page-title">Administration Console</h1>
        <p className="ty-page-subtitle">
          Scheduler controls, tournament management, and match moderation.
        </p>
      </div>
      {!auth.user ? (
        <section className="ty-card">
          <h2>Sign in required</h2>
          <AlertBanner tone="info">
            <strong>Sign-in is optional:</strong> Public browsing and casual human play work without sign-in.
            Sign in with an administrator account to control the scheduler, manage tournaments, or moderate
            matches.
          </AlertBanner>
          <div style={{ marginTop: '0.9rem' }}>
            <button
              type="button"
              className="ty-btn ty-btn-primary"
              disabled={!auth.authEnabled}
              onClick={auth.openSignInModal}
            >
              Sign in as Admin
            </button>
          </div>
        </section>
      ) : !auth.user.isAdmin ? (
        <section className="ty-card">
          <h2>Administrator access required</h2>
          <AlertBanner tone="info">
            You are signed in as <strong>{auth.user.email}</strong>. Administrator privileges are required for
            scheduler controls and tournament creation. You can register and manage your own players from the
            Players tab.
          </AlertBanner>
          <div style={{ marginTop: '0.9rem' }}>
            <button type="button" className="ty-btn" onClick={onGoToMyPlayers}>
              Go to My Players
            </button>
          </div>
        </section>
      ) : (
        <>
          {adminMsg && (
            <div style={{ marginBottom: '0.75rem' }} role="status" aria-live="polite">
              <AlertBanner tone="success">{adminMsg}</AlertBanner>
            </div>
          )}
          {adminErr && (
            <div style={{ marginBottom: '0.75rem' }} role="alert" aria-live="polite">
              <AlertBanner tone="danger">{adminErr}</AlertBanner>
            </div>
          )}

          <div className="ty-metrics">
            <MetricCard
              label="Active Players"
              value={adminSummary ? `${adminSummary.activePlayers} / ${adminSummary.totalPlayers}` : playersCount}
              detail={
                adminSummary
                  ? `${adminSummary.erroredPlayers} with ping errors`
                  : 'Loading summary…'
              }
            />
            <MetricCard
              label="Tournament Registered"
              value={adminSummary ? adminSummary.tourneyRegisteredPlayers : '—'}
              detail="Active players opted in"
            />
            <MetricCard
              label="Active Matches"
              value={adminSummary ? adminSummary.activeMatches : matches.filter((m) => !m.isCompleted && !m.isAborted).length}
              detail={`${matches.length} recent hosted`}
            />
            <MetricCard
              label="Tournaments"
              value={adminSummary ? adminSummary.totalTournaments : tournamentsCount}
              detail={
                adminSummary
                  ? `${adminSummary.activeTournaments} active · ${adminSummary.scheduledTournaments} scheduled`
                  : 'Loading…'
              }
            />
          </div>

          <section className="ty-card">
            <h2>Scheduler Controls</h2>
            <p>
              Current mode:{' '}
              <StatusBadge
                tone={!scheduler.isDrained ? 'success' : 'info'}
                label={
                  !scheduler.isDrained
                    ? 'Running'
                    : scheduler.isDrainedExceptTournament
                      ? 'Tournaments Only'
                      : 'Paused'
                }
              />
            </p>
            <div className="ty-row-actions">
              <button
                type="button"
                className="ty-btn ty-btn-primary ty-btn-sm"
                disabled={adminBusy}
                onClick={() =>
                  onSetScheduler(
                    { isDrained: false, isDrainedExceptTournament: false },
                    'Scheduler unpaused (running all matches).'
                  )
                }
              >
                Unpause Scheduler (Run All)
              </button>
              <button
                type="button"
                className="ty-btn ty-btn-sm"
                disabled={adminBusy}
                onClick={() =>
                  onSetScheduler(
                    { isDrained: true, isDrainedExceptTournament: true },
                    'Scheduler set to tournaments-only mode.'
                  )
                }
              >
                Tournaments Only
              </button>
              <button
                type="button"
                className="ty-btn ty-btn-sm"
                disabled={adminBusy}
                onClick={() =>
                  onSetScheduler(
                    { isDrained: true, isDrainedExceptTournament: false },
                    'Scheduler paused (drained).'
                  )
                }
              >
                Pause Scheduler (Drain)
              </button>
              <button
                type="button"
                className="ty-btn ty-btn-sm"
                disabled={adminBusy}
                onClick={onRunSchedulerCheck}
              >
                Run Scheduling Check
              </button>
            </div>
          </section>

          <section className="ty-card">
            <div className="ty-row-actions" style={{ justifyContent: 'space-between', marginBottom: '0.75rem' }}>
              <h2 style={{ margin: 0 }}>Tournaments &amp; Players</h2>
              <button
                type="button"
                className="ty-btn ty-btn-primary ty-btn-sm"
                onClick={onOpenNewTournament}
              >
                + Create Tournament
              </button>
            </div>
            <p style={{ marginTop: 0 }}>
              Signed in as admin <strong>{auth.user.email}</strong>. You can edit, ping, activate, or deactivate
              any registered player from the Players tab.
            </p>
            <div className="ty-row-actions">
              <button
                type="button"
                className="ty-btn ty-btn-sm"
                onClick={() => onNavigateTab('players')}
              >
                Manage Players
              </button>
              <button
                type="button"
                className="ty-btn ty-btn-sm"
                onClick={() => onNavigateTab('tournaments')}
              >
                Manage Tournaments
              </button>
            </div>
          </section>

          <section className="ty-card">
            <DataTable<MatchSummary>
              caption="Hosted Matches Moderation"
              rows={matches}
              rowKey={(m) => m.matchKey}
              emptyMessage="No hosted matches right now."
              columns={[
                { key: 'game', header: 'Game', isRowHeader: true, render: (m) => m.gameName },
                { key: 'players', header: 'Players', render: (m) => m.playerNames.join(' vs ') },
                { key: 'step', header: 'Step', render: (m) => String(m.step) },
                {
                  key: 'status',
                  header: 'Status',
                  render: (m) => {
                    const lifecycle = getMatchLifecycleStatus(m);
                    const label = lifecycle === 'in_progress' ? 'active' : lifecycle;
                    return <StatusBadge tone={toneForStatus(label)} label={label} />;
                  }
                },
                {
                  key: 'actions',
                  header: 'Action',
                  render: (m) =>
                    !m.isCompleted && !m.isAborted ? (
                      <button
                        type="button"
                        className="ty-btn ty-btn-danger ty-btn-sm"
                        disabled={adminBusy}
                        onClick={() => onAdminAbortMatch(m.matchKey)}
                      >
                        Abort
                      </button>
                    ) : (
                      '—'
                    )
                }
              ]}
            />
          </section>
        </>
      )}
    </div>
  );
}
