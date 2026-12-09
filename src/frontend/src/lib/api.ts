import {message} from './messages.ts';
import type {Locale, MessageKey} from './messages.ts';
import {assertCurrent, requestContext, signalIdentityLoss, trackRequest} from './session-context.ts';

type Csrf = {headerName:string; token:string};
let csrf:Csrf|null = null;
let csrfPending:Promise<Csrf>|null = null;
let csrfGeneration = 0;

const errorKeys:Record<string,MessageKey> = {
  INVALID_CREDENTIALS:'error.credentials', UNAUTHENTICATED:'auth.expired', CONTEXT_MISMATCH:'auth.changed',
  FORBIDDEN:'error.forbidden', RESOURCE_NOT_FOUND:'error.notFound', STALE_VERSION:'error.stale',
  DATA_CONFLICT:'error.conflict', SLOT_UNAVAILABLE:'error.slot', NETWORK_ERROR:'error.network',
  INVALID_INPUT:'error.input', EMAIL_ALREADY_EXISTS:'error.email', INVALID_EMAIL:'error.emailFormat',
  DUPLICATE_PATIENT:'error.duplicate', POSSIBLE_DUPLICATE_REQUIRES_REVIEW:'error.duplicate',
  ROOM_REQUIREMENTS_NOT_MET:'error.room', STAFF_NOT_AVAILABLE_IN_FACILITY:'error.staff',
  RESOURCE_DISABLED:'error.disabled', APPOINTMENT_MUST_BE_IN_FUTURE:'error.future',
  IDEMPOTENCY_KEY_REUSED:'error.key', PROCEDURE_ALREADY_REVIEWED:'error.reviewed',
  SEARCH_TOO_SHORT:'common.searchMinimum', SEARCH_TOO_LONG:'error.input',
  ROOM_HAS_ACTIVE_BOOKINGS:'error.resourceInUse', SERVICE_REQUIREMENTS_IN_USE:'error.serviceInUse',
  PROVIDER_SERVICE_EXISTS:'error.capabilityExists', STAFF_SCHEDULE_CONFLICT:'error.scheduleConflict',
  RESCHEDULE_APPOINTMENTS_BEFORE_ABSENCE:'error.scheduleConflict',
  ROOM_REQUIREMENTS_NOT_AVAILABLE:'error.requirements', INVALID_EQUIPMENT_CODE:'error.requirements',
  INVALID_QUEUE_STATE:'error.input',
};
export function errorMessage(code:string, status = 0, locale:Locale = 'vi'):string {
  const key = Object.hasOwn(errorKeys,code) ? errorKeys[code] : (status === 401 ? 'auth.expired' : status === 403 ? 'error.forbidden'
    : status === 404 ? 'error.notFound' : status === 413 ? 'error.upload'
    : status === 422 ? 'error.input' : status === 400 ? 'error.malformed'
    : status >= 500 ? 'error.server' : 'error.generic');
  return message(locale, key);
}
export class ApiError extends Error {
  readonly status:number;
  readonly code:string;
  readonly fieldErrors:Record<string,string>;
  readonly traceId:string;
  readonly recovery:string;
  readonly mayHaveRun:boolean;
  constructor(status:number, code:string, fieldErrors:Record<string,string> = {}, traceId = '', recovery = '', mayHaveRun = false) {
    super(errorMessage(code, status));
    this.name = 'ApiError';
    this.status = status;
    this.code = /^[A-Z][A-Z0-9_]{0,79}$/.test(code) ? code : 'REQUEST_REJECTED';
    this.fieldErrors = Object.fromEntries(Object.entries(fieldErrors ?? {}).filter(([field,value]) =>
      /^[a-zA-Z][a-zA-Z0-9_.\[\]]{0,99}$/.test(field) && typeof value === 'string')
      .map(([field,value]) => [field,Object.hasOwn(errorKeys,value) ? value : 'INVALID_INPUT']));
    this.traceId = typeof traceId==='string' && /^[a-zA-Z0-9-]{8,80}$/.test(traceId) ? traceId : '';
    this.recovery = typeof recovery==='string' && /^[A-Z_]{1,40}$/.test(recovery) ? recovery : '';
    this.mayHaveRun = mayHaveRun;
  }
}
export function publicError(error:unknown, locale:Locale = 'vi'):string {
  return error instanceof ApiError ? errorMessage(error.code, error.status, locale)
    : message(locale, 'error.generic');
}
export function resetCsrf():void {
  csrf = null;
  csrfPending = null;
  csrfGeneration += 1;
}
export async function getCsrf():Promise<Csrf> {
  if (csrf) return csrf;
  if (csrfPending) return csrfPending;
  const generation = csrfGeneration;
  const pending = fetch('/api/auth/csrf', {credentials:'same-origin', cache:'no-store',signal:AbortSignal.timeout(10000)})
    .then(async response => {
      if (!response.ok) throw new ApiError(response.status, 'REQUEST_REJECTED');
      const token = await response.json() as Csrf|null;
      if (!token || typeof token.headerName !== 'string' || typeof token.token !== 'string') throw new ApiError(0,'NETWORK_ERROR');
      if (generation === csrfGeneration) csrf = token;
      return token;
    }).catch(error => {
      if (error instanceof ApiError) throw error;
      throw new ApiError(0, 'NETWORK_ERROR');
    }).finally(() => {
      if (generation === csrfGeneration) csrfPending = null;
    });
  csrfPending = pending;
  return pending;
}

