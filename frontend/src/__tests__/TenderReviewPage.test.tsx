import React from 'react';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import TenderReviewPage from '@/src/app/rfp/[id]/review/page';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import type { ReviewLine, TenderReview } from '@/src/lib/types';

jest.mock('@/src/lib/api');
jest.mock('@/src/hooks/useAuth');
jest.mock('next/navigation', () => ({ useParams: () => ({ id: '4' }) }));

const line = (over: Partial<ReviewLine>): ReviewLine => ({
  id: 1, lineNo: '1.1', description: 'MCCB 63 A', rawText: '1.1 | MCCB 63 A | 4 | No.', qty: 4, qtyUnit: 'No.', className: 'MCCB', needsReview: true,
  reviewed: false, reasons: ['low_confidence'], attributes: [{ name: 'rated_current_a', value: '63', unit: 'A', confidence: 0.5, human: false }],
  brands: [], equalAllowed: null, parts: [], source: { page: 1 }, hasCrop: false, ...over,
});

const review: TenderReview = {
  tenderId: 4, filename: 'boq.pdf', status: 'done', hasProposals: false, classes: ['Contactor', 'MCCB'],
  extraction: { issues: [{ kind: 'page_unread', message: 'Page(s) 3 could not be read.' }], skipped: [{ text: 'SECTION 1', reason: 'heading' }] },
  lines: [
    line({}),
    line({ id: 2, lineNo: '1.2', description: 'Board', reasons: ['composite_unsplit'], source: { page: 2 }, parts: [{ description: 'breaker', qty: 11 }] }),
    line({ id: 3, lineNo: '1.3', description: 'Settled cable', needsReview: false, reasons: [] }),
  ],
};

const calls = {
  get: jest.fn(), accept: jest.fn(), edit: jest.fn(), split: jest.fn(), dismiss: jest.fn(), crop: jest.fn(),
};

const open = async () => {
  render(<TenderReviewPage />);
  await screen.findByRole('table');
};
const row = (no: string) => screen.getByRole('cell', { name: no }).closest('tr')!;

describe('TenderReviewPage', () => {
  beforeEach(() => {
    Object.values(calls).forEach(fn => fn.mockReset().mockResolvedValue({}));
    calls.get.mockResolvedValue(review);
    calls.crop.mockResolvedValue(null);
    (api as unknown as { tenderReview: typeof calls }).tenderReview = calls;
    (useAuth as jest.Mock).mockReturnValue({ token: 't' });
  });

  it('shows only flagged lines, why they are flagged, and what is wrong with the document', async () => {
    await open();
    expect(within(row('1.1')).getByText('Uncertain reading')).toBeInTheDocument();
    expect(screen.queryByText('Settled cable')).not.toBeInTheDocument();
    expect(screen.getByText('Page(s) 3 could not be read.')).toBeInTheDocument();

    fireEvent.click(screen.getByLabelText(/Show every line/));
    expect(screen.getByText('Settled cable')).toBeInTheDocument();
  });

  it('filters by reason', async () => {
    await open();
    fireEvent.change(screen.getByLabelText('Reason'), { target: { value: 'composite_unsplit' } });
    expect(screen.queryByRole('cell', { name: '1.1' })).not.toBeInTheDocument();
    expect(screen.getByRole('cell', { name: '1.2' })).toBeInTheDocument();
  });

  it('works from the keyboard', async () => {
    await open();
    fireEvent.keyDown(window, { key: 'j' });
    expect(row('1.2')).toHaveAttribute('aria-selected', 'true');
    fireEvent.keyDown(window, { key: 'a' });
    await waitFor(() => expect(calls.accept).toHaveBeenCalledWith(4, [2], 't'));
  });

  it('accepts the selected lines together, and none that a filter hides', async () => {
    await open();
    fireEvent.click(screen.getByLabelText('Select every line shown'));
    expect(screen.getByRole('button', { name: 'Accept 2 selected' })).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('Reason'), { target: { value: 'composite_unsplit' } });
    fireEvent.click(screen.getByRole('button', { name: 'Accept 1 selected' }));
    await waitFor(() => expect(calls.accept).toHaveBeenCalledWith(4, [2], 't'));
  });

  it('sends only what was corrected, and typing does not trigger shortcuts', async () => {
    await open();
    fireEvent.keyDown(window, { key: 'e' });
    const value = screen.getByLabelText('Value of rated_current_a');
    fireEvent.keyDown(value, { key: 'a' });
    expect(calls.accept).not.toHaveBeenCalled();
    fireEvent.change(value, { target: { value: '100' } });
    fireEvent.change(screen.getByLabelText('Quantity'), { target: { value: '5' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save as checked' }));
    await waitFor(() => expect(calls.edit).toHaveBeenCalledWith(4, 1, { qty: '5', attributes: { rated_current_a: { value: '100', unit: 'A' } } }, 't'));
  });

  it('keeps the correction open and says why when the server refuses it', async () => {
    calls.edit.mockRejectedValue(new Error("'x' is not a quantity"));
    await open();
    fireEvent.click(screen.getByRole('button', { name: 'Correct' }));
    fireEvent.change(screen.getByLabelText('Quantity'), { target: { value: 'x' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save as checked' }));
    expect(await screen.findByRole('alert')).toHaveTextContent("'x' is not a quantity");
    expect(screen.getByLabelText('Quantity')).toHaveValue('x');
  });

  it('splits a composite and asks before removing a line', async () => {
    await open();
    fireEvent.click(screen.getByRole('button', { name: 'Not an item' }));
    expect(calls.dismiss).not.toHaveBeenCalled();
    fireEvent.click(row('1.2'));
    expect(screen.queryByRole('button', { name: /Remove line/ })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Add a line per product' }));
    await waitFor(() => expect(calls.split).toHaveBeenCalledWith(4, 2, 't'));
  });
});
