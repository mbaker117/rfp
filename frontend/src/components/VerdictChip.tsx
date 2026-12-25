import type { Verdict } from '@/src/lib/types';

const LOOK: Record<Verdict, [string, string]> = {
  COMPLIANT: ['complies', 'bg-emerald-50 text-emerald-800'],
  DEVIATION: ['deviates', 'bg-red-50 text-red-800'],
  UNVERIFIABLE: ['cannot be confirmed', 'bg-amber-50 text-amber-800'],
};

/** The verdict on a product as a whole. Nothing when there is none, as for results from before verdicts existed. */
export function VerdictChip({ verdict }: { verdict?: Verdict | null }) {
  if (!verdict) return null;
  const [text, look] = LOOK[verdict];
  return <span className={`ml-2 inline-flex rounded px-1.5 py-0.5 text-xs ${look}`}>{text}</span>;
}
