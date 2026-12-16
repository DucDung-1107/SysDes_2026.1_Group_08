import {message} from './messages.ts';
import type {Locale, MessageKey} from './messages.ts';
import {assertCurrent, requestContext, signalIdentityLoss, trackRequest} from './session-context.ts';

type Csrf = {headerName:string; token:string};
let csrf:Csrf|null = null;
let csrfPending:Promise<Csrf>|null = null;
let csrfGeneration = 0;

const errorKeys:Record<string,MessageKey> = {
  EXPORT_DOWNLOAD_INVALID:'error.exportInvalid', EXPORT_INTEGRITY_UNAVAILABLE:'error.exportUnavailable',
  REPORT_HAS_NO_DATA:'error.exportEmpty',
  NOTIFICATION_TEMPLATE_CODE_ALREADY_EXISTS:'error.templateDuplicate', INVALID_NOTIFICATION_BODY:'error.notificationBody',
  UNSUPPORTED_TEMPLATE_PLACEHOLDER:'error.templatePlaceholder', NOTIFICATION_TOO_LONG:'error.notificationBody',
  RECIPIENT_NOT_IN_FACILITY:'error.notificationRecipient',
  INVALID_DATE_RANGE:'error.dateRange', INVALID_AUDIT_ACTION:'error.auditAction',
  INVALID_ACCOUNT_DISPLAY_NAME:'error.accountDisplayName',
  ACCOUNT_ALREADY_EXISTS:'error.usernameExists', ACCOUNT_SCOPE_NOT_AUTHORIZED:'error.accountScopes',
  SELF_ADMINISTRATION_NOT_ALLOWED:'error.selfAdministration',
  PASSWORD_MUST_HAVE_12_CHARACTERS_AND_AT_MOST_72_UTF8_BYTES:'error.passwordPolicy',
  INVALID_PRICE_PERIOD:'error.pricePeriod', PRICE_PERIOD_OVERLAP:'error.priceOverlap',
  PRICE_CAN_ONLY_END_IN_FUTURE:'error.priceFuture', PRICE_PERIOD_ALREADY_ENDED:'error.priceEnded',
  DIAGNOSIS_CODE_ALREADY_EXISTS:'error.diagnosisExists', DIAGNOSIS_CODE_UNAVAILABLE:'error.diagnosisUnavailable',
  INVALID_DIAGNOSIS_NAME:'error.diagnosisName', DIAGNOSIS_IN_USE_ACKNOWLEDGEMENT_REQUIRED:'error.diagnosisAcknowledgement',
  DISCOUNT_EXCEEDS_TOTAL:'error.discountAmount', PAYMENT_EXCEEDS_BALANCE:'error.paymentBalance',
  REFUND_EXCEEDS_AVAILABLE_PAYMENT:'error.refundBalance', SELF_APPROVAL_NOT_ALLOWED:'error.selfApproval',
  SEPARATE_APPROVAL_REQUIRED:'error.refundApproval', PAYMENT_RECEIPT_REQUIRES_VERIFICATION:'error.paymentVerification',
  INVOICE_TOTAL_OUT_OF_RANGE:'error.invoiceTotal', INVOICE_ALREADY_EXISTS:'error.invoiceExists',
  INVALID_FINANCIAL_REASON:'error.financialReason',
  NO_ELIGIBLE_BILLABLE_ITEMS:'error.billableItems', EFFECTIVE_PRICE_NOT_CONFIGURED:'error.effectivePrice',
  ATTACHMENT_NOT_ASSIGNED:'error.attachmentAssignment', ORDER_ATTACHMENT_REQUIRED:'error.attachmentOrder',
  FILE_SIZE_OUT_OF_RANGE:'error.fileSize', UNSUPPORTED_FILE_CONTENT:'error.fileContent',
  PRIVATE_STORAGE_UNAVAILABLE:'error.privateStorage', ATTACHMENT_ALREADY_ARCHIVED:'error.attachmentArchived',
  PROCEDURE_NOT_ASSIGNED:'error.procedureAssignment', OUTSIDE_ALLOCATED_SLOT:'error.procedureTime',
  SERVICE_RESULT_REQUIRED:'error.procedureResult', INVALID_STATE:'error.procedureState',
  REASON_REQUIRED:'error.reasonRequired', ALLOCATION_TOO_FAR_IN_PAST:'error.procedurePast',
  PRESCRIPTION_NOT_ASSIGNED:'error.pharmacyAssignment', PRESCRIPTION_NOT_DISPENSABLE:'error.pharmacyState',
  MEDICINE_QUANTITY_EXCEEDED:'error.medicineQuantity', EVENT_PREDATES_PRESCRIPTION:'error.medicineTime',
  AMENDMENT_QUANTITY_BELOW_RECORDED:'error.amendmentQuantity', AMENDMENT_MEDICATION_UNIT_CHANGED:'error.amendmentUnit',
  PATIENT_MERGED_USE_CANONICAL_RECORD:'error.patientMerged',
  CANNOT_MERGE_SAME_PATIENT:'error.mergeSamePatient',
  RESOLVE_ACTIVE_WORK_BEFORE_MERGE:'error.mergeActiveWork',
  IDENTITY_VERIFICATION_REQUIRED:'error.identityVerification',
  DISCHARGE_REQUEST_SUPERSEDED:'error.dischargeSuperseded',
  INVALID_GOVERNANCE_REASON:'error.governanceReason',
  DISCHARGE_APPROVAL_REQUIRED:'error.dischargeRequired',
  PRESCRIPTION_HAS_DRAFT_AMENDMENT:'error.liveAmendment',
  ENCOUNTER_COMPLETED:'error.encounterCompleted',
  SAFETY_REVIEW_CHANGED:'error.safetyReview', SAFETY_WARNINGS_REQUIRE_REVIEW:'error.safetyReview',
  SAFETY_POLICY_NOT_CONFIGURED:'error.safetyPolicy', MEDICATION_PROFILE_REQUIRED:'error.safetyProfile',
  ALLERGY_STATUS_UNKNOWN:'error.safetyProfile', MEDICATION_CHANGED_REFRESH_DRAFT:'error.medicineChanged',
  MEDICATION_DISABLED_REFRESH_DRAFT:'error.medicineChanged', DUPLICATE_MEDICATION_RULE:'error.ruleDuplicate',
  CONFLICTING_MEDICATION_RULE:'error.ruleConflict', NON_OVERRIDABLE_SAFETY_WARNING:'error.safetyBlocked',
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
      const code = typeof data.error==='string' ? data.error : 'REQUEST_REJECTED';
      // This exact rejection rolls metadata back; other server/network failures remain uncertain.
      const storageRejected = response.status === 503 && code === 'PRIVATE_STORAGE_UNAVAILABLE' && method === 'POST'
        && /^\/api\/facilities\/[^/]+\/encounters\/[^/]+\/attachments$/.test(path.split('?')[0]);
      const error = new ApiError(response.status, code,
        fields, typeof data.traceId==='string' ? data.traceId : response.headers.get('X-Request-ID') ?? '',
        typeof data.recovery==='string' ? data.recovery : '',mutation && response.status>=500 && !storageRejected);
      if (response.status === 401) {
        resetCsrf();
        if (!path.endsWith('/login') && !path.endsWith('/me')) signalIdentityLoss('expired');
      } else if (error.code === 'CONTEXT_MISMATCH') {
        resetCsrf();
        signalIdentityLoss('context');
      } else if (response.status === 403) {
        resetCsrf();
        // A verified role with a different task assignment is a local resource denial.
        const pharmacyAssignment = error.code === 'PRESCRIPTION_NOT_ASSIGNED'
          && /^\/api\/facilities\/[^/]+\/prescriptions\/[^/]+(?:\/(?:medicine-events|safety|export))?$/.test(path.split('?')[0]);
        const procedureAssignment = error.code === 'PROCEDURE_NOT_ASSIGNED'
          && /^\/api\/facilities\/[^/]+\/(?:orders\/(?!search(?:\/|$))[^/]+(?:\/(?:events|actions|allocation|review))?|encounters\/[^/]+\/orders)$/.test(path.split('?')[0]);
        const attachmentAssignment = ['ATTACHMENT_NOT_ASSIGNED','ORDER_ATTACHMENT_REQUIRED'].includes(error.code)
          && /^\/api\/facilities\/[^/]+\/(?:attachments\/(?!search(?:\/|$))[^/]+(?:\/(?:download|archive))?|encounters\/[^/]+\/attachments)$/.test(path.split('?')[0]);
        const ownRefundDecision = error.code === 'SELF_APPROVAL_NOT_ALLOWED' && method === 'POST'
          && /^\/api\/facilities\/[^/]+\/refunds\/(?!search(?:\/|$))[^/]+\/approval$/.test(path.split('?')[0]);
        const ownDischargeDecision = error.code === 'SELF_APPROVAL_NOT_ALLOWED' && method === 'POST'
          && /^\/api\/facilities\/[^/]+\/discharge-requests\/(?!search(?:\/|$))[^/]+\/decision$/.test(path.split('?')[0]);
        const accountMutation = path.split('?')[0].match(/^\/api\/admin\/facilities\/[^/]+\/accounts\/[^/]+(\/(?:roles|password|revoke-sessions))?$/);
        const ownAccountMutation = error.code === 'SELF_ADMINISTRATION_NOT_ALLOWED' && accountMutation
          && (method === 'PUT' && accountMutation[1] !== '/revoke-sessions' || method === 'POST' && accountMutation[1] === '/revoke-sessions');
        const otherAccountScopes = error.code === 'ACCOUNT_SCOPE_NOT_AUTHORIZED' && accountMutation
          && (method === 'PUT' && [undefined,'/password'].includes(accountMutation[1]) || method === 'POST' && accountMutation[1] === '/revoke-sessions');
        if (scoped && !pharmacyAssignment && !procedureAssignment && !attachmentAssignment && !ownRefundDecision && !ownDischargeDecision
          && !ownAccountMutation && !otherAccountScopes) signalIdentityLoss('access');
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
  const context = requestContext();
  const reportCsv = /^\/api\/facilities\/[^/]+\/reports\/(?:revenue|invoices)\.csv$/.test(path.split('?')[0]);
  if (reportCsv && !globalThis.crypto?.subtle) throw new ApiError(503,'EXPORT_INTEGRITY_UNAVAILABLE');
  const result = await exchange(path, {}, true) as {blob:Blob; response:Response};
  if (reportCsv) {
    const type = result.response.headers.get('Content-Type') ?? '';
    const expectedDigest = result.response.headers.get('X-Export-SHA256') ?? '';
    const count = result.response.headers.get('X-Export-Rows') ?? '';
    if (!/^text\/csv(?:;|$)/i.test(type) || !/^[0-9a-f]{64}$/.test(expectedDigest) || !/^(?:0|[1-9]\d*)$/.test(count)
      || Number(count) > 100 || !(result.blob instanceof Blob) || result.blob.size === 0) throw new ApiError(422,'EXPORT_DOWNLOAD_INVALID');
    const data = await result.blob.arrayBuffer();
    assertCurrent(context);
    let text:string;
    try {text=new TextDecoder('utf-8',{fatal:true}).decode(data);} catch {throw new ApiError(422,'EXPORT_DOWNLOAD_INVALID');}
    const header = path.split('?')[0].endsWith('/revenue.csv')
      ? 'from,to,currency,paymentsReceived,refundsCompleted,netCash\r\n'
      : 'id,code,status,currency,total,netPaid\r\n';
    if (!text.startsWith(header) || !text.endsWith('\r\n') || Number(count)>0 && text.length===header.length) {
      throw new ApiError(422,'EXPORT_DOWNLOAD_INVALID');
    }
    // Both existing exports have six quoted fields per record. Quoted CRLF and escaped quotes stay inside a field.
    const record = /"(?:[^"]|"")*"(?:,"(?:[^"]|"")*"){5}\r\n/gy;
    let position = header.length, records = 0;
    while (position < text.length) {
      record.lastIndex = position;
      if (!record.exec(text) || ++records > 100) throw new ApiError(422,'EXPORT_DOWNLOAD_INVALID');
      position = record.lastIndex;
    }
    if (records !== Number(count) || path.split('?')[0].endsWith('/revenue.csv') && records !== 1) {
      throw new ApiError(422,'EXPORT_DOWNLOAD_INVALID');
    }
    const digest = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',data)), byte => byte.toString(16).padStart(2,'0')).join('');
    assertCurrent(context);
    if (digest !== expectedDigest) throw new ApiError(422,'EXPORT_DOWNLOAD_INVALID');
    if (count === '0') throw new ApiError(422,'REPORT_HAS_NO_DATA');
  }
  const disposition = result.response.headers.get('Content-Disposition') ?? '';
  const encoded = disposition.match(/filename\*=UTF-8''([^;]+)/i)?.[1];
  let filename = name ?? disposition.match(/filename="?([^";]+)"?/i)?.[1] ?? 'medora-export';
  if (!name && encoded) {
    try { filename = decodeURIComponent(encoded); } catch { /* Preserve the safe fallback filename. */ }
  }
  if (filename === 'medora-export' && result.response.headers.get('Content-Type')?.includes('json')) filename += '.json';
  assertCurrent(context);
  const url = URL.createObjectURL(result.blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = filename.replace(/[\\/]/g,'_');
  document.body.append(anchor);
  anchor.click();
  anchor.remove();
  setTimeout(() => URL.revokeObjectURL(url),1000);
}
