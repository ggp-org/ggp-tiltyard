import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertBanner,
  AppShell,
  DataTable,
  MetricCard,
  PlayerActivityLegend,
  PlayerStatusDot,
  SandboxedBoardFrame,
  StatusBadge,
  cachedFetchJson,
  cachedFetchText,
  gdlStateToXml,
  getMatchLifecycleStatus,
  isRealPlayerName,
  peekCachedJson,
  renderGameState,
  resolveTiltyardAvatarUrl,
  useBugReportModal,
  useGgpAuth,
  usePlayerActivityMap,
  type PlayerActivityStatus,
  type StatusTone
} from '@ggp/ui';
import {
  CreateTournamentDialog,
  PlayerEditorDialog,
  type CreateTournamentValues,
  type PlayerEditorValues
} from './AdminDialogs';

type TabKey = 'overview' | 'play' | 'players' | 'tournaments' | 'admin';

interface HealthInfo {
  status: string;
  signingKeySource: string;
  hostId: string;
  schedulerDrained: boolean;
  schedulerDrainedExceptTournament?: boolean;
  activeMatches: number;
}

interface SchedulerState {
  isDrained: boolean;
  isDrainedExceptTournament: boolean;
}

interface AdminSummary {
  totalPlayers: number;
  activePlayers: number;
  tourneyRegisteredPlayers: number;
  erroredPlayers: number;
  totalTournaments: number;
  activeTournaments: number;
  scheduledTournaments: number;
  finishedTournaments: number;
  activeMatches: number;
  scheduler: SchedulerState;
  signingKeySource: string;
  hostId: string;
  adminEmail: string;
}

interface PlayerInfo {
  name: string;
  isEnabled: boolean;
  isPingable: boolean;
  isRegisteredForTourney: boolean;
  gdlVersion: string;
  visibleEmail: string;
  visibleWebsite: string;
  exponentURL?: string;
  exponentVizURL?: string;
  infoStatus: string;
  lastActiveAt?: number;
  activityState?: string;
  imageURL: string;
  thumbURL: string;
  isOwner: boolean;
  canManage?: boolean;
  theURL?: string;
  countryCode?: string;
  infoError?: string;
  infoFull?: string;
  strikes?: number;
  pingStrikes?: number;
}

const EMPTY_PLAYER_FORM: PlayerEditorValues = {
  name: '',
  theURL: '',
  gdlVersion: 'GDLv1',
  isEnabled: true,
  isPingable: true,
  isRegisteredForTourney: false,
  visibleWebsite: '',
  visibleEmail: '',
  countryCode: '',
  exponentURL: '',
  exponentVizURL: ''
};

function playerToEditorValues(p: PlayerInfo): PlayerEditorValues {
  return {
    name: p.name,
    theURL: p.theURL ?? '',
    gdlVersion: p.gdlVersion || 'GDLv1',
    isEnabled: p.isEnabled,
    isPingable: p.isPingable,
    isRegisteredForTourney: p.isRegisteredForTourney,
    visibleWebsite: p.visibleWebsite ?? '',
    visibleEmail: p.visibleEmail ?? '',
    countryCode: p.countryCode ?? '',
    exponentURL: p.exponentURL ?? '',
    exponentVizURL: p.exponentVizURL ?? ''
  };
}

interface OverallStats {
  eloRank?: Record<string, number>;
  agonScaledSkill?: Record<string, number>;
  lastPlayed?: Record<string, number>;
}

interface EnrichedPlayer extends PlayerInfo {
  elo: number | null;
  agon: number | null;
  statusLabel: string;
  activityStatus: PlayerActivityStatus;
  resolvedLastActiveAt: number | null;
}

const OVERALL_STATS_URL =
  'https://database.ggp.org/statistics/90bd08a7df7b8113a45f1e537c1853c3974006b2/overall';

const KNOWN_ACTIVE_STATUSES = new Set(['available', 'busy', 'waiting', 'error', 'active']);

function playerStatusLabel(p: PlayerInfo): string {
  if (!p.isEnabled) return 'inactive';
  const normalized = (p.infoStatus || '').trim().toLowerCase();
  if (KNOWN_ACTIVE_STATUSES.has(normalized)) return normalized;
  return 'active';
}

function toneForPlayerStatus(p: PlayerInfo): StatusTone {
  if (!p.isEnabled) return 'info';
  const label = playerStatusLabel(p);
  if (label === 'error') return 'danger';
  if (label === 'busy' || label === 'waiting') return 'info';
  return 'success';
}

interface TournamentInfo {
  id: string;
  name: string;
  hasBegun: boolean;
  hasFinished: boolean;
  players: string[];
  adminActions: string[];
  displayData?: {
    standings?: string;
    standingsHistory?: string[];
  };
}

interface GameMeta {
  gameName?: string;
  numRoles?: number;
  version?: number;
  stylesheet?: string;
  user_interface?: string;
  roleNames?: string[];
}

function formatElo(val: number): string {
  const rounded = Math.round(val);
  return String(Object.is(rounded, -0) ? 0 : rounded);
}

interface MatchSummary {
  matchKey: string;
  matchId: string;
  gameName: string;
  gameMetaURL: string;
  step: number;
  isCompleted: boolean;
  isAborted: boolean;
  playerNames: string[];
  createdAt: string;
  lastMoveAt?: number;
  spectatorMatchKey?: string;
}

interface MatchSnapshot {
  matchKey: string;
  matchId: string;
  gameMetaURL: string;
  gameName: string;
  step: number;
  isCompleted: boolean;
  isAborted: boolean;
  gameRoleNames: string[];
  playerNamesFromHost: string[];
  isPlayerHuman: boolean[];
  waitingForSeat: boolean[];
  currentState: string;
  goalValues?: number[];
  legalMoves: Record<string, string[]>;
  spectatorMatchKey?: string;
  spectatorPublished?: boolean;
  lastPublishedError?: string;
}

const TABS: { key: TabKey; label: string }[] = [
  { key: 'overview', label: 'Overview' },
  { key: 'play', label: 'Play' },
  { key: 'players', label: 'Players' },
  { key: 'tournaments', label: 'Tournaments' },
  { key: 'admin', label: 'Admin' }
];

