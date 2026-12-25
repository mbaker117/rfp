import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import CatalogEditions from '@/src/components/CatalogEditions';
import { api } from '@/src/lib/api';

jest.mock('@/src/lib/api', () => ({ api: { catalogRefresh: { overview: jest.fn(), accept: jest.fn(), keepMissing: jest.fn(), discard: jest.fn(), current: jest.fn(), every: jest.fn() } } }));
const calls = api.catalogRefresh as jest.Mocked<typeof api.catalogRefresh>;

const edition = { id: 5, supplier: 'Acme', file: '2027.pdf', uploadedAt: '2026-12-20T10:00:00Z', complete: true, new: 1, changed: 2, prices: 40, missing: 3, conflicts: 1 };
const supplier = { supplierId: 9, supplier: 'Acme', checkedAt: '2026-08-01T10:00:00Z', refreshDays: 30, due: true, old: true };
const onChanged = jest.fn();
const show = () => render(<CatalogEditions token="t" version={0} onChanged={onChanged} />);

beforeEach(() => {
  jest.clearAllMocks();
  calls.overview.mockResolvedValue({ editions: [edition], suppliers: [supplier] });
});

test('says what the new edition would change and that none of it is live', async () => {
  show();
  const box = await screen.findByRole('region', { name: 'New edition from Acme' });
  expect(box).toHaveTextContent('1 new product, 2 changed values, 40 changed prices, 3 products no longer listed, 1 conflict with a checked value. None of this is in the live catalog yet.');
  expect(within(box).getByRole('button', { name: 'Accept all but the conflicts' })).toBeEnabled();
});

test('accepts only the prices and reports what is left', async () => {
  calls.accept.mockResolvedValue({ applied: 40, left: 0 });
  show();
  fireEvent.click(await screen.findByRole('button', { name: 'Accept prices only' }));
  expect(await screen.findByRole('status')).toHaveTextContent('40 differences applied.');
  expect(calls.accept).toHaveBeenCalledWith(5, 'PRICES', 't');
  expect(onChanged).toHaveBeenCalled();
});

test('asks once more before discarding an edition', async () => {
  show();
  fireEvent.click(await screen.findByRole('button', { name: 'Discard: wrong file' }));
  expect(calls.discard).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'Yes, discard this edition' }));
  await waitFor(() => expect(calls.discard).toHaveBeenCalledWith(5, 't'));
});

test('a partly read file says so, and one kind of difference needs no second button', async () => {
  calls.overview.mockResolvedValue({ editions: [{ ...edition, complete: false, new: 0, changed: 0, missing: 0, conflicts: 0 }], suppliers: [] });
  show();
  expect(await screen.findByText(/Only part of this file could be read/)).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Accept all' })).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: 'Accept prices only' })).toBeNull();
});

test('a supplier can be confirmed as current, and a refusal is shown', async () => {
  calls.current.mockRejectedValue(new Error('Differences from a newer edition are waiting; decide those first'));
  show();
  fireEvent.click(await screen.findByText('1 catalog due for a check'));
  expect(screen.getByText("Mentioned in clients' documents")).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: 'Still current' }));
  expect(await screen.findByRole('alert')).toHaveTextContent('decide those first');
});
