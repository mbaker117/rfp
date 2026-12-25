'use client';
import { useState } from 'react';
import { DECISION_REASONS, NOT_ABOUT_THE_MATCH } from '@/src/lib/matching';
import type { DecisionDetails, LearnScope } from '@/src/lib/types';

interface Props {
  /** What is about to be done, for the button: "Use NSX100F". */
  action: string;
  /** The line's own words; the default for a synonym. */
  description: string;
  clientRef?: string | null;
  consultant?: string | null;
  /** Nothing was chosen, so there is nothing to remember. */
  canRemember?: boolean;
  isAdmin?: boolean;
  busy: boolean;
  onSubmit: (details: DecisionDetails) => void;
  onCancel: () => void;
}

/** "Remember this?" (build spec §6.8). Remembering is a choice each time, and the default is not to. */
export function RememberForm({ action, description, clientRef, consultant, canRemember = true, isAdmin = false, busy, onSubmit, onCancel }: Props) {
  const [reason, setReason] = useState('');
  const [scope, setScope] = useState<LearnScope>('none');
  const [aliasText, setAliasText] = useState(description);
  const [note, setNote] = useState('');

  const noSynonym = NOT_ABOUT_THE_MATCH.includes(reason);
  const choices: { value: LearnScope; label: string; disabled?: string }[] = [
    { value: 'none', label: 'Don’t remember' },
    { value: 'tender', label: 'Only in this tender' },
    { value: 'client', label: clientRef ? `Always for ${clientRef}` : 'Always for this client', disabled: clientRef ? undefined : 'say first who the client is' },
    { value: 'consultant', label: consultant ? `When the consultant is ${consultant}` : 'For this consultant', disabled: consultant ? undefined : 'say first who the consultant is' },
    { value: 'alias_global', label: 'These words always mean this product', disabled: noSynonym ? 'not for price or availability' : undefined },
  ];
  const effective = choices.find(c => c.value === scope)?.disabled ? 'none' : scope;

  return (
    <form
      aria-label="Why, and what to remember"
      className="space-y-3 text-sm bg-indigo-50 border border-indigo-200 rounded-md p-3"
      onSubmit={e => {
        e.preventDefault();
        onSubmit({ reason, learnScope: effective, ...(effective === 'alias_global' ? { aliasText } : {}), ...(note.trim() ? { note: note.trim() } : {}) });
      }}
    >
      <label className="block">
        <span className="font-medium text-slate-900">Why?</span>
        <select required autoFocus value={reason} onChange={e => setReason(e.target.value)} className="mt-1 block w-full border border-slate-300 rounded-md px-2 py-1.5 bg-white">
          <option value="" disabled>Choose a reason</option>
          {DECISION_REASONS.map(([code, text]) => <option key={code} value={code}>{text}</option>)}
        </select>
      </label>

      {canRemember && (
        <fieldset className="space-y-1">
          <legend className="font-medium text-slate-900">Remember this?</legend>
          {choices.map(c => (
            <label key={c.value} className={`flex items-baseline gap-2 ${c.disabled ? 'text-slate-500' : 'text-slate-800'}`}>
              <input type="radio" name="learnScope" value={c.value} checked={effective === c.value} disabled={!!c.disabled} onChange={() => setScope(c.value)} />
              <span dir="auto">{c.label}{c.disabled && ` (${c.disabled})`}</span>
            </label>
          ))}
        </fieldset>
      )}

      {effective === 'alias_global' && (
        <label className="block">
          <span className="text-slate-700">Which words of this line?</span>
          <input required value={aliasText} onChange={e => setAliasText(e.target.value)} dir="auto" className="mt-1 block w-full border border-slate-300 rounded-md px-2 py-1.5 bg-white" />
          <span className="text-xs text-slate-600">Shorter words match more lines.{!isAdmin && ' It applies to everybody, so an admin confirms it first.'}</span>
        </label>
      )}

      <label className="block">
        <span className="text-slate-700">Note (optional)</span>
        <input value={note} onChange={e => setNote(e.target.value)} maxLength={1000} dir="auto" className="mt-1 block w-full border border-slate-300 rounded-md px-2 py-1.5 bg-white" />
      </label>

      <div className="flex gap-2">
        <button type="submit" disabled={busy || !reason} className="bg-indigo-600 text-white px-3 py-1.5 rounded-md disabled:opacity-40">{action}</button>
        <button type="button" onClick={onCancel} disabled={busy} className="px-3 py-1.5 text-slate-700">Cancel</button>
      </div>
    </form>
  );
}
