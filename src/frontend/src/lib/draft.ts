import type {ActionSpec, DataRecord} from './schema.ts';
import {safeSafetyReview} from './contracts.ts';

export const draftLifetimeMs = 5 * 60 * 1000;
export type MutationIntent = {
  key:string; fingerprint:string; path:string; method:string; body:string|undefined;
  createdAt:number; uncertain:boolean;
};
export type ActiveDraft = {
  dirty:boolean;
  action:ActionSpec; record:DataRecord; values:DataRecord; route:string;
  intent:MutationIntent|null;
  outcome?:{uncertain:boolean};
  refreshRecord?:() => Promise<DataRecord>;
  latest?:DataRecord;
};
export type Quarantine = {actor:string; facility:string; expiresAt:number; draft:ActiveDraft};

export function safeDraftIntent(fields:NonNullable<ActionSpec['fields']>, intent:MutationIntent|null):MutationIntent|null {
  function containsSecret(items:typeof fields):boolean {
    return items.some(field => field.type === 'password' || field.type === 'file'
      || field.fields !== undefined && containsSecret(field.fields));
  }
  return containsSecret(fields) ? null : intent;
}

// Deliberately keep this in memory. Passwords and File objects never enter quarantine.
export function safeDraftValues(fields:NonNullable<ActionSpec['fields']>, values:DataRecord):DataRecord {
  const safe=Object.fromEntries(fields.filter(field => field.type !== 'password' && field.type !== 'file')
    .map(field => {
      const value = values[field.name];
      return [field.name, field.type === 'prescription-safety' ? safeSafetyReview(value) : field.type === 'array'
        ? (Array.isArray(value) ? value : []).map(row => safeDraftValues(field.fields ?? [], row as DataRecord))
        : value];
    }));
  // Keep only the selected, already-authorized label alongside its ID, within this scoped in-memory draft.
  for (const field of fields) {
    const name=field.name.replace(/Id$/,'Name');
    if (field.lookup && field.name.endsWith('Id') && safe[field.name] && typeof values[name]==='string') safe[name]=values[name];
  }
  return safe;
}

export function restorable(quarantine:Quarantine|null, actor:string, facility:string, now = Date.now()):boolean {
  return Boolean(quarantine && quarantine.actor === actor && quarantine.facility === facility
    && now < quarantine.expiresAt);
}
