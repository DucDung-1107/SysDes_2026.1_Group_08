'use client';

import Link from 'next/link';
import {useId, useState} from 'react';
import type {KeyboardEvent, ReactNode} from 'react';
import type {ActionSpec, DataRecord, ModuleSpec, ViewSpec} from '@/lib/schema';
import type {MessageKey} from '@/lib/messages';
import {allowed, asRecord, facilityPath, getValue, rows} from '@/lib/contracts';
import {ApiError, request} from '@/lib/api';
import {medicationProfileAction, medicationProfileRecord, unresolvedMedications} from '@/lib/encounter';
import {useApi} from '@/lib/use-api';
import {modules} from '@/modules';
import {useSession} from './auth';
import {Text, useLocale} from './locale';
import {Badge, Button, CopyReference, DataTable, Empty, Loading, Notice, RecordDetails} from './ui';

type OpenAction = (action:ActionSpec, record:DataRecord, refreshRecord?:() => Promise<DataRecord>) => void;
export type EncounterViewOptions = {
  page?:number; onPage?:(page:number) => void; onRefresh:() => void;
  allowAction:(action:ActionSpec,row:DataRecord) => boolean;
};
const tabActions:Record<string,string> = {
  history:'history-add', vitals:'vitals-add', diagnoses:'diagnosis-add', notes:'note-create', rx:'rx-create', orders:'order-create', attachments:'attachment-upload',
};
const checklistLabels:Record<string,MessageKey> = {
  NO_NOTE_DRAFT:'encounter.noDraft', SIGNED_NOTE:'encounter.signedNote', DIAGNOSIS:'encounter.diagnosis',
  VERIFIED_VITALS:'encounter.verifiedVitals', NO_DRAFT_PRESCRIPTION:'encounter.noDraftPrescription',
  PROCEDURES_REVIEWED:'encounter.proceduresReviewed', DISCHARGE_APPROVED:'encounter.discharge',
};

