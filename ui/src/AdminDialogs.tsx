import type { FormEvent } from 'react';
import { useEffect, useId, useRef, useState } from 'react';

export interface PlayerEditorValues {
  name: string;
  theURL: string;
  gdlVersion: string;
  isEnabled: boolean;
  isPingable: boolean;
  isRegisteredForTourney: boolean;
  visibleWebsite: string;
  visibleEmail: string;
  countryCode: string;
  exponentURL: string;
  exponentVizURL: string;
}

export interface PlayerEditorDialogProps {
  open: boolean;
  mode: 'create' | 'edit';
  initial: PlayerEditorValues;
  saving: boolean;
  error: string;
  onClose: () => void;
  onSave: (values: PlayerEditorValues) => Promise<void>;
}

function attachClosedByFallback(dialog: HTMLDialogElement | null) {
  if (!dialog || typeof HTMLDialogElement === 'undefined') return () => {};
  if ('closedBy' in HTMLDialogElement.prototype) return () => {};
  const isOutside = (e: PointerEvent) => {
    const r = dialog.getBoundingClientRect();
    return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
  };
  let pressedOutside = false;
  const onDown = (e: PointerEvent) => {
    pressedOutside = isOutside(e);
  };
  const onUp = (e: PointerEvent) => {
    if (pressedOutside && isOutside(e)) dialog.close();
    pressedOutside = false;
  };
  dialog.addEventListener('pointerdown', onDown);
  dialog.addEventListener('pointerup', onUp);
  return () => {
    dialog.removeEventListener('pointerdown', onDown);
    dialog.removeEventListener('pointerup', onUp);
  };
}

