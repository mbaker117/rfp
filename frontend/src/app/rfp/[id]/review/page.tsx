'use client';

import Link from 'next/link';
import { useParams } from 'next/navigation';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { LineEditor } from '@/src/components/LineEditor';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import { reasonLabel, sourceLabel } from '@/src/lib/reviewReasons';
import type { LineEdit, TenderReview } from '@/src/lib/types';

/**
 * The review queue of one tender (build spec §5.1 E6): a keyboard-first table beside the source of the selected line.
 * Only flagged lines are shown unless the reviewer asks for all of them.
 */
export default function TenderReviewPage() {
  const { token } = useAuth();
  const { id } = useParams<{ id: string }>();
  const rfpId = Number(id);
  const [review, setReview] = useState<TenderReview | null>(null);
  const [reason, setReason] = useState('');
  const [page, setPage] = useState('');
  const [showAll, setShowAll] = useState(false);
  const [currentId, setCurrentId] = useState<number | null>(null);
  const [checked, setChecked] = useState<Set<number>>(new Set());
  const [editing, setEditing] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [crop, setCrop] = useState<{ lineId: number; url: string | null } | null>(null);

  const load = useCallback(async () => {
    if (!token) return;
    try {
      setReview(await api.tenderReview.get(rfpId, token));
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }, [rfpId, token]);

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect -- state is set after the fetch resolves
    void load();
  }, [load]);

  const flagged = useMemo(() => review?.lines.filter(l => l.needsReview) ?? [], [review]);
  const reasons = useMemo(() => {
    const counts = new Map<string, number>();
    flagged.forEach(l => l.reasons.forEach(r => counts.set(r, (counts.get(r) ?? 0) + 1)));
    return [...counts].sort((a, b) => b[1] - a[1]);
  }, [flagged]);
  const pages = useMemo(
    () => [...new Set((showAll ? review?.lines ?? [] : flagged).map(l => l.source?.page).filter((p): p is number => p != null))].sort((a, b) => a - b),
    [review, flagged, showAll],
  );
  const lines = useMemo(
    () => (showAll ? review?.lines ?? [] : flagged)
      .filter(l => !reason || l.reasons.includes(reason))
      .filter(l => !page || String(l.source?.page) === page),
    [review, flagged, showAll, reason, page],
  );

  const index = Math.max(lines.findIndex(l => l.id === currentId), 0);
  const current = lines[index];
  // Only what is on screen can be accepted: a line checked under another filter has not been looked at here.
  const selected = lines.filter(l => checked.has(l.id) && l.needsReview).map(l => l.id);

  const move = useCallback((to: number) => {
    setCurrentId(lines[Math.min(Math.max(to, 0), lines.length - 1)]?.id ?? null);
    setEditing(false);
    setConfirming(false);
  }, [lines]);

  const act = useCallback(async (action: () => Promise<unknown>) => {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await action();
      // The line after this one takes its place once the queue is reloaded.
      setCurrentId(lines[index + 1]?.id ?? lines[index - 1]?.id ?? null);
      setEditing(false);
      setConfirming(false);
      setChecked(new Set());
      await load();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }, [busy, lines, index, load]);

  const accept = useCallback((ids: number[]) => act(() => api.tenderReview.accept(rfpId, ids, token)), [act, rfpId, token]);
  const toggle = useCallback((lineId: number) => setChecked(prev => {
    const next = new Set(prev);
    if (!next.delete(lineId)) next.add(lineId);
    return next;
  }), []);

  const cropLine = current?.hasCrop ? current.id : null;
  useEffect(() => {
    if (!token || cropLine === null) return;
    let url: string | null = null;
    let cancelled = false;
    void api.tenderReview.crop(rfpId, cropLine, token).catch(() => null).then(blob => {
      if (cancelled) return;
      url = blob && URL.createObjectURL(blob);
      setCrop({ lineId: cropLine, url });
    });
    return () => {
      cancelled = true;
      if (url) URL.revokeObjectURL(url);
    };
  }, [rfpId, token, cropLine]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      if (editing || !current || e.ctrlKey || e.metaKey || e.altKey) return;
      if (target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName) && (target as HTMLInputElement).type !== 'checkbox') return;
      if (e.key === 'j' || e.key === 'ArrowDown') { e.preventDefault(); move(index + 1); }
      else if (e.key === 'k' || e.key === 'ArrowUp') { e.preventDefault(); move(index - 1); }
      else if (e.key === 'a' && current.needsReview) void accept([current.id]);
      else if (e.key === 'e') { e.preventDefault(); setEditing(true); }
      else if (e.key === 'x') toggle(current.id);
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [editing, current, index, move, accept, toggle]);

  if (!token) return null;
  const key = 'px-1 bg-slate-100 rounded';
  const issues = review?.extraction?.issues ?? [];
  const skipped = review?.extraction?.skipped ?? [];

  return (
    <main className="min-h-screen bg-slate-50">
      <nav className="bg-white border-b border-slate-200 px-6 py-3 flex items-center gap-4">
        <Link href={`/rfp/${id}`} className="text-sm text-slate-500 hover:text-indigo-600">← Report</Link>
        <h1 className="text-sm font-medium text-slate-700" dir="auto">Review {review?.filename ?? ''}</h1>
        <p className="ml-auto text-xs text-slate-500">
          <kbd className={key}>j</kbd>/<kbd className={key}>k</kbd> move{' · '}<kbd className={key}>a</kbd> accept
          {' · '}<kbd className={key}>e</kbd> correct{' · '}<kbd className={key}>x</kbd> select
        </p>
      </nav>

      <div className="max-w-7xl mx-auto py-6 px-4 space-y-4">
        {error && <p role="alert" className="text-sm text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>}
        {review?.hasProposals && (
          <p className="text-sm text-slate-700 bg-slate-100 rounded-md px-3 py-2">
            This tender already has proposals. Changes here do not alter them; generate them again from the report.
          </p>
        )}
        {issues.length > 0 && (
          <ul className="text-sm text-amber-900 bg-amber-50 border border-amber-200 rounded-md px-3 py-2 space-y-1">
            {issues.map(issue => <li key={issue.kind + issue.message}>{issue.message}</li>)}
          </ul>
        )}

        {review && (
          <div className="flex flex-wrap items-center gap-3 text-sm">
            <select aria-label="Reason" value={reason} onChange={e => setReason(e.target.value)} className="border border-slate-300 rounded-md px-2 py-1 bg-white">
              <option value="">All reasons ({flagged.length})</option>
              {reasons.map(([code, count]) => <option key={code} value={code}>{reasonLabel(code)} ({count})</option>)}
            </select>
            {pages.length > 1 && (
              <select aria-label="Page" value={page} onChange={e => setPage(e.target.value)} className="border border-slate-300 rounded-md px-2 py-1 bg-white">
                <option value="">All pages</option>
                {pages.map(p => <option key={p} value={p}>Page {p}</option>)}
              </select>
            )}
            <label className="flex items-center gap-1.5 text-slate-600">
              <input type="checkbox" checked={showAll} onChange={e => setShowAll(e.target.checked)} /> Show every line ({review.lines.length})
            </label>
            {selected.length > 0 && (
              <button onClick={() => void accept(selected)} disabled={busy} className="ml-auto bg-emerald-600 text-white px-3 py-1.5 rounded-md disabled:opacity-40">
                Accept {selected.length} selected
              </button>
            )}
          </div>
        )}

        {review && lines.length === 0 && (
          <p className="text-sm text-slate-500 bg-white border border-slate-200 rounded-md px-3 py-8 text-center">
            {flagged.length === 0 ? 'No lines are waiting for a check.' : 'No lines match these filters.'}
          </p>
        )}

        {current && (
          <div className="grid grid-cols-1 lg:grid-cols-[1fr_440px] gap-4 items-start">
            <div className="bg-white border border-slate-200 rounded-md overflow-x-auto">
              <table className="w-full text-sm">
                <thead className="bg-slate-50 text-slate-600 text-xs text-left">
                  <tr>
                    <th className="px-3 py-2">
                      <input type="checkbox" aria-label="Select every line shown" checked={selected.length > 0 && lines.filter(l => l.needsReview).every(l => checked.has(l.id))}
                        onChange={e => setChecked(new Set(e.target.checked ? lines.map(l => l.id) : []))} />
                    </th>
                    <th className="px-3 py-2">Item</th>
                    <th className="px-3 py-2">Requirement</th>
                    <th className="px-3 py-2 text-right">Quantity</th>
                    <th className="px-3 py-2">Check</th>
                  </tr>
                </thead>
                <tbody>
                  {lines.map((line, i) => (
                    <tr key={line.id} onClick={() => move(i)} aria-selected={i === index}
                      className={`border-t border-slate-100 cursor-pointer ${i === index ? 'bg-indigo-50' : 'hover:bg-slate-50'}`}>
                      <td className="px-3 py-2" onClick={e => e.stopPropagation()}>
                        <input type="checkbox" aria-label={`Select line ${line.lineNo}`} checked={checked.has(line.id)} disabled={!line.needsReview} onChange={() => toggle(line.id)} />
                      </td>
                      <td className="px-3 py-2 whitespace-nowrap text-slate-500">{line.lineNo}</td>
                      <td className="px-3 py-2" dir="auto">
                        <span className="line-clamp-2">{line.description}</span>
                        <span className="text-xs text-slate-400">{line.className ?? 'No class'}</span>
                      </td>
                      <td className="px-3 py-2 text-right whitespace-nowrap">{line.qty ?? '—'} {line.qtyUnit ?? ''}</td>
                      <td className="px-3 py-2 text-xs">
                        {line.needsReview
                          ? line.reasons.map(r => <span key={r} className="block text-amber-800">{reasonLabel(r)}</span>)
                          : <span className="text-emerald-700">{line.reviewed ? 'Checked' : 'No doubts'}</span>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <aside className="bg-white border border-slate-200 rounded-md p-4 space-y-3 lg:sticky lg:top-4">
              <h2 className="text-sm font-medium text-slate-900">In the document{sourceLabel(current.source)}</h2>
              {current.hasCrop && crop?.lineId === current.id && crop.url && (
                <a href={crop.url} target="_blank" rel="noreferrer" title="Open full size">
                  {/* eslint-disable-next-line @next/next/no-img-element -- a blob: URL, not an optimisable asset */}
                  <img src={crop.url} alt={`Line ${current.lineNo} in the source document`} className="w-full max-h-96 object-contain border border-slate-200 rounded" />
                </a>
              )}
              <p className="text-sm text-slate-700 bg-slate-50 rounded p-2 whitespace-pre-wrap" dir="auto">{current.rawText}</p>

              {editing ? (
                <LineEditor key={current.id} line={current} classes={review?.classes ?? []} busy={busy} onCancel={() => setEditing(false)}
                  onSave={(edit: LineEdit) => void act(() => api.tenderReview.edit(rfpId, current.id, edit, token))} />
              ) : (
                <>
                  {(current.attributes.length > 0 || current.brands.length > 0) && (
                    <dl className="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-sm">
                      {current.attributes.map(a => (
                        <div key={a.name} className="contents">
                          <dt className="text-slate-500">{a.name}</dt>
                          <dd dir="auto">{a.value} {a.unit ?? ''}{a.human && <span className="ml-2 text-xs text-emerald-700">entered by you</span>}</dd>
                        </div>
                      ))}
                      {current.brands.length > 0 && (
                        <div className="contents">
                          <dt className="text-slate-500">Make</dt>
                          <dd>{current.brands.join(', ')}{' — '}{current.equalAllowed === null ? 'not clear whether a substitute is allowed' : current.equalAllowed ? 'substitute allowed' : 'no substitute'}</dd>
                        </div>
                      )}
                    </dl>
                  )}
                  {current.parts.length > 0 && (
                    <div className="text-sm">
                      <p className="text-slate-500">Separate products in one unit of this line</p>
                      <ul className="list-disc pl-5">{current.parts.map((p, i) => <li key={i} dir="auto">{p.qty ?? '?'} × {p.description}</li>)}</ul>
                    </div>
                  )}
                  <div className="flex flex-wrap gap-2 pt-2 border-t border-slate-100 text-sm">
                    {current.needsReview && <button onClick={() => void accept([current.id])} disabled={busy} className="bg-emerald-600 text-white px-3 py-1.5 rounded-md disabled:opacity-40">Accept as read</button>}
                    <button onClick={() => setEditing(true)} disabled={busy} className="border border-slate-300 px-3 py-1.5 rounded-md disabled:opacity-40">Correct</button>
                    {current.parts.length > 0 && <button onClick={() => void act(() => api.tenderReview.split(rfpId, current.id, token))} disabled={busy} className="border border-slate-300 px-3 py-1.5 rounded-md disabled:opacity-40">Add a line per product</button>}
                    {confirming ? (
                      <button onClick={() => void act(() => api.tenderReview.dismiss(rfpId, current.id, token))} disabled={busy} className="bg-red-600 text-white px-3 py-1.5 rounded-md disabled:opacity-40">Remove line {current.lineNo}?</button>
                    ) : (
                      <button onClick={() => setConfirming(true)} disabled={busy} className="text-red-700 px-3 py-1.5 disabled:opacity-40">Not an item</button>
                    )}
                  </div>
                </>
              )}
            </aside>
          </div>
        )}

        {skipped.length > 0 && (
          <details className="text-sm text-slate-600 bg-white border border-slate-200 rounded-md px-3 py-2">
            <summary className="cursor-pointer">{skipped.length} rows were not treated as items</summary>
            <ul className="mt-2 space-y-1">{skipped.map((row, i) => <li key={i} dir="auto">{row.text} <span className="text-xs text-slate-400">{row.reason.replaceAll('_', ' ')}</span></li>)}</ul>
          </details>
        )}
      </div>
    </main>
  );
}
