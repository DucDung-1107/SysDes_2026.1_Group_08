'use client';

import {useEffect, useState} from 'react';
import type {ReactNode} from 'react';
import Link from 'next/link';
import {usePathname} from 'next/navigation';
import {Bell, CalendarDays, ChevronRight, ClipboardList, HeartPulse, House, LogOut, Menu,
  Pill, Receipt, Settings, ShieldCheck, Stethoscope, Users} from 'lucide-react';
import type {LucideIcon} from 'lucide-react';
import {modules} from '@/modules';
import {allowed} from '@/lib/contracts';
import {publicError} from '@/lib/api';
import {facilityName, useSession} from './auth';
import {LanguageSwitch, Text, useLocale} from './locale';
import {Button, Notice} from './ui';

const icons:Record<string,LucideIcon> = {
  patients:Users, appointments:CalendarDays, queue:ClipboardList, encounters:Stethoscope,
  prescriptions:Pill, pharmacy:Pill, invoices:Receipt, accounts:ShieldCheck, inbox:Bell, notifications:Bell,
};
export function Shell({children}:{children:ReactNode}) {
  const {user,facility,permissions,changeFacility,logout,sessionNotice} = useSession();
  const {locale,t,text} = useLocale();
  const pathname = usePathname();
  const [open,setOpen] = useState(false);
  const [error,setError] = useState<unknown>(null);
  const [busy,setBusy] = useState(false);
  const visible = modules.filter(module => allowed(permissions,module.permission,module.allPermissions));
  const groups = [...new Set(visible.map(module => module.group))];
  const current = modules.find(module => pathname.endsWith('/'+module.id));
  useEffect(() => {document.title = text(current?.title ?? 'Hôm nay') + ' · MEDORA';},[current?.title,text]);
  async function signout() {
    setBusy(true);
    try {await logout();} catch (failure) {setError(failure);}
    finally {setBusy(false);}
  }
  return <div className={`app-shell ${open ? 'nav-open' : ''}`}>
    <a className="skip-link" href="#main"><Text>Đến nội dung chính</Text></a>
    <aside className="sidebar"><Link href="/" className="brand" onClick={() => setOpen(false)}>
      <span className="brand-mark"><HeartPulse size={25} aria-hidden="true"/></span><span>medora<small>{t('auth.workspace')}</small></span>
    </Link><Button variant="quiet" className="mobile-menu" aria-expanded={open} aria-controls="main-navigation"
      onClick={() => setOpen(value => !value)}><Menu size={20} aria-hidden="true"/><Text>{open ? 'Đóng điều hướng' : 'Điều hướng'}</Text>
    </Button>
      <nav id="main-navigation" aria-label={text('Điều hướng chính')}>
        <Link href="/" className={`nav-link ${pathname === '/' ? 'active' : ''}`}
          aria-current={pathname === '/' ? 'page' : undefined} onClick={() => setOpen(false)}>
          <House size={19} aria-hidden="true"/><Text>Hôm nay</Text>
        </Link>
        {groups.map(group => <details className="nav-group" open key={group}>
          <summary className="nav-title"><Text>{group}</Text></summary>
          {visible.filter(module => module.group === group).map(module => {
            const Icon = icons[module.id] ?? (['Quản trị','Danh mục'].includes(module.group) ? Settings : ClipboardList);
            const active = pathname.endsWith('/'+module.id);
            return <Link href={`/workspace/${module.id}`} key={module.id} className={`nav-link ${active ? 'active' : ''}`}
              aria-current={active ? 'page' : undefined} onClick={() => setOpen(false)}>
              <Icon size={18} aria-hidden="true"/><span><Text>{module.title}</Text></span>
            </Link>;
          })}
        </details>)}
      </nav><div className="sidebar-footer"><ShieldCheck size={17} aria-hidden="true"/><span><Text>Quyền truy cập theo cơ sở</Text></span></div>
    </aside><div className="main-shell"><header className="topbar">
      <div className="breadcrumb"><span><Text>Không gian làm việc</Text></span><ChevronRight size={15} aria-hidden="true"/>
        <strong><Text>{current?.title ?? 'Hôm nay'}</Text></strong></div>
      <div className="user-menu"><LanguageSwitch/>
        <label className="sr-only" htmlFor="facility-choice"><Text>Cơ sở đang làm việc</Text></label>
        <select className="facility-select" id="facility-choice" value={facility} onChange={event => {
          setError(null);
          void changeFacility(event.target.value).catch(setError);
        }}>{user.facilityIds.map(id => <option value={id} key={id}>{facilityName(id,user.facilities)}</option>)}</select>
        <span className="avatar" aria-hidden="true">{user.displayName.slice(0,1).toUpperCase()}</span>
        <span className="user-name">{user.displayName}</span>
        <Button variant="quiet" onClick={() => void signout()} busy={busy} aria-label={t('auth.logout')}><LogOut size={18} aria-hidden="true"/></Button>
      </div></header><main className="main-content" id="main" tabIndex={-1}>
        {sessionNotice}{error ? <Notice kind="error">{publicError(error,locale)}</Notice> : null}{children}
        <footer className="page-footer"><span><Text>MEDORA · Phòng khám & hồ sơ điện tử</Text></span>
          <span>{text('Giờ cơ sở:')} {user.facilityZone}</span></footer>
      </main></div>
  </div>;
}