export function PlayerEditorDialog({
  open,
  mode,
  initial,
  saving,
  error,
  onClose,
  onSave
}: PlayerEditorDialogProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const titleId = useId();
  const [form, setForm] = useState<PlayerEditorValues>(initial);

  useEffect(() => {
    if (open) {
      setForm(initial);
    }
  }, [open, initial]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open) {
      if (!dialog.open && typeof dialog.showModal === 'function') dialog.showModal();
    } else if (dialog.open && typeof dialog.close === 'function') {
      dialog.close();
    }
  }, [open]);

  useEffect(() => attachClosedByFallback(dialogRef.current), []);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    await onSave(form);
  };

  return (
    <dialog
      ref={dialogRef}
      className="ty-dialog"
      aria-labelledby={titleId}
      {...({ closedby: 'any' } as Record<string, string>)}
      onClose={() => {
        const dialog = dialogRef.current;
        if (dialog) dialog.returnValue = '';
        onClose();
      }}
    >
      <div className="ty-dialog-inner">
        <div className="ty-dialog-head">
          <h1 id={titleId} className="ty-dialog-title">
            {mode === 'create' ? 'Register New Player' : `Edit Player: ${initial.name}`}
          </h1>
          <button
            type="button"
            className="ggp-auth-dialog-close"
            aria-label="Close player editor"
            onClick={onClose}
          >
            ×
          </button>
        </div>

        {error && (
          <div className="ggp-auth-alert ggp-auth-alert-error" role="alert">
            {error}
          </div>
        )}

        <form onSubmit={(e) => void handleSubmit(e)} className="ty-dialog-form">
          <div className="ty-form-grid">
            <div className="ty-field">
              <label htmlFor="pe-name">Player Name</label>
              <input
                id="pe-name"
                type="text"
                required
                pattern="[A-Za-z0-9_-]{2,49}"
                title="2-49 letters, digits, dashes, or underscores"
                readOnly={mode === 'edit'}
                value={form.name}
                onChange={(e) => setForm({ ...form, name: e.target.value })}
                placeholder="MyAwesomeBot"
                autoFocus={mode === 'create'}
              />
            </div>

            <div className="ty-field">
              <label htmlFor="pe-gdl">GDL Version</label>
              <select
                id="pe-gdl"
                value={form.gdlVersion}
                onChange={(e) => setForm({ ...form, gdlVersion: e.target.value })}
              >
                <option value="GDLv1">GDLv1</option>
                <option value="GDLv2">GDLv2</option>
              </select>
            </div>
          </div>

          <div className="ty-field">
            <label htmlFor="pe-url">Player Endpoint URL</label>
            <input
              id="pe-url"
              type="url"
              value={form.theURL}
              onChange={(e) => setForm({ ...form, theURL: e.target.value })}
              placeholder="https://my-bot.example.com:9147/"
              autoFocus={mode === 'edit'}
            />
          </div>

          <div className="ty-checkbox-row">
            <label className="ty-toggle-label">
              <input
                type="checkbox"
                checked={form.isEnabled}
                onChange={(e) => setForm({ ...form, isEnabled: e.target.checked })}
              />
              Active
            </label>
            <label className="ty-toggle-label">
              <input
                type="checkbox"
                checked={form.isPingable}
                onChange={(e) => setForm({ ...form, isPingable: e.target.checked })}
              />
              Pingable
            </label>
            <label className="ty-toggle-label">
              <input
                type="checkbox"
                checked={form.isRegisteredForTourney}
                onChange={(e) => setForm({ ...form, isRegisteredForTourney: e.target.checked })}
              />
              Registered for tournament
            </label>
          </div>

          <div className="ty-form-grid">
            <div className="ty-field">
              <label htmlFor="pe-website">Website (optional)</label>
              <input
                id="pe-website"
                type="url"
                value={form.visibleWebsite}
                onChange={(e) => setForm({ ...form, visibleWebsite: e.target.value })}
                placeholder="https://example.com"
              />
            </div>

            <div className="ty-field">
              <label htmlFor="pe-email">Public Contact Email (optional)</label>
              <input
                id="pe-email"
                type="email"
                value={form.visibleEmail}
                onChange={(e) => setForm({ ...form, visibleEmail: e.target.value })}
                placeholder="you@example.com"
              />
            </div>

            <div className="ty-field">
              <label htmlFor="pe-country">Country Code (2-letter ISO, optional)</label>
              <input
                id="pe-country"
                type="text"
                maxLength={2}
                value={form.countryCode}
                onChange={(e) => setForm({ ...form, countryCode: e.target.value.toUpperCase() })}
                placeholder="US"
              />
            </div>

            <div className="ty-field">
              <label htmlFor="pe-exp-url">Exponent URL (optional)</label>
              <input
                id="pe-exp-url"
                type="url"
                value={form.exponentURL}
                onChange={(e) => setForm({ ...form, exponentURL: e.target.value })}
              />
            </div>
          </div>

          <div className="ty-field">
            <label htmlFor="pe-exp-viz">Exponent Visualization URL (optional)</label>
            <input
              id="pe-exp-viz"
              type="url"
              value={form.exponentVizURL}
              onChange={(e) => setForm({ ...form, exponentVizURL: e.target.value })}
            />
          </div>

          <div className="ty-row-actions" style={{ justifyContent: 'flex-end', marginTop: '0.5rem' }}>
            <button type="button" className="ty-btn" onClick={onClose} disabled={saving}>
              Cancel
            </button>
            <button type="submit" className="ty-btn ty-btn-primary" disabled={saving}>
              {saving ? 'Saving…' : mode === 'create' ? 'Register Player' : 'Save Changes'}
            </button>
          </div>
        </form>
      </div>
    </dialog>
  );
}

export interface CreateTournamentValues {
  id: string;
  name: string;
  useRegisteredPlayers: boolean;
  customPlayers: string;
  hasBegun: boolean;
  configYaml: string;
}

export interface CreateTournamentDialogProps {
  open: boolean;
  saving: boolean;
  error: string;
  onClose: () => void;
  onCreate: (values: CreateTournamentValues) => Promise<void>;
}

const DEFAULT_TOURNEY_FORM: CreateTournamentValues = {
  id: '',
  name: '',
  useRegisteredPlayers: true,
  customPlayers: '',
  hasBegun: false,
  configYaml: ''
};

