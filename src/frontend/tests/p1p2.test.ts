import {afterEach, beforeEach, describe, it} from 'node:test';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {ApiError, errorMessage, getCsrf, request, resetCsrf} from '../src/lib/api.ts';
import {assertCurrent, refreshReadContext, replaceContext, requestContext, subscribeReadContext, trackRequest} from '../src/lib/session-context.ts';
import {draftLifetimeMs, restorable, safeDraftIntent, safeDraftValues} from '../src/lib/draft.ts';
import {displayDateInput, parseDateInput, rebaseDraft, validDateOnly, validateFilterPeriod, validateFields} from '../src/lib/contracts.ts';
import {english, legacyMessage, message, vietnamese} from '../src/lib/messages.ts';
import type {MessageKey} from '../src/lib/messages.ts';
import type {ActiveDraft, MutationIntent, Quarantine} from '../src/lib/draft.ts';
import {moduleEnglish} from '../src/lib/module-messages.ts';
import {displayValue,englishStates,format,stateLabels} from '../src/lib/display.ts';
import {administrationModules} from '../src/modules/administration.ts';
import {clinicalModules} from '../src/modules/clinical.ts';
import {receptionModules} from '../src/modules/reception.ts';

it('all 36 module messages have English translations, no orphan module keys and matching placeholders', () => {
  const visible = new Set<string>();
  const properties = new Set(['label','title','description','group','placeholder','confirm']);
  function scan(value:unknown) {
    if (Array.isArray(value)) {value.forEach(scan); return;}
    if (!value || typeof value !== 'object') return;
    for (const [key,item] of Object.entries(value)) {
      if (properties.has(key) && typeof item === 'string' && item) visible.add(item);
      else if (item && typeof item === 'object') scan(item);
    }
  }
  const modules = [...receptionModules,...clinicalModules,...administrationModules];
  assert.equal(modules.length,36);
  scan(modules);
  assert.deepEqual([...visible].sort(),Object.keys(moduleEnglish).sort());
  const placeholders = (value:string) => [...value.matchAll(/\{(\w+)\}/g)].map(match => match[1]).sort();
  for (const source of visible) assert.equal(legacyMessage('en',source).missing,false,source);
  assert.deepEqual(Object.keys(english).sort(),Object.keys(vietnamese).sort());
  for (const key of Object.keys(vietnamese) as MessageKey[]) {
    assert.deepEqual(placeholders(english[key]),placeholders(vietnamese[key]),key);
    assert.ok(english[key].length);
  }
  assert.deepEqual(Object.keys(englishStates).sort(),Object.keys(stateLabels).sort());
});

it('a missing translation falls back explicitly to Vietnamese without affecting record content', () => {
  assert.deepEqual(legacyMessage('en','Nhãn kiểm thử chưa có bản dịch'),{
    text:'Nhãn kiểm thử chưa có bản dịch',lang:'vi',missing:true,
  });
  assert.equal(message('en','common.trace',{trace:'reference-123'}),'Support reference: reference-123');
  assert.doesNotMatch(errorMessage('PRIVATE_SQL_VALUE',500,'en'),/PRIVATE_SQL/);
  for (const unknown of ['constructor','toString','__proto__']) {
    assert.equal(legacyMessage('en',unknown).text,unknown);
    assert.doesNotThrow(()=>errorMessage(unknown,500,'en'));
  }
  for (const status of [400,401,403,404,409,413,422,503]) {
    assert.notEqual(errorMessage('UNKNOWN_PRIVATE_DETAIL',status,'en'),'UNKNOWN_PRIVATE_DETAIL');
  }
});

it('operational cells use supplied authorized references while raw record values stay untranslated', () => {
  const id='00000000-0000-0000-0000-000000000001';
  const row={id,code:'LK-CLINIC-2026-000001',patientId:id,patientName:'Synthetic name',patientCode:'BN-CLINIC-2026-000001'};
  assert.equal(displayValue(row,'id'),'LK-CLINIC-2026-000001');
  assert.equal(displayValue(row,'patientId'),'Synthetic name · BN-CLINIC-2026-000001');
  assert.equal(displayValue({unknownId:id},'unknownId'),null);
  assert.equal(format(['HIGH','ACTIVE'],'list','en'),'HIGH, ACTIVE');
});

