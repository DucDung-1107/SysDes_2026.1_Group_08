'use client';

import {useEffect, useId, useRef, useState} from 'react';
import type {FormEvent, ReactNode} from 'react';
import {Plus, Trash2} from 'lucide-react';
import type {ActionSpec, DataRecord, FieldSpec} from '@/lib/schema';
import type {ActiveDraft, MutationIntent} from '@/lib/draft';
import {draftLifetimeMs, safeDraftIntent, safeDraftValues} from '@/lib/draft';
import {allowed, asRecord, changeWithDependencies, displayDateInput, facilityPath, fieldDefaults, getValue,
  mutationIntent, parseDateInput, preparePrivateUpload, queryPath, rebaseDraft, referenceContextLabel, resolvePath, rows, serializeFields, validateFields, zone} from '@/lib/contracts';
import {ApiError, download, errorMessage, publicError, request} from '@/lib/api';
import {useApi} from '@/lib/use-api';
import {useSession} from './auth';
import {Text, useLocale} from './locale';
import {ReferenceField} from './reference-field';
import {PrescriptionSafety} from './prescription-safety';
import {PatientDuplicatePanel} from './patient-duplicate-panel';
import {Button, Loading, Modal, Notice, RecordDetails, Result} from './ui';
const noFields:FieldSpec[] = [];

