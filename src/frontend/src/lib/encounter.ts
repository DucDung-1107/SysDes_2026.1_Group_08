import type {ActionSpec, DataRecord} from './schema';
import {rows} from './contracts.ts';
import {ApiError} from './api.ts';

function storedList(value:unknown):unknown[] {
  if (Array.isArray(value)) return value;
  return typeof value === 'string' && value !== '' ? value.split(',') : [];
}

/** Preserve all stored references; catalog names enrich matching IDs only. */
export function medicationProfileRecord(encounter:DataRecord, profile?:DataRecord):DataRecord {
  if (profile && profile.patientId !== encounter.patientId) throw new ApiError(403,'CONTEXT_MISMATCH');
  const catalog = new Map(rows(profile?.currentMedications).map(item => [item.id,item]));
  return {
    ...encounter, encounterId:encounter.id, version:profile?.version ?? null,
    allergyStatus:profile?.allergyStatus ?? 'UNKNOWN',
    allergyCodes:storedList(profile?.allergyCodes), conditionCodes:storedList(profile?.conditionCodes),
    currentMedicationIds:storedList(profile?.currentMedicationIds).map(id => {
      const item = catalog.get(id);
      return {medicationId:id, medicationName:item?.name, medicationCode:item?.code};
    }),
  };
}

export function medicationProfileAction(original:ActionSpec):ActionSpec {
  return {
    ...original, scope:'record',
    fields:(original.fields ?? []).filter(field => field.name !== 'encounterId').map(field =>
      field.name === 'currentMedicationIds' ? {
        ...field, label:'Thuốc đang dùng', help:undefined, type:'array', fields:[{name:'medicationId', label:'Thuốc', type:'uuid', required:true,
          lookup:{path:'/medications', valueKey:'id', labelKey:'name'}}],
      } : field),
    body:(values,record) => {
      const flattened = {...values, currentMedicationIds:[...new Set(rows(values.currentMedicationIds).map(item => item.medicationId))]};
      return original.body ? original.body(flattened,record) : flattened;
    },
  };
}

export function unresolvedMedications(profile:DataRecord):boolean {
  const known = new Set(rows(profile.currentMedications).map(item => item.id));
  return storedList(profile.currentMedicationIds).some(id => !known.has(id));
}
