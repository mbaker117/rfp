'use client';

import Link from 'next/link';
import { useParams } from 'next/navigation';
import { useCallback, useEffect, useRef, useState } from 'react';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import { BLOCKERS, FILES, saveFile } from '@/src/lib/documents';
import type { DocumentLetter, DocumentSetup, OfferedSheet, SheetReport, TenderDocuments } from '@/src/lib/types';

type Act = (action: () => Promise<TenderDocuments | void>) => Promise<boolean>;

const button = 'border border-slate-300 bg-white px-3 py-1.5 rounded-md text-sm disabled:opacity-40';
const primary = 'bg-indigo-600 text-white px-4 py-2 rounded-md text-sm hover:bg-indigo-700 disabled:opacity-40';
const field = 'mt-1 block w-full border border-slate-300 rounded-md px-2 py-1.5 bg-white text-sm text-slate-900';
const card = 'bg-white border border-slate-200 rounded-md p-5 space-y-4';
const message = (e: unknown) => (e instanceof Error ? e.message : String(e));

/** Where a tender's documents are prepared (build spec §7): what is still open, the letter, the data sheets, every revision. */
export default function DocumentsPage() {
  const { token, role } = useAuth();
  const { id } = useParams<{ id: string }>();
  const rfpId = Number(id);
  const [docs, setDocs] = useState<TenderDocuments | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [unsaved, setUnsaved] = useState<Record<string, boolean>>({});

  useEffect(() => {
    if (!token) return;
    api.documents.get(rfpId, token).then(setDocs, e => setError(message(e)));
  }, [rfpId, token]);

  const act: Act = useCallback(async action => {
    setBusy(true);
    setError('');
    try {
      const next = await action();
      if (next) setDocs(next);
      return true;
    } catch (e) { setError(message(e)); return false; } finally { setBusy(false); }
  }, []);

  const setupUnsaved = useCallback((value: boolean) => setUnsaved(u => ({ ...u, details: value })), []);
  const letterUnsaved = useCallback((value: boolean) => setUnsaved(u => ({ ...u, letter: value })), []);

  if (!token) return null;
  const waiting = Object.entries(unsaved).filter(([, value]) => value).map(([name]) => name);
  const prepare = () => act(async () => { await api.documents.prepare(rfpId, token); return api.documents.get(rfpId, token); });
  const latest = docs?.revisions[0];

  return (
    <main className="min-h-screen bg-slate-50">
      <nav className="bg-white border-b border-slate-200 px-6 py-3 flex items-center gap-4">
        <Link href={`/rfp/${id}`} className="text-sm text-slate-500 hover:text-indigo-600">← Report</Link>
        <h1 className="text-sm font-medium text-slate-700">Documents</h1>
      </nav>

      <div className="max-w-5xl mx-auto py-6 px-4 space-y-5">
        {error && <p role="alert" className="text-sm text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2">{error}</p>}
        {!docs && !error && <p className="text-sm text-slate-500">Loading…</p>}

        {docs && (
          <>
            <section className={card} aria-labelledby="ready">
              <h2 id="ready" className="text-base font-medium text-slate-900">{docs.blockers.length === 0 ? 'Ready to submit' : 'Not ready to submit yet'}</h2>
              {docs.blockers.length > 0 && (
                <>
                  <p className="text-sm text-slate-600">You can prepare the documents now. Every page is marked as a draft until these are settled:</p>
                  <ul className="space-y-1.5 text-sm text-amber-900">
                    {docs.blockers.map(b => {
                      const known = BLOCKERS[b.code];
                      return (
                        <li key={b.code} className="flex flex-wrap gap-x-2">
                          <span>{known?.text ?? b.code}{b.lines.length > 0 && `: item${b.lines.length > 1 ? 's' : ''} ${b.lines.slice(0, 12).join(', ')}${b.lines.length > 12 ? ` and ${b.lines.length - 12} more` : ''}`}</span>
                          {known?.path && <Link href={`/rfp/${id}/${known.path}`} className="text-indigo-700 hover:underline">{known.link}</Link>}
                        </li>
                      );
                    })}
                  </ul>
                </>
              )}
              <div className="flex flex-wrap items-center gap-3">
                <button onClick={() => void prepare()} disabled={busy || waiting.length > 0 || docs.upToDate || docs.lineCount === 0} className={primary}>
                  {busy ? 'Working…' : docs.blockers.length === 0 ? 'Prepare the documents' : 'Prepare a draft'}
                </button>
                {waiting.length > 0 ? <span className="text-sm text-slate-600">Save the {waiting.join(' and the ')} first.</span>
                  : docs.upToDate && latest && <span className="text-sm text-slate-600">Revision {latest.revision} is up to date.</span>}
              </div>
            </section>

            {docs.revisions.length > 0 && (
              <section className={card} aria-labelledby="revisions">
                <h2 id="revisions" className="text-base font-medium text-slate-900">Revisions</h2>
                <ul className="divide-y divide-slate-100">
                  {docs.revisions.map(r => (
                    <li key={r.id} className="py-3 flex flex-wrap items-center gap-x-4 gap-y-2 text-sm">
                      <span className="font-medium text-slate-900 w-28">Revision {r.revision}</span>
                      <span className={r.draft ? 'text-amber-800' : 'text-emerald-700'}>{r.draft ? 'Draft' : 'Final'}</span>
                      <span className="text-slate-500">{new Date(r.createdAt).toLocaleString()}</span>
                      <span className="flex flex-wrap gap-2 ml-auto">
                        {Object.keys(FILES).filter(kind => r.files.includes(kind)).map(kind => (
                          <button key={kind} disabled={busy} className={button} aria-label={`Download ${FILES[kind]}, revision ${r.revision}`}
                            onClick={() => void act(async () => { saveFile(await api.documents.file(rfpId, r.revision, kind, token)); })}>
                            {FILES[kind]}
                          </button>
                        ))}
                      </span>
                    </li>
                  ))}
                </ul>
              </section>
            )}

            <Details setup={docs.setup} busy={busy} rfpId={rfpId} onUnsaved={setupUnsaved} onSave={setup => act(() => api.documents.saveSetup(rfpId, setup, token))} />
            <Letter key={docs.letter ? `${docs.letter.source}|${docs.letter.body}` : 'none'} letter={docs.letter} rtl={docs.setup.language === 'ar'} busy={busy} blocked={unsaved.details ?? false} onUnsaved={letterUnsaved}
              onDraft={() => act(() => api.documents.draftLetter(rfpId, token))} onSave={(body, approve) => act(() => api.documents.saveLetter(rfpId, body, approve, token))} />
            <Sheets products={docs.products} busy={busy} isAdmin={role === 'ADMIN'} act={act}
              onUpload={(productId, file, pages, shared) => act(() => api.documents.attachSheet(rfpId, productId, file, pages, shared, token))}
              onDetach={productId => act(() => api.documents.detachSheet(rfpId, productId, token))}
              onMany={async files => { const report = await api.documents.attachSheets(rfpId, files, token); setDocs(await api.documents.get(rfpId, token)); return report; }} />
          </>
        )}
      </div>
    </main>
  );
}