export function EncounterWorkbench({encounterId,record,spec,revision,loading,error,onRefresh,openAction,renderView,initialTab}:{
  initialTab?:string; encounterId:string; record:DataRecord|null; spec:ModuleSpec; revision:number; loading:boolean; error:string;
  onRefresh:() => void; openAction:OpenAction; renderView:(view:ViewSpec, options:EncounterViewOptions) => ReactNode;
}) {
  const {user,permissions} = useSession();
  const {t,text} = useLocale();
  const [tab,setTab] = useState(initialTab ?? 'vitals');
  const [page,setPage] = useState(0);
  const id = useId();
  // The tab enum survives refresh. All patient content below disappears while authority is rechecked.
  const current = record && String(record.id) === encounterId ? record : null;
  const doctor = Boolean(current && current.doctorId === user.id);
  const open = Boolean(current && current.status !== 'COMPLETED');
  const tabs = [
    {id:'history', label:text('Tiền sử / dị ứng')}, {id:'vitals', label:text('Sinh hiệu')},
    {id:'diagnoses', label:text('Chẩn đoán')}, {id:'notes', label:text('Ghi chú SOAP')},
    {id:'profile', label:text('Hồ sơ an toàn thuốc')}, {id:'prior', label:t('encounter.prior')},
    {id:'rx', label:text('Đơn thuốc')}, {id:'orders', label:text('Chỉ định')}, {id:'attachments',label:text('Tệp đính kèm')}, {id:'closure', label:t('encounter.checklist')},
  ];
  function canAct(action:ActionSpec,row:DataRecord = current ?? {}):boolean {
    if (!current || !allowed(permissions,action.permission,action.allPermissions)) return false;
    if (!open && !(action.id==='attachment-download' && action.method==='DOWNLOAD')) return false;
    if (action.when && !action.when.values.includes(getValue(row,action.when.field))) return false;
    if (action.permission === 'clinical.write' && !doctor) return false;
    if (action.permission === 'clinical.write' && action.id.startsWith('rx-')
      && !['IN_CONSULTATION','AWAITING_SERVICE'].includes(String(current.status))) return false;
    if (action.id.startsWith('order-') && !['IN_CONSULTATION','AWAITING_SERVICE'].includes(String(current.status))) return false;
    if (action.id === 'order-review' && row.reviewedAt) return false;
    if (/^(note-|diagnosis-)/.test(action.id) && current.status !== 'IN_CONSULTATION') return false;
    if (action.id === 'note-create' && (current.hasNoteDraft || current.latestSignedNoteId)) return false;
    if (action.id === 'note-amend' && (current.hasNoteDraft || current.latestSignedNoteId !== row.id)) return false;
    if (action.id === 'history-correct' && (row.superseded || row.patientId !== current.patientId)) return false;
    if (action.id === 'vitals-correct' && row.superseded) return false;
    if (action.id === 'consultation-service' && current.appointmentId) return false;
    return true;
  }
  function activate(value:string) {setTab(value); setPage(0);}
  function navigateTabs(event:KeyboardEvent<HTMLButtonElement>, index:number) {
    let next:number;
    if (event.key === 'ArrowRight') next = (index+1)%tabs.length;
    else if (event.key === 'ArrowLeft') next = (index+tabs.length-1)%tabs.length;
    else if (event.key === 'Home') next = 0;
    else if (event.key === 'End') next = tabs.length-1;
    else return;
    event.preventDefault();
    // Manual activation keeps network latency out of arrow-key navigation.
    event.currentTarget.parentElement?.querySelectorAll<HTMLButtonElement>('[role="tab"]')[next]?.focus();
  }
  const workflow = (spec.actions ?? []).filter(action => !Object.values(tabActions).includes(action.id) && canAct(action));
  const action = (spec.actions ?? []).find(item => item.id === tabActions[tab]);
  const view = (spec.views ?? []).find(item => item.id === `encounter-${tab}`);
  const options:EncounterViewOptions = {
    allowAction:canAct, onRefresh,
    ...(['history','vitals','notes'].includes(tab) ? {page,onPage:(next:number) => {setPage(next); onRefresh();}} : {}),
  };
  return <div className="encounter-workbench">
    {current ? <EncounterHeader record={current}/> : null}
    {current && workflow.length ? <div className="action-bar" aria-label={t('encounter.workflow')}>
      {workflow.map(item => <Button key={item.id} variant={item.danger ? 'danger' : 'secondary'}
        onClick={() => openAction(item,current)}><Text>{item.label}</Text></Button>)}
    </div> : null}
    <div className="encounter-tabs" role="tablist" aria-label={text('Lượt khám')}>
      {tabs.map((item,index) => <button type="button" key={item.id} role="tab" id={`${id}-tab-${item.id}`}
        aria-controls={`${id}-panel-${item.id}`} aria-selected={tab === item.id} tabIndex={tab === item.id ? 0 : -1}
        onKeyDown={event => navigateTabs(event,index)} onClick={() => activate(item.id)}>{item.label}</button>)}
    </div>
    {tabs.map(item => <section key={item.id} role="tabpanel" id={`${id}-panel-${item.id}`}
      aria-labelledby={`${id}-tab-${item.id}`} tabIndex={0} hidden={tab !== item.id} className="encounter-tabpanel">
      {tab === item.id ? !current ? loading ? <Loading/> : <Notice kind="error">{error || t('encounter.contextMismatch')}
        <Button onClick={onRefresh}>{t('common.retry')}</Button></Notice> : <>
        <h3>{item.label}</h3>
        {action && canAct(action) ? <Button onClick={() => openAction(action,current)}><Text>{action.label}</Text></Button> : null}
        {!open && ['history','profile','prior'].includes(tab) ? <Notice>{t('encounter.closedContext')}</Notice>
          : tab === 'profile' ? <MedicationProfile record={current} revision={revision} openAction={openAction} onRefresh={onRefresh}/>
          : tab === 'prior' ? <PriorVisits record={current} spec={spec} revision={revision} page={page}
            onPage={next => {setPage(next); onRefresh();}} onRefresh={onRefresh}/>
          : tab === 'closure' ? <ClosureChecklist record={current} revision={revision} onRefresh={onRefresh}/>
          : view ? renderView(view,options) : <Empty/>}
      </> : null}
    </section>)}
  </div>;
}

function BusinessReference({id,name,code,moduleId}:{id:unknown;name:unknown;code:unknown;moduleId:string}) {
  const {permissions} = useSession();
  const {t} = useLocale();
  if (!name) return <span className="muted">{t('encounter.unresolved')}</span>;
  const caption = `${String(name)}${code ? ` · ${String(code)}` : ''}`;
  const target = modules.find(item => item.id === moduleId);
  if (id && target && allowed(permissions,target.permission,target.allPermissions)) {
    return <Link href={`/workspace/${moduleId}?id=${encodeURIComponent(String(id))}`}>{caption}</Link>;
  }
  return <details><summary>{caption}</summary><p>{caption}</p></details>;
}

