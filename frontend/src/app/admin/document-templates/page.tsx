'use client';

import { useEffect, useState } from 'react';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import { saveFile } from '@/src/lib/documents';
import type { DocumentTemplates, TemplateContract } from '@/src/lib/types';

const KINDS: Record<string, string> = { letter: 'Cover letter', matrix_docx: 'Compliance matrix, Word', matrix_xlsx: 'Compliance matrix, Excel', quote: 'Quote' };
const LANGUAGES = { en: 'English', ar: 'Arabic' } as const;
const button = 'border border-slate-300 bg-white px-2.5 py-1 rounded-md text-xs disabled:opacity-40';

/** The company's own layouts (build spec §7). Without one, the built-in layout is used. */
export default function TemplatesPage() {
  const { token } = useAuth();
  const [data, setData] = useState<DocumentTemplates | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!token) return;
    api.templates.list(token).then(setData, e => setError(e instanceof Error ? e.message : String(e)));
  }, [token]);

  const act = async (action: () => Promise<DocumentTemplates | void>) => {
    setBusy(true);
    setError('');
    try { const next = await action(); if (next) setData(next); } catch (e) { setError(e instanceof Error ? e.message : String(e)); } finally { setBusy(false); }
  };

  if (!token) return null;
  return (
    <div className="p-8 space-y-6 max-w-5xl">
      <h1 className="text-xl font-semibold text-slate-900">Document templates</h1>
      <p className="text-sm text-slate-600 max-w-3xl">
        Upload your own Word and Excel layouts. They are used for everybody&apos;s documents in that language, from the next revision on. The submittal pack keeps the built-in layout.
      </p>
      {error && <p role="alert" className="text-sm text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>}
      {data?.contracts.map(c => (
        <section key={c.kind} aria-labelledby={c.kind} className="bg-white border border-slate-200 rounded-md p-5 space-y-3">
          <h2 id={c.kind} className="text-base font-medium text-slate-900">{KINDS[c.kind] ?? c.kind}</h2>
          <ul className="divide-y divide-slate-100">
            {(Object.keys(LANGUAGES) as (keyof typeof LANGUAGES)[]).map(language => {
              const used = data.templates.find(t => t.kind === c.kind && t.language === language);
              const what = `${KINDS[c.kind] ?? c.kind}, ${LANGUAGES[language]}`;
              return (
                <li key={language} className="py-2 flex flex-wrap items-center gap-3 text-sm">
                  <span className="w-20 text-slate-600">{LANGUAGES[language]}</span>
                  <span className="text-slate-900" dir="auto">{used ? used.name : 'Built-in layout'}</span>
                  <span className="ml-auto flex items-center gap-2">
                    <button className={button} disabled={busy} aria-label={`Get a sample: ${what}`} onClick={() => void act(async () => { saveFile(await api.templates.sample(c.kind, language, token)); })}>Get a sample</button>
                    <label className={`${button} cursor-pointer focus-within:ring-2 focus-within:ring-indigo-400`}>Upload
                      <input type="file" aria-label={`Upload: ${what}`} accept={`.${c.format}`} disabled={busy} className="sr-only"
                        onChange={e => { const file = e.target.files?.[0]; if (file) void act(() => api.templates.upload(c.kind, language, file, token)); e.target.value = ''; }} />
                    </label>
                    {used && <button className={button} disabled={busy} aria-label={`Use the built-in layout: ${what}`} onClick={() => void act(() => api.templates.remove(used.id, token))}>Use the built-in layout</button>}
                  </span>
                </li>
              );
            })}
          </ul>
          <Placeholders contract={c} />
        </section>
      ))}
    </div>
  );
}

function Placeholders({ contract }: { contract: TemplateContract }) {
  const list = (names: string[]) => names.map(n => (
    <code key={n} className={`mr-2 mb-1 inline-block text-xs px-1.5 py-0.5 rounded ${contract.required.includes(n) ? 'bg-indigo-100 text-indigo-900' : 'bg-slate-100 text-slate-700'}`}>{`{{${n}}}`}</code>
  ));
  return (
    <details className="text-sm text-slate-700">
      <summary className="cursor-pointer">Placeholders</summary>
      <div className="mt-2 space-y-2">
        <p>Anywhere: {list(contract.once)}</p>
        {contract.perRow.length > 0 && <p>In one table row, which is repeated: {list(contract.perRow)}</p>}
        <p className="text-xs text-slate-500">The coloured ones are required. {'{{draft}}'} prints the draft notice and stays empty in a final document.</p>
      </div>
    </details>
  );
}