async function exchange(path:string, options:RequestInit, blob = false):Promise<unknown> {
  const context = requestContext();
  const method = (options.method ?? 'GET').toUpperCase();
  const mutation = !['GET','HEAD'].includes(method);
  const headers = new Headers(options.headers);
  const scoped = /^\/api\/(?:admin\/)?facilities\//.test(path) || path.startsWith('/api/auth/permissions?');
  if (scoped) {
    headers.set('X-Medora-Actor', context.actor);
    headers.set('X-Medora-Facility', context.facility);
  }
  if (mutation) {
    try {
      const token = await getCsrf();
      assertCurrent(context); // A context change while obtaining CSRF must stop the send.
      headers.set(token.headerName, token.token);
      if (options.body && !(options.body instanceof FormData) && !headers.has('Content-Type')) {
        headers.set('Content-Type','application/json');
      }
    } catch (error) {
      if (error instanceof Error && error.name === 'AbortError') throw new ApiError(0,'NETWORK_ERROR');
      throw error;
    }
  }
  assertCurrent(context);
  const controller = new AbortController();
  const untrack = trackRequest(controller);
  const signal = AbortSignal.any([controller.signal,AbortSignal.timeout(30000),...(options.signal ? [options.signal] : [])]);
  let transmitted = false;
  try {
    signal.throwIfAborted();
    let response:Response;
    try {
      transmitted = true;
      response = await fetch(path, {...options, method, headers, signal, credentials:'same-origin', cache:'no-store'});
    } catch (error) {
      if (error instanceof Error && error.name === 'AbortError') throw error;
      throw new ApiError(0,'NETWORK_ERROR',{},'','',!['GET','HEAD'].includes(method));
    }
    assertCurrent(context);
    if (!response.ok) {
      const parsed:unknown = await response.json().catch(() => ({}));
      const data = parsed && typeof parsed==='object' && !Array.isArray(parsed) ? parsed as Record<string,unknown> : {};
      assertCurrent(context);
      const fields = data.fieldErrors && typeof data.fieldErrors==='object' && !Array.isArray(data.fieldErrors)
        ? data.fieldErrors as Record<string,string> : {};
      const error = new ApiError(response.status, typeof data.error==='string' ? data.error : 'REQUEST_REJECTED',
        fields, typeof data.traceId==='string' ? data.traceId : response.headers.get('X-Request-ID') ?? '',
        typeof data.recovery==='string' ? data.recovery : '',!['GET','HEAD'].includes(method) && response.status>=500);
      if (response.status === 401) {
        resetCsrf();
        if (!path.endsWith('/login') && !path.endsWith('/me')) signalIdentityLoss('expired');
      } else if (error.code === 'CONTEXT_MISMATCH') {
        resetCsrf();
        signalIdentityLoss('context');
      } else if (response.status === 403) {
        resetCsrf();
        if (scoped) signalIdentityLoss('access');
      }
      throw error;
    }
    const result = response.status === 204 ? undefined : blob ? await response.blob()
      : response.headers.get('Content-Type')?.includes('json') ? await response.json() : await response.text();
    assertCurrent(context);
    if (typeof window !== 'undefined' && context.actor) window.dispatchEvent(new Event('medora:contact'));
    return blob ? {blob:result, response} : result;
  } catch (error) {
    if (error instanceof ApiError) throw error;
    if (!mutation && error instanceof Error && error.name === 'AbortError') throw error;
    // A successful HTTP status does not undo a commit if reading its body fails.
    throw new ApiError(0,'NETWORK_ERROR',{},'','',mutation && transmitted);
  } finally {
    untrack();
  }
}
export async function request<T = unknown>(path:string, options:RequestInit = {}):Promise<T> {
  return await exchange(path, options) as T;
}
export async function download(path:string, name?:string):Promise<void> {
  const result = await exchange(path, {}, true) as {blob:Blob; response:Response};
  const disposition = result.response.headers.get('Content-Disposition') ?? '';
  const encoded = disposition.match(/filename\*=UTF-8''([^;]+)/i)?.[1];
  let filename = name ?? disposition.match(/filename="?([^";]+)"?/i)?.[1] ?? 'medora-export';
  if (!name && encoded) {
    try { filename = decodeURIComponent(encoded); } catch { /* Preserve the safe fallback filename. */ }
  }
  if (filename === 'medora-export' && result.response.headers.get('Content-Type')?.includes('json')) filename += '.json';
  const url = URL.createObjectURL(result.blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename.replace(/[\\/]/g,'_');
  document.body.append(anchor);
  anchor.click();
  anchor.remove();
  setTimeout(() => URL.revokeObjectURL(url),1000);
}
