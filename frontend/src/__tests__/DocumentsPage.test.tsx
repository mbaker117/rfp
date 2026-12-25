import React from 'react';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import '@testing-library/jest-dom';
import DocumentsPage from '@/src/app/rfp/[id]/documents/page';
import TemplatesPage from '@/src/app/admin/document-templates/page';
import { useAuth } from '@/src/hooks/useAuth';
import { api } from '@/src/lib/api';
import { saveFile } from '@/src/lib/documents';
import type { DocumentTemplates, TenderDocuments } from '@/src/lib/types';

jest.mock('@/src/lib/api');
jest.mock('@/src/hooks/useAuth');
jest.mock('next/navigation', () => ({ useParams: () => ({ id: '4' }) }));
jest.mock('@/src/lib/documents', () => ({ ...jest.requireActual('@/src/lib/documents'), saveFile: jest.fn() }));

const docs: TenderDocuments = {
  setup: { projectName: 'Hospital', projectRef: null, bidder: 'Acme', signatory: null, language: 'en', digits: 'latin', catalogPages: false },
  letter: { body: 'We submit our offer.', source: 'model', approved: false, current: true },
  blockers: [{ code: 'undecided', lines: ['1.1', '1.2'] }, { code: 'letter_unapproved', lines: [] }],
  lineCount: 3, upToDate: false,
  products: [
    { productId: 9, lines: ['1.1'], name: 'Breaker', mpn: 'NSX100', sheets: [], own: false },
    { productId: 8, lines: ['1.2', '1.3'], name: 'Pump', mpn: 'P-1', sheets: [{ documentId: 1, file: 'pump.pdf', from: 2, to: 4, kind: 'datasheet' }], own: true },
  ],
  revisions: [{ id: 5, revision: 1, draft: true, createdAt: '2027-01-05T10:00:00Z', files: ['letter', 'pack'] }],
};
const calls = { get: jest.fn(), saveSetup: jest.fn(), draftLetter: jest.fn(), saveLetter: jest.fn(), attachSheet: jest.fn(), attachSheets: jest.fn(), detachSheet: jest.fn(), prepare: jest.fn(), file: jest.fn() };
const templates = { list: jest.fn(), upload: jest.fn(), remove: jest.fn(), sample: jest.fn() };
const pdf = new File(['x'], 'NSX100.pdf', { type: 'application/pdf' });

const open = async (over: Partial<TenderDocuments> = {}) => {
  calls.get.mockResolvedValue({ ...docs, ...over });
  render(<DocumentsPage />);
  await screen.findByRole('heading', { name: 'Details' });
};
const button = (name: string | RegExp) => screen.getByRole('button', { name });

beforeEach(() => {
  Object.values(calls).forEach(fn => fn.mockReset().mockResolvedValue(docs));
  Object.values(templates).forEach(fn => fn.mockReset());
  Object.assign(api as unknown as Record<string, unknown>, { documents: calls, templates });
  (useAuth as jest.Mock).mockReturnValue({ token: 't', role: 'USER' });
  (saveFile as jest.Mock).mockReset();
});

