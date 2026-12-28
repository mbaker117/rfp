export interface Supplier {
  id: number;
  name: string;
  officialWebsite?: string;
  contactEmail?: string;
  contactPhone?: string;
  country?: string;
  description?: string;
  categories: string[];
  scrapeStatus: string;
  crawlAllowedHosts?: string[];
  crawlThrottleMs?: number | null;
  crawlMaxConcurrency?: number | null;
  crawlBatchPages?: number | null;
  crawlMaxUrls?: number | null;
}

export interface AttributeVerdict {
  attr: string;
  required: unknown;
  offered: unknown;
  verdict: Verdict;
  /** Why it is not compliant, as a code. */
  cause?: string | null;
  /** Where the offered value came from. */
  provenance?: string | null;
  safety_critical?: boolean;
  /** Shown, and decides nothing. */
  informational?: boolean;
}

export type Verdict = 'COMPLIANT' | 'DEVIATION' | 'UNVERIFIABLE';

export interface Alternative {
  productId: number;
  name: string;
  mpn: string | null;
  score: number;
  attributeVerdicts: AttributeVerdict[];
  lineVerdict?: Verdict | null;
  /** Requirements this product does not meet. */
  relaxations?: string[];
}

export interface MatchResultItem {
  lineId: number;
  lineNo?: string | null;
  needsReview?: boolean;
  /** Why there is no product, or why the one shown needs a person. */
  reason?: string | null;
  relaxations?: string[];
  /** Why this product was put first, in the model's words. */
  explanation?: string | null;
  /** Read by the matcher, not chosen by anybody. */
  suggestedProductId?: number | null;
  /** Missing on results from before routes existed, which need a person. */
  route?: Route;
  confidence?: number | null;
  rulesApplied?: AppliedRule[] | string;
  accessories?: Accessory[] | string;
  decision?: { outcome: 'product' | 'not_found' | 'no_bid'; productId: number | null; name: string | null; mpn: string | null; decidedAt: string } | null;
  /** The verdict on the product as a whole; null when there is none. */
  lineVerdict?: Verdict | null;
  /** Set when nobody has checked the supplier's catalog for too long. */
  stalenessNote?: string | null;
  description: string;
  qty: number | null;
  matchType: 'exact' | 'spec' | null;
  score: number;
  status: 'matched' | 'partial' | 'not_found';
  matchedProduct: string | null;
  mpn: string | null;
  attributeVerdicts: AttributeVerdict[];
  alternatives: Alternative[];
}

export type Route = 'auto_suggested' | 'needs_review' | 'not_found';

export interface AppliedRule { ruleId: number; version: number; type: string; note: string | null; effect: string }

/** [productId] is null when none of the tender's suppliers offers it. */
export interface Accessory { ruleId: number; mpn: string; productId: number | null; name: string | null }

export type LearnScope = 'none' | 'tender' | 'client' | 'consultant' | 'alias_global';

export interface DecisionDetails { reason?: string; learnScope?: LearnScope; aliasText?: string; note?: string }

export interface Decision extends DecisionDetails { outcome: 'product' | 'not_found' | 'no_bid'; productId?: number }

export interface Learned { kind: 'rule' | 'alias'; id: number; status: 'applied' | 'no_effect' | 'pending' | 'conflict'; message: string }

export interface DecisionResult { outcome: string; productId: number | null; learned: Learned | null }

export interface RulePredicate { when?: unknown; product?: unknown; accessory?: { mpn: string } }

export interface RuleDraft {
  scope: 'global' | 'client' | 'consultant' | 'class' | 'principal' | 'tender';
  scopeRef: string | null;
  type: 'exclude' | 'require' | 'prefer' | 'accessory_bundle' | 'equal_allowed' | 'equal_forbidden';
  predicate: RulePredicate;
  note: string | null;
}

export interface MatchRule extends RuleDraft {
  id: number;
  priority: number;
  active: boolean;
  version: number;
  source: 'manual' | 'correction';
  /** Set: it applies to this user's tenders only. */
  userId: number | null;
  updatedAt: string;
}

export interface MatchAlias {
  id: number;
  alias: string;
  status: 'active' | 'off' | 'pending' | 'conflict';
  productId: number | null;
  productName: string | null;
  mpn: string | null;
  classId: number | null;
  className: string | null;
  requestedBy: number | null;
}

export interface MatchQuality {
  judged: number;
  autoSuggested: number;
  autoOverturned: number;
  /** Null until a confident suggestion was judged. */
  falseConfidentRate: number | null;
  target: number;
  currentThreshold: number;
  calibration: { buckets: { from: number; to: number; judged: number; correct: number }[]; threshold: number | null; above: number; wrongAbove: number; enough: boolean };
  corrections: number;
  correctionsByReason: Record<string, number>;
}

