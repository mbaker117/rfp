import React from 'react';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import '@testing-library/jest-dom';
import ChooseProductsPage from '@/src/app/rfp/[id]/products/page';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import type { MatchResultItem, RfpReport } from '@/src/lib/types';

jest.mock('@/src/lib/api');
jest.mock('@/src/hooks/useAuth');
jest.mock('next/navigation', () => ({ useParams: () => ({ id: '4' }) }));

const item = (over: Partial<MatchResultItem>): MatchResultItem => ({
  lineId: 1, lineNo: '1.1', description: 'usual board breaker', qty: 4, matchType: 'spec', score: 100, status: 'matched', matchedProduct: 'NSX100', mpn: 'C10', suggestedProductId: 10,
  route: 'auto_suggested', lineVerdict: 'COMPLIANT',
  attributeVerdicts: JSON.stringify([{ attr: 'poles', required: '4', offered: '4', verdict: 'COMPLIANT' }]) as unknown as MatchResultItem['attributeVerdicts'],
  alternatives: [{ productId: 20, name: 'X200', mpn: 'X-2', score: 100, attributeVerdicts: [], lineVerdict: 'DEVIATION', relaxations: ['poles'] }], ...over,
});

const report: RfpReport = {
  rfpId: 4, status: 'done', lineCount: 4, clientRef: 'Amman Water', consultant: null,
  items: [
    item({}),
    item({ lineId: 2, lineNo: '1.2', description: 'pump', route: 'needs_review', status: 'partial', reason: 'class_uncertain', matchedProduct: 'P1', suggestedProductId: 11, alternatives: [],
      accessories: JSON.stringify([{ ruleId: 1, mpn: 'RH-1', productId: null, name: null }]), rulesApplied: [{ ruleId: 1, version: 1, type: 'prefer', note: 'House brand', effect: 'Put first' }] }),
    item({ lineId: 3, lineNo: '1.3', description: 'odd thing', route: 'not_found', status: 'not_found', matchedProduct: null, mpn: null, suggestedProductId: null, reason: 'no_compliant_product', alternatives: [] }),
    item({ lineId: 4, lineNo: '1.4', description: 'settled', decision: { outcome: 'no_bid', productId: null, name: null, mpn: null, decidedAt: '' } }),
  ],
};

const calls = { decide: jest.fn(), undo: jest.fn(), accept: jest.fn(), search: jest.fn(), setParties: jest.fn() };
const getReport = jest.fn();
const triggerMatch = jest.fn();

const open = async () => { render(<ChooseProductsPage />); await screen.findByRole('table', { name: '' }).catch(() => screen.findAllByRole('table')); };
const row = (no: string) => screen.getByRole('cell', { name: no }).closest('tr')!;