describe('DocumentsPage', () => {
  it('says what keeps it a draft and where to settle it', async () => {
    await open();
    expect(screen.getByRole('heading', { name: 'Not ready to submit yet' })).toBeInTheDocument();
    expect(screen.getByText('Products nobody has confirmed: items 1.1, 1.2')).toBeInTheDocument();
    expect(screen.getAllByRole('link', { name: 'Choose products' })[0]).toHaveAttribute('href', '/rfp/4/products');
    fireEvent.click(button('Prepare a draft'));
    await waitFor(() => expect(calls.prepare).toHaveBeenCalledWith(4, 't'));
  });

  it('prepares nothing new while nothing has changed', async () => {
    await open({ blockers: [], upToDate: true });
    expect(screen.getByText('Ready to submit')).toBeInTheDocument();
    expect(button('Prepare the documents')).toBeDisabled();
    expect(screen.getByText('Revision 1 is up to date.')).toBeInTheDocument();
  });

  it('does not prepare or approve over details that are not saved', async () => {
    await open();
    fireEvent.change(screen.getByLabelText('Project name'), { target: { value: 'Hospital 2' } });
    expect(button('Prepare a draft')).toBeDisabled();
    expect(screen.getByText('Save the details first.')).toBeInTheDocument();
    expect(button('Approve')).toBeDisabled();
    fireEvent.click(button('Save details'));
    await waitFor(() => expect(calls.saveSetup).toHaveBeenCalledWith(4, { ...docs.setup, projectName: 'Hospital 2' }, 't'));
  });

  it('approves the words on the screen, and asks before a draft replaces them', async () => {
    await open();
    expect(screen.getByText('Drafted by the language model. Not approved yet.')).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('Cover letter text'), { target: { value: 'Our own words.' } });
    fireEvent.click(button('Draft again'));
    expect(calls.draftLetter).not.toHaveBeenCalled();
    fireEvent.click(button('Keep it'));
    fireEvent.click(button('Approve'));
    await waitFor(() => expect(calls.saveLetter).toHaveBeenCalledWith(4, 'Our own words.', true, 't'));
  });

  it('keeps the text when saving it fails', async () => {
    await open();
    calls.saveLetter.mockRejectedValue(new Error('no'));
    fireEvent.change(screen.getByLabelText('Cover letter text'), { target: { value: 'Our own words.' } });
    fireEvent.click(button('Save'));
    expect(await screen.findByRole('alert')).toHaveTextContent('no');
    expect(screen.getByLabelText('Cover letter text')).toHaveValue('Our own words.');
  });

  it('attaches a data sheet with its pages, and only an admin may share it', async () => {
    await open();
    expect(screen.getByText('1 of 2 products have none. The gap report lists them.')).toBeInTheDocument();
    fireEvent.click(button('Add the data sheet of Breaker'));
    const form = screen.getByRole('form', { name: 'Data sheet of Breaker' });
    expect(within(form).queryByLabelText('For every tender')).not.toBeInTheDocument();
    fireEvent.change(within(form).getByLabelText('PDF file'), { target: { files: [pdf] } });
    fireEvent.change(within(form).getByLabelText('Pages (empty for all)'), { target: { value: '2-3' } });
    fireEvent.click(within(form).getByRole('button', { name: 'Upload' }));
    await waitFor(() => expect(calls.attachSheet).toHaveBeenCalledWith(4, 9, pdf, '2-3', false, 't'));
    fireEvent.click(button('Remove the data sheet of Pump'));
    await waitFor(() => expect(calls.detachSheet).toHaveBeenCalledWith(4, 8, 't'));
  });

  it('tells which of several files found no product', async () => {
    await open();
    calls.attachSheets.mockResolvedValue({ attached: { 'NSX100.pdf': 'Breaker' }, problems: { 'x.pdf': 'No offered product has a part number like this file’s name' } });
    fireEvent.change(screen.getByLabelText('Upload several files'), { target: { files: [pdf] } });
    expect(await screen.findByText('1 attached.')).toBeInTheDocument();
    expect(screen.getByText(/No offered product/)).toHaveTextContent('x.pdf');
  });

  it('downloads a file of a revision under the name the server gave it', async () => {
    await open();
    const file = { blob: new Blob(['x']), name: 'submittal-pack-tender-4-rev-1-DRAFT.pdf' };
    calls.file.mockResolvedValue(file);
    fireEvent.click(button('Download Submittal pack (PDF), revision 1'));
    await waitFor(() => expect(saveFile).toHaveBeenCalledWith(file));
    expect(calls.file).toHaveBeenCalledWith(4, 1, 'pack', 't');
  });
});

describe('TemplatesPage', () => {
  const data: DocumentTemplates = {
    templates: [{ id: 3, kind: 'letter', language: 'en', name: 'ours.docx', createdAt: '' }],
    contracts: [{ kind: 'letter', format: 'docx', once: ['draft', 'letter', 'client'], perRow: [], required: ['draft', 'letter'] }],
  };

  it('shows what is in use, says why an upload was refused, and goes back to the built-in layout', async () => {
    templates.list.mockResolvedValue(data);
    templates.upload.mockRejectedValue(new Error('Missing placeholders: {{draft}}.'));
    templates.remove.mockResolvedValue({ ...data, templates: [] });
    render(<TemplatesPage />);
    expect(await screen.findByText('ours.docx')).toBeInTheDocument();
    expect(screen.getAllByText('Built-in layout')).toHaveLength(1);
    fireEvent.change(screen.getByLabelText('Upload: Cover letter, Arabic'), { target: { files: [new File(['x'], 'a.docx')] } });
    expect(await screen.findByRole('alert')).toHaveTextContent('Missing placeholders: {{draft}}.');
    fireEvent.click(button('Use the built-in layout: Cover letter, English'));
    await waitFor(() => expect(screen.getAllByText('Built-in layout')).toHaveLength(2));
    expect(templates.remove).toHaveBeenCalledWith(3, 't');
  });
});
