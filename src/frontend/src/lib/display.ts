import type {ColumnSpec,DataRecord} from './schema.ts';
import type {Locale} from './messages.ts';
import {asRecord,getValue,zone} from './contracts.ts';

// UUIDs remain navigation values. Operational cells prefer the authorized code/name already in their row.
export function displayValue(row:DataRecord,key:string):unknown {
  const value=getValue(row,key);
  if (typeof value!=='string' || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)) return value;
  const parts=key.split('.');
  const field=parts.pop()!;
  const record=parts.length ? asRecord(getValue(row,parts.join('.'))) : row;
  if (field==='id') return record.code ?? record.filename ?? null;
  const relation=field.replace(/Id$/,'');
  const code=record[relation+'Code'];
  const name=record[relation+'Name'];
  return [name,code].filter(Boolean).join(' · ') || null;
}

export const stateLabels:Record<string,string>={ACTIVE:'Đang hoạt động',LOCKED:'Đã khóa',DISABLED:'Ngừng sử dụng',BOOKED:'Đã đặt',CONFIRMED:'Đã xác nhận',CHECKED_IN:'Đã tiếp nhận',CANCELLED:'Đã hủy',NO_SHOW:'Không đến',WAITING:'Chờ khám',IN_PROGRESS:'Đang thực hiện',AWAITING_SERVICE:'Chờ dịch vụ',COMPLETED:'Hoàn tất',CLOSED:'Đã kết thúc',DRAFT:'Bản nháp',SIGNED:'Đã ký',SUPERSEDED:'Đã có bản thay thế',ISSUED:'Đã phát hành',PAID:'Đã thanh toán',PARTIALLY_PAID:'Thanh toán một phần',PENDING_APPROVAL:'Chờ phê duyệt',APPROVED:'Đã phê duyệt',REJECTED:'Đã từ chối',SCHEDULED:'Đã xếp lịch',REQUESTED:'Đã yêu cầu',PENDING:'Đang chờ',DELIVERED:'Đã chuyển',SUCCEEDED:'Thành công',FAILED:'Thất bại',MALE:'Nam',FEMALE:'Nữ',OTHER:'Khác',UNKNOWN:'Chưa xác định',NONE_KNOWN:'Chưa ghi nhận',CASH:'Tiền mặt',BANK_TRANSFER:'Chuyển khoản',WORK:'Ca làm',ABSENCE:'Nghỉ',NORMAL:'Thông thường',URGENT:'Ưu tiên',LOW:'Thấp',HIGH:'Cao',BLOCK:'Chặn',WARNING:'Cảnh báo',INFO:'Thông tin',FACILITY:'Toàn cơ sở',ASSIGNED_ENCOUNTERS:'Lượt được phân công'};
Object.assign(stateLabels,{CREATED:'Đã tạo',CANCELED:'Đã hủy',IN_CONSULTATION:'Đang khám',AWAITING_CLOSURE:'Chờ kết thúc',AMENDMENT_DRAFT:'Nháp bổ sung',AMENDED_SIGNED_VERSION:'Bản bổ sung đã ký',KNOWN_NONE:'Đã xác minh không có',RECORDED:'Đã ghi nhận',WARN:'Cảnh báo',NOT_PERFORMED:'Không thực hiện',PENDING_ALLOCATION:'Chờ phân lịch',DELAYED:'Tạm hoãn',ROUTINE:'Thông thường',ALLERGY:'Dị ứng',HISTORY:'Tiền sử',MEDICATION:'Thuốc đang dùng',DISPENSED:'Đã cấp phát',ADMINISTERED:'Đã dùng thuốc',PROCEDURE:'Thủ thuật',LAB:'Xét nghiệm',IMAGING:'Chẩn đoán hình ảnh'});
export const englishStates:Record<string,string>={
  POLICY_AUTO:'Automatic under policy',HUMAN:'Authorized person',UNKNOWN_LEGACY:'Historical approval source unknown',
  NOT_APPROVED:'Not approved',POLICY_AUTO_APPROVED:'Automatically approved under policy',
  APPROVE:'Approve',REJECT:'Reject',CONSULTATION:'Consultation',
  ORDER_CREATED:'Order created',ALLOCATED:'Allocated',START:'Started',DELAY:'Delayed',
  COMPLETE:'Completed',CANCEL:'Cancelled',RESULT_REVIEWED:'Result reviewed',
  CREATED:'Created',
  ACTIVE:'Active',LOCKED:'Locked',DISABLED:'Disabled',BOOKED:'Booked',CONFIRMED:'Confirmed',CHECKED_IN:'Checked in',
  CANCELLED:'Cancelled',CANCELED:'Cancelled',NO_SHOW:'No show',WAITING:'Waiting',IN_PROGRESS:'In progress',
  AWAITING_SERVICE:'Awaiting service',COMPLETED:'Completed',CLOSED:'Closed',DRAFT:'Draft',SIGNED:'Signed',
  SUPERSEDED:'Superseded',ISSUED:'Issued',PAID:'Paid',PARTIALLY_PAID:'Partially paid',PENDING_APPROVAL:'Pending approval',
  APPROVED:'Approved',REJECTED:'Rejected',SCHEDULED:'Scheduled',REQUESTED:'Requested',PENDING:'Pending',DELIVERED:'Delivered',
  SUCCEEDED:'Succeeded',FAILED:'Failed',MALE:'Male',FEMALE:'Female',OTHER:'Other',UNKNOWN:'Unknown',
  NONE_KNOWN:'None known',CASH:'Cash',BANK_TRANSFER:'Bank transfer',WORK:'Work shift',ABSENCE:'Absence',
  NORMAL:'Routine',URGENT:'Urgent',LOW:'Low',HIGH:'High',BLOCK:'Blocked',WARNING:'Warning',INFO:'Information',
  FACILITY:'Entire facility',ASSIGNED_ENCOUNTERS:'Assigned encounters',IN_CONSULTATION:'In consultation',
  AWAITING_CLOSURE:'Awaiting closure',AMENDMENT_DRAFT:'Amendment draft',AMENDED_SIGNED_VERSION:'Signed amendment',
  KNOWN_NONE:'Verified none known',RECORDED:'Recorded',WARN:'Warning',NOT_PERFORMED:'Not performed',
  PENDING_ALLOCATION:'Pending allocation',DELAYED:'Delayed',ROUTINE:'Routine',ALLERGY:'Allergy',HISTORY:'History',
  MEDICATION:'Current medicine',DISPENSED:'Dispensed',ADMINISTERED:'Administered',PROCEDURE:'Procedure',LAB:'Laboratory',IMAGING:'Imaging',
};
Object.assign(stateLabels,{
  POLICY_AUTO:'Tự động theo chính sách',HUMAN:'Người có quyền phê duyệt',UNKNOWN_LEGACY:'Chưa xác định nguồn duyệt cũ',
  NOT_APPROVED:'Chưa phê duyệt',POLICY_AUTO_APPROVED:'Chính sách tự phê duyệt',
  APPROVE:'Phê duyệt',REJECT:'Từ chối',CONSULTATION:'Khám',
  ORDER_CREATED:'Tạo chỉ định',ALLOCATED:'Phân lịch',START:'Bắt đầu',DELAY:'Hoãn',
  COMPLETE:'Hoàn tất',CANCEL:'Hủy',RESULT_REVIEWED:'Đã xem kết quả',
});
export function label(value:unknown,locale:Locale='vi') {
  const source=String(value??'');
  const labels=locale==='en'?englishStates:stateLabels;
  return Object.hasOwn(labels,source) ? labels[source] : source;
}
export function format(value:unknown,kind?:ColumnSpec['format'],locale:Locale='vi',timeZone=zone):string {
  if(value===null||value===undefined||value==='')return '—';
  if(kind==='boolean'||typeof value==='boolean')return locale==='en'?(value?'Yes':'No'):(value?'Có':'Không');
  if(kind==='money') {
    const amount = typeof value === 'bigint' ? value
      : typeof value === 'string' && /^-?\d+$/.test(value) ? BigInt(value) : Number(value);
    return new Intl.NumberFormat(locale==='en'?'en-GB':'vi-VN',{style:'currency',currency:'VND',maximumFractionDigits:0}).format(amount);
  }
  if(kind==='date') {const parts=String(value).slice(0,10).split('-');return parts.length===3?parts.reverse().join('/'):String(value);}
  if(kind==='datetime') {
    const date=new Date(String(value));
    if(Number.isNaN(date.getTime()))return '—';
    const parts=new Intl.DateTimeFormat('en-GB',{timeZone,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).formatToParts(date);
    const part=(type:string)=>parts.find(item=>item.type===type)?.value??'';
    return `${part('day')}/${part('month')}/${part('year')} ${part('hour')}:${part('minute')}`;
  }
  if(Array.isArray(value))return value.map(v=>typeof v==='object'?String(asRecord(v).name||asRecord(v).code||asRecord(v).id||''):kind==='status'?label(v,locale):String(v)).join(', ')||'—';
  if(typeof value==='object')return Object.values(asRecord(value)).map(v=>String(v??'')).join(' · ');
  return kind==='status'?label(value,locale):String(value);
}