it('finance money strings preserve digits beyond the JavaScript integer boundary in both locales', () => {
  assert.match(format('9007199254740993','money','en'),/9,007,199,254,740,993/);
  assert.match(format('9007199254740993','money','vi'),/9\.007\.199\.254\.740\.993/);
  assert.match(format('-9007199254740993','money','en'),/9,007,199,254,740,993/);
  assert.equal(format('25000','money','en'),format(25000,'money','en'));
  assert.doesNotThrow(()=>format('not-an-integer','money','en'));
});

it('date-only parsing rejects calendar normalization and requires explicit 24-hour wall times', () => {
  for (const invalid of ['2026-02-29','2026-04-31','0000-01-01','2026-13-01']) assert.equal(validDateOnly(invalid),false);
  assert.equal(validDateOnly('2024-02-29'),true);
  assert.equal(parseDateInput('29/02/2024'),'2024-02-29');
  assert.equal(parseDateInput('29/02/2026'),'29/02/2026');
  assert.equal(parseDateInput('31/12/2026 14:05',true),'2026-12-31T14:05');
  assert.equal(parseDateInput('31/12/2026 24:05',true),'31/12/2026 24:05');
  assert.equal(displayDateInput('2000-01-02'),'02/01/2000');
  assert.equal(displayDateInput('2026-12-31T14:05',true),'31/12/2026 14:05');
  assert.ok(validateFields([{name:'from',label:'From',type:'datetime'}],{from:'2026-02-30T08:00'},'en').from);
  assert.ok(validateFilterPeriod({from:'2026-12-01T00:00',to:'2027-01-02T00:00'},31,'en').to);
});

it('date-only filter bounds support one calendar day while instant bounds remain half-open', () => {
  const dates=[{name:'from',label:'From',type:'date' as const},{name:'to',label:'To',type:'date' as const}];
  const instants=dates.map(field => ({...field,type:'datetime' as const}));
  assert.deepEqual(validateFields(dates,{from:'2026-12-08',to:'2026-12-08'}),{});
  assert.deepEqual(validateFilterPeriod({from:'2026-12-08',to:'2026-12-08'},31,'en',dates),{});
  assert.ok(validateFields(instants,{from:'2026-12-08T08:00',to:'2026-12-08T08:00'}).to);
});

it('malformed start bounds stay attributed to from and keep their calendar validation', () => {
  const fields=[{name:'from',label:'From',type:'datetime' as const},{name:'to',label:'To',type:'datetime' as const}];
  const values={from:'2026-02-30T08:00',to:'2026-12-08T08:00'};
  const errors={...validateFields(fields,values,'en'),...validateFilterPeriod(values,31,'en',fields)};
  assert.ok(errors.from);
  assert.equal(errors.to,undefined);
  assert.ok(validateFilterPeriod({from:'2026-02-30',to:'2026-12-08'},31,'en').from);
});

it('calendar dates and facility instants render identically in UTC and Los Angeles runtimes', () => {
  const displayModule = new URL('../src/lib/display.ts',import.meta.url).href;
  const code = `import {format} from ${JSON.stringify(displayModule)}; console.log(JSON.stringify(['vi','en'].map(locale => [format('2000-01-02','date',locale),format('2026-12-01T07:05:00Z','datetime',locale,'Asia/Ho_Chi_Minh')])));`;
  const outputs = ['UTC','America/Los_Angeles'].map(TZ => execFileSync(process.execPath,
    ['--experimental-strip-types','--input-type=module','-e',code],{encoding:'utf8',env:{...process.env,TZ}}).trim());
  assert.equal(outputs[0],outputs[1]);
  assert.deepEqual(JSON.parse(outputs[0]),[['02/01/2000','01/12/2026 14:05'],['02/01/2000','01/12/2026 14:05']]);
});

