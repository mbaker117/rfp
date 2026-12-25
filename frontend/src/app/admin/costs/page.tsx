'use client';

import { useEffect, useState } from 'react';
import { api } from '@/src/lib/api';
import type { LlmCost, RunSummary } from '@/src/lib/types';
import { useAuth } from '@/src/hooks/useAuth';

const PERIODS = [7, 30, 90, 365];

/** The prompts by name, so that nobody has to know what the code calls them. */
const TASKS: Record<string, string> = {
  parse_catalog_chunk: 'Reading catalogs', parse_tender_lines: 'Reading tenders', verify_tender_fields: 'Checking doubtful values', transcribe_tender_page: 'Reading scanned pages',
  rerank_products: 'Ordering products', find_value_synonyms: 'Merging spellings', find_duplicate_attributes: 'Merging property names', define_class: 'Describing a kind of product', define_attributes: 'Describing properties', select_class: 'Choosing the kind of product', draft_cover_letter: 'Writing cover letters', estimate_acceptance: 'Estimating acceptance',
};

/** Small amounts need more digits: a tender line costs a fraction of a cent. */
const usd = (n: number | null) => (n === null ? '–' : `$${n >= 1 || n === 0 ? n.toFixed(2) : n.toPrecision(2)}`);

function Runs({ title, item, empty, data }: { title: string; item: string; empty: string; data: RunSummary }) {
  return (
    <section className="space-y-3">
      <h3 className="text-sm font-semibold text-slate-900">{title}</h3>
      {data.runs === 0 ? <p className="text-sm text-slate-600">{empty}</p> : (
        <>
          <p className="text-sm text-slate-700">
            {data.runs} {data.runs === 1 ? 'run' : 'runs'}, {usd(data.averageUsd)} on average, {usd(data.medianUsd)} for the one in the middle, {usd(data.highestUsd)} at most.
            {data.perItemUsd !== null && ` ${usd(data.perItemUsd)} per ${item}.`}
          </p>
          {data.overBudget > 0 && <p className="text-sm text-amber-800">{data.overBudget} reached the budget and stopped early.</p>}
          <table className="w-full text-sm border border-slate-200 bg-white">
            <thead className="bg-slate-50 text-xs text-slate-600">
              <tr><th className="px-3 py-2 text-left">File</th><th className="px-3 py-2 text-right">{item === 'line' ? 'Lines' : 'Products'}</th><th className="px-3 py-2 text-right">Cost</th><th className="px-3 py-2 text-right">Per {item}</th></tr>
            </thead>
            <tbody>
              {data.top.map(r => (
                <tr key={r.id} className="border-t border-slate-100">
                  <td className="px-3 py-2" dir="auto">{r.name}</td>
                  <td className="px-3 py-2 text-right">{r.items}</td>
                  <td className="px-3 py-2 text-right">
                    {usd(r.usd)}{r.budgetUsd !== null && <span className="text-slate-500"> of {usd(r.budgetUsd)}</span>}
                    {r.unpriced > 0 && <span className="block text-xs text-amber-800">plus {r.unpriced} without a price</span>}
                  </td>
                  <td className="px-3 py-2 text-right">{usd(r.perItem)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
    </section>
  );
}

export default function CostsPage() {
  const { token } = useAuth();
  const [days, setDays] = useState(30);
  const [cost, setCost] = useState<LlmCost | null>(null);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!token) return;
    let stale = false;
    api.llmCost(days, token).then(c => { if (!stale) { setCost(c); setError(''); } }).catch(e => { if (!stale) setError(e instanceof Error ? e.message : String(e)); });
    return () => { stale = true; };
  }, [token, days]);

  if (!token) return null;
  return (
    <div className="p-8 space-y-8 max-w-5xl">
      <div className="flex flex-wrap gap-3 items-center">
        <h2 className="text-xl font-semibold text-slate-900">Model costs</h2>
        <label className="ml-auto text-sm text-slate-700">Period{' '}
          <select value={days} onChange={e => setDays(Number(e.target.value))} className="border border-slate-300 rounded-md px-2 py-1 bg-white">
            {PERIODS.map(p => <option key={p} value={p}>Last {p} days</option>)}
          </select>
        </label>
      </div>
      {error && <p role="alert" className="text-sm text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>}
      {cost && (
        <>
          <section className="space-y-3">
            <p className="text-3xl font-semibold text-slate-900">{usd(cost.usd)}</p>
            {cost.unpriced > 0 && (
              <p className="text-sm text-amber-900 bg-amber-50 border border-amber-200 rounded-md px-3 py-2">
                {cost.unpriced} {cost.unpriced === 1 ? 'call' : 'calls'} ran on a model without a price, so the real cost is higher and budgets cannot see it. Add the model to rfp.llm.prices.
              </p>
            )}
            {cost.tasks.length === 0 ? <p className="text-sm text-slate-600">No model was called in this period.</p> : (
              <table className="w-full text-sm border border-slate-200 bg-white">
                <thead className="bg-slate-50 text-xs text-slate-600">
                  <tr><th className="px-3 py-2 text-left">What for</th><th className="px-3 py-2 text-left">Model</th><th className="px-3 py-2 text-right">Calls</th><th className="px-3 py-2 text-right">From cache</th><th className="px-3 py-2 text-right">Cost</th></tr>
                </thead>
                <tbody>
                  {cost.tasks.map(t => (
                    <tr key={`${t.task} ${t.model}`} className="border-t border-slate-100">
                      <td className="px-3 py-2">{TASKS[t.task] ?? t.task.replaceAll('_', ' ')}</td>
                      <td className="px-3 py-2 text-slate-600">{t.model}</td>
                      <td className="px-3 py-2 text-right">{t.calls}{t.failed > 0 && <span className="text-red-700"> ({t.failed} failed)</span>}</td>
                      <td className="px-3 py-2 text-right">{Math.round(t.cachedShare * 100)}%</td>
                      <td className="px-3 py-2 text-right">{t.unpriced === t.calls ? 'No price' : usd(t.usd)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </section>
          <Runs title="Tenders" item="line" empty="No tender used a model in this period." data={cost.tenders} />
          <Runs title="Catalog imports" item="product" empty="No catalog import used a model in this period." data={cost.imports} />
        </>
      )}
    </div>
  );
}
