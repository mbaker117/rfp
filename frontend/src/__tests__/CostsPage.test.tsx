import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import CostsPage from '@/src/app/admin/costs/page';
import { api } from '@/src/lib/api';

jest.mock('@/src/hooks/useAuth', () => ({ useAuth: () => ({ token: 't' }) }));
jest.mock('@/src/lib/api', () => ({ api: { llmCost: jest.fn() } }));
const load = api.llmCost as jest.Mock;
const none = { runs: 0, averageUsd: null, medianUsd: null, highestUsd: null, perItemUsd: null, overBudget: 0, top: [] };

test('shows what tasks, tenders and lines cost, and warns about calls without a price', async () => {
  load.mockResolvedValue({
    days: 30, usd: 4.2, unpriced: 2,
    tasks: [{ task: 'parse_tender_lines', model: 'm1', calls: 9, failed: 1, unpriced: 0, inputTokens: 1000, outputTokens: 10, cachedShare: 0.62, usd: 4.2 }, { task: 'new_task', model: 'm2', calls: 2, failed: 0, unpriced: 2, inputTokens: 5, outputTokens: 5, cachedShare: 0, usd: 0 }],
    tenders: { runs: 1, averageUsd: 3, medianUsd: 3, highestUsd: 3, perItemUsd: 0.00375, overBudget: 1, top: [{ id: 1, name: 'boq.xlsx', items: 800, usd: 3, perItem: 0.00375, budgetUsd: 3, unpriced: 0 }] },
    imports: none,
  });
  render(<CostsPage />);
  expect(await screen.findByText('Reading tenders')).toBeInTheDocument();
  expect(screen.getByText('62%')).toBeInTheDocument();
  expect(screen.getByText('No price')).toBeInTheDocument();
  expect(screen.getByText(/2 calls ran on a model without a price/)).toBeInTheDocument();
  expect(screen.getByText(/\$0.0037 per line|\$0.0038 per line/)).toBeInTheDocument();
  expect(screen.getByText('1 reached the budget and stopped early.')).toBeInTheDocument();
  expect(screen.getByText('No catalog import used a model in this period.')).toBeInTheDocument();
});

test('asks again for another period', async () => {
  load.mockResolvedValue({ days: 7, usd: 0, unpriced: 0, tasks: [], tenders: none, imports: none });
  render(<CostsPage />);
  fireEvent.change(await screen.findByLabelText('Period'), { target: { value: '7' } });
  await waitFor(() => expect(load).toHaveBeenLastCalledWith(7, 't'));
});