it('quarantine strips nested secrets and their serialized retry payload, and expires without a reset', () => {
  const fields = [{name:'name',label:'Name'},{name:'password',label:'Password',type:'password' as const},
    {name:'file',label:'File',type:'file' as const},{name:'rows',label:'Rows',type:'array' as const,fields:[
      {name:'note',label:'Note'},{name:'secret',label:'Secret',type:'password' as const}]}];
  const safe = safeDraftValues(fields,{name:'Synthetic draft',password:'synthetic-secret',file:new File(['x'],'proof.txt'),
    rows:[{note:'Synthetic note',secret:'nested-secret'}]});
  assert.deepEqual(safe,{name:'Synthetic draft',rows:[{note:'Synthetic note'}]});
  const intent:MutationIntent = {key:'key',fingerprint:'fingerprint',path:'/test',method:'POST',body:'synthetic-secret',createdAt:100,uncertain:true};
  assert.equal(safeDraftIntent(fields,intent),null);
  assert.equal(safeDraftIntent([{name:'note',label:'Note'}],intent),intent);
  const draft:ActiveDraft = {dirty:true,values:safe,record:{},route:'/workspace/test',intent:null,
    action:{id:'test',label:'Test',scope:'collection',path:'/test'}};
  const saved:Quarantine = {actor:'same-user',facility:'same-facility',expiresAt:100+draftLifetimeMs,draft};
  assert.equal(restorable(saved,'same-user','same-facility',100),true);
  assert.equal(restorable(saved,'other-user','same-facility',101),false);
  assert.equal(restorable(saved,'same-user','other-facility',101),false);
  assert.equal(restorable(saved,'same-user','same-facility',saved.expiresAt),false);
});

it('explicit conflict confirmation preserves edited fields without overwriting concurrent untouched changes', () => {
  const fields=[{name:'displayName',label:'Name'},{name:'email',label:'Email'},{name:'version',label:'Version',type:'number' as const}];
  const baseline={displayName:'Original',email:'original@example.test',version:0};
  const values={displayName:'My edit',email:'original@example.test',version:0};
  const latest={displayName:'Other edit',email:'new@example.test',version:1};
  assert.deepEqual(rebaseDraft(fields,baseline,values,latest),{displayName:'My edit',email:'new@example.test',version:1});
});

