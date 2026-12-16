import { afterEach, beforeEach, describe, it } from "node:test";
import assert from "node:assert/strict";
import { ApiError, download, errorMessage, getCsrf, request, resetCsrf } from "../src/lib/api.ts";
import { replaceContext } from "../src/lib/session-context.ts";

const originalFetch = globalThis.fetch;
const originalWindow = Object.getOwnPropertyDescriptor(globalThis, "window");
type Call = { input: RequestInfo | URL; init?: RequestInit };
const token = { headerName: "X-CSRF-TOKEN", token: "test-csrf-token" };
const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), {
  status, headers: { "Content-Type": "application/json" },
});

it('merged-patient failure gives a safe localized recovery instruction', () => {
  assert.match(errorMessage('PATIENT_MERGED_USE_CANONICAL_RECORD',409,'en'),/merged.*canonical/);
  assert.match(errorMessage('PATIENT_MERGED_USE_CANONICAL_RECORD',409,'vi'),/hợp nhất/);
});

function mockFetch(respond: (call: Call) => Response | Promise<Response>) {
  const calls: Call[] = [];
  globalThis.fetch = async (input, init) => {
    const call = { input, init };
    calls.push(call);
    return respond(call);
  };
  return calls;
}

describe("session and CSRF transport", { concurrency: false }, () => {
  it('refuses report export before fetching when integrity verification is unavailable', async () => {
    const original=Object.getOwnPropertyDescriptor(globalThis,'crypto');
    const calls=mockFetch(()=>{throw new Error('Export must not be requested');});
    Object.defineProperty(globalThis,'crypto',{configurable:true,value:undefined});
    try {
      await assert.rejects(download('/api/facilities/test/reports/revenue.csv'),
        (error:unknown)=>error instanceof ApiError && error.code==='EXPORT_INTEGRITY_UNAVAILABLE');
      assert.equal(calls.length,0);
    } finally {
      if(original)Object.defineProperty(globalThis,'crypto',original);else Reflect.deleteProperty(globalThis,'crypto');
    }
  });
  it('downloads only complete report CSV and refuses corrupt, empty or failed exports', async () => {
    const oldDocument=Object.getOwnPropertyDescriptor(globalThis,'document');
    const create=URL.createObjectURL;
    let clicks=0, urls=0;
    Object.defineProperty(globalThis,'document',{configurable:true,value:{body:{append(){}},createElement:()=>({click(){clicks++;},remove(){}})}});
    URL.createObjectURL=()=>{urls++;return 'blob:synthetic-report';};
    const header='from,to,currency,paymentsReceived,refundsCompleted,netCash\r\n';
    const body=header+'"from","to","VND","1000","300","700"\r\n';
    const sha=Buffer.from(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(body))).toString('hex');
    const response=(text:string,type='text/csv',digest=sha,rows='1')=>new Response(text,{headers:{'Content-Type':type,'X-Export-SHA256':digest,'X-Export-Rows':rows}});
    try {
      const duplicated=body+body.slice(header.length);
      const duplicatedSha=Buffer.from(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(duplicated))).toString('hex');
      for(const invalid of [response(body,'text/html'),response(body.slice(0,-4)),response('wrong\r\n'),response(''),response(header),
        response(body,'text/csv','0'.repeat(64)),response(body,'text/csv',sha,'0'),response(body,'text/csv',sha,'2'),
        response(duplicated,'text/csv',duplicatedSha,'2'),json({error:'SERVER_ERROR'},500)]) {
        mockFetch(()=>invalid);
        await assert.rejects(download('/api/facilities/test/reports/revenue.csv'),ApiError);
        assert.equal(clicks,0);assert.equal(urls,0);
      }
      const empty='id,code,status,currency,total,netPaid\r\n';
      const emptySha=Buffer.from(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(empty))).toString('hex');
      mockFetch(()=>response(empty,'text/csv',emptySha,'0'));
      await assert.rejects(download('/api/facilities/test/reports/invoices.csv'),(error:unknown)=>error instanceof ApiError && error.code==='REPORT_HAS_NO_DATA');
      assert.equal(clicks,0);assert.equal(urls,0);
      mockFetch(()=>response(body));await download('/api/facilities/test/reports/revenue.csv');
      assert.equal(clicks,1);assert.equal(urls,1);
    } finally {
      URL.createObjectURL=create;
      if(oldDocument)Object.defineProperty(globalThis,'document',oldDocument);else Reflect.deleteProperty(globalThis,'document');
    }
  });

  it('discards a report if the signed-in context changes during digest verification', async () => {
    const digest=crypto.subtle.digest.bind(crypto.subtle);
    const old=Object.getOwnPropertyDescriptor(crypto.subtle,'digest');
    const body='from,to,currency,paymentsReceived,refundsCompleted,netCash\r\n"from","to","VND","0","0","0"\r\n';
    const value=await digest('SHA-256',new TextEncoder().encode(body));
    let release!:(value:ArrayBuffer)=>void;
    let entered!:()=>void;const waiting=new Promise<void>(resolve=>{entered=resolve;});
    Object.defineProperty(crypto.subtle,'digest',{configurable:true,value:()=>{entered();return new Promise<ArrayBuffer>(resolve=>{release=resolve;});}});
    mockFetch(()=>new Response(body,{headers:{'Content-Type':'text/csv','X-Export-Rows':'1','X-Export-SHA256':Buffer.from(value).toString('hex')}}));
    try {
      const pending=download('/api/facilities/test/reports/revenue.csv');
      await waiting;replaceContext();release(value);
      await assert.rejects(pending,(error:unknown)=>error instanceof DOMException && error.name==='AbortError');
    } finally {
      if(old)Object.defineProperty(crypto.subtle,'digest',old);else Reflect.deleteProperty(crypto.subtle,'digest');
    }
  });
  it('drops stale report body errors when context changes during arrayBuffer', async () => {
    const old=Object.getOwnPropertyDescriptor(Blob.prototype,'arrayBuffer');
    let release!:(value:ArrayBuffer)=>void;
    let entered!:()=>void;const waiting=new Promise<void>(resolve=>{entered=resolve;});
    Object.defineProperty(Blob.prototype,'arrayBuffer',{configurable:true,value:()=>{
      entered();return new Promise<ArrayBuffer>(resolve=>{release=resolve;});
    }});
    mockFetch(()=>new Response('synthetic',{headers:{'Content-Type':'text/csv','X-Export-Rows':'1','X-Export-SHA256':'0'.repeat(64)}}));
    try {
      const pending=download('/api/facilities/test/reports/revenue.csv');
      await waiting;replaceContext();const invalid=new ArrayBuffer(1);new Uint8Array(invalid)[0]=255;release(invalid);
      await assert.rejects(pending,(error:unknown)=>error instanceof DOMException && error.name==='AbortError');
    } finally {
      if(old)Object.defineProperty(Blob.prototype,'arrayBuffer',old);else Reflect.deleteProperty(Blob.prototype,'arrayBuffer');
    }
  });
  beforeEach(() => {
    resetCsrf();
    Reflect.deleteProperty(globalThis, "window");
  });
  afterEach(() => {
    resetCsrf();
    globalThis.fetch = originalFetch;
    if (originalWindow) Object.defineProperty(globalThis, "window", originalWindow);
    else Reflect.deleteProperty(globalThis, "window");
  });

  it("accepts login's 204 response without attempting to parse a JSON body", async () => {
    const loginResponse = new Response(null, { status: 204 });
    loginResponse.json = async () => { throw new Error("A 204 response must not be parsed"); };
    const calls = mockFetch(({ input }) => String(input) === "/api/auth/csrf" ? json(token) : loginResponse);

    const result = await request("/api/auth/login", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({ username: "test-user", password: "not-a-real-password" }).toString(),
    });

    assert.equal(result, undefined);
    assert.equal(calls.length, 2);
    const sent = new Headers(calls[1].init?.headers);
    assert.equal(sent.get("Content-Type"), "application/x-www-form-urlencoded");
    assert.equal(sent.get(token.headerName), token.token);
  });

  it("deduplicates concurrent CSRF bootstrap calls and caches the resolved token", async () => {
    let release: ((response: Response) => void) | undefined;
    const calls = mockFetch(() => new Promise<Response>((resolve) => { release = resolve; }));

    const first = getCsrf();
    const second = getCsrf();
    assert.equal(calls.length, 1);
    assert.equal(String(calls[0].input), "/api/auth/csrf");
    assert.equal(calls[0].init?.credentials, "same-origin");
    assert.equal(calls[0].init?.cache, "no-store");
    assert.ok(release);
    release(json(token));
    const resolved = await Promise.all([first, second]);
    assert.deepEqual(resolved, [token, token]);
    assert.deepEqual(await getCsrf(), token);
    assert.equal(calls.length, 1);
  });

  it("sends cookie credentials and the server-selected CSRF header on JSON mutations", async () => {
    const calls = mockFetch(({ input }) => String(input) === "/api/auth/csrf" ? json(token) : json({ id: "confirmed-id" }));
    const body = JSON.stringify({ version: 3 });
    await request("/api/facilities/test/encounters/test/start", { method: "POST", body });

    const mutation = calls[1].init;
    const headers = new Headers(mutation?.headers);
    assert.equal(headers.get(token.headerName), token.token);
    assert.equal(headers.get("Content-Type"), "application/json");
    assert.equal(mutation?.credentials, "same-origin");
    assert.equal(mutation?.cache, "no-store");
    assert.equal(mutation?.body, body);
    assert.equal(mutation?.method, "POST");
  });

  it("retains JSON error status and code for version-conflict handling", async () => {
    mockFetch(() => json({ error: "STALE_VERSION" }, 409));
    await assert.rejects(request("/api/record"), (error: unknown) => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status, 409);
      assert.equal(error.code, "STALE_VERSION");
      assert.match(error.message, /đối chiếu/);
      return true;
    });
  });

  it("handles a non-JSON gateway error as an API failure rather than a JSON parse error", async () => {
    mockFetch(() => new Response("<html>Bad gateway</html>", { status: 502, headers: { "Content-Type": "text/html" } }));
    await assert.rejects(request("/api/record"), (error: unknown) => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status, 502);
      assert.ok(error.message.length > 0);
      assert.doesNotMatch(error.message, /<html>|Unexpected token/);
      return true;
    });
  });

  it("does not retry a rejected mutation even when its 403 response resets CSRF", async () => {
    const calls = mockFetch(({ input }) => String(input) === "/api/auth/csrf" ? json(token) : json({ error: "FORBIDDEN" }, 403));
    await assert.rejects(request("/api/mutate", { method: "POST", body: JSON.stringify({ version: 0 }) }), ApiError);
    assert.equal(calls.filter((call) => String(call.input) === "/api/mutate").length, 1);
    assert.equal(calls.length, 2);
  });

  it("keeps a pharmacy assignment denial local while generic or out-of-route 403 still invalidates access", async () => {
    const events:Event[] = [];
    Object.defineProperty(globalThis,"window",{configurable:true,value:{dispatchEvent:(event:Event) => events.push(event)}});
    let code = "PRESCRIPTION_NOT_ASSIGNED";
    mockFetch(() => json({error:code},403));
    const pharmacy = "/api/facilities/test/prescriptions/selected";
    await assert.rejects(request(pharmacy),ApiError);
    assert.equal(events.length,0);
    code = "FORBIDDEN";
    await assert.rejects(request(pharmacy),ApiError);
    assert.equal(events.length,1);
    code = "PRESCRIPTION_NOT_ASSIGNED";
    await assert.rejects(request("/api/facilities/test/patients/selected"),ApiError);
    assert.equal(events.length,2);
  });

  it("does not retry a mutation after an uncertain network failure", async () => {
    const calls = mockFetch(({ input }) => {
      if (String(input) === "/api/auth/csrf") return json(token);
      throw new TypeError("Connection closed after sending the request");
    });
    await assert.rejects(request("/api/mutate", { method: "POST", body: "{}" }), (error: unknown) => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status, 0);
      assert.equal(error.code, "NETWORK_ERROR");
      assert.equal(error.mayHaveRun,true);
      return true;
    });
    assert.equal(calls.filter((call) => String(call.input) === "/api/mutate").length, 1);
  });

  it("keeps verified procedure assignment403 local and clears access on revoked permission or a wrong route", async () => {
    const events:string[]=[];
    const windowEvents=new EventTarget();
    windowEvents.addEventListener('medora:identity-loss',event=>events.push((event as CustomEvent).detail));
    Object.defineProperty(globalThis,'window',{value:windowEvents,configurable:true});
    let code='PROCEDURE_NOT_ASSIGNED';
    mockFetch(({input})=>String(input)==='/api/auth/csrf'?json(token):json({error:code},403));
    for(const path of ['/orders/selected','/orders/selected/events','/orders/selected/actions',
      '/orders/selected/allocation','/orders/selected/review','/encounters/selected/orders']) {
      await assert.rejects(request('/api/facilities/test'+path),ApiError);
      assert.equal(events.length,0);
    }
    code='FORBIDDEN';
    await assert.rejects(request('/api/facilities/test/orders/selected'),ApiError);
    assert.equal(events.length,1);
    code='PROCEDURE_NOT_ASSIGNED';
    await assert.rejects(request('/api/facilities/test/patients/selected'),ApiError);
    assert.equal(events.length,2);
    await assert.rejects(request('/api/facilities/test/orders/search'),ApiError);
    assert.equal(events.length,3);
    assert.match(errorMessage(code,403,'vi'),/không được phân công/);
    assert.match(errorMessage(code,403,'en'),/not assigned/);
  });

  it('keeps only exact self-refund/discharge decisions local and preserves amount field errors', async () => {
    const events:string[]=[];
    const target=new EventTarget();
    target.addEventListener('medora:identity-loss',event=>events.push((event as CustomEvent).detail));
    Object.defineProperty(globalThis,'window',{value:target,configurable:true});
    let code='SELF_APPROVAL_NOT_ALLOWED';
    mockFetch(({input})=>String(input)==='/api/auth/csrf'?json(token):json({error:code},403));
    const path='/api/facilities/test/refunds/selected/approval';
    await assert.rejects(request(path,{method:'POST'}),ApiError);
    assert.equal(events.length,0);
    await assert.rejects(request('/api/facilities/test/discharge-requests/selected/decision',{method:'POST'}),ApiError);
    assert.equal(events.length,0);
    code='FORBIDDEN';
    await assert.rejects(request(path,{method:'POST'}),ApiError);
    assert.equal(events.length,1);
    code='SELF_APPROVAL_NOT_ALLOWED';
    await assert.rejects(request(path),ApiError);
    assert.equal(events.length,2);
    await assert.rejects(request('/api/facilities/test/refunds/search/approval',{method:'POST'}),ApiError);
    assert.equal(events.length,3);
    await assert.rejects(request('/api/facilities/test/discharge-requests/search/decision',{method:'POST'}),ApiError);
    assert.equal(events.length,4);
    const amount=new ApiError(409,'PAYMENT_EXCEEDS_BALANCE',{amount:'PAYMENT_EXCEEDS_BALANCE'});
    assert.equal(amount.fieldErrors.amount,'PAYMENT_EXCEEDS_BALANCE');
    assert.match(errorMessage(amount.code,409,'en'),/amount.*balance/i);
    assert.match(errorMessage('SELF_APPROVAL_NOT_ALLOWED',403,'vi'),/người có quyền khác/);
  });

  it("passes AbortSignal through and preserves AbortError for cancelled reads", async () => {
    const controller = new AbortController();
    controller.abort();
    const calls = mockFetch(({ init }) => {
      assert.equal(init?.signal?.aborted, true);
      throw new DOMException("Cancelled by the caller", "AbortError");
    });
    await assert.rejects(request("/api/record", { signal: controller.signal }), (error: unknown) => {
      assert.ok(error instanceof DOMException);
      assert.equal(error.name, "AbortError");
      return true;
    });
    assert.equal(calls.length, 0);
  });

  it('keeps attachment assignment denials local only on verified attachment routes', async () => {
    const events:string[] = [];
    const windowEvents = new EventTarget();
    windowEvents.addEventListener('medora:identity-loss',event => events.push((event as CustomEvent).detail));
    Object.defineProperty(globalThis,'window',{value:windowEvents,configurable:true});
    let code = 'ATTACHMENT_NOT_ASSIGNED';
    mockFetch(({input}) => String(input)==='/api/auth/csrf' ? json(token) : json({error:code},403));
    for (const path of ['/attachments/file','/attachments/file/download','/attachments/file/archive','/encounters/visit/attachments']) {
      await assert.rejects(request('/api/facilities/test'+path), ApiError);
      assert.equal(events.length, 0);
    }
    code = 'ORDER_ATTACHMENT_REQUIRED';
    await assert.rejects(request('/api/facilities/test/encounters/visit/attachments',{method:'POST'}), ApiError);
    assert.equal(events.length, 0);
    for (const path of ['/attachments/search','/patients/selected']) {
      await assert.rejects(request('/api/facilities/test'+path), ApiError);
    }
    assert.equal(events.length, 2);
    code = 'FORBIDDEN';
    await assert.rejects(request('/api/facilities/test/attachments/file'), ApiError);
    assert.equal(events.length, 3);
  });

  it('keeps account business denials local only for their exact mutation methods and routes', async () => {
    const events:string[] = [];
    const windowEvents = new EventTarget();
    windowEvents.addEventListener('medora:identity-loss', event => events.push((event as CustomEvent).detail));
    Object.defineProperty(globalThis,'window',{value:windowEvents,configurable:true});
    let code = 'SELF_ADMINISTRATION_NOT_ALLOWED';
    mockFetch(({input}) => String(input)==='/api/auth/csrf' ? json(token) : json({error:code},403));
    const base = '/api/admin/facilities/test/accounts/selected';
    for (const [path,method] of [[base,'PUT'],[base+'/roles','PUT'],[base+'/password','PUT'],[base+'/revoke-sessions','POST']]) {
      await assert.rejects(request(path,{method}),ApiError);
    }
    assert.equal(events.length,0);
    code = 'ACCOUNT_SCOPE_NOT_AUTHORIZED';
    for (const [path,method] of [[base,'PUT'],[base+'/password','PUT'],[base+'/revoke-sessions','POST']]) {
      await assert.rejects(request(path,{method}),ApiError);
    }
    assert.equal(events.length,0);
    for (const [path,method] of [[base,'GET'],[base+'/roles','PUT'],[base+'/revoke-sessions','PUT'],[base+'/extra','PUT']]) {
      await assert.rejects(request(path,{method}),ApiError);
    }
    assert.equal(events.length,4);
    code = 'FORBIDDEN';
    await assert.rejects(request(base,{method:'PUT'}),ApiError);
    assert.equal(events.length,5);
    assert.match(errorMessage('ACCOUNT_SCOPE_NOT_AUTHORIZED',403,'vi'),/mọi cơ sở/);
    assert.match(errorMessage('DIAGNOSIS_IN_USE_ACKNOWLEDGEMENT_REQUIRED',409,'en'),/acknowledge/i);
  });

  it('treats only the exact private upload storage503 as a confirmed rejection', async () => {
    let status = 503, code = 'PRIVATE_STORAGE_UNAVAILABLE';
    mockFetch(({input}) => String(input)==='/api/auth/csrf' ? json(token) : json({error:code},status));
    async function rejected(path:string, uncertain:boolean) {
      await assert.rejects(request('/api/facilities/test'+path,{method:'POST'}), (error:unknown) => {
        assert.ok(error instanceof ApiError);
        assert.equal(error.mayHaveRun, uncertain);
        return true;
      });
    }
    await rejected('/encounters/visit/attachments?orderId=selected', false);
    await rejected('/attachments/file/archive', true);
    await rejected('/encounters/visit/attachments/other', true);
    status = 500;
    await rejected('/encounters/visit/attachments', true);
    status = 503; code = 'REQUEST_REJECTED';
    await rejected('/encounters/visit/attachments', true);
  });

  it("handles 401 safely without a browser window and invalidates cached CSRF", async () => {
    let csrfReads = 0;
    mockFetch(({ input }) => {
      if (String(input) === "/api/auth/csrf") {
        csrfReads += 1;
        return json({ ...token, token: `token-${csrfReads}` });
      }
      return json({ error: "UNAUTHENTICATED" }, 401);
    });
    await getCsrf();
    await assert.rejects(request("/api/private-record"), (error: unknown) => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status, 401);
      return true;
    });
    assert.equal(csrfReads, 1);
    assert.equal((await getCsrf()).token, "token-2");
  });

  it("dispatches the session-expired event when a browser-like window exists", async () => {
    const windowEvents = new EventTarget();
    let expired = 0;
    windowEvents.addEventListener("medora:identity-loss", event => {
      if ((event as CustomEvent).detail === 'expired') expired += 1;
    });
    Object.defineProperty(globalThis, "window", { value: windowEvents, configurable: true });
    mockFetch(() => json({ error: "UNAUTHENTICATED" }, 401));

    await assert.rejects(request("/api/private-record"), ApiError);
    assert.equal(expired, 1);
  });

  it("leaves multipart Content-Type unset so fetch supplies the file boundary", async () => {
    const form = new FormData();
    form.append("file", new Blob(["test attachment"], { type: "text/plain" }), "attachment.txt");
    const calls = mockFetch(({ input }) => String(input) === "/api/auth/csrf" ? json(token) : json({ id: "attachment-id" }));

    await request("/api/facilities/test/encounters/test/attachments", { method: "POST", body: form });

    const mutation = calls[1].init;
    const headers = new Headers(mutation?.headers);
    assert.equal(headers.has("Content-Type"), false);
    assert.equal(headers.get(token.headerName), token.token);
    assert.equal(mutation?.body, form);
    assert.equal(mutation?.credentials, "same-origin");
  });
});