export function Field({field,value,onChange,error,prefix,values={},reference={},lookupActive=true}:{
  field:FieldSpec; value:unknown; onChange:(value:unknown,label?:string) => void; error?:string; prefix?:string; values?:DataRecord; reference?:DataRecord;
  lookupActive?:boolean;
}) {
  const uid = useId();
  const id = `${prefix ?? `field-${uid}`}-${field.name}`;
  const {facility,permissions} = useSession();
  const {locale,t,text} = useLocale();
  const [revision,setRevision] = useState(0);
  let path:string|null = null;
  if (lookupActive && field.lookup && field.type !== 'uuid' && !field.lookup.search && allowed(permissions,field.lookup.permission)
    && Object.values(field.lookup.dependsOn ?? {}).every(name => Boolean(values[name]))) {
    try {
      const query:DataRecord = {...field.lookup.query};
      for (const [parameter,name] of Object.entries(field.lookup.dependsOn ?? {})) query[parameter] = values[name];
      path = facilityPath(queryPath(field.lookup.path,query),facility);
    } catch {path = null;}
  }
  const lookup = useApi(path,revision);
  const choices = field.options?.map(option => typeof option === 'string' ? {value:option,label:option} : option)
    ?? (field.lookup ? rows(lookup.data).map(row => ({
      value:String(row[field.lookup?.valueKey ?? 'id'] ?? ''),
      label:[row[field.lookup?.labelKey ?? 'name'] ?? row.code,row.code,row.dateOfBirth].filter(Boolean).join(' · '),
    })) : []);
  const type = field.type ?? 'text';
  const placeholder = field.placeholder ? text(field.placeholder) : type === 'date' ? 'dd/MM/yyyy'
    : type === 'datetime' ? field.timePrecision === 'second' ? 'dd/MM/yyyy HH:mm:ss' : 'dd/MM/yyyy HH:mm' : type === 'email' ? 'name@clinic.example'
    : type === 'password' ? '••••••••••••' : t('field.text',{label:text(field.label)});
  const common = {id,name:field.name,required:field.required,placeholder,autoComplete:'off',
    'aria-invalid':Boolean(error) || undefined,'aria-describedby':`${id}-help${error ? ` ${id}-error` : ''}`};
  let control:ReactNode;
  if (type === 'prescription-safety') {
    control = <PrescriptionSafety id={id} prescriptionId={String(reference.id ?? '')} value={value} onChange={onChange}/>;
  } else if (field.lookup && (type === 'uuid' || field.lookup.search)) {
    control = <ReferenceField id={id} field={field} value={value} values={{...reference,...values}} error={error} active={lookupActive}
      initialLabel={referenceContextLabel(field,value,{...reference,...values})} onChange={onChange}/>;
  } else if (type === 'array') {
    const data = Array.isArray(value) ? value : [];
    control = <div id={id} className="array-editor" role="group" aria-labelledby={`${id}-label`}
      aria-describedby={common['aria-describedby']} tabIndex={-1}>
      {data.map((item,index) => <fieldset className="array-row" key={String(asRecord(item).id ?? index)}>
        <legend>{t('common.row',{row:index+1})}</legend><div className="form-grid">
          {(field.fields ?? []).map(child => <Field key={child.name} prefix={`${id}-${index}`} field={child}
            values={{...values,...asRecord(item)}} reference={asRecord(item)} value={asRecord(item)[child.name]}
            error={error ? validateFields(field.fields ?? [],asRecord(item),locale)[child.name] : undefined}
            onChange={next => onChange(data.map((row,i) => i === index
              ? changeWithDependencies(field.fields ?? [],asRecord(row),child.name,next) : row))}/>)}
        </div><Button type="button" variant="quiet" onClick={() => onChange(data.filter((_,i) => i !== index))}>
          <Trash2 size={16} aria-hidden="true"/>{t('common.removeRow',{row:index+1})}
        </Button>
      </fieldset>)}
      <Button type="button" onClick={() => onChange([...data,fieldDefaults(field.fields ?? [])])}
        disabled={field.max !== undefined && data.length >= field.max}>
        <Plus size={16} aria-hidden="true"/>{t('common.addRow')}
      </Button>
    </div>;
  } else if (type === 'checkbox') {
    control = <label className="checkbox" htmlFor={id}><input {...common} type="checkbox" checked={Boolean(value)}
      onChange={event => onChange(event.target.checked)}/><span><Text>{field.label}</Text></span></label>;
  } else if (type === 'select') {
    control = <select {...common} value={String(value ?? '')} onChange={event => onChange(event.target.value)}>
      {!choices.some(choice => choice.value === '') ? <option value="">{t('common.choose')}</option> : null}
      {choices.map(choice => <option key={choice.value} value={choice.value}>{field.options ? text(choice.label) : choice.label}</option>)}
    </select>;
  } else if (type === 'string-list' && choices.length) {
    const selected = Array.isArray(value) ? value.map(String) : String(value ?? '').split(',').map(item => item.trim()).filter(Boolean);
    control = <div id={id} className="multi-options" role="group" aria-labelledby={`${id}-label`} tabIndex={-1}>
      {choices.map(choice => <label className="checkbox" key={choice.value}>
        <input type="checkbox" name={field.name} value={choice.value} checked={selected.includes(choice.value)}
          onChange={event => onChange((event.target.checked ? [...selected,choice.value] : selected.filter(item => item !== choice.value)).join(', '))}/>
        {field.options ? text(choice.label) : choice.label}
      </label>)}
    </div>;
  } else if (type === 'textarea' || type === 'string-list') {
    control = <textarea {...common} value={String(value ?? '')} rows={type === 'textarea' ? 4 : 2}
      maxLength={field.maxLength} onChange={event => onChange(event.target.value)}/>;
  } else if (type === 'file') {
    control = <input {...common} type="file" accept="application/pdf,image/png,image/jpeg,text/plain"
      onChange={event => onChange(event.target.files?.[0] ?? null)}/>;
  } else {
    const dateInput = type === 'date' || type === 'datetime';
    control = <input {...common} type={dateInput || type === 'uuid' ? 'text' : type}
      value={dateInput ? displayDateInput(value,type === 'datetime') : String(value ?? '')}
      min={field.min} max={field.max}
      maxLength={dateInput ? type === 'date' ? 10 : field.timePrecision === 'second' ? 23 : 16 : field.name === 'q' && field.maxLength ? field.maxLength*4 : field.maxLength} step={type === 'number' ? 'any' : undefined}
      spellCheck={type === 'uuid' || type === 'password' ? false : undefined}
      readOnly={field.name === 'version' && value !== ''}
      onChange={event => onChange(dateInput ? parseDateInput(event.target.value,type === 'datetime') : event.target.value)}/>;
  }
  const guidance = type === 'date' ? t('field.date') : type === 'datetime' ? t(field.timePrecision === 'second' ? 'field.datetimeSeconds' : 'field.datetime',{zone})
    : type === 'file' ? t('field.file') : type === 'password' ? t('field.password')
    : field.lookup ? t('common.referenceHint') : type === 'string-list' ? t('field.list') : '';
  return <div className={`field ${type === 'textarea' || type === 'array' ? 'full-width' : ''}`}>
    {type !== 'checkbox' ? <label id={`${id}-label`} htmlFor={type === 'array' || type === 'string-list' && choices.length ? undefined : id}>
      <Text>{field.label}</Text>{field.required ? <span className="required-label"> * {t('common.required')}</span> : null}
    </label> : null}
    {control}
    <small id={`${id}-help`} className="field-help">{guidance}{lookup.error ? t('common.listUnavailable') : ''}</small>
    {field.help ? <small className="field-help"><Text>{field.help}</Text></small> : null}
    {lookup.error ? <Button type="button" onClick={() => setRevision(value => value+1)}>{t('common.listRetry')}</Button> : null}
    {error ? <small className="field-error" id={`${id}-error`}>{error}</small> : null}
  </div>;
}

