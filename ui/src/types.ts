import type { PlayerActivityStatus, StatusTone } from '@ggp/ui';
import type { PlayerEditorValues } from './AdminDialogs';

export type TabKey = 'overview' | 'play' | 'players' | 'tournaments' | 'admin';

export interface HealthInfo {
  status: string;
  signingKeySource: string;
  hostId: string;
  schedulerDrained: boolean;
  schedulerDrainedExceptTournament?: boolean;
  activeMatches: number;
}

export interface SchedulerState {
  isDrained: boolean;
  isDrainedExceptTournament: boolean;
}

export interface AdminSummary {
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

export interface PlayerInfo {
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

export const EMPTY_PLAYER_FORM: PlayerEditorValues = {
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

export function playerToEditorValues(p: PlayerInfo): PlayerEditorValues {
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

export interface OverallStats {
  eloRank?: Record<string, number>;
  agonScaledSkill?: Record<string, number>;
  lastPlayed?: Record<string, number>;
}

export interface EnrichedPlayer extends PlayerInfo {
  elo: number | null;
  agon: number | null;
  statusLabel: string;
  activityStatus: PlayerActivityStatus;
  resolvedLastActiveAt: number | null;
}

const KNOWN_ACTIVE_STATUSES = new Set(['available', 'busy', 'waiting', 'error', 'active']);

export function playerStatusLabel(p: PlayerInfo): string {
  if (!p.isEnabled) return 'inactive';
  const normalized = (p.infoStatus || '').trim().toLowerCase();
  if (KNOWN_ACTIVE_STATUSES.has(normalized)) return normalized;
  return 'active';
}

export function toneForPlayerStatus(p: PlayerInfo): StatusTone {
  if (!p.isEnabled) return 'info';
  const label = playerStatusLabel(p);
  if (label === 'error') return 'danger';
  if (label === 'busy' || label === 'waiting') return 'info';
  return 'success';
}

export interface TournamentInfo {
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

export interface GameMeta {
  gameName?: string;
  numRoles?: number;
  version?: number;
  stylesheet?: string;
  user_interface?: string;
  roleNames?: string[];
}

export function formatElo(val: number): string {
  const rounded = Math.round(val);
  return String(Object.is(rounded, -0) ? 0 : rounded);
}

export interface MatchSummary {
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

export interface MatchSnapshot {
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

export const TABS: { key: TabKey; label: string }[] = [
  { key: 'overview', label: 'Overview' },
  { key: 'play', label: 'Play' },
  { key: 'players', label: 'Players' },
  { key: 'tournaments', label: 'Tournaments' },
  { key: 'admin', label: 'Admin' }
];

export function formatSeatSummary(choices: string[]): string {
  return choices
    .map((c) => {
      if (c === 'human' || !c) return 'Human';
      if (c === 'random') return 'Random';
      if (c.startsWith('tiltyard://')) return c.slice('tiltyard://'.length);
      return c;
    })
    .join(' vs ');
}

export function matchSummaryUrl(spectatorMatchKey?: string): string {
  const key = (spectatorMatchKey || '').trim();
  if (!key) return '';
  return `https://www.ggp.org/view/tiltyard/matches/${encodeURIComponent(key)}/`;
}

export function toneForStatus(status: string): StatusTone {
  const s = (status || '').toLowerCase();
  if (s === 'available' || s === 'ok' || s === 'completed') return 'success';
  if (s === 'error' || s === 'aborted') return 'danger';
  if (s === 'abandoned') return 'neutral';
  return 'info';
}

export function readSeatTokenFromHash(): string {
  const hash = window.location.hash.replace(/^#/, '');
  const match = hash.match(/seatToken=([^&]+)/);
  return match ? decodeURIComponent(match[1]) : '';
}

export function parseHashParams(): {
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