export function CreateTournamentDialog({
  open,
  saving,
  error,
  onClose,
  onCreate
}: CreateTournamentDialogProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const titleId = useId();
  const [form, setForm] = useState<CreateTournamentValues>(DEFAULT_TOURNEY_FORM);

  useEffect(() => {
    if (open) setForm(DEFAULT_TOURNEY_FORM);
  }, [open]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open) {
      if (!dialog.open && typeof dialog.showModal === 'function') dialog.showModal();
    } else if (dialog.open && typeof dialog.close === 'function') {
      dialog.close();
    }
  }, [open]);

  useEffect(() => attachClosedByFallback(dialogRef.current), []);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    await onCreate(form);
  };

  return (
    <dialog
      ref={dialogRef}
      className="ty-dialog"
      aria-labelledby={titleId}
      {...({ closedby: 'any' } as Record<string, string>)}
      onClose={() => {
        const dialog = dialogRef.current;
        if (dialog) dialog.returnValue = '';
        onClose();
      }}
    >
      <div className="ty-dialog-inner">
        <div className="ty-dialog-head">
          <h1 id={titleId} className="ty-dialog-title">
            Create New Tournament
          </h1>
          <button
            type="button"
            className="ggp-auth-dialog-close"
            aria-label="Close tournament dialog"
            onClick={onClose}
          >
            ×
          </button>
        </div>

        {error && (
          <div className="ggp-auth-alert ggp-auth-alert-error" role="alert">
            {error}
          </div>
        )}

        <form onSubmit={(e) => void handleSubmit(e)} className="ty-dialog-form">
          <div className="ty-form-grid">
            <div className="ty-field">
              <label htmlFor="ct-id">Tournament Key</label>
              <input
                id="ct-id"
                type="text"
                required
                pattern="[A-Za-z0-9_-]{2,49}"
                title="2-49 letters, digits, dashes, or underscores"
                placeholder="tiltyard_open_2027"
                value={form.id}
                onChange={(e) => setForm({ ...form, id: e.target.value })}
                autoFocus
              />
            </div>

            <div className="ty-field">
              <label htmlFor="ct-name">Display Name</label>
              <input
                id="ct-name"
                type="text"
                maxLength={120}
                placeholder="Tiltyard Open 2027"
                value={form.name}
                onChange={(e) => setForm({ ...form, name: e.target.value })}
              />
            </div>
          </div>

          <div className="ty-checkbox-row">
            <label className="ty-toggle-label">
              <input
                type="checkbox"
                checked={form.useRegisteredPlayers}
                onChange={(e) => setForm({ ...form, useRegisteredPlayers: e.target.checked })}
              />
              Include active tournament-registered players
            </label>
            <label className="ty-toggle-label">
              <input
                type="checkbox"
                checked={form.hasBegun}
                onChange={(e) => setForm({ ...form, hasBegun: e.target.checked })}
              />
              Mark as started immediately
            </label>
          </div>

          <div className="ty-field">
            <label htmlFor="ct-players">Override Player List (comma-separated, optional)</label>
            <input
              id="ct-players"
              type="text"
              placeholder="PlayerOne, PlayerTwo"
              value={form.customPlayers}
              onChange={(e) => setForm({ ...form, customPlayers: e.target.value })}
            />
          </div>

          <div className="ty-field">
            <label htmlFor="ct-yaml">Config YAML (optional)</label>
            <textarea
              id="ct-yaml"
              rows={5}
              value={form.configYaml}
              onChange={(e) => setForm({ ...form, configYaml: e.target.value })}
              placeholder={'tournamentKey: tiltyard_open_2027\nname: Tiltyard Open 2027'}
              className="ty-textarea"
            />
          </div>

          <div className="ty-row-actions" style={{ justifyContent: 'flex-end', marginTop: '0.5rem' }}>
            <button type="button" className="ty-btn" onClick={onClose} disabled={saving}>
              Cancel
            </button>
            <button type="submit" className="ty-btn ty-btn-primary" disabled={saving}>
              {saving ? 'Creating…' : 'Create Tournament'}
            </button>
          </div>
        </form>
      </div>
    </dialog>
  );
}
