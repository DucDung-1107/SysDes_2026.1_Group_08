import {describe,it} from 'node:test';
import assert from 'node:assert/strict';
import {medicationProfileAction,medicationProfileRecord,unresolvedMedications} from '../src/lib/encounter.ts';
import {fieldDefaults,serializeFields,validateFields,rebaseDraft,mutationIntent} from '../src/lib/contracts.ts';
import {safeDraftValues,safeDraftIntent} from '../src/lib/draft.ts';
import type {FieldSpec,ActionSpec} from '../src/lib/schema.ts';
import {clinicalModules} from '../src/modules/clinical.ts';

const patientId = '00000000-0000-0000-0000-000000000001';
const medicationId = '00000000-0000-0000-0000-000000000002';
const foreignId = '00000000-0000-0000-0000-000000000003';
const encounter = {id:'00000000-0000-0000-0000-000000000004',patientId,version:9};
const original = clinicalModules.find(module => module.id === 'medication-profile')!.actions![0];

describe('prescription safety review and retained intent',() => {
  const fields:FieldSpec[] = [{name:'safetyReview',label:'Safety',type:'prescription-safety',required:true},
    {name:'pharmacistId',label:'Pharmacist'},{name:'overrideReason',label:'Reason'},
    {name:'version',label:'Version',type:'number'}];
  const review = {revision:'a'.repeat(64),acknowledgedWarnings:['ALLERGY:ING1']};

  it('rejects empty/malformed review and accepts explicitly reviewed zero-warning results',() => {
    for (const value of [{},'',{revision:'not-a-revision',acknowledgedWarnings:[]},
      {...review,acknowledgedWarnings:['same','same']},{...review,acknowledgedWarnings:[null]}]) {
      assert.ok(validateFields(fields,{safetyReview:value}).safetyReview);
    }
    assert.equal(validateFields(fields,{safetyReview:{...review,acknowledgedWarnings:[]}}).safetyReview,undefined);
    assert.deepEqual(fieldDefaults(fields,{safetyReview:review}).safetyReview,{revision:'',acknowledgedWarnings:[]});
  });

  it('clears safety acknowledgement on explicit rebase while retaining pharmacist and reason edits',() => {
    const baseline = {pharmacistId:'old',overrideReason:'',version:0};
    const values = {...baseline,pharmacistId:'selected',overrideReason:'Reviewed reason',safetyReview:review};
    const rebased = rebaseDraft(fields,baseline,values,{...baseline,version:1});
    assert.deepEqual(rebased,{pharmacistId:'selected',overrideReason:'Reviewed reason',version:1,
      safetyReview:{revision:'',acknowledgedWarnings:[]}});
  });

  it('retains the exact uncertain issue body/key and strips unrelated nested data from the RAM draft',() => {
    const values = {pharmacistId:'selected',overrideReason:'Reason',version:0,
      safetyReview:{...review,unrelatedCondition:'PRIVATE'}};
    const saved = safeDraftValues(fields,values);
    assert.deepEqual(saved.safetyReview,review);
    const body = JSON.stringify(serializeFields(fields,saved));
    const intent = {key:'original-issue-key',fingerprint:mutationIntent('POST','/issue',body),
      method:'POST',path:'/issue',body,createdAt:1,uncertain:true};
    assert.equal(safeDraftIntent(fields as NonNullable<ActionSpec['fields']>,intent),intent);
    assert.equal(JSON.stringify(serializeFields(fields,safeDraftValues(fields,saved))),body);
  });
});

describe('encounter medication profile contract',() => {
  it('uses profile version and retains every unresolved original reference without borrowing labels',() => {
    const profile = {patientId,version:0,allergyStatus:'RECORDED',allergyCodes:'ING1,ING2',conditionCodes:'COND1',
      currentMedicationIds:`${medicationId},${foreignId},invalid-legacy-token`,
      currentMedications:[{id:medicationId,name:'Disabled known medicine',code:'MED1',enabled:false}]};
    const record = medicationProfileRecord(encounter,profile);
    assert.equal(record.version,0);
    assert.deepEqual(record.allergyCodes,['ING1','ING2']);
    assert.deepEqual(record.currentMedicationIds,[
      {medicationId,medicationName:'Disabled known medicine',medicationCode:'MED1'},
      {medicationId:foreignId,medicationName:undefined,medicationCode:undefined},
      {medicationId:'invalid-legacy-token',medicationName:undefined,medicationCode:undefined},
    ]);
    assert.equal(unresolvedMedications(profile),true);
    const action = medicationProfileAction(original);
    const values = fieldDefaults(action.fields!,record);
    assert.ok(validateFields(action.fields!,values).currentMedicationIds);
  });

  it('serializes named array choices to a UUID set and retains unknown valid IDs for server validation',() => {
    const action = medicationProfileAction(original);
    const record = medicationProfileRecord(encounter,{patientId,version:2,allergyStatus:'KNOWN_NONE',
      allergyCodes:'',conditionCodes:'COND1',currentMedicationIds:`${medicationId},${foreignId}`,currentMedications:[]});
    const values = serializeFields(action.fields!,fieldDefaults(action.fields!,record));
    assert.deepEqual(action.body!(values,record),{allergyStatus:'KNOWN_NONE',allergyCodes:[],conditionCodes:['COND1'],
      currentMedicationIds:[medicationId,foreignId],version:2});
    assert.ok(!action.fields!.some(field => field.name === 'encounterId'));
  });

  it('starts a missing profile as UNKNOWN with null version rather than the encounter version',() => {
    const record = medicationProfileRecord(encounter);
    assert.equal(record.version,null);
    assert.equal(record.allergyStatus,'UNKNOWN');
    assert.deepEqual(record.currentMedicationIds,[]);
    assert.equal(record.encounterId,encounter.id);
  });

  it('rejects patient mismatch instead of combining one header with another profile',() => {
    assert.throws(() => medicationProfileRecord(encounter,{patientId:foreignId,version:0}),
      error => error instanceof Error && 'code' in error && error.code === 'CONTEXT_MISMATCH');
  });
});
