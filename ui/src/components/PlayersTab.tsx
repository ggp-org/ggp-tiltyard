import {
  AlertBanner,
  DataTable,
  PlayerActivityLegend,
  PlayerStatusDot,
  StatusBadge,
  resolveTiltyardAvatarUrl,
  type PlayerActivityStatus
} from '@ggp/ui';
import {
  formatElo,
  toneForPlayerStatus,
  type EnrichedPlayer,
  type PlayerInfo
} from '../types';
import type { PlayerEditorValues } from '../AdminDialogs';

export interface PlayersTabProps {
  auth: {
    user: { email: string; emailVerified: boolean; isAdmin: boolean } | null;
    authEnabled: boolean;
    openSignInModal: () => void;
    resendVerificationEmail: () => Promise<void>;
  };
  selectedPlayer: EnrichedPlayer | null;
  onSelectPlayerName: (name: string | null) => void;
  filteredPlayers: EnrichedPlayer[];
  playerBusyName: string | null;
  myPlayersOnly: boolean;
  onToggleMyPlayersOnly: (checked: boolean) => void;
  activeFirst: boolean;
  onToggleActiveFirst: (checked: boolean) => void;
  playerFilter: string;
  onChangePlayerFilter: (val: string) => void;
  verifyMsg: string;
  onSetVerifyMsg: (msg: string) => void;
  playerActionMsg: string;
  playerActionErr: string;
  onClearPlayerMessages: () => void;
  onOpenCreatePlayer: () => void;
  onOpenEditPlayer: (player: PlayerInfo) => void;
  onQuickUpdatePlayer: (player: PlayerInfo, patch: Partial<PlayerEditorValues>, successMsg: string) => void;
  onPingPlayer: (player: PlayerInfo) => void;
  onUploadAvatar: (player: PlayerInfo, file: File) => void;
}

