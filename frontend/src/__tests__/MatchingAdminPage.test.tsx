import React from 'react';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import '@testing-library/jest-dom';
import MatchingAdminPage from '@/src/app/admin/matching/page';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';

jest.mock('@/src/lib/api');
jest.mock('@/src/hooks/useAuth');

const quality = { judged: 0, autoSuggested: 0, autoOverturned: 0, falseConfidentRate: null as number | null, target: 0.02, currentThreshold: 0.75, corrections: 0, correctionsByReason: {},
  calibration: { buckets: [{ from: 0.9, to: 1, judged: 10, correct: 9 }], threshold: 0.95 as number | null, above: 9, wrongAbove: 0, enough: false } };
const calls = { aliases: jest.fn(), setAlias: jest.fn(), rules: jest.fn(), createRule: jest.fn(), setRule: jest.fn(), shareRule: jest.fn(), quality: jest.fn() };

describe('MatchingAdminPage', () => {
  beforeEach(() => {
    Object.values(calls).forEach(fn => fn.mockReset().mockResolvedValue({}));
    calls.aliases.mockResolvedValue([{ id: 1, alias: 'usual board breaker', status: 'conflict', productId: 9, productName: 'X200', mpn: 'X-2', classId: null, className: null, requestedBy: 3 }]);
    calls.rules.mockResolvedValue([{ id: 5, scope: 'client', scopeRef: 'Amman Water', type: 'exclude', note: null, priority: 100, active: true, version: 1, source: 'correction', userId: 3, updatedAt: '',
      predicate: { when: { field: 'text', op: 'contains', value: 'door mounted' }, product: { field: 'brand', op: 'in', value: ['ABB', 'Eaton'] } } }]);
    calls.quality.mockResolvedValue(quality);
    (api as unknown as { matching: typeof calls }).matching = calls;
    (useAuth as jest.Mock).mockReturnValue({ token: 't' });
  });

  it('settles a synonym with two meanings, and says a rule in words', async () => {
    render(<MatchingAdminPage />);
    expect(await screen.findByText('Means two things')).toBeInTheDocument();
    expect(screen.getByText(/brand is one of ABB, Eaton/)).toBeInTheDocument();
    expect(screen.getByText('when the line’s text contains door mounted')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Use this meaning' }));
    await waitFor(() => expect(calls.setAlias).toHaveBeenCalledWith(1, 'active', 't'));
    await waitFor(() => expect(screen.getByRole('button', { name: 'Apply to everybody' })).toBeEnabled());
    fireEvent.click(screen.getByRole('button', { name: 'Apply to everybody' }));
    await waitFor(() => expect(calls.shareRule).toHaveBeenCalledWith(5, 't'));
  });

  it('writes a rule, and keeps the form when the server refuses it', async () => {
    calls.createRule.mockRejectedValueOnce(new Error('Say which products this rule is about'));
    render(<MatchingAdminPage />);
    await screen.findByText('Means two things');
    fireEvent.change(screen.getByLabelText('is one of'), { target: { value: 'ABB, Eaton' } });
    fireEvent.change(screen.getByLabelText('Applies to'), { target: { value: 'client' } });
    fireEvent.change(screen.getByLabelText('Which one'), { target: { value: 'X' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add rule' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Say which products');
    expect(screen.getByLabelText('is one of')).toHaveValue('ABB, Eaton');
    expect(calls.createRule).toHaveBeenCalledWith({ type: 'exclude', scope: 'client', scopeRef: 'X', note: null, predicate: { product: { field: 'brand', op: 'in', value: ['ABB', 'Eaton'] } } }, 't');
  });

  it('does not call an unmeasured rate a good one', async () => {
    const { unmount } = render(<MatchingAdminPage />);
    expect(await screen.findByText(/nothing to measure/)).toBeInTheDocument();
    unmount();
    calls.quality.mockResolvedValue({ ...quality, judged: 10, autoSuggested: 10, autoOverturned: 1, falseConfidentRate: 0.1 });
    render(<MatchingAdminPage />);
    expect(await screen.findByText('10.0%')).toBeInTheDocument();
    expect(screen.getByText(/too few decisions/)).toBeInTheDocument();
  });
});