function Details({ setup, busy, rfpId, onUnsaved, onSave }: { setup: DocumentSetup; busy: boolean; rfpId: number; onUnsaved: (value: boolean) => void; onSave: (setup: DocumentSetup) => Promise<boolean> }) {
  const [value, setValue] = useState(setup);
  const changed = JSON.stringify(value) !== JSON.stringify(setup);
  useEffect(() => { onUnsaved(changed); }, [changed, onUnsaved]);
  const text = (name: 'projectName' | 'projectRef' | 'bidder' | 'signatory', label: string) => (
    <label className="text-sm text-slate-700">{label}
      <input value={value[name] ?? ''} onChange={e => setValue({ ...value, [name]: e.target.value || null })} maxLength={200} dir="auto" className={field} />
    </label>
  );
  return (
    <form className={card} aria-label="Details" onSubmit={e => { e.preventDefault(); void onSave(value); }}>
      <h2 className="text-base font-medium text-slate-900">Details</h2>
      <div className="grid sm:grid-cols-2 gap-4">
        {text('projectName', 'Project name')}
        {text('projectRef', 'Project reference')}
        {text('bidder', 'Your company')}
        {text('signatory', 'Signed by')}
        <label className="text-sm text-slate-700">Language
          <select value={value.language} onChange={e => setValue({ ...value, language: e.target.value as DocumentSetup['language'] })} className={field}>
            <option value="en">English</option><option value="ar">Arabic</option>
          </select>
        </label>
        <label className="text-sm text-slate-700">Digits
          <select value={value.digits} onChange={e => setValue({ ...value, digits: e.target.value as DocumentSetup['digits'] })} className={field}>
            <option value="latin">1 2 3</option><option value="arabic">١ ٢ ٣</option>
          </select>
        </label>
      </div>
      <label className="flex items-start gap-2 text-sm text-slate-700">
        <input type="checkbox" checked={value.catalogPages} onChange={e => setValue({ ...value, catalogPages: e.target.checked })} className="mt-1" />
        <span>Use the catalog page when a product has no data sheet.<span className="block text-xs text-slate-500">Look through these pages before you submit: they also show other products, and some catalogs print prices.</span></span>
      </label>
      <div className="flex items-center gap-3">
        <button disabled={busy || !changed} className={button}>Save details</button>
        <span className="text-xs text-slate-500">The client and the consultant are set under <Link href={`/rfp/${rfpId}/products`} className="underline">Choose products</Link>.</span>
      </div>
    </form>
  );
}

