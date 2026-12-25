import React from 'react';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import '@testing-library/jest-dom';
import { ProposalDetail } from '@/src/components/ProposalDetail';
import { ProposalPanel } from '@/src/components/ProposalPanel';
import { api } from '@/src/lib/api';
import type { Proposal } from '@/src/lib/types';

jest.mock('@/src/lib/api');

const proposal: Proposal = {
  id: 7, variant: 'PERFECT', status: 'READY', acceptanceRate: null, matchScore: 100, isComplete: true,
  lines: [{ lineId: 1, description: 'board breaker', qty: 1, matchScore: 100, selectedProduct: { id: 2, name: 'NSX100', mpn: null, price: null, currency: 'JOD', supplierName: 'S', description: null, manualLink: null },
    acceptanceProbability: null, llmReasoning: null, isOverridden: false,
    alternatives: [{ productId: 20, name: 'X200', mpn: null, score: 100, price: null, currency: 'JOD', description: null, manualLink: null, supplierName: 'S' }] }],
};

it('says that there is no estimate instead of showing 0%', () => {
  render(<ProposalPanel proposals={[proposal]} onSelect={() => {}} />);
  expect(screen.getByText('No estimate')).toBeInTheDocument();
  expect(screen.queryByText('0%')).not.toBeInTheDocument();
});

it('shows a real zero as a zero', () => {
  render(<ProposalPanel proposals={[{ ...proposal, acceptanceRate: 0 }]} onSelect={() => {}} />);
  expect(screen.getByText('0%')).toBeInTheDocument();
});

it('asks why when a product is changed inside a proposal', async () => {
  const override = jest.fn().mockResolvedValue({ status: 'ok', learned: { kind: 'rule', id: 1, status: 'applied', message: 'The next match will suggest X200.' } });
  (api as unknown as { proposals: { override: typeof override } }).proposals = { override };
  render(<ProposalDetail rfpId={4} proposal={proposal} token="t" clientRef="Amman Water" onProposalChange={() => {}} />);
  expect(screen.queryByText('computing…')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: 'Change' }));
  fireEvent.click(screen.getByText('X200'));
  expect(override).not.toHaveBeenCalled();
  fireEvent.change(screen.getByLabelText('Why?'), { target: { value: 'preference' } });
  fireEvent.click(screen.getByLabelText('Always for Amman Water'));
  fireEvent.click(screen.getByRole('button', { name: 'Use X200' }));
  await waitFor(() => expect(override).toHaveBeenCalledWith(4, 7, 1, 20, 't', { reason: 'preference', learnScope: 'client' }));
  expect(await screen.findByRole('status')).toHaveTextContent('will suggest X200');
});