function EncounterHeader({record}:{record:DataRecord}) {
  const {t,text} = useLocale();
  const technical = ['id','patientId','doctorId','nurseId','serviceId'] as const;
  return <header className="encounter-header">
    <h3>{t('encounter.patient')}: {String(record.patientName ?? t('encounter.unresolved'))} · {String(record.patientCode ?? '—')}</h3>
    <p>{text('Lượt khám')} {String(record.code ?? '—')}</p>
    <p className="encounter-status">{t('encounter.status')}: <Badge value={record.status}/></p>
    <dl className="record-details">
      <div><dt><Text>Hồ sơ bệnh nhân</Text></dt><dd><BusinessReference id={record.patientId} name={record.patientName} code={record.patientCode} moduleId="patients"/></dd></div>
      <div><dt><Text>Bác sĩ</Text></dt><dd><BusinessReference id={record.doctorId} name={record.doctorName} code={record.doctorCode} moduleId="accounts"/></dd></div>
      <div><dt><Text>Điều dưỡng</Text></dt><dd><BusinessReference id={record.nurseId} name={record.nurseName} code={record.nurseCode} moduleId="accounts"/></dd></div>
      <div><dt><Text>Dịch vụ khám</Text></dt><dd><BusinessReference id={record.serviceId} name={record.serviceName} code={record.serviceCode} moduleId="services"/></dd></div>
    </dl>
    <details className="technical-details"><summary>{t('common.technical')}</summary><dl className="record-details">
      {technical.filter(key => record[key]).map(key => <div key={key}><dt>{key}</dt><dd><code>{String(record[key])}</code><CopyReference code={String(record[key])}/></dd></div>)}
      <div><dt><Text>Phiên bản</Text></dt><dd>{String(record.version ?? '—')}</dd></div>
    </dl></details>
  </header>;
}

function MedicationProfile({record,revision,openAction,onRefresh}:{record:DataRecord;revision:number;openAction:OpenAction;onRefresh:() => void}) {
  const {facility,permissions} = useSession();
  const {t} = useLocale();
  const path = facilityPath(`/encounters/${record.id}/medication-profile`,facility);
  const resource = useApi(path,revision);
  const missing = resource.errorStatus === 404 && resource.errorCode === 'MEDICATION_PROFILE_NOT_FOUND';
  const profile = resource.data ? asRecord(resource.data) : undefined;
  if (resource.loading) return <Loading/>;
  if (resource.error && !missing) return <Notice kind="error">{resource.error}<Button onClick={onRefresh}>{t('common.retry')}</Button></Notice>;
  if (profile && profile.patientId !== record.patientId) return <Notice kind="error">{t('encounter.contextMismatch')}</Notice>;
  const original = modules.find(item => item.id === 'medication-profile')!.actions![0];
  const action = medicationProfileAction(original);
  const context = medicationProfileRecord(record,profile);
  async function refreshRecord() {
    const encounter = asRecord(await request(facilityPath(`/encounters/${record.id}`,facility)));
    if (encounter.id !== record.id || encounter.patientId !== record.patientId || encounter.status === 'COMPLETED') throw new ApiError(403,'CONTEXT_MISMATCH');
    try {return medicationProfileRecord(encounter,asRecord(await request(path)));}
    catch (error) {
      if (error instanceof ApiError && error.status === 404 && error.code === 'MEDICATION_PROFILE_NOT_FOUND') return medicationProfileRecord(encounter);
      throw error;
    }
  }
  return <>
    {missing ? <Notice>{t('encounter.profileMissing')}</Notice> : <>
      <RecordDetails data={profile} fields={[{key:'allergyStatus',label:'Tình trạng dị ứng',format:'status'},
        {key:'allergyCodes',label:'Mã hoạt chất dị ứng',format:'list'}, {key:'conditionCodes',label:'Mã tình trạng',format:'list'}]}/>
      {profile && unresolvedMedications(profile) ? <Notice>{t('encounter.unresolvedMedications')}</Notice> : null}
      <DataTable data={rows(profile?.currentMedications)} columns={[{key:'name',label:'Thuốc'}, {key:'code',label:'Mã thuốc'}, {key:'enabled',label:'Đang bật',format:'boolean'}]}/>
      <details className="technical-details"><summary>{t('common.technical')}</summary><p>{String(profile?.currentMedicationIds ?? '—')}</p></details>
    </>}
    {allowed(permissions,'history.write') ? <Button onClick={() => openAction(action,context,refreshRecord)}><Text>{action.label}</Text></Button> : null}
  </>;
}

