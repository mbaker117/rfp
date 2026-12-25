import type { AttributeVerdict, MatchResultItem, MatchRule, Route } from './types';

const REASONS: Record<string, string> = {
  brand_not_carried: 'The required make is not carried',
  no_compliant_product: 'Nothing meets the requirements',
  no_product_in_class: 'No products of this kind',
  ruled_out: 'A rule rules out every product',
  class_uncertain: 'Kind of product unclear',
  nothing_to_check: 'No requirements to check',
  named_product_deviates: 'The named product differs',
  named_product_unconfirmed: 'The catalog does not confirm everything about the named product',
  no_confident_choice: 'No clear best product',
};

const CAUSES: Record<string, string> = {
  product_missing_attr: 'not in the catalog',
  no_attribute_def: 'not a known property of this product type',
  value_not_comparable: 'the catalog value cannot be compared',
  below_requirement: 'lower than required',
  above_limit: 'higher than allowed',
  wrong_value: 'different from what is required',
};

export function reasonText(item: MatchResultItem): string | null {
  if (item.reason === 'requirements_set_aside') return `Does not confirm: ${(item.relaxations ?? []).join(', ')}`;
  return item.reason ? REASONS[item.reason] ?? item.reason.replaceAll('_', ' ') : null;
}

export const causeText = (v: AttributeVerdict) => (v.cause ? CAUSES[v.cause] ?? v.cause.replaceAll('_', ' ') : null);

export const ROUTES: Record<Route, string> = {
  auto_suggested: 'Ready to accept',
  needs_review: 'Needs your choice',
  not_found: 'No product found',
};

export const DECISION_REASONS: [string, string][] = [
  ['attr_mismatch', 'The suggested product does not meet the requirement'],
  ['wrong_class', 'It is the wrong kind of product'],
  ['preference', 'We prefer another product'],
  ['consultant_req', 'The consultant asks for it'],
  ['availability', 'Availability'],
  ['price', 'Price'],
  ['other', 'Something else'],
];

/** These say nothing about what the words of the line mean, so no synonym can be learned from them. */
export const NOT_ABOUT_THE_MATCH = ['price', 'availability'];

export const RULE_TYPES: Record<MatchRule['type'], string> = {
  exclude: 'Never offer',
  require: 'Only offer',
  prefer: 'Prefer',
  accessory_bundle: 'Always add an accessory',
  equal_forbidden: 'No substitutes',
  equal_allowed: 'Substitutes allowed',
};

const OPS: Record<string, string> = { eq: 'is', in: 'is one of', gte: 'is at least', lte: 'is at most', contains: 'contains' };

/** A rule's condition in words, so that nobody has to read JSON to know what a rule does. */
export function conditionText(node: unknown): string {
  if (!node || typeof node !== 'object') return '';
  const c = node as Record<string, unknown>;
  if (Array.isArray(c.all)) return c.all.map(conditionText).join(' and ');
  if (Array.isArray(c.any)) return `(${c.any.map(conditionText).join(' or ')})`;
  if (c.not) return `not (${conditionText(c.not)})`;
  const value = Array.isArray(c.value) ? c.value.join(', ') : String(c.value);
  return `${String(c.field).replaceAll('_', ' ')} ${OPS[String(c.op)] ?? c.op} ${value}`;
}
