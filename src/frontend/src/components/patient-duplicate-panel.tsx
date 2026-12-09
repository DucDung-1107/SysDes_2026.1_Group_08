'use client';

import {useState} from 'react';
import type {DataRecord} from '@/lib/schema';
import {facilityPath, rows} from '@/lib/contracts';
import {request,publicError} from '@/lib/api';
import {useSession} from './auth';
import {Button, DataTable, Notice} from './ui';
import {Text,useLocale} from './locale';

/** Review candidates inside the current draft; never mark identity reviewed automatically. */
export function PatientDuplicatePanel({values}:{values:DataRecord}) {
  const {facility}=useSession();
  const {locale,text}=useLocale();
  const [candidates,setCandidates]=useState<DataRecord[] | null>(null);
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState<unknown>(null);

  async function inspectCandidates() {
    setBusy(true);
    setError(null);
    try {
      const body={
        fullName:values.fullName, dateOfBirth:values.dateOfBirth, sex:values.sex,
        phone:String(values.phone ?? '').trim() || null,
        nationalId:String(values.nationalId ?? '').trim() || null,
        address:String(values.address ?? '').trim() || null,
      };
      const result=await request(facilityPath('/patients/duplicate-check',facility),{
        method:'POST',body:JSON.stringify(body),
      });
      setCandidates(rows(result));
    } catch (error) {
      setError(error);
    } finally {setBusy(false);}
  }

  return <section aria-label={text('Đối chiếu hồ sơ nghi trùng')}>
    <Button type="button" busy={busy} onClick={() => void inspectCandidates()}><Text>Xem hồ sơ nghi trùng</Text></Button>
    {error ? <Notice kind="error">{publicError(error,locale)}</Notice> : null}
    {candidates ? <>
      <DataTable data={candidates} caption="Hồ sơ cần đối chiếu" columns={[
        {key:'code',label:'Mã bệnh nhân'}, {key:'fullName',label:'Họ và tên'},
        {key:'dateOfBirth',label:'Ngày sinh',format:'date'}, {key:'phone',label:'Điện thoại'},
      ]}/>
      <p><Text>Đối chiếu danh tính trước khi tiếp tục. Nếu đây là người khác, tự xác nhận đã xem xét và ghi lý do bên dưới.</Text></p>
    </> : null}
  </section>;
}
