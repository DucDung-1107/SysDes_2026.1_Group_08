'use client';

import {useEffect, useId, useRef, useState} from 'react';
import type {FormEvent} from 'react';
import {ArrowLeft, ChevronDown, Download, Plus, RefreshCw, SlidersHorizontal} from 'lucide-react';
import type {ActionSpec, DataRecord, ModuleSpec, ViewSpec} from '@/lib/schema';
import type {ActiveDraft} from '@/lib/draft';
import {modules} from '@/modules';
import {allowed, asRecord, changeWithDependencies, facilityPath, fieldDefaults, getValue, queryPath,
  resolvePath, rows, serializeFields, validateFields, validateFilterPeriod} from '@/lib/contracts';
import {ApiError, download, publicError, request} from '@/lib/api';
import {useApi} from '@/lib/use-api';
import {useSession} from './auth';
import {Text, useLocale} from './locale';
import {ActionDialog, Field} from './forms';
import {Button, DataTable, Empty, Loading, Notice, RecordDetails, Result} from './ui';
import {EncounterWorkbench} from './encounter-workbench';
import {PrescriptionSafety} from './prescription-safety';
import type {EncounterViewOptions} from './encounter-workbench';

type ActiveAction = {action:ActionSpec; record:DataRecord; refreshRecord?:() => Promise<DataRecord>; initialDraft?:ActiveDraft};
type OpenAction = (action:ActionSpec,record:DataRecord,refreshRecord?:() => Promise<DataRecord>) => void;
function permitted(action:ActionSpec, permissions:string[], record:DataRecord) {
  return allowed(permissions,action.permission,action.allPermissions)
    && (!action.when || action.when.values.includes(getValue(record,action.when.field)));
}
export function Workspace({moduleId,initialQuery}:{moduleId:string; initialQuery:Record<string,string>}) {
  // These menu entries first select an assigned encounter, then use its existing workbench.
  const encounterTab = moduleId === 'longitudinal' ? 'prior' : moduleId === 'medication-profile' ? 'profile' : undefined;
  const spec = modules.find(module => module.id === (encounterTab ? 'encounters' : moduleId));
  const session = useSession();
  const {t} = useLocale();
  if (!spec) return <Empty title="Không tìm thấy màn hình" description="Chọn một mục từ thanh điều hướng để tiếp tục."/>;
  if (!allowed(session.permissions,spec.permission,spec.allPermissions)) {
    if (['audit','patient-audit'].includes(spec.id)) {
      return <Empty title={t('audit.forbidden')} description="Liên hệ người quản lý phân quyền tại cơ sở."/>;
    }
    if (spec.id === 'queue') {
      return <Empty title="Bạn không có quyền xem hàng đợi này" description="Liên hệ người quản lý phân quyền tại cơ sở."/>;
    }
    return <Empty title="Bạn chưa có quyền truy cập" description="Màn hình này không nằm trong phạm vi quyền của tài khoản tại cơ sở đang chọn."/>;
  }
  return <Resource spec={spec} initialQuery={initialQuery} initialEncounterTab={encounterTab}/>;
}
function Resource({spec,initialQuery,initialEncounterTab}:{spec:ModuleSpec; initialQuery:Record<string,string>; initialEncounterTab?:string}) {
  const {facility,permissions,restoredDraft,consumeDraft} = useSession();
  const {locale,t,text} = useLocale();
  const queryFields = spec.queryFields ?? [];
  const [filters,setFilters] = useState<DataRecord>(() => fieldDefaults(queryFields));
  const [applied,setApplied] = useState<DataRecord>(() => serializeFields(queryFields,fieldDefaults(queryFields)));
  const [filtersOpen,setFiltersOpen] = useState(() => queryFields.some(field => field.required && !fieldDefaults(queryFields)[field.name]));
  const [validated,setValidated] = useState(false);
  const [page,setPage] = useState(0);
  const [auditSnapshot,setAuditSnapshot] = useState<{facility:string; asOf:string}|null>(null);
  const auditModule = ['audit','patient-audit'].includes(spec.id);
  const [revision,setRevision] = useState(0);
  const [selected,setSelected] = useState<DataRecord|null|undefined>(undefined);
  const [localAction,setActive] = useState<ActiveAction|null>(null);
  const [notice,setNotice] = useState(false);
  const summary = useRef<HTMLDivElement>(null);
  const filterId = useId();
  const errors = validated ? {...validateFields(queryFields,filters,locale),
    ...validateFilterPeriod(filters,spec.maxPeriodDays ?? 366,locale,queryFields)} : {};
  const active = localAction ?? (restoredDraft?.route === `/workspace/${spec.id}`
    ? {action:restoredDraft.action,record:restoredDraft.record,refreshRecord:restoredDraft.refreshRecord,initialDraft:restoredDraft} : null);

  useEffect(() => {
    // Filters, including names and phone numbers, never enter URL/history state.
    const query = new URLSearchParams();
    if (initialQuery.id) query.set('id',initialQuery.id);
    window.history.replaceState(null,'',`/workspace/${spec.id}${query.size ? `?${query}` : ''}`);
  },[initialQuery.id,spec.id]);

  let endpoint:string|null = null;
  let searchBody:string|undefined;
  let missing = queryFields.some(field => field.required && !applied[field.name]);
  try {
    if (!missing && spec.endpoint) {
      const parameters = {...applied,...(spec.paginated ? {page,size:20} : {}),
        ...(auditModule && auditSnapshot?.facility === facility ? {asOf:auditSnapshot.asOf} : {})};
      if (spec.searchMethod === 'POST') {
        endpoint = facilityPath(spec.endpoint,facility);
        searchBody = JSON.stringify(parameters);
      } else if (spec.endpoint === '/patients') {
        endpoint = facilityPath('/patients/search',facility);
        searchBody = JSON.stringify(parameters);
      } else endpoint = facilityPath(queryPath(spec.endpoint,parameters),facility);
    }
  } catch {missing = true;}
  const resource = useApi(endpoint,revision,searchBody);
  const data = resource.data;
  const records = rows(data);
  const currentSingle = spec.single ? asRecord(data) : {};
  let chosen:DataRecord|null = null;
  if (!resource.error) {
    if (selected) {
      // Availability slots have no entity ID. Preserve the exact selected slot.
      chosen = selected.id === undefined || selected.id === null
        ? records.includes(selected) ? selected : null
        : records.find(row => row.id === selected.id) ?? (spec.detailPath || resource.loading ? selected : null);
    } else if (selected === undefined && initialQuery.id && !spec.single) {
      chosen = records.find(row => String(row.id) === initialQuery.id)
        ?? (spec.detailPath ? {id:initialQuery.id} : null);
    }
  }
  let detailPath:string|null = null;
  try {
    if (chosen && spec.detailPath) detailPath = facilityPath(resolvePath(spec.detailPath,{...applied,...chosen}),facility);
  } catch { /* The list still supplies the safe selected snapshot. */ }
  const detail = useApi(detailPath,revision);
  // A selected list snapshot is not authority to keep showing clinical detail during revalidation.
  const record = detailPath ? detail.data ? asRecord(detail.data) : {id:chosen?.id} : chosen;
  const common = {...applied,...(spec.single ? currentSingle : {})};
  const detailContext = {...common,...record};
  const selectedContext = {contextEncounterId:detailContext.encounterId ?? detailContext.id,
    encounterId:detailContext.encounterId ?? detailContext.id,...detailContext};
  const collection = (spec.actions ?? []).filter(action => action.scope === 'collection' && permitted(action,permissions,common));
  const recordActions = (spec.actions ?? []).filter(action => action.scope === 'record' && permitted(action,permissions,selectedContext));
  const total = asRecord(data).totalElements;
  // A scoped list can shrink between requests, including while staff are on its last page.
  if (!resource.loading && !resource.error && typeof total === 'number') {
    const lastPage = Math.max(0,Math.ceil(total/20)-1);
    if (page > lastPage) setPage(lastPage);
  }
  const refreshing = resource.loading || detail.loading;

  function refresh() {
    if (auditModule) {setAuditSnapshot(null); setPage(0);}
    setRevision(value => value+1); setNotice(false);
  }
  function paginate(delta:number) {
    const asOf = asRecord(data).asOf;
    if (auditModule && typeof asOf === 'string') setAuditSnapshot({facility,asOf});
    setPage(value => value+delta);
    setRevision(value => value+1);
    setNotice(false);
  }
  function openAction(action:ActionSpec, context:DataRecord, refreshOverride?:() => Promise<DataRecord>) {
    const refreshRecord = refreshOverride ?? (endpoint && (action.scope === 'record' || context.version !== undefined) ? async () => {
      const path = spec.detailPath ? facilityPath(resolvePath(spec.detailPath,context),facility) : endpoint;
      const latest = await request(path,searchBody && !spec.detailPath ? {method:'POST',body:searchBody} : {});
      if (spec.detailPath || spec.single) return asRecord(latest);
      const row = rows(latest).find(row => row.id === context.id);
      if (!row) throw new ApiError(404,'NOT_FOUND');
      return row;
    } : undefined);
    consumeDraft();
    setActive({action,record:context,refreshRecord});
  }
  function select(row:DataRecord) {
    setSelected(row);
    setNotice(false);
    if (row.id) window.history.replaceState(null,'',`/workspace/${spec.id}?id=${encodeURIComponent(String(row.id))}`);
  }
  function closeDetail() {setSelected(null); window.history.replaceState(null,'',`/workspace/${spec.id}`);}
  function apply(event:FormEvent) {
    event.preventDefault();
    setValidated(true);
    const invalid = {...validateFields(queryFields,filters,locale),
      ...validateFilterPeriod(filters,spec.maxPeriodDays ?? 366,locale,queryFields)};
    if (Object.keys(invalid).length) {queueMicrotask(() => summary.current?.focus()); return;}
    setApplied(serializeFields(queryFields,filters));
    setAuditSnapshot(null);
    setPage(0);
    setSelected(null);
    setFiltersOpen(false);
    refresh();
  }
  function reset() {
    const defaults = fieldDefaults(queryFields);
    setFilters(defaults);
    setApplied(serializeFields(queryFields,defaults));
    setPage(0);
    setSelected(null);
    setValidated(false);
    setFiltersOpen(queryFields.some(field => field.required && !defaults[field.name]));
    refresh();
  }
  function closeAction() {setActive(null); consumeDraft();}
  return <>
    <header className="page-heading"><div>
      <p className="workspace-context"><Text>{spec.group}</Text></p><h1><Text>{spec.title}</Text></h1>
      <p className="page-description"><Text>{spec.description}</Text></p>
    </div><div className="action-bar">
      {spec.endpoint ? <Button className="refresh-button" onClick={refresh} disabled={refreshing || missing}
        aria-busy={refreshing || undefined} aria-label={t(refreshing ? 'common.loading' : 'common.refresh')}>
        <span className={`refresh-indicator${refreshing ? ' is-refreshing' : ''}`} aria-hidden="true"><RefreshCw size={17}/></span>
        {t(refreshing ? 'common.loading' : 'common.refresh')}
      </Button> : null}
      {collection.map((action,index) => <Button key={action.id} variant={index === 0 ? 'primary' : 'secondary'}
        onClick={() => openAction(action,common)}><Plus size={17} aria-hidden="true"/><Text>{action.label}</Text></Button>)}
    </div></header>
    {queryFields.length ? <section className="filters panel">
      <div className="panel-header"><Button type="button" variant="quiet" aria-expanded={filtersOpen}
        aria-controls={filterId} disabled={auditModule && resource.loading} onClick={() => setFiltersOpen(value => !value)}>
        <SlidersHorizontal size={17} aria-hidden="true"/>{t('common.filters')}<ChevronDown size={16} aria-hidden="true"/>
      </Button></div>
      <form id={filterId} onSubmit={apply} noValidate hidden={!filtersOpen}>
        {Object.keys(errors).length ? <div ref={summary} tabIndex={-1}><Notice kind="error">
          {t('common.checkFields')}<ul>{Object.entries(errors).map(([name,value]) =>
            <li key={name}><a href={`#filter-${spec.id}-${name}`} onClick={() =>
              document.getElementById(`filter-${spec.id}-${name}`)?.focus()}>{text(queryFields.find(field => field.name === name)?.label ?? name)}: {value}</a></li>)}</ul>
        </Notice></div> : null}
        <div className="filter-grid">{queryFields.map(field => <Field key={field.name} prefix={`filter-${spec.id}`}
          field={field} lookupActive={filtersOpen} values={filters} value={filters[field.name]} error={errors[field.name]} onChange={value => {
            setFilters(previous => changeWithDependencies(queryFields,previous,field.name,value));
            setValidated(false);
          }}/>)}</div>
        <div className="filter-submit"><Button type="submit">{t('common.apply')}</Button>
          <Button type="button" variant="quiet" onClick={reset}>{t('common.reset')}</Button></div>
      </form>
    </section> : null}
    {notice ? <Notice kind="success">{t('common.saved')}</Notice> : null}
    {missing ? <Empty title="Chọn phạm vi để bắt đầu" description="Nhập các thông tin bắt buộc trong bộ lọc, sau đó chọn Áp dụng bộ lọc."/>
      : resource.loading ? <Loading/> : resource.error ? <Notice kind="error">{auditModule && resource.errorStatus === 403 ? t('audit.forbidden') : resource.error}<Button onClick={refresh}>{t('common.retry')}</Button></Notice>
      : spec.endpoint ? <section className="panel resource-panel">
        <div className="resource-header"><h2><Text>{spec.single ? 'Thông tin hiện tại' : 'Danh sách'}</Text></h2>
          <span className="muted">{typeof total === 'number' ? total : records.length} {text('bản ghi')}</span></div>
        {spec.single ? <RecordDetails data={data} fields={spec.detailFields ?? spec.columns}/>
          : spec.id === 'queue' && !records.length
            ? <Empty title="Không có lượt khám đang hoạt động" description="Thử chọn trạng thái khác hoặc tiếp nhận bệnh nhân khi có quyền."/>
            : spec.id === 'pharmacy' && !records.length
              ? <Empty title="Không có đơn thuốc phù hợp" description="Thử đổi bộ lọc hoặc chờ công việc được phân công."/>
            : <DataTable data={records} columns={spec.columns} onSelect={select} caption={spec.title}
              minWidth={['procedures','procedure-queue'].includes(spec.id) ? 1600 : spec.id==='attachments' ? 1280 : undefined}/>}
        {spec.paginated ? <div className="pagination">
          <Button disabled={page === 0 || resource.loading} onClick={() => paginate(-1)}><Text>Trang trước</Text></Button>
          <span>{text('Trang')} {page+1}{typeof total === 'number' ? ` / ${Math.max(1,Math.ceil(total/20))}` : ''}</span>
          <Button disabled={resource.loading || (typeof total === 'number' ? (page+1)*20 >= total : records.length < 20)}
            onClick={() => paginate(1)}><Text>Trang sau</Text></Button>
        </div> : null}
      </section> : <Empty title="Thao tác theo phân quyền" description="Sử dụng biểu mẫu phía trên để thực hiện công việc được phân công."/>}
    {spec.single && !resource.loading && !resource.error && data ? <div className="detail-panel">
      <div className="action-bar">{recordActions.map(action => <Button key={action.id} variant={action.danger ? 'danger' : 'secondary'}
        onClick={() => openAction(action,selectedContext)}><Text>{action.label}</Text></Button>)}</div>
      {(spec.views ?? []).filter(view => allowed(permissions,view.permission)).map(view =>
        <View key={view.id} view={view} record={selectedContext} revision={revision} openAction={openAction} parentPath={detailPath ?? endpoint} onRefresh={refresh}/>)}
    </div> : null}
    {chosen && !spec.single ? <section key={String(chosen.id)} className="panel detail-panel detail-enter" aria-labelledby="record-heading">
      <div className="detail-heading"><div><span className="context-label">{t('common.record')}</span>
        <h2 id="record-heading">{String(record?.filename || record?.patientName || record?.fullName || record?.name || record?.code || text('Chi tiết bản ghi'))}</h2>
      </div><Button variant="quiet" onClick={closeDetail}><ArrowLeft size={17} aria-hidden="true"/><Text>Đóng chi tiết</Text></Button></div>
      {spec.id === 'encounters' ? <EncounterWorkbench key={String(chosen.id)} encounterId={String(chosen.id)} initialTab={initialEncounterTab}
        record={detail.data ? selectedContext : null} spec={spec} revision={revision} loading={detail.loading} error={detail.error}
        onRefresh={refresh} openAction={openAction} renderView={(view,options) => <View key={view.id} view={view}
          record={selectedContext} revision={revision} openAction={openAction} parentPath={detailPath ?? endpoint} embedded {...options}/>}/>
        : detail.loading ? <Loading/> : detail.error ? <Notice kind="error">{detail.error}<Button onClick={refresh}>{t('common.retry')}</Button></Notice>
        : record ? <>{spec.id === 'invoices' && ['ISSUED','PARTIALLY_PAID','PAID'].includes(String(record.status))
          ? <Notice>{t('finance.invoiceReadOnly')}</Notice> : null}
          <RecordDetails data={record} fields={spec.detailFields ?? spec.columns}/>
          <div className="action-bar detail-actions">{recordActions.map(action => <Button key={action.id}
            variant={action.danger ? 'danger' : 'secondary'} onClick={() => openAction(action,selectedContext)}><Text>{action.label}</Text></Button>)}</div>
          <div className="detail-views">{(spec.views ?? []).filter(view => allowed(permissions,view.permission)).map(view =>
            <View key={view.id} view={view} record={selectedContext} revision={revision} openAction={openAction} parentPath={detailPath ?? endpoint} onRefresh={refresh}/>)}</div>
        </> : null}
    </section> : null}
    {active && allowed(permissions,active.action.permission,active.action.allPermissions) ? <ActionDialog
      key={`${active.action.id}:${String(active.record.id ?? 'new')}`} action={active.action} record={active.record}
      refreshRecord={active.refreshRecord} initialDraft={active.initialDraft} onClose={closeAction}
      onComplete={() => {setActive(active); refresh(); setNotice(true); consumeDraft();}}/> : null}
  </>;
}
function View({view,record,revision,openAction,parentPath,embedded=false,page,onPage,onRefresh,allowAction}:{
  view:ViewSpec; record:DataRecord; revision:number; openAction:OpenAction; parentPath?:string|null;
  embedded?:boolean;
} & Partial<EncounterViewOptions>) {
  const {facility,permissions} = useSession();
  const {locale,text} = useLocale();
  const [expanded,setExpanded] = useState(false);
  const [error,setError] = useState<unknown>(null);
  const [busy,setBusy] = useState(false);
  const [localPage,setLocalPage] = useState(0);
  const [retryRevision,setRetryRevision] = useState(0);
  const currentPage = page ?? (view.paginated ? localPage : undefined);
  const changePage = onPage ?? (view.paginated ? setLocalPage : undefined);
  const contentId = useId();
  let path:string|null = null;
  try {
    if ((expanded || embedded) && view.path && !view.download && view.id !== 'rx-safety') {
      const resolved = resolvePath(view.path,record);
      path = facilityPath(currentPage === undefined ? resolved : queryPath(resolved,{page:currentPage,size:20}),facility);
    }
  }
  catch { /* The expanded view shows its empty state until context is supplied. */ }
  const resource = useApi(path,revision+retryRevision);
  const value = view.path ? resource.data : getValue(record,view.dataKey ?? '');
  const tableValue = view.path && view.dataKey ? getValue(value,view.dataKey) : value;
  const data = rows(tableValue);
  const total = asRecord(value).totalElements;
  if (view.paginated && !onPage && !resource.loading && !resource.error && typeof total === 'number') {
    const lastPage = Math.max(0,Math.ceil(total/20)-1);
    if (localPage > lastPage) setLocalPage(lastPage);
  }
  function refreshRow(row:DataRecord) {
    return async () => {
      // Revalidate the current care relationship before reading a nested clinical record.
      if (embedded && parentPath) {
        const encounter = asRecord(await request(parentPath));
        if (encounter.status === 'COMPLETED' && view.id !== 'encounter-attachments') throw new ApiError(409,'ENCOUNTER_COMPLETED');
      }
      if (view.id === 'encounter-attachments') {
        const latest = asRecord(await request(facilityPath(`/attachments/${encodeURIComponent(String(row.id))}`,facility)));
        onRefresh?.();
        return latest;
      }
      if (view.detailPath) {
        const latest = asRecord(await request(facilityPath(resolvePath(view.detailPath,row),facility)));
        onRefresh?.();
        return latest;
      }
      const readPath = view.path ? path ?? facilityPath(resolvePath(view.path,record),facility) : parentPath;
      if (!readPath) throw new Error('Missing record context');
      let fresh = await request(readPath);
      if (view.dataKey) fresh = getValue(fresh,view.dataKey);
      const latest = rows(fresh).find(item => item.id === row.id);
      if (!latest) throw new ApiError(404,'NOT_FOUND');
      onRefresh?.();
      return latest;
    };
  }
  async function exportFile() {
    setBusy(true);
    setError(null);
    try {if (view.path) await download(facilityPath(resolvePath(view.path,record),facility));}
    catch (failure) {setError(failure);}
    finally {setBusy(false);}
  }
  function rowActions(row:DataRecord) {
    const context = {...record,...row,version:row.version};
    return (view.actions ?? []).filter(action => action.scope === 'record'
      && permitted(action,permissions,context) && (!allowAction || allowAction(action,context)));
  }
  return <section className="view-section">{!embedded ? <div className="panel-header"><h3><Text>{view.label}</Text></h3>
    {view.download ? <Button onClick={() => void exportFile()} busy={busy}><Download size={16} aria-hidden="true"/><Text>Tải xuống</Text></Button>
      : <Button className="view-toggle" variant="quiet" aria-expanded={expanded} aria-controls={contentId} onClick={() => setExpanded(value => !value)}>
        <Text>{expanded ? 'Thu gọn' : 'Xem thông tin'}</Text><span className="disclosure-indicator" aria-hidden="true"><ChevronDown size={16}/></span>
      </Button>}
  </div> : null}{error ? <Notice kind="error">{publicError(error,locale)}</Notice> : null}
    {expanded || embedded ? <div id={contentId} className="view-content disclosure-enter">
      {view.id === 'rx-safety' ? <PrescriptionSafety prescriptionId={String(record.id)}/>
        : resource.loading ? <Loading/> : resource.error ? <Notice kind="error">{resource.error}
        <Button onClick={() => setRetryRevision(value => value+1)}><Text>Thử lại</Text></Button></Notice> : <>
        {view.fields ? <RecordDetails data={value} fields={view.fields}/> : null}
        {embedded && view.columns ? data.length ? data.map((row,index) => <article className="clinical-entry" key={String(row.id ?? index)}>
          <RecordDetails data={row} fields={view.columns}/>
          <div className="action-bar">{rowActions(row).map(action => <Button key={action.id} variant={action.danger ? 'danger' : 'secondary'}
            onClick={() => openAction(action,{...record,...row,version:row.version},refreshRow(row))}><Text>{action.label}</Text></Button>)}</div>
        </article>) : <Empty/>
          : view.columns ? <DataTable data={data} columns={view.columns} minWidth={view.id === 'rx-items' ? 1440 : undefined}/> : !view.fields ? <Result value={value}/> : null}
        <div className="action-bar">{(view.actions ?? []).filter(action => action.scope === 'collection' && permitted(action,permissions,record))
          .map(action => <Button key={action.id} onClick={() => openAction(action,{...record,...asRecord(value)})}><Text>{action.label}</Text></Button>)}</div>
        {!embedded && (view.actions ?? []).some(action => action.scope === 'record') ? data.map((row,index) => {
          const context = {...record,...row,version:row.version};
          const actions = rowActions(row);
          return actions.length ? <div className="nested-actions" key={String(row.id ?? index)}>
            <span>{String(row.medicationName || row.name || row.code || row.title || `${text('Bản ghi')} ${index+1}`)}</span>
            <div className="action-bar">{actions.map(action => <Button key={action.id} variant={action.danger ? 'danger' : 'secondary'}
              onClick={() => openAction(action,context,refreshRow(row))}><Text>{action.label}</Text></Button>)}</div>
          </div> : null;
        }) : null}
      </>}
      {currentPage !== undefined && changePage ? <div className="pagination">
        <Button disabled={!currentPage || resource.loading} onClick={() => changePage(currentPage-1)}><Text>Trang trước</Text></Button>
        <span>{text('Trang')} {currentPage+1}{typeof total === 'number' ? ` / ${Math.max(1,Math.ceil(total/20))}` : ''}</span>
        <Button disabled={resource.loading || (typeof total === 'number' ? (currentPage+1)*20 >= total : data.length < 20)}
          onClick={() => changePage(currentPage+1)}><Text>Trang sau</Text></Button>
      </div> : null}
    </div> : null}
  </section>;
}
