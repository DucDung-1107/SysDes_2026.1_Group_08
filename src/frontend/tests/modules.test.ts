import { readFileSync, readdirSync } from "node:fs";
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { clinicalModules } from "../src/modules/clinical.ts";
import { receptionModules } from "../src/modules/reception.ts";
import { administrationModules } from "../src/modules/administration.ts";
import { allowed, fieldDefaults, resolvePath, serializeFields, validateFields } from "../src/lib/contracts.ts";
import type { ActionSpec, ModuleSpec } from "../src/lib/schema.ts";

function moduleById(id: string): ModuleSpec {
  const spec = clinicalModules.find((item) => item.id === id);
  assert.ok(spec, `Module ${id} must exist`);
  return spec;
}
function actionById(moduleId: string, actionId: string): ActionSpec {
  const action = moduleById(moduleId).actions?.find((item) => item.id === actionId);
  assert.ok(action, `Action ${actionId} must exist`);
  return action;
}
const normalizedPath = (path: string) => path.replace(/\{\w+\}/g, "{}");

it('clinical corrections stay bound to the selected original record without a UUID form field', () => {
  const actions=moduleById('encounters').views?.flatMap(view=>view.actions ?? []) ?? [];
  for (const id of ['history-correct','vitals-correct']) {
    const action=actions.find(item=>item.id===id);
    assert.ok(action);
    assert.equal(action.fields?.some(field=>field.name==='supersedesId'),false);
    assert.deepEqual(action.body?.({correctionReason:'Synthetic correction',supersedesId:'another-record'},
      {id:'selected-original'}),{correctionReason:'Synthetic correction',supersedesId:'selected-original'});
  }
});

it('merge navigation and actions require administrative read with the relevant merge capability', () => {
  const spec=administrationModules.find(item=>item.id==='merges');
  assert.ok(spec);
  for(const permissions of [['merge.request'],['merge.execute'],['patient.admin.read']]) {
    assert.equal(allowed(permissions,spec.permission,spec.allPermissions),false);
  }
  for(const permission of ['merge.request','merge.execute']) {
    assert.equal(allowed(['patient.admin.read',permission],spec.permission,spec.allPermissions),true);
  }
  for(const action of spec.actions ?? []) {
    const permission=action.id==='request-merge'?'merge.request':'merge.execute';
    assert.equal(allowed([permission],action.permission,action.allPermissions),false);
    assert.equal(allowed(['patient.admin.read',permission],action.permission,action.allPermissions),true);
  }
});

it('private attachment controls use scoped named contexts and fixed technical order metadata', () => {
  const spec = moduleById('attachments');
  assert.equal(spec.endpoint, '/attachments/search');
  assert.equal(spec.searchMethod, 'POST');
  assert.equal(spec.detailPath, '/attachments/{id}');
  assert.equal(spec.queryFields?.find(field => field.name==='encounterId')?.required, undefined);
  const upload = actionById('attachments', 'attachment-upload');
  assert.deepEqual(upload.allPermissions, ['clinical.read']);
  assert.equal(upload.fields?.find(field => field.name==='encounterId')?.lookup?.query?.openOnly, 'true');
  assert.deepEqual(upload.body?.({file:'excluded',encounterId:'path-only'}, {}), {});
  assert.equal(upload.fields?.some(field => field.name==='orderId'), false);
  const technical = actionById('procedure-queue', 'attachment-upload-order');
  assert.equal(technical.permission, 'procedure.execute');
  assert.deepEqual(technical.allPermissions, ['attachment.write']);
  assert.deepEqual(technical.fields?.map(field => field.name), ['file']);
  assert.deepEqual(technical.when?.values, ['SCHEDULED','IN_PROGRESS']);
  assert.deepEqual(technical.body?.({orderId:'forged'}, {id:'selected'}), {orderId:'selected'});
  assert.deepEqual(actionById('attachments','attachment-archive').when, {field:'canArchive',values:[true]});
  assert.ok(moduleById('encounters').views?.find(view => view.id==='encounter-attachments'));
});

