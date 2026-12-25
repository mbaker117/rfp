import { causeText } from '@/src/lib/matching';
import type { AttributeVerdict } from '@/src/lib/types';

const COLOR = { COMPLIANT: 'text-emerald-700', DEVIATION: 'text-red-700', UNVERIFIABLE: 'text-amber-800' };
const TEXT = { COMPLIANT: 'complies', DEVIATION: 'deviates', UNVERIFIABLE: 'unknown' };

const show = (v: unknown) => (v === null || v === undefined ? '—' : typeof v === 'object' ? JSON.stringify(v) : String(v));

/** What was asked and what the product offers, requirement by requirement. */
export function VerdictList({ verdicts }: { verdicts: AttributeVerdict[] }) {
  if (verdicts.length === 0) return <p className="text-xs text-slate-500">The line states nothing that could be checked.</p>;
  return (
    <table className="w-full text-xs">
      <thead className="text-left text-slate-500">
        <tr><th className="pr-2 font-normal">Property</th><th className="pr-2 font-normal">Asked</th><th className="pr-2 font-normal">Offered</th><th className="font-normal">Verdict</th></tr>
      </thead>
      <tbody>
        {verdicts.map((v, i) => (
          <tr key={`${v.attr}-${i}`} className="border-t border-slate-100 align-top">
            <td className="py-1 pr-2 text-slate-700">{v.attr.replaceAll('_', ' ')}{v.safety_critical && <span className="block text-slate-500">safety</span>}</td>
            <td className="py-1 pr-2" dir="auto">{show(v.required)}</td>
            <td className="py-1 pr-2" dir="auto">{show(v.offered)}</td>
            <td className={`py-1 ${COLOR[v.verdict]}`}>
              {TEXT[v.verdict]}{v.informational && ' (not counted)'}
              {causeText(v) && <span className="block text-slate-500">{causeText(v)}</span>}
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}
