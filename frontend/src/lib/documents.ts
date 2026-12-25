/** What keeps a tender's documents a draft, and where to settle it. */
export const BLOCKERS: Record<string, { text: string; path?: string; link?: string }> = {
  details_missing: { text: 'The project name or your company is missing below' },
  no_lines: { text: 'The tender has no items' },
  requirement_in_review: { text: 'Requirements still to be checked', path: 'review', link: 'Check them' },
  undecided: { text: 'Products nobody has confirmed', path: 'products', link: 'Choose products' },
  product_withdrawn: { text: 'Products that are no longer offered', path: 'products', link: 'Choose others' },
  value_untraced: { text: 'Values without a source on file. Import the catalog again, or have an admin confirm them' },
  letter_missing: { text: 'There is no cover letter yet' },
  letter_unapproved: { text: 'The cover letter is not approved' },
  letter_outdated: { text: 'The tender has changed since the cover letter was approved' },
};

export const FILES: Record<string, string> = {
  pack: 'Submittal pack (PDF)', letter: 'Cover letter (Word)', quote: 'Quote (Excel)', matrix_docx: 'Compliance matrix (Word)', matrix_xlsx: 'Compliance matrix (Excel)', trail: 'Source trail (JSON)',
};

/** Hands a downloaded file to the browser under the name the server gave it. */
export function saveFile({ blob, name }: { blob: Blob; name: string }) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  a.click();
  URL.revokeObjectURL(url);
}