const WRITTEN: Record<DocumentLetter['source'], string> = { model: 'Drafted by the language model.', standard: 'Standard letter, written without the language model.', human: 'Edited by you.' };

function Letter({ letter, rtl, busy, blocked, onUnsaved, onDraft, onSave }: {
  letter: DocumentLetter | null; rtl: boolean; busy: boolean; blocked: boolean; onUnsaved: (value: boolean) => void; onDraft: () => Promise<boolean>; onSave: (body: string, approve: boolean) => Promise<boolean>;
}) {
  const [body, setBody] = useState(letter?.body ?? '');
  const [asking, setAsking] = useState(false);
  const changed = body.trim() !== (letter?.body ?? '');
  useEffect(() => { onUnsaved(changed); }, [changed, onUnsaved]);
  const state = !letter ? null : changed ? 'Not saved.' : !letter.approved ? 'Not approved yet.' : letter.current ? 'Approved.' : 'The tender has changed since this was approved. Read it again.';
  return (
    <section className={card} aria-labelledby="letter">
      <h2 id="letter" className="text-base font-medium text-slate-900">Cover letter</h2>
      <p className="text-sm text-slate-600">The sender, date, subject and signature are added for you. Read the text before you approve it.</p>
      <textarea aria-label="Cover letter text" value={body} onChange={e => setBody(e.target.value)} rows={letter || body ? 12 : 4} dir={rtl ? 'rtl' : 'ltr'} maxLength={6000} className={field} />
      {letter && <p role="status" className="text-sm text-slate-600">{WRITTEN[letter.source]} {state}</p>}
      <div className="flex flex-wrap items-center gap-3">
        <button onClick={() => (body.trim() ? setAsking(true) : void onDraft())} disabled={busy || blocked} className={button}>{letter ? 'Draft again' : 'Draft the letter'}</button>
        <button onClick={() => void onSave(body, false)} disabled={busy || !changed || !body.trim()} className={button}>Save</button>
        <button onClick={() => void onSave(body, true)} disabled={busy || blocked || !body.trim() || (!!letter?.approved && letter.current && !changed)} className="bg-emerald-600 text-white px-3 py-1.5 rounded-md text-sm disabled:opacity-40">Approve</button>
        {blocked && <span className="text-sm text-slate-600">Save the details first: the letter speaks of them.</span>}
      </div>
      {asking && (
        <div role="alertdialog" aria-label="Replace the letter" className="flex flex-wrap items-center gap-3 text-sm bg-amber-50 border border-amber-200 rounded-md px-3 py-2">
          <span>A new draft replaces the text above.</span>
          <button onClick={() => { setAsking(false); void onDraft(); }} disabled={busy} className={button}>Replace it</button>
          <button onClick={() => setAsking(false)} className="underline">Keep it</button>
        </div>
      )}
    </section>
  );
}

