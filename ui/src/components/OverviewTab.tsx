import {
  DataTable,
  MetricCard,
  PlayerStatusDot,
  StatusBadge,
  getMatchLifecycleStatus,
  isRealPlayerName,
  type PlayerActivityStatus
} from '@ggp/ui';
import {
  matchSummaryUrl,
  toneForStatus,
  type HealthInfo,
  type MatchSummary,
  type TabKey
} from '../types';

interface PlayerActivityLookup {
  getEntry(name: string): { status: PlayerActivityStatus; lastActiveAt: number | null } | null;
}

export interface OverviewTabProps {
  health: HealthInfo | null;
  dashboardLoaded: boolean;
  playerCount: number;
  activePlayers: number;
  tournamentCount: number;
  activeTournaments: number;
  finishedTournaments: number;
  matches: MatchSummary[];
  playerActivity: PlayerActivityLookup;
  onNavigateTab: (tab: TabKey) => void;
}

export function OverviewTab({
  health,
  dashboardLoaded,
  playerCount,
  activePlayers,
  tournamentCount,
  activeTournaments,
  finishedTournaments,
  matches,
  playerActivity,
  onNavigateTab
}: OverviewTabProps) {
  return (
    <div role="tabpanel" id="panel-overview" aria-labelledby="tab-overview">
      <div className="ty-page-head">
        <h1 className="ty-page-title">Tiltyard Arena</h1>
        <p className="ty-page-subtitle">
          Continuous GGP match server, tournaments, and hosted human-vs-AI play.
        </p>
      </div>
      <div className="ty-metrics">
        <MetricCard
          label="Service Status"
          value={health ? (health.status === 'ok' ? 'Healthy' : 'Degraded') : '—'}
          detail={health?.status === 'ok' ? 'Signed match hosting ready' : 'Checking status…'}
        />
        <MetricCard
          label="Scheduler"
          value={
            !health
              ? '—'
              : !health.schedulerDrained
                ? 'Running'
                : health.schedulerDrainedExceptTournament
                  ? 'Tournaments Only'
                  : 'Paused'
          }
          detail={
            !health
              ? 'Checking scheduler…'
              : !health.schedulerDrained
                ? 'Accepting scheduled & tournament matches'
                : health.schedulerDrainedExceptTournament
                  ? 'Only tournament matches scheduled'
                  : 'Paused by admin'
          }
        />
        <MetricCard
          label="Registered Players"
          value={dashboardLoaded ? playerCount : '—'}
          detail={dashboardLoaded ? `${activePlayers} active` : 'Loading players…'}
        />
        <MetricCard
          label="Tournaments"
          value={dashboardLoaded ? tournamentCount : '—'}
          detail={
            dashboardLoaded
              ? `${activeTournaments} active · ${finishedTournaments} completed`
              : 'Loading tournaments…'
          }
        />
      </div>

      <section className="ty-card">
        <h2>Tiltyard Host Identity</h2>
        <p className="ty-page-subtitle" style={{ marginTop: '-0.35rem', marginBottom: '0.5rem' }}>
          SHA-1 public-key fingerprint used by players and spectators to verify cryptographically signed match transcripts.
        </p>
        <p className="ty-mono">{health?.hostId || '90bd08a7df7b8113a45f1e537c1853c3974006b2'}</p>
        <div className="ty-row-actions">
          <button
            type="button"
            className="ty-btn ty-btn-primary"
            onClick={() => onNavigateTab('play')}
          >
            Start Guest Match
          </button>
          <button
            type="button"
            className="ty-btn"
            onClick={() => onNavigateTab('players')}
          >
            Browse Players
          </button>
          <button
            type="button"
            className="ty-btn"
            onClick={() => onNavigateTab('tournaments')}
          >
            View Tournaments
          </button>
          <a className="ty-btn" href="https://www.ggp.org/developers/players.html">
            Bot Developer Guide →
          </a>
        </div>
      </section>

      <section className="ty-card">
        <DataTable<MatchSummary>
          caption={`Active & Recent Hosted Matches (${matches.length})`}
          rows={matches}
          rowKey={(m) => m.matchKey}
          loading={!dashboardLoaded}
          emptyMessage="No active hosted matches right now. Start one from the Play tab!"
          columns={[
            { key: 'game', header: 'Game', isRowHeader: true, render: (m) => m.gameName },
            {
              key: 'players',
              header: 'Players',
              render: (m) => (
                <span>
                  {m.playerNames.map((name, idx) => {
                    const entry = isRealPlayerName(name) ? playerActivity.getEntry(name) : null;
                    return (
                      <span key={`${name}-${idx}`}>
                        {idx > 0 ? ' vs ' : null}
                        {entry ? (
                          <PlayerStatusDot status={entry.status} lastActiveAt={entry.lastActiveAt} size="sm" />
                        ) : null}
                        {name}
                      </span>
                    );
                  })}
                </span>
              )
            },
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
              key: 'summary',
              header: 'Summary',
              align: 'end',
              render: (m) => {
                const href = matchSummaryUrl(m.spectatorMatchKey);
                return href ? <a href={href}>View match →</a> : '—';
              }
            }
          ]}
        />
      </section>
    </div>
  );
}
