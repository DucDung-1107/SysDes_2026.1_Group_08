import type { DataRecord, FieldSpec, PermissionSpec } from './schema.ts';
import {message} from './messages.ts';
import type {Locale} from './messages.ts';
export let zone = process.env.NEXT_PUBLIC_FACILITY_ZONE || 'Asia/Ho_Chi_Minh';
export function configureFacilityZone(value:string) {
  new Intl.DateTimeFormat('en', {timeZone:value}).format();
  zone = value;
}

export function validDateOnly(value:string):boolean {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const [year, month, day] = value.split('-').map(Number);
  if (year < 1 || month < 1 || month > 12 || day < 1) return false;
  const leap = year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0);
  const days = [31,leap ? 29 : 28,31,30,31,30,31,31,30,31,30,31];
  return day <= days[month - 1];
}
export function displayDateInput(value:unknown, withTime = false):string {
  const text = String(value ?? '');
  const match = /^(\d{4})-(\d{2})-(\d{2})(?:T(\d{2}:\d{2}))?$/.exec(text);
  if (!match) return text;
  return `${match[3]}/${match[2]}/${match[1]}${withTime ? ` ${match[4] ?? ''}` : ''}`;
}
export function parseDateInput(value:string, withTime = false):string {
  const pattern = withTime ? /^(\d{2})\/(\d{2})\/(\d{4}) (\d{2}):(\d{2})$/ : /^(\d{2})\/(\d{2})\/(\d{4})$/;
  const match = pattern.exec(value);
  if (!match) return value;
  const day = `${match[3]}-${match[2]}-${match[1]}`;
  if (!validDateOnly(day) || withTime && (Number(match[4]) > 23 || Number(match[5]) > 59)) return value;
  return withTime ? `${day}T${match[4]}:${match[5]}` : day;
}
export function allowed(permissions:string[], permission?:PermissionSpec, all?:string[]) {
  return (!permission || (Array.isArray(permission) ? permission.some(p=>permissions.includes(p)) : permissions.includes(permission))) && (!all || all.every(p=>permissions.includes(p)));
}
export function getValue(record:unknown,path:string):unknown {
  return path.split('.').reduce<unknown>((value,key)=>value && typeof value==='object' ? (value as DataRecord)[key] : undefined,record);
}
export function asRecord(value:unknown):DataRecord { return value && typeof value==='object' && !Array.isArray(value) ? value as DataRecord : {}; }
export function rows(value:unknown):DataRecord[] {
  if(Array.isArray(value)) return value.map(v=>typeof v==='object' ? asRecord(v) : {value:v});
  const obj=asRecord(value);
  if(Array.isArray(obj.items)) return rows(obj.items);
  return Object.keys(obj).length ? [obj] : [];
}
export function resolvePath(path:string,context:DataRecord):string {
  return path.replace(/\{(\w+)\}/g,(_,key:string)=>{
    const value=context[key];
    if(value===undefined || value===null || value==='') throw new Error(`Cần nhập ${key} trước khi tiếp tục.`);
    return encodeURIComponent(String(value));
  });
}
export function facilityPath(path:string,facility:string) {
  if(!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(facility)) throw new Error('Cơ sở không hợp lệ.');
  return path.startsWith('/@admin/') ? `/api/admin/facilities/${facility}/${path.slice(8)}` : `/api/facilities/${facility}${path}`;
}
export function queryPath(path:string,values:DataRecord,context:DataRecord={}) {
  const resolved=resolvePath(path,{...context,...values}); const query=new URLSearchParams();
  for(const [key,value] of Object.entries(values)) {
    if(!path.includes(`{${key}}`) && value!==null && value!==undefined && value!=='') query.set(key,String(value));
  }
  return resolved+(query.size?`?${query}`:'');
}
export function localDateTime(value:unknown) {
  if(!value) return '';
  const date=new Date(String(value)); if(Number.isNaN(date.getTime())) return '';
  const parts=new Intl.DateTimeFormat('sv-SE',{timeZone:zone,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'}).format(date);
  return parts.replace(' ','T');
}
export function zonedInstant(value:string) {
  if(!value) return null;
  // Convert wall time in the configured facility zone without relying on the device zone.
  const wall=Date.parse(value+'Z'); if(Number.isNaN(wall)) throw new Error('Ngày giờ không hợp lệ.');
  let instant=wall;
  for(let i=0;i<3;i++) {
    const formatted=localDateTime(new Date(instant).toISOString());
    const offset=Date.parse(formatted+'Z')-instant;
    instant=wall-offset;
  }
  if(localDateTime(new Date(instant).toISOString())!==value.slice(0,16)) throw new Error('Thời điểm không tồn tại trong múi giờ cơ sở.');
  return new Date(instant).toISOString();
}
export function marker(value:unknown) {
  if(value==='$now') return new Date().toISOString();
  if(value==='$todayStart' || value==='$todayEnd') {
    const day=localDateTime(new Date().toISOString()).slice(0,10);
    const next=new Date(day+'T00:00:00Z'); if(value==='$todayEnd') next.setUTCDate(next.getUTCDate()+1);
    return zonedInstant(next.toISOString().slice(0,10)+'T00:00');
  }
  return value;
}
export function fieldDefaults(fields:FieldSpec[],record:DataRecord={}):DataRecord {
  return Object.fromEntries(fields.map(f=>{
    let v=getValue(record,f.source||f.name) ?? marker(f.defaultValue);
    if(f.type==='datetime') v=localDateTime(v);
    if(f.type==='array') v=Array.isArray(v)?v:[];
    if(f.type==='checkbox') v=Boolean(v);
    if(f.type==='string-list') v=Array.isArray(v)?v.join(', '):v??'';
    return [f.name,v??''];
  }));
}
export function serializeFields(fields:FieldSpec[],values:DataRecord):DataRecord {
  return Object.fromEntries(fields.map(f=>{
    let value=values[f.name];
    if(f.type==='array') value=(Array.isArray(value)?value:[]).map(v=>serializeFields(f.fields||[],asRecord(v)));
    else if(f.type==='string-list') value=Array.isArray(value)?value:String(value||'').split(/[\n,]/).map(v=>v.trim()).filter(Boolean);
    else if(f.type==='datetime') value=value?zonedInstant(String(value)):null;
    else if(f.type==='number') value=value==='' || value===undefined?null:Number(value);
    else if(f.type==='checkbox') value=Boolean(value);
    else if((f.type==='uuid'||f.type==='date')&&!value) value=null;
    else value=value??'';
    return [f.name,value];
  }));
}

// Retry only the same operation. A different target is a new mutation intent,
// even when both requests have no JSON body (for example, invoice creation).
export function mutationIntent(method:string, path:string, body:string|undefined):string {
  return JSON.stringify([method.toUpperCase(),path,body ?? null]);
}

// An explicit conflict confirmation keeps local edits and adopts fresh values for untouched fields.
export function rebaseDraft(fields:FieldSpec[], baseline:DataRecord, values:DataRecord, latest:DataRecord):DataRecord {
  const previous = fieldDefaults(fields,baseline);
  const fresh = fieldDefaults(fields,latest);
  return Object.fromEntries(fields.map(field => {
    const edited = JSON.stringify(values[field.name]) !== JSON.stringify(previous[field.name]);
    return [field.name,field.name === 'version' || !edited ? fresh[field.name] : values[field.name]];
  }));
}

// A new doctor changes eligible services; a new service changes eligible rooms.
// Clear those selections instead of silently keeping a value from the old scope.
export function changeWithDependencies(fields:FieldSpec[], values:DataRecord, name:string, value:unknown):DataRecord {
  const next={...values,[name]:value};
  const pending=[name];
  const cleared=new Set([name]);
  for (const changed of pending) {
    if (changed.endsWith('Id') && values[changed] !== next[changed]) {
      delete next[changed.replace(/Id$/,'Name')];
      delete next[changed.replace(/Id$/,'Code')];
    }
    for (const field of fields) {
      if (!cleared.has(field.name) && Object.values(field.lookup?.dependsOn ?? {}).includes(changed)) {
        next[field.name]='';
        cleared.add(field.name);
        pending.push(field.name);
      }
    }
  }
  return next;
}

// A name is valid only for the ID from the same authorized snapshot.
export function referenceContextLabel(field:FieldSpec, value:unknown, record:DataRecord):string|undefined {
  if (!value || getValue(record,field.source ?? field.name) !== value) return undefined;
  const name = record[field.name.replace(/Id$/,'Name')];
  return typeof name === 'string' && name ? name : undefined;
}

export function validateFields(fields:FieldSpec[], values:DataRecord, locale:Locale = 'vi'):Record<string,string> {
  const errors:Record<string,string> = {};
  const fail = (key:Parameters<typeof message>[1], values?:Record<string,string|number>) => message(locale,key,values);
  for (const field of fields) {
    const value = values[field.name];
    const text = String(value ?? '').trim();
    if (field.required && (value === false || !text || Array.isArray(value) && !value.length)) {
      errors[field.name] = fail('validation.required');
    } else if (field.type === 'uuid' && text && !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(text)) {
      errors[field.name] = fail('validation.identifier');
    } else if (field.type === 'email' && text && !/^[^\s@]+@[^\s@]+$/.test(text)) {
      errors[field.name] = fail('error.emailFormat');
    } else if (field.type === 'date' && text && !validDateOnly(text)) {
      errors[field.name] = fail('validation.date');
    } else if (field.name === 'dateOfBirth' && text > localDateTime(new Date().toISOString()).slice(0,10)) {
      errors[field.name] = fail('validation.futureBirth');
    } else if (field.type === 'datetime' && text) {
      try {
        if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(text)) throw new Error();
        zonedInstant(text);
      } catch { errors[field.name] = fail('validation.datetime'); }
    } else if (field.name === 'q' && text && [...text.normalize('NFC')].length < 2) {
      errors[field.name] = fail('common.searchMinimum');
    } else if (field.pattern && text && !new RegExp(`^(?:${field.pattern})$`).test(text)) {
      errors[field.name] = fail('validation.format');
    } else if (field.maxLength && (field.name === 'q' ? [...text.normalize('NFC')].length : text.length) > field.maxLength) {
      errors[field.name] = fail('validation.length',{max:field.maxLength});
    } else if (field.type === 'password' && text && ((field.min !== undefined && [...text].length < field.min)
      || new TextEncoder().encode(text).length > 72)) {
      errors[field.name] = fail('validation.password');
    } else if (field.name === 'version' && text && !Number.isSafeInteger(Number(value))) {
      errors[field.name] = fail('validation.version');
    } else if (field.type === 'number' && text && (!Number.isFinite(Number(value))
      || field.min !== undefined && Number(value) < field.min || field.max !== undefined && Number(value) > field.max)) {
      errors[field.name] = fail('validation.number');
    } else if (field.type === 'array' && Array.isArray(value)) {
      if (value.some(row => Object.keys(validateFields(field.fields ?? [],asRecord(row),locale)).length)
        || field.min !== undefined && value.length < field.min || field.max !== undefined && value.length > field.max) {
        errors[field.name] = fail('validation.rows');
      }
    }
  }
  for (const [start,end] of [['from','to'],['startsAt','endsAt']]) {
    if (errors[start] || errors[end] || !values[start] || !values[end]) continue;
    const dateOnly = fields.find(field => field.name === start)?.type === 'date'
      && fields.find(field => field.name === end)?.type === 'date';
    if (String(values[start]) > String(values[end]) || !dateOnly && values[start] === values[end]) {
      errors[end] = fail('validation.order');
    }
  }
  return errors;
}

export function validateFilterPeriod(values:DataRecord, days:number, locale:Locale = 'vi', fields:FieldSpec[] = []):Record<string,string> {
  if (!values.from || !values.to) return {};
  const errors:Record<string,string> = {};
  const times:Record<string,number> = {};
  for (const name of ['from','to']) {
    const value = String(values[name]);
    const dateOnly = (fields.find(field => field.name === name)?.type
      ?? (/^\d{4}-\d{2}-\d{2}$/.test(value) ? 'date' : 'datetime')) === 'date';
    try {
      if (dateOnly && !validDateOnly(value)) throw new Error('Invalid date');
      const instant = dateOnly ? `${value}T00:00:00Z` : zonedInstant(value);
      times[name] = Date.parse(instant ?? '');
      if (!Number.isFinite(times[name])) throw new Error('Invalid range');
    } catch {errors[name] = message(locale,dateOnly ? 'validation.date' : 'validation.datetime');}
  }
  if (!Object.keys(errors).length && times.to - times.from > days * 86400000) {
    errors.to = message(locale,'validation.range',{days});
  }
  return errors;
}
