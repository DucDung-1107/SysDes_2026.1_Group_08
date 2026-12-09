'use client';

import {useEffect, useState} from 'react';
import type {DataRecord, FieldSpec} from '@/lib/schema';
import {allowed, facilityPath, rows} from '@/lib/contracts';
import {useApi} from '@/lib/use-api';
import {useSession} from './auth';
import {Button, format} from './ui';
import {useLocale} from './locale';

export function ReferenceField({id, field, value, values, initialLabel, onChange, error}: {
  id:string; field:FieldSpec; value:unknown; values:DataRecord;
  initialLabel?:string; onChange:(value:unknown)=>void; error?:string;
}) {
  const {facility, permissions}=useSession();
  const {t, text}=useLocale();
  const [search, setSearch]=useState('');
  const [query, setQuery]=useState('');
  const [revision, setRevision]=useState(0);
  const [selection, setSelection]=useState<{value:string;label:string} | null>(null);
  const lookup=field.lookup!;
  const permitted=allowed(permissions, lookup.permission);
  const dependenciesReady=Object.values(lookup.dependsOn ?? {}).every(name => Boolean(values[name]));

  useEffect(() => {
    const timer=setTimeout(() => setQuery(search),250);
    return () => clearTimeout(timer);
  },[search]);

  const params=new URLSearchParams(lookup.query);
  const normalized=query.normalize('NFC').trim();
  const tooShort=Boolean(normalized && [...normalized].length < 2);
  const limit=lookup.path==='/patients' ? 160 : 80;
  const tooLong=[...normalized].length > limit;
  const settling=search!==query;
  if (lookup.search) params.set('q',normalized);
  if (lookup.path==='/patients') params.set('size','20');
  for (const [parameter, name] of Object.entries(lookup.dependsOn ?? {})) {
    if (values[name]) params.set(parameter,String(values[name]));
  }
  const bodySearch=lookup.search && (lookup.path==='/patients' || lookup.path==='/scheduling-references/staff');
  const path=permitted && dependenciesReady && !tooShort && !tooLong && !settling ? bodySearch ? facilityPath(lookup.path+'/search',facility)
    : `${facilityPath(lookup.path,facility)}?${params}` : null;
  const body=bodySearch ? JSON.stringify({...Object.fromEntries(params),
    ...(lookup.path==='/patients' ? {page:0,size:20} : {})}) : undefined;
  const resource=useApi(path,revision,body);
  const choices=rows(resource.data).map(row => ({
    value:String(row[lookup.valueKey ?? 'id'] ?? ''),
    label:[row[lookup.labelKey ?? 'name'],row.code,row.dateOfBirth ? format(row.dateOfBirth,'date') : ''].filter(Boolean).join(' · '),
  }));
  const current=choices.find(choice => choice.value===value);
  const label=current?.label || (selection && selection.value===value ? selection.label : '')
    || initialLabel || t('common.selected');
  const describedBy=`${id}-help${error ? ` ${id}-error` : ''}`;

  return <div className="reference-field">
    {lookup.search && permitted ? <input type="search" aria-label={t('field.text',{label:text(field.label)})}
      value={search} onChange={event => {
        setSearch(event.target.value);
      }} placeholder={t('common.search')} autoComplete="off" maxLength={limit*4}/> : null}
    {tooShort ? <small role="status">{t('common.searchMinimum')}</small> : null}
    {tooLong ? <small role="status">{t('validation.length',{max:limit})}</small> : null}
    <select id={id} name={field.name} required={field.required} aria-invalid={Boolean(error) || undefined}
      aria-describedby={describedBy} aria-busy={resource.loading || settling || undefined}
      value={String(value ?? '')} disabled={!permitted || !dependenciesReady}
      onChange={event => {
        if (resource.loading || settling) return;
        setSelection(choices.find(choice => choice.value===event.target.value) ?? null);
        onChange(event.target.value);
      }}>
      <option value="">{!permitted ? t('common.noLookup') : resource.loading || settling ? t('common.loading') : t('common.choose')}</option>
      {value && !current ? <option value={String(value)}>{label}</option> : null}
      {choices.map(choice => <option key={choice.value} value={choice.value}>{choice.label}</option>)}
    </select>
    {resource.error ? <div role="alert"><p>{resource.error}</p><Button type="button" onClick={() => setRevision(value => value+1)}>{t('common.listRetry')}</Button></div>
      : !tooShort && !tooLong && !settling && !resource.loading && permitted && !choices.length ? <small>{t('common.noMatches')}</small> : null}
  </div>;
}