function PriorVisits({record,spec,revision,page,onPage,onRefresh}:{record:DataRecord;spec:ModuleSpec;revision:number;page:number;onPage:(page:number) => void;onRefresh:() => void}) {
  const {facility} = useSession();
  const {t,text} = useLocale();
  const [visit,setVisit] = useState<string|null>(null);
  const resource = useApi(facilityPath(`/encounters/${record.id}/record?page=${page}&size=20`,facility),revision);
  const detail = useApi(visit ? facilityPath(`/encounters/${record.id}/record/${visit}`,facility) : null,revision);
  const data = rows(resource.data);
  const previous = data.filter(row => row.id !== record.id);
  const past = asRecord(detail.data);
  return <>
    {resource.loading ? <Loading/> : resource.error ? <Notice kind="error">{resource.error}<Button onClick={onRefresh}>{t('common.retry')}</Button></Notice>
      : <DataTable data={previous} columns={[{key:'code',label:'Lượt khám'}, {key:'status',label:'Trạng thái',format:'status'},
        {key:'createdAt',label:'Tiếp nhận lúc',format:'datetime'}]} onSelect={row => setVisit(String(row.id))} caption={t('encounter.prior')}/>}
    <div className="pagination"><Button disabled={!page || resource.loading} onClick={() => onPage(page-1)}><Text>Trang trước</Text></Button>
      <span>{text('Trang')} {page+1}</span><Button disabled={data.length < 20 || resource.loading} onClick={() => onPage(page+1)}><Text>Trang sau</Text></Button></div>
    {visit ? <section className="prior-visit">
      <h4>{t('encounter.prior')} {String(asRecord(past.encounter).code ?? '')}</h4>
      {detail.loading ? <Loading/> : detail.error ? <Notice kind="error">{detail.error}<Button onClick={onRefresh}>{t('common.retry')}</Button></Notice> : <>
        <RecordDetails data={past.encounter} fields={[{key:'code',label:'Lượt khám'}, {key:'status',label:'Trạng thái',format:'status'},
          {key:'summary',label:'Tóm tắt'}, {key:'instructions',label:'Hướng dẫn'}, {key:'followUp',label:'Tái khám'}]}/>
        {['notes','vitals','diagnoses'].map(key => {
          const view = spec.views?.find(item => item.id === `encounter-${key}`);
          return view ? <section key={key}><h4><Text>{view.label}</Text></h4><DataTable data={rows(past[key])} columns={view.columns ?? []}/></section> : null;
        })}
      </>}
    </section> : null}
  </>;
}

function ClosureChecklist({record,revision,onRefresh}:{record:DataRecord;revision:number;onRefresh:() => void}) {
  const {facility} = useSession();
  const {t} = useLocale();
  const resource = useApi(facilityPath(`/encounters/${record.id}/closure-checklist`,facility),revision);
  const checklist = asRecord(resource.data);
  if (resource.loading) return <Loading/>;
  if (resource.error) return <Notice kind="error">{resource.error}<Button onClick={onRefresh}>{t('common.retry')}</Button></Notice>;
  return <>
    <Notice>{t(record.status === 'COMPLETED' ? 'encounter.completedChecklist' : checklist.ready ? 'encounter.ready' : 'encounter.blocked')}</Notice>
    <ul className="closure-checklist">{rows(checklist.items).map(item => <li key={String(item.code)}>
      <span>{checklistLabels[String(item.code)] ? t(checklistLabels[String(item.code)]) : t('encounter.unresolved')}</span>
      <strong>{t(item.applicable === false ? 'encounter.notRequired' : item.satisfied ? 'encounter.met' : 'encounter.notMet')}</strong>
    </li>)}</ul>
    <Button onClick={onRefresh}>{t('common.refresh')}</Button>
    {record.status === 'COMPLETED' ? <RecordDetails data={record} fields={[{key:'summary',label:'Tóm tắt kết thúc'},
      {key:'instructions',label:'Hướng dẫn'}, {key:'followUp',label:'Tái khám'}]}/> : null}
  </>;
}
