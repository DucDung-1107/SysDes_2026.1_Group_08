'use client';
import { CircleAlert, Inbox, LoaderCircle, X } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import type { ReactNode, ButtonHTMLAttributes } from 'react';
import type { ColumnSpec, DataRecord } from '@/lib/schema';
import { asRecord, getValue, rows } from '@/lib/contracts';
import Link from 'next/link';
import {LanguageSwitch, Text, useLocale} from './locale';
import {displayValue,format,label} from '@/lib/display';
export {format,label} from '@/lib/display';

export function Button({children,variant='secondary',busy=false,...props}:ButtonHTMLAttributes<HTMLButtonElement>&{variant?:'primary'|'secondary'|'quiet'|'danger';busy?:boolean}) {
  return <button {...props} className={`button ${variant} ${props.className||''}`} disabled={busy||props.disabled} aria-busy={busy||props['aria-busy']||undefined}>{busy?<span className="spin"><LoaderCircle size={17} aria-hidden="true"/></span>:null}{children}</button>;
}
export function Notice({children,kind='info'}:{children:ReactNode;kind?:'info'|'error'|'success'}) {
  return <div className={`notice ${kind}`} role={kind==='error'?'alert':'status'}><span className="notice-icon">{kind==='success'?<ConfirmationCheck/>:<CircleAlert size={19} aria-hidden="true"/>}</span><div>{children}</div></div>;
}
function ConfirmationCheck() {
  return <svg className="confirmation-check" width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true" focusable="false"><circle cx="12" cy="12" r="9" stroke="currentColor" strokeWidth="1.5" opacity=".35"/><path d="m7 12 3 3 7-7" pathLength="1" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"/></svg>;
}
export function Empty({title='Chưa có dữ liệu',description='Thử thay đổi bộ lọc hoặc tạo dữ liệu mới khi bạn có quyền.',children}:{title?:string;description?:string;children?:ReactNode}) {
  return <div className="empty"><div className="empty-icon"><Inbox size={25} aria-hidden="true"/></div><h3><Text>{title}</Text></h3><p><Text>{description}</Text></p>{children}</div>;
}
export function Loading(){const {t}=useLocale();return <div className="loading" role="status"><span className="spin"><LoaderCircle size={21} aria-hidden="true"/></span>{t('common.loading')}</div>;}
export function Badge({value}:{value:unknown}) {
  const {locale}=useLocale();
  const s=String(value??'');const tone=/CANCEL|FAIL|REJECT|LOCK|BLOCK/.test(s)?'danger':/PENDING|WAIT|DRAFT|PARTIALLY/.test(s)?'warning':/PAID|COMPLETED|CLOSED|SIGNED|ACTIVE|SUCCEEDED/.test(s)?'success':'info';
  return <span className={`badge ${tone}`}>{label(value,locale)||'—'}</span>;
}
export function DataTable({data,columns,onSelect,caption='Danh sách dữ liệu',minWidth}:{data:DataRecord[];columns:ColumnSpec[];onSelect?:(r:DataRecord)=>void;caption?:string;minWidth?:number}) {
  const {locale,text,t}=useLocale();
  const display=(value:unknown,kind?:ColumnSpec['format'])=>format(value,kind,locale);
  if(!data.length)return <Empty/>;
  return <div className="table-scroll" role="region" tabIndex={0} aria-label={text(caption)}><table style={minWidth ? {minWidth} : undefined}>
    <caption className="sr-only">{text(caption)}</caption>
    <thead><tr>{columns.map(column => <th key={column.key} scope="col"><Text>{column.label}</Text></th>)}
      {onSelect ? <th scope="col"><span className="sr-only">{text('Thao tác')}</span></th> : null}</tr></thead>
    <tbody>{data.map((row,index) => <tr key={String(row.id ?? index)}>
      {columns.map((column,columnIndex) => {
        const value = getValue(row,column.key);
        const shown = displayValue(row,column.key);
        const hasLabel = shown !== null && shown !== undefined && shown !== '';
        return <td key={column.key} className={columnIndex === 0 ? 'primary-cell' : ''}>
          {column.module && value && hasLabel
            ? <Link href={`/workspace/${column.module}?id=${encodeURIComponent(String(value))}`}>{display(shown,column.format)}</Link>
            : column.referenceDetails && hasLabel ? <ReferenceDetails record={row} column={column}/>
            : column.format === 'status' ? <Badge value={value}/> : display(shown,column.format)}
        </td>;
      })}
      {onSelect ? <td className="row-action"><Button variant="quiet" onClick={() => onSelect(row)}
        aria-label={`${t('common.detail')} ${display(displayValue(row,columns[0]?.key || 'id'))}`}>{t('common.detail')}</Button></td> : null}
    </tr>)}</tbody>
  </table></div>;
}
function ReferenceDetails({record,column}:{record:DataRecord;column:ColumnSpec}) {
  const [open,setOpen] = useState(false);
  const {locale,text,t} = useLocale();
  const fields = column.referenceDetails ?? [];
  // Only the declared fields of this authorized row belong in the reference detail.
  const detail = Object.fromEntries(fields.map(field => [field.key,getValue(record,field.key)]));
  return <><Button variant="quiet" aria-haspopup="dialog" onClick={() => setOpen(true)}
    aria-label={`${text(column.label)}: ${format(getValue(record,column.key),column.format,locale)}`}>
    {format(getValue(record,column.key),column.format,locale)}
  </Button>{open ? <Modal title={column.label} onClose={() => setOpen(false)}>
    <div className="action-form"><RecordDetails data={detail} fields={fields}/>
      <Button onClick={() => setOpen(false)}>{t('common.close')}</Button></div>
  </Modal> : null}</>;
}
const names:Record<string,string>={
  encounterCode:'Lượt khám',invoiceCode:'Hóa đơn',paymentCode:'Mã khoản thanh toán',appointmentCode:'Mã lịch hẹn',
  doctorName:'Bác sĩ',doctorCode:'Mã nhân sự',nurseName:'Điều dưỡng',nurseCode:'Mã nhân sự',
  facilityId:'Cơ sở',providerId:'Bác sĩ',roomId:'Phòng',serviceId:'Dịch vụ',
  code:'Mã',fullName:'Họ và tên',dateOfBirth:'Ngày sinh',sex:'Giới tính',phone:'Điện thoại',
  nationalId:'Giấy tờ định danh',address:'Địa chỉ',displayName:'Tên hiển thị',username:'Tên đăng nhập',email:'Email công việc',roles:'Vai trò',
  providerName:'Bác sĩ',providerCode:'Mã nhân sự',serviceName:'Dịch vụ',serviceCode:'Mã dịch vụ',roomName:'Phòng',roomCode:'Mã phòng',
  startsAt:'Bắt đầu',endsAt:'Kết thúc',reservedUntil:'Giữ nguồn lực đến',
id:'Mã tham chiếu',version:'Phiên bản',status:'Trạng thái',patientId:'Mã bệnh nhân',patientName:'Bệnh nhân',patientCode:'Mã bệnh nhân',encounterId:'Lượt khám',createdAt:'Ngày tạo',updatedAt:'Cập nhật',occurredAt:'Thời điểm',actorId:'Người thực hiện',message:'Nội dung',warningId:'Mã cảnh báo',severity:'Mức độ',source:'Nguồn',overridable:'Cho phép xử lý ngoại lệ',allergyStatus:'Tình trạng dị ứng',allergyCodes:'Mã dị ứng',conditionCodes:'Tình trạng liên quan',currentMedicationIds:'Thuốc đang dùng',subjective:'Cơ năng',objective:'Thực thể',assessment:'Đánh giá',plan:'Kế hoạch',doctorId:'Bác sĩ',nurseId:'Điều dưỡng',total:'Tổng cộng',netPaid:'Đã thanh toán ròng',currency:'Tiền tệ',checklist:'Danh sách kiểm tra',warnings:'Cảnh báo',items:'Chi tiết',content:'Nội dung',reason:'Lý do',summary:'Tóm tắt',instructions:'Hướng dẫn',followUp:'Tái khám'};
function fieldName(key:string):string {return Object.hasOwn(names,key) ? names[key] : key;}
export function RecordDetails({data,fields}:{data:unknown;fields?:ColumnSpec[]}) {
  const {locale,t}=useLocale();
  const record=asRecord(data);
  if (!Object.keys(record).length) return <p className="muted"><Text>Không có thông tin bổ sung.</Text></p>;
  const baseFields:ColumnSpec[]=fields?.length ? fields : Object.keys(record)
    .filter(key => !Array.isArray(record[key]))
    .map(key => ({key,label:fieldName(key),format:key==='status'?'status':/(At|Until)$/.test(key)?'datetime':key==='dateOfBirth'?'date':undefined}));
  const isTechnical=(field:ColumnSpec) => field.key==='version' || field.key==='sha256' ||
    !(field.module && displayValue(record,field.key)) &&
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(String(getValue(record,field.key)??''));
  const technicalFields=baseFields.filter(isTechnical);
  if (record.id && !baseFields.some(field => field.key==='id')) technicalFields.push({key:'id',label:'ID'});
  const visibleFields=baseFields.filter(field => !isTechnical(field));
  function details(columns:ColumnSpec[]) {
    return <dl className="record-details">{columns.map(column => <div key={column.key}>
      <dt><Text>{column.label}</Text></dt><dd>{column.format==='status' ? <Badge value={getValue(record,column.key)}/>
        : column.referenceDetails && getValue(record,column.key) ? <ReferenceDetails record={record} column={column}/>
        : column.module && getValue(record,column.key) && displayValue(record,column.key)
          ? <Link href={`/workspace/${column.module}?id=${encodeURIComponent(String(getValue(record,column.key)))}`}>{format(displayValue(record,column.key),column.format,locale)}</Link>
        : <span>{format(getValue(record,column.key),column.format,locale)}</span>}
        {column.key==='code' && record.code ? <CopyReference code={String(record.code)}/> : null}</dd>
    </div>)}</dl>;
  }
  return <>{details(visibleFields)}{technicalFields.length ? <details className="technical-details">
    <summary>{t('common.technical')}</summary>{details(technicalFields)}
  </details> : null}</>;
}
export function CopyReference({code}:{code:string}) {
  const {t}=useLocale();
  const [state,setState]=useState<'ready'|'copied'|'failed'>('ready');
  async function copy() {
    try {await navigator.clipboard.writeText(code);setState('copied');}
    catch {setState('failed');}
  }
  return <span className="reference-copy"><Button type="button" variant="quiet" onClick={()=>void copy()}>{t('common.copyReference')}</Button>
    {state!=='ready' ? <small role="status">{t(state==='copied'?'common.copied':'common.copyFailed')}</small> : null}</span>;
}
export function Result({value,columns}:{value:unknown;columns?:ColumnSpec[]}) {
  if(Array.isArray(value)||(Array.isArray(asRecord(value).items)&&'totalElements' in asRecord(value))) {
    const data=rows(value);const cols:ColumnSpec[]=columns||Object.keys(data[0]||{}).filter(k=>!Array.isArray(data[0][k])).slice(0,8).map(key=>({key,label:fieldName(key),format:key==='status'?'status':/(At|Until)$/.test(key)?'datetime':key==='dateOfBirth'?'date':undefined}));
    return <DataTable data={data} columns={cols} caption="Kết quả yêu cầu"/>;
  }
  if(value===undefined || value===null)return null;
  if(typeof value==='object')return <><RecordDetails data={value} fields={columns}/>{!columns && Object.entries(asRecord(value)).filter(([,v])=>Array.isArray(v)).map(([k,v])=><section key={k}><h3><Text>{fieldName(k)}</Text></h3><Result value={v}/></section>)}</>;
  return <p>{String(value)}</p>;
}
export function Modal({title,children,onClose,dirty=false,busy=false}:{title:string;children:ReactNode;onClose:()=>void;dirty?:boolean;busy?:boolean}) {
  const {t}=useLocale();
  const ref=useRef<HTMLDialogElement>(null);const previous=useRef<HTMLElement|null>(null);
  useEffect(()=>{previous.current=document.activeElement as HTMLElement;ref.current?.showModal();return ()=>previous.current?.focus();},[]);
  useEffect(()=>{if(!dirty)return;const listener=(e:BeforeUnloadEvent)=>e.preventDefault();window.addEventListener('beforeunload',listener);return ()=>window.removeEventListener('beforeunload',listener);},[dirty]);
  function close(){if(!busy&&(!dirty||window.confirm(t('common.discard'))))onClose();}
  return <dialog ref={ref} className="modal" aria-labelledby="dialog-title" onCancel={e=>{e.preventDefault();close();}}><header className="modal-header"><div><span className="context-label">MEDORA</span><h2 id="dialog-title"><Text>{title}</Text></h2></div><LanguageSwitch/><Button variant="quiet" onClick={close} disabled={busy} aria-label={t('common.closeForm')}><X size={20} aria-hidden="true"/></Button></header>{children}</dialog>;
}
