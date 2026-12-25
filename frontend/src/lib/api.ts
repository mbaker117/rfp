import type { TenderDocuments, DocumentSetup, DocumentRevision, SheetReport, DocumentTemplates, Supplier, RfpReport, AdminUser, AdminProduct, AdminTender, PageResult, IngestRecord, Proposal, ProductSearchResult, CrawlRunSummary, CrawlRunDetail, TenderSummary, ReviewQueue, RefreshOverview, EditionGroup, LlmCost, TenderReview, ReviewLine, LineEdit, Decision, DecisionDetails, DecisionResult, Learned, MatchAlias, MatchQuality, MatchRule, RuleDraft } from './types';

const BASE = process.env.NEXT_PUBLIC_API_URL ?? 'http://localhost:8080';

function authHeaders(token: string): Record<string, string> {
  return { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` };
}

// Our handlers return { error: "<message>" }. Spring's default error body also has an
// `error` field, but it only repeats the status text, so it's recognised by `path` and skipped.
async function serverErrorText(res: Response): Promise<string | null> {
  try {
    const body = JSON.parse(await res.text());
    if (body && typeof body.error === 'string' && body.path === undefined) return body.error;
  } catch {
    /* no body, or not JSON */
  }
  return null;
}

async function apiError(res: Response): Promise<Error> {
  if (res.status === 401) return new Error('Your session has expired. Please log in again.');
  if (res.status === 403) return new Error('You do not have permission for this. Admin access is required.');
  const detail = await serverErrorText(res);
  return new Error(detail ? `${detail} (API error ${res.status})` : `API error ${res.status}`);
}

async function json<T>(res: Response): Promise<T> {
  if (!res.ok) throw await apiError(res);
  return res.json();
}

/** A file, under the name the server gives it. */
async function download(res: Response, otherwise: string): Promise<{ blob: Blob; name: string }> {
  if (!res.ok) throw await apiError(res);
  const name = /filename=([^;]+)/.exec(res.headers.get('Content-Disposition') ?? '')?.[1];
  return { blob: await res.blob(), name: name ?? otherwise };
}

export const api = {
  auth: {
    async login(username: string, password: string): Promise<{ token: string }> {
      const res = await fetch(`${BASE}/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username, password }),
      });
      return json<{ token: string }>(res);
    },
    async register(username: string, password: string): Promise<{ token: string }> {
      const res = await fetch(`${BASE}/auth/register`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username, password }),
      });
      return json<{ token: string }>(res);
    },
  },

  async listSuppliers(token: string): Promise<Supplier[]> {
    const res = await fetch(`${BASE}/suppliers`, { headers: authHeaders(token) });
    return json<Supplier[]>(res);
  },

  async registerSupplier(
    data: { name: string; officialWebsite?: string },
    token: string
  ): Promise<Supplier> {
    const res = await fetch(`${BASE}/suppliers`, {
      method: 'POST',
      headers: authHeaders(token),
      body: JSON.stringify(data),
    });
    return json<Supplier>(res);
  },

  async triggerScrape(supplierId: number, token: string): Promise<{ supplierId: number; status: string }> {
    const res = await fetch(`${BASE}/suppliers/${supplierId}/catalog/scrape`, {
      method: 'POST',
      headers: authHeaders(token),
    });
    return json<{ supplierId: number; status: string }>(res);
  },

  async uploadCatalog(supplierId: number, file: File, token: string): Promise<{ supplierId: number; status: string }> {
    const form = new FormData();
    form.append('file', file);
    const res = await fetch(`${BASE}/suppliers/${supplierId}/catalog/upload`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
      body: form,
    });
    return json<{ supplierId: number; status: string }>(res);
  },

  async uploadRfp(
    file: File,
    supplierIds: number[],
    token: string,
    parties: { clientRef?: string; consultant?: string } = {}
  ): Promise<{ rfpId: number }> {
    const form = new FormData();
    form.append('file', file);
    supplierIds.forEach(id => form.append('supplierIds', String(id)));
    if (parties.clientRef?.trim()) form.append('clientRef', parties.clientRef.trim());
    if (parties.consultant?.trim()) form.append('consultant', parties.consultant.trim());
    const res = await fetch(`${BASE}/rfp/upload`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
      body: form,
    });
    return json<{ rfpId: number }>(res);
  },

  async triggerMatch(rfpId: number, token: string, supplierIds?: number[]): Promise<{ jobId: string }> {
    const res = await fetch(`${BASE}/rfp/${rfpId}/match`, {
      method: 'POST',
      headers: authHeaders(token),
      body: supplierIds !== undefined ? JSON.stringify({ supplierIds }) : undefined,
    });
    return json<{ jobId: string }>(res);
  },

  async getReport(rfpId: number, token: string): Promise<RfpReport> {
    const res = await fetch(`${BASE}/rfp/${rfpId}/report`, {
      headers: authHeaders(token),
    });
    return json<RfpReport>(res);
  },

  // §5.1 E6: the owner settles flagged tender lines. What they enter outranks what was read.
  tenderReview: {
    async get(rfpId: number, token: string): Promise<TenderReview> {
      return json<TenderReview>(await fetch(`${BASE}/rfp/${rfpId}/review`, { headers: authHeaders(token) }));
    },
    async accept(rfpId: number, lineIds: number[], token: string): Promise<{ accepted: number }> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/review/accept`, {
        method: 'POST', headers: authHeaders(token), body: JSON.stringify({ lineIds }),
      }));
    },
    async edit(rfpId: number, lineId: number, edit: LineEdit, token: string): Promise<ReviewLine> {
      return json<ReviewLine>(await fetch(`${BASE}/rfp/${rfpId}/review/${lineId}`, {
        method: 'PATCH', headers: authHeaders(token), body: JSON.stringify(edit),
      }));
    },
    async split(rfpId: number, lineId: number, token: string): Promise<{ added: number }> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/review/${lineId}/split`, { method: 'POST', headers: authHeaders(token) }));
    },
    async dismiss(rfpId: number, lineId: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/rfp/${rfpId}/review/${lineId}`, { method: 'DELETE', headers: authHeaders(token) });
      if (!res.ok) throw await apiError(res);
    },
    /** Fetched with the token: an <img src> request carries no Authorization header. Null when there is no crop. */
    async crop(rfpId: number, lineId: number, token: string): Promise<Blob | null> {
      const res = await fetch(`${BASE}/rfp/${rfpId}/review/${lineId}/crop`, { headers: { Authorization: `Bearer ${token}` } });
      return res.ok ? res.blob() : null;
    },
  },

  /** What a person decides about each line's product. */
  matches: {
    async decide(rfpId: number, lineId: number, decision: Decision, token: string): Promise<DecisionResult> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/lines/${lineId}/decision`, { method: 'PUT', headers: authHeaders(token), body: JSON.stringify(decision) }));
    },
    async undo(rfpId: number, lineId: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/rfp/${rfpId}/lines/${lineId}/decision`, { method: 'DELETE', headers: authHeaders(token) });
      if (!res.ok) throw await apiError(res);
    },
    async accept(rfpId: number, lineIds: number[], token: string): Promise<{ accepted: number }> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/decisions/accept`, { method: 'POST', headers: authHeaders(token), body: JSON.stringify({ lineIds }) }));
    },
    async search(rfpId: number, lineId: number, q: string, token: string): Promise<ProductSearchResult[]> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/lines/${lineId}/search?${new URLSearchParams({ q })}`, { headers: authHeaders(token) }));
    },
    async setParties(rfpId: number, parties: { clientRef: string; consultant: string }, token: string): Promise<void> {
      const res = await fetch(`${BASE}/rfp/${rfpId}/parties`, { method: 'PATCH', headers: authHeaders(token), body: JSON.stringify(parties) });
      if (!res.ok) throw await apiError(res);
    },
  },

  /** Admin: what the matcher was taught, and how far to trust it. */
  documents: {
    async get(rfpId: number, token: string): Promise<TenderDocuments> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents`, { headers: authHeaders(token) }));
    },
    async saveSetup(rfpId: number, setup: DocumentSetup, token: string): Promise<TenderDocuments> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents/setup`, { method: 'PUT', headers: authHeaders(token), body: JSON.stringify(setup) }));
    },
    async draftLetter(rfpId: number, token: string): Promise<TenderDocuments> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents/letter/draft`, { method: 'POST', headers: authHeaders(token) }));
    },
    async saveLetter(rfpId: number, body: string, approve: boolean, token: string): Promise<TenderDocuments> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents/letter`, { method: 'PUT', headers: authHeaders(token), body: JSON.stringify({ body, approve }) }));
    },
    async attachSheet(rfpId: number, productId: number, file: File, pages: string, shared: boolean, token: string): Promise<TenderDocuments> {
      const form = new FormData();
      form.append('file', file);
      form.append('pages', pages);
      form.append('shared', String(shared));
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents/datasheets/${productId}`, { method: 'POST', headers: { Authorization: `Bearer ${token}` }, body: form }));
    },
    async attachSheets(rfpId: number, files: File[], token: string): Promise<SheetReport> {
      const form = new FormData();
      files.forEach(file => form.append('files', file));
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents/datasheets`, { method: 'POST', headers: { Authorization: `Bearer ${token}` }, body: form }));
    },
    async detachSheet(rfpId: number, productId: number, token: string): Promise<TenderDocuments> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents/datasheets/${productId}`, { method: 'DELETE', headers: authHeaders(token) }));
    },
    async prepare(rfpId: number, token: string): Promise<DocumentRevision> {
      return json(await fetch(`${BASE}/rfp/${rfpId}/documents/revisions`, { method: 'POST', headers: authHeaders(token) }));
    },
    async file(rfpId: number, revision: number, kind: string, token: string): Promise<{ blob: Blob; name: string }> {
      return download(await fetch(`${BASE}/rfp/${rfpId}/documents/revisions/${revision}/${kind}`, { headers: authHeaders(token) }), `${kind}-${revision}`);
    },
  },

  templates: {
    async list(token: string): Promise<DocumentTemplates> {
      return json(await fetch(`${BASE}/admin/document-templates`, { headers: authHeaders(token) }));
    },
    async upload(kind: string, language: string, file: File, token: string): Promise<DocumentTemplates> {
      const form = new FormData();
      form.append('file', file);
      return json(await fetch(`${BASE}/admin/document-templates/${kind}/${language}`, { method: 'POST', headers: { Authorization: `Bearer ${token}` }, body: form }));
    },
    async remove(id: number, token: string): Promise<DocumentTemplates> {
      return json(await fetch(`${BASE}/admin/document-templates/${id}`, { method: 'DELETE', headers: authHeaders(token) }));
    },
    async sample(kind: string, language: string, token: string): Promise<{ blob: Blob; name: string }> {
      return download(await fetch(`${BASE}/admin/document-templates/sample/${kind}/${language}`, { headers: authHeaders(token) }), `template-${kind}`);
    },
  },

  matching: {
    async aliases(token: string): Promise<MatchAlias[]> {
      return json(await fetch(`${BASE}/admin/match-aliases`, { headers: authHeaders(token) }));
    },
    async setAlias(id: number, status: 'active' | 'off', token: string): Promise<MatchAlias> {
      return json(await fetch(`${BASE}/admin/match-aliases/${id}`, { method: 'PATCH', headers: authHeaders(token), body: JSON.stringify({ status }) }));
    },
    async rules(token: string): Promise<MatchRule[]> {
      return json(await fetch(`${BASE}/admin/match-rules`, { headers: authHeaders(token) }));
    },
    async createRule(draft: RuleDraft, token: string): Promise<MatchRule> {
      return json(await fetch(`${BASE}/admin/match-rules`, { method: 'POST', headers: authHeaders(token), body: JSON.stringify(draft) }));
    },
    async setRule(id: number, active: boolean, token: string): Promise<MatchRule> {
      return json(await fetch(`${BASE}/admin/match-rules/${id}`, { method: 'PATCH', headers: authHeaders(token), body: JSON.stringify({ active }) }));
    },
    async shareRule(id: number, token: string): Promise<MatchRule> {
      return json(await fetch(`${BASE}/admin/match-rules/${id}/share`, { method: 'POST', headers: authHeaders(token) }));
    },
    async quality(token: string): Promise<MatchQuality> {
      return json(await fetch(`${BASE}/admin/match-quality`, { headers: authHeaders(token) }));
    },
  },

  proposals: {
    async generate(rfpId: number, token: string): Promise<{ status: string }> {
      const res = await fetch(`${BASE}/rfp/${rfpId}/proposals`, {
        method: 'POST',
        headers: authHeaders(token),
      });
      return json<{ status: string }>(res);
    },
    async list(rfpId: number, token: string): Promise<Proposal[]> {
      const res = await fetch(`${BASE}/rfp/${rfpId}/proposals`, {
        headers: authHeaders(token),
      });
      return json<Proposal[]>(res);
    },
    async override(
      rfpId: number, proposalId: number, lineId: number, productId: number, token: string, details: DecisionDetails = {}
    ): Promise<{ status: string; learned?: Learned | null }> {
      const res = await fetch(`${BASE}/rfp/${rfpId}/proposals/${proposalId}/lines/${lineId}`, {
        method: 'PATCH',
        headers: authHeaders(token),
        body: JSON.stringify({ productId, ...details }),
      });
      return json(res);
    },
    async search(
      rfpId: number, proposalId: number, lineId: number, q: string, token: string
    ): Promise<ProductSearchResult[]> {
      const params = new URLSearchParams({ q });
      const res = await fetch(
        `${BASE}/rfp/${rfpId}/proposals/${proposalId}/lines/${lineId}/search?${params}`,
        { headers: authHeaders(token) }
      );
      return json<ProductSearchResult[]>(res);
    },
  },

  myRfps: {
    async list(token: string): Promise<TenderSummary[]> {
      const res = await fetch(`${BASE}/rfp`, { headers: authHeaders(token) });
      return json<TenderSummary[]>(res);
    },
    async delete(rfpId: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/rfp/${rfpId}`, {
        method: 'DELETE',
        headers: authHeaders(token),
      });
      if (!res.ok) throw await apiError(res);
    },
  },

  /** What the models cost. Admins only. */
  async llmCost(days: number, token: string): Promise<LlmCost> {
    return json<LlmCost>(await fetch(`${BASE}/admin/llm-cost?days=${days}`, { headers: authHeaders(token) }));
  },

  /** New editions of catalogs, and how old the live ones are. Admins only. */
  catalogRefresh: {
    async overview(token: string): Promise<RefreshOverview> {
      return json<RefreshOverview>(await fetch(`${BASE}/admin/catalog-refresh`, { headers: authHeaders(token) }));
    },
    async accept(id: number, group: EditionGroup, token: string): Promise<{ applied: number; left: number }> {
      return json(await fetch(`${BASE}/admin/catalog-refresh/${id}/accept?group=${group}`, { method: 'POST', headers: authHeaders(token) }));
    },
    async keepMissing(id: number, token: string): Promise<{ applied: number }> {
      return json(await fetch(`${BASE}/admin/catalog-refresh/${id}/keep-missing`, { method: 'POST', headers: authHeaders(token) }));
    },
    async discard(id: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/admin/catalog-refresh/${id}/discard`, { method: 'POST', headers: authHeaders(token) });
      if (!res.ok) throw await apiError(res);
    },
    async current(supplierId: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/admin/catalog-refresh/suppliers/${supplierId}/current`, { method: 'POST', headers: authHeaders(token) });
      if (!res.ok) throw await apiError(res);
    },
    async every(supplierId: number, days: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/admin/catalog-refresh/suppliers/${supplierId}/every`, { method: 'PUT', headers: authHeaders(token), body: JSON.stringify({ days }) });
      if (!res.ok) throw await apiError(res);
    },
  },

  admin: {
    // §4.2 A7's review queue. Every action here writes at provenance='human', which outranks every machine
    // source, so these are the most consequential writes the UI can make.
    async catalogReview(
      token: string,
      params: { page?: number; size?: number; change?: string } = {},
    ): Promise<ReviewQueue> {
      const query = new URLSearchParams();
      if (params.page !== undefined) query.set('page', String(params.page));
      if (params.size !== undefined) query.set('size', String(params.size));
      if (params.change) query.set('change', params.change);
      const res = await fetch(`${BASE}/admin/catalog-review?${query}`, { headers: authHeaders(token) });
      return json<ReviewQueue>(res);
    },

    async resolveReview(id: number, action: 'accept' | 'reject', token: string): Promise<void> {
      const res = await fetch(`${BASE}/admin/catalog-review/${id}/${action}`, {
        method: 'POST',
        headers: authHeaders(token),
      });
      if (!res.ok) throw await apiError(res);
    },

    async fixReview(id: number, value: string, token: string): Promise<void> {
      const res = await fetch(`${BASE}/admin/catalog-review/${id}/fix`, {
        method: 'POST',
        headers: authHeaders(token),
        body: JSON.stringify({ value }),
      });
      if (!res.ok) throw await apiError(res);
    },

    async listUsers(token: string): Promise<AdminUser[]> {
      const res = await fetch(`${BASE}/admin/users`, { headers: authHeaders(token) });
      return json<AdminUser[]>(res);
    },
    async deleteUser(id: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/admin/users/${id}`, {
        method: 'DELETE',
        headers: authHeaders(token),
      });
      if (!res.ok) throw await apiError(res);
    },
    async listProducts(
      token: string,
      opts?: { page?: number; size?: number; q?: string; supplierId?: number }
    ): Promise<PageResult<AdminProduct>> {
      const params = new URLSearchParams();
      if (opts?.page !== undefined) params.set('page', String(opts.page));
      if (opts?.size !== undefined) params.set('size', String(opts.size));
      if (opts?.q) params.set('q', opts.q);
      if (opts?.supplierId !== undefined) params.set('supplierId', String(opts.supplierId));
      const res = await fetch(`${BASE}/admin/products?${params}`, {
        headers: authHeaders(token),
      });
      return json<PageResult<AdminProduct>>(res);
    },
    async listTenders(token: string): Promise<AdminTender[]> {
      const res = await fetch(`${BASE}/admin/tenders`, { headers: authHeaders(token) });
      return json<AdminTender[]>(res);
    },
    async listIngests(supplierId: number, token: string): Promise<IngestRecord[]> {
      const res = await fetch(`${BASE}/suppliers/${supplierId}/ingests`, { headers: authHeaders(token) });
      return json<IngestRecord[]>(res);
    },
  },

  crawl: {
    async listRuns(supplierId: number, token: string): Promise<CrawlRunSummary[]> {
      const res = await fetch(`${BASE}/suppliers/${supplierId}/crawl-runs`, { headers: authHeaders(token) });
      return json<CrawlRunSummary[]>(res);
    },
    async getRun(runId: number, token: string): Promise<CrawlRunDetail> {
      const res = await fetch(`${BASE}/crawl-runs/${runId}`, { headers: authHeaders(token) });
      return json<CrawlRunDetail>(res);
    },
    async resume(runId: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/crawl-runs/${runId}/resume`, {
        method: 'POST',
        headers: authHeaders(token),
      });
      if (!res.ok) throw await apiError(res);
    },
    async cancel(runId: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/crawl-runs/${runId}/cancel`, {
        method: 'POST',
        headers: authHeaders(token),
      });
      if (!res.ok) throw await apiError(res);
    },
    async retryFailed(runId: number, token: string): Promise<void> {
      const res = await fetch(`${BASE}/crawl-runs/${runId}/retry-failed`, {
        method: 'POST',
        headers: authHeaders(token),
      });
      if (!res.ok) throw await apiError(res);
    },
  },
};
