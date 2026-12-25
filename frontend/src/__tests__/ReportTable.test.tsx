import '@testing-library/jest-dom';
import { render, screen, fireEvent } from '@testing-library/react';
import { ReportTable } from '../components/ReportTable';
import type { MatchResultItem } from '../lib/types';

const items: MatchResultItem[] = [
  {
    lineId: 1,
    description: 'Oscilloscope 200MHz',
    qty: 3,
    matchType: 'spec',
    score: 92,
    status: 'matched',
    matchedProduct: 'Osc Pro 200',
    mpn: 'OP-200',
    attributeVerdicts: [
      { attr: 'bandwidth', required: 200, offered: 250, verdict: 'COMPLIANT' },
      { attr: 'channels', required: 4, offered: 2, verdict: 'DEVIATION' },
    ],
    alternatives: [
      {
        productId: 9,
        name: 'Osc Lite 200',
        mpn: 'OL-200',
        score: 60,
        attributeVerdicts: [],
      },
    ],
  },
  {
    lineId: 2,
    description: 'Signal Gen 1GHz',
    qty: null,
    matchType: null,
    score: 0,
    status: 'not_found',
    matchedProduct: null,
    mpn: null,
    attributeVerdicts: [],
    alternatives: [],
  },
];

test('renders matched item with score, product and mpn', () => {
  render(<ReportTable items={items} />);
  expect(screen.getByText('Oscilloscope 200MHz')).toBeInTheDocument();
  expect(screen.getByText('92')).toBeInTheDocument();
  expect(screen.getByText('matched')).toBeInTheDocument();
  expect(screen.getByText('Osc Pro 200')).toBeInTheDocument();
  expect(screen.getByText('OP-200')).toBeInTheDocument();
  expect(screen.getByText('spec')).toBeInTheDocument();
  expect(screen.getByText('3')).toBeInTheDocument();
});

test('renders attribute verdicts per attribute after expanding row', () => {
  render(<ReportTable items={items} />);
  // Expand the first row by clicking it
  fireEvent.click(screen.getByText('Oscilloscope 200MHz').closest('tr')!);
  expect(screen.getByText('bandwidth')).toBeInTheDocument();
  expect(screen.getByText('channels')).toBeInTheDocument();
  expect(screen.getByText('COMPLIANT')).toBeInTheDocument();
  expect(screen.getByText('DEVIATION')).toBeInTheDocument();
});

test('renders alternatives with their score after expanding row', () => {
  render(<ReportTable items={items} />);
  // Expand the first row by clicking it
  fireEvent.click(screen.getByText('Oscilloscope 200MHz').closest('tr')!);
  expect(screen.getByText(/Osc Lite 200/)).toBeInTheDocument();
  expect(screen.getByText('score: 60')).toBeInTheDocument();
});

test('highlights not_found items with slate badge', () => {
  render(<ReportTable items={items} />);
  // StatusBadge replaces underscore with space
  const notFound = screen.getByText('not found');
  expect(notFound.className).toContain('text-slate-600');
});

test('renders no price column', () => {
  render(<ReportTable items={items} />);
  expect(screen.queryByText(/Price/i)).not.toBeInTheDocument();
});

test('parses attributeVerdicts and alternatives delivered as JSON strings', () => {
  const raw = [
    {
      ...items[0],
      attributeVerdicts: JSON.stringify(items[0].attributeVerdicts),
      alternatives: JSON.stringify(items[0].alternatives),
    },
  ] as unknown as MatchResultItem[];

  render(<ReportTable items={raw} />);
  // Expand the row to see the parsed content
  fireEvent.click(screen.getByText('Oscilloscope 200MHz').closest('tr')!);
  expect(screen.getByText('bandwidth')).toBeInTheDocument();
  expect(screen.getByText(/Osc Lite 200/)).toBeInTheDocument();
});

it('marks a line whose requirement still needs a check', () => {
  render(<ReportTable items={[{ ...items[0], lineNo: '3.1', needsReview: true }]} />);
  expect(screen.getByText('3.1')).toBeInTheDocument();
  expect(screen.getByText('needs review')).toBeInTheDocument();
});

it('says why there is no product, and what a near miss fails', () => {
  render(<ReportTable items={[
    { ...items[0], lineId: 5, status: 'not_found', matchedProduct: null, reason: 'no_compliant_product', alternatives: [{ ...items[0].alternatives[0], relaxations: ['breaking_capacity_ka'] }] },
    { ...items[0], lineId: 6, reason: 'requirements_set_aside', relaxations: ['mounting'] },
  ]} />);
  expect(screen.getByText('Does not confirm: mounting')).toBeInTheDocument();
  fireEvent.click(screen.getByText('Nothing meets the requirements'));
  expect(screen.getByText('Does not meet or state: breaking_capacity_ka')).toBeInTheDocument();
});

it('shows the verdict of the product and of each alternative, and why a requirement fails', () => {
  render(<ReportTable items={[{ ...items[0], lineVerdict: 'UNVERIFIABLE',
    attributeVerdicts: [{ attr: 'depth_mm', required: '<=80 mm', offered: null, verdict: 'UNVERIFIABLE', cause: 'product_missing_attr' }],
    alternatives: [{ ...items[0].alternatives[0], lineVerdict: 'DEVIATION' }] }]} />);
  fireEvent.click(screen.getByText('cannot be confirmed'));
  expect(screen.getByText('not in the catalog')).toBeInTheDocument();
  expect(screen.getByText('deviates')).toBeInTheDocument();
});