export function PlayersTab({
  auth,
  selectedPlayer,
  onSelectPlayerName,
  filteredPlayers,
  playerBusyName,
  myPlayersOnly,
  onToggleMyPlayersOnly,
  activeFirst,
  onToggleActiveFirst,
  playerFilter,
  onChangePlayerFilter,
  verifyMsg,
  onSetVerifyMsg,
  playerActionMsg,
  playerActionErr,
  onClearPlayerMessages,
  onOpenCreatePlayer,
  onOpenEditPlayer,
  onQuickUpdatePlayer,
  onPingPlayer,
  onUploadAvatar
}: PlayersTabProps) {
  return (
    <div role="tabpanel" id="panel-players" aria-labelledby="tab-players">
      <div className="ty-page-head">
        <h1 className="ty-page-title">Registered Players</h1>
        <p className="ty-page-subtitle">
          Active players are currently reachable for scheduled matches; inactive players are paused or offline. Sign in to register or reactivate your bot.
        </p>
      </div>

      {selectedPlayer && (
        <section className="ty-card ty-detail-drawer" aria-label={`Details for ${selectedPlayer.name}`}>
          <div className="ty-row-actions" style={{ justifyContent: 'space-between' }}>
            <h2 style={{ margin: 0, display: 'inline-flex', alignItems: 'center' }}>
              <PlayerStatusDot
                status={selectedPlayer.activityStatus}
                lastActiveAt={selectedPlayer.resolvedLastActiveAt}
              />
              <img
                className="ty-avatar"
                src={resolveTiltyardAvatarUrl(selectedPlayer.imageURL, selectedPlayer.name) ?? selectedPlayer.imageURL}
                alt=""
                onError={(e) => {
                  const fallback = `/api/players/${encodeURIComponent(selectedPlayer.name)}/avatar.svg`;
                  if (e.currentTarget.getAttribute('src') !== fallback) {
                    e.currentTarget.src = fallback;
                  }
                }}
              />
              {selectedPlayer.name}
            </h2>
            <button type="button" className="ty-btn ty-btn-sm" onClick={() => onSelectPlayerName(null)}>
              Close
            </button>
          </div>
          <div className="ty-owner-grid">
            <div>
              Status:{' '}
              <StatusBadge tone={toneForPlayerStatus(selectedPlayer)} label={selectedPlayer.statusLabel} />
            </div>
            <div>Elo Rating: <strong>{selectedPlayer.elo != null ? formatElo(selectedPlayer.elo) : '—'}</strong></div>
            <div>Agon Skill: <strong>{selectedPlayer.agon != null ? selectedPlayer.agon.toFixed(3) : '—'}</strong></div>
            <div>GDL Version: <strong>{selectedPlayer.gdlVersion || '—'}</strong></div>
            <div>Tournament: <strong>{selectedPlayer.isRegisteredForTourney ? 'Registered' : '—'}</strong></div>
          </div>
          <p style={{ marginTop: '0.65rem' }}>
            <a
              href={`https://www.ggp.org/view/tiltyard/players/${encodeURIComponent(selectedPlayer.name)}/`}
            >
              View historical stats &amp; match record →
            </a>
          </p>
          {selectedPlayer.visibleWebsite && (
            <p>
              Website:{' '}
              <a href={selectedPlayer.visibleWebsite} target="_blank" rel="noopener noreferrer">
                {selectedPlayer.visibleWebsite}
              </a>
            </p>
          )}
          {(selectedPlayer.canManage ?? selectedPlayer.isOwner) && selectedPlayer.visibleEmail && (
            <p>Contact: {selectedPlayer.visibleEmail}</p>
          )}

          {(selectedPlayer.canManage ?? selectedPlayer.isOwner) && (
            <div className="ty-admin-section">
              <h4 style={{ margin: '0 0 0.6rem' }}>
                {selectedPlayer.isOwner ? 'Owner Controls' : 'Admin Controls'}
              </h4>
              <div className="ty-row-actions" style={{ marginBottom: '0.75rem' }}>
                <button
                  type="button"
                  className="ty-btn ty-btn-primary ty-btn-sm"
                  disabled={playerBusyName === selectedPlayer.name}
                  onClick={() => onOpenEditPlayer(selectedPlayer)}
                >
                  Edit Settings
                </button>
                <button
                  type="button"
                  className="ty-btn ty-btn-sm"
                  disabled={playerBusyName === selectedPlayer.name}
                  onClick={() =>
                    onQuickUpdatePlayer(
                      selectedPlayer,
                      { isEnabled: !selectedPlayer.isEnabled },
                      `${selectedPlayer.name} is now ${!selectedPlayer.isEnabled ? 'active' : 'inactive'}.`
                    )
                  }
                >
                  {selectedPlayer.isEnabled ? 'Set Inactive' : 'Activate'}
                </button>
                <button
                  type="button"
                  className="ty-btn ty-btn-sm"
                  disabled={playerBusyName === selectedPlayer.name}
                  onClick={() =>
                    onQuickUpdatePlayer(
                      selectedPlayer,
                      { isRegisteredForTourney: !selectedPlayer.isRegisteredForTourney },
                      `${selectedPlayer.name} ${!selectedPlayer.isRegisteredForTourney ? 'registered for' : 'withdrawn from'} tournaments.`
                    )
                  }
                >
                  {selectedPlayer.isRegisteredForTourney
                    ? 'Withdraw from Tournament'
                    : 'Register for Tournament'}
                </button>
                <button
                  type="button"
                  className="ty-btn ty-btn-sm"
                  disabled={playerBusyName === selectedPlayer.name || !selectedPlayer.theURL}
                  onClick={() => onPingPlayer(selectedPlayer)}
                >
                  {playerBusyName === selectedPlayer.name ? 'Working…' : 'Ping Player'}
                </button>
                <label className="ty-btn ty-btn-sm ty-file-btn">
                  Upload Avatar
                  <input
                    type="file"
                    aria-label={`Upload avatar for ${selectedPlayer.name}`}
                    accept="image/png,image/jpeg,image/webp"
                    disabled={playerBusyName === selectedPlayer.name}
                    onChange={(e) => {
                      const file = e.target.files?.[0];
                      e.currentTarget.value = '';
                      if (file) onUploadAvatar(selectedPlayer, file);
                    }}
                  />
                </label>
              </div>

              <div className="ty-owner-grid">
                <div>
                  Endpoint URL:{' '}
                  <span className="ty-mono">{selectedPlayer.theURL || 'Not configured'}</span>
                </div>
                <div>Pingable: <strong>{selectedPlayer.isPingable ? 'Yes' : 'No'}</strong></div>
                <div>Country: <strong>{selectedPlayer.countryCode || '—'}</strong></div>
                <div>
                  Strikes: <strong>{selectedPlayer.strikes ?? 0}</strong> (ping:{' '}
                  {selectedPlayer.pingStrikes ?? 0})
                </div>
                {selectedPlayer.infoError && (
                  <div>
                    Last Ping Error: <strong>{selectedPlayer.infoError}</strong>
                  </div>
                )}
              </div>

              {selectedPlayer.infoFull && (
                <details style={{ marginTop: '0.5rem' }}>
                  <summary style={{ cursor: 'pointer', color: 'var(--ggp-text-muted)' }}>
                    Raw Info Response
                  </summary>
                  <pre className="ty-pre">{selectedPlayer.infoFull}</pre>
                </details>
              )}
            </div>
          )}
        </section>
      )}

      <section className="ty-card">
        <div className="ty-row-actions" style={{ justifyContent: 'space-between', marginBottom: '0.75rem' }}>
          <div className="ty-row-actions" style={{ gap: '0.75rem' }}>
            <h2 style={{ margin: 0 }}>Directory ({filteredPlayers.length})</h2>
            <PlayerActivityLegend />
          </div>
          <div className="ty-players-controls">
            {auth.user ? (
              <button
                type="button"
                className="ty-btn ty-btn-primary ty-btn-sm"
                disabled={!auth.user.emailVerified && !auth.user.isAdmin}
                title={
                  !auth.user.emailVerified && !auth.user.isAdmin
                    ? 'Verify your email address first to register players.'
                    : 'Register a new player'
                }
                onClick={onOpenCreatePlayer}
              >
                + Register Player
              </button>
            ) : (
              auth.authEnabled && (
                <button
                  type="button"
                  className="ty-btn ty-btn-sm"
                  onClick={auth.openSignInModal}
                >
                  Sign in to manage players
                </button>
              )
            )}
            {auth.user && (
              <label className="ty-toggle-label">
                <input
                  type="checkbox"
                  checked={myPlayersOnly}
                  onChange={(e) => onToggleMyPlayersOnly(e.target.checked)}
                />
                My players only
              </label>
            )}
            <label className="ty-toggle-label">
              <input
                type="checkbox"
                checked={activeFirst}
                onChange={(e) => onToggleActiveFirst(e.target.checked)}
              />
              Active first
            </label>
            <input
              type="search"
              placeholder="Filter players..."
              aria-label="Filter players"
              value={playerFilter}
              onChange={(e) => onChangePlayerFilter(e.target.value)}
              style={{
                padding: '0.45rem 0.65rem',
                border: '1px solid var(--ggp-border)',
                borderRadius: '6px',
                background: 'var(--ggp-bg)',
                color: 'var(--ggp-text)'
              }}
            />
          </div>
        </div>

        {auth.user && !auth.user.emailVerified && !auth.user.isAdmin && (
          <div style={{ marginBottom: '0.75rem' }} role="status" aria-live="polite">
            <AlertBanner tone="warning">
              <strong>Email verification required:</strong> Verify your email address to register or edit
              players.{' '}
              <button
                type="button"
                className="ggp-auth-text-btn"
                onClick={() => {
                  onSetVerifyMsg('');
                  void auth
                    .resendVerificationEmail()
                    .then(() => onSetVerifyMsg('Verification email sent.'))
                    .catch((err: unknown) =>
                      onSetVerifyMsg(err instanceof Error ? err.message : 'Could not send email.')
                    );
                }}
              >
                Resend verification email
              </button>
              {verifyMsg ? ` — ${verifyMsg}` : ''}
            </AlertBanner>
          </div>
        )}

        {playerActionMsg && (
          <div style={{ marginBottom: '0.75rem' }} role="status" aria-live="polite">
            <AlertBanner tone="success">{playerActionMsg}</AlertBanner>
          </div>
        )}
        {playerActionErr && (
          <div style={{ marginBottom: '0.75rem' }} role="alert" aria-live="polite">
            <AlertBanner tone="danger">{playerActionErr}</AlertBanner>
          </div>
        )}

        <DataTable<EnrichedPlayer>
          caption="Tiltyard registered players directory"
          rows={filteredPlayers}
          rowKey={(p) => p.name}
          emptyMessage={
            myPlayersOnly
              ? 'No players owned by your account yet. Click "+ Register Player" to add one.'
              : 'No players match your filter.'
          }
          defaultSort={{ key: 'agon', direction: 'desc' }}
          priorityComparator={(a, b, sort) => {
            if (!activeFirst || sort?.key === 'status') return 0;
            const rank = (s: PlayerActivityStatus) => (s === 'active' ? 0 : s === 'recent' ? 1 : 2);
            return rank(a.activityStatus) - rank(b.activityStatus);
          }}
          tieBreakComparator={(a, b) => {
            if (a.agon !== b.agon) {
              if (a.agon == null) return 1;
              if (b.agon == null) return -1;
              return b.agon - a.agon;
            }
            if (a.elo !== b.elo) {
              if (a.elo == null) return 1;
              if (b.elo == null) return -1;
              return b.elo - a.elo;
            }
            return a.name.localeCompare(b.name);
          }}
          columns={[
            {
              key: 'name',
              header: 'Player',
              isRowHeader: true,
              sortValue: (p) => p.name,
              sortType: 'text',
              defaultSortDirection: 'asc',
              render: (p) => (
                <button
                  type="button"
                  onClick={() => {
                    onSelectPlayerName(p.name);
                    onClearPlayerMessages();
                    window.scrollTo({ top: 0, behavior: 'smooth' });
                  }}
                  className="ggp-player-inline"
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
                  <PlayerStatusDot
                    status={p.activityStatus}
                    lastActiveAt={p.resolvedLastActiveAt}
                  />
                  <img
                    className="ty-avatar"
                    src={
                      resolveTiltyardAvatarUrl(p.thumbURL || p.imageURL, p.name, {
                        upgradeThumbSize: true
                      }) ?? p.thumbURL
                    }
                    alt=""
                    loading="lazy"
                    onError={(e) => {
                      const fallback = `/api/players/${encodeURIComponent(p.name)}/avatar.svg`;
                      if (e.currentTarget.getAttribute('src') !== fallback) {
                        e.currentTarget.src = fallback;
                      }
                    }}
                  />
                  <span>{p.name}</span>
                </button>
              )
            },
            {
              key: 'agon',
              header: 'Agon',
              align: 'end',
              sortValue: (p) => p.agon,
              sortType: 'number',
              defaultSortDirection: 'desc',
              render: (p) => (p.agon != null ? p.agon.toFixed(3) : '—')
            },
            {
              key: 'elo',
              header: 'Elo',
              align: 'end',
              sortValue: (p) => p.elo,
              sortType: 'number',
              defaultSortDirection: 'desc',
              render: (p) => (p.elo != null ? formatElo(p.elo) : '—')
            },
            {
              key: 'gdl',
              header: 'GDL',
              sortValue: (p) => p.gdlVersion || null,
              sortType: 'text',
              defaultSortDirection: 'asc',
              render: (p) => p.gdlVersion || '—'
            },
            {
              key: 'status',
              header: 'Status',
              sortValue: (p) =>
                `${p.activityStatus === 'active' ? 0 : p.activityStatus === 'recent' ? 1 : 2}:${p.statusLabel}`,
              sortType: 'text',
              defaultSortDirection: 'asc',
              render: (p) => <StatusBadge tone={toneForPlayerStatus(p)} label={p.statusLabel} />
            },
            {
              key: 'tourney',
              header: 'Tournament',
              sortValue: (p) => (p.isRegisteredForTourney ? 1 : 0),
              sortType: 'number',
              defaultSortDirection: 'desc',
              render: (p) => (p.isRegisteredForTourney ? 'Registered' : '—')
            }
          ]}
        />
      </section>
    </div>
  );
}
