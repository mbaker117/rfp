'use client';

import { useCallback, useEffect, useState } from 'react';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import { RULE_TYPES, conditionText } from '@/src/lib/matching';
import type { MatchAlias, MatchQuality, MatchRule, RuleDraft } from '@/src/lib/types';

const SCOPES: Record<MatchRule['scope'], string> = {
  global: 'Every tender', client: 'One client', consultant: 'One consultant', class: 'One product class', principal: 'One make', tender: 'One tender (its number)',
};
const STATES: Record<MatchAlias['status'], string> = { conflict: 'Means two things', pending: 'Waiting for you', active: 'On', off: 'Off' };
const percent = (n: number) => `${(n * 100).toFixed(1)}%`;

/** What the matcher was taught (build spec §6.6, §6.8) and how far its confidence can be trusted (§9). */
export default function MatchingAdminPage() {
  const { token } = useAuth();
  const [aliases, setAliases] = useState<MatchAlias[]>([]);
  const [rules, setRules] = useState<MatchRule[]>([]);
  const [quality, setQuality] = useState<MatchQuality | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    if (!token) return;
    try {
      const [a, r, q] = await Promise.all([api.matching.aliases(token), api.matching.rules(token), api.matching.quality(token)]);
      setAliases(a); setRules(r); setQuality(q);
    } catch (e) { setError(e instanceof Error ? e.message : String(e)); }
  }, [token]);

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect -- state is set after the fetch resolves
    void load();
  }, [load]);

  /** True when it worked, so that a form is cleared only then. */
  const act = async (action: () => Promise<unknown>): Promise<boolean> => {
    setBusy(true);
    setError('');
    try { await action(); await load(); return true; } catch (e) { setError(e instanceof Error ? e.message : String(e)); return false; } finally { setBusy(false); }
  };

  if (!token) return null;
  const button = 'border border-slate-300 bg-white px-2.5 py-1 rounded-md text-xs disabled:opacity-40';
  const cell = 'px-3 py-2 align-top';

  return (
    <div className="p-8 space-y-10 max-w-6xl">
      <h1 className="text-xl font-semibold text-slate-900">Matching</h1>
      {error && <p role="alert" className="text-sm text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>}

      <section className="space-y-3">
        <h2 className="text-base font-medium text-slate-900">Synonyms</h2>
        <p className="text-sm text-slate-600">Words in a tender that always mean one product or one kind of product. They apply to everybody.</p>
        {aliases.length === 0 ? <p className="text-sm text-slate-500">None yet. People propose them when they correct a match.</p> : (
          <table className="w-full text-sm bg-white border border-slate-200">
            <thead className="bg-slate-50 text-xs text-slate-600 text-left"><tr><th className={cell}>Words</th><th className={cell}>Meaning</th><th className={cell}>State</th><th className={cell} /></tr></thead>
            <tbody>
              {aliases.map(a => (
                <tr key={a.id} className="border-t border-slate-100">
                  <td className={cell} dir="auto">{a.alias}</td>
                  <td className={cell} dir="auto">{a.productName ?? a.className} <span className="text-slate-500">{a.productName ? a.mpn : '(kind of product)'}</span></td>
                  <td className={`${cell} ${a.status === 'pending' || a.status === 'conflict' ? 'text-amber-800' : ''}`}>{STATES[a.status]}</td>
                  <td className={`${cell} text-right space-x-2`}>
                    {a.status !== 'active' && <button disabled={busy} className={button} onClick={() => void act(() => api.matching.setAlias(a.id, 'active', token))}>{a.status === 'conflict' ? 'Use this meaning' : 'Switch on'}</button>}
                    {a.status !== 'off' && <button disabled={busy} className={button} onClick={() => void act(() => api.matching.setAlias(a.id, 'off', token))}>{a.status === 'active' ? 'Switch off' : 'Reject'}</button>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>

      <section className="space-y-3">
        <h2 className="text-base font-medium text-slate-900">Rules</h2>
        <p className="text-sm text-slate-600">A rule leaves products out, puts them first or adds to them. It never makes a product comply. Changes count from the next match.</p>
        {rules.length > 0 && (
          <table className="w-full text-sm bg-white border border-slate-200">
            <thead className="bg-slate-50 text-xs text-slate-600 text-left"><tr><th className={cell}>Rule</th><th className={cell}>For</th><th className={cell}>From</th><th className={cell} /></tr></thead>
            <tbody>
              {rules.map(r => (
                <tr key={r.id} className={`border-t border-slate-100 ${r.active ? '' : 'text-slate-500'}`}>
                  <td className={cell} dir="auto">
                    <span className="font-medium">{RULE_TYPES[r.type]}</span> {conditionText(r.predicate.product)}{r.predicate.accessory && ` ${r.predicate.accessory.mpn}`}
                    {r.predicate.when != null && <span className="block text-xs">when the line’s {conditionText(r.predicate.when)}</span>}
                    {r.note && <span className="block text-xs text-slate-500">{r.note}</span>}
                  </td>
                  <td className={cell} dir="auto">{r.scope === 'global' ? 'Every tender' : `${r.scope} ${r.scopeRef}`}{r.userId != null && <span className="block text-xs">only user {r.userId}’s tenders</span>}</td>
                  <td className={cell}>{r.source === 'correction' ? 'a correction' : 'an admin'}</td>
                  <td className={`${cell} text-right space-x-2 whitespace-nowrap`}>
                    {r.userId != null && <button disabled={busy} className={button} onClick={() => void act(() => api.matching.shareRule(r.id, token))}>Apply to everybody</button>}
                    <button disabled={busy} className={button} onClick={() => void act(() => api.matching.setRule(r.id, !r.active, token))}>{r.active ? 'Switch off' : 'Switch on'}</button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
        <RuleForm busy={busy} onCreate={draft => act(() => api.matching.createRule(draft, token))} />
      </section>

      {quality && (
        <section className="space-y-3">
          <h2 className="text-base font-medium text-slate-900">Can the suggestions be trusted?</h2>
          {quality.falseConfidentRate === null ? (
            <p className="text-sm text-slate-600">Nobody has judged a confident suggestion yet, so there is nothing to measure. The current bar ({quality.currentThreshold}) was set on made-up lines.</p>
          ) : (
            <p className="text-sm text-slate-700">
              People overturned <strong>{percent(quality.falseConfidentRate)}</strong> of the confident suggestions ({quality.autoOverturned} of {quality.autoSuggested}). The target is at most {percent(quality.target)}.
            </p>
          )}
          {quality.judged > 0 && (
            <>
              <table className="text-sm bg-white border border-slate-200">
                <thead className="bg-slate-50 text-xs text-slate-600 text-left"><tr><th className={cell}>Confidence</th><th className={cell}>Judged</th><th className={cell}>Right</th></tr></thead>
                <tbody>{quality.calibration.buckets.filter(b => b.judged > 0).map(b => (
                  <tr key={b.from} className="border-t border-slate-100"><td className={cell}>{b.from.toFixed(1)}–{b.to.toFixed(1)}</td><td className={cell}>{b.judged}</td><td className={cell}>{percent(b.correct / b.judged)}</td></tr>
                ))}</tbody>
              </table>
              <p className="text-sm text-slate-600">
                {quality.calibration.threshold === null ? 'No bar would have met the target.'
                  : `A bar of ${quality.calibration.threshold.toFixed(2)} would have met the target; it is ${quality.currentThreshold} now.${quality.calibration.enough ? '' : ' There are too few decisions to rely on that yet.'}`}
              </p>
            </>
          )}
        </section>
      )}
    </div>
  );
}

const EMPTY = { type: 'exclude' as MatchRule['type'], scope: 'global' as MatchRule['scope'], scopeRef: '', words: '', field: 'brand', value: '', mpn: '', note: '' };

/** Covers the everyday rules. Combined conditions go through the API. */
function RuleForm({ busy, onCreate }: { busy: boolean; onCreate: (draft: RuleDraft) => Promise<boolean> }) {
  const [form, setForm] = useState(EMPTY);
  const set = (change: Partial<typeof EMPTY>) => setForm(f => ({ ...f, ...change }));
  const aboutProducts = !['equal_allowed', 'equal_forbidden'].includes(form.type);
  const field = 'mt-0.5 block border border-slate-300 rounded-md px-2 py-1 bg-white text-sm text-slate-900';

  const submit = async () => {
    const values = form.value.split(',').map(v => v.trim()).filter(Boolean);
    const created = await onCreate({
      type: form.type, scope: form.scope, scopeRef: form.scope === 'global' ? null : form.scopeRef, note: form.note || null,
      predicate: {
        ...(form.words.trim() ? { when: { field: 'text', op: 'contains', value: form.words.trim() } } : {}),
        ...(aboutProducts && values.length > 0 ? { product: { field: form.field.trim().toLowerCase().replace(/\s+/g, '_'), op: 'in', value: values } } : {}),
        ...(form.type === 'accessory_bundle' ? { accessory: { mpn: form.mpn } } : {}),
      },
    });
    if (created) setForm(EMPTY);
  };

  return (
    <form aria-label="New rule" className="flex flex-wrap items-end gap-3 text-xs text-slate-600 bg-white border border-slate-200 rounded-md p-3" onSubmit={e => { e.preventDefault(); void submit(); }}>
      <label>Rule<select value={form.type} onChange={e => set({ type: e.target.value as MatchRule['type'] })} className={field}>{Object.entries(RULE_TYPES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
      {form.type === 'accessory_bundle' && <label>Accessory part number<input required value={form.mpn} onChange={e => set({ mpn: e.target.value })} className={field} /></label>}
      {aboutProducts && <>
        <label>Products whose<input value={form.field} onChange={e => set({ field: e.target.value })} className={field} title="brand, name, mpn, class, supplier, or a property such as origin" /></label>
        <label>is one of<input value={form.value} onChange={e => set({ value: e.target.value })} placeholder="ABB, Eaton" dir="auto" className={field} /></label>
      </>}
      <label>When the line contains (optional)<input value={form.words} onChange={e => set({ words: e.target.value })} dir="auto" className={field} /></label>
      <label>Applies to<select value={form.scope} onChange={e => set({ scope: e.target.value as MatchRule['scope'] })} className={field}>{Object.entries(SCOPES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></label>
      {form.scope !== 'global' && <label>Which one<input required value={form.scopeRef} onChange={e => set({ scopeRef: e.target.value })} dir="auto" className={field} /></label>}
      <label>Note<input value={form.note} onChange={e => set({ note: e.target.value })} dir="auto" className={field} /></label>
      <button disabled={busy} className="bg-indigo-600 text-white text-sm px-3 py-1.5 rounded-md disabled:opacity-40">Add rule</button>
    </form>
  );
}
