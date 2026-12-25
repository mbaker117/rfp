'use client';
import { useState, useCallback, useRef } from 'react';
import { useRouter } from 'next/navigation';
import Link from 'next/link';
import { FileUpload } from '@/src/components/FileUpload';
import { SupplierCombobox, type SelectedSupplier } from '@/src/components/SupplierCombobox';
import { JobStatusPoller } from '@/src/components/JobStatusPoller';
import { api } from '@/src/lib/api';
import { useAuth } from '@/src/hooks/useAuth';
import { crawlerEnabled } from '@/src/lib/features';

export default function Home() {
  const { token, logout } = useAuth();
  const router = useRouter();

  // Step 1
  const [file, setFile] = useState<File | null>(null);

  const [clientRef, setClientRef] = useState('');
  const [consultant, setConsultant] = useState('');

  // Step 2 — direct catalog upload
  const catalogInputRef = useRef<HTMLInputElement>(null);
  const [catalogFile, setCatalogFile] = useState<File | null>(null);
  const [catalogSupplierId, setCatalogSupplierId] = useState<number | null>(null);
  const [catalogLoading, setCatalogLoading] = useState(false);
  const [showCombobox, setShowCombobox] = useState(false);

  // Step 2 — scrape website
  const [scrapeUrl, setScrapeUrl] = useState('');
  const [scrapeLoading, setScrapeLoading] = useState(false);
  const [scrapeSupplierId, setScrapeSupplierId] = useState<number | null>(null);
  const [scrapeSupplierName, setScrapeSupplierName] = useState('');
  const [showScrapeInput, setShowScrapeInput] = useState(false);

  // Step 2 — combobox (existing suppliers)
  const [suppliers, setSuppliers] = useState<SelectedSupplier[]>([]);

  // Step 3
  const [rfpId, setRfpId] = useState<number | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);

  const handleCatalogFile = async (f: File) => {
    setCatalogLoading(true);
    setError('');
    try {
      const stem = f.name.replace(/\.[^.]+$/, '');
      const supplier = await api.registerSupplier({ name: stem }, token);
      await api.uploadCatalog(supplier.id, f, token);
      setCatalogFile(f);
      setCatalogSupplierId(supplier.id);
    } catch (e) {
      setError('Could not upload catalog — ' + (e instanceof Error ? e.message : String(e)));
    } finally {
      setCatalogLoading(false);
    }
  };

  const removeCatalog = () => {
    setCatalogFile(null);
    setCatalogSupplierId(null);
  };

  const handleScrapeUrl = async () => {
    const url = scrapeUrl.trim();
    if (!url) return;
    setScrapeLoading(true);
    setError('');
    try {
      const domain = new URL(url).hostname.replace(/^www\./, '');
      const supplier = await api.registerSupplier({ name: domain, officialWebsite: url }, token);
      await api.triggerScrape(supplier.id, token);
      setScrapeSupplierId(supplier.id);
      setScrapeSupplierName(domain);
      setShowScrapeInput(false);
    } catch (e) {
      setError('Could not start scraping — ' + (e instanceof Error ? e.message : String(e)));
    } finally {
      setScrapeLoading(false);
    }
  };

  const removeScrape = () => {
    setScrapeSupplierId(null);
    setScrapeSupplierName('');
    setScrapeUrl('');
  };

  const allSupplierIds = [
    ...suppliers.map(s => s.id),
    ...(catalogSupplierId !== null ? [catalogSupplierId] : []),
    ...(scrapeSupplierId !== null ? [scrapeSupplierId] : []),
  ];
  const hasSupplier = allSupplierIds.length > 0;

  const submit = async () => {
    if (!file) { setError('Please select an RFP file'); return; }
    if (!hasSupplier) { setError('Please upload a supplier catalog or select a supplier'); return; }
    setError('');
    setLoading(true);
    try {
      // Upload any catalog files attached to combobox suppliers (not the direct catalog — already uploaded)
      const catalogUploads = suppliers
        .filter(s => s.catalogFile)
        .map(s => api.uploadCatalog(s.id, s.catalogFile!, token));
      await Promise.all(catalogUploads);

      const { rfpId: id } = await api.uploadRfp(file, allSupplierIds, token, { clientRef, consultant });
      setRfpId(id);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  };

  const onComplete = useCallback(() => {
    if (rfpId !== null) router.push(`/rfp/${rfpId}`);
  }, [rfpId, router]);

  if (!token) return null;

  return (
    <main className="min-h-screen bg-slate-50">
      <nav className="bg-white border-b border-slate-200 px-6 py-3 flex items-center justify-between">
        <span className="font-semibold text-slate-900">RFP Matching</span>
        <div className="flex items-center gap-4">
          <Link href="/my-rfps" className="text-sm text-slate-500 hover:text-indigo-600 transition-colors">
            My RFPs →
          </Link>
          <a href="/admin" className="text-sm text-slate-500 hover:text-indigo-600 transition-colors">
            Admin →
          </a>
          <button onClick={logout} className="text-sm text-slate-500 hover:text-red-500 transition-colors">
            Log out
          </button>
        </div>
      </nav>

      <div className="max-w-3xl mx-auto py-12 px-4 space-y-6">
        <div>
          <h1 className="text-2xl font-semibold text-slate-900">Instrument Matching</h1>
          <p className="text-sm text-slate-500 mt-1">
            Upload an RFP document and a supplier catalog to find matches.
          </p>
        </div>

        {error && (
          <div className="bg-red-50 border border-red-200 text-red-700 rounded-lg px-4 py-3 text-sm">
            {error}
          </div>
        )}

        {rfpId !== null ? (
          <div className="bg-white border border-slate-200 rounded-xl p-6 text-center space-y-3">
            <div className="text-3xl">⚙️</div>
            <p className="font-medium text-slate-700">Processing your RFP…</p>
            <JobStatusPoller
              rfpId={rfpId}
              token={token}
              onComplete={onComplete}
              onError={setError}
            />
          </div>
        ) : (
          <div className="space-y-4">
            {/* Step 1 — Upload RFP */}
            <div className="bg-white border border-slate-200 rounded-xl p-6 space-y-3">
              <p className="text-xs font-medium uppercase tracking-wide text-slate-500">
                Step 1 — Upload RFP
              </p>
              <FileUpload onFile={setFile} />
              {file && (
                <p className="text-sm text-slate-600">
                  <span className="text-emerald-600 font-medium">✓</span> {file.name}
                </p>
              )}
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 text-sm text-slate-600">
                <label>Client (optional)
                  <input value={clientRef} onChange={e => setClientRef(e.target.value)} maxLength={200} dir="auto" className="mt-1 block w-full border border-slate-300 rounded-md px-3 py-1.5 text-slate-900" />
                </label>
                <label>Consultant (optional)
                  <input value={consultant} onChange={e => setConsultant(e.target.value)} maxLength={200} dir="auto" className="mt-1 block w-full border border-slate-300 rounded-md px-3 py-1.5 text-slate-900" />
                </label>
              </div>
            </div>

            {/* Step 2 — Upload Supplier Catalog */}
            <div className="bg-white border border-slate-200 rounded-xl p-6 space-y-3">
              <p className="text-xs font-medium uppercase tracking-wide text-slate-500">
                Step 2 — Upload Supplier Catalog
              </p>

              {catalogFile ? (
                <div className="flex items-center gap-2 text-sm text-slate-700 bg-slate-50 rounded-lg px-3 py-2">
                  <span>📎</span>
                  <span className="flex-1 truncate">{catalogFile.name}</span>
                  <button
                    onClick={removeCatalog}
                    className="text-slate-400 hover:text-red-500 transition-colors"
                    aria-label="Remove catalog"
                  >
                    ✕
                  </button>
                </div>
              ) : (
                <div
                  data-testid="catalog-drop-zone"
                  className="border-2 border-dashed border-gray-300 rounded-lg p-8 text-center cursor-pointer hover:border-blue-400 transition-colors"
                  onClick={() => !catalogLoading && catalogInputRef.current?.click()}
                  onDragOver={e => e.preventDefault()}
                  onDrop={e => {
                    e.preventDefault();
                    const f = e.dataTransfer.files[0];
                    if (f) handleCatalogFile(f);
                  }}
                >
                  <input
                    ref={catalogInputRef}
                    type="file"
                    accept=".pdf,.docx,.xlsx,.xls,.doc"
                    className="hidden"
                    onChange={e => {
                      const f = e.target.files?.[0];
                      if (f) handleCatalogFile(f);
                    }}
                  />
                  {catalogLoading ? (
                    <p className="text-slate-400">Uploading…</p>
                  ) : (
                    <p className="text-gray-500">Drop PDF, Word, or Excel here, or click to browse</p>
                  )}
                </div>
              )}

              {/* Scrape badge */}
              {scrapeSupplierId !== null && (
                <div className="flex items-center gap-2 text-sm text-amber-700 bg-amber-50 border border-amber-200 rounded-lg px-3 py-2">
                  <span>🔍</span>
                  <span className="flex-1 truncate">Scraping {scrapeSupplierName}… (runs in background)</span>
                  <button onClick={removeScrape} className="text-amber-400 hover:text-red-500 transition-colors" aria-label="Remove scrape">✕</button>
                </div>
              )}

              <div className="border-t border-slate-100 pt-2 space-y-1">
                {/* Crawling is switched off (see src/lib/features.ts). */}
                {crawlerEnabled && scrapeSupplierId === null && (
                  <>
                    <button
                      type="button"
                      onClick={() => { setShowScrapeInput(v => !v); setShowCombobox(false); }}
                      className="text-xs text-slate-500 hover:text-indigo-600 transition-colors block"
                    >
                      {showScrapeInput ? '← hide' : 'or scrape a supplier website →'}
                    </button>
                    {showScrapeInput && (
                      <div className="mt-2 flex gap-2">
                        <input
                          type="url"
                          value={scrapeUrl}
                          onChange={e => setScrapeUrl(e.target.value)}
                          onKeyDown={e => { if (e.key === 'Enter') handleScrapeUrl(); }}
                          placeholder="https://supplier-website.com"
                          className="flex-1 border border-slate-300 rounded-md px-3 py-1.5 text-sm focus:outline-none focus:ring-2 focus:ring-indigo-500"
                        />
                        <button
                          type="button"
                          onClick={handleScrapeUrl}
                          disabled={scrapeLoading || !scrapeUrl.trim()}
                          className="px-3 py-1.5 bg-indigo-600 text-white text-sm rounded-md hover:bg-indigo-700 disabled:opacity-40 transition-colors"
                        >
                          {scrapeLoading ? '…' : 'Scrape'}
                        </button>
                      </div>
                    )}
                  </>
                )}
                <button
                  type="button"
                  onClick={() => { setShowCombobox(v => !v); setShowScrapeInput(false); }}
                  className="text-xs text-slate-500 hover:text-indigo-600 transition-colors block"
                >
                  {showCombobox ? '← hide' : 'or choose an existing supplier →'}
                </button>
                {showCombobox && (
                  <div className="mt-3">
                    <SupplierCombobox token={token} onChange={setSuppliers} />
                  </div>
                )}
              </div>
            </div>

            {/* Step 3 — Analyze */}
            <div className="bg-white border border-slate-200 rounded-xl p-6">
              <p className="text-xs font-medium uppercase tracking-wide text-slate-500 mb-3">
                Step 3 — Analyze
              </p>
              <button
                onClick={submit}
                disabled={loading || !file || !hasSupplier}
                className="w-full bg-indigo-600 text-white py-2.5 rounded-lg text-sm font-semibold hover:bg-indigo-700 transition-colors disabled:opacity-40 disabled:cursor-not-allowed"
              >
                {loading ? 'Processing…' : 'Analyze RFP'}
              </button>
            </div>
          </div>
        )}
      </div>
    </main>
  );
}
