'use client';

import {useState} from 'react';
import Link from 'next/link';
import {ArrowUpRight, CalendarDays, ClipboardList, Receipt, RefreshCw, Stethoscope} from 'lucide-react';
import {modules} from '@/modules';
import {allowed, asRecord, facilityPath, marker, rows} from '@/lib/contracts';
import {useApi} from '@/lib/use-api';
import {useSession} from './auth';
import {Text, useLocale} from './locale';
import {Button, DataTable, Empty, label, Loading, Notice} from './ui';

function todayPeriod() {
  return {from:marker('$todayStart'),to:marker('$todayEnd')};
}
export function Home() {
  const {locale,text} = useLocale();
  const {user,facility,permissions} = useSession();
  const [revision,setRevision] = useState(0);
  const [period,setPeriod] = useState(todayPeriod);
  const reportPath = permissions.includes('report.read') ? facilityPath('/dashboard?'+new URLSearchParams({
    from:String(period.from),to:String(period.to),
  }),facility) : null;
  const queuePath = permissions.includes('queue.read') ? facilityPath('/active-encounters?page=0&size=5',facility) : null;
  const report = useApi(reportPath,revision);
  const queue = useApi(queuePath,revision);
  const stats = asRecord(report.data);
  const activeTotal = asRecord(queue.data).totalElements;
  const visible = modules.filter(module => allowed(permissions,module.permission,module.allPermissions));
  const flow = [
    {id:'appointments',title:'Tiếp nhận',icon:CalendarDays},
    {id:'encounters',title:'Khám & hồ sơ',icon:Stethoscope},
    {id:'procedure-queue',title:'Thực hiện dịch vụ',icon:ClipboardList},
    {id:'invoices',title:'Tài chính',icon:Receipt},
  ].filter(item => visible.some(module => module.id === item.id));
  const date = new Intl.DateTimeFormat(locale === 'en' ? 'en-GB' : 'vi-VN',{
    timeZone:user.facilityZone,weekday:'long',day:'numeric',month:'long',year:'numeric',
  }).format(new Date());
  return <>
    <header className="page-heading welcome"><div>
      <p className="workspace-context">{date}</p><h1>{text('Chào')} {user.displayName}.</h1>
      <p className="page-description"><Text>Công việc hôm nay, trong phạm vi bạn phụ trách.</Text></p>
    </div><Button onClick={() => {setPeriod(todayPeriod()); setRevision(value => value+1);}}>
      <RefreshCw size={17} aria-hidden="true"/><Text>Cập nhật</Text>
    </Button></header>
    {flow.length ? <nav className="workflow-strip" aria-label={text('Các nhóm công việc')}>
      {flow.map(({id,title,icon:Icon}) => <Link key={id} href={`/workspace/${id}`}>
        <Icon size={21} aria-hidden="true"/><span><Text>{title}</Text></span><ArrowUpRight size={16} aria-hidden="true"/>
      </Link>)}
    </nav> : null}
    {report.loading ? <Loading/> : report.error ? <Notice kind="error">{report.error}</Notice>
      : reportPath && report.data ? <>
        <div className="stats-grid">{[
          {key:'encounters',text:'Lượt khám'},{key:'waiting',text:'Đang chờ'},
          {key:'awaitingService',text:'Chờ dịch vụ'},{key:'completed',text:'Đã kết thúc'},
        ].map(stat => <div className="stat" key={stat.key}>
          <span className="stat-label"><Text>{stat.text}</Text></span><strong className="stat-value">{String(stats[stat.key] ?? '—')}</strong>
        </div>)}</div>
        <p className="stat-scope">{text('Phạm vi báo cáo:')} {label(stats.scope,locale)} <Text>· Theo ngày tại cơ sở</Text></p>
      </> : null}
    <section className="panel"><div className="panel-header"><div>
      <span className="context-label"><Text>Công việc trong ngày</Text></span>
      <h2><Text>{queuePath ? 'Lượt khám đang hoạt động' : 'Không gian làm việc của bạn'}</Text></h2>
      {queuePath && !queue.loading && !queue.error && typeof activeTotal === 'number' ? <p className="muted">
        <Text>Hiển thị</Text> {rows(queue.data).length} <Text>trong</Text> {activeTotal} <Text>lượt đang hoạt động</Text>
      </p> : null}
    </div>{queuePath ? <Link className="text-link" href="/workspace/queue">
      <Text>Xem tất cả</Text><ArrowUpRight size={16} aria-hidden="true"/>
    </Link> : null}</div>
      {queue.loading ? <Loading/> : queue.error ? <Notice kind="error">{queue.error}
        <Button onClick={() => setRevision(value => value+1)}><Text>Thử lại</Text></Button></Notice>
        : queuePath ? rows(queue.data).length ? <DataTable data={rows(queue.data)} columns={[
          {key:'queueNumber',label:'Số thứ tự'},
          {key:'patientId',label:permissions.includes('patient.admin.read') ? 'Bệnh nhân · Xem hồ sơ' : 'Bệnh nhân',
            module:permissions.includes('patient.admin.read') ? 'patients' : undefined},
          {key:'status',label:'Trạng thái lượt',format:'status'},{key:'code',label:'Lượt khám'},
        ]} caption="Tóm tắt lượt khám đang hoạt động"/>
          : <Empty title="Không có lượt khám đang hoạt động" description="Các lượt mới sẽ xuất hiện sau khi được tiếp nhận."/>
        : <div className="quick-links">{visible.length ? visible.slice(0,6).map(module =>
          <Link className="quick-link" href={`/workspace/${module.id}`} key={module.id}>
            <div><h3><Text>{module.title}</Text></h3><p><Text>{module.description}</Text></p></div><ArrowUpRight size={20} aria-hidden="true"/>
          </Link>) : <Empty title="Chưa có nghiệp vụ được phân công" description="Liên hệ quản trị cơ sở để được cấp các quyền phù hợp."/>}
        </div>}
    </section>
    <div className="home-note"><span className="brand-mark"><Stethoscope size={23} aria-hidden="true"/></span>
      <p><Text>Luôn đối chiếu danh tính trước khi tiếp nhận. Hồ sơ đã ký và giao dịch tài chính được lưu theo lịch sử riêng.</Text></p>
    </div>
  </>;
}
