import {test} from 'node:test';
import assert from 'node:assert/strict';
import {changeWithDependencies,referenceContextLabel,validateFields} from '../src/lib/contracts.ts';
import {safeDraftValues} from '../src/lib/draft.ts';
import {displayValue} from '../src/lib/display.ts';
import type {FieldSpec} from '../src/lib/schema.ts';

const fields:FieldSpec[]=[
  {name:'providerId',label:'Doctor',type:'uuid'},
  {name:'serviceId',label:'Service',type:'uuid',lookup:{path:'/services',dependsOn:{providerId:'providerId'}}},
  {name:'roomId',label:'Room',type:'uuid',lookup:{path:'/rooms',dependsOn:{serviceId:'serviceId'}}},
];

test('scoped memory drafts retain only the selected lookup label and clear it when identity changes', () => {
  const lookup:FieldSpec={name:'recipientId',label:'Recipient',type:'uuid',lookup:{path:'/recipients'}};
  const safe=safeDraftValues([lookup,{name:'password',label:'Password',type:'password'}],
    {recipientId:'doctor-a',recipientName:'Authorized Doctor A',password:'secret',unrelatedName:'not retained'});
  assert.deepEqual(safe,{recipientId:'doctor-a',recipientName:'Authorized Doctor A'});
  assert.equal(referenceContextLabel(lookup,'doctor-a',safe),'Authorized Doctor A');
  assert.equal(changeWithDependencies([lookup],safe,'recipientId','doctor-b').recipientName,undefined);
  assert.equal(Object.keys(validateFields([{name:'q',label:'Template code',minSearchLength:1}],{q:'A'})).length,0);
  assert.ok(validateFields([{name:'q',label:'Person'}],{q:'A'}).q);
});

test('a restored reference never borrows another entity name from its original snapshot', () => {
  const field:FieldSpec={name:'providerId',label:'Doctor',type:'uuid'};
  const original={providerId:'doctor-a',providerName:'Doctor A',providerCode:'STAFF-A'};
  assert.equal(referenceContextLabel(field,'doctor-a',original),'Doctor A');
  assert.equal(referenceContextLabel(field,'doctor-b',original),undefined);
  const changed=changeWithDependencies(fields,original,'providerId','doctor-b');
  assert.equal(changed.providerName,undefined);
  assert.equal(changed.providerCode,undefined);
  assert.equal(original.providerName,'Doctor A');
});

test('nested technical references use only their own authorized business code', () => {
  const id='11111111-1111-4111-8111-111111111111';
  assert.equal(displayValue({code:'CURRENT',encounter:{id,code:'LK-PAST'}},'encounter.id'),'LK-PAST');
  assert.equal(displayValue({code:'CURRENT',encounter:{id}},'encounter.id'),null);
});

test('changing the doctor clears the previous service and room while retaining patient and time', () => {
  const previous={providerId:'doctor-a',serviceId:'service-a',roomId:'room-a',patientId:'patient-a',startsAt:'2026-12-10T09:00'};
  const next=changeWithDependencies(fields,previous,'providerId','doctor-b');
  assert.deepEqual(next,{...previous,providerId:'doctor-b',serviceId:'',roomId:''});
  assert.equal(previous.roomId,'room-a');
});

test('changing the service keeps the doctor but clears the room', () => {
  const next=changeWithDependencies(fields,{providerId:'doctor-a',serviceId:'service-a',roomId:'room-a'},'serviceId','service-b');
  assert.deepEqual(next,{providerId:'doctor-a',serviceId:'service-b',roomId:''});
});

test('unrelated edits preserve reference selections and circular declarations terminate', () => {
  const previous={providerId:'doctor-a',serviceId:'service-a',roomId:'room-a'};
  assert.deepEqual(changeWithDependencies(fields,previous,'reason','Changed'),{...previous,reason:'Changed'});
  const cycle:FieldSpec[]=[
    {name:'a',label:'A',lookup:{path:'/a',dependsOn:{b:'b'}}},
    {name:'b',label:'B',lookup:{path:'/b',dependsOn:{a:'a'}}},
  ];
  assert.deepEqual(changeWithDependencies(cycle,{a:'old-a',b:'old-b'},'a','new-a'),{a:'new-a',b:''});
});
