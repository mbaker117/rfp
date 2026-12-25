'use client';

import { Fragment, useCallback, useEffect, useState } from 'react';
import { api } from '@/src/lib/api';
import type { ReviewItem, ReviewQueue } from '@/src/lib/types';
import { useAuth } from '@/src/hooks/useAuth';
import CatalogEditions from '@/src/components/CatalogEditions';

const BASE = process.env.NEXT_PUBLIC_API_URL ?? 'http://localhost:8080';

/** Worst first: a source contradicting a human is a different kind of event from a routine value change. */
const KINDS: { key: string; label: string; tone: string }[] = [
  { key: 'CONFLICT_WITH_VERIFIED', label: 'Conflicts with verified', tone: 'bg-red-100 text-red-700' },
  { key: 'DISAPPEARED', label: 'Disappeared', tone: 'bg-amber-100 text-amber-700' },
  { key: 'FIELD_CHANGED', label: 'Field changed', tone: 'bg-slate-100 text-slate-600' },
  { key: 'NEW', label: 'New product', tone: 'bg-emerald-100 text-emerald-700' },
];

/** Fields of the product itself; everything else is the name of a spec. */
const FIELDS: Record<string, string> = {
  'product.name': 'Name', 'product.mpn': 'Part number', 'product.class': 'Kind of product', 'product.price': 'Price', 'product.listed': 'In the catalog',
};

const SOURCES: Record<string, string> = {
  HUMAN: 'checked by a person', FEED: 'from a data feed', DECODER: 'from the part number', CERT_REGISTRY: 'from a registry', LLM_PARSE: 'read from a file', SCRAPE: 'from a website',
};

/** What each button does, which depends on what the item is about. */
function actions(item: ReviewItem): { accept: string; reject: string; fix: boolean; note: string } {
  const verified = 'Whichever you choose is recorded as verified by you, so the next import cannot undo it.';
  if (item.change === 'NEW' && item.staged) return { accept: 'Add this product', reject: 'Do not add it', fix: false, note: 'A product you turn down is not proposed again.' };
  if (item.change === 'DISAPPEARED') return { accept: 'Stop offering it', reject: 'Keep offering it', fix: false, note: 'It is never deleted: older tenders still refer to it.' };
  if (item.field?.startsWith('product.')) {
    return { accept: "Accept the source's value", reject: 'Keep what the catalog says', fix: !['product.class', 'product.listed'].includes(item.field), note: 'The same value is not proposed again once you turn it down.' };
  }
  return { accept: "Accept the source's value", reject: 'Keep what the catalog says', fix: item.field !== null, note: verified };
}

function kindTone(change: string): string {
  return KINDS.find(k => k.key === change)?.tone ?? 'bg-slate-100 text-slate-600';
}

/**
 * The §4.2 A7 review queue.
 *
 * Keyboard-first, because §13E asks for "spreadsheet-style keyboard-first tables" and because the economics
 * depend on a reviewer clearing items quickly: j/k to move, a to accept, r to reject, f to correct.
 *
 * Accepting and rejecting both write at provenance='human'. Rejecting is not a no-op — it confirms the existing
 * value, which is what stops the same disagreement returning with the next import — so the buttons say what each
 * one will do rather than just "yes" and "no".
 */
