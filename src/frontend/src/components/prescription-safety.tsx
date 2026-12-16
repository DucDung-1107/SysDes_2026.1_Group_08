'use client';

import {useId, useState} from 'react';
import {asRecord, facilityPath, rows, safeSafetyReview} from '@/lib/contracts';
import {useApi} from '@/lib/use-api';
import {useSession} from './auth';
import {useLocale} from './locale';
import {Badge, Button, Loading, Notice} from './ui';

/** The existing ActionDialog owns the draft and transmitted intent; this field only records the review. */
export function PrescriptionSafety({id,prescriptionId,value,onChange}:{
  id?:string; prescriptionId:string; value?:unknown; onChange?:(value:unknown) => void;
}) {
  const generatedId = useId();
  const groupId = id ?? generatedId;
  const {facility} = useSession();
  const {text} = useLocale();
  const [requested,setRequested] = useState(false);
  const [revision,setRevision] = useState(0);
  const resource = useApi(requested && prescriptionId
    ? facilityPath(`/prescriptions/${prescriptionId}/safety`,facility) : null,revision);
  const safety = asRecord(resource.data);
  const warnings = Array.isArray(safety.warnings) ? rows(safety.warnings) : [];
  const review = safeSafetyReview(value);
  const sameRevision = !review.revision || review.revision === safety.safetyRevision;
  const selected = sameRevision ? review.acknowledgedWarnings : [];

  function check() {
    // Never reset other form fields or replace an uncertain transmitted request.
    onChange?.({revision:'',acknowledgedWarnings:[]});
    setRequested(true);
    setRevision(current => current+1);
  }
  function acknowledge(ids:string[]) {
    const complete = warnings.every(warning => ids.includes(String(warning.id)));
    onChange?.({revision:complete ? String(safety.safetyRevision) : '',acknowledgedWarnings:ids});
  }

  return <div id={groupId} role="group" aria-label={text('Kiểm tra an toàn thuốc')} tabIndex={-1}>
    <Button type="button" variant="secondary" onClick={check} busy={resource.loading}>
      {text(requested ? 'Kiểm tra lại an toàn' : 'Xem kiểm tra an toàn')}
    </Button>
    {resource.loading ? <Loading/> : resource.error ? <Notice kind="error">{resource.error}</Notice>
      : resource.data ? safety.evidenceAvailable === false ? <Notice>
        {text('Đơn này chưa có bằng chứng kiểm tra an toàn được lưu; không thể kết luận là không có cảnh báo.')}
      </Notice> : <>
        <dl><dt>{text('Nguồn dữ liệu')}</dt><dd>{String(safety.source ?? '')}</dd>
          <dt>{text('Phiên bản nguồn')}</dt><dd>{String(safety.dataVersion ?? '')}</dd></dl>
        {!sameRevision ? <Notice>{text('Kết quả an toàn đã thay đổi. Hãy đọc và xác nhận lại từng cảnh báo.')}</Notice> : null}
        {warnings.map(warning => <div key={String(warning.id)} className="notice">
          <Badge value={warning.severity}/>
          <p>{text(String(warning.message))}</p><small>{text('Nguồn')}: {String(warning.source)}</small>
          {warning.severity === 'BLOCK' ? <p>{text(warning.overridable
            ? 'Cảnh báo này cần quyền ghi đè và lý do cụ thể.'
            : 'Cảnh báo này chặn phát hành và không được ghi đè.')}</p> : null}
          {onChange ? <label className="checkbox"><input type="checkbox"
            checked={selected.includes(String(warning.id))}
            onChange={event => acknowledge(event.target.checked
              ? [...selected,String(warning.id)] : selected.filter(item => item !== warning.id))}/>
            {text('Tôi đã đọc cảnh báo')}: {text(String(warning.message))}</label> : null}
        </div>)}
        {!warnings.length ? <p>{text('Không có cảnh báo từ dữ liệu kiểm tra hiện tại.')}</p> : null}
        {onChange && !warnings.length ? <label className="checkbox"><input type="checkbox"
          checked={review.revision === safety.safetyRevision}
          onChange={event => onChange({revision:event.target.checked ? String(safety.safetyRevision) : '',acknowledgedWarnings:[]})}/>
          {text('Tôi đã đọc kết quả kiểm tra an toàn')}</label> : null}
      </> : null}
  </div>;
}