describe('context assertions and late asynchronous replies',{concurrency:false},() => {
  const original = globalThis.fetch;
  const token = {headerName:'X-CSRF-TOKEN',token:'synthetic-csrf'};
  const json = (body:unknown,status=200) => new Response(JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}});
  beforeEach(() => {resetCsrf(); replaceContext('old-actor','old-facility');});
  afterEach(() => {globalThis.fetch=original; resetCsrf(); replaceContext();});

  it('refreshes read scope without changing the mutation epoch or aborting its request', () => {
    const context=requestContext();
    const controller=new AbortController();
    const untrack=trackRequest(controller);
    let notifications=0;
    const unsubscribe=subscribeReadContext(() => {notifications++;});
    try {
      refreshReadContext();
      assertCurrent(context);
      assert.equal(controller.signal.aborted,false);
      assert.equal(notifications,1);
      replaceContext('other-actor','other-facility');
      assert.equal(controller.signal.aborted,true);
    } finally {untrack();unsubscribe();}
  });

  it('asserts actor and facility on protected reads and writes',async () => {
    const sent:Headers[]=[];
    globalThis.fetch=async (path,options) => {
      if (String(path)==='/api/auth/csrf') return json(token);
      sent.push(new Headers(options?.headers));
      return json({ok:true});
    };
    await request('/api/facilities/old-facility/patients');
    await request('/api/admin/facilities/old-facility/accounts',{method:'POST',body:'{}'});
    for (const headers of sent) {
      assert.equal(headers.get('X-Medora-Actor'),'old-actor');
      assert.equal(headers.get('X-Medora-Facility'),'old-facility');
    }
  });
  it('does not send a mutation if context changes while awaiting CSRF',async () => {
    let release!:(response:Response) => void;
    let calls=0;
    globalThis.fetch=async () => {calls++; return new Promise(resolve => {release=resolve;});};
    const pending=request('/api/facilities/old-facility/patients',{method:'POST',body:'{}'});
    replaceContext('new-actor','new-facility');
    release(json(token));
    await assert.rejects(pending,error => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.mayHaveRun,false);
      return true;
    });
    assert.equal(calls,1);
  });
  it('a body parse failure after a successful mutation stays an unknown commit without retry',async () => {
    let writes=0;
    globalThis.fetch=async path => {
      if (String(path)==='/api/auth/csrf') return json(token);
      writes++;
      return new Response('{truncated',{status:201,headers:{'Content-Type':'application/json'}});
    };
    await assert.rejects(request('/api/facilities/old-facility/patients',{method:'POST',body:'{}'}),error => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.mayHaveRun,true);
      assert.doesNotMatch(error.message,/truncated|JSON/);
      return true;
    });
    assert.equal(writes,1);
  });
  it('a transmitted mutation abort remains uncertain but a read abort stays cancellable',async () => {
    globalThis.fetch=async path => {
      if (String(path)==='/api/auth/csrf') return json(token);
      throw new DOMException('Synthetic transport abort','AbortError');
    };
    await assert.rejects(request('/api/facilities/old-facility/patients',{method:'POST',body:'{}'}),error => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.mayHaveRun,true);
      return true;
    });
    await assert.rejects(request('/api/facilities/old-facility/patients'),{name:'AbortError'});
  });
  it('drops a late protected read even if a transport ignores cancellation',async () => {
    let release!:(response:Response) => void;
    globalThis.fetch=async () => new Promise(resolve => {release=resolve;});
    const pending=request('/api/facilities/old-facility/patients');
    replaceContext('new-actor','new-facility');
    release(json({patient:'Synthetic old patient'}));
    await assert.rejects(pending,{name:'AbortError'});
  });
  it('an old CSRF response cannot replace a new session token',async () => {
    let release!:(response:Response) => void;
    globalThis.fetch=async () => new Promise(resolve => {release=resolve;});
    const stale=getCsrf();
    resetCsrf();
    globalThis.fetch=async () => json({...token,token:'new-session-token'});
    await getCsrf();
    release(json({...token,token:'old-session-token'}));
    await stale;
    assert.equal((await getCsrf()).token,'new-session-token');
  });
  it('preserves status for non-JSON errors while sanitizing unsafe support references',async () => {
    globalThis.fetch=async () => new Response('synthetic proxy error',{status:413,headers:{'X-Request-ID':'<private>'}});
    await assert.rejects(request('/api/file'),error => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status,413);
      assert.equal(error.traceId,'');
      assert.match(errorMessage(error.code,error.status,'en'),/10 MiB/);
      return true;
    });
  });
  it('malformed JSON error envelopes preserve the HTTP class without exposing raw values',async () => {
    for (const body of [null,[],{error:123,traceId:123456789,fieldErrors:['private']}]) {
      globalThis.fetch=async () => json(body,422);
      await assert.rejects(request('/api/validation'),error => {
        assert.ok(error instanceof ApiError);
        assert.equal(error.status,422);
        assert.equal(error.traceId,'');
        assert.deepEqual(error.fieldErrors,{});
        return true;
      });
    }
  });
  it('a CSRF bootstrap network failure is known to precede the mutation send',async () => {
    let calls=0;
    globalThis.fetch=async () => {calls++; throw new TypeError('Synthetic unavailable CSRF');};
    await assert.rejects(request('/api/facilities/old-facility/patients',{method:'POST',body:'{}'}),error => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status,0);
      assert.equal(error.mayHaveRun,false);
      return true;
    });
    assert.equal(calls,1);
  });
});