it('finance actions bind refunds and recovery to the selected payment without raw UUID entry', () => {
  const invoices=administrationModules.find(module=>module.id==='invoices')!;
  const receipts=administrationModules.find(module=>module.id==='receipts')!;
  const refunds=administrationModules.find(module=>module.id==='refunds')!;
  for (const spec of [invoices,receipts,refunds]) {
    assert.equal(spec.searchMethod,'POST'); assert.equal(spec.paginated,true);
    const query=spec.queryFields!.find(field=>field.name==='q')!;
    assert.equal(validateFields([query],{q:'é'.repeat(160)}).q,undefined);
    assert.ok(validateFields([query],{q:'é'.repeat(161)}).q);
  }
  const create=invoices.actions!.find(action=>action.id==='create-invoice')!;
  assert.deepEqual(create.allPermissions,['invoice.read','invoice.write']);
  assert.equal(create.fields![0].lookup?.maxSearchLength,160);
  const action=receipts.actions!.find(action=>action.id==='request-refund')!;
  const id='00000000-0000-0000-0000-000000000123';
  assert.deepEqual(action.body!({refundAmount:10,amount:999,reason:'Synthetic',paymentId:'untrusted-input'},{id,amount:1000}),{paymentId:id,amount:10,reason:'Synthetic'});
  assert.equal(action.fields!.some(field=>field.name==='paymentId'),false);
  assert.equal(resolvePath(action.recoveryPath!,{id,key:'synthetic-intent'}),`/payments/${id}/refund-requests/synthetic-intent`);
  for (const spec of [invoices,receipts,refunds]) {
    for (const action of [...spec.actions??[],...spec.views?.flatMap(view=>view.actions??[])??[]]) {
      assert.ok(action.resultColumns?.every(column=>column.format!=='money') ?? true);
    }
  }
});

it('all workspace reads and actions map to real backend HTTP routes', () => {
  const directory=new URL('../../backend/src/main/java/vn/medora/api/',import.meta.url);
  const implemented=new Set<string>();
  for(const file of readdirSync(directory,{recursive:true}).filter(name=>String(name).endsWith('Controller.java'))) {
    const source=readFileSync(new URL(String(file).replaceAll('\\','/'),directory),'utf8');
    const base=source.match(/@RequestMapping\("([^"]+)"\)/)?.[1]||'';
    for(const annotation of source.matchAll(/@(Get|Post|Put|Delete)Mapping(?:\(([^)]*)\))?/g)) {
      const routes=annotation[2]?[...annotation[2].matchAll(/"([^"]+)"/g)].map(match=>match[1]).filter(route=>route.startsWith('/')):[''];
      for(const route of routes)implemented.add(`${annotation[1].toUpperCase()} ${normalizedPath(base+route)}`);
    }
  }
  const all=[...receptionModules,...clinicalModules,...administrationModules];
  assert.equal(new Set(all.map(spec=>spec.id)).size,all.length);
  for(const spec of all) {
    const check=(method:string,path:string)=>{
      const absolute=path.startsWith('/@admin/')?`/api/admin/facilities/{facility}/${path.slice(8)}`:`/api/facilities/{facility}${path}`;
      assert.ok(implemented.has(`${method} ${normalizedPath(absolute.split('?')[0])}`),`${spec.id}: ${method} ${absolute}`);
    };
    if(spec.endpoint)check(spec.searchMethod ?? 'GET',spec.endpoint);
    if(spec.detailPath)check('GET',spec.detailPath);
    for(const view of spec.views||[]) {
      if(view.path)check('GET',view.path);
      if(view.detailPath)check('GET',view.detailPath);
    }
    for(const action of [...spec.actions||[],...(spec.views||[]).flatMap(view=>view.actions||[])])check(action.method==='DOWNLOAD'?'GET':action.method==='UPLOAD'?'POST':action.method||'POST',action.path);
  }
});

