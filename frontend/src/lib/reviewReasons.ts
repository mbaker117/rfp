import type { ReviewLine } from './types';

/** What each `review_reasons` code of the Line Contract asks the reviewer to look at. */
const LABELS: Record<string, string> = {
  low_confidence: 'Uncertain reading',
  reverification_disagreed: 'Two readings differ',
  no_source_span: 'A value was not found in the row',
  qty_missing: 'No quantity',
  qty_mismatch_column: 'Quantity unclear',
  qty_shared: 'Quantity shared with other rows',
  unit_unparseable: 'Unknown unit',
  unit_mismatch: 'Unit does not fit',
  value_not_in_span: 'A value differs from the text',
  value_ambiguous: 'A value can be read two ways',
  value_implausible: 'A value is out of range',
  attribute_unmapped: 'A value has no matching property',
  figure_unread: 'A number in the row was not used',
  composite_unsplit: 'Several products in one line',
  inherit_unresolved: 'Refers to an item that was not found',
  equal_allowed_ambiguous: 'Is a substitute allowed?',
  garbled_text: 'Unreadable text',
  hidden_row: 'Hidden row',
  read_from_image: 'Read from a scan',
  row_unaccounted: 'Not interpreted',
  row_claimed_twice: 'One row, several lines',
  skip_overruled: 'May not be an item',
  injection_attempt_detected: 'Text aimed at automated readers',
};

export const reasonLabel = (code: string): string => LABELS[code] ?? code.replaceAll('_', ' ');

export function sourceLabel(source: ReviewLine['source']): string {
  if (source?.page) return `, page ${source.page}`;
  if (source?.sheet) return `, ${source.sheet} ${source.cell}`;
  if (source?.row != null) return `, table row ${source.row + 1}`;
  return '';
}
