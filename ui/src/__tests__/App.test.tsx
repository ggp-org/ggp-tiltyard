import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { OVERALL_STATS_URL } from '../config';

describe('Tiltyard UI', () => {
  const originalFetch = globalThis.fetch;

  beforeEach(() => {
    window.history.replaceState(null, '', '/#overview');
    globalThis.fetch = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/health')) {
        return new Response(
          JSON.stringify({
            status: 'ok',
            signingKeySource: 'test',
            hostId: '90bd08a7df7b8113a45f1e537c1853c3974006b2',
            schedulerDrained: false,
            activeMatches: 0
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.includes('/data/players/')) {
        return new Response(JSON.stringify({}), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      if (url.includes('/data/tournaments/')) {
        return new Response(JSON.stringify([]), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      if (url.includes('/api/matches')) {
        return new Response(JSON.stringify([]), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      if (url.includes('/api/games')) {
        return new Response(
          JSON.stringify({ ticTacToe: { gameName: 'Tic-Tac-Toe', numRoles: 2, version: 0 } }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.includes('/statistics/')) {
        return new Response(JSON.stringify({ eloRank: {}, agonScaledSkill: {}, lastPlayed: {} }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' }
        });
      }
      return new Response(JSON.stringify({}), { status: 200, headers: { 'Content-Type': 'application/json' } });
    }) as typeof fetch;
  });

  afterEach(() => {
    cleanup();
    globalThis.fetch = originalFetch;
    vi.restoreAllMocks();
  });

  it('exports default OVERALL_STATS_URL pointing to tiltyard host hash', () => {
    expect(OVERALL_STATS_URL).toContain('90bd08a7df7b8113a45f1e537c1853c3974006b2/overall');
  });

  it('renders accessible tablist and switches between tabs', async () => {
    render(<App />);
    const tablist = screen.getByRole('tablist', { name: /tiltyard sections/i });
    expect(tablist).toBeInTheDocument();

    const overviewTab = screen.getByRole('tab', { name: 'Overview' });
    const playTab = screen.getByRole('tab', { name: 'Play' });
    const playersTab = screen.getByRole('tab', { name: 'Players' });
    expect(overviewTab).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('tabpanel')).toHaveAttribute('id', 'panel-overview');

    await waitFor(() => expect(screen.getByText('Healthy')).toBeInTheDocument());

    fireEvent.click(playTab);
    expect(playTab).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('heading', { name: /play a match/i })).toBeInTheDocument();
    expect(screen.getByLabelText(/game/i)).toBeInTheDocument();

    fireEvent.click(playersTab);
    expect(playersTab).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('searchbox', { name: /filter players/i })).toBeInTheDocument();
  });

  it('shows accessible error banner when API request fails', async () => {
    globalThis.fetch = vi.fn(async () => {
      throw new Error('network down');
    }) as typeof fetch;

    render(<App />);
    await waitFor(() => {
      expect(screen.getByText(/unable to reach tiltyard api/i)).toBeInTheDocument();
    });
  });
});