function Sheets({ products, busy, isAdmin, act, onUpload, onDetach, onMany }: {
  products: OfferedSheet[]; busy: boolean; isAdmin: boolean; act: Act;
  onUpload: (productId: number, file: File, pages: string, shared: boolean) => Promise<boolean>; onDetach: (productId: number) => Promise<boolean>; onMany: (files: File[]) => Promise<SheetReport>;
}) {
  const [open, setOpen] = useState<number | null>(null);
  const [report, setReport] = useState<SheetReport | null>(null);
  const many = useRef<HTMLInputElement>(null);
  const missing = products.filter(p => p.sheets.length === 0).length;
  return (
    <section className={card} aria-labelledby="sheets">
      <div className="flex flex-wrap items-center gap-3">
        <h2 id="sheets" className="text-base font-medium text-slate-900">Data sheets</h2>
        <span className="text-sm text-slate-600">{products.length === 0 ? 'No product is offered yet.' : missing === 0 ? 'Every product is covered.' : `${missing} of ${products.length} products have none. The gap report lists them.`}</span>
        {products.length > 0 && (
          <label className={`${button} ml-auto cursor-pointer focus-within:ring-2 focus-within:ring-indigo-400`}>Upload several files
            <input ref={many} type="file" accept="application/pdf" multiple disabled={busy} className="sr-only"
              onChange={e => { const files = Array.from(e.target.files ?? []); if (files.length) void act(async () => { setReport(null); setReport(await onMany(files)); }); e.target.value = ''; }} />
          </label>
        )}
      </div>
      {products.length > 0 && <p className="text-xs text-slate-500">Several files at once are given to products by the part number in the file name, for example C10F4TM100.pdf.</p>}
      {report && (
        <div role="status" className="text-sm bg-slate-50 border border-slate-200 rounded-md px-3 py-2 space-y-1">
          <p>{Object.keys(report.attached).length} attached.</p>
          {Object.entries(report.problems).map(([file, why]) => <p key={file} className="text-amber-900"><span dir="auto">{file}</span>: {why}</p>)}
        </div>
      )}
      <ul className="divide-y divide-slate-100">
        {products.map(p => {
          const own = p.sheets[0];
          return (
            <li key={p.productId} className="py-3 text-sm space-y-2">
              <div className="flex flex-wrap items-center gap-x-4 gap-y-1">
                <span className="text-slate-500 w-20 truncate" title={p.lines.join(', ')}>{p.lines.join(', ')}</span>
                <span className="text-slate-900" dir="auto">{p.name} <span className="text-slate-500">{p.mpn}</span></span>
                <span className={`ml-auto ${own ? 'text-slate-600' : 'text-amber-800'}`} dir="auto">
                  {own ? `${own.kind === 'catalog_page' ? 'Catalog page: ' : ''}${own.file}, ${own.from === own.to ? `page ${own.from}` : `pages ${own.from}–${own.to}`}` : 'None'}
                </span>
                <button onClick={() => setOpen(open === p.productId ? null : p.productId)} aria-expanded={open === p.productId} aria-label={`${own?.kind === 'datasheet' ? 'Replace' : 'Add'} the data sheet of ${p.name}`} className={button}>{own?.kind === 'datasheet' ? 'Replace' : 'Add'}</button>
                {own?.kind === 'datasheet' && p.own && <button onClick={() => void onDetach(p.productId)} disabled={busy} aria-label={`Remove the data sheet of ${p.name}`} className="underline text-slate-600 disabled:opacity-40">Remove</button>}
              </div>
              {open === p.productId && <SheetForm name={p.name} busy={busy} isAdmin={isAdmin} onSubmit={async (file, pages, shared) => { if (await onUpload(p.productId, file, pages, shared)) setOpen(null); }} />}
            </li>
          );
        })}
      </ul>
    </section>
  );
}

function SheetForm({ name, busy, isAdmin, onSubmit }: { name: string; busy: boolean; isAdmin: boolean; onSubmit: (file: File, pages: string, shared: boolean) => Promise<void> }) {
  const [file, setFile] = useState<File | null>(null);
  const [pages, setPages] = useState('');
  const [shared, setShared] = useState(false);
  return (
    <form aria-label={`Data sheet of ${name}`} className="flex flex-wrap items-end gap-3 bg-slate-50 rounded-md px-3 py-3" onSubmit={e => { e.preventDefault(); if (file) void onSubmit(file, pages, shared); }}>
      <label className="text-xs text-slate-700">PDF file<input type="file" accept="application/pdf" onChange={e => setFile(e.target.files?.[0] ?? null)} className="mt-1 block text-sm" /></label>
      <label className="text-xs text-slate-700">Pages (empty for all)<input value={pages} onChange={e => setPages(e.target.value)} placeholder="3-5" className={`${field} w-28`} /></label>
      {isAdmin && <label className="flex items-center gap-1.5 text-xs text-slate-700 pb-2"><input type="checkbox" checked={shared} onChange={e => setShared(e.target.checked)} />For every tender</label>}
      <button disabled={busy || !file} className={button}>Upload</button>
    </form>
  );
}