describe("clinical frontend contracts", () => {
  it("keeps procedure selectors private, current capabilities authoritative and the technician queue technical", () => {
    const orders=moduleById('procedures'), queue=moduleById('procedure-queue');
    assert.equal(orders.endpoint,'/orders/search');
    assert.equal(orders.searchMethod,'POST');
    const create=actionById('procedures','order-create');
    const encounter=create.fields!.find(field=>field.name==='encounterId')!;
    assert.equal(encounter.lookup?.method,'POST');
    assert.equal(encounter.lookup?.maxSearchLength,160);
    assert.ok(queue.actions!.every(action=>action.permission==='procedure.execute'));
    assert.ok(orders.actions!.every(action=>action.idempotent));
    assert.deepEqual(create.allPermissions,['schedule.read']);
    assert.deepEqual(actionById('procedures','order-allocate').allPermissions,['schedule.read']);
    assert.equal(actionById('procedures','order-cancel').when?.field,'canCancel');
    assert.equal(actionById('procedure-queue','order-not-performed').when?.field,'canNotPerform');
    for(const view of [...orders.views!,...queue.views!]) {
      assert.equal(view.path,'/orders/{id}/events');
      assert.equal(view.paginated,true);
      assert.equal(view.dataKey,undefined);
    }
    const contextual=actionById('encounters','order-create');
    assert.equal(contextual.when?.field,'canCreateOrder');
    assert.ok(contextual.fields!.every(field=>field.name!=='encounterId'));
    for(const id of ['order-delay','order-cancel','order-not-performed','order-review','order-allocate']) {
      const action=actionById('procedures',id);
      assert.equal(fieldDefaults(action.fields!,{reason:'Original indication',version:1}).reason,'');
    }
  });
  it("keeps incomplete SOAP sections as non-null draft strings for the backend DTO", () => {
    const action = actionById("encounters", "note-create");
    const defaults = fieldDefaults(action.fields ?? []);
    const serialized = serializeFields(action.fields ?? [], defaults);
    assert.deepEqual(validateFields(action.fields ?? [], defaults), {});
    assert.deepEqual(action.body?.(serialized, {}), {
      subjective: "", objective: "", assessment: "", plan: "", version: null,
    });
  });

  it("allows a confirmed no-allergy profile to send empty, non-null structured sets", () => {
    const action = actionById("medication-profile", "profile-save");
    const values = {
      ...fieldDefaults(action.fields ?? []),
      encounterId: "00000000-0000-0000-0000-000000000001",
      allergyStatus: "KNOWN_NONE",
    };
    assert.deepEqual(validateFields(action.fields ?? [], values), {});
    const serialized = serializeFields(action.fields ?? [], values);
    assert.deepEqual(action.body?.(serialized, {}), {
      allergyStatus: "KNOWN_NONE", allergyCodes: [], conditionCodes: [], currentMedicationIds: [], version: null,
    });
  });

  it("serializes nested prescription rows without losing fractional quantity or sending a route ID in the body", () => {
    const action = actionById("prescriptions", "rx-create");
    const values = {
      encounterId: "00000000-0000-0000-0000-000000000001",
      items: [{
        medicationId: "00000000-0000-0000-0000-000000000002",
        dose: "Nội dung kiểm thử", route: "Nội dung kiểm thử", frequency: "Nội dung kiểm thử",
        durationDays: "2", quantity: "0.125", instructions: "Dữ liệu giả lập chỉ dùng kiểm thử hợp đồng",
      }],
    };
    assert.deepEqual(validateFields(action.fields ?? [], values), {});
    const serialized = serializeFields(action.fields ?? [], values);
    const body = action.body?.(serialized, {}) as { items: { quantity: number; durationDays: number }[] };
    assert.deepEqual(Object.keys(body), ["items"]);
    assert.equal(body.items[0].quantity, 0.125);
    assert.equal(body.items[0].durationDays, 2);
  });

  it("supports an empty warning acknowledgement set when the server reports no warnings", () => {
    const action = actionById("prescriptions", "rx-issue");
    const values = {
      ...fieldDefaults(action.fields ?? []), version: 0,
      pharmacistId: "00000000-0000-0000-0000-000000000003",
      safetyReview:{revision:'a'.repeat(64),acknowledgedWarnings:[]},
    };
    assert.deepEqual(validateFields(action.fields ?? [], values), {});
    const serialized = serializeFields(action.fields ?? [], values);
    const body = action.body!(serialized, {}) as {safetyRevision:string;acknowledgedWarnings:string[]};
    assert.deepEqual(body.acknowledgedWarnings, []);
    assert.equal(body.safetyRevision,'a'.repeat(64));
    assert.equal(action.idempotent, true);
  });
});