export interface RfpReport {
  rfpId: number;
  clientRef?: string | null;
  consultant?: string | null;
  status: string;
  lineCount: number;
  items: MatchResultItem[];
  reviewCount?: number;
  extraction?: ExtractionReport | null;
}

/** Findings about a whole tender document (`tender.extraction_report`). */
export interface ExtractionReport {
  issues?: { kind: string; message: string }[];
  skipped?: { text: string; reason: string }[];
  /** Set when the extraction failed. */
  error?: string;
}

export interface ReviewLine {
  id: number;
  lineNo: string | null;
  description: string | null;
  rawText: string;
  qty: number | null;
  qtyUnit: string | null;
  className: string | null;
  needsReview: boolean;
  reviewed: boolean;
  reasons: string[];
  attributes: { name: string; value: string; unit: string | null; confidence: number; human: boolean }[];
  brands: string[];
  equalAllowed: boolean | null;
  parts: { description: string; qty: number | null }[];
  source: { page?: number; sheet?: string; cell?: string; block?: number; row?: number } | null;
  hasCrop: boolean;
}

export interface TenderReview {
  tenderId: number;
  filename: string;
  status: string;
  lines: ReviewLine[];
  extraction: ExtractionReport | null;
  classes: string[];
  hasProposals: boolean;
}

export interface LineEdit {
  description?: string;
  qty?: string;
  qtyUnit?: string;
  className?: string;
  equalAllowed?: boolean;
  attributes?: Record<string, { value: string; unit?: string }>;
}

export interface JobStatus {
  id: number;
  status: 'PENDING' | 'RUNNING' | 'WAITING' | 'DONE' | 'FAILED';
  error?: string;
}

export interface AdminUser {
  id: number;
  username: string;
  role: string;
}

export interface AdminProduct {
  id: number;
  name: string;
  mpn: string | null;
  supplierId: number;
  supplierName: string;
  productClass: string | null;
  isStale: boolean;
  /** Set by the crawl reconciler when a completed crawl stopped finding the product. */
  crawlerStale: boolean;
  source: string | null;
  attributes: string | null;
}

export interface IngestRecord {
  id: number;
  kind: string;
  filename: string | null;
  status: string;
  startedAt: string | null;
  finishedAt: string | null;
  errorMsg: string | null;
  itemsFound: number | null;
  stepLog: string | null;
  /** False for a finished import that did not read the whole document. */
  complete: boolean;
}

export interface AdminTender {
  id: number;
  filename: string;
  userId: number;
  status: string;
  createdAt: string;
}

export interface PageResult<T> {
  content: T[];
  totalElements: number;
}

export interface SelectedProduct {
  id: number;
  name: string;
  mpn: string | null;
  price: number | null;
  currency: string;
  supplierName: string;
  description: string | null;
  manualLink: string | null;
}

export interface ProposalAlternative {
  productId: number;
  name: string;
  mpn: string | null;
  score: number;
  price: number | null;
  currency: string;
  description: string | null;
  supplierName: string;
}

export interface ProposalLine {
  lineId: number;
  description: string | null;
  qty: number | null;
  matchScore: number | null;
  selectedProduct: SelectedProduct | null;
  acceptanceProbability: number | null;
  llmReasoning: string | null;
  isOverridden: boolean;
  alternatives: ProposalAlternative[];
}

export interface Proposal {
  id: number;
  variant: 'PERFECT' | 'BEST_ACCEPTANCE' | 'CHEAPEST';
  status: 'GENERATING' | 'READY' | 'FAILED';
  acceptanceRate: number | null;
  matchScore: number | null;
  isComplete: boolean;
  lines: ProposalLine[];
}

export interface ProductSearchResult {
  productId: number;
  name: string;
  mpn: string | null;
  score: number;
  lineVerdict?: Verdict | null;
  /** Requirements it fails or does not state. */
  notConfirmed?: string[];
  /** A rule says not to offer it on this line. */
  ruledOut?: boolean;
  price: number | null;
  currency: string;
  supplierName: string;
}

export interface CrawlRunSummary {
  id: number;
  status: 'QUEUED' | 'CRAWLING' | 'COMPLETE' | 'PARTIAL' | 'FAILED' | 'CANCELLED';
  mode: string;
  discoveredUrlCount: number;
  fetchedUrlCount: number;
  failedUrlCount: number;
  observedProductCount: number;
  insertedProductCount: number;
  updatedProductCount: number;
  completenessScore: number | null;
  completenessReason: string | null;
  startedAt: string | null;
  finishedAt: string | null;
  createdAt: string;
}

export interface CrawlCounts {
  discovered: number;
  fetched: number;
  failed: number;
  rejected: number;
  retried: number;
  pending: number;
  observedProducts: number;
  insertedProducts: number;
  updatedProducts: number;
  unchangedProducts: number;
  staleProducts: number;
}

export interface Completeness {
  canReconcile: boolean;
  score: number | null;
  reason: string | null;
}