export function ActionDialog({action,record,onClose,onComplete,refreshRecord,initialDraft}:{
  action:ActionSpec; record:DataRecord; onClose:() => void; onComplete:() => void;
  refreshRecord?:() => Promise<DataRecord>; initialDraft?:ActiveDraft;
}) {
  const {facility,registerDraft} = useSession();
  const {locale,t,text} = useLocale();
  const fields = action.fields ?? noFields;
  const restoredIntentIsUncertain = Boolean(initialDraft?.outcome?.uncertain || initialDraft?.intent?.uncertain);
  const [values,setValues] = useState(() => {
    if (!initialDraft || restoredIntentIsUncertain) return initialDraft?.values ?? fieldDefaults(fields,record);
    const restored = {...initialDraft.values};
    for (const field of fields) {
      if (field.type === 'prescription-safety') restored[field.name] = {revision:'',acknowledgedWarnings:[]};
    }
    return restored;
  });
  const [submitted,setSubmitted] = useState(false);
  const [failure,setFailure] = useState<unknown>(null);
  const [showInvoiceContext,setShowInvoiceContext] = useState(false);
  const [invoiceContextRevision,setInvoiceContextRevision] = useState(0);
  const invoiceIneligible = action.id === 'create-invoice' && failure instanceof ApiError
    && ['INVALID_STATE','NO_ELIGIBLE_BILLABLE_ITEMS'].includes(failure.code);
  const invoiceContext = useApi(invoiceIneligible && showInvoiceContext && values.encounterId
    ? facilityPath(`/invoice-contexts/${String(values.encounterId)}`,facility) : null,invoiceContextRevision);
  const [busy,setBusy] = useState(false);
  const [result,setResult] = useState<unknown>();
  const [done,setDone] = useState(false);
  const [dirty,setDirty] = useState(Boolean(initialDraft));
  const [base,setBase] = useState(record);
  const [latest,setLatest] = useState<DataRecord|null>(initialDraft?.latest ?? null);
  const [compared,setCompared] = useState(false);
  const [confirmed,setConfirmed] = useState(false);
  const [uncertain,setUncertain] = useState(restoredIntentIsUncertain);
  const [statusUnknown,setStatusUnknown] = useState(false);
  const [now,setNow] = useState(Date.now);
  const [intentCreatedAt,setIntentCreatedAt] = useState(initialDraft?.intent?.createdAt ?? 0);
  const retry = useRef<MutationIntent|null>(initialDraft?.intent ?? null);
  // Quarantine shares this credential-free status so a late 401 can establish "not performed".
  const outcome = useRef(initialDraft?.outcome ?? {uncertain:false});
  const summary = useRef<HTMLDivElement>(null);
  const messageArea = useRef<HTMLDivElement>(null);
  const validation = submitted ? validateFields(fields,values,locale) : {};
  const serverFields = failure instanceof ApiError ? Object.fromEntries(Object.entries(failure.fieldErrors)
    .map(([name,code]) => [action.id==='medicine-event' && name==='quantity' ? 'actualQuantity'
      : action.id==='request-refund' && name==='amount' ? 'refundAmount' : name,code] as const)
    .filter(([name]) => fields.some(field => field.name === name))
    .map(([name,code]) => [name,errorMessage(code,failure.status,locale)])) : {};
  const errors = {...serverFields,...validation};
  const conflict = failure instanceof ApiError && (
    ['STALE_VERSION','PRESCRIPTION_NOT_DISPENSABLE','MEDICINE_QUANTITY_EXCEEDED','PATIENT_MERGED_USE_CANONICAL_RECORD',
      'ATTACHMENT_ALREADY_ARCHIVED','ENCOUNTER_COMPLETED'].includes(failure.code)
    || action.id.startsWith('order-') && ['INVALID_STATE','DATA_CONFLICT'].includes(failure.code)
    || action.id.startsWith('attachment-') && failure.code === 'INVALID_STATE'
    || action.id === 'end-price' && failure.code === 'PRICE_PERIOD_ALREADY_ENDED'
    || ['discount-invoice','issue-invoice','record-payment','request-refund','approve-refund','execute-refund'].includes(action.id)
      && ['INVALID_STATE','PAYMENT_EXCEEDS_BALANCE','REFUND_EXCEEDS_AVAILABLE_PAYMENT','SEPARATE_APPROVAL_REQUIRED'].includes(failure.code)
    || ['decide-merge','decide-discharge'].includes(action.id)
      && ['INVALID_STATE','RESOLVE_ACTIVE_WORK_BEFORE_MERGE','DISCHARGE_REQUEST_SUPERSEDED'].includes(failure.code)
  );
  const medicineUnavailable = action.id === 'medicine-event' && latest?.canRecordMedicineEvent === false;
  const actionUnavailable = Boolean(!medicineUnavailable && latest && action.when
    && !action.when.values.includes(getValue(latest,action.when.field)));
  const duplicateReview = failure instanceof ApiError && failure.code === 'POSSIBLE_DUPLICATE_REQUIRES_REVIEW';
  const financeAppendOnly = ['record-payment','request-refund'].includes(action.id);
  const needsComparison = Boolean(latest && (financeAppendOnly || latest.version !== undefined && latest.version !== null));
  const intentExpired = Boolean(intentCreatedAt && now - intentCreatedAt >= draftLifetimeMs);

  useEffect(() => {
    registerDraft(() => !done ? {
      dirty:dirty || outcome.current.uncertain,action,record:base,values:safeDraftValues(fields,values),route:window.location.pathname,
      intent:safeDraftIntent(fields,retry.current),outcome:outcome.current,refreshRecord,latest:latest ?? undefined,
    } : null);
    return () => registerDraft(null);
  },[action,base,dirty,done,fields,latest,refreshRecord,registerDraft,values]);
  useEffect(() => {
    if (submitted && Object.keys(errors).length) summary.current?.focus();
    else if (failure) messageArea.current?.focus();
    // Focus only after a failed submission/response; typing and locale changes keep focus.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  },[submitted,failure]);
  useEffect(() => {
    if (!uncertain) return;
    const timer = setInterval(() => setNow(Date.now()),1000);
    return () => clearInterval(timer);
  },[uncertain]);

  function close() {
    if (!busy && !uncertain && (!dirty || done || window.confirm(t('common.discard')))) onClose();
  }
  function dismissUncertain() {
    if (!busy && window.confirm(t('intent.dismissConfirm'))) onClose();
  }
  async function reconcile() {
    if (!refreshRecord) return;
    setBusy(true);
    try {
      const fresh = await refreshRecord();
      if (fields.some(field => field.name === 'version') && fresh.version === undefined) throw new ApiError(409,'STALE_VERSION');
      setLatest(fresh);
      setCompared(false);
      setConfirmed(false);
      setFailure(null);
    } catch (error) {setFailure(error);}
    finally {setBusy(false);}
  }
  function confirmedResult(value:unknown) {
    outcome.current.uncertain = false;
    setResult(value);
    setDone(true);
    setDirty(false);
    setUncertain(false);
    retry.current = null;
    onComplete();
  }
  async function checkStatus() {
    if (!action.recoveryPath || !retry.current) return;
    setBusy(true);
    setFailure(null);
    setStatusUnknown(false);
    try {
      const path = facilityPath(resolvePath(action.recoveryPath,{...base,...values,key:retry.current.key}),facility);
      const response = await request<{status:string; result?:unknown}>(path);
      if (response.status === 'RECORDED') confirmedResult(response.result);
      else setStatusUnknown(true);
    } catch (error) {setFailure(error);}
    finally {setBusy(false);}
  }
  async function resend() {
    const intent = retry.current;
    if (!intent || intentExpired || busy) return;
    setBusy(true);
    setFailure(null);
    setStatusUnknown(false);
    try {
      outcome.current.uncertain = true;
      confirmedResult(await request(intent.path,{method:intent.method,body:intent.body,headers:{'Idempotency-Key':intent.key}}));
    } catch (error) {
      // A rejected retry does not establish whether the earlier attempt committed.
      // Keep its exact key and quarantine until the recorded outcome is established.
      setFailure(error);
    }
    finally {setBusy(false);}
  }
  async function submit(event:FormEvent) {
    event.preventDefault();
    if (busy || uncertain || medicineUnavailable || actionUnavailable) return;
    setSubmitted(true);
    setFailure(null);
    const invalid = validateFields(fields,values,locale);
    if (Object.keys(invalid).length) {queueMicrotask(() => summary.current?.focus()); return;}
    if (needsComparison && !compared || (action.confirm || action.danger) && !confirmed) {
      setFailure(new ApiError(422,'INVALID_INPUT'));
      return;
    }
    setBusy(true);
    if (action.method !== 'DOWNLOAD') setDirty(true);
    try {
      const parsed = serializeFields(fields,values);
      const currentBase = latest ? {...base,...latest} : base;
      if (needsComparison && fields.some(field => field.name === 'version')) parsed.version = latest!.version;
      const path = facilityPath(resolvePath(action.path,{...currentBase,...parsed}),facility);
      if (action.method === 'DOWNLOAD') {
        await download(facilityPath(queryPath(action.path,parsed,currentBase),facility));
        confirmedResult(undefined);
      } else if (action.method === 'UPLOAD') {
        const file = values.file;
        if (!(file instanceof File)) throw new ApiError(422,'INVALID_INPUT');
        if (file.size === 0 || file.size > 10*1024*1024) throw new ApiError(file.size===0 ? 422 : 413,'FILE_SIZE_OUT_OF_RANGE');
        const uploadFile=await preparePrivateUpload(file);
        if (!uploadFile) throw new ApiError(422,'UNSUPPORTED_FILE_CONTENT');
        const form = new FormData();
        form.append('file',uploadFile);
        const uploadParameters = action.body ? action.body(parsed,currentBase) : parsed;
        if (!uploadParameters || typeof uploadParameters !== 'object' || Array.isArray(uploadParameters)) {
          throw new ApiError(422,'INVALID_INPUT');
        }
        const parameters:DataRecord = {...uploadParameters};
        delete parameters.file;
        outcome.current.uncertain = true;
        confirmedResult(await request(queryPath(path,parameters),{method:'POST',body:form}));
      } else {
        const method = action.method ?? 'POST';
        const body = JSON.stringify(action.body ? action.body(parsed,currentBase) : {...action.payload,...parsed});
        const fingerprint = mutationIntent(method,path,body);
        if (!retry.current || retry.current.fingerprint !== fingerprint) {
          retry.current = {key:crypto.randomUUID(),fingerprint,path,method,body,createdAt:Date.now(),uncertain:false};
          setIntentCreatedAt(retry.current.createdAt);
        }
        outcome.current.uncertain = true;
        confirmedResult(await request(path,{method,body,
          headers:action.idempotent ? {'Idempotency-Key':retry.current.key} : undefined}));
      }
    } catch (error) {
      const ambiguous = error instanceof ApiError && error.mayHaveRun && (error.status === 0 || error.status >= 500)
        || error instanceof Error && error.name === 'AbortError';
      if (ambiguous && outcome.current.uncertain) {
        if (retry.current) retry.current.uncertain = true;
        setUncertain(true);
      } else {
        outcome.current.uncertain = false;
        retry.current = null;
        setIntentCreatedAt(0);
      }
      setFailure(error);
    } finally {setBusy(false);}
  }
  function change(name:string,value:unknown,label?:string) {
    setShowInvoiceContext(false);
    setValues(previous => {
      const next=changeWithDependencies(fields,previous,name,value);
      if (name.endsWith('Id') && fields.some(field => field.name===name && field.lookup) && label) {
        next[name.replace(/Id$/,'Name')]=label;
      }
      return next;
    });
    setFailure(null);
    setSubmitted(false);
    setDirty(true);
    setConfirmed(false);
    // Safety is checked after rebasing and is excluded from the field comparison.
    if (fields.find(field => field.name === name)?.type !== 'prescription-safety') setCompared(false);
  }
  const freshValues = latest ? fieldDefaults(fields,latest) : {};
  const comparisonFields = latest ? fields.filter(field => field.name !== 'version' && field.type !== 'password' && field.type !== 'file' && field.type !== 'prescription-safety'
    && JSON.stringify(values[field.name]) !== JSON.stringify(freshValues[field.name])) : [];
  function comparisonValue(field:FieldSpec, value:unknown, reference:DataRecord):ReactNode {
    if (field.type === 'array') {
      return rows(value).map((row,index) => <div key={index}>{(field.fields ?? []).map(child =>
        <div key={child.name}>{text(child.label)}: {comparisonValue(child,row[child.name],row)}</div>)}</div>);
    }
    if (field.type === 'uuid') {
      const label = referenceContextLabel(field,value,reference);
      if (label || !value) return label ?? '—';
      return <span>{t('encounter.unresolved')}<details className="technical-details">
        <summary>{t('common.technical')}</summary><code>{String(value)}</code>
      </details></span>;
    }
    if (field.type === 'date' || field.type === 'datetime') return displayDateInput(String(value ?? '')) || '—';
    return Array.isArray(value) ? value.join(', ') : String(value ?? '—');
  }
  return <Modal title={action.label} onClose={onClose} dirty={dirty && !done} busy={busy || uncertain}>
    <form onSubmit={submit} noValidate className="action-form">
      {action.id === 'rx-cancel' && (latest ?? base).draftAmendmentCode ? <Notice>
        {text('Nháp bổ sung cũng sẽ bị hủy')}: {String((latest ?? base).draftAmendmentCode)}
      </Notice> : null}
      {action.scope === 'record' ? <div className="record-reference">{t('common.record')}: <span>
        {String(record.filename || record.patientName || record.fullName || record.name
          || record.serviceName || record.displayName || record.code || '—')}
      </span></div> : null}
      {Object.keys(errors).length ? <div className="notice error" role="alert" tabIndex={-1} ref={summary}>
        <div><strong>{t('common.checkFields')}</strong><ul>{Object.entries(errors).map(([name,value]) =>
          <li key={name}><a href={`#action-${action.id}-${name}`} onClick={() =>
            document.getElementById(`action-${action.id}-${name}`)?.focus()}>{text(fields.find(field => field.name === name)?.label ?? name)}: {value}</a></li>
        )}</ul></div>
      </div> : null}
      {failure ? <div tabIndex={-1} ref={messageArea}><Notice kind="error">{invoiceIneligible ? t('finance.invoiceUnavailable') : publicError(failure,locale)}
        {failure instanceof ApiError && failure.traceId ? <p>{t('common.trace',{trace:failure.traceId})}</p> : null}
        {conflict && refreshRecord ? <Button type="button" onClick={() => void reconcile()} busy={busy}>{t('conflict.load')}</Button> : null}
        {invoiceIneligible ? <Button type="button" onClick={() => setShowInvoiceContext(true)}>{t('finance.viewEncounter')}</Button> : null}
        {action.id === 'request-refund' && failure instanceof ApiError && failure.code === 'REFUND_EXCEEDS_AVAILABLE_PAYMENT'
          ? <p>{t('finance.refundRecovery')}</p> : null}
      </Notice></div> : null}
      {invoiceIneligible && showInvoiceContext ? <section aria-label={t('finance.viewEncounter')}>
        {invoiceContext.loading ? <Loading/> : invoiceContext.error ? <Notice kind="error">{invoiceContext.error}
          <Button type="button" onClick={() => setInvoiceContextRevision(value => value+1)}>{t('common.retry')}</Button></Notice>
          : <RecordDetails data={invoiceContext.data} fields={[{key:'code',label:'Lượt khám'},
            {key:'patientName',label:'Bệnh nhân'},{key:'patientCode',label:'Mã bệnh nhân'},
            {key:'status',label:'Trạng thái',format:'status'}]}/>}
      </section> : null}
      {duplicateReview ? <PatientDuplicatePanel key={JSON.stringify([values.fullName,values.dateOfBirth,values.phone,values.nationalId])} values={values}/> : null}
      {latest && !actionUnavailable ? <section className="reconciliation"><Notice>{t('conflict.compare')}</Notice>
        {financeAppendOnly ? <RecordDetails data={latest} fields={action.id==='request-refund' ? [
          {key:'code',label:'Khoản thu'},{key:'patientName',label:'Bệnh nhân'},
          {key:'amount',label:'Giá trị khoản thu gốc',format:'money'},
          {key:'reservedRefundAmount',label:'Đã giữ chỗ hoặc hoàn',format:'money'},
          {key:'refundableAmount',label:'Còn có thể hoàn',format:'money'},
        ] : [{key:'code',label:'Hóa đơn'},{key:'patientName',label:'Bệnh nhân'},
          {key:'balance',label:'Còn phải thu',format:'money'},{key:'status',label:'Trạng thái',format:'status'}]}/> : null}
        {action.id === 'medicine-event' ? <>
          <RecordDetails data={latest} fields={[
            {key:'medicationName',label:'Thuốc'},{key:'unit',label:'Đơn vị'},
            {key:'remainingDispense',label:'Còn có thể cấp'},
            {key:'remainingAdministration',label:'Còn có thể ghi nhận dùng'},
          ]}/>
          {medicineUnavailable ? <Notice>{text('Dòng thuốc không còn cho phép ghi nhận mới. Đóng biểu mẫu để xem đơn đã cập nhật.')}</Notice> : null}
        </> : null}
        <div className="table-scroll"><table><thead><tr><th>{t('common.detail')}</th><th>{t('conflict.mine')}</th><th>{t('conflict.server')}</th></tr></thead>
          <tbody>{comparisonFields.map(field => <tr key={field.name}><th>{text(field.label)}</th>
            <td>{comparisonValue(field,values[field.name],base)}</td><td>{comparisonValue(field,freshValues[field.name],latest!)}</td></tr>)}</tbody>
        </table></div>
        <label className="checkbox"><input type="checkbox" checked={compared} onChange={event => {
          setCompared(event.target.checked);
          if (event.target.checked) {
            setValues(previous => rebaseDraft(fields,base,previous,latest));
            setBase(latest);
          }
        }}/>{t('conflict.accept')}</label>
      </section> : null}
      {uncertain ? <section className="uncertain-request"><Notice>{t('intent.uncertain')}</Notice>
        {failure instanceof ApiError && failure.status >= 400 && failure.status < 500 ? <p>{t('intent.retryRejected')}</p> : null}
        <p>{t('intent.reload')}</p>{statusUnknown ? <p role="status">{t('intent.unknown')}</p> : null}
        {intentExpired ? <Notice kind="error">{t('intent.expired')}</Notice> : null}
        <div className="action-bar">
          {action.recoveryPath ? <Button type="button" onClick={() => void checkStatus()} disabled={!intentCreatedAt} busy={busy}>{t('intent.check')}</Button> : null}
          {action.idempotent ? <Button type="button" onClick={() => void resend()} disabled={intentExpired || !intentCreatedAt} busy={busy}>{t('intent.resend')}</Button> : null}
          <Button type="button" variant="quiet" onClick={dismissUncertain} disabled={busy}>{t('intent.dismiss')}</Button>
        </div>
      </section> : null}
      {actionUnavailable && !medicineUnavailable ? <Notice>{text(action.id.startsWith('order-')
        ? 'Chỉ định không còn cho phép thao tác này. Đóng biểu mẫu để xem trạng thái mới.'
        : 'Bản ghi không còn cho phép thao tác này. Đóng biểu mẫu để xem thông tin mới.')}</Notice> : null}
      {done ? <><Notice kind="success">{t('common.saved')}</Notice>
        {action.idempotent ? <p className="hint">{t('intent.snapshot')}</p> : null}
        <Result value={result} columns={action.resultColumns}/></>
        : <><fieldset disabled={busy || uncertain || medicineUnavailable || actionUnavailable} className="form-fields"><div className="form-grid">
          {fields.map(field => <Field key={field.name} prefix={`action-${action.id}`} field={field} values={values} reference={base} lookupActive={!uncertain}
            value={values[field.name]} error={errors[field.name]} onChange={(value,label) => change(field.name,value,label)}/>)}
        </div>
        {action.confirm || action.danger ? <label className="confirmation checkbox"><input type="checkbox" checked={confirmed}
          onChange={event => setConfirmed(event.target.checked)}/><span>{action.confirm ? text(action.confirm) : t('common.confirm')}</span></label> : null}
        </fieldset></>}
      <footer className="form-footer"><Button type="button" onClick={close} disabled={busy || uncertain}>
        {t(done ? 'common.close' : 'common.cancel')}</Button>
        {!done && !uncertain ? <Button type="submit" variant={action.danger ? 'danger' : 'primary'} busy={busy} disabled={medicineUnavailable || actionUnavailable}>{text(action.label)}</Button> : null}
      </footer>
    </form>
  </Modal>;
}
