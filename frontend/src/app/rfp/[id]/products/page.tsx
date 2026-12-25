'use client';

import Link from 'next/link';
import { useParams } from 'next/navigation';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { RememberForm } from '@/src/components/RememberForm';
import { VerdictChip } from '@/src/components/VerdictChip';
import { VerdictList } from '@/src/components/VerdictList';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import { asArray } from '@/src/lib/json';
import { ROUTES, reasonText } from '@/src/lib/matching';
import type { Accessory, Alternative, AppliedRule, AttributeVerdict, DecisionDetails, Learned, MatchResultItem, ProductSearchResult, RfpReport, Route } from '@/src/lib/types';

type Choice = { outcome: 'product' | 'not_found' | 'no_bid'; productId?: number; name: string };

const OUTCOMES = { product: '', not_found: 'No suitable product', no_bid: 'Not quoted' };
const routeOf = (item: MatchResultItem): Route => item.route ?? 'needs_review';

/** Where a person signs off the product for each line (build spec §6.7): the suggestion, its rivals, and why. */
export default function ChooseProductsPage() {
  const { token, role } = useAuth();
  const { id } = useParams<{ id: string }>();
  const rfpId = Number(id);
  const [report, setReport] = useState<RfpReport | null>(null);
  const [route, setRoute] = useState<Route | ''>('');
  const [showDecided, setShowDecided] = useState(false);
  const [currentId, setCurrentId] = useState<number | null>(null);
  const [checked, setChecked] = useState<Set<number>>(new Set());
  const [pending, setPending] = useState<Choice | null>(null);
  const [learned, setLearned] = useState<Learned | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const load = useCallback(async () => {
    if (!token) return;
    try {
      setReport(await api.getReport(rfpId, token));
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }, [rfpId, token]);

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect -- state is set after the fetch resolves
    void load();
  }, [load]);

  const running = report !== null && report.status !== 'done' && report.status !== 'failed';
  useEffect(() => {
    if (!running) return;
    const timer = setInterval(() => void load(), 3000);
    return () => clearInterval(timer);
  }, [running, load]);

  const items = useMemo(() => report?.items ?? [], [report]);
  const open = useMemo(() => items.filter(i => !i.decision), [items]);
  const lines = useMemo(() => (showDecided ? items : open).filter(i => !route || routeOf(i) === route), [items, open, showDecided, route]);
  const index = Math.max(lines.findIndex(l => l.lineId === currentId), 0);
  const current = lines[index];
  const acceptable = useCallback((i: MatchResultItem) => routeOf(i) === 'auto_suggested' && !i.decision, []);
  const selected = lines.filter(l => checked.has(l.lineId) && acceptable(l)).map(l => l.lineId);

  const move = useCallback((to: number) => {
    setCurrentId(lines[Math.min(Math.max(to, 0), lines.length - 1)]?.lineId ?? null);
    setPending(null);
    setLearned(null);
  }, [lines]);

  /** Runs a change, moves on to the next line and reloads. A message about what was learned stays until then. */
  const act = useCallback(async (action: () => Promise<Learned | null | void>) => {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      const taught = (await action()) ?? null;
      setCurrentId(lines[index + 1]?.lineId ?? lines[index - 1]?.lineId ?? null);
      setLearned(taught);
      setPending(null);
      setChecked(new Set());
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }, [busy, lines, index, load]);

  const decide = useCallback((item: MatchResultItem, choice: Choice, details?: DecisionDetails) => act(async () =>
    (await api.matches.decide(rfpId, item.lineId, { outcome: choice.outcome, productId: choice.productId, ...details }, token)).learned), [act, rfpId, token]);

  /** Agreeing needs no reason. Anything else is a correction, and the form asks why. */
  const choose = useCallback((item: MatchResultItem, choice: Choice) => {
    if (choice.outcome === 'product' ? choice.productId === item.suggestedProductId : choice.outcome === 'not_found' && !item.suggestedProductId) void decide(item, choice);
    else setPending(choice);
  }, [decide]);

  const acceptAll = useCallback((ids: number[]) => act(async () => { await api.matches.accept(rfpId, ids, token); }), [act, rfpId, token]);
  const toggle = useCallback((lineId: number) => setChecked(prev => {
    const next = new Set(prev);
    if (!next.delete(lineId)) next.add(lineId);
    return next;
  }), []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      if (pending || !current || running || e.ctrlKey || e.metaKey || e.altKey) return;
      if (target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName) && (target as HTMLInputElement).type !== 'checkbox') return;
      if (e.key === 'j' || e.key === 'ArrowDown') { e.preventDefault(); move(index + 1); }
      else if (e.key === 'k' || e.key === 'ArrowUp') { e.preventDefault(); move(index - 1); }
      else if (e.key === 'a' && current.suggestedProductId && !current.decision) void decide(current, { outcome: 'product', productId: current.suggestedProductId, name: '' });
      else if (e.key === 'x' && acceptable(current)) toggle(current.lineId);
      else if (/^[1-5]$/.test(e.key)) {
        const alt = asArray<Alternative>(current.alternatives)[Number(e.key) - 1];
        if (alt) { e.preventDefault(); setPending({ outcome: 'product', productId: alt.productId, name: alt.name }); }
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [pending, current, running, index, move, decide, toggle, acceptable]);

  if (!token) return null;
  const key = 'px-1 bg-slate-100 rounded';
  const count = (r: Route) => (showDecided ? items : open).filter(i => routeOf(i) === r).length;

  return (
    <main className="min-h-screen bg-slate-50">
      <nav className="bg-white border-b border-slate-200 px-6 py-3 flex items-center gap-4">
        <Link href={`/rfp/${id}`} className="text-sm text-slate-500 hover:text-indigo-600">← Report</Link>
        <h1 className="text-sm font-medium text-slate-700">Choose products</h1>
        <p className="ml-auto text-xs text-slate-500">
          <kbd className={key}>j</kbd>/<kbd className={key}>k</kbd> move{' · '}<kbd className={key}>a</kbd> accept the suggestion
          {' · '}<kbd className={key}>1</kbd>–<kbd className={key}>5</kbd> take an alternative{' · '}<kbd className={key}>x</kbd> select
        </p>
      </nav>

      <div className="max-w-7xl mx-auto py-6 px-4 space-y-4">
        {error && <p role="alert" className="text-sm text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>}
        {learned && (
          <p role="status" className={`text-sm rounded-md px-3 py-2 border ${learned.status === 'applied' ? 'text-emerald-900 bg-emerald-50 border-emerald-200' : 'text-amber-900 bg-amber-50 border-amber-200'}`}>
            {learned.message}
          </p>
        )}
        {running && <p role="status" className="text-sm text-slate-700 bg-slate-100 rounded-md px-3 py-2">The tender is being matched. This page updates by itself.</p>}
        {report && <Parties key={`${report.clientRef}|${report.consultant}`} rfpId={rfpId} token={token} report={report} disabled={running} onChanged={load} onError={setError} />}

        {report && (
          <div className="flex flex-wrap items-center gap-3 text-sm">
            <select aria-label="Show" value={route} onChange={e => setRoute(e.target.value as Route | '')} className="border border-slate-300 rounded-md px-2 py-1 bg-white">
              <option value="">All lines ({(showDecided ? items : open).length})</option>
              {(Object.keys(ROUTES) as Route[]).map(r => <option key={r} value={r}>{ROUTES[r]} ({count(r)})</option>)}
            </select>
            <label className="flex items-center gap-1.5 text-slate-600">
              <input type="checkbox" checked={showDecided} onChange={e => setShowDecided(e.target.checked)} /> Show decided lines ({items.length - open.length})
            </label>
            {selected.length > 0 && (
              <button onClick={() => void acceptAll(selected)} disabled={busy || running} className="ml-auto bg-emerald-600 text-white px-3 py-1.5 rounded-md disabled:opacity-40">
                Accept {selected.length} selected
              </button>
            )}
          </div>
        )}

        {report && lines.length === 0 && !running && (
          <p className="text-sm text-slate-500 bg-white border border-slate-200 rounded-md px-3 py-8 text-center">
            {items.length === 0 ? 'This tender has no matched lines.' : open.length === 0 ? 'Every line is decided.' : 'No lines match this filter.'}
          </p>
        )}

        {current && (
          <div className="grid grid-cols-1 lg:grid-cols-[1fr_480px] gap-4 items-start">
            <div className="bg-white border border-slate-200 rounded-md overflow-x-auto">
              <table className="w-full text-sm">
                <thead className="bg-slate-50 text-slate-600 text-xs text-left">
                  <tr>
                    <th className="px-3 py-2">
                      <input type="checkbox" aria-label="Select every line that is ready to accept" checked={selected.length > 0 && lines.filter(acceptable).every(l => checked.has(l.lineId))}
                        onChange={e => setChecked(new Set(e.target.checked ? lines.filter(acceptable).map(l => l.lineId) : []))} />
                    </th>
                    <th className="px-3 py-2">Item</th>
                    <th className="px-3 py-2">Requirement</th>
                    <th className="px-3 py-2">Product</th>
                    <th className="px-3 py-2">State</th>
                  </tr>
                </thead>
                <tbody>
                  {lines.map((line, i) => (
                    <tr key={line.lineId} onClick={() => move(i)} aria-selected={i === index}
                      className={`border-t border-slate-100 cursor-pointer ${i === index ? 'bg-indigo-50' : 'hover:bg-slate-50'}`}>
                      <td className="px-3 py-2" onClick={e => e.stopPropagation()}>
                        <input type="checkbox" aria-label={`Select line ${line.lineNo ?? line.lineId}`} checked={checked.has(line.lineId)} disabled={!acceptable(line)} onChange={() => toggle(line.lineId)} />
                      </td>
                      <td className="px-3 py-2 whitespace-nowrap text-slate-500">{line.lineNo ?? '—'}</td>
                      <td className="px-3 py-2" dir="auto"><span className="line-clamp-2">{line.description}</span></td>
                      <td className="px-3 py-2" dir="auto">{line.decision ? line.decision.name ?? OUTCOMES[line.decision.outcome] : line.matchedProduct ?? '—'}</td>
                      <td className="px-3 py-2 text-xs whitespace-nowrap">
                        {line.decision ? <span className="text-emerald-700">Decided</span>
                          : <span className={{ auto_suggested: 'text-emerald-700', needs_review: 'text-amber-800', not_found: 'text-slate-600' }[routeOf(line)]}>{ROUTES[routeOf(line)]}</span>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <LinePanel
              key={current.lineId} item={current} rfpId={rfpId} token={token} busy={busy || running} pending={pending}
              onChoose={choice => choose(current, choice)}
              onUndo={() => void act(async () => { await api.matches.undo(rfpId, current.lineId, token); })}
              form={pending && (
                <RememberForm
                  action={pending.outcome === 'product' ? `Use ${pending.name}` : OUTCOMES[pending.outcome]} description={current.description ?? ''}
                  clientRef={report?.clientRef} consultant={report?.consultant} canRemember={pending.outcome === 'product'} isAdmin={role === 'ADMIN'} busy={busy}
                  onSubmit={details => void decide(current, pending, details)} onCancel={() => setPending(null)}
                />
              )}
            />
          </div>
        )}
      </div>
    </main>
  );
}

function Parties({ rfpId, token, report, disabled, onChanged, onError }: {
  rfpId: number; token: string; report: RfpReport; disabled: boolean; onChanged: () => Promise<void>; onError: (message: string) => void;
}) {
  const [client, setClient] = useState(report.clientRef ?? '');
  const [consultant, setConsultant] = useState(report.consultant ?? '');
  const [saving, setSaving] = useState(false);
  const changed = client.trim() !== (report.clientRef ?? '') || consultant.trim() !== (report.consultant ?? '');
  const field = 'mt-0.5 block border border-slate-300 rounded-md px-2 py-1 bg-white text-slate-900';

  const run = async (action: () => Promise<unknown>) => {
    setSaving(true);
    try { await action(); await onChanged(); } catch (e) { onError(e instanceof Error ? e.message : String(e)); } finally { setSaving(false); }
  };
  return (
    <form className="flex flex-wrap items-end gap-3 text-xs text-slate-600" onSubmit={e => { e.preventDefault(); void run(() => api.matches.setParties(rfpId, { clientRef: client, consultant }, token)); }}>
      <label>Client<input value={client} onChange={e => setClient(e.target.value)} maxLength={200} dir="auto" className={field} /></label>
      <label>Consultant<input value={consultant} onChange={e => setConsultant(e.target.value)} maxLength={200} dir="auto" className={field} /></label>
      {changed && <button disabled={saving || disabled} className="border border-slate-300 bg-white px-3 py-1.5 rounded-md disabled:opacity-40">Save</button>}
      <button type="button" disabled={saving || disabled || changed} onClick={() => void run(() => api.triggerMatch(rfpId, token))}
        title="Applies rules for this client and consultant. Your decisions stay; existing proposals are removed." className="border border-slate-300 bg-white px-3 py-1.5 rounded-md disabled:opacity-40">
        Match again
      </button>
      <span className="pb-1.5">Rules and remembered choices can depend on both. Matching again keeps your decisions and removes existing proposals.</span>
    </form>
  );
}

function LinePanel({ item, rfpId, token, busy, pending, form, onChoose, onUndo }: {
  item: MatchResultItem; rfpId: number; token: string; busy: boolean; pending: Choice | null; form: React.ReactNode; onChoose: (choice: Choice) => void; onUndo: () => void;
}) {
  const [q, setQ] = useState('');
  const [found, setFound] = useState<ProductSearchResult[] | null>(null);
  const [searchError, setSearchError] = useState('');
  const alternatives = asArray<Alternative>(item.alternatives);
  const rules = asArray<AppliedRule>(item.rulesApplied);
  const accessories = asArray<Accessory>(item.accessories);
  const button = 'border border-slate-300 px-2.5 py-1 rounded-md text-xs shrink-0 disabled:opacity-40';

  const search = async () => {
    setSearchError('');
    try { setFound(await api.matches.search(rfpId, item.lineId, q, token)); } catch (e) { setSearchError(e instanceof Error ? e.message : String(e)); }
  };

  return (
    <aside className="bg-white border border-slate-200 rounded-md p-4 space-y-4 lg:sticky lg:top-4 lg:max-h-[calc(100vh-2rem)] lg:overflow-y-auto">
      <div>
        <h2 className="text-sm font-medium text-slate-900" dir="auto">{item.lineNo && `${item.lineNo} `}{item.description}</h2>
        {item.needsReview && <p className="text-xs text-amber-800 mt-1">The requirement itself still <Link href={`/rfp/${rfpId}/review`} className="underline">needs a check</Link>.</p>}
      </div>

      {item.decision && (
        <div className="flex items-center gap-3 text-sm bg-emerald-50 text-emerald-900 rounded-md px-3 py-2">
          <span dir="auto">Decided: {item.decision.name ?? OUTCOMES[item.decision.outcome]}</span>
          <button onClick={onUndo} disabled={busy} className="ml-auto underline disabled:opacity-40">Undo</button>
        </div>
      )}

      {pending ? form : (
        <>
          <section className="space-y-2">
            <h3 className="text-xs font-medium text-slate-600">Suggested</h3>
            {item.suggestedProductId ? (
              <>
                <div className="flex items-start gap-3">
                  <p className="text-sm text-slate-900" dir="auto">{item.matchedProduct} <span className="text-slate-500">{item.mpn}</span><VerdictChip verdict={item.lineVerdict} /></p>
                  {!item.decision && (
                    <button onClick={() => onChoose({ outcome: 'product', productId: item.suggestedProductId!, name: item.matchedProduct ?? '' })} disabled={busy} className="ml-auto bg-emerald-600 text-white px-3 py-1 rounded-md text-sm shrink-0 disabled:opacity-40">Accept</button>
                  )}
                </div>
                {item.explanation && <p className="text-sm text-slate-700" dir="auto">{item.explanation}</p>}
                <VerdictList verdicts={asArray<AttributeVerdict>(item.attributeVerdicts)} />
              </>
            ) : <p className="text-sm text-slate-700">No product.</p>}
            {reasonText(item) && <p className="text-xs text-amber-800">{reasonText(item)}</p>}
            {item.stalenessNote && <p className="text-xs text-amber-800">{item.stalenessNote}</p>}
            {accessories.map(a => (
              <p key={a.mpn} className={`text-xs ${a.productId ? 'text-slate-700' : 'text-red-700'}`}>Also needed: {a.name ?? a.mpn}{!a.productId && ', which none of the chosen suppliers offers'}</p>
            ))}
            {rules.map(r => <p key={r.ruleId} className="text-xs text-slate-600" dir="auto">Rule: {r.note ? `${r.note}. ` : ''}{r.effect}</p>)}
          </section>

          {alternatives.length > 0 && (
            <section className="space-y-2">
              <h3 className="text-xs font-medium text-slate-600">Alternatives</h3>
              <ol className="space-y-2">
                {alternatives.map((alt, i) => (
                  <li key={alt.productId} className="flex items-start gap-3 text-sm">
                    <span className="text-xs text-slate-500 pt-0.5">{i + 1}</span>
                    <span dir="auto">
                      {alt.name} <span className="text-slate-500">{alt.mpn}</span><VerdictChip verdict={alt.lineVerdict} />
                      {(alt.relaxations?.length ?? 0) > 0 && <span className="block text-xs text-amber-800">Does not meet or state: {alt.relaxations!.join(', ')}</span>}
                    </span>
                    <button onClick={() => onChoose({ outcome: 'product', productId: alt.productId, name: alt.name })} disabled={busy} aria-label={`Use ${alt.name}`} className={`ml-auto ${button}`}>Use</button>
                  </li>
                ))}
              </ol>
            </section>
          )}

          <section className="space-y-2">
            <form className="flex gap-2" onSubmit={e => { e.preventDefault(); void search(); }}>
              <input aria-label="Search for another product" placeholder="Name or part number" value={q} onChange={e => setQ(e.target.value)} className="flex-1 border border-slate-300 rounded-md px-2 py-1 text-sm" />
              <button disabled={q.trim().length < 2} className={button}>Search</button>
            </form>
            {searchError && <p role="alert" className="text-xs text-red-700">{searchError}</p>}
            {found?.length === 0 && <p className="text-xs text-slate-500">The chosen suppliers offer nothing with that name or number.</p>}
            <ul className="space-y-2">
              {found?.map(p => (
                <li key={p.productId} className="flex items-start gap-3 text-sm">
                  <span dir="auto">
                    {p.name} <span className="text-slate-500">{p.mpn}</span><VerdictChip verdict={p.lineVerdict} />
                    {p.ruledOut && <span className="block text-xs text-red-700">A rule says not to offer this here.</span>}
                    {(p.notConfirmed?.length ?? 0) > 0 && <span className="block text-xs text-amber-800">Does not meet or state: {p.notConfirmed!.join(', ')}</span>}
                  </span>
                  <button onClick={() => onChoose({ outcome: 'product', productId: p.productId, name: p.name })} disabled={busy} aria-label={`Use ${p.name}`} className={`ml-auto ${button}`}>Use</button>
                </li>
              ))}
            </ul>
          </section>

          <div className="flex gap-2 pt-3 border-t border-slate-100">
            <button onClick={() => onChoose({ outcome: 'not_found', name: '' })} disabled={busy} className={button}>No suitable product</button>
            <button onClick={() => onChoose({ outcome: 'no_bid', name: '' })} disabled={busy} className={button}>Do not quote this line</button>
          </div>
        </>
      )}
    </aside>
  );
}
