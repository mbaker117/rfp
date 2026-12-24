'use client';

import { useState } from 'react';
import type { LineEdit, ReviewLine } from '@/src/lib/types';

interface Props {
  line: ReviewLine;
  classes: string[];
  busy: boolean;
  onSave: (edit: LineEdit) => void;
  onCancel: () => void;
}

const field = 'w-full border border-slate-300 rounded-md px-2 py-1 text-sm bg-white';

/** Sends only what was changed, so that untouched values keep the document as their source. */
export function LineEditor({ line, classes, busy, onSave, onCancel }: Props) {
  const [description, setDescription] = useState(line.description ?? '');
  const [qty, setQty] = useState(line.qty?.toString() ?? '');
  const [unit, setUnit] = useState(line.qtyUnit ?? '');
  const [className, setClassName] = useState(line.className ?? '');
  const [equal, setEqual] = useState(line.equalAllowed === null ? '' : String(line.equalAllowed));
  const [attributes, setAttributes] = useState(line.attributes.map(a => ({ name: a.name, value: a.value, unit: a.unit ?? '' })));

  const change = (i: number, patch: Partial<(typeof attributes)[number]>) =>
    setAttributes(list => list.map((a, n) => (n === i ? { ...a, ...patch } : a)));

  const submit = () => {
    const edit: LineEdit = {};
    if (description !== (line.description ?? '')) edit.description = description;
    if (qty !== (line.qty?.toString() ?? '')) edit.qty = qty;
    if (unit !== (line.qtyUnit ?? '')) edit.qtyUnit = unit;
    if (className !== (line.className ?? '')) edit.className = className;
    if (equal !== '' && equal !== String(line.equalAllowed)) edit.equalAllowed = equal === 'true';
    const changed = attributes.filter((a, i) => {
      const before = line.attributes[i];
      return a.name.trim() && (!before || a.value !== before.value || a.unit !== (before.unit ?? ''));
    });
    if (changed.length) {
      edit.attributes = Object.fromEntries(changed.map(a => [a.name.trim(), { value: a.value, unit: a.unit || undefined }]));
    }
    onSave(edit);
  };

  return (
    <form
      className="space-y-3 text-sm"
      onSubmit={e => { e.preventDefault(); submit(); }}
      onKeyDown={e => { if (e.key === 'Escape') onCancel(); }}
    >
      <label className="block">Description
        <textarea autoFocus dir="auto" rows={3} value={description} onChange={e => setDescription(e.target.value)} className={field} />
      </label>
      <div className="grid grid-cols-2 gap-2">
        <label>Quantity<input inputMode="decimal" value={qty} onChange={e => setQty(e.target.value)} className={field} /></label>
        <label>Unit<input dir="auto" value={unit} onChange={e => setUnit(e.target.value)} className={field} /></label>
      </div>
      <label className="block">Class
        <select value={className} onChange={e => setClassName(e.target.value)} className={field}>
          <option value="">No class</option>
          {classes.map(c => <option key={c} value={c}>{c}</option>)}
        </select>
      </label>
      {line.brands.length > 0 && (
        <label className="block">Substitute for {line.brands.join(', ')}
          <select value={equal} onChange={e => setEqual(e.target.value)} className={field}>
            {line.equalAllowed === null && <option value="">Not decided</option>}
            <option value="true">Allowed</option>
            <option value="false">Not allowed</option>
          </select>
        </label>
      )}
      <fieldset className="space-y-1">
        <legend>Properties <span className="text-xs text-slate-400">(empty a value to remove it)</span></legend>
        {attributes.map((a, i) => (
          <div key={i} className="grid grid-cols-[1fr_1fr_4rem] gap-1">
            <input aria-label="Property name" value={a.name} readOnly={i < line.attributes.length} onChange={e => change(i, { name: e.target.value })} className={`${field} read-only:bg-slate-50 read-only:text-slate-500`} />
            <input aria-label={`Value of ${a.name || 'the new property'}`} dir="auto" value={a.value} onChange={e => change(i, { value: e.target.value })} className={field} />
            <input aria-label={`Unit of ${a.name || 'the new property'}`} value={a.unit} onChange={e => change(i, { unit: e.target.value })} className={field} />
          </div>
        ))}
        <button type="button" onClick={() => setAttributes(list => [...list, { name: '', value: '', unit: '' }])} className="text-indigo-700 hover:underline">Add a property</button>
      </fieldset>
      <div className="flex gap-2">
        <button type="submit" disabled={busy} className="bg-indigo-600 text-white px-3 py-1.5 rounded-md disabled:opacity-40">Save as checked</button>
        <button type="button" onClick={onCancel} className="px-3 py-1.5 text-slate-600">Cancel</button>
      </div>
    </form>
  );
}