export interface CrawlRunDetail {
  id: number;
  supplierId: number;
  status: 'QUEUED' | 'CRAWLING' | 'COMPLETE' | 'PARTIAL' | 'FAILED' | 'CANCELLED';
  mode: string;
  configJson: string;
  counts: CrawlCounts;
  completeness: Completeness;
  batchCount: number;
  checkpointCount: number;
  cancellationRequested: boolean;
  failureCategory: string | null;
  failureDetails: string | null;
  startedAt: string | null;
  heartbeatAt: string | null;
  finishedAt: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface ProductProvenance {
  canonicalSourceUrl: string | null;
  lastObservedAt: string | null;
  extractionMethod: string | null;
}

export interface TenderSummary {
  id: number;
  filename: string;
  status: 'uploading' | 'extracting' | 'matching' | 'pending_match' | 'done' | 'failed';
  createdAt: string;
  lineCount: number;
  proposalCount: number;
  supplierIds: number[];
}

/**
 * One item in the §4.2 A7 catalog review queue.
 *
 * `oldProvenance` and `newProvenance` are shown to the reviewer because they are the whole argument: a feed
 * disagreeing with a model parse is routine, and a model disagreeing with a human is not.
 */
export interface ReviewItem {
  id: number;
  change: 'NEW' | 'FIELD_CHANGED' | 'DISAPPEARED' | 'CONFLICT_WITH_VERIFIED';
  productId: number | null;
  productName: string | null;
  mpn: string | null;
  field: string | null;
  oldValue: string | null;
  newValue: string | null;
  oldProvenance: string | null;
  newProvenance: string | null;
  /** False when no source crop can be rendered; the panel says so rather than showing a blank box. */
  hasCrop: boolean;
  createdAt: string;
  /** Nothing has been written yet: the decision is what changes the catalog. */
  staged?: boolean;
  /** What a new edition says about a product the catalog does not have. */
  specs?: Record<string, string | number | boolean> | null;
}

/** A new edition whose differences wait; `changed` leaves prices out. */
export interface CatalogEdition {
  id: number; supplier: string; file: string | null; uploadedAt: string | null; complete: boolean;
  new: number; changed: number; prices: number; missing: number; conflicts: number;
}
export type EditionGroup = 'ALL' | 'NEW' | 'PRICES' | 'MISSING';
export interface CatalogAge { supplierId: number; supplier: string; checkedAt: string | null; refreshDays: number; due: boolean; old: boolean }
export interface RefreshOverview { editions: CatalogEdition[]; suppliers: CatalogAge[] }

export interface ReviewQueue {
  items: ReviewItem[];
  page: number;
  totalPages: number;
  totalPending: number;
  /** Pending counts per kind, so the queue's own health is visible above the rows. */
  byKind: Record<string, number>;
}

export interface TaskCost { task: string; model: string; calls: number; failed: number; unpriced: number; inputTokens: number; outputTokens: number; cachedShare: number; usd: number }
export interface RunCost { id: number; name: string; items: number; usd: number; perItem: number | null; budgetUsd: number | null; unpriced: number }
export interface RunSummary { runs: number; averageUsd: number | null; medianUsd: number | null; highestUsd: number | null; perItemUsd: number | null; overBudget: number; top: RunCost[] }
export interface LlmCost { days: number; usd: number; unpriced: number; tasks: TaskCost[]; tenders: RunSummary; imports: RunSummary }

export interface DocumentSetup {
  projectName: string | null;
  projectRef: string | null;
  bidder: string | null;
  signatory: string | null;
  language: 'en' | 'ar';
  digits: 'latin' | 'arabic';
  catalogPages: boolean;
}

export interface DocumentLetter {
  body: string;
  source: 'model' | 'standard' | 'human';
  approved: boolean;
  /** False when what the letter speaks of has changed since. */
  current: boolean;
}

export interface CutSheet { documentId: number; file: string; from: number; to: number; kind: 'datasheet' | 'catalog_page' }

/** [own]: the data sheet was attached for this tender, so it can be removed here. */
export interface OfferedSheet { productId: number; lines: string[]; name: string; mpn: string | null; sheets: CutSheet[]; own: boolean }

export interface DocumentRevision { id: number; revision: number; draft: boolean; createdAt: string; files: string[] }

export interface TenderDocuments {
  setup: DocumentSetup;
  letter: DocumentLetter | null;
  blockers: { code: string; lines: string[] }[];
  lineCount: number;
  products: OfferedSheet[];
  revisions: DocumentRevision[];
  upToDate: boolean;
}

export interface SheetReport { attached: Record<string, string>; problems: Record<string, string> }

export interface TemplateContract { kind: string; format: 'docx' | 'xlsx'; once: string[]; perRow: string[]; required: string[] }
export interface DocumentTemplates {
  templates: { id: number; kind: string; language: 'en' | 'ar'; name: string; createdAt: string }[];
  contracts: TemplateContract[];
}