function formatSeatSummary(choices: string[]): string {
  return choices
    .map((c) => {
      if (c === 'human' || !c) return 'Human';
      if (c === 'random') return 'Random';
      if (c.startsWith('tiltyard://')) return c.slice('tiltyard://'.length);
      return c;
    })
    .join(' vs ');
}

function matchSummaryUrl(spectatorMatchKey?: string): string {
  const key = (spectatorMatchKey || '').trim();
  if (!key) return '';
  return `https://www.ggp.org/view/tiltyard/matches/${encodeURIComponent(key)}/`;
}

function toneForStatus(status: string): StatusTone {
  const s = (status || '').toLowerCase();
  if (s === 'available' || s === 'ok' || s === 'completed') return 'success';
  if (s === 'error' || s === 'aborted') return 'danger';
  if (s === 'abandoned') return 'neutral';
  return 'info';
}

function readSeatTokenFromHash(): string {
  const hash = window.location.hash.replace(/^#/, '');
  const match = hash.match(/seatToken=([^&]+)/);
  return match ? decodeURIComponent(match[1]) : '';
}

function parseHashParams(): {
  tab: TabKey | null;
  game: string;
  autostart: boolean;
  mine: boolean;
  seatToken: string;
} {
  const raw = window.location.hash.replace(/^#/, '');
  const parts = raw.split('&').filter(Boolean);
  const first = parts[0] ?? '';
  const tab: TabKey | null =
    first === 'play' || first === 'players' || first === 'tournaments' || first === 'admin' || first === 'overview'
      ? first
      : null;
  let game = '';
  let autostart = false;
  let mine = false;
  let seatToken = '';
  for (let i = tab ? 1 : 0; i < parts.length; i++) {
    const part = parts[i] ?? '';
    const eqIdx = part.indexOf('=');
    const key = eqIdx >= 0 ? part.slice(0, eqIdx) : part;
    const val = eqIdx >= 0 ? decodeURIComponent(part.slice(eqIdx + 1)) : '';
    if (key === 'game') game = val.trim();
    else if (key === 'autostart') autostart = val === '1' || val.toLowerCase() === 'true' || eqIdx < 0;
    else if (key === 'mine') mine = val === '1' || val.toLowerCase() === 'true' || eqIdx < 0;
    else if (key === 'seatToken') seatToken = val;
  }
  return { tab, game, autostart, mine, seatToken };
}

function TiltyardNotFoundBugButton() {
  const { openBugReportModal } = useBugReportModal();
  return (
    <button
      type="button"
      className="ty-btn"
      onClick={() => openBugReportModal({ repo: 'ggp-org/ggp-tiltyard', fields: { area: 'Other' } })}
    >
      File a bug
    </button>
  );
}

export function App() {
  const auth = useGgpAuth();
  const [activeTab, setActiveTab] = useState<TabKey>('overview');
  const [health, setHealth] = useState<HealthInfo | null>(null);
  const [scheduler, setScheduler] = useState<SchedulerState>({ isDrained: true, isDrainedExceptTournament: false });
  const [adminSummary, setAdminSummary] = useState<AdminSummary | null>(null);
  const [players, setPlayers] = useState<PlayerInfo[]>([]);
  const [tournaments, setTournaments] = useState<TournamentInfo[]>([]);
  const [games, setGames] = useState<Record<string, GameMeta>>(
    () => peekCachedJson<Record<string, GameMeta>>('/api/games', 900_000) ?? {}
  );
  const [matches, setMatches] = useState<MatchSummary[]>([]);
  const [dashboardLoaded, setDashboardLoaded] = useState<boolean>(false);
  const [error, setError] = useState<string>('');

  // Play view state
  const [selectedGameKey, setSelectedGameKey] = useState<string>('ticTacToe');
  const [seatChoices, setSeatChoices] = useState<string[]>(['human', 'random']);
  const [startClock, setStartClock] = useState<number>(15);
  const [playClock, setPlayClock] = useState<number>(15);
  const [startingMatch, setStartingMatch] = useState<boolean>(false);
  const [setupExpanded, setSetupExpanded] = useState<boolean>(false);
  const [publishTimedOut, setPublishTimedOut] = useState<boolean>(false);
  const [activeMatch, setActiveMatch] = useState<MatchSnapshot | null>(null);
  const [seatTokens, setSeatTokens] = useState<Record<string, string>>({});
  const [playError, setPlayError] = useState<string>('');
  const [xslText, setXslText] = useState<string>('');
  const [uiScriptText, setUiScriptText] = useState<string>('');
  const [boardHtml, setBoardHtml] = useState<string>('');
  const [selectedMove, setSelectedMove] = useState<string>('');
  const [pendingPlayGameKey, setPendingPlayGameKey] = useState<string>('');
  const [pendingAutostart, setPendingAutostart] = useState<boolean>(false);
  const autoStartedKeyRef = useRef<string>('');

  // Players search, sorting, selection & editor state
  const [overallStats, setOverallStats] = useState<OverallStats | null>(
    () => peekCachedJson<OverallStats>(OVERALL_STATS_URL, 600_000) ?? null
  );
  const [activeFirst, setActiveFirst] = useState<boolean>(true);
  const [myPlayersOnly, setMyPlayersOnly] = useState<boolean>(false);
  const [playerFilter, setPlayerFilter] = useState<string>('');
  const [selectedPlayerName, setSelectedPlayerName] = useState<string | null>(null);
  const [selectedTournamentId, setSelectedTournamentId] = useState<string | null>(null);

  const [playerDialogOpen, setPlayerDialogOpen] = useState(false);
  const [playerDialogMode, setPlayerDialogMode] = useState<'create' | 'edit'>('create');
  const [playerDialogInitial, setPlayerDialogInitial] = useState<PlayerEditorValues>(EMPTY_PLAYER_FORM);
  const [playerDialogSaving, setPlayerDialogSaving] = useState(false);
  const [playerDialogError, setPlayerDialogError] = useState('');
  const [playerActionMsg, setPlayerActionMsg] = useState('');
  const [playerActionErr, setPlayerActionErr] = useState('');
  const [playerBusyName, setPlayerBusyName] = useState<string | null>(null);
  const [verifyMsg, setVerifyMsg] = useState('');

  // Tournaments & Admin state
  const [tourneyDialogOpen, setTourneyDialogOpen] = useState(false);
  const [tourneyDialogSaving, setTourneyDialogSaving] = useState(false);
  const [tourneyDialogError, setTourneyDialogError] = useState('');
  const [tourneyActionInput, setTourneyActionInput] = useState('');
  const [tourneyMsg, setTourneyMsg] = useState('');
  const [tourneyErr, setTourneyErr] = useState('');
  const [adminMsg, setAdminMsg] = useState('');
  const [adminErr, setAdminErr] = useState('');
  const [adminBusy, setAdminBusy] = useState(false);

  const authedFetch = useCallback(
    async (url: string, init: RequestInit = {}) => {
      const headers = new Headers(init.headers);
      if (auth.user) {
        const token = await auth.getIdToken();
        if (token) {
          headers.set('Authorization', `Bearer ${token}`);
        }
      }
      return fetch(url, { ...init, credentials: 'include', headers });
    },
    [auth.user, auth.getIdToken]
  );

  useEffect(() => {
    const metaUrl = activeMatch?.gameMetaURL;
    if (!metaUrl) {
      setXslText('');
      setUiScriptText('');
      setBoardHtml('');
      return;
    }
    let cancelled = false;
    const baseUrl = metaUrl.endsWith('/') ? metaUrl : `${metaUrl}/`;
    setXslText('');
    setUiScriptText('');
    setBoardHtml('');

    cachedFetchJson<{ stylesheet?: string; user_interface?: string }>(baseUrl, {
      freshTtlMs: 60_000,
      staleTtlMs: 300_000
    })
      .then(async (meta) => {
        if (!meta || cancelled) return;
        const [xsl, uiJs] = await Promise.all([
          meta.stylesheet
            ? cachedFetchText(`${baseUrl}${meta.stylesheet}`, {
                freshTtlMs: 60_000,
                staleTtlMs: 300_000,
                onUpdate: (fresh) => {
                  if (!cancelled && fresh) setXslText(fresh);
                }
              }).catch(() => '')
            : Promise.resolve(''),
          meta.user_interface
            ? cachedFetchText(`${baseUrl}${meta.user_interface}`, {
                freshTtlMs: 60_000,
                staleTtlMs: 300_000,
                onUpdate: (fresh) => {
                  if (!cancelled && fresh) setUiScriptText(fresh);
                }
              }).catch(() => '')
            : Promise.resolve('')
        ]);
        if (!cancelled) {
          setXslText(xsl);
          setUiScriptText(uiJs);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setXslText('');
          setUiScriptText('');
        }
      });

    return () => {
      cancelled = true;
    };
  }, [activeMatch?.gameMetaURL]);

  useEffect(() => {
    if (!activeMatch?.currentState || !xslText) {
      setBoardHtml('');
      return;
    }
    let cancelled = false;
    const repoBaseUrl = 'https://games.ggp.org/base';
    renderGameState(gdlStateToXml(activeMatch.currentState), xslText, {
      repoBaseUrl,
      width: 400,
      height: 400
    })
      .then((html) => {
        if (!cancelled) setBoardHtml(html);
      })
      .catch(() => {
        if (!cancelled) setBoardHtml('');
      });
    return () => {
      cancelled = true;
    };
  }, [activeMatch?.currentState, xslText]);

  useEffect(() => {
    setSelectedMove('');
  }, [activeMatch?.step, activeMatch?.matchKey]);

  useEffect(() => {
    const applyHash = () => {
      const parsed = parseHashParams();
      if (parsed.tab) {
        setActiveTab(parsed.tab);
      }
      if (parsed.tab === 'players') {
        setMyPlayersOnly(parsed.mine);
      }
      if (parsed.tab === 'play' && parsed.game) {
        setPendingPlayGameKey(parsed.game);
        if (parsed.autostart) {
          autoStartedKeyRef.current = '';
          setPendingAutostart(true);
        } else {
          setPendingAutostart(false);
        }
      }
    };
    applyHash();
    window.addEventListener('hashchange', applyHash);
    return () => window.removeEventListener('hashchange', applyHash);
  }, []);

  const loadDashboard = useCallback(async () => {
    try {
      setError('');
      const [hRes, pRes, tRes, mRes, aRes] = await Promise.all([
        fetch('/health'),
        authedFetch('/data/players/'),
        fetch('/data/tournaments/'),
        fetch('/api/matches'),
        auth.user?.isAdmin ? authedFetch('/api/admin/summary') : Promise.resolve(null)
      ]);
      if (hRes.ok) {
        const hJson = (await hRes.json()) as HealthInfo;
        setHealth(hJson);
        setScheduler({
          isDrained: Boolean(hJson.schedulerDrained),
          isDrainedExceptTournament: Boolean(hJson.schedulerDrainedExceptTournament)
        });
      }
      if (pRes.ok) {
        const pMap = (await pRes.json()) as Record<string, PlayerInfo>;
        setPlayers(Object.values(pMap).sort((a, b) => a.name.localeCompare(b.name)));
      }
      if (tRes.ok) {
        setTournaments(await tRes.json());
      }
      if (mRes.ok) {
        setMatches(await mRes.json());
      }
      if (aRes && aRes.ok) {
        setAdminSummary(await aRes.json());
      } else if (!auth.user?.isAdmin) {
        setAdminSummary(null);
      }
    } catch {
      setError('Unable to reach Tiltyard API. Please try refreshing.');
    } finally {
      setDashboardLoaded(true);
    }
  }, [authedFetch, auth.user?.isAdmin]);

  useEffect(() => {
    if (auth.loading) return;
    void loadDashboard();
  }, [loadDashboard, auth.loading, auth.user?.uid, auth.user?.isAdmin]);

  useEffect(() => {
    if (!auth.loading && !auth.user) {
      setMyPlayersOnly(false);
    }
  }, [auth.loading, auth.user]);

  useEffect(() => {
    let cancelled = false;
    cachedFetchJson<Record<string, GameMeta>>('/api/games', {
      freshTtlMs: 300_000,
      staleTtlMs: 900_000,
      onUpdate: (fresh) => {
        if (!cancelled) setGames(fresh || {});
      }
    })
      .then((data) => {
        if (!cancelled) setGames(data || {});
      })
      .catch(() => {
        // Keep any cached games if network fails
      });
    cachedFetchJson<OverallStats>(OVERALL_STATS_URL, {
      freshTtlMs: 120_000,
      staleTtlMs: 600_000,
      onUpdate: (fresh) => {
        if (!cancelled) setOverallStats(fresh || null);
      }
    })
      .then((data) => {
        if (!cancelled) setOverallStats(data || null);
      })
      .catch(() => {
        // Leave ratings blank if database stats are temporarily unavailable
      });
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    setPublishTimedOut(false);
  }, [activeMatch?.matchKey]);

  const activeMatchIsFinished = Boolean(activeMatch && (activeMatch.isCompleted || activeMatch.isAborted));
  const waitingForSpectatorPublish = Boolean(
    activeMatchIsFinished &&
      !activeMatch?.spectatorPublished &&
      !activeMatch?.lastPublishedError &&
      !publishTimedOut
  );

  useEffect(() => {
    const matchKey = activeMatch?.matchKey;
    if (!matchKey || (activeMatchIsFinished && !waitingForSpectatorPublish)) {
      return;
    }
    let cancelled = false;
    const es = new EventSource(`/events/match/${encodeURIComponent(matchKey)}`);
    es.addEventListener('update', (ev) => {
      try {
        const next = JSON.parse((ev as MessageEvent).data) as MatchSnapshot;
        if (!cancelled) setActiveMatch(next);
      } catch {
        // ignore malformed event
      }
    });

    const timers: number[] = [];
    if (waitingForSpectatorPublish) {
      const pollOnce = () => {
        fetch(`/api/matches/${encodeURIComponent(matchKey)}`)
          .then((r) => (r.ok ? (r.json() as Promise<MatchSnapshot>) : null))
          .then((fresh) => {
            if (
              !cancelled &&
              fresh &&
              (fresh.spectatorMatchKey || fresh.spectatorPublished || fresh.lastPublishedError)
            ) {
              setActiveMatch(fresh);
            }
          })
          .catch(() => {});
      };
      timers.push(window.setTimeout(pollOnce, 250));
      timers.push(window.setTimeout(pollOnce, 1500));
      timers.push(window.setTimeout(() => {
        if (!cancelled) setPublishTimedOut(true);
      }, 6000));
    }

    return () => {
      cancelled = true;
      for (const id of timers) window.clearTimeout(id);
      es.close();
    };
  }, [activeMatch?.matchKey, activeMatchIsFinished, waitingForSpectatorPublish]);

  const sortedGameKeys = useMemo(() => Object.keys(games).sort(), [games]);
  const selectedGameRoles = games[selectedGameKey]?.numRoles ?? 2;

  useEffect(() => {
    setSeatChoices((prev) => {
      const next = [...prev];
      while (next.length < selectedGameRoles) {
        next.push(next.length === 0 ? 'human' : 'random');
      }
      return next.slice(0, selectedGameRoles);
    });
  }, [selectedGameRoles]);

  const playerActivity = usePlayerActivityMap({
    tiltyardPlayers: players,
    overallLastPlayed: overallStats?.lastPlayed
  });

  const enrichedPlayers = useMemo<EnrichedPlayer[]>(() => {
    const eloMap = overallStats?.eloRank ?? {};
    const agonMap = overallStats?.agonScaledSkill ?? {};
    return players.map((p) => {
      const rawElo = eloMap[p.name];
      const rawAgon = agonMap[p.name];
      const activity = playerActivity.getEntry(p.name);
      return {
        ...p,
        elo: typeof rawElo === 'number' && Number.isFinite(rawElo) ? rawElo : null,
        agon: typeof rawAgon === 'number' && Number.isFinite(rawAgon) ? rawAgon : null,
        statusLabel: playerStatusLabel(p),
        activityStatus: activity.status,
        resolvedLastActiveAt: activity.lastActiveAt
      };
    });
  }, [players, overallStats, playerActivity]);

  const selectedPlayer = useMemo(
    () => (selectedPlayerName ? enrichedPlayers.find((p) => p.name === selectedPlayerName) ?? null : null),
    [enrichedPlayers, selectedPlayerName]
  );

  const selectedTournament = useMemo(
    () => (selectedTournamentId ? tournaments.find((t) => t.id === selectedTournamentId) ?? null : null),
    [tournaments, selectedTournamentId]
  );

  const filteredPlayers = useMemo(() => {
    const q = playerFilter.trim().toLowerCase();
    return enrichedPlayers.filter((p) => {
      if (myPlayersOnly && !p.isOwner) return false;
      if (!q) return true;
      return (
        p.name.toLowerCase().includes(q) ||
        p.gdlVersion.toLowerCase().includes(q) ||
        p.statusLabel.toLowerCase().includes(q)
      );
    });
  }, [enrichedPlayers, playerFilter, myPlayersOnly]);

  const openCreatePlayer = () => {
    setPlayerDialogMode('create');
    setPlayerDialogInitial({
      ...EMPTY_PLAYER_FORM,
      visibleEmail: auth.user?.email ?? ''
    });
    setPlayerDialogError('');
    setPlayerDialogOpen(true);
  };

  const openEditPlayer = (p: PlayerInfo) => {
    setPlayerDialogMode('edit');
    setPlayerDialogInitial(playerToEditorValues(p));
    setPlayerDialogError('');
    setPlayerDialogOpen(true);
  };

  const savePlayerValues = async (values: PlayerEditorValues) => {
    setPlayerDialogSaving(true);
    setPlayerDialogError('');
    setPlayerActionMsg('');
    setPlayerActionErr('');
    try {
      const res = await authedFetch('/data/updatePlayer', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(values)
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setPlayerDialogError(data.error || 'Could not save player.');
        return;
      }
      const saved = data as PlayerInfo;
      setPlayers((prev) => {
        const next = prev.filter((item) => item.name !== saved.name);
        next.push(saved);
        return next.sort((a, b) => a.name.localeCompare(b.name));
      });
      setSelectedPlayerName(saved.name);
      setPlayerDialogOpen(false);
      setPlayerActionMsg(`Saved player ${saved.name}.`);
    } catch {
      setPlayerDialogError('Failed to save player.');
    } finally {
      setPlayerDialogSaving(false);
    }
  };

  const quickUpdatePlayer = async (p: PlayerInfo, patch: Partial<PlayerEditorValues>, okLabel: string) => {
    setPlayerBusyName(p.name);
    setPlayerActionMsg('');
    setPlayerActionErr('');
    try {
      const res = await authedFetch('/data/updatePlayer', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ ...playerToEditorValues(p), ...patch })
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setPlayerActionErr(data.error || 'Could not update player.');
        return;
      }
      const saved = data as PlayerInfo;
      setPlayers((prev) => prev.map((item) => (item.name === saved.name ? saved : item)));
      setPlayerActionMsg(okLabel);
    } catch {
      setPlayerActionErr('Failed to update player.');
    } finally {
      setPlayerBusyName(null);
    }
  };

  const handlePingPlayer = async (p: PlayerInfo) => {
    setPlayerBusyName(p.name);
    setPlayerActionMsg('');
    setPlayerActionErr('');
    try {
      const res = await authedFetch(`/data/pingPlayer/${encodeURIComponent(p.name)}`, {
        method: 'POST'
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setPlayerActionErr(data.error || 'Ping failed.');
        return;
      }
      const saved = data as PlayerInfo;
      setPlayers((prev) => prev.map((item) => (item.name === saved.name ? saved : item)));
      setPlayerActionMsg(
        `Pinged ${saved.name}: status is "${saved.infoStatus || 'unknown'}"${saved.infoError ? ` (${saved.infoError})` : ''}.`
      );
    } catch {
      setPlayerActionErr('Failed to ping player.');
    } finally {
      setPlayerBusyName(null);
    }
  };

  const handleUploadAvatar = async (p: PlayerInfo, file: File) => {
    setPlayerBusyName(p.name);
    setPlayerActionMsg('');
    setPlayerActionErr('');
    try {
      const fd = new FormData();
      fd.append('file', file);
      const res = await authedFetch(`/data/uploadPlayerImage/${encodeURIComponent(p.name)}`, {
        method: 'POST',
        body: fd
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setPlayerActionErr(data.error || 'Avatar upload failed.');
        return;
      }
      const saved = data as PlayerInfo;
      setPlayers((prev) => prev.map((item) => (item.name === saved.name ? saved : item)));
      setPlayerActionMsg(`Updated avatar for ${saved.name}.`);
    } catch {
      setPlayerActionErr('Failed to upload avatar.');
    } finally {
      setPlayerBusyName(null);
    }
  };

  const handleCreateTournament = async (values: CreateTournamentValues) => {
    setTourneyDialogSaving(true);
    setTourneyDialogError('');
    setTourneyMsg('');
    setTourneyErr('');
    try {
      const customList = values.customPlayers
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean);
      const payload: Record<string, unknown> = {
        id: values.id.trim(),
        name: values.name.trim(),
        useRegisteredPlayers: values.useRegisteredPlayers,
        hasBegun: values.hasBegun,
        configYaml: values.configYaml
      };
      if (customList.length > 0) {
        payload.players = customList;
      }
      const res = await authedFetch('/api/admin/tournaments', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setTourneyDialogError(data.error || 'Could not create tournament.');
        return;
      }
      const created = data as TournamentInfo;
      setTournaments((prev) => [created, ...prev.filter((t) => t.id !== created.id)]);
      setSelectedTournamentId(created.id);
      setTourneyDialogOpen(false);
      setTourneyMsg(`Created tournament ${created.name || created.id}.`);
      setAdminMsg(`Created tournament ${created.name || created.id}.`);
      void loadDashboard();
    } catch {
      setTourneyDialogError('Failed to create tournament.');
    } finally {
      setTourneyDialogSaving(false);
    }
  };

  const handleUpdateTournamentState = async (
    t: TournamentInfo,
    patch: { hasBegun: boolean; hasFinished: boolean },
    label: string
  ) => {
    setTourneyMsg('');
    setTourneyErr('');
    try {
      const res = await authedFetch(`/api/admin/tournaments/${encodeURIComponent(t.id)}/state`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(patch)
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setTourneyErr(data.error || 'Could not update tournament.');
        return;
      }
      const updated = data as TournamentInfo;
      setTournaments((prev) => prev.map((item) => (item.id === updated.id ? updated : item)));
      setTourneyMsg(label);
      void loadDashboard();
    } catch {
      setTourneyErr('Failed to update tournament.');
    }
  };

  const handleSubmitTourneyAction = async (t: TournamentInfo) => {
    const action = tourneyActionInput.trim();
    if (!action) return;
    setTourneyMsg('');
    setTourneyErr('');
    try {
      const res = await authedFetch('/tournaments/submitTournamentAction', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ theTournament: t.id, theAction: action })
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setTourneyErr(data.error || 'Could not submit admin action.');
        return;
      }
      const updated = data as TournamentInfo;
      setTournaments((prev) => prev.map((item) => (item.id === updated.id ? updated : item)));
      setTourneyActionInput('');
      setTourneyMsg(`Recorded action "${action}".`);
    } catch {
      setTourneyErr('Failed to submit admin action.');
    }
  };

  const handleSetScheduler = async (next: SchedulerState, label: string) => {
    setAdminBusy(true);
    setAdminMsg('');
    setAdminErr('');
    try {
      const res = await authedFetch('/api/admin/scheduler', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(next)
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setAdminErr(data.error || 'Could not update scheduler.');
        return;
      }
      setScheduler(data as SchedulerState);
      setAdminMsg(label);
      void loadDashboard();
    } catch {
      setAdminErr('Failed to update scheduler.');
    } finally {
      setAdminBusy(false);
    }
  };

  const handleRunSchedulerCheck = async () => {
    setAdminBusy(true);
    setAdminMsg('');
    setAdminErr('');
    try {
      const res = await authedFetch('/api/admin/scheduler/run', { method: 'POST' });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setAdminErr(data.error || 'Could not run scheduling check.');
        return;
      }
      setAdminMsg(data.message || 'Scheduling check completed.');
    } catch {
      setAdminErr('Failed to run scheduling check.');
    } finally {
      setAdminBusy(false);
    }
  };

  const handleAdminAbortMatch = async (matchKey: string) => {
    setAdminBusy(true);
    setAdminMsg('');
    setAdminErr('');
    try {
      const res = await authedFetch(`/hosting/abort/${encodeURIComponent(matchKey)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({})
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        setAdminErr(data.status || data.error || 'Could not abort match.');
        return;
      }
      setAdminMsg(`Aborted match ${matchKey.slice(0, 12)}…`);
      void loadDashboard();
    } catch {
      setAdminErr('Failed to abort match.');
    } finally {
      setAdminBusy(false);
    }
  };

  const subNav = (
    <nav className="ty-subnav" aria-label="Tiltyard sections">
      {TABS.map((t) => (
        <a
          key={t.key}
          href={`#${t.key}`}
          className="ty-subnav-link"
          aria-current={activeTab === t.key ? 'page' : undefined}
        >
          {t.label}
        </a>
      ))}
    </nav>
  );

  const startMatchFor = useCallback(async (gameKey: string, seats: string[]) => {
    setStartingMatch(true);
    setPlayError('');
    setSelectedMove('');
    setPublishTimedOut(false);
    try {
      const meta = games[gameKey];
      const version = meta?.version ?? 0;
      const gameURL = `https://games.ggp.org/base/games/${encodeURIComponent(gameKey)}/v${version}/`;
      const res = await fetch('/scheduling/start_match', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          gameURL,
          playerCodes: seats.map((c) => (c === 'human' ? '' : c)),
          previewClock: -1,
          startClock,
          playClock
        })
      });
      const data = await res.json();
      if (!res.ok) {
        setPlayError(data.error || 'Could not start match.');
        return;
      }
      setActiveMatch(data.match);
      setSetupExpanded(false);
      setSeatTokens(data.humanSeatTokens || {});
      const firstToken = Object.values(data.humanSeatTokens || {})[0];
      if (typeof firstToken === 'string' && firstToken) {
        window.history.replaceState(null, '', `#play&seatToken=${encodeURIComponent(firstToken)}`);
      }
      void loadDashboard();
    } catch {
      setPlayError('Failed to start match.');
    } finally {
      setStartingMatch(false);
    }
  }, [games, startClock, playClock, loadDashboard]);

  const handleStartMatch = () => startMatchFor(selectedGameKey, seatChoices);

  useEffect(() => {
    if (!pendingPlayGameKey) return;
    const keys = Object.keys(games);
    if (keys.length === 0) return;
    const lowerTarget = pendingPlayGameKey.toLowerCase();
    const matchedKey = keys.find((k) => k === pendingPlayGameKey) ?? keys.find((k) => k.toLowerCase() === lowerTarget);
    if (!matchedKey) {
      setPlayError(`Game "${pendingPlayGameKey}" was not found in the Tiltyard catalog.`);
      setPendingPlayGameKey('');
      setPendingAutostart(false);
      return;
    }

    const numRoles = games[matchedKey]?.numRoles ?? 2;
    const defaultSeats = Array.from({ length: numRoles }, (_, i) => (i === 0 ? 'human' : 'random'));
    setSelectedGameKey(matchedKey);
    setSeatChoices(defaultSeats);
    setPendingPlayGameKey('');

    if (pendingAutostart && autoStartedKeyRef.current !== matchedKey) {
      autoStartedKeyRef.current = matchedKey;
      setPendingAutostart(false);
      // Strip autostart from hash immediately so reloading never spawns duplicate matches
      window.history.replaceState(null, '', `#play&game=${encodeURIComponent(matchedKey)}`);
      void startMatchFor(matchedKey, defaultSeats);
    } else if (pendingAutostart) {
      setPendingAutostart(false);
    }
  }, [pendingPlayGameKey, pendingAutostart, games, startMatchFor]);

  const handleSelectMove = async (seatIndex: number, moveTerm: string) => {
    if (!activeMatch) return;
    setPlayError('');
    const token = seatTokens[String(seatIndex)] || readSeatTokenFromHash();
    try {
      const res = await fetch('/hosting/select_move', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Seat-Token': token },
        body: JSON.stringify({
          matchKey: activeMatch.matchKey,
          playerIndex: seatIndex,
          forStep: activeMatch.step,
          theMove: moveTerm,
          seatToken: token
        })
      });
      const data = await res.json();
      if (!res.ok) {
        setPlayError(data.status || data.error || 'Move rejected.');
        return;
      }
      if (data.match) {
        setActiveMatch(data.match);
      }
    } catch {
      setPlayError('Failed to submit move.');
    }
  };

  const handleAbortMatch = async () => {
    if (!activeMatch) return;
    const token = Object.values(seatTokens)[0] || readSeatTokenFromHash();
    try {
      const res = await fetch(`/hosting/abort/${encodeURIComponent(activeMatch.matchKey)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Seat-Token': token },
        body: JSON.stringify({ seatToken: token })
      });
      const data = await res.json();
      if (data.match) setActiveMatch(data.match);
      void loadDashboard();
    } catch {
      setPlayError('Failed to abort match.');
    }
  };

  const activePlayers = enrichedPlayers.filter((p) => p.activityStatus === 'active').length;
  const activeTournaments = tournaments.filter((t) => t.hasBegun && !t.hasFinished).length;
  const finishedTournaments = tournaments.filter((t) => t.hasFinished).length;
  const isUnknownPath =
    typeof window !== 'undefined' &&
    window.location.pathname !== '/' &&
    window.location.pathname !== '/index.html';

  const groupedGameKeys = useMemo(() => {
    const byName = (a: string, b: string) =>
      (games[a]?.gameName || a).localeCompare(games[b]?.gameName || b);
    const interactive: string[] = [];
    const visual: string[] = [];
    const textOnly: string[] = [];
    for (const k of sortedGameKeys) {
      const m = games[k];
      if (m?.user_interface && m?.stylesheet) interactive.push(k);
      else if (m?.stylesheet) visual.push(k);
      else textOnly.push(k);
    }
    return {
      interactive: interactive.sort(byName),
      visual: visual.sort(byName),
      textOnly: textOnly.sort(byName)
    };
  }, [sortedGameKeys, games]);

  const getBugReportFields = useCallback(() => {
    const areaByTab: Record<TabKey, string> = {
      play: 'Play a Match',
      players: 'Players / Registration',
      tournaments: 'Tournaments',
      overview: 'Overview / Live Matches',
      admin: 'Admin'
    };
    let subject: string | undefined;
    if (activeTab === 'play' && (activeMatch?.matchId || activeMatch?.matchKey)) {
      subject = `Match ${activeMatch.matchId || activeMatch.matchKey}`;
    } else if (activeTab === 'players' && selectedPlayerName) {
      subject = `Player ${selectedPlayerName}`;
    } else if (activeTab === 'tournaments' && selectedTournament) {
      subject = `Tournament ${selectedTournament.name || selectedTournament.id}`;
    }
    return {
      area: areaByTab[activeTab],
      subject
    };
  }, [activeTab, activeMatch?.matchId, activeMatch?.matchKey, selectedPlayerName, selectedTournament]);

  return (
    <AppShell
      activeSection="tiltyard"
      subNav={subNav}
      bugReportRepo="ggp-org/ggp-tiltyard"
      bugReportFields={getBugReportFields}
    >
      {isUnknownPath && (
        <section className="ty-card" style={{ marginBottom: '1.25rem' }}>
          <h1 className="ty-page-title">Page not found</h1>
          <AlertBanner tone="warning">
            No Tiltyard page exists at <code>{window.location.pathname}</code>.
          </AlertBanner>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: '0.5rem', marginTop: '0.75rem' }}>
            <button
              type="button"
              className="ty-btn ty-btn-primary"
              onClick={() => {
                window.history.replaceState(null, '', '/#overview');
                setActiveTab('overview');
              }}
            >
              Return to Tiltyard Overview
            </button>
            <TiltyardNotFoundBugButton />
          </div>
        </section>
      )}
      {error && <AlertBanner tone="danger"><strong>API Error:</strong> {error}</AlertBanner>}

      {!isUnknownPath && activeTab === 'overview' && (
        <>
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
              value={dashboardLoaded ? players.length : '—'}
              detail={dashboardLoaded ? `${activePlayers} active` : 'Loading players…'}
            />
            <MetricCard
              label="Tournaments"
              value={dashboardLoaded ? tournaments.length : '—'}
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
              <button className="ty-btn ty-btn-primary" onClick={() => { setActiveTab('play'); window.location.hash = 'play'; }}>
                Start Guest Match
              </button>
              <button className="ty-btn" onClick={() => { setActiveTab('players'); window.location.hash = 'players'; }}>
                Browse Players
              </button>
              <button className="ty-btn" onClick={() => { setActiveTab('tournaments'); window.location.hash = 'tournaments'; }}>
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
        </>
      )}

      {!isUnknownPath && activeTab === 'play' && (() => {
        const startMatchForm = (
          <>
            <div className="ty-form-grid">
              <div className="ty-field">
                <label htmlFor="game-select">Game</label>
                <select
                  id="game-select"
                  value={selectedGameKey}
                  onChange={(e) => setSelectedGameKey(e.target.value)}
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
                  onChange={(e) => setStartClock(Number(e.target.value) || 15)}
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
                  onChange={(e) => setPlayClock(Number(e.target.value) || 15)}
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
                        setSeatChoices(next);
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

            <button className="ty-btn ty-btn-primary" disabled={startingMatch} onClick={() => void handleStartMatch()}>
              {startingMatch ? 'Starting...' : 'Start Match'}
            </button>
          </>
        );

        return (
          <>
            <div className="ty-page-head">
              <h1 className="ty-page-title">Play a Match</h1>
              <p className="ty-page-subtitle">
                No account required — challenge built-in bots or registered players right in your browser.
              </p>
            </div>
            {playError && (
              <AlertBanner tone="danger">
                <strong>Match Error:</strong> {playError}
              </AlertBanner>
            )}
            {startingMatch && (
              <AlertBanner tone="info">
                Starting {games[selectedGameKey]?.gameName || selectedGameKey}…
              </AlertBanner>
            )}

            {activeMatch ? (
              <details
                className="ty-card ty-setup-details"
                open={setupExpanded}
                onToggle={(e) => setSetupExpanded(e.currentTarget.open)}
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
                              key={move}
                              className="ty-btn"
                              onClick={() => void handleSelectMove(idx, move)}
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
                          onClick={() => void handleAbortMatch()}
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
                          <span className="ty-postmatch-saving" role="status">
                            Saving match summary…
                          </span>
                        ) : null}
                        <button
                          type="button"
                          className="ty-btn"
                          disabled={startingMatch}
                          onClick={() => void handleStartMatch()}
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
                        onSelectMove={(move) => setSelectedMove(move)}
                        onSubmitMove={(move) => {
                          setSelectedMove('');
                          if (waitingSeatIdx >= 0) {
                            void handleSelectMove(waitingSeatIdx, move);
                          }
                        }}
                      />

                      {hasInteractiveUi && selectedMove && waitingSeatIdx >= 0 && (
                        <div className="ty-row-actions" style={{ marginTop: '0.75rem' }}>
                          <span className="ty-mono">Selected move: <strong>{selectedMove}</strong></span>
                          <button
                            className="ty-btn ty-btn-primary"
                            onClick={() => {
                              const m = selectedMove;
                              setSelectedMove('');
                              void handleSelectMove(waitingSeatIdx, m);
                            }}
                          >
                            Submit Move
                          </button>
                          <button className="ty-btn" onClick={() => setSelectedMove('')}>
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
          </>
        );
      })()}

      {!isUnknownPath && activeTab === 'players' && (
        <>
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
                <button className="ty-btn ty-btn-sm" onClick={() => setSelectedPlayerName(null)}>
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
                      onClick={() => openEditPlayer(selectedPlayer)}
                    >
                      Edit Settings
                    </button>
                    <button
                      type="button"
                      className="ty-btn ty-btn-sm"
                      disabled={playerBusyName === selectedPlayer.name}
                      onClick={() =>
                        void quickUpdatePlayer(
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
                        void quickUpdatePlayer(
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
                      onClick={() => void handlePingPlayer(selectedPlayer)}
                    >
                      {playerBusyName === selectedPlayer.name ? 'Working…' : 'Ping Player'}
                    </button>
                    <label className="ty-btn ty-btn-sm ty-file-btn">
                      Upload Avatar
                      <input
                        type="file"
                        accept="image/png,image/jpeg,image/webp"
                        disabled={playerBusyName === selectedPlayer.name}
                        onChange={(e) => {
                          const file = e.target.files?.[0];
                          e.currentTarget.value = '';
                          if (file) void handleUploadAvatar(selectedPlayer, file);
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
                    onClick={openCreatePlayer}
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
                      onChange={(e) => {
                        const checked = e.target.checked;
                        setMyPlayersOnly(checked);
                        if (activeTab === 'players') {
                          window.history.replaceState(
                            null,
                            '',
                            `${window.location.pathname}${window.location.search}${checked ? '#players&mine=1' : '#players'}`
                          );
                        }
                      }}
                    />
                    My players only
                  </label>
                )}
                <label className="ty-toggle-label">
                  <input
                    type="checkbox"
                    checked={activeFirst}
                    onChange={(e) => setActiveFirst(e.target.checked)}
                  />
                  Active first
                </label>
                <input
                  type="search"
                  placeholder="Filter players..."
                  aria-label="Filter players"
                  value={playerFilter}
                  onChange={(e) => setPlayerFilter(e.target.value)}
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
              <div style={{ marginBottom: '0.75rem' }}>
                <AlertBanner tone="warning">
                  <strong>Email verification required:</strong> Verify your email address to register or edit
                  players.{' '}
                  <button
                    type="button"
                    className="ggp-auth-text-btn"
                    onClick={() => {
                      setVerifyMsg('');
                      void auth
                        .resendVerificationEmail()
                        .then(() => setVerifyMsg('Verification email sent.'))
                        .catch((err: unknown) =>
                          setVerifyMsg(err instanceof Error ? err.message : 'Could not send email.')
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
              <div style={{ marginBottom: '0.75rem' }}>
                <AlertBanner tone="success">{playerActionMsg}</AlertBanner>
              </div>
            )}
            {playerActionErr && (
              <div style={{ marginBottom: '0.75rem' }}>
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
                        setSelectedPlayerName(p.name);
                        setPlayerActionMsg('');
                        setPlayerActionErr('');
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
        </>
      )}

      {!isUnknownPath && activeTab === 'tournaments' && (
        <>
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
                <button className="ty-btn ty-btn-sm" onClick={() => setSelectedTournamentId(null)}>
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

              {auth.user?.isAdmin && (
                <div className="ty-admin-section">
                  <h4 style={{ margin: '0 0 0.6rem' }}>Admin Controls</h4>
                  <div className="ty-row-actions" style={{ marginBottom: '0.75rem' }}>
                    {!selectedTournament.hasBegun && !selectedTournament.hasFinished && (
                      <button
                        type="button"
                        className="ty-btn ty-btn-primary ty-btn-sm"
                        onClick={() =>
                          void handleUpdateTournamentState(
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
                          void handleUpdateTournamentState(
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
                          void handleUpdateTournamentState(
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
                      placeholder="Enter admin action..."
                      value={tourneyActionInput}
                      onChange={(e) => setTourneyActionInput(e.target.value)}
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
                      onClick={() => void handleSubmitTourneyAction(selectedTournament)}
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
              {auth.user?.isAdmin && (
                <button
                  type="button"
                  className="ty-btn ty-btn-primary ty-btn-sm"
                  onClick={() => {
                    setTourneyDialogError('');
                    setTourneyDialogOpen(true);
                  }}
                >
                  + New Tournament
                </button>
              )}
            </div>
            {tourneyMsg && (
              <div style={{ marginBottom: '0.75rem' }}>
                <AlertBanner tone="success">{tourneyMsg}</AlertBanner>
              </div>
            )}
            {tourneyErr && (
              <div style={{ marginBottom: '0.75rem' }}>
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
                        setSelectedTournamentId(t.id);
                        setTourneyMsg('');
                        setTourneyErr('');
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
        </>
      )}

      {!isUnknownPath && activeTab === 'admin' && (
        <>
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
                <button
                  type="button"
                  className="ty-btn"
                  onClick={() => {
                    setActiveTab('players');
                    setMyPlayersOnly(true);
                    window.location.hash = 'players&mine=1';
                  }}
                >
                  Go to My Players
                </button>
              </div>
            </section>
          ) : (
            <>
              {adminMsg && (
                <div style={{ marginBottom: '0.75rem' }}>
                  <AlertBanner tone="success">{adminMsg}</AlertBanner>
                </div>
              )}
              {adminErr && (
                <div style={{ marginBottom: '0.75rem' }}>
                  <AlertBanner tone="danger">{adminErr}</AlertBanner>
                </div>
              )}

              <div className="ty-metrics">
                <MetricCard
                  label="Active Players"
                  value={adminSummary ? `${adminSummary.activePlayers} / ${adminSummary.totalPlayers}` : players.length}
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
                  value={adminSummary ? adminSummary.totalTournaments : tournaments.length}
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
                      void handleSetScheduler(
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
                      void handleSetScheduler(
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
                      void handleSetScheduler(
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
                    onClick={() => void handleRunSchedulerCheck()}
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
                    onClick={() => {
                      setTourneyDialogError('');
                      setTourneyDialogOpen(true);
                    }}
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
                    onClick={() => {
                      setActiveTab('players');
                      window.location.hash = 'players';
                    }}
                  >
                    Manage Players
                  </button>
                  <button
                    type="button"
                    className="ty-btn ty-btn-sm"
                    onClick={() => {
                      setActiveTab('tournaments');
                      window.location.hash = 'tournaments';
                    }}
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
                            onClick={() => void handleAdminAbortMatch(m.matchKey)}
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
        </>
      )}

      <PlayerEditorDialog
        open={playerDialogOpen}
        mode={playerDialogMode}
        initial={playerDialogInitial}
        saving={playerDialogSaving}
        error={playerDialogError}
        onClose={() => setPlayerDialogOpen(false)}
        onSave={savePlayerValues}
      />
      <CreateTournamentDialog
        open={tourneyDialogOpen}
        saving={tourneyDialogSaving}
        error={tourneyDialogError}
        onClose={() => setTourneyDialogOpen(false)}
        onCreate={handleCreateTournament}
      />
    </AppShell>
  );
}