export default function CatalogReviewPage() {
  const { token } = useAuth();
  const [queue, setQueue] = useState<ReviewQueue | null>(null);
  const [selected, setSelected] = useState(0);
  const [filter, setFilter] = useState<string>('');
  const [page, setPage] = useState(0);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [fixing, setFixing] = useState<number | null>(null);
  const [fixValue, setFixValue] = useState('');
  const [version, setVersion] = useState(0);

  const load = useCallback(async () => {
    if (!token) return;
    try {
      const data = await api.admin.catalogReview(token, { page, change: filter || undefined });
      setQueue(data);
      setSelected(s => Math.min(s, Math.max(data.items.length - 1, 0)));
      setError('');
    } catch (e) {
      setError(String(e instanceof Error ? e.message : e));
    }
  }, [token, page, filter]);

  // eslint-disable-next-line react-hooks/set-state-in-effect -- state is set after the fetch resolves
  useEffect(() => { void load(); }, [load]);

  const current: ReviewItem | undefined = queue?.items[selected];
  const can = current && actions(current);

  /**
   * The crop is fetched rather than pointed at.
   *
   * `<img src="/admin/...">` is a browser request with no `Authorization` header, so the endpoint — which is
   * admin-only, as a source document should be — would answer 401 and the panel would show a broken image. The
   * bytes are fetched with the token and handed to the tag as a blob URL instead, and revoked when the selection
   * moves so a long review session does not accumulate them.
   */
  const [crop, setCrop] = useState<{ id: number; url: string } | null>(null);
  // Of the item on screen only: the last item's crop must not stand beside this one's values while this one loads.
  const cropUrl = crop && crop.id === current?.id ? crop.url : null;
  useEffect(() => {
    if (!token || !current?.hasCrop) return;
    const id = current.id;
    let url: string | null = null;
    let cancelled = false;
    void (async () => {
      try {
        const res = await fetch(`${BASE}/admin/catalog-review/${id}/crop`, {
          headers: { Authorization: `Bearer ${token}` },
        });
        if (!res.ok || cancelled) return;
        url = URL.createObjectURL(await res.blob());
        if (cancelled) { URL.revokeObjectURL(url); return; }
        setCrop({ id, url });
      } catch {
        // A missing crop is not an error worth interrupting the queue for; the panel says there is none.
        if (!cancelled) setCrop(null);
      }
    })();
    return () => {
      cancelled = true;
      if (url) URL.revokeObjectURL(url);
    };
  }, [token, current?.id, current?.hasCrop]);

  const resolve = useCallback(async (item: ReviewItem, action: 'accept' | 'reject') => {
    if (!token || busy) return;
    setBusy(true);
    try {
      await api.admin.resolveReview(item.id, action, token);
      setVersion(v => v + 1);
      await load();
    } catch (e) {
      // A colleague resolving the same item first comes back as a 409. That is worth saying plainly rather than
      // as a generic failure, because the reviewer has not done anything wrong.
      setError(String(e instanceof Error ? e.message : e));
    } finally {
      setBusy(false);
    }
  }, [token, busy, load]);

  const submitFix = useCallback(async () => {
    if (!token || fixing === null || !fixValue.trim()) return;
    setBusy(true);
    try {
      await api.admin.fixReview(fixing, fixValue.trim(), token);
      setFixing(null);
      setFixValue('');
      setVersion(v => v + 1);
      await load();
    } catch (e) {
      setError(String(e instanceof Error ? e.message : e));
    } finally {
      setBusy(false);
    }
  }, [token, fixing, fixValue, load]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      // Never while typing a correction: 'a' in a text box means the letter a.
      if (fixing !== null || !queue || queue.items.length === 0) return;
      const target = e.target as HTMLElement | null;
      if (target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName)) return;

      if (e.key === 'j' || e.key === 'ArrowDown') {
        setSelected(s => Math.min(s + 1, queue.items.length - 1));
      } else if (e.key === 'k' || e.key === 'ArrowUp') {
        setSelected(s => Math.max(s - 1, 0));
      } else if (e.key === 'a' && current) {
        void resolve(current, 'accept');
      } else if (e.key === 'r' && current) {
        void resolve(current, 'reject');
      } else if (e.key === 'f' && current && actions(current).fix) {
        setFixing(current.id);
        setFixValue(current.newValue ?? '');
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [queue, current, fixing, resolve]);

  if (!token) return null;

  return (
    <div className="p-8 space-y-4">
      <div className="flex flex-wrap gap-2 items-baseline justify-between">
        <h1 className="text-xl font-semibold text-slate-900">Catalog review</h1>
        <p className="text-xs text-slate-500">
          <kbd className="px-1 bg-slate-100 rounded">j</kbd>/<kbd className="px-1 bg-slate-100 rounded">k</kbd> move
          {' · '}<kbd className="px-1 bg-slate-100 rounded">a</kbd> accept
          {' · '}<kbd className="px-1 bg-slate-100 rounded">r</kbd> keep existing
          {' · '}<kbd className="px-1 bg-slate-100 rounded">f</kbd> correct
        </p>
      </div>

      {error && (
        <p className="text-sm text-red-600 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>
      )}

      <CatalogEditions token={token} version={version} onChanged={() => void load()} />

      <div className="flex flex-wrap gap-2 items-center">
        <button
          onClick={() => { setFilter(''); setPage(0); }}
          className={`text-xs px-2 py-1 rounded-md ${filter === '' ? 'bg-indigo-600 text-white' : 'bg-slate-100 text-slate-700'}`}
        >
          All {queue ? `(${queue.totalPending})` : ''}
        </button>
        {KINDS.map(kind => (
          <button
            key={kind.key}
            onClick={() => { setFilter(kind.key); setPage(0); }}
            className={`text-xs px-2 py-1 rounded-md ${filter === kind.key ? 'bg-indigo-600 text-white' : 'bg-slate-100 text-slate-700'}`}
          >
            {kind.label} {queue?.byKind?.[kind.key] ? `(${queue.byKind[kind.key]})` : '(0)'}
          </button>
        ))}
      </div>

      {queue && queue.items.length === 0 && (
        <p className="text-sm text-slate-500 border border-slate-200 rounded-md px-3 py-6 text-center">
          Nothing waiting. A queue that stays empty while imports run means the validators are passing everything —
          worth checking that they still bite.
        </p>
      )}

      {queue && queue.items.length > 0 && (
        <div className="grid xl:grid-cols-[minmax(0,1fr)_380px] gap-4 items-start">
          <div className="overflow-x-auto">
          <table className="w-full text-sm border border-slate-200 rounded-md overflow-hidden">
            <thead className="bg-slate-50 text-slate-600 text-xs uppercase">
              <tr>
                <th className="px-3 py-2 text-left">Kind</th>
                <th className="px-3 py-2 text-left">Product</th>
                <th className="px-3 py-2 text-left">Field</th>
                <th className="px-3 py-2 text-left">Catalog says</th>
                <th className="px-3 py-2 text-left">Source says</th>
              </tr>
            </thead>
            <tbody>
              {queue.items.map((item, i) => (
                <tr
                  key={item.id}
                  onClick={() => setSelected(i)}
                  className={`border-t border-slate-100 cursor-pointer ${i === selected ? 'bg-indigo-50' : 'hover:bg-slate-50'}`}
                >
                  <td className="px-3 py-2">
                    <span className={`inline-block px-2 py-0.5 rounded-full text-xs ${kindTone(item.change)}`}>
                      {KINDS.find(k => k.key === item.change)?.label ?? item.change}
                    </span>
                  </td>
                  <td className="px-3 py-2">
                    <span className="block truncate max-w-[18rem]">{item.productName ?? '—'}</span>
                    <span className="text-xs text-slate-400">{item.mpn ?? ''}</span>
                  </td>
                  <td className="px-3 py-2 text-xs">
                    {item.field ? FIELDS[item.field] ?? <span className="font-mono">{item.field}</span> : '—'}
                    {item.staged && <span className="block text-slate-500">not applied yet</span>}
                  </td>
                  <td className="px-3 py-2">
                    {item.oldValue ?? <span className="text-slate-400">nothing</span>}
                    {item.oldProvenance && <span className="block text-xs text-slate-400">{SOURCES[item.oldProvenance] ?? item.oldProvenance.toLowerCase()}</span>}
                  </td>
                  <td className="px-3 py-2">
                    {item.newValue ?? <span className="text-slate-400">nothing</span>}
                    {item.newProvenance && <span className="block text-xs text-slate-400">{SOURCES[item.newProvenance] ?? item.newProvenance.toLowerCase()}</span>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          </div>

          <aside className="border border-slate-200 rounded-md p-3 space-y-3 sticky top-4">
            <h2 className="text-sm font-medium text-slate-900">Source</h2>
            {current?.hasCrop && cropUrl ? (
              <div className="max-h-96 overflow-auto border border-slate-200 rounded">
                {/* eslint-disable-next-line @next/next/no-img-element -- a blob: URL, not an optimisable asset */}
                <img src={cropUrl} alt="The region of the source document this value was read from" className="w-full" />
              </div>
            ) : current?.hasCrop ? (
              <p className="text-xs text-slate-400">Loading the source crop…</p>
            ) : (
              <p className="text-xs text-slate-500">
                No source crop for this item. Values from a feed or a decoder have no page to show, and a parsed
                value without an anchor cannot be located — which is itself worth noting on the record.
              </p>
            )}

            {current?.specs && (
              <dl className="grid grid-cols-2 gap-x-3 gap-y-1 text-xs max-h-60 overflow-auto">
                {Object.entries(current.specs).map(([name, value]) => (
                  <Fragment key={name}>
                    <dt className="font-mono text-slate-500 break-words">{name}</dt>
                    <dd dir="auto" className="text-slate-900">{String(value)}</dd>
                  </Fragment>
                ))}
              </dl>
            )}

            {current && can && (
              <div className="space-y-2 pt-2 border-t border-slate-100">
                {fixing === current.id ? (
                  <>
                    <label className="block text-xs text-slate-600" htmlFor="fix-value">
                      Correct value
                    </label>
                    <input
                      id="fix-value"
                      autoFocus
                      value={fixValue}
                      onChange={e => setFixValue(e.target.value)}
                      onKeyDown={e => {
                        if (e.key === 'Enter') void submitFix();
                        if (e.key === 'Escape') { setFixing(null); setFixValue(''); }
                      }}
                      className="w-full border border-slate-300 rounded-md px-2 py-1 text-sm focus:outline-none focus:ring-2 focus:ring-indigo-500"
                    />
                    <div className="flex gap-2">
                      <button
                        onClick={() => void submitFix()}
                        disabled={busy || !fixValue.trim()}
                        className="text-xs bg-indigo-600 text-white px-2 py-1 rounded-md disabled:opacity-40"
                      >
                        Save as verified
                      </button>
                      <button
                        onClick={() => { setFixing(null); setFixValue(''); }}
                        className="text-xs text-slate-600 px-2 py-1"
                      >
                        Cancel
                      </button>
                    </div>
                  </>
                ) : (
                  <div className="flex flex-col gap-2">
                    <button
                      onClick={() => void resolve(current, 'accept')}
                      disabled={busy}
                      className="text-xs bg-emerald-600 text-white px-2 py-1.5 rounded-md disabled:opacity-40"
                    >
                      {can.accept}
                    </button>
                    <button
                      onClick={() => void resolve(current, 'reject')}
                      disabled={busy}
                      className="text-xs bg-slate-700 text-white px-2 py-1.5 rounded-md disabled:opacity-40"
                    >
                      {can.reject}
                    </button>
                    {can.fix && (
                      <button
                        onClick={() => { setFixing(current.id); setFixValue(current.newValue ?? ''); }}
                        disabled={busy}
                        className="text-xs border border-slate-300 text-slate-700 px-2 py-1.5 rounded-md disabled:opacity-40"
                      >
                        Neither: type the right value
                      </button>
                    )}
                    <p className="text-xs text-slate-400">
                      {can.note}
                    </p>
                  </div>
                )}
              </div>
            )}
          </aside>
        </div>
      )}

      {queue && queue.totalPages > 1 && (
        <div className="flex gap-2 items-center text-xs text-slate-600">
          <button
            onClick={() => setPage(p => Math.max(p - 1, 0))}
            disabled={page === 0}
            className="px-2 py-1 bg-slate-100 rounded-md disabled:opacity-40"
          >
            Previous
          </button>
          <span>Page {queue.page + 1} of {queue.totalPages}</span>
          <button
            onClick={() => setPage(p => Math.min(p + 1, queue.totalPages - 1))}
            disabled={page >= queue.totalPages - 1}
            className="px-2 py-1 bg-slate-100 rounded-md disabled:opacity-40"
          >
            Next
          </button>
        </div>
      )}
    </div>
  );
}