describe('ChooseProductsPage', () => {
  beforeEach(() => {
    Object.values(calls).forEach(fn => fn.mockReset().mockResolvedValue({ learned: null }));
    getReport.mockReset().mockResolvedValue(report);
    triggerMatch.mockReset().mockResolvedValue({ jobId: 'x' });
    Object.assign(api as unknown as Record<string, unknown>, { matches: calls, getReport, triggerMatch });
    (useAuth as jest.Mock).mockReturnValue({ token: 't', role: 'USER' });
  });

  it('shows the open lines with why each one is where it is', async () => {
    await open();
    expect(within(row('1.1')).getByText('Ready to accept')).toBeInTheDocument();
    expect(screen.queryByText('settled')).not.toBeInTheDocument();
    fireEvent.click(row('1.2'));
    expect(screen.getByText('Kind of product unclear')).toBeInTheDocument();
    expect(screen.getByText(/RH-1, which none of the chosen suppliers offers/)).toBeInTheDocument();
    expect(screen.getByText('Rule: House brand. Put first')).toBeInTheDocument();
    fireEvent.click(screen.getByLabelText(/Show decided lines/));
    fireEvent.click(row('1.4'));
    expect(screen.getByText('Decided: Not quoted')).toBeInTheDocument();
  });

  it('accepts the suggestion from the keyboard without asking why', async () => {
    await open();
    fireEvent.keyDown(window, { key: 'a' });
    await waitFor(() => expect(calls.decide).toHaveBeenCalledWith(4, 1, { outcome: 'product', productId: 10 }, 't'));
  });

  it('asks why and what to remember when another product is taken, and says what will come of it', async () => {
    calls.decide.mockResolvedValue({ learned: { kind: 'rule', id: 1, status: 'no_effect', message: 'Remembered, but the next match still suggests NSX100.' } });
    await open();
    fireEvent.keyDown(window, { key: '1' });
    expect(calls.decide).not.toHaveBeenCalled();
    expect(screen.getByRole('button', { name: 'Use X200' })).toBeDisabled();
    expect(screen.getByLabelText('Don’t remember')).toBeChecked();
    expect(screen.getByLabelText(/For this consultant/)).toBeDisabled();
    fireEvent.change(screen.getByLabelText('Why?'), { target: { value: 'preference' } });
    fireEvent.click(screen.getByLabelText('Always for Amman Water'));
    fireEvent.click(screen.getByRole('button', { name: 'Use X200' }));
    await waitFor(() => expect(calls.decide).toHaveBeenCalledWith(4, 1, { outcome: 'product', productId: 20, reason: 'preference', learnScope: 'client' }, 't'));
    expect(await screen.findByRole('status')).toHaveTextContent('still suggests NSX100');
  });

  it('teaches a synonym only when the reason is about the match', async () => {
    await open();
    fireEvent.click(screen.getByRole('button', { name: 'Use X200' }));
    fireEvent.change(screen.getByLabelText('Why?'), { target: { value: 'attr_mismatch' } });
    fireEvent.click(screen.getByLabelText('These words always mean this product'));
    fireEvent.change(screen.getByLabelText(/Which words/), { target: { value: 'board breaker' } });
    expect(screen.getByText(/an admin confirms it first/)).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('Why?'), { target: { value: 'price' } });
    expect(screen.queryByLabelText(/Which words/)).not.toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('Why?'), { target: { value: 'attr_mismatch' } });
    fireEvent.click(screen.getByRole('button', { name: 'Use X200' }));
    await waitFor(() => expect(calls.decide).toHaveBeenCalledWith(4, 1, { outcome: 'product', productId: 20, reason: 'attr_mismatch', learnScope: 'alias_global', aliasText: 'board breaker' }, 't'));
  });

  it('accepts only lines that are ready, together', async () => {
    await open();
    expect(screen.getByLabelText('Select line 1.2')).toBeDisabled();
    fireEvent.click(screen.getByLabelText('Select every line that is ready to accept'));
    fireEvent.click(screen.getByRole('button', { name: 'Accept 1 selected' }));
    await waitFor(() => expect(calls.accept).toHaveBeenCalledWith(4, [1], 't'));
  });

  it('confirms a line without a product at once, and asks why when there was one', async () => {
    await open();
    fireEvent.click(row('1.3'));
    fireEvent.click(screen.getByRole('button', { name: 'No suitable product' }));
    await waitFor(() => expect(calls.decide).toHaveBeenCalledWith(4, 3, { outcome: 'not_found', productId: undefined }, 't'));
    calls.decide.mockClear();
    fireEvent.click(row('1.1'));
    await waitFor(() => expect(screen.getByRole('button', { name: 'No suitable product' })).toBeEnabled());
    fireEvent.click(screen.getByRole('button', { name: 'No suitable product' }));
    expect(screen.getByLabelText('Why?')).toBeInTheDocument();
    expect(screen.queryByText('Remember this?')).not.toBeInTheDocument();
    expect(calls.decide).not.toHaveBeenCalled();
  });

  it('keeps the form open and shows the reason when the server refuses', async () => {
    calls.decide.mockRejectedValue(new Error('A synonym needs at least two words'));
    await open();
    fireEvent.click(screen.getByRole('button', { name: 'Use X200' }));
    fireEvent.change(screen.getByLabelText('Why?'), { target: { value: 'other' } });
    fireEvent.click(screen.getByRole('button', { name: 'Use X200' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('at least two words');
    expect(screen.getByLabelText('Why?')).toHaveValue('other');
  });

  it('finds another product with its verdict and any rule against it', async () => {
    calls.search.mockResolvedValue([{ productId: 30, name: 'Z9', mpn: null, score: 50, price: null, currency: 'JOD', supplierName: 'S', lineVerdict: 'UNVERIFIABLE', notConfirmed: ['depth'], ruledOut: true }]);
    await open();
    fireEvent.change(screen.getByLabelText('Search for another product'), { target: { value: 'z9' } });
    fireEvent.click(screen.getByRole('button', { name: 'Search' }));
    expect(await screen.findByText('A rule says not to offer this here.')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Use Z9' }));
    expect(screen.getByLabelText('Why?')).toBeInTheDocument();
  });

  it('saves who the tender is for before it can be matched again', async () => {
    await open();
    fireEvent.change(screen.getByLabelText('Consultant'), { target: { value: 'Dar' } });
    expect(screen.getByRole('button', { name: 'Match again' })).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(calls.setParties).toHaveBeenCalledWith(4, { clientRef: 'Amman Water', consultant: 'Dar' }, 't'));
    expect(triggerMatch).not.toHaveBeenCalled();
  });
});
