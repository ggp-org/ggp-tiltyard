import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertBanner,
  AppShell,
  cachedFetchJson,
  cachedFetchText,
  gdlStateToXml,
  peekCachedJson,
  renderGameState,
  useBugReportModal,
  useGgpAuth,
  usePlayerActivityMap
} from '@ggp/ui';
import {
  CreateTournamentDialog,
  PlayerEditorDialog,
  type CreateTournamentValues,
  type PlayerEditorValues
} from './AdminDialogs';
import { OVERALL_STATS_URL } from './config';
import {
  EMPTY_PLAYER_FORM,
  TABS,
  parseHashParams,
  playerStatusLabel,
  playerToEditorValues,
  readSeatTokenFromHash,
  type AdminSummary,
  type EnrichedPlayer,
  type GameMeta,
  type HealthInfo,
  type MatchSnapshot,
  type MatchSummary,
  type OverallStats,
  type PlayerInfo,
  type SchedulerState,
  type TabKey,
  type TournamentInfo
} from './types';
import { OverviewTab } from './components/OverviewTab';
import { PlayTab } from './components/PlayTab';
import { PlayersTab } from './components/PlayersTab';
import { TournamentsTab } from './components/TournamentsTab';
import { AdminTab } from './components/AdminTab';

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

  const navigateTab = useCallback((tab: TabKey, hashSuffix = '') => {
    setActiveTab(tab);
    window.location.hash = `${tab}${hashSuffix}`;
  }, []);

  const { user: authUser, getIdToken: authGetIdToken } = auth;
  const authedFetch = useCallback(
    async (url: string, init: RequestInit = {}) => {
      const headers = new Headers(init.headers);
      if (authUser) {
        const token = await authGetIdToken();
        if (token) {
          headers.set('Authorization', `Bearer ${token}`);
        }
      }
      return fetch(url, { ...init, credentials: 'include', headers });
    },
    [authUser, authGetIdToken]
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
    <nav className="ty-subnav" role="tablist" aria-label="Tiltyard sections">
      {TABS.map((t) => (
        <a
          key={t.key}
          id={`tab-${t.key}`}
          href={`#${t.key}`}
          role="tab"
          className="ty-subnav-link"
          aria-selected={activeTab === t.key}
          aria-controls={`panel-${t.key}`}
          onClick={() => setActiveTab(t.key)}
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
      {error && (
        <div role="alert" aria-live="polite">
          <AlertBanner tone="danger"><strong>API Error:</strong> {error}</AlertBanner>
        </div>
      )}

      {!isUnknownPath && activeTab === 'overview' && (
        <OverviewTab
          health={health}
          dashboardLoaded={dashboardLoaded}
          playerCount={players.length}
          activePlayers={activePlayers}
          tournamentCount={tournaments.length}
          activeTournaments={activeTournaments}
          finishedTournaments={finishedTournaments}
          matches={matches}
          playerActivity={playerActivity}
          onNavigateTab={(tab) => navigateTab(tab)}
        />
      )}

      {!isUnknownPath && activeTab === 'play' && (
        <PlayTab
          games={games}
          sortedGameKeys={sortedGameKeys}
          groupedGameKeys={groupedGameKeys}
          selectedGameKey={selectedGameKey}
          onSelectGameKey={setSelectedGameKey}
          startClock={startClock}
          onChangeStartClock={setStartClock}
          playClock={playClock}
          onChangePlayClock={setPlayClock}
          seatChoices={seatChoices}
          onChangeSeatChoices={setSeatChoices}
          players={players}
          startingMatch={startingMatch}
          onStartMatch={() => void handleStartMatch()}
          playError={playError}
          activeMatch={activeMatch}
          activeMatchIsFinished={activeMatchIsFinished}
          waitingForSpectatorPublish={waitingForSpectatorPublish}
          publishTimedOut={publishTimedOut}
          setupExpanded={setupExpanded}
          onToggleSetupExpanded={setSetupExpanded}
          boardHtml={boardHtml}
          uiScriptText={uiScriptText}
          selectedMove={selectedMove}
          onSetSelectedMove={setSelectedMove}
          onSelectMove={(idx, move) => void handleSelectMove(idx, move)}
          onAbortMatch={() => void handleAbortMatch()}
        />
      )}

      {!isUnknownPath && activeTab === 'players' && (
        <PlayersTab
          auth={auth}
          selectedPlayer={selectedPlayer}
          onSelectPlayerName={setSelectedPlayerName}
          filteredPlayers={filteredPlayers}
          playerBusyName={playerBusyName}
          myPlayersOnly={myPlayersOnly}
          onToggleMyPlayersOnly={(checked) => {
            setMyPlayersOnly(checked);
            if (activeTab === 'players') {
              window.history.replaceState(
                null,
                '',
                `${window.location.pathname}${window.location.search}${checked ? '#players&mine=1' : '#players'}`
              );
            }
          }}
          activeFirst={activeFirst}
          onToggleActiveFirst={setActiveFirst}
          playerFilter={playerFilter}
          onChangePlayerFilter={setPlayerFilter}
          verifyMsg={verifyMsg}
          onSetVerifyMsg={setVerifyMsg}
          playerActionMsg={playerActionMsg}
          playerActionErr={playerActionErr}
          onClearPlayerMessages={() => {
            setPlayerActionMsg('');
            setPlayerActionErr('');
          }}
          onOpenCreatePlayer={openCreatePlayer}
          onOpenEditPlayer={openEditPlayer}
          onQuickUpdatePlayer={(p, patch, okLabel) => void quickUpdatePlayer(p, patch, okLabel)}
          onPingPlayer={(p) => void handlePingPlayer(p)}
          onUploadAvatar={(p, file) => void handleUploadAvatar(p, file)}
        />
      )}

      {!isUnknownPath && activeTab === 'tournaments' && (
        <TournamentsTab
          isAdmin={Boolean(auth.user?.isAdmin)}
          tournaments={tournaments}
          selectedTournament={selectedTournament}
          onSelectTournamentId={setSelectedTournamentId}
          playerActivity={playerActivity}
          tourneyActionInput={tourneyActionInput}
          onChangeTourneyActionInput={setTourneyActionInput}
          tourneyMsg={tourneyMsg}
          tourneyErr={tourneyErr}
          onClearTourneyMessages={() => {
            setTourneyMsg('');
            setTourneyErr('');
          }}
          onOpenNewTournament={() => {
            setTourneyDialogError('');
            setTourneyDialogOpen(true);
          }}
          onUpdateTournamentState={(t, patch, msg) => void handleUpdateTournamentState(t, patch, msg)}
          onSubmitTourneyAction={(t) => void handleSubmitTourneyAction(t)}
        />
      )}

      {!isUnknownPath && activeTab === 'admin' && (
        <AdminTab
          auth={auth}
          adminSummary={adminSummary}
          playersCount={players.length}
          tournamentsCount={tournaments.length}
          matches={matches}
          scheduler={scheduler}
          adminBusy={adminBusy}
          adminMsg={adminMsg}
          adminErr={adminErr}
          onSetScheduler={(next, msg) => void handleSetScheduler(next, msg)}
          onRunSchedulerCheck={() => void handleRunSchedulerCheck()}
          onOpenNewTournament={() => {
            setTourneyDialogError('');
            setTourneyDialogOpen(true);
          }}
          onNavigateTab={navigateTab}
          onAdminAbortMatch={(key) => void handleAdminAbortMatch(key)}
          onGoToMyPlayers={() => {
            setMyPlayersOnly(true);
            navigateTab('players', '&mine=1');
          }}
        />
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
