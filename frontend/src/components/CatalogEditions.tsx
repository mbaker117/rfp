'use client';

import { useCallback, useEffect, useState } from 'react';
import { api } from '@/src/lib/api';
import type { CatalogEdition, EditionGroup, RefreshOverview } from '@/src/lib/types';

const day = (iso: string | null) => (iso ? new Date(iso).toLocaleDateString('en-GB') : null);
const some = (n: number, one: string, many = `${one}s`) => `${n} ${n === 1 ? one : many}`;

/**
 * New editions that wait for a decision, and suppliers nobody has checked lately. An upload for a supplier whose
 * catalog is already live changes nothing until somebody here, or in the list below, says so.
 *
 * `version` goes up when an item in the list below was decided, so that the counts follow.
 */
export default function CatalogEditions({ token, version, onChanged }: { token: string; version: number; onChanged: () => void }) {
  const [data, setData] = useState<RefreshOverview | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [done, setDone] = useState('');
  const [discarding, setDiscarding] = useState<number | null>(null);
  const [showAll, setShowAll] = useState(false);

  const load = useCallback(async () => {
    try {
      setData(await api.catalogRefresh.overview(token));
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }, [token]);

  // eslint-disable-next-line react-hooks/set-state-in-effect -- state is set after the fetch resolves
  useEffect(() => { void load(); }, [load, version]);

  const act = async (work: () => Promise<string>) => {
    setBusy(true);
    setError('');
    setDone('');
    try {
      setDone(await work());
      setDiscarding(null);
      onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      await load();
      setBusy(false);
    }
  };

  const accept = (e: CatalogEdition, group: EditionGroup) => act(async () => {
    const r = await api.catalogRefresh.accept(e.id, group, token);
    return `${some(r.applied, 'difference')} applied.` + (r.left ? ` Left for a decision on each: ${some(r.left, 'conflict')}.` : '');
  });

  if (!data) return error ? <p role="alert" className="text-sm text-red-700">{error}</p> : null;
  const suppliers = showAll ? data.suppliers : data.suppliers.filter(s => s.due);
  const button = 'text-xs px-2 py-1 rounded-md disabled:opacity-40';
  const plain = `${button} border border-slate-300 text-slate-700 hover:bg-slate-50`;

  return (
    <div className="space-y-4">
      {error && <p role="alert" className="text-sm text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>}
      {done && <p role="status" className="text-sm text-emerald-900 bg-emerald-50 rounded-md px-3 py-2">{done}</p>}

      {data.editions.map(e => {
        const total = e.new + e.changed + e.prices + e.missing;
        return (
          <section key={e.id} aria-label={`New edition from ${e.supplier}`} className="border border-indigo-200 bg-indigo-50/40 rounded-md p-3 space-y-2">
            <h2 className="text-sm font-medium text-slate-900" dir="auto">
              New edition from {e.supplier} <span className="font-normal text-slate-600">{e.file} · {day(e.uploadedAt)}</span>
            </h2>
            <p className="text-sm text-slate-700">
              {[e.new && some(e.new, 'new product'), e.changed && some(e.changed, 'changed value'), e.prices && some(e.prices, 'changed price'),
                e.missing && some(e.missing, 'product no longer listed', 'products no longer listed'), e.conflicts && some(e.conflicts, 'conflict with a checked value', 'conflicts with checked values')]
                .filter(Boolean).join(', ')}. None of this is in the live catalog yet.
            </p>
            {!e.complete && <p className="text-xs text-amber-800">Only part of this file could be read, so products missing from it are not reported.</p>}
            <div className="flex flex-wrap gap-2 items-center">
              {total > 0 && <button disabled={busy} onClick={() => void accept(e, 'ALL')} className={`${button} bg-emerald-600 text-white`}>Accept all{e.conflicts ? ' but the conflicts' : ''}</button>}
              {e.prices > 0 && total > e.prices && <button disabled={busy} onClick={() => void accept(e, 'PRICES')} className={plain}>Accept prices only</button>}
              {e.new > 0 && total > e.new && <button disabled={busy} onClick={() => void accept(e, 'NEW')} className={plain}>Accept new products only</button>}
              {e.missing > 0 && total > e.missing && <button disabled={busy} onClick={() => void accept(e, 'MISSING')} className={plain}>Stop offering the missing ones</button>}
              {e.missing > 0 && (
                <button disabled={busy} className={plain} onClick={() => void act(async () => {
                  const r = await api.catalogRefresh.keepMissing(e.id, token);
                  return `${some(r.applied, 'product')} kept.`;
                })}>Keep offering the missing ones</button>
              )}
              {discarding === e.id ? (
                <>
                  <button disabled={busy} className={`${button} bg-red-700 text-white`} onClick={() => void act(async () => {
                    await api.catalogRefresh.discard(e.id, token);
                    return 'The edition was discarded. What you had already accepted stays.';
                  })}>Yes, discard this edition</button>
                  <button disabled={busy} onClick={() => setDiscarding(null)} className={plain}>Cancel</button>
                </>
              ) : <button disabled={busy} onClick={() => setDiscarding(e.id)} className={plain}>Discard: wrong file</button>}
            </div>
          </section>
        );
      })}

      {data.suppliers.length > 0 && (
        <details className="border border-slate-200 rounded-md">
          <summary className="cursor-pointer px-3 py-2 text-sm text-slate-900">
            {data.suppliers.some(s => s.due) ? `${some(data.suppliers.filter(s => s.due).length, 'catalog')} due for a check` : 'No catalog is due for a check'}
          </summary>
          <div className="px-3 pb-3 space-y-2">
            <p className="text-xs text-slate-600">Ask the supplier for the current edition and upload it on the supplier&apos;s page. If there is none, say so here.</p>
            <table className="w-full text-sm">
              <thead className="text-xs text-slate-600">
                <tr><th className="text-left py-1">Supplier</th><th className="text-left py-1">Last checked</th><th className="text-left py-1">Check every</th><th /></tr>
              </thead>
              <tbody>
                {suppliers.map(s => (
                  <tr key={s.supplierId} className="border-t border-slate-100">
                    <td className="py-1.5" dir="auto">{s.supplier}</td>
                    <td className="py-1.5">
                      {day(s.checkedAt) ?? 'Never'}
                      {s.old && <span className="block text-xs text-amber-800">Mentioned in clients&apos; documents</span>}
                    </td>
                    <td className="py-1.5">
                      <input type="number" min={1} max={3650} defaultValue={s.refreshDays} disabled={busy} aria-label={`Days between checks for ${s.supplier}`}
                        className="w-20 border border-slate-300 rounded-md px-2 py-0.5"
                        onBlur={ev => {
                          const days = Number(ev.target.value);
                          if (days !== s.refreshDays) void act(async () => { await api.catalogRefresh.every(s.supplierId, days, token); return `${s.supplier} is now checked every ${some(days, 'day')}.`; });
                        }} /> days
                    </td>
                    <td className="py-1.5 text-right">
                      <button disabled={busy} className={plain} onClick={() => void act(async () => { await api.catalogRefresh.current(s.supplierId, token); return `The catalog of ${s.supplier} is confirmed as current.`; })}>
                        Still current
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
            {data.suppliers.some(s => !s.due) && <button onClick={() => setShowAll(v => !v)} className="text-xs text-indigo-700 underline">{showAll ? 'Show only those due' : 'Show all suppliers'}</button>}
          </div>
        </details>
      )}
    </div>
  );
}
